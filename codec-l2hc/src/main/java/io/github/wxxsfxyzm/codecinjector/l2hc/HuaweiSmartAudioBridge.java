// 作者：极昼D
package io.github.wxxsfxyzm.codecinjector.l2hc;

import static io.github.wxxsfxyzm.codecinjector.l2hc.HvsSmartAudioNotifications.*;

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
import android.widget.Toast;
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
 * 在蓝牙进程的 CodecInjector native 里。两者通过显式广播 IPC（BLUETOOTH_CONNECT
 * 权限 receiver + getSentFromPackage 校验），避免在 SmartAudio 进程加载 libcodecinjector.so。</p>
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
    // HVS-Q1：蓝牙进程是唯一 HVS 状态机；SmartAudio 只做 SPP 代理收发（极昼D）。
    public static final String ACTION_SPP_TX = ACTION_PREFIX + "SMART_AUDIO_SPP_TX";
    public static final String ACTION_SPP_RX = ACTION_PREFIX + "SMART_AUDIO_SPP_RX";
    public static final String ACTION_SPP_TX_RESULT = ACTION_PREFIX + "SMART_AUDIO_SPP_TX_RESULT";
    // SmartAudio 桥接通知蓝牙进程：发送 Hiecho AudioMgmt 场景（17=空间低延迟，0=恢复）（极昼D）。
    public static final String ACTION_HIECHO_SCENE = ACTION_PREFIX + "HIECHO_AUDIO_SCENE";
    public static final String EXTRA_HIECHO_SCENE = "hiecho_scene";
    public static final String EXTRA_SPP_READY = "spp_ready";
    public static final String EXTRA_SPP_EPOCH = "spp_epoch";
    public static final String EXTRA_SPP_FRAME = "spp_frame";
    public static final String EXTRA_SPP_TX_ID = "spp_tx_id";
    public static final String EXTRA_SPP_TX_OK = "spp_tx_ok";

    public static final String EXTRA_QUALITY_PREFERRED = "quality_preferred";
    public static final String EXTRA_QUALITY_MODE = "quality_mode";
    public static final String EXTRA_HVS_ENABLED = "hvs_enabled";
    public static final String EXTRA_HVS_MODE = "hvs_mode";
    public static final String EXTRA_SPATIAL_MODE = "spatial_mode";
    public static final String EXTRA_SPATIAL_ROOM = "spatial_room";
    // HVS fail-closed 故障码：0=正常，1=LIB_UNAVAILABLE，2=ASSET_MISSING，3=ROOM_SIZE_BAD，4=SETPARA_FAILED，5=INIT_FAILED（极昼D）。
    public static final String EXTRA_HVS_FAULT = "hvs_fault";
    // HVS 开启触发自动切换声音质量优先时的一次性提示标记（极昼D）。
    public static final String EXTRA_QUALITY_AUTO_HVS = "quality_auto_hvs";
    // HVS 目标设备地址，用于 SmartAudio 侧把空间音频 UI/SPP 代理限制在目标设备。
    public static final String EXTRA_HVS_TARGET_ADDR = "hvs_target_addr";
    // 目标耳机真实蓝牙连接状态；用于区分“原厂状态机误判未连接”与“耳机确实已断开”（极昼D）。
    public static final String EXTRA_HVS_TARGET_CONNECTED = "hvs_target_connected";
    // 联动回退：外置资产为空且内置资产关闭/不可用 → 放行普通（独立）空间音频卡片（极昼D）。
    public static final String EXTRA_HVS_FALLBACK = "hvs_fallback_independent";
    // SmartAudio SPP 代理对端设备地址，用于蓝牙进程过滤非目标设备帧。
    public static final String EXTRA_SPP_MAC = "spp_mac";

    private static final String TAG = "CodecInjectorSmartAudio";
    private static final String PREFS = "codecinjector_smart_audio";
    static final String KEY_QUALITY_PREF = "quality_preferred";
    static final String KEY_SPATIAL_MODE = "spatial_mode";
    static final String KEY_SPATIAL_ROOM = "spatial_room";
    static final String KEY_HVS_ENABLED = "hvs_enabled";
    static final String KEY_HVS_TARGET = "hvs_target_addr";
    static final String KEY_HVS_TARGET_CONNECTED = "hvs_target_connected";
    static final String KEY_HVS_FALLBACK = "hvs_fallback_independent";

    static volatile boolean qualityPreferred = true;
    static volatile int spatialMode;   // 0=OFF, 1=FOLLOW, 2=FIXED
    static volatile int spatialRoom;
    static volatile boolean hvsEnabled;
    static volatile String hvsTargetAddr;
    static volatile boolean hvsTargetConnected;
    // true=无可用 HVS 资产，SmartAudio 走普通（独立）空间音频卡片形态（极昼D）。
    static volatile boolean hvsFallbackIndependent;
    static volatile ClassLoader appLoader;
    // 部分耳机开启独立空间音频时会与 L2HC 互斥并回落到 AAC；
    // 本 ROM 上 AAC→L2HC 原地重配置失败时，可能把 A2DP 移出音频策略、造成扬声器出声。
    // 因此在开启高清空间音频（或调整模式/声场）时，需要额外关闭耳机侧独立空间音频开关。
    static int confirmedSpatialMode = -1;
    static int confirmedSpatialRoom = -1;
    static volatile Context appContext;
    static volatile Handler mainHandler;
    static volatile boolean receiverRegistered;
    static volatile WeakReference<Object> qualityViewRef;
    static volatile WeakReference<Object> smartHdViewRef;
    static volatile WeakReference<Object> spatialWidgetRef;
    static volatile boolean spatialAbilityLogged;
    // 主页卡片刷新方法（原 X1()，用日志字符串 spatialAudioRoomState = %s 定位），用于把空间模式文本与选中态刷新出来。
    static volatile Method spatialRefreshMethod;

    // HVS 流/Follow 状态与决策统一由蓝牙进程 L2hcMbbSpatial 持有；本进程只保留 UI 状态与 SPP 代理（极昼D）。

    static void log(String message) {
        Log.w(TAG, message);
    }

    /** 在 SmartAudio 进程加载 dexkit 并安装跨版本 hook（由 L2hcFeature.onPackage 调用）。 */
    static void install(XposedInterface xposed, String apkPath, ClassLoader loader) {
        log("stage=smart_audio event=install_begin");
        appLoader = loader;
        try {
            System.loadLibrary("dexkit");
        } catch (Throwable error) {
            log("stage=smart_audio event=dexkit_load_failed error=" + error);
            return;
        }
        Handler handler = new Handler(Looper.getMainLooper());
        mainHandler = handler;
        try (DexKitBridge bridge = DexKitBridge.create(apkPath)) {
            HvsSmartAudioUiHooks.installQualityHooks(xposed, bridge, loader);
            HvsSmartAudioUiHooks.installSpatialHooks(xposed, bridge, loader);
            HvsSmartAudioSppProxy.installSppProxyHooks(xposed, bridge, loader);
        } catch (Throwable error) {
            log("stage=smart_audio event=dexkit_error error=" + error);
        }
        scheduleContextInit(handler);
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
        appContext = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        SharedPreferences p = prefs(appContext);
        qualityPreferred = p.getBoolean(KEY_QUALITY_PREF, true);
        spatialMode = clamp(p.getInt(KEY_SPATIAL_MODE, 0), 0, 2);
        spatialRoom = clamp(p.getInt(KEY_SPATIAL_ROOM, 0), 0, 4);
        hvsEnabled = p.getBoolean(KEY_HVS_ENABLED, false);
        hvsTargetAddr = normalizeMac(p.getString(KEY_HVS_TARGET, null));
        hvsTargetConnected = p.getBoolean(KEY_HVS_TARGET_CONNECTED, false);
        hvsFallbackIndependent = p.getBoolean(KEY_HVS_FALLBACK, false);
        if (hvsEnabled && !qualityPreferred) {
            log("stage=smart_audio_quality event=init_pref_lock from=false to=true");
            qualityPreferred = true;
        }
        hvsFault = p.getInt(KEY_HVS_FAULT, 0);
        notifiedHvsFault = p.getInt(KEY_HVS_FAULT_NOTIFIED, 0);
        confirmedSpatialMode = -1;
        confirmedSpatialRoom = -1;
        IntentFilter stateFilter = new IntentFilter();
        stateFilter.addAction(ACTION_STATE);
        stateFilter.addAction(ACTION_SPP_TX);
        appContext.registerReceiver(new BroadcastReceiver() {
            @Override public void onReceive(Context ctx, Intent intent) {
                if (intent == null) return;
                String sender = getSentFromPackage();
                if (sender == null || (!BT_PACKAGE.equals(sender)
                        && !"android".equals(sender))) {
                    log("stage=smart_audio event=rejected_sender=" + sender);
                    return;
                }
                if (ACTION_SPP_TX.equals(intent.getAction())) {
                    HvsSmartAudioSppProxy.onSppTxRequest(intent);
                    return;
                }
                boolean pref = intent.getBooleanExtra(EXTRA_QUALITY_PREFERRED, qualityPreferred);
                boolean qualityAutoHvs = intent.getBooleanExtra(EXTRA_QUALITY_AUTO_HVS, false);
                int mode = clamp(intent.getIntExtra(EXTRA_SPATIAL_MODE, spatialMode), 0, 2);
                int room = clamp(intent.getIntExtra(EXTRA_SPATIAL_ROOM, spatialRoom), 0, 4);
                int fault = intent.getIntExtra(EXTRA_HVS_FAULT, hvsFault);
                boolean faultChanged = fault != hvsFault;
                if (faultChanged) hvsFault = fault;
                boolean hvsOn = intent.getBooleanExtra(EXTRA_HVS_ENABLED, hvsEnabled);
                boolean fallback = intent.getBooleanExtra(EXTRA_HVS_FALLBACK, hvsFallbackIndependent);
                boolean fallbackChanged = fallback != hvsFallbackIndependent;
                // HVS 开启期间有效偏好必须锁定为声音质量优先；即使收到旧版/竞态的 false 也不接受（极昼D）。
                if (hvsOn && !pref) {
                    log("stage=smart_audio_quality event=state_pref_lock from=false to=true");
                    pref = true;
                }
                boolean hasConnectedExtra = intent.hasExtra(EXTRA_HVS_TARGET_CONNECTED);
                boolean targetConnected = hasConnectedExtra
                        ? intent.getBooleanExtra(EXTRA_HVS_TARGET_CONNECTED, false)
                        : hvsTargetConnected;
                boolean targetConnectedChanged = targetConnected != hvsTargetConnected;
                // 明确携带但值为空表示蓝牙侧已清空目标；不能回退到旧目标，否则旧设备会一直残留（极昼D）。
                boolean hasTargetExtra = intent.hasExtra(EXTRA_HVS_TARGET_ADDR);
                String targetExtra = hasTargetExtra
                        ? normalizeMac(intent.getStringExtra(EXTRA_HVS_TARGET_ADDR)) : hvsTargetAddr;
                String target = targetExtra;
                boolean targetChanged = !equalMac(target, hvsTargetAddr);
                boolean prefChanged = pref != qualityPreferred;
                confirmedSpatialMode = mode;
                confirmedSpatialRoom = room;
                qualityPreferred = pref;
                spatialMode = mode;
                spatialRoom = room;
                hvsEnabled = hvsOn;
                hvsTargetAddr = target;
                hvsTargetConnected = targetConnected;
                hvsFallbackIndependent = fallback;
                SharedPreferences.Editor editor = prefs(ctx).edit()
                        .putBoolean(KEY_QUALITY_PREF, pref)
                        .putInt(KEY_SPATIAL_MODE, mode)
                        .putInt(KEY_SPATIAL_ROOM, room)
                        .putBoolean(KEY_HVS_ENABLED, hvsOn)
                        .putBoolean(KEY_HVS_TARGET_CONNECTED, targetConnected)
                        .putBoolean(KEY_HVS_FALLBACK, fallback);
                if (target != null) editor.putString(KEY_HVS_TARGET, target);
                else editor.remove(KEY_HVS_TARGET);
                if (faultChanged) editor.putInt(KEY_HVS_FAULT, fault);
                editor.apply();
                if (targetChanged) {
                    log("stage=smart_audio event=target addr=" + target);
                }
                if (fallbackChanged) {
                    log("stage=smart_audio event=hvs_fallback independent=" + fallback);
                }
                if (targetConnectedChanged) {
                    log("stage=smart_audio event=target_connected connected="
                            + targetConnected + " addr=" + target);
                    HvsSmartAudioUiHooks.applySpatialConnectState(targetConnected);
                }
                if (prefChanged) {
                    // 蓝牙进程的偏好变化（典型：开 HVS 自动切声音质量优先）也要同步下发
                    // 到耳机侧；用户点击路径已在 onUserQualityPreference 前下发过（极昼D）。
                    HvsSmartAudioEarbudQuality.send(target, pref);
                    log("stage=smart_audio_quality event=sync_earbud preferred=" + pref);
                }
                // 不论是否刚从蓝牙进程收到偏好变化，都把当前偏好写回原厂 HdStatusBean 缓存，
                // 防止 HVS 自动切换或进程重建后 DualConnectSwitchCard 读到旧缓存而放过互斥（极昼D）。
                HvsSmartAudioQualityHooks.publishSmartHdCache(target, pref);
                if (pref && hvsOn && target != null) {
                    // 开 HVS 会自动切声音质量优先；原厂互斥要求此时关闭“音频连接自动切换/多设备连接”，
                    // 走原厂 MBB 命令关闭并刷新卡片（极昼D）。
                    HvsSmartAudioEarbudQuality.ensureDualConnectOff(target,
                            qualityAutoHvs ? "hvs_auto" : "state_sync");
                }
                if (qualityAutoHvs) {
                    try {
                        Toast.makeText(ctx, "高清空间音频已开启，已切换为声音质量优先",
                                Toast.LENGTH_SHORT).show();
                    } catch (Throwable error) {
                        log("stage=smart_audio event=quality_auto_toast_error error=" + error);
                    }
                    log("stage=smart_audio event=quality_auto_toast");
                }
                HvsSmartAudioSppProxy.onHvsStateChanged();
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
                HvsSmartAudioUiHooks.refreshUi();
            }
        }, stateFilter, "android.permission.BLUETOOTH_CONNECT", handler, Context.RECEIVER_EXPORTED);
        receiverRegistered = true;
        HvsSmartAudioSppProxy.ensureSppExecutor();
        HvsSmartAudioSppProxy.startSppHeartbeat(handler);
        sendQuery();
    }

    private static void sendQuery() {
        send(new Intent(ACTION_QUERY));
    }

    static void send(Intent intent) {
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

    static Context currentContext() {
        Context context = appContext;
        if (context != null) return context;
        return ActivityThread.currentApplication();
    }

    static SharedPreferences prefs(Context context) {
        return Prefs.open(context, PREFS, null);
    }

    static int clamp(int value, int min, int max) {
        return value < min ? min : (value > max ? max : value);
    }

    static String normalizeMac(String addr) {
        if (addr == null) return null;
        String s = addr.trim().toUpperCase(java.util.Locale.ROOT);
        if (!s.matches("[0-9A-F]{2}(:[0-9A-F]{2}){5}")) return null;
        return s;
    }

    static boolean equalMac(String a, String b) {
        return a == null ? b == null : a.equalsIgnoreCase(b);
    }

    static boolean isHvsTargetMac(String mac) {
        String target = hvsTargetAddr;
        String normalized = normalizeMac(mac);
        return target != null && normalized != null && target.equalsIgnoreCase(normalized);
    }

    static boolean isHvsTargetConnected() {
        return hvsTargetConnected;
    }

    /**
     * HVS 开启期间只允许目标设备保持“声音质量优先”。目标地址未知时按锁定处理，
     * 避免旧版本/竞态下把连接稳定优先放进来形成共存（极昼D）。
     */
    static boolean isHvsQualityLocked(String mac) {
        if (!hvsEnabled) return false;
        String target = hvsTargetAddr;
        String normalized = normalizeMac(mac);
        if (normalized == null) normalized = currentSmartAudioMac();
        if (target == null || normalized == null) return true;
        return target.equalsIgnoreCase(normalized);
    }

    /** 当前 SmartAudio 页面/活动设备 MAC：只从已 hook 的原厂视图对象读取，不再依赖固定混淆类名。 */
    static String currentSmartAudioMac() {
        Object smartHd = smartHdViewRef != null ? smartHdViewRef.get() : null;
        String fromSmartHd = deviceMacFromObject(smartHd);
        if (fromSmartHd != null) return fromSmartHd;
        Object widget = spatialWidgetRef != null ? spatialWidgetRef.get() : null;
        String fromWidget = deviceMacFromObject(widget);
        if (fromWidget != null) return fromWidget;
        return null;
    }

    private static String deviceMacFromObject(Object owner) {
        if (owner == null) return null;
        try {
            Method mac = HvsSmartAudioReflect.findMethodDeep(
                    owner.getClass(), "getCurrentDeviceMac");
            if (mac != null) {
                mac.setAccessible(true);
                Object value = mac.invoke(owner);
                return normalizeMac(value instanceof String ? (String) value : null);
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

}
