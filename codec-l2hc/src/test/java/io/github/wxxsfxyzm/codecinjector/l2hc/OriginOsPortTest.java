package io.github.wxxsfxyzm.codecinjector.l2hc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Consumer;
import org.junit.Test;

public class OriginOsPortTest {
    private static final class FakeConfigBean {}
    private static final class FakeBundle {}

    @SuppressWarnings("unused")
    private static final class LegacySoundPrefView {
        public static void helper(FakeBundle ignored) {}
        public void j5(FakeBundle b) {}
        public void z1(FakeConfigBean c) {}
    }

    @SuppressWarnings("unused")
    private static final class SmartAudio208343View {
        public static void staticInit(FakeBundle ignored) {}
        public void i5(FakeBundle b) {}
        public void y1(FakeConfigBean c) {}
    }

    @SuppressWarnings("unused")
    private static final class AmbiguousView {
        public void a1(FakeBundle b) {}
        public void b1(FakeBundle b) {}
    }

    @SuppressWarnings("unused")
    private static final class DesugaredLambdaConfigView {
        private FakeConfigBean captured;
        // javac compiles a `this`-capturing lambda into a `private synthetic void lambda$...$0(FakeConfigBean)`
        // matching SmartAudio v2.0.8.343 SoundPreferenceView.y1(ConfigBean) (ACC_SYNTHETIC | ACC_PRIVATE).
        final Consumer<FakeConfigBean> onConfig = cfg -> captured = cfg;
    }

    @SuppressWarnings("unused")
    private static final class NonSyntheticBeatsSyntheticView {
        private FakeConfigBean captured;
        final Consumer<FakeConfigBean> onConfig = cfg -> captured = cfg;
        public void realHandler(FakeConfigBean cfg) { captured = cfg; }
    }

    @SuppressWarnings("unused")
    private static final class AmbiguousSyntheticView {
        private FakeConfigBean captured;
        final Consumer<FakeConfigBean> first = cfg -> captured = cfg;
        final Consumer<FakeConfigBean> second = cfg -> captured = cfg;
    }

    @SuppressWarnings("unused")
    private static final class VivoFakeHidHostService {
        private final Map<Object, Object> mHidHostConnectTimes = new HashMap<>();
        private final Map<Object, Object> mInputDevices = new HashMap<>();
        private final Map<Object, Object> mRetryMap = new HashMap<>();
    }

    @Test public void vivoSppGuardSuppressesHuaweiAndAllowsOtherBrands() {
        final int brandHuawei = 1;
        final int brandEdifier = 2;
        final int brandAirPods = 3;
        assertTrue(VivoSppBatteryGuard.shouldSuppress(brandHuawei, brandHuawei, false));
        assertTrue(VivoSppBatteryGuard.shouldSuppress(0, brandHuawei, true));
        assertFalse(VivoSppBatteryGuard.shouldSuppress(brandEdifier, brandHuawei, false));
        assertFalse(VivoSppBatteryGuard.shouldSuppress(brandAirPods, brandHuawei, false));
    }

    @Test public void resolvesLegacyAndSmartAudio208343ObfuscatedMethods() {
        Method legacyBundle = HvsSmartAudioQualityHooks.resolveUniqueInstanceMethod(
                LegacySoundPrefView.class, void.class, FakeBundle.class, "j5");
        assertNotNull(legacyBundle);
        assertEquals("j5", legacyBundle.getName());

        Method v343Bundle = HvsSmartAudioQualityHooks.resolveUniqueInstanceMethod(
                SmartAudio208343View.class, void.class, FakeBundle.class, "j5");
        assertNotNull(v343Bundle);
        assertEquals("i5", v343Bundle.getName());

        Method v343Config = HvsSmartAudioQualityHooks.resolveUniqueInstanceMethod(
                SmartAudio208343View.class, void.class, FakeConfigBean.class, "z1");
        assertNotNull(v343Config);
        assertEquals("y1", v343Config.getName());

        // Ambiguous class with two matching instance methods must fail closed (return null).
        Method ambiguous = HvsSmartAudioQualityHooks.resolveUniqueInstanceMethod(
                AmbiguousView.class, void.class, FakeBundle.class, "j5");
        assertNull(ambiguous);
    }

    @Test public void resolvesSyntheticDesugaredLambdaMethodAsFallback() {
        Method synthetic = HvsSmartAudioQualityHooks.resolveUniqueInstanceMethod(
                DesugaredLambdaConfigView.class, void.class, FakeConfigBean.class, "z1");
        assertNotNull(synthetic);
        assertTrue(synthetic.isSynthetic());
        assertFalse(synthetic.isBridge());

        Method preferredReal = HvsSmartAudioQualityHooks.resolveUniqueInstanceMethod(
                NonSyntheticBeatsSyntheticView.class, void.class, FakeConfigBean.class, "z1");
        assertNotNull(preferredReal);
        assertEquals("realHandler", preferredReal.getName());
        assertFalse(preferredReal.isSynthetic());

        Method ambiguousSynthetic = HvsSmartAudioQualityHooks.resolveUniqueInstanceMethod(
                AmbiguousSyntheticView.class, void.class, FakeConfigBean.class, "z1");
        assertNull(ambiguousSynthetic);
    }

    @Test public void hidGuardResolvesMInputDevicesAcrossThreeEmptyMaps() {
        VivoFakeHidHostService svc = new VivoFakeHidHostService();
        Field field = HvsLinkGuard.resolveInputDevicesField(svc, VivoFakeHidHostService.class);
        assertNotNull(field);
        assertEquals("mInputDevices", field.getName());
    }
}
