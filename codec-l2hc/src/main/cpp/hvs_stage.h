// 作者：极昼D
// 华为高清空间音频 HVS 1.5 薄封装（libaudio_hvs_1_5.so）。
// 只做三件事：加载 HVA 库/资产、按 256 帧块调用 AudioHvsApply、维护 24-bit PCM FIFO。
// 运行在 com.android.bluetooth 的 L2HC 2.0 编码器 PCM 路径上，不依赖 libhvsprocessing/HgsAudioEffect。
#pragma once

#include <stddef.h>
#include <stdint.h>

namespace l2hc {
namespace hvs {

// 总开关：关闭时完全旁路，不加载库/资产，不影响现有 L2HC 2.0。
void set_enabled(bool enabled);
bool enabled();
// 内置 HVS 资产/库开关（极昼D）：false 时只尝试外置组，
// 不读取 APK 内置的 libaudio_hvs_1_5.so 与 /data/misc/bluetooth/hvs_builtin。
void set_builtin_enabled(bool enabled);
bool builtin_enabled();
// fail-closed 故障码/名称与当前资产来源（0=无，1=外置，2=内置）；供 JNI/UI 诊断（极昼D）。
int fault();
const char* fault_name();
int source();

// HVS 模式：1=跟随耳机 IMU，2=固定（identity 四元数）。
void set_mode(int mode);
int mode();

// 房间配置：0..24（userRoomMode + 5 * wearingIndex）。
void set_room(int room);
int room();

// 耳机 IMU 上报的 HVS 四元数（w,x,y,z），仅 mode=1 时生效。
void set_quaternion(float w, float x, float y, float z);

// L2HC 编码会话开始/结束：清空 FIFO，必要时延迟加载 HVS。
void begin_stream(uint32_t sample_rate);
void end_stream();
// 重新初始化 HVS 算法内部状态（清掉旧姿态平滑/参考），并把四元数复位为 identity。
// 暂停后重新 Follow（官方 >=1900ms 归零条件）时调用，避免恢复播放仍沿用暂停前声场。
bool recenter();
void mark_follow_ack();

// 处理一个 L2HC 编码 PCM 块（packed 24-bit 立体声，本版只支持 48 kHz）。
// 返回 true 时 out 为 HVS 输出；false 表示旁路，调用方应继续使用输入 PCM。
bool process_24bit(const uint8_t* in, uint8_t* out, size_t frames, uint32_t sample_rate);

}  // namespace hvs
}  // namespace l2hc