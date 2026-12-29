// 作者：极昼D
// 华为高清空间音频 HVS 1.5 薄封装实现。
#include "hvs_stage.h"

#include <android/log.h>
#include <dlfcn.h>
#include <math.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>

#include <atomic>
#include <cmath>
#include <mutex>

#include "memfd_dlopen.h"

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

// fail-closed 故障码：通过 JNI 暴露给 Java，蓝牙进程广播/持久化，智慧音频侧据此提示（极昼D）。
enum FaultCode {
    kFaultNone = 0,
    kFaultLibUnavailable = 1,
    kFaultAssetMissing = 2,
    kFaultRoomSizeBad = 3,
    kFaultSetParaFailed = 4,
    kFaultInitFailed = 5,
};
constexpr int kSourceNone = 0;
constexpr int kSourceExternal = 1;
constexpr int kSourceBuiltin = 2;
constexpr char kExternalLibPath[] = "/data/misc/bluetooth/libaudio_hvs_1_5.so";
constexpr char kExternalAssetDir[] = "/data/misc/bluetooth/hvs";
constexpr char kBuiltinAssetDir[] = "/data/misc/bluetooth/hvs_builtin";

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
std::mutex g_quat_lock;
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


void* g_state = nullptr;
void* g_scratch = nullptr;
uint8_t* g_hrtf = nullptr;
size_t g_hrtf_len = 0;
uint8_t* g_reverb = nullptr;
size_t g_reverb_len = 0;
// HVS-Q3：初始化时一次性缓存 25 个 room，运行期切换/重载/最近原点不再在 g_lock 内读文件（极昼D）。
uint8_t* g_room_cache = nullptr;
alignas(8) uint8_t g_config[kBlobSize];
bool g_ready = false;
std::atomic<bool> g_enabled{false};
// 内置 HVS 资产/库开关（极昼D）：默认 true，由 Java 按 BuildConfig.HVS_BUILTIN_ASSETS 下发。
std::atomic<bool> g_builtin_enabled{true};
bool g_prefilled = false;
int g_mode = 2;
int g_room = 0;
int g_loaded_room = -1;
std::atomic<int> g_fault{kFaultNone};
std::atomic<int> g_source{kSourceNone};
char g_asset_dir[512] = {0};
int g_warned_rate = 0;
int g_warned_room = -2;
int g_warned_apply = 0;
float g_quat[4] = {1.0f, 0.0f, 0.0f, 0.0f};
bool g_log_quat_after_recenter = false;
int g_log_quat_after_follow = 0;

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

void reset_stream_locked() {
    g_in_frames = 0;
    g_out_frames = 0;
    g_prefilled = false;
}

const char* fault_name_internal(int code) {
    switch (code) {
        case kFaultLibUnavailable: return "LIB_UNAVAILABLE";
        case kFaultAssetMissing: return "ASSET_MISSING";
        case kFaultRoomSizeBad: return "ROOM_SIZE_BAD";
        case kFaultSetParaFailed: return "SETPARA_FAILED";
        case kFaultInitFailed: return "INIT_FAILED";
        default: return "NONE";
    }
}

void set_fault_locked(int code) {
    const int previous = g_fault.exchange(code, std::memory_order_acq_rel);
    if (previous != code) {
        HVS_LOGW("stage=hvs event=fault code=%d name=%s path=%s",
                 code, fault_name_internal(code), g_asset_dir[0] ? g_asset_dir : "-");
    }
}

void clear_fault_locked() {
    if (g_fault.exchange(kFaultNone, std::memory_order_acq_rel) != kFaultNone) {
        HVS_LOGI("stage=hvs event=fault_cleared source=%d", g_source.load());
    }
}

bool file_size(const char* path, long* out) {
    struct stat st {};
    if (!path || stat(path, &st) != 0 || !S_ISREG(st.st_mode)) return false;
    if (out) *out = static_cast<long>(st.st_size);
    return true;
}

bool make_asset_path(const char* dir, const char* name, char* out, size_t capacity) {
    if (!dir || !dir[0] || !name) return false;
    const int n = snprintf(out, capacity, "%s/%s", dir, name);
    return n > 0 && static_cast<size_t>(n) < capacity;
}

// 整组校验：HRTF/reverb/config 与 25 个 room 必须同时存在且大小正确；
// 任何一项失败都视为整组不可用，按 fail-closed 处理（极昼D）。
bool validate_group_assets_locked(const char* dir) {
    if (!dir || !dir[0]) {
        set_fault_locked(kFaultAssetMissing);
        return false;
    }
    const char* const required[] = {"hrtfConfig.bin", "reverbConfig.bin", "hvs_config.xml"};
    for (const char* name : required) {
        char path[640];
        long size = 0;
        if (!make_asset_path(dir, name, path, sizeof(path)) ||
            !file_size(path, &size) || size <= 0) {
            HVS_LOGW("stage=hvs event=asset_missing name=%s dir=%s", name, dir);
            set_fault_locked(kFaultAssetMissing);
            return false;
        }
    }
    for (int r = 0; r < kRoomCount; ++r) {
        char name[32];
        char path[640];
        snprintf(name, sizeof(name), "room_%02d.bin", r);
        long size = 0;
        if (!make_asset_path(dir, name, path, sizeof(path)) || !file_size(path, &size)) {
            HVS_LOGW("stage=hvs event=asset_missing name=%s dir=%s", name, dir);
            set_fault_locked(kFaultAssetMissing);
            return false;
        }
        if (size != static_cast<long>(kBlobSize)) {
            HVS_LOGW("stage=hvs event=room_size_bad room=%d size=%ld dir=%s", r, size, dir);
            set_fault_locked(kFaultRoomSizeBad);
            return false;
        }
    }
    return true;
}

void free_assets_locked() {
    free(g_hrtf);
    g_hrtf = nullptr;
    g_hrtf_len = 0;
    free(g_reverb);
    g_reverb = nullptr;
    g_reverb_len = 0;
    free(g_room_cache);
    g_room_cache = nullptr;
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
    g_source.store(kSourceNone, std::memory_order_release);
    g_asset_dir[0] = 0;
    reset_stream_locked();
}

bool load_library_path_locked(const char* path, bool external) {
    char memfd_err[256] = {0};
    void* handle = external
            ? dlopen_external_via_memfd(path, "libaudio_hvs_1_5.so",
                                        RTLD_NOW | RTLD_LOCAL, memfd_err, sizeof(memfd_err))
            : dlopen(path, RTLD_NOW | RTLD_LOCAL);
    if (!handle) {
        const char* err = (external && memfd_err[0]) ? memfd_err : dlerror();
        HVS_LOGW("stage=hvs event=dlopen_failed path=%s external=%d err=%s",
                 path, external ? 1 : 0, err ? err : "?");
        set_fault_locked(kFaultLibUnavailable);
        return false;
    }
    auto gv = reinterpret_cast<GetVersionFn>(dlsym(handle, "AudioHvsGetVersion"));
    auto gs = reinterpret_cast<GetSizeFn>(dlsym(handle, "AudioHvsGetSize"));
    auto in = reinterpret_cast<InitFn>(dlsym(handle, "AudioHvsInit"));
    auto sp = reinterpret_cast<SetParaFn>(dlsym(handle, "AudioHvsSetPara"));
    auto ap = reinterpret_cast<ApplyFn>(dlsym(handle, "AudioHvsApply"));
    if (!gs || !in || !sp || !ap) {
        HVS_LOGW("stage=hvs event=symbol_missing path=%s", path);
        dlclose(handle);
        set_fault_locked(kFaultLibUnavailable);
        return false;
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
    HVS_LOGI("stage=hvs event=lib_loaded path=%s", path);
    return true;
}

bool read_asset_from_dir_locked(const char* dir, const char* name,
                                uint8_t** out, size_t* out_len) {
    char path[640];
    if (!make_asset_path(dir, name, path, sizeof(path))) return false;
    FILE* f = fopen(path, "rb");
    if (!f) {
        HVS_LOGW("stage=hvs event=asset_open_failed name=%s path=%s", name, path);
        return false;
    }
    if (fseek(f, 0, SEEK_END) != 0) {
        fclose(f);
        return false;
    }
    const long size = ftell(f);
    if (size <= 0 || size > (64L << 20)) {
        fclose(f);
        HVS_LOGW("stage=hvs event=asset_size_bad name=%s size=%ld path=%s", name, size, path);
        return false;
    }
    rewind(f);
    uint8_t* buf = static_cast<uint8_t*>(malloc(static_cast<size_t>(size)));
    if (!buf) {
        fclose(f);
        return false;
    }
    const size_t got = fread(buf, 1, static_cast<size_t>(size), f);
    fclose(f);
    if (got != static_cast<size_t>(size)) {
        free(buf);
        return false;
    }
    *out = buf;
    *out_len = got;
    HVS_LOGI("stage=hvs event=asset_loaded name=%s size=%zu path=%s", name, got, path);
    return true;
}

bool load_assets_dir_locked(const char* dir) {
    if (!read_asset_from_dir_locked(dir, "hrtfConfig.bin", &g_hrtf, &g_hrtf_len)) {
        set_fault_locked(kFaultAssetMissing);
        return false;
    }
    if (!read_asset_from_dir_locked(dir, "reverbConfig.bin", &g_reverb, &g_reverb_len)) {
        set_fault_locked(kFaultAssetMissing);
        return false;
    }
    // HVS-Q3：整组 25 个 room 一次性读入；任何缺失/尺寸错误都让本组初始化失败（fail-closed）。
    if (g_room_cache) {
        free(g_room_cache);
        g_room_cache = nullptr;
    }
    g_room_cache = static_cast<uint8_t*>(malloc(static_cast<size_t>(kRoomCount) * kBlobSize));
    if (!g_room_cache) {
        set_fault_locked(kFaultAssetMissing);
        return false;
    }
    for (int r = 0; r < kRoomCount; ++r) {
        char name[32];
        snprintf(name, sizeof(name), "room_%02d.bin", r);
        uint8_t* blob = nullptr;
        size_t blob_len = 0;
        if (!read_asset_from_dir_locked(dir, name, &blob, &blob_len)) {
            HVS_LOGW("stage=hvs event=asset_missing name=%s dir=%s", name, dir);
            set_fault_locked(kFaultAssetMissing);
            return false;
        }
        if (blob_len != kBlobSize) {
            HVS_LOGW("stage=hvs event=room_size_bad room=%d size=%zu dir=%s", r, blob_len, dir);
            free(blob);
            set_fault_locked(kFaultRoomSizeBad);
            return false;
        }
        memcpy(g_room_cache + static_cast<size_t>(r) * kBlobSize, blob, kBlobSize);
        free(blob);
    }
    HVS_LOGI("stage=hvs event=room_cache_ready count=%d bytes=%zu", kRoomCount,
             static_cast<size_t>(kRoomCount) * kBlobSize);
    return true;
}

bool setup_state_locked() {
    HvsSize size{};
    const int sr = g_get_size(&size);
    if (sr != 0 || size.state_size == 0 || size.scratch_size == 0 ||
        size.state_size > (64u << 20) || size.scratch_size > (128u << 20)) {
        HVS_LOGW("stage=hvs event=getsize_failed rc=%d state=%u scratch=%u",
                 sr, size.state_size, size.scratch_size);
        set_fault_locked(kFaultInitFailed);
        return false;
    }
    g_state = alloc_aligned(size.state_size);
    g_state_size = size.state_size;
    g_scratch = alloc_aligned(size.scratch_size);
    if (!g_state || !g_scratch) {
        HVS_LOGW("stage=hvs event=alloc_failed state=%u scratch=%u",
                 size.state_size, size.scratch_size);
        set_fault_locked(kFaultInitFailed);
        return false;
    }
    const int ir = g_init(g_state, g_scratch);
    if (ir != 0) {
        HVS_LOGW("stage=hvs event=init_failed rc=%d", ir);
        set_fault_locked(kFaultInitFailed);
        return false;
    }
    return true;
}

// 外置组优先（/data/misc/bluetooth/libaudio_hvs_1_5.so + hvs），
// 整组失败后再用内置组（sibling so + /data/misc/bluetooth/hvs_builtin）；
// 不允许跨组拼资产，两组都失败则保持关闭（极昼D）。
// 内置开关为 false 时不尝试内置组，也不探测 sibling 库/内置目录（极昼D）。
bool ensure_init_locked() {
    if (g_ready) return true;
    if (g_lib || g_state || g_scratch || g_hrtf || g_reverb) close_locked();
    const int groups[] = {kSourceExternal, kSourceBuiltin};
    const int group_count = g_builtin_enabled.load(std::memory_order_acquire) ? 2 : 1;
    for (int gi = 0; gi < group_count; ++gi) {
        const int group = groups[gi];
        const bool external = group == kSourceExternal;
        const char* const group_name = external ? "external" : "builtin";
        char dir[512] = {0};
        char lib[512] = {0};
        if (external) {
            snprintf(dir, sizeof(dir), "%s", kExternalAssetDir);
            snprintf(lib, sizeof(lib), "%s", kExternalLibPath);
        } else {
            snprintf(dir, sizeof(dir), "%s", kBuiltinAssetDir);
            if (!sibling_path("libaudio_hvs_1_5.so", lib, sizeof(lib))) {
                HVS_LOGW("stage=hvs event=sibling_missing group=builtin");
                set_fault_locked(kFaultLibUnavailable);
                continue;
            }
        }
        HVS_LOGI("stage=hvs event=try_group group=%s lib=%s assets=%s", group_name, lib, dir);
        if (!validate_group_assets_locked(dir)) {
            HVS_LOGW("stage=hvs event=group_invalid group=%s reason=%s",
                     group_name, fault_name_internal(g_fault.load()));
            close_locked();
            continue;
        }
        if (!load_library_path_locked(lib, external)) {
            HVS_LOGW("stage=hvs event=group_lib_failed group=%s", group_name);
            close_locked();
            continue;
        }
        if (!load_assets_dir_locked(dir)) {
            HVS_LOGW("stage=hvs event=group_assets_failed group=%s", group_name);
            close_locked();
            continue;
        }
        if (!setup_state_locked()) {
            HVS_LOGW("stage=hvs event=group_init_failed group=%s", group_name);
            close_locked();
            continue;
        }
        g_ready = true;
        g_loaded_room = -1;
        g_source.store(group, std::memory_order_release);
        snprintf(g_asset_dir, sizeof(g_asset_dir), "%s", dir);
        clear_fault_locked();
        HVS_LOGI("stage=hvs event=init_ok source=%s hrtf=%zu reverb=%zu state=%zu",
                 group_name, g_hrtf_len, g_reverb_len, g_state_size);
        return true;
    }
    close_locked();
    HVS_LOGW("stage=hvs event=init_failed fault=%s", fault_name_internal(g_fault.load()));
    return false;
}

bool ensure_room_locked() {
    if (g_loaded_room == g_room) return true;
    if (!g_asset_dir[0] || !g_hrtf || !g_reverb || !g_room_cache) {
        set_fault_locked(kFaultAssetMissing);
        return false;
    }
    if (g_room < 0 || g_room >= kRoomCount) {
        HVS_LOGW("stage=hvs event=room_index_bad room=%d", g_room);
        set_fault_locked(kFaultRoomSizeBad);
        return false;
    }
    memcpy(g_config, g_room_cache + static_cast<size_t>(g_room) * kBlobSize, kBlobSize);
    const uint64_t hp = reinterpret_cast<uint64_t>(g_hrtf);
    const uint64_t rp = reinterpret_cast<uint64_t>(g_reverb);
    memcpy(g_config + kParamBytes, &hp, sizeof(hp));
    memcpy(g_config + kParamBytes + 8, &rp, sizeof(rp));
    const int rc = g_set_para(g_state, g_scratch, g_config);
    if (rc != 0) {
        HVS_LOGW("stage=hvs event=setpara_failed room=%d rc=%d", g_room, rc);
        set_fault_locked(kFaultSetParaFailed);
        g_loaded_room = -1;
        return false;
    }
    g_loaded_room = g_room;
    HVS_LOGI("stage=hvs event=room_loaded room=%d source=%d", g_room, g_source.load());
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

// 对齐官方 wrapper：EFFECT_CMD_ENABLE/DISABLE 会调用 AudioHvsInit 清空算法状态（极昼D）。
bool reinit_algorithm_locked() {
    if (!g_ready || !g_state || !g_scratch) return true;
    const int ir = g_init(g_state, g_scratch);
    if (ir != 0) {
        HVS_LOGW("stage=hvs event=reinit_failed rc=%d", ir);
        set_fault_locked(kFaultInitFailed);
        return false;
    }
    g_loaded_room = -1;
    g_multich_offset = 0;
    g_multich_search_done = false;
    return true;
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
        std::lock_guard<std::mutex> qlock(g_quat_lock);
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
        // 官方只在 effect 从 disabled -> enabled 时 AudioHvsInit；已启用状态下切模式/重复设置只更新参数。
        if (g_enabled.load(std::memory_order_acquire)) {
            if (!ensure_room_locked()) {
                g_enabled.store(false, std::memory_order_release);
                reset_stream_locked();
                HVS_LOGW("stage=hvs event=room_preload_failed room=%d fault=%s",
                         g_room, fault_name_internal(g_fault.load()));
            }
            return;
        }
        clear_fault_locked();
        const bool need_reinit = g_ready;
        if (!ensure_init_locked() || (need_reinit && !reinit_algorithm_locked())) {
            g_enabled.store(false, std::memory_order_release);
            HVS_LOGW("stage=hvs event=enable_failed fault=%s",
                     fault_name_internal(g_fault.load()));
            return;
        }
        // 启用时在控制线程同时预加载房间资产；房间失败也必须保持 disabled（fail-closed）。
        if (!ensure_room_locked()) {
            g_enabled.store(false, std::memory_order_release);
            reset_stream_locked();
            HVS_LOGW("stage=hvs event=room_preload_failed room=%d fault=%s",
                     g_room, fault_name_internal(g_fault.load()));
            return;
        }
        restore_upmix_window_tables_locked();
        clear_fault_locked();
        g_enabled.store(true, std::memory_order_release);
        reset_stream_locked();
        HVS_LOGI("stage=hvs event=enabled mode=%d room=%d source=%d",
                 g_mode, g_room, g_source.load());
    } else {
        const bool was_enabled = g_enabled.exchange(false, std::memory_order_acq_rel);
        reset_stream_locked();
        // 对齐官方 DISABLE 路径的 AudioHvsInit：仅在 enabled -> disabled 转换时清掉算法内部状态。
        if (was_enabled && g_ready) (void)reinit_algorithm_locked();
        HVS_LOGI("stage=hvs event=disabled");
    }
}

bool enabled() {
    // 36Hz HID hook / 100Hz 音频路径先走无锁快路径，避免与 DSP Apply 争用 g_lock。
    return g_enabled.load(std::memory_order_acquire);
}

void set_builtin_enabled(bool enabled) {
    g_builtin_enabled.store(enabled, std::memory_order_release);
    HVS_LOGI("stage=hvs event=builtin_switch enabled=%d", enabled ? 1 : 0);
}

bool builtin_enabled() {
    return g_builtin_enabled.load(std::memory_order_acquire);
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
    // 在控制线程预加载房间资产，避免首次应用落到音频线程做文件 I/O / SetPara。
    // 失败时与 set_enabled 一致：关闭渲染，等待用户重试/修复资产（极昼D）。
    if (g_enabled.load(std::memory_order_acquire)) {
        if (!ensure_init_locked() || !ensure_room_locked()) {
            g_enabled.store(false, std::memory_order_release);
            reset_stream_locked();
            HVS_LOGW("stage=hvs event=room_preload_failed room=%d fault=%s",
                     g_room, fault_name_internal(g_fault.load()));
        } else {
            HVS_LOGI("stage=hvs event=room_preloaded room=%d source=%d",
                     g_room, g_source.load());
        }
    }
    HVS_LOGI("stage=hvs event=room_pending room=%d", g_room);
}

int room() {
    std::lock_guard<std::mutex> lock(g_lock);
    return g_room;
}

void set_quaternion(float w, float x, float y, float z) {
    // 独立轻量锁：HID 36Hz 四元数更新不阻塞 DSP Apply / 房间切换。
    std::lock_guard<std::mutex> lock(g_quat_lock);
    float q[4] = {w, x, y, z};
    const float n = sqrtf(w * w + x * x + y * y + z * z);
    if (std::isfinite(n) && n > 1e-6f) {
        q[0] /= n; q[1] /= n; q[2] /= n; q[3] /= n;
    } else {
        q[0] = 1.0f; q[1] = q[2] = q[3] = 0.0f;
    }

    // 与官方 wrapper 一致：四元数只做归一化后直接交给 HVS，不做手机侧基准减法（极昼D）。
    memcpy(g_quat, q, sizeof(g_quat));
    if (g_log_quat_after_recenter) {
        g_log_quat_after_recenter = false;
        HVS_LOGI("stage=hvs event=q_after_follow_sent w=%.4f x=%.4f y=%.4f z=%.4f",
                 g_quat[0], g_quat[1], g_quat[2], g_quat[3]);
    }
    if (g_log_quat_after_follow > 0) {
        --g_log_quat_after_follow;
        if ((g_log_quat_after_follow % 6) == 0) {
            HVS_LOGI("stage=hvs event=q_after_follow_ack left=%d w=%.4f x=%.4f y=%.4f z=%.4f",
                     g_log_quat_after_follow, g_quat[0], g_quat[1], g_quat[2], g_quat[3]);
        }
    }
}

void mark_follow_ack() {
    std::lock_guard<std::mutex> lock(g_quat_lock);
    g_log_quat_after_follow = 60;
}

void begin_stream(uint32_t sample_rate) {
    std::lock_guard<std::mutex> lock(g_lock);
    (void)sample_rate;
    reset_stream_locked();
}

void end_stream() {
    std::lock_guard<std::mutex> lock(g_lock);
    reset_stream_locked();
}

bool recenter() {
    std::lock_guard<std::mutex> lock(g_lock);
    // 对齐官方：AAM 收到 Follow/ACK 只改 imuMode，不重初始化 HVS、不重灌 room、不清音频 FIFO；
    // 原点重置依赖耳机 Follow 后上报的新四元数，手机侧只记录诊断日志（极昼D）。
    {
        std::lock_guard<std::mutex> qlock(g_quat_lock);
        g_log_quat_after_recenter = true;
    }
    if (!g_ready || !g_state || !g_scratch) {
        HVS_LOGI("stage=hvs event=recenter ready=0 path=official_noop");
        return true;
    }
    HVS_LOGI("stage=hvs event=recenter ready=1 path=official_noop room=%d loaded=%d",
             g_room, g_loaded_room);
    return true;
}

bool process_24bit(const uint8_t* in, uint8_t* out, size_t frames, uint32_t sample_rate) {
    if (!g_enabled.load(std::memory_order_acquire) || !in || !out || frames == 0) return false;
    std::lock_guard<std::mutex> lock(g_lock);
    if (!g_enabled.load(std::memory_order_acquire)) return false;
    if (sample_rate != kSampleRate) {
        if (g_warned_rate != static_cast<int>(sample_rate)) {
            g_warned_rate = static_cast<int>(sample_rate);
            HVS_LOGW("stage=hvs event=unsupported_rate rate=%u", sample_rate);
        }
        return false;
    }
    if (!ensure_init_locked()) {
        g_enabled.store(false, std::memory_order_release);
        reset_stream_locked();
        return false;
    }
    if (!ensure_room_locked()) {
        if (g_warned_room != g_room) {
            g_warned_room = g_room;
            HVS_LOGW("stage=hvs event=room_unavailable room=%d fault=%s",
                     g_room, fault_name_internal(g_fault.load()));
        }
        g_enabled.store(false, std::memory_order_release);
        reset_stream_locked();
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
    for (size_t i = 0; i < frames; ++i) {
        const int32_t l = clamp24(g_out_fifo[i * 2]);
        const int32_t r = clamp24(g_out_fifo[i * 2 + 1]);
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
    return true;
}

int fault() {
    return g_fault.load(std::memory_order_acquire);
}

const char* fault_name() {
    return fault_name_internal(g_fault.load(std::memory_order_acquire));
}

int source() {
    return g_source.load(std::memory_order_acquire);
}

}  // namespace hvs
}  // namespace l2hc