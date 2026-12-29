// 作者：LostMyMind
#include <jni.h>
#include <android/log.h>
#include <dlfcn.h>
#include <stdio.h>

#include "hvs_hid_hook.h"
#include "hvs_stage.h"
#include "l2c_echo_hook.h"
#include "l2hc_codec_state.h"
#include "l2hc_interface.h"
#include "port_api.h"

extern "C" __attribute__((visibility("default"), used)) JNIEXPORT void JNICALL
Java_io_github_wxxsfxyzm_codecinjector_l2hc_L2hcNative_nativeSetQualityMode(JNIEnv*, jclass,
                                                                            jint mode) {
    l2hc::set_quality_mode(static_cast<uint32_t>(mode));
    port::info("l2hc_quality_mode", mode, 0);
}

extern "C" __attribute__((visibility("default"), used)) JNIEXPORT void JNICALL
Java_io_github_wxxsfxyzm_codecinjector_l2hc_L2hcNative_nativeSetEchoEnabled(JNIEnv*, jclass,
                                                                            jboolean enabled) {
    l2hc::echo::set_enabled(enabled == JNI_TRUE);
    port::info("l2hc_echo_enabled", enabled == JNI_TRUE, 0);
}

extern "C" __attribute__((visibility("default"), used)) JNIEXPORT void JNICALL
Java_io_github_wxxsfxyzm_codecinjector_l2hc_L2hcNative_nativeSetRateHz(JNIEnv*, jclass,
                                                                       jint hz) {
    const uint32_t rate = hz > 0 ? static_cast<uint32_t>(hz) : 0;
    l2hc::set_rate_preference(rate);
    // 读回 native 归一化后的偏好（非法 Hz 已被 set_rate_preference 归 0），
    // 让 codec_info 路由的 cfg 与 CIE/encoder 用同一个值，杜绝分裂。
    // 0（未设置）时用 48k 兜底，与 make_config_for_rate 的兜底一致。
    const uint32_t normalized = l2hc::preferred_rate();
    port::note_preferred_rate(normalized ? normalized : 48000);
    port::info("l2hc_rate_hz_pref", static_cast<int>(normalized), 0);
}

// 最近一次协商读到的栈显式速率请求（kUser+8 原值）：
// 0=无请求、2=显式48k、8=显式96k、10=48|96 掩码。
extern "C" __attribute__((visibility("default"), used)) JNIEXPORT jint JNICALL
Java_io_github_wxxsfxyzm_codecinjector_l2hc_L2hcNative_nativeLastRateRequest(JNIEnv*, jclass) {
    return static_cast<jint>(l2hc::last_rate_request_value());
}

// 协商出的码率阶梯（kbps，从高到低）。开发者选项用它显示每个档位的真实值。
extern "C" __attribute__((visibility("default"), used)) JNIEXPORT jintArray JNICALL
Java_io_github_wxxsfxyzm_codecinjector_l2hc_L2hcNative_nativeBitrateLadder(JNIEnv* env, jclass) {
    uint16_t kbps[8] = {0};
    const size_t n = l2hc::bitrate_ladder_snapshot(kbps, 8);
    jintArray out = env->NewIntArray(static_cast<jsize>(n));
    if (!out) return nullptr;
    jint values[8];
    for (size_t i = 0; i < n; ++i) values[i] = static_cast<jint>(kbps[i]);
    env->SetIntArrayRegion(out, 0, static_cast<jsize>(n), values);
    return out;
}

// 开发者选项的显示档位表：扁平数组 [role0, kbps0, role1, kbps1, ...]。
// role 见 l2hc_interface.h 的 DisplayRole；kbps 是该档真实码率。
extern "C" __attribute__((visibility("default"), used)) JNIEXPORT jintArray JNICALL
Java_io_github_wxxsfxyzm_codecinjector_l2hc_L2hcNative_nativeDisplayEntries(JNIEnv* env, jclass) {
    // display_entries_snapshot 的 capacity 单位是 (role,kbps) 对，每个条目写 2 个 uint32；
    // 最多 16 对（1 自适应 + 8 阶梯 + 3 超频），缓冲区必须是 32 个 uint32（极昼D）。
    constexpr size_t kMaxDisplayPairs = 16;
    uint32_t pairs[kMaxDisplayPairs * 2];
    const size_t n = l2hc::display_entries_snapshot(pairs, kMaxDisplayPairs);
    jintArray out = env->NewIntArray(static_cast<jsize>(n * 2));
    if (!out) return nullptr;
    env->SetIntArrayRegion(out, 0, static_cast<jsize>(n * 2),
                           reinterpret_cast<const jint*>(pairs));
    return out;
}

// 当前自适应实际码率（kbps），0 表示还没有起流。
extern "C" __attribute__((visibility("default"), used)) JNIEXPORT jint JNICALL
Java_io_github_wxxsfxyzm_codecinjector_l2hc_L2hcNative_nativeActiveBitrateKbps(JNIEnv*, jclass) {
    return static_cast<jint>(l2hc::active_bitrate_kbps());
}

// 距最近一帧输出的毫秒数（0xffffffff=从未出帧）。采样率切换后用来判断
// reconfig 是否让音频恢复；数值持续很小即可跳过物理重连。
extern "C" __attribute__((visibility("default"), used)) JNIEXPORT jint JNICALL
Java_io_github_wxxsfxyzm_codecinjector_l2hc_L2hcNative_nativeMsSinceLastFrame(JNIEnv*, jclass) {
    const uint32_t ms = l2hc::ms_since_last_frame();
    return static_cast<jint>(ms > 0x7fffffffu ? 0x7fffffff : ms);
}

// 距最近一次非静音 PCM 的毫秒数（0xffffffff=尚无）。HVS 用它判断真实播放起停，
// 避免把 A2DP 暂停后约 3 秒尾部静音算进播放时长。
extern "C" __attribute__((visibility("default"), used)) JNIEXPORT jint JNICALL
Java_io_github_wxxsfxyzm_codecinjector_l2hc_L2hcNative_nativeMsSinceLastAudible(JNIEnv*, jclass) {
    const uint32_t ms = l2hc::ms_since_last_audible();
    return static_cast<jint>(ms > 0x7fffffffu ? 0x7fffffff : ms);
}

// ---- 高清空间音频 HVS 1.5 调试/控制接口（极昼D） ----
extern "C" __attribute__((visibility("default"), used)) JNIEXPORT void JNICALL
Java_io_github_wxxsfxyzm_codecinjector_l2hc_L2hcNative_nativeSetHvsEnabled(JNIEnv*, jclass,
                                                                           jboolean enabled) {
    l2hc::hvs::set_enabled(enabled == JNI_TRUE);
}

// 内置 HVS 资产开关（极昼D）：false 时 native 只尝试外置组。
extern "C" __attribute__((visibility("default"), used)) JNIEXPORT void JNICALL
Java_io_github_wxxsfxyzm_codecinjector_l2hc_L2hcNative_nativeSetHvsBuiltinEnabled(
        JNIEnv*, jclass, jboolean enabled) {
    l2hc::hvs::set_builtin_enabled(enabled == JNI_TRUE);
}

extern "C" __attribute__((visibility("default"), used)) JNIEXPORT void JNICALL
Java_io_github_wxxsfxyzm_codecinjector_l2hc_L2hcNative_nativeSetHvsMode(JNIEnv*, jclass,
                                                                        jint mode) {
    l2hc::hvs::set_mode(mode);
}

extern "C" __attribute__((visibility("default"), used)) JNIEXPORT void JNICALL
Java_io_github_wxxsfxyzm_codecinjector_l2hc_L2hcNative_nativeSetHvsRoom(JNIEnv*, jclass,
                                                                        jint room) {
    l2hc::hvs::set_room(room);
}

extern "C" __attribute__((visibility("default"), used)) JNIEXPORT void JNICALL
Java_io_github_wxxsfxyzm_codecinjector_l2hc_L2hcNative_nativeSetHvsQuaternion(
        JNIEnv*, jclass, jfloat w, jfloat x, jfloat y, jfloat z) {
    l2hc::hvs::set_quaternion(w, x, y, z);
}

extern "C" __attribute__((visibility("default"), used)) JNIEXPORT jstring JNICALL
Java_io_github_wxxsfxyzm_codecinjector_l2hc_L2hcNative_nativeHvsStatus(JNIEnv* env, jclass) {
    char buf[160];
    snprintf(buf, sizeof(buf), "enabled=%d mode=%d room=%d fault=%d(%s) source=%d",
             l2hc::hvs::enabled() ? 1 : 0, l2hc::hvs::mode(), l2hc::hvs::room(),
             l2hc::hvs::fault(), l2hc::hvs::fault_name(), l2hc::hvs::source());
    return env->NewStringUTF(buf);
}

// 实际渲染是否已启用（Java 请求开启但 fail-closed 时为 false，极昼D）。
extern "C" __attribute__((visibility("default"), used)) JNIEXPORT jboolean JNICALL
Java_io_github_wxxsfxyzm_codecinjector_l2hc_L2hcNative_nativeHvsActive(JNIEnv*, jclass) {
    return l2hc::hvs::enabled() ? JNI_TRUE : JNI_FALSE;
}

// HVS fail-closed 故障码/名称/资产来源（极昼D）。
extern "C" __attribute__((visibility("default"), used)) JNIEXPORT jint JNICALL
Java_io_github_wxxsfxyzm_codecinjector_l2hc_L2hcNative_nativeHvsFault(JNIEnv*, jclass) {
    return static_cast<jint>(l2hc::hvs::fault());
}

extern "C" __attribute__((visibility("default"), used)) JNIEXPORT jstring JNICALL
Java_io_github_wxxsfxyzm_codecinjector_l2hc_L2hcNative_nativeHvsFaultName(JNIEnv* env, jclass) {
    return env->NewStringUTF(l2hc::hvs::fault_name());
}

extern "C" __attribute__((visibility("default"), used)) JNIEXPORT jint JNICALL
Java_io_github_wxxsfxyzm_codecinjector_l2hc_L2hcNative_nativeHvsSource(JNIEnv*, jclass) {
    return static_cast<jint>(l2hc::hvs::source());
}

// 内置 HVS 资产释放后恢复 SELinux 标签（selinux_android_restorecon，失败仅记录，极昼D）。
extern "C" __attribute__((visibility("default"), used)) JNIEXPORT jint JNICALL
Java_io_github_wxxsfxyzm_codecinjector_l2hc_L2hcNative_nativeHvsRestorecon(
        JNIEnv* env, jclass, jstring jpath) {
    if (!env || !jpath) return -1;
    const char* path = env->GetStringUTFChars(jpath, nullptr);
    if (!path) return -1;
    int rc = -1;
    void* selinux = dlopen("libselinux.so", RTLD_NOW | RTLD_LOCAL);
    if (selinux) {
        using RestoreconFn = int (*)(const char*, unsigned int);
        auto fn = reinterpret_cast<RestoreconFn>(
                dlsym(selinux, "selinux_android_restorecon"));
        if (!fn) fn = reinterpret_cast<RestoreconFn>(dlsym(selinux, "restorecon"));
        if (fn) {
            // SELINUX_ANDROID_RESTORECON_RECURSE = 1
            rc = fn(path, 1u);
        }
        dlclose(selinux);
    }
    env->ReleaseStringUTFChars(jpath, path);
    return static_cast<jint>(rc);
}

// 设置 HVS 目标耳机地址，供 native HID 链路把目标耳机的 incoming HID 连接
// 引导到 btif_hh 正常 resume 流程（极昼D）。
extern "C" __attribute__((visibility("default"), used)) JNIEXPORT void JNICALL
Java_io_github_wxxsfxyzm_codecinjector_l2hc_L2hcNative_nativeSetHvsTargetAddr(
        JNIEnv* env, jclass, jbyteArray mac) {
    if (!mac || env->GetArrayLength(mac) != 6) {
        l2hc::hvs_hid::set_target_addr(nullptr);
        return;
    }
    jbyte raw[6];
    env->GetByteArrayRegion(mac, 0, 6, raw);
    l2hc::hvs_hid::set_target_addr(reinterpret_cast<const uint8_t*>(raw));
}
// 暂停后重新 Follow 时调用：重置 HVS 算法内部姿态状态（极昼D）。
extern "C" __attribute__((visibility("default"), used)) JNIEXPORT jboolean JNICALL
Java_io_github_wxxsfxyzm_codecinjector_l2hc_L2hcNative_nativeHvsRecenter(JNIEnv*, jclass) {
    return l2hc::hvs::recenter() ? JNI_TRUE : JNI_FALSE;
}

extern "C" __attribute__((visibility("default"), used)) JNIEXPORT jboolean JNICALL
Java_io_github_wxxsfxyzm_codecinjector_l2hc_L2hcNative_nativeTakeHidImuAbnormal(JNIEnv*, jclass) {
    return l2hc::hvs_hid::take_order_abnormal() ? JNI_TRUE : JNI_FALSE;
}

extern "C" __attribute__((visibility("default"), used)) JNIEXPORT void JNICALL
Java_io_github_wxxsfxyzm_codecinjector_l2hc_L2hcNative_nativeHvsMarkFollowAck(JNIEnv*, jclass) {
    l2hc::hvs::mark_follow_ack();
}

// 发送 Hiecho AudioMgmt 场景请求（msgid 2）。官方空间低延迟模式在 2B58 Follow
// 成功后发 17（GAME），退出时恢复 0；必须由蓝牙进程调用，才能复用 l2c echo 通道。
extern "C" __attribute__((visibility("default"), used)) JNIEXPORT jboolean JNICALL
Java_io_github_wxxsfxyzm_codecinjector_l2hc_L2hcNative_nativeSendHiechoAudioScene(
        JNIEnv* env, jclass, jbyteArray mac, jint scene) {
    if (!mac || env->GetArrayLength(mac) != 6) return JNI_FALSE;
    jbyte raw[6];
    env->GetByteArrayRegion(mac, 0, 6, raw);
    const bool ok = l2hc::echo::send_audio_scene(
            reinterpret_cast<const uint8_t*>(raw), static_cast<uint8_t>(scene));
    return ok ? JNI_TRUE : JNI_FALSE;
}

// A2DP 发包存活探测与 MIUI reconfig gate hook 状态（极昼D）：
// 供 Java 侧原地切 codec 后验证写路径是否真正恢复；失败则回退断开重连。
extern "C" __attribute__((visibility("default"), used)) JNIEXPORT jlong JNICALL
Java_io_github_wxxsfxyzm_codecinjector_l2hc_L2hcNative_nativeWriteReqCount(JNIEnv*, jclass) {
    return static_cast<jlong>(port::write_ok_count());
}

extern "C" __attribute__((visibility("default"), used)) JNIEXPORT jint JNICALL
Java_io_github_wxxsfxyzm_codecinjector_l2hc_L2hcNative_nativeMsSinceLastWrite(JNIEnv*, jclass) {
    return static_cast<jint>(port::ms_since_last_write());
}

extern "C" __attribute__((visibility("default"), used)) JNIEXPORT jint JNICALL
Java_io_github_wxxsfxyzm_codecinjector_l2hc_L2hcNative_nativeAidlBypassState(JNIEnv*, jclass) {
    return static_cast<jint>(port::aidl_bypass_status());
}

extern "C" __attribute__((visibility("default"), used)) JNIEXPORT jlong JNICALL
Java_io_github_wxxsfxyzm_codecinjector_l2hc_L2hcNative_nativeAidlHookCalls(JNIEnv*, jclass) {
    return static_cast<jlong>(port::aidl_bypass_calls());
}

// true=允许 L2HC 参与 codec 选择（默认），false=独立空间音频切 AAC 期间跳过 L2HC（极昼D）。
extern "C" __attribute__((visibility("default"), used)) JNIEXPORT void JNICALL
Java_io_github_wxxsfxyzm_codecinjector_l2hc_L2hcNative_nativeSetL2hcSelectable(
        JNIEnv*, jclass, jboolean allowed) {
    port::set_l2hc_select_allowed(allowed == JNI_TRUE);
    port::info("l2hc_selectable", allowed == JNI_TRUE, 0);
}
