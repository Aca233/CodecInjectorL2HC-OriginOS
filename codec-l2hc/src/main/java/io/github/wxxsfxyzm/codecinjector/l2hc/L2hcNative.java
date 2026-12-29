// 作者：LostMyMind
package io.github.wxxsfxyzm.codecinjector.l2hc;

/** L2HC codec 插件的 native 控制接口（在模块的 native library 里）。 */
final class L2hcNative {
    private L2hcNative() {
    }

    /**
     * 码率档位：0 自适应（沿协商到的掩码阶梯从最高档往下走），
     * 1/2/3/4 固定为阶梯的第 1/2/3/4 档。
     * 阶梯来自耳机通告的码率掩码（常见的是 320/192/144 kbps）。
     */
    static native void nativeSetQualityMode(int mode);

    /** 启用让耳机通告 L2HC 的 Echo1 audio-SDP 握手。 */
    static native void nativeSetEchoEnabled(boolean enabled);

    /**
     * 采样率偏好（Hz）：框架无显式请求速率时使用。0=未设置（首次连接按耳机声明
     * 最高档初始化）；44100/48000/88200/96000=用户设定，跨重连一直沿用。
     * 框架每连接的请求（开发者选项「蓝牙音频采样率」）写进 codec 对象，且始终
     * 优先于本值。仿照原作者的 SSC nativeSetUhq。
     */
    static native void nativeSetRateHz(int rateHz);

    /**
     * 最近一次协商读到的栈显式速率请求（kUser+8 原值）：
     * 0=无请求、2=显式 48k、8=显式 96k、10=48|96 掩码。
     * 只有显式 2/8 才代表用户在开发者选项下拉里选过采样率。
     */
    static native int nativeLastRateRequest();

    /** 协商出的码率阶梯（kbps，从高到低）；还没起流时返回空数组。 */
    static native int[] nativeBitrateLadder();

    /**
     * 开发者档位显示表，扁平 [role, kbps, role, kbps, ...]。
     * role: 0=自适应起点 1=偏重连接质量 2=兼顾 3=偏重音频质量 4=超频档位。
     * 由耳机声明档位 + 未声明的 320/640/960（超频）去重后升序生成。
     */
    static native int[] nativeDisplayEntries();

    /** 当前自适应实际码率（kbps），0 表示还没有起流。 */
    static native int nativeActiveBitrateKbps();

    /**
     * 距最近一帧实际输出的毫秒数；从未出帧返回一个很大的值。
     * 采样率切换后用它判断 reconfig 是否让音频恢复：帧持续输出则不必物理重连。
     */
    static native int nativeMsSinceLastFrame();
    static native int nativeMsSinceLastAudible();

    // ---- 高清空间音频 HVS 1.5（极昼D） ----
    static native void nativeSetHvsEnabled(boolean enabled);
    /** 内置 HVS 资产/库开关：false 时只尝试外置组，不读 APK 内置资产（极昼D）。 */
    static native void nativeSetHvsBuiltinEnabled(boolean enabled);
    /** HVS 目标耳机地址（6 字节，与 getAddress() 显示的段顺序一致），传 null 清除。 */
    static native void nativeSetHvsTargetAddr(byte[] mac);
    static native void nativeSetHvsMode(int mode);
    static native void nativeSetHvsRoom(int room);
    static native void nativeSetHvsQuaternion(float w, float x, float y, float z);
    static native String nativeHvsStatus();
    /** 实际 HVS 渲染是否启用（请求开启但 fail-closed 时为 false，极昼D）。 */
    static native boolean nativeHvsActive();
    /** HVS fail-closed 故障码：0=正常，1=LIB_UNAVAILABLE，2=ASSET_MISSING，3=ROOM_SIZE_BAD，4=SETPARA_FAILED，5=INIT_FAILED（极昼D）。 */
    static native int nativeHvsFault();
    static native String nativeHvsFaultName();
    /** HVS 当前资产来源：0=无，1=外置，2=内置（极昼D）。 */
    static native int nativeHvsSource();
    /** 对内置 HVS 资产目录/文件执行 restorecon（失败返回非 0，极昼D）。 */
    static native int nativeHvsRestorecon(String path);

    /**
     * 发送 Hiecho AudioMgmt 场景请求（msgid 2）：17=GAME，官方空间低延迟模式
     * 在 2B58 Follow 成功后发送，退出时恢复 0（极昼D）。
     * mac 是 6 字节 RawAddress（蓝牙地址逆序），需在蓝牙进程调用。
     */
    static native boolean nativeSendHiechoAudioScene(byte[] mac, int scene);

    /** 重新初始化 HVS 算法内部姿态状态，暂停后重新 Follow 时归零（极昼D）。 */
    static native boolean nativeHvsRecenter();
    static native void nativeHvsMarkFollowAck();
    /** HID 通道是否出现新的 order==-1 异常（消费后清零，极昼D）。 */
    static native boolean nativeTakeHidImuAbnormal();

    /** 任意 codec 的 A2DP 成功发包累计次数（原地切码后验活，极昼D）。 */
    static native long nativeWriteReqCount();

    /** 距最近一次成功 A2DP 发包的毫秒数；从未成功过返回 0x7fffffff（极昼D）。 */
    static native int nativeMsSinceLastWrite();

    /** MIUI reconfig gate hook 状态：1=符号安装 2=BL 解码安装 -1=禁用 -2=不可用 -3=失败（极昼D）。 */
    static native int nativeAidlBypassState();

    /** is_aidl_enabled hook 被调用次数（极昼D）。 */
    static native long nativeAidlHookCalls();

    /** 是否允许 L2HC 参与 codec 选择（false=切 AAC 期间跳过 L2HC；极昼D）。 */
    static native void nativeSetL2hcSelectable(boolean allowed);
}
