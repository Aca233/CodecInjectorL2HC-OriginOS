#pragma once

#include <stddef.h>
#include <stdint.h>

namespace port {

// Android 17 Bluetooth stack types the module plugs codecs into.

struct BtHdr {
    uint16_t event;
    uint16_t len;
    uint16_t offset;
    uint16_t layer_specific;
};
static_assert(sizeof(BtHdr) == 8);

using Allocate = void* (*)(size_t);
// The stack's PCM read and packet enqueue callbacks given to a source encoder.
using Read = uint32_t (*)(uint8_t*, uint32_t);
using Enqueue = bool (*)(BtHdr*, size_t, uint32_t);

struct PeerParams {
    bool is_edr;
    bool supports_3mbps;
    uint16_t mtu;
};
static_assert(sizeof(PeerParams) == 4);
static_assert(offsetof(PeerParams, mtu) == 2);

// Source encoder interface: the eight-slot table observed on Android 17.
struct EncoderInterface {
    void (*init)(const PeerParams*, void* codec, Read, Enqueue);
    void (*cleanup)();
    void (*feeding_reset)();
    void (*feeding_flush)();
    uint64_t (*interval_ms)();
    int (*effective_frame_size)();
    void (*send_frames)(uint64_t);
    void (*set_transmit_queue_length)(size_t);
};
static_assert(sizeof(EncoderInterface) == 8 * sizeof(void*));

// A2dpCodecConfig virtual function order on Android 17 (AOSP/HyperOS), separate from the encoder
// interface.
struct CodecTable {
    void (*destroy)(void*);
    void (*delete_object)(void*);
    int32_t (*bitrate)(const void*);
    bool (*rtp_marker)(const void*);
    bool (*uses_offload_extension)(const void*);
    uint8_t (*select)(void*, const uint8_t*, bool, uint8_t*);
    bool (*peer_capability)(void*, const uint8_t*);
    bool (*init)(void*);
    void (*debug)(void*, int32_t);
};
static_assert(sizeof(CodecTable) == 9 * sizeof(void*));

// MediaTek Android 17 (vivo OriginOS 7 / mt6993) inserts four vendor virtual methods
// (setLdacAbrBlacklist, setLhdcAbrBlacklist, setHdtStatus, setCoexState) at vtable slots 5..8,
// shifting select/peer_capability/init/debug to slots 9..12.
struct CodecTableMtk {
    void (*destroy)(void*);
    void (*delete_object)(void*);
    int32_t (*bitrate)(const void*);
    bool (*rtp_marker)(const void*);
    bool (*uses_offload_extension)(const void*);
    void (*set_ldac_abr_blacklist)(void*, uint8_t);
    void (*set_lhdc_abr_blacklist)(void*, uint8_t);
    void (*set_hdt_status)(void*, bool);
    void (*set_coex_state)(void*, const bool*);
    uint8_t (*select)(void*, const uint8_t*, bool, uint8_t*);
    bool (*peer_capability)(void*, const uint8_t*);
    bool (*init)(void*);
    void (*debug)(void*, int32_t);
};
static_assert(sizeof(CodecTableMtk) == 13 * sizeof(void*));

enum class StackProfile {
    kDefault = 0,   // HyperOS / AOSP Android 17 (9-slot vtable, 45B CIE, 0x218 object)
    kMtkApi37 = 1,  // MediaTek Android 17 / OriginOS 7 (13-slot vtable, 20B CIE, 0x1f8 object)
};

// Runtime A2dpCodecConfig & AVDT SCB binary layout for the active Bluetooth stack.
struct CodecLayout {
    StackProfile profile;
    size_t codec_info_size;
    size_t object_size;
    size_t current;
    size_t local;
    size_t selectable;
    size_t user;
    size_t ota;
    size_t peer_capability;
    size_t peer_config;
    size_t is_source;
    size_t scb_active_offset;
    bool scb_active_is_ptr;
    bool mtk_vtable;
};

constexpr CodecLayout kDefaultLayout{
    StackProfile::kDefault,
    45,     // AVDT_CODEC_SIZE on HyperOS
    0x218,  // sizeof(A2dpCodecConfigExt) on HyperOS
    0x60,   // current_config_
    0x98,   // local_capability_
    0xd0,   // selectable_capability_
    0x108,  // user_config_
    0x178,  // ota_codec_config_
    0x1a5,  // ota_codec_peer_capability_
    0x1d2,  // ota_codec_peer_config_
    0x1ff,  // is_source_
    0x1fe,  // tAVDT_SCB::state (1 byte)
    false,
    false,
};

constexpr CodecLayout kMtkApi37Layout{
    StackProfile::kMtkApi37,
    20,     // AVDT_CODEC_SIZE on MTK Android 17
    0x1f8,  // sizeof(A2dpCodecConfigExt) on MTK Android 17
    0x60,   // current_config_
    0xa0,   // local_capability_
    0xe0,   // selectable_capability_
    0x120,  // user_config_
    0x1a0,  // ota_codec_config_
    0x1b4,  // ota_codec_peer_capability_
    0x1c8,  // ota_codec_peer_config_
    0x1df,  // is_source_
    0x1a8,  // tAVDT_SCB::p_ccb (8-byte pointer)
    true,
    true,
};

void set_stack_profile(StackProfile profile);
StackProfile stack_profile();
const CodecLayout& codec_layout();

// Maximum / default codec information element size and A2dpCodecConfigExt allocation size.
constexpr size_t kCodecInfoSize = 45;
constexpr size_t kCodecObjectSize = 0x218;

}  // namespace port
