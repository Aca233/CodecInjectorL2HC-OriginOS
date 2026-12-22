// 作者：极昼D
package io.github.wxxsfxyzm.codecinjector.l2hc;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;
import android.util.Log;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * 调试探针：枚举 FreeClip 2 的 BLE GATT 服务，并可在指定/厂商特征上开启通知与写入 MBB 帧。
 * 仅由 HVS_BLE_PROBE 广播触发，不参与正常播放路径（极昼D）。
 */
final class HvsBleProbe {
    private static final String TAG = "CodecInjector";

    private static BluetoothGatt activeGatt;
    private static Handler handler;
    private static Runnable closeTask;
    private static final List<BluetoothGattDescriptor> notifyQueue = new ArrayList<>();
    private static int notifyIndex;
    private static String requestedCharUuid;
    private static BluetoothGattCharacteristic writeChar;
    private static List<byte[]> txFrames = new ArrayList<>();
    private static int txIndex;
    private static boolean autoNotify;
    private static BluetoothLeScanner activeScanner;
    private static ScanCallback activeScanCallback;
    private static Handler scanHandler;
    private static Runnable scanTimeout;

    private HvsBleProbe() {}

    /**
     * 先做 5 秒 BLE 广播扫描，确认耳机的 BLE 地址、FD9A/FDEE 是否在广播/ServiceData 里，
     * 再自动对命中的 BLE 地址发起 GATT 探测（极昼D）。
     */
    static void probeWithScan(Context ctx, String classicMac, boolean notify, String hex,
                              String charUuid, int holdMs) {
        if (ctx == null) {
            log("stage=ble_probe event=invalid ctx_or_mac");
            return;
        }
        stopScan();
        BluetoothAdapter adapter;
        try {
            adapter = BluetoothAdapter.getDefaultAdapter();
            if (adapter == null || !adapter.isEnabled()) {
                log("stage=ble_probe event=adapter_off");
                return;
            }
            activeScanner = adapter.getBluetoothLeScanner();
            if (activeScanner == null) {
                log("stage=ble_probe event=scan_no_scanner");
                return;
            }
        } catch (Throwable t) {
            log("stage=ble_probe event=scan_init_error " + t);
            return;
        }
        final String want = classicMac == null ? null : classicMac.toUpperCase(Locale.ROOT);
        final Map<String, ScanResult> candidates = new LinkedHashMap<>();
        final Map<String, String> lastLogged = new LinkedHashMap<>();
        scanHandler = new Handler(Looper.getMainLooper());
        activeScanCallback = new ScanCallback() {
            @Override
            public void onScanResult(int callbackType, ScanResult result) {
                record(result);
            }

            @Override
            public void onBatchScanResults(List<ScanResult> results) {
                if (results == null) return;
                for (ScanResult r : results) record(r);
            }

            @Override
            public void onScanFailed(int errorCode) {
                log("stage=ble_scan event=failed code=" + errorCode);
            }

            private void record(ScanResult r) {
                if (r == null || r.getDevice() == null) return;
                String addr = r.getDevice().getAddress();
                if (addr == null) return;
                addr = addr.toUpperCase(Locale.ROOT);
                ScanRecord rec = r.getScanRecord();
                String name = r.getDevice().getName();
                if ((name == null || name.isEmpty()) && rec != null) {
                    name = rec.getDeviceName();
                }
                boolean interesting = (want != null && want.equals(addr))
                        || (name != null && (name.contains("FreeClip")
                        || name.contains("HUAWEI") || name.contains("华为")))
                        || hasVendorService(rec);
                if (!interesting) return;
                String sig = describeRecord(rec);
                if (!sig.equals(lastLogged.get(addr))) {
                    lastLogged.put(addr, sig);
                    log("stage=ble_scan event=adv addr=" + addr + " rssi=" + r.getRssi()
                            + " name=" + (name == null ? "" : name) + " " + sig);
                }
                candidates.put(addr, r);
            }
        };
        try {
            ScanSettings settings = new ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build();
            activeScanner.startScan(null, settings, activeScanCallback);
            log("stage=ble_scan event=start mac_hint=" + classicMac + " scan_ms=5000");
        } catch (Throwable t) {
            log("stage=ble_scan event=start_error " + t);
            return;
        }
        scanTimeout = () -> {
            stopScan();
            String pick = null;
            int best = Integer.MIN_VALUE;
            if (want != null && candidates.containsKey(want)) {
                pick = want;
            }
            if (pick == null) {
                for (Map.Entry<String, ScanResult> e : candidates.entrySet()) {
                    ScanResult r = e.getValue();
                    ScanRecord rec = r.getScanRecord();
                    String name = r.getDevice().getName();
                    if ((name == null || name.isEmpty()) && rec != null) {
                        name = rec.getDeviceName();
                    }
                    boolean nameMatch = name != null && (name.contains("FreeClip")
                            || name.contains("HUAWEI") || name.contains("华为"));
                    if (hasVendorService(rec) || nameMatch) {
                        if (r.getRssi() > best) {
                            best = r.getRssi();
                            pick = e.getKey();
                        }
                    }
                }
            }
            log("stage=ble_scan event=done count=" + candidates.size() + " pick=" + pick);
            if (pick != null) {
                start(ctx, pick, notify, hex, charUuid, holdMs);
            } else {
                log("stage=ble_probe event=scan_no_target");
            }
        };
        scanHandler.postDelayed(scanTimeout, 5000);
    }

    private static boolean hasVendorService(ScanRecord rec) {
        if (rec == null) return false;
        try {
            Map<ParcelUuid, byte[]> data = rec.getServiceData();
            if (data != null) {
                for (ParcelUuid u : data.keySet()) {
                    if (isVendorUuid(String.valueOf(u))) return true;
                }
            }
            List<ParcelUuid> uuids = rec.getServiceUuids();
            if (uuids != null) {
                for (ParcelUuid u : uuids) {
                    if (isVendorUuid(String.valueOf(u))) return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static String describeRecord(ScanRecord rec) {
        StringBuilder sb = new StringBuilder();
        if (rec == null) return sb.toString();
        try {
            List<ParcelUuid> uuids = rec.getServiceUuids();
            if (uuids != null && !uuids.isEmpty()) {
                sb.append("uuids=").append(uuids).append(' ');
            }
            Map<ParcelUuid, byte[]> data = rec.getServiceData();
            if (data != null && !data.isEmpty()) {
                sb.append("sdata=");
                for (Map.Entry<ParcelUuid, byte[]> e : data.entrySet()) {
                    sb.append(e.getKey()).append(':').append(hex(e.getValue())).append(';');
                }
            }
        } catch (Throwable ignored) {
        }
        return sb.toString();
    }

    static void start(Context ctx, String mac, boolean notify, String hex, String charUuid, int holdMs) {
        stopScan();
        stop();
        if (ctx == null || mac == null || mac.isEmpty()) {
            log("stage=ble_probe event=invalid ctx_or_mac");
            return;
        }
        BluetoothAdapter adapter;
        BluetoothDevice device;
        try {
            adapter = BluetoothAdapter.getDefaultAdapter();
            if (adapter == null || !adapter.isEnabled()) {
                log("stage=ble_probe event=adapter_off");
                return;
            }
            device = adapter.getRemoteDevice(mac);
        } catch (Throwable t) {
            log("stage=ble_probe event=device_error " + t);
            return;
        }
        autoNotify = notify;
        requestedCharUuid = normUuid(charUuid);
        txFrames = buildFrames(hex);
        txIndex = 0;
        writeChar = null;
        notifyQueue.clear();
        notifyIndex = 0;
        handler = new Handler(Looper.getMainLooper());
        log("stage=ble_probe event=start mac=" + mac + " hold_ms=" + holdMs
                + " notify=" + autoNotify + " char_uuid=" + requestedCharUuid
                + " tx_frames=" + txFrames.size());

        BluetoothGattCallback callback = new BluetoothGattCallback() {
            @Override
            public void onConnectionStateChange(BluetoothGatt gatt, int status, int newState) {
                log("stage=ble_probe event=state status=" + status + " new=" + newState);
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    log("stage=ble_probe event=connected");
                    if (handler != null) {
                        handler.postDelayed(() -> {
                            try {
                                boolean ok = gatt.discoverServices();
                                log("stage=ble_probe event=discover_requested ok=" + ok);
                            } catch (Throwable t) {
                                log("stage=ble_probe event=discover_error " + t);
                            }
                        }, 300);
                    }
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    log("stage=ble_probe event=disconnected");
                    closeQuietly(gatt);
                }
            }

            @Override
            public void onServicesDiscovered(BluetoothGatt gatt, int status) {
                log("stage=ble_probe event=services status=" + status);
                if (status != BluetoothGatt.GATT_SUCCESS) return;
                notifyQueue.clear();
                notifyIndex = 0;
                writeChar = null;
                try {
                    for (BluetoothGattService service : gatt.getServices()) {
                        log("stage=ble_probe event=service uuid=" + service.getUuid()
                                + " type=" + service.getType());
                        for (BluetoothGattCharacteristic ch : service.getCharacteristics()) {
                            log("stage=ble_probe event=char service=" + service.getUuid()
                                    + " uuid=" + ch.getUuid() + " props=" + props(ch.getProperties()));
                            boolean vendor = isVendorUuid(service.getUuid().toString())
                                    || isVendorUuid(ch.getUuid().toString());
                            if (autoNotify && vendor) {
                                BluetoothGattDescriptor cccd = ch.getDescriptor(
                                        UUID.fromString("00002902-0000-1000-8000-00805f9b34fb"));
                                boolean canNotify = (ch.getProperties()
                                        & (BluetoothGattCharacteristic.PROPERTY_NOTIFY
                                        | BluetoothGattCharacteristic.PROPERTY_INDICATE)) != 0;
                                if (canNotify && cccd != null) {
                                    try {
                                        gatt.setCharacteristicNotification(ch, true);
                                        notifyQueue.add(cccd);
                                    } catch (Throwable t) {
                                        log("stage=ble_probe event=notify_enable_error " + t);
                                    }
                                }
                            }
                            if (writeChar == null && isWritable(ch)) {
                                if (requestedCharUuid != null) {
                                    if (requestedCharUuid.equals(normUuid(ch.getUuid().toString()))) {
                                        writeChar = ch;
                                        log("stage=ble_probe event=target_char uuid=" + ch.getUuid());
                                    }
                                } else if (vendor) {
                                    writeChar = ch;
                                    log("stage=ble_probe event=target_char uuid=" + ch.getUuid());
                                }
                            }
                        }
                    }
                    log("stage=ble_probe event=scan_done notify_count=" + notifyQueue.size()
                            + " write_char=" + (writeChar == null ? "none" : writeChar.getUuid()));
                    enableNextNotify(gatt);
                } catch (Throwable t) {
                    log("stage=ble_probe event=scan_error " + t);
                }
            }

            @Override
            public void onDescriptorWrite(BluetoothGatt gatt, BluetoothGattDescriptor descriptor, int status) {
                log("stage=ble_probe event=descriptor_write uuid=" + descriptor.getUuid()
                        + " status=" + status);
                notifyIndex++;
                enableNextNotify(gatt);
            }

            @Override
            public void onCharacteristicWrite(BluetoothGatt gatt, BluetoothGattCharacteristic ch, int status) {
                log("stage=ble_probe event=char_write uuid=" + ch.getUuid() + " status=" + status);
                sendNext(gatt);
            }

            @Override
            public void onCharacteristicChanged(BluetoothGatt gatt, BluetoothGattCharacteristic ch, byte[] value) {
                log("stage=ble_probe event=notify char=" + ch.getUuid()
                        + " n=" + (value == null ? 0 : value.length)
                        + " raw=" + hex(value));
            }
        };

        try {
            activeGatt = device.connectGatt(ctx, false, callback, BluetoothDevice.TRANSPORT_LE);
            log("stage=ble_probe event=connect_requested ok=" + (activeGatt != null));
        } catch (Throwable t) {
            log("stage=ble_probe event=connect_error " + t);
            return;
        }
        closeTask = () -> {
            log("stage=ble_probe event=timeout");
            stop();
        };
        handler.postDelayed(closeTask, Math.max(1000, holdMs));
    }

    private static boolean isWritable(BluetoothGattCharacteristic ch) {
        int p = ch.getProperties();
        return (p & (BluetoothGattCharacteristic.PROPERTY_WRITE
                | BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)) != 0;
    }

    private static void enableNextNotify(BluetoothGatt gatt) {
        if (gatt == null) return;
        if (notifyQueue.isEmpty() || notifyIndex >= notifyQueue.size()) {
            if (!notifyQueue.isEmpty()) {
                log("stage=ble_probe event=notify_enabled all=" + notifyQueue.size());
            }
            handler.postDelayed(() -> sendNext(gatt), 300);
            return;
        }
        BluetoothGattDescriptor d = notifyQueue.get(notifyIndex);
        int props = 0;
        try {
            BluetoothGattCharacteristic ch = d.getCharacteristic();
            props = ch.getProperties();
            gatt.setCharacteristicNotification(ch, true);
        } catch (Throwable ignored) {
        }
        byte[] value = (props & BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0
                ? new byte[]{0x02, 0x00} : new byte[]{0x01, 0x00};
        try {
            int rc = gatt.writeDescriptor(d, value);
            log("stage=ble_probe event=descriptor_write_req idx=" + notifyIndex + " rc=" + rc);
        } catch (Throwable t) {
            log("stage=ble_probe event=descriptor_write_error " + t);
            notifyIndex++;
            enableNextNotify(gatt);
        }
    }

    private static void sendNext(BluetoothGatt gatt) {
        if (gatt == null || writeChar == null || txFrames == null || txIndex >= txFrames.size()) return;
        byte[] frame = txFrames.get(txIndex++);
        try {
            writeChar.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
            int rc = gatt.writeCharacteristic(writeChar, frame,
                    BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
            log("stage=ble_probe event=tx char=" + writeChar.getUuid()
                    + " rc=" + rc + " hex=" + hex(frame));
            if (rc != BluetoothGatt.GATT_SUCCESS) {
                handler.postDelayed(() -> sendNext(gatt), 300);
            }
        } catch (Throwable t) {
            log("stage=ble_probe event=tx_error " + t);
        }
    }

    private static List<byte[]> buildFrames(String hexExtra) {
        List<byte[]> out = new ArrayList<>();
        byte[] custom = parseHex(hexExtra);
        if (custom != null && custom.length > 0) {
            out.add(custom);
            return out;
        }
        // 默认按 AAM HVS 流程顺序发送：空间支持查询(5A)、状态同步(A7)、开启 IMU 上报(58)。
        out.add(parseHex("5A0005002B5A01009A76"));
        out.add(parseHex("5A000C002BA7010101020106030100C95D"));
        out.add(parseHex("5A0006002B580101014209"));
        return out;
    }

    static void stopScan() {
        if (scanHandler != null && scanTimeout != null) {
            try { scanHandler.removeCallbacks(scanTimeout); } catch (Throwable ignored) {}
        }
        scanHandler = null;
        scanTimeout = null;
        BluetoothLeScanner sc = activeScanner;
        activeScanner = null;
        ScanCallback cb = activeScanCallback;
        activeScanCallback = null;
        if (sc != null && cb != null) {
            try { sc.stopScan(cb); } catch (Throwable ignored) {}
        }
    }

    static void stop() {
        stopScan();
        if (handler != null && closeTask != null) {
            try { handler.removeCallbacks(closeTask); } catch (Throwable ignored) {}
        }
        BluetoothGatt gatt = activeGatt;
        activeGatt = null;
        writeChar = null;
        if (gatt != null) closeQuietly(gatt);
    }

    private static void closeQuietly(BluetoothGatt gatt) {
        try { gatt.disconnect(); } catch (Throwable ignored) {}
        try { gatt.close(); } catch (Throwable ignored) {}
    }

    private static boolean isVendorUuid(String uuid) {
        String u = normUuid(uuid);
        return u != null && (u.contains("fd9a") || u.contains("fdee"));
    }

    private static String normUuid(String uuid) {
        if (uuid == null) return null;
        return uuid.trim().toLowerCase(Locale.ROOT);
    }

    private static String props(int p) {
        StringBuilder sb = new StringBuilder();
        if ((p & BluetoothGattCharacteristic.PROPERTY_READ) != 0) sb.append("R");
        if ((p & BluetoothGattCharacteristic.PROPERTY_WRITE) != 0) sb.append("W");
        if ((p & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0) sb.append("Wn");
        if ((p & BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0) sb.append("N");
        if ((p & BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0) sb.append("I");
        return sb.length() == 0 ? "0x" + Integer.toHexString(p) : sb.toString();
    }

    private static byte[] parseHex(String s) {
        if (s == null) return null;
        StringBuilder clean = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isDigit(c) || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F')) {
                clean.append(c);
            }
        }
        if (clean.length() == 0 || (clean.length() & 1) != 0) return null;
        byte[] out = new byte[clean.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(clean.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    private static String hex(byte[] data) {
        if (data == null) return "";
        StringBuilder sb = new StringBuilder(data.length * 2);
        for (byte b : data) sb.append(String.format(Locale.ROOT, "%02X", b & 0xff));
        return sb.toString();
    }

    private static void log(String msg) {
        Log.w(TAG, msg);
    }
}