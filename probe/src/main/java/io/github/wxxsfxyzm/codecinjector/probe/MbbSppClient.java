// 作者：极昼D
package io.github.wxxsfxyzm.codecinjector.probe;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.BluetoothSocket;
import android.content.Context;
import android.os.ParcelUuid;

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
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 蓝牙进程独立 SPP 探测客户端（极昼D）：只在 BlueTooth 进程没有 SmartAudio 占用 SPP 时使用。
 * 发送的帧必须由调用方明确给出；本类只负责建链、收发与日志，不改变编码/空间音频状态。
 */
final class MbbSppClient {
    private static final String UUID_SPP = "00001101-0000-1000-8000-00805F9B34FB";
    private static final String UUID_OBEX = "00001106-0000-1000-8000-00805F9B34FB";
    private static final String UUID_FD9A = "0000FD9A-0000-1000-8000-00805F9B34FB";
    private static final String UUID_FDEE = "0000FDEE-0000-1000-8000-00805F9B34FB";
    private static final String UUID_FED0 = "0000FED0-0000-1000-8000-00805F9B34FB";
    private static final String UUID_FEA0 = "0000FEA0-0000-1000-8000-00805F9B34FB";
    private static final String UUID_HUAWEI_BR_INSECURE = "8CE255C0-200A-11E0-AC64-0800200C9A66";
    private static final String UUID_HUAWEI_ENG = "00101020-4C42-0065-636E-614465747942";

    private static final Set<String> PROFILE_UUIDS = new HashSet<>(Arrays.asList(
            "0000110A-0000-1000-8000-00805F9B34FB",
            "0000110B-0000-1000-8000-00805F9B34FB",
            "0000110C-0000-1000-8000-00805F9B34FB",
            "0000110D-0000-1000-8000-00805F9B34FB",
            "0000110E-0000-1000-8000-00805F9B34FB",
            "0000110F-0000-1000-8000-00805F9B34FB",
            "00001108-0000-1000-8000-00805F9B34FB",
            "0000111E-0000-1000-8000-00805F9B34FB",
            "00001112-0000-1000-8000-00805F9B34FB",
            "00001131-0000-1000-8000-00805F9B34FB",
            "0000111F-0000-1000-8000-00805F9B34FB"));

    private final Context context;
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "probe-mbb-spp");
        t.setDaemon(true);
        return t;
    });
    private final AtomicBoolean sweepRunning = new AtomicBoolean(false);
    private volatile Session liveSession;

    MbbSppClient(Context context) {
        this.context = context.getApplicationContext() != null
                ? context.getApplicationContext() : context;
    }

    void submitProbe(byte[] frame, String label, String macHint, String uuidHint) {
        if (frame == null) return;
        executor.execute(() -> probeOnce(frame, label, macHint, uuidHint));
    }

    void submitSweep(int start, int end, long delayMs, String macHint, String uuidHint) {
        if (!sweepRunning.compareAndSet(false, true)) {
            ProbeLog.info("event=sweep_skip reason=already_running");
            return;
        }
        executor.execute(() -> {
            try {
                String mac = resolveMac(macHint);
                if (mac == null) {
                    ProbeLog.error("event=sweep_error err=no_mac");
                    return;
                }
                Session s = openSession(mac, uuidHint, "sweep");
                if (s == null) {
                    ProbeLog.error("event=sweep_error err=connect_failed");
                    return;
                }
                liveSession = s;
                try {
                    for (int feature = Math.max(0, start);
                            feature <= Math.min(255, end); feature++) {
                        byte[] frame = MbbCodec.featureStateQuery(feature);
                        ProbeLog.info("event=sweep_tx feature=" + feature
                                + " raw=" + MbbCodec.hex(frame));
                        s.write(frame);
                        long deadline = System.currentTimeMillis() + Math.max(120L, delayMs);
                        while (System.currentTimeMillis() < deadline) {
                            long remain = deadline - System.currentTimeMillis();
                            if (remain <= 0) break;
                            byte[][] frames = s.readFrames(Math.min(remain, 250L));
                            for (byte[] rx : frames) {
                                logFrame("bt_sweep_rx", "feature=" + feature, rx);
                            }
                        }
                    }
                } finally {
                    liveSession = null;
                    s.close();
                }
            } catch (Throwable error) {
                ProbeLog.error("event=sweep_error err=" + error);
            } finally {
                sweepRunning.set(false);
            }
        });
    }

    private void probeOnce(byte[] frame, String label, String macHint, String uuidHint) {
        String mac = resolveMac(macHint);
        if (mac == null) {
            ProbeLog.error("event=mbb_error label=" + label + " err=no_mac");
            return;
        }
        ProbeLog.info("event=mbb_tx path=bt_own label=" + label + " mac=" + mac
                + " raw=" + MbbCodec.hex(frame));
        Session s = liveSession;
        if (s != null && s.isOpen()) {
            try {
                s.write(frame);
                ProbeLog.info("event=mbb_tx_live label=" + label);
                return;
            } catch (Throwable error) {
                ProbeLog.error("event=mbb_live_write_error label=" + label + " err=" + error);
            }
        }
        s = openSession(mac, uuidHint, label);
        if (s == null) {
            ProbeLog.error("event=mbb_error label=" + label + " err=connect_failed");
            return;
        }
        try {
            s.write(frame);
            long deadline = System.currentTimeMillis() + 2500L;
            while (System.currentTimeMillis() < deadline) {
                long remain = deadline - System.currentTimeMillis();
                if (remain <= 0) break;
                byte[][] frames = s.readFrames(Math.min(remain, 500L));
                for (byte[] rx : frames) logFrame("bt_mbb_rx", "label=" + label, rx);
            }
        } catch (Throwable error) {
            ProbeLog.error("event=mbb_error label=" + label + " err=" + error);
        } finally {
            s.close();
        }
    }

    private Session openSession(String mac, String preferredUuid, String label) {
        BluetoothAdapter ad = adapter();
        if (ad == null) {
            ProbeLog.error("event=open_error label=" + label + " err=no_adapter");
            return null;
        }
        BluetoothDevice dev;
        try {
            dev = ad.getRemoteDevice(mac);
        } catch (Throwable error) {
            ProbeLog.error("event=open_error label=" + label + " err=" + error);
            return null;
        }
        List<String> candidates = candidateUuids(dev, preferredUuid);
        ProbeLog.info("event=open_begin label=" + label + " mac=" + mac + " candidates=" + candidates);
        for (String uuidStr : candidates) {
            BluetoothSocket sock = null;
            try {
                UUID uuid = UUID.fromString(uuidStr);
                sock = dev.createRfcommSocketToServiceRecord(uuid);
                sock.connect();
                ProbeLog.info("event=open_ok label=" + label + " uuid=" + uuidStr + " secure=1");
                return new Session(sock);
            } catch (Throwable secureErr) {
                closeQuietly(sock);
                sock = null;
                try {
                    UUID uuid = UUID.fromString(uuidStr);
                    sock = dev.createInsecureRfcommSocketToServiceRecord(uuid);
                    sock.connect();
                    ProbeLog.info("event=open_ok label=" + label + " uuid=" + uuidStr + " secure=0");
                    return new Session(sock);
                } catch (Throwable insecureErr) {
                    closeQuietly(sock);
                    ProbeLog.info("event=open_fail label=" + label + " uuid=" + uuidStr
                            + " secure_err=" + secureErr + " insecure_err=" + insecureErr);
                }
            }
            sleepQuietly(120L);
        }
        return null;
    }

    private List<String> candidateUuids(BluetoothDevice dev, String preferred) {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        if (preferred != null && !preferred.trim().isEmpty()) {
            out.add(preferred.trim().toUpperCase());
        }
        try {
            Object res = dev.getClass().getMethod("getUuids").invoke(dev);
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
        } catch (Throwable error) {
            ProbeLog.info("event=get_uuids_error err=" + error);
        }
        for (String s : new String[]{UUID_HUAWEI_BR_INSECURE, UUID_FD9A, UUID_FDEE, UUID_SPP,
                UUID_OBEX, UUID_FED0, UUID_FEA0, UUID_HUAWEI_ENG}) {
            if (!PROFILE_UUIDS.contains(s)) out.add(s);
        }
        return new ArrayList<>(out);
    }

    private String resolveMac(String hint) {
        if (hint != null && !hint.trim().isEmpty()) return hint.trim().toUpperCase();
        try {
            BluetoothManager bm = context.getSystemService(BluetoothManager.class);
            BluetoothAdapter ad = bm != null ? bm.getAdapter() : null;
            if (ad == null) return null;
            // 优先使用已连接的 A2DP 设备
            try {
                Object connected = ad.getClass().getMethod("getConnectedDevices", int.class)
                        .invoke(ad, BluetoothProfile.A2DP);
                if (connected instanceof List) {
                    for (Object o : (List<?>) connected) {
                        if (o instanceof BluetoothDevice) {
                            String addr = ((BluetoothDevice) o).getAddress();
                            if (addr != null && !addr.isEmpty()) return addr.toUpperCase();
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
            Set<BluetoothDevice> bonded = ad.getBondedDevices();
            if (bonded != null) {
                for (BluetoothDevice d : bonded) {
                    if (d != null && d.getAddress() != null) return d.getAddress().toUpperCase();
                }
            }
        } catch (Throwable error) {
            ProbeLog.info("event=resolve_mac_error err=" + error);
        }
        return null;
    }

    private BluetoothAdapter adapter() {
        try {
            BluetoothManager bm = context.getSystemService(BluetoothManager.class);
            return bm != null ? bm.getAdapter() : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void logFrame(String event, String extra, byte[] frame) {
        int cmd = MbbCodec.command(frame);
        int svc = MbbCodec.service(frame);
        if (svc == MbbCodec.SVC_MBB && cmd == MbbCodec.CMD_IMU_DATA) {
            float[] imu = MbbCodec.parseImu(frame);
            if (imu != null) {
                ProbeLog.info("event=" + event + " " + extra + " imu order=" + (int) imu[0]
                        + " f=" + imu[1] + "," + imu[2] + "," + imu[3] + "," + imu[4]);
            }
            return;
        }
        ProbeLog.info("event=" + event + " " + extra + " " + MbbCodec.describeFrame(frame)
                + " raw=" + MbbCodec.hex(frame));
    }

    private static void closeQuietly(BluetoothSocket s) {
        if (s == null) return;
        try {
            s.close();
        } catch (Throwable ignored) {
        }
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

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
                            inbox.poll();
                            inbox.offer(copy);
                        }
                    }
                } catch (Throwable ignored) {
                } finally {
                    closed = true;
                }
            }, "probe-mbb-reader");
            this.reader.setDaemon(true);
            this.reader.start();
        }

        synchronized void write(byte[] data) throws Exception {
            if (closed) throw new IllegalStateException("session closed");
            os.write(data);
            os.flush();
        }

        boolean isOpen() {
            return !closed;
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

        void close() {
            closed = true;
            closeQuietly(socket);
            reader.interrupt();
        }

        private static int frameEnd(byte[] buf, int offset) {
            int i = Math.max(0, offset);
            int last = offset;
            while (i < buf.length) {
                if (i + 4 <= buf.length && MbbCodec.isRawImuPrefix(buf, i)) {
                    if (i + MbbCodec.RAW_IMU_LEN > buf.length) break;
                    last = i + MbbCodec.RAW_IMU_LEN;
                    i += MbbCodec.RAW_IMU_LEN;
                    continue;
                }
                if (i + 3 >= buf.length) break;
                if ((buf[i] & 0xFF) != MbbCodec.SOF) {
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
                if (i + 4 <= end && MbbCodec.isRawImuPrefix(buf, i)) {
                    if (i + MbbCodec.RAW_IMU_LEN > end) break;
                    byte[] raw = Arrays.copyOfRange(buf, i, i + MbbCodec.RAW_IMU_LEN);
                    out.add(MbbCodec.wrapRawPayload(raw));
                    i += MbbCodec.RAW_IMU_LEN;
                    continue;
                }
                if (i + 3 >= end) break;
                if ((buf[i] & 0xFF) != MbbCodec.SOF) {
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