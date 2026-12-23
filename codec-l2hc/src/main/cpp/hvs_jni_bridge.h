// 作者：极昼D
// L2HC 编码流（HVS 处理会话）启停的 native -> Java 回调声明。
#pragma once

namespace l2hc {

// 与官方 AudioEffect start/stop 对齐：编码器 init/cleanup 时通知 Java 侧
// HVS 会话开始/结束，由 Java 按官方 2B58 归零条件重置姿态。
void notify_hvs_stream_state(bool active);

}  // namespace l2hc