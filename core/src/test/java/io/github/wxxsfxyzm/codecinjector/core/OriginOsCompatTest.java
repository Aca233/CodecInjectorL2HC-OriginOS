package io.github.wxxsfxyzm.codecinjector.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class OriginOsCompatTest {
    private static final long L2HC_ID = 0x0000004c37027dffL;

    @Test public void detectsVivoX300MtkOriginOs() {
        assertTrue(OriginOsCompat.detectVivoOriginOs("vivo", "vivo", "OriginOS"));
        assertTrue(OriginOsCompat.detectVivoMtkStack(
                "vivo", "vivo", "OriginOS", "mt6993", "Mediatek", "mt6993", ""));
        assertTrue(OriginOsCompat.detectVivoMtkStack(
                "iQOO", "iQOO", "", "mt6991", "", "", "mt6991"));
    }

    @Test public void doesNotMisclassifyHyperOsOrQualcommVivo() {
        assertFalse(OriginOsCompat.detectVivoOriginOs("Xiaomi", "Xiaomi", ""));
        assertFalse(OriginOsCompat.detectVivoMtkStack(
                "Xiaomi", "Xiaomi", "", "qcom", "Qualcomm", "pineapple", ""));
        // Qualcomm vivo device has OriginOS but NOT the MediaTek BT stack ABI.
        assertTrue(OriginOsCompat.detectVivoOriginOs("vivo", "vivo", "OriginOS"));
        assertFalse(OriginOsCompat.detectVivoMtkStack(
                "vivo", "vivo", "OriginOS", "qcom", "Qualcomm", "sun", ""));
    }

    @Test public void codecInfoMatchesDirect32BitAndOpusSwSpoof() {
        CodecInfo vivoL2hc = new CodecInfo(OriginOsCompat.L2HC_INDEX_VIVO_MTK, L2HC_ID, "L2HC", 1200000);
        // Full 64-bit vendor codecId
        assertTrue(vivoL2hc.matchesRaw(5, L2HC_ID, "L2HC"));
        // Android 15-17 32-bit masked codecId when Flags.a2dpLdacApi() is false
        assertTrue(vivoL2hc.matchesRaw(5, L2HC_ID & 0xFFFFFFFFL, "L2HC"));
        // OriginOS SW A2DP routing parcel spoof (CODEC_ID_OPUS with index=5 and name="L2HC")
        assertTrue(vivoL2hc.matchesRaw(5, OriginOsCompat.CODEC_ID_OPUS, "L2HC"));

        // Must NOT match genuine Opus, AAC, SBC, or LC3
        assertFalse(vivoL2hc.matchesRaw(6, OriginOsCompat.CODEC_ID_OPUS, "OPUS"));
        assertFalse(vivoL2hc.matchesRaw(5, 0L, "LC3"));
        assertFalse(vivoL2hc.matchesRaw(1, 2L, "AAC"));
        assertFalse(vivoL2hc.matchesRaw(0, 0L, "SBC"));
    }

    @Test public void codecSlotConstantsMatchExpectedValues() {
        assertEquals(16, OriginOsCompat.L2HC_INDEX_DEFAULT);
        assertEquals(5, OriginOsCompat.L2HC_INDEX_VIVO_MTK);
        assertEquals(1200000, OriginOsCompat.L2HC_PRIORITY_DEFAULT);
        assertEquals(50001, OriginOsCompat.L2HC_PRIORITY_VIVO_MTK);
        assertTrue(OriginOsCompat.L2HC_PRIORITY_VIVO_MTK < 1000000);
        assertEquals(0x0100e0ffL, OriginOsCompat.CODEC_ID_OPUS);
    }
}
