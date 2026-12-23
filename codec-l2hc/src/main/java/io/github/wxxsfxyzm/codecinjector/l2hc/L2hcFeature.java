// 作者：LostMyMind
package io.github.wxxsfxyzm.codecinjector.l2hc;

import android.Manifest;
import android.app.BroadcastOptions;
import android.bluetooth.BluetoothClass;
import android.bluetooth.BluetoothCodecConfig;
import android.bluetooth.BluetoothCodecStatus;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothProfile;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.util.Log;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModuleInterface;
import io.github.wxxsfxyzm.codecinjector.core.BluetoothHost;
import io.github.wxxsfxyzm.codecinjector.core.CodecFeature;
import io.github.wxxsfxyzm.codecinjector.core.CodecInfo;
import io.github.wxxsfxyzm.codecinjector.core.PortRuntime;

/**
 * 华为 L2HC：codec 本身是 native 的（codec 类型、Settings 里的 codec 列表和标签都来自
 * 核心层）。本 feature 在开发者选项里增加 L2HC 播放质量设置，并把选择传给 native
 * 编码器。不需要配套 App、头部追踪或按设备开关。
 */
public final class L2hcFeature implements CodecFeature {
    // 16 是空闲的 UNKNOWN 源槽；5 是 LC3，19=LHDC V5，20=MIHC，21..29 是 sink。
    // priority 必须与 native 侧注册槽位时用的值一致（l2hc_codec.cpp 的 1200000）：
    // 写成 CODEC_PRIORITY_HIGHEST 会让栈改走 offload 选择路径，vendor 编码器收不到
    // PCM，音频退化成普通 AAC。
    static final CodecInfo CODEC = new CodecInfo(16, 0x0000004c37027dffL, "L2HC", 1200000);
    // 2026-12-14 单变量开关：尊重耳机抢跑 SET_CONFIG 的结果，不再把非 L2HC 强切成 L2HC。
    // true（默认）= 强切关：耳机抢跑 AAC=用户关了 L2HC 开关=要 AAC；抢跑 L2HC=要 L2HC，均为预期。
    // false = 恢复旧强切基线（autoSelect conn+500 主动 setCodecConfigPreference），一键回退。
    // 只门控强切动作，不动采样率默认/纠偏、不动 priority。详见 docs/respect-peer-codec-decision.md。
    private static final boolean kRespectPeerCodec = true;
    // 2026-12-14 实验开关：false = 关闭采样率切换的 reconfig 自愈观察 + 物理重连兜底。
    // 用于验证零兜底下 48k↔96k 能否纯靠 ROM/栈自己 reconfig 成功。true 恢复现状。
    // 详见 docs/respect-peer-codec-decision.md §5.13。
    private static final boolean kRateSwitchReconnectOn = false;
    private static final String TAG = "CodecInjector";
    private static volatile int qualityMode;
    // ---- 高清空间音频 MBB/头追状态（极昼D） ----
    private static volatile boolean hvsEnabled;
    private static volatile int hvsMode = 2;
    private static volatile int hvsRoom;
    // HVS 目标设备（MAC）与在线标记：HVS 的 HID 守卫、A2DP 修复、Hiecho 场景和 MBB
    // 跟踪都只作用于目标设备，避免全局 HVS 状态误伤仅连接的 SSC / AAC-ELD 设备（极昼D）。
    private static volatile String hvsTargetAddr;
    private static volatile boolean hvsTargetConnected;
    // SmartAudio 侧传来的用户声场模式（0=FIDELITY/1=BOOK/2=MOVIE/3=MUSIC/4=LOWPOWER）与佩戴分组（0..4）。
    // 最终 HVS 配置索引 hvsRoom = hvsUserRoom + SCENE * hvsWearMode（极昼D）。
    private static volatile int hvsUserRoom;
    private static volatile int hvsWearMode = HvsRoomMapper.DEFAULT_WEAR;
    // true=用户通过 HVS_WEAR 显式指定；false=按连接设备名自动匹配 AAM 16 产品配置。
    private static volatile boolean hvsWearManual;
    // 华为智慧音频“音质偏好”开关：true=声音质量优先，false=连接质量优先。
    private static volatile boolean smartQualityPreferred = true;
    // SmartAudio 代理转发的 IMU 四元数计数（仅用于节流日志，极昼D）。
    private static long imuProxyCount;
    // 蓝牙进程内共享的 Prefs：码率与采样率偏好都从它恢复，也由它写回。
    private static volatile SharedPreferences prefs;
    // 原作者的 SSC/AELD feature 通过 Prefs 把各自的 per-codec 控制持久化在
    // device-protected 存储里，这样蓝牙进程重启不会丢掉用户选择。L2HC 的
    // 码率档位以前只在内存里，每次 registerQuality() 都回退到 0，
    // 导致进程被杀后开发者选项里的开关看起来失效。这里用同样的机制；
    // 依旧不依赖 Settings.Global，也不重协商 codec。
    private static final String PREFS_NAME = "codecinjector_l2hc";
    private static final String PREFS_FORMER = "l2hc_port";
    private static final String PREF_QUALITY = "quality_mode";
    private static final String PREF_SMART_QUALITY_PREF = "smart_quality_preferred";
    private static final String PREF_HVS_ENABLED = "hvs_enabled";
    private static final String PREF_HVS_MODE = "hvs_mode";
    private static final String PREF_HVS_ROOM = "hvs_room";
    private static final String PREF_HVS_USER_ROOM = "hvs_user_room";
    private static final String PREF_HVS_WEAR_MODE = "hvs_wear_mode";
    private static final String PREF_HVS_WEAR_MANUAL = "hvs_wear_manual";
    private static final String PREF_HVS_TARGET_ADDR = "hvs_target_addr";
    // 档位扩展到 0..4 后的一次性迁移标记。旧语义 1=640/2=320/3=192，
    // 新语义 1=960/2=640/3=320/4=192；迁移把老值 +1，保住用户原来的固定 640。
    private static final String PREF_QUALITY_MIGRATED = "quality_v2_migrated";
    // 采样率偏好（Hz）：框架无显式请求时使用。0=未设置（首次连接按耳机声明的
    // 最高档初始化）；44100/48000/88200/96000=用户在开发者选项选过，跨重连沿用。
    // 开发者选项的下拉是主控制：栈把选择写进 codec 对象，native 读取它；本偏好
    // 是跨重连的持久化兜底（仿原作者 SSC UHQ hook）。
    private static final String PREF_RATE_HZ = "rate_hz";
    // 开启高清空间音频前的采样率偏好：HVS 1.5 固定 48 kHz，开启时暂存并切 48k，
    // 关闭空间音频时恢复，避免永久覆盖用户的 96k 选择（极昼D）。
    private static final String PREF_RATE_BEFORE_HVS = "rate_hz_before_hvs";
    // 旧 boolean 偏好（rate_96k），仅用于一次性迁移到 PREF_RATE_HZ。
    private static final String PREF_RATE_96K_LEGACY = "rate_96k";
    // 内存缓存：SharedPreferences.apply() 是异步落盘，写入后紧接着的 codec
    // callback / trySelect 可能读到旧值，把用户刚选的档又写回去（21:02 实测
    // 选48k→偏好被污染回96k）。volatile 缓存让写入对同进程其它 listener 立即可见。
    private static volatile int rateHzCache = -1;  // -1=尚未初始化
    // 质量档位的语义也变了：不再是固定的 960/640/320/192，而是*协商到的码率掩码里
    // 的第 N 档*。这副耳机只通告 {144,192,320}，所以旧档位 2（640 kbps）在新语义下
    // 会变成「第二档 = 192 kbps」，凭空掉一档。一次性重置为自适应（0）：自适应从
    // 掩码里的最高档起步，也就是这副耳机的 320 kbps。
    private static final String PREF_QUALITY_TIER_RESET = "quality_tier_reset";
    // 采样率纠偏节流：per-device 冷却时间戳 + 每次连接的最大尝试次数。
    // 耳机长时间断开后 ROM 常以默认 48k 建链（栈无显式请求），偏好却是 96k。
    // 主动写 96k preference 触发重协商把它拉回来；节流避免顽固回落时反复重协商。
    private static final Map<String, Long> rateCorrectAt = new ConcurrentHashMap<>();
    private static final Map<String, Integer> rateCorrectTries = new ConcurrentHashMap<>();
    // 运行时采样率切换重协商：记住每个设备上次协商到的 L2HC 采样率。
    // 只有"已建立基线 + 采样率真的变了"才动作，冷连接第一次看到的不算，
    // 避免把正常建链误判成切换。重协商后设置冷却，防止 preference→codec_cb
    // 再触发自己形成循环。
    private static final Map<String, Integer> lastSeenRate = new ConcurrentHashMap<>();
    private static final Map<String, Long> rateRenegoAt = new ConcurrentHashMap<>();
    // 重连后的静默期：这段时间内 codec callback 的采样率变化不触发再次重连，
    // 只把基线同步到实际协商值，避免重连过程中的瞬态造成震荡。
    private static final Map<String, Long> reconnectQuietUntil = new ConcurrentHashMap<>();
    private static final long RATE_RENEGO_COOLDOWN_MS = 4000L;
    private static final long RECONNECT_QUIET_MS = 3000L;
    // reconfig 优先：显式切采样率后先给协议栈一段自愈窗口，poll 帧输出是否恢复。
    // 实测 reconfig+session_restart 约 0.8s 恢复且切换成功，比物理重连（2-3s）更快。
    // 只有窗口内帧一直停滞（ROM 停了 PCM 线程没恢复）才降级物理重连。
    private static final long RECONFIG_OBSERVE_MS = 1800L;   // 观察窗口总长
    private static final long RECONFIG_POLL_MS = 150L;       // 轮询间隔
    private static final int RECONFIG_FRAME_ALIVE_MS = 120;  // 距上帧 <=120ms 视为在出帧
    // 正在观察 reconfig 是否自愈的设备（避免重复投递观察任务）。
    private static final java.util.Set<String> reconfigObserving =
            ConcurrentHashMap.newKeySet();
    // HVS 强制从 AAC 切 L2HC 时不能原地 reconfig：小米 APM 的 handleDeviceConfigChange
    // 对自定义 L2HC 格式返回 -38，会把 A2DP 输出设备从音频策略移除（连了耳机却从扬声器出声）。
    // 改为断开 A2DP → 断开期间写入 L2HC preference → 重新建立 A2DP，让 L2HC 在初始协商生效。
    private static final java.util.Set<String> hvsRepairPending =
            ConcurrentHashMap.newKeySet();
    private static final Map<String, Long> hvsRepairAt = new ConcurrentHashMap<>();
    private static final Map<String, BluetoothCodecConfig> hvsRepairConfig =
            new ConcurrentHashMap<>();
    private static final long HVS_REPAIR_COOLDOWN_MS = 15000L;

    @Override public CodecInfo codec() {
        return CODEC;
    }

    @Override public void onSettings(XposedInterface xposed, ClassLoader loader) {
        try {
            L2hcSettingsQualityBridge.install(xposed, loader);
        } catch (Throwable error) {
            Log.e("CodecInjectorSettings", "stage=l2hc_settings_quality error=" + error);
        }
    }

    /** 华为智慧音频 App：跨版本 DexKit hook + 与蓝牙进程的联动（极昼D）。 */
    @Override public void onPackage(XposedInterface xposed,
                                   XposedModuleInterface.PackageReadyParam param) {
        if (!HuaweiSmartAudioBridge.PACKAGE.equals(param.getPackageName())) return;
        try {
            HuaweiSmartAudioBridge.install(xposed, param.getApplicationInfo().sourceDir,
                    param.getClassLoader());
        } catch (Throwable error) {
            Log.e(TAG, "stage=smart_audio event=install_error error=" + error);
        }
    }

    private static void log(String message) {
        Log.w(TAG, message);
    }

    /**
     * 防止调试广播 SELECT_CODEC 触发 ROM 的原地重协商陷阱：当前连接上任何
     * setCodecConfigPreference 都可能走 reconfig→SUSPEND，而本 ROM 不恢复 PCM
     * 采集线程，直接变成“播放中但无声”。HVS 开启时 L2HC 连接不允许被切走，
     * 当前已是指定 codec 时也直接跳过（重复下发同样会触发 reconfig）。
     */
    @Override public boolean vetoDebugCodecSelect(BluetoothHost host, int index) {
        try {
            BluetoothDevice device = host.activeDevice();
            if (device == null) return false;
            BluetoothCodecStatus status = host.codecStatus(device);
            BluetoothCodecConfig current = status != null ? status.getCodecConfig() : null;
            if (current == null) return false;
            if (current.getCodecType() == index) {
                log("stage=codec_select veto=1 reason=same_codec index=" + index);
                return true;
            }
            if (hvsEnabled && CODEC.matches(current)) {
                log("stage=codec_select veto=1 reason=hvs_needs_l2hc index=" + index);
                return true;
            }
        } catch (Throwable error) {
            log("stage=codec_select veto_check_error=" + error.getClass().getSimpleName());
        }
        return false;
    }

    @Override public void onBluetooth(BluetoothHost host) {
        registerHvsControls(host);
        registerQuality(host);
        registerSmartAudioBridge(host);
        registerHvsHidGuard(host);
        // 最小改动：每次连接确定性地选中 L2HC。ROM 通常会自己选它（优先级最高），
        // 但 Echo1 时序可能抖动，导致对方只提供 AAC（selectable= AAC）。
        // auto_select 是安全兜底：只在 L2HC 已在 selectable 列表里时才动作，
        // 且使用标准的 preference API。重要：绝不要重新启用 L2hcOutputFix ——
        // 它的重连会拆掉健康的 AVDTP 链路，已被证实是 CID 0x0001 / 回落到 AAC
        // 的元凶。
        //
        // 「选中 L2HC」写框架层偏好（与 main 一致），让 MIUI 设置显示 L2HC。
        // 写偏好必须用 BluetoothHost.codecConfig()：补齐 codecType、priority 用
        // 槽位值 1200000，否则 MIUI 认不出 codec / 栈走 offload，会外放或退化 AAC。
        registerAutoSelect(host);
        if (kRateSwitchReconnectOn) registerRateSwitchReconnect(host);
    }

    /**
     * 运行时切采样率（开发者选项 48k↔96k）会让 framework 下发
     * setCodecConfigPreference → 栈 reconfig(suspend=true)，本 ROM 的 reconfig
     * 完成后只 "update codec to audio HAL" 不恢复 PCM 采集线程 → 无声。
     * 已实测：在当前连接上重协商 codec preference 会再次触发同一 reconfig，
     * 同样无声，此路不通。唯一能绕开的是物理断开再回连——让目标采样率在
     * 新连接的初始协商阶段生效，根本不进入 reconfig 路径。
     *
     * 严格门控（避免误杀 / 震荡 / 干扰自动选码）：
     *  - 事件设备必须是当前 active device，且当前 codec 必须是我方 L2HC；
     *    多设备连接时其它设备的任何 codec 事件都不触发（只断触发的这一台）；
     *  - 只认用户显式速率请求（native kUser+8：2=48k / 8=96k）且协商采样率
     *    真的变了；排除纠偏 / ROM 默认回落；
     *  - 单次触发：置 pending 后立刻从基线移除 + 冷却，callback 风暴不再进入；
     *  - 断连由连接状态机驱动回连，不在 codec 回调里同步操作；
     *  - 不触碰 registerAutoSelect 的任何逻辑，重连后自动选码照常运行。
     */
    private static void registerRateSwitchReconnect(BluetoothHost host) {
        // 正在等待回连的设备地址（断连后用它精确回连，绝不误伤其它设备）。
        final java.util.Set<String> pendingReconnect = ConcurrentHashMap.newKeySet();
        log("stage=l2hc_rate_switch_reconn a2dp=" + host.describeA2dpMethods());

        host.addCodecListener((device, status) -> {
            if (device == null || status == null) return;
            BluetoothCodecConfig current = status.getCodecConfig();
            if (current == null || !CODEC.matches(current)) return;
            final String addr = device.getAddress();
            if (pendingReconnect.contains(addr)) return;

            // 必须是当前 active 的 L2HC 设备：多设备时其它耳机切码率/采样率
            // 一律不触发，也绝不会去断其它设备。
            BluetoothDevice active = null;
            try { active = host.activeDevice(); } catch (Throwable ignored) {}
            if (active == null || !addr.equals(active.getAddress())) return;

            int rate = current.getSampleRate();
            Integer prev = lastSeenRate.get(addr);
            if (prev == null) {
                lastSeenRate.put(addr, rate);
                log("stage=l2hc_rate baseline addr=" + addr + " rate=" + rate);
                return;
            }
            if (prev == rate) return;
            long now = System.currentTimeMillis();
            // 只认用户显式速率请求，排除纠偏 / 默认回落。
            int request = L2hcNative.nativeLastRateRequest();
            boolean explicit = request == 2 || request == 8;
            Long quiet = reconnectQuietUntil.get(addr);
            if (quiet != null && now < quiet && !explicit) {
                // 重连静默期 + 无显式请求 = 重连瞬态，只同步基线不动作。
                // 但有显式请求时说明是用户在静默期内真实又切了一次，必须处理，
                // 否则那次 reconfig 会无声（17:04:48 失败）。
                lastSeenRate.put(addr, rate);
                log("stage=l2hc_rate reconnect_quiet addr=" + addr + " rate=" + rate);
                return;
            }
            lastSeenRate.put(addr, rate);  // 更新基线到新值

            Long last = rateRenegoAt.get(addr);
            // 冷却只对非显式请求生效；用户主动切换（explicit）必须每次都处理，
            // 否则快速连切时后一次被冷却吞掉 → reconfig 无声。
            if (!explicit && last != null && now - last < RATE_RENEGO_COOLDOWN_MS) {
                log("stage=l2hc_rate switch_cooldown addr=" + addr + " rate=" + rate
                        + " request=" + request);
                return;
            }
            if (!explicit) {
                log("stage=l2hc_rate switch_ignore_no_request addr=" + addr
                        + " rate=" + rate + " request=" + request);
                return;
            }
            // 先把偏好同步到用户刚选的速率：无论走 reconfig 自愈还是物理重连，
            // 都要让 native/autoSelect 按用户刚选的速率建链。
            // 关键：用本次协商到的实际 rate（current.getSampleRate），不用
            // nativeLastRateRequest —— 后者是上次协商留下的旧值，切 48k 时它还
            // 停在上一次的 8(96k)，会把用户刚选的 48k 偏好污染回 96k。
            // request 只用于确认"是用户主动切"（explicit），不用于取值。
            int wantHz = highestRateHz(rate);
            if (wantHz == 0) wantHz = rateHzFromRequest(request);  // 兜底
            setRatePreference(wantHz);
            log("stage=l2hc_rate switch_pref_updated addr=" + addr + " hz=" + wantHz
                    + " rate=0x" + Integer.toHexString(rate) + " req=" + request);

            rateRenegoAt.put(addr, now);
            if (!reconfigObserving.add(addr)) return;  // 已在观察窗口内
            log("stage=l2hc_rate switch_observe_start addr=" + addr + " from=" + prev
                    + " to=" + rate + " request=" + request);
            final BluetoothDevice target = device;

            // reconfig 优先：poll 帧输出。只要验收窗口内出现持续出帧，就判定
            // reconfig 自愈成功，跳过物理重连（更快、无断连感）。只有帧一直停滞
            // 才降级到物理断连重连这条更慢但更彻底的兜底路径。
            final long[] aliveStreak = {0};
            final int[] polls = {0};
            final int maxPolls = (int) (RECONFIG_OBSERVE_MS / RECONFIG_POLL_MS);
            Runnable observe = new Runnable() {
                @Override public void run() {
                    if (!reconfigObserving.contains(addr)) return;  // 已被其它路径清理
                    int since = 0;
                    try { since = L2hcNative.nativeMsSinceLastFrame(); }
                    catch (Throwable ignored) { since = 0x7fffffff; }
                    // 设备可能已断开：这时未曾出帧，交给连接监听处理，不再观察。
                    if (since <= RECONFIG_FRAME_ALIVE_MS) {
                        aliveStreak[0]++;
                    } else {
                        aliveStreak[0] = 0;
                    }
                    polls[0]++;
                    // 连续若干次都在出帧 → reconfig 自愈成功。
                    if (aliveStreak[0] >= 3) {
                        reconfigObserving.remove(addr);
                        reconnectQuietUntil.put(addr,
                                System.currentTimeMillis() + RECONNECT_QUIET_MS);
                        log("stage=l2hc_rate switch_reconfig_ok addr=" + addr
                                + " polls=" + polls[0] + " skip_physical_reconnect=1");
                        return;
                    }
                    if (polls[0] >= maxPolls) {
                        // 超时仍无帧 → 帧停滞，降级物理重连。
                        reconfigObserving.remove(addr);
                        log("stage=l2hc_rate switch_reconfig_stalled addr=" + addr
                                + " polls=" + polls[0] + " last_frame_age_ms=" + since
                                + " fallback=physical_reconnect");
                        pendingReconnect.add(addr);
                        try {
                            host.disconnectA2dp(target);
                            log("stage=l2hc_rate reconnect_disconnect_sent addr=" + addr);
                        } catch (Throwable error) {
                            // 断连失败：清 pending，回退到不动作，绝不重试造成震荡。
                            pendingReconnect.remove(addr);
                            log("stage=l2hc_rate reconnect_disconnect_error=" + error);
                        }
                        return;
                    }
                    host.handler.postDelayed(this, RECONFIG_POLL_MS);
                }
            };
            host.handler.postDelayed(observe, RECONFIG_POLL_MS);
        });

        host.addConnectionListener((device, state) -> {
            if (device == null) return;
            final String addr = device.getAddress();
            if (state == BluetoothProfile.STATE_DISCONNECTED) {
                // 断连后清基线：重连后重建，避免把连接瞬态当切换。
                // 注意不清 rateRenegoAt（冷却），避免重连瞬态立刻二次触发。
                lastSeenRate.remove(addr);
                // 观察窗口内设备断开：清掉观察标记，避免残留挡住下次切换。
                reconfigObserving.remove(addr);
                if (pendingReconnect.contains(addr)) {
                    log("stage=l2hc_rate reconnect_disconnected addr=" + addr);
                    // 延迟回连，给栈一点时间完成断开清理。
                    host.handler.postDelayed(() -> {
                        try {
                            // 用目标速率预设基线：重连后 codec callback 可能迟到，
                            // 若等它来记基线，用户在 callback 前再切采样率就会被
                            // 当成冷连接而漏掉。目标速率 = 断连时已写入的偏好。
                            int prefHz = savedRateHz();
                            int targetRate = sampleRateBit(prefHz);
                            lastSeenRate.put(addr, targetRate);
                            reconnectQuietUntil.put(addr,
                                    System.currentTimeMillis() + RECONNECT_QUIET_MS);
                            log("stage=l2hc_rate reconnect_baseline_set addr=" + addr
                                    + " rate=" + targetRate);
                            host.connectA2dp(device);
                            log("stage=l2hc_rate reconnect_connect_sent addr=" + addr);
                        } catch (Throwable error) {
                            log("stage=l2hc_rate reconnect_connect_error=" + error);
                        } finally {
                            pendingReconnect.remove(addr);
                        }
                    }, 800);
                }
                return;
            }
            if (state != BluetoothProfile.STATE_CONNECTED) return;
            // 冷连接后 codec 协商稳定（Echo1 需几百毫秒）再预设基线。
            // 否则"开机后第一次切采样率"会和基线建立撞车：切换值被当成基线
            // 吞掉，检测不到变化 → 不重连 → 无声（17:00:12 第一次异常）。
            // 只在 L2HC 已成为 current codec 时记，避免记到 AAC 的速率。
            host.handler.postDelayed(() -> {
                try {
                    BluetoothCodecStatus st = host.codecStatus(device);
                    BluetoothCodecConfig cfg = st == null ? null : st.getCodecConfig();
                    if (cfg == null || !CODEC.matches(cfg)) return;
                    if (lastSeenRate.containsKey(addr)) return;  // 已有基线不覆盖
                    int r = cfg.getSampleRate();
                    lastSeenRate.put(addr, r);
                    log("stage=l2hc_rate conn_baseline_set addr=" + addr + " rate=" + r);
                } catch (Throwable ignored) {}
            }, 2000);
        });
        log("stage=l2hc_rate_switch_reconn installed=1");
    }

    /**
     * 每次连接后确定性地选中 L2HC，作为 Echo1 时序抖动的兜底。使用标准
     * setCodecConfigPreference API，且只在 L2HC 已经可选时才动作，所以对方从不提供
     * L2HC 时它是空操作。不重连：重连已被证实会破坏 AVDTP 链路。
     *
     * 需要两个触发器，因为冷启动是一场竞态：ROM 在 Connecting 那一刻选中 AAC，
     * 那时 selectable 只有 AAC；L2HC 要到几百毫秒后 Echo1 交换完成才出现。
     * (1) codec-status 回调对每次协商更新立即反应。
     * (2) 连接时的兜底在 CONNECTED 后主动重查几次 codecStatus，这样即使
     *     之后没有回调，迟到的 L2HC 能力也不会被漏掉。每次检查都重新读取
     *     *实时*状态，而不是信任可能过期的回调快照。
     *     每设备短冷却避免回调风暴形成循环。
     *
     */
    private static void registerAutoSelect(BluetoothHost host) {
        Map<String, Long> lastSelect = new ConcurrentHashMap<>();
        int[] checks = {0};

        // trySelect 重新读取实时状态，因此两个触发器都能安全地调用它。
        class Selector {
            void trySelect(BluetoothDevice device, String reason) {
                if (device == null) return;
                try {
                    BluetoothCodecStatus status = host.codecStatus(device);
                    if (status == null) return;
                    final boolean sel = isSelectable(status, CODEC);
                    final boolean cur = isCurrentCodec(status, CODEC);
                    if (checks[0]++ < 80)
                        log("stage=l2hc_autosel_check reason=" + reason + " sel=" + sel
                                + " cur=" + cur + " addr=" + device.getAddress());
                    // 栈还没准备好（L2HC 不可选 / 强制 SBC 还在）时不动作。
                    if (!sel || !hasMandatory(status)) return;
                    int prefHz = savedRateHz();
                    final boolean firstTime = prefHz == 0;
                    if (firstTime) {
                        // 首次无用户偏好：按耳机声明的最高档设默认并持久化，
                        // 之后一直用这个值（用户改过偏好后 savedRateHz 非 0）。
                        int peerMax = peerMaxRateHz(status);
                        int defaultHz = peerMax != 0 ? peerMax : 48000;  // 兜底 48k
                        setRatePreference(defaultHz);
                        log("stage=l2hc_rate first_default addr=" + device.getAddress()
                                + " hz=" + defaultHz + " peer_max=" + peerMax);
                    }
                    final String addr = device.getAddress();
                    final long now = System.currentTimeMillis();
                    final Long prev = lastSelect.get(addr);
                    if (prev != null && now - prev < 1500L) return;
                    lastSelect.put(addr, now);
                    final BluetoothCodecStatus live = status;
                    host.handler.post(() -> {
                        try {
                            if (!cur && !kRespectPeerCodec) {
                                // 旧强切基线（kRespectPeerCodec=false）：主动把 L2HC 选为 current codec。
                                // 采样率完全交给 switch/纠偏/首次默认，避免与用户切换竞态——
                                // autoSelect 写采样率曾导致切48k被写回96k（21:13 实测）。
                                // 按 AOSP 恒写框架偏好让 MIUI 显示 L2HC，采样率用偏好值。
                                int selectedBit = sampleRateBit(savedRateHz());
                                BluetoothCodecConfig selected = null;
                                for (BluetoothCodecConfig candidate : live.getCodecsSelectableCapabilities()) {
                                    if (CODEC.matches(candidate)) { selected = candidate; break; }
                                }
                                if (selected != null) host.setCodecConfigPreference(device,
                                        BluetoothHost.codecConfig(selected, selectedBit));
                                else host.selectCodec(device, CODEC.index);
                                log("stage=l2hc_auto_select addr=" + addr
                                        + " index=" + CODEC.index + " reason=" + reason
                                        + " select_codec_only=1");
                            } else if (!cur && kRespectPeerCodec) {
                                if (hvsEnabled && isHvsTargetDevice(device)) {
                                    // 高清空间音频依赖 L2HC；但 MIUI 上 AAC→L2HC 原地 reconfig
                                    // 注意：只对 HVS 目标设备做干净重连修复，HVS 开启时若当前
                                    // 连接的是 SSC / AAC-ELD 等其他设备，仍走尊重耳机协商的分支，
                                    // 避免误断非目标设备的 A2DP（极昼D）。
                                    if (hvsTargetAddr == null) {
                                        rememberHvsTarget(device, "auto_repair");
                                    }
                                    // 会触发 APM handleDeviceConfigChange -38，导致 A2DP 被移出
                                    // 音频策略、声音回落到扬声器。改为 A2DP 干净重连，让 L2HC
                                    // 在初始建链协商阶段生效（极昼D）。
                                    long nowUp = android.os.SystemClock.uptimeMillis();
                                    Long lastRepair = hvsRepairAt.get(addr);
                                    if (lastRepair != null
                                            && nowUp - lastRepair < HVS_REPAIR_COOLDOWN_MS) {
                                        log("stage=l2hc_auto_select addr=" + addr
                                                + " index=" + CODEC.index + " reason=" + reason
                                                + " hvs_repair_skip_recent=1");
                                        return;
                                    }
                                    BluetoothCodecConfig repairCfg = null;
                                    for (BluetoothCodecConfig candidate
                                            : live.getCodecsSelectableCapabilities()) {
                                        if (CODEC.matches(candidate)) {
                                            repairCfg = BluetoothHost.codecConfig(candidate,
                                                    sampleRateBit(savedRateHz()));
                                            break;
                                        }
                                    }
                                    hvsRepairAt.put(addr, nowUp);
                                    if (repairCfg != null) hvsRepairConfig.put(addr, repairCfg);
                                    hvsRepairPending.add(addr);
                                    log("stage=l2hc_auto_select addr=" + addr
                                            + " index=" + CODEC.index + " reason=" + reason
                                            + " hvs_reconnect_repair=1");
                                    try {
                                        host.disconnectA2dp(device);
                                        log("stage=l2hc_auto_select repair_disconnect_sent addr="
                                                + addr);
                                    } catch (Throwable error) {
                                        hvsRepairPending.remove(addr);
                                        hvsRepairConfig.remove(addr);
                                        hvsRepairAt.remove(addr);
                                        log("stage=l2hc_auto_select repair_disconnect_error="
                                                + error);
                                    }
                                    return;
                                } else {
                                    // 尊重耳机抢跑结果：当前非 L2HC（用户关了 L2HC 开关），不强切。
                                    // 记一条与强切打点同格式的日志，便于回放脚本区分"本可强切但被尊重跳过"。
                                    log("stage=l2hc_auto_select addr=" + addr
                                            + " index=" + CODEC.index + " reason=" + reason
                                            + " respect_peer=1");
                                }
                            }
                            // cur=true（已是 L2HC）：采样率不归 autoSelect 管，直接返回。
                            // 采样率不符由 registerQuality 的纠偏逻辑处理，它有完整的
                            // 节流/防震荡门控，且不与用户切换的 codec callback 抢写。
                        } catch (Throwable error) {
                            log("stage=l2hc_auto_select error=" + error);
                        }
                    });
                } catch (Throwable error) {
                    log("stage=l2hc_autosel_error reason=" + reason + " error=" + error);
                }
            }
        }
        final Selector selector = new Selector();

        // (1) 对任何 codec 配置变化立即反应。
        host.addCodecListener((device, status) -> {
            if (status == null) return;
            selector.trySelect(device, "codec_cb");
        });

        // (2) 冷启动兜底：CONNECTED 后 Echo1 需要几百毫秒才能让
        //     耳机上报 L2HC。轮询几次，确保迟到的能力一定被处理。
        host.addConnectionListener((device, state) -> {
            if (device == null) return;
            if (state == BluetoothProfile.STATE_DISCONNECTED) {
                // 新连接重新给采样率纠偏机会（每连接最多 3 次）。
                final String addr = device.getAddress();
                rateCorrectTries.remove(addr);
                rateCorrectAt.remove(addr);
                if (hvsRepairPending.remove(addr)) {
                    log("stage=l2hc_auto_select repair_disconnected addr=" + addr);
                    host.handler.postDelayed(() -> {
                        final BluetoothCodecConfig cfg = hvsRepairConfig.remove(addr);
                        if (cfg != null) {
                            try {
                                // 断开状态下写入 L2HC preference，下一次建链直接协商 L2HC，
                                // 不再触发运行中 AAC→L2HC 的 APM 动态改配路径。
                                host.setCodecConfigPreference(device, cfg);
                                log("stage=l2hc_auto_select repair_pref_set addr=" + addr);
                            } catch (Throwable error) {
                                log("stage=l2hc_auto_select repair_pref_error=" + error);
                            }
                        }
                        try {
                            host.connectA2dp(device);
                            log("stage=l2hc_auto_select repair_connect_sent addr=" + addr);
                        } catch (Throwable error) {
                            log("stage=l2hc_auto_select repair_connect_error=" + error);
                        }
                    }, 800);
                }
                return;
            }
            if (state != BluetoothProfile.STATE_CONNECTED) return;
            for (final int delay : new int[]{500, 1500, 3500, 6500}) {
                host.handler.postDelayed(
                        () -> selector.trySelect(device, "conn+" + delay), delay);
            }
        });
        log("stage=l2hc_auto_select installed=1 respect_peer=" + kRespectPeerCodec);
    }

    private static boolean isCurrentCodec(BluetoothCodecStatus status, CodecInfo codec) {
        try {
            BluetoothCodecConfig current = status.getCodecConfig();
            return current != null && codec.matches(current);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean isSelectable(BluetoothCodecStatus status, CodecInfo codec) {
        for (BluetoothCodecConfig candidate : status.getCodecsSelectableCapabilities()) {
            if (codec.matches(candidate)) return true;
        }
        return false;
    }

    /** 在强制的 SBC codec 变为可选之前，栈会拒绝 preference。 */
    private static boolean hasMandatory(BluetoothCodecStatus status) {
        for (BluetoothCodecConfig candidate : status.getCodecsSelectableCapabilities()) {
            if (candidate.getCodecType() == BluetoothCodecConfig.SOURCE_CODEC_TYPE_SBC) return true;
        }
        return false;
    }

    /** 在开发者选项里选中的码率档位；持久化以便进程重启后保留。 */
    /**
     * 显示表实际条目数（含自适应项）。档位数随耳机声明的码率+超频档变化，
     * mode 的合法范围必须是动态的：写死 <=4 会把 mode=5（960 超频档）钳成 0，
     * 表现为「选 960 变自适应」。还没起流时表为空，返回 1（只有自适应）。
     */
    private static int displayEntryCount() {
        int[] pairs = L2hcNative.nativeDisplayEntries();
        int n = pairs != null ? pairs.length / 2 : 0;
        return n > 0 ? n : 1;
    }

    private static int clampMode(int candidate) {
        int max = displayEntryCount() - 1;
        return candidate >= 0 && candidate <= max ? candidate : 0;
    }

    private static void setQualityMode(Context context, int mode, SharedPreferences prefs) {
        qualityMode = clampMode(mode);
        L2hcNative.nativeSetQualityMode(qualityMode);
        syncSmartQualityFromMode();
        if (prefs != null) {
            prefs.edit()
                    .putInt(PREF_QUALITY, qualityMode)
                    .putBoolean(PREF_SMART_QUALITY_PREF, smartQualityPreferred)
                    .apply();
        }
        log("stage=l2hc_quality applied=" + qualityMode + " persisted=" + (prefs != null)
                + " smart_pref=" + smartQualityPreferred);
        broadcastState(context);
    }

    /** 根据当前档位在显示表里的 role 反推“音质偏好”开关状态（0/2 保持原值）。 */
    private static void syncSmartQualityFromMode() {
        int[] pairs = L2hcNative.nativeDisplayEntries();
        if (pairs == null || qualityMode < 0 || qualityMode * 2 + 1 >= pairs.length) return;
        int role = pairs[qualityMode * 2];
        if (role == 1) smartQualityPreferred = false;
        else if (role == 3 || role == 4) smartQualityPreferred = true;
    }

    /**
     * 把智慧音频的“声音质量优先/连接质量优先”映射成 L2HC 显示表索引：
     * true -> role=3（偏重音频质量；退化顺序 2、1、0）；
     * false -> role=1（偏重连接质量；退化取最低非超频档，最后 0 自适应）。
     */
    private static int smartQualityModeFor(boolean preferred) {
        int[] pairs = L2hcNative.nativeDisplayEntries();
        if (pairs == null || pairs.length < 2) return 0;
        int n = pairs.length / 2;
        if (preferred) {
            int[] order = {3, 2, 1, 0};
            for (int role : order) {
                for (int i = 0; i < n; i++) {
                    if (pairs[i * 2] == role) return i;
                }
            }
            return 0;
        }
        for (int i = 0; i < n; i++) {
            if (pairs[i * 2] == 1) return i;
        }
        int best = -1;
        int bestKbps = Integer.MAX_VALUE;
        for (int i = 1; i < n; i++) {
            int role = pairs[i * 2];
            int kbps = pairs[i * 2 + 1];
            if (role == 0 || role == 4) continue;
            if (kbps > 0 && kbps < bestKbps) {
                bestKbps = kbps;
                best = i;
            }
        }
        return best >= 0 ? best : 0;
    }

    private static void applySmartQuality(Context ctx, boolean preferred) {
        smartQualityPreferred = preferred;
        int mode = smartQualityModeFor(preferred);
        setQualityMode(ctx, mode, prefs);
        // setQualityMode 的 role 反推可能与退化路径不同，以用户明确选择为准。
        smartQualityPreferred = preferred;
        if (prefs != null) prefs.edit().putBoolean(PREF_SMART_QUALITY_PREF, preferred).apply();
        log("stage=smart_audio_quality event=applied preferred=" + preferred
                + " mode=" + qualityMode + " entries=" + displayEntryCount());
    }

    /** 把当前档位 + 显示档位表（role/kbps 对）发给 Settings，供开发者选项渲染。 */
    private static void broadcastState(Context context) {
        BroadcastOptions options = BroadcastOptions.makeBasic();
        options.setShareIdentityEnabled(true);
        Intent state = new Intent(L2hcSettingsQualityBridge.ACTION_STATE)
                .setPackage(PortRuntime.SETTINGS)
                .putExtra(L2hcSettingsQualityBridge.EXTRA_MODE, qualityMode)
                .putExtra(L2hcSettingsQualityBridge.EXTRA_LADDER,
                          L2hcNative.nativeDisplayEntries());
        context.sendBroadcast(state, null, options.toBundle());
    }

    /**
     * 采样率偏好：系统开发者选项的下拉是主控制；我们把实际协商出的
     * L2HC 采样率写回 Prefs，蓝牙进程重启或耳机重连后用它做兜底。
     */
    private static void setRatePreference(int rateHz) {
        rateHzCache = rateHz;  // 立即可见，堵住 apply() 异步窗口
        L2hcNative.nativeSetRateHz(rateHz);
        SharedPreferences current = prefs;
        if (current != null) current.edit().putInt(PREF_RATE_HZ, rateHz).apply();
        log("stage=l2hc_rate applied_hz=" + rateHz + " persisted=" + (current != null));
    }

    /** 读取采样率偏好（Hz）；0=未设置。优先用内存缓存，堵住 apply() 异步窗口。 */
    private static int savedRateHz() {
        if (rateHzCache >= 0) return rateHzCache;
        SharedPreferences current = prefs;
        int hz = current != null ? current.getInt(PREF_RATE_HZ, 0) : 0;
        // 一次性迁移：旧 boolean 偏好 rate_96k → Hz。迁移后不再读旧键。
        if (hz == 0 && current != null && current.contains(PREF_RATE_96K_LEGACY)) {
            hz = current.getBoolean(PREF_RATE_96K_LEGACY, false) ? 96000 : 48000;
            current.edit().putInt(PREF_RATE_HZ, hz)
                    .remove(PREF_RATE_96K_LEGACY).apply();
            rateHzCache = hz;  // 迁移结果立即进缓存
            log("stage=l2hc_rate migrated_legacy=" + hz);
        }
        return hz;
    }

    /** AOSP SAMPLE_RATE 位(1/2/4/8) → 编码器 Hz；其它值返回 0（无请求）。 */
    private static int rateHzFromRequest(int request) {
        switch (request) {
            case 1: return 44100;
            case 2: return 48000;
            case 4: return 88200;
            case 8: return 96000;
            default: return 0;
        }
    }

    /** 编码器 Hz → AOSP SAMPLE_RATE 位；未设置/未知回落 48k 位。 */
    private static int sampleRateBit(int hz) {
        switch (hz) {
            case 44100: return BluetoothCodecConfig.SAMPLE_RATE_44100;
            case 48000: return BluetoothCodecConfig.SAMPLE_RATE_48000;
            case 88200: return BluetoothCodecConfig.SAMPLE_RATE_88200;
            case 96000: return BluetoothCodecConfig.SAMPLE_RATE_96000;
            default: return BluetoothCodecConfig.SAMPLE_RATE_48000;
        }
    }

    /** AOSP SAMPLE_RATE 位组合 → 最高档 Hz；无支持位返回 0。 */
    private static int highestRateHz(int rateBits) {
        if ((rateBits & BluetoothCodecConfig.SAMPLE_RATE_96000) != 0) return 96000;
        if ((rateBits & BluetoothCodecConfig.SAMPLE_RATE_88200) != 0) return 88200;
        if ((rateBits & BluetoothCodecConfig.SAMPLE_RATE_48000) != 0) return 48000;
        if ((rateBits & BluetoothCodecConfig.SAMPLE_RATE_44100) != 0) return 44100;
        return 0;
    }

    /** 从 selectable 的 L2HC candidate 取耳机声明的最高采样率 Hz。 */
    private static int peerMaxRateHz(BluetoothCodecStatus status) {
        int max = 0;
        for (BluetoothCodecConfig candidate : status.getCodecsSelectableCapabilities()) {
            if (!CODEC.matches(candidate)) continue;
            int hz = highestRateHz(candidate.getSampleRate());
            if (hz > max) max = hz;
        }
        return max;
    }

    /**
     * 开启高清空间音频时保存原采样率偏好，并把当前/后续 L2HC 连接切到 48 kHz。
     * 走与开发者选项相同的 A2dpService.setCodecConfigPreference 路径，不改 Settings 数据库。
     */
    private static void saveRateBeforeHvs() {
        SharedPreferences current = prefs;
        if (current == null || current.contains(PREF_RATE_BEFORE_HVS)) return;
        int previous = savedRateHz();
        current.edit().putInt(PREF_RATE_BEFORE_HVS, previous).apply();
        log("stage=l2hc_rate hvs_save_prev_hz=" + previous);
    }

    private static void enforceHvsRate(BluetoothHost host, String reason) {
        saveRateBeforeHvs();
        if (savedRateHz() != 48000) setRatePreference(48000);
        if (host == null) return;
        try {
            BluetoothDevice device = host.activeDevice();
            if (device == null) return;
            BluetoothCodecStatus status = host.codecStatus(device);
            BluetoothCodecConfig current = status == null ? null : status.getCodecConfig();
            if (current == null || !CODEC.matches(current)) return;
            int currentHz = highestRateHz(current.getSampleRate());
            if (currentHz == 48000) {
                log("stage=l2hc_rate hvs_rate_ok addr=" + device.getAddress() + " reason=" + reason);
                return;
            }
            boolean forced = forceRateHz(host, device, status, 48000);
            log("stage=l2hc_rate hvs_rate_force addr=" + device.getAddress()
                    + " from=" + currentHz + " forced=" + forced + " reason=" + reason);
        } catch (Throwable error) {
            log("stage=l2hc_rate hvs_rate_error=" + error + " reason=" + reason);
        }
    }

    private static void restoreRateAfterHvs(BluetoothHost host, String reason) {
        SharedPreferences current = prefs;
        if (current == null || !current.contains(PREF_RATE_BEFORE_HVS)) return;
        int restoreHz = current.getInt(PREF_RATE_BEFORE_HVS, 0);
        current.edit().remove(PREF_RATE_BEFORE_HVS).apply();
        setRatePreference(restoreHz);
        log("stage=l2hc_rate hvs_restore_prev_hz=" + restoreHz + " reason=" + reason);
        if (host == null || restoreHz == 0) return;
        try {
            BluetoothDevice device = host.activeDevice();
            if (device == null) return;
            BluetoothCodecStatus status = host.codecStatus(device);
            BluetoothCodecConfig cfg = status == null ? null : status.getCodecConfig();
            if (cfg == null || !CODEC.matches(cfg)) return;
            int currentHz = highestRateHz(cfg.getSampleRate());
            if (currentHz == restoreHz) return;
            boolean forced = forceRateHz(host, device, status, restoreHz);
            log("stage=l2hc_rate hvs_restore_force addr=" + device.getAddress()
                    + " from=" + currentHz + " to=" + restoreHz + " forced=" + forced
                    + " reason=" + reason);
        } catch (Throwable error) {
            log("stage=l2hc_rate hvs_restore_error=" + error + " reason=" + reason);
        }
    }

    /**
     * 主动把当前 L2HC 连接重协商到 96 kHz：从 selectable 里找到 L2HC 配置，
     * 以最高优先级写一个 96 kHz 的 preference，触发栈重协商（与 autoSelect
     * 同款 API，不动 AVDTP 链路）。用于偏好是 96k、但耳机长期断开重连后 ROM
     * 以默认 48k 建链的纠偏。返回是否真的发出了 preference。
     */
    private static boolean forceRateHz(BluetoothHost host, BluetoothDevice device,
                                       BluetoothCodecStatus status, int hz) {
        if (status == null || hz == 0) return false;
        try {
            // 恒写框架层偏好（与 main 一致），触发栈重协商到目标 Hz。
            for (BluetoothCodecConfig candidate : status.getCodecsSelectableCapabilities()) {
                if (!CODEC.matches(candidate)) continue;
                host.setCodecConfigPreference(device, BluetoothHost.codecConfig(
                        candidate, sampleRateBit(hz)));
                return true;
            }
        } catch (Throwable error) {
            log("stage=l2hc_rate force_hz_error=" + error);
        }
        return false;
    }

    private static void registerQuality(BluetoothHost host) {
        // Echo1 audio-SDP 握手默认开启：没有它耳机永远不会提供 L2HC，
        // 协商就回落到 AAC。
        L2hcNative.nativeSetEchoEnabled(true);
        // 原作者风格的持久化（与 SSC UHQ、AELD 用同样的 Prefs/device-protected
        // 存储）：恢复上次选中的码率档位，而不是每次蓝牙重启都强制为 0。
        prefs = io.github.wxxsfxyzm.codecinjector.core.Prefs.open(
                host.context.createDeviceProtectedStorageContext(), PREFS_NAME, PREFS_FORMER);
        final SharedPreferences restored = prefs;
        int saved = restored.getInt(PREF_QUALITY, 0);
        // 一次性迁移老档位：v1 语义 1=640/2=320/3=192 → v2 语义 1=960/2=640/3=320/4=192。
        // 老值 1..3 整体 +1（0 自适应不变），保住用户原来选的固定 640 不被误读成 960。
        if (!restored.getBoolean(PREF_QUALITY_MIGRATED, false)) {
            int migrated = (saved >= 1 && saved <= 3) ? saved + 1 : saved;
            restored.edit().putInt(PREF_QUALITY, migrated)
                    .putBoolean(PREF_QUALITY_MIGRATED, true).apply();
            log("stage=l2hc_quality migrated=" + saved + "->" + migrated);
            saved = migrated;
        }
        // 恢复时可能还没起流（显示表为空），不能用 displayEntryCount 钳制，
        // 否则持久化的高档位(如 960=5)会被清成 0。信任保存值，native 侧
        // set_quality_mode 有自己的容量钳制兜底。
        qualityMode = saved >= 0 ? saved : 0;
        if (!restored.getBoolean(PREF_QUALITY_TIER_RESET, false)) {
            // 档位语义从「固定 kbps」改成「掩码里的第 N 档」。旧值直接沿用会
            // 凭空掉档（旧 2 = 640 kbps，新语义 = 第二档 = 192 kbps），
            // 所以重置为自适应：从掩码最高档起步。
            restored.edit().putBoolean(PREF_QUALITY_TIER_RESET, true)
                    .putInt(PREF_QUALITY, 0).apply();
            log("stage=l2hc_quality tier_reset=" + qualityMode + "->0");
            qualityMode = 0;
        }
        L2hcNative.nativeSetQualityMode(qualityMode);
        log("stage=l2hc_quality restored=" + qualityMode);
        // 采样率偏好（Hz）。系统下拉的每连接请求在 native 层优先，本值只在框架
        // 没有显式请求速率时生效。0=未设置 → trySelect 首次连接按耳机声明最高档
        // 初始化；非 0=用户设定，跨重连一直沿用。
        int rateHz = savedRateHz();
        L2hcNative.nativeSetRateHz(rateHz);
        log("stage=l2hc_rate restored_hz=" + rateHz);

        // 系统下拉本身不会为动态注入的 L2HC 跨连接保存选择：栈在重连时把
        // selectable 的 48|96 掩码写回 kUser，native 只能回落到默认值。
        // 这里观察真正协商出来的 L2HC 采样率，把用户最后一次选择落到 Prefs。
        // 延迟 1 秒重读：协商途中可能出现瞬时 48k，不能把它当成用户选择。
        final Runnable[] rateTask = new Runnable[1];
        rateTask[0] = () -> {
            try {
                BluetoothDevice device = host.activeDevice();
                if (device == null) return;
                BluetoothCodecStatus status = host.codecStatus(device);
                BluetoothCodecConfig current = status == null ? null : status.getCodecConfig();
                if (current == null || !CODEC.matches(current)) return;
                int rate = current.getSampleRate();
                int chosenHz = highestRateHz(rate);
                // 只有栈收到用户显式速率请求时才写回偏好（1/2/4/8 = 4 档）。
                // 请求 0（无请求）或 10(48|96 掩码)时，当前协商值不是用户下拉
                // 主动选的，不能写回——否则非用户的协商瞬态会污染持久化偏好。
                // 以 native 在协商路径记录的值为准确实反映栈写入。
                int request = L2hcNative.nativeLastRateRequest();
                int requestedHz = rateHzFromRequest(request);
                boolean explicitRequest = requestedHz != 0;
                final String addr = device.getAddress();
                int preferHz = savedRateHz();
                log("stage=l2hc_rate observe request=" + request + " rate=" + rate
                        + " chosen_hz=" + chosenHz + " prefer_hz=" + preferHz
                        + " write=" + explicitRequest);

                // 高清空间音频开启时强制走 48 kHz：等价于在开发者选项里选择 48 kHz，
                // 不走“把用户请求写回 96k”的分支，避免 HVS 被静默旁路（极昼D）。
                // 只约束 HVS 目标设备，不影响其他 L2HC 或 SSC / AAC-ELD 设备。
                if (hvsEnabled && isHvsTargetDevice(device)) {
                    if (savedRateHz() != 48000) setRatePreference(48000);
                    if (chosenHz == 48000) {
                        rateCorrectTries.remove(addr);
                        log("stage=l2hc_rate hvs_keep_48k request=" + request + " rate=" + rate);
                        return;
                    }
                    long nowHvs = System.currentTimeMillis();
                    Long lastHvs = rateCorrectAt.get(addr);
                    Integer triesHvs = rateCorrectTries.get(addr);
                    int nHvs = triesHvs == null ? 0 : triesHvs;
                    if (nHvs < 3 && (lastHvs == null || nowHvs - lastHvs > 8000L)) {
                        if (forceRateHz(host, device, status, 48000)) {
                            rateCorrectAt.put(addr, nowHvs);
                            rateCorrectTries.put(addr, nHvs + 1);
                            log("stage=l2hc_rate hvs_force_48k try=" + (nHvs + 1)
                                    + " chosen_hz=" + chosenHz + " request=" + request);
                        } else {
                            log("stage=l2hc_rate hvs_force_no_candidate request=" + request);
                        }
                    } else if (nHvs >= 3) {
                        log("stage=l2hc_rate hvs_force_exhausted tries=" + nHvs);
                    }
                    return;
                }

                if (explicitRequest) {
                    Integer tries = rateCorrectTries.get(addr);
                    // 若本连接发起过纠偏（tries>0），这个显式请求是我们写 preference
                    // 导致的，不是用户选择：纠偏成功就清状态，失败也绝不写回，
                    // 避免把持久化偏好污染成 ROM 默认值。
                    if (tries != null && tries > 0) {
                        if (chosenHz == requestedHz) {
                            rateCorrectTries.remove(addr);
                            log("stage=l2hc_rate corrected_ok hz=" + requestedHz);
                        }
                        return;
                    }
                    // 用户真实选择：写回偏好（尊重用户的任意档）。
                    rateCorrectTries.remove(addr);
                    if (chosenHz != preferHz) setRatePreference(requestedHz);
                    return;
                }

                // 无显式请求：当前采样率来自 ROM 默认或我们自己的偏好。
                // 偏好档与当前不符（典型：ROM 以默认低档建链）= 需要纠偏。
                if (preferHz != 0 && chosenHz != preferHz) {
                    long now = System.currentTimeMillis();
                    Long last = rateCorrectAt.get(addr);
                    Integer tries = rateCorrectTries.get(addr);
                    int n = tries == null ? 0 : tries;
                    if (n < 3 && (last == null || now - last > 8000L)) {
                        if (forceRateHz(host, device, status, preferHz)) {
                            rateCorrectAt.put(addr, now);
                            rateCorrectTries.put(addr, n + 1);
                            log("stage=l2hc_rate correct_hz try=" + (n + 1)
                                    + " hz=" + preferHz + " request=" + request + " rate=" + rate);
                        } else {
                            log("stage=l2hc_rate correct_no_candidate request=" + request);
                        }
                    } else if (n >= 3) {
                        log("stage=l2hc_rate correct_exhausted tries=" + n);
                    }
                }
            } catch (Throwable error) {
                log("stage=l2hc_rate persist_error=" + error);
            }
        };
        host.addCodecListener((device, status) -> {
            BluetoothCodecConfig current = status == null ? null : status.getCodecConfig();
            if (current == null || !CODEC.matches(current)) return;
            if (isHuaweiHvsCandidate(device)
                    && (hvsTargetAddr == null || !hvsTargetConnected)) {
                // 连接回调时设备名偶尔尚未就绪导致连接监听跳过；L2HC 已协商成功时补登记目标，
                // 并补做 MBB 会话/场景重试，避免升级后首连 HVS 不生效（极昼D）。
                rememberHvsTarget(device, "l2hc_current");
                String targetNow = hvsTargetAddr;
                if (targetNow != null
                        && targetNow.equalsIgnoreCase(normalizeAddr(device.getAddress()))) {
                    hvsTargetConnected = true;
                    L2hcMbbSpatial.get().onDeviceConnected(targetNow);
                    if (hvsEnabled) {
                        L2hcMbbSpatial.get().updateHvsState(true, hvsMode);
                        host.handler.postDelayed(() -> {
                            if (hvsEnabled && hvsTargetConnected) {
                                sendHiechoScene(host, 17, "l2hc_ready");
                            }
                        }, 1500L);
                    }
                }
            }
            // 协商完成后把真实阶梯同步给 Settings，让开发者选项显示真实 kbps。
            broadcastState(host.context);
            if (rateTask[0] != null) host.handler.removeCallbacks(rateTask[0]);
            host.handler.postDelayed(rateTask[0], 1000);
        });

        IntentFilter filter = new IntentFilter();
        filter.addAction(L2hcSettingsQualityBridge.ACTION_SET);
        filter.addAction(L2hcSettingsQualityBridge.ACTION_QUERY);
        host.context.registerReceiver(new BroadcastReceiver() {
            @Override public void onReceive(Context ctx, Intent intent) {
                if (!PortRuntime.SETTINGS.equals(getSentFromPackage())) {
                    log("stage=l2hc_quality rejected_sender=" + getSentFromPackage());
                    return;
                }
                int mode = L2hcSettingsQualityBridge.ACTION_SET.equals(intent.getAction())
                        ? intent.getIntExtra(L2hcSettingsQualityBridge.EXTRA_MODE, 0) : qualityMode;
                setQualityMode(ctx, mode, prefs);
            }
        }, filter, null, host.handler, Context.RECEIVER_EXPORTED);
    }
    // ---- 高清空间音频 HVS / MBB 调试控制（极昼D） ----
    // adb:
    //   am broadcast -p com.android.bluetooth -a io.github.wxxsfxyzm.codecinjector.action.HVS_ON
    //   am broadcast -p com.android.bluetooth -a io.github.wxxsfxyzm.codecinjector.action.HVS_OFF
    //   am broadcast -p com.android.bluetooth -a io.github.wxxsfxyzm.codecinjector.action.HVS_MODE --ei mode 1
    //   am broadcast -p com.android.bluetooth -a io.github.wxxsfxyzm.codecinjector.action.HVS_ROOM --ei room 0
    //   am broadcast -p com.android.bluetooth -a io.github.wxxsfxyzm.codecinjector.action.HVS_WEAR --ei wear 1  # 0..4=手动；-1=自动按设备名
    //   am broadcast -p com.android.bluetooth -a io.github.wxxsfxyzm.codecinjector.action.HVS_QUAT --ef w 1 --ef x 0 --ef y 0 --ef z 0
    //   am broadcast -p com.android.bluetooth -a io.github.wxxsfxyzm.codecinjector.action.HVS_TRACKING_ON
    //   am broadcast -p com.android.bluetooth -a io.github.wxxsfxyzm.codecinjector.action.HVS_TRACKING_OFF
    //   am broadcast -p com.android.bluetooth -a io.github.wxxsfxyzm.codecinjector.action.HVS_A7_VERSION --ez enabled true --ei major 4 --ei minor 2
    //   am broadcast -p com.android.bluetooth -a io.github.wxxsfxyzm.codecinjector.action.INDHVS_QUERY_ABILITY
    //   am broadcast -p com.android.bluetooth -a io.github.wxxsfxyzm.codecinjector.action.INDHVS_QUERY_STATUS
    //   am broadcast -p com.android.bluetooth -a io.github.wxxsfxyzm.codecinjector.action.INDHVS_SET_MODE --ei mode 2
    //   am broadcast -p com.android.bluetooth -a io.github.wxxsfxyzm.codecinjector.action.INDHVS_SET_ROOM --ei room 0
    // 以上全部可追加 --es mac AA:BB:CC:DD:EE:FF --es uuid <SPP UUID> 覆盖自动选择。
    private static final String HVS_ACTION_PREFIX = "io.github.wxxsfxyzm.codecinjector.action.";
    private static final String HVS_ON = HVS_ACTION_PREFIX + "HVS_ON";
    private static final String HVS_OFF = HVS_ACTION_PREFIX + "HVS_OFF";
    private static final String HVS_MODE = HVS_ACTION_PREFIX + "HVS_MODE";
    private static final String HVS_ROOM = HVS_ACTION_PREFIX + "HVS_ROOM";
    private static final String HVS_WEAR = HVS_ACTION_PREFIX + "HVS_WEAR";
    private static final String HVS_QUAT = HVS_ACTION_PREFIX + "HVS_QUAT";
    private static final String HVS_TRACKING_ON = HVS_ACTION_PREFIX + "HVS_TRACKING_ON";
    private static final String HVS_TRACKING_OFF = HVS_ACTION_PREFIX + "HVS_TRACKING_OFF";
    private static final String HVS_A7_VERSION = HVS_ACTION_PREFIX + "HVS_A7_VERSION";
    private static final String HVS_RECONNECT_TEST = HVS_ACTION_PREFIX + "HVS_RECONNECT_TEST";
    private static final String HVS_MBB_STATUS = HVS_ACTION_PREFIX + "HVS_MBB_STATUS";
    private static final String HVS_UUID_PROBE = HVS_ACTION_PREFIX + "HVS_UUID_PROBE";
    private static final String HVS_BLE_PROBE = HVS_ACTION_PREFIX + "HVS_BLE_PROBE";
    private static final String INDHVS_QUERY_ABILITY = HVS_ACTION_PREFIX + "INDHVS_QUERY_ABILITY";
    private static final String INDHVS_QUERY_STATUS = HVS_ACTION_PREFIX + "INDHVS_QUERY_STATUS";
    private static final String INDHVS_SET_MODE = HVS_ACTION_PREFIX + "INDHVS_SET_MODE";
    private static final String INDHVS_SET_ROOM = HVS_ACTION_PREFIX + "INDHVS_SET_ROOM";

    private static byte[] a5Wrap(byte[] payload) {
        byte[] out = new byte[payload.length + 5];
        out[0] = (byte) 0xA5;
        out[1] = (byte) ((payload.length >> 8) & 0xFF);
        out[2] = (byte) (payload.length & 0xFF);
        System.arraycopy(payload, 0, out, 3, payload.length);
        int crc = 0;
        for (int i = 0; i < 3 + payload.length; i++) {
            crc ^= (out[i] & 0xFF);
            for (int b = 0; b < 8; b++) crc = ((crc & 1) != 0) ? ((crc >>> 1) ^ 0xA001) : (crc >>> 1);
        }
        out[3 + payload.length] = (byte) ((crc >> 8) & 0xFF);
        out[4 + payload.length] = (byte) (crc & 0xFF);
        return out;
    }

    private static byte[] macToRawAddress(String mac) {
        if (mac == null) return null;
        String[] parts = mac.trim().split(":");
        if (parts.length != 6) return null;
        byte[] out = new byte[6];
        try {
            for (int i = 0; i < 6; i++) {
                out[5 - i] = (byte) Integer.parseInt(parts[i], 16);
            }
            return out;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * 由蓝牙进程直接发送 Hiecho AudioMgmt 场景（极昼D）。
     * 对齐官方 HwAdapterServiceEx.setLowLatencyMode / sendAudioScene：
     * HVS 固定(2)与跟随(1)都保持 17=空间低延迟，关闭 HVS 才恢复 0；
     * 不依赖 SmartAudio 进程是否存活，避免固定模式/重启蓝牙后漏发 scene。
     */
    private static void sendHiechoScene(BluetoothHost host, int scene, String reason) {
        try {
            // Hiecho AudioMgmt 场景只发给已记录的 HVS 目标设备；不能退回 activeDevice，
            // 否则双连接或 HVS 状态残留时会把 scene 发到 SSC / AAC-ELD 设备的通道（极昼D）。
            String addr = hvsTargetAddr;
            BluetoothDevice active = activeDeviceOrNull(host);
            if (addr == null && active != null && isHuaweiHvsCandidate(active)) {
                rememberHvsTarget(active, "scene_" + reason);
                addr = normalizeAddr(active.getAddress());
            }
            if (addr == null) {
                log("stage=hvs_control event=hiecho_scene scene=" + scene
                        + " ok=false reason=" + reason + " skip=no_hvs_target");
                return;
            }
            byte[] raw = macToRawAddress(addr);
            boolean ok = raw != null && L2hcNative.nativeSendHiechoAudioScene(raw, scene);
            log("stage=hvs_control event=hiecho_scene scene=" + scene + " ok=" + ok
                    + " reason=" + reason + " addr=" + addr);
        } catch (Throwable error) {
            log("stage=hvs_control event=hiecho_scene_error scene=" + scene
                    + " reason=" + reason + " error=" + error);
        }
    }

    private static byte[] parseHexBytes(String s) {
        if (s == null) return null;
        s = s.replace(" ", "").replace("\n", "").replace("\r", "");
        if ((s.length() & 1) != 0) return null;
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) out[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
        return out;
    }

    private static void registerHvsControls(BluetoothHost host) {
        final L2hcMbbSpatial mbb = L2hcMbbSpatial.get();
        mbb.configure(host.context, host.handler, () -> {
            try {
                BluetoothDevice d = activeDeviceOrNull(host);
                String activeAddr = d != null ? normalizeAddr(d.getAddress()) : null;
                String target = hvsTargetAddr;
                if (target != null) {
                    // 目标在线时优先返回目标；目标未连接时不回落到 activeDevice，
                    // 防止 HVS 误把 SSC / AAC-ELD 设备当成 MBB 跟踪对象（极昼D）。
                    if (activeAddr != null && activeAddr.equalsIgnoreCase(target)) return activeAddr;
                    return hvsTargetConnected ? target : null;
                }
                if (d != null && (isHuaweiHvsCandidate(d) || isActiveL2hc(host, d))) {
                    return activeAddr;
                }
                return null;
            } catch (Throwable ignored) {
                return null;
            }
        });
        host.addConnectionListener((device, state) -> {
            if (device == null) return;
            String addr = normalizeAddr(device.getAddress());
            if (state == BluetoothProfile.STATE_CONNECTED) {
                boolean candidate = isHuaweiHvsCandidate(device);
                boolean target = addr != null && (addr.equalsIgnoreCase(hvsTargetAddr)
                        || (candidate && (hvsTargetAddr == null || !hvsTargetConnected)));
                if (!target) {
                    log("stage=hvs_control event=skip_non_target_connected addr=" + addr
                            + " name=" + safeDeviceName(device));
                    return;
                }
                if (hvsTargetAddr == null || !addr.equalsIgnoreCase(hvsTargetAddr)) {
                    rememberHvsTarget(device, "connected");
                }
                hvsTargetConnected = true;
                mbb.onDeviceConnected(addr);
                if (hvsEnabled) {
                    // Bluetooth 重启后持久化的 HVS 仍开启时，等 A2DP/echo 握手完成再补发一次 scene。
                    host.handler.postDelayed(() -> {
                        if (hvsEnabled && hvsTargetConnected
                                && addr.equalsIgnoreCase(hvsTargetAddr)) {
                            sendHiechoScene(host, 17, "connected_retry");
                        }
                    }, 2500L);
                }
                if (!hvsWearManual) {
                    int resolved = HvsRoomMapper.wearingModeForProductName(safeDeviceName(device));
                    if (resolved >= 0 && resolved != hvsWearMode) {
                        setHvsWearMode(host.context, resolved, false);
                        log("stage=hvs_room event=wear_auto wear=" + resolved
                                + " wear_name=" + HvsRoomMapper.wearingName(resolved)
                                + " room_index=" + hvsRoom);
                    }
                }
            } else if (state == BluetoothProfile.STATE_DISCONNECTED) {
                if (addr != null && isHvsTargetAddr(addr)) hvsTargetConnected = false;
                mbb.onDeviceDisconnected(device.getAddress());
            }
        });

        IntentFilter filter = new IntentFilter();
        filter.addAction(HVS_ON);
        filter.addAction(HVS_OFF);
        filter.addAction(HVS_MODE);
        filter.addAction(HVS_ROOM);
        filter.addAction(HVS_WEAR);
        filter.addAction(HVS_QUAT);
        filter.addAction(HVS_TRACKING_ON);
        filter.addAction(HVS_TRACKING_OFF);
        filter.addAction(HVS_A7_VERSION);
        filter.addAction(HVS_RECONNECT_TEST);
        filter.addAction(HVS_MBB_STATUS);
        filter.addAction(HVS_UUID_PROBE);
        filter.addAction(HVS_BLE_PROBE);
        filter.addAction(INDHVS_QUERY_ABILITY);
        filter.addAction(INDHVS_QUERY_STATUS);
        filter.addAction(INDHVS_SET_MODE);
        filter.addAction(INDHVS_SET_ROOM);
        host.context.registerReceiver(new BroadcastReceiver() {
            @Override public void onReceive(Context ctx, Intent intent) {
                if (intent == null || !PortRuntime.BLUETOOTH.equals(intent.getPackage())) return;
                String action = intent.getAction();
                String mac = intent.getStringExtra("mac");
                String uuid = intent.getStringExtra("uuid");
                if (HVS_ON.equals(action)) {
                    applySmartSpatial(ctx, hvsMode == 0 ? 2 : hvsMode, host);
                    sendSmartAudioState(ctx);
                } else if (HVS_OFF.equals(action)) {
                    applySmartSpatial(ctx, 0, host);
                    sendSmartAudioState(ctx);
                } else if (HVS_MODE.equals(action)) {
                    int mode = intent.getIntExtra("mode", 2);
                    if (mode < 0 || mode > 2) {
                        log("stage=hvs_control event=invalid_mode mode=" + mode);
                    } else {
                        hvsMode = mode;
                        L2hcNative.nativeSetHvsMode(hvsMode);
                        mbb.updateHvsState(hvsEnabled, hvsMode);
                        persistHvsEnabledMode();
                        sendSmartAudioState(ctx);
                    }
                } else if (HVS_ROOM.equals(action)) {
                    applyHvsRoom(ctx, intent.getIntExtra("room", 0));
                    sendSmartAudioState(ctx);
                } else if (HVS_WEAR.equals(action)) {
                    int wear = intent.getIntExtra("wear", HvsRoomMapper.DEFAULT_WEAR);
                    if (wear == -1) {
                        // -1=清除手动覆盖，回到按连接设备名自动匹配（未命中则 default halfInEar）。
                        String activeName = null;
                        try {
                            activeName = safeDeviceName(host.activeDevice());
                        } catch (Throwable ignored) {
                        }
                        int resolved = HvsRoomMapper.wearingModeForProductName(activeName);
                        if (resolved < 0) resolved = HvsRoomMapper.DEFAULT_WEAR;
                        setHvsWearMode(ctx, resolved, false);
                        sendSmartAudioState(ctx);
                    } else if (wear < HvsRoomMapper.WEAR_IN_EAR || wear > HvsRoomMapper.WEAR_OTHERS) {
                        log("stage=hvs_control event=invalid_wear wear=" + wear);
                    } else {
                        setHvsWearMode(ctx, wear, true);
                        sendSmartAudioState(ctx);
                    }
                } else if (HVS_QUAT.equals(action)) {
                    L2hcNative.nativeSetHvsQuaternion(
                            intent.getFloatExtra("w", 1.0f), intent.getFloatExtra("x", 0.0f),
                            intent.getFloatExtra("y", 0.0f), intent.getFloatExtra("z", 0.0f));
                } else if (HVS_TRACKING_ON.equals(action)) {
                    mbb.setExplicitTracking(true, mac, uuid);
                } else if (HVS_TRACKING_OFF.equals(action)) {
                    mbb.setExplicitTracking(false, null, null);
                } else if (HVS_RECONNECT_TEST.equals(action)) {
                    try {
                        BluetoothDevice dev = host.activeDevice();
                        if (dev != null) {
                            BluetoothCodecStatus st = host.codecStatus(dev);
                            BluetoothCodecConfig cfg = null;
                            if (st != null) {
                                for (BluetoothCodecConfig candidate
                                        : st.getCodecsSelectableCapabilities()) {
                                    if (CODEC.matches(candidate)) {
                                        cfg = BluetoothHost.codecConfig(candidate,
                                                sampleRateBit(savedRateHz()));
                                        break;
                                    }
                                }
                            }
                            hvsRepairPending.add(dev.getAddress());
                            if (cfg != null) hvsRepairConfig.put(dev.getAddress(), cfg);
                            host.disconnectA2dp(dev);
                            log("stage=hvs_control event=repair_test disconnect_sent addr="
                                    + dev.getAddress() + " cfg=" + (cfg != null));
                        }
                    } catch (Throwable error) {
                        log("stage=hvs_control event=repair_test_error=" + error);
                    }
                } else if (HVS_A7_VERSION.equals(action)) {
                    boolean enabled = !intent.hasExtra("enabled")
                            || intent.getBooleanExtra("enabled", true);
                    Integer major = intent.hasExtra("major")
                            ? intent.getIntExtra("major", 0) : null;
                    Integer minor = intent.hasExtra("minor")
                            ? intent.getIntExtra("minor", 0) : null;
                    mbb.setA7Config(enabled, major, minor);
                } else if (HVS_MBB_STATUS.equals(action)) {
                    log("stage=mbb_status " + mbb.statusLine());
                    log("stage=config hvs_enabled=" + hvsEnabled + " hvs_mode=" + hvsMode
                            + " user_room=" + hvsUserRoom + " room_index=" + hvsRoom
                            + " wear=" + hvsWearMode + " wear_name=" + HvsRoomMapper.wearingName(hvsWearMode));
                } else if (HVS_BLE_PROBE.equals(action)) {
                    String activeMac = null;
                    try {
                        BluetoothDevice ad = host.activeDevice();
                        if (ad != null) activeMac = ad.getAddress();
                    } catch (Throwable ignored) {
                    }
                    final String probeMac = mac != null && !mac.isEmpty() ? mac : activeMac;
                    final boolean bleScanFirst = intent.getBooleanExtra("scan", false);
                    final int bleHoldMs = intent.getIntExtra("hold_ms", 20000);
                    log("stage=ble_probe event=dispatch mac=" + probeMac + " scan=" + bleScanFirst);
                    if (bleScanFirst) {
                        HvsBleProbe.probeWithScan(ctx, probeMac,
                                intent.getBooleanExtra("notify", true),
                                intent.getStringExtra("hex"),
                                intent.getStringExtra("char_uuid"),
                                bleHoldMs);
                    } else {
                        HvsBleProbe.start(ctx, probeMac,
                                intent.getBooleanExtra("notify", true),
                                intent.getStringExtra("hex"),
                                intent.getStringExtra("char_uuid"),
                                bleHoldMs);
                    }
                } else if (HVS_UUID_PROBE.equals(action)) {
                    String activeMac = null;
                    try {
                        BluetoothDevice ad = host.activeDevice();
                        if (ad != null) activeMac = ad.getAddress();
                    } catch (Throwable ignored) {
                    }
                    final String probeMac = mac != null && !mac.isEmpty() ? mac : activeMac;
                    final String probeUuid = uuid != null && !uuid.isEmpty() ? uuid
                            : "00101020-4c42-0065-636e-614465747942";
                    final String connUuid = intent.getStringExtra("connect_uuid") != null
                            ? intent.getStringExtra("connect_uuid") : probeUuid;
                    final int holdMs = intent.getIntExtra("hold_ms", 15000);
                    final boolean listenOnly = intent.getBooleanExtra("listen", false);
                    log("stage=uuid_probe event=start mac=" + probeMac + " uuid=" + probeUuid
                            + " hold_ms=" + holdMs + " listen=" + listenOnly);
                    new Thread(() -> {
                        android.bluetooth.BluetoothSocket sock = null;
                        try {
                            BluetoothDevice dev = android.bluetooth.BluetoothAdapter.getDefaultAdapter()
                                    .getRemoteDevice(probeMac);
                            if (connUuid != null && connUuid.startsWith("channel:")) {
                                int ch = Integer.parseInt(connUuid.substring(8));
                                java.lang.reflect.Method mk = dev.getClass().getMethod(
                                        "createRfcommSocket", int.class);
                                mk.setAccessible(true);
                                sock = (android.bluetooth.BluetoothSocket) mk.invoke(dev, ch);
                                log("stage=uuid_probe event=connecting channel=" + ch);
                            } else {
                                java.lang.reflect.Method mk = dev.getClass().getMethod(
                                        "createRfcommSocketToServiceRecord", java.util.UUID.class);
                                mk.setAccessible(true);
                                sock = (android.bluetooth.BluetoothSocket) mk.invoke(dev,
                                        java.util.UUID.fromString(connUuid));
                                log("stage=uuid_probe event=connecting uuid=" + connUuid);
                            }
                            sock.connect();
                            log("stage=uuid_probe event=connected uuid=" + connUuid);
                            java.io.OutputStream out = sock.getOutputStream();
                            java.io.InputStream in = sock.getInputStream();
                            boolean a5Mode = intent.getBooleanExtra("a5", false);
                            String hexExtra = intent.getStringExtra("hex");
                            byte[] custom = parseHexBytes(hexExtra);
                            if (listenOnly) {
                                log("stage=uuid_probe event=listen_only");
                            } else if (custom != null) {
                                out.write(custom); out.flush();
                                log("stage=uuid_probe event=tx hex=" + L2hcMbbProtocol.hex(custom));
                            } else {
                                byte[] query5a = L2hcMbbProtocol.buildFrame(L2hcMbbProtocol.CMD_SPATIAL_QUERY,
                                        new byte[]{0x01, 0x00});
                                byte[] a7 = L2hcMbbProtocol.spatialStatusSync(1, true, 6, 0);
                                byte[] on = L2hcMbbProtocol.imuReport(true);
                                if (a5Mode) {
                                    query5a = a5Wrap(java.util.Arrays.copyOfRange(query5a, 4, query5a.length - 2));
                                    a7 = a5Wrap(java.util.Arrays.copyOfRange(a7, 4, a7.length - 2));
                                    on = a5Wrap(java.util.Arrays.copyOfRange(on, 4, on.length - 2));
                                    log("stage=uuid_probe event=a5_mode");
                                }
                                out.write(query5a); out.flush();
                                log("stage=uuid_probe event=tx frame=" + L2hcMbbProtocol.hex(query5a));
                                Thread.sleep(300);
                                out.write(a7); out.flush();
                                log("stage=uuid_probe event=tx frame=" + L2hcMbbProtocol.hex(a7));
                                Thread.sleep(300);
                                out.write(on); out.flush();
                                log("stage=uuid_probe event=tx frame=" + L2hcMbbProtocol.hex(on));
                            }
                            long end = System.currentTimeMillis() + holdMs;
                            byte[] buf = new byte[512];
                            int total = 0;
                            while (System.currentTimeMillis() < end) {
                                int avail = in.available();
                                if (avail > 0) {
                                    int n = in.read(buf, 0, Math.min(buf.length, avail));
                                    if (n <= 0) break;
                                    total += n;
                                    byte[] chunk = java.util.Arrays.copyOf(buf, n);
                                    log("stage=uuid_probe event=rx n=" + n + " total=" + total
                                            + " raw=" + L2hcMbbProtocol.hex(chunk));
                                } else {
                                    Thread.sleep(50);
                                }
                            }
                            log("stage=uuid_probe event=eof total=" + total);
                        } catch (Throwable error) {
                            log("stage=uuid_probe event=error " + error);
                        } finally {
                            if (sock != null) try { sock.close(); } catch (Throwable ignored) {}
                            log("stage=uuid_probe event=closed");
                        }
                    }, "hvs-uuid-probe").start();
                } else if (INDHVS_QUERY_ABILITY.equals(action)) {
                    mbb.probe(L2hcMbbProtocol.independentAbilityQuery(),
                            "indhvs_query_ability", mac, uuid);
                } else if (INDHVS_QUERY_STATUS.equals(action)) {
                    mbb.probe(L2hcMbbProtocol.independentStatusQuery(),
                            "indhvs_query_status", mac, uuid);
                } else if (INDHVS_SET_MODE.equals(action)) {
                    int mode = intent.getIntExtra("mode", 2);
                    if (mode < 0 || mode > 2) {
                        log("stage=mbb_control event=invalid_indhvs_mode mode=" + mode);
                    } else {
                        mbb.probe(L2hcMbbProtocol.independentSetMode(mode),
                                "indhvs_set_mode_" + mode, mac, uuid);
                    }
                } else if (INDHVS_SET_ROOM.equals(action)) {
                    int room = intent.getIntExtra("room", 0);
                    if (room < 0 || room > 3) {
                        log("stage=mbb_control event=invalid_indhvs_room room=" + room);
                    } else {
                        mbb.probe(L2hcMbbProtocol.independentSetRoom(room),
                                "indhvs_set_room_" + room, mac, uuid);
                    }
                }
                log("stage=hvs_control action=" + action
                        + " status=" + L2hcNative.nativeHvsStatus()
                        + " mbb=" + mbb.statusLine());
            }
        }, filter, Manifest.permission.DUMP, host.handler, Context.RECEIVER_EXPORTED);
    }

    // ---- 华为智慧音频（com.huawei.smartaudio）联动（极昼D） ----
    private static void persistHvsEnabledMode() {
        SharedPreferences current = prefs;
        if (current != null) {
            current.edit()
                    .putBoolean(PREF_HVS_ENABLED, hvsEnabled)
                    .putInt(PREF_HVS_MODE, hvsMode)
                    .apply();
        }
    }

    private static void applySmartSpatial(Context ctx, int requestedMode, BluetoothHost host) {
        if (requestedMode < 0 || requestedMode > 2) {
            log("stage=smart_audio_spatial event=invalid_mode mode=" + requestedMode);
            return;
        }
        boolean enable = requestedMode != 0;
        boolean wasEnabled = hvsEnabled;
        int oldMode = hvsMode;
        if (enable) hvsMode = requestedMode;
        if (hvsMode < 0 || hvsMode > 2) hvsMode = 2;
        hvsEnabled = enable;
        if (enable) {
            // 仅当当前设备是 HVS 候选设备（华为产品名命中或当前是 L2HC）时才更新目标，
            // 防止在 SSC / AAC-ELD 连接上误把非目标设备记为 HVS 目标（极昼D）。
            BluetoothDevice active = activeDeviceOrNull(host);
            if (active != null && (isHuaweiHvsCandidate(active) || isActiveL2hc(host, active))) {
                rememberHvsTarget(active, "spatial_enable");
                String activeAddr = normalizeAddr(active.getAddress());
                if (activeAddr != null && activeAddr.equalsIgnoreCase(hvsTargetAddr)) {
                    hvsTargetConnected = true;
                }
            }
        }
        if (hvsEnabled) {
            // 开启（或已开启时再点模式）统一把有效采样率切到 48 kHz，等价开发者选项选 48k。
            enforceHvsRate(host, wasEnabled ? "spatial_mode" : "spatial_enable");
        } else if (wasEnabled) {
            restoreRateAfterHvs(host, "spatial_disable");
        }
        L2hcNative.nativeSetHvsEnabled(hvsEnabled);
        L2hcNative.nativeSetHvsMode(hvsMode);
        // 官方 setLowLatencyMode 对 HVS 固定/跟随两种模式都开启，关闭 HVS 才恢复默认。
        sendHiechoScene(host, hvsEnabled ? 17 : 0, hvsEnabled ? "spatial_on" : "spatial_off");
        if (enable && (!wasEnabled || hvsMode != oldMode)) {
            // 开启或调整高清空间音频状态时，顺手关闭耳机侧独立空间音频，避免占用 L2HC/回落 AAC。
            L2hcMbbSpatial.get().requestIndependentOff(wasEnabled ? "mode_change" : "enable");
        }
        L2hcMbbSpatial.get().updateHvsState(hvsEnabled, hvsMode);
        persistHvsEnabledMode();
        log("stage=smart_audio_spatial event=applied enabled=" + hvsEnabled
                + " mode=" + hvsMode + " user_room=" + hvsUserRoom
                + " room_index=" + hvsRoom + " wear=" + hvsWearMode);
    }

    private static void applyHvsRoom(Context ctx, int room) {
        if (room < 0 || room > 24) {
            log("stage=hvs_room event=invalid_room room=" + room);
            return;
        }
        hvsRoom = room;
        L2hcNative.nativeSetHvsRoom(hvsRoom);
        SharedPreferences current = prefs;
        if (current != null) current.edit().putInt(PREF_HVS_ROOM, hvsRoom).apply();
        log("stage=hvs_room event=applied room_index=" + hvsRoom);
    }

    /**
     * SmartAudio 的声场模式（0..3）走模块已有的 25 组 HVS 房间逻辑：
     * 按 AAM ExtendedRoomModeUtil 规则把「用户声场 + 佩戴分组」换算为 0..24 的最终索引，
     * 再复用 nativeSetHvsRoom 重新加载对应 room_XX.bin（极昼D）。
     */
    private static void applySmartAudioRoom(Context ctx, int userRoom) {
        int normalized = HvsRoomMapper.normalizeUserRoom(userRoom);
        int mapped = HvsRoomMapper.mapRoomIndex(normalized, hvsWearMode);
        int previousUserRoom = hvsUserRoom;
        hvsUserRoom = normalized;
        SharedPreferences current = prefs;
        if (current != null) {
            current.edit()
                    .putInt(PREF_HVS_USER_ROOM, hvsUserRoom)
                    .putInt(PREF_HVS_WEAR_MODE, hvsWearMode)
                    .apply();
        }
        if (hvsEnabled && normalized != previousUserRoom) {
            L2hcMbbSpatial.get().requestIndependentOff("room_change");
        }
        applyHvsRoom(ctx, mapped);
        log("stage=hvs_room event=smart_mapped user_room=" + normalized
                + " room_name=" + HvsRoomMapper.roomName(normalized)
                + " wear=" + hvsWearMode
                + " wear_name=" + HvsRoomMapper.wearingName(hvsWearMode)
                + " room_index=" + mapped);
    }

    private static String safeDeviceName(BluetoothDevice device) {
        if (device == null) return null;
        try {
            return device.getName();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String normalizeAddr(String addr) {
        if (addr == null) return null;
        String normalized = addr.trim().toUpperCase(java.util.Locale.ROOT);
        return normalized.length() == 17 ? normalized : null;
    }

    private static BluetoothDevice activeDeviceOrNull(BluetoothHost host) {
        if (host == null) return null;
        try {
            return host.activeDevice();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean isActiveL2hc(BluetoothHost host, BluetoothDevice device) {
        if (host == null || device == null) return false;
        try {
            BluetoothCodecStatus status = host.codecStatus(device);
            BluetoothCodecConfig current = status == null ? null : status.getCodecConfig();
            return current != null && CODEC.matches(current);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean isHuaweiHvsCandidate(BluetoothDevice device) {
        return HvsRoomMapper.wearingModeForProductName(safeDeviceName(device)) >= 0;
    }

    private static boolean isHvsTargetDevice(BluetoothDevice device) {
        if (device == null) return false;
        String addr = normalizeAddr(device.getAddress());
        String target = hvsTargetAddr;
        if (target != null) return target.equalsIgnoreCase(addr);
        return isHuaweiHvsCandidate(device);
    }

    private static boolean isHvsTargetAddr(String addr) {
        String target = hvsTargetAddr;
        if (target == null || addr == null) return false;
        return target.equalsIgnoreCase(normalizeAddr(addr));
    }

    private static void rememberHvsTarget(BluetoothDevice device, String reason) {
        if (device == null) return;
        String addr = normalizeAddr(device.getAddress());
        if (addr == null) return;
        if (!addr.equalsIgnoreCase(hvsTargetAddr)) {
            hvsTargetAddr = addr;
            hvsTargetConnected = false;
            SharedPreferences current = prefs;
            if (current != null) {
                current.edit().putString(PREF_HVS_TARGET_ADDR, addr).apply();
            }
            log("stage=hvs_target event=set addr=" + addr + " reason=" + reason);
        }
    }

    private static void setHvsWearMode(Context ctx, int wear, boolean manual) {
        hvsWearMode = HvsRoomMapper.clampWearingMode(wear);
        hvsWearManual = manual;
        SharedPreferences current = prefs;
        if (current != null) {
            current.edit()
                    .putInt(PREF_HVS_WEAR_MODE, hvsWearMode)
                    .putBoolean(PREF_HVS_WEAR_MANUAL, hvsWearManual)
                    .apply();
        }
        applySmartAudioRoom(ctx, hvsUserRoom);
        log("stage=hvs_room event=wear_changed wear=" + hvsWearMode
                + " wear_name=" + HvsRoomMapper.wearingName(hvsWearMode)
                + " manual=" + hvsWearManual);
    }

    private static void sendSmartAudioState(Context ctx) {
        if (ctx == null) return;
        try {
            BroadcastOptions options = BroadcastOptions.makeBasic();
            options.setShareIdentityEnabled(true);
            Intent state = new Intent(HuaweiSmartAudioBridge.ACTION_STATE)
                    .setPackage(HuaweiSmartAudioBridge.PACKAGE)
                    .putExtra(HuaweiSmartAudioBridge.EXTRA_QUALITY_PREFERRED, smartQualityPreferred)
                    .putExtra(HuaweiSmartAudioBridge.EXTRA_QUALITY_MODE, qualityMode)
                    .putExtra(HuaweiSmartAudioBridge.EXTRA_HVS_ENABLED, hvsEnabled)
                    .putExtra(HuaweiSmartAudioBridge.EXTRA_SPATIAL_MODE, hvsEnabled ? hvsMode : 0)
                    .putExtra(HuaweiSmartAudioBridge.EXTRA_HVS_MODE, hvsMode)
                    .putExtra(HuaweiSmartAudioBridge.EXTRA_SPATIAL_ROOM, hvsUserRoom)
                    .putExtra(HuaweiSmartAudioBridge.EXTRA_HVS_STREAM_ACTIVE,
                            L2hcMbbSpatial.get().isHvsStreamActive());
            ctx.sendBroadcast(state, null, options.toBundle());
        } catch (Throwable error) {
            log("stage=smart_audio event=state_send_error error=" + error);
        }
    }

    /**
     * 蓝牙重启后 HyperOS 的 PhonePolicy / HID Host 会抢先用手机侧发起 HID 连接，
     * FreeClip 2 在这种时序下接受 interrupt 通道后 5ms 又自己用 L2CAP Disconnect
     * Request 关掉，随后按 2B59 上报的头追彻底失效；而由耳机自身发起 HID 时一切正常
     * （btsnoop 2026-12-23 10:17 vs 10:22）。这里在 HVS 开启时拦截手机侧对音频设备的
     * connect(BluetoothDevice)，让 FreeClip 2 走耳机主动发起 HID 的路径；入站连接走
     * native 回调，不经过此方法，不受影响（极昼D）。
     */
    private static void registerHvsHidGuard(final BluetoothHost host) {
        try {
            Class<?> cls = Class.forName("com.android.bluetooth.hid.HidHostService",
                    false, host.classLoader);
            Method connect = null;
            for (Method candidate : cls.getDeclaredMethods()) {
                if (!candidate.getName().equals("connect")) continue;
                Class<?>[] params = candidate.getParameterTypes();
                if (params.length == 1 && params[0] == BluetoothDevice.class) {
                    connect = candidate;
                    break;
                }
            }
            if (connect == null) {
                log("stage=hvs_hid_guard event=method_missing");
                return;
            }
            final Method target = connect;
            host.xposed.hook(target).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        BluetoothDevice device = (BluetoothDevice) chain.getArg(0);
                        boolean audio = false;
                        try {
                            BluetoothClass clazz = device != null ? device.getBluetoothClass() : null;
                            audio = clazz != null
                                    && clazz.getMajorDeviceClass()
                                    == BluetoothClass.Device.Major.AUDIO_VIDEO;
                        } catch (Throwable ignored) {
                        }
                        String addr = device != null ? normalizeAddr(device.getAddress()) : null;
                        boolean isTarget = hvsTargetAddr != null
                                ? isHvsTargetAddr(addr)
                                : isHuaweiHvsCandidate(device);
                        if (hvsEnabled && audio && isTarget) {
                            if (hvsTargetAddr == null) rememberHvsTarget(device, "hid_guard");
                            log("stage=hvs_hid_guard event=skip_phone_connect addr="
                                    + addr + " name=" + safeDeviceName(device));
                            return Boolean.FALSE;
                        }
                        return chain.proceed();
                    });
            log("stage=hvs_hid_guard installed=1");
        } catch (Throwable error) {
            log("stage=hvs_hid_guard event=install_error error=" + error);
        }
    }

    private static void registerSmartAudioBridge(final BluetoothHost host) {
        SharedPreferences restored = prefs;
        if (restored != null) {
            hvsEnabled = restored.getBoolean(PREF_HVS_ENABLED, false);
            hvsMode = restored.getInt(PREF_HVS_MODE, 2);
            if (hvsMode < 0 || hvsMode > 2) hvsMode = 2;
            hvsTargetAddr = normalizeAddr(restored.getString(PREF_HVS_TARGET_ADDR, null));
            hvsTargetConnected = false;
            hvsWearManual = restored.getBoolean(PREF_HVS_WEAR_MANUAL, false);
            hvsWearMode = hvsWearManual
                    ? HvsRoomMapper.clampWearingMode(
                            restored.getInt(PREF_HVS_WEAR_MODE, HvsRoomMapper.DEFAULT_WEAR))
                    : HvsRoomMapper.DEFAULT_WEAR;
            if (restored.contains(PREF_HVS_USER_ROOM)) {
                hvsUserRoom = HvsRoomMapper.normalizeUserRoom(
                        restored.getInt(PREF_HVS_USER_ROOM, HvsRoomMapper.ROOM_FIDELITY));
            } else {
                // 兼容旧版本只存了最终 room_index 的情况：0..3 可直接当作声场模式。
                hvsUserRoom = HvsRoomMapper.normalizeUserRoom(restored.getInt(PREF_HVS_ROOM, 0));
            }
            hvsRoom = HvsRoomMapper.mapRoomIndex(hvsUserRoom, hvsWearMode);
            L2hcNative.nativeSetHvsEnabled(hvsEnabled);
            L2hcNative.nativeSetHvsMode(hvsMode);
            L2hcNative.nativeSetHvsRoom(hvsRoom);
            L2hcMbbSpatial.get().updateHvsState(hvsEnabled, hvsMode);
            if (hvsEnabled) {
                // 重启蓝牙进程时 HVS 仍开启：确保偏好保持 48k，并暂存原偏好供关闭时恢复。
                saveRateBeforeHvs();
                if (savedRateHz() != 48000) setRatePreference(48000);
            } else {
                SharedPreferences ratePrefs = prefs;
                if (ratePrefs != null && ratePrefs.contains(PREF_RATE_BEFORE_HVS)) {
                    int restoreHz = ratePrefs.getInt(PREF_RATE_BEFORE_HVS, 0);
                    ratePrefs.edit().remove(PREF_RATE_BEFORE_HVS).apply();
                    setRatePreference(restoreHz);
                    log("stage=l2hc_rate hvs_restore_prev_hz=" + restoreHz + " reason=restore_disabled");
                }
            }
            if (restored.contains(PREF_SMART_QUALITY_PREF)) {
                smartQualityPreferred = restored.getBoolean(PREF_SMART_QUALITY_PREF, true);
            } else {
                syncSmartQualityFromMode();
            }
            log("stage=smart_audio event=restored quality_pref=" + smartQualityPreferred
                    + " hvs_enabled=" + hvsEnabled + " hvs_mode=" + hvsMode
                    + " hvs_user_room=" + hvsUserRoom + " hvs_room=" + hvsRoom
                    + " hvs_wear=" + hvsWearMode + " wear_manual=" + hvsWearManual
                    + " hvs_target=" + hvsTargetAddr);
        }
        BluetoothDevice activeOnRestore = activeDeviceOrNull(host);
        if (activeOnRestore != null && isHuaweiHvsCandidate(activeOnRestore)
                && hvsTargetAddr == null) {
            rememberHvsTarget(activeOnRestore, "restore_active");
        }
        if (activeOnRestore != null && isHvsTargetAddr(activeOnRestore.getAddress())) {
            hvsTargetConnected = true;
            L2hcMbbSpatial.get().onDeviceConnected(hvsTargetAddr);
        }

        IntentFilter filter = new IntentFilter();
        filter.addAction(HuaweiSmartAudioBridge.ACTION_QUERY);
        filter.addAction(HuaweiSmartAudioBridge.ACTION_QUALITY_SET);
        filter.addAction(HuaweiSmartAudioBridge.ACTION_SPATIAL_SET);
        filter.addAction(HuaweiSmartAudioBridge.ACTION_ROOM_SET);
        filter.addAction(HuaweiSmartAudioBridge.ACTION_SPP_HEARTBEAT);
        filter.addAction(HuaweiSmartAudioBridge.ACTION_IMU);
        filter.addAction(HuaweiSmartAudioBridge.ACTION_HIECHO_SCENE);
        filter.addAction(HuaweiSmartAudioBridge.ACTION_HVS_RECENTER);
        host.context.registerReceiver(new BroadcastReceiver() {
            @Override public void onReceive(Context ctx, Intent intent) {
                if (intent == null) return;
                String sender = getSentFromPackage();
                if (!HuaweiSmartAudioBridge.PACKAGE.equals(sender)
                        && !"com.android.shell".equals(sender)) {
                    log("stage=smart_audio event=rejected_sender=" + sender);
                    return;
                }
                String action = intent.getAction();
                if (HuaweiSmartAudioBridge.ACTION_SPP_HEARTBEAT.equals(action)) {
                    // SmartAudio 进程存活且持有独占 SPP 时，MBB 让出 RFCOMM 通道，避免
                    // 数据通道反复被抢导致音效/手势/语音/佩戴等设备功能整行灰显（极昼D）。
                    boolean ready = intent.getBooleanExtra(HuaweiSmartAudioBridge.EXTRA_SPP_READY, false);
                    L2hcMbbSpatial.get().onSmartAudioHeartbeat(ready);
                    return;
                }
                if (HuaweiSmartAudioBridge.ACTION_IMU.equals(action)) {
                    float w = intent.getFloatExtra(HuaweiSmartAudioBridge.EXTRA_IMU_W, 1.0f);
                    float x = intent.getFloatExtra(HuaweiSmartAudioBridge.EXTRA_IMU_X, 0.0f);
                    float y = intent.getFloatExtra(HuaweiSmartAudioBridge.EXTRA_IMU_Y, 0.0f);
                    float z = intent.getFloatExtra(HuaweiSmartAudioBridge.EXTRA_IMU_Z, 0.0f);
                    L2hcNative.nativeSetHvsQuaternion(w, x, y, z);
                    imuProxyCount++;
                    if (imuProxyCount == 1 || imuProxyCount % 50 == 0) {
                        log("stage=mbb event=rx_imu_proxy n=" + imuProxyCount
                                + " hvs_q=" + w + "," + x + "," + y + "," + z);
                    }
                    return;
                }
                if (HuaweiSmartAudioBridge.ACTION_HVS_RECENTER.equals(action)) {
                    boolean reset = L2hcNative.nativeHvsRecenter();
                    log("stage=hvs_control event=hvs_recenter_ack reset=" + (reset ? 1 : 0));
                    return;
                }
                if (HuaweiSmartAudioBridge.ACTION_HIECHO_SCENE.equals(action)) {
                    int scene = intent.getIntExtra(
                            HuaweiSmartAudioBridge.EXTRA_HIECHO_SCENE, 0);
                    sendHiechoScene(host, scene, "smart_audio");
                    return;
                }
                if (HuaweiSmartAudioBridge.ACTION_QUERY.equals(action)) {
                    sendSmartAudioState(ctx);
                    log("stage=smart_audio event=query sender=" + sender);
                    return;
                }
                if (HuaweiSmartAudioBridge.ACTION_QUALITY_SET.equals(action)) {
                    boolean preferred = intent.getBooleanExtra(
                            HuaweiSmartAudioBridge.EXTRA_QUALITY_PREFERRED, true);
                    applySmartQuality(ctx, preferred);
                } else if (HuaweiSmartAudioBridge.ACTION_SPATIAL_SET.equals(action)) {
                    int mode = intent.getIntExtra(HuaweiSmartAudioBridge.EXTRA_SPATIAL_MODE, 0);
                    applySmartSpatial(ctx, mode, host);
                } else if (HuaweiSmartAudioBridge.ACTION_ROOM_SET.equals(action)) {
                    int room = intent.getIntExtra(HuaweiSmartAudioBridge.EXTRA_SPATIAL_ROOM, 0);
                    applySmartAudioRoom(ctx, room);
                }
                sendSmartAudioState(ctx);
                log("stage=smart_audio event=action=" + action + " sender=" + sender);
            }
        }, filter, null, host.handler, Context.RECEIVER_EXPORTED);
    }
}
