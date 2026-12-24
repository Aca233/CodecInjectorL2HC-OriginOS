// 作者：极昼D
package io.github.wxxsfxyzm.codecinjector.probe;

import android.app.ActivityThread;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.SystemClock;

import io.github.libxposed.api.XposedInterface;

import org.luckypray.dexkit.DexKitBridge;
import org.luckypray.dexkit.query.FindMethod;
import org.luckypray.dexkit.query.matchers.MethodMatcher;
import org.luckypray.dexkit.result.MethodData;
import org.luckypray.dexkit.result.MethodDataList;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

/**
 * com.huawei.smartaudio 进程跨版本只读探测（极昼D）。
 *
 * <p>复用主模块的 DexKit 特征匹配思路（按日志字符串/参数/返回类型定位混淆方法），
 * 但只观察、不替换返回值：</p>
 * <ul>
 *   <li>SPP 收发原始字节拆帧、CRC/TLV/IMU 解析并限频日志；</li>
 *   <li>观察主页高清空间音频卡片能力查询、显隐、模式/房间设置；</li>
 *   <li>观察声音质量优先相关门禁返回值；</li>
 *   <li>通过 SmartAudio 已持有的 SPP 通道，按广播命令发送只读 MBB 查询
 *       （spatial / independent spatial / 全部 FeatureMbbState 定义）。</li>
 * </ul>
 */
final class SmartAudioProbe implements ProbeCommands.Handler {
    private static final String FEATURE_STATE_CLASS =
            "com.huawei.audiodevicekit.devicemanager.constant.FeatureMbbState";

    private static volatile ClassLoader appLoader;
    private static volatile Context appContext;
    private static volatile Handler mainHandler;
    private static volatile boolean receiverRegistered;

    // SmartAudio 的 SPP 设备对象与发送方法（由 DexKit 定位，用于只读查询注入）。
    private static volatile Object sppManager;
    private static volatile Method sppSendMethod;
    private static volatile boolean sppReady;
    private static volatile int sppLastState = -1;
    private static volatile boolean sppStateLogged;

    private static final MbbCodec.FrameSplitter RX_SPLITTER = new MbbCodec.FrameSplitter();
    private static final MbbCodec.FrameSplitter TX_SPLITTER = new MbbCodec.FrameSplitter();
    private static final AtomicLong RX_IMU_COUNT = new AtomicLong();
    private static final AtomicLong TX_IMU_COUNT = new AtomicLong();
    private static final AtomicLong RX_AC_COUNT = new AtomicLong();
    private static final AtomicLong TX_AC_COUNT = new AtomicLong();
    private static final AtomicLong RX_AC_BAD = new AtomicLong();
    private static final AtomicLong TX_AC_BAD = new AtomicLong();
    private static final AtomicLong RX_AC_LAST_LOG = new AtomicLong();
    private static final AtomicLong TX_AC_LAST_LOG = new AtomicLong();
    private static final AtomicLong SA_TX_FRAME_COUNT = new AtomicLong();
    private static final AtomicLong SA_RX_FRAME_COUNT = new AtomicLong();
    private static final Set<String> ABILITY_SEEN = new HashSet<>();
    private static final Set<String> MODE_SEEN = new HashSet<>();
    private static final ExecutorService QUERY_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "probe-smartaudio-query");
        t.setDaemon(true);
        return t;
    });

    private SmartAudioProbe() {
    }

    static void installHooks(XposedInterface xposed, String apkPath, ClassLoader loader) {
        appLoader = loader;
        ProbeLog.info("event=sa_install_begin apk=" + apkPath);
        try {
            System.loadLibrary("dexkit");
        } catch (Throwable error) {
            ProbeLog.error("event=sa_dexkit_load_failed err=" + error);
            return;
        }
        try (DexKitBridge bridge = DexKitBridge.create(apkPath)) {
            installSppHooks(xposed, bridge, loader);
            installUiHooks(xposed, bridge, loader);
        } catch (Throwable error) {
            ProbeLog.error("event=sa_dexkit_error err=" + error);
        }
        ProbeLog.info("event=sa_install_done");
    }

    static void attachContext(Context context, Handler handler) {
        if (context == null) return;
        appContext = context.getApplicationContext() != null
                ? context.getApplicationContext() : context;
        mainHandler = handler;
        if (!receiverRegistered) {
            receiverRegistered = true;
            ProbeCommands.register(appContext, new SmartAudioProbe(), handler);
        }
        logSnapshot("context_attached");
    }

    static void scheduleAttachContext() {
        Handler h = new Handler(android.os.Looper.getMainLooper());
        mainHandler = h;
        h.post(new Runnable() {
            int attempts;

            @Override public void run() {
                try {
                    Context context = ActivityThread.currentApplication();
                    if (context == null) {
                        if (++attempts < 160) h.postDelayed(this, 250L);
                        else ProbeLog.error("event=sa_context_unavailable");
                        return;
                    }
                    attachContext(context, h);
                } catch (Throwable error) {
                    ProbeLog.error("event=sa_context_error err=" + error + " attempts=" + attempts);
                    if (++attempts < 160) h.postDelayed(this, 250L);
                }
            }
        });
    }

    // ---------------- SPP 原始通道观察 ----------------

    private static void installSppHooks(XposedInterface xposed, DexKitBridge bridge,
            ClassLoader loader) {
        Method state = single(bridge, MethodMatcher.create()
                .usingStrings("Data connection State => ready (SPP)")
                .returnType("void")
                .paramTypes("int"), loader, "spp_state");
        Method onData = single(bridge, MethodMatcher.create()
                .usingStrings("dealWithData null == mChannel")
                .returnType("void")
                .paramTypes("byte[]"), loader, "spp_on_data");
        Method connect = single(bridge, MethodMatcher.create()
                .usingStrings("Please config UUID before connection")
                .returnType("boolean")
                .paramTypes(), loader, "spp_connect");

        Class<?> sppClass = state != null ? state.getDeclaringClass()
                : (onData != null ? onData.getDeclaringClass() : null);
        Method send = null;
        if (sppClass != null) {
            send = findMethodByParams(sppClass, boolean.class, byte[].class);
            if (send != null) {
                send.setAccessible(true);
                sppSendMethod = send;
            }
        }

        if (state != null) {
            xposed.hook(state)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object manager = chain.getThisObject();
                        int value = -1;
                        try {
                            Object arg = chain.getArg(0);
                            if (arg instanceof Number) value = ((Number) arg).intValue();
                        } catch (Throwable ignored) {
                        }
                        if (manager != null) sppManager = manager;
                        Object result = chain.proceed();
                        try {
                            updateSppState(value);
                        } catch (Throwable error) {
                            ProbeLog.error("event=sa_spp_state_log_error err=" + error);
                        }
                        return result;
                    });
            ProbeLog.info("event=sa_hook target=spp_state method=" + describe(state));
        } else {
            ProbeLog.error("event=sa_lookup_failed target=spp_state");
        }

        if (onData != null) {
            xposed.hook(onData)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        try {
                            Object manager = chain.getThisObject();
                            if (manager != null && sppManager == null) sppManager = manager;
                            Object arg = chain.getArg(0);
                            if (arg instanceof byte[]) onSppRx((byte[]) arg);
                        } catch (Throwable error) {
                            ProbeLog.error("event=sa_rx_log_error err=" + error);
                        }
                        return chain.proceed();
                    });
            ProbeLog.info("event=sa_hook target=spp_on_data method=" + describe(onData));
        } else {
            ProbeLog.error("event=sa_lookup_failed target=spp_on_data");
        }

        if (send != null) {
            xposed.hook(send)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        try {
                            Object arg = chain.getArg(0);
                            if (arg instanceof byte[]) onSppTx((byte[]) arg);
                        } catch (Throwable error) {
                            ProbeLog.error("event=sa_tx_log_error err=" + error);
                        }
                        Object result = chain.proceed();
                        try {
                            if (Boolean.FALSE.equals(result)) {
                                ProbeLog.info("event=sa_tx_result ok=0");
                            }
                        } catch (Throwable ignored) {
                        }
                        return result;
                    });
            ProbeLog.info("event=sa_hook target=spp_send method=" + describe(send));
        } else {
            ProbeLog.error("event=sa_lookup_failed target=spp_send");
        }

        if (connect != null) {
            xposed.hook(connect)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        ProbeLog.info("event=sa_spp_connect_called");
                        Object result = chain.proceed();
                        ProbeLog.info("event=sa_spp_connect_result result=" + result);
                        return result;
                    });
            ProbeLog.info("event=sa_hook target=spp_connect method=" + describe(connect));
        }
    }

    private static void updateSppState(int state) {
        sppLastState = state;
        boolean ready = state == 3;
        boolean changed = ready != sppReady || !sppStateLogged;
        sppReady = ready;
        sppStateLogged = true;
        if (changed) {
            ProbeLog.info("event=sa_spp_state state=" + state + " ready=" + ready);
        }
    }

    private static void onSppRx(byte[] chunk) {
        if (!sppReady && chunk != null && chunk.length > 0) {
            // 状态回调可能早于本模块 hook 安装；收到真实 SPP 数据即可确认通道可用。
            sppReady = true;
            ProbeLog.info("event=sa_spp_ready_inferred_from_rx");
        }
        List<byte[]> frames = RX_SPLITTER.feed(chunk);
        for (byte[] frame : frames) {
            SA_RX_FRAME_COUNT.incrementAndGet();
            logMbb("sa_rx", frame, true);
        }
    }

    private static void onSppTx(byte[] chunk) {
        List<byte[]> frames = TX_SPLITTER.feed(chunk);
        for (byte[] frame : frames) {
            SA_TX_FRAME_COUNT.incrementAndGet();
            logMbb("sa_tx", frame, false);
        }
    }

    private static void logMbb(String direction, byte[] frame, boolean rx) {
        int svc = MbbCodec.service(frame);
        int cmd = MbbCodec.command(frame);
        boolean crcOk = MbbCodec.verifyCrc(frame);
        if (svc == MbbCodec.SVC_MBB && cmd == MbbCodec.CMD_IMU_DATA) {
            AtomicLong counter = rx ? RX_IMU_COUNT : TX_IMU_COUNT;
            long n = counter.incrementAndGet();
            if (n <= 2 || n % 100 == 0) {
                float[] imu = MbbCodec.parseImu(frame);
                ProbeLog.info("event=" + direction + "_imu n=" + n
                        + (imu == null ? " parse=null"
                        : " order=" + (int) imu[0] + " f=" + imu[1] + "," + imu[2]
                          + "," + imu[3] + "," + imu[4]));
            }
            return;
        }
        if (svc == MbbCodec.SVC_MBB && cmd == MbbCodec.CMD_AC_DATA) {
            AtomicLong counter = rx ? RX_AC_COUNT : TX_AC_COUNT;
            AtomicLong bad = rx ? RX_AC_BAD : TX_AC_BAD;
            long n = counter.incrementAndGet();
            if (!crcOk) bad.incrementAndGet();
            long now = System.currentTimeMillis();
            AtomicLong last = rx ? RX_AC_LAST_LOG : TX_AC_LAST_LOG;
            long prev = last.get();
            if (n <= 2 || now - prev >= 5000 && last.compareAndSet(prev, now)) {
                ProbeLog.info("event=" + direction + "_ac_summary n=" + n
                        + " bad=" + bad.get() + " len=" + frame.length + " crc=" + (crcOk ? 1 : 0));
            }
            return;
        }
        ProbeLog.info("event=" + direction + " " + MbbCodec.describeFrame(frame)
                + " raw=" + MbbCodec.hex(frame));
    }

    // ---------------- 高清空间音频 / 质量优先 UI 观察（只读，不改返回值） ----------------

    private static void installUiHooks(XposedInterface xposed, DexKitBridge bridge,
            ClassLoader loader) {
        // 设备能力：DeviceStateManager.getFunctionAbility(mac, tag, default)
        Method ability = single(bridge, MethodMatcher.create()
                .usingStrings("getFunctionAbility mac : ")
                .returnType("int")
                .paramTypes("java.lang.String", "java.lang.String", "int"), loader,
                "device_ability");
        if (ability == null) {
            ability = single(bridge, MethodMatcher.create()
                    .usingStrings("getFunctionAbility from cache mac : ")
                    .returnType("int")
                    .paramTypes("java.lang.String", "java.lang.String", "int"), loader,
                    "device_ability_cache");
        }
        if (ability != null) {
            final Method target = ability;
            xposed.hook(target)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object result = chain.proceed();
                        try {
                            String key = String.valueOf(chain.getArg(0)) + "|"
                                    + String.valueOf(chain.getArg(1)) + "|"
                                    + String.valueOf(chain.getArg(2)) + "|" + result;
                            boolean log;
                            synchronized (ABILITY_SEEN) {
                                log = ABILITY_SEEN.size() < 200 && ABILITY_SEEN.add(key);
                            }
                            if (log) {
                                ProbeLog.info("event=sa_device_ability mac=" + chain.getArg(0)
                                        + " tag=" + chain.getArg(1)
                                        + " default=" + chain.getArg(2) + " result=" + result);
                            }
                        } catch (Throwable error) {
                            ProbeLog.error("event=sa_ability_log_error err=" + error);
                        }
                        return result;
                    });
            ProbeLog.info("event=sa_hook target=device_ability method=" + describe(target));
        } else {
            ProbeLog.info("event=sa_lookup_failed target=device_ability");
        }

        // SpatialAudioWidget.X5(boolean)：卡片显隐最终入口
        Method show = single(bridge, MethodMatcher.create()
                .usingStrings("isShowIndHvs = %s, isShow = %s")
                .returnType("void")
                .paramTypes("boolean"), loader, "spatial_show");
        if (show != null) {
            xposed.hook(show)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        ProbeLog.info("event=sa_spatial_show arg=" + chain.getArg(0));
                        return chain.proceed();
                    });
            ProbeLog.info("event=sa_hook target=spatial_show method=" + describe(show));
        }

        // SpatialAudioWidget.Xl(boolean)：独立 HVS 回调入口
        Method indCallback = single(bridge, MethodMatcher.create()
                .usingStrings("spatial audio already active, skip hideWidget from INDHVS callback")
                .returnType("void")
                .paramTypes("boolean"), loader, "spatial_ind_callback");
        if (indCallback != null) {
            xposed.hook(indCallback)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        ProbeLog.info("event=sa_spatial_indhvs_callback arg=" + chain.getArg(0));
                        return chain.proceed();
                    });
            ProbeLog.info("event=sa_hook target=spatial_ind_callback method="
                    + describe(indCallback));
        }

        // SpatialAudioWidget.setIndHvs / setIndHvsFromMbb：独立空间音频 UI 分支切换
        if (show != null) {
            Class<?> widgetClass = show.getDeclaringClass();
            Method setIndHvs = findMethodDeep(widgetClass, "setIndHvs", boolean.class);
            Method setIndHvsMbb = findMethodDeep(widgetClass, "setIndHvsFromMbb", boolean.class);
            hookBooleanObserver(xposed, setIndHvs, "sa_spatial_set_indhvs");
            hookBooleanObserver(xposed, setIndHvsMbb, "sa_spatial_set_indhvs_mbb");
        }

        // SpatialAudioWidget 刷新入口
        Method refresh = single(bridge, MethodMatcher.create()
                .usingStrings("spatialAudioRoomState = %s")
                .returnType("void")
                .paramTypes(), loader, "spatial_refresh");
        if (refresh != null) {
            xposed.hook(refresh)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        ProbeLog.info("event=sa_spatial_widget_refresh");
                        return chain.proceed();
                    });
            ProbeLog.info("event=sa_hook target=spatial_refresh method=" + describe(refresh));
        }

        // SPP 连接状态回调 onSppConnected:%s
        Method sppConnectCb = single(bridge, MethodMatcher.create()
                .declaredClass("com.huawei.audiodevicekit.spatialaudio.ui.widget.SpatialAudioWidget")
                .usingStrings("onSppConnected:%s")
                .returnType("void")
                .paramTypes("boolean"), loader, "spatial_spp_connected");
        if (sppConnectCb != null) {
            hookBooleanObserver(xposed, sppConnectCb, "sa_spatial_widget_spp_connected");
        }

        // 独立空间音频分支门禁 yn(String)
        Method isSupportInd = single(bridge, MethodMatcher.create()
                .usingStrings("isSupport INDHVS: %s")
                .returnType("void")
                .paramTypes("java.lang.String"), loader, "spatial_support_indhvs");
        if (isSupportInd != null) {
            xposed.hook(isSupportInd)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        ProbeLog.info("event=sa_spatial_support_indhvs arg=" + chain.getArg(0));
                        return chain.proceed();
                    });
            ProbeLog.info("event=sa_hook target=spatial_support_indhvs method="
                    + describe(isSupportInd));
        }

        // 设置/读取高清空间音频模式与房间
        Method setMode = single(bridge, MethodMatcher.create()
                .usingStrings("setSpatialAudio()")
                .returnType("boolean"), loader, "spatial_set_mode");
        if (setMode != null) {
            xposed.hook(setMode)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        try {
                            Object modeArg = chain.getArgs().size() > 1 ? chain.getArg(1) : null;
                            ProbeLog.info("event=sa_spatial_set_mode arg=" + modeArg
                                    + " details=" + describeObjectValues(modeArg));
                        } catch (Throwable error) {
                            ProbeLog.error("event=sa_set_mode_log_error err=" + error);
                        }
                        Object result = chain.proceed();
                        ProbeLog.info("event=sa_spatial_set_mode_result result=" + result);
                        return result;
                    });
            ProbeLog.info("event=sa_hook target=spatial_set_mode method=" + describe(setMode));
        }
        Method getMode = single(bridge, MethodMatcher.create()
                .usingStrings("getSpatialAudioState()")
                .returnType("int")
                .paramTypes("java.lang.String"), loader, "spatial_get_mode");
        if (getMode != null) {
            xposed.hook(getMode)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object result = chain.proceed();
                        String key = "mode=" + result;
                        boolean log;
                        synchronized (MODE_SEEN) {
                            log = MODE_SEEN.add(key);
                        }
                        if (log) ProbeLog.info("event=sa_spatial_get_mode result=" + result);
                        return result;
                    });
            ProbeLog.info("event=sa_hook target=spatial_get_mode method=" + describe(getMode));
        }
        Method setRoom = single(bridge, MethodMatcher.create()
                .usingStrings("setSpatialAudioRoomState()")
                .returnType("boolean"), loader, "spatial_set_room");
        if (setRoom != null) {
            xposed.hook(setRoom)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        ProbeLog.info("event=sa_spatial_set_room arg=" + chain.getArg(0));
                        Object result = chain.proceed();
                        ProbeLog.info("event=sa_spatial_set_room_result result=" + result);
                        return result;
                    });
            ProbeLog.info("event=sa_hook target=spatial_set_room method=" + describe(setRoom));
        }
        Method getRoom = single(bridge, MethodMatcher.create()
                .usingStrings("getSpatialAudioRoomState()")
                .returnType("int")
                .paramTypes("java.lang.String"), loader, "spatial_get_room");
        if (getRoom != null) {
            xposed.hook(getRoom)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object result = chain.proceed();
                        String key = "room=" + result;
                        boolean log;
                        synchronized (MODE_SEEN) {
                            log = MODE_SEEN.add(key);
                        }
                        if (log) ProbeLog.info("event=sa_spatial_get_room result=" + result);
                        return result;
                    });
            ProbeLog.info("event=sa_hook target=spatial_get_room method=" + describe(getRoom));
        }

        // 音质偏好：SmartHdView 创建与 SoundQuality 门禁
        Method smartHdJ5 = single(bridge, MethodMatcher.create()
                .usingStrings("onCardCreate isNeedAppSetHighQuality:")
                .returnType("void")
                .paramTypes("android.os.Bundle"), loader, "smart_hd_j5");
        if (smartHdJ5 != null) {
            xposed.hook(smartHdJ5)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object result = chain.proceed();
                        try {
                            Object view = chain.getThisObject();
                            Object vis = view.getClass().getMethod("getVisibility").invoke(view);
                            ProbeLog.info("event=sa_quality_smart_hd_created visibility=" + vis);
                        } catch (Throwable error) {
                            ProbeLog.info("event=sa_quality_smart_hd_created visibility_err=" + error);
                        }
                        return result;
                    });
            ProbeLog.info("event=sa_hook target=smart_hd_j5 method=" + describe(smartHdJ5));
        }
        String sqClass = "com.huawei.audiodevicekit.devicemanager.bean.SoundQuality";
        Method smartHdInQuality = single(bridge, MethodMatcher.create()
                .declaredClass(sqClass)
                .name("isSmartHdInQualityActivity")
                .returnType("boolean")
                .paramTypes(), loader, "sound_quality_smart_hd_in_quality");
        if (smartHdInQuality != null) {
            xposed.hook(smartHdInQuality)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object result = chain.proceed();
                        ProbeLog.info("event=sa_quality_is_smart_hd_in_quality result=" + result);
                        return result;
                    });
            ProbeLog.info("event=sa_hook target=sound_quality_smart_hd_in_quality method="
                    + describe(smartHdInQuality));
        }
        Method hideOnOtherPhone = single(bridge, MethodMatcher.create()
                .declaredClass(sqClass)
                .name("isNeedHideHeadSetsSmartHDOnOtherPhone")
                .returnType("boolean")
                .paramTypes(), loader, "sound_quality_hide_smart_hd_other_phone");
        if (hideOnOtherPhone != null) {
            xposed.hook(hideOnOtherPhone)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object result = chain.proceed();
                        ProbeLog.info("event=sa_quality_hide_smart_hd_other_phone result=" + result);
                        return result;
                    });
            ProbeLog.info("event=sa_hook target=sound_quality_hide_smart_hd_other_phone method="
                    + describe(hideOnOtherPhone));
        }
    }

    private static void hookBooleanObserver(XposedInterface xposed, Method method, String event) {
        if (method == null) return;
        xposed.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    ProbeLog.info("event=" + event + " arg=" + chain.getArg(0));
                    return chain.proceed();
                });
        ProbeLog.info("event=sa_hook target=" + event + " method=" + describe(method));
    }

    // ---------------- 广播命令：通过 SmartAudio 现有 SPP 通道发只读查询 ----------------

    @Override public void onProbeCommand(Context ctx, String action, Intent intent) {
        if (ProbeCommands.SNAPSHOT.equals(action)
                || ProbeCommands.BT_SNAPSHOT.equals(action)
                || ProbeCommands.SA_FEATURE_DUMP.equals(action)) {
            if (ProbeCommands.SA_FEATURE_DUMP.equals(action)) {
                dumpFeatureDefinitions(intent);
                return;
            }
            logSnapshot("command");
            return;
        }
        String label;
        byte[] frame;
        if (ProbeCommands.MBB_SPATIAL_QUERY.equals(action)) {
            label = "sa_spatial_query";
            frame = MbbCodec.spatialQuery();
        } else if (ProbeCommands.MBB_INDHVS_STATUS.equals(action)) {
            label = "sa_indhvs_status";
            frame = MbbCodec.independentStatusQuery();
        } else if (ProbeCommands.MBB_INDHVS_ABILITY.equals(action)) {
            label = "sa_indhvs_ability";
            frame = MbbCodec.independentAbilityQuery();
        } else if (ProbeCommands.MBB_INDHVS_SET_MODE.equals(action)) {
            int mode = intent.getIntExtra("mode", 0);
            if (mode < 0 || mode > 2) {
                ProbeLog.error("event=mbb_invalid_param action=" + action + " mode=" + mode);
                return;
            }
            label = "sa_indhvs_set_mode_" + mode;
            frame = MbbCodec.independentSetMode(mode);
        } else if (ProbeCommands.MBB_INDHVS_SET_ROOM.equals(action)) {
            int room = intent.getIntExtra("room", 0);
            if (room < 0 || room > 3) {
                ProbeLog.error("event=mbb_invalid_param action=" + action + " room=" + room);
                return;
            }
            label = "sa_indhvs_set_room_" + room;
            frame = MbbCodec.independentSetRoom(room);
        } else if (ProbeCommands.MBB_FEATURE_STATUS.equals(action)) {
            int feature = intent.getIntExtra("feature", MbbCodec.INDEPENDENT_SPATIAL_FEATURE);
            label = "sa_feature_status_" + feature;
            frame = MbbCodec.featureStateQuery(feature);
        } else if (ProbeCommands.MBB_FEATURE_SWEEP.equals(action)) {
            int start = intent.getIntExtra("start", 0);
            int end = intent.getIntExtra("end", 63);
            long delay = Math.max(80L, intent.getLongExtra("delayMs", 200L));
            submitSweepViaSmartAudio(start, end, delay);
            return;
        } else if (ProbeCommands.MBB_RAW_SEND.equals(action)) {
            byte[] raw = MbbCodec.parseHex(intent.getStringExtra("hex"));
            if (raw == null) {
                ProbeLog.error("event=mbb_raw_send_error err=bad_hex raw="
                        + intent.getStringExtra("hex"));
                return;
            }
            sendViaSmartAudio(raw, "sa_raw");
            return;
        } else {
            ProbeLog.info("event=sa_unknown_action action=" + action);
            return;
        }
        sendViaSmartAudio(frame, label);
    }

    private static void submitSweepViaSmartAudio(int start, int end, long delayMs) {
        QUERY_EXECUTOR.execute(() -> {
            for (int feature = Math.max(0, start);
                    feature <= Math.min(255, end); feature++) {
                byte[] frame = MbbCodec.featureStateQuery(feature);
                boolean ok = sendViaSmartAudio(frame, "sa_sweep_" + feature);
                if (!ok) {
                    ProbeLog.error("event=sa_sweep_stop feature=" + feature + " err=not_sent");
                    return;
                }
                try {
                    Thread.sleep(delayMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
            ProbeLog.info("event=sa_sweep_done start=" + start + " end=" + end);
        });
    }

    private static boolean sendViaSmartAudio(byte[] frame, String label) {
        if (frame == null) return false;
        ProbeLog.info("event=sa_tx_request label=" + label + " spp_ready=" + sppReady
                + " state=" + sppLastState + " raw=" + MbbCodec.hex(frame));
        Object manager = sppManager;
        Method send = sppSendMethod;
        if (!sppReady || manager == null || send == null) {
            ProbeLog.error("event=sa_tx_error label=" + label
                    + " err=no_spp_channel ready=" + sppReady
                    + " manager=" + (manager != null) + " send=" + (send != null));
            return false;
        }
        try {
            send.setAccessible(true);
            Object result = send.invoke(manager, frame);
            ProbeLog.info("event=sa_tx_result label=" + label + " result=" + result);
            return !Boolean.FALSE.equals(result);
        } catch (Throwable error) {
            ProbeLog.error("event=sa_tx_error label=" + label + " err=" + error);
            return false;
        }
    }

    /**
     * 枚举 SmartAudio 的 FeatureMbbState.values()，打印每个 feature 的 key 及其官方
     * getSwitchMbb（状态查询）/ queryAbilityMbb（能力查询）TLV，并可通过当前 SPP 通道
     * 只读发送查询。kind=state（默认）| ability | both | none。
     */
    private static void dumpFeatureDefinitions(Intent intent) {
        String kind = intent.getStringExtra("kind");
        if (kind == null || kind.trim().isEmpty()) kind = "state";
        kind = kind.trim().toLowerCase();
        long delay = Math.max(80L, intent.getLongExtra("delayMs", 200L));
        final String finalKind = kind;
        final long finalDelay = delay;
        final ClassLoader loader = appLoader;
        QUERY_EXECUTOR.execute(() -> {
            try {
                Class<?> cls = Class.forName(FEATURE_STATE_CLASS, true, loader);
                Map<String, Object> named = collectFeatureStates(cls);
                ProbeLog.info("event=sa_feature_dump_count count=" + named.size()
                        + " kind=" + finalKind + " spp_ready=" + sppReady);
                for (Map.Entry<String, Object> e : named.entrySet()) {
                    Object state = e.getValue();
                    if (state == null) continue;
                    int key = -999;
                    byte[] stateTlv = new byte[0];
                    byte[] abilityTlv = new byte[0];
                    try {
                        Object k = cls.getMethod("getFeatureKey").invoke(state);
                        if (k instanceof Number) key = ((Number) k).intValue();
                    } catch (Throwable ignored) {
                    }
                    try {
                        Object v = cls.getMethod("getSwitchMbb").invoke(state);
                        if (v instanceof byte[]) stateTlv = (byte[]) v;
                    } catch (Throwable ignored) {
                    }
                    try {
                        Object v = cls.getMethod("queryAbilityMbb").invoke(state);
                        if (v instanceof byte[]) abilityTlv = (byte[]) v;
                    } catch (Throwable ignored) {
                    }
                    ProbeLog.info("event=sa_feature_def name=" + e.getKey() + " key=" + key
                            + " state_tlv=" + MbbCodec.hex(stateTlv)
                            + " ability_tlv=" + MbbCodec.hex(abilityTlv));
                    boolean wantState = !"ability".equals(finalKind) && !"none".equals(finalKind);
                    boolean wantAbility = "ability".equals(finalKind) || "both".equals(finalKind);
                    if (wantState && stateTlv.length > 0) {
                        byte[] frame = MbbCodec.buildFrame(MbbCodec.CMD_ABILITY_QUERY, stateTlv);
                        sendViaSmartAudio(frame, "sa_def_" + e.getKey() + "_state");
                        sleepQuietly(finalDelay);
                    }
                    if (wantAbility && abilityTlv.length > 0) {
                        byte[] frame = MbbCodec.buildFrame(MbbCodec.CMD_ABILITY_QUERY, abilityTlv);
                        sendViaSmartAudio(frame, "sa_def_" + e.getKey() + "_ability");
                        sleepQuietly(finalDelay);
                    }
                }
                ProbeLog.info("event=sa_feature_dump_done");
            } catch (Throwable error) {
                ProbeLog.error("event=sa_feature_dump_error err=" + error);
            }
        });
    }

    private static Map<String, Object> collectFeatureStates(Class<?> cls) {
        Map<String, Object> byName = new LinkedHashMap<>();
        Set<Object> seen = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
        for (Field f : cls.getDeclaredFields()) {
            if (!Modifier.isStatic(f.getModifiers())) continue;
            if (!cls.isAssignableFrom(f.getType())) continue;
            try {
                f.setAccessible(true);
                Object value = f.get(null);
                if (value != null && seen.add(value)) byName.put(f.getName(), value);
            } catch (Throwable ignored) {
            }
        }
        try {
            Object arr = cls.getMethod("values").invoke(null);
            if (arr instanceof Object[]) {
                int i = 0;
                for (Object value : (Object[]) arr) {
                    if (value != null && seen.add(value)) {
                        String name = "value_" + i;
                        try {
                            Object n = value.getClass().getMethod("name").invoke(value);
                            if (n != null) name = String.valueOf(n);
                        } catch (Throwable ignored) {
                        }
                        byName.put(name, value);
                    }
                    i++;
                }
            }
        } catch (Throwable ignored) {
        }
        return byName;
    }

    private static void logSnapshot(String reason) {
        try {
            ProbeLog.info("event=sa_snapshot reason=" + reason
                    + " spp_ready=" + sppReady + " spp_state=" + sppLastState
                    + " manager=" + (sppManager != null)
                    + " send_method=" + describe(sppSendMethod)
                    + " rx_frames=" + SA_RX_FRAME_COUNT.get()
                    + " tx_frames=" + SA_TX_FRAME_COUNT.get()
                    + " rx_imu=" + RX_IMU_COUNT.get()
                    + " rx_ac=" + RX_AC_COUNT.get());
            Context context = appContext;
            if (context != null) {
                try {
                    android.content.pm.PackageInfo pi = context.getPackageManager()
                            .getPackageInfo("com.huawei.smartaudio", 0);
                    ProbeLog.info("event=sa_snapshot package=com.huawei.smartaudio versionName="
                            + pi.versionName + " versionCode=" + pi.getLongVersionCode());
                } catch (Throwable error) {
                    ProbeLog.info("event=sa_snapshot package_error=" + error);
                }
                try {
                    BluetoothManager bm = context.getSystemService(BluetoothManager.class);
                    BluetoothAdapter ad = bm != null ? bm.getAdapter() : null;
                    if (ad != null) {
                        ProbeLog.info("event=sa_snapshot bt_enabled=" + ad.isEnabled()
                                + " bt_state=" + ad.getState() + " bt_name=" + ad.getName());
                    }
                } catch (Throwable error) {
                    ProbeLog.info("event=sa_snapshot bt_error=" + error);
                }
            }
        } catch (Throwable error) {
            ProbeLog.error("event=sa_snapshot_error err=" + error);
        }
    }

    // ---------------- 跨版本符号解析与反射辅助 ----------------

    private static Method single(DexKitBridge bridge, MethodMatcher matcher,
            ClassLoader loader, String what) {
        try {
            MethodDataList found = bridge.findMethod(FindMethod.create().matcher(matcher));
            if (found == null || found.size() != 1) {
                ProbeLog.info("event=sa_lookup_failed target=" + what
                        + " matches=" + (found == null ? -1 : found.size()));
                return null;
            }
            MethodData data = found.get(0);
            try {
                return data.getMethodInstance(loader);
            } catch (NoSuchMethodException error) {
                ProbeLog.error("event=sa_resolve_failed target=" + what + " err=" + error);
                return null;
            }
        } catch (Throwable error) {
            ProbeLog.error("event=sa_lookup_error target=" + what + " err=" + error);
            return null;
        }
    }

    private static Method findMethodByParams(Class<?> cls, Class<?> returnType,
            Class<?>... params) {
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Method method : c.getDeclaredMethods()) {
                if (method.getReturnType() != returnType) continue;
                Class<?>[] ps = method.getParameterTypes();
                if (ps.length != params.length) continue;
                boolean match = true;
                for (int i = 0; i < ps.length; i++) {
                    if (ps[i] != params[i]) {
                        match = false;
                        break;
                    }
                }
                if (match) return method;
            }
        }
        return null;
    }

    private static Method findMethodDeep(Class<?> cls, String name, Class<?>... params) {
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                return c.getDeclaredMethod(name, params);
            } catch (NoSuchMethodException ignored) {
            }
        }
        return null;
    }

    private static String describe(Method m) {
        return m == null ? "null"
                : m.getDeclaringClass().getName() + "." + m.getName();
    }

    private static String describeObjectValues(Object obj) {
        if (obj == null) return "null";
        StringBuilder sb = new StringBuilder(obj.getClass().getName()).append('{');
        for (Method m : obj.getClass().getDeclaredMethods()) {
            if (m.getParameterTypes().length != 0) continue;
            String n = m.getName();
            if (!(n.startsWith("get") || n.equals("toString") || n.equals("name")
                    || n.equals("ordinal"))) continue;
            try {
                m.setAccessible(true);
                if (sb.length() > 0) sb.append(' ');
                sb.append(n).append('=').append(m.invoke(obj));
            } catch (Throwable ignored) {
            }
        }
        return sb.append('}').toString();
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}