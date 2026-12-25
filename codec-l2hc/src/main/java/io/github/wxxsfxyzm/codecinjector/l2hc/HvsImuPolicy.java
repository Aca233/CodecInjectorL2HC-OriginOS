// 作者：极昼D
package io.github.wxxsfxyzm.codecinjector.l2hc;

/**
 * HVS 头部追踪 IMU 状态机（纯 Java，无 Android 依赖，极昼D）。
 *
 * <p>统一蓝牙进程 L2hcMbbSpatial 与 SmartAudio 桥接的规则：
 * 播放起停 600ms 去抖、暂停 <1900ms 保持声场锚点、>=1900ms 重发 2B58 Follow、
 * ACK result==0/首个 order==1 确认、result==2 无限重试、3.2s 超时最多 3 次。
 */
final class HvsImuPolicy {
    static final long RECENTER_GAP_MS = 1900L;
    static final long STOP_DEBOUNCE_MS = 600L;
    static final long ACK_TIMEOUT_MS = 3200L;
    static final int MAX_RETRIES = 3;

    enum AckOutcome {
        IGNORED,
        CONFIRMED,
        STOP_ACK,
        RETRY_UNBOUNDED,
        NACK
    }

    enum TimeoutAction {
        NONE,
        RETRY,
        EXHAUSTED
    }

    private boolean streamActive;
    private long lastStopAt;
    private long lastStreamStartAt;
    private long streamGeneration;
    private int imuMode;
    private boolean followPending;
    private boolean stopPending;
    private int retryCount;
    private boolean retryUnbounded;
    private long followSentAt;
    private long actionGeneration;
    // HVS-A4：2B25 佩戴状态；未知时保持现行为（不拦截 Follow）。
    private boolean wearKnown;
    private boolean bothWorn;

    /** @return true 表示流状态实际发生变化。 */
    synchronized boolean setStreamActive(boolean active, long now) {
        if (active == streamActive) return false;
        if (active) {
            streamActive = true;
            lastStreamStartAt = now;
            streamGeneration++;
        } else {
            streamActive = false;
            lastStopAt = now;
            streamGeneration++;
        }
        return true;
    }

    synchronized boolean isStreamActive() {
        return streamActive;
    }

    synchronized long lastStreamStartAt() {
        return lastStreamStartAt;
    }

    synchronized long streamGeneration() {
        return streamGeneration;
    }

    synchronized boolean isStopDebounceCurrent(long generation) {
        return generation == streamGeneration && !streamActive;
    }

    synchronized long sinceStop(long now) {
        return lastStopAt == 0 ? -1L : now - lastStopAt;
    }

    synchronized boolean recenterGapElapsed(long now) {
        return lastStopAt == 0 || now - lastStopAt >= RECENTER_GAP_MS;
    }

    synchronized boolean needsFollow(long now) {
        return recenterGapElapsed(now) || imuMode != 1;
    }

    synchronized int imuMode() {
        return imuMode;
    }

    synchronized void onWear(boolean left, boolean right) {
        wearKnown = true;
        bothWorn = left && right;
    }

    synchronized void clearWear() {
        wearKnown = false;
        bothWorn = false;
    }

    synchronized boolean isWearKnown() {
        return wearKnown;
    }

    synchronized boolean isBothWorn() {
        return bothWorn;
    }

    synchronized boolean canStartFollow() {
        return !wearKnown || bothWorn;
    }

    synchronized boolean isFollowPending() {
        return followPending;
    }

    synchronized boolean isStopPending() {
        return stopPending;
    }

    synchronized boolean isFollowActiveOrPending() {
        return imuMode == 1 || followPending;
    }

    synchronized int retryCount() {
        return retryCount;
    }

    synchronized boolean isRetryUnbounded() {
        return retryUnbounded;
    }

    synchronized long followSentAt() {
        return followSentAt;
    }

    synchronized long actionGeneration() {
        return actionGeneration;
    }

    synchronized void onFollowSent(long now, boolean newSequence) {
        followPending = true;
        stopPending = false;
        imuMode = 0;
        followSentAt = now;
        if (newSequence) {
            // 新建 Follow 序列重置重试预算；重试延续同一序列时保留计数。
            retryCount = 0;
            retryUnbounded = false;
        }
        actionGeneration++;
    }

    synchronized void onImuOff(boolean expectAck) {
        followPending = false;
        stopPending = expectAck;
        imuMode = 0;
        retryCount = 0;
        retryUnbounded = false;
        actionGeneration++;
    }

    synchronized AckOutcome onFollowAck(int result) {
        if (result == 0) {
            // 停止 ACK 与 Follow 确认共用 2B58 result==0，优先消费停止 ACK，避免误置 imuMode=1。
            if (stopPending && !followPending) {
                stopPending = false;
                actionGeneration++;
                return AckOutcome.STOP_ACK;
            }
            // 只有确实在等 Follow ACK 时才确认；否则无法区分“停止 ACK”或延迟重复 ACK，
            // 会误把 imuMode 置 1 并让后续 Follow 被 already_on 跳过（极昼D）。
            if (followPending) {
                stopPending = false;
                followPending = false;
                imuMode = 1;
                retryCount = 0;
                retryUnbounded = false;
                actionGeneration++;
                return AckOutcome.CONFIRMED;
            }
            return AckOutcome.IGNORED;
        }
        if (result == 2) {
            if (followPending) {
                retryUnbounded = true;
                return AckOutcome.RETRY_UNBOUNDED;
            }
            return AckOutcome.IGNORED;
        }
        retryUnbounded = false;
        return AckOutcome.NACK;
    }

    /** 首个 order==1 上报确认 Follow；已确认且非 pending 时返回 false（忽略）。 */
    synchronized boolean confirmFollow() {
        if (!followPending && imuMode == 1) return false;
        followPending = false;
        stopPending = false;
        imuMode = 1;
        retryCount = 0;
        retryUnbounded = false;
        actionGeneration++;
        return true;
    }



    synchronized void resetFollow() {
        resetFollowFields();
    }

    /** 断开连接/A2DP 重连：结束虚拟流并重置 Follow 状态。 */
    synchronized void onDisconnected() {
        streamActive = false;
        streamGeneration++;
        resetFollowFields();
    }

    private void resetFollowFields() {
        followPending = false;
        stopPending = false;
        imuMode = 0;
        retryCount = 0;
        retryUnbounded = false;
        actionGeneration++;
    }

    /**
     * Follow ACK 超时决策。调用方已确认到达 3.2s 超时且当前处于 Follow/流上下文，
     * 这里只负责重试次数上限与 result==2 的无限重试语义。
     */
    synchronized TimeoutAction nextFollowRetry(boolean allowed) {
        if (!allowed || !followPending) return TimeoutAction.NONE;
        if (!retryUnbounded && retryCount >= MAX_RETRIES) {
            followPending = false;
            actionGeneration++;
            return TimeoutAction.EXHAUSTED;
        }
        retryCount++;
        return TimeoutAction.RETRY;
    }
}