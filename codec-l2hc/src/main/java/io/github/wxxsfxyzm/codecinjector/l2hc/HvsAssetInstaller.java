// 作者：极昼D
package io.github.wxxsfxyzm.codecinjector.l2hc;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.system.Os;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.CodeSource;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * 把 APK 内置的 HVS 资产释放到 /data/misc/bluetooth/hvs_builtin（极昼D）。
 *
 * <p>只在蓝牙进程调用：目录属主与运行期 uid 一致（bluetooth:bluetooth），
 * 不触碰外置 /data/misc/bluetooth/hvs 与 /data/misc/bluetooth/libaudio_hvs_1_5.so。
 * 通过内容哈希 manifest 判断是否需要重释放，避免旧版本残留；整组先写入临时目录再原子替换。</p>
 */
final class HvsAssetInstaller {
    private static final String MODULE_PKG = "io.github.wxxsfxyzm.codecinjector";
    private static final String BUILTIN_DIR = "/data/misc/bluetooth/hvs_builtin";
    private static final String TMP_DIR = "/data/misc/bluetooth/hvs_builtin.tmp";
    private static final String MANIFEST = ".manifest";
    private static final String LIB_ENTRY = "lib/arm64-v8a/libaudio_hvs_1_5.so";
    // 外置组路径（与 hvs_stage.cpp 的 kExternal* 对齐，极昼D）。
    static final String EXTERNAL_DIR = "/data/misc/bluetooth/hvs";
    static final String EXTERNAL_LIB = "/data/misc/bluetooth/libaudio_hvs_1_5.so";
    private static final long ROOM_BLOB_SIZE = 0x3a58L;

    private static final String[] ASSET_NAMES = buildAssetNames();
    private static volatile boolean installed;

    private HvsAssetInstaller() {
    }

    private static String[] buildAssetNames() {
        String[] names = new String[28];
        names[0] = "hrtfConfig.bin";
        names[1] = "reverbConfig.bin";
        names[2] = "hvs_config.xml";
        for (int i = 0; i < 25; i++) {
            names[3 + i] = String.format("room_%02d.bin", i);
        }
        return names;
    }

    /**
     * 检测外置 HVS 组是否完整可用（外置库 + 28 个资产文件，room 大小须为 0x3a58，极昼D）。
     * 用于“外置资产为空且未启用内置资产时回退普通空间音频”的联动判断。
     */
    static boolean hasExternalAssets() {
        try {
            File lib = new File(EXTERNAL_LIB);
            if (!lib.isFile() || lib.length() <= 0) return false;
            File dir = new File(EXTERNAL_DIR);
            if (!dir.isDirectory()) return false;
            for (String name : ASSET_NAMES) {
                File f = new File(dir, name);
                if (!f.isFile() || f.length() <= 0) return false;
                if (name.startsWith("room_") && f.length() != ROOM_BLOB_SIZE) return false;
            }
            return true;
        } catch (Throwable error) {
            return false;
        }
    }

    static boolean isReady() {
        // 内置开关为 false 时无需等待释放，直接视为就绪（HVS 走外置组，native 侧 fail-closed）。
        return !BuildConfig.HVS_BUILTIN_ASSETS || installed;
    }

    /** 后台释放资产，避免在蓝牙进程启动路径上同步读取整个 APK（极昼D）。 */
    static void installAsync(Context context, java.util.function.Consumer<Boolean> callback) {
        if (!BuildConfig.HVS_BUILTIN_ASSETS) {
            L2hcFeature.log("stage=hvs_asset event=builtin_disabled skip_install");
            callback.accept(true);
            return;
        }
        if (installed) {
            callback.accept(true);
            return;
        }
        Thread worker = new Thread(() -> {
            boolean ok = ensureInstalled(context);
            callback.accept(ok);
        }, "hvs-asset-install");
        worker.setDaemon(true);
        worker.setPriority(Thread.MIN_PRIORITY);
        worker.start();
    }

    static synchronized boolean ensureInstalled(Context context) {
        if (!BuildConfig.HVS_BUILTIN_ASSETS) return true;
        if (installed) return true;
        if (context == null) return false;
        File apk = findModuleApk(context);
        if (apk == null) {
            L2hcFeature.log("stage=hvs_asset event=apk_missing");
            return false;
        }
        File target = new File(BUILTIN_DIR);
        File tmp = new File(TMP_DIR);
        try (ZipFile zip = new ZipFile(apk)) {
            String expectedManifest = buildManifest(zip, apk);
            if (expectedManifest == null) {
                L2hcFeature.log("stage=hvs_asset event=apk_entries_missing path=" + apk);
                return false;
            }
            if (isCurrent(target, expectedManifest, zip)) {
                installed = true;
                L2hcFeature.log("stage=hvs_asset event=up_to_date dir=" + BUILTIN_DIR);
                return true;
            }
            deleteRecursive(tmp);
            if (!tmp.mkdirs() && !tmp.isDirectory()) {
                L2hcFeature.log("stage=hvs_asset event=tmp_mkdir_failed path=" + TMP_DIR);
                return false;
            }
            int extracted = 0;
            for (String name : ASSET_NAMES) {
                ZipEntry entry = zip.getEntry("assets/hvs/" + name);
                if (entry == null || entry.isDirectory()) {
                    L2hcFeature.log("stage=hvs_asset event=asset_entry_missing name=" + name);
                    deleteRecursive(tmp);
                    return false;
                }
                File out = new File(tmp, name);
                if (!copyEntry(zip, entry, out)) {
                    L2hcFeature.log("stage=hvs_asset event=copy_failed name=" + name);
                    deleteRecursive(tmp);
                    return false;
                }
                fixMode(out, false);
                L2hcNative.nativeHvsRestorecon(out.getAbsolutePath());
                extracted++;
            }
            File manifestFile = new File(tmp, MANIFEST);
            try (FileOutputStream fos = new FileOutputStream(manifestFile)) {
                fos.write(expectedManifest.getBytes(StandardCharsets.UTF_8));
                fos.getFD().sync();
            }
            fixMode(manifestFile, false);
            fixMode(tmp, true);
            L2hcNative.nativeHvsRestorecon(tmp.getAbsolutePath());
            deleteRecursive(target);
            if (!tmp.renameTo(target)) {
                L2hcFeature.log("stage=hvs_asset event=rename_failed from=" + TMP_DIR
                        + " to=" + BUILTIN_DIR);
                deleteRecursive(tmp);
                return false;
            }
            fixMode(target, true);
            L2hcNative.nativeHvsRestorecon(target.getAbsolutePath());
            installed = true;
            L2hcFeature.log("stage=hvs_asset event=installed dir=" + BUILTIN_DIR
                    + " files=" + extracted + " apk=" + apk);
            return true;
        } catch (Throwable error) {
            deleteRecursive(tmp);
            L2hcFeature.log("stage=hvs_asset event=install_failed error=" + error);
            return false;
        }
    }

    private static File findModuleApk(Context context) {
        try {
            CodeSource cs = HvsAssetInstaller.class.getProtectionDomain().getCodeSource();
            if (cs != null && cs.getLocation() != null) {
                URI uri = cs.getLocation().toURI();
                if (uri.getScheme() == null || "file".equals(uri.getScheme())) {
                    File f = new File(uri);
                    if (f.isFile() && f.getName().endsWith(".apk")) return f;
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            ApplicationInfo ai = context.getPackageManager().getApplicationInfo(MODULE_PKG, 0);
            File f = new File(ai.sourceDir);
            if (f.isFile()) return f;
        } catch (Throwable ignored) {
        }
        try {
            Context module = context.createPackageContext(MODULE_PKG, 0);
            File f = new File(module.getApplicationInfo().sourceDir);
            if (f.isFile()) return f;
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static String buildManifest(ZipFile zip, File apk) {
        StringBuilder sb = new StringBuilder();
        sb.append("hvs_builtin_v1\n");
        sb.append("apk=").append(apk.length()).append(':').append(apk.lastModified()).append('\n');
        ZipEntry lib = zip.getEntry(LIB_ENTRY);
        if (lib == null || lib.isDirectory()) return null;
        sb.append(LIB_ENTRY).append('=').append(lib.getSize()).append(':').append(lib.getCrc()).append('\n');
        for (String name : ASSET_NAMES) {
            ZipEntry e = zip.getEntry("assets/hvs/" + name);
            if (e == null || e.isDirectory()) return null;
            sb.append(name).append('=').append(e.getSize()).append(':').append(e.getCrc()).append('\n');
        }
        return sb.toString();
    }

    private static boolean isCurrent(File target, String expectedManifest, ZipFile zip) {
        if (!target.isDirectory()) return false;
        File manifest = new File(target, MANIFEST);
        if (!manifest.isFile()) return false;
        try {
            byte[] raw = new byte[(int) manifest.length()];
            try (FileInputStream fis = new FileInputStream(manifest)) {
                int off = 0;
                while (off < raw.length) {
                    int n = fis.read(raw, off, raw.length - off);
                    if (n <= 0) break;
                    off += n;
                }
                if (off != raw.length) return false;
            }
            String actual = new String(raw, StandardCharsets.UTF_8);
            if (!expectedManifest.equals(actual)) return false;
            // 防止旧版本/被杀进程留下缺文件但 manifest 在的目录。
            for (String name : ASSET_NAMES) {
                ZipEntry e = zip.getEntry("assets/hvs/" + name);
                File f = new File(target, name);
                if (e == null || !f.isFile() || f.length() != e.getSize()) return false;
            }
            return true;
        } catch (Throwable error) {
            return false;
        }
    }

    private static boolean copyEntry(ZipFile zip, ZipEntry entry, File out) {
        File parent = out.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) return false;
        try (InputStream in = zip.getInputStream(entry);
             OutputStream os = new FileOutputStream(out)) {
            byte[] buf = new byte[64 * 1024];
            long total = 0;
            int n;
            while ((n = in.read(buf)) > 0) {
                os.write(buf, 0, n);
                total += n;
            }
            return total == entry.getSize();
        } catch (Throwable error) {
            return false;
        }
    }

    private static void fixMode(File file, boolean directory) {
        try {
            int uid = Os.getuid();
            int gid = Os.getgid();
            Os.chown(file.getAbsolutePath(), uid, gid);
            Os.chmod(file.getAbsolutePath(), directory ? 0755 : 0644);
        } catch (Throwable ignored) {
        }
    }

    private static void deleteRecursive(File file) {
        if (file == null || !file.exists()) return;
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) deleteRecursive(child);
            }
        }
        file.delete();
    }
}