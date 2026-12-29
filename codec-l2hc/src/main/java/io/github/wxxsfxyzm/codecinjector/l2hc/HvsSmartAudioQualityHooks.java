// 作者：极昼D
package io.github.wxxsfxyzm.codecinjector.l2hc;

import android.app.ActivityThread;
import android.app.BroadcastOptions;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.Handler;
import android.os.SystemClock;
import android.view.View;
import android.widget.Toast;
import io.github.libxposed.api.XposedInterface;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.luckypray.dexkit.DexKitBridge;
import org.luckypray.dexkit.query.matchers.MethodMatcher;

import static io.github.wxxsfxyzm.codecinjector.l2hc.HuaweiSmartAudioBridge.*;
import static io.github.wxxsfxyzm.codecinjector.l2hc.HvsSmartAudioReflect.*;

/** 华为智慧音频“声音质量优先/连接质量优先”UI hooks（M17 从 HvsSmartAudioUiHooks 拆出，极昼D）。 */
final class HvsSmartAudioQualityHooks {
    private HvsSmartAudioQualityHooks() {
    }

    // 原厂 SmartHd 服务 g(String, e) 的 hook 信息；用于自动 HVS 偏好变化时走原厂服务，
    // 这样 np.g 的 HdSwitch 缓存也会更新，自动切换卡片才能看到真实的互斥状态（极昼D）。
    static volatile Object hdServiceInstance;
    static volatile Method hdServiceSetMethod;
    static volatile Class<?> hdServiceEnumClass;
    static volatile Class<?> hdServiceContractClass;
    static volatile Method hdRouterGetMethod;
    static final AtomicInteger serviceSetSeq = new AtomicInteger();
    private static volatile WeakReference<Object> dualConnectCardRef;
    private static volatile Method smartHdInitMethod;

    // ---------------- 质量优先（声音质量优先 / 连接质量优先） ----------------

    static void installQualityHooks(XposedInterface xposed, DexKitBridge bridge, ClassLoader loader) {
        HvsSmartAudioEarbudQuality.install(bridge, loader);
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

        // 恢复原厂双向互斥：ConfigBean.SoundQuality.isDualConnectDHMutualExclusion
        // 是原厂唯一的互斥总开关（SoundPreferenceView -> SmartHdView.f11914y ->
        // wk.e.Oj(isShowDialog) -> SmartHdView.U6 原厂 NewCustomDialog；
        // AudioSettingActivity -> DualConnectSwitchCard.setDualConnectDHMutualExclusion
        // -> DualConnectSwitchCard.c1 原厂 NewCustomDialog）。
        // 非华为机服务端配置缺省 false，导致两个原厂弹窗与互斥链全部失效。
        // 这里只放行原厂标志，让原厂逻辑与原厂 NewCustomDialog 完整生效，
        // 不再自写 AlertDialog 或自写互斥流程。
        Method dualMutex = single(bridge, MethodMatcher.create()
                .declaredClass(sqClass)
                .name("isDualConnectDHMutualExclusion")
                .returnType("boolean")
                .paramTypes(), loader, "sound_quality_dual_mutex");
        if (dualMutex != null) {
            xposed.hook(dualMutex).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> true);
        }
        try {
            Method setDualMutex = loader.loadClass(
                    "com.huawei.audiodevicekit.dualconnect.view.DualConnectSwitchCard")
                    .getDeclaredMethod("setDualConnectDHMutualExclusion", boolean.class);
            xposed.hook(setDualMutex).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object card = chain.getThisObject();
                        dualConnectCardRef = new WeakReference<>(card);
                        boolean arg = (Boolean) chain.getArg(0);
                        if (arg) return chain.proceed();
                        // 直接以 true 调用原 setter，避免跨版本猜“哪个 boolean 字段变了”；
                        // 原厂 setter 只负责写入互斥标志，这样字段名混淆也不影响（极昼D）。
                        return chain.proceedWith(card, new Object[]{Boolean.TRUE});
                    });
            log("stage=smart_audio_quality event=dual_mutex_hook");
        } catch (Throwable error) {
            log("stage=smart_audio_quality event=dual_mutex_hook_failed error=" + error);
        }
        // HVS 开启期间禁止开启“音频连接自动切换/多设备连接”，否则原厂确认框点“开启”后会先下发
        // CONNECT_FIRST 再打开双连接，造成 HVS 与连接稳定/双设备共存。这里在点击入口按原厂锁定样式
        // 直接吞掉“从关到开”的点击并 Toast 提示，保留原厂流程（极昼D）。
        Method dualClick = single(bridge, MethodMatcher.create()
                .declaredClass("com.huawei.audiodevicekit.dualconnect.view.DualConnectSwitchCard")
                .usingStrings("clickDualConnectSwitch checkedState: %s isDualConnectDHMutualExclusion: %s")
                .returnType("void")
                .paramTypes(), loader, "dual_connect_click");
        if (dualClick != null) {
            xposed.hook(dualClick).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object card = chain.getThisObject();
                        dualConnectCardRef = new WeakReference<>(card);
                        String mac = currentCardMac(card);
                        boolean locked = isHvsQualityLocked(mac);
                        boolean checked = isDualConnectChecked(card);
                        if (locked && !checked) {
                            log("stage=smart_audio_quality event=dual_click_block addr=" + mac
                                    + " hvs_locked=1");
                            notifyHvsQualityLocked("dual");
                            refreshDualConnectCard(false);
                            return null;
                        }
                        log("stage=smart_audio_quality event=dual_click_pass addr=" + mac
                                + " checked=" + checked + " hvs_locked=" + locked);
                        return chain.proceed();
                    });
            log("stage=smart_audio_quality event=dual_click_hook");
        } else {
            log("stage=smart_audio_quality event=dual_click_hook_failed reason=no_click");
        }
        // 原厂反向互斥依赖 SmartHdView.isShowDialog=true 才查询双连接状态并弹 q5 确认框；
        // 部分情况下 Bundle 标志没有落到 SmartHdView 字段，导致点“声音质量优先”直接下发
        // QUALITY_FIRST，与已开启的双连接共存。这里在 SmartHdRepository.Rh 入口补强：
        // 仅当用户开启声音质量优先且原厂传 false 时，以 true 调原厂方法，仍走原厂查询/弹窗/关闭
        // 双连接流程，不自写弹窗（极昼D）。
        Method smartHdClick = single(bridge, MethodMatcher.create()
                .usingStrings("click SmartHdView setCodec isOpen %s isShowDialog %s ")
                .returnType("void")
                .paramTypes("java.lang.String", "boolean", "boolean"), loader, "smart_hd_click");
        if (smartHdClick == null) {
            try {
                Method legacy = loader.loadClass("op.i").getDeclaredMethod(
                        "Rh", String.class, boolean.class, boolean.class);
                if (legacy != null && legacy.getReturnType() == void.class) smartHdClick = legacy;
            } catch (Throwable ignored) {
            }
        }
        if (smartHdClick != null) {
            xposed.hook(smartHdClick).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        String mac = (String) chain.getArg(0);
                        boolean isOpen = Boolean.TRUE.equals(chain.getArg(1));
                        boolean isShowDialog = Boolean.TRUE.equals(chain.getArg(2));
                        if (isOpen && !isShowDialog) {
                            log("stage=smart_audio_quality event=click_force_mutex isOpen=true"
                                    + " addr=" + mac);
                            return chain.proceedWith(chain.getThisObject(),
                                    new Object[]{mac, Boolean.TRUE, Boolean.TRUE});
                        }
                        log("stage=smart_audio_quality event=click isOpen=" + isOpen
                                + " isShowDialog=" + isShowDialog + " addr=" + mac);
                        return chain.proceed();
                    });
            log("stage=smart_audio_quality event=click_hook method=" + describe(smartHdClick));
        } else {
            log("stage=smart_audio_quality event=click_hook_failed reason=no_click_method");
        }
        // 1) 内联“音质偏好”卡片：即使 ConfigBean 为空被原逻辑整体隐藏，也强制显示并
        //    初始化子 SmartHdView（sound_smart_hd）。
        //    按唯一参数签名解析 (Bundle)V 与 (ConfigBean)V，兼容 SmartAudio v2.0.8.343
        //    混淆改名（j5 -> i5, z1 -> y1）。
        String soundPrefClass = "com.huawei.audiodevicekit.qualitymode.SoundPreferenceView";
        try {
            Class<?> soundPrefCls = loader.loadClass(soundPrefClass);
            Method prefInit = resolveUniqueInstanceMethod(
                    soundPrefCls, void.class, Bundle.class, "j5");
            if (prefInit != null) {
                xposed.hook(prefInit).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept(chain -> {
                            log("stage=smart_audio_quality event=inline_init method="
                                    + prefInit.getName());
                            Object result = chain.proceed();
                            Object view = chain.getThisObject();
                            Bundle args = (Bundle) chain.getArg(0);
                            scheduleInlineQualityEnsure(view, args, 0);
                            scheduleInlineQualityEnsure(view, args, 900);
                            return result;
                        });
                log("stage=smart_audio_quality event=inline_hook class=" + soundPrefClass
                        + " method=" + prefInit.getName());
            } else {
                log("stage=smart_audio_quality event=inline_hook_failed reason=no_bundle_init");
            }
            try {
                Class<?> configBean = loader.loadClass(
                        "com.huawei.audiodevicekit.devicemanager.bean.ConfigBean");
                Method onConfig = resolveUniqueInstanceMethod(
                        soundPrefCls, void.class, configBean, "z1");
                if (onConfig != null) {
                    xposed.hook(onConfig).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                            .intercept(chain -> {
                                Object result = chain.proceed();
                                Object view = chain.getThisObject();
                                log("stage=smart_audio_quality event=inline_config method="
                                        + onConfig.getName() + " vis="
                                        + ((View) view).getVisibility());
                                scheduleInlineQualityEnsure(view, new Bundle(), 0);
                                scheduleInlineQualityEnsure(view, new Bundle(), 300);
                                return result;
                            });
                    log("stage=smart_audio_quality event=inline_config_hook method="
                            + onConfig.getName());
                } else {
                    log("stage=smart_audio_quality event=inline_config_hook_failed"
                            + " reason=no_config_method");
                }
            } catch (Throwable error) {
                log("stage=smart_audio_quality event=inline_config_hook_failed error=" + error);
            }
        } catch (Throwable error) {
            log("stage=smart_audio_quality event=inline_hook_failed error=" + error);
        }

        // 0) 若服务端下发的本机设置卡片列表缺少 smart_radiobutton，整张
        //    SoundPreferenceView 不会创建，其它 hook 都不会触发；这里补一张。
        Method groupInit = single(bridge, MethodMatcher.create()
                .declaredClass("com.huawei.audiodevicekit.detailsettings.view.baseview.AudioGroupView")
                .usingStrings("initData:%s group:%s")
                .returnType("void"), loader, "audio_group_init");
        if (groupInit != null) {
            xposed.hook(groupInit).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object group = chain.getArg(1);
                        maybeInjectSmartHdCard(group, loader);
                        return chain.proceed();
                    });
            log("stage=smart_audio_quality event=group_hook via=dexkit");
        } else {
            log("stage=smart_audio_quality event=group_hook_failed reason=no_init");
        }

        // 2) SmartHdView 初始化：proceed 后强制显示并套用本地状态。
        Method smartHdJ5 = single(bridge, MethodMatcher.create()
                .usingStrings("onCardCreate isNeedAppSetHighQuality:")
                .returnType("void")
                .paramTypes("android.os.Bundle"), loader, "smart_hd_j5");
        smartHdInitMethod = smartHdJ5;
        String smartHdClass = smartHdJ5 != null
                ? smartHdJ5.getDeclaringClass().getName()
                : "com.huawei.audiodevicekit.qualitymode.SmartHdView";
        if (smartHdJ5 != null) {
            xposed.hook(smartHdJ5).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        // SoundPreferenceView 在无服务端 ConfigBean 时不会传互斥标志；
                        // 直接把官方 Bundle 的 is_dual_connect_mutual_exclusion 打开，
                        // 让 SmartHdView.f11914y=true，原厂 wk.e.Oj 走互斥弹窗分支。
                        Bundle args = (Bundle) chain.getArg(0);
                        if (args != null) {
                            args.putBoolean("is_dual_connect_mutual_exclusion", true);
                        }
                        Object result = chain.proceed();
                        Object view = chain.getThisObject();
                        smartHdViewRef = new WeakReference<>(view);
                        applySmartHdView(view, qualityPreferred);
                        return result;
                    });
        }

        // 3) 状态/可见性回调：按原厂日志字符串锚定 u4/A1/h2，再以参数签名唯一消歧 e1，
        //    不再全量 hook 所有 void(int) / void(int,boolean,int) 方法。
        Method smartHdState3 = single(bridge, MethodMatcher.create()
                .declaredClass(smartHdClass)
                .usingStrings(" isHighQuality: %s, hdSupportValue:%s")
                .returnType("void"), loader, "smart_hd_state_u4");
        Method smartHdState1a = single(bridge, MethodMatcher.create()
                .declaredClass(smartHdClass)
                .usingStrings("onActivesState:")
                .returnType("void"), loader, "smart_hd_state_a1");
        Method smartHdState1b = single(bridge, MethodMatcher.create()
                .declaredClass(smartHdClass)
                .usingStrings("showCodecView:")
                .returnType("void"), loader, "smart_hd_state_h2");
        // 仅在字符串锚点缺失时才做旧版签名兜底，避免新版本同时存在多个
        // void(int,boolean,int) 方法时误 hook 并吞掉无关业务回调。
        Method smartHdState3Legacy = smartHdState3 == null
                ? findUniqueVoid3Method(smartHdClass, null, loader) : null;
        int hookedState = 0;
        for (Method m : new Method[]{smartHdState3, smartHdState1a, smartHdState1b, smartHdState3Legacy}) {
            if (m == null) continue;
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

        // 4) 点击写入：SmartHdRepository.Oj(String, boolean, boolean) 完全放行原厂逻辑。
        //    isShowDialog=true 时原厂走 s5.b.y0 -> SmartHdView.U6 原厂互斥确认框，
        //    确认后由 wk.e.vm 关双连接再下发 QUALITY_FIRST；不再自写互斥/弹窗。

        // 4.1) 原厂 SmartHd 服务层 g(String, e) 是所有质量偏好写入的汇合点：
        //     用户点选、弹窗确认关闭双连接、自动切换确认关闭声音质量优先都会经过这里。
        //     放行原链发送 MBB，然后同步模块本地偏好和蓝牙进程，保证互斥状态不被旧值覆盖。
        Method serviceMarker = single(bridge, MethodMatcher.create()
                .usingStrings("sdk service notifyStatus")
                .returnType("void"), loader, "smart_hd_service_marker");
        if (serviceMarker != null) {
            Class<?> serviceClass = serviceMarker.getDeclaringClass();
            Method serviceSet = null;
            // 同类方法可能不止一个；必须同时校验枚举常量名并保证唯一，避免像
            // publishSmartHdCache 那样按遍历顺序命中错误的同名签名方法（极昼D）。
            List<Method> setters = new ArrayList<>();
            for (Method m : serviceClass.getDeclaredMethods()) {
                Class<?>[] ps = m.getParameterTypes();
                if (m.getReturnType() != void.class || ps.length != 2
                        || ps[0] != String.class || !ps[1].isEnum()) {
                    continue;
                }
                if (!hasEnumConstant(ps[1], "QUALITY_FIRST")
                        || !hasEnumConstant(ps[1], "CONNECT_FIRST")) {
                    continue;
                }
                setters.add(m);
            }
            if (setters.size() == 1) {
                serviceSet = setters.get(0);
                hdServiceEnumClass = serviceSet.getParameterTypes()[1];
            } else if (setters.size() > 1) {
                log("stage=smart_audio_quality event=service_hook_failed"
                        + " reason=ambiguous_enum_setter n=" + setters.size());
            }
            if (serviceSet != null) {
                hdServiceSetMethod = serviceSet;
                hdServiceContractClass = findServiceContract(serviceClass, serviceSet);
                if (hdServiceContractClass == null) {
                    log("stage=smart_audio_quality event=service_contract_missing class="
                            + serviceClass.getName());
                }
                xposed.hook(serviceSet).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept(chain -> {
                            Object service = chain.getThisObject();
                            hdServiceInstance = service;
                            String mac = (String) chain.getArg(0);
                            boolean preferred = isQualityFirstEnum(chain.getArg(1));
                            if (!preferred && isHvsQualityLocked(mac)) {
                                log("stage=smart_audio_quality event=service_set_block preferred=false"
                                        + " addr=" + mac + " hvs_locked=1");
                                publishSmartHdCache(mac, true);
                                applyQualityPreferenceFromService(true, "hvs_lock_block");
                                notifyHvsQualityLocked("service_set");
                                return null;
                            }
                            Object result = chain.proceed();
                            serviceSetSeq.incrementAndGet();
                            log("stage=smart_audio_quality event=service_set preferred=" + preferred
                                    + " addr=" + mac + " via=original");
                            applyQualityPreferenceFromService(preferred, "service_set");
                            publishSmartHdCache(mac, preferred);
                            return result;
                        });
                log("stage=smart_audio_quality event=service_hook class=" + serviceClass.getName()
                        + " set=" + serviceSet.getName());
            } else {
                log("stage=smart_audio_quality event=service_hook_failed reason=no_enum_setter");
            }
        } else {
            log("stage=smart_audio_quality event=service_hook_failed reason=no_marker");
        }
        Method routerMarker = single(bridge, MethodMatcher.create()
                .usingStrings("DRouter init by %s!")
                .returnType("void"), loader, "drouter_marker");
        if (routerMarker != null) {
            Class<?> routerClass = routerMarker.getDeclaringClass();
            List<Method> getters = new ArrayList<>();
            for (Method m : routerClass.getDeclaredMethods()) {
                if (!Modifier.isStatic(m.getModifiers()) || m.getReturnType() == void.class) continue;
                Class<?>[] ps = m.getParameterTypes();
                if (ps.length == 2 && ps[0] == Class.class && ps[1] == String.class) {
                    getters.add(m);
                }
            }
            if (getters.size() == 1) {
                hdRouterGetMethod = getters.get(0);
                hdRouterGetMethod.setAccessible(true);
            } else if (getters.size() > 1) {
                log("stage=smart_audio_quality event=router_lookup_ambiguous n=" + getters.size());
            }
        }
        log("stage=smart_audio_quality event=router_lookup get="
                + (hdRouterGetMethod == null ? "null" : describe(hdRouterGetMethod)));

        // 4.2) 反向互斥同样完全放行原厂 DualConnectSwitchCard.V -> c1：
        //      isDualConnectDHMutualExclusion=true 时原厂弹 NewCustomDialog，
        //      确认后由 f0 下发 CONNECT_FIRST 再开启双连接；不再自写弹窗。
        // 5) 兼容旧的“智能高清”开关（quality_switch）：只有设备配置本身打开 isSupportSmart 时才出现，
        //    不再强行置 true，避免把“智能高清”误当成“声音质量优先”。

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
                        String mac = (String) chain.getArg(0);
                        if (!preferred && isHvsQualityLocked(mac)) {
                            log("stage=smart_audio_quality event=user_set_block preferred=false"
                                    + " addr=" + mac + " hvs_locked=1");
                            publishSmartHdCache(mac, true);
                            if (!qualityPreferred) {
                                applyQualityPreferenceFromService(true, "hvs_lock_user");
                            } else {
                                HvsSmartAudioUiHooks.refreshUi();
                            }
                            notifyHvsQualityLocked("pref");
                            notifyQualityPresenter(chain.getThisObject(), true);
                            return null;
                        }
                        boolean viaService = HvsSmartAudioEarbudQuality.send(mac, preferred);
                        if (!viaService) onUserQualityPreference(preferred);
                        notifyQualityPresenter(chain.getThisObject(), preferred);
                        return null;
                    });
        }
        log("stage=smart_audio_quality event=installed smart_hd_in_quality=" + describe(smartHdInQuality)
                + " hide_other_phone=" + describe(hideOnOtherPhone)
                + " smart_hd_j5=" + describe(smartHdJ5)
                + " h3=" + describe(h3) + " query=" + describe(qg) + " set=" + describe(oa));
    }

    private static final Map<Object, Long> lastSmartHdInjectAtByGroup =
            Collections.synchronizedMap(new WeakHashMap<>());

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
            synchronized (lastSmartHdInjectAtByGroup) {
                Long prev = lastSmartHdInjectAtByGroup.get(groupObj);
                if (prev != null && now - prev < 1500L) return;
                lastSmartHdInjectAtByGroup.put(groupObj, now);
            }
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
        bundle.putBoolean("is_dual_connect_mutual_exclusion", true);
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
                Method initMethod = smartHdInitMethod;
                if (initMethod == null || !initMethod.getDeclaringClass().isInstance(smart)) {
                    initMethod = resolveUniqueInstanceMethod(
                            smart.getClass(), void.class, Bundle.class, "j5");
                }
                if (initMethod != null) {
                    initMethod.setAccessible(true);
                    initMethod.invoke(smart, buildSmartHdBundle(section, args));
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
            Field gate = findUniqueFieldOfType(view.getClass(), AtomicInteger.class);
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

    private static Field findUniqueFieldOfType(Class<?> cls, Class<?> type) {
        // 只看实例字段，并优先取最具体声明类：View 等超类里有静态 AtomicInteger，
        // 不能被算进来（否则真实设备上会误报 field_type_ambiguous，极昼D）。
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            List<Field> matches = new ArrayList<>();
            for (Field field : c.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers())) continue;
                if (field.getType() == type) matches.add(field);
            }
            if (matches.size() == 1) return matches.get(0);
            if (matches.size() > 1) {
                log("stage=smart_audio_quality event=field_type_ambiguous class="
                        + cls.getName() + " type=" + type.getSimpleName() + " n=" + matches.size());
                return null;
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
            List<Method> methods = new ArrayList<>();
            List<Object> targets = new ArrayList<>();
            for (Class<?> c = repo.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
                for (Field field : c.getDeclaredFields()) {
                    if (Modifier.isStatic(field.getModifiers()) || field.getType().isPrimitive()) continue;
                    field.setAccessible(true);
                    Object presenter = field.get(repo);
                    if (presenter == null) continue;
                    Method h3 = findMethodByParams(presenter.getClass(), void.class,
                            boolean.class, boolean.class, boolean.class);
                    if (h3 == null) continue;
                    methods.add(h3);
                    targets.add(presenter);
                }
            }
            if (methods.size() != 1) {
                log("stage=smart_audio_quality event=notify_presenter_skip matches="
                        + methods.size());
                return;
            }
            Method h3 = methods.get(0);
            h3.setAccessible(true);
            h3.invoke(targets.get(0), true, true, preferred);
        } catch (Throwable error) {
            log("stage=smart_audio_quality event=notify_presenter_failed error=" + error);
        }
    }

    /** 原厂 Y0 关闭双连接后刷新已存在的 DualConnectSwitchCard 开关显示（极昼D）。 */
    static void refreshDualConnectCard(boolean checked) {
        Object card = dualConnectCardRef != null ? dualConnectCardRef.get() : null;
        if (card == null) return;
        try {
            Method set = findMethodDeep(card.getClass(), "setSwitchCheck", boolean.class);
            if (set == null) return;
            set.setAccessible(true);
            set.invoke(card, checked);
            log("stage=smart_audio_quality event=dual_card_refresh checked=" + checked);
        } catch (Throwable error) {
            log("stage=smart_audio_quality event=dual_card_refresh_failed error=" + error);
        }
    }
    /**
     * 把当前质量偏好写回原厂 HdThirdPartyService 的 HdStatusBean 缓存（调用原厂 np.g$a.c，
     * 与原厂 MBB 回包走同一路径），保证 HVS 自动切声音质量优先后，
     * DualConnectSwitchCard.V() 能读到 QUALITY_FIRST 并进入原厂互斥确认框（极昼D）。
     */
    static void publishSmartHdCache(String mac, boolean preferred) {
        if (mac == null || hdServiceEnumClass == null) return;
        try {
            Object service = hdServiceInstance;
            if (service == null) service = resolveHdService();
            if (service == null) return;
            @SuppressWarnings({"unchecked", "rawtypes"})
            Object value = Enum.valueOf((Class<? extends Enum>) hdServiceEnumClass,
                    preferred ? "QUALITY_FIRST" : "CONNECT_FIRST");
            Object callback = null;
            Method publish = null;
            String callbackField = "";
            int candidates = 0;
            for (Class<?> c = service.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
                for (Field field : c.getDeclaredFields()) {
                    if (Modifier.isStatic(field.getModifiers())) continue;
                    field.setAccessible(true);
                    Object helper = field.get(service);
                    if (helper == null) continue;
                    // 只接受原厂服务的内部回调类（np.g$a.c）：它直接写 HdStatusBean 缓存；
                    // np.b.d(String, e) 是再发一条 MBB changeHdSwitch 命令，绝不能误选（极昼D）。
                    if (helper.getClass().getEnclosingClass() != service.getClass()) continue;
                    Method method = findPublishMethod(helper.getClass(), hdServiceEnumClass);
                    if (method == null) continue;
                    candidates++;
                    callback = helper;
                    publish = method;
                    callbackField = c.getSimpleName() + "." + field.getName();
                }
            }
            if (candidates != 1 || callback == null || publish == null) {
                log("stage=smart_audio_quality event=service_cache_publish_failed reason="
                        + (candidates == 0 ? "no_inner_callback" : "ambiguous_inner_callback")
                        + " n=" + candidates + " addr=" + mac);
                return;
            }
            publish.setAccessible(true);
            publish.invoke(callback, mac, value);
            log("stage=smart_audio_quality event=service_cache_publish preferred="
                    + preferred + " addr=" + mac + " helper=" + callback.getClass().getName()
                    + " field=" + callbackField);
        } catch (Throwable error) {
            log("stage=smart_audio_quality event=service_cache_publish_failed error=" + error);
        }
    }
    private static void onUserQualityPreference(boolean preferred) {
        qualityPreferred = preferred;
        Context context = currentContext();
        if (context != null) prefs(context).edit().putBoolean(KEY_QUALITY_PREF, preferred).apply();
        send(new Intent(ACTION_QUALITY_SET).putExtra(EXTRA_QUALITY_PREFERRED, preferred));
        HvsSmartAudioUiHooks.refreshUi();
        log("stage=smart_audio_quality event=user_set preferred=" + preferred);
    }

    private static void applyQualityPreferenceFromService(boolean preferred, String source) {
        boolean changed = qualityPreferred != preferred;
        qualityPreferred = preferred;
        Context context = currentContext();
        if (context != null) prefs(context).edit().putBoolean(KEY_QUALITY_PREF, preferred).apply();
        if (changed) send(new Intent(ACTION_QUALITY_SET).putExtra(EXTRA_QUALITY_PREFERRED, preferred));
        HvsSmartAudioUiHooks.refreshUi();
        log("stage=smart_audio_quality event=applied preferred=" + preferred
                + " src=" + source + " changed=" + changed);
    }

    /**
     * 通过原厂 SmartHd 服务 g(String, e) 下发偏好；会同时触发原厂 MBB 发送和
     * np.g 的 HdSwitch 缓存更新，供 SmartHdView/DualConnectSwitchCard 互斥判断使用（极昼D）。
     */
    static boolean setViaSmartHdService(String mac, boolean preferred) {
        if (mac == null || mac.isEmpty()) return false;
        try {
            Method set = hdServiceSetMethod;
            Class<?> enumClass = hdServiceEnumClass;
            if (set == null || enumClass == null) return false;
            Object service = hdServiceInstance;
            if (service == null) service = resolveHdService();
            if (service == null) return false;
            @SuppressWarnings({"unchecked", "rawtypes"})
            Object value = Enum.valueOf((Class<? extends Enum>) enumClass,
                    preferred ? "QUALITY_FIRST" : "CONNECT_FIRST");
            set.setAccessible(true);
            set.invoke(service, mac, value);
            log("stage=smart_audio_quality event=earbud_set_sent preferred=" + preferred
                    + " value=" + (preferred ? 1 : 0) + " addr=" + mac + " via=SmartHdService");
            return true;
        } catch (Throwable error) {
            log("stage=smart_audio_quality event=earbud_set_service_failed preferred=" + preferred
                    + " addr=" + mac + " error=" + error);
            return false;
        }
    }

    private static volatile long lastHvsLockToastAt;

    private static void notifyHvsQualityLocked(String source) {
        long now = SystemClock.elapsedRealtime();
        if (now - lastHvsLockToastAt < 2000L) return;
        lastHvsLockToastAt = now;
        Runnable toast = () -> {
            try {
                Context context = currentContext();
                if (context != null) {
                    Toast.makeText(context, "高清空间音频开启期间需保持声音质量优先",
                            Toast.LENGTH_SHORT).show();
                }
            } catch (Throwable error) {
                log("stage=smart_audio_quality event=lock_toast_failed error=" + error);
            }
        };
        Handler handler = mainHandler;
        if (handler != null) handler.post(toast);
        else toast.run();
        log("stage=smart_audio_quality event=lock_toast src=" + source);
    }

    private static String currentCardMac(Object card) {
        try {
            Method mac = findMethodDeep(card.getClass(), "getCurrentDeviceMac");
            if (mac != null) {
                mac.setAccessible(true);
                Object value = mac.invoke(card);
                if (value instanceof String) {
                    String normalized = normalizeMac((String) value);
                    if (normalized != null) return normalized;
                }
            }
        } catch (Throwable ignored) {
        }
        return currentSmartAudioMac();
    }

    private static boolean isDualConnectChecked(Object card) {
        if (!(card instanceof View)) return false;
        try {
            View view = (View) card;
            int id = view.getResources().getIdentifier(
                    "sw_dual_connect", "id", view.getContext().getPackageName());
            View sw = id != 0 ? view.findViewById(id) : null;
            Method getChecked = sw != null
                    ? findMethodDeep(sw.getClass(), "getCheckedState") : null;
            if (getChecked != null) {
                getChecked.setAccessible(true);
                Object value = getChecked.invoke(sw);
                if (value instanceof Boolean) return (Boolean) value;
            }
        } catch (Throwable error) {
            log("stage=smart_audio_quality event=dual_checked_read_failed error=" + error);
        }
        // 读不到状态时按“当前关闭”处理，优先阻止 HVS 期间误开启。
        return false;
    }

    private static Object resolveHdService() {
        try {
            Method get = hdRouterGetMethod;
            Class<?> contract = hdServiceContractClass;
            if (get == null || contract == null) return null;
            get.setAccessible(true);
            Object service = get.invoke(null, contract, "/smarthdmodule/service/HdThirdPartyService");
            if (service != null) hdServiceInstance = service;
            return service;
        } catch (Throwable error) {
            log("stage=smart_audio_quality event=service_resolve_failed error=" + error);
            return null;
        }
    }

    private static Class<?> findServiceContract(Class<?> serviceClass, Method serviceSet) {
        ArrayDeque<Class<?>> queue = new ArrayDeque<>();
        HashSet<Class<?>> seen = new HashSet<>();
        for (Class<?> c = serviceClass; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Class<?> itf : c.getInterfaces()) queue.add(itf);
        }
        while (!queue.isEmpty()) {
            Class<?> itf = queue.poll();
            if (!seen.add(itf)) continue;
            try {
                Method m = itf.getDeclaredMethod(serviceSet.getName(), serviceSet.getParameterTypes());
                if (m.getReturnType() == void.class) return itf;
            } catch (NoSuchMethodException ignored) {
            }
            for (Class<?> parent : itf.getInterfaces()) queue.add(parent);
        }
        return null;
    }

    /**
     * Resolves an obfuscated single-parameter instance method by preferred name first, then by
     * unique non-static/non-synthetic signature on the declared class (walking superclasses if not
     * declared directly), and finally falling back to a unique non-static synthetic non-bridge
     * method (e.g. desugared lambda bodies like SmartAudio v2.0.8.343 SoundPreferenceView.y1
     * which carries ACC_SYNTHETIC | ACC_PRIVATE).
     */
    static Method resolveUniqueInstanceMethod(Class<?> cls, Class<?> returnType,
            Class<?> paramType, String preferredName) {
        if (cls == null || returnType == null || paramType == null) return null;
        if (preferredName != null && !preferredName.isEmpty()) {
            for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
                try {
                    Method exact = c.getDeclaredMethod(preferredName, paramType);
                    if (!Modifier.isStatic(exact.getModifiers())
                            && exact.getReturnType() == returnType) {
                        return exact;
                    }
                } catch (NoSuchMethodException ignored) {
                }
            }
        }
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            List<Method> matches = new ArrayList<>();
            for (Method m : c.getDeclaredMethods()) {
                if (Modifier.isStatic(m.getModifiers()) || m.isSynthetic() || m.isBridge()) {
                    continue;
                }
                if (m.getReturnType() != returnType) continue;
                Class<?>[] ps = m.getParameterTypes();
                if (ps.length == 1 && ps[0] == paramType) matches.add(m);
            }
            if (matches.size() == 1) return matches.get(0);
            if (matches.size() > 1) return null;
        }
        // Fallback: allow a unique non-static synthetic non-bridge method (desugared lambda body).
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            List<Method> matches = new ArrayList<>();
            for (Method m : c.getDeclaredMethods()) {
                if (Modifier.isStatic(m.getModifiers()) || !m.isSynthetic() || m.isBridge()) {
                    continue;
                }
                if (m.getReturnType() != returnType) continue;
                Class<?>[] ps = m.getParameterTypes();
                if (ps.length == 1 && ps[0] == paramType) matches.add(m);
            }
            if (matches.size() == 1) return matches.get(0);
            if (matches.size() > 1) return null;
        }
        return null;
    }

    private static Method findUniqueVoid3Method(String className, Method primary, ClassLoader loader) {
        try {
            Class<?> sh = loader.loadClass(className);
            List<Method> matches = new ArrayList<>();
            for (Method m : sh.getDeclaredMethods()) {
                if (m.getReturnType() != void.class) continue;
                if (primary != null && m.equals(primary)) continue;
                Class<?>[] ps = m.getParameterTypes();
                if (ps.length == 3 && ps[0] == int.class && ps[1] == boolean.class
                        && ps[2] == int.class) {
                    matches.add(m);
                }
            }
            if (matches.size() == 1) return matches.get(0);
            if (matches.size() > 1) {
                log("stage=smart_audio_quality event=state3_legacy_ambiguous n=" + matches.size());
            }
        } catch (Throwable error) {
            log("stage=smart_audio_quality event=state3_legacy_failed error=" + error);
        }
        return null;
    }

    private static Method findPublishMethod(Class<?> helperClass, Class<?> enumClass) {
        if (helperClass == null || enumClass == null) return null;
        List<Method> matches = new ArrayList<>();
        for (Class<?> c = helperClass; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (m.getReturnType() != void.class) continue;
                Class<?>[] ps = m.getParameterTypes();
                if (ps.length == 2 && ps[0] == String.class && ps[1] == enumClass) {
                    matches.add(m);
                }
            }
        }
        if (matches.size() == 1) return matches.get(0);
        if (matches.size() > 1) {
            Method named = null;
            int namedCount = 0;
            for (Method m : matches) {
                if ("c".equals(m.getName())) {
                    named = m;
                    namedCount++;
                }
            }
            if (namedCount == 1) return named;
        }
        return null;
    }

    private static boolean hasEnumConstant(Class<?> enumClass, String name) {
        if (enumClass == null || name == null) return false;
        try {
            @SuppressWarnings({"unchecked", "rawtypes"})
            Enum value = Enum.valueOf((Class<? extends Enum>) enumClass, name);
            return value != null;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean isQualityFirstEnum(Object value) {
        if (value == null) return false;
        try {
            Method getValue = value.getClass().getMethod("getValue");
            Object v = getValue.invoke(value);
            if (v instanceof Integer) return ((Integer) v) == 1;
        } catch (Throwable ignored) {
        }
        return value instanceof Enum && ((Enum<?>) value).name().contains("QUALITY");
    }


}
