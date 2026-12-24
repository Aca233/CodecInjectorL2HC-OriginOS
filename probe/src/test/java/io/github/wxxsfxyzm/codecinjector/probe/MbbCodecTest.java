// 作者：极昼D
package io.github.wxxsfxyzm.codecinjector.probe;

import org.junit.Test;
import java.util.Arrays;
import java.util.List;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

public final class MbbCodecTest {
    @Test public void spatialQueryMatchesVerifiedFrame() {
        assertEquals("5A 00 05 00 2B 5A 01 00 9A 76", MbbCodec.hex(MbbCodec.spatialQuery()));
    }

    @Test public void independentFramesMatchVerifiedFrames() {
        assertEquals("5A 00 0A 00 2B B4 01 01 18 02 00 03 00 9B 3F",
                MbbCodec.hex(MbbCodec.independentStatusQuery()));
        assertEquals("5A 00 09 00 2B B4 01 01 18 02 01 01 70 CC",
                MbbCodec.hex(MbbCodec.independentSetMode(1)));
        byte[] ability = MbbCodec.independentAbilityQuery();
        assertTrue(MbbCodec.verifyCrc(ability));
        assertEquals(11, ability.length);
        assertEquals(0xB4, MbbCodec.command(ability));
        assertEquals(0x16, MbbCodec.parseTlv(ability).get(0).type);
        assertEquals("00", MbbCodec.hex(MbbCodec.parseTlv(ability).get(0).value));
        byte[] feature = MbbCodec.featureStateQuery(24);
        assertTrue(MbbCodec.verifyCrc(feature));
        assertEquals("5A 00 0A 00 2B B4 01 01 18 02 00 03 00 9B 3F",
                MbbCodec.hex(feature));
    }

    @Test public void splitterHandlesChunksAndMultipleFrames() {
        byte[] f1 = MbbCodec.spatialQuery();
        byte[] f2 = MbbCodec.independentStatusQuery();
        byte[] merged = new byte[f1.length + f2.length];
        System.arraycopy(f1, 0, merged, 0, f1.length);
        System.arraycopy(f2, 0, merged, f1.length, f2.length);
        MbbCodec.FrameSplitter splitter = new MbbCodec.FrameSplitter();
        List<byte[]> first = splitter.feed(Arrays.copyOfRange(merged, 0, 4));
        assertTrue(first.isEmpty());
        List<byte[]> second = splitter.feed(Arrays.copyOfRange(merged, 4, merged.length - 2));
        assertEquals(1, second.size());
        assertArrayEquals(f1, second.get(0));
        List<byte[]> third = splitter.feed(Arrays.copyOfRange(merged, merged.length - 2, merged.length));
        assertEquals(1, third.size());
        assertArrayEquals(f2, third.get(0));
    }

    @Test public void rawImuWrappedFrameParses() {
        byte[] frame = MbbCodec.buildFrame(MbbCodec.CMD_IMU_DATA, new byte[]{
                // TLV1 type=1 len=4 order=1 LE
                0x01, 0x04, 0x01, 0x00, 0x00, 0x00,
                // TLV2 type=2 len=16 quat (1,2,3,4) LE floats
                0x02, 0x10,
                0x00, 0x00, (byte) 0x80, 0x3F,
                0x00, 0x00, 0x00, 0x40,
                0x00, 0x00, 0x40, 0x40,
                0x00, 0x00, (byte) 0x80, 0x40
        });
        float[] imu = MbbCodec.parseImu(frame);
        assertNotNull(imu);
        assertEquals(1f, imu[0], 0.001f);
        assertEquals(1f, imu[1], 0.001f);
        assertEquals(2f, imu[2], 0.001f);
        assertEquals(3f, imu[3], 0.001f);
        assertEquals(4f, imu[4], 0.001f);
    }

    @Test public void wearFrameParses() {
        byte[] frame = MbbCodec.buildFrame(MbbCodec.CMD_WEAR_NOTIFY, new byte[]{
                0x01, 0x01, 0x01, 0x02, 0x01, 0x00
        });
        int[] wear = MbbCodec.parseWear(frame);
        assertNotNull(wear);
        assertArrayEquals(new int[]{1, 1, 1, 0}, wear);
    }
}