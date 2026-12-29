// 作者：LostMyMind
package io.github.wxxsfxyzm.codecinjector.l2hc;

import android.app.BroadcastOptions;
import android.bluetooth.BluetoothCodecConfig;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import io.github.libxposed.api.XposedInterface;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;

/**
 * 开发者选项里的「L2HC 播放质量」，与其它 codec 的质量项并列。选择通过广播
 * 传到蓝牙进程，只改编码器码率；绝不重协商 codec。与其它 codec 的设置一样，
 * 每次连接都恢复为自适应。
 */
final class L2hcSettingsQualityBridge {
    static final String ACTION_SET = "io.github.wxxsfxyzm.codecinjector.action.L2HC_QUALITY_SET";
    static final String ACTION_QUERY = "io.github.wxxsfxyzm.codecinjector.action.L2HC_QUALITY_QUERY";
    static final String ACTION_STATE = "io.github.wxxsfxyzm.codecinjector.action.L2HC_QUALITY_STATE";
    static final String EXTRA_MODE = "mode";
    // 蓝牙进程发来的显示档位表：扁平 [role, kbps, role, kbps, ...]。
    static final String EXTRA_LADDER = "ladder";
    // role 与 native 的 DisplayRole 对齐。
    private static final int ROLE_ADAPTIVE = 0;
    private static final int ROLE_CONNECTION = 1;
    private static final int ROLE_BALANCED = 2;
    private static final int ROLE_QUALITY = 3;
    private static final int ROLE_OVERCLOCK = 4;
    private static final String TAG = "CodecInjectorSettings";
    private static final String KEY = "bluetooth_a2dp_l2hc_bitrate_mode";
    private static final String LDAC_KEY = "bluetooth_select_a2dp_ldac_playback_quality";
    private static final String LDAC_KEY_AOSP = "bluetooth_a2dp_ldac_playback_quality";
    private static final String SSC_KEY = "bluetooth_a2dp_ssc_bitrate_mode";
    private static final String CATEGORY_KEY = "debug_networking_category";
    private static final String CODEC_CONTROLLER =
            "com.android.settings.development.BluetoothAudioCodecPreferenceController";
    private static final String CONTROLLER_BASE =
            "com.android.settings.development.AbstractBluetoothA2dpPreferenceController";
    private static final String EXTENSIBLE_CODEC_CONTROLLER =
            "com.android.settings.development.bluetooth.BluetoothCodecListPreferenceController";
    private static final String DROPDOWN =
            "com.android.settingslib.miuisettings.preference.miuix.DropDownPreference";
    private static final String LIST_PREFERENCE = "androidx.preference.ListPreference";

    private static Object preference;
    private static int mode;
    private static boolean l2hc;
    private static boolean receiverRegistered;
    // 从蓝牙进程收到的显示档位表：[role, kbps] 对；为空时只显示兜底文案。
    private static int[] displayPairs = new int[0];

    private L2hcSettingsQualityBridge() {
    }

    static void install(XposedInterface xposed, ClassLoader loader) throws ReflectiveOperationException {
        try {
            installHyperOs(xposed, loader);
        } catch (ClassNotFoundException ignored) {
            installExtensible(xposed, loader);
        }
    }

    private static void installHyperOs(XposedInterface xposed, ClassLoader loader)
            throws ReflectiveOperationException {
        Class<?> controllerClass = Class.forName(CODEC_CONTROLLER, false, loader);
        Class<?> baseClass = Class.forName(CONTROLLER_BASE, false, loader);
        Class<?> screenClass = Class.forName("androidx.preference.PreferenceScreen", false, loader);
        Method display = baseClass.getDeclaredMethod("displayPreference", screenClass);
        Method currentIndex = controllerClass.getDeclaredMethod(
                "getCurrentA2dpSettingIndex", BluetoothCodecConfig.class);
        xposed.hook(display).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object result = chain.proceed();
                    if (controllerClass.isInstance(chain.getThisObject())) {
                        schedule(chain.getArg(0), loader, 0);
                    }
                    return result;
                });
        xposed.hook(currentIndex).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object result = chain.proceed();
                    BluetoothCodecConfig config = (BluetoothCodecConfig) chain.getArg(0);
                    l2hc = L2hcFeature.CODEC.matches(config);
                    refresh();
                    return result;
                });
        Log.w(TAG, "stage=l2hc_settings_quality event=installed mode=hyperos");
    }

    /**
     * OriginOS 7 / Android 15-17 Developer Options uses BluetoothCodecListPreferenceController
     * with standard androidx.preference.ListPreference widgets instead of MIUI's DropDownPreference.
     */
    private static void installExtensible(XposedInterface xposed, ClassLoader loader)
            throws ReflectiveOperationException {
        Class<?> controllerClass = Class.forName(EXTENSIBLE_CODEC_CONTROLLER, false, loader);
        Class<?> screenClass = Class.forName("androidx.preference.PreferenceScreen", false, loader);
        Class<?> prefClass = Class.forName("androidx.preference.Preference", false, loader);
        Method display = controllerClass.getDeclaredMethod("displayPreference", screenClass);
        Method updateState = controllerClass.getDeclaredMethod("updateState", prefClass);
        Method getCurrentConfig = controllerClass.getDeclaredMethod("getCurrentCodecConfig");
        getCurrentConfig.setAccessible(true);
        xposed.hook(display).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object result = chain.proceed();
                    schedule(chain.getArg(0), loader, 0);
                    return result;
                });
        xposed.hook(updateState).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object result = chain.proceed();
                    try {
                        BluetoothCodecConfig config =
                                (BluetoothCodecConfig) getCurrentConfig.invoke(chain.getThisObject());
                        l2hc = L2hcFeature.CODEC.matches(config);
                        refresh();
                    } catch (Throwable error) {
                        Log.w(TAG, "stage=l2hc_settings_quality event=update_state_error error="
                                + error);
                    }
                    return result;
                });
        Log.w(TAG, "stage=l2hc_settings_quality event=installed mode=extensible");
    }

    private static void schedule(Object screen, ClassLoader loader, int attempt) {
        // 首次立即尝试，不等待 SSC bridge，也不依赖 feature 注册顺序；
        // 只有 LDAC/分组尚未挂载时才在后续 loop 重试（极昼D）。
        Handler handler = new Handler(Looper.getMainLooper());
        Runnable task = () -> {
            try {
                ensure(screen, loader, 3);
            } catch (Throwable error) {
                if (attempt < 5) schedule(screen, loader, attempt + 1);
                else Log.e(TAG, "stage=l2hc_settings_quality event=insert_failed attempts=6 error=" + error);
            }
        };
        if (attempt == 0) handler.post(task);
        else handler.postDelayed(task, 50L);
    }

    private static void ensure(Object screen, ClassLoader loader, int sscFollowUps)
            throws ReflectiveOperationException {
        Method find = screen.getClass().getMethod("findPreference", CharSequence.class);
        Object existing = find.invoke(screen, KEY);
        Context context = (Context) screen.getClass().getMethod("getContext").invoke(screen);
        registerReceiver(context);

        // SSC bridge 首次插入时会把分组内所有兄弟项（包括本项）重排为 i*2，并把自身
        // 放在 LDAC 的 +1；如果本项先插入，会被它挤到分组末尾；如果本项后插入，
        // 直接取 LDAC+2 又会和下一个原兄弟项同 order。因此这里统一重排整个分组：
        // 保持其它项相对顺序不变，把本项严格放在 SSC（缺失时 LDAC）之后（极昼D）。
        Object ldac = find.invoke(screen, LDAC_KEY);
        if (ldac == null) ldac = find.invoke(screen, LDAC_KEY_AOSP);
        Object group = null;
        if (ldac != null) {
            try {
                group = ldac.getClass().getMethod("getParent").invoke(ldac);
            } catch (Throwable ignored) {
            }
        }
        if (group == null) group = find.invoke(screen, CATEGORY_KEY);
        if (ldac == null || group == null) {
            throw new IllegalStateException("ldac_or_category_missing ldac="
                    + (ldac != null) + " group=" + (group != null));
        }
        Object ssc = find.invoke(screen, SSC_KEY);

        Object target = existing;
        boolean created = false;
        if (target == null) {
            Class<?> widgetClass;
            boolean isDialogList = false;
            try {
                widgetClass = Class.forName(DROPDOWN, false, loader);
            } catch (ClassNotFoundException ignored) {
                widgetClass = Class.forName(LIST_PREFERENCE, false, loader);
                isDialogList = true;
            }
            target = widgetClass.getConstructor(Context.class).newInstance(context);
            Class<?> c = target.getClass();
            c.getMethod("setKey", String.class).invoke(target, KEY);
            c.getMethod("setTitle", CharSequence.class).invoke(target, "蓝牙音频 L2HC 编解码器：播放质量");
            if (isDialogList) {
                try {
                    c.getMethod("setDialogTitle", CharSequence.class)
                            .invoke(target, "蓝牙音频 L2HC 编解码器：播放质量");
                } catch (Throwable ignored) {
                }
            }
            c.getMethod("setPersistent", boolean.class).invoke(target, false);
            c.getMethod("setEntryValues", CharSequence[].class)
                    .invoke(target, (Object) new CharSequence[] {"0", "1", "2", "3", "4"});
            Class<?> preferenceClass = Class.forName("androidx.preference.Preference", false, loader);
            group.getClass().getMethod("addPreference", preferenceClass).invoke(group, target);
            created = true;
        }

        int order = placeAfter(group, target, ssc, ldac);
        bind(target, loader);
        Log.w(TAG, "stage=l2hc_settings_quality event=" + (created ? "inserted" : "reanchored")
                + " order=" + order + " anchor=" + (ssc != null ? "ssc" : "ldac"));
        if (ssc == null && sscFollowUps > 0) {
            // SSC bridge 可能在本次 ensure 之后才插入并重排分组；稍后重锚自愈。
            scheduleReanchor(screen, loader, sscFollowUps - 1);
        }
    }

    private static void scheduleReanchor(Object screen, ClassLoader loader, int remaining) {
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            try {
                ensure(screen, loader, remaining);
            } catch (Throwable error) {
                Log.w(TAG, "stage=l2hc_settings_quality event=reanchor_failed error=" + error);
            }
        }, 120L);
    }

    private static int placeAfter(Object group, Object target, Object ssc, Object ldac)
            throws ReflectiveOperationException {
        Class<?> groupClass = group.getClass();
        int count = ((Number) groupClass.getMethod("getPreferenceCount").invoke(group)).intValue();
        Method getPreference = groupClass.getMethod("getPreference", int.class);
        List<Object> siblings = new ArrayList<>(count);
        boolean sscPresent = false;
        boolean ldacPresent = false;
        for (int i = 0; i < count; ++i) {
            Object child = getPreference.invoke(group, i);
            if (child == target) continue;
            siblings.add(child);
            if (ssc != null && child == ssc) sscPresent = true;
            if (child == ldac) ldacPresent = true;
        }
        Object anchor = sscPresent ? ssc : (ldacPresent ? ldac : null);
        if (anchor == null) throw new IllegalStateException("anchor_missing");
        siblings.sort((a, b) -> {
            try {
                int oa = ((Number) a.getClass().getMethod("getOrder").invoke(a)).intValue();
                int ob = ((Number) b.getClass().getMethod("getOrder").invoke(b)).intValue();
                return Integer.compare(oa, ob);
            } catch (ReflectiveOperationException error) {
                throw new IllegalStateException(error);
            }
        });
        int cursor = 0;
        int targetOrder = -1;
        for (Object child : siblings) {
            setOrder(child, cursor);
            if (child == anchor) {
                targetOrder = cursor + 1;
                setOrder(target, targetOrder);
            }
            cursor += 2;
        }
        if (targetOrder < 0) throw new IllegalStateException("anchor_order_missing");
        return targetOrder;
    }

    private static void setOrder(Object preference, int order) throws ReflectiveOperationException {
        preference.getClass().getMethod("setOrder", int.class).invoke(preference, order);
    }

    private static void bind(Object target, ClassLoader loader) throws ReflectiveOperationException {
        Class<?> listenerClass = Class.forName(
                "androidx.preference.Preference$OnPreferenceChangeListener", false, loader);
        Object listener = Proxy.newProxyInstance(loader, new Class<?>[] {listenerClass},
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "onPreferenceChange":
                            if (!l2hc) return false;
                            int selected = Integer.parseInt(String.valueOf(args[1]));
                            send(target, new Intent(ACTION_SET).putExtra(EXTRA_MODE, selected));
                            mode = selected;
                            refresh();
                            return true;
                        case "hashCode":
                            return System.identityHashCode(proxy);
                        case "equals":
                            return proxy == args[0];
                        case "toString":
                            return "L2hcQualityListener";
                        default:
                            return null;
                    }
                });
        target.getClass().getMethod("setOnPreferenceChangeListener", listenerClass)
                .invoke(target, listener);
        preference = target;
        refresh();
        send(target, new Intent(ACTION_QUERY));
    }

    private static void registerReceiver(Context context) {
        if (receiverRegistered) return;
        receiverRegistered = true;
        context.getApplicationContext().registerReceiver(new BroadcastReceiver() {
            @Override public void onReceive(Context ctx, Intent intent) {
                if (!"com.android.bluetooth".equals(getSentFromPackage())) return;
                mode = intent.getIntExtra(EXTRA_MODE, 0);
                int[] received = intent.getIntArrayExtra(EXTRA_LADDER);
                if (received != null) displayPairs = received;
                refresh();
            }
        }, new IntentFilter(ACTION_STATE), "android.permission.BLUETOOTH_CONNECT",
                new Handler(Looper.getMainLooper()), Context.RECEIVER_EXPORTED);
    }

    private static void send(Object target, Intent intent) throws ReflectiveOperationException {
        Context context = (Context) target.getClass().getMethod("getContext").invoke(target);
        BroadcastOptions options = BroadcastOptions.makeBasic();
        options.setShareIdentityEnabled(true);
        context.sendBroadcast(intent.setPackage("com.android.bluetooth"), null, options.toBundle());
    }

    private static String roleLabel(int role, int kbps) {
        String name;
        switch (role) {
            case ROLE_CONNECTION: name = "偏重连接质量"; break;
            case ROLE_BALANCED: name = "兼顾音频和连接质量"; break;
            case ROLE_QUALITY: name = "偏重音频质量"; break;
            case ROLE_OVERCLOCK: name = "超频档位"; break;
            case ROLE_ADAPTIVE:
            default:
                return "尽可能提供更佳音质（自适应" +
                        (kbps > 0 ? " " + kbps + " kbps" : "比特率") + "）";
        }
        return name + "（" + kbps + " kbps）";
    }

    private static CharSequence[] entries() {
        // 显示表来自蓝牙进程：[role, kbps] 对，已按码率升序去重。
        // 渲染规则：
        //   耳机声明的最低档=偏重连接质量、最高档=偏重音频质量、中间=兼顾；
        //   声明档只有一档时按连接质量、两档时无「兼顾」；
        //   320/640/960 中耳机未声明的补成「超频档位」——用户选它就真跑该值
        //   （main 已验证 640/960 能打通，960 不稳，风险由用户承担）。
        // 还没起流（表为空）时只显示一个自适应兜底，避免空下拉。
        int pairs = displayPairs.length / 2;
        if (pairs == 0) {
            return new CharSequence[]{"尽可能提供更佳音质（自适应比特率）"};
        }
        CharSequence[] out = new CharSequence[pairs];
        for (int i = 0; i < pairs; ++i) {
            out[i] = roleLabel(displayPairs[i * 2], displayPairs[i * 2 + 1]);
        }
        return out;
    }

    private static void refresh() {
        Object target = preference;
        if (target == null) return;
        try {
            Class<?> c = target.getClass();
            CharSequence[] entries = entries();
            // 档位数随耳机变化，entryValues 必须同步生成 0..N-1；
            // 固定 5 个会让选中值与实际档位错配。
            CharSequence[] values = new CharSequence[entries.length];
            for (int i = 0; i < entries.length; ++i) values[i] = Integer.toString(i);
            c.getMethod("setEntryValues", CharSequence[].class).invoke(target, (Object) values);
            c.getMethod("setEntries", CharSequence[].class).invoke(target, (Object) entries);
            c.getMethod("setEnabled", boolean.class).invoke(target, l2hc);
            int safeMode = mode >= 0 && mode < entries.length ? mode : 0;
            c.getMethod("setValue", String.class).invoke(target, Integer.toString(safeMode));
            c.getMethod("setSummary", CharSequence.class)
                    .invoke(target, l2hc ? entries[safeMode] : "仅在使用 L2HC 时可用");
        } catch (ReflectiveOperationException error) {
            Log.e(TAG, "stage=l2hc_settings_quality event=refresh_failed error=" + error);
        }
    }
}
