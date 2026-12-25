// 作者：极昼D
package io.github.wxxsfxyzm.codecinjector.l2hc;

import android.os.Handler;
import android.os.SystemClock;

/**
 * HVS IMU 指令与原点重置编排（HVS-Q2 从 L2hcMbbSpatial 拆出，极昼D）。
 * 管理 HvsImuPolicy 与 Follow/Stop/recenter 重试；socket/SPP 收发由 L2hcMbbSpatial 提供。
 */
final class HvsImuController {
    private final L2hcMbbSpatial owner;
    private final HvsImuPolicy policy = new HvsImuPolicy();
    private long pendingRecenterTxId = -1L;
    private String pendingRecenterPath;
    private long pendingRecenterSinceStop = -1L;

    HvsImuController(L2hcMbbSpatial owner) {
        this.owner = owner;
    }

    HvsImuPolicy policy() {
        return policy;
    }

    /** HVS-A4：佩戴状态未知时放行；明确非双耳时阻止启动/恢复 Follow（极昼D）。 */
    boolean canFollowNow(String reason) {
        if (policy.canStartFollow()) return true;
        owner.log("event=imu_on_deferred reason=wear_not_both source=" + reason);
        return false;
    }

    /** 本地停止本轮跟踪（例如佩戴变单耳）：清 policy 和待执行 recenter，但不发 2B58 00。 */
    void clearFollowLocal() {
        synchronized (this) {
            pendingRecenterTxId = -1L;
            pendingRecenterPath = null;
            pendingRecenterSinceStop = -1L;
        }
        policy.onImuOff(false);
    }

    boolean writeImuReport(boolean on, String reason, boolean newSequence) {
        return writeImuReport(owner.activeSession, on, reason, newSequence);
    }

    /**
     * 统一 IMU 指令出口：SmartAudio 持有 SPP 时经代理广播发送，否则走 MBB 自有会话。
     * 状态机只有本实例一份（HVS-Q1，极昼D）。
     */
    boolean writeImuReport(HvsMbbSession s, boolean on, String reason, boolean newSequence) {
        byte[] frame = L2hcMbbProtocol.imuReport(on);
        boolean ok;
        if (owner.isOwnedBySmartAudio()) {
            ok = owner.sendProxyFrame(frame, reason);
        } else if (s != null && s.isOpen()) {
            try {
                s.write(frame);
                ok = true;
            } catch (Throwable error) {
                owner.log("event=imu_report_error on=" + (on ? 1 : 0) + " reason=" + reason
                        + " err=" + error);
                ok = false;
            }
        } else {
            ok = false;
        }
        if (!ok) {
            owner.log("event=imu_report_pending on=" + (on ? 1 : 0) + " reason=" + reason);
            return false;
        }
        if (on) {
            // Follow 发送成功只代表已发出；与官方一致，等 2B58 ACK result==0/首个 order==1。
            policy.onFollowSent(SystemClock.elapsedRealtime(), newSequence);
            if (owner.isOwnedBySmartAudio()) {
                scheduleProxyFollowRetry(policy.actionGeneration(), reason);
            }
        } else {
            synchronized (this) {
                pendingRecenterTxId = -1L;
                pendingRecenterPath = null;
            }
            policy.onImuOff(true);
        }
        owner.log("event=tx imu_on=" + (on ? 1 : 0) + " reason=" + reason
                + (on ? " pending=1" : ""));
        return true;
    }

    void recenterAfterFollow(String path, long sinceStopMs) {
        if (owner.isOwnedBySmartAudio()) {
            // 代理路径是异步广播写 SPP：等 SmartAudio 回执确认 Follow 真正写入后再 recenter，
            // 避免 recenter 抢在 Follow 之前（极昼D）。
            long txId = owner.sppRouter.lastTxId();
            HvsSppRouter.TxStatus status = owner.sppRouter.txStatus(txId);
            if (status == HvsSppRouter.TxStatus.PENDING) {
                synchronized (this) {
                    pendingRecenterTxId = txId;
                    pendingRecenterPath = path;
                    pendingRecenterSinceStop = sinceStopMs;
                }
                owner.log("event=hvs_recenter_deferred tx=" + txId + " path=" + path
                        + " since_stop_ms=" + sinceStopMs);
                return;
            }
            if (status != HvsSppRouter.TxStatus.DONE_OK) {
                owner.log("event=hvs_recenter_skipped reason=follow_tx_failed tx=" + txId
                        + " path=" + path);
                return;
            }
        }
        recenterAfterFollowNow(path, sinceStopMs);
    }

    void recenterAfterFollowNow(String path, long sinceStopMs) {
        boolean reset = L2hcNative.nativeHvsRecenter();
        owner.log("event=hvs_recenter since_stop_ms=" + sinceStopMs
                + " reset=" + (reset ? 1 : 0) + " path=" + path);
    }

    void markImuFollowActive(String source) {
        boolean wasPending = policy.isFollowPending();
        if (!policy.confirmFollow()) {
            owner.log("event=imu_follow_confirm_ignored source=" + source);
            return;
        }
        owner.log("event=imu_follow_confirm source=" + source
                + " pending=" + (wasPending ? 1 : 0));
        L2hcNative.nativeHvsMarkFollowAck();
    }

    void onImuFollowAck(int result) {
        if (result == 0) {
            boolean wasPending = policy.isFollowPending();
            int previousMode = policy.imuMode();
            HvsImuPolicy.AckOutcome outcome = policy.onFollowAck(0);
            if (outcome == HvsImuPolicy.AckOutcome.CONFIRMED) {
                owner.log("event=imu_follow_confirm source=ack0 pending=" + (wasPending ? 1 : 0)
                        + " prev_mode=" + previousMode);
                owner.log("event=imu_follow_ack ok=1 path=legacy_ack");
                L2hcNative.nativeHvsMarkFollowAck();
            } else if (outcome == HvsImuPolicy.AckOutcome.STOP_ACK) {
                owner.log("event=imu_stop_ack ok=1 path=legacy_ack");
            } else {
                owner.log("event=imu_follow_ack_ignored pending=0");
            }
        } else if (result == 2) {
            if (!policy.isFollowPending()) {
                owner.log("event=imu_follow_ack_ignored result=2 pending=0");
                return;
            }
            // AAM16 m00.b.i：result==2 时按 3.2s 继续重试且不消耗 3 次上限，
            // 直到模式关闭或后续 ACK/上报成功（极昼D）。
            policy.onFollowAck(2);
            owner.log("event=imu_cmd_retry result=2 unbounded=1 retries=" + policy.retryCount());
        } else {
            // AAM16 i()：result==1 不延长/不清除重试上限，达到上限后停止。
            policy.onFollowAck(result);
            owner.log("event=imu_cmd_nack result=" + result
                    + " pending=" + (policy.isFollowPending() ? 1 : 0));
        }
    }

    /**
     * 请求发送一次关闭耳机侧独立空间音频（feature 24 mode=0）（极昼D）。
     * 部分耳机开启独立空间音频时会与 L2HC 互斥并回落到 AAC；本 ROM 上
     * AAC→L2HC 原地重配置失败还可能把 A2DP 移出音频策略，造成扬声器出声。
     * 因此在开启高清空间音频或调整其模式/声场时，需要额外关闭耳机侧独立空间音频开关。
     */
    public void requestRecenter(String reason) {
        if (!owner.hvsEnabled || owner.hvsMode != 1 || owner.explicitTracking) return;
        owner.submitStreamTask(() -> {
            if (!owner.hvsEnabled || owner.hvsMode != 1 || owner.explicitTracking) return;
            if (!policy.isStreamActive()) {
                policy.resetFollow();
                owner.log("event=hvs_recenter_pending reason=" + reason + " stream=0");
                return;
            }
            if (policy.isFollowPending()) {
                owner.log("event=hvs_recenter_skip reason=" + reason + " pending=1");
                return;
            }
            if (!canFollowNow(reason)) return;
            HvsMbbSession s = owner.activeSession;
            if (!owner.isOwnedBySmartAudio() && (s == null || !s.isOpen())) {
                owner.log("event=hvs_recenter_skip reason=" + reason + " no_session");
                return;
            }
            if (writeImuReport(owner.isOwnedBySmartAudio() ? null : s, true, reason, true)) {
                recenterAfterFollow(reason, -1L);
            }
        });
    }

    void onProxyTxResult(long proxyEpoch, long txId, boolean ok) {
        HvsSppRouter.TxResult result = owner.sppRouter.onTxResult(proxyEpoch, txId, ok);
        if (!result.accepted) return;
        owner.log("event=proxy_tx_result tx=" + txId + " ok=" + (ok ? 1 : 0)
                + " epoch=" + proxyEpoch);
        String path = null;
        long sinceStop = -1L;
        synchronized (this) {
            if (txId == pendingRecenterTxId) {
                path = pendingRecenterPath;
                sinceStop = pendingRecenterSinceStop;
                pendingRecenterTxId = -1L;
                pendingRecenterPath = null;
            }
        }
        if (path != null) {
            if (ok) recenterAfterFollowNow(path, sinceStop);
            else owner.log("event=hvs_recenter_skipped reason=follow_tx_failed tx=" + txId + " path=" + path);
        }
    }

    void scheduleProxyFollowRetry(long actionGen, String reason) {
        Handler h = owner.mainHandler;
        if (h == null) return;
        h.postDelayed(() -> onProxyFollowRetryTimeout(actionGen, reason),
                HvsImuPolicy.ACK_TIMEOUT_MS);
    }

    void onProxyFollowRetryTimeout(long actionGen, String reason) {
        if (actionGen != policy.actionGeneration()) return;
        if (!owner.isOwnedBySmartAudio() || !owner.sppRouter.isSppReady()) return;
        if (!owner.hvsEnabled || owner.hvsMode != 1 || !policy.isStreamActive()) return;
        if (policy.imuMode() == 1 || !policy.isFollowPending()) return;
        if (!canFollowNow("proxy_retry_" + reason)) return;
        HvsImuPolicy.TimeoutAction action = policy.nextFollowRetry(true);
        if (action == HvsImuPolicy.TimeoutAction.EXHAUSTED) {
            owner.log("event=imu_follow_retry_exhausted reason=proxy_" + reason
                    + " retries=" + policy.retryCount());
            return;
        }
        if (action != HvsImuPolicy.TimeoutAction.RETRY) return;
        int tryNo = policy.retryCount();
        owner.log("event=imu_retry try=" + tryNo + " reason=proxy_" + reason
                + " pending=1" + (policy.isRetryUnbounded() ? " unbounded=1" : ""));
        if (writeImuReport(null, true, "proxy_retry_" + tryNo, false)) {
            // 重试不重复 recenter，保持首次 Follow 前的同步归零。
        }
    }
}
