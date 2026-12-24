// 作者：极昼D
package io.github.wxxsfxyzm.codecinjector.probe;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 华为 MBB over SPP 最小协议编解码（移植自项目 codec-l2hc/L2hcMbbProtocol，极昼D）。
 *
 * <p>帧格式：[SOF 0x5A][LEN hi][LEN lo][0x00][SVC][CMD][TLV...][CRC hi][CRC lo]，
 * LEN = TLV 字节数 + 3，CRC-16/XMODEM 大端。该协议层不依赖 Android API。</p>
 */
public final class MbbCodec {
    public static final int SOF = 0x5A;
    public static final int SVC_MBB = 0x2B;

    public static final int CMD_WEAR_NOTIFY = 0x25;
    public static final int CMD_IMU_REPORT = 0x58;
    public static final int CMD_IMU_DATA = 0x59;
    public static final int CMD_SPATIAL_QUERY = 0x5A;
    public static final int CMD_SPATIAL_STATUS = 0xA7;
    public static final int CMD_ABILITY_QUERY = 0xB4;
    public static final int CMD_AC_DATA = 0xAC;
    public static final int INDEPENDENT_SPATIAL_FEATURE = 24;

    public static final int RAW_IMU_LEN = 26;

    private MbbCodec() {
    }

    public static int crc16Xmodem(byte[] data, int length) {
        int crc = 0;
        for (int i = 0; i < length; i++) {
            crc ^= (data[i] & 0xFF) << 8;
            for (int b = 0; b < 8; b++) {
                if ((crc & 0x8000) != 0) crc = ((crc << 1) ^ 0x1021) & 0xFFFF;
                else crc = (crc << 1) & 0xFFFF;
            }
        }
        return crc & 0xFFFF;
    }

    public static byte[] buildFrame(int cmd, byte[] tlv) {
        return buildFrame(SVC_MBB, cmd, tlv);
    }

    public static byte[] buildFrame(int svc, int cmd, byte[] tlv) {
        final int tlvLen = tlv == null ? 0 : tlv.length;
        final int len = tlvLen + 3;
        final int bodyLen = 6 + tlvLen;
        byte[] body = new byte[bodyLen];
        body[0] = (byte) SOF;
        body[1] = (byte) ((len >> 8) & 0xFF);
        body[2] = (byte) (len & 0xFF);
        body[3] = 0x00;
        body[4] = (byte) (svc & 0xFF);
        body[5] = (byte) (cmd & 0xFF);
        if (tlvLen > 0) System.arraycopy(tlv, 0, body, 6, tlvLen);
        int crc = crc16Xmodem(body, bodyLen);
        byte[] out = new byte[bodyLen + 2];
        System.arraycopy(body, 0, out, 0, bodyLen);
        out[bodyLen] = (byte) ((crc >> 8) & 0xFF);
        out[bodyLen + 1] = (byte) (crc & 0xFF);
        return out;
    }

    public static byte[] spatialQuery() {
        return buildFrame(CMD_SPATIAL_QUERY, new byte[]{0x01, 0x00});
    }

    public static byte[] imuReport(boolean on) {
        return buildFrame(CMD_IMU_REPORT, new byte[]{0x01, 0x01, (byte) (on ? 1 : 0)});
    }

    /** 2B B4 16 01 00：独立空间音频（feature 24）能力查询（官方 FeatureMbbState.queryAbilityMbb 格式）。 */
    public static byte[] independentAbilityQuery() {
        return buildFrame(CMD_ABILITY_QUERY, new byte[]{0x16, 0x01, 0x00});
    }

    /** 2B B4 01 01 18 02 00 03 00：独立空间音频状态查询。 */
    public static byte[] independentStatusQuery() {
        return buildFrame(CMD_ABILITY_QUERY, new byte[]{
                0x01, 0x01, (byte) INDEPENDENT_SPATIAL_FEATURE, 0x02, 0x00, 0x03, 0x00
        });
    }

    public static byte[] independentSetMode(int mode) {
        return buildFrame(CMD_ABILITY_QUERY, new byte[]{
                0x01, 0x01, (byte) INDEPENDENT_SPATIAL_FEATURE, 0x02, 0x01, (byte) (mode & 0xFF)
        });
    }

    public static byte[] independentSetRoom(int room) {
        return buildFrame(CMD_ABILITY_QUERY, new byte[]{
                0x01, 0x01, (byte) INDEPENDENT_SPATIAL_FEATURE, 0x03, 0x01, (byte) (room & 0xFF)
        });
    }

    /** 通用 feature 状态查询：2B B4 01 01 [feature] 02 00 03 00（官方 getSwitchMbb 模式）。 */
    public static byte[] featureStateQuery(int feature) {
        return buildFrame(CMD_ABILITY_QUERY, new byte[]{
                0x01, 0x01, (byte) (feature & 0xFF), 0x02, 0x00, 0x03, 0x00
        });
    }

    public static final class Tlv {
        public final int type;
        public final byte[] value;

        Tlv(int type, byte[] value) {
            this.type = type;
            this.value = value;
        }
    }

    public static List<Tlv> parseTlv(byte[] frame) {
        List<Tlv> out = new ArrayList<>();
        if (frame == null || frame.length < 4) return out;
        int start;
        int end;
        if ((frame[0] & 0xFF) == SOF) {
            if (frame.length < 8) return out;
            int len = ((frame[1] & 0xFF) << 8) | (frame[2] & 0xFF);
            start = 6;
            end = Math.min(frame.length - 2, 3 + len);
        } else {
            start = 2;
            end = frame.length;
        }
        int p = start;
        while (p + 1 < end) {
            int type = frame[p] & 0xFF;
            int len = frame[p + 1] & 0xFF;
            int vStart = p + 2;
            if ((len & 0x80) != 0) {
                if (vStart >= end) break;
                len = ((len & 0x7F) << 8) | (frame[vStart] & 0xFF);
                vStart++;
            }
            if (len < 0 || vStart + len > end) break;
            out.add(new Tlv(type, Arrays.copyOfRange(frame, vStart, vStart + len)));
            p = vStart + len;
        }
        return out;
    }

    public static boolean verifyCrc(byte[] frame) {
        if (frame == null || frame.length < 8) return false;
        int crc = crc16Xmodem(frame, frame.length - 2);
        int got = ((frame[frame.length - 2] & 0xFF) << 8) | (frame[frame.length - 1] & 0xFF);
        return crc == got;
    }

    public static int service(byte[] frame) {
        if (frame == null || frame.length < 6 || (frame[0] & 0xFF) != SOF) return -1;
        return frame[4] & 0xFF;
    }

    public static int command(byte[] frame) {
        if (frame == null || frame.length < 6 || (frame[0] & 0xFF) != SOF) return -1;
        return frame[5] & 0xFF;
    }

    public static boolean isRawImuPrefix(byte[] buf, int off) {
        return buf != null && off >= 0 && off + 4 <= buf.length
                && (buf[off] & 0xFF) == SVC_MBB
                && (buf[off + 1] & 0xFF) == CMD_IMU_DATA
                && (buf[off + 2] & 0xFF) == 0x01
                && (buf[off + 3] & 0xFF) == 0x04;
    }

    public static byte[] wrapRawPayload(byte[] rawPayload) {
        if (rawPayload == null || rawPayload.length < 2) return rawPayload;
        int cmd = rawPayload[1] & 0xFF;
        byte[] tlv = rawPayload.length > 2
                ? Arrays.copyOfRange(rawPayload, 2, rawPayload.length) : new byte[0];
        return buildFrame(cmd, tlv);
    }

    public static String hex(byte[] data) {
        if (data == null) return "";
        StringBuilder sb = new StringBuilder(data.length * 3);
        for (byte b : data) {
            if (sb.length() > 0) sb.append(' ');
            sb.append(String.format("%02X", b & 0xFF));
        }
        return sb.toString();
    }

    public static byte[] parseHex(String text) {
        if (text == null) return null;
        String s = text.replace("0x", "").replace("0X", "").replaceAll("[^0-9A-Fa-f]", "");
        if (s.isEmpty() || (s.length() & 1) != 0) return null;
        byte[] out = new byte[s.length() / 2];
        try {
            for (int i = 0; i < out.length; i++) {
                out[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
            }
        } catch (Throwable error) {
            return null;
        }
        return out;
    }

    /** 把一帧描述为 svc/cmd/TLV 列表（十六进制）。 */
    public static String describeFrame(byte[] frame) {
        if (frame == null) return "null";
        int svc = service(frame);
        int cmd = command(frame);
        StringBuilder sb = new StringBuilder();
        sb.append(String.format("len=%d svc=%02X cmd=%02X crc=%d",
                frame.length, svc, cmd, verifyCrc(frame) ? 1 : 0));
        for (Tlv t : parseTlv(frame)) {
            sb.append(String.format(" t%d(r%d)=%s", t.type, t.value.length, hex(t.value)));
        }
        return sb.toString();
    }

    /** 解析 2B 59 IMU 四元数；返回 {order, f0, f1, f2, f3}，非法返回 null。 */
    public static float[] parseImu(byte[] frame) {
        if (frame == null || service(frame) != SVC_MBB || command(frame) != CMD_IMU_DATA) {
            return null;
        }
        Float order = null;
        float[] q = null;
        for (Tlv t : parseTlv(frame)) {
            if (t.type == 1 && t.value.length >= 4) {
                order = (float) ByteBuffer.wrap(t.value, 0, 4)
                        .order(ByteOrder.LITTLE_ENDIAN).getInt();
            } else if (t.type == 2 && t.value.length >= 16) {
                ByteBuffer bb = ByteBuffer.wrap(t.value, 0, 16).order(ByteOrder.LITTLE_ENDIAN);
                q = new float[]{bb.getFloat(), bb.getFloat(), bb.getFloat(), bb.getFloat()};
            }
        }
        if (order == null || q == null) return null;
        return new float[]{order, q[0], q[1], q[2], q[3]};
    }

    /** 解析 2B 25 佩戴状态；返回 {hasLeft, leftWorn, hasRight, rightWorn}，非法返回 null。 */
    public static int[] parseWear(byte[] frame) {
        if (frame == null || service(frame) != SVC_MBB || command(frame) != CMD_WEAR_NOTIFY) {
            return null;
        }
        int hasLeft = 0, left = 0, hasRight = 0, right = 0;
        for (Tlv t : parseTlv(frame)) {
            if (t.type == 1 && t.value.length >= 1) {
                hasLeft = 1;
                left = t.value[0] > 0 ? 1 : 0;
            } else if (t.type == 2 && t.value.length >= 1) {
                hasRight = 1;
                right = t.value[0] > 0 ? 1 : 0;
            }
        }
        if (hasLeft == 0 && hasRight == 0) return null;
        return new int[]{hasLeft, left, hasRight, right};
    }

    /** 从任意 SPP 字节流中拆帧（兼容 5A 标准帧与裸 2B59 26B 帧），有状态、可跨 chunk。 */
    public static final class FrameSplitter {
        private byte[] buf = new byte[0];

        public synchronized List<byte[]> feed(byte[] chunk) {
            List<byte[]> out = new ArrayList<>();
            if (chunk == null || chunk.length == 0) return out;
            byte[] merged = new byte[buf.length + chunk.length];
            System.arraycopy(buf, 0, merged, 0, buf.length);
            System.arraycopy(chunk, 0, merged, buf.length, chunk.length);
            int i = 0;
            int len = merged.length;
            while (i < len) {
                if (i + 4 <= len && isRawImuPrefix(merged, i)) {
                    if (i + RAW_IMU_LEN > len) break;
                    byte[] raw = Arrays.copyOfRange(merged, i, i + RAW_IMU_LEN);
                    out.add(wrapRawPayload(raw));
                    i += RAW_IMU_LEN;
                    continue;
                }
                if (i + 3 >= len) break;
                if ((merged[i] & 0xFF) != SOF) {
                    i++;
                    continue;
                }
                int payloadLen = ((merged[i + 1] & 0xFF) << 8) | (merged[i + 2] & 0xFF);
                int total = payloadLen + 5;
                if (total < 8 || total > 8192) {
                    i++;
                    continue;
                }
                if (i + total > len) break;
                out.add(Arrays.copyOfRange(merged, i, i + total));
                i += total;
            }
            if (i >= len) {
                buf = new byte[0];
            } else if (i > 0) {
                buf = Arrays.copyOfRange(merged, i, len);
            } else {
                buf = merged;
            }
            if (buf.length > 16384) {
                buf = Arrays.copyOfRange(buf, buf.length - 4096, buf.length);
            }
            return out;
        }
    }
}