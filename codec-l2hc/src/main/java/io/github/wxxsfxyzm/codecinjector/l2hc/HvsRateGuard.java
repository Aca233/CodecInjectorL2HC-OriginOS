// 作者：极昼D
package io.github.wxxsfxyzm.codecinjector.l2hc;

import android.bluetooth.BluetoothCodecConfig;
import android.bluetooth.BluetoothCodecStatus;
import android.bluetooth.BluetoothDevice;
import android.content.SharedPreferences;
import io.github.wxxsfxyzm.codecinjector.core.BluetoothHost;

/** HVS 目标设备 48 kHz 采样率限制与恢复；不污染其他 L2HC 设备的用户速率偏好（极昼D）。 */
final class HvsRateGuard {
    private static final String PREF_RATE_BEFORE_HVS = "rate_hz_before_hvs";

    private HvsRateGuard() {
    }

    /** 目标设备在 HVS 开启时有效偏好为 48k，其它设备始终使用用户基础偏好。 */
    static int effectiveRateHz(BluetoothDevice device) {
        if (HvsController.isEnabled() && HvsController.isTargetDevice(device)) return 48000;
        return L2hcFeature.savedRateHz();
    }

    private static boolean isActiveTarget(BluetoothHost host) {
        if (host == null) return false;
        try {
            BluetoothDevice device = host.activeDevice();
            return device != null && HvsController.isTargetDevice(device);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * 恢复阶段同步 native 运行时速率。旧版本曾把 HVS 48k 写入全局 rate_hz，
     * 这里用 rate_hz_before_hvs 备份把用户基础偏好迁回，避免影响其他 L2HC 设备。
     */
    static void syncRestoredRate(BluetoothHost host, boolean enabled) {
        SharedPreferences current = L2hcFeature.prefs;
        if (current != null && current.contains(PREF_RATE_BEFORE_HVS)) {
            int base = current.getInt(PREF_RATE_BEFORE_HVS, 0);
            current.edit().remove(PREF_RATE_BEFORE_HVS).apply();
            L2hcFeature.setRatePreference(base);
            L2hcFeature.log("stage=l2hc_rate hvs_restore_prev_hz=" + base
                    + " reason=migrate_legacy");
        }
        boolean holdTarget = enabled && isActiveTarget(host);
        int nativeHz = holdTarget ? 48000 : L2hcFeature.savedRateHz();
        L2hcFeature.setNativeRateOnly(nativeHz);
        L2hcFeature.log("stage=l2hc_rate hvs_sync_restore native_hz=" + nativeHz
                + " hold_target=" + holdTarget + " enabled=" + enabled);
    }

    /** 目标耳机连接后只在它是当前 active 设备时把运行时速率切到 48k 并纠正。 */
    static void onTargetConnected(BluetoothHost host, BluetoothDevice device) {
        if (!HvsController.isEnabled() || !HvsController.isTargetDevice(device)) return;
        if (!isActiveTarget(host)) {
            L2hcFeature.log("stage=l2hc_rate hvs_target_connected_not_active addr="
                    + device.getAddress());
            return;
        }
        enforce(host, "target_connected");
    }

    /** 目标耳机断开后运行时回落到用户基础速率，避免其他 L2HC 设备被留在 48k。 */
    static void onTargetDisconnected() {
        int base = L2hcFeature.savedRateHz();
        L2hcFeature.setNativeRateOnly(base);
        L2hcFeature.log("stage=l2hc_rate hvs_target_disconnected native_hz=" + base);
    }

    static void enforce(BluetoothHost host, String reason) {
        if (host == null) return;
        try {
            BluetoothDevice device = host.activeDevice();
            if (device == null || !HvsController.isTargetDevice(device)) {
                L2hcFeature.log("stage=l2hc_rate hvs_rate_skip_non_target reason=" + reason);
                return;
            }
            L2hcFeature.setNativeRateOnly(48000);
            BluetoothCodecStatus status = host.codecStatus(device);
            BluetoothCodecConfig current = status == null ? null : status.getCodecConfig();
            if (current == null || !L2hcFeature.CODEC.matches(current)) return;
            int currentHz = L2hcFeature.highestRateHz(current.getSampleRate());
            if (currentHz == 48000) {
                L2hcFeature.log("stage=l2hc_rate hvs_rate_ok addr=" + device.getAddress()
                        + " reason=" + reason);
                return;
            }
            boolean forced = L2hcFeature.forceRateHz(host, device, status, 48000);
            L2hcFeature.log("stage=l2hc_rate hvs_rate_force addr=" + device.getAddress()
                    + " from=" + currentHz + " forced=" + forced + " reason=" + reason);
        } catch (Throwable error) {
            L2hcFeature.log("stage=l2hc_rate hvs_rate_error=" + error + " reason=" + reason);
        }
    }

    static void restore(BluetoothHost host, String reason) {
        int base = L2hcFeature.savedRateHz();
        L2hcFeature.setNativeRateOnly(base);
        L2hcFeature.log("stage=l2hc_rate hvs_restore_base native_hz=" + base
                + " reason=" + reason);
        if (host == null || base == 0) return;
        try {
            BluetoothDevice device = host.activeDevice();
            if (device == null || !HvsController.isTargetDevice(device)) return;
            BluetoothCodecStatus status = host.codecStatus(device);
            BluetoothCodecConfig cfg = status == null ? null : status.getCodecConfig();
            if (cfg == null || !L2hcFeature.CODEC.matches(cfg)) return;
            int currentHz = L2hcFeature.highestRateHz(cfg.getSampleRate());
            if (currentHz == base) return;
            boolean forced = L2hcFeature.forceRateHz(host, device, status, base);
            L2hcFeature.log("stage=l2hc_rate hvs_restore_force addr=" + device.getAddress()
                    + " from=" + currentHz + " to=" + base + " forced=" + forced
                    + " reason=" + reason);
        } catch (Throwable error) {
            L2hcFeature.log("stage=l2hc_rate hvs_restore_error=" + error + " reason=" + reason);
        }
    }

    /** @return true 表示 HVS 已接管本次采样率观察，不再走普通 L2HC 纠偏。 */
    static boolean handleHvsRate(BluetoothHost host, BluetoothDevice device,
                                 BluetoothCodecStatus status, int rate, int chosenHz, int request) {
        if (!HvsController.isEnabled() || !HvsController.isTargetDevice(device)) return false;
        L2hcFeature.setNativeRateOnly(48000);
        if (chosenHz == 48000) {
            L2hcFeature.rateCorrectTries.remove(device.getAddress());
            L2hcFeature.log("stage=l2hc_rate hvs_keep_48k request=" + request + " rate=" + rate);
            return true;
        }
        String addr = device.getAddress();
        long now = System.currentTimeMillis();
        Long last = L2hcFeature.rateCorrectAt.get(addr);
        Integer tries = L2hcFeature.rateCorrectTries.get(addr);
        int n = tries == null ? 0 : tries;
        if (n < 3 && (last == null || now - last > 8000L)) {
            if (L2hcFeature.forceRateHz(host, device, status, 48000)) {
                L2hcFeature.rateCorrectAt.put(addr, now);
                L2hcFeature.rateCorrectTries.put(addr, n + 1);
                L2hcFeature.log("stage=l2hc_rate hvs_force_48k try=" + (n + 1)
                        + " chosen_hz=" + chosenHz + " request=" + request);
            } else {
                L2hcFeature.log("stage=l2hc_rate hvs_force_no_candidate request=" + request);
            }
        } else if (n >= 3) {
            L2hcFeature.log("stage=l2hc_rate hvs_force_exhausted tries=" + n);
        }
        return true;
    }
}