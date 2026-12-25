// 作者：极昼D
package io.github.wxxsfxyzm.codecinjector.l2hc;

import android.app.ActivityThread;
import android.app.BroadcastOptions;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.View;
import io.github.libxposed.api.XposedInterface;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.concurrent.atomic.AtomicInteger;
import org.luckypray.dexkit.DexKitBridge;
import org.luckypray.dexkit.query.matchers.MethodMatcher;

import static io.github.wxxsfxyzm.codecinjector.l2hc.HuaweiSmartAudioBridge.*;
import static io.github.wxxsfxyzm.codecinjector.l2hc.HvsSmartAudioReflect.*;

/** 华为智慧音频“声音质量优先/连接质量优先”UI hooks（M17 从 HvsSmartAudioUiHooks 拆出，极昼D）。 */
final class HvsSmartAudioQualityHooks {
    private HvsSmartAudioQualityHooks() {
    }

    // ---------------- 质量优先（声音质量优先 / 连接质量优先） ----------------

    static void installQualityHooks(XposedInterface xposed, DexKitBridge bridge, ClassLoader loader) {
        // 华为“声音质量优先 / 连接稳定优先”不是 quality_switch（智能高清），而是
        // SmartHdView 里的两个单选行：nemo_smart_hd_quality_first / nemo_smart_hd_stability_first。
        // 非华为手机没有 HdSdkService / 3rd ISmartHdService，状态查询永远不回调，
        // SmartHdView 在 j5() 后保持 GONE；且 SoundQuality 配置会跳过整块音质偏好。
        // 这里从配置放行、卡片初始化、状态回调、点击写入四个入口全部改走本地状态。
        String sqClass = "com.huawei.audiodevicekit.devicemanager.bean.SoundQuality";
        Method smartHdInQuality = single(bridge, MethodMatcher.create()
                .declaredClass(sqClass)
                .name("isSmartHdInQualityActivity")
                .returnType("boolean")
                .paramTypes(), loader, "sound_quality_smart_hd_in_quality");
        if (smartHdInQuality != null) {
            xposed.hook(smartHdInQuality).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> true);
        }
        Method hideOnOtherPhone = single(bridge, MethodMatcher.create()
                .declaredClass(sqClass)
                .name("isNeedHideHeadSetsSmartHDOnOtherPhone")
                .returnType("boolean")
                .paramTypes(), loader, "sound_quality_hide_smart_hd_other_phone");
        if (hideOnOtherPhone != null) {
            xposed.hook(hideOnOtherPhone).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> false);
        }

        // 1) 内联“音质偏好”卡片：即使 ConfigBean 为空被原逻辑整体隐藏，也强制显示并
        //    初始化子 SmartHdView（sound_smart_hd）。
        String soundPrefClass = "com.huawei.audiodevicekit.qualitymode.SoundPreferenceView";
        try {
            Method prefJ5 = loader.loadClass(soundPrefClass).getDeclaredMethod("j5", Bundle.class);
            xposed.hook(prefJ5).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        log("stage=smart_audio_quality event=inline_j5");
                        Object result = chain.proceed();
                        Object view = chain.getThisObject();
                        Bundle args = (Bundle) chain.getArg(0);
                        scheduleInlineQualityEnsure(view, args, 0);
                        scheduleInlineQualityEnsure(view, args, 900);
                        return result;
                    });
            log("stage=smart_audio_quality event=inline_hook class=" + soundPrefClass);
            try {
                Class<?> configBean = loader.loadClass(
                        "com.huawei.audiodevicekit.devicemanager.bean.ConfigBean");
                Method z1 = loader.loadClass(soundPrefClass).getDeclaredMethod("z1", configBean);
                xposed.hook(z1).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept(chain -> {
                            Object result = chain.proceed();
                            Object view = chain.getThisObject();
                            log("stage=smart_audio_quality event=inline_z1 vis="
                                    + ((View) view).getVisibility());
                            scheduleInlineQualityEnsure(view, new Bundle(), 0);
                            scheduleInlineQualityEnsure(view, new Bundle(), 300);
                            return result;
                        });
                log("stage=smart_audio_quality event=inline_z1_hook");
            } catch (Throwable error) {
                log("stage=smart_audio_quality event=inline_z1_hook_failed error=" + error);
            }
        } catch (Throwable error) {
            log("stage=smart_audio_quality event=inline_hook_failed error=" + error);
        }

        // 0) 若服务端下发的本机设置卡片列表缺少 smart_radiobutton，整张
        //    SoundPreferenceView 不会创建，其它 hook 都不会触发；这里补一张。
        try {
            Class<?> groupBean = loader.loadClass(
                    "com.huawei.audiodevicekit.detailsettings.bean.SettingsCardGroupBean");
            Class<?> actionCb = loader.loadClass("bc.a");
            Method groupInit = loader.loadClass(
                    "com.huawei.audiodevicekit.detailsettings.view.baseview.AudioGroupView")
                    .getDeclaredMethod("m", boolean.class, groupBean, actionCb);
            xposed.hook(groupInit).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object group = chain.getArg(1);
                        maybeInjectSmartHdCard(group, loader);
                        return chain.proceed();
                    });
            log("stage=smart_audio_quality event=group_hook");
        } catch (Throwable error) {
            log("stage=smart_audio_quality event=group_hook_failed error=" + error);
        }

        // 2) SmartHdView 初始化：proceed 后强制显示并套用本地状态。
        Method smartHdJ5 = single(bridge, MethodMatcher.create()
                .usingStrings("onCardCreate isNeedAppSetHighQuality:")
                .returnType("void")
                .paramTypes("android.os.Bundle"), loader, "smart_hd_j5");
        String smartHdClass = smartHdJ5 != null
                ? smartHdJ5.getDeclaringClass().getName()
                : "com.huawei.audiodevicekit.qualitymode.SmartHdView";
        if (smartHdJ5 != null) {
            xposed.hook(smartHdJ5).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object result = chain.proceed();
                        Object view = chain.getThisObject();
                        smartHdViewRef = new WeakReference<>(view);
                        applySmartHdView(view, qualityPreferred);
                        return result;
                    });
        }

        // 3) 状态/可见性回调：e1/u4 都是 void(int,boolean,int)，A1/h2 是 void(int)。
        //    远端在非华为机不会回调，或者回调 0 把视图再藏起来；统一替换成按本地状态渲染。
        try {
            Class<?> sh = loader.loadClass(smartHdClass);
            int hookedState = 0;
            for (Method m : sh.getDeclaredMethods()) {
                if (m.getReturnType() != void.class) continue;
                Class<?>[] ps = m.getParameterTypes();
                boolean hit = (ps.length == 1 && ps[0] == int.class)
                        || (ps.length == 3 && ps[0] == int.class && ps[1] == boolean.class && ps[2] == int.class);
                if (!hit) continue;
                xposed.hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept(chain -> {
                            Object view = chain.getThisObject();
                            smartHdViewRef = new WeakReference<>(view);
                            applySmartHdView(view, qualityPreferred);
                            return null;
                        });
                hookedState++;
            }
            log("stage=smart_audio_quality event=state_hooks class=" + smartHdClass + " n=" + hookedState);
        } catch (Throwable error) {
            log("stage=smart_audio_quality event=state_hooks_failed error=" + error);
        }

        // 4) 点击写入：SmartHdRepository.Rh(String, boolean, boolean) 原逻辑发 MBB 请求；
        //    跨版本用日志字符串定位，改为本地持久化 + 广播给蓝牙进程，并刷新单选态。
        Method smartHdRh = single(bridge, MethodMatcher.create()
                .usingStrings("click SmartHdView setCodec isOpen %s isShowDialog %s ")
                .returnType("void")
                .paramTypes("java.lang.String", "boolean", "boolean"), loader, "smart_hd_set");
        if (smartHdRh != null) {
            xposed.hook(smartHdRh).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        boolean preferred = (Boolean) chain.getArg(1);
                        onUserQualityPreference(preferred);
                        log("stage=smart_audio_quality event=user_set preferred=" + preferred + " src=smart_hd");
                        Object view = smartHdViewRef != null ? smartHdViewRef.get() : null;
                        applySmartHdView(view, preferred);
                        return null;
                    });
        }

        // 5) 兼容旧的“智能高清”开关（quality_switch）：只有设备配置本身打开 isSupportSmart 时才出现，
        //    不再强行置 true，避免把“智能高清”误当成“声音质量优先”。
        Method report = single(bridge, MethodMatcher.create()
                .declaredClass(soundPrefClass)
                .usingStrings("smartHdView report isSupport:")
                .returnType("void")
                .paramTypes("boolean"), loader, "sound_pref_report");
        Method h3 = single(bridge, MethodMatcher.create()
                .declaredClass(soundPrefClass)
                .returnType("void")
                .paramTypes("boolean", "boolean", "boolean"), loader, "sound_pref_h3");
        if (h3 != null) {
            xposed.hook(h3).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object view = chain.getThisObject();
                        qualityViewRef = new WeakReference<>(view);
                        applyQualityView(view, qualityPreferred);
                        return null;
                    });
        }
        Method qg = single(bridge, MethodMatcher.create()
                .usingStrings("querySupportHDCodec")
                .returnType("void")
                .paramTypes("java.lang.String"), loader, "quality_repo_query");
        if (qg != null) {
            xposed.hook(qg).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        notifyQualityPresenter(chain.getThisObject(), qualityPreferred);
                        return null;
                    });
        }
        Method oa = single(bridge, MethodMatcher.create()
                .usingStrings("setHdSoundState:")
                .returnType("void")
                .paramTypes("java.lang.String", "boolean"), loader, "quality_repo_set");
        if (oa != null) {
            xposed.hook(oa).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        boolean preferred = (Boolean) chain.getArg(1);
                        onUserQualityPreference(preferred);
                        notifyQualityPresenter(chain.getThisObject(), preferred);
                        return null;
                    });
        }
        log("stage=smart_audio_quality event=installed smart_hd_in_quality=" + describe(smartHdInQuality)
                + " hide_other_phone=" + describe(hideOnOtherPhone)
                + " smart_hd_j5=" + describe(smartHdJ5)
                + " smart_hd_rh=" + describe(smartHdRh)
                + " h3=" + describe(h3) + " query=" + describe(qg) + " set=" + describe(oa));
    }

    private static volatile long lastSmartHdInjectAt;

    private static void maybeInjectSmartHdCard(Object groupObj, ClassLoader loader) {
        if (groupObj == null) return;
        try {
            Method getTag = findMethodDeep(groupObj.getClass(), "getTag");
            String groupTag = getTag != null ? String.valueOf(getTag.invoke(groupObj)) : "";
            Method getOnlyTitle = findMethodDeep(groupObj.getClass(), "isOnlyTitle");
            boolean onlyTitle = false;
            if (getOnlyTitle != null) {
                Object value = getOnlyTitle.invoke(groupObj);
                onlyTitle = value instanceof Boolean && (Boolean) value;
            }
            Method getList = findMethodDeep(groupObj.getClass(), "getCardList");
            if (getList == null) return;
            Object value = getList.invoke(groupObj);
            if (!(value instanceof java.util.List)) return;
            @SuppressWarnings("unchecked")
            java.util.List<Object> cards = (java.util.List<Object>) value;
            StringBuilder types = new StringBuilder();
            boolean hasSmart = false;
            int maxIndex = 0;
            for (Object card : cards) {
                Method getType = findMethodDeep(card.getClass(), "getType");
                String type = getType != null ? String.valueOf(getType.invoke(card)) : "";
                types.append(type).append(',');
                if ("smart_radiobutton".equals(type)) hasSmart = true;
                Method getSort = findMethodDeep(card.getClass(), "getSortIndex");
                if (getSort != null) {
                    try {
                        int idx = (Integer) getSort.invoke(card);
                        if (idx > maxIndex) maxIndex = idx;
                    } catch (Throwable ignored) {
                    }
                }
            }
            log("stage=smart_audio_quality event=group_cards tag=" + groupTag
                    + " only=" + onlyTitle + " types=" + types);
            if (hasSmart || onlyTitle || cards.isEmpty()) return;
            long now = SystemClock.uptimeMillis();
            if (now - lastSmartHdInjectAt < 1500) return;
            lastSmartHdInjectAt = now;
            Class<?> beanClass = loader.loadClass(
                    "com.huawei.audiodevicekit.devicemanager.bean.BaseCardBean");
            Object card = beanClass.getDeclaredConstructor().newInstance();
            setField(card, "cardType", "smart_radiobutton");
            setField(card, "cardTag", "smart_hd_non_huawei");
            setField(card, "isDefaultVisible", Boolean.TRUE);
            setField(card, "sortCardIndex", Integer.valueOf(maxIndex + 1));
            cards.add(card);
            log("stage=smart_audio_quality event=group_inject tag=" + groupTag);
        } catch (Throwable error) {
            log("stage=smart_audio_quality event=group_hook_failed error=" + error);
        }
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        for (Class<?> c = target.getClass(); c != null; c = c.getSuperclass()) {
            try {
                Field field = c.getDeclaredField(name);
                field.setAccessible(true);
                field.set(target, value);
                return;
            } catch (NoSuchFieldException ignored) {
            }
        }
        throw new NoSuchFieldException(name);
    }

    private static Bundle buildSmartHdBundle(Object section, Bundle fallback) {
        Bundle bundle = fallback != null ? new Bundle(fallback) : new Bundle();
        if (section == null) return bundle;
        try {
            Method mac = findMethodDeep(section.getClass(), "getCurrentDeviceMac");
            if (mac != null) {
                mac.setAccessible(true);
                Object value = mac.invoke(section);
                if (value instanceof String) bundle.putString("mac", (String) value);
            }
        } catch (Throwable ignored) {
        }
        try {
            Method product = findMethodDeep(section.getClass(), "getCurrentDeviceProductId");
            if (product != null) {
                product.setAccessible(true);
                Object value = product.invoke(section);
                if (value instanceof String) bundle.putString("productId", (String) value);
            }
        } catch (Throwable ignored) {
        }
        return bundle;
    }

    private static void scheduleInlineQualityEnsure(Object section, Bundle args, long delayMs) {
        Handler handler = mainHandler;
        if (handler == null) return;
        handler.postDelayed(() -> ensureInlineQualityCard(section, args), delayMs);
    }

    private static void ensureInlineQualityCard(Object sectionObj, Bundle args) {
        if (!(sectionObj instanceof View)) return;
        try {
            View section = (View) sectionObj;
            if (section.getVisibility() != View.VISIBLE) section.setVisibility(View.VISIBLE);
            String pkg = section.getContext().getPackageName();
            int id = section.getResources().getIdentifier("sound_smart_hd", "id", pkg);
            if (id == 0) return;
            View smart = section.findViewById(id);
            if (smart == null) return;
            Object known = smartHdViewRef != null ? smartHdViewRef.get() : null;
            log("stage=smart_audio_quality event=inline_ensure found=1 known="
                    + (known == smart) + " vis=" + smart.getVisibility());
            if (known != smart) {
                Method j5 = findMethodDeep(smart.getClass(), "j5", Bundle.class);
                if (j5 != null) {
                    j5.setAccessible(true);
                    j5.invoke(smart, buildSmartHdBundle(section, args));
                    smartHdViewRef = new WeakReference<>(smart);
                }
            }
            applySmartHdView(smart, qualityPreferred);
        } catch (Throwable error) {
            log("stage=smart_audio_quality event=inline_ensure_failed error=" + error);
        }
    }

    static void applySmartHdView(Object viewObj, boolean preferred) {
        if (!(viewObj instanceof View)) return;
        try {
            View view = (View) viewObj;
            if (view.getVisibility() != View.VISIBLE) view.setVisibility(View.VISIBLE);
            view.setAlpha(1.0f);
            view.setEnabled(true);
            String pkg = view.getContext().getPackageName();
            int qualityId = view.getResources().getIdentifier("nemo_smart_hd_quality_first", "id", pkg);
            int stabilityId = view.getResources().getIdentifier("nemo_smart_hd_stability_first", "id", pkg);
            applySmartHdRadio(qualityId != 0 ? view.findViewById(qualityId) : null, preferred);
            applySmartHdRadio(stabilityId != 0 ? view.findViewById(stabilityId) : null, !preferred);
            Field gate = findFieldOfType(view.getClass(), AtomicInteger.class);
            if (gate != null) {
                gate.setAccessible(true);
                Object value = gate.get(view);
                if (value instanceof AtomicInteger) ((AtomicInteger) value).set(0);
            }
            if (view.getParent() instanceof View) {
                View parent = (View) view.getParent();
                int titleId = parent.getResources().getIdentifier("quality_title", "id", pkg);
                if (titleId != 0) {
                    View title = parent.findViewById(titleId);
                    if (title != null && title.getVisibility() != View.VISIBLE) {
                        title.setVisibility(View.VISIBLE);
                    }
                }
                if (parent.getVisibility() != View.VISIBLE) parent.setVisibility(View.VISIBLE);
                parent.requestLayout();
            }
            view.requestLayout();
        } catch (Throwable error) {
            log("stage=smart_audio_quality event=apply_smart_hd_failed error=" + error);
        }
    }

    private static void applySmartHdRadio(View radio, boolean checked) {
        if (radio == null) return;
        try {
            if (radio.getVisibility() != View.VISIBLE) radio.setVisibility(View.VISIBLE);
            radio.setEnabled(true);
            radio.setClickable(true);
            radio.setAlpha(1.0f);
            Method setChecked = findMethodDeep(radio.getClass(), "setCheckedState", boolean.class);
            if (setChecked != null) {
                setChecked.setAccessible(true);
                setChecked.invoke(radio, checked);
            }
        } catch (Throwable error) {
            log("stage=smart_audio_quality event=apply_radio_failed error=" + error);
        }
    }

    private static Field findFieldOfType(Class<?> cls, Class<?> type) {
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field field : c.getDeclaredFields()) {
                if (field.getType() == type) return field;
            }
        }
        return null;
    }

    static void applyQualityView(Object viewObj, boolean preferred) {
        if (!(viewObj instanceof View)) return;
        try {
            View view = (View) viewObj;
            if (view.getVisibility() != View.VISIBLE) view.setVisibility(View.VISIBLE);
            String pkg = view.getContext().getPackageName();
            int swId = view.getResources().getIdentifier("quality_switch", "id", pkg);
            if (swId != 0) {
                View sw = view.findViewById(swId);
                if (sw != null) {
                    if (sw.getVisibility() != View.VISIBLE) sw.setVisibility(View.VISIBLE);
                    sw.setEnabled(true);
                    sw.setClickable(true);
                    Method setChecked = findMethodDeep(sw.getClass(), "setCheckedState", boolean.class);
                    if (setChecked != null) {
                        setChecked.setAccessible(true);
                        setChecked.invoke(sw, preferred);
                    }
                    sw.requestLayout();
                }
            }
            int titleId = view.getResources().getIdentifier("quality_title", "id", pkg);
            if (titleId != 0) {
                View title = view.findViewById(titleId);
                if (title != null && title.getVisibility() != View.VISIBLE) {
                    title.setVisibility(View.VISIBLE);
                }
            }
            view.requestLayout();
        } catch (Throwable error) {
            log("stage=smart_audio_quality event=apply_view_failed error=" + error);
        }
    }

    private static void notifyQualityPresenter(Object repo, boolean preferred) {
        if (repo == null) return;
        try {
            for (Class<?> c = repo.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
                for (Field field : c.getDeclaredFields()) {
                    if (Modifier.isStatic(field.getModifiers()) || field.getType().isPrimitive()) continue;
                    field.setAccessible(true);
                    Object presenter = field.get(repo);
                    if (presenter == null) continue;
                    Method h3 = findMethodByParams(presenter.getClass(), void.class,
                            boolean.class, boolean.class, boolean.class);
                    if (h3 == null) continue;
                    h3.setAccessible(true);
                    h3.invoke(presenter, true, true, preferred);
                    return;
                }
            }
        } catch (Throwable error) {
            log("stage=smart_audio_quality event=notify_presenter_failed error=" + error);
        }
    }

    private static void onUserQualityPreference(boolean preferred) {
        qualityPreferred = preferred;
        Context context = currentContext();
        if (context != null) prefs(context).edit().putBoolean(KEY_QUALITY_PREF, preferred).apply();
        send(new Intent(ACTION_QUALITY_SET).putExtra(EXTRA_QUALITY_PREFERRED, preferred));
        log("stage=smart_audio_quality event=user_set preferred=" + preferred);
    }

}
