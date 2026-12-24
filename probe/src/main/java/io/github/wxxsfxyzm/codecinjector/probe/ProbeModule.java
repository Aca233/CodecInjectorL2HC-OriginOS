// 作者：极昼D
package io.github.wxxsfxyzm.codecinjector.probe;

import android.app.ActivityThread;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;

import java.util.function.Consumer;

/**
 * CodecInjector Probe 独立 LSPosed 入口（极昼D）。
 *
 * <p>与主 CodecInjector 模块完全解耦：不依赖其 native 库、codec 注入、SystemServer hook
 * 或静态状态；可在主模块禁用后单独启用。只读观察蓝牙 / 智慧音频链路，广播命令才主动发包。</p>
 */
public final class ProbeModule extends XposedModule {
    private static final String BLUETOOTH = "com.android.bluetooth";
    private static final String SMART_AUDIO = "com.huawei.smartaudio";

    private Handler mainHandler;
    private boolean bluetoothInstalled;
    private boolean smartAudioInstalled;

    private Handler handler() {
        if (mainHandler == null) mainHandler = new Handler(Looper.getMainLooper());
        return mainHandler;
    }

    @Override public void onModuleLoaded(XposedModuleInterface.ModuleLoadedParam param) {
        ProbeLog.setProcess(param.getProcessName());
        ProbeLog.info("event=module_loaded process=" + param.getProcessName());
    }

    @Override public void onPackageReady(XposedModuleInterface.PackageReadyParam param) {
        if (!param.isFirstPackage()) return;
        String pkg = param.getPackageName();
        ClassLoader loader = param.getClassLoader();
        if (BLUETOOTH.equals(pkg)) {
            if (bluetoothInstalled) return;
            bluetoothInstalled = true;
            ProbeLog.setProcess(BLUETOOTH);
            ProbeLog.info("event=package_ready package=bluetooth");
            whenApplicationReady(ctx -> BtProbe.install(this, ctx, handler(), loader));
        } else if (SMART_AUDIO.equals(pkg)) {
            if (smartAudioInstalled) return;
            smartAudioInstalled = true;
            ProbeLog.setProcess(SMART_AUDIO);
            ProbeLog.info("event=package_ready package=smartaudio source="
                    + param.getApplicationInfo().sourceDir);
            try {
                SmartAudioProbe.installHooks(this, param.getApplicationInfo().sourceDir, loader);
            } catch (Throwable error) {
                ProbeLog.error("event=sa_install_error err=" + error);
            }
            SmartAudioProbe.scheduleAttachContext();
        } else {
            ProbeLog.info("event=package_ready ignored pkg=" + pkg);
        }
    }

    /** 等待目标进程 Application 就绪；在主线程序列化安装 hook，避免拿不到 Context。 */
    private void whenApplicationReady(Consumer<Context> callback) {
        Handler h = handler();
        h.post(new Runnable() {
            int attempts;

            @Override public void run() {
                try {
                    Context context = ActivityThread.currentApplication();
                    if (context == null) {
                        if (++attempts < 160) h.postDelayed(this, 250L);
                        else ProbeLog.error("event=context_unavailable");
                        return;
                    }
                    ProbeLog.info("event=application_ready attempts=" + attempts);
                    callback.accept(context);
                } catch (Throwable error) {
                    ProbeLog.error("event=context_poll_error err=" + error
                            + " attempts=" + attempts);
                    if (++attempts < 160) h.postDelayed(this, 250L);
                }
            }
        });
    }
}