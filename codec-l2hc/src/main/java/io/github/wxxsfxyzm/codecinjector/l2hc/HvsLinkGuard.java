// 作者：极昼D
package io.github.wxxsfxyzm.codecinjector.l2hc;

import android.bluetooth.BluetoothClass;
import android.bluetooth.BluetoothCodecConfig;
import android.bluetooth.BluetoothCodecStatus;
import android.bluetooth.BluetoothDevice;
import android.os.Message;
import android.os.SystemClock;
import java.lang.reflect.Field;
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
                        String addr = device != null
                                ? HvsTargets.normalizeAddr(device.getAddress()) : null;
                        // 只拦截已登记的 HVS 目标，并且要求已开启 HVS 或设备是已实测
                        // FreeClip 型号；其它设备一律回退原生 HID 连接（极昼D）。
                        boolean isTarget = HvsController.isTargetAddr(addr)
                                && (HvsController.isEnabled()
                                        || HvsTargets.isVerifiedHvsModel(device));
                        if (isTarget) {
                            L2hcFeature.log("stage=hvs_hid_guard event=skip_phone_connect addr="
                                    + addr + " hvs=" + HvsController.isEnabled()
                                    + " name=" + HvsTargets.safeDeviceName(device));
                            return Boolean.FALSE;
                        }
                        return chain.proceed();
                    });
            final Class<?> hidClass = cls;
            Method stateChanged = null;
            for (Method candidate : cls.getDeclaredMethods()) {
                if (candidate.getName().equals("handleMessageConnectStateChanged")) {
                    Class<?>[] params = candidate.getParameterTypes();
                    if (params.length == 1 && params[0] == Message.class) {
                        stateChanged = candidate;
                        break;
                    }
                }
            }
            if (stateChanged != null) {
                host.xposed.hook(stateChanged).setExceptionMode(
                                io.github.libxposed.api.XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept(chain -> {
                            try {
                                seedHidInputDevice(chain.getThisObject(), hidClass,
                                        (Message) chain.getArg(0));
                            } catch (Throwable error) {
                                L2hcFeature.log("stage=hvs_hid_guard event=seed_input_device_error error="
                                        + error);
                            }
                            return chain.proceed();
                        });
                L2hcFeature.log("stage=hvs_hid_guard state_guard=1");
            } else {
                L2hcFeature.log("stage=hvs_hid_guard event=state_method_missing");
            }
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

    /**
     * btif_hh_connect 的 resume 路径会让 native 回调 connection_state_cb(state=1/2)，
     * 但 Java HidHostService 的 mInputDevices 里没有目标耳机的 InputDevice，
     * 会打印 "Disconnect and unknown inputDevice" 并立刻 nativeDisconnect 把 HID 通道关掉。
     * 在原始 handleMessageConnectStateChanged 执行前为目标耳机补建 InputDevice，
     * 让正常状态机处理 CONNECTING/CONNECTED（极昼D）。
     */
    private static void seedHidInputDevice(Object service, Class<?> cls, Message message) {
        if (service == null || message == null || !(message.obj instanceof byte[])) return;
        final int state = message.arg2;
        if (state != 1 && state != 2) return;
        Object adapterService = invokeMethod(service, "getAdapterService", new Class<?>[0], new Object[0]);
        if (adapterService == null) return;
        BluetoothDevice device = null;
        try {
            Object result = invokeMethod(adapterService, "getDeviceFromByte",
                    new Class<?>[]{byte[].class}, new Object[]{message.obj});
            if (result instanceof BluetoothDevice) device = (BluetoothDevice) result;
        } catch (Throwable ignored) {
        }
        if (device == null) return;
        String addr = HvsTargets.normalizeAddr(device.getAddress());
        String target = HvsController.targetAddr();
        if (target == null || addr == null || !target.equalsIgnoreCase(addr)) return;
        try {
            Field field = cls.getDeclaredField("mInputDevices");
            field.setAccessible(true);
            Object mapObj = field.get(service);
            if (!(mapObj instanceof Map)) return;
            Map<?, ?> map = (Map<?, ?>) mapObj;
            if (map.containsKey(device)) return;
            invokeMethod(service, "getOrCreateInputDevice",
                    new Class<?>[]{BluetoothDevice.class}, new Object[]{device});
            L2hcFeature.log("stage=hvs_hid_guard event=seed_input_device addr=" + addr
                    + " state=" + state);
        } catch (Throwable error) {
            L2hcFeature.log("stage=hvs_hid_guard event=seed_input_device_error error=" + error);
        }
    }

    private static Object invokeMethod(Object target, String name, Class<?>[] params, Object[] args) {
        Class<?> c = target.getClass();
        while (c != null) {
            try {
                Method method = c.getDeclaredMethod(name, params);
                method.setAccessible(true);
                return method.invoke(target, args);
            } catch (NoSuchMethodException e) {
                c = c.getSuperclass();
            } catch (Throwable e) {
                return null;
            }
        }
        return null;
    }
}