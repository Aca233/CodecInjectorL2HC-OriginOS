#pragma once

#include <stddef.h>
#include <stdint.h>

#include "codec_plugin.h"
#include "dolby_hal_stage.h"

namespace port {

// Module log line (tag CodecInjector, "stage=module event=...").
void info(const char* event, int a, int b);

// The Dolby Spatializer stage, shared by all codecs: started and stopped by a codec's encoder,
// switched and steered from Java.
DolbyHalStage& spatial();

// 通用 rate 上报：记录 PCM 速率并置 pending，由 observe_setup_codec 按上游语义
// 判断会话重建/身份切换（SSC/AAC-ELD 走这条）。
void note_encoder_rate(uint32_t rate);
// L2HC 专用：额外请求在 setup_codec 时重建 HAL software session。
void note_l2hc_encoder_rate(uint32_t rate);

// Sample-rate preference from the developer option, written by the codec's JNI
// nativeSetRate96k(). 48000 or 96000. Read by codec_info routing so the
// advertised config rate always matches the CIE/encoder rate (no 48k/96k split).
void note_preferred_rate(uint32_t rate);
uint32_t preferred_rate();

// 内联 hook 辅助函数，是对 LSPosed 在 native_init 时提供的 hook 函数的薄封装。
// 暴露出来是为了让 codec 的可选子功能（例如华为 Hiecho 握手）能用与核心层
// 相同的机制安装自己的 hook。target -> replacement，蹦床返回到 *backup。
//
using HookFn = int (*)(void*, void*, void**);
using UnhookFn = int (*)(void*);
int add_hook(void* target, void* replacement, void** backup);
int remove_hook(void* target);

// A2DP 发包存活探测（任意 codec，极昼D）：AVDT_WriteReqOpt 成功累计次数与距最近一次
// 成功发包的毫秒数（从未成功过返回 0x7fffffff）。
unsigned long write_ok_count();
int ms_since_last_write();

// MIUI reconfig gate is_aidl_enabled() 拦截状态（极昼D）：
// 1=符号安装 2=BL 解码安装 -1=禁用 -2=不可用 -3=hook 失败；0=未尝试。
int aidl_bypass_status();
unsigned long aidl_bypass_calls();

// 请求 AAC 时临时禁止 L2HC 参与 codec 选择（槽位优先级 1200000 会压过 AAC；极昼D）。
bool l2hc_select_allowed();
void set_l2hc_select_allowed(bool allowed);

// True when runtime symbol detection selected the MediaTek Android 17 stack profile.
bool is_mtk_stack();

}  // namespace port

// Defined by the app: the codecs the module adds, in order.
void port_codecs(const port::CodecPlugin* const** codecs, size_t* count);
