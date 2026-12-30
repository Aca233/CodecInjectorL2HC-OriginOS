#include "a2dp_types.h"
#include "codec_object.h"
#include "registration.h"
#include "vendor_dispatch.h"

#include <cassert>
#include <cstring>

using namespace port;

namespace {

int init_calls = 0;
int select_calls = 0;
int peer_cap_calls = 0;
size_t last_freed_size = 0;
int32_t last_base_index = -1;
alignas(8) uint8_t mtk_obj[kCodecObjectSize];

int32_t dynamic_index() {
    return stack_profile() == StackProfile::kMtkApi37 ? 5 : 16;
}

int32_t dynamic_priority() {
    return stack_profile() == StackProfile::kMtkApi37 ? 50001 : 1200000;
}

int32_t fake_bitrate(const void*) { return 320000; }
bool fake_marker(const void*) { return false; }
bool fake_offload(const void*) { return false; }
uint8_t fake_select(void*, const uint8_t*, bool, uint8_t*) {
    ++select_calls;
    return 0;
}
bool fake_peer_cap(void*, const uint8_t*) {
    ++peer_cap_calls;
    return true;
}
bool fake_init(void* object) {
    ++init_calls;
    uint8_t cie[12] = {0xff, 0x7d, 0x02, 0, 0, 0x37, 0x4c, 0x02, 0x04, 0x01, 0x60, 0};
    codec_object::set_info(codec_object::field(object, codec_object::off_ota()), cie, sizeof(cie));
    return true;
}
void fake_debug(void*, int32_t) {}

CodecTable make_table(void (*destroy)(void*), void (*del)(void*)) {
    return {destroy, del, fake_bitrate, fake_marker, fake_offload,
            fake_select, fake_peer_cap, fake_init, fake_debug};
}

bool fake_bind(const StackApi&) { return true; }
bool fake_matches(const uint8_t* p) { return p && p[0] == 0x0c && p[2] == 0xff; }
bool fake_valid(const uint8_t* p) { return fake_matches(p); }
bool fake_init_cap(uint8_t* out) {
    out[0] = 0x0c;
    out[1] = 0x00;
    out[2] = 0xff;
    return true;
}
const EncoderInterface* fake_encoder() { return nullptr; }
bool fake_header(const uint8_t*, BtHdr*, uint16_t) { return true; }
bool fake_ts(const uint8_t*, const uint8_t*, uint32_t*) { return true; }

const CodecPlugin kDynPlugin{
    "L2HC",
    16,
    UINT64_C(0x0000004c37027dff),
    1200000,
    make_table,
    fake_bind,
    fake_matches,
    fake_valid,
    fake_init_cap,
    fake_encoder,
    fake_header,
    fake_ts,
    nullptr,
    true,
    true,
    &dynamic_index,
    &dynamic_priority,
};

bool sys_supports(int32_t) { return false; }
void sys_construct(void*, int32_t, bool) { assert(false); }
void sys_base(void* storage, const CodecPlugin& codec) {
    last_base_index = plugin_index(codec);
    std::memset(storage, 0xaa, codec_layout().object_size);
}
void sys_destroy(void*) {}
void sys_free(void*, size_t size) { last_freed_size = size; }
bool sys_init(void*) {
    assert(registration_supports(5));
    assert(!registration_supports(16));
    registration_construct(mtk_obj, 5, true);
    return true;
}

int32_t sys_v_index(const uint8_t*) { return -1; }
bool sys_v_valid(const uint8_t*) { return false; }
bool sys_v_init(int32_t, void*) { return false; }
const EncoderInterface* sys_v_enc(const uint8_t*) { return nullptr; }
bool sys_v_hdr(const uint8_t*, BtHdr*, uint16_t) { return false; }
bool sys_v_ts(const uint8_t*, const uint8_t*, uint32_t*) { return false; }

}  // namespace

int main() {
    set_stack_profile(StackProfile::kMtkApi37);
    const CodecLayout& layout = codec_layout();
    assert(layout.object_size == 0x1f8);
    assert(layout.codec_info_size == 20);
    assert(layout.local == 0xa0);
    assert(layout.selectable == 0xe0);
    assert(layout.user == 0x120);
    assert(layout.ota == 0x1a0);
    assert(layout.peer_capability == 0x1b4);
    assert(layout.peer_config == 0x1c8);
    assert(layout.is_source == 0x1df);
    assert(layout.scb_active_offset == 0x1a8 && layout.scb_active_is_ptr);
    assert(layout.mtk_vtable);

    const CodecPlugin* list[] = {&kDynPlugin};
    set_codecs(list, 1);
    assert(codec_position(5) == 0);
    assert(codec_position(16) == -1);
    assert(plugin_priority(kDynPlugin) == 50001);

    std::memset(mtk_obj, 0x55, sizeof(mtk_obj));
    bind_registration({{sys_init, sys_supports, sys_construct, sys_base}, sys_destroy, sys_free});
    assert(initialize_registration(nullptr));
    assert(last_base_index == 5);
    assert(init_calls == 1);
    // is_source_ must be written at MTK 0x1df, leaving HyperOS 0x1ff untouched (0x55 sentinel).
    assert(mtk_obj[0x1df] == 1);
    assert(mtk_obj[0x1ff] == 0x55);
    // OTA codec info written at 0x1a0..0x1b3 (20 bytes) without touching peer_cap at 0x1b4.
    assert(mtk_obj[0x1a0] == 0xff);
    assert(mtk_obj[0x1b3] == 0x00);
    assert(mtk_obj[0x1b4] == 0xaa);

    // 13-slot MTK vtable: slots 5..8 are callable no-ops, slots 9..12 are select/peer/init/debug.
    const auto* vtable = *reinterpret_cast<const CodecTableMtk* const*>(mtk_obj);
    assert(vtable != nullptr);
    bool coex = true;
    vtable->set_ldac_abr_blacklist(mtk_obj, 1);
    vtable->set_lhdc_abr_blacklist(mtk_obj, 1);
    vtable->set_hdt_status(mtk_obj, true);
    vtable->set_coex_state(mtk_obj, &coex);
    uint8_t dummy[20] = {};
    assert(vtable->select(mtk_obj, dummy, true, dummy) == 0);
    assert(vtable->peer_capability(mtk_obj, dummy));
    assert(select_calls == 1 && peer_cap_calls == 1);

    vtable->delete_object(mtk_obj);
    assert(last_freed_size == 0x1f8);

    // VendorDispatch::init_capability must zero only 20 bytes on MTK, preserving sentinel at [20].
    VendorDispatch dispatch({sys_v_index, sys_v_valid, sys_v_init, sys_v_enc, sys_v_hdr, sys_v_ts});
    uint8_t sep_buf[45];
    std::memset(sep_buf, 0x77, sizeof(sep_buf));
    assert(dispatch.init_capability(5, sep_buf));
    assert(sep_buf[0] == 0x0c && sep_buf[2] == 0xff && sep_buf[19] == 0x00);
    assert(sep_buf[20] == 0x77);
    assert(dispatch.source_index(sep_buf) == 5);

    // Restore default HyperOS profile and verify index/priority switch back to 16/1200000.
    set_stack_profile(StackProfile::kDefault);
    assert(codec_layout().object_size == 0x218);
    assert(codec_position(16) == 0);
    assert(codec_position(5) == -1);
    assert(plugin_priority(kDynPlugin) == 1200000);
    return 0;
}
