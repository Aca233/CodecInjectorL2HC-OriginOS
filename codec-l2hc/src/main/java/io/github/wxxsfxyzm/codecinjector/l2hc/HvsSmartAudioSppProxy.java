// 作者：极昼D
package io.github.wxxsfxyzm.codecinjector.l2hc;

import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.SystemClock;
import io.github.libxposed.api.XposedInterface;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.luckypray.dexkit.DexKitBridge;
import org.luckypray.dexkit.query.FindMethod;
import org.luckypray.dexkit.query.matchers.MethodMatcher;
import static io.github.wxxsfxyzm.codecinjector.l2hc.HuaweiSmartAudioBridge.*;

/**
 * 华为智慧音频进程内的无状态 SPP 代理（HVS-Q2 从 HuaweiSmartAudioBridge 拆出，极昼D）。
 *
 * <p>只负责 hook SPP 连接状态/收包、维护 RFCOMM 独占通道心跳、原样拆帧并转发给蓝牙进程；
 * 协议解析、Follow/recenter 决策与 epoch/txId 语义全部在蓝牙进程（HVS-Q1）。
 */
final class HvsSmartAudioSppProxy {
    // SPP 独占通道代理：SmartAudio 存在时由它独占 RFCOMM 1101（耳机侧只允许一条 SPP），
    // 蓝牙进程的 MBB 让出通道，IMU 指令/四元数经 SmartAudio 的 SPP 转发（极昼D）。
    private static volatile Object sppManager;
    private static volatile boolean sppReady;
    private static volatile Method sppConnectMethod;
    private static volatile Method sppSendMethod;
    private static volatile ExecutorService sppExecutor;
    private static final Object sppRxLock = new Object();
    private static byte[] sppRxBuf = new byte[0];
    private static volatile long sppConnectionEpoch;
    private static long sppForwardedFrames;
    private static long sppSentFrames;
    private static long sppLastRetryAt;
    private static volatile long sppLastStateAt;
    private static volatile int sppLastState = -1;
    private static volatile boolean sppHeartbeatStarted;
    private static volatile String sppDeviceMac;
    private static int sppRetryCount;
    private static long sppRetryDelayMs = 1500L;
    private static final int SPP_RETRY_MAX = 5;
    private static final long SPP_RETRY_MAX_DELAY_MS = 30000L;
    private static final long SPP_HEARTBEAT_PERIOD_MS = 5000L;

    private HvsSmartAudioSppProxy() {
    }

    

    static void installSppProxyHooks(XposedInterface xposed, DexKitBridge bridge, ClassLoader loader) {
        // SPPDevice.r0(int)：Data connection State => ready/broken(SPP)
        Method state = HvsSmartAudioReflect.single(bridge, MethodMatcher.create()
                .usingStrings("Data connection State => ready (SPP)")
                .returnType("void")
                .paramTypes("int"), loader, "spp_state_r0");
        // SPPDevice.p0(byte[])：SPP 收到的原始字节统一入口
        Method onData = HvsSmartAudioReflect.single(bridge, MethodMatcher.create()
                .usingStrings("dealWithData null == mChannel")
                .returnType("void")
                .paramTypes("byte[]"), loader, "spp_on_data_p0");
        // SPPDevice.k()：开启连接（日志里仅剩 UUID 未配置分支）
        Method connect = HvsSmartAudioReflect.single(bridge, MethodMatcher.create()
                .usingStrings("Please config UUID before connection")
                .returnType("boolean")
                .paramTypes(), loader, "spp_connect_k");
        sppConnectMethod = connect;
        Class<?> sppClass = state != null ? state.getDeclaringClass()
                : (connect != null ? connect.getDeclaringClass() : null);
        if (sppClass != null) {
            // b0(byte[])->boolean 最终调用 SppManager.A(byte[]) 写 OutputStream。
            Method send = HvsSmartAudioReflect.findMethodByParams(sppClass, boolean.class, byte[].class);
            if (send != null) {
                send.setAccessible(true);
                sppSendMethod = send;
            }
        }
        if (state != null) {
            xposed.hook(state).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        int value = Integer.parseInt(String.valueOf(chain.getArg(0)));
                        Object result = chain.proceed();
                        onSppStateChanged(chain.getThisObject(), value);
                        return result;
                    });
        }
        if (onData != null) {
            xposed.hook(onData).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object arg = chain.getArg(0);
                        if (arg instanceof byte[]) onSppRawData((byte[]) arg, chain.getThisObject());
                        return chain.proceed();
                    });
        }
        HuaweiSmartAudioBridge.log("stage=smart_audio_spp event=installed state=" + HvsSmartAudioReflect.describe(state)
                + " data=" + HvsSmartAudioReflect.describe(onData) + " connect=" + HvsSmartAudioReflect.describe(connect)
                + " send=" + HvsSmartAudioReflect.describe(sppSendMethod));
    }

    static void onSppStateChanged(Object manager, int state) {
        if (manager != null) {
            sppManager = manager;
            sppDeviceMac = macOf(manager);
        }
        sppLastState = state;
        sppLastStateAt = SystemClock.elapsedRealtime();
        boolean ready = state == 3;
        if (ready != sppReady) {
            sppReady = ready;
            if (ready) {
                sppConnectionEpoch++;
                synchronized (sppRxLock) {
                    sppRxBuf = new byte[0];
                }
                sppRetryCount = 0;
                sppRetryDelayMs = 1500L;
                HuaweiSmartAudioBridge.log("stage=smart_audio_spp event=ready epoch=" + sppConnectionEpoch
                        + " mac=" + sppDeviceMac);
            } else {
                synchronized (sppRxLock) {
                    sppRxBuf = new byte[0];
                }
                HuaweiSmartAudioBridge.log("stage=smart_audio_spp event=not_ready state=" + state
                        + " epoch=" + sppConnectionEpoch);
            }
            sendHeartbeat();
        }
    }

    static void sendHeartbeat() {
        Context context = HuaweiSmartAudioBridge.currentContext();
        if (context == null) return;
        try {
            Intent hb = new Intent(ACTION_SPP_HEARTBEAT)
                    .putExtra(EXTRA_SPP_READY, sppReady)
                    .putExtra(EXTRA_SPP_EPOCH, sppConnectionEpoch)
                    .putExtra(EXTRA_SPATIAL_MODE, spatialMode);
            if (sppDeviceMac != null) hb.putExtra(EXTRA_SPP_MAC, sppDeviceMac);
            HuaweiSmartAudioBridge.send(hb);
        } catch (Throwable error) {
            HuaweiSmartAudioBridge.log("stage=smart_audio_spp event=heartbeat_error error=" + error);
        }
    }

    /** HVS 开启或回退态下独立空间音频已开启时才需要占用/代理 SPP（极昼D）。 */
    private static boolean shouldRunSpp() {
        if (HuaweiSmartAudioBridge.hvsEnabled) return true;
        return HuaweiSmartAudioBridge.hvsFallbackIndependent
                && HuaweiSmartAudioBridge.spatialMode != 0;
    }

    static void onHvsStateChanged() {
        sppRetryCount = 0;
        sppRetryDelayMs = 1500L;
        if (shouldRunSpp() && HuaweiSmartAudioBridge.hvsTargetAddr != null) {
            if (hvsMacAllowed()) {
                sendHeartbeat();
                maybeRetrySpp();
            }
        }
    }

    static void startSppHeartbeat(Handler handler) {
        if (handler == null || sppHeartbeatStarted) return;
        sppHeartbeatStarted = true;
        handler.post(new Runnable() {
            @Override public void run() {
                if (shouldRunSpp()
                        && HuaweiSmartAudioBridge.hvsTargetAddr != null
                        && hvsMacAllowed()) {
                    sendHeartbeat();
                    maybeRetrySpp();
                }
                Handler h = mainHandler;
                if (h != null) h.postDelayed(this, SPP_HEARTBEAT_PERIOD_MS);
            }
        });
    }

    static void maybeRetrySpp() {
        if (sppReady) return;
        if (!shouldRunSpp() || HuaweiSmartAudioBridge.hvsTargetAddr == null) return;
        if (!hvsMacAllowed()) return;
        Object manager = sppManager;
        Method connect = sppConnectMethod;
        if (manager == null || connect == null) return;
        if (sppRetryCount >= SPP_RETRY_MAX) return;
        long now = SystemClock.elapsedRealtime();
        if (now - sppLastRetryAt < sppRetryDelayMs) return;
        // 正在连接中（state 1/2）时给状态机留 4 秒，避免不断重复创建。
        if (sppLastState > 0 && sppLastState != 3 && now - sppLastStateAt < 4000L) return;
        sppLastRetryAt = now;
        sppRetryCount++;
        sppRetryDelayMs = Math.min(SPP_RETRY_MAX_DELAY_MS, sppRetryDelayMs * 2L);
        try {
            connect.setAccessible(true);
            Object result = connect.invoke(manager);
            HuaweiSmartAudioBridge.log("stage=smart_audio_spp event=retry n=" + sppRetryCount
                    + " state=" + sppLastState + " result=" + result);
        } catch (Throwable error) {
            HuaweiSmartAudioBridge.log("stage=smart_audio_spp event=retry_error n=" + sppRetryCount
                    + " error=" + error);
        }
    }

    static void ensureSppExecutor() {
        if (sppExecutor != null) return;
        synchronized (HuaweiSmartAudioBridge.class) {
            if (sppExecutor == null) {
                sppExecutor = Executors.newSingleThreadExecutor(r -> {
                    Thread t = new Thread(r, "smartaudio-spp-proxy");
                    t.setDaemon(true);
                    return t;
                });
            }
        }
    }

    /**
     * HVS-Q1：SmartAudio 进程不再持有 HvsImuPolicy / Follow / 重试状态，
     * 只负责把蓝牙进程发来的帧写入独占的 SPP 通道并回传结果（极昼D）。
     */
    static void onSppTxRequest(Intent intent) {
        final long epoch = intent.getLongExtra(EXTRA_SPP_EPOCH, -1L);
        final long txId = intent.getLongExtra(EXTRA_SPP_TX_ID, -1L);
        final byte[] frame = intent.getByteArrayExtra(EXTRA_SPP_FRAME);
        if (frame == null || frame.length == 0) return;
        ensureSppExecutor();
        ExecutorService ex = sppExecutor;
        if (ex == null) {
            sendProxyTxResult(epoch, txId, false);
            return;
        }
        final long recvAt = SystemClock.elapsedRealtime();
        HuaweiSmartAudioBridge.log("stage=smart_audio_spp event=tx_request tx=" + txId + " len=" + frame.length);
        try {
            ex.execute(() -> {
                long beginAt = SystemClock.elapsedRealtime();
                HuaweiSmartAudioBridge.log("stage=smart_audio_spp event=tx_begin tx=" + txId
                        + " wait_ms=" + (beginAt - recvAt));
                Object manager = sppManager;
                Method sendMethod = sppSendMethod;
                boolean ok = false;
                if (sppReady && epoch == sppConnectionEpoch && hvsMacAllowed()
                        && manager != null && sendMethod != null) {
                    ok = invokeSppSend(manager, sendMethod, frame);
                } else {
                    HuaweiSmartAudioBridge.log("stage=smart_audio_spp event=proxy_tx_drop epoch=" + epoch
                            + " want=" + sppConnectionEpoch
                            + " ready=" + (sppReady ? 1 : 0));
                }
                HuaweiSmartAudioBridge.log("stage=smart_audio_spp event=tx_done tx=" + txId + " ok=" + ok
                        + " elapsed_ms=" + (SystemClock.elapsedRealtime() - beginAt));
                sendProxyTxResult(epoch, txId, ok);
            });
        } catch (Throwable error) {
            HuaweiSmartAudioBridge.log("stage=smart_audio_spp event=proxy_tx_submit_error error=" + error);
            sendProxyTxResult(epoch, txId, false);
        }
    }

    static void sendProxyTxResult(long epoch, long txId, boolean ok) {
        HuaweiSmartAudioBridge.send(new Intent(ACTION_SPP_TX_RESULT)
                .putExtra(EXTRA_SPP_EPOCH, epoch)
                .putExtra(EXTRA_SPP_TX_ID, txId)
                .putExtra(EXTRA_SPP_TX_OK, ok));
    }

    static boolean invokeSppSend(Object manager, Method sendMethod, byte[] frame) {
        long n = ++sppSentFrames;
        boolean logFrame = n <= 8 || n % 200 == 0;
        try {
            Object result = sendMethod.invoke(manager, (Object) frame);
            boolean ok = Boolean.TRUE.equals(result);
            if (logFrame) {
                HuaweiSmartAudioBridge.log("stage=smart_audio_spp event=tx ok=" + ok
                        + " n=" + n + " frame=" + L2hcMbbProtocol.hex(frame));
            }
            return ok;
        } catch (Throwable error) {
            if (logFrame) {
                HuaweiSmartAudioBridge.log("stage=smart_audio_spp event=tx_error n=" + n
                        + " error=" + error);
            }
            return false;
        }
    }

    /** 只做无状态拆帧并原样转发给蓝牙进程；协议解析与状态决策全部在蓝牙进程（极昼D）。 */
    static void onSppRawData(byte[] chunk, Object owner) {
        if (chunk == null || chunk.length == 0) return;
        if (owner != null) {
            String mac = macOf(owner);
            if (mac != null) sppDeviceMac = mac;
        }
        byte[][] frames;
        synchronized (sppRxLock) {
            byte[] merged = new byte[sppRxBuf.length + chunk.length];
            System.arraycopy(sppRxBuf, 0, merged, 0, sppRxBuf.length);
            System.arraycopy(chunk, 0, merged, sppRxBuf.length, chunk.length);
            sppRxBuf = merged;
            frames = splitMbbFramesLocked();
        }
        if (frames == null || frames.length == 0) return;
        long epoch = sppConnectionEpoch;
        Context context = HuaweiSmartAudioBridge.currentContext();
        if (context == null) return;
        for (byte[] frame : frames) {
            sppForwardedFrames++;
            if (sppForwardedFrames == 1 || sppForwardedFrames % 200 == 0) {
                HuaweiSmartAudioBridge.log("stage=smart_audio_spp event=rx_forward n=" + sppForwardedFrames
                        + " len=" + frame.length + " epoch=" + epoch);
            }
            Intent rx = new Intent(ACTION_SPP_RX)
                    .putExtra(EXTRA_SPP_EPOCH, epoch)
                    .putExtra(EXTRA_SPP_FRAME, frame);
            if (sppDeviceMac != null) rx.putExtra(EXTRA_SPP_MAC, sppDeviceMac);
            HuaweiSmartAudioBridge.send(rx);
        }
    }

    private static String macOf(Object manager) {
        if (manager == null) return null;
        try {
            Method r = HvsSmartAudioReflect.findMethodDeep(manager.getClass(), "r");
            if (r != null) {
                r.setAccessible(true);
                Object value = r.invoke(manager);
                String normalized = normalizeMac(value instanceof String ? (String) value : null);
                if (normalized != null) return normalized;
            }
        } catch (Throwable ignored) {
        }
        try {
            Method mac = HvsSmartAudioReflect.findMethodDeep(manager.getClass(), "getMac");
            if (mac != null) {
                mac.setAccessible(true);
                Object value = mac.invoke(manager);
                String normalized = normalizeMac(value instanceof String ? (String) value : null);
                if (normalized != null) return normalized;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static boolean hvsMacAllowed() {
        String mac = sppDeviceMac;
        if (mac == null) return false;
        return HuaweiSmartAudioBridge.isHvsTargetMac(mac);
    }

    static byte[][] splitMbbFramesLocked() {
        ArrayList<byte[]> out = new ArrayList<>();
        int i = 0;
        int len = sppRxBuf.length;
        while (i < len) {
            // 兼容 iConnect/Nearby 裸发的 2B 59 四元数包（无 5A 帧头，固定 26 字节），
            // 包成标准帧后交给蓝牙进程的 CRC/四元数路径。
            if (i + 4 <= len && L2hcMbbProtocol.isRawImuPrefix(sppRxBuf, i)) {
                if (i + L2hcMbbProtocol.RAW_IMU_LEN > len) break;
                byte[] raw = Arrays.copyOfRange(sppRxBuf, i, i + L2hcMbbProtocol.RAW_IMU_LEN);
                out.add(L2hcMbbProtocol.wrapRawPayload(raw));
                i += L2hcMbbProtocol.RAW_IMU_LEN;
                continue;
            }
            if (i + 3 >= len) break;
            if ((sppRxBuf[i] & 0xFF) != L2hcMbbProtocol.SOF) {
                i++;
                continue;
            }
            int payloadLen = ((sppRxBuf[i + 1] & 0xFF) << 8) | (sppRxBuf[i + 2] & 0xFF);
            int total = payloadLen + 5;
            if (total < 8 || total > 8192) {
                i++;
                continue;
            }
            if (i + total > len) break;
            out.add(Arrays.copyOfRange(sppRxBuf, i, i + total));
            i += total;
        }
        if (i > 0) {
            if (i >= len) {
                sppRxBuf = new byte[0];
            } else {
                sppRxBuf = Arrays.copyOfRange(sppRxBuf, i, len);
            }
        }
        if (sppRxBuf.length > 16384) {
            // 防御性保护：异常数据不要让缓冲无限增长。
            sppRxBuf = Arrays.copyOfRange(sppRxBuf, sppRxBuf.length - 4096, sppRxBuf.length);
        }
        return out.toArray(new byte[0][]);
    }
}
