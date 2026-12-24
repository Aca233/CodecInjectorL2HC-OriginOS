// 作者：极昼D
package io.github.wxxsfxyzm.codecinjector.l2hc;

import android.bluetooth.BluetoothCodecConfig;
import android.bluetooth.BluetoothCodecStatus;
import android.bluetooth.BluetoothDevice;
import io.github.wxxsfxyzm.codecinjector.core.BluetoothHost;

/** HVS 目标设备地址、产品名与 L2HC 状态判断（极昼D）。 */
final class HvsTargets {
    // debug-only：把指定 MAC 伪装成华为候选名，用于无第二副华为耳机时验证目标锁定（极昼D）。
    private static volatile String debugCandidateAddr;
    private static volatile String debugCandidateName;

    private HvsTargets() {
    }

    static void setDebugCandidateOverride(String addr, String name) {
        if (!BuildConfig.DEBUG) return;
        String normalized = normalizeAddr(addr);
        if (normalized == null || name == null || name.trim().isEmpty()) {
            debugCandidateAddr = null;
            debugCandidateName = null;
            return;
        }
        debugCandidateAddr = normalized;
        debugCandidateName = name.trim();
    }

    static String normalizeAddr(String addr) {
        if (addr == null) return null;
        String normalized = addr.trim().toUpperCase(java.util.Locale.ROOT);
        return normalized.length() == 17 ? normalized : null;
    }

    static String safeDeviceName(BluetoothDevice device) {
        if (device == null) return null;
        try {
            return device.getName();
        } catch (Throwable ignored) {
            return null;
        }
    }

    static BluetoothDevice activeDevice(BluetoothHost host) {
        if (host == null) return null;
        try {
            return host.activeDevice();
        } catch (Throwable ignored) {
            return null;
        }
    }

    static boolean isHuaweiHvsCandidate(BluetoothDevice device) {
        if (device == null) return false;
        String name = safeDeviceName(device);
        if (BuildConfig.DEBUG) {
            String override = debugCandidateName;
            if (override != null && isTargetAddr(device.getAddress(), debugCandidateAddr)) {
                L2hcFeature.log("stage=hvs_debug event=candidate_override_used addr="
                        + normalizeAddr(device.getAddress()) + " name=" + override);
                name = override;
            }
        }
        return HvsRoomMapper.wearingModeForProductName(name) >= 0;
    }

    static boolean isTargetDevice(BluetoothDevice device, String targetAddr) {
        return device != null && isTargetAddr(device.getAddress(), targetAddr);
    }

    static boolean isTargetAddr(String addr, String targetAddr) {
        if (targetAddr == null || addr == null) return false;
        return targetAddr.equalsIgnoreCase(normalizeAddr(addr));
    }

    static boolean isActiveL2hc(BluetoothHost host, BluetoothDevice device) {
        if (host == null || device == null) return false;
        try {
            BluetoothCodecStatus status = host.codecStatus(device);
            BluetoothCodecConfig current = status == null ? null : status.getCodecConfig();
            return current != null && L2hcFeature.CODEC.matches(current);
        } catch (Throwable ignored) {
            return false;
        }
    }

    static byte[] macToRawAddress(String mac) {
        if (mac == null) return null;
        String[] parts = mac.trim().split(":");
        if (parts.length != 6) return null;
        byte[] out = new byte[6];
        try {
            for (int i = 0; i < 6; i++) {
                out[5 - i] = (byte) Integer.parseInt(parts[i], 16);
            }
            return out;
        } catch (Throwable ignored) {
            return null;
        }
    }
}