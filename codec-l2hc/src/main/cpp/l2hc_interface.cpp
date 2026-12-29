// 作者：LostMyMind
// L2HC 源编码器接口，形状仿照 SSC：一个 bind() 包装 vendor 编码器并返回
// EncoderInterface；init/cleanup/send_frames 累积 PCM 并把包 enqueue。
// 这里不挂钩任何栈内部逻辑 —— 握手在它自己的独立模块里，bind 时安装。
//

#include "l2hc_interface.h"
#include "hvs_stage.h"

#include <string.h>
#include <time.h>

#include <mutex>

#include "codec_object.h"
#include "l2hc_codec_info.h"
#include "l2hc_packet.h"
#include "l2hc_vendor.h"
#include "port_api.h"

namespace l2hc {
namespace {

using port::info;
using port::Read;
using port::Enqueue;
using port::Allocate;

// 保护编码器状态与 vendor so 调用：JNI 控制线程（set_quality_mode/init/cleanup）
// 与音频线程（send_frames/ABR）会并发访问同一 vendor state，统一串行化。
std::mutex g_codec_mutex;

constexpr uint32_t kChannels = 2;
constexpr uint32_t kBits = 24;
constexpr uint32_t kBytesPerSample = kBits / 8;
constexpr uint32_t kIntervalMs = 10;
// 发包节拍平滑（极昼D）：在栈里预置 2 帧 lookahead，吸收 A2DP enqueue 回调
// 的 19~30ms 抖动，避免回调空档把耳机 jitter buffer 抽空造成周期性瞬断。
// 代价是固定约 20ms 音频延迟；可通过开关回退到无 lookahead 的旧行为。
constexpr bool kPacingLeadOn = true;
constexpr uint32_t kPacingLeadFrames = 2;

// 码率（kbps）。阶梯不是固定的，而是由*协商到的码率掩码*生成：
// 掩码的档位表见 l2hc_codec_info.h（bit4..bit11 = 96/144/192/256/320/528/640/960）。
// 耳机通告 0x0160 = {144,192,320}，所以阶梯就是 320/192/144。
//
// 为什么要绑在掩码上：线上宣告的码率字段是掩码，编码器必须落在掩码内。
// 之前编码器固定跑 960 kbps，而宣告的是 0x0160（最高 320 kbps）——
// 对方按 320 kbps 的解码器收到 960 kbps 的码流，只能出静音。
// 参考抓包（华为真机 / 小米真机，都有声）里，实际流恰好是掩码里的最高档
// 320 kbps：400 字节/帧，RTP 包 413 字节。
//
// 开发者档位：0 = 自适应（从阶梯最高档起步，遇 ACL 拥塞沿阶梯降档，
// 长时间干净后恢复），1/2/3/4 = 阶梯的第 1/2/3/4 档。
// 阶梯来自对方的掩码，所以开发者选项里的档位永远合法。
//
uint16_t g_ladder[kBitrateLadderSize];
uint32_t g_ladder_size = 0;

// 最近一次成功 emit 一帧的单调时刻（微秒，0=从未出帧）。
// 供 Java 判断采样率切换后 reconfig 是否自愈：若切完后持续有新帧，
// 说明音频已恢复，不必再走物理断连重连（后者中断 2-3 秒更慢）。
uint64_t g_last_emit_us = 0;

// 最近一次收到非静音 PCM 块的单调时刻（微秒，0=尚无）。
// A2DP 在播放器暂停后还会继续喂约 3 秒的静音 PCM 才 suspend，
// 若用「最后一帧」计时，暂停时长会被吃掉约 2.8 秒，导致 2B58 Follow
// 的 1900ms 门槛实际变成 4~5 秒（极昼D）。
// 这里单独记录非静音块时间，供 HVS 播放起停检测使用；g_last_emit_us 语义不变。
uint64_t g_last_audible_us = 0;
bool g_pcm_silent = true;
uint64_t g_silence_start_us = 0;
uint32_t g_silence_count = 0;

bool pcm_block_is_silent(const uint8_t* data, uint32_t bytes) {
    uint32_t i = 0;
    for (; i + 8 <= bytes; i += 8) {
        uint64_t v = 0;
        memcpy(&v, data + i, sizeof(v));
        if (v != 0) return false;
    }
    for (; i < bytes; ++i) {
        if (data[i] != 0) return false;
    }
    return true;
}

// 自适应（档位 0）调参。源每 slot 写 10 ms 帧；一次 AVDT_WriteReq 失败
// 意味着 ACL 写路径拥塞。持续失败就快速降档，长时间无失败才升一档。
//
constexpr uint32_t kAbrEvalMs = 1000;      // 每秒评估一次失败差值
constexpr uint32_t kAbrDownFails = 3;      // 窗口内 >=3 次失败 => 降档
constexpr uint32_t kAbrUpTicks = 30;       // 30 秒零失败才允许升档
constexpr uint64_t kAbrCooldownUs = 60ULL * 1000 * 1000;  // 降档后 60 秒冷却

// 阶梯没建起来（还没有协商结果）时的兜底：参考抓包的 320 kbps。
constexpr uint32_t kFallbackBitrate = 320;

// 用协商到的掩码重建阶梯。掩码为空时退回 320 kbps 一档。
void build_ladder(uint16_t mask) {
    g_ladder_size = static_cast<uint32_t>(bitrate_ladder(mask, g_ladder, kBitrateLadderSize));
    if (g_ladder_size == 0) {
        g_ladder[0] = static_cast<uint16_t>(kFallbackBitrate);
        g_ladder_size = 1;
    }
}

// ---------------------------------------------------------------------------
// 开发者选项的显示表。
//
// 显示集合 = 耳机声明的所有档位 + {320, 640, 960} 中未声明的固定档，去重。
// 声明档位按其在声明集合中的位置命名：最低=连接、最高=质量、中间=兼顾；
// 只有一档时叫连接质量，两档时无「兼顾」。未声明的固定档=超频档位。
// 第一项恒为自适应，起点取声明集合的最高档（不取超频档，避免默认就超频）。
//
// 显示表与 mode 一一对应：mode N 就是 display[N]，N 越大码率越高。
// 用户选超频档会真跑该值（承担对方解码器不支持而静音的风险，已确认）。
constexpr uint32_t kDisplayCapacity = 16;  // role+kbps 对数上限
uint32_t g_display[kDisplayCapacity][2];  // [i][0]=role, [i][1]=kbps
uint32_t g_display_size = 0;

// 固定的三个「知名档」，无论耳机是否声明都会出现在显示表里（未声明=超频）。
constexpr uint16_t kFixedTiers[] = {320, 640, 960};
constexpr size_t kFixedTierCount = sizeof(kFixedTiers) / sizeof(kFixedTiers[0]);

bool ladder_has(uint16_t kbps) {
    for (uint32_t i = 0; i < g_ladder_size; ++i)
        if (g_ladder[i] == kbps) return true;
    return false;
}

void add_display(uint32_t role, uint16_t kbps) {
    if (g_display_size >= kDisplayCapacity) return;
    // 第 0 项自适应不参与去重（它的 kbps 只是起点展示，与具体档位同值也保留）。
    // 具体档位之间按码率去重：原生档先加入，超频档因此自动被挡掉。
    for (uint32_t i = 1; i < g_display_size; ++i)
        if (g_display[i][1] == kbps) return;
    g_display[g_display_size][0] = role;
    g_display[g_display_size][1] = kbps;
    ++g_display_size;
}

void build_display() {
    g_display_size = 0;
    // 第 0 项恒为自适应，kbps 记声明集合最高档（自适应起点）。
    add_display(kRoleAdaptive, g_ladder_size ? g_ladder[0] : kFallbackBitrate);
    // g_ladder 从高到低；声明档位的角色按位置定。
    // 只有一档 → 连接质量；两档 → [最高=质量, 最低=连接]；
    // 三档及以上 → 最高=质量、最低=连接、中间=兼顾。
    const uint32_t n = g_ladder_size;
    for (uint32_t i = 0; i < n; ++i) {
        uint32_t role;
        if (n == 1) role = kRoleConnection;
        else if (i == 0) role = kRoleQuality;
        else if (i + 1 == n) role = kRoleConnection;
        else role = kRoleBalanced;
        add_display(role, g_ladder[i]);
    }
    // 固定档里未声明的补成超频档（从低到高，保证显示表整体码率递增）。
    for (size_t j = 0; j < kFixedTierCount; ++j) {
        if (!ladder_has(kFixedTiers[j]))
            add_display(kRoleOverclock, kFixedTiers[j]);
    }
    // 第 1 项起按 kbps 升序排列（第 0 项自适应固定不动）。
    // 简单插入排序，条目极少（<=16）。
    for (uint32_t i = 2; i < g_display_size; ++i) {
        for (uint32_t k = i; k > 1 && g_display[k][1] < g_display[k - 1][1]; --k) {
            uint32_t r = g_display[k][0], b = g_display[k][1];
            g_display[k][0] = g_display[k - 1][0];
            g_display[k][1] = g_display[k - 1][1];
            g_display[k - 1][0] = r;
            g_display[k - 1][1] = b;
        }
    }
}

uint32_t bitrate_for_mode(uint32_t mode) {
    if (g_display_size == 0) return kFallbackBitrate;
    // 旧版本保存的高档位在档位更少的耳机上视为越界，回退到显示表第 0 项（自适应），
    // 不能静默 clamp 到最高档（否则会误跑超频/固定最高码率）。
    uint32_t index = mode < g_display_size ? mode : 0;
    return g_display[index][1];
}

// 一个 10 ms 的 PCM 块，packed 24-bit 立体声。96 kHz 下是 960*2*3 = 5760
// 字节。kMaxFrameBytes 限制的是*压缩后*的帧，不是原始 PCM，
// 所以暂存缓冲单独按余量分配。
constexpr uint32_t kMaxPcmBytes = 960 * 2 * 3;
alignas(8) uint8_t pcm[kMaxPcmBytes + 64];
uint32_t pcm_fill;

Read read_pcm;
Enqueue enqueue;
Allocate allocate = nullptr;
Packetizer packets;
uint32_t sample_rate;
uint32_t frame_samples;
uint32_t block_bytes;
uint64_t previous_tick;
uint64_t pacing_clock;      // 单调发送时钟，不受栈 tick 抖动影响
uint32_t catchup_frames;    // 诊断：在补帧 tick 里发出的帧数
bool faulted;
uint32_t quality_mode = 0;  // 原子：由控制线程写
// 自适应码率状态（仅档位 0）。active_bitrate 是编码器实际运行的速率，
// 也是 current_bitrate_bps() 上报的值。
uint32_t active_bitrate = kFallbackBitrate;  // 原子
uint32_t ladder_index = 0;                   // g_ladder 的索引
uint32_t abr_last_fail;                 // 上次评估时的 enqueue_fail() 快照
uint64_t abr_last_eval;                 // 上次评估的单调时间
uint32_t abr_clean_ticks;               // 连续无写失败的 1 秒窗口数
uint64_t abr_last_down;                 // 上次降档的时间

uint64_t now_us() {
    timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return static_cast<uint64_t>(ts.tv_sec) * 1000000ULL +
           static_cast<uint64_t>(ts.tv_nsec) / 1000ULL;
}

// 周期性 pacing 遥测的帧计数（每 1024 帧打点一次）。
uint32_t raw_read_logs;

void reset_locked() {
    pcm_fill = 0;
    __atomic_store_n(&g_last_audible_us, 0ULL, __ATOMIC_RELAXED);
    g_pcm_silent = true;
    g_silence_start_us = 0;
    previous_tick = 0;
    pacing_clock = 0;
    catchup_frames = 0;
    faulted = false;
    abr_last_eval = 0;
    abr_last_fail = 0;
    abr_clean_ticks = 0;
    abr_last_down = 0;
    packets.reset();
}

void reset() {
    std::lock_guard<std::mutex> lock(g_codec_mutex);
    reset_locked();
}

// 把一个码率应用到活编码器。由 init()、ABR tick 和 set_quality_mode() 调用。
// 在任何帧边界都安全：只有压缩帧长度变化，PCM 块大小和 MTU 不变。
//
void apply_bitrate(uint32_t kbps) {
    // 编码器还没初始化时（frame_samples == 0）不要去配置 vendor 编码器：
    // 那是 Java 层在建立连接前设置质量档位，采样率与帧长都还不完整，
    // vendor 会直接拒绝。init() 之后会用同样的码率正式配置一次。
    bool ok = (vendor_ready() && frame_samples != 0)
            ? vendor_configure(sample_rate, kBits, kChannels, frame_samples,
                               static_cast<int>(kbps))
            : true;
    if (ok) __atomic_store_n(&active_bitrate, kbps, __ATOMIC_RELAXED);
    info("l2hc_bitrate", static_cast<int>(kbps), static_cast<int>(ladder_index));
}

// 自适应模式（0）：ACL 写路径拥塞时沿阶梯降档，长时间干净才升一档。
// 固定档位不受影响。
void abr_evaluate(uint64_t now) {
    const uint32_t mode = __atomic_load_n(&quality_mode, __ATOMIC_RELAXED);
    if (mode != 0) return;
    if (abr_last_eval == 0) {
        abr_last_eval = now;
        abr_last_fail = packets.enqueue_fail();
        return;
    }
    if (now - abr_last_eval < kAbrEvalMs * 1000) return;
    const uint32_t fails = packets.enqueue_fail();
    const uint32_t delta = fails >= abr_last_fail ? fails - abr_last_fail : 0;
    abr_last_eval = now;
    abr_last_fail = fails;
    if (delta >= kAbrDownFails) {
        abr_clean_ticks = 0;
        if (ladder_index + 1 < g_ladder_size) {
            ++ladder_index;
            abr_last_down = now;
            apply_bitrate(g_ladder[ladder_index]);
        }
    } else if (delta == 0) {
        if (++abr_clean_ticks >= kAbrUpTicks &&
            (now - abr_last_down) >= kAbrCooldownUs && ladder_index > 0) {
            --ladder_index;
            abr_clean_ticks = 0;
            apply_bitrate(g_ladder[ladder_index]);
        }
    } else {
        abr_clean_ticks = 0;  // 少量失败：保持，既不升也不降
    }
}

void cleanup_locked() {
    hvs::end_stream();
    vendor_close();
    read_pcm = nullptr;
    enqueue = nullptr;
    sample_rate = 0;
    reset_locked();
}

void cleanup() {
    std::lock_guard<std::mutex> lock(g_codec_mutex);
    cleanup_locked();
}

uint32_t codec_rate(void* codec) {
    // 从解析出的 CIE 读单热 rate 掩码，而不是固定偏移。
    // select_codec() 现在把带框的配置（[0x0c][0x00][12字节CIE]）存进
    // kOta，让栈发出合法的 SET_CONFIGURATION；这会让 CIE 偏移 2 字节，
    // 于是字面的 kOta[8] 落在 codec-id 低字节（0x4c）上，
    // 它的 0x08 位被误读为 legacy 96k 掩码 —— 结果是编码器按 96 kHz 配置，
    // 而线上配置写的是 48 kHz。对方随后在约 4.5 秒时关闭码流。
    // parse() 会扫描 0xFF 标记，对带框和裸 12 字节布局都适用。
    //
    Info parsed;
    if (!codec || !parse(port::codec_object::field(codec, port::codec_object::off_ota()), &parsed))
        return 48000;
    // 按 CIE 单热掩码精确翻译 4 档（44100/48000/88200/96000）；
    // 不支持的位（如 0x01=32k）或解析失败回落到 48k。
    uint32_t rate = rate_from_mask(parsed.rate_mask);
    return rate ? rate : 48000;
}

// 协商到的码率掩码。它和采样率来自同一块 CIE —— 线上宣告什么，
// 编码器就必须在什么范围里跑。
uint16_t codec_bitrate_mask(void* codec) {
    if (!codec) return kDefaultBitrateMask;
    Info parsed;
    if (!parse(port::codec_object::field(codec, port::codec_object::off_ota()), &parsed))
        return kDefaultBitrateMask;
    return max_bitrate(parsed.bitrate) ? parsed.bitrate : kDefaultBitrateMask;
}

void init(const port::PeerParams* peer, void* codec, Read read, Enqueue write) {
    std::lock_guard<std::mutex> lock(g_codec_mutex);
    cleanup_locked();
    if (!vendor_open()) return;
    sample_rate = codec_rate(codec);
    frame_samples = sample_rate >= 88200 ? 960 : 480;
    block_bytes = frame_samples * kChannels * kBytesPerSample;
    const uint16_t mtu = peer && peer->mtu >= 128 ? peer->mtu : 672;
    // 码率阶梯由协商到的掩码生成；显示表 = 声明档位 + 未声明的固定档(超频)。
    build_ladder(codec_bitrate_mask(codec));
    build_display();
    uint32_t mode = __atomic_load_n(&quality_mode, __ATOMIC_RELAXED);
    if (g_display_size > 0 && mode >= g_display_size) {
        // 档位数变少时把旧的越界档位真正归零，保证自适应语义（mode=0）而不是按固定档跑。
        mode = 0;
        __atomic_store_n(&quality_mode, 0U, __ATOMIC_RELAXED);
    }
    const uint32_t bitrate = bitrate_for_mode(mode);
    if (!vendor_configure(sample_rate, static_cast<int>(kBits), static_cast<int>(kChannels),
                          static_cast<int>(frame_samples), static_cast<int>(bitrate))) {
        cleanup_locked();
        return;
    }
    read_pcm = read;
    enqueue = write;
    packets = Packetizer(mtu, allocate, write);
    port::note_l2hc_encoder_rate(sample_rate);
    // 每个会话从档位的基准速率起步；自适应沿最高档向下走，固定档原地不动。
    //
    ladder_index = 0;
    __atomic_store_n(&active_bitrate, bitrate, __ATOMIC_RELAXED);
    reset_locked();
    hvs::begin_stream(sample_rate);
    info("l2hc_encoder_init", static_cast<int>(sample_rate), static_cast<int>(frame_samples));
    // 协商结果单独打一行，便于核对「宣告的」与「实跑的」是否一致。
    info("l2hc_encoder_bitrate", static_cast<int>(bitrate),
         static_cast<int>(codec_bitrate_mask(codec)));
}

uint64_t interval_ms() { return kIntervalMs; }
int effective_frame_size() {
    std::lock_guard<std::mutex> lock(g_codec_mutex);
    return static_cast<int>(packets.capacity());
}

void send_frames(uint64_t /*timestamp_us*/) {
    // 现在按单调墙钟做 pacing；故意忽略栈的 timestamp 参数，
    // 因为它 19 ms 的抖动会造成欠载。
    std::lock_guard<std::mutex> lock(g_codec_mutex);
    if (!vendor_ready() || !read_pcm || !enqueue || faulted) return;
    if (block_bytes == 0 || block_bytes > sizeof(pcm)) return;

    // Android 17 的 A2DP enqueue tick 并不是稳定的 10 ms：实测约 92 次/秒，
    // 每约 13 个 tick 有一个 19 ms 的空档（logcat 与 btsnoop 一致）。
    // 因此每次回调发一帧只会得到约 92 帧/秒，而 RTP 每帧推进 480 采样 ->
    // 约 44.7k 采样/秒，低于对方的 48 kHz 时钟。
    // 这 7% 的缺口每隔几秒就把耳机 jitter buffer 抽空
    // （就是听到的「每 4 秒断一下」）。
    //
    // 改成按单调墙钟 pacing：每次回调按实际经过的 10 ms slot 数发帧。
    // 栈在漏掉的 tick 上没读，FMQ 里多缓冲的 PCM 正好拿来补上。
    // 由于 AudioTrack 是实时写入，这会精确收敛到 100 帧/秒 = 48 kHz，
    // 而且绝不会给没发出的音频推进 RTP。
    //
    const uint64_t now = now_us();
    if (pacing_clock == 0) pacing_clock = now;
    uint64_t elapsed = now > pacing_clock ? now - pacing_clock : 0;
    const uint64_t slot = static_cast<uint64_t>(kIntervalMs) * 1000;
    // 长时间停顿（AVRCP 暂停 / codec 重启）不能一口气倒出一堆陈旧帧。
    // 重新锚定到当前时刻，只发一帧新鲜帧。
    const bool resumed_after_pause = elapsed > 100 * 1000;
    if (resumed_after_pause) {
        pacing_clock = now;
        elapsed = 0;
    }
    const uint64_t lead = kPacingLeadOn
            ? static_cast<uint64_t>(kPacingLeadFrames) * slot : 0;
    const uint64_t target = now + lead;
    const uint64_t ahead = target > pacing_clock ? target - pacing_clock : 0;
    // 用四舍五入而不是向下取整，把 19ms tick 留下的 9ms 残差及时补回来；
    // lead 则让栈里始终有 2 帧可发，回调短暂停顿时空气链路不会出现空档。
    uint32_t due = resumed_after_pause
            ? 1 : static_cast<uint32_t>((ahead + slot / 2) / slot);
    if (due == 0) return;
    if (due > 4) due = 4;  // 限制单次回调的补帧量

    uint32_t emitted = 0;
    for (uint32_t i = 0; i < due; ++i) {
        if (pcm_fill < block_bytes) {
            const uint32_t want = block_bytes - pcm_fill;
            const uint32_t got = read_pcm(pcm + pcm_fill, want);
            if (got > want) {  // 绝不信任外部回调返回的计数
                faulted = true;
                return;
            }
            ++raw_read_logs;  // pacing 遥测的帧计数
            pcm_fill += got;
            if (pcm_fill < block_bytes) break;  // 真的短读：保留部分数据，不推进时钟
        }

        // 静音块只用于 HVS 播放起停计时：A2DP 暂停后的尾部静音不算播放。
        if (pcm_block_is_silent(pcm, block_bytes)) {
            if (!g_pcm_silent) {
                g_pcm_silent = true;
                g_silence_start_us = now;
                ++g_silence_count;
                info("pcm_silence", 1, static_cast<int>(g_silence_count));
            }
        } else {
            if (g_pcm_silent) {
                if (g_silence_start_us != 0) {
                    const uint64_t gap_ms = now > g_silence_start_us
                            ? (now - g_silence_start_us) / 1000 : 0;
                    info("pcm_silence", 0, static_cast<int>(gap_ms));
                }
                g_pcm_silent = false;
                g_silence_start_us = 0;
            }
            __atomic_store_n(&g_last_audible_us, now, __ATOMIC_RELAXED);
        }

        alignas(8) uint8_t spatial_pcm[kMaxPcmBytes];
        const uint8_t* encode_pcm = pcm;
        if (hvs::process_24bit(pcm, spatial_pcm,
                               block_bytes / (kChannels * kBytesPerSample), sample_rate)) {
            encode_pcm = spatial_pcm;
        }
        alignas(8) uint8_t out[kMaxFrameBytes];
        const int size = vendor_encode(encode_pcm, block_bytes, out, sizeof(out));
        pcm_fill = 0;
        if (size <= 0) {
            faulted = true;
            info("l2hc_encode_error", size, 0);
            return;
        }
        if (!packets.emit(out, static_cast<size_t>(size), block_bytes, frame_samples)) {
            faulted = true;
            info("l2hc_emit_error", size, 0);
            return;
        }
        ++emitted;
        __atomic_store_n(&g_last_emit_us, now, __ATOMIC_RELAXED);
    }

    // 按实际上线的帧数推进。如果 PCM 短读让我们提前停下，
    // pacing_clock 会滞后，下次回调补上 —— RTP 时间绝不会记到未发出的音频上。
    //
    if (emitted) {
        pacing_clock += static_cast<uint64_t>(emitted) * slot;
        catchup_frames += (emitted - 1);
        // 周期性 pacing 遥测：健康流收敛后 catchup 应接近零；
        // 数值很大说明栈仍在跳 tick，补帧正在起作用。
        //
        if ((raw_read_logs & 0x3ff) == 0)
            info("pacing", static_cast<int>(emitted), static_cast<int>(catchup_frames));
        // 自适应码率只在音频真正流动时起作用。
        abr_evaluate(now);
    }
}

void set_transmit_queue_length(size_t) {}

const port::EncoderInterface kInterface{
    init, cleanup, reset, reset, interval_ms, effective_frame_size,
    send_frames, set_transmit_queue_length,
};

}  // namespace

void set_quality_mode(uint32_t mode) {
    std::lock_guard<std::mutex> lock(g_codec_mutex);
    // 显示表条目数可变（声明档 + 超频档）；先做容量保护，显示表已建立时
    // 对越界档位直接归零为自适应。
    uint32_t safe = mode < kDisplayCapacity ? mode : 0U;
    if (g_display_size > 0 && safe >= g_display_size) safe = 0U;
    __atomic_store_n(&quality_mode, safe, __ATOMIC_RELAXED);
    // 当流正在播放时，开发者选项的改动应当无需重连就能听到。
    // 重置自适应状态并立即应用新的基准速率；下次会话 init() 也会重新应用。
    //
    ladder_index = 0;
    abr_clean_ticks = 0;
    abr_last_down = 0;
    abr_last_eval = 0;
    if (vendor_ready()) apply_bitrate(bitrate_for_mode(safe));
}

int32_t current_bitrate_bps() {
    return static_cast<int32_t>(__atomic_load_n(&active_bitrate, __ATOMIC_RELAXED)) * 1000;
}

size_t bitrate_ladder_snapshot(uint16_t* out, size_t capacity) {
    std::lock_guard<std::mutex> lock(g_codec_mutex);
    const uint32_t n = g_ladder_size;
    const size_t count = n < capacity ? static_cast<size_t>(n) : capacity;
    if (out) {
        for (size_t i = 0; i < count; ++i) out[i] = g_ladder[i];
    }
    return count;
}

size_t display_entries_snapshot(uint32_t* out, size_t capacity) {
    std::lock_guard<std::mutex> lock(g_codec_mutex);
    const size_t count = g_display_size < capacity ? static_cast<size_t>(g_display_size) : capacity;
    for (size_t i = 0; i < count; ++i) {
        out[i * 2] = g_display[i][0];
        out[i * 2 + 1] = g_display[i][1];
    }
    return count;  // 项数；调用方按 2*count 读 uint32
}

uint32_t bitrate_for_display_mode(uint32_t mode) {
    std::lock_guard<std::mutex> lock(g_codec_mutex);
    if (g_display_size == 0) return kFallbackBitrate;
    uint32_t index = mode < g_display_size ? mode : 0;
    return g_display[index][1];
}

uint32_t active_bitrate_kbps() {
    return __atomic_load_n(&active_bitrate, __ATOMIC_RELAXED);
}

// 距最近一帧输出的毫秒数；从未出帧返回 0xffffffff。
// Java 在采样率切换后轮询：数值持续很小说明 reconfig 已自愈，
// 长时间不回落说明栈停了 PCM 采集线程、需要物理重连兜底。
uint32_t ms_since_last_frame() {
    const uint64_t last = __atomic_load_n(&g_last_emit_us, __ATOMIC_RELAXED);
    if (last == 0) return 0xffffffffu;
    const uint64_t now = now_us();
    if (now <= last) return 0;
    const uint64_t delta_ms = (now - last) / 1000;
    return delta_ms > 0xffffffffull ? 0xffffffffu : static_cast<uint32_t>(delta_ms);
}

uint32_t ms_since_last_audible() {
    const uint64_t last = __atomic_load_n(&g_last_audible_us, __ATOMIC_RELAXED);
    if (last == 0) return 0xffffffffu;
    const uint64_t now = now_us();
    if (now <= last) return 0;
    const uint64_t delta_ms = (now - last) / 1000;
    return delta_ms > 0xffffffffull ? 0xffffffffu : static_cast<uint32_t>(delta_ms);
}

const port::EncoderInterface* bind(const port::StackApi& stack) {
    std::lock_guard<std::mutex> lock(g_codec_mutex);
    if (!stack.allocate || !vendor_open()) {
        info("l2hc_vendor_unavailable", 0, 0);
        return nullptr;
    }
    allocate = stack.allocate;
    return &kInterface;
}

}  // namespace l2hc
