// 作者：极昼D
package io.github.wxxsfxyzm.codecinjector.l2hc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class L2hcMbbProtocolTest {

    private static byte[] unhex(String s) {
        String[] parts = s.trim().split("\\s+");
        byte[] out = new byte[parts.length];
        for (int i = 0; i < parts.length; i++) {
            out[i] = (byte) Integer.parseInt(parts[i], 16);
        }
        return out;
    }

    private static String hex(byte[] b) {
        return L2hcMbbProtocol.hex(b);
    }

    @Test public void knownCrcMatchesMbbCore() {
        byte[] header = unhex("5A 00 03 00 01 06");
        assertEquals(0x3EBD, L2hcMbbProtocol.crc16Xmodem(header, header.length));
    }

    @Test public void imuFramesExact() {
        assertEquals("5A 00 06 00 2B 58 01 01 01 42 09",
                hex(L2hcMbbProtocol.imuReport(true)));
        assertEquals("5A 00 06 00 2B 58 01 01 00 52 28",
                hex(L2hcMbbProtocol.imuReport(false)));
        assertTrue(L2hcMbbProtocol.verifyCrc(L2hcMbbProtocol.imuReport(true)));
    }

    @Test public void spatialStatusA7LegacyAnd16() {
        assertEquals("5A 00 06 00 2B A7 01 01 01 09 AA",
                hex(L2hcMbbProtocol.spatialStatusSync(1, false, 4, 2)));
        assertEquals("5A 00 0C 00 2B A7 01 01 01 02 01 04 03 01 02 04 77",
                hex(L2hcMbbProtocol.spatialStatusSync(1, true, 4, 2)));
        assertEquals(0xA7, L2hcMbbProtocol.command(
                L2hcMbbProtocol.spatialStatusSync(0, true, 0, 0)));
    }

    @Test public void spatialQueryAndIndependentFramesExact() {
        assertEquals("5A 00 05 00 2B 5A 01 00 9A 76",
                hex(L2hcMbbProtocol.spatialQuery()));
        assertEquals("5A 00 06 00 2B B4 16 01 00 5F 03",
                hex(L2hcMbbProtocol.independentAbilityQuery()));
        assertEquals("5A 00 0A 00 2B B4 01 01 18 02 00 03 00 9B 3F",
                hex(L2hcMbbProtocol.independentStatusQuery()));
        assertEquals("5A 00 09 00 2B B4 01 01 18 02 01 02 40 AF",
                hex(L2hcMbbProtocol.independentSetMode(2)));
        assertEquals("5A 00 09 00 2B B4 01 01 18 03 01 01 47 FC",
                hex(L2hcMbbProtocol.independentSetRoom(1)));
    }

    @Test public void parseImuReportMapsQuaternion() {
        byte[] frame = unhex("5A 00 1B 00 2B 59 01 04 07 00 00 00 "
                + "02 10 00 00 80 3F CD CC CC 3D CD CC 4C 3E 9A 99 99 3E 39 B4");
        assertTrue(L2hcMbbProtocol.verifyCrc(frame));
        L2hcMbbProtocol.ImuReport report = L2hcMbbProtocol.parseImuReport(frame);
        assertNotNull(report);
        assertEquals(7, report.order);
        float[] q = report.toHvsQuaternion();
        assertEquals(1.0f, q[0], 1e-6f);
        assertEquals(0.2f, q[1], 1e-6f);   // f2
        assertEquals(-0.3f, q[2], 1e-6f);  // -f3
        assertEquals(-0.1f, q[3], 1e-6f);  // -f1
    }

    @Test public void parseImuReportRejectsWrongCommandAndAbnormalOrder() {
        assertNull(L2hcMbbProtocol.parseImuReport(L2hcMbbProtocol.imuReport(true)));

        byte[] abnormal = L2hcMbbProtocol.buildFrame(0x59,
                unhex("01 04 FF FF FF FF 02 10 00 00 80 3F 00 00 00 00 "
                        + "00 00 00 00 00 00 00 00"));
        L2hcMbbProtocol.ImuReport report = L2hcMbbProtocol.parseImuReport(abnormal);
        assertNotNull(report);
        assertTrue(report.isAbnormal());
        assertFalse(L2hcMbbProtocol.verifyCrc(new byte[]{0x5A, 0, 6, 0, 0x2B, 0x58, 1, 1, 1, 0, 0}));
    }
}
