// 作者：极昼D
package io.github.wxxsfxyzm.codecinjector.l2hc;

import android.bluetooth.BluetoothCodecConfig;
import android.bluetooth.BluetoothCodecStatus;
import android.bluetooth.BluetoothDevice;
import android.content.SharedPreferences;
import io.github.wxxsfxyzm.codecinjector.core.BluetoothHost;

/** HVS 48 kHz 采样率限制与恢复（极昼D）。 */
final class HvsRateGuard {
    private static final String PREF_RATE_BEFORE_HVS = "rate_hz_before_hvs";

    private HvsRateGuard() {
    }

    static void syncRestoredRate(boolean enabled) {
        SharedPreferences current = L2hcFeature.prefs;
        if (enabled) {
            saveBeforeHvs();
            if (L2hcFeature.savedRateHz() != 48000) L2hcFeature.setRatePreference(48000);
            return;
        }
        if (current != null && current.contains(PREF_RATE_BEFORE_HVS)) {
            int restoreHz = current.getInt(PREF_RATE_BEFORE_HVS, 0);
            current.edit().remove(PREF_RATE_BEFORE_HVS).apply();
            L2hcFeature.setRatePreference(restoreHz);
            L2hcFeature.log("stage=l2hc_rate hvs_restore_prev_hz=" + restoreHz
                    + " reason=restore_disabled");
        }
    }

    private static void saveBeforeHvs() {
        SharedPreferences current = L2hcFeature.prefs;
        if (current == null || current.contains(PREF_RATE_BEFORE_HVS)) return;
        int previous = L2hcFeature.savedRateHz();
        current.edit().putInt(PREF_RATE_BEFORE_HVS, previous).apply();
        L2hcFeature.log("stage=l2hc_rate hvs_save_prev_hz=" + previous);
    }

    static void enforce(BluetoothHost host, String reason) {
        saveBeforeHvs();
        if (L2hcFeature.savedRateHz() != 48000) L2hcFeature.setRatePreference(48000);
        if (host == null) return;
        try {
            BluetoothDevice device = host.activeDevice();
            if (device == null) return;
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
        SharedPreferences current = L2hcFeature.prefs;
        if (current == null || !current.contains(PREF_RATE_BEFORE_HVS)) return;
        int restoreHz = current.getInt(PREF_RATE_BEFORE_HVS, 0);
        current.edit().remove(PREF_RATE_BEFORE_HVS).apply();
        L2hcFeature.setRatePreference(restoreHz);
        L2hcFeature.log("stage=l2hc_rate hvs_restore_prev_hz=" + restoreHz + " reason=" + reason);
        if (host == null || restoreHz == 0) return;
        try {
            BluetoothDevice device = host.activeDevice();
            if (device == null) return;
            BluetoothCodecStatus status = host.codecStatus(device);
            BluetoothCodecConfig cfg = status == null ? null : status.getCodecConfig();
            if (cfg == null || !L2hcFeature.CODEC.matches(cfg)) return;
            int currentHz = L2hcFeature.highestRateHz(cfg.getSampleRate());
            if (currentHz == restoreHz) return;
            boolean forced = L2hcFeature.forceRateHz(host, device, status, restoreHz);
            L2hcFeature.log("stage=l2hc_rate hvs_restore_force addr=" + device.getAddress()
                    + " from=" + currentHz + " to=" + restoreHz + " forced=" + forced
                    + " reason=" + reason);
        } catch (Throwable error) {
            L2hcFeature.log("stage=l2hc_rate hvs_restore_error=" + error + " reason=" + reason);
        }
    }

    /** @return true 表示 HVS 已接管本次采样率观察，不再走普通 L2HC 纠偏。 */
    static boolean handleHvsRate(BluetoothHost host, BluetoothDevice device,
                                 BluetoothCodecStatus status, int rate, int chosenHz, int request) {
        if (!HvsController.isEnabled() || !HvsController.isTargetDevice(device)) return false;
        if (L2hcFeature.savedRateHz() != 48000) L2hcFeature.setRatePreference(48000);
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