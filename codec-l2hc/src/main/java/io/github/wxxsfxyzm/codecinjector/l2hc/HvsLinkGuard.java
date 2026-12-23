// 作者：极昼D
package io.github.wxxsfxyzm.codecinjector.l2hc;

import android.bluetooth.BluetoothClass;
import android.bluetooth.BluetoothCodecConfig;
import android.bluetooth.BluetoothCodecStatus;
import android.bluetooth.BluetoothDevice;
import android.os.SystemClock;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import io.github.wxxsfxyzm.codecinjector.core.BluetoothHost;

/** HVS 与 L2HC 链路保护：HID 重连守卫 + AAC→L2HC 干净重连修复（极昼D）。 */
final class HvsLinkGuard {
    private static final long HVS_REPAIR_COOLDOWN_MS = 15000L;
    private static final Set<String> repairPending = ConcurrentHashMap.newKeySet();
    private static final Map<String, Long> repairAt = new ConcurrentHashMap<>();
    private static final Map<String, BluetoothCodecConfig> repairConfig = new ConcurrentHashMap<>();

    private HvsLinkGuard() {
    }

    /**
     * 蓝牙重启后 HyperOS 的 PhonePolicy / HID Host 会抢先用手机侧发起 HID 连接，
     * FreeClip 2 在这种时序下接受 interrupt 通道后 5ms 又自己用 L2CAP Disconnect
     * Request 关掉，随后按 2B59 上报的头追彻底失效；而由耳机自身发起 HID 时一切正常
     * （btsnoop 2026-12-23 10:17 vs 10:22）。
     * 注意：HID 拦截必须绑定 HVS 目标设备而不是 HVS 开关；否则蓝牙在 HVS 关闭时启动，
     * 手机侧 HID 建链会把通道做坏，之后再打开 HVS 也无法恢复（极昼D）。
     * 这里对目标音频设备始终拦截手机侧 connect(BluetoothDevice)，让 FreeClip 2 走
     * 耳机主动发起 HID 的路径；入站连接走 native 回调，不经过此方法，不受影响。
     */
    static void install(final BluetoothHost host) {
        try {
            Class<?> cls = Class.forName("com.android.bluetooth.hid.HidHostService",
                    false, host.classLoader);
            Method connect = null;
            for (Method candidate : cls.getDeclaredMethods()) {
                if (!candidate.getName().equals("connect")) continue;
                Class<?>[] params = candidate.getParameterTypes();
                if (params.length == 1 && params[0] == BluetoothDevice.class) {
                    connect = candidate;
                    break;
                }
            }
            if (connect == null) {
                L2hcFeature.log("stage=hvs_hid_guard event=method_missing");
                return;
            }
            final Method target = connect;
            host.xposed.hook(target).setExceptionMode(
                            io.github.libxposed.api.XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        BluetoothDevice device = (BluetoothDevice) chain.getArg(0);
                        boolean audio = false;
                        try {
                            BluetoothClass clazz = device != null ? device.getBluetoothClass() : null;
                            audio = clazz != null
                                    && clazz.getMajorDeviceClass()
                                    == BluetoothClass.Device.Major.AUDIO_VIDEO;
                        } catch (Throwable ignored) {
                        }
                        String addr = device != null
                                ? HvsTargets.normalizeAddr(device.getAddress()) : null;
                        boolean isTarget = HvsController.targetAddr() != null
                                ? HvsController.isTargetAddr(addr)
                                : HvsTargets.isHuaweiHvsCandidate(device);
                        if (audio && isTarget) {
                            if (HvsController.targetAddr() == null) {
                                HvsController.rememberTarget(device, "hid_guard");
                            }
                            L2hcFeature.log("stage=hvs_hid_guard event=skip_phone_connect addr="
                                    + addr + " hvs=" + HvsController.isEnabled()
                                    + " name=" + HvsTargets.safeDeviceName(device));
                            return Boolean.FALSE;
                        }
                        return chain.proceed();
                    });
            L2hcFeature.log("stage=hvs_hid_guard installed=1");
        } catch (Throwable error) {
            L2hcFeature.log("stage=hvs_hid_guard event=install_error error=" + error);
        }
    }

    /** @return true 表示该设备是 HVS 目标且本轮已按 HVS 策略处理（不写 respect_peer）。 */
    static boolean tryRepairToL2hc(BluetoothHost host, BluetoothDevice device,
                                   BluetoothCodecStatus live, int savedRateHz, String reason) {
        if (!HvsController.isEnabled() || !HvsController.isTargetDevice(device)) return false;
        if (HvsController.targetAddr() == null) {
            HvsController.rememberTarget(device, "auto_repair");
        }
        final String addr = device.getAddress();
        long nowUp = SystemClock.uptimeMillis();
        Long lastRepair = repairAt.get(addr);
        if (lastRepair != null && nowUp - lastRepair < HVS_REPAIR_COOLDOWN_MS) {
            L2hcFeature.log("stage=l2hc_auto_select addr=" + addr
                    + " index=" + L2hcFeature.CODEC.index + " reason=" + reason
                    + " hvs_repair_skip_recent=1");
            return true;
        }
        BluetoothCodecConfig repairCfg = null;
        for (BluetoothCodecConfig candidate : live.getCodecsSelectableCapabilities()) {
            if (L2hcFeature.CODEC.matches(candidate)) {
                try {
                    repairCfg = BluetoothHost.codecConfig(candidate,
                            L2hcFeature.sampleRateBit(savedRateHz));
                } catch (Throwable error) {
                    L2hcFeature.log("stage=l2hc_auto_select repair_cfg_error=" + error);
                }
                break;
            }
        }
        repairAt.put(addr, nowUp);
        if (repairCfg != null) repairConfig.put(addr, repairCfg);
        repairPending.add(addr);
        L2hcFeature.log("stage=l2hc_auto_select addr=" + addr
                + " index=" + L2hcFeature.CODEC.index + " reason=" + reason
                + " hvs_reconnect_repair=1");
        try {
            host.disconnectA2dp(device);
            L2hcFeature.log("stage=l2hc_auto_select repair_disconnect_sent addr=" + addr);
        } catch (Throwable error) {
            repairPending.remove(addr);
            repairConfig.remove(addr);
            repairAt.remove(addr);
            L2hcFeature.log("stage=l2hc_auto_select repair_disconnect_error=" + error);
        }
        return true;
    }

    static void onDeviceDisconnected(BluetoothHost host, BluetoothDevice device) {
        if (device == null) return;
        final String addr = device.getAddress();
        if (!repairPending.remove(addr)) return;
        L2hcFeature.log("stage=l2hc_auto_select repair_disconnected addr=" + addr);
        host.handler.postDelayed(() -> {
            final BluetoothCodecConfig cfg = repairConfig.remove(addr);
            if (cfg != null) {
                try {
                    // 断开状态下写入 L2HC preference，下一次建链直接协商 L2HC，
                    // 不再触发运行中 AAC→L2HC 的 APM 动态改配路径。
                    host.setCodecConfigPreference(device, cfg);
                    L2hcFeature.log("stage=l2hc_auto_select repair_pref_set addr=" + addr);
                } catch (Throwable error) {
                    L2hcFeature.log("stage=l2hc_auto_select repair_pref_error=" + error);
                }
            }
            try {
                host.connectA2dp(device);
                L2hcFeature.log("stage=l2hc_auto_select repair_connect_sent addr=" + addr);
            } catch (Throwable error) {
                L2hcFeature.log("stage=l2hc_auto_select repair_connect_error=" + error);
            }
        }, 800);
    }

    static void testReconnect(BluetoothHost host) {
        try {
            BluetoothDevice dev = host.activeDevice();
            if (dev == null) return;
            BluetoothCodecStatus st = host.codecStatus(dev);
            BluetoothCodecConfig cfg = null;
            if (st != null) {
                for (BluetoothCodecConfig candidate : st.getCodecsSelectableCapabilities()) {
                    if (L2hcFeature.CODEC.matches(candidate)) {
                        cfg = BluetoothHost.codecConfig(candidate,
                                L2hcFeature.sampleRateBit(L2hcFeature.savedRateHz()));
                        break;
                    }
                }
            }
            repairPending.add(dev.getAddress());
            if (cfg != null) repairConfig.put(dev.getAddress(), cfg);
            host.disconnectA2dp(dev);
            L2hcFeature.log("stage=hvs_control event=repair_test disconnect_sent addr="
                    + dev.getAddress() + " cfg=" + (cfg != null));
        } catch (Throwable error) {
            L2hcFeature.log("stage=hvs_control event=repair_test_error=" + error);
        }
    }
}