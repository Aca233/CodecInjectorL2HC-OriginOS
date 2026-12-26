// 作者：极昼D
package io.github.wxxsfxyzm.codecinjector.l2hc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class HvsSppRouterTest {
    private static final class FakeClock implements HvsSppRouter.Clock {
        long now;
        @Override public long elapsedRealtime() { return now; }
    }

    @Test public void ownerHeartbeatTimeoutAndReclaim() {
        FakeClock clock = new FakeClock();
        HvsSppRouter r = new HvsSppRouter(clock);
        assertFalse(r.isOwned());
        HvsSppRouter.OwnerUpdate first = r.onHeartbeat(true, 7L);
        assertFalse(first.wasOwned);
        assertTrue(first.newSession);
        assertTrue(r.isOwned());
        assertTrue(r.isProxyReady());
        assertEquals(7L, r.epoch());
        clock.now = HvsSppRouter.OWNER_TIMEOUT_MS - 1L;
        assertTrue(r.isOwned());
        clock.now = HvsSppRouter.OWNER_TIMEOUT_MS;
        assertFalse(r.isOwned());
        assertFalse(r.isProxyReady());
        clock.now = HvsSppRouter.OWNER_TIMEOUT_MS + 1L;
        HvsSppRouter.OwnerUpdate again = r.onHeartbeat(true, 8L);
        assertFalse(again.wasOwned);
        assertTrue(again.newSession);
        assertTrue(again.epochChanged);
    }

    @Test public void sppDropInvalidatesHandshakeAndBlocksProxy() {
        FakeClock clock = new FakeClock();
        HvsSppRouter r = new HvsSppRouter(clock);
        r.onHeartbeat(true, 3L);
        long hs = r.bumpHandshake();
        assertTrue(r.isHandshakeCurrent(3L, hs));
        HvsSppRouter.OwnerUpdate u = r.onHeartbeat(false, 4L);
        assertTrue(u.sessionLost);
        assertTrue(u.epochChanged);
        assertFalse(r.isProxyReady());
        assertFalse(r.isHandshakeCurrent(4L, hs));
        assertNull(r.beginTx());
    }

    @Test public void txLifecycleEpochAndStatus() {
        FakeClock clock = new FakeClock();
        HvsSppRouter r = new HvsSppRouter(clock);
        r.onHeartbeat(true, 1L);
        HvsSppRouter.ProxyTx tx1 = r.beginTx();
        assertNotNull(tx1);
        assertEquals(1L, tx1.txId);
        assertEquals(HvsSppRouter.TxStatus.PENDING, r.txStatus(tx1.txId));
        assertTrue(r.acceptRx(1L));
        assertFalse(r.acceptRx(2L));
        assertFalse(r.onTxResult(2L, tx1.txId, true).accepted);
        assertEquals(HvsSppRouter.TxStatus.PENDING, r.txStatus(tx1.txId));
        assertTrue(r.onTxResult(1L, tx1.txId, true).accepted);
        assertEquals(HvsSppRouter.TxStatus.DONE_OK, r.txStatus(tx1.txId));
        HvsSppRouter.ProxyTx tx2 = r.beginTx();
        assertNotNull(tx2);
        assertEquals(2L, tx2.txId);
        assertTrue(r.onTxResult(1L, tx2.txId, false).accepted);
        assertEquals(HvsSppRouter.TxStatus.DONE_FAILED, r.txStatus(tx2.txId));
    }

    @Test public void txIdPersistsAcrossHeartbeatTimeout() {
        FakeClock clock = new FakeClock();
        HvsSppRouter r = new HvsSppRouter(clock);
        r.onHeartbeat(true, 1L);
        HvsSppRouter.ProxyTx tx = r.beginTx();
        assertNotNull(tx);
        clock.now = HvsSppRouter.OWNER_TIMEOUT_MS + 1000L;
        assertFalse(r.isOwned());
        r.onHeartbeat(true, 2L);
        HvsSppRouter.ProxyTx next = r.beginTx();
        assertNotNull(next);
        assertEquals(tx.txId + 1, next.txId);
        assertEquals(2L, next.epoch);
    }

    @Test public void staleOrUnknownTxResultIsRejected() {
        FakeClock clock = new FakeClock();
        HvsSppRouter r = new HvsSppRouter(clock);
        r.onHeartbeat(true, 1L);
        assertFalse(r.onTxResult(1L, 99L, true).accepted);
        HvsSppRouter.ProxyTx tx1 = r.beginTx();
        HvsSppRouter.ProxyTx tx2 = r.beginTx();
        assertNotNull(tx1);
        assertNotNull(tx2);
        assertTrue(r.onTxResult(1L, tx2.txId, true).accepted);
        assertEquals(HvsSppRouter.TxStatus.DONE_OK, r.txStatus(tx2.txId));
        assertFalse(r.onTxResult(1L, tx1.txId, false).accepted);
        assertEquals(HvsSppRouter.TxStatus.DONE_OK, r.txStatus(tx2.txId));
    }
}