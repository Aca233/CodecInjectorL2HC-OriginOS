// 作者：极昼D
package io.github.wxxsfxyzm.codecinjector.l2hc;

import android.bluetooth.BluetoothSocket;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * MBB/SPP RFCOMM 会话（HVS-Q2 从 L2hcMbbSpatial 拆出，极昼D）。
 *
 * <p>独立读线程 + 队列 + 写锁，避免读线程阻塞持锁饿死 Follow/Stop 写入；
 * 负责拆包/粘包、裸 2B59 IMU 帧兼容与关闭通知，不持有 HVS 状态机。
 */


final class HvsMbbSession {
    private static void closeQuietly(BluetoothSocket s) {
        if (s == null) return;
        try { s.close(); } catch (Throwable ignored) {}
    }

    private final BluetoothSocket socket;
    private final OutputStream os;
    private final Object writeLock = new Object();
    private final LinkedBlockingQueue<byte[]> inbox = new LinkedBlockingQueue<>(512);
    private final Thread reader;
    private static final int MAX_FRAME_TOTAL = 8192 + 5;
    private volatile boolean closed;
    private byte[] buf = new byte[0];
    private int consumed;

    HvsMbbSession(BluetoothSocket socket) throws Exception {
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
                if (frames.length > 0) {
                    if (consumed > 4096 || consumed == buf.length) compactConsumed();
                    return frames;
                }
            }
            if (consumed > 0 && (consumed > 4096 || consumed == buf.length)) {
                compactConsumed();
            } else if (consumed == 0 && buf.length > MAX_FRAME_TOTAL) {
                // 没有任何完整帧时，若前缀全是噪声，只保留尾部一个最大帧长度，
                // 防止 buf 无限增长与每轮全缓冲线性扫描（极昼D）。
                byte[] next = new byte[MAX_FRAME_TOTAL];
                System.arraycopy(buf, buf.length - MAX_FRAME_TOTAL, next, 0, MAX_FRAME_TOTAL);
                buf = next;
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

    private void compactConsumed() {
        if (consumed <= 0) return;
        byte[] next = new byte[buf.length - consumed];
        System.arraycopy(buf, consumed, next, 0, next.length);
        buf = next;
        consumed = 0;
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
