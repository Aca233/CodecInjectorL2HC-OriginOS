// 作者：极昼D
package io.github.wxxsfxyzm.codecinjector.l2hc;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothSocket;
import android.content.Context;
import android.os.ParcelUuid;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import static io.github.wxxsfxyzm.codecinjector.l2hc.L2hcMbbSpatial.log;

/**
 * MBB 连接建立与设备解析（HVS-Q2 从 L2hcMbbSpatial 拆出，极昼D）。
 * 负责 OS 版本探测、目标 MAC 解析、RFCOMM UUID 候选与安全/非安全连接尝试，不持有 HVS 状态机。
 */
final class HvsMbbClient {
    private static final String UUID_SPP = "00001101-0000-1000-8000-00805F9B34FB";
    private static final String UUID_OBEX = "00001106-0000-1000-8000-00805F9B34FB";
    private static final String UUID_FD9A = "0000FD9A-0000-1000-8000-00805F9B34FB";
    private static final String UUID_FDEE = "0000FDEE-0000-1000-8000-00805F9B34FB";
    private static final String UUID_FED0 = "0000FED0-0000-1000-8000-00805F9B34FB";
    private static final String UUID_FEA0 = "0000FEA0-0000-1000-8000-00805F9B34FB";
    private static final String UUID_HUAWEI_BR_INSECURE = "8CE255C0-200A-11E0-AC64-0800200C9A66";
    private static final String UUID_HUAWEI_ENG = "00101020-4C42-0065-636E-614465747942";
    private static final long CONNECT_ATTEMPT_TIMEOUT_MS = 5000L;
    private static final long CONNECT_TOTAL_TIMEOUT_MS = 30000L;
    private static volatile BluetoothSocket connectingSocket;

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

    private static void sleepQuietly(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }




    static int[] resolvedOsVersion() {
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

    static String resolveMac(String hint, String requestedMac, L2hcMbbSpatial.MacResolver macResolver) {
        if (hint != null && !hint.trim().isEmpty()) return hint.trim().toUpperCase();
        if (requestedMac != null && !requestedMac.isEmpty()) return requestedMac;
        L2hcMbbSpatial.MacResolver r = macResolver;
        if (r != null) {
            try {
                String m = r.resolveActiveMac();
                if (m != null && !m.trim().isEmpty()) return m.trim().toUpperCase();
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static BluetoothAdapter adapter(Context ctx) {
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

    private static List<String> candidateUuids(Context ctx, String mac, String preferred) {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        if (preferred != null && !preferred.isEmpty()) out.add(preferred.toUpperCase());
        BluetoothAdapter ad = adapter(ctx);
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
                L2hcMbbSpatial.log("event=get_uuids_error err=" + t);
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

    /** 关闭正在进行的 RFCOMM connect()，让断连/切换目标/关闭 HVS 能及时退出（极昼D）。 */
    static void cancelConnect() {
        BluetoothSocket s = connectingSocket;
        connectingSocket = null;
        closeQuietly(s);
    }

    private static boolean connectWithTimeout(BluetoothSocket sock, BooleanSupplier isCurrent) throws Exception {
        if (!isCurrent.getAsBoolean()) {
            closeQuietly(sock);
            return false;
        }
        connectingSocket = sock;
        Thread watchdog = new Thread(() -> {
            sleepQuietly(CONNECT_ATTEMPT_TIMEOUT_MS);
            if (connectingSocket == sock) {
                connectingSocket = null;
                closeQuietly(sock);
            }
        }, "l2hc-mbb-connect-watchdog");
        watchdog.setDaemon(true);
        watchdog.start();
        try {
            sock.connect();
            return true;
        } finally {
            watchdog.interrupt();
            if (connectingSocket == sock) connectingSocket = null;
        }
    }

    static HvsMbbSession openSession(Context ctx, String mac, String preferredUuid,
            BooleanSupplier isCurrent) {
        BluetoothAdapter ad = adapter(ctx);
        if (ad == null) {
            L2hcMbbSpatial.log("event=open_error err=no_adapter");
            return null;
        }
        if (mac == null || mac.isEmpty()) {
            L2hcMbbSpatial.log("event=open_error err=no_mac");
            return null;
        }
        BluetoothDevice dev;
        try {
            dev = ad.getRemoteDevice(mac);
        } catch (Throwable t) {
            L2hcMbbSpatial.log("event=open_error err=" + t);
            return null;
        }
        List<String> candidates = candidateUuids(ctx, mac, preferredUuid);
        long totalDeadline = System.currentTimeMillis() + CONNECT_TOTAL_TIMEOUT_MS;
        L2hcMbbSpatial.log("event=open_begin mac=" + mac + " candidates=" + candidates);
        for (String uuidStr : candidates) {
            if (!isCurrent.getAsBoolean()) {
                L2hcMbbSpatial.log("event=open_cancel stage=before_uuid uuid=" + uuidStr);
                return null;
            }
            if (System.currentTimeMillis() >= totalDeadline) {
                L2hcMbbSpatial.log("event=open_cancel stage=total_timeout");
                return null;
            }
            BluetoothSocket sock = null;
            try {
                UUID uuid = UUID.fromString(uuidStr);
                L2hcMbbSpatial.log("event=open_try uuid=" + uuidStr + " secure=1");
                sock = dev.createRfcommSocketToServiceRecord(uuid);
                if (!connectWithTimeout(sock, isCurrent)) {
                    L2hcMbbSpatial.log("event=open_cancel stage=secure uuid=" + uuidStr);
                    return null;
                }
                L2hcMbbSpatial.log("event=open_ok uuid=" + uuidStr + " secure=1");
                return new HvsMbbSession(sock);
            } catch (Throwable secureErr) {
                closeQuietly(sock);
                sock = null;
                if (!isCurrent.getAsBoolean()) {
                    L2hcMbbSpatial.log("event=open_cancel stage=after_secure uuid=" + uuidStr);
                    return null;
                }
                try {
                    if (System.currentTimeMillis() >= totalDeadline) {
                        L2hcMbbSpatial.log("event=open_cancel stage=total_timeout");
                        return null;
                    }
                    UUID uuid = UUID.fromString(uuidStr);
                    L2hcMbbSpatial.log("event=open_try uuid=" + uuidStr + " secure=0");
                    sock = dev.createInsecureRfcommSocketToServiceRecord(uuid);
                    if (!connectWithTimeout(sock, isCurrent)) {
                        L2hcMbbSpatial.log("event=open_cancel stage=insecure uuid=" + uuidStr);
                        return null;
                    }
                    L2hcMbbSpatial.log("event=open_ok uuid=" + uuidStr + " secure=0");
                    return new HvsMbbSession(sock);
                } catch (Throwable insecureErr) {
                    closeQuietly(sock);
                    L2hcMbbSpatial.log("event=open_fail uuid=" + uuidStr
                            + " secure_err=" + secureErr + " insecure_err=" + insecureErr);
                }
            }
            if (!isCurrent.getAsBoolean()) return null;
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
}
