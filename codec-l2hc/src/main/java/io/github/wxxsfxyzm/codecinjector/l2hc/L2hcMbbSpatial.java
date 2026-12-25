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
 *   <li>开启/调整 HVS 时发送 {@code 2B B4} 关闭耳机侧独立空间音频，避免占用 L2HC/回落 AAC。</li>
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

    private static final long RECONNECT_DELAY_MS = 2500L;
    // 状态机规则统一收敛到 HvsImuPolicy（与 SmartAudio 桥接共用，极昼D）。
    private static final long HVS_STOP_DEBOUNCE_MS = HvsImuPolicy.STOP_DEBOUNCE_MS;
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
    private volatile boolean playbackWatchStarted;
    // HVS 流/Follow 状态机（蓝牙进程侧实例，与 SmartAudio 共用同一套规则，极昼D）。
    private final HvsImuPolicy hvsImu = new HvsImuPolicy();

    // 16.0.11.331 的 2B A7 版本 TLV 控制；默认按 16 格式，广播可切回 15 短帧。
    // 华为智慧音频进程存活/持有 SPP 数据通道时，MBB 主动让出独占的 RFCOMM 通道，
    // 由 SmartAudio 桥接通过该通道代理 IMU 指令与四元数回传（极昼D）。
    private volatile long smartAudioOwnerUntil;
    private volatile boolean smartAudioSppReady;
    private volatile long smartAudioProxyEpoch = -1L;
    private volatile long proxyHandshakeGen;
    private volatile long proxyTxSeq;
    private long imuReportCount;
    private volatile long lastProxyTxId;
    private long pendingRecenterTxId = -1L;
    private String pendingRecenterPath;
    private long pendingRecenterSinceStop = -1L;
    private long lastCompletedProxyTxId = -1L;
    private boolean lastCompletedProxyTxOk;
    private long lastBulkRxLogAt;
    private static final boolean includeOsVersionTlv = true;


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

                    streamExecutor = Executors.newSingleThreadExecutor(r -> {
                        Thread t = new Thread(r, "l2hc-hvs-stream");
                        t.setDaemon(true);
                        return t;
                    });
                    configured = true;
                }
            }
        }
        if (hvsEnabled) startPlaybackActivityWatch();
        log("event=configured a7_tlv=" + includeOsVersionTlv);
    }

    public void updateHvsState(boolean enabled, int mode) {
        this.hvsEnabled = enabled;
        this.hvsMode = mode;
        if (!enabled && hvsImu.isStreamActive()) {
            // 关闭 HVS 时立即结束虚拟流并停表；否则后续 200ms 轮询会因流仍标记 active 而常驻。
            onHvsStreamState(false);
        }
        if (enabled) startPlaybackActivityWatch();
        syncTracking(null);
    }

    /**
     * L2HC 编码流（HVS 会话）启停回调（极昼D）。
     * 对齐官方 SpatialAudioApi：effect start 时若距上次停止 &gt;=1900ms 或 imuMode!=1
     * 发 2B58 Follow 重设零点；effect stop 记录 lastStopTime，600ms 后仍停止才发 2B58 Stop。
     */
    public synchronized void onHvsStreamState(boolean active) {
        onHvsStreamState(active, SystemClock.elapsedRealtime());
    }

    /**
     * 播放起停事件携带真实音频帧时间：停播时间取最后一帧的时间戳，
     * 避免 200ms 轮询把检测延迟算进暂停时长而低估 since_stop（极昼D）。
     */
    public synchronized void onHvsStreamState(boolean active, long eventTimeMs) {
        long now = SystemClock.elapsedRealtime();
        if (!hvsImu.setStreamActive(active, eventTimeMs)) return;
        if (active) {
            long sinceStop = hvsImu.sinceStop(now);
            log("event=hvs_stream_start mode=" + currentSpatialState()
                    + " imu_mode=" + hvsImu.imuMode()
                    + " since_stop_ms=" + sinceStop + " event_time=" + eventTimeMs);
            submitStreamTask(() -> handleSelfHvsStreamState(true));
        } else {
            final long gen = hvsImu.streamGeneration();
            log("event=hvs_stream_stop mode=" + currentSpatialState()
                    + " imu_mode=" + hvsImu.imuMode() + " event_time=" + eventTimeMs);
            Handler h = mainHandler;
            if (h != null) {
                h.postDelayed(() -> {
                    if (!hvsImu.isStopDebounceCurrent(gen)) {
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


    private void startPlaybackActivityWatch() {
        if (playbackWatchStarted) return;
        Handler h = mainHandler;
        if (h == null) return;
        playbackWatchStarted = true;
        h.postDelayed(new Runnable() {
            @Override public void run() {
                try {
                    int ms = L2hcNative.nativeMsSinceLastAudible();
                    long now = SystemClock.elapsedRealtime();
                    if (hvsEnabled && ms >= 0 && ms < HVS_PLAYBACK_IDLE_MS) {
                        if (!hvsImu.isStreamActive()) {
                            long frameAt = now - ms;
                            log("event=hvs_playback_watch active=1 ms_since_audible=" + ms
                                    + " frame_at=" + frameAt);
                            onHvsStreamState(true, frameAt);
                        }
                    } else if (hvsImu.isStreamActive()
                            && now - hvsImu.lastStreamStartAt() >= HVS_START_GRACE_MS) {
                        long stopAt = ms >= 0 ? now - ms : now;
                        log("event=hvs_playback_watch active=0 ms_since_audible=" + ms
                                + " stop_at=" + stopAt);
                        onHvsStreamState(false, stopAt);
                    }
                } catch (Throwable error) {
                    log("event=hvs_playback_watch_error err=" + error);
                }
                // 仅在 HVS 开启或仍有虚拟流需要收尾时轮询；关闭后自动停表，避免蓝牙主线程常驻唤醒。
                if (hvsEnabled || hvsImu.isStreamActive()) {
                    Handler next = mainHandler;
                    if (next != null) next.postDelayed(this, HVS_PLAYBACK_POLL_MS);
                } else {
                    playbackWatchStarted = false;
                }
            }
        }, HVS_PLAYBACK_POLL_MS);
    }

    public boolean isHvsStreamActive() {
        return hvsImu.isStreamActive();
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


    private void handleSelfHvsStreamState(boolean active) {
        if (active != hvsImu.isStreamActive()) {
            log("event=hvs_stream_self_skip stale active=" + active);
            return;
        }
        if (explicitTracking) {
            log("event=hvs_stream_self_skip explicit active=" + active);
            return;
        }

        if (active) {
            if (!hvsEnabled || hvsMode != 1) return;
            long now = SystemClock.elapsedRealtime();
            long sinceStop = hvsImu.sinceStop(now);
            if (hvsImu.needsFollow(now)) {
                // 恢复旧版有效时序：Follow 发出后立即同步 recenter，保证发生在新的 2B59 流之前。
                // ACK/首个 order==1 仍只负责把 imuMode 置 1（极昼D）。
                if (writeImuReport(true, "hvs_stream_start", true)) {
                    recenterAfterFollow("stream_start", sinceStop);
                }
            } else {
                log("event=hvs_stream_recenter_skip since_stop_ms=" + sinceStop
                        + " imu_mode=" + hvsImu.imuMode());
            }
        } else {
            // 播放暂停只做“虚拟停止”记录，不向耳机发 2B58 00，也不清 imuMode：
            // 对齐官方：恢复时 pause<1900ms 保持原声场锚点；>=1900ms 才重发 Follow 归零。
            log("event=hvs_stream_virtual_off reason=playback_stop imu_mode="
                    + hvsImu.imuMode());
        }
    }

    private boolean writeImuReport(boolean on, String reason, boolean newSequence) {
        return writeImuReport(activeSession, on, reason, newSequence);
    }

    /**
     * 统一 IMU 指令出口：SmartAudio 持有 SPP 时经代理广播发送，否则走 MBB 自有会话。
     * 状态机只有本实例一份（HVS-Q1，极昼D）。
     */
    private boolean writeImuReport(Session s, boolean on, String reason, boolean newSequence) {
        byte[] frame = L2hcMbbProtocol.imuReport(on);
        boolean ok;
        if (isOwnedBySmartAudio()) {
            ok = sendProxyFrame(frame, reason);
        } else if (s != null && s.isOpen()) {
            try {
                s.write(frame);
                ok = true;
            } catch (Throwable error) {
                log("event=imu_report_error on=" + (on ? 1 : 0) + " reason=" + reason
                        + " err=" + error);
                ok = false;
            }
        } else {
            ok = false;
        }
        if (!ok) {
            log("event=imu_report_pending on=" + (on ? 1 : 0) + " reason=" + reason);
            return false;
        }
        if (on) {
            // Follow 发送成功只代表已发出；与官方一致，等 2B58 ACK result==0/首个 order==1。
            hvsImu.onFollowSent(SystemClock.elapsedRealtime(), newSequence);
            if (isOwnedBySmartAudio()) {
                scheduleProxyFollowRetry(hvsImu.actionGeneration(), reason);
            }
        } else {
            synchronized (this) {
                pendingRecenterTxId = -1L;
                pendingRecenterPath = null;
            }
            hvsImu.onImuOff(true);
        }
        log("event=tx imu_on=" + (on ? 1 : 0) + " reason=" + reason
                + (on ? " pending=1" : ""));
        return true;
    }

    private void recenterAfterFollow(String path, long sinceStopMs) {
        if (isOwnedBySmartAudio()) {
            // 代理路径是异步广播写 SPP：等 SmartAudio 回执确认 Follow 真正写入后再 recenter，
            // 避免 recenter 抢在 Follow 之前（极昼D）。
            long txId = lastProxyTxId;
            boolean alreadyDone;
            boolean alreadyOk = false;
            synchronized (this) {
                alreadyDone = lastCompletedProxyTxId == txId;
                if (alreadyDone) {
                    alreadyOk = lastCompletedProxyTxOk;
                } else {
                    pendingRecenterTxId = txId;
                    pendingRecenterPath = path;
                    pendingRecenterSinceStop = sinceStopMs;
                }
            }
            if (!alreadyDone) {
                log("event=hvs_recenter_deferred tx=" + txId + " path=" + path
                        + " since_stop_ms=" + sinceStopMs);
                return;
            }
            if (!alreadyOk) {
                log("event=hvs_recenter_skipped reason=follow_tx_failed tx=" + txId
                        + " path=" + path);
                return;
            }
        }
        recenterAfterFollowNow(path, sinceStopMs);
    }

    private void recenterAfterFollowNow(String path, long sinceStopMs) {
        boolean reset = L2hcNative.nativeHvsRecenter();
        log("event=hvs_recenter since_stop_ms=" + sinceStopMs
                + " reset=" + (reset ? 1 : 0) + " path=" + path);
    }

    private boolean sendProxyFrame(byte[] frame, String reason) {
        if (!isOwnedBySmartAudio() || !smartAudioSppReady) {
            log("event=proxy_tx_pending reason=" + reason
                    + " owner=" + (isOwnedBySmartAudio() ? 1 : 0)
                    + " spp_ready=" + (smartAudioSppReady ? 1 : 0));
            return false;
        }
        Context ctx = context;
        if (ctx == null) return false;
        long epoch = smartAudioProxyEpoch;
        long txId = ++proxyTxSeq;
        lastProxyTxId = txId;
        try {
            BroadcastOptions options = BroadcastOptions.makeBasic();
            options.setShareIdentityEnabled(true);
            Intent intent = new Intent(HuaweiSmartAudioBridge.ACTION_SPP_TX)
                    .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                    .setPackage(HuaweiSmartAudioBridge.PACKAGE)
                    .putExtra(HuaweiSmartAudioBridge.EXTRA_SPP_EPOCH, epoch)
                    .putExtra(HuaweiSmartAudioBridge.EXTRA_SPP_TX_ID, txId)
                    .putExtra(HuaweiSmartAudioBridge.EXTRA_SPP_FRAME, frame);
            ctx.sendBroadcast(intent, null, options.toBundle());
            log("event=proxy_tx reason=" + reason + " tx=" + txId + " epoch=" + epoch
                    + " frame=" + L2hcMbbProtocol.hex(frame));
            return true;
        } catch (Throwable error) {
            log("event=proxy_tx_error reason=" + reason + " err=" + error);
            return false;
        }
    }

    /** 对齐 AAM16 SpatialAudioApi.c0 / m00.b.d：ACK result==0 或首个 order==1 上报都把 imuMode 置 1（极昼D）。 */
    private void markImuFollowActive(String source) {
        boolean wasPending = hvsImu.isFollowPending();
        if (!hvsImu.confirmFollow()) {
            log("event=imu_follow_confirm_ignored source=" + source);
            return;
        }
        log("event=imu_follow_confirm source=" + source
                + " pending=" + (wasPending ? 1 : 0));
        L2hcNative.nativeHvsMarkFollowAck();
    }

    private void onImuFollowAck(int result) {
        if (result == 0) {
            boolean wasPending = hvsImu.isFollowPending();
            int previousMode = hvsImu.imuMode();
            HvsImuPolicy.AckOutcome outcome = hvsImu.onFollowAck(0);
            if (outcome == HvsImuPolicy.AckOutcome.CONFIRMED) {
                log("event=imu_follow_confirm source=ack0 pending=" + (wasPending ? 1 : 0)
                        + " prev_mode=" + previousMode);
                log("event=imu_follow_ack ok=1 path=legacy_ack");
                L2hcNative.nativeHvsMarkFollowAck();
            } else if (outcome == HvsImuPolicy.AckOutcome.STOP_ACK) {
                log("event=imu_stop_ack ok=1 path=legacy_ack");
            } else {
                log("event=imu_follow_ack_ignored pending=0");
            }
        } else if (result == 2) {
            if (!hvsImu.isFollowPending()) {
                log("event=imu_follow_ack_ignored result=2 pending=0");
                return;
            }
            // AAM16 m00.b.i：result==2 时按 3.2s 继续重试且不消耗 3 次上限，
            // 直到模式关闭或后续 ACK/上报成功（极昼D）。
            hvsImu.onFollowAck(2);
            log("event=imu_cmd_retry result=2 unbounded=1 retries=" + hvsImu.retryCount());
        } else {
            // AAM16 i()：result==1 不延长/不清除重试上限，达到上限后停止。
            hvsImu.onFollowAck(result);
            log("event=imu_cmd_nack result=" + result
                    + " pending=" + (hvsImu.isFollowPending() ? 1 : 0));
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
        if (isOwnedBySmartAudio()) {
            if (smartAudioSppReady) {
                submitStreamTask(() -> sendPendingIndependentOffProxy(reason));
            }
            return;
        }
        Session s = activeSession;
        if (s != null) {
            sendPendingIndependentOff(s, reason);
        }
    }

    private void sendPendingIndependentOffProxy(String reason) {
        if (!pendingIndependentOff || !isOwnedBySmartAudio() || !smartAudioSppReady) return;
        pendingIndependentOff = false;
        byte[] off = L2hcMbbProtocol.independentSetMode(0);
        boolean ok = sendProxyFrame(off, "indhvs_off:" + reason);
        log("event=indhvs_force_off reason=" + reason + " path=proxy ok=" + ok
                + " frame=" + L2hcMbbProtocol.hex(off));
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
            hvsImu.onDisconnected();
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
                + " stream=" + (hvsImu.isStreamActive() ? 1 : 0)
                + " imu_mode=" + hvsImu.imuMode()
                + " a7_tlv=" + (includeOsVersionTlv ? 1 : 0);
    }

    /** SmartAudio 进程是否仍在运行并负责 SPP 数据通道（心跳超时前为 true）。 */
    public boolean isOwnedBySmartAudio() {
        return SystemClock.elapsedRealtime() < smartAudioOwnerUntil;
    }

    /**
     * SmartAudio 桥接每约 1 秒发来的心跳；首次进入/SPP 就绪变化时让出独占 SPP 会话。
     * HVS-Q1：让权后仍由本实例持有唯一状态机，指令经代理广播下发（极昼D）。
     */
    public void onSmartAudioHeartbeat(boolean sppReady, long proxyEpoch) {
        long now = SystemClock.elapsedRealtime();
        boolean wasOwned = isOwnedBySmartAudio();
        boolean wasReady = smartAudioSppReady;
        long oldEpoch = smartAudioProxyEpoch;
        smartAudioOwnerUntil = now + 6000L;
        boolean newSession = sppReady && (!wasReady || proxyEpoch != oldEpoch);
        smartAudioSppReady = sppReady;
        smartAudioProxyEpoch = proxyEpoch;
        if (!wasOwned) {
            log("event=smart_audio_owner active=1 spp_ready=" + (sppReady ? 1 : 0)
                    + " epoch=" + proxyEpoch);
            Session s = activeSession;
            hvsImu.resetFollow();
            if (s != null) {
                log("event=yield_close_session");
                s.close();
            }
        } else if (sppReady != wasReady || proxyEpoch != oldEpoch) {
            log("event=smart_audio_owner spp_ready=" + (sppReady ? 1 : 0)
                    + " epoch=" + proxyEpoch);
        }
        if (!sppReady) {
            if (wasReady) {
                proxyHandshakeGen++;
                hvsImu.resetFollow();
            }
            return;
        }
        if (!wasOwned || newSession) {
            // 新 SPP 会话/新 owner：耳机侧 IMU 状态未知，统一重走 A7 + Follow 判断。
            hvsImu.resetFollow();
            final long epoch = proxyEpoch;
            submitStreamTask(() -> {
                if (smartAudioProxyEpoch != epoch) return;
                syncProxyState("owner_ready");
            });
        }
    }

    /** SmartAudio 代理回传的完整 MBB 帧（仅在 SmartAudio 持有 SPP 时有效）。 */
    public void onProxyFrame(long proxyEpoch, byte[] frame) {
        if (frame == null || frame.length == 0) return;
        if (!isOwnedBySmartAudio() || !smartAudioSppReady
                || proxyEpoch != smartAudioProxyEpoch) {
            log("event=proxy_rx_drop epoch=" + proxyEpoch
                    + " want=" + smartAudioProxyEpoch
                    + " owner=" + (isOwnedBySmartAudio() ? 1 : 0)
                    + " spp_ready=" + (smartAudioSppReady ? 1 : 0));
            return;
        }
        submitStreamTask(() -> handleMbbFrame(frame, null));
    }

    public void onProxyTxResult(long proxyEpoch, long txId, boolean ok) {
        if (proxyEpoch != smartAudioProxyEpoch) return;
        log("event=proxy_tx_result tx=" + txId + " ok=" + (ok ? 1 : 0)
                + " epoch=" + proxyEpoch);
        String path = null;
        long sinceStop = -1L;
        synchronized (this) {
            lastCompletedProxyTxId = txId;
            lastCompletedProxyTxOk = ok;
            if (txId == pendingRecenterTxId) {
                path = pendingRecenterPath;
                sinceStop = pendingRecenterSinceStop;
                pendingRecenterTxId = -1L;
                pendingRecenterPath = null;
            }
        }
        if (path != null) {
            if (ok) {
                recenterAfterFollowNow(path, sinceStop);
            } else {
                log("event=hvs_recenter_skipped reason=follow_tx_failed tx=" + txId
                        + " path=" + path);
            }
        }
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
                if (isOwnedBySmartAudio()) {
                    if (smartAudioSppReady) {
                        submitStreamTask(() -> syncProxyState("state_sync"));
                    }
                    return;
                }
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
                                if (hvsImu.isFollowActiveOrPending()) {
                                    s.write(L2hcMbbProtocol.imuReport(false));
                                    hvsImu.onImuOff(true);
                                    log("event=state_sync_imu_off reason=not_follow");
                                }
                            } else if (!hvsImu.isStreamActive()) {
                                if (hvsImu.isFollowActiveOrPending()) {
                                    s.write(L2hcMbbProtocol.imuReport(false));
                                    hvsImu.onImuOff(true);
                                    log("event=state_sync_imu_off reason=stream_inactive");
                                }
                            } else {
                                // lastStopAt 在恢复后不会清零，不能用 recenterGapElapsed 判断；
                                // 长暂停 Follow 已在流启动/session_ready 处理，这里只补 imuMode!=1 的情况。
                                if (hvsImu.imuMode() != 1 && !hvsImu.isFollowPending()) {
                                    if (writeImuReport(s, true, "hvs_state", true)) {
                                        log("event=state_sync_imu_on reason=hvs_state pending=1");
                                    }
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
        if (sendOff && isOwnedBySmartAudio() && smartAudioSppReady) {
            submitStreamTask(() -> {
                if (!isOwnedBySmartAudio() || !smartAudioSppReady) return;
                sendProxyFrame(L2hcMbbProtocol.imuReport(false), "tracking_stop");
                int[] v = resolvedOsVersion();
                sendProxyFrame(L2hcMbbProtocol.spatialStatusSync(state,
                        includeOsVersionTlv, v[0], v[1]), "tracking_stop_a7");
                log("event=tracking_stop_cmd sent state=" + state + " path=proxy");
            });
        } else if (s != null) {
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
        hvsImu.resetFollow();
        if (t != null && t != Thread.currentThread()) {
            t.interrupt();
        }
    }

    /**
     * 通过 SmartAudio 代理同步空间状态：
     * mode=1 先发 5A 查询 + 2B A7，等 800ms 握手后若仍在播放且未确认 Follow 再发 2B58 Follow；
     * mode=0/2 需要时发 2B58 Stop + A7。所有决策使用本实例唯一 hvsImu（极昼D）。
     */
    private void syncProxyState(String reason) {
        if (!isOwnedBySmartAudio() || !smartAudioSppReady) return;
        final long epoch = smartAudioProxyEpoch;
        final long handshake = ++proxyHandshakeGen;
        sendPendingIndependentOffProxy(reason);
        int state = currentSpatialState();
        int[] ver = resolvedOsVersion();
        if (state == 1) {
            sendProxyFrame(L2hcMbbProtocol.buildFrame(L2hcMbbProtocol.CMD_SPATIAL_QUERY,
                    new byte[]{0x01, 0x00}), "proxy_5a_" + reason);
        }
        byte[] a7 = L2hcMbbProtocol.spatialStatusSync(state,
                includeOsVersionTlv, ver[0], ver[1]);
        sendProxyFrame(a7, "proxy_a7_" + reason);
        log("event=proxy_sync reason=" + reason + " state=" + state + " epoch=" + epoch
                + " os=" + ver[0] + "." + ver[1] + " stream="
                + (hvsImu.isStreamActive() ? 1 : 0) + " imu_mode=" + hvsImu.imuMode());
        if (explicitTracking) {
            if (writeImuReport(null, true, "proxy_explicit", true)) {
                recenterAfterFollow("proxy_explicit", -1L);
            }
            return;
        }
        if (!hvsEnabled || hvsMode != 1) {
            if (hvsImu.isFollowActiveOrPending() || hvsImu.isStreamActive()) {
                writeImuReport(null, false, "proxy_state_off", false);
                log("event=state_sync_imu_off reason=proxy_state_off path=proxy");
            }
            return;
        }
        if (!hvsImu.isStreamActive()) {
            log("event=imu_on_deferred reason=proxy_hvs_state stream=0 mode=1");
            return;
        }
        final String syncReason = reason;
        Handler h = mainHandler;
        Runnable delayed = () -> submitStreamTask(() -> {
            if (!isOwnedBySmartAudio() || !smartAudioSppReady
                    || smartAudioProxyEpoch != epoch
                    || proxyHandshakeGen != handshake) {
                log("event=proxy_follow_stale reason=" + syncReason);
                return;
            }
            if (!hvsEnabled || hvsMode != 1 || !hvsImu.isStreamActive()) return;
            if (hvsImu.imuMode() == 1 && !hvsImu.isFollowPending()) {
                log("event=imu_proxy_on_skipped reason=already_on");
                return;
            }
            if (hvsImu.isFollowPending()) {
                log("event=imu_proxy_on_skipped reason=pending");
                return;
            }
            long now = SystemClock.elapsedRealtime();
            long sinceStop = hvsImu.sinceStop(now);
            if (!hvsImu.needsFollow(now)) {
                log("event=imu_on_skip reason=recenter_gap since_stop_ms=" + sinceStop);
                return;
            }
            if (writeImuReport(null, true, "proxy_handshake:" + syncReason, true)) {
                recenterAfterFollow("proxy_handshake", sinceStop);
            }
        });
        if (h != null) {
            h.postDelayed(delayed, 800L);
        } else {
            delayed.run();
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
                if (owned && smartAudioSppReady) {
                    submitStreamTask(() -> syncProxyState("tracking_owned"));
                }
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
                hvsImu.resetFollow();
                sendPendingIndependentOff(session, "session_ready");
                int[] ver = resolvedOsVersion();
                byte[] a7 = L2hcMbbProtocol.spatialStatusSync(currentSpatialState(),
                        includeOsVersionTlv, ver[0], ver[1]);
                session.write(a7);
                log("event=tx a7 state=" + currentSpatialState() + " tlv="
                        + (includeOsVersionTlv ? 1 : 0) + " os=" + ver[0] + "." + ver[1]
                        + " frame=" + L2hcMbbProtocol.hex(a7));
                if (explicitTracking) {
                    writeImuReport(session, true, "explicit", true);
                } else if (hvsEnabled && hvsMode == 1 && hvsImu.isStreamActive()) {
                    long now = SystemClock.elapsedRealtime();
                    long sinceStop = hvsImu.sinceStop(now);
                    if (hvsImu.needsFollow(now)) {
                        if (writeImuReport(session, true, "session_ready", true)) {
                            // SPP 晚于流启动建立时，流启动回调因无会话没发 Follow/没人 recenter；
                            // 会话就绪补发 Follow 后同样要在首帧 2B59 前同步重置 HVS（极昼D）。
                            boolean reset = L2hcNative.nativeHvsRecenter();
                            log("event=imu_session_ready since_stop_ms=" + sinceStop
                                    + " reset=" + (reset ? 1 : 0));
                        }
                    } else {
                        log("event=imu_on_skip reason=recenter_gap since_stop_ms=" + sinceStop);
                    }
                } else {
                    // 官方只在 HVS effect 播放期间开 IMU；暂停/未起流先只保持 SPP，
                    // 等编码流 start 回调再发 2B58 Follow，避免暂停期间把开启时头姿当零点。
                    log("event=imu_on_deferred reason=hvs_state stream="
                            + (hvsImu.isStreamActive() ? 1 : 0) + " mode=" + currentSpatialState());
                }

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
                    for (byte[] frame : frames) {
                        handleMbbFrame(frame, session);
                    }
                    if (!session.isOpen()) {
                        log("event=session_closed");
                        break;
                    }
                    if (!isCurrent(gen, mac)) break;
                    long elapsed = SystemClock.elapsedRealtime();
                    // 对齐官方 m00.b.i：仅 imuMode!=1（pending/unconfirmed）时超时重试；
                    // ACK 成功后不因 SPP 通道看不到 HID 上报而反复重发 Follow（极昼D）。
                    boolean followTimeout = hvsImu.isFollowPending()
                            && elapsed - hvsImu.followSentAt() >= HvsImuPolicy.ACK_TIMEOUT_MS;
                    if (followTimeout) {
                        boolean allowed = explicitTracking
                                || (hvsEnabled && hvsMode == 1 && hvsImu.isStreamActive());
                        HvsImuPolicy.TimeoutAction action = hvsImu.nextFollowRetry(allowed);
                        if (action == HvsImuPolicy.TimeoutAction.EXHAUSTED) {
                            log("event=imu_follow_retry_exhausted reason=ack_timeout retries="
                                    + hvsImu.retryCount());
                        } else if (action == HvsImuPolicy.TimeoutAction.RETRY) {
                            int tryNo = hvsImu.retryCount();
                            if (writeImuReport(session, true, "imu_retry_" + tryNo, false)) {
                                log("event=imu_retry try=" + tryNo
                                        + " reason=ack_timeout pending=1"
                                        + (hvsImu.isRetryUnbounded() ? " unbounded=1" : ""));
                            }
                        }
                    }
                }
            } catch (Throwable err) {
                if (isCurrent(gen, mac) && !isOwnedBySmartAudio()) {
                    log("event=track_loop_error err=" + err);
                }
            } finally {
                if (activeSession == session) {
                    activeSession = null;
                    hvsImu.resetFollow();
                }
                if (session != null) session.close();
            }
            if (isCurrent(gen, mac)) {
                sleepQuietly(isOwnedBySmartAudio() ? 300L : 1200L);
            }
        }
        log("event=track_loop_exit mac=" + mac);
    }

    /** 直连与 SmartAudio 代理共用的 MBB 帧处理；只更新蓝牙进程唯一状态机并写 native（极昼D）。 */
    private void handleMbbFrame(byte[] frame, Session s) {
        if (frame == null || frame.length < 8) return;
        boolean crcOk = L2hcMbbProtocol.verifyCrc(frame);
        int svc = L2hcMbbProtocol.service(frame);
        int cmd = L2hcMbbProtocol.command(frame);
        if (svc != L2hcMbbProtocol.SVC_MBB) {
            log("event=rx_other svc=" + svc + " cmd=" + cmd + " crc=" + (crcOk ? 1 : 0)
                    + " raw=" + L2hcMbbProtocol.hex(frame));
            return;
        }
        if (cmd == L2hcMbbProtocol.CMD_IMU_DATA) {
            if (!crcOk) {
                log("event=rx_imucrc_bad raw=" + L2hcMbbProtocol.hex(frame));
                return;
            }
            L2hcMbbProtocol.ImuReport rep = L2hcMbbProtocol.parseImuReport(frame);
            if (rep == null) {
                log("event=rx_imu_parse_failed raw=" + L2hcMbbProtocol.hex(frame));
                return;
            }
            if (rep.isAbnormal()) {
                handleImuAbnormal(frame);
                return;
            }
            // AAM16 SpatialAudioApi.c0：order==1 也会确认 Follow 成功，即使 2B58 ACK 丢失
            // 也不会继续每 3.2s 重发 Follow（极昼D）。
            if (rep.order == 1
                    && (explicitTracking || (hvsEnabled && hvsMode == 1
                            && hvsImu.isStreamActive()))
                    && (hvsImu.isFollowPending() || hvsImu.imuMode() != 1)) {
                markImuFollowActive("order_1");
            }
            float[] q = rep.toHvsQuaternion();
            L2hcNative.nativeSetHvsQuaternion(q[0], q[1], q[2], q[3]);
            imuReportCount++;
            if (imuReportCount == 1 || imuReportCount % 50 == 0) {
                log("event=rx_imu n=" + imuReportCount + " order=" + rep.order
                        + " raw_q=" + rep.f0 + "," + rep.f1 + ","
                        + rep.f2 + "," + rep.f3
                        + " hvs_q=" + q[0] + "," + q[1] + "," + q[2] + "," + q[3]
                        + " path=" + (s == null ? "proxy" : "direct"));
            }
            return;
        }
        if (cmd == L2hcMbbProtocol.CMD_IMU_REPORT) {
            if (crcOk && frame.length >= 9 && (frame[6] & 0xFF) == 0x02) {
                onImuFollowAck(frame[8] & 0xFF);
            } else {
                log("event=rx cmd=58 crc=" + (crcOk ? 1 : 0) + " raw="
                        + L2hcMbbProtocol.hex(frame));
            }
            return;
        }
        if (cmd == L2hcMbbProtocol.CMD_SPATIAL_STATUS) {
            log("event=rx_a7 crc=" + (crcOk ? 1 : 0) + " raw="
                    + L2hcMbbProtocol.hex(frame));
            if (L2hcMbbProtocol.isSpatialQuery(frame)) {
                replySpatialQuery(s, "spatial_query");
            }
            return;
        }
        if (cmd == L2hcMbbProtocol.CMD_WEAR_NOTIFY) {
            log("event=rx_wear crc=" + (crcOk ? 1 : 0) + " raw="
                    + L2hcMbbProtocol.hex(frame));
            return;
        }
        if (frame.length > 64) {
            long now = SystemClock.elapsedRealtime();
            if (now - lastBulkRxLogAt >= 5000L) {
                lastBulkRxLogAt = now;
                log("event=rx_bulk svc=" + svc + " cmd=" + cmd + " len=" + frame.length
                        + " crc=" + (crcOk ? 1 : 0));
            }
            return;
        }
        log("event=rx crc=" + (crcOk ? 1 : 0) + " " + L2hcMbbProtocol.describeFrame(frame)
                + " raw=" + L2hcMbbProtocol.hex(frame));
    }

    private void replySpatialQuery(Session s, String reason) {
        int state = currentSpatialState();
        int[] v = resolvedOsVersion();
        byte[] a7 = L2hcMbbProtocol.spatialStatusSync(state,
                includeOsVersionTlv, v[0], v[1]);
        boolean ok = false;
        if (isOwnedBySmartAudio()) {
            ok = sendProxyFrame(a7, "a7_query_reply_" + reason);
        } else if (s != null && s.isOpen()) {
            try {
                s.write(a7);
                ok = true;
            } catch (Throwable err) {
                log("event=a7_query_reply_error err=" + err);
            }
        }
        log("event=a7_query_reply state=" + state + " ok=" + ok + " reason=" + reason);
    }

    private void handleImuAbnormal(byte[] frame) {
        log("event=imu_abnormal order=-1 raw=" + L2hcMbbProtocol.hex(frame));
        if (hvsEnabled && hvsMode == 1 && hvsImu.isFollowActiveOrPending()) {
            // 与官方 / 旧桥接一致：异常时停止本次上报；不再销毁整个跟踪线程（极昼D）。
            writeImuReport(null, false, "imu_abnormal", false);
        }
    }

    private void scheduleProxyFollowRetry(long actionGen, String reason) {
        Handler h = mainHandler;
        if (h == null) return;
        h.postDelayed(() -> onProxyFollowRetryTimeout(actionGen, reason),
                HvsImuPolicy.ACK_TIMEOUT_MS);
    }

    private void onProxyFollowRetryTimeout(long actionGen, String reason) {
        if (actionGen != hvsImu.actionGeneration()) return;
        if (!isOwnedBySmartAudio() || !smartAudioSppReady) return;
        if (!hvsEnabled || hvsMode != 1 || !hvsImu.isStreamActive()) return;
        if (hvsImu.imuMode() == 1 || !hvsImu.isFollowPending()) return;
        HvsImuPolicy.TimeoutAction action = hvsImu.nextFollowRetry(true);
        if (action == HvsImuPolicy.TimeoutAction.EXHAUSTED) {
            log("event=imu_follow_retry_exhausted reason=proxy_" + reason
                    + " retries=" + hvsImu.retryCount());
            return;
        }
        if (action != HvsImuPolicy.TimeoutAction.RETRY) return;
        int tryNo = hvsImu.retryCount();
        log("event=imu_retry try=" + tryNo + " reason=proxy_" + reason
                + " pending=1" + (hvsImu.isRetryUnbounded() ? " unbounded=1" : ""));
        if (writeImuReport(null, true, "proxy_retry_" + tryNo, false)) {
            // 重试不重复 recenter，保持首次 Follow 前的同步归零。
        }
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
        private final Object writeLock = new Object();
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

        void write(byte[] data) throws Exception {
            // 写用独立短锁：不能与 readFrames 的阻塞轮询共用 this 监视器，
            // 否则读线程持锁 poll 会让 Follow/Stop 写入被饿死数百毫秒到数秒（极昼D）。
            synchronized (writeLock) {
                if (closed) throw new IllegalStateException("session closed");
                os.write(data);
                os.flush();
            }
        }

        byte[][] readFrames(long timeoutMs) {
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
