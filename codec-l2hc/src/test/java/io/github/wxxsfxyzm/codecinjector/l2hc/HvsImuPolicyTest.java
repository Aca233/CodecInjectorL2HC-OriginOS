// 作者：极昼D
package io.github.wxxsfxyzm.codecinjector.l2hc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class HvsImuPolicyTest {
    @Test public void recenterGapAndStreamDebounce() {
        HvsImuPolicy p = new HvsImuPolicy();
        assertTrue(p.needsFollow(1000L));
        assertTrue(p.setStreamActive(true, 1000L));
        assertFalse(p.setStreamActive(true, 1050L));
        assertTrue(p.setStreamActive(false, 2000L));
        long debounceGen = p.streamGeneration();
        assertTrue(p.isStopDebounceCurrent(debounceGen));
        assertTrue(p.setStreamActive(true, 3000L));
        assertFalse(p.isStopDebounceCurrent(debounceGen));
        assertFalse(p.recenterGapElapsed(3000L)); // lastStop=2000, gap=1000 < 1900
        assertTrue(p.needsFollow(3000L));  // imuMode 仍为 0，需要 Follow
        assertTrue(p.recenterGapElapsed(4000L));  // gap=2000 >= 1900
    }

    @Test public void followAckConfirmAndIgnored() {
        HvsImuPolicy p = new HvsImuPolicy();
        p.onFollowSent(100L, true);
        assertTrue(p.isFollowPending());
        assertEquals(0, p.imuMode());
        assertEquals(HvsImuPolicy.AckOutcome.CONFIRMED, p.onFollowAck(0));
        assertTrue(p.imuMode() == 1 && !p.isFollowPending());
        assertEquals(HvsImuPolicy.AckOutcome.IGNORED, p.onFollowAck(0));
        assertFalse(p.confirmFollow());
    }

    @Test public void unsolicitedAckCannotConfirmFollow() {
        HvsImuPolicy p = new HvsImuPolicy();
        assertEquals(HvsImuPolicy.AckOutcome.IGNORED, p.onFollowAck(0));
        assertEquals(0, p.imuMode());
        assertFalse(p.isFollowPending());
        // 发过 Stop 后延迟到达的 ACK 也只消费 stopPending，不能把 imuMode 置 1。
        p.onImuOff(true);
        assertEquals(HvsImuPolicy.AckOutcome.STOP_ACK, p.onFollowAck(0));
        assertEquals(0, p.imuMode());
        assertEquals(HvsImuPolicy.AckOutcome.IGNORED, p.onFollowAck(0));
        assertEquals(0, p.imuMode());
    }

    @Test public void resultTwoKeepsRetryingUnbounded() {
        HvsImuPolicy p = new HvsImuPolicy();
        p.onFollowSent(100L, true);
        assertEquals(HvsImuPolicy.AckOutcome.RETRY_UNBOUNDED, p.onFollowAck(2));
        assertTrue(p.isRetryUnbounded());
        for (int i = 0; i < 5; i++) {
            assertEquals(HvsImuPolicy.TimeoutAction.RETRY, p.nextFollowRetry(true));
            p.onFollowSent(100L + i, false);
        }
        assertEquals(5, p.retryCount());
        assertTrue(p.isFollowPending());
    }

    @Test public void timeoutRetriesThenExhausts() {
        HvsImuPolicy p = new HvsImuPolicy();
        p.onFollowSent(100L, true);
        assertEquals(HvsImuPolicy.TimeoutAction.RETRY, p.nextFollowRetry(true));
        assertEquals(1, p.retryCount());
        p.onFollowSent(200L, false);
        assertEquals(HvsImuPolicy.TimeoutAction.RETRY, p.nextFollowRetry(true));
        p.onFollowSent(300L, false);
        assertEquals(HvsImuPolicy.TimeoutAction.RETRY, p.nextFollowRetry(true));
        assertEquals(3, p.retryCount());
        p.onFollowSent(400L, false);
        assertEquals(HvsImuPolicy.TimeoutAction.EXHAUSTED, p.nextFollowRetry(true));
        assertFalse(p.isFollowPending());
        assertEquals(HvsImuPolicy.TimeoutAction.NONE, p.nextFollowRetry(true));
    }

    @Test public void nackAndStopAck() {
        HvsImuPolicy p = new HvsImuPolicy();
        p.onFollowSent(100L, true);
        p.onFollowAck(2);
        assertEquals(HvsImuPolicy.AckOutcome.NACK, p.onFollowAck(1));
        assertFalse(p.isRetryUnbounded());
        p.onImuOff(true);
        assertTrue(p.isStopPending());
        assertEquals(HvsImuPolicy.AckOutcome.STOP_ACK, p.onFollowAck(0));
        assertFalse(p.isStopPending());
        assertEquals(0, p.imuMode());
        assertFalse(p.isFollowPending());
    }

    @Test public void shortPauseKeepsFollowAndLongPauseNeedsFollow() {
        HvsImuPolicy p = new HvsImuPolicy();
        p.setStreamActive(true, 100L);
        p.onFollowSent(100L, true);
        assertEquals(HvsImuPolicy.AckOutcome.CONFIRMED, p.onFollowAck(0));

        p.setStreamActive(false, 1000L);
        p.setStreamActive(true, 2500L); // 1500ms < 1900ms：短暂停保持锚点
        assertFalse(p.needsFollow(2500L));

        p.setStreamActive(false, 3000L);
        p.setStreamActive(true, 5000L); // 2000ms >= 1900ms：长暂停重发 Follow
        assertTrue(p.needsFollow(5000L));
    }

    @Test public void newSequenceResetsRetryBudgetButRetryKeepsIt() {
        HvsImuPolicy p = new HvsImuPolicy();
        p.onFollowSent(100L, true);
        assertEquals(HvsImuPolicy.TimeoutAction.RETRY, p.nextFollowRetry(true));
        assertEquals(1, p.retryCount());
        p.onFollowSent(3300L, false);
        assertEquals(1, p.retryCount());

        p.onFollowSent(4000L, true);
        assertEquals(0, p.retryCount());
        assertTrue(p.isFollowPending());
        assertFalse(p.isRetryUnbounded());
    }

    @Test public void abnormalAndDisconnectReset() {
        HvsImuPolicy p = new HvsImuPolicy();
        p.setStreamActive(true, 100L);
        p.onFollowSent(100L, true);
        assertTrue(p.isFollowActiveOrPending());
        p.resetFollow();
        assertFalse(p.isFollowActiveOrPending());
        assertTrue(p.isStreamActive());
        p.onFollowSent(200L, true);
        p.onDisconnected();
        assertFalse(p.isStreamActive());
        assertFalse(p.isFollowPending());
        assertEquals(0, p.imuMode());
    }

    @Test public void wearGateUnknownAllowsAndNonBothBlocks() {
        HvsImuPolicy p = new HvsImuPolicy();
        assertTrue(p.canStartFollow()); // 未知佩戴不拦截
        p.onWear(true, false);
        assertTrue(p.isWearKnown());
        assertFalse(p.isBothWorn());
        assertFalse(p.canStartFollow());
        p.onFollowSent(100L, true);
        p.onImuOff(false);
        assertEquals(0, p.imuMode());
        assertFalse(p.isFollowPending());
        p.onWear(true, true);
        assertTrue(p.isBothWorn());
        assertTrue(p.canStartFollow());
        p.onWear(false, false);
        assertFalse(p.canStartFollow());
        p.clearWear();
        assertFalse(p.isWearKnown());
        assertTrue(p.canStartFollow());
    }
}
