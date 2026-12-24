// 作者：极昼D
package io.github.wxxsfxyzm.codecinjector.probe;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothClass;
import android.bluetooth.BluetoothCodecConfig;
import android.bluetooth.BluetoothCodecStatus;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Build;
import android.os.Handler;

import io.github.libxposed.api.XposedInterface;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Set;

/**
 * com.android.bluetooth 进程只读探测（极昼D）。
 *
 * <p>观察 A2DP 连接/codec 变更、HID Host 连接调用、音频输出设备、已配对设备能力，
 * 并提供由 adb 主动触发的 MBB 查询（spatial / feature / independent spatial）。所有 hook
 * 都只记录日志并原样 proceed，不修改返回值、不拦截连接、不注入 codec。</p>
 */
final class BtProbe implements ProbeCommands.Handler {
    private static final String A2DP_SERVICE = "com.android.bluetooth.a2dp.A2dpService";
    private static final String HID_HOST_SERVICE = "com.android.bluetooth.hid.HidHostService";

    private final XposedInterface xposed;
    private final Context context;
    private final Handler handler;
    private final ClassLoader loader;
    private final MbbSppClient mbb;
    private volatile String lastCodecStatus = "";

    private BtProbe(XposedInterface xposed, Context context, Handler handler, ClassLoader loader) {
        this.xposed = xposed;
        this.context = context.getApplicationContext() != null
                ? context.getApplicationContext() : context;
        this.handler = handler;
        this.loader = loader;
        this.mbb = new MbbSppClient(this.context);
    }

    static void install(XposedInterface xposed, Context context, Handler handler, ClassLoader loader) {
        try {
            BtProbe probe = new BtProbe(xposed, context, handler, loader);
            probe.installHooks();
            ProbeCommands.register(probe.context, probe, handler);
            probe.logSnapshot("startup");
        } catch (Throwable error) {
            ProbeLog.error("event=bt_install_error err=" + error);
        }
    }

    private void installHooks() {
        hookA2dp();
        hookHid();
    }

    private void hookA2dp() {
        try {
            Class<?> cls = Class.forName(A2DP_SERVICE, false, loader);
            int hooked = 0;
            Method connection = findMethod(cls, "onConnectionStateChangedFromNative",
                    BluetoothDevice.class, null);
            if (connection == null) connection = findMethodByNamePrefix(cls,
                    "onConnectionStateChanged", BluetoothDevice.class);
            if (connection != null) {
                xposed.hook(connection)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept(chain -> {
                            try {
                                BluetoothDevice device = (BluetoothDevice) chain.getArg(0);
                                ProbeLog.info("event=a2dp_state_before addr=" + addr(device)
                                        + " state=" + chain.getArg(1)
                                        + " extra=" + safeArg(chain.getArgs(), 2)
                                        + " device=" + describeDevice(device));
                            } catch (Throwable error) {
                                ProbeLog.error("event=a2dp_state_log_error err=" + error);
                            }
                            Object result = chain.proceed();
                            try {
                                BluetoothDevice device = (BluetoothDevice) chain.getArg(0);
                                ProbeLog.info("event=a2dp_state_after addr=" + addr(device)
                                        + " state=" + chain.getArg(1)
                                        + " extra=" + safeArg(chain.getArgs(), 2));
                                logAudioDevices("a2dp_state");
                            } catch (Throwable error) {
                                ProbeLog.error("event=a2dp_state_after_error err=" + error);
                            }
                            return result;
                        });
                hooked++;
                ProbeLog.info("event=a2dp_hook target=state method=" + describeMethod(connection));
            } else {
                ProbeLog.error("event=a2dp_hook_missing target=state");
            }

            Method codec = findMethod(cls, "codecConfigUpdated", BluetoothDevice.class, null);
            if (codec != null) {
                xposed.hook(codec)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept(chain -> {
                            Object result = chain.proceed();
                            try {
                                BluetoothDevice device = (BluetoothDevice) chain.getArg(0);
                                BluetoothCodecStatus status = (BluetoothCodecStatus) chain.getArg(1);
                                String desc = describeCodecStatus(status);
                                if (!desc.equals(lastCodecStatus)) {
                                    lastCodecStatus = desc;
                                    ProbeLog.info("event=codec_status addr=" + addr(device)
                                            + " device=" + describeDevice(device) + " " + desc);
                                }
                            } catch (Throwable error) {
                                ProbeLog.error("event=codec_status_log_error err=" + error);
                            }
                            return result;
                        });
                hooked++;
                ProbeLog.info("event=a2dp_hook target=codec method=" + describeMethod(codec));
            } else {
                ProbeLog.error("event=a2dp_hook_missing target=codec");
            }

            Method setPref = findMethod(cls, "setCodecConfigPreference",
                    BluetoothDevice.class, BluetoothCodecConfig.class);
            if (setPref != null) {
                xposed.hook(setPref)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept(chain -> {
                            try {
                                ProbeLog.info("event=codec_preference_called addr="
                                        + addr((BluetoothDevice) chain.getArg(0))
                                        + " config=" + String.valueOf(chain.getArg(1)));
                            } catch (Throwable error) {
                                ProbeLog.error("event=codec_preference_log_error err=" + error);
                            }
                            return chain.proceed();
                        });
                hooked++;
                ProbeLog.info("event=a2dp_hook target=set_preference method="
                        + describeMethod(setPref));
            }

            for (String name : new String[]{"connect", "disconnect"}) {
                Method m = findMethod(cls, name, BluetoothDevice.class, null);
                if (m == null) continue;
                xposed.hook(m)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept(chain -> {
                            try {
                                ProbeLog.info("event=a2dp_" + name + "_called addr="
                                        + addr((BluetoothDevice) chain.getArg(0)));
                            } catch (Throwable error) {
                                ProbeLog.error("event=a2dp_call_log_error err=" + error);
                            }
                            return chain.proceed();
                        });
                hooked++;
                ProbeLog.info("event=a2dp_hook target=" + name + " method=" + describeMethod(m));
            }
            ProbeLog.info("event=a2dp_hooks installed=" + hooked);
        } catch (Throwable error) {
            ProbeLog.error("event=a2dp_hooks_failed err=" + error);
        }
    }

    private void hookHid() {
        try {
            Class<?> cls = Class.forName(HID_HOST_SERVICE, false, loader);
            int hooked = 0;
            for (Method m : cls.getDeclaredMethods()) {
                String name = m.getName();
                Class<?>[] ps = m.getParameterTypes();
                boolean isConnect = (name.equals("connect") || name.equals("disconnect"))
                        && ps.length == 1 && ps[0] == BluetoothDevice.class;
                boolean isState = name.toLowerCase().contains("state")
                        && ps.length >= 1 && ps[0] == BluetoothDevice.class;
                if (!isConnect && !isState) continue;
                try {
                    xposed.hook(m)
                            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                            .intercept(chain -> {
                                try {
                                    ProbeLog.info("event=hid_" + name + "_called this="
                                            + chain.getThisObject().getClass().getSimpleName()
                                            + " args=" + describeArgs(chain.getArgs()));
                                } catch (Throwable error) {
                                    ProbeLog.error("event=hid_log_error err=" + error);
                                }
                                Object result = chain.proceed();
                                try {
                                    if (isConnect) {
                                        ProbeLog.info("event=hid_" + name + "_result addr="
                                                + addr((BluetoothDevice) chain.getArg(0))
                                                + " result=" + result);
                                    }
                                } catch (Throwable error) {
                                    ProbeLog.error("event=hid_result_log_error err=" + error);
                                }
                                return result;
                            });
                    hooked++;
                    ProbeLog.info("event=hid_hook target=" + name + " method=" + describeMethod(m));
                } catch (Throwable error) {
                    ProbeLog.error("event=hid_hook_error method=" + describeMethod(m)
                            + " err=" + error);
                }
            }
            ProbeLog.info("event=hid_hooks installed=" + hooked);
        } catch (Throwable error) {
            ProbeLog.error("event=hid_hooks_failed err=" + error);
        }
    }

    private void logSnapshot(String reason) {
        try {
            ProbeLog.info("event=snapshot reason=" + reason
                    + " model=" + safeProp("ro.product.model")
                    + " device=" + Build.DEVICE
                    + " build=" + Build.DISPLAY
                    + " release=" + Build.VERSION.RELEASE
                    + " sdk=" + Build.VERSION.SDK_INT);
            logPackageVersion("com.huawei.smartaudio");
            logPackageVersion("com.huawei.audioaccessorymanager");
            BluetoothManager bm = context.getSystemService(BluetoothManager.class);
            BluetoothAdapter ad = bm != null ? bm.getAdapter() : null;
            if (ad == null) {
                ProbeLog.info("event=snapshot adapter=null");
                return;
            }
            ProbeLog.info("event=snapshot adapter_state=" + ad.getState()
                    + " enabled=" + ad.isEnabled() + " name=" + ad.getName());
            logProfileConnected(bm, BluetoothProfile.A2DP, "A2DP");
            logProfileConnected(bm, profileInt("AVRCP", 13), "AVRCP");
            logProfileConnected(bm, BluetoothProfile.HEADSET, "HEADSET");
            logProfileConnected(bm, profileInt("HID_HOST", 4), "HID_HOST");
            Set<BluetoothDevice> bonded = ad.getBondedDevices();
            if (bonded != null) {
                for (BluetoothDevice d : bonded) {
                    ProbeLog.info("event=snapshot bonded=" + describeDevice(d));
                }
            }
            logAudioDevices("snapshot");
        } catch (Throwable error) {
            ProbeLog.error("event=snapshot_error err=" + error);
        }
    }

    private void logProfileConnected(BluetoothManager bm, int profile, String name) {
        try {
            List<BluetoothDevice> list = bm.getConnectedDevices(profile);
            StringBuilder sb = new StringBuilder();
            sb.append("event=snapshot profile=").append(name).append(" n=")
                    .append(list == null ? 0 : list.size());
            if (list != null) {
                for (BluetoothDevice d : list) sb.append(" [").append(describeDevice(d)).append(']');
            }
            ProbeLog.info(sb.toString());
        } catch (Throwable error) {
            ProbeLog.info("event=snapshot profile=" + name + " error=" + error);
        }
    }

    private void logPackageVersion(String pkg) {
        try {
            PackageInfo pi = context.getPackageManager().getPackageInfo(pkg, 0);
            ProbeLog.info("event=snapshot package=" + pkg + " versionName=" + pi.versionName
                    + " versionCode=" + pi.getLongVersionCode());
        } catch (Throwable error) {
            ProbeLog.info("event=snapshot package=" + pkg + " absent=" + error.getClass().getSimpleName());
        }
    }

    private void logAudioDevices(String reason) {
        try {
            AudioManager am = context.getSystemService(AudioManager.class);
            if (am == null) return;
            AudioDeviceInfo[] outputs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
            StringBuilder sb = new StringBuilder("event=audio_outputs reason=").append(reason);
            if (outputs != null) {
                for (AudioDeviceInfo d : outputs) {
                    if (d == null) continue;
                    sb.append(" [id=").append(d.getId())
                            .append(" type=").append(d.getType())
                            .append(" name=").append(d.getProductName())
                            .append(" addr=").append(d.getAddress())
                            .append(" src=").append(d.isSource()).append(']');
                }
            }
            ProbeLog.info(sb.toString());
        } catch (Throwable error) {
            ProbeLog.error("event=audio_outputs_error err=" + error);
        }
    }

    @Override public void onProbeCommand(Context ctx, String action, Intent intent) {
        if (ProbeCommands.SNAPSHOT.equals(action) || ProbeCommands.BT_SNAPSHOT.equals(action)) {
            logSnapshot("command");
            return;
        }
        String mac = intent.getStringExtra("mac");
        String uuid = intent.getStringExtra("uuid");
        if (ProbeCommands.MBB_SPATIAL_QUERY.equals(action)) {
            mbb.submitProbe(MbbCodec.spatialQuery(), "bt_spatial_query", mac, uuid);
        } else if (ProbeCommands.MBB_INDHVS_STATUS.equals(action)) {
            mbb.submitProbe(MbbCodec.independentStatusQuery(), "bt_indhvs_status", mac, uuid);
        } else if (ProbeCommands.MBB_INDHVS_ABILITY.equals(action)) {
            mbb.submitProbe(MbbCodec.independentAbilityQuery(), "bt_indhvs_ability", mac, uuid);
        } else if (ProbeCommands.MBB_INDHVS_SET_MODE.equals(action)) {
            int mode = intent.getIntExtra("mode", 0);
            if (mode < 0 || mode > 2) {
                ProbeLog.error("event=mbb_invalid_param action=" + action + " mode=" + mode);
            } else {
                mbb.submitProbe(MbbCodec.independentSetMode(mode),
                        "bt_indhvs_set_mode_" + mode, mac, uuid);
            }
        } else if (ProbeCommands.MBB_INDHVS_SET_ROOM.equals(action)) {
            int room = intent.getIntExtra("room", 0);
            if (room < 0 || room > 3) {
                ProbeLog.error("event=mbb_invalid_param action=" + action + " room=" + room);
            } else {
                mbb.submitProbe(MbbCodec.independentSetRoom(room),
                        "bt_indhvs_set_room_" + room, mac, uuid);
            }
        } else if (ProbeCommands.MBB_FEATURE_STATUS.equals(action)) {
            int feature = intent.getIntExtra("feature", MbbCodec.INDEPENDENT_SPATIAL_FEATURE);
            mbb.submitProbe(MbbCodec.featureStateQuery(feature),
                    "bt_feature_status_" + feature, mac, uuid);
        } else if (ProbeCommands.MBB_FEATURE_SWEEP.equals(action)) {
            int start = intent.getIntExtra("start", 0);
            int end = intent.getIntExtra("end", 63);
            long delay = intent.getLongExtra("delayMs", 250L);
            mbb.submitSweep(start, end, Math.max(100L, delay), mac, uuid);
        } else if (ProbeCommands.MBB_RAW_SEND.equals(action)) {
            byte[] raw = MbbCodec.parseHex(intent.getStringExtra("hex"));
            if (raw == null) {
                ProbeLog.error("event=mbb_raw_send_error err=bad_hex raw="
                        + intent.getStringExtra("hex"));
            } else {
                mbb.submitProbe(raw, "bt_raw", mac, uuid);
            }
        } else if (ProbeCommands.SA_FEATURE_DUMP.equals(action)) {
            ProbeLog.info("event=sa_feature_dump skipped reason=not_smart_audio_process");
        }
    }

    private static String describeCodecStatus(BluetoothCodecStatus status) {
        if (status == null) return "codec_status=null";
        StringBuilder sb = new StringBuilder();
        sb.append("current=").append(invokeNoArg(status, "getCurrentCodecConfig"));
        appendCodecs(sb, " selectable=", invokeNoArg(status, "getCodecsSelectableCapabilities"));
        try {
            Method local = BluetoothCodecStatus.class.getMethod("getCodecsLocalCapabilities");
            Object res = local.invoke(status);
            appendCodecs(sb, " local=", res);
        } catch (Throwable ignored) {
        }
        return sb.toString();
    }

    private static Object invokeNoArg(Object target, String method) {
        if (target == null) return null;
        try {
            Method m = target.getClass().getMethod(method);
            m.setAccessible(true);
            return m.invoke(target);
        } catch (Throwable error) {
            return "err:" + error.getClass().getSimpleName();
        }
    }

    private static int profileInt(String name, int fallback) {
        try {
            Object value = BluetoothProfile.class.getField(name).get(null);
            if (value instanceof Number) return ((Number) value).intValue();
        } catch (Throwable ignored) {
        }
        return fallback;
    }

    private static void appendCodecs(StringBuilder sb, String label, Object list) {
        sb.append(label).append('[');
        if (list instanceof List) {
            boolean first = true;
            for (Object o : (List<?>) list) {
                if (!first) sb.append(", ");
                sb.append(String.valueOf(o));
                first = false;
            }
        } else {
            sb.append(String.valueOf(list));
        }
        sb.append(']');
    }

    private static String describeDevice(BluetoothDevice device) {
        if (device == null) return "null";
        StringBuilder sb = new StringBuilder();
        sb.append("addr=").append(addr(device));
        try {
            sb.append(" name=").append(device.getName());
        } catch (Throwable error) {
            sb.append(" name_err=").append(error.getClass().getSimpleName());
        }
        try {
            sb.append(" alias=").append(device.getAlias());
        } catch (Throwable error) {
            sb.append(" alias_err=").append(error.getClass().getSimpleName());
        }
        try {
            BluetoothClass clazz = device.getBluetoothClass();
            sb.append(" class=").append(clazz != null
                    ? Integer.toHexString(clazz.getDeviceClass()) : "null");
        } catch (Throwable error) {
            sb.append(" class_err=").append(error.getClass().getSimpleName());
        }
        try {
            Object uuids = device.getClass().getMethod("getUuids").invoke(device);
            sb.append(" uuids=");
            if (uuids instanceof Object[]) {
                for (Object o : (Object[]) uuids) sb.append(o).append(',');
            } else {
                sb.append(uuids);
            }
        } catch (Throwable error) {
            sb.append(" uuids_err=").append(error.getClass().getSimpleName());
        }
        return sb.toString();
    }

    private static String describeArgs(List<Object> args) {
        if (args == null) return "[]";
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < args.size(); i++) {
            Object a = args.get(i);
            if (a instanceof BluetoothDevice) sb.append(describeDevice((BluetoothDevice) a));
            else sb.append(String.valueOf(a));
        }
        return sb.append(']').toString();
    }

    private static String safeArg(List<Object> args, int index) {
        if (args == null || index >= args.size()) return "null";
        return String.valueOf(args.get(index));
    }

    private static String addr(BluetoothDevice device) {
        if (device == null) return "null";
        try {
            return device.getAddress();
        } catch (Throwable error) {
            return "err:" + error.getClass().getSimpleName();
        }
    }

    private static String safeProp(String key) {
        try {
            Class<?> cls = Class.forName("android.os.SystemProperties");
            Object value = cls.getMethod("get", String.class).invoke(null, key);
            return String.valueOf(value);
        } catch (Throwable error) {
            return "";
        }
    }

    private static Method findMethod(Class<?> cls, String name,
            Class<?>... requiredTypes) {
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (!m.getName().equals(name)) continue;
                Class<?>[] ps = m.getParameterTypes();
                boolean ok = true;
                int required = 0;
                for (Class<?> t : requiredTypes) if (t != null) required++;
                if (ps.length < required) continue;
                for (int i = 0; i < required; i++) {
                    if (requiredTypes[i] != null && ps[i] != requiredTypes[i]) {
                        ok = false;
                        break;
                    }
                }
                if (ok) {
                    m.setAccessible(true);
                    return m;
                }
            }
        }
        return null;
    }

    private static Method findMethodByNamePrefix(Class<?> cls, String prefix,
            Class<?> firstParam) {
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                Class<?>[] ps = m.getParameterTypes();
                if (m.getName().startsWith(prefix) && ps.length >= 1 && ps[0] == firstParam) {
                    m.setAccessible(true);
                    return m;
                }
            }
        }
        return null;
    }

    private static String describeMethod(Method m) {
        if (m == null) return "null";
        StringBuilder sb = new StringBuilder(m.getDeclaringClass().getSimpleName())
                .append('.').append(m.getName()).append('(');
        Class<?>[] ps = m.getParameterTypes();
        for (int i = 0; i < ps.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(ps[i].getSimpleName());
        }
        return sb.append(')').toString();
    }
}