package io.github.wxxsfxyzm.codecinjector;

import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;
import io.github.wxxsfxyzm.codecinjector.aeld.AeldFeature;
import io.github.wxxsfxyzm.codecinjector.core.CodecFeature;
import io.github.wxxsfxyzm.codecinjector.core.OriginOsCompat;
import io.github.wxxsfxyzm.codecinjector.core.PortRuntime;
import io.github.wxxsfxyzm.codecinjector.l2hc.L2hcFeature;
import io.github.wxxsfxyzm.codecinjector.ssc.SscFeature;
import java.util.List;

/** LSPosed entry: the core with the codec modules this build includes. */
public final class CodecInjectorModule extends XposedModule {
    private final PortRuntime runtime =
            new PortRuntime(this, "codecinjector", selectFeatures());

    private static List<CodecFeature> selectFeatures() {
        // MediaTek Android 17 (vivo OriginOS 7) only exposes source slots <= 8, so SSC (18) and
        // AAC-ELD (17) cannot be registered on MTK; load only L2HC on vivo MTK devices.
        if (OriginOsCompat.isVivoMtkStack()) {
            return List.of(new L2hcFeature());
        }
        return List.of(new SscFeature(), new AeldFeature(), new L2hcFeature());
    }

    @Override public void onModuleLoaded(XposedModuleInterface.ModuleLoadedParam param) {
        runtime.onModuleLoaded(param);
    }

    @Override public void onPackageReady(XposedModuleInterface.PackageReadyParam param) {
        runtime.onPackageReady(param);
    }

    @Override public void onSystemServerStarting(XposedModuleInterface.SystemServerStartingParam param) {
        runtime.onSystemServerStarting(param);
    }
}
