// 作者：极昼D
package io.github.wxxsfxyzm.codecinjector.l2hc;

import android.util.Log;
import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * HVS 房间/声场模式到 25 组 NV 配置索引的映射（极昼D）。
 *
 * <p>对齐 AAM 16 的 ExtendedRoomModeUtil.b(userRoomMode, mac)：
 * roomIndex = userRoomMode + SCENE * wearingModeIndex；当佩戴方式序号大于等于
 * PRODUCT_COUNT 时回退到 userRoomMode。SCENE 与 PRODUCT_COUNT 从
 * hvs_config.xml 读取，缺省均为 5，对应 Mate80 Pro ODM HVS 6.3 的 25 个 NV：</p>
 *
 * <pre>
 * 0..4   HVS_INEAR_*       (FIDELITY/BOOK/MOVIE/MUSIC/LOWPOWER)
 * 5..9   HVS_HALF_INEAR_*
 * 10..14 HVS_HEADPHONE_*
 * 15..19 HVS_GLASSES_*
 * 20..24 HVS_OTHERS_*
 * </pre>
 *
 * <p>注意：SmartAudio 的四个声场模式（默认/听书/影院/音乐厅）对应
 * 0..3，即 FIDELITY/BOOK/MOVIE/MUSIC；LOWPOWER(4) 仅保留给模块调试。</p>
 */
public final class HvsRoomMapper {
    private HvsRoomMapper() {
    }

    public static final int WEAR_IN_EAR = 0;
    public static final int WEAR_HALF_IN_EAR = 1;
    public static final int WEAR_HEADSET = 2;
    public static final int WEAR_GLASSES = 3;
    public static final int WEAR_OTHERS = 4;
    // 本项目目标 FreeClip 2（AAM 16 产品配置 000167.json: wearingMode=halfInEar）默认分组。
    public static final int DEFAULT_WEAR = WEAR_HALF_IN_EAR;

    public static final int ROOM_FIDELITY = 0;
    public static final int ROOM_BOOK = 1;
    public static final int ROOM_MOVIE = 2;
    public static final int ROOM_MUSIC = 3;
    public static final int ROOM_LOWPOWER = 4;

    private static final int DEFAULT_SCENE = 5;
    private static final int DEFAULT_PRODUCT_COUNT = 5;
    private static final int MAX_ROOM_INDEX = 24;
    private static final String TAG = "CodecInjector";

    private static final Pattern SCENE_PATTERN =
            Pattern.compile("\\bSCENE\\s*=\\s*\"(\\d+)\"");
    private static final Pattern PRODUCT_COUNT_PATTERN =
            Pattern.compile("\\bPRODUCT_COUNT\\s*=\\s*\"(\\d+)\"");

    private static final String[] CONFIG_CANDIDATES = new String[]{
            "/data/misc/bluetooth/hvs/hvs_config.xml",
            "/data/misc/bluetooth/hvs_builtin/hvs_config.xml",
            "/data/misc/bluetooth/hvs_config.xml"
    };

    private static volatile int cachedScene = -1;
    private static volatile int cachedProductCount = -1;

    public static int clampWearingMode(int value) {
        return value < 0 || value > WEAR_OTHERS ? DEFAULT_WEAR : value;
    }

    /**
     * 按 AAM 16 本地产品配置（APK assets/<modelId>.json 的
     * singleValueConfigMap.wearingMode）整理的设备名 → 佩戴分组映射；未命中返回 -1。
     * FreeClip / FreeClip 2 / 典藏版在 AAM 16 中均为 halfInEar（极昼D）。
     */
    public static int wearingModeForProductName(String name) {
        if (name == null) return -1;
        String lower = name.trim().toLowerCase(java.util.Locale.ROOT);
        if (lower.isEmpty()) return -1;
        // 长名字优先，避免 FreeBuds 6i 被 FreeBuds 6 误吞。
        if (lower.contains("freeclip")) return WEAR_HALF_IN_EAR;
        if (lower.contains("freebuds 6i")) return WEAR_IN_EAR;
        if (lower.contains("freebuds 6")) return WEAR_HALF_IN_EAR;
        if (lower.contains("freebuds 5")) return WEAR_HALF_IN_EAR;
        if (lower.contains("lipstick 2")) return WEAR_HALF_IN_EAR;
        if (lower.contains("freebuds 7")) return WEAR_IN_EAR;
        if (lower.contains("freebuds pro")) return WEAR_IN_EAR;
        if (lower.contains("freebuds neo")) return WEAR_IN_EAR;
        if (lower.contains("eyewear 2")) return WEAR_IN_EAR;
        if (lower.contains("freelace pro 2")) return WEAR_HEADSET;
        if (lower.equals("sax") || lower.contains("huawei sax")) return WEAR_IN_EAR;
        return -1;
    }

    public static int normalizeUserRoom(int room) {
        return room < 0 || room > ROOM_LOWPOWER ? ROOM_FIDELITY : room;
    }

    /** 用户声场模式 + 佩戴方式 -> HVS 配置索引 0..24。 */
    public static int mapRoomIndex(int userRoom, int wearingMode) {
        int roomMode = normalizeUserRoom(userRoom);
        int wear = clampWearingMode(wearingMode);
        int scene = scene();
        int productCount = productCount();
        int index;
        if (wear >= productCount) {
            index = roomMode;
        } else {
            index = roomMode + scene * wear;
        }
        if (index < 0 || index > MAX_ROOM_INDEX) {
            Log.w(TAG, "stage=hvs_room_mapper event=out_of_range user_room=" + roomMode
                    + " wear=" + wear + " scene=" + scene + " product_count=" + productCount
                    + " index=" + index + " fallback=" + roomMode);
            index = roomMode;
        }
        return index;
    }

    public static String wearingName(int wearingMode) {
        switch (wearingMode) {
            case WEAR_IN_EAR: return "inEar";
            case WEAR_HALF_IN_EAR: return "halfInEar";
            case WEAR_HEADSET: return "headset";
            case WEAR_GLASSES: return "glasses";
            case WEAR_OTHERS: return "others";
            default: return "unknown(" + wearingMode + ")";
        }
    }

    public static String roomName(int roomMode) {
        switch (roomMode) {
            case ROOM_FIDELITY: return "default/fidelity";
            case ROOM_BOOK: return "book";
            case ROOM_MOVIE: return "movie";
            case ROOM_MUSIC: return "music";
            case ROOM_LOWPOWER: return "lowpower";
            default: return "unknown(" + roomMode + ")";
        }
    }

    private static int scene() {
        int value = cachedScene;
        if (value <= 0) {
            value = readConfigAttribute(SCENE_PATTERN, DEFAULT_SCENE);
            cachedScene = value;
        }
        return value;
    }

    private static int productCount() {
        int value = cachedProductCount;
        if (value <= 0) {
            value = readConfigAttribute(PRODUCT_COUNT_PATTERN, DEFAULT_PRODUCT_COUNT);
            cachedProductCount = value;
        }
        return value;
    }

    private static int readConfigAttribute(Pattern pattern, int fallback) {
        for (String path : CONFIG_CANDIDATES) {
            // 内置开关为 false 时不读 APK 内置释放出的 hvs_builtin 配置（极昼D）。
            if (!BuildConfig.HVS_BUILTIN_ASSETS && path.contains("/hvs_builtin/")) continue;
            File file = new File(path);
            if (!file.isFile() || !file.canRead()) continue;
            try (FileInputStream input = new FileInputStream(file)) {
                byte[] buffer = new byte[4096];
                int total = 0;
                int read;
                while (total < buffer.length && (read = input.read(buffer, total, buffer.length - total)) > 0) {
                    total += read;
                }
                String header = new String(buffer, 0, total, StandardCharsets.UTF_8);
                Matcher matcher = pattern.matcher(header);
                if (matcher.find()) {
                    int parsed = Integer.parseInt(matcher.group(1));
                    if (parsed > 0) return parsed;
                }
            } catch (Throwable error) {
                Log.w(TAG, "stage=hvs_room_mapper event=read_failed path=" + path + " error=" + error);
            }
        }
        return fallback;
    }
}