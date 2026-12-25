// 作者：极昼D
package io.github.wxxsfxyzm.codecinjector.l2hc;

import android.os.Handler;
import android.os.SystemClock;

/**
 * HVS 播放活动监测（极昼D）。
 *
 * <p>HVS-Q2 从 L2hcMbbSpatial 拆出：只负责 200ms 轮询 native 的“距最后一帧可闻 PCM”时间戳，
 * 把播放起停转换成 onHvsStreamState 事件。播放/暂停阈值仍由 HvsImuPolicy 决策，本类不持业务状态。
 */
final class HvsPlaybackMonitor {
    // L2HC 编码器 init 只发生在 A2DP 连接/重配，暂停播放不会 cleanup；
    // 因此播放起停用 native 帧时间戳判定（与 btif_a2dp_source_audio_tx_start/stop 对齐）。
    static final long IDLE_MS = 300L;
    static final long POLL_MS = 200L;
    static final long START_GRACE_MS = 800L;

    interface Callbacks {
        boolean isEnabled();
        boolean isStreamActive();
        long lastStreamStartAt();
        void log(String message);
        void onAudibleStart(long frameAt);
        void onAudibleStop(long stopAt);
    }

    private final Callbacks callbacks;
    private volatile Handler handler;
    private volatile boolean started;

    HvsPlaybackMonitor(Callbacks callbacks) {
        this.callbacks = callbacks;
    }

    void start(Handler h) {
        if (h == null) return;
        handler = h;
        if (started) return;
        started = true;
        h.postDelayed(this::tick, POLL_MS);
    }

    private void tick() {
        Handler h = handler;
        try {
            int ms = L2hcNative.nativeMsSinceLastAudible();
            long now = SystemClock.elapsedRealtime();
            if (callbacks.isEnabled() && ms >= 0 && ms < IDLE_MS) {
                if (!callbacks.isStreamActive()) {
                    long frameAt = now - ms;
                    callbacks.log("event=hvs_playback_watch active=1 ms_since_audible=" + ms
                            + " frame_at=" + frameAt);
                    callbacks.onAudibleStart(frameAt);
                }
            } else if (callbacks.isStreamActive()
                    && now - callbacks.lastStreamStartAt() >= START_GRACE_MS) {
                long stopAt = ms >= 0 ? now - ms : now;
                callbacks.log("event=hvs_playback_watch active=0 ms_since_audible=" + ms
                        + " stop_at=" + stopAt);
                callbacks.onAudibleStop(stopAt);
            }
        } catch (Throwable error) {
            callbacks.log("event=hvs_playback_watch_error err=" + error);
        }
        // 仅在 HVS 开启或仍有虚拟流需要收尾时轮询；关闭后自动停表，避免蓝牙主线程常驻唤醒。
        if (callbacks.isEnabled() || callbacks.isStreamActive()) {
            Handler next = handler;
            if (next != null) next.postDelayed(this::tick, POLL_MS);
        } else {
            started = false;
        }
    }
}