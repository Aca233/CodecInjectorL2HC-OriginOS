#pragma once

// Fields of the Android 17 A2dpCodecConfig object a vendor codec fills in, and the
// BluetoothCodecConfig bit values they hold.

#include <stddef.h>
#include <stdint.h>
#include <string.h>

#include "a2dp_types.h"

namespace port::codec_object {

// Default (HyperOS) btav_a2dp_codec_config_t block offsets; retained for existing tests/codecs.
constexpr size_t kCurrent = 0x60;
constexpr size_t kLocal = 0x98;
constexpr size_t kSelectable = 0xd0;
constexpr size_t kUser = 0x108;
// Codec information elements (codec_layout().codec_info_size each).
constexpr size_t kOta = 0x178;
constexpr size_t kPeerCapability = 0x1a5;
constexpr size_t kPeerConfig = 0x1d2;

// Active-stack offsets selected at runtime (HyperOS vs MediaTek Android 17).
inline size_t off_current() { return codec_layout().current; }
inline size_t off_local() { return codec_layout().local; }
inline size_t off_selectable() { return codec_layout().selectable; }
inline size_t off_user() { return codec_layout().user; }
inline size_t off_ota() { return codec_layout().ota; }
inline size_t off_peer_capability() { return codec_layout().peer_capability; }
inline size_t off_peer_config() { return codec_layout().peer_config; }
inline size_t info_size() { return codec_layout().codec_info_size; }

// BluetoothCodecConfig sample-rate bits (AOSP SAMPLE_RATE_*).
constexpr uint32_t kRate44100 = 0x01;
constexpr uint32_t kRate48k = 0x02;
constexpr uint32_t kRate88200 = 0x04;
constexpr uint32_t kRate96k = 0x08;
constexpr uint32_t kBits16 = 0x01;
constexpr uint32_t kBits24 = 0x02;
constexpr uint32_t kStereo = 0x02;

// A2DP status codes returned by the codec table's select.
constexpr uint8_t kSuccess = 0x00;
constexpr uint8_t kBadCodec = 0x29;
constexpr uint8_t kUnsupported = 0xc3;

inline uint8_t* field(void* object, size_t offset) { return static_cast<uint8_t*>(object) + offset; }
inline const uint8_t* field(const void* object, size_t offset) {
    return static_cast<const uint8_t*>(object) + offset;
}

inline uint32_t get_u32(const void* object, size_t offset) {
    uint32_t value;
    memcpy(&value, field(object, offset), sizeof(value));
    return value;
}

inline void set_u32(void* object, size_t offset, uint32_t value) {
    memcpy(field(object, offset), &value, sizeof(value));
}

// Writes one config block; the priority is the stack's.
inline void set_audio(void* object, size_t offset, int32_t index, uint32_t rates, uint32_t bits,
                      uint32_t channels) {
    set_u32(object, offset, static_cast<uint32_t>(index));
    set_u32(object, offset + 8, rates);
    set_u32(object, offset + 12, bits);
    set_u32(object, offset + 16, channels);
}

// Copies a codec information element of `size` bytes, zero-filling the rest up to the active
// stack's AVDT_CODEC_SIZE (45B on HyperOS, 20B on MediaTek Android 17).
inline void set_info(uint8_t* target, const uint8_t* source, size_t size) {
    const size_t limit = codec_layout().codec_info_size;
    memset(target, 0, limit);
    memcpy(target, source, size < limit ? size : limit);
}

}  // namespace port::codec_object
