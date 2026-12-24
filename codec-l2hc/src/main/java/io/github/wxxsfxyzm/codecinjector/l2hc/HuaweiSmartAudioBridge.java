// 作者：极昼D
package io.github.wxxsfxyzm.codecinjector.l2hc;

import android.app.ActivityThread;
import android.app.BroadcastOptions;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.View;
import io.github.libxposed.api.XposedInterface;
import io.github.wxxsfxyzm.codecinjector.core.Prefs;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.luckypray.dexkit.DexKitBridge;
import org.luckypray.dexkit.query.FindMethod;
import org.luckypray.dexkit.query.matchers.MethodMatcher;
import org.luckypray.dexkit.result.MethodData;
import org.luckypray.dexkit.result.MethodDataList;

/**
 * 华为智慧音频（com.huawei.smartaudio）跨版本桥接（极昼D）。
 *
 * <p>目标 App 的核心业务仍在 Java dex 中，但关键入口是混淆/易变的类名。这里沿用上游
 * BudsSettingsBridge 的 DexKit 符号解析方式：按日志字符串、参数与返回类型定位目标方法，
 * 不依赖类名/方法名硬编码；找不到时记录 lookup_failed 并跳过，不影响 App 其它功能。</p>
 *
 * <p>SmartAudio 进程内只负责 UI 放行与状态同步；真正的 L2HC 码率档位和 HVS 1.5/MBB 渲染
 * 在蓝牙进程的 CodecInjector native 里。两者通过显式广播 IPC（无权限 receiver +
 * getSentFromPackage 校验），避免在 SmartAudio 进程加载 libcodecinjector.so。</p>
 */
public final class HuaweiSmartAudioBridge {
    private HuaweiSmartAudioBridge() {
    }

    public static final String PACKAGE = "com.huawei.smartaudio";
    public static final String BT_PACKAGE = "com.android.bluetooth";
    private static final String ACTION_PREFIX = "io.github.wxxsfxyzm.codecinjector.action.";
    public static final String ACTION_QUERY = ACTION_PREFIX + "SMART_AUDIO_QUERY";
    public static final String ACTION_QUALITY_SET = ACTION_PREFIX + "SMART_AUDIO_QUALITY_SET";
    public static final String ACTION_SPATIAL_SET = ACTION_PREFIX + "SMART_AUDIO_SPATIAL_SET";
    public static final String ACTION_ROOM_SET = ACTION_PREFIX + "SMART_AUDIO_ROOM_SET";
    public static final String ACTION_STATE = ACTION_PREFIX + "SMART_AUDIO_STATE";
    // SmartAudio 进程存活心跳（附带其 SPP 数据通道是否就绪）与代理转发的 IMU 四元数（极昼D）。
    public static final String ACTION_SPP_HEARTBEAT = ACTION_PREFIX + "SMART_AUDIO_SPP_HEARTBEAT";
    public static final String ACTION_IMU = ACTION_PREFIX + "SMART_AUDIO_IMU";
    // 蓝牙进程通知 SmartAudio 桥接：L2HC 编码流（HVS 会话）开始/停止（极昼D）。
    public static final String ACTION_HVS_STREAM = ACTION_PREFIX + "SMART_AUDIO_HVS_STREAM";
    // SmartAudio 桥接通知蓝牙进程：发送 Hiecho AudioMgmt 场景（17=空间低延迟，0=恢复）（极昼D）。
    public static final String ACTION_HIECHO_SCENE = ACTION_PREFIX + "HIECHO_AUDIO_SCENE";
    public static final String EXTRA_HIECHO_SCENE = "hiecho_scene";
    public static final String ACTION_HVS_RECENTER = ACTION_PREFIX + "HVS_RECENTER";
    public static final String EXTRA_SPP_READY = "spp_ready";
    public static final String EXTRA_HVS_STREAM_ACTIVE = "hvs_stream_active";
    public static final String EXTRA_IMU_W = "imu_w";
    public static final String EXTRA_IMU_X = "imu_x";
    public static final String EXTRA_IMU_Y = "imu_y";
    public static final String EXTRA_IMU_Z = "imu_z";

    public static final String EXTRA_QUALITY_PREFERRED = "quality_preferred";
    public static final String EXTRA_QUALITY_MODE = "quality_mode";
    public static final String EXTRA_HVS_ENABLED = "hvs_enabled";
    public static final String EXTRA_HVS_MODE = "hvs_mode";
    public static final String EXTRA_SPATIAL_MODE = "spatial_mode";
    public static final String EXTRA_SPATIAL_ROOM = "spatial_room";
    // HVS fail-closed 故障码：0=正常，1=LIB_UNAVAILABLE，2=ASSET_MISSING，3=ROOM_SIZE_BAD，4=SETPARA_FAILED，5=INIT_FAILED（极昼D）。
    public static final String EXTRA_HVS_FAULT = "hvs_fault";

    private static final String TAG = "CodecInjectorSmartAudio";
    private static final String PREFS = "codecinjector_smart_audio";
    private static final String KEY_QUALITY_PREF = "quality_preferred";
    private static final String KEY_SPATIAL_MODE = "spatial_mode";
    private static final String KEY_SPATIAL_ROOM = "spatial_room";
    private static final String KEY_HVS_FAULT = "hvs_fault";
    private static final String KEY_HVS_FAULT_NOTIFIED = "hvs_fault_notified";
    private static final String NOTIFY_CHANNEL_ID = "codecinjector_hvs_fault";
    private static final int NOTIFY_ID = 0x48565301;

    private static volatile boolean qualityPreferred = true;
    private static volatile int spatialMode;   // 0=OFF, 1=FOLLOW, 2=FIXED
    private static volatile int spatialRoom;
    // 蓝牙进程上报的 HVS 故障码与一次性通知状态（极昼D）。
    private static volatile int hvsFault;
    private static volatile int notifiedHvsFault;
    private static volatile boolean pendingHvsFaultNotify;
    // 部分耳机开启独立空间音频时会与 L2HC 互斥并回落到 AAC；
    // 本 ROM 上 AAC→L2HC 原地重配置失败时，可能把 A2DP 移出音频策略、造成扬声器出声。
    // 因此在开启高清空间音频（或调整模式/声场）时，需要额外关闭耳机侧独立空间音频开关。
    private static volatile boolean pendingIndependentOff;
    private static int confirmedSpatialMode = -1;
    private static int confirmedSpatialRoom = -1;
    private static volatile Context appContext;
    private static volatile Handler mainHandler;
    private static volatile boolean receiverRegistered;
    private static volatile WeakReference<Object> qualityViewRef;
    private static volatile WeakReference<Object> smartHdViewRef;
    private static volatile WeakReference<Object> spatialWidgetRef;
    private static volatile boolean spatialAbilityLogged;
    // 主页卡片刷新方法（原 X1()，用日志字符串 spatialAudioRoomState = %s 定位），用于把空间模式文本与选中态刷新出来。
    private static volatile Method spatialRefreshMethod;

    // SPP 独占通道代理：SmartAudio 存在时由它独占 RFCOMM 1101（耳机侧只允许一条 SPP），
    // 蓝牙进程的 MBB 让出通道，IMU 指令/四元数经 SmartAudio 的 SPP 转发（极昼D）。
    private static volatile Object sppManager;
    private static volatile boolean sppReady;
    private static volatile Method sppConnectMethod;
    private static volatile Method sppSendMethod;
    private static volatile ExecutorService sppExecutor;
    private static final Object sppRxLock = new Object();
    private static final Object sppSyncLock = new Object();
    private static byte[] sppRxBuf = new byte[0];
    private static long sppImuCount;
    private static long sppAcCount;
    private static long sppAcLastLogMs;
    private static long sppAcBadCount;
    private static long sppConnectionEpoch;
    private static long sppLastSyncSig = Long.MIN_VALUE;
    private static long sppWearResendAt;
    private static long sppLastRetryAt;
    private static long sppLastStateAt;
    private static volatile int sppLastState = -1;
    private static volatile boolean sppHeartbeatStarted;
    // ---- 官方 HVS effect 启停与 2B58 归零对齐（极昼D） ----
    // SpatialAudioApi.J0：effect start 时距上次 stop >=1900ms 或 imuMode!=1 才发
    // 2B58 01 01 01 重新居中；effect stop 记录 lastStopTime，600ms 去抖后仍停止才发 00。
    // 流/Follow 状态机与蓝牙进程 L2hcMbbSpatial 共用同一规则实现（极昼D）。
    private static final HvsImuPolicy hvsImu = new HvsImuPolicy();
    private static volatile long hvsLastStreamAttemptAt;
    // 最近一次通知蓝牙进程的 Hiecho 场景；-1 表示 SPP 断开后需要重新同步。
    private static volatile int hiechoScene = -1;
    // 官方 HwAdapterServiceEx 的 Hiecho AudioMgmt 场景值：空间音频开启时普通应用=17，
    // 游戏应用=21；关闭后恢复默认 0（音乐 16 由官方音乐播放回调按需发送）。
    private static final int HIECHO_SCENE_OFF = 0;
    private static final int HIECHO_SCENE_MUSIC = 16;
    private static final int HIECHO_SCENE_GAME = 17;
    private static final int HIECHO_SCENE_SPATIAL_GAME = 21;

    // 对齐官方 EarSensorManager：2B58 Follow 发出后等 2B58 响应 ACK，3.2s 未确认重试，
    // 最多重试 3 次；只有 ACK result==0 才置 imuMode=1（极昼D）。
    private static final long IMU_ACK_TIMEOUT_MS = HvsImuPolicy.ACK_TIMEOUT_MS;
    private static volatile long imuFollowGuardUntil;

    // 对齐官方 HwAdapterServiceEx.setLowLatencyMode：HVS 开启后 Hiecho AudioMgmt
    // 场景切到 17（GAME/空间低延迟）；退出 HVS 时恢复 0（极昼D）。
    private static void notifyHiechoScene(int scene, String reason) {
        // 对齐官方 sendAudioScene：空间场景下 17=空间低延迟（音乐/普通前台），
        // 21=空间游戏；非空间场景默认 0。仅接受协议里定义的四档，避免误传。
        int normalized = (scene == HIECHO_SCENE_MUSIC || scene == HIECHO_SCENE_GAME
                || scene == HIECHO_SCENE_SPATIAL_GAME) ? scene : HIECHO_SCENE_OFF;
        if (hiechoScene == normalized) return;
        hiechoScene = normalized;
        send(new Intent(ACTION_HIECHO_SCENE).putExtra(EXTRA_HIECHO_SCENE, normalized));
        log("stage=smart_audio_spatial event=hiecho_scene scene=" + normalized
                + " reason=" + reason);
    }

    private static void log(String message) {
        Log.w(TAG, message);
    }

    /** 在 SmartAudio 进程加载 dexkit 并安装跨版本 hook（由 L2hcFeature.onPackage 调用）。 */
    static void install(XposedInterface xposed, String apkPath, ClassLoader loader) {
        log("stage=smart_audio event=install_begin");
        try {
            System.loadLibrary("dexkit");
        } catch (Throwable error) {
            log("stage=smart_audio event=dexkit_load_failed error=" + error);
            return;
        }
        Handler handler = new Handler(Looper.getMainLooper());
        mainHandler = handler;
        try (DexKitBridge bridge = DexKitBridge.create(apkPath)) {
            installQualityHooks(xposed, bridge, loader);
            installSpatialHooks(xposed, bridge, loader);
            installSppProxyHooks(xposed, bridge, loader);
        } catch (Throwable error) {
            log("stage=smart_audio event=dexkit_error error=" + error);
        }
        scheduleContextInit(handler);
    }

    // ---------------- 质量优先（声音质量优先 / 连接质量优先） ----------------

    private static void installQualityHooks(XposedInterface xposed, DexKitBridge bridge, ClassLoader loader) {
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

    private static void applySmartHdView(Object viewObj, boolean preferred) {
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

    private static void applyQualityView(Object viewObj, boolean preferred) {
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

    // ---------------- 高清空间音频（主页卡片） ----------------

    private static void installSpatialHooks(XposedInterface xposed, DexKitBridge bridge, ClassLoader loader) {
        // 主页卡片是否插入由 DeviceStateManager 能力位 gs.e.g(mac, "SpatialAudioWidget") 决定：
        // 非华为机没有 MBB/上一版本持久化的能力值，预取结果为 0 时卡片根本不会被构造。
        // 这里在 gs.e.h(String,String,int) 统一强制该 tag 返回 1，让 DetailPageFragment.v1 插入卡片；
        // 其余 tag 原样放行。用日志字符串定位混淆类，不依赖类名。
        // 注意 SmartAudio 这里日志是字符串拼接，dex 中的常量是 "getFunctionAbility mac : "，
        // 不是格式化串 "%s"。
        Method deviceAbility = single(bridge, MethodMatcher.create()
                .usingStrings("getFunctionAbility mac : ")
                .returnType("int")
                .paramTypes("java.lang.String", "java.lang.String", "int"), loader, "spatial_device_ability");
        if (deviceAbility == null) {
            deviceAbility = single(bridge, MethodMatcher.create()
                    .usingStrings("getFunctionAbility from cache mac : ")
                    .returnType("int")
                    .paramTypes("java.lang.String", "java.lang.String", "int"), loader, "spatial_device_ability_cache");
        }
        if (deviceAbility != null) {
            xposed.hook(deviceAbility).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        String tag = String.valueOf(chain.getArg(1));
                        if ("SpatialAudioWidget".equals(tag)) {
                            if (!spatialAbilityLogged) {
                                spatialAbilityLogged = true;
                                log("stage=smart_audio_spatial event=ability_force tag=" + tag + " value=1");
                            }
                            return 1;
                        }
                        return chain.proceed();
                    });
        }
        // 主页卡片所有显隐最终走 X5(boolean)：强制 true，跳过 f3()/AAM SDK/tn() 等门禁。
        final Method x5 = single(bridge, MethodMatcher.create()
                .usingStrings("isShowIndHvs = %s, isShow = %s")
                .returnType("void")
                .paramTypes("boolean"), loader, "spatial_widget_show");
        // Xl(boolean) 是独立 HVS（耳侧渲染）回调入口；跳过它，只做手机侧高清空间音频显示。
        Method xl = single(bridge, MethodMatcher.create()
                .usingStrings("spatial audio already active, skip hideWidget from INDHVS callback")
                .returnType("void")
                .paramTypes("boolean"), loader, "spatial_widget_indhvs");
        // 主页卡片的房间/声场模式文本在 X1() 中通过 F5(roomState) 刷新；AAM 缺失时回调不会到达，
        // 这里由桥接主动调用，保证空间模式文案与选中态同步。
        Method widgetRefresh = single(bridge, MethodMatcher.create()
                .usingStrings("spatialAudioRoomState = %s")
                .returnType("void")
                .paramTypes(), loader, "spatial_widget_refresh");
        if (widgetRefresh != null) {
            spatialRefreshMethod = widgetRefresh;
            xposed.hook(widgetRefresh).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        spatialWidgetRef = new WeakReference<>(chain.getThisObject());
                        return chain.proceed();
                    });
        }
        // 设备配置里的 widgetType 若为 2，体验页只给 关闭/固定 两个页签；模块 MBB 跟随已实现，
        // 这里统一把 SpatialAudio.getWidgetType() 钳到 1，保证 关闭/固定/跟随 三档与空间模式都可选。
        Method widgetType = single(bridge, MethodMatcher.create()
                .name("getWidgetType")
                .returnType("int")
                .paramTypes(), loader, "spatial_config_widget_type");
        if (widgetType != null) {
            xposed.hook(widgetType).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> 1);
        }
        // 高清空间音频优先：手机侧 HVS 始终可用时，禁止切换到独立空间音频（普通空间音频）卡片形态。
        // setIndHvs(true) 会把 P 置 true：标题改成“空间音频”、隐藏 ll_music、状态改走 MBB 独立 HVS；
        // setIndHvsFromMbb(true) 是耳机能力回调入口；这里两者都只放行 false，true 直接吞掉。
        // 这两个方法同时存在于接口 yr.g 和实现类里，按名字全局匹配会得到 2 个结果，
        // 所以直接从 X5 所在实现类按签名取方法再 hook。
        Method setIndHvs = null;
        Method setIndHvsFromMbb = null;
        if (x5 != null) {
            Class<?> widgetClass = x5.getDeclaringClass();
            setIndHvs = findMethodDeep(widgetClass, "setIndHvs", boolean.class);
            setIndHvsFromMbb = findMethodDeep(widgetClass, "setIndHvsFromMbb", boolean.class);
        }
        // 非华为机/小米 HyperOS 上 SmartAudio 的设备状态机可能把 FreeClip 2 判成未连接，
        // v1() 会调用 sc(isConnected()) -> showWidget(false) -> 整张“高清空间音频”卡片置灰。
        // 实际耳机音频/MBB 都正常，这里强制 sc(true)，让卡片恢复可点击与正常亮度。
        Method sppConnect = single(bridge, MethodMatcher.create()
                .declaredClass("com.huawei.audiodevicekit.spatialaudio.ui.widget.SpatialAudioWidget")
                .usingStrings("onSppConnected:%s")
                .returnType("void")
                .paramTypes("boolean"), loader, "spatial_connect_state");
        if (sppConnect != null) {
            xposed.hook(sppConnect).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        log("stage=smart_audio_spatial event=connect_force arg=" + chain.getArg(0));
                        return chain.proceedWith(chain.getThisObject(), new Object[]{Boolean.TRUE});
                    });
        }
        if (setIndHvs != null) {
            xposed.hook(setIndHvs).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        boolean on = Boolean.TRUE.equals(chain.getArg(0));
                        if (on) {
                            log("stage=smart_audio_spatial event=block_indhvs_widget arg=true");
                            return null;
                        }
                        return chain.proceed();
                    });
        }
        if (setIndHvsFromMbb != null) {
            xposed.hook(setIndHvsFromMbb).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        boolean on = Boolean.TRUE.equals(chain.getArg(0));
                        if (on) {
                            log("stage=smart_audio_spatial event=block_indhvs_mbb arg=true");
                            return null;
                        }
                        return chain.proceed();
                    });
        }
        if (x5 != null) {
            xposed.hook(x5).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object widget = chain.getThisObject();
                        spatialWidgetRef = new WeakReference<>(widget);
                        log("stage=smart_audio_spatial event=x5 force=true");
                        // libxposed API 102 的 proceedWith(thisObject, args) 第一个参数是 thisObject，
                        // 不能直接传 boolean，否则会抛 thisObject must be an instance of class ...。
                        Object result = chain.proceedWith(widget, new Object[]{Boolean.TRUE});
                        Handler handler = mainHandler;
                        if (handler != null) handler.post(() -> refreshSpatialWidget(widget));
                        return result;
                    });
        }
        if (xl != null) {
            xposed.hook(xl).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object widget = chain.getThisObject();
                        spatialWidgetRef = new WeakReference<>(widget);
                        log("stage=smart_audio_spatial event=xl intercept arg=" + chain.getArg(0));
                        if (x5 != null) {
                            try {
                                x5.setAccessible(true);
                                x5.invoke(widget, true);
                            } catch (Throwable error) {
                                log("stage=smart_audio_spatial event=xl_show_failed error=" + error);
                            }
                        }
                        return null;
                    });
        }
        // as.p.xn(service, connected, support)：实验室开关回调；强制走 showWidget 分支，
        // 防止外部 AAM 的 getLaboratorySpatialAudioSwitch 返回 false 把卡片藏回去。
        Method labCallback = single(bridge, MethodMatcher.create()
                .addInvoke("Lcom/huawei/audiodevicekit/drouter/core/spatialaudio/SpatialAudioWidgetService;->hideWidget()V")
                .modifiers(Modifier.STATIC)
                .returnType("void"), loader, "spatial_lab_callback");
        if (labCallback != null) {
            xposed.hook(labCallback).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object service = chain.getArg(0);
                        boolean connect = Boolean.TRUE.equals(chain.getArg(1));
                        if (service != null) {
                            try {
                                Method show = findMethodDeep(service.getClass(), "showWidget", boolean.class);
                                if (show != null) {
                                    show.setAccessible(true);
                                    show.invoke(service, connect);
                                }
                            } catch (Throwable error) {
                                log("stage=smart_audio_spatial event=lab_show_failed error=" + error);
                            }
                        }
                        return null;
                    });
        }

        // 不进入独立空间音频分支（P=true）；FreeClip2 支持独立 HVS，但那条路与 L2HC 互斥。
        Method yn = single(bridge, MethodMatcher.create()
                .usingStrings("isSupport INDHVS: %s")
                .returnType("void")
                .paramTypes("java.lang.String"), loader, "spatial_presenter_indhvs");
        if (yn != null) {
            xposed.hook(yn).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        log("stage=smart_audio_spatial event=block_indhvs");
                        return null;
                    });
        }

        // AAM 能力查询：直接回调 true，绕过 AAM SDK 未安装/未连接。
        Method support = single(bridge, MethodMatcher.create()
                .usingStrings("getAamSupportSpatialAudio")
                .returnType("void"), loader, "spatial_repo_support");
        if (support != null) {
            xposed.hook(support).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        invokeBooleanCallback(chain.getArg(1), true);
                        return null;
                    });
        }

        // 设置模式：zr.k.q0(String, api.b.d)，d.getMode() 0=OFF/1=FOLLOW/2=FIXED。
        Method setMode = single(bridge, MethodMatcher.create()
                .usingStrings("setSpatialAudio()")
                .returnType("boolean"), loader, "spatial_repo_set_mode");
        if (setMode != null) {
            xposed.hook(setMode).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        int mode = intFromModeArg(chain.getArg(1));
                        if (mode >= 0) onUserSpatialMode(mode);
                        return true;
                    });
        }

        // 查询模式：zr.k.J(String)，返回本地同步的 0/1/2。
        Method getMode = single(bridge, MethodMatcher.create()
                .usingStrings("getSpatialAudioState()")
                .returnType("int")
                .paramTypes("java.lang.String"), loader, "spatial_repo_get_mode");
        if (getMode != null) {
            xposed.hook(getMode).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> spatialMode);
        }

        // 房间状态：zr.k.J3(EnumC0159b) / zr.k.D(String)。
        Method setRoom = single(bridge, MethodMatcher.create()
                .usingStrings("setSpatialAudioRoomState()")
                .returnType("boolean"), loader, "spatial_repo_set_room");
        if (setRoom != null) {
            xposed.hook(setRoom).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        int room = intFromModeArg(chain.getArg(0));
                        if (room >= 0) onUserSpatialRoom(room);
                        return true;
                    });
        }
        Method getRoom = single(bridge, MethodMatcher.create()
                .usingStrings("getSpatialAudioRoomState()")
                .returnType("int")
                .paramTypes("java.lang.String"), loader, "spatial_repo_get_room");
        if (getRoom != null) {
            xposed.hook(getRoom).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> spatialRoom);
        }
        log("stage=smart_audio_spatial event=installed show=" + describe(x5)
                + " ability=" + describe(deviceAbility)
                + " conn=" + describe(sppConnect)
                + " indhvs=" + describe(xl) + " lab=" + describe(labCallback) + " yn=" + describe(yn)
                + " support=" + describe(support) + " setMode=" + describe(setMode)
                + " getMode=" + describe(getMode) + " setRoom=" + describe(setRoom)
                + " getRoom=" + describe(getRoom) + " refresh=" + describe(widgetRefresh) + " widgetType=" + describe(widgetType)
                + " setIndHvs=" + describe(setIndHvs) + " setIndHvsMbb=" + describe(setIndHvsFromMbb));
    }

    // ---------------- SPP 数据通道代理（让 SmartAudio 独占 SPP，代理头追 IMU） ----------------

    private static void installSppProxyHooks(XposedInterface xposed, DexKitBridge bridge, ClassLoader loader) {
        // SPPDevice.r0(int)：Data connection State => ready/broken(SPP)
        Method state = single(bridge, MethodMatcher.create()
                .usingStrings("Data connection State => ready (SPP)")
                .returnType("void")
                .paramTypes("int"), loader, "spp_state_r0");
        // SPPDevice.p0(byte[])：SPP 收到的原始字节统一入口
        Method onData = single(bridge, MethodMatcher.create()
                .usingStrings("dealWithData null == mChannel")
                .returnType("void")
                .paramTypes("byte[]"), loader, "spp_on_data_p0");
        // SPPDevice.k()：开启连接（日志里仅剩 UUID 未配置分支）
        Method connect = single(bridge, MethodMatcher.create()
                .usingStrings("Please config UUID before connection")
                .returnType("boolean")
                .paramTypes(), loader, "spp_connect_k");
        sppConnectMethod = connect;
        Class<?> sppClass = state != null ? state.getDeclaringClass()
                : (connect != null ? connect.getDeclaringClass() : null);
        if (sppClass != null) {
            // b0(byte[])->boolean 最终调用 SppManager.A(byte[]) 写 OutputStream。
            Method send = findMethodByParams(sppClass, boolean.class, byte[].class);
            if (send != null) {
                send.setAccessible(true);
                sppSendMethod = send;
            }
        }
        if (state != null) {
            xposed.hook(state).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        int value = Integer.parseInt(String.valueOf(chain.getArg(0)));
                        Object result = chain.proceed();
                        onSppStateChanged(chain.getThisObject(), value);
                        return result;
                    });
        }
        if (onData != null) {
            xposed.hook(onData).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object arg = chain.getArg(0);
                        if (arg instanceof byte[]) onSppRawData((byte[]) arg);
                        return chain.proceed();
                    });
        }
        log("stage=smart_audio_spp event=installed state=" + describe(state)
                + " data=" + describe(onData) + " connect=" + describe(connect)
                + " send=" + describe(sppSendMethod));
    }

    private static void onSppStateChanged(Object manager, int state) {
        if (manager != null) sppManager = manager;
        sppLastState = state;
        sppLastStateAt = SystemClock.elapsedRealtime();
        boolean ready = state == 3;
        if (ready != sppReady) {
            sppReady = ready;
            if (ready) {
                sppConnectionEpoch++;
                synchronized (sppRxLock) {
                    sppRxBuf = new byte[0];
                }
                synchronized (sppSyncLock) {
                    sppLastSyncSig = Long.MIN_VALUE;
                }
                log("stage=smart_audio_spp event=ready epoch=" + sppConnectionEpoch);
                scheduleSppSync("spp_ready");
            } else {
                synchronized (sppSyncLock) {
                    sppLastSyncSig = Long.MIN_VALUE;
                }
                hvsImu.resetFollow();
                // SPP 断链后耳机侧场景会复位；本地缓存清掉，重连并重新 Follow 时强制再发 17。
                hiechoScene = -1;
                log("stage=smart_audio_spp event=not_ready state=" + state);
            }
            sendHeartbeat();
        }
    }

    private static void sendHeartbeat() {
        Context context = currentContext();
        if (context == null) return;
        try {
            send(new Intent(ACTION_SPP_HEARTBEAT)
                    .putExtra(EXTRA_SPP_READY, sppReady)
                    .putExtra(EXTRA_SPATIAL_MODE, spatialMode));
        } catch (Throwable error) {
            log("stage=smart_audio_spp event=heartbeat_error error=" + error);
        }
    }

    private static void startSppHeartbeat(Handler handler) {
        if (handler == null || sppHeartbeatStarted) return;
        sppHeartbeatStarted = true;
        handler.post(new Runnable() {
            @Override public void run() {
                sendHeartbeat();
                maybeRetrySpp();
                scheduleSppSync("heartbeat");
                maybeRetryHvsImu("heartbeat");
                Handler h = mainHandler;
                if (h != null) h.postDelayed(this, 1000L);
            }
        });
    }

    private static void maybeRetrySpp() {
        if (sppReady) return;
        Object manager = sppManager;
        Method connect = sppConnectMethod;
        if (manager == null || connect == null) return;
        long now = SystemClock.elapsedRealtime();
        if (now - sppLastRetryAt < 1500L) return;
        // 正在连接中（state 1/2）时给状态机留 4 秒，避免不断重复创建；断链(0)后约 1.5 秒重试。
        if (sppLastState > 0 && sppLastState != 3 && now - sppLastStateAt < 4000L) return;
        sppLastRetryAt = now;
        try {
            connect.setAccessible(true);
            Object result = connect.invoke(manager);
            log("stage=smart_audio_spp event=retry state=" + sppLastState + " result=" + result);
        } catch (Throwable error) {
            log("stage=smart_audio_spp event=retry_error error=" + error);
        }
    }

    private static void ensureSppExecutor() {
        if (sppExecutor != null) return;
        synchronized (HuaweiSmartAudioBridge.class) {
            if (sppExecutor == null) {
                sppExecutor = Executors.newSingleThreadExecutor(r -> {
                    Thread t = new Thread(r, "smartaudio-spp-proxy");
                    t.setDaemon(true);
                    return t;
                });
            }
        }
    }

    private static synchronized void handleHvsStreamState(boolean active, String reason) {
        long now = SystemClock.elapsedRealtime();
        if (!hvsImu.setStreamActive(active, now)) return;
        if (active) {
            long sinceStop = hvsImu.sinceStop(now);
            log("stage=smart_audio_spatial event=hvs_stream_start reason=" + reason
                    + " mode=" + spatialMode + " imu_mode=" + hvsImu.imuMode()
                    + " since_stop_ms=" + sinceStop);
            if (spatialMode != 1) return;
            if (hvsImu.needsFollow(now)) {
                scheduleImuState(true, "hvs_stream_start");
            } else {
                log("stage=smart_audio_spatial event=hvs_stream_recenter_skip since_stop_ms="
                        + sinceStop + " imu_mode=" + hvsImu.imuMode());
            }
            return;
        }
        final long gen = hvsImu.streamGeneration();
        log("stage=smart_audio_spatial event=hvs_stream_stop reason=" + reason
                + " mode=" + spatialMode + " imu_mode=" + hvsImu.imuMode());
        Handler h = mainHandler;
        if (h != null) {
            h.postDelayed(() -> {
                if (!hvsImu.isStopDebounceCurrent(gen)) {
                    log("stage=smart_audio_spatial event=hvs_stream_stop_debounced gen=" + gen);
                    return;
                }
                // 对齐官方 SpatialAudioApi：暂停不发送物理 2B58 00，也不把 imuMode 清 0。
                // 恢复时由 since_stop>=1900ms 条件决定是否重发 Follow 归零；短暂停保持原声场锚点。
                log("stage=smart_audio_spatial event=hvs_stream_virtual_off reason=" + reason
                        + " imu_mode=" + hvsImu.imuMode());
            }, HvsImuPolicy.STOP_DEBOUNCE_MS);
        } else {
            log("stage=smart_audio_spatial event=hvs_stream_virtual_off reason=" + reason
                    + " imu_mode=" + hvsImu.imuMode());
        }
    }

    private static void scheduleImuState(boolean on, String reason) {
        if (!sppReady) {
            log("stage=smart_audio_spp event=imu_stream_pending on=" + (on ? 1 : 0)
                    + " reason=" + reason + " spp_ready=0");
            return;
        }
        ensureSppExecutor();
        ExecutorService ex = sppExecutor;
        if (ex == null) return;
        try {
            ex.execute(() -> sendImuState(on, reason));
        } catch (Throwable error) {
            log("stage=smart_audio_spp event=imu_stream_submit_error error=" + error);
        }
    }

    private static void sendImuState(boolean on, String reason) {
        if (on) {
            if (!hvsImu.isStreamActive()) {
                log("stage=smart_audio_spp event=imu_stream_skip on=1 reason=" + reason
                        + " stream=0");
                return;
            }
            doSendImuFollow(reason, true);
        } else {
            if (hvsImu.isStreamActive()) {
                log("stage=smart_audio_spp event=imu_stream_skip on=0 reason=" + reason
                        + " stream=1");
                return;
            }
            doSendImuStop(reason);
        }
    }

    /** 对齐 AAM16 SpatialAudioApi.c0 / m00.b.d：ACK result==0 或首个 order==1 上报都把 imuMode 置 1（极昼D）。 */
    private static void markImuFollowActive(String source) {
        boolean wasPending = hvsImu.isFollowPending();
        int previousMode = hvsImu.imuMode();
        if (!hvsImu.confirmFollow()) {
            log("stage=smart_audio_spatial event=imu_follow_confirm_ignored source=" + source);
            return;
        }
        log("stage=smart_audio_spatial event=imu_follow_confirm source=" + source
                + " pending=" + (wasPending ? 1 : 0) + " prev_mode=" + previousMode);
        if (spatialMode == 1) {
            // 恢复旧版行为：Follow 成功确认即通知蓝牙进程重建 HVS（不做 pending 门控）。
            requestRecenterOnFollow(source);
            notifyHiechoScene(17, "imu_follow_confirm");
        }
    }

    private static void requestRecenterOnFollow(String source) {
        log("stage=smart_audio_spatial event=hvs_recenter_requested source=" + source);
        send(new Intent(ACTION_HVS_RECENTER));
    }

    private static void doSendImuFollow(String reason, boolean newSequence) {
        Object manager = sppManager;
        Method sendMethod = sppSendMethod;
        if (!sppReady || manager == null || sendMethod == null) {
            log("stage=smart_audio_spp event=imu_stream_pending on=1 reason=" + reason);
            return;
        }
        boolean ok = invokeSppSend(manager, sendMethod, L2hcMbbProtocol.imuReport(true));
        if (ok) {
            // 官方 m00.b.d.onSuccess：收到 result==0 才 m() 置 imuMode=1；发送成功先保持待确认。
            hvsImu.onFollowSent(SystemClock.elapsedRealtime(), newSequence);
            scheduleImuRetry(reason);
        }
        log("stage=smart_audio_spp event=imu_stream_cmd on=1 ok=" + ok
                + " reason=" + reason + " imu_mode=" + hvsImu.imuMode()
                + " pending=" + (hvsImu.isFollowPending() ? 1 : 0)
                + " retry=" + hvsImu.retryCount());
    }

    /** 发送 2B 58 01 01 00 停止 IMU 上报，取消 Follow 重试（极昼D）。 */
    private static void doSendImuStop(String reason) {
        hvsImu.onImuOff(true);
        Object manager = sppManager;
        Method sendMethod = sppSendMethod;
        boolean ok = false;
        if (sppReady && manager != null && sendMethod != null) {
            ok = invokeSppSend(manager, sendMethod, L2hcMbbProtocol.imuReport(false));
        }
        // 官方 setLowLatencyMode(false) 只在 HVS 状态关闭时调用；单耳/未佩戴触发的
        // 物理 2B58 00 不改变 AudioMgmt 场景，因此这里不能顺手清 scene（否则会误关低延迟）。
        log("stage=smart_audio_spp event=imu_stream_cmd on=0 ok=" + ok
                + " reason=" + reason + " imu_mode=" + hvsImu.imuMode());
    }

    private static void scheduleImuRetry(String reason) {
        final long gen = hvsImu.actionGeneration();
        Handler h = mainHandler;
        if (h == null) return;
        h.postDelayed(() -> onImuRetryTimeout(gen, reason), IMU_ACK_TIMEOUT_MS);
    }

    private static void onImuRetryTimeout(long gen, String reason) {
        if (gen != hvsImu.actionGeneration()) return;
        if (!sppReady || spatialMode != 1 || !hvsImu.isStreamActive()) return;
        if (hvsImu.imuMode() == 1 || !hvsImu.isFollowPending()) return;
        HvsImuPolicy.TimeoutAction action = hvsImu.nextFollowRetry(true);
        if (action == HvsImuPolicy.TimeoutAction.EXHAUSTED) {
            log("stage=smart_audio_spp event=imu_follow_retry_exhausted reason=" + reason
                    + " retries=" + hvsImu.retryCount());
            return;
        }
        if (action != HvsImuPolicy.TimeoutAction.RETRY) return;
        log("stage=smart_audio_spp event=imu_follow_retry count=" + hvsImu.retryCount()
                + " reason=" + reason);
        ensureSppExecutor();
        ExecutorService ex = sppExecutor;
        if (ex == null) return;
        try {
            ex.execute(() -> doSendImuFollow("retry_" + reason, false));
        } catch (Throwable error) {
            log("stage=smart_audio_spp event=imu_retry_submit_error error=" + error);
        }
    }

    private static void maybeRetryHvsImu(String reason) {
        if (!sppReady || spatialMode != 1) return;
        long now = SystemClock.elapsedRealtime();
        if (now < imuFollowGuardUntil) return;
        if (now - hvsLastStreamAttemptAt < 1500L) return;
        if (hvsImu.isStreamActive()) {
            // 只在 IMU 尚未成功开启时重试；已进入 3.2s ACK 重试链时交给官方语义定时器。
            if (hvsImu.imuMode() == 1 || hvsImu.isFollowPending()) return;
            hvsLastStreamAttemptAt = now;
            scheduleImuState(true, "retry_" + reason);
        }
        // 停止命令只走 stream_stop 的 600ms 去抖路径；heartbeat 不再周期重发 2B58，
        // 避免暂停期间每两秒重复发送 stop/导致日志与耳机状态抖动。
    }

    private static void scheduleSppSync(String reason) {
        if (!sppReady) return;
        ensureSppExecutor();
        ExecutorService ex = sppExecutor;
        if (ex == null) return;
        try {
            ex.execute(() -> syncSppMbbState(reason));
        } catch (Throwable error) {
            log("stage=smart_audio_spp event=sync_submit_error error=" + error);
        }
    }

    private static void sendPendingIndependentOff(Object manager, Method sendMethod, String reason) {
        if (!pendingIndependentOff) return;
        pendingIndependentOff = false;
        if (spatialMode <= 0) return;
        byte[] off = L2hcMbbProtocol.independentSetMode(0);
        boolean ok = invokeSppSend(manager, sendMethod, off);
        log("stage=smart_audio_spp event=indhvs_force_off reason=" + reason
                + " ok=" + ok + " frame=" + L2hcMbbProtocol.hex(off));
    }

    private static void syncSppMbbState(String reason) {
        Object manager = sppManager;
        Method sendMethod = sppSendMethod;
        if (!sppReady || manager == null || sendMethod == null) return;
        // 独立空间音频关闭帧是一次性的，放在 sig 去重之前，房间变化（sig 不变）也能发出去。
        sendPendingIndependentOff(manager, sendMethod, reason);
        int mode = clamp(spatialMode, 0, 2);
        long sig = (sppConnectionEpoch << 8) ^ (long) mode;
        synchronized (sppSyncLock) {
            if (sig == sppLastSyncSig) return;
        }
        try {
            boolean ok;
            // 只有 IMU 当前未开启或仍在等待 ACK 时才在 wear_both 下重发 Follow；
            // 已开启时不要清 imuMode 再补发，否则 800ms 延迟与心跳会各发一次，造成重复确认/重置（极昼D）。
            boolean forceFollow = "wear_both".equals(reason)
                    && (hvsImu.imuMode() != 1 || hvsImu.isFollowPending());
            if (mode == 1) {
                // 历史兼容策略（非 AAM16 原样）：新增蓝牙后 SmartAudio 仍要先发 2B5A +
                // 16 格式 2BA7，再删掉本地 imuMode 重发 Follow。AAM16 源码中 wear 双耳只
                // 调 H0/J0 立即发 Follow，不带 800ms 延迟也不主动发 5A/A7；保留到真机复测（极昼D）。
                if (forceFollow) {
                    hvsImu.resetFollow();
                    log("stage=smart_audio_spp event=imu_wear_force_reset reason=" + reason);
                }
                // 与蓝牙进程 MBB 的 16 版帧保持一致：2B A7 + OS TLV，然后 2B 58 开 IMU。
                int[] osVer = resolveHarmonyVersion();
                byte[] query5a = L2hcMbbProtocol.buildFrame(L2hcMbbProtocol.CMD_SPATIAL_QUERY,
                        new byte[]{0x01, 0x00});
                byte[] a7 = L2hcMbbProtocol.spatialStatusSync(1, true, osVer[0], osVer[1]);
                final byte[] on = L2hcMbbProtocol.imuReport(true);
                boolean ok0 = invokeSppSend(manager, sendMethod, query5a);
                boolean ok1 = invokeSppSend(manager, sendMethod, a7);
                final long onEpoch = sppConnectionEpoch;
                ok = ok0 && ok1;
                if (ok) {
                    // 对齐官方 HwAdapterServiceEx.setLowLatencyMode：HVS 开启（包括固定模式）
                    // 后即发空间低延迟场景；Follow 模式不等待 2B58 ACK 才发 scene。
                    notifyHiechoScene(HIECHO_SCENE_GAME, reason + "_a7");
                    log("stage=smart_audio_spp event=spatial_handshake mode=1 epoch="
                            + onEpoch + " reason=" + reason + " os=" + osVer[0] + "." + osVer[1] + " delay_imu_ms=800");
                    Handler h = mainHandler;
                    if (h != null) {
                        h.postDelayed(() -> {
                            if (!sppReady || spatialMode != 1 || sppConnectionEpoch != onEpoch) {
                                log("stage=smart_audio_spp event=imu_proxy_on_skipped epoch="
                                        + sppConnectionEpoch + " want=" + onEpoch
                                        + " spatial=" + spatialMode);
                                return;
                            }
                            if (!hvsImu.isStreamActive()) {
                                log("stage=smart_audio_spp event=imu_proxy_on_skipped reason=stream_inactive");
                                return;
                            }
                            if (hvsImu.imuMode() == 1 && !forceFollow && !hvsImu.isFollowPending()) {
                                log("stage=smart_audio_spp event=imu_proxy_on_skipped reason=already_on");
                                return;
                            }
                            ensureSppExecutor();
                            ExecutorService e = sppExecutor;
                            if (e == null) return;
                            e.execute(() -> {
                                if (!sppReady || spatialMode != 1
                                        || sppConnectionEpoch != onEpoch) return;
                                if (hvsImu.imuMode() == 1 && !forceFollow && !hvsImu.isFollowPending()) {
                                    log("stage=smart_audio_spp event=imu_proxy_on_skipped reason=already_on");
                                    return;
                                }
                                doSendImuFollow("imu_proxy_on:" + reason, true);
                                log("stage=smart_audio_spp event=imu_proxy_on mode=1 epoch="
                                        + onEpoch + " reason=" + reason
                                        + " imu_mode=" + hvsImu.imuMode()
                                        + " pending=" + (hvsImu.isFollowPending() ? 1 : 0));
                            });
                        }, 800L);
                    }
                } else {
                    log("stage=smart_audio_spp event=send_failed phase=on query5a_ok=" + ok0
                            + " a7_ok=" + ok1);
                }
            } else {
                byte[] off = L2hcMbbProtocol.imuReport(false);
                int[] osVer = resolveHarmonyVersion();
                byte[] a7 = L2hcMbbProtocol.spatialStatusSync(mode, true, osVer[0], osVer[1]);
                boolean ok1 = invokeSppSend(manager, sendMethod, off);
                boolean ok2 = invokeSppSend(manager, sendMethod, a7);
                ok = ok1 && ok2;
                if (ok1) {
                    hvsImu.onImuOff(true);
                }
                if (ok2) {
                    // 固定空间模式（mode=2）没有 IMU Follow，但官方仍会调用 setLowLatencyMode(true)，
                    // 空间场景同样保持 17；只有真正关闭 HVS（mode=0）才恢复默认 0。
                    notifyHiechoScene(mode == 2 ? HIECHO_SCENE_GAME : HIECHO_SCENE_OFF, reason);
                }
                if (ok) {
                    log("stage=smart_audio_spp event=imu_proxy_off mode=" + mode
                            + " epoch=" + sppConnectionEpoch + " reason=" + reason
                            + " imu_mode=" + hvsImu.imuMode());
                } else {
                    log("stage=smart_audio_spp event=send_failed phase=off off_ok=" + ok1
                            + " a7_ok=" + ok2);
                }
            }
            if (ok) {
                synchronized (sppSyncLock) {
                    sppLastSyncSig = sig;
                }
            }
        } catch (Throwable error) {
            log("stage=smart_audio_spp event=sync_error error=" + error);
        }
    }

    private static int[] resolveHarmonyVersion() {
        int major = 6;
        int minor = 0;
        try {
            Class<?> props = Class.forName("android.os.SystemProperties");
            Method get = props.getMethod("get", String.class, String.class);
            String value = String.valueOf(get.invoke(null, "hw_sc.build.platform.version", ""));
            int dot = value.indexOf('.');
            if (dot > 0) {
                major = Integer.parseInt(value.substring(0, dot));
                String rest = value.substring(dot + 1);
                int end = 0;
                while (end < rest.length() && Character.isDigit(rest.charAt(end))) end++;
                if (end > 0) minor = Integer.parseInt(rest.substring(0, end));
            } else if (!value.isEmpty()) {
                int end = 0;
                while (end < value.length() && Character.isDigit(value.charAt(end))) end++;
                if (end > 0) major = Integer.parseInt(value.substring(0, end));
            }
        } catch (Throwable ignored) {
        }
        return new int[]{major & 0xFF, minor & 0xFF};
    }

    private static void scheduleSppForceSync(String reason) {
        if (!sppReady) return;
        ensureSppExecutor();
        ExecutorService ex = sppExecutor;
        if (ex == null) return;
        synchronized (sppSyncLock) {
            // 强制重发：A7/58 在双耳佩戴后必须再发一次（AAM16 q.b + I0 -> J0 -> k(1)）。
            sppLastSyncSig = Long.MIN_VALUE;
        }
        try {
            ex.execute(() -> syncSppMbbState(reason));
        } catch (Throwable error) {
            log("stage=smart_audio_spp event=sync_submit_error error=" + error);
        }
    }

    private static void scheduleA7QueryReply(String reason) {
        if (!sppReady) return;
        ensureSppExecutor();
        ExecutorService ex = sppExecutor;
        if (ex == null) return;
        try {
            ex.execute(() -> {
                Object manager = sppManager;
                Method sendMethod = sppSendMethod;
                if (manager == null || sendMethod == null) return;
                int mode = clamp(spatialMode, 0, 2);
                int[] osVer = resolveHarmonyVersion();
                byte[] a7 = L2hcMbbProtocol.spatialStatusSync(mode, true, osVer[0], osVer[1]);
                boolean ok = invokeSppSend(manager, sendMethod, a7);
                log("stage=smart_audio_spp event=a7_query_reply mode=" + mode
                        + " ok=" + ok + " reason=" + reason);
            });
        } catch (Throwable error) {
            log("stage=smart_audio_spp event=a7_query_submit_error error=" + error);
        }
    }

    private static void handleWearState(L2hcMbbProtocol.WearState state) {
        if (state == null) return;
        log("stage=smart_audio_spp event=wear left_worn=" + (state.leftWorn ? 1 : 0)
                + " right_worn=" + (state.rightWorn ? 1 : 0) + " mode=" + spatialMode);
        if (!state.bothWorn()) {
            // 官方 SpatialAudioApi.q.b 非双耳佩戴只调用 bVarD.l(false)（本地清 imuMode=0，
            // 不发物理 2B58 00）；这里额外发 00 是 FreeClip 2 真机上单耳切双耳后
            // Follow 不恢复的规避措施，保持到真机复测后再决定是否移除（极昼D）。
            if (spatialMode == 1 && hvsImu.isFollowActiveOrPending()) {
                log("stage=smart_audio_spatial event=wear_lost_stop");
                ensureSppExecutor();
                ExecutorService ex = sppExecutor;
                if (ex != null) {
                    try {
                        ex.execute(() -> doSendImuStop("wear_lost"));
                    } catch (Throwable error) {
                        log("stage=smart_audio_spp event=wear_stop_submit_error error=" + error);
                    }
                }
            } else {
                hvsImu.resetFollow();
            }
            return;
        }
        if (spatialMode != 1) return;
        long now = System.currentTimeMillis();
        synchronized (sppSyncLock) {
            if (now - sppWearResendAt < 1200) return;
            sppWearResendAt = now;
        }
        // 双耳事件触发的强制同步走 800ms 延迟路径，期间禁止心跳重试抢先补发 Follow，
        // 避免同一佩戴事件产生两次 Follow/ACK（极昼D）。
        imuFollowGuardUntil = SystemClock.elapsedRealtime() + 1600L;
        scheduleSppForceSync("wear_both");
    }

    private static boolean invokeSppSend(Object manager, Method sendMethod, byte[] frame) {
        try {
            Object result = sendMethod.invoke(manager, (Object) frame);
            boolean ok = Boolean.TRUE.equals(result);
            log("stage=smart_audio_spp event=tx ok=" + ok + " frame=" + L2hcMbbProtocol.hex(frame));
            return ok;
        } catch (Throwable error) {
            log("stage=smart_audio_spp event=tx_error error=" + error);
            return false;
        }
    }

    private static void onSppRawData(byte[] chunk) {
        if (chunk == null || chunk.length == 0) return;
        byte[][] frames;
        synchronized (sppRxLock) {
            byte[] merged = new byte[sppRxBuf.length + chunk.length];
            System.arraycopy(sppRxBuf, 0, merged, 0, sppRxBuf.length);
            System.arraycopy(chunk, 0, merged, sppRxBuf.length, chunk.length);
            sppRxBuf = merged;
            frames = splitMbbFramesLocked();
        }
        if (frames == null) return;
        for (byte[] frame : frames) handleSppMbbFrame(frame);
    }

    private static byte[][] splitMbbFramesLocked() {
        ArrayList<byte[]> out = new ArrayList<>();
        int i = 0;
        int len = sppRxBuf.length;
        while (i < len) {
            // 兼容 iConnect/Nearby 裸发的 2B 59 四元数包（无 5A 帧头，固定 26 字节），
            // 包成标准帧后复用 handleSppMbbFrame 的 CRC/四元数路径。
            if (i + 4 <= len && L2hcMbbProtocol.isRawImuPrefix(sppRxBuf, i)) {
                if (i + L2hcMbbProtocol.RAW_IMU_LEN > len) break;
                byte[] raw = Arrays.copyOfRange(sppRxBuf, i, i + L2hcMbbProtocol.RAW_IMU_LEN);
                out.add(L2hcMbbProtocol.wrapRawPayload(raw));
                i += L2hcMbbProtocol.RAW_IMU_LEN;
                continue;
            }
            if (i + 3 >= len) break;
            if ((sppRxBuf[i] & 0xFF) != L2hcMbbProtocol.SOF) {
                i++;
                continue;
            }
            int payloadLen = ((sppRxBuf[i + 1] & 0xFF) << 8) | (sppRxBuf[i + 2] & 0xFF);
            int total = payloadLen + 5;
            if (total < 8 || total > 8192) {
                i++;
                continue;
            }
            if (i + total > len) break;
            out.add(Arrays.copyOfRange(sppRxBuf, i, i + total));
            i += total;
        }
        if (i > 0) {
            if (i >= len) {
                sppRxBuf = new byte[0];
            } else {
                sppRxBuf = Arrays.copyOfRange(sppRxBuf, i, len);
            }
        }
        if (sppRxBuf.length > 16384) {
            // 防御性保护：异常数据不要让缓冲无限增长。
            sppRxBuf = Arrays.copyOfRange(sppRxBuf, sppRxBuf.length - 4096, sppRxBuf.length);
        }
        return out.toArray(new byte[0][]);
    }

    private static void handleSppMbbFrame(byte[] frame) {
        if (frame == null || frame.length < 8) return;
        int service = L2hcMbbProtocol.service(frame);
        int command = L2hcMbbProtocol.command(frame);
        boolean crcOk = L2hcMbbProtocol.verifyCrc(frame);
        if (service == L2hcMbbProtocol.SVC_MBB && command == L2hcMbbProtocol.CMD_IMU_DATA) {
            if (!crcOk) {
                log("stage=smart_audio_spp event=rx_imu_bad_crc raw=" + L2hcMbbProtocol.hex(frame));
                return;
            }
            L2hcMbbProtocol.ImuReport report = L2hcMbbProtocol.parseImuReport(frame);
            if (report == null) {
                log("stage=smart_audio_spp event=rx_imu_parse_failed raw="
                        + L2hcMbbProtocol.hex(frame));
                return;
            }
            if (report.isAbnormal()) {
                log("stage=smart_audio_spp event=imu_abnormal raw=" + L2hcMbbProtocol.hex(frame));
                // 与官方 / 蓝牙进程 MBB 路径对齐：IMU 异常时停止 Follow，不能继续沿用旧姿态。
                if (spatialMode == 1 && hvsImu.isFollowActiveOrPending()) {
                    hvsImu.resetFollow();
                    ensureSppExecutor();
                    ExecutorService ex = sppExecutor;
                    if (ex != null) {
                        try {
                            ex.execute(() -> doSendImuStop("imu_abnormal"));
                        } catch (Throwable error) {
                            log("stage=smart_audio_spp event=imu_abnormal_stop_error error=" + error);
                        }
                    }
                }
                return;
            }
            // AAM16 SpatialAudioApi.c0：order==1 也会调用 EarSensorManager.m() 确认 Follow 成功，
            // 即使 2B58 ACK 丢失也不会继续每 3.2s 重发 Follow（极昼D）。
            if (spatialMode == 1 && report.order == 1
                    && (hvsImu.isFollowPending() || hvsImu.imuMode() != 1)) {
                markImuFollowActive("order_1");
            }
            float[] q = report.toHvsQuaternion();
            sppImuCount++;
            if (sppImuCount == 1 || sppImuCount % 50 == 0) {
                log("stage=smart_audio_spp event=rx_imu n=" + sppImuCount + " order=" + report.order
                        + " hvs_q=" + q[0] + "," + q[1] + "," + q[2] + "," + q[3]);
            }
            Context context = currentContext();
            if (context != null) {
                send(new Intent(ACTION_IMU)
                        .putExtra(EXTRA_IMU_W, q[0])
                        .putExtra(EXTRA_IMU_X, q[1])
                        .putExtra(EXTRA_IMU_Y, q[2])
                        .putExtra(EXTRA_IMU_Z, q[3]));
            }
        } else if (service == L2hcMbbProtocol.SVC_MBB && command == 0xAC) {
            // 0xAC 是高频大帧（约 600B、每秒数条），逐帧打印 hex 会刷爆 logcat
            // 并拖慢蓝牙/智慧音频；只做低频汇总，异常长度/CRC 才额外提示。
            sppAcCount++;
            if (!crcOk) sppAcBadCount++;
            long now = System.currentTimeMillis();
            if (sppAcCount <= 3) {
                log("stage=smart_audio_spp event=rx_ac_raw n=" + sppAcCount
                        + " len=" + frame.length + " crc=" + (crcOk ? 1 : 0)
                        + " raw=" + L2hcMbbProtocol.hex(frame));
            }
            if (sppAcCount == 1 || now - sppAcLastLogMs >= 5000) {
                log("stage=smart_audio_spp event=rx_ac n=" + sppAcCount
                        + " bad=" + sppAcBadCount + " last_len=" + frame.length
                        + " last_crc_ok=" + (crcOk ? 1 : 0));
                sppAcLastLogMs = now;
            }
        } else if (service == L2hcMbbProtocol.SVC_MBB
                && command == L2hcMbbProtocol.CMD_WEAR_NOTIFY) {
            log("stage=smart_audio_spp event=rx cmd=25 crc=" + (crcOk ? 1 : 0)
                    + " raw=" + L2hcMbbProtocol.hex(frame));
            handleWearState(L2hcMbbProtocol.parseWear(frame));
        } else if (service == L2hcMbbProtocol.SVC_MBB
                && command == L2hcMbbProtocol.CMD_SPATIAL_STATUS) {
            log("stage=smart_audio_spp event=rx cmd=a7 crc=" + (crcOk ? 1 : 0)
                    + " raw=" + L2hcMbbProtocol.hex(frame));
            if (L2hcMbbProtocol.isSpatialQuery(frame)) {
                scheduleA7QueryReply("spatial_query");
            }
        } else if (service == L2hcMbbProtocol.SVC_MBB
                && command == L2hcMbbProtocol.CMD_IMU_REPORT) {
            log("stage=smart_audio_spp event=rx cmd=58 crc=" + (crcOk ? 1 : 0)
                    + " raw=" + L2hcMbbProtocol.hex(frame));
            // 2B 58 响应：02=响应，byte8=result。官方 m00.b.d 只有 result==0 才置 imuMode=1；
            // Follow 成功后通知蓝牙进程重置 HVS 算法状态（极昼D）。
            if (crcOk && frame.length >= 9 && (frame[6] & 0xFF) == 0x02) {
                int imuResult = frame[8] & 0xFF;
                boolean wasPending = hvsImu.isFollowPending();
                int prevMode = hvsImu.imuMode();
                HvsImuPolicy.AckOutcome outcome = hvsImu.onFollowAck(imuResult);
                if (outcome == HvsImuPolicy.AckOutcome.STOP_ACK) {
                    log("stage=smart_audio_spatial event=imu_stop_ack ok=1");
                } else if (outcome == HvsImuPolicy.AckOutcome.CONFIRMED) {
                    log("stage=smart_audio_spatial event=imu_follow_ack ok=1 pending="
                            + (wasPending ? 1 : 0));
                    log("stage=smart_audio_spatial event=imu_follow_confirm source=ack0"
                            + " pending=" + (wasPending ? 1 : 0) + " prev_mode=" + prevMode);
                    if (spatialMode == 1) {
                        requestRecenterOnFollow("ack0");
                        notifyHiechoScene(17, "imu_follow_confirm");
                    }
                } else if (outcome == HvsImuPolicy.AckOutcome.RETRY_UNBOUNDED) {
                    // AAM16 m00.b.i：result==2 时保持 Follow 重试（不消耗 3 次上限），
                    // 直到模式关闭或后续 ACK/上报成功（极昼D）。
                    log("stage=smart_audio_spatial event=imu_cmd_retry result=2 unbounded=1 retries="
                            + hvsImu.retryCount());
                } else if (outcome == HvsImuPolicy.AckOutcome.IGNORED) {
                    log("stage=smart_audio_spatial event=imu_follow_ack_ignored result="
                            + imuResult);
                } else {
                    log("stage=smart_audio_spatial event=imu_cmd_nack result=" + imuResult);
                }
            }
        } else if (command != 0xAC) {
            log("stage=smart_audio_spp event=rx_other cmd=" + Integer.toHexString(command)
                    + " crc=" + (crcOk ? 1 : 0) + " raw=" + L2hcMbbProtocol.hex(frame));
        }
    }

    private static void onUserSpatialMode(int mode) {
        if (mode < 0 || mode > 2) return;
        int previousMode = spatialMode;
        if (mode == 0) {
            pendingIndependentOff = false;
        } else if (mode != previousMode) {
            pendingIndependentOff = true;
        }
        spatialMode = mode;
        confirmedSpatialMode = mode;
        confirmedSpatialRoom = spatialRoom;
        if (mode == 0) notifyHiechoScene(HIECHO_SCENE_OFF, "user_mode");
        // 模式 1/2 都保持空间低延迟场景 17；A7 同步完成后由 syncSppMbbState 发送。
        if (sppReady) scheduleSppSync("user_mode");
        Context context = currentContext();
        if (context != null) prefs(context).edit().putInt(KEY_SPATIAL_MODE, mode).apply();
        if (mode == 0) {
            pendingHvsFaultNotify = false;
            cancelHvsFaultNotification(context, "mode_off");
        } else {
            pendingHvsFaultNotify = true;
            maybeNotifyHvsFault(context, "user_mode");
        }
        send(new Intent(ACTION_SPATIAL_SET).putExtra(EXTRA_SPATIAL_MODE, mode));
        log("stage=smart_audio_spatial event=user_mode mode=" + mode);
    }

    // 高清空间音频 fail-closed 提示：低重要性、一次性、可划掉；同故障不重复弹（极昼D）。
    private static void maybeNotifyHvsFault(Context context, String reason) {
        if (context == null || spatialMode <= 0) return;
        final int fault = hvsFault;
        if (fault == 0) return;
        if (notifiedHvsFault == fault) {
            pendingHvsFaultNotify = false;
            return;
        }
        try {
            NotificationManager nm = context.getSystemService(NotificationManager.class);
            if (nm == null) {
                pendingHvsFaultNotify = false;
                log("stage=smart_audio_fault event=notify_no_manager reason=" + reason);
                return;
            }
            if (nm.getNotificationChannel(NOTIFY_CHANNEL_ID) == null) {
                NotificationChannel channel = new NotificationChannel(
                        NOTIFY_CHANNEL_ID, "高清空间音频", NotificationManager.IMPORTANCE_LOW);
                channel.setDescription("高清空间音频资源加载异常提示");
                channel.setShowBadge(false);
                nm.createNotificationChannel(channel);
            }
            String text = "HVS 资源缺失或加载失败，已自动回退到非空间音频。建议卸载重装模块。";
            Notification notification = new Notification.Builder(context, NOTIFY_CHANNEL_ID)
                    .setSmallIcon(android.R.drawable.stat_notify_error)
                    .setContentTitle("高清空间音频不可用")
                    .setContentText(text)
                    .setStyle(new Notification.BigTextStyle().bigText(text))
                    .setOngoing(false)
                    .setAutoCancel(true)
                    .setOnlyAlertOnce(true)
                    .build();
            nm.notify(NOTIFY_ID, notification);
            notifiedHvsFault = fault;
            prefs(context).edit().putInt(KEY_HVS_FAULT_NOTIFIED, fault).apply();
            pendingHvsFaultNotify = false;
            log("stage=smart_audio_fault event=notify code=" + fault + " reason=" + reason);
        } catch (Throwable error) {
            pendingHvsFaultNotify = false;
            log("stage=smart_audio_fault event=notify_failed error=" + error);
        }
    }

    private static void cancelHvsFaultNotification(Context context, String reason) {
        if (context == null) return;
        try {
            NotificationManager nm = context.getSystemService(NotificationManager.class);
            if (nm != null) nm.cancel(NOTIFY_ID);
            log("stage=smart_audio_fault event=cancel reason=" + reason);
        } catch (Throwable error) {
            log("stage=smart_audio_fault event=cancel_failed error=" + error);
        }
    }

    private static void resetHvsFaultNotification(Context context, String reason) {
        cancelHvsFaultNotification(context, reason);
        pendingHvsFaultNotify = false;
        if (notifiedHvsFault != 0) {
            notifiedHvsFault = 0;
            if (context != null) {
                prefs(context).edit().putInt(KEY_HVS_FAULT_NOTIFIED, 0).apply();
            }
        }
    }

    private static void onUserSpatialRoom(int room) {
        // SmartAudio 的四个声场模式：0=默认(FIDELITY)，1=听书(BOOK)，2=影院(MOVIE)，3=音乐厅(MUSIC)。
        // 这里只上传用户模式；佩戴分组与最终 room_00..24 索引由蓝牙进程的 HvsRoomMapper 统一换算。
        if (room < 0 || room > 4) return;
        if (spatialMode > 0 && room != spatialRoom) {
            pendingIndependentOff = true;
        }
        spatialRoom = room;
        confirmedSpatialRoom = room;
        Context context = currentContext();
        if (context != null) prefs(context).edit().putInt(KEY_SPATIAL_ROOM, room).apply();
        send(new Intent(ACTION_ROOM_SET).putExtra(EXTRA_SPATIAL_ROOM, room));
        log("stage=smart_audio_spatial event=user_room_mode user_room=" + room);
    }

    // ---------------- SmartAudio 进程上下文 / 广播同步 ----------------

    private static void scheduleContextInit(Handler handler) {
        handler.post(new Runnable() {
            int attempts;

            @Override public void run() {
                Context context = ActivityThread.currentApplication();
                if (context == null) {
                    if (++attempts < 240) handler.postDelayed(this, 250);
                    return;
                }
                initContext(context, handler);
            }
        });
    }

    private static void initContext(Context context, Handler handler) {
        if (receiverRegistered) return;
        receiverRegistered = true;
        appContext = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        SharedPreferences p = prefs(appContext);
        qualityPreferred = p.getBoolean(KEY_QUALITY_PREF, true);
        spatialMode = clamp(p.getInt(KEY_SPATIAL_MODE, 0), 0, 2);
        spatialRoom = clamp(p.getInt(KEY_SPATIAL_ROOM, 0), 0, 4);
        hvsFault = p.getInt(KEY_HVS_FAULT, 0);
        notifiedHvsFault = p.getInt(KEY_HVS_FAULT_NOTIFIED, 0);
        confirmedSpatialMode = -1;
        confirmedSpatialRoom = -1;
        IntentFilter stateFilter = new IntentFilter();
        stateFilter.addAction(ACTION_STATE);
        stateFilter.addAction(ACTION_HVS_STREAM);
        appContext.registerReceiver(new BroadcastReceiver() {
            @Override public void onReceive(Context ctx, Intent intent) {
                if (intent == null) return;
                String sender = getSentFromPackage();
                if (sender != null && !BT_PACKAGE.equals(sender)
                        && !"android".equals(sender)) {
                    log("stage=smart_audio event=rejected_sender=" + sender);
                    return;
                }
                if (ACTION_HVS_STREAM.equals(intent.getAction())) {
                    handleHvsStreamState(
                            intent.getBooleanExtra(EXTRA_HVS_STREAM_ACTIVE, false),
                            "stream_event");
                    return;
                }
                boolean pref = intent.getBooleanExtra(EXTRA_QUALITY_PREFERRED, qualityPreferred);
                int mode = clamp(intent.getIntExtra(EXTRA_SPATIAL_MODE, spatialMode), 0, 2);
                int room = clamp(intent.getIntExtra(EXTRA_SPATIAL_ROOM, spatialRoom), 0, 4);
                int fault = intent.getIntExtra(EXTRA_HVS_FAULT, hvsFault);
                boolean faultChanged = fault != hvsFault;
                if (faultChanged) hvsFault = fault;
                boolean firstState = confirmedSpatialMode < 0;
                boolean spatialChanged = !firstState
                        && (confirmedSpatialMode != mode || confirmedSpatialRoom != room);
                confirmedSpatialMode = mode;
                confirmedSpatialRoom = room;
                qualityPreferred = pref;
                spatialMode = mode;
                spatialRoom = room;
                if (mode == 0) {
                    pendingIndependentOff = false;
                } else if (spatialChanged) {
                    pendingIndependentOff = true;
                }
                SharedPreferences.Editor editor = prefs(ctx).edit()
                        .putBoolean(KEY_QUALITY_PREF, pref)
                        .putInt(KEY_SPATIAL_MODE, mode)
                        .putInt(KEY_SPATIAL_ROOM, room);
                if (faultChanged) editor.putInt(KEY_HVS_FAULT, fault);
                editor.apply();
                log("stage=smart_audio event=state preferred=" + pref + " spatial=" + mode
                        + " room=" + room + " hvs_fault=" + fault);
                if (hvsFault == 0) {
                    pendingHvsFaultNotify = false;
                    resetHvsFaultNotification(ctx, "recovered");
                } else if (mode == 0) {
                    pendingHvsFaultNotify = false;
                    cancelHvsFaultNotification(ctx, "mode_off");
                } else if (pendingHvsFaultNotify) {
                    maybeNotifyHvsFault(ctx, "state_fault");
                }
                if (intent.hasExtra(EXTRA_HVS_STREAM_ACTIVE)) {
                    boolean active = intent.getBooleanExtra(EXTRA_HVS_STREAM_ACTIVE, false);
                    if (active != hvsImu.isStreamActive()) {
                        handleHvsStreamState(active, "state_sync");
                    }
                }
                scheduleSppSync("state_changed");
                refreshUi();
            }
        }, stateFilter, null, handler, Context.RECEIVER_EXPORTED);
        ensureSppExecutor();
        startSppHeartbeat(handler);
        sendQuery();
    }

    private static void refreshUi() {
        Handler handler = mainHandler;
        if (handler == null) return;
        handler.post(() -> {
            WeakReference<Object> viewRef = qualityViewRef;
            Object view = viewRef != null ? viewRef.get() : null;
            if (view != null) applyQualityView(view, qualityPreferred);
            WeakReference<Object> smartRef = smartHdViewRef;
            Object smartView = smartRef != null ? smartRef.get() : null;
            if (smartView != null) applySmartHdView(smartView, qualityPreferred);
            WeakReference<Object> widgetRef = spatialWidgetRef;
            Object widget = widgetRef != null ? widgetRef.get() : null;
            if (widget != null) refreshSpatialWidget(widget);
        });
    }

    private static void refreshSpatialWidget(Object widget) {
        try {
            // X1(): getSpatialAudioRoomState() -> F5(roomState) 更新空间模式文本，再 G5() 更新关闭/固定/跟随选中态。
            Method refresh = spatialRefreshMethod;
            if (refresh == null) refresh = findMethodDeep(widget.getClass(), "X1");
            if (refresh != null) {
                refresh.setAccessible(true);
                refresh.invoke(widget);
                return;
            }
            Method g5 = findMethodDeep(widget.getClass(), "G5");
            if (g5 != null) {
                g5.setAccessible(true);
                g5.invoke(widget);
                return;
            }
            Method setState = findMethodDeep(widget.getClass(), "setSpatialAudioState", int.class);
            if (setState != null) {
                setState.setAccessible(true);
                setState.invoke(widget, spatialMode);
            }
        } catch (Throwable error) {
            log("stage=smart_audio_spatial event=refresh_failed error=" + error);
        }
    }

    private static void sendQuery() {
        send(new Intent(ACTION_QUERY));
    }

    private static void send(Intent intent) {
        Context context = currentContext();
        if (context == null) return;
        try {
            BroadcastOptions options = BroadcastOptions.makeBasic();
            options.setShareIdentityEnabled(true);
            context.sendBroadcast(intent.setPackage(BT_PACKAGE), null, options.toBundle());
        } catch (Throwable error) {
            log("stage=smart_audio event=send_failed action=" + intent.getAction() + " error=" + error);
        }
    }

    private static Context currentContext() {
        Context context = appContext;
        if (context != null) return context;
        return ActivityThread.currentApplication();
    }

    private static SharedPreferences prefs(Context context) {
        return Prefs.open(context, PREFS, null);
    }

    private static int clamp(int value, int min, int max) {
        return value < min ? min : (value > max ? max : value);
    }

    // ---------------- 反射 / DexKit 辅助 ----------------

    private static Method single(DexKitBridge bridge, MethodMatcher matcher, ClassLoader loader,
                                 String what) {
        try {
            MethodDataList found = bridge.findMethod(FindMethod.create().matcher(matcher));
            if (found == null || found.size() != 1) {
                log("stage=smart_audio event=lookup_failed target=" + what
                        + " matches=" + (found == null ? -1 : found.size()));
                return null;
            }
            MethodData data = found.get(0);
            try {
                return data.getMethodInstance(loader);
            } catch (NoSuchMethodException error) {
                log("stage=smart_audio event=resolve_failed target=" + what);
                return null;
            }
        } catch (Throwable error) {
            log("stage=smart_audio event=lookup_error target=" + what + " error=" + error);
            return null;
        }
    }

    private static String describe(Method method) {
        return method == null ? "null" : method.getDeclaringClass().getName() + "." + method.getName();
    }

    private static void invokeBooleanCallback(Object callback, boolean value) {
        if (callback == null) return;
        try {
            Method method = findBooleanVoidMethod(callback.getClass());
            if (method == null) {
                log("stage=smart_audio_spatial event=callback_not_found class="
                        + callback.getClass().getName());
                return;
            }
            method.setAccessible(true);
            method.invoke(callback, value);
        } catch (Throwable error) {
            log("stage=smart_audio_spatial event=callback_failed error=" + error);
        }
    }

    private static Method findBooleanVoidMethod(Class<?> cls) {
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Method method : c.getDeclaredMethods()) {
                Class<?>[] ps = method.getParameterTypes();
                if (ps.length == 1 && ps[0] == boolean.class
                        && method.getReturnType() == void.class) {
                    return method;
                }
            }
        }
        for (Class<?> itf : cls.getInterfaces()) {
            Method method = findBooleanVoidMethod(itf);
            if (method != null) return method;
        }
        return null;
    }

    private static int intFromModeArg(Object arg) {
        if (arg == null) return -1;
        try {
            Method getMode = findMethodDeep(arg.getClass(), "getMode");
            if (getMode != null) {
                getMode.setAccessible(true);
                Object value = getMode.invoke(arg);
                if (value instanceof Integer) return (Integer) value;
            }
            if (arg instanceof Enum) return ((Enum<?>) arg).ordinal();
        } catch (Throwable error) {
            log("stage=smart_audio_spatial event=mode_arg_failed error=" + error);
        }
        return -1;
    }

    private static Method findMethodDeep(Class<?> cls, String name, Class<?>... params) {
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                return c.getDeclaredMethod(name, params);
            } catch (NoSuchMethodException ignored) {
                // continue up
            }
        }
        return null;
    }

    private static Method findMethodByParams(Class<?> cls, Class<?> returnType, Class<?>... params) {
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Method method : c.getDeclaredMethods()) {
                if (method.getReturnType() != returnType) continue;
                Class<?>[] ps = method.getParameterTypes();
                if (ps.length != params.length) continue;
                boolean match = true;
                for (int i = 0; i < ps.length; i++) {
                    if (ps[i] != params[i]) { match = false; break; }
                }
                if (match) return method;
            }
        }
        return null;
    }
}