// 作者：极昼D
package io.github.wxxsfxyzm.codecinjector.l2hc;

import android.bluetooth.BluetoothCodecConfig;
import android.bluetooth.BluetoothCodecStatus;
import android.bluetooth.BluetoothDevice;
import android.os.Message;
import android.os.SystemClock;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import io.github.wxxsfxyzm.codecinjector.core.BluetoothHost;

/** HVS 与 L2HC 链路保护：HID 重连守卫 + AAC→L2HC 干净重连修复（极昼D）。 */
final class HvsLinkGuard {
    private static final long HVS_REPAIR_COOLDOWN_MS = 15000L;
    /** 主动断开后若迟迟收不到 DISCONNECTED 回调，允许下一次偏好切换重新发起而不是被 pending 卡死。 */
    private static final long PENDING_SWITCH_TIMEOUT_MS = 10000L;
    private static final Map<String, Long> switchAt = new ConcurrentHashMap<>();
    private static final Map<String, String> switchKind = new ConcurrentHashMap<>();
    private static final Map<String, BluetoothCodecConfig> pendingConfig = new ConcurrentHashMap<>();
    private static final Map<String, String> pendingKind = new ConcurrentHashMap<>();
    private static volatile Field hidInputDevicesField;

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
            final Class<?> connectReturn = target.getReturnType();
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
                            // 按原方法返回类型返回，避免不同 ROM 的 void/int 签名下
                            // 返回 Boolean 触发类型转换异常而破坏 HID 原生路径。
                            if (connectReturn == boolean.class || connectReturn == Boolean.class) {
                                return Boolean.FALSE;
                            }
                            if (connectReturn == int.class || connectReturn == Integer.class) return 0;
                            return null;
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

    /** 统一的质量偏好切换入口：优先连接内 reconfig，失败/停滞回退断开重连（极昼D）。 */
    private static boolean requestPreferenceSwitch(BluetoothHost host, BluetoothDevice device,
                                                   BluetoothCodecConfig cfg, String kind,
                                                   String reason) {
        if (host == null || device == null || cfg == null) return false;
        final String addr = device.getAddress();
        long nowUp = SystemClock.uptimeMillis();
        if (pendingConfig.containsKey(addr)) {
            Long pendingSince = switchAt.get(addr);
            if (pendingSince == null || nowUp - pendingSince > PENDING_SWITCH_TIMEOUT_MS) {
                // 断开已发出但长时间没有 DISCONNECTED 回调：清掉超时 pending，按新请求重试。
                pendingConfig.remove(addr);
                pendingKind.remove(addr);
                switchAt.remove(addr);
                switchKind.remove(addr);
                L2hcFeature.log("stage=l2hc_auto_select addr=" + addr + " reason=" + reason
                        + " pref_switch_pending_stale kind=" + kind);
            } else {
                // 上一次断开尚未回调时用户又切了偏好：直接覆盖目标偏好，复用同一次重连。
                pendingConfig.put(addr, cfg);
                pendingKind.put(addr, kind);
                switchKind.put(addr, kind);
                L2hcFeature.log("stage=l2hc_auto_select addr=" + addr + " reason=" + reason
                        + " pref_switch_replace kind=" + kind + " codec=" + cfg.getCodecType());
                return true;
            }
        }
        Long last = switchAt.get(addr);
        String lastKind = switchKind.get(addr);
        if (last != null && nowUp - last < HVS_REPAIR_COOLDOWN_MS
                && kind.equals(lastKind)) {
            L2hcFeature.log("stage=l2hc_auto_select addr=" + addr + " reason=" + reason
                    + " pref_switch_skip_recent kind=" + kind);
            return true;
        }
        switchAt.put(addr, nowUp);
        switchKind.put(addr, kind);
        L2hcFeature.log("stage=l2hc_auto_select addr=" + addr + " reason=" + reason
                + " pref_switch_request kind=" + kind + " codec=" + cfg.getCodecType()
                + " send_prio=" + cfg.getCodecPriority());
        return legacyDisconnectSwitch(host, device, cfg, kind, reason, true);
    }

    /** 干净重连路径：写入偏好并断开 A2DP 后回连（极昼D）。 */

    private static boolean legacyDisconnectSwitch(BluetoothHost host, BluetoothDevice device,
                                                   BluetoothCodecConfig cfg, String kind,
                                                   String reason, boolean writePreset) {
        final String addr = device.getAddress();
        pendingConfig.put(addr, cfg);
        pendingKind.put(addr, kind);
        L2hcFeature.log("stage=l2hc_auto_select addr=" + addr + " reason=" + reason
                + " pref_switch_fallback_disconnect kind=" + kind + " codec=" + cfg.getCodecType());
        if (writePreset && !L2hcFeature.CODEC.matches(cfg)) {
            // 本 ROM 在 A2DP 断开状态调用 setCodecConfigPreference 会返回 NOT_READY（22:49 实测），
            // 非默认优先级的 AAC 必须在连接态先写入偏好，再断开回连（极昼D）。
            try {
                host.setCodecConfigPreference(device, cfg);
                L2hcFeature.log("stage=l2hc_auto_select pref_switch_preset addr=" + addr
                        + " kind=" + kind + " codec=" + cfg.getCodecType());
            } catch (Throwable error) {
                L2hcFeature.log("stage=l2hc_auto_select pref_switch_preset_error=" + error);
            }
        }
        try {
            if (!host.disconnectA2dp(device)) {
                pendingConfig.remove(addr);
                pendingKind.remove(addr);
                switchAt.remove(addr);
                switchKind.remove(addr);
                L2hcFeature.log("stage=l2hc_auto_select pref_switch_disconnect_rejected addr=" + addr
                        + " kind=" + kind);
                return false;
            }
            L2hcFeature.log("stage=l2hc_auto_select pref_switch_disconnect_sent addr=" + addr
                    + " kind=" + kind);
            return true;
        } catch (Throwable error) {
            pendingConfig.remove(addr);
            pendingKind.remove(addr);
            switchAt.remove(addr);
            switchKind.remove(addr);
            L2hcFeature.log("stage=l2hc_auto_select pref_switch_disconnect_error=" + error);
            return false;
        }
    }

    /** @return true 表示该设备是 HVS 目标且本轮已按 HVS 策略处理（不写 respect_peer）。 */
    static boolean tryRepairToL2hc(BluetoothHost host, BluetoothDevice device,
                                   BluetoothCodecStatus live, int savedRateHz, String reason) {
        if (!HvsController.isEnabled() || !HvsController.isTargetDevice(device)) return false;
        if (HvsController.targetAddr() == null) {
            HvsController.rememberTarget(device, "auto_repair");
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
        if (repairCfg == null) {
            // 没有可用的 L2HC 候选时不要盲目断开 A2DP，否则只会把设备打断又回到原 codec（极昼D）。
            L2hcFeature.log("stage=l2hc_auto_select addr=" + device.getAddress()
                    + " index=" + L2hcFeature.CODEC.index + " reason=" + reason
                    + " hvs_repair_skip_no_candidate=1");
            return false;
        }
        return requestPreferenceSwitch(host, device, repairCfg, "hvs_repair", reason);
    }

    /**
     * 只在需要走 L2HC（HVS 开启或用户明确声音质量优先）时确保/修复到 L2HC。
     * 连接质量优先只下发耳机侧设置、允许耳机主动 AAC 抢跑；模块不再主动把
     * L2HC 切到 AAC，也不在重连后强制回切（极昼D）。
     * 只处理 HVS 目标或华为 HVS 候选设备，不碰 SSC/AAC-ELD/其它设备。
     */
    static boolean syncPreferredCodec(BluetoothHost host, String reason) {
        if (host == null) return false;
        try {
            if (!L2hcFeature.effectiveSmartQualityPreferred()) return false;
            BluetoothDevice device = HvsTargets.activeDevice(host);
            if (device == null) return false;
            // 已登记目标时严格只处理目标本身；只有尚未登记目标时才允许 FreeClip 候选
            // 兜底，避免目标离线时误切另一副华为耳机的 codec（极昼D）。
            if (!HvsController.isTargetDevice(device)) {
                if (HvsController.targetAddr() != null
                        || !HvsTargets.isHuaweiHvsCandidate(device)) {
                    return false;
                }
            }
            BluetoothCodecStatus live = host.codecStatus(device);
            BluetoothCodecConfig current = live != null ? live.getCodecConfig() : null;
            if (current == null) return false;
            if (L2hcFeature.CODEC.matches(current)) return false;
            BluetoothCodecConfig l2hc = null;
            for (BluetoothCodecConfig candidate : live.getCodecsSelectableCapabilities()) {
                if (L2hcFeature.CODEC.matches(candidate)) {
                    l2hc = candidate;
                    break;
                }
            }
            if (l2hc == null) {
                L2hcFeature.log("stage=l2hc_auto_select addr=" + device.getAddress()
                        + " reason=" + reason + " pref_switch_skip_no_l2hc=1");
                return false;
            }
            BluetoothCodecConfig cfg = BluetoothHost.codecConfig(l2hc,
                    L2hcFeature.sampleRateBit(HvsRateGuard.effectiveRateHz(device)));
            if (HvsController.targetAddr() == null) {
                HvsController.rememberTarget(device, "quality_pref");
            }
            return requestPreferenceSwitch(host, device, cfg, "quality_l2hc", reason);
        } catch (Throwable error) {
            L2hcFeature.log("stage=l2hc_auto_select sync_preferred_error=" + error);
            return false;
        }
    }

    static void onDeviceDisconnected(BluetoothHost host, BluetoothDevice device) {
        if (device == null) return;
        final String addr = device.getAddress();
        final BluetoothCodecConfig cfg = pendingConfig.remove(addr);
        final String kind = pendingKind.remove(addr);
        if (cfg == null) return;
        L2hcFeature.log("stage=l2hc_auto_select pref_switch_disconnected addr=" + addr
                + " kind=" + kind);
        final boolean l2hcTarget = L2hcFeature.CODEC.matches(cfg);
        host.handler.postDelayed(() -> {
            if (l2hcTarget) {
                try {
                    // L2HC 本就在 native 层是最高优先级，这里写偏好只是兜底；
                    // 断开态失败也不影响回连选回 L2HC。
                    host.setCodecConfigPreference(device, cfg);
                    L2hcFeature.log("stage=l2hc_auto_select pref_switch_pref_set addr=" + addr
                            + " kind=" + kind + " codec=" + cfg.getCodecType());
                } catch (Throwable error) {
                    L2hcFeature.log("stage=l2hc_auto_select pref_switch_pref_error=" + error);
                }
            }
            try {
                if (!host.connectA2dp(device)) {
                    L2hcFeature.log("stage=l2hc_auto_select pref_switch_connect_rejected addr=" + addr
                            + " kind=" + kind);
                    return;
                }
                L2hcFeature.log("stage=l2hc_auto_select pref_switch_connect_sent addr=" + addr
                        + " kind=" + kind);
            } catch (Throwable error) {
                L2hcFeature.log("stage=l2hc_auto_select pref_switch_connect_error=" + error);
            }
        }, 800);
    }

    /**
     * btif_hh_connect 的 resume 路径会让 native 回调 connection_state_cb(state=1/2)，
     * 但 Java HidHostService 的 InputDevice Map 里没有目标耳机的 InputDevice，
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
            Field field = resolveInputDevicesField(service, cls);
            if (field == null) {
                L2hcFeature.log("stage=hvs_hid_guard event=seed_input_device_field_missing class="
                        + cls.getName());
                return;
            }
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

    /**
     * 动态解析 HidHostService 保存 InputDevice 的 Map 字段：优先取唯一 Map 字段；
     * 若存在多个，则只接受当前键中包含 BluetoothDevice 的唯一候选，否则 fail-closed（极昼D）。
     */
    private static Field resolveInputDevicesField(Object service, Class<?> cls) {
        Field cached = hidInputDevicesField;
        if (cached != null && cached.getDeclaringClass().isAssignableFrom(cls)) return cached;
        List<Field> mapFields = new ArrayList<>();
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) continue;
                if (Map.class.isAssignableFrom(f.getType())) mapFields.add(f);
            }
        }
        if (mapFields.size() == 1) {
            hidInputDevicesField = mapFields.get(0);
            return mapFields.get(0);
        }
        Field chosen = null;
        for (Field f : mapFields) {
            try {
                f.setAccessible(true);
                Object value = f.get(service);
                if (!(value instanceof Map)) continue;
                Map<?, ?> map = (Map<?, ?>) value;
                for (Object key : map.keySet()) {
                    if (key instanceof BluetoothDevice) {
                        if (chosen != null) {
                            L2hcFeature.log("stage=hvs_hid_guard event=seed_input_device_field_ambiguous n="
                                    + mapFields.size());
                            return null;
                        }
                        chosen = f;
                        break;
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        if (chosen == null) {
            L2hcFeature.log("stage=hvs_hid_guard event=seed_input_device_field_ambiguous n="
                    + mapFields.size());
            return null;
        }
        hidInputDevicesField = chosen;
        return chosen;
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