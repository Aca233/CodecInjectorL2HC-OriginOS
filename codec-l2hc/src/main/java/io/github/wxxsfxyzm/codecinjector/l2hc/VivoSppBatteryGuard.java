package io.github.wxxsfxyzm.codecinjector.l2hc;

import android.bluetooth.BluetoothDevice;
import io.github.libxposed.api.XposedInterface;
import io.github.wxxsfxyzm.codecinjector.core.BluetoothHost;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * Prevents vivo OriginOS' VivoBatteryHelper$SPPBatteryHelper from opening an RFCOMM SPP
 * (00001101-...) connection to Huawei earbuds. Huawei earbuds expose a single exclusive SPP channel
 * for SmartAudio / MBB control (spatial audio mode, head-tracking follow, sound quality preference);
 * letting vivo's battery poller grab it causes SmartAudio and HvsSppRouter to fail or collide.
 *
 * <p>No-op on non-vivo ROMs where VivoBatteryHelper$SPPBatteryHelper does not exist.</p>
 */
final class VivoSppBatteryGuard {
    private static final String HELPER_CLASS =
            "com.android.bluetooth.vivo.VivoBatteryHelper";
    private static final String SPP_HELPER_CLASS =
            "com.android.bluetooth.vivo.VivoBatteryHelper$SPPBatteryHelper";
    private static final int FALLBACK_BRAND_HUAWEI = 1;

    private VivoSppBatteryGuard() {
    }

    static boolean shouldSuppress(int deviceBrand, int huaweiBrand,
            boolean isTargetOrCandidate) {
        return deviceBrand == huaweiBrand || isTargetOrCandidate;
    }

    static void install(BluetoothHost host) {
        if (host == null) return;
        try {
            Class<?> sppHelper = Class.forName(SPP_HELPER_CLASS, false, host.classLoader);
            int brandHuawei = resolveHuaweiBrand(host.classLoader);
            Method connect = findConnectMethod(sppHelper);
            if (connect == null) {
                L2hcFeature.log("stage=vivo_spp_guard event=method_missing");
                return;
            }
            host.xposed.hook(connect).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        BluetoothDevice device = (BluetoothDevice) chain.getArg(0);
                        int brand = ((Number) chain.getArg(1)).intValue();
                        boolean targetOrCandidate = device != null
                                && (HvsController.isTargetDevice(device)
                                        || HvsTargets.isHuaweiHvsCandidate(device));
                        if (shouldSuppress(brand, brandHuawei, targetOrCandidate)) {
                            L2hcFeature.log("stage=vivo_spp_guard event=suppressed brand=" + brand
                                    + " huawei_brand=" + brandHuawei
                                    + " target=" + (targetOrCandidate ? 1 : 0)
                                    + " addr=" + (device != null ? device.getAddress() : "null")
                                    + " name=" + HvsTargets.safeDeviceName(device));
                            return null;
                        }
                        return chain.proceed();
                    });
            L2hcFeature.log("stage=vivo_spp_guard event=installed huawei_brand=" + brandHuawei);
        } catch (ClassNotFoundException ignored) {
            // Non-vivo ROM (e.g. HyperOS): VivoBatteryHelper is absent.
        } catch (Throwable error) {
            L2hcFeature.log("stage=vivo_spp_guard event=install_error error=" + error);
        }
    }

    private static int resolveHuaweiBrand(ClassLoader loader) {
        try {
            Class<?> helper = Class.forName(HELPER_CLASS, false, loader);
            Field field = helper.getDeclaredField("BRAND_HUAWEI");
            field.setAccessible(true);
            return field.getInt(null);
        } catch (Throwable ignored) {
            return FALLBACK_BRAND_HUAWEI;
        }
    }

    private static Method findConnectMethod(Class<?> sppHelper) {
        for (Method m : sppHelper.getDeclaredMethods()) {
            if (!"connectToBluetoothDevice".equals(m.getName())) continue;
            Class<?>[] params = m.getParameterTypes();
            if (params.length >= 2
                    && params[0] == BluetoothDevice.class
                    && params[1] == int.class) {
                return m;
            }
        }
        return null;
    }
}
