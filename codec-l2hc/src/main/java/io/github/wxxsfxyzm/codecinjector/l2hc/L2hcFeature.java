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
    private static final String TAG = "CodecInjector";
    // HVS 状态已收敛到 HvsController；这里仅保留质量偏好与共享 Prefs（同包 feature 访问）。
    static volatile int qualityMode;
    // 华为智慧音频“音质偏好”开关：true=声音质量优先，false=连接质量优先。
    static volatile boolean smartQualityPreferred = true;
    // HVS 开启时若显示档位表还没建立（例如冷启动先连 AAC），先挂起音质档升级，
    // 等 L2HC 初始化出显示表后再补升，避免保留旧的 144/自适应档（极昼D）。
    private static volatile boolean hvsQualityUpgradePending;
    private static volatile boolean hvsQualityRetryScheduled;
    private static final long[] HVS_QUALITY_UPGRADE_RETRY_MS =
            {800L, 1500L, 3000L, 6000L, 12000L, 20000L, 30000L, 60000L};

    /**
     * 用户设置与 HVS 锁定的有效偏好：HVS 激活期间原厂固定声音质量优先，
     * 但不覆盖用户保存的 smartQualityPreferred（极昼D）。
     */
    static boolean effectiveSmartQualityPreferred() {
        return smartQualityPreferred || HvsController.isEnabled();
    }
    // 蓝牙进程内共享的 Prefs：码率与采样率偏好都从它恢复，也由它写回。
    static volatile SharedPreferences prefs;
    // 原作者的 SSC/AELD feature 通过 Prefs 把各自的 per-codec 控制持久化在
    // device-protected 存储里，这样蓝牙进程重启不会丢掉用户选择。L2HC 的
    // 码率档位以前只在内存里，每次 registerQuality() 都回退到 0，
    // 导致进程被杀后开发者选项里的开关看起来失效。这里用同样的机制；
    // 依旧不依赖 Settings.Global，也不重协商 codec。
    private static final String PREFS_NAME = "codecinjector_l2hc";
    private static final String PREFS_FORMER = "l2hc_port";
    private static final String PREF_QUALITY = "quality_mode";
    private static final String PREF_SMART_QUALITY_PREF = "smart_quality_preferred";

    // 档位扩展到 0..4 后的一次性迁移标记。旧语义 1=640/2=320/3=192，
    // 新语义 1=960/2=640/3=320/4=192；迁移把老值 +1，保住用户原来的固定 640。
    private static final String PREF_QUALITY_MIGRATED = "quality_v2_migrated";
    // 采样率偏好（Hz）：框架无显式请求时使用。0=未设置（首次连接按耳机声明的
    // 最高档初始化）；44100/48000/88200/96000=用户在开发者选项选过，跨重连沿用。
    // 开发者选项的下拉是主控制：栈把选择写进 codec 对象，native 读取它；本偏好
    // 是跨重连的持久化兜底（仿原作者 SSC UHQ hook）。
    private static final String PREF_RATE_HZ = "rate_hz";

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
    static final Map<String, Long> rateCorrectAt = new ConcurrentHashMap<>();
    static final Map<String, Integer> rateCorrectTries = new ConcurrentHashMap<>();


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

    static void log(String message) {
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
            if (HvsController.isEnabled() && HvsController.isTargetDevice(device)
                    && CODEC.matches(current)) {
                log("stage=codec_select veto=1 reason=hvs_needs_l2hc index=" + index);
                return true;
            }
        } catch (Throwable error) {
            log("stage=codec_select veto_check_error=" + error.getClass().getSimpleName());
        }
        return false;
    }

    @Override public void onBluetooth(BluetoothHost host) {
        registerQuality(host);
        HvsController.install(host, prefs);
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
                    int prefHz = HvsRateGuard.effectiveRateHz(device);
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
                                int selectedBit = sampleRateBit(HvsRateGuard.effectiveRateHz(device));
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
                                // 高清空间音频依赖 L2HC；只对 HVS 目标设备做 A2DP 干净重连修复，
                                // 其他设备仍走尊重耳机协商分支（极昼D）。
                                if (HvsLinkGuard.tryRepairToL2hc(host, device, live,
                                        HvsRateGuard.effectiveRateHz(device), reason)) {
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
                HvsLinkGuard.onDeviceDisconnected(host, device);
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
    static void restoreSmartQualityPreference(SharedPreferences restored) {
        if (restored.contains(PREF_SMART_QUALITY_PREF)) {
            smartQualityPreferred = restored.getBoolean(PREF_SMART_QUALITY_PREF, true);
        } else {
            syncSmartQualityFromMode();
        }
    }

    private static void syncSmartQualityFromMode() {
        int[] pairs = L2hcNative.nativeDisplayEntries();
        if (pairs == null || qualityMode < 0 || qualityMode * 2 + 1 >= pairs.length) return;
        int role = pairs[qualityMode * 2];
        if (role == 1) smartQualityPreferred = false;
        else if (role == 3 || role == 4) smartQualityPreferred = true;
    }

    /**
     * HVS 自动偏好修正需要的最低 L2HC 档位：优先 role=3（音质档），退化顺序 2、1、0。
     * 声音质量优先/连接质量优先本身不再改动用户的 L2HC 码率档位（极昼D）。
     */
    private static int smartQualityMode() {
        int[] pairs = L2hcNative.nativeDisplayEntries();
        if (pairs == null || pairs.length < 2) return 0;
        int n = pairs.length / 2;
        int[] order = {3, 2, 1, 0};
        for (int role : order) {
            for (int i = 0; i < n; i++) {
                if (pairs[i * 2] == role) return i;
            }
        }
        return 0;
    }

    /**
     * HVS 开启触发的自动偏好修正：只持久化“声音质量优先”偏好，不改 qualityMode/固定码率档。
     * 避免在 L2HC 还没起流、显示档位表为空时把用户手动选的固定 640 覆盖成自适应 0（极昼D）。
     * @return true 表示偏好实际从 false 改到了 true
     */
    static boolean enableSmartQualityPreferenceFromHvs(Context ctx) {
        boolean changed = !smartQualityPreferred;
        smartQualityPreferred = true;
        int oldMode = qualityMode;
        boolean upgraded = false;
        int[] pairs = L2hcNative.nativeDisplayEntries();
        int n = pairs != null ? pairs.length / 2 : 0;
        if (pairs != null && n > 0 && qualityMode >= 0 && qualityMode < n) {
            int role = pairs[qualityMode * 2];
            // 自适应/连接/兼顾档不满足 HVS 音质要求：升级到最高声明音质档；
            // 用户手动选择的超频固定档（role=4，如 640）和已是音质档的保持不动（极昼D）。
            if (role != 3 && role != 4) {
                int mode = smartQualityMode();
                if (mode != qualityMode) {
                    setQualityMode(ctx, mode, prefs);
                    smartQualityPreferred = true;
                    upgraded = true;
                }
            }
            hvsQualityUpgradePending = false;
        } else if (n == 0 || qualityMode < 0 || qualityMode >= n) {
            // 冷启动先连 AAC 时显示表可能还是空的：等 L2HC 初始化后再按 role 补升。
            hvsQualityUpgradePending = true;
        }
        if (prefs != null) prefs.edit().putBoolean(PREF_SMART_QUALITY_PREF, true).apply();
        log("stage=smart_audio_quality event=auto_by_hvs changed_pref=" + (changed ? 1 : 0)
                + " mode=" + qualityMode + " old_mode=" + oldMode
                + " upgraded=" + (upgraded ? 1 : 0) + " entries=" + n
                + " pending=" + (hvsQualityUpgradePending ? 1 : 0));
        return changed;
    }

    /** 显示表就绪后补做 HVS 音质档升级；返回 true 表示本轮已处理完（含无需升级）。 */
    private static boolean applyPendingHvsQualityUpgrade(Context ctx) {
        if (!hvsQualityUpgradePending) return true;
        if (!HvsController.isEnabled()) {
            hvsQualityUpgradePending = false;
            return true;
        }
        int[] pairs = L2hcNative.nativeDisplayEntries();
        int n = pairs != null ? pairs.length / 2 : 0;
        if (n <= 0) return false;
        int role = (qualityMode >= 0 && qualityMode < n) ? pairs[qualityMode * 2] : -1;
        boolean needsUpgrade = (role == -1 || (role != 3 && role != 4));
        if (needsUpgrade) {
            int mode = smartQualityMode();
            if (mode != qualityMode || role == -1) {
                hvsQualityUpgradePending = false;
                setQualityMode(ctx, mode, prefs);
                smartQualityPreferred = true;
                if (prefs != null) prefs.edit().putBoolean(PREF_SMART_QUALITY_PREF, true).apply();
                log("stage=smart_audio_quality event=hvs_pending_upgrade mode=" + qualityMode
                        + " old_role=" + role + " entries=" + n);
            }
        } else {
            log("stage=smart_audio_quality event=hvs_pending_ok mode=" + qualityMode
                    + " role=" + role + " entries=" + n);
        }
        hvsQualityUpgradePending = false;
        return true;
    }

    static void schedulePendingHvsQualityUpgrade(BluetoothHost host) {
        if (!hvsQualityUpgradePending || host == null || host.handler == null) return;
        if (hvsQualityRetryScheduled) return;
        hvsQualityRetryScheduled = true;
        attemptPendingHvsQualityUpgrade(host, 0);
    }

    private static void attemptPendingHvsQualityUpgrade(BluetoothHost host, int step) {
        if (!hvsQualityUpgradePending) {
            hvsQualityRetryScheduled = false;
            return;
        }
        if (!HvsController.isEnabled()) {
            hvsQualityUpgradePending = false;
            hvsQualityRetryScheduled = false;
            return;
        }
        if (applyPendingHvsQualityUpgrade(host.context)) {
            hvsQualityRetryScheduled = false;
            return;
        }
        if (step >= HVS_QUALITY_UPGRADE_RETRY_MS.length) {
            hvsQualityRetryScheduled = false;
            log("stage=smart_audio_quality event=hvs_pending_upgrade_timeout");
            return;
        }
        host.handler.postDelayed(
                () -> attemptPendingHvsQualityUpgrade(host, step + 1),
                HVS_QUALITY_UPGRADE_RETRY_MS[step]);
    }

    static void cancelPendingHvsQualityUpgrade() {
        hvsQualityUpgradePending = false;
    }

    /**
     * 只记录智慧音频的声音质量优先/连接质量优先偏好；耳机侧设置由 SmartAudio 原厂
     * MBB 命令下发，模块这里不再改写 L2HC 码率档位、不强制切 AAC、不触发重连（极昼D）。
     */
    static void applySmartQuality(Context ctx, boolean preferred) {
        smartQualityPreferred = preferred;
        if (prefs != null) prefs.edit().putBoolean(PREF_SMART_QUALITY_PREF, preferred).apply();
        log("stage=smart_audio_quality event=applied preferred=" + preferred
                + " mode=" + qualityMode + " untouched=1 entries=" + displayEntryCount());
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
    static void setRatePreference(int rateHz) {
        rateHzCache = rateHz;  // 立即可见，堵住 apply() 异步窗口
        L2hcNative.nativeSetRateHz(rateHz);
        SharedPreferences current = prefs;
        if (current != null) current.edit().putInt(PREF_RATE_HZ, rateHz).apply();
        log("stage=l2hc_rate applied_hz=" + rateHz + " persisted=" + (current != null));
    }

    /** 仅设置运行时 native 速率，不改持久化用户偏好（HVS 目标设备 48k 隔离用，极昼D）。 */
    static void setNativeRateOnly(int rateHz) {
        L2hcNative.nativeSetRateHz(rateHz);
    }

    /** 读取采样率偏好（Hz）；0=未设置。优先用内存缓存，堵住 apply() 异步窗口。 */
    static int savedRateHz() {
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
    static int sampleRateBit(int hz) {
        switch (hz) {
            case 44100: return BluetoothCodecConfig.SAMPLE_RATE_44100;
            case 48000: return BluetoothCodecConfig.SAMPLE_RATE_48000;
            case 88200: return BluetoothCodecConfig.SAMPLE_RATE_88200;
            case 96000: return BluetoothCodecConfig.SAMPLE_RATE_96000;
            default: return BluetoothCodecConfig.SAMPLE_RATE_48000;
        }
    }

    /** AOSP SAMPLE_RATE 位组合 → 最高档 Hz；无支持位返回 0。 */
    static int highestRateHz(int rateBits) {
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
     * 主动把当前 L2HC 连接重协商到 96 kHz：从 selectable 里找到 L2HC 配置，
     * 以最高优先级写一个 96 kHz 的 preference，触发栈重协商（与 autoSelect
     * 同款 API，不动 AVDTP 链路）。用于偏好是 96k、但耳机长期断开重连后 ROM
     * 以默认 48k 建链的纠偏。返回是否真的发出了 preference。
     */
    static boolean forceRateHz(BluetoothHost host, BluetoothDevice device,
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
                int preferHz = HvsRateGuard.effectiveRateHz(device);
                log("stage=l2hc_rate observe request=" + request + " rate=" + rate
                        + " chosen_hz=" + chosenHz + " prefer_hz=" + preferHz
                        + " write=" + explicitRequest);

                // 高清空间音频开启时强制走 48 kHz，只约束 HVS 目标设备（极昼D）。
                if (HvsRateGuard.handleHvsRate(host, device, status, rate, chosenHz, request)) {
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
            HvsController.onL2hcCurrent(host, device);
            // 协商完成后把真实阶梯同步给 Settings，让开发者选项显示真实 kbps。
            broadcastState(host.context);
            if (hvsQualityUpgradePending) schedulePendingHvsQualityUpgrade(host);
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
                if (L2hcSettingsQualityBridge.ACTION_QUERY.equals(intent.getAction())) {
                    // 只读查询不能触发 setQualityMode：否则 syncSmartQualityFromMode 会把
                    // HVS 自动改成的声音质量优先按旧档位反推回连接质量优先（极昼D）。
                    broadcastState(ctx);
                    return;
                }
                // 用户显式在开发者选项改档时，以用户选择为准，取消挂起的 HVS 自动补升。
                cancelPendingHvsQualityUpgrade();
                int mode = intent.getIntExtra(L2hcSettingsQualityBridge.EXTRA_MODE, 0);
                setQualityMode(ctx, mode, prefs);
            }
        }, filter, null, host.handler, Context.RECEIVER_EXPORTED);
    }
}
