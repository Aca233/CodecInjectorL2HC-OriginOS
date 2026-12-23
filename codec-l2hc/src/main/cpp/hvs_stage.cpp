// 作者：极昼D
// 华为高清空间音频 HVS 1.5 薄封装实现。
#include "hvs_stage.h"
#include "hvs_jni_bridge.h"

#include <android/log.h>
#include <dlfcn.h>
#include <math.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include <mutex>

namespace l2hc {
namespace hvs {
namespace {

#define HVS_LOGI(...) __android_log_print(ANDROID_LOG_INFO, "CodecInjector", __VA_ARGS__)
#define HVS_LOGW(...) __android_log_print(ANDROID_LOG_WARN, "CodecInjector", __VA_ARGS__)

constexpr size_t kBlockFrames = 256;
constexpr size_t kFifoFrames = 4096;
constexpr size_t kBlobSize = 0x3a58;
constexpr size_t kParamBytes = 0x3a48;
constexpr size_t kChannels = 2;
constexpr uint32_t kSampleRate = 48000;
constexpr int kRoomCount = 25;

struct HvsSize {
    uint32_t state_size;
    uint32_t scratch_size;
};

struct HvsApplyArg {
    int32_t* in;
    int32_t* out;
    uint32_t sample_rate;
    uint16_t reserved0;
    int16_t channels;
    int16_t extra_channels;
    int16_t sentinel;
    float quat[4];
    uint8_t reserved1[20];
    uint8_t meta[10 * 60];
};
static_assert(sizeof(HvsApplyArg) == 0x298, "HvsApplyArg layout mismatch");
static_assert(offsetof(HvsApplyArg, quat) == 0x1c, "HvsApplyArg quat offset mismatch");
static_assert(offsetof(HvsApplyArg, meta) == 0x40, "HvsApplyArg meta offset mismatch");

using GetVersionFn = int (*)(void*);
using GetSizeFn = int (*)(HvsSize*);
using InitFn = int (*)(void*, void*);
using SetParaFn = int (*)(void*, void*, const void*);
using ApplyFn = int (*)(void*, void*, HvsApplyArg*);

std::mutex g_lock;
void* g_lib = nullptr;
GetVersionFn g_get_version = nullptr;
GetSizeFn g_get_size = nullptr;
InitFn g_init = nullptr;
SetParaFn g_set_para = nullptr;
ApplyFn g_apply = nullptr;

void* g_fwin = nullptr;
void* g_fwout = nullptr;
size_t g_state_size = 0;
size_t g_multich_offset = 0;
bool g_multich_search_done = false;
float g_diag_peak_l = 0.0f;
float g_diag_peak_r = 0.0f;
uint32_t g_diag_near_l = 0;
uint32_t g_diag_near_r = 0;
uint32_t g_diag_blocks = 0;

void* g_state = nullptr;
void* g_scratch = nullptr;
uint8_t* g_hrtf = nullptr;
size_t g_hrtf_len = 0;
uint8_t* g_reverb = nullptr;
size_t g_reverb_len = 0;
alignas(8) uint8_t g_config[kBlobSize];
bool g_ready = false;
bool g_enabled = false;
bool g_stream_active = false;
bool g_prefilled = false;
int g_mode = 2;
int g_room = 0;
int g_loaded_room = -1;
int g_warned_rate = 0;
int g_warned_room = -2;
int g_warned_apply = 0;
float g_quat[4] = {1.0f, 0.0f, 0.0f, 0.0f};
bool g_log_quat_after_recenter = false;

int32_t g_in_fifo[kFifoFrames * kChannels];
size_t g_in_frames = 0;
int32_t g_out_fifo[kFifoFrames * kChannels];
size_t g_out_frames = 0;

void* alloc_aligned(size_t size) {
    void* p = nullptr;
    const size_t rounded = (size + 63u) & ~static_cast<size_t>(63u);
    if (posix_memalign(&p, 64, rounded) != 0) return nullptr;
    memset(p, 0, rounded);
    return p;
}

bool sibling_path(const char* name, char* out, size_t capacity) {
    Dl_info info{};
    if (!dladdr(reinterpret_cast<void*>(&process_24bit), &info) || !info.dli_fname) return false;
    const char* slash = strrchr(info.dli_fname, '/');
    if (!slash) return false;
    const size_t dir = static_cast<size_t>(slash - info.dli_fname) + 1;
    const size_t n = strlen(name);
    if (dir + n + 1 > capacity) return false;
    memcpy(out, info.dli_fname, dir);
    memcpy(out + dir, name, n + 1);
    return true;
}

bool sibling_dir(const char* name, char* out, size_t capacity) {
    Dl_info info{};
    if (!dladdr(reinterpret_cast<void*>(&process_24bit), &info) || !info.dli_fname) return false;
    const char* slash = strrchr(info.dli_fname, '/');
    if (!slash) return false;
    const size_t dir = static_cast<size_t>(slash - info.dli_fname) + 1;
    const size_t n = strlen(name);
    if (dir + n + 1 > capacity) return false;
    memcpy(out, info.dli_fname, dir);
    memcpy(out + dir, name, n + 1);
    return true;
}

void reset_stream_locked() {
    g_in_frames = 0;
    g_out_frames = 0;
    g_prefilled = false;
}

void free_assets_locked() {
    free(g_hrtf);
    g_hrtf = nullptr;
    g_hrtf_len = 0;
    free(g_reverb);
    g_reverb = nullptr;
    g_reverb_len = 0;
    g_loaded_room = -1;
    memset(g_config, 0, sizeof(g_config));
}

void close_locked() {
    free_assets_locked();
    free(g_state);
    g_state = nullptr;
    free(g_scratch);
    g_scratch = nullptr;
    if (g_lib) dlclose(g_lib);
    g_lib = nullptr;
    g_get_version = nullptr;
    g_get_size = nullptr;
    g_init = nullptr;
    g_set_para = nullptr;
    g_apply = nullptr;
    g_fwin = nullptr;
    g_fwout = nullptr;
    g_multich_offset = 0;
    g_multich_search_done = false;
    g_state_size = 0;
    g_ready = false;
    reset_stream_locked();
}

bool load_library_locked() {
    if (g_lib) return true;
    char sibling[512];
    const char* candidates[3];
    int count = 0;
    candidates[count++] = "/data/misc/bluetooth/libaudio_hvs_1_5.so";
    if (sibling_path("libaudio_hvs_1_5.so", sibling, sizeof(sibling))) {
        candidates[count++] = sibling;
    }
    candidates[count++] = "/data/local/tmp/libaudio_hvs_1_5.so";

    for (int i = 0; i < count; ++i) {
        void* handle = dlopen(candidates[i], RTLD_NOW | RTLD_LOCAL);
        if (!handle) {
            const char* err = dlerror();
            HVS_LOGW("stage=hvs event=dlopen_failed path=%s err=%s", candidates[i], err ? err : "?");
            continue;
        }
        auto gv = reinterpret_cast<GetVersionFn>(dlsym(handle, "AudioHvsGetVersion"));
        auto gs = reinterpret_cast<GetSizeFn>(dlsym(handle, "AudioHvsGetSize"));
        auto in = reinterpret_cast<InitFn>(dlsym(handle, "AudioHvsInit"));
        auto sp = reinterpret_cast<SetParaFn>(dlsym(handle, "AudioHvsSetPara"));
        auto ap = reinterpret_cast<ApplyFn>(dlsym(handle, "AudioHvsApply"));
        if (!gs || !in || !sp || !ap) {
            HVS_LOGW("stage=hvs event=symbol_missing path=%s", candidates[i]);
            dlclose(handle);
            continue;
        }
        g_lib = handle;
        g_get_version = gv;
        g_get_size = gs;
        g_init = in;
        g_set_para = sp;
        g_apply = ap;
        g_fwin = dlsym(handle, "g_fwin");
        g_fwout = dlsym(handle, "g_fwout");
        g_multich_offset = 0;
        g_multich_search_done = false;
        if (!g_fwin || !g_fwout) {
            HVS_LOGW("stage=hvs event=window_symbol_missing fwin=%p fwout=%p", g_fwin, g_fwout);
        }
        HVS_LOGI("stage=hvs event=lib_loaded path=%s", candidates[i]);
        return true;
    }
    return false;
}

bool read_asset_locked(const char* name, uint8_t** out, size_t* out_len) {
    char path[640];
    const char* dirs[4];
    char sibling[512];
    int count = 0;
    dirs[count++] = "/data/misc/bluetooth/hvs";
    if (sibling_dir("hvs", sibling, sizeof(sibling))) dirs[count++] = sibling;
    dirs[count++] = "/data/misc/bluetooth";
    dirs[count++] = "/data/local/tmp/hvs";

    for (int i = 0; i < count; ++i) {
        const int n = snprintf(path, sizeof(path), "%s/%s", dirs[i], name);
        if (n <= 0 || static_cast<size_t>(n) >= sizeof(path)) continue;
        FILE* f = fopen(path, "rb");
        if (!f) continue;
        if (fseek(f, 0, SEEK_END) != 0) { fclose(f); continue; }
        const long size = ftell(f);
        if (size <= 0 || size > (64L << 20)) { fclose(f); continue; }
        rewind(f);
        uint8_t* buf = static_cast<uint8_t*>(malloc(static_cast<size_t>(size)));
        if (!buf) { fclose(f); return false; }
        const size_t got = fread(buf, 1, static_cast<size_t>(size), f);
        fclose(f);
        if (got != static_cast<size_t>(size)) { free(buf); continue; }
        *out = buf;
        *out_len = got;
        HVS_LOGI("stage=hvs event=asset_loaded name=%s size=%zu path=%s", name, got, path);
        return true;
    }
    HVS_LOGW("stage=hvs event=asset_missing name=%s", name);
    return false;
}

bool ensure_room_locked() {
    if (g_loaded_room == g_room) return true;
    char name[64];
    snprintf(name, sizeof(name), "room_%02d.bin", g_room);
    uint8_t* blob = nullptr;
    size_t blob_len = 0;
    if (!read_asset_locked(name, &blob, &blob_len)) return false;
    if (blob_len != kBlobSize) {
        HVS_LOGW("stage=hvs event=room_size_bad room=%d size=%zu", g_room, blob_len);
        free(blob);
        return false;
    }
    memcpy(g_config, blob, kBlobSize);
    free(blob);
    const uint64_t hp = reinterpret_cast<uint64_t>(g_hrtf);
    const uint64_t rp = reinterpret_cast<uint64_t>(g_reverb);
    memcpy(g_config + kParamBytes, &hp, sizeof(hp));
    memcpy(g_config + kParamBytes + 8, &rp, sizeof(rp));
    const int rc = g_set_para(g_state, g_scratch, g_config);
    if (rc != 0) {
        HVS_LOGW("stage=hvs event=setpara_failed room=%d rc=%d", g_room, rc);
        return false;
    }
    g_loaded_room = g_room;
    HVS_LOGI("stage=hvs event=room_loaded room=%d", g_room);
    return true;
}

bool ensure_init_locked() {
    if (g_ready) return true;
    if (!load_library_locked()) return false;
    if (!g_hrtf && !read_asset_locked("hrtfConfig.bin", &g_hrtf, &g_hrtf_len)) return false;
    if (!g_reverb && !read_asset_locked("reverbConfig.bin", &g_reverb, &g_reverb_len)) return false;
    HvsSize size{};
    const int sr = g_get_size(&size);
    if (sr != 0 || size.state_size == 0 || size.scratch_size == 0 ||
        size.state_size > (64u << 20) || size.scratch_size > (128u << 20)) {
        HVS_LOGW("stage=hvs event=getsize_failed rc=%d state=%u scratch=%u",
                 sr, size.state_size, size.scratch_size);
        return false;
    }
    g_state = alloc_aligned(size.state_size);
    g_state_size = size.state_size;
    g_scratch = alloc_aligned(size.scratch_size);
    if (!g_state || !g_scratch) {
        HVS_LOGW("stage=hvs event=alloc_failed state=%u scratch=%u",
                 size.state_size, size.scratch_size);
        close_locked();
        return false;
    }
    const int ir = g_init(g_state, g_scratch);
    if (ir != 0) {
        HVS_LOGW("stage=hvs event=init_failed rc=%d", ir);
        close_locked();
        return false;
    }
    g_ready = true;
    HVS_LOGI("stage=hvs event=init_ok state=%u scratch=%u hrtf=%zu reverb=%zu",
             size.state_size, size.scratch_size, g_hrtf_len, g_reverb_len);
    return true;
}

// HVS 1.5 的 MultiCh 子上下文位于 state 内（magic 0xA0CBA0CB）；
// 切换房间后 SetPara 不会把该子上下文里的 g_fwin/g_fwout 窗口指针补回
// （Apply 的过门路径会清空它们），快速连续切房间后下一次 Apply 会解引用
// 空指针导致蓝牙进程 SIGSEGV。每次 Apply 前把两个只读窗口表指针恢复。
void restore_upmix_window_tables_locked() {
    if (!g_fwin || !g_fwout || !g_state || g_state_size < 0x1ea8) return;
    if (!g_multich_search_done) {
        g_multich_search_done = true;
        const uint8_t* base = static_cast<const uint8_t*>(g_state);
        for (size_t off = 0; off + 0x1ea8 <= g_state_size; off += 4) {
            uint32_t magic = 0;
            memcpy(&magic, base + off, sizeof(magic));
            if (magic == 0xA0CBA0CBu) {
                g_multich_offset = off;
                break;
            }
        }
        if (g_multich_offset == 0) {
            HVS_LOGW("stage=hvs event=multich_ctx_missing");
            return;
        }
        HVS_LOGI("stage=hvs event=multich_ctx offset=0x%zx", g_multich_offset);
    }
    uint8_t* sub = static_cast<uint8_t*>(g_state) + g_multich_offset;
    const uint64_t fwin = reinterpret_cast<uint64_t>(g_fwin);
    const uint64_t fwout = reinterpret_cast<uint64_t>(g_fwout);
    memcpy(sub + 0x1e98, &fwin, sizeof(fwin));
    memcpy(sub + 0x1ea0, &fwout, sizeof(fwout));
}

bool apply_block_locked(const int32_t* in, int32_t* out) {
    HvsApplyArg arg{};
    arg.in = const_cast<int32_t*>(in);
    arg.out = out;
    arg.sample_rate = kSampleRate;
    arg.channels = static_cast<int16_t>(kChannels);
    arg.extra_channels = 0;
    arg.sentinel = static_cast<int16_t>(0xffff);
    if (g_mode == 1) {
        for (int i = 0; i < 4; ++i) arg.quat[i] = g_quat[i];
    } else {
        arg.quat[0] = 1.0f;
    }
    for (size_t c = 0; c < kChannels; ++c) {
        uint8_t* meta = arg.meta + c * 60;
        const uint16_t active = 1;
        const float gain = 1.0f;
        memcpy(meta, &active, sizeof(active));
        memcpy(meta + 28, &gain, sizeof(gain));
    }
    restore_upmix_window_tables_locked();
    const int rc = g_apply(g_state, g_scratch, &arg);
    if (rc != 0) {
        if (g_warned_apply != rc) {
            g_warned_apply = rc;
            HVS_LOGW("stage=hvs event=apply_failed rc=%d", rc);
        }
        return false;
    }
    return true;
}

bool push_in_locked(const uint8_t* in, size_t frames) {
    if (g_in_frames + frames > kFifoFrames) {
        HVS_LOGW("stage=hvs event=in_overflow frames=%zu buffered=%zu", frames, g_in_frames);
        return false;
    }
    int32_t* dst = g_in_fifo + g_in_frames * kChannels;
    for (size_t i = 0; i < frames; ++i) {
        const uint8_t* p = in + i * 6;
        const uint32_t l = (static_cast<uint32_t>(p[0]) << 8) |
                           (static_cast<uint32_t>(p[1]) << 16) |
                           (static_cast<uint32_t>(p[2]) << 24);
        const uint32_t r = (static_cast<uint32_t>(p[3]) << 8) |
                           (static_cast<uint32_t>(p[4]) << 16) |
                           (static_cast<uint32_t>(p[5]) << 24);
        dst[i * 2] = static_cast<int32_t>(l);
        dst[i * 2 + 1] = static_cast<int32_t>(r);
    }
    g_in_frames += frames;
    return true;
}

bool push_out_locked(const int32_t* out, size_t frames) {
    if (g_out_frames + frames > kFifoFrames) {
        HVS_LOGW("stage=hvs event=out_overflow frames=%zu buffered=%zu", frames, g_out_frames);
        return false;
    }
    memcpy(g_out_fifo + g_out_frames * kChannels, out, frames * kChannels * sizeof(int32_t));
    g_out_frames += frames;
    return true;
}

void pop_in_locked(size_t frames) {
    const size_t remain = g_in_frames - frames;
    if (remain) memmove(g_in_fifo, g_in_fifo + frames * kChannels, remain * kChannels * sizeof(int32_t));
    g_in_frames = remain;
}

void pop_out_locked(size_t frames) {
    const size_t remain = g_out_frames - frames;
    if (remain) memmove(g_out_fifo, g_out_fifo + frames * kChannels, remain * kChannels * sizeof(int32_t));
    g_out_frames = remain;
}

int32_t clamp24(int32_t v) {
    // v 是 24-bit 左对齐的 int32（低 8 位为 0）：右移 8 后饱和到 signed 24-bit。
    int32_t s = v >> 8;
    if (s > 0x7fffff) s = 0x7fffff;
    if (s < -0x800000) s = -0x800000;
    return s;
}

}  // namespace

void set_enabled(bool on) {
    std::lock_guard<std::mutex> lock(g_lock);
    if (on) {
        if (!ensure_init_locked()) {
            g_enabled = false;
            HVS_LOGW("stage=hvs event=enable_failed");
            return;
        }
        g_enabled = true;
        reset_stream_locked();
        HVS_LOGI("stage=hvs event=enabled mode=%d room=%d", g_mode, g_room);
    } else {
        g_enabled = false;
        reset_stream_locked();
        HVS_LOGI("stage=hvs event=disabled");
    }
}

bool enabled() {
    std::lock_guard<std::mutex> lock(g_lock);
    return g_enabled;
}

void set_mode(int m) {
    std::lock_guard<std::mutex> lock(g_lock);
    if (m != 1 && m != 2) return;
    g_mode = m;
    HVS_LOGI("stage=hvs event=mode mode=%d", g_mode);
}

int mode() {
    std::lock_guard<std::mutex> lock(g_lock);
    return g_mode;
}

void set_room(int r) {
    std::lock_guard<std::mutex> lock(g_lock);
    if (r < 0 || r >= kRoomCount) return;
    g_room = r;
    HVS_LOGI("stage=hvs event=room_pending room=%d", g_room);
}

int room() {
    std::lock_guard<std::mutex> lock(g_lock);
    return g_room;
}

void set_quaternion(float w, float x, float y, float z) {
    std::lock_guard<std::mutex> lock(g_lock);
    const float n = sqrtf(w * w + x * x + y * y + z * z);
    if (n > 1e-6f) {
        g_quat[0] = w / n;
        g_quat[1] = x / n;
        g_quat[2] = y / n;
        g_quat[3] = z / n;
    } else {
        g_quat[0] = 1.0f;
        g_quat[1] = g_quat[2] = g_quat[3] = 0.0f;
    }
    if (g_log_quat_after_recenter) {
        g_log_quat_after_recenter = false;
        HVS_LOGI("stage=hvs event=q_after_recenter w=%.4f x=%.4f y=%.4f z=%.4f",
                 g_quat[0], g_quat[1], g_quat[2], g_quat[3]);
    }
}

void begin_stream(uint32_t sample_rate) {
    bool notify = false;
    {
        std::lock_guard<std::mutex> lock(g_lock);
        (void)sample_rate;
        reset_stream_locked();
        // 编码器 init 每次都会先 cleanup；只有真正从停止进入播放时才通知开始，
        // 避免 cleanup→begin 的同一次 init 被当成一次 stop+start 而吞掉 2B58 归零。
        if (!g_stream_active) {
            g_stream_active = true;
            notify = true;
        }
    }
    if (notify) notify_hvs_stream_state(true);
}

void end_stream() {
    bool notify = false;
    {
        std::lock_guard<std::mutex> lock(g_lock);
        reset_stream_locked();
        if (g_stream_active) {
            g_stream_active = false;
            notify = true;
        }
    }
    if (notify) notify_hvs_stream_state(false);
}

bool recenter() {
    std::lock_guard<std::mutex> lock(g_lock);
    g_quat[0] = 1.0f;
    g_quat[1] = g_quat[2] = g_quat[3] = 0.0f;
    reset_stream_locked();
    g_log_quat_after_recenter = true;
    if (!g_ready || !g_state || !g_scratch) {
        HVS_LOGI("stage=hvs event=recenter ready=0");
        return true;
    }
    const int ir = g_init(g_state, g_scratch);
    if (ir != 0) {
        HVS_LOGW("stage=hvs event=recenter_init_failed rc=%d", ir);
        return false;
    }
    g_loaded_room = -1;
    g_multich_offset = 0;
    g_multich_search_done = false;
    const bool room_ok = ensure_room_locked();
    restore_upmix_window_tables_locked();
    HVS_LOGI("stage=hvs event=recenter ready=1 room=%d room_ok=%d", g_room, room_ok ? 1 : 0);
    return room_ok;
}

bool process_24bit(const uint8_t* in, uint8_t* out, size_t frames, uint32_t sample_rate) {
    std::lock_guard<std::mutex> lock(g_lock);
    if (!g_enabled || !in || !out || frames == 0) return false;
    if (sample_rate != kSampleRate) {
        if (g_warned_rate != static_cast<int>(sample_rate)) {
            g_warned_rate = static_cast<int>(sample_rate);
            HVS_LOGW("stage=hvs event=unsupported_rate rate=%u", sample_rate);
        }
        return false;
    }
    if (!ensure_init_locked()) return false;
    if (!ensure_room_locked()) {
        if (g_warned_room != g_room) {
            g_warned_room = g_room;
            HVS_LOGW("stage=hvs event=room_unavailable room=%d", g_room);
        }
        return false;
    }
    if (!g_prefilled) {
        // HVS 第一块输出全 0（启动预延迟）；预填 256 帧静音，保证启动阶段输出连续且帧数不乱。
        if (g_out_frames + kBlockFrames > kFifoFrames) return false;
        memmove(g_out_fifo + kBlockFrames * kChannels, g_out_fifo,
                g_out_frames * kChannels * sizeof(int32_t));
        memset(g_out_fifo, 0, kBlockFrames * kChannels * sizeof(int32_t));
        g_out_frames += kBlockFrames;
        g_prefilled = true;
    }
    if (!push_in_locked(in, frames)) {
        reset_stream_locked();
        return false;
    }
    int32_t block_in[kBlockFrames * kChannels];
    int32_t block_out[kBlockFrames * kChannels];
    while (g_in_frames >= kBlockFrames) {
        memcpy(block_in, g_in_fifo, sizeof(block_in));
        if (!apply_block_locked(block_in, block_out)) {
            reset_stream_locked();
            return false;
        }
        pop_in_locked(kBlockFrames);
        if (!push_out_locked(block_out, kBlockFrames)) {
            reset_stream_locked();
            return false;
        }
    }
    if (g_out_frames < frames) {
        HVS_LOGW("stage=hvs event=out_underflow need=%zu have=%zu", frames, g_out_frames);
        reset_stream_locked();
        return false;
    }
    const double near_threshold = 0.97 * 2147483648.0;
    for (size_t i = 0; i < frames; ++i) {
        const int32_t raw_l = g_out_fifo[i * 2];
        const int32_t raw_r = g_out_fifo[i * 2 + 1];
        const float peak_l = static_cast<float>(fabs(static_cast<double>(raw_l)) / 2147483648.0);
        const float peak_r = static_cast<float>(fabs(static_cast<double>(raw_r)) / 2147483648.0);
        if (peak_l > g_diag_peak_l) g_diag_peak_l = peak_l;
        if (peak_r > g_diag_peak_r) g_diag_peak_r = peak_r;
        if (fabs(static_cast<double>(raw_l)) >= near_threshold) ++g_diag_near_l;
        if (fabs(static_cast<double>(raw_r)) >= near_threshold) ++g_diag_near_r;
        const int32_t l = clamp24(raw_l);
        const int32_t r = clamp24(raw_r);
        uint8_t* p = out + i * 6;
        const uint32_t ul = static_cast<uint32_t>(l);
        const uint32_t ur = static_cast<uint32_t>(r);
        p[0] = static_cast<uint8_t>(ul & 0xff);
        p[1] = static_cast<uint8_t>((ul >> 8) & 0xff);
        p[2] = static_cast<uint8_t>((ul >> 16) & 0xff);
        p[3] = static_cast<uint8_t>(ur & 0xff);
        p[4] = static_cast<uint8_t>((ur >> 8) & 0xff);
        p[5] = static_cast<uint8_t>((ur >> 16) & 0xff);
    }
    pop_out_locked(frames);
    if (++g_diag_blocks >= 200) {
        if (g_diag_peak_l > 0.95f || g_diag_peak_r > 0.95f || g_diag_near_l || g_diag_near_r) {
            HVS_LOGW("stage=hvs event=peak maxL=%.4f maxR=%.4f nearL=%u nearR=%u room=%d mode=%d",
                     g_diag_peak_l, g_diag_peak_r, g_diag_near_l, g_diag_near_r, g_room, g_mode);
        }
        g_diag_peak_l = g_diag_peak_r = 0.0f;
        g_diag_near_l = g_diag_near_r = 0;
        g_diag_blocks = 0;
    }
    return true;
}

}  // namespace hvs
}  // namespace l2hc