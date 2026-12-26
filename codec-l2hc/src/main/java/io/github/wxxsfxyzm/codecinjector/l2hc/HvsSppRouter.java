// 作者：极昼D
package io.github.wxxsfxyzm.codecinjector.l2hc;

/**
 * SmartAudio 代理 / MBB 直连的 SPP 路由与 owner/epoch 状态（HVS-Q1，极昼D）。
 *
 * <p>纯 Java，无 Android 依赖，便于单测。只维护“当前谁持有 SPP、代理是否可用、
 * 代理帧的 epoch/txId 和回执”，不做任何 Follow/recenter 业务决策。
 */
public final class HvsSppRouter {
    public interface Clock {
        long elapsedRealtime();
    }

    /**
     * SmartAudio 心跳超时：超过该时间未收到心跳即视为进程不在了，回退 MBB。
     * 心跳周期为 5s；留 3 个周期余量，避免 SmartAudio/蓝牙任一主线程短暂卡顿
     * 超过 1s 就误判 owner 过期，来回抢 SPP（极昼D）。
     */
    public static final long OWNER_TIMEOUT_MS = 15000L;

    public static final class OwnerUpdate {
        public final boolean wasOwned;
        public final boolean wasReady;
        public final boolean ready;
        public final boolean epochChanged;
        public final long oldEpoch;
        public final long epoch;
        public final boolean newSession;
        public final boolean sessionLost;

        OwnerUpdate(boolean wasOwned, boolean wasReady, boolean ready,
                    boolean epochChanged, long oldEpoch, long epoch,
                    boolean newSession, boolean sessionLost) {
            this.wasOwned = wasOwned;
            this.wasReady = wasReady;
            this.ready = ready;
            this.epochChanged = epochChanged;
            this.oldEpoch = oldEpoch;
            this.epoch = epoch;
            this.newSession = newSession;
            this.sessionLost = sessionLost;
        }
    }

    public static final class ProxyTx {
        public final long epoch;
        public final long txId;

        ProxyTx(long epoch, long txId) {
            this.epoch = epoch;
            this.txId = txId;
        }
    }

    public static final class TxResult {
        public final boolean accepted;
        public final long epoch;
        public final long txId;
        public final boolean ok;

        TxResult(boolean accepted, long epoch, long txId, boolean ok) {
            this.accepted = accepted;
            this.epoch = epoch;
            this.txId = txId;
            this.ok = ok;
        }
    }

    public enum TxStatus {
        UNKNOWN,
        PENDING,
        DONE_OK,
        DONE_FAILED
    }

    private final Clock clock;
    private long ownerUntil;
    private boolean sppReady;
    private long proxyEpoch = -1L;
    private long handshakeGen;
    private long txSeq;
    private long lastTxId = -1L;
    private long lastCompletedTxId = -1L;
    private boolean lastCompletedTxOk;

    public HvsSppRouter(Clock clock) {
        if (clock == null) throw new IllegalArgumentException("clock");
        this.clock = clock;
    }

    /** SmartAudio 心跳是否仍有效（仅按时间判断，与旧 isOwnedBySmartAudio 语义一致）。 */
    public synchronized boolean isOwned() {
        return clock.elapsedRealtime() < ownerUntil;
    }

    /** SmartAudio 最近一次心跳上报的 SPP 是否 ready。 */
    public synchronized boolean isSppReady() {
        return sppReady;
    }

    /** 当前能否通过 SmartAudio 代理发送。 */
    public synchronized boolean isProxyReady() {
        return isOwned() && sppReady;
    }

    public synchronized long epoch() {
        return proxyEpoch;
    }

    public synchronized long lastTxId() {
        return lastTxId;
    }

    /** 处理一次 SmartAudio 心跳（约 1s 一次），返回本次所有权/会话变化供上层打日志和同步。 */
    public synchronized OwnerUpdate onHeartbeat(boolean sppReady, long proxyEpoch) {
        final long now = clock.elapsedRealtime();
        final boolean wasOwned = now < ownerUntil;
        final boolean wasReady = this.sppReady;
        final long oldEpoch = this.proxyEpoch;
        ownerUntil = now + OWNER_TIMEOUT_MS;
        final boolean newSession = sppReady && (!wasReady || proxyEpoch != oldEpoch);
        this.sppReady = sppReady;
        this.proxyEpoch = proxyEpoch;
        final boolean sessionLost = wasReady && !sppReady;
        if (sessionLost) handshakeGen++;
        return new OwnerUpdate(wasOwned, wasReady, sppReady,
                proxyEpoch != oldEpoch, oldEpoch, proxyEpoch, newSession, sessionLost);
    }

    /** 代理 RX 帧的 epoch 校验：owner 失效、SPP 未 ready 或 epoch 不一致都丢弃。 */
    public synchronized boolean acceptRx(long proxyEpoch) {
        return isOwned() && sppReady && proxyEpoch == this.proxyEpoch;
    }

    /** 开始一次代理发送：未就绪返回 null；成功时分配单调 txId 并记录为最近一次发送。 */
    public synchronized ProxyTx beginTx() {
        if (!isOwned() || !sppReady) return null;
        final long txId = ++txSeq;
        lastTxId = txId;
        return new ProxyTx(proxyEpoch, txId);
    }

    /** 处理 SmartAudio 回执；epoch 不匹配、txId 越界或已过期的回执直接丢弃。 */
    public synchronized TxResult onTxResult(long proxyEpoch, long txId, boolean ok) {
        if (proxyEpoch != this.proxyEpoch || txId <= 0 || txId > lastTxId
                || txId < lastCompletedTxId) {
            return new TxResult(false, proxyEpoch, txId, ok);
        }
        lastCompletedTxId = txId;
        lastCompletedTxOk = ok;
        return new TxResult(true, proxyEpoch, txId, ok);
    }

    /** 查询某个 txId 的回执状态；只保留最近一次完成与最近一次发送，匹配旧实现语义。 */
    public synchronized TxStatus txStatus(long txId) {
        if (lastCompletedTxId == txId) {
            return lastCompletedTxOk ? TxStatus.DONE_OK : TxStatus.DONE_FAILED;
        }
        if (lastTxId == txId) return TxStatus.PENDING;
        return TxStatus.UNKNOWN;
    }

    /** 开启一次新的代理握手；任何 owner/epoch 变化或 SPP 掉线都会让旧握手失效。 */
    public synchronized long bumpHandshake() {
        return ++handshakeGen;
    }

    public synchronized boolean isHandshakeCurrent(long epoch, long handshake) {
        return isOwned() && sppReady && this.proxyEpoch == epoch && handshakeGen == handshake;
    }
}