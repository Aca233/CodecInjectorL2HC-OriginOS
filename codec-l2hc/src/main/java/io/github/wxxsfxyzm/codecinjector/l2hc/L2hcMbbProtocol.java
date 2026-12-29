// 作者：极昼D
package io.github.wxxsfxyzm.codecinjector.l2hc;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 华为 MBB over SPP 的最小协议编解码（极昼D）。
 *
 * <p>帧格式与 L2HC 项目 l2hc-mbb 中已验证的 FreeClip 2 通道一致：
 * <pre>
 * [SOF 0x5A][LEN hi][LEN lo][0x00][SVC][CMD][TLV...][CRC hi][CRC lo]
 * LEN = TLV 字节数 + 3（覆盖 0x00 + SVC + CMD + TLV）
 * CRC = CRC-16/XMODEM(SOF..TLV)，大端
 * </pre>
 *
 * <p>MSG 负载即从 AAM 反编译得到的 {@code {43, cmd, tlv...}} 中的 service=0x2B 部分；
 * 这里仅负责协议，不碰 Android API，方便离线单测。
 */
public final class L2hcMbbProtocol {
    public static final int SOF = 0x5A;
    public static final int SVC_MBB = 0x2B;

    public static final int CMD_WEAR_NOTIFY = 0x25;        // 2B 25 佩戴状态上报
    public static final int CMD_IMU_REPORT = 0x58;         // 2B 58 01 01 01/00 IMU 上报开关
    public static final int CMD_IMU_DATA = 0x59;           // 2B 59 TLV(order + quat) 耳机上报
    public static final int CMD_SPATIAL_QUERY = 0x5A;      // 2B 5A 01 00 空间能力/状态查询
    public static final int CMD_SPATIAL_STATUS = 0xA7;     // 2B A7 01 01 b (16 追加 OS 版本 TLV)
    public static final int CMD_ABILITY_QUERY = 0xB4;      // 2B B4 ... 独立空间音频 feature 控制

    public static final int INDEPENDENT_SPATIAL_FEATURE = 24; // 0x18

    private L2hcMbbProtocol() {
    }

    /** CRC-16/XMODEM：poly=0x1021, init=0x0000, 不反转，大端输出。 */
    public static int crc16Xmodem(byte[] data, int length) {
        int crc = 0;
        for (int i = 0; i < length; i++) {
            crc ^= (data[i] & 0xFF) << 8;
            for (int b = 0; b < 8; b++) {
                if ((crc & 0x8000) != 0) {
                    crc = ((crc << 1) ^ 0x1021) & 0xFFFF;
                } else {
                    crc = (crc << 1) & 0xFFFF;
                }
            }
        }
        return crc & 0xFFFF;
    }

    /** 组 MBB 帧（svc 固定 0x2B）。 */
    public static byte[] buildFrame(int cmd, byte[] tlv) {
        return buildFrame(SVC_MBB, cmd, tlv);
    }

    /** 组任意 service 的完整 SPP 帧；tlv 可为 null。 */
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

    /** 2B 58 01 01 01/00：开关耳机 IMU 四元数上报。 */
    public static byte[] imuReport(boolean on) {
        return buildFrame(CMD_IMU_REPORT, new byte[]{0x01, 0x01, (byte) (on ? 1 : 0)});
    }

    /**
     * 2B A7 01 01 &lt;state&gt; [02 01 major 03 01 minor]：空间状态同步。
     * includeOsVersion=true 对齐 16.0.11.331 的新格式；false 为 15/旧格式短帧。
     */
    public static byte[] spatialStatusSync(int state, boolean includeOsVersion,
                                            int osMajor, int osMinor) {
        byte[] base = new byte[]{0x01, 0x01, (byte) (state & 0xFF)};
        if (!includeOsVersion) return buildFrame(CMD_SPATIAL_STATUS, base);
        byte[] tlv = new byte[base.length + 6];
        System.arraycopy(base, 0, tlv, 0, base.length);
        tlv[base.length] = 0x02;
        tlv[base.length + 1] = 0x01;
        tlv[base.length + 2] = (byte) (osMajor & 0xFF);
        tlv[base.length + 3] = 0x03;
        tlv[base.length + 4] = 0x01;
        tlv[base.length + 5] = (byte) (osMinor & 0xFF);
        return buildFrame(CMD_SPATIAL_STATUS, tlv);
    }

    /** 2B 5A 01 00：查询空间能力/状态。 */
    public static byte[] spatialQuery() {
        return buildFrame(CMD_SPATIAL_QUERY, new byte[]{0x01, 0x00});
    }

    /** iConnect 裸 2B 59 01 04 上报包固定长度：2B 59 + TLV1(4B order) + TLV2(16B quat)。 */
    public static final int RAW_IMU_LEN = 26;

    /** 判断 off 处是否为 iConnect 风格裸 2B 59 01 04 上报前缀（无 5A 帧头）。 */
    public static boolean isRawImuPrefix(byte[] buf, int off) {
        return buf != null && off >= 0 && off + 4 <= buf.length
                && (buf[off] & 0xFF) == SVC_MBB
                && (buf[off + 1] & 0xFF) == CMD_IMU_DATA
                && (buf[off + 2] & 0xFF) == 0x01
                && (buf[off + 3] & 0xFF) == 0x04;
    }

    /** 把裸 payload（2B 59 TLV...）包装成标准 5A MBB 帧，复用现有 CRC/解析路径。 */
    public static byte[] wrapRawPayload(byte[] rawPayload) {
        if (rawPayload == null || rawPayload.length < 2) return rawPayload;
        int cmd = rawPayload[1] & 0xFF;
        byte[] tlv = rawPayload.length > 2
                ? Arrays.copyOfRange(rawPayload, 2, rawPayload.length) : new byte[0];
        return buildFrame(cmd, tlv);
    }


    /** 2B B4 16 01 00：查询独立空间音频（feature 24）能力。 */
    public static byte[] independentAbilityQuery() {
        return buildFrame(CMD_ABILITY_QUERY, new byte[]{0x16, 0x01, 0x00});
    }

    /** 2B B4 01 01 18 02 00 03 00：查询独立空间音频状态（24=0x18）。 */
    public static byte[] independentStatusQuery() {
        return buildFrame(CMD_ABILITY_QUERY, new byte[]{
                0x01, 0x01, (byte) INDEPENDENT_SPATIAL_FEATURE,
                0x02, 0x00, 0x03, 0x00
        });
    }

    /** 2B B4 01 01 18 02 01 &lt;mode&gt;：设置独立空间音频模式 0=关 1=跟随 2=固定。 */
    public static byte[] independentSetMode(int mode) {
        return buildFrame(CMD_ABILITY_QUERY, new byte[]{
                0x01, 0x01, (byte) INDEPENDENT_SPATIAL_FEATURE,
                0x02, 0x01, (byte) (mode & 0xFF)
        });
    }


    /** 2B B4 01 01 18 03 01 &lt;room&gt;：设置独立空间音频声场 0..3。 */
    public static byte[] independentSetRoom(int room) {
        return buildFrame(CMD_ABILITY_QUERY, new byte[]{
                0x01, 0x01, (byte) INDEPENDENT_SPATIAL_FEATURE,
                0x03, 0x01, (byte) (room & 0xFF)
        });
    }

    public static final class Tlv {
        public final int type;
        public final byte[] value;

        Tlv(int type, byte[] value) {
            this.type = type;
            this.value = value;
        }

        public int intValue() {
            return value.length > 0 ? (value[0] & 0xFF) : -1;
        }

        public int length() {
            return value.length;
        }
    }

    /** 解析完整帧（含 SOF）或裸 payload（SVC,CMD,TLV...）中的 TLV 列表。 */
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
        if (start >= end) return out;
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

    /** 2B 59 上报解析结果：order + 原始四个 LE float。 */
    public static final class ImuReport {
        public final int order;
        public final float f0;
        public final float f1;
        public final float f2;
        public final float f3;

        ImuReport(int order, float f0, float f1, float f2, float f3) {
            this.order = order;
            this.f0 = f0;
            this.f1 = f1;
            this.f2 = f2;
            this.f3 = f3;
        }

        /**
         * 映射到 HVS 的四元数 {w,x,y,z} = {f0, f2, -f3, -f1}（极昼D）。
         * 对齐官方 AAM16 SpatialAudioApi.c0；Mate80 Pro ODM 的 HVS 1.5 库
         * 需搭配同固件 ODM 6.3 配置（v6.4 云配置会让低头 f2>0 响度变大）。
         */
        public float[] toHvsQuaternion() {
            return new float[]{f0, f2, -f3, -f1};
        }

        public boolean isAbnormal() {
            return order == -1;
        }
    }

    /**
     * 解析 2B 59 帧：TLV type=1 len=4 为 LE int32 order；type=2 len=16 为 4 个 LE float。
     * 返回 null 表示不是合法 2B 59 或 TLV 不完整。
     */
    public static ImuReport parseImuReport(byte[] frame) {
        if (frame == null || service(frame) != SVC_MBB || command(frame) != CMD_IMU_DATA) {
            return null;
        }
        Integer order = null;
        float[] q = null;
        for (Tlv t : parseTlv(frame)) {
            if (t.type == 1 && t.value.length >= 4) {
                order = ByteBuffer.wrap(t.value, 0, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
            } else if (t.type == 2 && t.value.length >= 16) {
                ByteBuffer bb = ByteBuffer.wrap(t.value, 0, 16).order(ByteOrder.LITTLE_ENDIAN);
                q = new float[]{bb.getFloat(), bb.getFloat(), bb.getFloat(), bb.getFloat()};
            }
        }
        if (order == null || q == null) return null;
        return new ImuReport(order, q[0], q[1], q[2], q[3]);
    }

    /** 2B 25 佩戴状态上报：type1=左耳，type2=右耳，值 1 表示已佩戴（对齐 AAM16 mbb.l.C）。 */
    public static final class WearState {
        public final boolean leftWorn;
        public final boolean rightWorn;

        WearState(boolean leftWorn, boolean rightWorn) {
            this.leftWorn = leftWorn;
            this.rightWorn = rightWorn;
        }

        public boolean bothWorn() {
            return leftWorn && rightWorn;
        }
    }

    public static WearState parseWear(byte[] frame) {
        if (frame == null || service(frame) != SVC_MBB || command(frame) != CMD_WEAR_NOTIFY) {
            return null;
        }
        boolean left = false;
        boolean right = false;
        boolean hasLeft = false;
        boolean hasRight = false;
        for (Tlv t : parseTlv(frame)) {
            if (t.type == 1 && t.value.length >= 1) {
                left = t.value[0] > 0;
                hasLeft = true;
            } else if (t.type == 2 && t.value.length >= 1) {
                right = t.value[0] > 0;
                hasRight = true;
            }
        }
        if (!hasLeft && !hasRight) return null;
        return new WearState(left, right);
    }

    /** 2B A7 04 ...：耳机主动查询当前空间状态；AAM16 q.a 只回 A7 状态帧。 */
    public static boolean isSpatialQuery(byte[] frame) {
        return frame != null && frame.length >= 7
                && service(frame) == SVC_MBB
                && command(frame) == CMD_SPATIAL_STATUS
                && (frame[6] & 0xFF) == 0x04;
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

    /** 把一帧描述成日志字符串（svc/cmd/tlv）。 */
    public static String describeFrame(byte[] frame) {
        if (frame == null) return "null";
        int svc = service(frame);
        int cmd = command(frame);
        StringBuilder sb = new StringBuilder();
        sb.append(String.format("len=%d svc=%02X cmd=%02X", frame.length, svc, cmd));
        for (Tlv t : parseTlv(frame)) {
            sb.append(String.format(" t%d(r%d)=%s", t.type, t.value.length, hex(t.value)));
        }
        return sb.toString();
    }
}
