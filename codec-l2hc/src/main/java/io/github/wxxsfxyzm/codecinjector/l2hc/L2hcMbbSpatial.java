// 作者：极昼D
package io.github.wxxsfxyzm.codecinjector.l2hc;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothSocket;
import android.app.BroadcastOptions;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.SystemClock;
import android.os.ParcelUuid;
import android.util.Log;

import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * FreeClip 2 / 华为耳机 MBB over SPP 客户端（极昼D）。
 *
 * <p>运行在 com.android.bluetooth 进程内（由 L2hcFeature 调用），职责：
 * <ul>
 *   <li>跟随模式（HVS mode=1）下建立 SPP 长连接，发 {@code 2B 58 01 01 01} 开 IMU，
 *       接收 {@code 2B 59} 四元数并写入 native HVS；3.2 s 无上报重试最多 3 次；</li>
 *   <li>发 {@code 2B A7} 空间状态同步，默认按 16.0.11.331 追加 OS 版本 TLV，
 *       可通过广播切回 15 短帧；</li>
 *   <li>提供离线可用的 {@code 2B B4} 独立空间音频能力/状态查询与模式/声场设置探测。</li>
 * </ul>
 *
 * <p>所有 SPP I/O 都在后台线程，绝不阻塞蓝牙主线程。
 */
public final class L2hcMbbSpatial {
    private static final String TAG = "CodecInjector";
    private static final L2hcMbbSpatial INSTANCE = new L2hcMbbSpatial();

    private static final String UUID_SPP = "00001101-0000-1000-8000-00805F9B34FB";
    private static final String UUID_OBEX = "00001106-0000-1000-8000-00805F9B34FB";
    private static final String UUID_FD9A = "0000FD9A-0000-1000-8000-00805F9B34FB";
    private static final String UUID_FDEE = "0000FDEE-0000-1000-8000-00805F9B34FB";
    private static final String UUID_FED0 = "0000FED0-0000-1000-8000-00805F9B34FB";
    private static final String UUID_FEA0 = "0000FEA0-0000-1000-8000-00805F9B34FB";
    private static final String UUID_HUAWEI_BR_INSECURE = "8CE255C0-200A-11E0-AC64-0800200C9A66";
    private static final String UUID_HUAWEI_ENG = "00101020-4C42-0065-636E-614465747942";

    private static final Set<String> PROFILE_UUIDS = new HashSet<>(Arrays.asList(
            "0000110A-0000-1000-8000-00805F9B34FB", // A2DP Source
            "0000110B-0000-1000-8000-00805F9B34FB", // A2DP Sink
            "0000110C-0000-1000-8000-00805F9B34FB",
            "0000110D-0000-1000-8000-00805F9B34FB", // AVRCP Target
            "0000110E-0000-1000-8000-00805F9B34FB", // AVRCP Controller
            "0000110F-0000-1000-8000-00805F9B34FB",
            "00001108-0000-1000-8000-00805F9B34FB", // Headset
            "0000111E-0000-1000-8000-00805F9B34FB", // Handsfree
            "00001112-0000-1000-8000-00805F9B34FB",
            "00001131-0000-1000-8000-00805F9B34FB",
            "0000111F-0000-1000-8000-00805F9B34FB"
    ));

    private static final long IMU_RETRY_MS = 3200L;
    private static final int IMU_MAX_RETRIES = 3;
    private static final long RECONNECT_DELAY_MS = 2500L;
    private static final int PROBE_READ_MS = 2500;
    // 对齐官方 SpatialAudioApi.J0 / EarSensorManager：HVS effect 启动时距上次停止
    // >=1900ms 或 imuMode!=1 才重发 2B58 Follow 让耳机以当前头姿归零；停止先去抖 600ms。
    private static final long HVS_RECENTER_GAP_MS = 1900L;
    private static final long HVS_STOP_DEBOUNCE_MS = 600L;
    // L2HC 编码器 init 只发生在 A2DP 连接/重配，暂停播放不会 cleanup；
    // 因此播放起停用 native 帧时间戳判定（与 btif_a2dp_source_audio_tx_start/stop 对齐）。
    private static final long HVS_PLAYBACK_IDLE_MS = 300L;
    private static final long HVS_PLAYBACK_POLL_MS = 200L;
    private static final long HVS_START_GRACE_MS = 800L;

    public interface MacResolver {
        String resolveActiveMac();
    }

    private volatile Context context;
    private volatile MacResolver macResolver;
    private volatile boolean configured;

    private final Object lifecycleLock = new Object();
    private volatile boolean trackingRequested;
    private volatile boolean explicitTracking;
    private volatile boolean hvsEnabled;
    private volatile int hvsMode = 2;
    private volatile long trackingGeneration;
    private volatile String currentMac;
    private volatile String requestedMac;
    private volatile String requestedUuid;
    private volatile Thread trackThread;
    private volatile Session activeSession;
    // 开启/调整 HVS 时排队的一次性“关闭耳机独立空间音频”请求（极昼D）。
    private volatile boolean pendingIndependentOff;
    // HVS 编码流（AudioEffect）状态与 2B58 归零状态（极昼D，对齐官方）。
    private volatile Handler mainHandler;
    private volatile ExecutorService streamExecutor;
    private volatile boolean hvsStreamActive;
    private volatile long hvsLastStopAt;
    private volatile long hvsLastStreamStartAt;
    private volatile boolean playbackWatchStarted;
    private volatile int hvsImuMode; // 1=follow IMU 上报中；其它=停止/未启动
    private volatile long hvsStopDebounceGen;

    // 16.0.11.331 的 2B A7 版本 TLV 控制；默认按 16 格式，广播可切回 15 短帧。
    // 华为智慧音频进程存活/持有 SPP 数据通道时，MBB 主动让出独占的 RFCOMM 通道，
    // 由 SmartAudio 桥接通过该通道代理 IMU 指令与四元数回传（极昼D）。
    private volatile long smartAudioOwnerUntil;
    private volatile boolean smartAudioSppReady;
    private volatile boolean includeOsVersionTlv = true;
    private volatile int osMajorOverride = -1;
    private volatile int osMinorOverride = -1;

    private volatile ExecutorService probeExecutor;

    private L2hcMbbSpatial() {
    }

    public static L2hcMbbSpatial get() {
        return INSTANCE;
    }

    /** 由 L2hcFeature.onBluetooth 调用一次；上下文是蓝牙进程的 Application/Context。 */
    public void configure(Context ctx, Handler handler, MacResolver resolver) {
        if (ctx == null) return;
        this.context = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
        this.macResolver = resolver;
        this.mainHandler = handler;
        if (!configured) {
            synchronized (this) {
                if (!configured) {
                    probeExecutor = Executors.newSingleThreadExecutor(r -> {
                        Thread t = new Thread(r, "l2hc-mbb-probe");
                        t.setDaemon(true);
                        return t;
                    });
                    streamExecutor = Executors.newSingleThreadExecutor(r -> {
                        Thread t = new Thread(r, "l2hc-hvs-stream");
                        t.setDaemon(true);
                        return t;
                    });
                    configured = true;
                }
            }
        }
        startPlaybackActivityWatch();
        log("event=configured a7_tlv=" + includeOsVersionTlv);
    }

    public void updateHvsState(boolean enabled, int mode) {
        this.hvsEnabled = enabled;
        this.hvsMode = mode;
        syncTracking(null);
    }

    /**
     * L2HC 编码流（HVS 会话）启停回调（极昼D）。
     * 对齐官方 SpatialAudioApi：effect start 时若距上次停止 &gt;=1900ms 或 imuMode!=1
     * 发 2B58 Follow 重设零点；effect stop 记录 lastStopTime，600ms 后仍停止才发 2B58 Stop。
     */
    public synchronized void onHvsStreamState(boolean active) {
        if (active == hvsStreamActive) return;
        long now = SystemClock.elapsedRealtime();
        if (active) {
            hvsStreamActive = true;
            hvsLastStreamStartAt = now;
            hvsStopDebounceGen++;
            long sinceStop = hvsLastStopAt == 0 ? -1 : now - hvsLastStopAt;
            log("event=hvs_stream_start mode=" + currentSpatialState()
                    + " imu_mode=" + hvsImuMode
                    + " since_stop_ms=" + sinceStop);
            submitStreamTask(() -> broadcastSmartAudioStreamState(true));
            submitStreamTask(() -> handleSelfHvsStreamState(true));
        } else {
            hvsStreamActive = false;
            hvsLastStopAt = now;
            final long gen = ++hvsStopDebounceGen;
            log("event=hvs_stream_stop mode=" + currentSpatialState()
                    + " imu_mode=" + hvsImuMode);
            submitStreamTask(() -> broadcastSmartAudioStreamState(false));
            Handler h = mainHandler;
            if (h != null) {
                h.postDelayed(() -> {
                    if (hvsStreamActive || gen != hvsStopDebounceGen) {
                        log("event=hvs_stream_stop_debounced gen=" + gen);
                        return;
                    }
                    submitStreamTask(() -> handleSelfHvsStreamState(false));
                }, HVS_STOP_DEBOUNCE_MS);
            } else {
                submitStreamTask(() -> handleSelfHvsStreamState(false));
            }
        }
    }

    /** native 编码器 init/cleanup 回调：仅记录；播放起停由帧活性看门狗判定。 */
    public void onNativeHvsEncoderState(boolean active) {
        log("event=hvs_encoder_stream state=" + (active ? "start" : "stop")
                + " stream=" + (hvsStreamActive ? 1 : 0));
    }

    private void startPlaybackActivityWatch() {
        if (playbackWatchStarted) return;
        Handler h = mainHandler;
        if (h == null) return;
        playbackWatchStarted = true;
        h.postDelayed(new Runnable() {
            @Override public void run() {
                try {
                    int ms = L2hcNative.nativeMsSinceLastFrame();
                    long now = SystemClock.elapsedRealtime();
                    if (ms >= 0 && ms < HVS_PLAYBACK_IDLE_MS) {
                        if (!hvsStreamActive) {
                            log("event=hvs_playback_watch active=1 ms_since_frame=" + ms);
                            onHvsStreamState(true);
                        }
                    } else if (hvsStreamActive
                            && now - hvsLastStreamStartAt >= HVS_START_GRACE_MS) {
                        log("event=hvs_playback_watch active=0 ms_since_frame=" + ms);
                        onHvsStreamState(false);
                    }
                } catch (Throwable error) {
                    log("event=hvs_playback_watch_error err=" + error);
                }
                Handler next = mainHandler;
                if (next != null) next.postDelayed(this, HVS_PLAYBACK_POLL_MS);
            }
        }, HVS_PLAYBACK_POLL_MS);
    }

    public boolean isHvsStreamActive() {
        return hvsStreamActive;
    }

    private void submitStreamTask(Runnable task) {
        ExecutorService ex = streamExecutor;
        if (ex == null) return;
        try {
            ex.execute(task);
        } catch (Throwable error) {
            log("event=hvs_stream_task_error err=" + error);
        }
    }

    private void broadcastSmartAudioStreamState(boolean active) {
        Context ctx = context;
        if (ctx == null) return;
        try {
            BroadcastOptions options = BroadcastOptions.makeBasic();
            options.setShareIdentityEnabled(true);
            Intent intent = new Intent(HuaweiSmartAudioBridge.ACTION_HVS_STREAM)
                    .setPackage(HuaweiSmartAudioBridge.PACKAGE)
                    .putExtra(HuaweiSmartAudioBridge.EXTRA_HVS_STREAM_ACTIVE, active);
            ctx.sendBroadcast(intent, null, options.toBundle());
        } catch (Throwable error) {
            log("event=hvs_stream_broadcast_error err=" + error);
        }
    }

    private void handleSelfHvsStreamState(boolean active) {
        if (active != hvsStreamActive) {
            log("event=hvs_stream_self_skip stale active=" + active);
            return;
        }
        if (explicitTracking) {
            log("event=hvs_stream_self_skip explicit active=" + active);
            return;
        }
        if (isOwnedBySmartAudio()) {
            log("event=hvs_stream_self_skip owner=smart_audio active=" + active);
            return;
        }
        if (active) {
            if (!hvsEnabled || hvsMode != 1) return;
            long now = SystemClock.elapsedRealtime();
            long sinceStop = hvsLastStopAt == 0 ? Long.MAX_VALUE : now - hvsLastStopAt;
            if (sinceStop >= HVS_RECENTER_GAP_MS || hvsImuMode != 1) {
                if (writeImuReport(true, "hvs_stream_start")) {
                    hvsImuMode = 1;
                    boolean reset = L2hcNative.nativeHvsRecenter();
                    log("event=hvs_recenter since_stop_ms=" + sinceStop
                            + " reset=" + (reset ? 1 : 0) + " path=legacy");
                }
            } else {
                log("event=hvs_stream_recenter_skip since_stop_ms=" + sinceStop
                        + " imu_mode=" + hvsImuMode);
            }
        } else {
            // 播放暂停只做“虚拟停止”记录，不向耳机发 2B58 00，也不清 imuMode：
            // 对齐官方：恢复时 pause<1900ms 保持原声场锚点；>=1900ms 才重发 Follow 归零。
            log("event=hvs_stream_virtual_off reason=playback_stop imu_mode=" + hvsImuMode);
        }
    }

    private boolean writeImuReport(boolean on, String reason) {
        Session s = activeSession;
        if (s == null || !s.isOpen() || isOwnedBySmartAudio()) {
            log("event=imu_report_pending on=" + (on ? 1 : 0) + " reason=" + reason);
            return false;
        }
        try {
            s.write(L2hcMbbProtocol.imuReport(on));
            log("event=tx imu_on=" + (on ? 1 : 0) + " reason=" + reason);
            return true;
        } catch (Throwable error) {
            log("event=imu_report_error on=" + (on ? 1 : 0) + " reason=" + reason
                    + " err=" + error);
            return false;
        }
    }

    /**
     * 请求发送一次关闭耳机侧独立空间音频（feature 24 mode=0）（极昼D）。
     * 部分耳机开启独立空间音频时会与 L2HC 互斥并回落到 AAC；本 ROM 上
     * AAC→L2HC 原地重配置失败还可能把 A2DP 移出音频策略，造成扬声器出声。
     * 因此在开启高清空间音频或调整其模式/声场时，需要额外关闭耳机侧独立空间音频开关。
     */
    public void requestIndependentOff(String reason) {
        pendingIndependentOff = true;
        log("event=indhvs_off_queued reason=" + reason
                + " owner=" + (isOwnedBySmartAudio() ? 1 : 0));
        Session s = activeSession;
        if (s != null && !isOwnedBySmartAudio()) {
            sendPendingIndependentOff(s, reason);
        }
    }

    private void sendPendingIndependentOff(Session s, String reason) {
        if (!pendingIndependentOff || s == null) return;
        pendingIndependentOff = false;
        try {
            byte[] off = L2hcMbbProtocol.independentSetMode(0);
            s.write(off);
            log("event=indhvs_force_off reason=" + reason
                    + " frame=" + L2hcMbbProtocol.hex(off));
        } catch (Throwable error) {
            log("event=indhvs_force_off_error reason=" + reason + " err=" + error);
        }
    }

    /** 显式调试跟踪开关：HVS 未开启时也可单独让耳机开始/停止 IMU 上报。 */
    public void setExplicitTracking(boolean on, String mac, String uuid) {
        if (mac != null && !mac.trim().isEmpty()) requestedMac = mac.trim().toUpperCase();
        if (uuid != null && !uuid.trim().isEmpty()) requestedUuid = uuid.trim().toUpperCase();
        this.explicitTracking = on;
        log("event=explicit_tracking on=" + (on ? 1 : 0) + " mac=" + requestedMac
                + " uuid=" + requestedUuid);
        syncTracking(null);
    }

    /** 配置 2B A7 是否追加 OS 版本 TLV；major/minor 为 null 时使用系统属性（无则 0.0）。 */
    public void setA7Config(boolean enabled, Integer major, Integer minor) {
        includeOsVersionTlv = enabled;
        osMajorOverride = major != null ? (major & 0xFF) : -1;
        osMinorOverride = minor != null ? (minor & 0xFF) : -1;
        int[] v = resolvedOsVersion();
        log("event=a7_config tlv=" + (enabled ? 1 : 0) + " major=" + v[0] + " minor=" + v[1]
                + " override=" + (osMajorOverride >= 0 || osMinorOverride >= 0 ? 1 : 0));
        // 若当前已有 SPP 会话，立刻用新格式再同步一次状态，便于真机对比抓包。
        Session s = activeSession;
        if (s != null) {
            try {
                s.write(L2hcMbbProtocol.spatialStatusSync(currentSpatialState(),
                        includeOsVersionTlv, v[0], v[1]));
                log("event=a7_resync sent tlv=" + (includeOsVersionTlv ? 1 : 0));
            } catch (Throwable t) {
                log("event=a7_resync_error err=" + t);
            }
        }
    }

    public void onDeviceConnected(String mac) {
        if (mac == null || mac.trim().isEmpty()) return;
        log("event=acl_connected mac=" + mac);
        syncTracking(mac.trim().toUpperCase());
    }

    public void onDeviceDisconnected(String mac) {
        if (mac == null) return;
        String m = mac.trim().toUpperCase();
        log("event=acl_disconnected mac=" + m);
        if (m.equals(currentMac)) {
            hvsStreamActive = false;
            hvsStopDebounceGen++;
            hvsImuMode = 0;
            stopTrackingInternal(false);
        }
    }

    public String statusLine() {
        return "tracking=" + (trackingRequested ? 1 : 0)
                + " explicit=" + (explicitTracking ? 1 : 0)
                + " hvs=" + (hvsEnabled ? 1 : 0)
                + " mode=" + hvsMode
                + " mac=" + currentMac
                + " connected=" + (activeSession != null && activeSession.isOpen() ? 1 : 0)
                + " owner=" + (isOwnedBySmartAudio() ? 1 : 0)
                + " owner_spp=" + (smartAudioSppReady ? 1 : 0)
                + " stream=" + (hvsStreamActive ? 1 : 0)
                + " imu_mode=" + hvsImuMode
                + " a7_tlv=" + (includeOsVersionTlv ? 1 : 0);
    }

    /** SmartAudio 进程是否仍在运行并负责 SPP 数据通道（心跳超时前为 true）。 */
    public boolean isOwnedBySmartAudio() {
        return SystemClock.elapsedRealtime() < smartAudioOwnerUntil;
    }

    /** SmartAudio 桥接每约 1 秒发来的心跳；首次进入/SPP 就绪状态变化时让出当前 SPP 会话。 */
    public void onSmartAudioHeartbeat(boolean sppReady) {
        long now = SystemClock.elapsedRealtime();
        boolean wasOwned = isOwnedBySmartAudio();
        smartAudioOwnerUntil = now + 6000L;
        boolean changedReady = smartAudioSppReady != sppReady;
        smartAudioSppReady = sppReady;
        if (sppReady && pendingIndependentOff) {
            // SmartAudio 桥接持有 SPP 时会代为发送关闭指令，避免模块侧之后重复补发。
            pendingIndependentOff = false;
            log("event=indhvs_off_delegated owner=smart_audio");
        }
        if (!wasOwned) {
            log("event=smart_audio_owner active=1 spp_ready=" + (sppReady ? 1 : 0));
            Session s = activeSession;
            hvsImuMode = 0;
            if (s != null) {
                log("event=yield_close_session");
                s.close();
            }
        } else if (changedReady) {
            log("event=smart_audio_owner spp_ready=" + (sppReady ? 1 : 0));
        }
    }

    // ---------------- 独立空间音频 / 状态探测 ----------------

    /** 在后台线程执行一次 MBB 探测（有长连接时复用其写通道，回包由长连接读循环打印）。 */
    public void probe(byte[] frame, String label, String macHint, String uuidHint) {
        if (frame == null) return;
        final String mac = resolveMac(macHint);
        if (mac == null) {
            log("event=probe_error label=" + label + " err=no_mac");
            return;
        }
        final String uuid = uuidHint != null && !uuidHint.trim().isEmpty()
                ? uuidHint.trim().toUpperCase() : requestedUuid;
        log("event=probe_tx label=" + label + " mac=" + mac + " uuid=" + uuid
                + " frame=" + L2hcMbbProtocol.hex(frame));
        if (probeExecutor == null) {
            log("event=probe_error label=" + label + " err=not_configured");
            return;
        }
        probeExecutor.execute(() -> {
            Session active = activeSession;
            if (active != null && active.isOpen()) {
                try {
                    active.write(frame);
                    log("event=probe_tx_active label=" + label);
                    return;
                } catch (Throwable t) {
                    log("event=probe_active_write_error label=" + label + " err=" + t);
                }
            }
            Session s = null;
            try {
                s = openSession(mac, uuid);
                if (s == null) {
                    log("event=probe_error label=" + label + " err=connect_failed");
                    return;
                }
                s.write(frame);
                long deadline = System.currentTimeMillis() + PROBE_READ_MS;
                while (System.currentTimeMillis() < deadline) {
                    long remain = deadline - System.currentTimeMillis();
                    if (remain <= 0) break;
                    byte[][] frames = s.readFrames(Math.min(remain, 1000L));
                    for (byte[] f : frames) {
                        log("event=probe_rx label=" + label + " crc="
                                + (L2hcMbbProtocol.verifyCrc(f) ? 1 : 0) + " "
                                + L2hcMbbProtocol.describeFrame(f) + " raw="
                                + L2hcMbbProtocol.hex(f));
                    }
                }
            } catch (Throwable t) {
                log("event=probe_error label=" + label + " err=" + t);
            } finally {
                if (s != null) s.close();
            }
        });
    }

    // ---------------- 跟踪生命周期 ----------------

    private boolean wantTracking() {
        return explicitTracking || (hvsEnabled && hvsMode == 1);
    }

    private int currentSpatialState() {
        return hvsEnabled ? hvsMode : 0;
    }

    private void syncTracking(String macHint) {
        if (!configured) {
            log("event=tracking_wait_configured");
            return;
        }
        boolean want = wantTracking();
        if (!want) {
            stopTrackingInternal(true);
            return;
        }
        String mac = resolveMac(macHint);
        if (mac == null) {
            log("event=tracking_wait_mac");
            return;
        }
        synchronized (lifecycleLock) {
            Thread existing = trackThread;
            if (trackingRequested && mac.equals(currentMac) && existing != null && existing.isAlive()) {
                // 状态可能刚变化：同步一次 2B A7（例如显式跟踪期间模式切换）。
                Session s = activeSession;
                if (s != null) {
                    try {
                        int[] v = resolvedOsVersion();
                        s.write(L2hcMbbProtocol.spatialStatusSync(currentSpatialState(),
                                includeOsVersionTlv, v[0], v[1]));
                        sendPendingIndependentOff(s, "state_sync");
                        if (!explicitTracking) {
                            if (!hvsEnabled || hvsMode != 1) {
                                if (hvsImuMode == 1) {
                                    s.write(L2hcMbbProtocol.imuReport(false));
                                    hvsImuMode = 0;
                                    log("event=state_sync_imu_off reason=not_follow");
                                }
                            } else if (!hvsStreamActive) {
                                if (hvsImuMode == 1) {
                                    s.write(L2hcMbbProtocol.imuReport(false));
                                    hvsImuMode = 0;
                                    log("event=state_sync_imu_off reason=stream_inactive");
                                }
                            } else {
                                long now = SystemClock.elapsedRealtime();
                                long sinceStop = hvsLastStopAt == 0
                                        ? Long.MAX_VALUE : now - hvsLastStopAt;
                                if (sinceStop >= HVS_RECENTER_GAP_MS || hvsImuMode != 1) {
                                    s.write(L2hcMbbProtocol.imuReport(true));
                                    hvsImuMode = 1;
                                    log("event=state_sync_imu_on reason=hvs_state");
                                }
                            }
                        }
                    } catch (Throwable t) {
                        log("event=a7_sync_error err=" + t);
                    }
                }
                return;
            }
            stopTrackingInternal(true);
            final long gen = ++trackingGeneration;
            currentMac = mac;
            trackingRequested = true;
            Thread t = new Thread(() -> trackLoop(gen, mac), "l2hc-mbb-track");
            t.setDaemon(true);
            trackThread = t;
            log("event=tracking_start mac=" + mac + " mode=" + currentSpatialState()
                    + " gen=" + gen);
            t.start();
        }
    }

    private void stopTrackingInternal(boolean sendOff) {
        Thread t;
        Session s;
        int state;
        synchronized (lifecycleLock) {
            trackingGeneration++;
            trackingRequested = false;
            currentMac = null;
            t = trackThread;
            trackThread = null;
            s = activeSession;
            activeSession = null;
            state = currentSpatialState();
        }
        if (s != null) {
            if (sendOff) {
                try {
                    s.write(L2hcMbbProtocol.imuReport(false));
                    int[] v = resolvedOsVersion();
                    s.write(L2hcMbbProtocol.spatialStatusSync(state,
                            includeOsVersionTlv, v[0], v[1]));
                    log("event=tracking_stop_cmd sent state=" + state
                            + " a7_tlv=" + (includeOsVersionTlv ? 1 : 0));
                } catch (Throwable err) {
                    log("event=tracking_stop_write_error err=" + err);
                }
            }
            s.close();
        } else {
            log("event=tracking_stop no_session");
        }
        hvsImuMode = 0;
        if (t != null && t != Thread.currentThread()) {
            t.interrupt();
        }
    }

    private void trackLoop(long gen, String mac) {
        boolean ownerAnnounced = false;
        while (isCurrent(gen, mac)) {
            boolean owned = isOwnedBySmartAudio();
            if (owned != ownerAnnounced) {
                ownerAnnounced = owned;
                log("event=smart_audio_owner observe active=" + (owned ? 1 : 0)
                        + " spp_ready=" + (smartAudioSppReady ? 1 : 0));
            }
            if (owned) {
                sleepQuietly(300L);
                continue;
            }
            Session session = null;
            try {
                session = openSession(mac, requestedUuid);
                if (session == null) {
                    log("event=connect_failed mac=" + mac + " retry_ms=" + RECONNECT_DELAY_MS);
                    sleepQuietly(RECONNECT_DELAY_MS);
                    continue;
                }
                if (!isCurrent(gen, mac)) {
                    session.close();
                    break;
                }
                if (isOwnedBySmartAudio()) {
                    log("event=yield_after_open");
                    session.close();
                    continue;
                }
                activeSession = session;
                // 新 SPP 会话下耳机侧 IMU 状态未知，按官方 effect start 重新走一次 2B58 判断。
                hvsImuMode = 0;
                sendPendingIndependentOff(session, "session_ready");
                int[] ver = resolvedOsVersion();
                byte[] a7 = L2hcMbbProtocol.spatialStatusSync(currentSpatialState(),
                        includeOsVersionTlv, ver[0], ver[1]);
                byte[] imuOn = L2hcMbbProtocol.imuReport(true);
                session.write(a7);
                log("event=tx a7 state=" + currentSpatialState() + " tlv="
                        + (includeOsVersionTlv ? 1 : 0) + " os=" + ver[0] + "." + ver[1]
                        + " frame=" + L2hcMbbProtocol.hex(a7));
                boolean imuOnSent = false;
                if (explicitTracking) {
                    session.write(imuOn);
                    hvsImuMode = 1;
                    imuOnSent = true;
                    log("event=tx imu_on reason=explicit frame="
                            + L2hcMbbProtocol.hex(imuOn));
                } else if (hvsEnabled && hvsMode == 1 && hvsStreamActive) {
                    long sinceStop = hvsLastStopAt == 0
                            ? Long.MAX_VALUE : SystemClock.elapsedRealtime() - hvsLastStopAt;
                    if (sinceStop >= HVS_RECENTER_GAP_MS || hvsImuMode != 1) {
                        session.write(imuOn);
                        hvsImuMode = 1;
                        imuOnSent = true;
                        log("event=tx imu_on reason=session_ready frame="
                                + L2hcMbbProtocol.hex(imuOn));
                    } else {
                        log("event=imu_on_skip reason=recenter_gap since_stop_ms=" + sinceStop);
                    }
                } else {
                    // 官方只在 HVS effect 播放期间开 IMU；暂停/未起流先只保持 SPP，
                    // 等编码流 start 回调再发 2B58 Follow，避免暂停期间把开启时头姿当零点。
                    log("event=imu_on_deferred reason=hvs_state stream="
                            + (hvsStreamActive ? 1 : 0) + " mode=" + currentSpatialState());
                }

                int retries = 0;
                long sentAt = System.currentTimeMillis();
                long lastReportAt = 0L;
                long reportCount = 0L;
                while (isCurrent(gen, mac)) {
                    if (isOwnedBySmartAudio()) {
                        log("event=yield_active");
                        break;
                    }
                    if (!session.isOpen()) {
                        log("event=session_eof");
                        break;
                    }
                    byte[][] frames = session.readFrames(500L);
                    long now = System.currentTimeMillis();
                    boolean abnormalStop = false;
                    for (byte[] frame : frames) {
                        boolean crcOk = L2hcMbbProtocol.verifyCrc(frame);
                        int svc = L2hcMbbProtocol.service(frame);
                        int cmd = L2hcMbbProtocol.command(frame);
                        if (svc != L2hcMbbProtocol.SVC_MBB) {
                            log("event=rx_other crc=" + (crcOk ? 1 : 0) + " raw="
                                    + L2hcMbbProtocol.hex(frame));
                            continue;
                        }
                        if (cmd == L2hcMbbProtocol.CMD_IMU_DATA) {
                            if (!crcOk) {
                                log("event=rx_imucrc_bad raw=" + L2hcMbbProtocol.hex(frame));
                                continue;
                            }
                            L2hcMbbProtocol.ImuReport rep =
                                    L2hcMbbProtocol.parseImuReport(frame);
                            if (rep == null) {
                                log("event=rx_imu_parse_failed raw="
                                        + L2hcMbbProtocol.hex(frame));
                                continue;
                            }
                            if (rep.isAbnormal()) {
                                log("event=imu_abnormal order=-1 raw="
                                        + L2hcMbbProtocol.hex(frame));
                                // 与 AAM 一致：order=-1 视为异常，停止本次上报并退出。
                                abnormalStop = true;
                                break;
                            }
                            float[] q = rep.toHvsQuaternion();
                            L2hcNative.nativeSetHvsQuaternion(q[0], q[1], q[2], q[3]);
                            reportCount++;
                            lastReportAt = now;
                            if (reportCount == 1 || reportCount % 50 == 0) {
                                log("event=rx_imu n=" + reportCount + " order=" + rep.order
                                        + " raw_q=" + rep.f0 + "," + rep.f1 + ","
                                        + rep.f2 + "," + rep.f3
                                        + " hvs_q=" + q[0] + "," + q[1] + "," + q[2] + "," + q[3]);
                            }
                        } else if (cmd == L2hcMbbProtocol.CMD_WEAR_NOTIFY) {
                            log("event=rx_wear crc=" + (crcOk ? 1 : 0) + " raw="
                                    + L2hcMbbProtocol.hex(frame));
                        } else {
                            log("event=rx crc=" + (crcOk ? 1 : 0) + " "
                                    + L2hcMbbProtocol.describeFrame(frame) + " raw="
                                    + L2hcMbbProtocol.hex(frame));
                        }
                    }
                    if (abnormalStop) {
                        stopTrackingInternal(true);
                        break;
                    }
                    if (!session.isOpen()) {
                        log("event=session_closed");
                        break;
                    }
                    if (!isCurrent(gen, mac)) break;
                    if (imuOnSent && reportCount == 0 && retries < IMU_MAX_RETRIES
                            && now - sentAt >= IMU_RETRY_MS
                            && lastReportAt == 0
                            && (explicitTracking || hvsStreamActive)) {
                        retries++;
                        session.write(imuOn);
                        sentAt = now;
                        log("event=imu_retry try=" + retries + " frame="
                                + L2hcMbbProtocol.hex(imuOn));
                    }
                }
            } catch (Throwable err) {
                if (isCurrent(gen, mac) && !isOwnedBySmartAudio()) {
                    log("event=track_loop_error err=" + err);
                }
            } finally {
                if (activeSession == session) {
                    activeSession = null;
                    hvsImuMode = 0;
                }
                if (session != null) session.close();
            }
            if (isCurrent(gen, mac)) {
                sleepQuietly(isOwnedBySmartAudio() ? 300L : 1200L);
            }
        }
        log("event=track_loop_exit mac=" + mac);
    }

    private boolean isCurrent(long gen, String mac) {
        return trackingRequested && gen == trackingGeneration
                && mac != null && mac.equals(currentMac);
    }

    private void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ---------------- OS 版本与 MAC ----------------

    private int[] resolvedOsVersion() {
        int major;
        int minor;
        if (osMajorOverride >= 0 || osMinorOverride >= 0) {
            major = osMajorOverride >= 0 ? osMajorOverride : 0;
            minor = osMinorOverride >= 0 ? osMinorOverride : 0;
            return new int[]{major, minor};
        }
        int[] best = new int[]{0, 0};
        for (String key : new String[]{"hw_sc.build.platform.version", "ro.huawei.build.display.id"}) {
            String value = systemProperty(key);
            int[] parsed = parseMajorMinor(value);
            if (compareVersion(parsed, best) > 0) best = parsed;
        }
        return best;
    }

    private static int[] parseMajorMinor(String value) {
        if (value == null) return new int[]{0, 0};
        String s = value.trim();
        int dot = s.indexOf('.');
        int major = 0;
        int minor = 0;
        try {
            if (dot > 0) {
                major = parseIntPrefix(s.substring(0, dot));
                minor = parseIntPrefix(s.substring(dot + 1));
            } else {
                major = parseIntPrefix(s);
            }
        } catch (Throwable ignored) {
            return new int[]{0, 0};
        }
        return new int[]{major & 0xFF, minor & 0xFF};
    }

    private static int parseIntPrefix(String s) {
        int end = 0;
        while (end < s.length() && Character.isDigit(s.charAt(end))) end++;
        if (end == 0) return 0;
        try {
            return Integer.parseInt(s.substring(0, end));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static int compareVersion(int[] a, int[] b) {
        int c = Integer.compare(a[0], b[0]);
        return c != 0 ? c : Integer.compare(a[1], b[1]);
    }

    private static String systemProperty(String key) {
        try {
            Class<?> cls = Class.forName("android.os.SystemProperties");
            Method get = cls.getMethod("get", String.class);
            Object res = get.invoke(null, key);
            return res instanceof String ? (String) res : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    private String resolveMac(String hint) {
        if (hint != null && !hint.trim().isEmpty()) return hint.trim().toUpperCase();
        if (requestedMac != null && !requestedMac.isEmpty()) return requestedMac;
        MacResolver r = macResolver;
        if (r != null) {
            try {
                String m = r.resolveActiveMac();
                if (m != null && !m.trim().isEmpty()) return m.trim().toUpperCase();
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private BluetoothAdapter adapter() {
        Context ctx = context;
        if (ctx == null) return null;
        try {
            BluetoothManager bm = ctx.getSystemService(BluetoothManager.class);
            if (bm != null) return bm.getAdapter();
        } catch (Throwable ignored) {
        }
        try {
            return BluetoothAdapter.getDefaultAdapter();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private List<String> candidateUuids(String mac, String preferred) {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        if (preferred != null && !preferred.isEmpty()) out.add(preferred.toUpperCase());
        BluetoothAdapter ad = adapter();
        if (ad != null && mac != null) {
            try {
                BluetoothDevice dev = ad.getRemoteDevice(mac);
                Method m = dev.getClass().getMethod("getUuids");
                Object res = m.invoke(dev);
                if (res instanceof Object[]) {
                    for (Object o : (Object[]) res) {
                        UUID u = null;
                        if (o instanceof UUID) u = (UUID) o;
                        else if (o instanceof ParcelUuid) u = ((ParcelUuid) o).getUuid();
                        else if (o != null) {
                            try {
                                Object got = o.getClass().getMethod("getUuid").invoke(o);
                                if (got instanceof UUID) u = (UUID) got;
                            } catch (Throwable ignored) {
                            }
                        }
                        if (u != null) {
                            String s = u.toString().toUpperCase();
                            if (!PROFILE_UUIDS.contains(s)) out.add(s);
                        }
                    }
                }
            } catch (Throwable t) {
                log("event=get_uuids_error err=" + t);
            }
        }
        // 华为/FreeClip 常见通道；实测按顺序尝试，也可用广播 --es uuid 覆盖。
        for (String s : new String[]{
                UUID_HUAWEI_BR_INSECURE, UUID_FD9A, UUID_FDEE, UUID_SPP, UUID_OBEX,
                UUID_FED0, UUID_FEA0, UUID_HUAWEI_ENG
        }) {
            if (!PROFILE_UUIDS.contains(s)) out.add(s);
        }
        return new ArrayList<>(out);
    }

    private Session openSession(String mac, String preferredUuid) {
        BluetoothAdapter ad = adapter();
        if (ad == null) {
            log("event=open_error err=no_adapter");
            return null;
        }
        if (mac == null || mac.isEmpty()) {
            log("event=open_error err=no_mac");
            return null;
        }
        BluetoothDevice dev;
        try {
            dev = ad.getRemoteDevice(mac);
        } catch (Throwable t) {
            log("event=open_error err=" + t);
            return null;
        }
        List<String> candidates = candidateUuids(mac, preferredUuid);
        log("event=open_begin mac=" + mac + " candidates=" + candidates);
        for (String uuidStr : candidates) {
            BluetoothSocket sock = null;
            try {
                UUID uuid = UUID.fromString(uuidStr);
                log("event=open_try uuid=" + uuidStr + " secure=1");
                sock = dev.createRfcommSocketToServiceRecord(uuid);
                sock.connect();
                log("event=open_ok uuid=" + uuidStr + " secure=1");
                return new Session(sock);
            } catch (Throwable secureErr) {
                closeQuietly(sock);
                sock = null;
                try {
                    UUID uuid = UUID.fromString(uuidStr);
                    log("event=open_try uuid=" + uuidStr + " secure=0");
                    sock = dev.createInsecureRfcommSocketToServiceRecord(uuid);
                    sock.connect();
                    log("event=open_ok uuid=" + uuidStr + " secure=0");
                    return new Session(sock);
                } catch (Throwable insecureErr) {
                    closeQuietly(sock);
                    log("event=open_fail uuid=" + uuidStr
                            + " secure_err=" + secureErr + " insecure_err=" + insecureErr);
                }
            }
            sleepQuietly(150L);
        }
        return null;
    }

    private static void closeQuietly(BluetoothSocket s) {
        if (s == null) return;
        try {
            s.close();
        } catch (Throwable ignored) {
        }
    }

    private static void log(String msg) {
        Log.w(TAG, "stage=mbb " + msg);
    }

    // ---------------- SPP 会话（读线程 + 队列，防拆包/粘包丢字节） ----------------

    private static final class Session {
        private final BluetoothSocket socket;
        private final OutputStream os;
        private final LinkedBlockingQueue<byte[]> inbox = new LinkedBlockingQueue<>(512);
        private final Thread reader;
        private volatile boolean closed;
        private byte[] buf = new byte[0];
        private int consumed;

        Session(BluetoothSocket socket) throws Exception {
            this.socket = socket;
            this.os = socket.getOutputStream();
            final InputStream is = socket.getInputStream();
            this.reader = new Thread(() -> {
                byte[] b = new byte[2048];
                try {
                    int n;
                    while (!closed) {
                        n = is.read(b);
                        if (n <= 0) break;
                        byte[] copy = new byte[n];
                        System.arraycopy(b, 0, copy, 0, n);
                        if (!inbox.offer(copy)) {
                            // 队列满时丢最旧包，避免阻塞读线程导致 RFCOMM 流控死锁。
                            inbox.poll();
                            inbox.offer(copy);
                        }
                    }
                } catch (Throwable ignored) {
                } finally {
                    // EOF/远端关闭时必须标记关闭，否则外层会误以为连接还活着而僵死。
                    closed = true;
                }
            }, "l2hc-mbb-reader");
            this.reader.setDaemon(true);
            this.reader.start();
        }

        synchronized void write(byte[] data) throws Exception {
            if (closed) throw new IllegalStateException("session closed");
            os.write(data);
            os.flush();
        }

        synchronized byte[][] readFrames(long timeoutMs) {
            long deadline = System.currentTimeMillis() + Math.max(0L, timeoutMs);
            while (true) {
                if (closed && inbox.isEmpty()) return new byte[0][];
                int end = frameEnd(buf, consumed);
                if (end > consumed) {
                    byte[][] frames = splitFrames(buf, consumed, end);
                    consumed = end;
                    if (frames.length > 0) return frames;
                }
                if (consumed > 0 && (consumed > 4096 || consumed == buf.length)) {
                    byte[] next = new byte[buf.length - consumed];
                    System.arraycopy(buf, consumed, next, 0, next.length);
                    buf = next;
                    consumed = 0;
                }
                long remain = deadline - System.currentTimeMillis();
                if (remain <= 0) return new byte[0][];
                byte[] more;
                try {
                    more = inbox.poll(remain, TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return new byte[0][];
                }
                if (more == null) return new byte[0][];
                byte[] merged = new byte[buf.length + more.length];
                System.arraycopy(buf, 0, merged, 0, buf.length);
                System.arraycopy(more, 0, merged, buf.length, more.length);
                buf = merged;
            }
        }

        boolean isOpen() {
            return !closed;
        }

        void close() {
            closed = true;
            closeQuietly(socket);
            reader.interrupt();
        }

        private static int frameEnd(byte[] buf, int offset) {
            int i = Math.max(0, offset);
            int last = offset;
            while (i < buf.length) {
                // iConnect/Nearby 通道可能把 2B 59 四元数包裸发出来（没有 5A 帧头）；
                // 华为 w5.i.U() 会先按 2B 59 01 04 截走，这里按固定 26 字节兼容。
                if (i + 4 <= buf.length && L2hcMbbProtocol.isRawImuPrefix(buf, i)) {
                    if (i + L2hcMbbProtocol.RAW_IMU_LEN > buf.length) break;
                    last = i + L2hcMbbProtocol.RAW_IMU_LEN;
                    i += L2hcMbbProtocol.RAW_IMU_LEN;
                    continue;
                }
                if (i + 3 >= buf.length) break;
                if ((buf[i] & 0xFF) != L2hcMbbProtocol.SOF) {
                    i++;
                    continue;
                }
                int len = ((buf[i + 1] & 0xFF) << 8) | (buf[i + 2] & 0xFF);
                int total = len + 5;
                if (total < 8 || total > 8192) {
                    i++;
                    continue;
                }
                if (i + total > buf.length) break;
                last = i + total;
                i += total;
            }
            return last;
        }

        private static byte[][] splitFrames(byte[] buf, int offset, int end) {
            List<byte[]> out = new ArrayList<>();
            int i = offset;
            while (i < end) {
                if (i + 4 <= end && L2hcMbbProtocol.isRawImuPrefix(buf, i)) {
                    if (i + L2hcMbbProtocol.RAW_IMU_LEN > end) break;
                    byte[] raw = Arrays.copyOfRange(buf, i, i + L2hcMbbProtocol.RAW_IMU_LEN);
                    out.add(L2hcMbbProtocol.wrapRawPayload(raw));
                    i += L2hcMbbProtocol.RAW_IMU_LEN;
                    continue;
                }
                if (i + 3 >= end) break;
                if ((buf[i] & 0xFF) != L2hcMbbProtocol.SOF) {
                    i++;
                    continue;
                }
                int len = ((buf[i + 1] & 0xFF) << 8) | (buf[i + 2] & 0xFF);
                int total = len + 5;
                if (total < 8 || total > 8192 || i + total > end) {
                    i++;
                    continue;
                }
                out.add(Arrays.copyOfRange(buf, i, i + total));
                i += total;
            }
            return out.toArray(new byte[0][]);
        }
    }
}
