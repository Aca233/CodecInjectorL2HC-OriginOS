<a id="zh"></a>
[中文](#zh) | [English](#en)

# CodecInjector OriginOS（by Aca233）

> 本仓库是基于 [LostMyMind/CodecInjectorL2HC](https://github.com/LostMyMind/CodecInjectorL2HC) 与 [wxxsfxyzm/CodecInjector](https://github.com/wxxsfxyzm/CodecInjector) 的 **OriginOS 7（vivo / MediaTek Android 17）适配分支**（独立包名 `io.github.aca233.codecinjector.originos`，版本 `1.0.7-L2HC-originos-aca233`），已于 **vivo X300（OriginOS 7 / Android 17 SDK 37 / Dimensity 9500 MT6993）+ HUAWEI FreeClip 2** 实机编译与验证。

### OriginOS 7 适配亮点

- **L2HC 2.0 软件编码注入（48 kHz / 96 kHz，24-bit）**：完整适配 MediaTek Android 17 `libbluetooth_jni.so`（MTK `A2dpCodecConfig` +8 字节结构偏移、复用槽位 5 / 软件路由 `Opus` ID `0x100e0ff`、`memfd_create` + `android_dlopen_ext` 绕过 SELinux `execute_no_trans`）。
- **L2HC 2.0 ↔ 原版 AAC 开发者选项自由反复切换**：将 L2HC 优先级设置为 `50001`（低于 `CODEC_PRIORITY_HIGHEST`），并配合 `HvsLinkGuard` 外部编解码器偏好记录，开发者选项切换 AAC / L2HC 零回弹、免重启。
- **内置 HVS 1.5 高清空间音频支持**：兼容 `extractNativeLibs=false` 下的 APK 内置 sibling `.so` 路径与 `/data/misc/bluetooth/hvs_builtin` 资产；同时兼容 `/data/misc/bluetooth/` 外置资产组。
- **华为智慧音频 2.0.8.343 适配**：修复混淆后合成 lambda 方法（如 `y1`）匹配，兼容高清空间音频卡片、声场预设、音质偏好与 SPP 代理；对 vivo `HidHostService` 三 Map 结构精确按名定位 `mInputDevices`，并加入 `SPPBatteryHelper` 崩溃防护。
- **独立安装共存**：仅激活 L2HC 功能，跳过小米专属 HyperOS/Dolby hook，避免跨 ROM 误触发。

### OriginOS 7 推荐 LSPosed 作用域（仅需勾选以下 3 项）

| 包名 | 用途 |
|---|---|
| `com.android.bluetooth` | L2HC 2.0 软编注入、HVS 1.5、L2HC ↔ AAC 切换、HID / SPP 保护 |
| `com.android.settings` | 开发者选项编解码器列表、L2HC 播放质量设置、蓝牙详情页标签 |
| `com.huawei.smartaudio` | 华为智慧音频（2.0.8.343）高清空间音频卡片与 SPP 代理 |

> ⚠️ **不要**与 `HuaweiPods OriginOS` 同时在 LSPosed 中启用（两者均会 hook `com.android.bluetooth` 与 `com.huawei.smartaudio`）。

### 开源致谢（GPL-3.0）

- 上游 L2HC 2.0 / HVS 1.5 完整实现：[LostMyMind/CodecInjectorL2HC](https://github.com/LostMyMind/CodecInjectorL2HC)（作者：极昼D）
- 原版 CodecInjector 核心架构：[wxxsfxyzm/CodecInjector](https://github.com/wxxsfxyzm/CodecInjector)
- L2HC 洁净室编码器：[LostMyMind/l2hc-android-cleanroom](https://github.com/LostMyMind/l2hc-android-cleanroom)
- OriginOS 7 / vivo MTK Android 17 适配与打包：[Aca233](https://github.com/Aca233)（遵循 GPL-3.0 协议开源）

---

# CodecInjector（上游原版说明 / 中文）

这是一个面向运行 HyperOS 4 的小米手机的 LSPosed 模块，将厂商蓝牙编解码器以软件编码器形式注入系统蓝牙协议栈；空间音频由手机自带的 Dolby Spatializer 或华为 HVS 1.5 渲染，头部追踪由耳机提供：

| 耳机 | 编解码器 | 空间音频 | 头部追踪 |
|---|---|---|---|
| Samsung Galaxy Buds | SSC 48 kHz、SSC UHQ 96 kHz | Dolby Spatializer | 通过 Galaxy Buds 管理器的会话实现转头与点头 |
| Apple AirPods | AAC-ELD 48 kHz | Dolby Spatializer | 通过 HyperOS 自带的 AirPods 通道实现转头与点头 |
| Huawei FreeClip 2 | L2HC 2.0 48/96 kHz，最高 960 kbps（超频档位） | HVS 1.5 扩展（48 kHz，高清空间音频）；无 HVS 资产时回退独立空间音频（自动切 AAC） | 跟随/固定，通过华为 MBB 会话读取 IMU |

已在 Galaxy Buds4 Pro、AirPods Pro 3 和华为 FreeClip 2 上测试。

## 功能

### 三星无缝编解码器（Galaxy Buds）

- **SSC 48 kHz 与 SSC UHQ 96 kHz。** 注册为厂商编解码器索引 18，codec ID `0x00000001030075ff`，按三星协议栈的方式协商并在 CPU 上编码。比特率可根据发送队列自适应，也可在开发者选项中固定。
- **开源 SSC 编码器。** SSC 是 CELT（Opus 的音乐编解码器）的少量修改版：拥有自己的 22 频段模式、24 位区间编码器、无后置滤波器抽头集、逐帧 TF 与分配规则，以及 4 字节帧头。本模块基于 libopus 使用独立实现进行编码（`third_party/opus`、`codec-ssc/src/main/cpp/open`），不包含任何三星代码。已在 Galaxy Buds4 Pro 上验证所有比特率（UHQ 584/291/152 kbps，48 kHz 192/128/88 kbps）。[编码损耗基准](docs/ssc-benchmark.md)：在 291–584 kbps 下，25 Hz 到 48 kHz 的每个 1/3 倍频程与输入的偏差不超过 0.3 dB，响度不变；152 kbps（自适应最低档）受格式限制，带宽截止到 16 kHz。
- **Galaxy Buds 管理器集成。** 管理器的 360 音频、头部追踪和 UHQ（“高级音质”）开关直接驱动本实现；UHQ 按设备分别保存。

### Apple AAC-ELD（AirPods）

- **AAC-ELD。** Apple 的 AAC-ELD（vendor `0x004c`，codec `0x8001`）注册为厂商编解码器索引 17，codec ID `0x0000008001004cff`，采用 Apple 音源发送的配置（48 kHz 立体声、480 采样帧、265 kbps CBR、Apple AU 封装）。使用蓝牙协议栈中已有的 FDK AAC 编码器编码。
- **HyperOS 的 AirPods 页面。** 系统空间音频开关被替换为本模块的下拉选项（关闭、固定、头部追踪；按设备保存），同时移除 AAC 开关（在 AAC-ELD 启用时切换该开关会导致音频流无声）。

### 华为 L2HC 2.0（FreeClip 2）

- **48 kHz 与 96 kHz 的 L2HC 2.0。** 注册为厂商编解码器索引 16，codec ID `0x0000004c37027dff`（vendor `0x027d`，codec `0x4c37`），24 位，按华为协议栈的方式协商。采样率跟随系统开发者选项“蓝牙音频采样率”，并在连接间记住；切换采样率会自动重新协商并重启会话，无需重新连接。
- **软件编码与协议栈发包。** L2HC 编码器由开源洁净室项目 [l2hc-android-cleanroom](https://github.com/LostMyMind/l2hc-android-cleanroom) 提供，以 `libl2hcV2.so` 形式由本模块加载并在 CPU 上编码；编码后的帧通过蓝牙协议栈正常的 enqueue 路径发送，不启用 offload，也不走单独的直接通道。若遇到声音异常，可将其他来源的 `libl2hcV2.so` 放到 `/data/misc/bluetooth/libl2hcV2.so` 进行替换测试（模块会优先加载该外置文件）；删除该文件即可恢复 APK 内置版本。
- **码率档位。** 开发者选项提供“L2HC 播放质量”设置，档位会按耳机声明的能力动态生成，并额外提供未声明档位的“超频档位”。L2HC 2.0 的标准码率档位为 96/144/192/256/320/528/640/960 kbps；FreeClip 2 的 CIE 仅声明 320/192/144 kbps（掩码 `0x0160`）和 24 位深度。选择超出耳机声明的档位时，实际码率会超过耳机声明的解码能力上限——测试中 640/960 kbps 在 FreeClip 2 上可以出声，但不保证其他耳机或长期稳定；保守使用建议停留在声明范围内的档位或自适应档。1500 kbps 等更高档位需要耳机侧与控制器专属支持，仅靠主机端无法实现。

#### HVS 1.5 高清空间音频扩展

HVS 1.5 是 L2HC 链路的高清空间音频扩展，由手机侧在 L2HC 编码前处理 PCM。

- **手机侧渲染。** 华为 HVS 1.5 库通过 `libaudio_hvs_1_5.so`、HRTF/混响数据与房间配置工作。仅支持 48 kHz 立体声；96 kHz L2HC 会话会绕过 HVS。模式包括关闭、跟随（头部追踪）和固定。声场预设包括默认、听书、影院、音乐厅，映射到华为的房间配置；对 FreeClip 2 还会自动选择佩戴模式（半入耳，共 25 个房间条目，覆盖五种佩戴模式）。
- **基于华为 MBB 会话的头部追踪。** 耳机 IMU 姿态通过华为 MBB SPP 协议接收，并在跟随模式下作为 HVS 四元数应用。跟随/固定切换、佩戴检测（追踪时需双耳佩戴）、暂停/恢复和原点重置均由蓝牙进程处理。
- **华为智慧音频集成。** 模块通过 DexKit hook 华为智慧音频 App（`com.huawei.smartaudio`，已在 2.0.7.321 测试），在不依赖华为 AAM 服务的情况下显示“高清空间音频”卡片：关闭 / 跟随 / 固定、四种声场预设、音质偏好（声音质量优先 / 连接质量优先）以及双连接互斥，都会跟随蓝牙进程中的 L2HC/HVS 状态。蓝牙进程始终是唯一状态来源。
- **资产与回退。** 本仓库不内置 HVS 闭源库或资产，需要提供完整的外置资产组：`/data/misc/bluetooth/libaudio_hvs_1_5.so` 以及包含 `hrtfConfig.bin`、`reverbConfig.bin`、`hvs_config.xml` 和 `room_00.bin`–`room_24.bin` 的 `/data/misc/bluetooth/hvs/`。资产组会整体校验，不会跨组混用。若外置组缺失或不完整，HVS 会以 fail-closed 方式关闭，并在可用时回退到智慧音频的普通/独立空间音频路径。

### 空间音频与头部追踪

- **渲染。** 编码前，PCM 会经过手机的 Dolby Spatializer，通过 AIDL 音频效果 HAL 按系统 Spatializer 的方式调用。启用 HVS 时，华为 L2HC 会话则改为使用上文所述的 HVS 1.5 阶段。
- **独立空间音频（HVS 资产不可用时的回退路径）。** 当 HVS 资产不可用、智慧音频显示“普通空间音频（独立空间音频）”卡片时，空间音频由耳机侧渲染（FreeClip 2 固件仅在 AAC 链路下实际渲染）：开启跟随/固定时会临时让 L2HC 退出编解码器选择并切换到 AAC，待 AAC 生效后再通过 MBB `2B B4` 下发对应模式；关闭时先发送 `2B B4` 关闭独立空间音频，再切回 L2HC。开启高清空间音频（HVS）时会退出独立空间音频状态并下发关闭命令，避免两套空间音频路径互斥。
- **头部姿态。** 耳机姿态转换为头部偏航（转头）和俯仰（点头）：
  - Galaxy Buds：从 Galaxy Buds 管理器自身的 SPP 会话读取。
  - AirPods：通过 HyperOS 蓝牙服务（`com.xiaomi.bluetooth`）已持有的 AACP 通道订阅运动服务，因此其自带 AirPods 功能不受影响。
  - 华为 FreeClip 2：通过华为 MBB SPP 会话读取，用于 HVS 1.5 头部追踪。
- **重新居中**遵循 AOSP 的头部追踪处理器：头部静止 6 秒（偏移在 10.5 度以内）后，该方向成为正前方，声场以最高 0.8 rad/s 的速度平滑过渡。在耳机坐标系允许的情况下，俯仰以重力为参考，因此声场在房间中保持水平。HVS 有自己的跟随/固定模式和原点重置。
- **系统 Spatializer（可选 `spatializer-zn` 模块）。** 使用 `spatializer-zn/` 中的 KernelSU 模块（Zygisk Next，仅音频 HAL），HyperOS 自带的 Spatializer 也能渲染到这些软件编解码器。Apple Music 的 Dolby Atmos 7.1.4 等多声道内容会在任何下混之前完成渲染，由耳机头部姿态驱动，并可应用 HyperOS 的 Dolby 与 MiSound 音效。系统 Spatializer 激活期间，本模块自身的 Dolby 阶段会让位。耳机的空间音频设置会选择对应的 HyperOS 音效（开：Dolby；关：原声）：Galaxy Buds 管理器的 360 音频开关，或 AirPods 页面的模式。参见 [docs/spatializer.md](docs/spatializer.md)。
- **Galaxy Buds 管理器拥有音效控制权，与 One UI 一致**（在 `spatializer-zn` 生效且使用 SSC 时）：
  - **设置：** 声音 → 音质与音效显示“正在使用 Galaxy Buds 音效”，并打开 Buds 管理器的音质与音效页面，而非 MiSound。
  - **安全应用、视频工具箱悬浮窗：** Dolby 按钮隐藏，音效增强（Sound enhancement）中显示 Buds 的 360 音频和头部追踪开关，并通过 Buds 管理器设置。
  - 未使用 `spatializer-zn` 时，不改动 HyperOS 自带的音效控制。

### Android 设置

- 开发者选项会将 SSC、AAC-ELD 和 L2HC 列为蓝牙编解码器，并为 SSC 和 L2HC 提供播放质量设置。
- 设备详情页会标注当前使用的编解码器。

## 支持的设备

**仅支持 arm64 上的小米 HyperOS 4（Android 17，API 37）**，并需 LSPosed（libxposed API 102）。其他 ROM（包括其他 Android 17 构建）均不支持：本模块依赖 HyperOS 的特性，例如小米音频 HAL 中的 Dolby Spatializer、音频 HAL 对 A2DP 软件会话的处理、HyperOS 设置中的开发者选项、设备页面与 AirPods 页面、HyperOS 的 AirPods 服务，以及小米蓝牙协议栈中的 MiniDebugInfo。

在 HyperOS 4 范围内不绑定具体版本：蓝牙协议栈目标（包括 FDK 编码器）会在运行时通过 MiniDebugInfo 按符号名解析，Galaxy Buds 管理器和华为智慧音频的混淆方法由 DexKit 定位，AirPods 运动服务按名称查找，因此系统和 App 更新无需重新适配偏移。华为智慧音频 hook 已针对 2.0.7.321 版本测试；无法解析的目标会被跳过，不影响其他功能。

## 环境要求

- SSC 和 AAC-ELD 不需要仓库之外的任何内容：两个编码器均从源码构建。
- L2HC 编码器来自开源洁净室项目 [l2hc-android-cleanroom](https://github.com/LostMyMind/l2hc-android-cleanroom)，以 `libl2hcV2.so` 随仓库提供在 `app/src/main/jniLibs/arm64-v8a/`。若声音异常，可将其他来源的 `libl2hcV2.so` 放到 `/data/misc/bluetooth/libl2hcV2.so` 进行替换测试；该外置文件会被优先加载，删除后恢复内置版本。
- 高清空间音频使用华为闭源 HVS 1.5 资产组，本仓库不包含这些文件。请在设备上提供完整外置资产组：动态库 `/data/misc/bluetooth/libaudio_hvs_1_5.so`，以及 `/data/misc/bluetooth/hvs/` 下的 `hrtfConfig.bin`（HRTF 配置）、`reverbConfig.bin`（混响配置）、`hvs_config.xml`（HVS 配置文件）和 `room_00.bin`–`room_24.bin`（25 个房间配置，每个文件固定为 `0x3a58` 字节）。资产组按整组校验，不会跨组混用；未提供、缺文件或校验不完整时，模块会关闭 HVS 并回退到普通空间音频。
- Android SDK platform 37、NDK `30.0.16138531`、CMake 4.1.2、JDK 25。

## 构建与安装

```sh
./gradlew assembleDebug                 # 输出 app/build/outputs/apk/debug/app-debug.apk
./gradlew testDebugUnitTest             # Java 单元测试
scripts/host-tests.sh                   # 主机原生单元测试（clang，ASan/UBSan）
```

默认构建不内置 HVS 资产（`hvsBuiltinAssets=false`）；如需启用内置路径，可传入 `-PhvsBuiltinAssets=true` 并在对应源码目录提供 HVS 库与资产。

在 LSPosed 中启用模块并勾选作用域：

| 包名 | 用途 |
|---|---|
| `com.android.bluetooth` | 编解码器、Dolby 空间音频、HVS 1.5 以及 L2HC/MBB |
| `com.android.settings` | 编解码器列表、质量设置、设备标签、AirPods 页面 |
| `com.samsung.accessory.budsunitemgr` | Galaxy Buds4 / Buds4 Pro 管理器：头部追踪与开关 |
| `com.samsung.accessory.paranmgr` | Galaxy Buds3 Pro 管理器：头部追踪与开关（尚未用耳机验证） |
| `com.xiaomi.bluetooth` | AirPods 头部追踪 |
| `com.huawei.smartaudio` | 华为智慧音频 App：高清空间音频卡片、声场预设、音质偏好与 SPP 代理 |
| `system`（系统框架） | 耳机空间音频设置驱动 HyperOS 音效；设置中的音效入口可能打开 Buds 管理器页面 |
| `com.miui.securitycenter` | 视频工具箱悬浮窗：隐藏 Dolby，并在音效增强中显示 Buds 的 360 音频和头部追踪 |

随后重启蓝牙、Galaxy Buds 管理器、`com.xiaomi.bluetooth` 和华为智慧音频（或重启手机）。LSPosed 不会为已启用的模块自动添加新的作用域条目：更新新增作用域后需手动勾选。

使用 HVS 时，蓝牙进程必须能够读取 `/data/misc/bluetooth/libaudio_hvs_1_5.so` 和 `/data/misc/bluetooth/hvs/` 下的完整资产组：

```text
/data/misc/bluetooth/libaudio_hvs_1_5.so
/data/misc/bluetooth/hvs/hrtfConfig.bin
/data/misc/bluetooth/hvs/reverbConfig.bin
/data/misc/bluetooth/hvs/hvs_config.xml
/data/misc/bluetooth/hvs/room_00.bin ... room_24.bin
```

必须提供完整资产组；模块不会混合使用不同来源的资产文件。

## 保持 Galaxy Wearable 与 Galaxy Buds 管理器运行

Galaxy Buds 的头部追踪、360 音频开关和 UHQ 开关运行在 Galaxy Buds 管理器（`com.samsung.accessory.budsunitemgr`）中，而该管理器需要 Galaxy Wearable 保持存活。One UI 会让这些 App 在后台存活；HyperOS 不会，它们离开前台后不久就会被杀掉。管理器被杀后，头部追踪会停止，直到它再次启动。SSC 音频本身、Dolby 空间音频以及已经应用的 UHQ 设置仍会继续工作，因为它们运行在蓝牙进程中。

因此，对 **Galaxy Wearable 和 Galaxy Buds 两者**：

1. 设置 → 应用 → 应用管理 → 对应 App → 开启 **自启动**。
2. 在同一页面 → 省电策略 → **无限制**。
3. 可选：在多任务界面锁定该 App。

也可以使用你偏好的其他方式保持存活（例如后台保活模块）。管理器重启后，模块会自动恢复上次的 360 音频和头部追踪开关，并重新挂载头部追踪。

AirPods 不需要这些：HyperOS 自带的 AirPods 服务是系统应用，会持续运行。华为智慧音频也需要安装以提供界面集成；L2HC 和 HVS 音频运行在蓝牙进程中。

## 目录结构

```
core/                     与编解码器无关的核心
  src/main/cpp/           蓝牙协议栈 hook、编解码器插件注册表、Dolby HAL 阶段、HAL
                          会话重启、运行时符号解析
  src/main/java/          PortRuntime、BluetoothHost、框架编解码器类型、设置编解码器列表、
                          头部追踪（HeadYaw、HeadTracker、PoseLink）
codec-ssc/                Galaxy Buds 的 SSC：编解码器插件、编码管线、Buds 管理器与设置质量桥接、
                          Buds 姿态采集
codec-aeld/               AirPods 的 AAC-ELD：编解码器插件、FDK 编码器、AU/RTP 打包、AACP
                          运动会话、AirPods 设置页面
codec-l2hc/               华为耳机的 L2HC 2.0：编解码器插件、开源 L2HC 编码器绑定、
                          48/96 kHz 协商、比特率阶梯与自适应、HVS 1.5 阶段、
                          MBB/SPP 头部追踪客户端、华为智慧音频桥接、设置质量桥接
app/                      LSPosed 入口以及链接核心和各编解码器的原生库；
                          HVS 闭源库/资产不随仓库提供
spatializer-zn/           可选 KernelSU 模块（Zygisk Next，音频 HAL）：软件 A2DP 上的系统
                          Spatializer；参见 docs/spatializer.md
scripts/host-tests.sh     所有模块的主机原生测试（src/test/cpp）
hidden-api/               隐藏框架 API 的仅编译 stub（不会打包）
tools/                    探测工具（Dolby HAL 客户端、FDK AAC-ELD 编码器、SSC 参考/轨迹、
                          SSC 编码损耗基准）
third_party/              xz-embedded、AOSP 音频效果 AIDL NDK 代码（参见 third_party/README.md）
docs/                     架构、HVS/智慧音频移植进展与验证
```

参见 [docs/architecture.md](docs/architecture.md)、[docs/verification.md](docs/verification.md)、[docs/spatializer.md](docs/spatializer.md)（软件 A2DP 上的系统 Spatializer）、[docs/ssc-benchmark.md](docs/ssc-benchmark.md)（开源 SSC 编码器的编码损耗）、[docs/hvs-port.md](docs/hvs-port.md) 与 [docs/smart-audio-port.md](docs/smart-audio-port.md)。

## 致谢

- AirPods AACP 与运动协议相关事实来自 [LibrePods](https://github.com/librepods-org/librepods)、[HyperPods-X](https://github.com/YeFeng233/HyperPods-X)、aap-head-tracker 和 HeadTracker 的研究。本项目的实现为独立实现。
- 重新居中逻辑遵循 AOSP 的 `libheadtracking`（Apache License 2.0）；参见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。

## 许可证

Copyright (C) 2026 wxxsfxyzm

本程序为自由软件：你可以根据自由软件基金会发布的 GNU 通用公共许可证（GPL）第 3 版或（按你的选择）任何更新版本条款重新分发和/或修改本程序。分发本程序是希望其有用，但不提供任何担保；甚至不提供适销性或特定用途适用性的默示担保。详见 [LICENSE](LICENSE)，第三方组件见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。

L2HC 编码器（`libl2hcV2.so`）来自 MIT 许可的开源洁净室项目 [l2hc-android-cleanroom](https://github.com/LostMyMind/l2hc-android-cleanroom)；华为 HVS 1.5 闭源库与资源文件不在本仓库内，也不受 GPL 覆盖。

### GNU GPL 第 3 版第 7 条附加许可

如果你修改本程序或任何受保护作品，将其与 Android 系统或设备厂商系统镜像中的库、服务和应用（或本程序运行于其中的环境中的库、服务和应用，包括蓝牙协议栈、音频 HAL 及其音频效果（如 Dolby Spatializer）、Android 设置和 Galaxy Buds 管理器应用），或与其中任何一项的修改版本链接或组合，而这些内容包含受其自身许可证条款保护的部分，则本程序的许可方授予你额外的许可来传播该组合作品。对于此类组合的非源码形式，对应源码无需包含上述库、服务和应用中受其自身许可证保护部分的源码，但应包含本程序所用部分以及受保护作品的源码。

## 免责声明

本项目是用于互操作的独立项目，与三星、Apple、华为、小米、Dolby 或 Google 无关联、未获其认可或支持。Samsung、Galaxy Buds、Apple、AirPods、Huawei、FreeClip、L2HC、Xiaomi、HyperOS、Dolby 和 Android 是其各自所有者的商标。使用风险自负。

---

<a id="en"></a>
[中文](#zh) | [English](#en)

# CodecInjector

An LSPosed module for Xiaomi phones running HyperOS 4 that injects vendor Bluetooth codecs into the
system Bluetooth stack as software encoders, with spatial audio rendered by the phone's own Dolby
Spatializer or Huawei HVS 1.5 and head tracking driven by the earbuds:

| Earbuds | Codec | Spatial audio | Head tracking |
|---|---|---|---|
| Samsung Galaxy Buds | SSC 48 kHz, SSC UHQ 96 kHz | Dolby Spatializer | turn and nod, from the Galaxy Buds manager's session |
| Apple AirPods | AAC-ELD 48 kHz | Dolby Spatializer | turn and nod, over HyperOS' own AirPods channel |
| Huawei FreeClip 2 | L2HC 2.0 48/96 kHz, up to 960 kbps (tiers above the earbud's declared 320) | Huawei HVS 1.5 (48 kHz, HD spatial audio) | follow/fixed, IMU over Huawei's MBB session |

Tested with Galaxy Buds4 Pro, AirPods Pro 3 and Huawei FreeClip 2.

## Features

### Samsung Seamless Codec (Galaxy Buds)

- **SSC 48 kHz and SSC UHQ 96 kHz.** Registered as vendor codec index 18 with codec ID
  `0x00000001030075ff`, negotiated the way Samsung's stack does it and encoded on the CPU. The
  bitrate adapts to the transmit queue, or is fixed from developer options.
- **Open SSC encoder.** SSC is CELT (the music codec of Opus) with a few changes: its own 22-band
  modes, a 24-bit range coder, no post-filter tapset, per-frame TF and allocation rules and a 4-byte
  frame header. The module encodes it with its own implementation on libopus (`third_party/opus`,
  `codec-ssc/src/main/cpp/open`); no Samsung code is included. Verified with Galaxy Buds4 Pro at
  every bitrate (UHQ 584/291/152 kbps, 48 kHz 192/128/88 kbps).
  [Coding loss benchmark](docs/ssc-benchmark.md): at 291–584 kbps every 1/3 octave from 25 Hz to
  48 kHz stays within 0.3 dB of the input, loudness unchanged; 152 kbps (the lowest adaptive step)
  is band-limited to 16 kHz by the format.
- **Galaxy Buds manager integration.** Its 360 audio, head tracking and UHQ ("advanced sound
  quality") switches drive this implementation; UHQ is stored per device.

### Apple AAC-ELD (AirPods)

- **AAC-ELD.** Apple's AAC-ELD (vendor `0x004c`, codec `0x8001`) is registered as vendor codec index
  17 with codec ID `0x0000008001004cff`, with the profile Apple sources send (48 kHz stereo,
  480-sample frames, 265 kbps CBR, Apple's AU framing). It is encoded with the FDK AAC encoder that
  the Bluetooth stack already contains.
- **HyperOS' AirPods page.** The system spatial audio switch is replaced by a drop-down for ours
  (off, fixed, head tracking; per device), and the AAC switch is removed (switching it with AAC-ELD
  active leaves the stream silent).

### Huawei L2HC 2.0 (FreeClip 2)

- **L2HC 2.0 at 48 kHz and 96 kHz.** Registered as vendor codec index 16 with codec ID
  `0x0000004c37027dff` (vendor `0x027d`, codec `0x4c37`), 24-bit, negotiated the way Huawei's
  stack does it. The sample rate follows the system "Bluetooth audio sample rate" developer option
  and is remembered across connections; switching it renegotiates and restarts the session
  automatically, with no need to reconnect.
- **Native stack encoding path.** Reuses the stack's own Huawei `libl2hcV2.so` encoder and sends
  packets through the stack's normal enqueue path — no offload and no separate direct channel. The
  encoder is loaded from `/data/misc/bluetooth/libl2hcV2.so` when present, otherwise from the copy
  bundled in the APK.
- **Bitrate steps.** A new "L2HC playback quality" setting in developer options, with the same
  wording as LDAC's:

| Setting | Bitrate | Relative to the earbud's declared capability |
|---|---|---|
| Adaptive bitrate | 960 → 640 → 320 → 192 kbps | starts at the top step, steps down on ACL congestion and recovers after a long clean run |
| Prefer audio quality (960) | 960 kbps | standard L2HC tier, above the earbud's declared 320 kbps |
| Prefer audio quality (640) | 640 kbps | standard L2HC tier, above the earbud's declared 320 kbps |
| Balanced | 320 kbps | highest step within the declared capability |
| Prefer connection | 192 kbps | within the declared capability |

- **Capability ceiling and tiers above the earbud's declaration.** L2HC 2.0 defines an eight-step
  bitrate ladder (960/640/528/320/256/192/144/96 kbps), so 640 and 960 are standard L2HC rates —
  not an overclock of the codec. The FreeClip 2's CIE declares only 320/192/144 kbps (mask `0x0160`)
  and 24-bit depth; it never declares 640 or 960, so selecting those tiers makes **the earbud** run
  above its declared capability. That proved stable in testing, but is not guaranteed on other
  earbuds. The early ABORT after roughly 32 frames was caused by the CIE advertising a sample-rate/
  bitrate combination (`0x0F70`) the earbud had never declared, not by the bitrate itself; 96 kHz and
  960 kbps are both verified stable now. According to third-party reviews, the FreeClip 2 can also
  reach 1500 kbps on HarmonyOS NEXT, but that tier needs earbud-side capability negotiation, a vendor
  property, UHD configuration and controller-specific firmware support that this phone does not
  provide — it is not reachable from the host alone. For a conservative setup, choose 320 kbps or the
  adaptive step.

### Huawei HVS 1.5 high-definition spatial audio (FreeClip 2)

- **Phone-side HVS 1.5 rendering.** Huawei's HVS 1.5 library is applied in the L2HC path before
  encoding, using Huawei's `libaudio_hvs_1_5.so`, HRTF/reverb data and room profiles. It works at
  48 kHz stereo; 96 kHz L2HC sessions bypass HVS. Modes are off, follow (head tracking) and fixed.
  Scene presets are default, audiobook, cinema and concert hall; they are mapped to Huawei's room
  profiles, including automatic wearing-mode selection for FreeClip 2 (half-in-ear, with 25 room
  entries across five wearing modes).
- **Head tracking over Huawei's MBB session.** The earbuds' IMU orientation is received through
  Huawei's MBB SPP protocol and applied as the HVS quaternion in follow mode. Follow/fixed switching,
  wearing detection (both earbuds required for tracking), pause/resume and origin reset are handled
  in the Bluetooth process.
- **Huawei SmartAudio integration.** The module hooks the Huawei SmartAudio app
  (`com.huawei.smartaudio`, tested with 2.0.7.321) via DexKit to expose the 高清空间音频 (HD spatial
  audio) card without requiring Huawei's AAM service: off / follow / fixed, the four scene presets,
  and the sound-quality preference (声音质量优先 / 连接质量优先) and dual-connection mutex follow the
  Bluetooth process's L2HC/HVS state. The Bluetooth process remains the single source of truth.
- **HVS assets and fallback.** A complete external HVS group is preferred:
  `/data/misc/bluetooth/libaudio_hvs_1_5.so` plus `/data/misc/bluetooth/hvs/` containing
  `hrtfConfig.bin`, `reverbConfig.bin`, `hvs_config.xml` and `room_00.bin`–`room_24.bin`. The group
  is validated as a whole and is never mixed across groups. On the `main` branch, if the external
  group is missing or incomplete, the bundled closed-source HVS library is loaded from the APK
  native library directory and the built-in HVS assets are extracted to
  `/data/misc/bluetooth/hvs_builtin` and used instead. If neither group is usable, HVS
  is disabled fail-closed and the SmartAudio path falls back to ordinary/independent spatial audio
  when available. The `oss` branch has no built-in HVS assets.

### Spatial audio and head tracking

- **Rendering.** Before encoding, the PCM goes through the phone's Dolby Spatializer, used through
  the AIDL audio effect HAL as the system Spatializer uses it. Huawei L2HC sessions may instead use
  the HVS 1.5 stage described above when HVS is enabled.
- **Head pose.** The earbuds' orientation becomes a head yaw (turning) and pitch (nodding):
  - Galaxy Buds: read from the Galaxy Buds manager's own SPP session.
  - AirPods: the motion service is subscribed over the AACP channel HyperOS' Bluetooth service
    (`com.xiaomi.bluetooth`) already holds, so its own AirPods features keep working.
  - Huawei FreeClip 2: read from Huawei's MBB SPP session for HVS 1.5 head tracking.
- **Recentering** follows AOSP's head tracking processor: once the head has been still for 6 s
  (within 10.5 degrees), that direction becomes forward and the stage glides there at up to
  0.8 rad/s. Pitch is measured against gravity where the earbud's frame allows it, so the stage stays
  level in the room. HVS has its own follow/fixed mode and origin reset.
- **System Spatializer (optional `spatializer-zn` module).** With the KernelSU module in
  `spatializer-zn/` (Zygisk Next, audio HAL only), HyperOS' own Spatializer also renders to these
  software codecs. Multichannel content such as Dolby Atmos 7.1.4 from Apple Music is then rendered
  before any downmix, the earbuds' head pose drives it, and HyperOS' Dolby and MiSound effects
  apply. The module's own Dolby stage steps aside while the system Spatializer is active. The
  earbuds' spatial audio setting selects the matching HyperOS sound effect (on: Dolby, off:
  original sound): the Galaxy Buds manager's 360 audio switch, or the AirPods page's mode. See
  [docs/spatializer.md](docs/spatializer.md).
- **The Galaxy Buds manager owns the sound effect, as on One UI** (with `spatializer-zn`, while
  SSC is in use):
  - **Settings:** Sound → Sound quality and effects says "正在使用 Galaxy Buds 音效" and opens the
    Buds manager's Sound quality and effects page instead of MiSound.
  - **Security app, video toolbox floating window:** the Dolby button is hidden, and Sound
    enhancement (音效增强) shows the Buds' 360 audio and head tracking switches, set through the
    Buds manager.
  - Without `spatializer-zn`, HyperOS' own sound effect controls are left alone.

### Android Settings

- Developer options list SSC, AAC-ELD and L2HC as Bluetooth codecs, with playback quality settings
  for both SSC and L2HC.
- The device details page labels the codec in use.

## Branches, build variants and CI

- **`oss`** — source-only development branch for upstream PRs. It carries no closed-source Huawei
  HVS library or assets and sets `hvsBuiltinAssets=false` in `gradle.properties`. External HVS
  assets can still be supplied on the device.
- **`main`** — self-use/release branch. It is synced from `oss` by GitHub Actions and adds the
  closed-source HVS library/assets and `hvsBuiltinAssets=true`; it is built with the bundled HVS
  group.
- `build.gradle` accepts `-PhvsBuiltinAssets=true|false`; the branch default comes from
  `gradle.properties`.

GitHub Actions runs:
- `OSS CI` on pushes and PRs to `oss`: rejects tracked closed HVS assets, requires
  `hvsBuiltinAssets=false`, runs unit tests and builds a no-asset debug APK.
- `Sync OSS to Main` on pushes to `oss`: merges `oss` into `main`, restores the closed HVS assets
  and `hvsBuiltinAssets=true` from the previous `main`, then builds the bundled-asset debug APK.
- `Main Build` on `main` pushes/manual runs: builds the bundled-asset debug APK.

## Supported devices

**Only Xiaomi HyperOS 4 (Android 17, API 37) on arm64 is supported**, with LSPosed (libxposed API 102).
Other ROMs, including other Android 17 builds, are not supported: the module relies on HyperOS
specifics, such as the Dolby Spatializer in Xiaomi's audio HAL, the audio HAL's handling of A2DP
software sessions, HyperOS Settings' developer options, device and AirPods pages, HyperOS' AirPods
service, and the MiniDebugInfo in Xiaomi's Bluetooth stack.

Within HyperOS 4, nothing is tied to one build: Bluetooth stack targets (including the FDK encoder)
are resolved by symbol name at runtime from MiniDebugInfo, the Galaxy Buds manager's and Huawei
SmartAudio's obfuscated methods are located by DexKit, and the AirPods motion service is found by
name, so system and app updates do not need new offsets. Huawei SmartAudio hooks have been tested
against version 2.0.7.321; unresolved targets are skipped without affecting other features.

## Requirements

- Nothing beyond this repository for SSC and AAC-ELD: both encoders are built from source.
- L2HC uses Huawei's `libl2hcV2.so`, provided in this repository under
  `app/src/main/jniLibs/arm64-v8a/`. A device-local copy at
  `/data/misc/bluetooth/libl2hcV2.so` takes priority when present.
- High-definition spatial audio uses Huawei's closed-source HVS 1.5 library and data files. They are
  bundled only on `main` (under `app/src/main/jniLibs/arm64-v8a/` and
  `codec-l2hc/src/main/assets/hvs/`); `oss` deliberately does not include them. On `oss`, place the
  complete external group at `/data/misc/bluetooth/libaudio_hvs_1_5.so` and
  `/data/misc/bluetooth/hvs/` to use HVS, or let the module fall back to ordinary spatial audio.
- Android SDK platform 37, NDK `30.0.16138531`, CMake 4.1.2, JDK 25.

## Build and install

```sh
./gradlew assembleDebug                 # app/build/outputs/apk/debug/app-debug.apk
./gradlew testDebugUnitTest             # Java unit tests
scripts/host-tests.sh                   # native unit tests on the host (clang, ASan/UBSan)
```

Use `-PhvsBuiltinAssets=false` to build a no-bundled-HVS variant from `main`, or
`-PhvsBuiltinAssets=true` to force the bundled path when assets are present.

Enable the module in LSPosed with the scope:

| Package | For |
|---|---|
| `com.android.bluetooth` | the codecs, Dolby spatial audio, HVS 1.5 and L2HC/MBB |
| `com.android.settings` | codec list, quality setting, device label, AirPods page |
| `com.samsung.accessory.budsunitemgr` | Galaxy Buds4 / Buds4 Pro manager: head tracking and switches |
| `com.samsung.accessory.paranmgr` | Galaxy Buds3 Pro manager: head tracking and switches (not yet verified with the earbuds) |
| `com.xiaomi.bluetooth` | AirPods head tracking |
| `com.huawei.smartaudio` | Huawei SmartAudio app: HD spatial audio card, scene presets, quality preference and SPP proxy |
| `system` (System Framework) | the earbuds' spatial audio setting drives HyperOS' sound effect; the Settings sound effects entry may open the Buds manager's page |
| `com.miui.securitycenter` | the video toolbox floating window: Dolby hidden, the Buds' 360 audio and head tracking in Sound enhancement |

Then restart Bluetooth, the Galaxy Buds manager, `com.xiaomi.bluetooth` and Huawei SmartAudio
(or reboot). LSPosed does not add new scope entries to a module that is already enabled: after an
update that adds one, tick it by hand.

For a manual external HVS installation, the Bluetooth process must be able to read the complete
group at `/data/misc/bluetooth/libaudio_hvs_1_5.so` and `/data/misc/bluetooth/hvs/`:

```text
/data/misc/bluetooth/libaudio_hvs_1_5.so
/data/misc/bluetooth/hvs/hrtfConfig.bin
/data/misc/bluetooth/hvs/reverbConfig.bin
/data/misc/bluetooth/hvs/hvs_config.xml
/data/misc/bluetooth/hvs/room_00.bin ... room_24.bin
```

A complete group is required; the module does not mix files between external and built-in groups.

## Keep Galaxy Wearable and the Galaxy Buds manager running

Galaxy Buds head tracking, the 360 audio switch and the UHQ switch run inside the Galaxy Buds manager
(`com.samsung.accessory.budsunitemgr`), which needs Galaxy Wearable to stay alive. One UI keeps these
apps alive in the background; HyperOS does not, and kills them soon after they leave the foreground.
When the manager is killed, head tracking stops until it starts again. SSC audio itself, Dolby
spatial audio and the UHQ setting already applied keep working, since they run in the Bluetooth
process.

So, for **both Galaxy Wearable and Galaxy Buds**:

1. Settings → Apps → Manage apps → the app → turn **Autostart** on.
2. In the same page → Battery saver → **No restrictions**.
3. Optionally lock the app in the recent apps screen.

Or keep them alive by any other means you prefer (for example a background-keeping module). When
the manager does restart, the module restores the last 360 audio and head tracking switches and
re-attaches head tracking by itself.

AirPods need nothing like this: HyperOS' own AirPods service is a system app that stays running.
Huawei SmartAudio also needs to be installed for its UI integration; L2HC and HVS audio run in the
Bluetooth process.

## Layout

```
core/                     codec-independent core
  src/main/cpp/           Bluetooth stack hooks, codec plugin registry, Dolby HAL stage, HAL
                          session restart, runtime symbol resolution
  src/main/java/          PortRuntime, BluetoothHost, framework codec types, Settings codec list,
                          head tracking (HeadYaw, HeadTracker, PoseLink)
codec-ssc/                SSC with Galaxy Buds: codec plugin, encoder pipeline, Buds manager and
                          Settings quality bridges, Buds pose tap
codec-aeld/               AAC-ELD for AirPods: codec plugin, FDK encoder, AU/RTP packetizer, AACP
                          motion session, AirPods settings page
codec-l2hc/               L2HC 2.0 for Huawei earbuds: codec plugin, Huawei vendor encoder binding,
                          48/96 kHz negotiation, bitrate ladder and adaptation, HVS 1.5 stage,
                          MBB/SPP head-tracking client, Huawei SmartAudio bridge, Settings quality bridge
app/                      LSPosed entry and the native library linking the core and the codecs;
                          HVS closed-source library/assets are present only on main
spatializer-zn/           optional KernelSU module (Zygisk Next, audio HAL): system Spatializer on
                          software A2DP; see docs/spatializer.md
scripts/host-tests.sh     native host tests of all modules (src/test/cpp)
hidden-api/               compile-only stubs of hidden framework APIs (not packaged)
tools/                    probes (Dolby HAL client, FDK AAC-ELD encoder, SSC reference/trace,
                          SSC coding-loss benchmark)
third_party/              xz-embedded, AOSP audio effect AIDL NDK code (see third_party/README.md)
docs/                     architecture, HVS/SmartAudio port notes and verification
```

See [docs/architecture.md](docs/architecture.md), [docs/verification.md](docs/verification.md),
[docs/spatializer.md](docs/spatializer.md) (system Spatializer on software A2DP),
[docs/ssc-benchmark.md](docs/ssc-benchmark.md) (coding loss of the open SSC encoder),
[docs/hvs-port.md](docs/hvs-port.md) and [docs/smart-audio-port.md](docs/smart-audio-port.md).

## Acknowledgements

- The AirPods AACP and motion protocol facts come from the research of
  [LibrePods](https://github.com/librepods-org/librepods),
  [HyperPods-X](https://github.com/YeFeng233/HyperPods-X), aap-head-tracker and HeadTracker.
  This project's implementation is its own.
- The recentering logic follows AOSP's `libheadtracking` (Apache License 2.0); see
  [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).

## License

Copyright (C) 2026 wxxsfxyzm

This program is free software: you can redistribute it and/or modify it under the terms of the GNU
General Public License as published by the Free Software Foundation, either version 3 of the License,
or (at your option) any later version. It is distributed in the hope that it will be useful, but
WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR
PURPOSE. See [LICENSE](LICENSE) for details, and [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) for
the third-party components.

The proprietary Huawei `libl2hcV2.so` and, on `main`, the closed-source HVS library/assets are not
covered by the GPL; they are not present in the `oss` branch.

### Additional permission under GNU GPL version 3 section 7

If you modify this Program, or any covered work, by linking or combining it with libraries, services
and applications that are part of the Android system or the device vendor's system image or that the Program runs inside of
(including the Bluetooth stack, the audio HAL and its audio effects such as the Dolby Spatializer,
Android Settings and the Galaxy Buds manager application), or with a modified version of any of
those, containing parts covered by the terms of their own licenses, the licensors of this Program
grant you additional permission to convey the resulting work. Corresponding Source for a non-source
form of such a combination need not include the source code of those libraries, services and
applications; it shall include the source code for the parts of this Program used as well as that of
the covered work.

## Disclaimer

This is an independent project for interoperability. It is not affiliated with, endorsed by or
supported by Samsung, Apple, Huawei, Xiaomi, Dolby or Google. Samsung, Galaxy Buds, Apple, AirPods,
Huawei, FreeClip, L2HC, Xiaomi, HyperOS, Dolby and Android are trademarks of their respective owners.
Use it at your own risk.
