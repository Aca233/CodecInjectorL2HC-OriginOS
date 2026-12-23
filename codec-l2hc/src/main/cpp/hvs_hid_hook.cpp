// 作者：极昼D
#include "hvs_hid_hook.h"

#include <atomic>
#include <stdint.h>
#include <string.h>

#include "elf_symbols.h"
#include "hvs_stage.h"
#include "port_api.h"

namespace l2hc {
namespace hvs_hid {
namespace {

// unsigned char bta_hh_co_data(unsigned char dev_handle, unsigned char* data,
//                             unsigned short len)
// Xiaomi 的 libbluetooth_jni.so 带 .gnu_debugdata，运行时按修饰名解析；
// 报告数据开头就是 HID report id 0x2B。
using HhCoData = void (*)(uint8_t, uint8_t*, uint16_t);

constexpr char kSymHhCoData[] = "_Z14bta_hh_co_datahPht";

std::atomic<bool> g_installed{false};
std::atomic<uint32_t> g_frames{0};
std::atomic<uint32_t> g_seen_259{0};
std::atomic<bool> g_parse_failed_logged{false};
std::atomic<bool> g_order_bad{false};
HhCoData original_co_data = nullptr;

// 2B 59 01 04 <order:4 LE> 02 10 <quat:4*LE float>，与 AAM16 / Java
// L2hcMbbProtocol.parseImuReport 保持同样的 TLV 解析。
bool parse_hid_imu(const uint8_t* data, uint16_t len, int32_t* order_out,
                   float q_out[4]) {
    if (!data || len < 8 || data[0] != 0x2B || data[1] != 0x59) return false;
    bool have_order = false;
    bool have_q = false;
    int32_t order = 0;
    float q[4] = {1.0f, 0.0f, 0.0f, 0.0f};
    size_t pos = 2;
    while (pos + 2 <= len) {
        const uint8_t type = data[pos];
        const uint8_t tlv_len = data[pos + 1];
        const size_t value_at = pos + 2;
        if (value_at + tlv_len > len) break;
        if (type == 1 && tlv_len >= 4) {
            memcpy(&order, data + value_at, sizeof(order));
            have_order = true;
        } else if (type == 2 && tlv_len >= 16) {
            memcpy(q, data + value_at, sizeof(q));
            have_q = true;
        }
        pos = value_at + tlv_len;
    }
    if (!have_order || !have_q) return false;
    *order_out = order;
    memcpy(q_out, q, sizeof(q));
    return true;
}

void hook_bta_hh_co_data(uint8_t handle, uint8_t* data, uint16_t len) {
    // 无论 HVS 开关状态都记前几帧，便于区分“耳机根本没上报 2B59”与
    // “上报了但解析/order 异常”（极昼D）。
    if (data && len >= 8 && data[0] == 0x2B && data[1] == 0x59) {
        const uint32_t seen =
            g_seen_259.fetch_add(1, std::memory_order_relaxed) + 1;
        if (seen <= 3)
            port::info("hvs_hid_seen", static_cast<int>(seen),
                       hvs::enabled() ? 1 : 0);
        if (hvs::enabled()) {
            int32_t order = 0;
            float q[4];
            if (parse_hid_imu(data, len, &order, q)) {
                if (order == -1) {
                    // 对齐官方 SpatialAudioApi.N0：order==-1 表示 IMU 异常/未就绪，
                    // 官方此时停止空间音频并重发 2B58 stop；这里先记录一次便于诊断。
                    if (!g_order_bad.exchange(true))
                        port::info("hvs_hid_order_abnormal", order,
                                   static_cast<int>(seen));
                } else {
                    if (g_order_bad.exchange(false))
                        port::info("hvs_hid_order_recovered", order,
                                   static_cast<int>(seen));
                    // 映射到 HVS {w,x,y,z} = {f0, f2, -f3, -f1}，与 Java
                    // ImuReport.toHvsQuaternion() 一致。
                    hvs::set_quaternion(q[0], q[2], -q[3], -q[1]);
                    const uint32_t n =
                        g_frames.fetch_add(1, std::memory_order_relaxed) + 1;
                    if (n <= 3 || (n % 360) == 0)
                        port::info("hvs_hid_imu", static_cast<int>(n), order);
                }
            } else if (!g_parse_failed_logged.exchange(true)) {
                port::info("hvs_hid_parse_failed", len, 0);
            }
        }
    }
    if (original_co_data) original_co_data(handle, data, len);
}

}  // namespace

bool install(const port::StackApi& stack) {
    if (g_installed.load()) return true;
    void* co_data = nullptr;
    port::SymbolQuery queries[] = {
        {kSymHhCoData, &co_data},
    };
    const size_t found = port::resolve_symbols(stack.image, stack.base, queries, 1);
    port::info("hvs_hid_symbols", static_cast<int>(found), 1);
    if (found != 1 || !co_data) {
        port::info("hvs_hid_symbol_missing", 0, 0);
        return false;
    }
    void* backup = nullptr;
    if (port::add_hook(co_data, reinterpret_cast<void*>(&hook_bta_hh_co_data),
                       &backup) != 0 ||
        !backup) {
        port::info("hvs_hid_hook_failed", 0, 0);
        return false;
    }
    original_co_data = reinterpret_cast<HhCoData>(backup);
    g_installed.store(true);
    port::info("hvs_hid_installed", 0, 0);
    return true;
}

}  // namespace hvs_hid
}  // namespace l2hc