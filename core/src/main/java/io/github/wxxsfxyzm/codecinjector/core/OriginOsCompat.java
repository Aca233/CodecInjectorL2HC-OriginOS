package io.github.wxxsfxyzm.codecinjector.core;

import android.os.Build;
import android.os.SystemProperties;
import java.util.Locale;

/**
 * Runtime detection for vivo OriginOS 7 / MediaTek Android 17 (e.g. vivo X300, mt6993) so all
 * hooked processes (com.android.bluetooth, com.android.settings, com.huawei.smartaudio) agree on
 * the active L2HC codec index and stack behavior without breaking HyperOS compatibility.
 */
public final class OriginOsCompat {
    /** HyperOS / AOSP default L2HC codec slot (UNKNOWN source slot). */
    public static final int L2HC_INDEX_DEFAULT = 16;
    /** HyperOS default L2HC priority (above MIUI vendor codecs). */
    public static final int L2HC_PRIORITY_DEFAULT = 1200000;
    /**
     * MediaTek Android 17 L2HC priority: above stock AAC/LDAC/LHDCv5 (< 50000), yet strictly
     * below CODEC_PRIORITY_HIGHEST (1_000_000) so Developer Options picking AAC (1_000_000) can
     * always switch from L2HC -> AAC and back AAC -> L2HC without priority deadlock.
     */
    public static final int L2HC_PRIORITY_VIVO_MTK = 50001;
    /**
     * MediaTek Android 17 L2HC codec slot (SOURCE_CODEC_TYPE_LC3).
     * MTK's A2dpCodecs::init() places indices > 8 into ordered_sink_codecs_, so L2HC must occupy
     * the unused source slot 5 (<= 8).
     */
    public static final int L2HC_INDEX_VIVO_MTK = 5;
    /**
     * AOSP CODEC_ID_OPUS (0x0100e0ffL): maps to AUDIO_FORMAT_OPUS in AudioService, which is not in
     * vivo/MTK's primary offload HAL encodedFormats and therefore routes media PCM cleanly to the
     * software Bluetooth HAL ("a2dp output").
     */
    public static final long CODEC_ID_OPUS = 0x0100e0ffL;

    private static final boolean VIVO_ORIGIN_OS = detectVivoOriginOs(
            safeManufacturer(), safeBrand(), safeProp("ro.vivo.os.name"));
    private static final boolean VIVO_MTK_STACK = detectVivoMtkStack(
            safeManufacturer(), safeBrand(), safeProp("ro.vivo.os.name"),
            safeHardware(), safeSocManufacturer(),
            safeProp("ro.board.platform"), safeProp("ro.mediatek.platform"));

    private OriginOsCompat() {
    }

    public static boolean isVivoOriginOs() {
        return VIVO_ORIGIN_OS;
    }

    public static boolean isVivoMtkStack() {
        return VIVO_MTK_STACK;
    }

    /** Active L2HC native codec index for the running device. */
    public static int l2hcCodecIndex() {
        return VIVO_MTK_STACK ? L2HC_INDEX_VIVO_MTK : L2HC_INDEX_DEFAULT;
    }

    /** Active L2HC default codec priority for the running device. */
    public static int l2hcCodecPriority() {
        return VIVO_MTK_STACK ? L2HC_PRIORITY_VIVO_MTK : L2HC_PRIORITY_DEFAULT;
    }

    static boolean detectVivoOriginOs(String manufacturer, String brand, String vivoOsName) {
        if (nonEmpty(vivoOsName)) return true;
        String m = lower(manufacturer);
        String b = lower(brand);
        return "vivo".equals(m) || "iqoo".equals(m) || "vivo".equals(b) || "iqoo".equals(b);
    }

    static boolean detectVivoMtkStack(String manufacturer, String brand, String vivoOsName,
            String hardware, String socManufacturer, String boardPlatform, String mtkPlatform) {
        if (!detectVivoOriginOs(manufacturer, brand, vivoOsName)) return false;
        if (startsWithMt(hardware) || startsWithMt(boardPlatform) || startsWithMt(mtkPlatform)) {
            return true;
        }
        return lower(socManufacturer).contains("mediatek");
    }

    private static boolean startsWithMt(String value) {
        String s = lower(value);
        return s.startsWith("mt") && s.length() >= 4 && Character.isDigit(s.charAt(2));
    }

    private static boolean nonEmpty(String value) {
        return value != null && !value.trim().isEmpty();
    }

    private static String lower(String value) {
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    }

    private static String safeManufacturer() {
        try {
            return Build.MANUFACTURER;
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static String safeBrand() {
        try {
            return Build.BRAND;
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static String safeHardware() {
        try {
            return Build.HARDWARE;
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static String safeSocManufacturer() {
        try {
            return Build.SOC_MANUFACTURER;
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static String safeProp(String key) {
        try {
            String value = SystemProperties.get(key);
            return value != null ? value : "";
        } catch (Throwable ignored) {
            return "";
        }
    }
}
