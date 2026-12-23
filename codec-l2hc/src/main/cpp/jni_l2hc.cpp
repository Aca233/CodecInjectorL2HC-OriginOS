// 作者：LostMyMind
#include <jni.h>
#include <android/log.h>
#include <stdio.h>
#include <mutex>

#include "hvs_stage.h"
#include "hvs_jni_bridge.h"
#include "l2c_echo_hook.h"
#include "l2hc_codec_state.h"
#include "l2hc_interface.h"
#include "port_api.h"

// ---- HVS 流启停 native -> Java 回调（极昼D） ----
namespace {
JavaVM* g_hvs_vm = nullptr;
jclass g_hvs_native_class = nullptr;
jmethodID g_hvs_stream_method = nullptr;
std::mutex g_hvs_cb_lock;

void ensure_hvs_callback(JNIEnv* env, jclass clazz) {
    std::lock_guard<std::mutex> lock(g_hvs_cb_lock);
    if (g_hvs_stream_method != nullptr) return;
    if (g_hvs_vm == nullptr) env->GetJavaVM(&g_hvs_vm);
    if (g_hvs_native_class == nullptr && clazz != nullptr) {
        g_hvs_native_class = static_cast<jclass>(env->NewGlobalRef(clazz));
    }
    if (g_hvs_native_class == nullptr) return;
    jmethodID method = env->GetStaticMethodID(
            g_hvs_native_class, "onNativeHvsStreamState", "(Z)V");
    if (method != nullptr) {
        g_hvs_stream_method = method;
    } else {
        env->ExceptionClear();
    }
}
}  // namespace

void l2hc::notify_hvs_stream_state(bool active) {
    JavaVM* vm = nullptr;
    jclass cls = nullptr;
    jmethodID method = nullptr;
    {
        std::lock_guard<std::mutex> lock(g_hvs_cb_lock);
        vm = g_hvs_vm;
        cls = g_hvs_native_class;
        method = g_hvs_stream_method;
    }
    if (vm == nullptr || cls == nullptr || method == nullptr) return;
    JNIEnv* env = nullptr;
    bool attached = false;
    jint rc = vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6);
    if (rc == JNI_EDETACHED) {
        if (vm->AttachCurrentThreadAsDaemon(&env, nullptr) != JNI_OK) {
            return;
        }
        attached = true;
    } else if (rc != JNI_OK) {
        return;
    }
    env->CallStaticVoidMethod(cls, method, active ? JNI_TRUE : JNI_FALSE);
    if (env->ExceptionCheck()) {
        __android_log_print(ANDROID_LOG_WARN, "CodecInjector",
                            "stage=hvs event=stream_callback_exception");
        env->ExceptionClear();
    }
    if (attached) vm->DetachCurrentThread();
}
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
    uint32_t pairs[16];
    const size_t n = l2hc::display_entries_snapshot(pairs, 16);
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

// ---- 高清空间音频 HVS 1.5 调试/控制接口（极昼D） ----
extern "C" __attribute__((visibility("default"), used)) JNIEXPORT void JNICALL
Java_io_github_wxxsfxyzm_codecinjector_l2hc_L2hcNative_nativeSetHvsEnabled(JNIEnv* env, jclass clazz,
                                                                           jboolean enabled) {
    ensure_hvs_callback(env, clazz);
    l2hc::hvs::set_enabled(enabled == JNI_TRUE);
}

extern "C" __attribute__((visibility("default"), used)) JNIEXPORT void JNICALL
Java_io_github_wxxsfxyzm_codecinjector_l2hc_L2hcNative_nativeSetHvsMode(JNIEnv* env, jclass clazz,
                                                                        jint mode) {
    ensure_hvs_callback(env, clazz);
    l2hc::hvs::set_mode(mode);
}

extern "C" __attribute__((visibility("default"), used)) JNIEXPORT void JNICALL
Java_io_github_wxxsfxyzm_codecinjector_l2hc_L2hcNative_nativeSetHvsRoom(JNIEnv*, jclass,
                                                                        jint room) {
    l2hc::hvs::set_room(room);
}

extern "C" __attribute__((visibility("default"), used)) JNIEXPORT void JNICALL
Java_io_github_wxxsfxyzm_codecinjector_l2hc_L2hcNative_nativeSetHvsQuaternion(
        JNIEnv* env, jclass clazz, jfloat w, jfloat x, jfloat y, jfloat z) {
    ensure_hvs_callback(env, clazz);
    l2hc::hvs::set_quaternion(w, x, y, z);
}

extern "C" __attribute__((visibility("default"), used)) JNIEXPORT jstring JNICALL
Java_io_github_wxxsfxyzm_codecinjector_l2hc_L2hcNative_nativeHvsStatus(JNIEnv* env, jclass) {
    char buf[96];
    snprintf(buf, sizeof(buf), "enabled=%d mode=%d room=%d",
             l2hc::hvs::enabled() ? 1 : 0, l2hc::hvs::mode(), l2hc::hvs::room());
    return env->NewStringUTF(buf);
}

// 暂停后重新 Follow 时调用：重置 HVS 算法内部姿态状态（极昼D）。
extern "C" __attribute__((visibility("default"), used)) JNIEXPORT jboolean JNICALL
Java_io_github_wxxsfxyzm_codecinjector_l2hc_L2hcNative_nativeHvsRecenter(JNIEnv*, jclass) {
    return l2hc::hvs::recenter() ? JNI_TRUE : JNI_FALSE;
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