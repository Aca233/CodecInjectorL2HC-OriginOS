# 高清空间音频 HVS 1.5 移植进展（副本 G:/DB/CodecInjector）

> 作者：极昼D  
> 副本独立于主项目 `G:/CodecInjector`，主项目未改动。

## 当前已实现（M2 + M3 + M4 离线代码）

### 1. HVS 渲染阶段（native）

- `codec-l2hc/src/main/cpp/hvs_stage.h` / `hvs_stage.cpp`
  - 动态加载 `libaudio_hvs_1_5.so`（优先 `/data/misc/bluetooth/libaudio_hvs_1_5.so`）
  - 读取 `/data/misc/bluetooth/hvs/` 下的 `hrtfConfig.bin`、`reverbConfig.bin`、`room_00.bin`..`room_24.bin`
  - 封装 `AudioHvsGetSize / Init / SetPara / Apply`，固定 48 kHz、立体声、256 帧一块，int32 PCM
  - 24-bit packed PCM FIFO（输入/输出），预填 256 帧处理 HVS 启动零帧；输出 24-bit 饱和
  - 支持 mode=1 跟随四元数 / mode=2 固定 identity，房间 0..24
  - 只支持 48 kHz；96 kHz 编码会话自动旁路并打 `stage=hvs event=unsupported_rate`

- `codec-l2hc/src/main/cpp/l2hc_interface.cpp`
  - `cleanup()` -> `hvs::end_stream()`
  - `init()` -> `hvs::begin_stream(sample_rate)`
  - `send_frames()` 在 `vendor_encode()` 之前调用 `hvs::process_24bit()`，返回 true 时把输出 PCM 交给 L2HC 2.0 编码器
  - HVS 关闭/失败/非 48k 时完全旁路，不影响现有 L2HC 2.0

- `jni_l2hc.cpp` / `L2hcNative.java`
  - `nativeSetHvsEnabled(boolean)`
  - `nativeSetHvsMode(int)`（1=跟随，2=固定）
  - `nativeSetHvsRoom(int)`（0..24）
  - `nativeSetHvsQuaternion(w,x,y,z)`
  - `nativeHvsStatus()`

### 2. MBB over SPP 客户端（Java，M4 离线实现）

- `L2hcMbbProtocol.java`（作者：极昼D）
  - 纯 Java，无 Android 依赖；SPP/MBB 帧构造与 CRC-16/XMODEM、TLV 解析
  - 帧格式：`[5A][LEN hi][LEN lo][00][2B][CMD][TLV][CRC hi][CRC lo]`，`LEN=TLV长度+3`
  - 已封装：
    - `2B 58 01 01 01/00`：IMU 上报开/关
    - `2B 59`：解析端口上报 TLV（type 1 = LE int32 order；type 2 = 4× LE float 四元数）
    - `q_hvs = {f0, f2, -f3, -f1}`；`order == -1` 判为异常
    - `2B A7 01 01 <state>`：15 的短帧；`2B A7 01 01 <state> 02 01 <major> 03 01 <minor>`：16.0.11.331 追加 HarmonyOS 版本 TLV
    - `2B 5A 01 00`：空间状态查询
    - 独立空间音频（featureId=24）：`2B B4 16 01 00` 能力查询、`2B B4 01 01 18 02 00 03 00` 状态查询、`2B B4 01 01 18 02 01 <mode>` 设置模式、`2B B4 01 01 18 03 01 <room>` 设置声场

- `L2hcMbbSpatial.java`（作者：极昼D）
  - 运行在 `com.android.bluetooth` 进程；蓝牙主线程只投递任务，I/O 在后台线程
  - `Session`：`BluetoothDevice.createRfcommSocketToServiceRecord` 成功不了再试 insecure socket；独立读线程 + 有界队列 + 按 SOF/LEN 切帧，处理粘包/拆包
  - 候选 UUID：优先广播 `--es uuid`，其次设备 SDP 缓存（排除 A2DP/AVRCP/HFP 等 profile UUID），再回退常见候选：`8CE255C0-200A-11E0-AC64-0800200C9A66`、`0000FD9A-...`、`0000FDEE-...`、`00001101-...`、`00001106-...`、`0000FED0-...`、`0000FEA0-...`、`00101020-4C42-0065-636E-614465747942`
  - 跟随模式（`HVS enabled && mode==1`）或显式跟踪时建立长连接：发 `2B A7` 状态同步 + `2B 58 on`；3.2 s 无上报重试最多 3 次；收到合法 `2B 59` 后调用 `L2hcNative.nativeSetHvsQuaternion(f0, f2, -f3, -f1)`
  - 收到 `order == -1` 时发送停止并退出本次跟踪
  - 停止（`HVS_OFF` / `HVS_MODE 2` / 显式停止 / ACL 断开）发送 `2B 58 off` 与对应 `2B A7` 状态，并关闭 socket
  - `2B A7` 版本 TLV 默认对齐 16.0.11.331（`enabled=true`）；版本读取 `hw_sc.build.platform.version` / `ro.huawei.build.display.id`，失败回退 `0.0`；可用广播覆盖开关与 `major/minor`
  - 独立空间音频探测在后台线程执行：已有长连接时复用写通道（回包由长连接读循环打印），否则一次性建 SPP 会话、发送并读取 2.5 s 回包

### 3. 调试广播（L2hcFeature.java）

在蓝牙进程注册（需要 `android.permission.DUMP`，且 Intent 的 package 必须是 `com.android.bluetooth`）：

```text
HVS_ON / HVS_OFF
HVS_MODE --ei mode 1|2
HVS_ROOM --ei room 0..24
HVS_QUAT --ef w 1 --ef x 0 --ef y 0 --ef z 0
HVS_TRACKING_ON / HVS_TRACKING_OFF
HVS_A7_VERSION [--ez enabled true|false] [--ei major 4] [--ei minor 2]
HVS_MBB_STATUS
INDHVS_QUERY_ABILITY
INDHVS_QUERY_STATUS
INDHVS_SET_MODE --ei mode 0|1|2
INDHVS_SET_ROOM --ei room 0..3
```

所有广播都可追加 `--es mac AA:BB:CC:DD:EE:FF` 与 `--es uuid <SPP UUID>` 覆盖自动设备/UUID 选择。  
`HVS_ON` / `HVS_MODE 1` 会按状态自动拉起头追；`HVS_OFF` / `HVS_MODE 2` 会自动停头追。ACL/A2DP 连接/断开会通过 `BluetoothHost.addConnectionListener` 通知客户端。

日志统一 `adb logcat -s CodecInjector`：
- `stage=hvs ...`：native HVS
- `stage=mbb ...`：SPP 连接、`2B A7/58/59/B4` 收发、重试、状态
- `stage=hvs_control ...`：广播控制
- `stage=mbb_status ...`：当前跟踪状态

## 离线测试

协议单测：`codec-l2hc/src/test/java/io/github/wxxsfxyzm/codecinjector/l2hc/L2hcMbbProtocolTest.java`（6 个用例，覆盖已知 CRC、`2B 58/A7/B4` 精确字节、`2B 59` 解析与四元数映射、`order=-1` 异常）。

本机 Gradle 离线缓存中没有 `junit:junit:4.13.2`，因此本轮绕过 Gradle test 任务，直接用 JDK 21 + Gradle 自带的 junit/hamcrest 跑通：

```powershell
$jdk='G:\L2HC\work\tools\jdk-21.0.13.1+2\bin'
$junit='G:\L2HC\work\tools\gradle-8.11.1-extract\gradle-8.11.1\lib\junit-4.13.2.jar'
$ham='G:\L2HC\work\tools\gradle-8.11.1-extract\gradle-8.11.1\lib\hamcrest-core-1.3.jar'
& "$jdk\javac.exe" -encoding UTF-8 -cp $junit -d G:\DB\CodecInjector\.cache\mbb_junit_classes `
  G:\DB\CodecInjector\codec-l2hc\src\main\java\io\github\wxxsfxyzm\codecinjector\l2hc\L2hcMbbProtocol.java `
  G:\DB\CodecInjector\codec-l2hc\src\test\java\io\github\wxxsfxyzm\codecinjector\l2hc\L2hcMbbProtocolTest.java
& "$jdk\java.exe" -cp "G:\DB\CodecInjector\.cache\mbb_junit_classes;$junit;$ham" `
  org.junit.runner.JUnitCore io.github.wxxsfxyzm.codecinjector.l2hc.L2hcMbbProtocolTest
```

结果：`OK (6 tests)`。

## 构建

副本中已验证通过的离线构建方式（JDK 25 必须，项目 `gradle/gradle-daemon-jvm.properties` 要求 25）：

```powershell
$env:JAVA_HOME='G:\L2HC\work\tools\jdk-25.0.5.1+2'
$env:GRADLE_USER_HOME='G:\DB\CodecInjector\.gradle-home'
$env:TMP='G:\DB\CodecInjector\.cache\tmp'
$env:TEMP='G:\DB\CodecInjector\.cache\tmp'
$env:GRADLE_OPTS='-Xmx2g -Dfile.encoding=UTF-8 -Djava.io.tmpdir=G:\DB\CodecInjector\.cache\tmp'
Set-Location G:\DB\CodecInjector
& 'G:\L2HC\work\tools\gradle-9.9.2-extract\gradle-9.9.2\bin\gradle.bat' `
  -I G:\DB\CodecInjector\.cache\proxy-init.gradle `
  :app:assembleDebug --offline --console=plain --no-daemon
```

产物：`G:\DB\CodecInjector\app\build\outputs\apk\debug\app-debug.apk`（2026-12-19 23:22，6,542,837 B；`classes4.dex` 已确认包含 `L2hcMbbSpatial`、`L2hcMbbProtocol`、`HVS_TRACKING_ON`）。

## 上机测试步骤（手机+耳机连上后）

1. 推送 HVS 资产（需要 adb root）：
   ```powershell
   powershell -ExecutionPolicy Bypass -File G:\DB\CodecInjector\scripts\push-hvs-assets.ps1
   ```
   脚本会整理 25 个 `room_XX.bin`、HRTF、reverb、`libaudio_hvs_1_5.so` 到 `/data/misc/bluetooth/` 并 `chown bluetooth:bluetooth`、`restorecon`。

2. 安装新 APK，并在 LSPosed 中让 `com.android.bluetooth` 启用本模块（作用域同现有 CodecInjector），重启蓝牙进程或手机。

3. 连接 FreeClip 2，确保 L2HC 2.0 协商在 48 kHz（HVS 1.5 固定 48 kHz；首次连接默认可能选 96 kHz，需要先手动固定 48 kHz 或加 SRC/强制 48k）：
   ```powershell
   adb shell am broadcast -p com.android.bluetooth -a io.github.wxxsfxyzm.codecinjector.action.HVS_ON
   adb logcat -s CodecInjector | findstr /i "stage=hvs stage=mbb"
   ```
   预期日志：`stage=hvs event=lib_loaded ...`、`asset_loaded`、`init_ok state=744064 scratch=6748672`、`room_loaded room=0`、`enabled mode=2 room=0`。

4. 固定模式验证空间化：
   ```powershell
   adb shell am broadcast -p com.android.bluetooth -a io.github.wxxsfxyzm.codecinjector.action.HVS_MODE --ei mode 2
   ```
   播放音乐，比较 HVS_ON / HVS_OFF 音色与声场。

5. 跟随模式先验证手动四元数，再接 MBB：
   ```powershell
   adb shell am broadcast -p com.android.bluetooth -a io.github.wxxsfxyzm.codecinjector.action.HVS_MODE --ei mode 1
   adb shell am broadcast -p com.android.bluetooth -a io.github.wxxsfxyzm.codecinjector.action.HVS_QUAT --ef w 0.7071 --ef x 0 --ef y 0.7071 --ef z 0
   adb shell am broadcast -p com.android.bluetooth -a io.github.wxxsfxyzm.codecinjector.action.HVS_QUAT --ef w 1 --ef x 0 --ef y 0 --ef z 0
   ```
   两次输出应有可听差异；随后观察 `HVS_MODE 1` 时 `stage=mbb` 是否自动连接并收到 `2B 59`。若自动连接失败，可手动：
   ```powershell
   adb shell am broadcast -p com.android.bluetooth -a io.github.wxxsfxyzm.codecinjector.action.HVS_MBB_STATUS
   adb shell am broadcast -p com.android.bluetooth -a io.github.wxxsfxyzm.codecinjector.action.HVS_TRACKING_ON --es mac <耳机MAC> --es uuid <SPP UUID>
   adb shell am broadcast -p com.android.bluetooth -a io.github.wxxsfxyzm.codecinjector.action.HVS_A7_VERSION --ez enabled false
   ```
   如 FreeClip 2 不认 16 的 `2B A7` 版本 TLV，用 `HVS_A7_VERSION --ez enabled false` 随时切回 15 短帧；也可 `--ei major 4 --ei minor 2` 伪造版本。

6. 独立空间音频与 Smart HD 互斥探测（离线命令已就绪，待真机）：
   ```powershell
   adb shell am broadcast -p com.android.bluetooth -a io.github.wxxsfxyzm.codecinjector.action.INDHVS_QUERY_ABILITY
   adb shell am broadcast -p com.android.bluetooth -a io.github.wxxsfxyzm.codecinjector.action.INDHVS_QUERY_STATUS
   adb shell am broadcast -p com.android.bluetooth -a io.github.wxxsfxyzm.codecinjector.action.INDHVS_SET_MODE --ei mode 2
   adb shell am broadcast -p com.android.bluetooth -a io.github.wxxsfxyzm.codecinjector.action.INDHVS_SET_ROOM --ei room 0
   ```
   观察 `stage=mbb event=probe_tx ...` 与 `probe_rx`/`rx` 回包。

## 尚未实现 / 待真机确认

- FreeClip 2 实际使用哪个 SPP UUID 及 secure/insecure 通道；当前按候选列表逐个尝试。
- FreeClip 2 是否接受带 `02 01 major 03 01 minor` 的 `2B A7`；HyperOS 上读不到 HarmonyOS props 时默认 `0.0`，可用广播覆盖。
- FreeClip 2 对 `2B B4 16 01 00` 独立空间音频查询的返回、是否允许多次探测，以及与 L2HC 2.0/Smart HD 的互斥行为。
- 真机确认 FreeClip 2 的 wearingMode 与房间 0..24 对应；AAM 16 产品配置 `000167.json` 已给出 `wearingMode=halfInEar`，模块默认改为 `halfInEar`（默认声场 → `room_05`，听书/影院/音乐厅 → `room_06..08`），上机后再用 `HVS_WEAR --ei wear 0..4` 做听感复核。
- HVS 输出增益/限幅、启动延迟（约 512 帧 = 10.7 ms）需真机听感校准；第一块输出全零已知。
- 96 kHz L2HC 档位：HVS 1.5 原厂固定 48 kHz，非 48k 仍会在 `hvs_stage.cpp` 旁路并打 `unsupported_rate`。模块现已实现开启高清空间音频时自动切 48 kHz：暂存原偏好到 `rate_hz_before_hvs`，设置偏好 48k，并调用与开发者选项相同的 `A2dpService.setCodecConfigPreference(..., SAMPLE_RATE_48000)` 重协商当前 L2HC 连接；关闭时恢复原偏好并重协商。HVS 开启期间开发者选项被改成 96k 也会被 `rateTask` 纠回 48k。若以后需要保留 96k 传输，再在 HVS 前后加 96k↔48k 重采样（空间化内容仍是 48 kHz 带宽）。
- 持久化 HVS 开关/房间/模式（当前为内存状态 + adb 广播）；HVS 开启时绕过系统 Spatializer/Dolby 的逻辑尚未落地。
- 佩戴检测 `2B 25` 联动目前只记录日志，尚未自动暂停/恢复 IMU（需真机确认 FreeClip 2 上报格式）。

## 注意

- HVS 开启时不要再启用系统 Spatializer / Dolby 阶段，避免二次空间化。
- 正式发布涉及华为闭源 `libaudio_hvs_1_5.so` 与 HRTF/reverb 资产，分发前需按项目洁净室/授权策略处理。


## 真机部署与 ELF 修复（极昼D，2026-12-21 实测）

### 1. `libaudio_hvs_1_5.so` 需要修复 section header
华为 Mate80 ODM 里的 `/lib64/libaudio_hvs_1_5.so`（225,984 B）的 ELF section header table 已损坏，PT_DYNAMIC 正常，但 Android 7+ bionic linker 的 `ElfReader::ReadDynamicSection()` 会通过 `e_shoff` 查 `SHT_DYNAMIC` 节并校验 `sh_offset/sh_size` 与 `PT_DYNAMIC` 一致、`sh_link` 指向 `SHT_STRTAB`。原文件直接 `dlopen()` 会报：

`dlopen failed: "/data/misc/bluetooth/libaudio_hvs_1_5.so" .dynamic section header was not found`

已在 `G:\DB\huawei-spatial-audio\tools\repair_hvs_elf.py` 中实现修复：保留全部 PT_LOAD/PT_DYNAMIC 不变，在文件尾追加最小合法 section table（`.dynstr` + `SHT_DYNAMIC` + `.shstrtab`），重写 `e_shoff/e_shnum/e_shstrndx`。修复后库 226,268 B，真机 `dlopen` 成功，`AudioHvsGetSize/Init/SetPara/Apply` 全部可调用。**不要直接把 ODM 原始 so 推到手机**，必须用 `deploy/hvs/libaudio_hvs_1_5.so`。

### 2. 资源文件部署（HarmonyOS 4+ 云端 03 v6.4 参数）
- `/data/misc/bluetooth/libaudio_hvs_1_5.so`：owner `bluetooth:bluetooth`，mode `755`，SELinux `u:object_r:system_lib_file:s0`
- `/data/misc/bluetooth/hvs/`：`hvs_config.xml`、`hrtfConfig.bin`、`reverbConfig.bin`、`room_00.bin..room_24.bin`（25 个 0x3a58 blob），owner `bluetooth:bluetooth`，目录 `755`，文件 `644`，context `u:object_r:bluetooth_data_file:s0`

一键推送脚本：`python G:\DB\huawei-spatial-audio\tools\deploy_hvs_to_device.py ed35afed`。
真机日志验证（2026-12-21 09:29:39）：
`stage=hvs event=lib_loaded` → `asset_loaded hrtfConfig.bin` → `asset_loaded reverbConfig.bin` → `stage=hvs event=init_ok state=744064 scratch=6748672` → `stage=hvs event=enabled mode=1 room=5`。

### 3. SmartAudio 卡片显示链路（真机验证）
- 主页 `SpatialAudioWidget` 卡片被 `DetailPagePresenter.Io()` 的 `preGetStateTag` 门禁挡住：`gs.e.h(mac,"SpatialAudioWidget",1)` 在非华为机返回 0，卡片根本不会创建。已在 `HuaweiSmartAudioBridge` 用日志字符串 `getFunctionAbility mac : ` 定位 `gs.e.h`，仅对 tag=`SpatialAudioWidget` 强制返回 1。
- libxposed API 102 的 `Chain.proceedWith(Object thisObject, Object[] args)` 第一个参数是 `thisObject`，不是业务参数；之前 `chain.proceedWith(true)` 会抛 `thisObject must be an instance of class SpatialAudioWidget`。已改为 `chain.proceedWith(widget, new Object[]{Boolean.TRUE})`。
- `SpatialAudioWidget.setIndHvs/setIndHvsFromMbb` 原来按方法名全局匹配到接口+实现两个结果而 `lookup_failed`；改为从 `X5` 所在实现类反射取方法后已成功 hook。
- 卡片“设备断连”置灰：`v1()` 调用 `sc(isConnected())`，小米 HyperOS 上 SmartAudio 设备状态机判成未连接，进而 `showWidget(false)` → `setConnectState(false)` 整卡 0.38 alpha 且按钮禁用。已用日志字符串 `onSppConnected:%s` + 指定类 `SpatialAudioWidget` 精确定位 `sc(boolean)`，强制以 `true` 继续，真机卡片恢复可点击。
- 目前播放音乐时由 `l2hc_interface.cpp` 的 `hvs::process_24bit` 在 L2HC 编码前套用 HVS；首次收到 48 kHz PCM 时会加载 `room_05.bin`（FreeClip 2 halfInEar 默认组）。


## 2026-12-21 10:10 真机“点选项无效果”根因：蓝牙进程仍持旧 APK 路径，vendor so 加载失败
- 09:26 覆盖安装新 APK 后未重启蓝牙进程；旧进程仍按已删除的旧安装目录 `~~Vzy.../base.apk!/lib/arm64-v8a/libl2hcV2.so` 加载 vendor 库，10:09 日志 `l2hc_vendor_unavailable`，L2HC 编码器未初始化，`mCodecConfig` 停在 AAC 44.1k/16bit；HVS 只在 L2HC `send_frames()` 内调用，因此点任何模式都没有效果，也不会出现 `room_loaded`。
- 执行 `cmd bluetooth_manager disable/enable` 让 `com.android.bluetooth` 重新加载新 APK（pid 24719）后：自动协商 `L2HC 48000/24bit`，日志 `l2hc_vendor_loaded -> l2hc_encoder_init 48000/480 -> l2hc_encoder_bitrate 320/352 -> hvs lib_loaded -> init_ok -> enabled(mode=1,room_pending=7) -> room_loaded room=7`；网易云 PLAYING 期间无 `unsupported_rate/apply_failed/out_underflow`。
- 结论：以后覆盖安装模块 APK 后必须重启蓝牙进程（或重启手机），否则该进程内的 `System.loadLibrary/AssetFileDescriptor` 仍指向已删除的旧 APK 路径，L2HC vendor so 无法 dlopen。


## 2026-12-21 10:30 蓝牙重启后回落到 AAC / HVS 仍异常

- 10:18:49 蓝牙进程重启为 pid 30714 后，smartaudio 重新连接并反复切模式/房间，`dumpsys bluetooth_manager` 显示 `mCodecConfig` 为 AAC 44100/16bit；日志里没有任何 `l2hc_vendor_loaded` / `l2hc_encoder_init`，因为本轮 A2DP 协商走了 AAC（`mCodecsSelectableCapabilities` 中 L2HC 仍在但未被选中），不是 vendor so 加载失败。
- 手动恢复：先发 `HVS_OFF` 关闭 HVS（避免再次听到异常“管子音”），再发 `SELECT_CODEC index=16` 广播；随后日志恢复 `l2hc_vendor_loaded -> l2hc_encoder_init 48000/480 -> bitrate 320/352`，`dumpsys` 回到 `L2HC 48000 24bit`。说明 L2HC 本身正常，问题只是重启后自动协商没有优先选 L2HC；如需自动可在重连后补发选择或检查 A2DP 重连路径是否绕过 `selectCodec` hook。
- HVS 探针进一步核对：`AudioHvsInit` 会 memset state（0xb5a80）与 scratch（0x66fa00）；`AudioHvsSetPara` 首次调用走快速路径，调用 `AudioHvsAlgSet` 后把 0x3a58 配置（含 +0x3a48/+0x3a50 的 HRTF/reverb 指针）拷入 `state+0x18`；探针确认 `scratch0=0`、配置已复制（`cfgcopy=00008041 00002042` 即 float 16.0/40.0）。`AudioHvsAlgProc` 的 int32 输入解交错、int32→float(2^-31) 以及输出 clamp ±0.99→×2^31→int32 均与 wrapper 一致。因此 HVS 非零输入即饱和（maxOut=0.99、rmsOut≈0.196）仍不是参数未加载/输入布局问题，继续怀疑算法内部 AGC/限幅模块或某组未发现的初始化/参数；当前先保持 HVS 关闭。

## 2026-12-21 12:00 根因定案：64 位 HVS 库的 backward FFT twiddle 表被破坏（极昼D）

### 现象与定位
- 之前所有“HVS 任意非零输入即饱和/管子音”的排查（Lmt、HRTF、reverb、下混、Ifft 缩放、音频管家干扰……）均未触及根因。
- 在 Unicorn AArch64 模拟器里对 `AudioHvsIfftPro` 做单测（输入 packed 谱 `sp[2k]=256`）发现：只有 `k` 为 16 的倍数时 IFFT 正确输出 `256·cos(2πkn/512)`；`k=1,2,3,5,10,100…` 输出出现 1e8~1e10 级垃圾与镜像峰，`k=8/200` 近似 0。
- 为排除 Unicorn 保真度问题，做了交叉验证：用 Unicorn 在 IfftPro 调用前 dump 内存快照（lib/state/scratch 按原地址映射），写了一个无 libc 的 AArch64 静态 C harness（`tmp/qemu_test/snapcall.c`，NDK clang 编译），在远程 Ubuntu 用 `qemu-aarch64` 直接调用快照里的 `IfftPro 0x333a0`。QEMU 得到与 Unicorn **逐值一致**的异常输出（max=6355775488.0），证明不是模拟器问题，而是库内部数据/代码本身的问题。
- 逐层比对发现：`C2rSplit1dFloat32` 的输出与 numpy 理想 c2r split 完全一致；故障在 256 点复数 backward kernel（`C2cLen256Kernel1dBackward` + `R16KernelBackward`）。它读的 twiddle 表 `g_radix16Len256BackwardTwiddlesFloat32 @ 0xab20` 应为 480 个 float，但 ODM 64 位库文件里从 float 下标 203 起是损坏数据（268/480 个 float 与正确值不符，含大量 0、denormal 及 1.36e5 / 3.49e7 等垃圾）；前向表 `0xa3a0` 完整无误（465/480 非零）。
- 同固件自带的 **32 位库** `lib/libaudio_hvs_1_5.so` 的 dynsym 明确给出两表 st_size=1920，其后向表完整，且逐元素等于前向表的共轭（偶数位 cos 不变、奇数位 sin 取反）。由此确认 64 位库的 `.data` 中该表被破坏，而不是算法/参数问题。

### 修复
- 修复内容：把 `0xa3a0` 的 480 个 float 取共轭（`bwd[1::2] = -fwd[1::2]`）写入 `0xab20`；已集成进 `G:\DB\huawei-spatial-audio\tools\repair_hvs_elf.py`（在修复 section header 的同时做，重跑会打印 `repaired 268/480 corrupted floats`）。
- 修复后 `deploy/hvs/libaudio_hvs_1_5.so` 为 226,268 B，sha256 `e5827f9e960ee841fa74c257e35e81deebd4fc32a13b3cdae31e0d4c64e6f02d`；原始损坏备份在 `deploy/hvs/libaudio_hvs_1_5.so.orig-backwardtable`。
- `push-hvs-assets.ps1` 已改为使用该修复库（不再直接推 ODM 原始 lib64）；`deploy_hvs_to_device.py` 本来就推 `deploy/hvs/`。

### 验证
- Unicorn：TSIMP k=1/2/5/16/33 全部精确等于 `256·cos(2πkn/512)`（max=256）；FftPro→IfftPro 回环输出 = 256·输入。
- QEMU-user（真实 ARM64 TCG 解释执行快照）：修复后 k=1 输出 256.0, 255.9807, 255.9229…，与 256cos 最大误差 3.7e-5。
- 完整 `Apply`（room_05, 48 kHz, 0.5 幅度 440+1000 Hz，8 块）：不再饱和/无 NaN，输出稳定增长：blk1 maxOut=0.00112、blk2=0.0923、blk3=0.219、blk4..7=0.248/0.251/0.259/0.269，波形正常多声道分布。真机重新推送该库后即可验证听感修复（需要重启蓝牙/重载库）。


## 2026-12-21 12:50 蓝牙切房间 SIGSEGV 修复与输出峰值诊断（极昼D）

- 12:31:02 蓝牙进程在 `bt_a2dp_source_` 线程 SIGSEGV（pc `0x17fb4`，fault addr 0x0），发生在快速切房间 `room=6 -> room=8` 后。墓碑与真机 `hvs_seq` 探针确认：`AudioHvsMultiChProc` 使用的 MultiCh 子上下文位于 state `+0x3ad0`（magic `0xA0CBA0CB`），其 `sub+0x1e98` / `sub+0x1ea0` 分别保存库内只读窗表指针 `g_fwin` / `g_fwout`；切房间的 SetPara 会把这两个指针清 0，下一次 Apply 走到 `0x17fb4` 解引用空指针。
- 修复：`hvs_stage.cpp` 在加载库时 `dlsym("g_fwin"/"g_fwout")`，首次扫描 `g_state` 缓存 MultiCh 子上下文偏移，之后每次 `Apply` 前调用 `restore_upmix_window_tables_locked()` 恢复两个指针；已在真机 `hvs_seq` 序列 `0 5 6 8 6 8 3 5 6 8` 验证不再崩溃，各房间输出电平与刷新初始一致。
- 已重新构建并安装 APK（`app-debug.apk`，sha256 `706c6683d5303bf1897ad0d4e7ef93e6a9ee82aa22a2980e0e5001398dbc5d57`），重启蓝牙后运行正常，用户反馈切房间/蓝牙重启/闪退暂时消失。
- 同版本加入输出峰值诊断：每 200 个处理块在峰值 >0.95 或近饱和样本数非零时打印 `stage=hvs event=peak maxL=... maxR=... nearL=... nearR=... room=... mode=...`。离线/真机探针显示 HVS 库内部输出到 ±0.99 存在硬钳位（白噪声满幅 room6 实测 `maxOut=0.9900`）；“偶尔左耳破音”尚未拿到真实听歌时的 peak 日志，暂未加输入余量/软限幅。

## 2026-12-21 18:20 头部追踪无 59：侧信道与 BLE iConnect 新方向（极昼D）

- 重新核对 AAM16 的 `2B 5A` 响应解析（`wy.b.c0 -> i.onValue`）：仅认 TLV `type=1, len=1, value=1` 为支持；模块现有响应 `5A 00 0C 00 2B 5A 01 01 01 02 01 01 03 01 01 3B DF` 从 offset 2 起正好是 `01 01 01 ...`，按华为逻辑会判为“支持”，不是 5A 解析问题。
- 反查 `libl2hcV2.so`：`AudioL2hcEncSetParam` 只把 rate/bits/channels/frame/bitrate（key 1/2/3/4/5）传给内部 `SetParam`，`VendorParams.reserved[2]` 完全未读；`AudioL2hcEncApply` 只使用 `VendorIo` 的 in/in_bytes/out/out_bytes，尾部 `tail[56]` 未读。因此华为 `btif_av_codec_config_change` 的 `app type 3` 并不是通过编码器参数/码流元数据传给耳机的；当前 FreeClip2 掩码最高档 320 kbps 也已与参考抓包一致，暂不把“码率不对”列为根因。
- 华为 AAM16 的 MBB 发送全部走 `IConnectDevice`（`v5.f.x()`），未使用裸 SPP；iConnect vdex 内可见 `0000FD9A` / `0000FDEE` 两个 Huawei Nearby UUID 及 `BluetoothNearbySocket`、`LINK_TYPE_BLE`、`connect service AUDIO_ACCESSORY_MANAGER` 等字符串。FreeClip2 的 BR/EDR SDP 只有 1101 和 ByteDance 自定义 UUID，没有 FD9A/FDEE，所以它们更可能是 BLE/Nearby 通道。怀疑 1101 上的兼容 MBB 能 ACK 58/5A/A7，但 59 IMU 高频流只在 iConnect（可能为 BLE GATT）通道上报。
- 为真机恢复后验证，新增 `HvsBleProbe.java`（极昼D）与调试广播 `HVS_BLE_PROBE`（发往 `com.android.bluetooth`）：
  `adb shell su -c 'am broadcast -p com.android.bluetooth -a io.github.wxxsfxyzm.codecinjector.action.HVS_BLE_PROBE --es mac C0:E5:79:96:48:4E --ei hold_ms 20000'`
  会以 TRANSPORT_LE 连接、枚举全部 GATT service/characteristic、日志 `stage=ble_probe`；若发现 FD9A/FDEE 厂商服务会自动开启 notify 并按 5A/A7/58 顺序写入，收到通知会打印 `event=notify ... raw=`。可用 `--es hex <HEX>` 指定单帧、`--es char_uuid <UUID>` 指定写特征、`--ez notify false` 关闭自动通知。
- 已重新构建 `app/build/outputs/apk/debug/app-debug.apk`，sha256 `4bbf9d7f2dd80697271d95b9e6f329fc5ad1000841d231d939dc5b074af242f0`。本轮手机 `ed35afed` 离线（adb 仅 emulator-5554），尚未安装/真机验证；装新 APK 后仍需重启蓝牙进程加载模块。
## 2026-12-21 Mate80P 蓝牙握手逻辑逆向：HVS 与 L2HC 3/4 到底发什么包（极昼D）

对象：`G:\\L2HC\\mate80p\\extract\\bt_clean\\libbluetooth.so`（含 `.gnu_debugdata` 内部符号表，可恢复函数名）。

### 1. 高清空间音频（HVS）没有空口能力握手包
- AAM16 侧 `o00.c.b(mac, 1)` 反射调用 `BluetoothDeviceAdapterEx.notifyRemoteDeviceHasSpecificCap(device, 1)`；
  `o00.c.c(mac, true)` 反射调用 `BluetoothDeviceAdapterEx.setLowLatencyMode(device, 1, "")`。
- 华为蓝牙栈 Java/native 侧对应 `HwAdapterServiceEx.recordRmtDeviceSpecificCap` → `HwSetPeerSpatialSoundEffectCapByAddr` / `HwRecordRmtDeviceSpecificCap`；`setLowLatencyMode` 写低延迟表。两者都是本机内存表，不产生 HCI/AVDTP 包。
- `btif_av_codec_config_change`（0x1c38e0）仅在本地读取 `HwGetPeerSpatialSoundEffectCapByAddr` + `HwGetLowLatencySwitchStatusByAddr`，满足时把 L2HC 48k 的 `app_type` 由 4 改 3、第二参数由 1 改 2。
- 所以 Mate80P 不会在握手时问耳机“是否支持 HVS”；HVS 的耳机侧协作仍是 MBB `2B 5A/58/A7`（以及耳机主动上报的 `2B 59`）。

### 2. A2DP L2HC SEP 能力块
`CodecCommon::A2dpBuildInfoCommon`（0x34fb34）根据模板生成 AVDTP vendor codec info：
- L2HC V2 模板 @0x100934：vendor `0x027d`、codec `0x4c37`、bits `0x02`(24bit)、rate `0x14`(48k|96k)、bitrate 掩码 `0x3dc`（经 FillBitrateToBytes 输出 **`0f 70`** = 96k..960k 八档）。
- 线上 codec info：`0c 00 ff 7d 02 00 00 37 4c 02 14 0f 70`，与 CodecInjector 参考抓包的能力块一致。
- L2HC V1/base 模板 @0x1008d4：codec `0x4c35`，输出 `0c 00 ff 7d 02 00 00 35 4c 02 14 0d 50`。
- L2HC 3.0/4.0 **没有独立 codec ID**，仍走 `0x4c37`；`L2hcV2A2dpVendorEncoderUpdate` 根据属性 `hw_mc.bluetooth.l2hcV3_enable`、`hw_mc.bluetooth.l2hcV4_enable`、`hw_mc.bluetooth.l2hc2Mbps_enable` 动态 `dlopen` 并 `dlsym` `AudioL2hcV4EncGetSize/Init/Apply/SetParam/GetParam`；`L2hcV2IsL2hcV3CcmSupport`/`L2hcV2IsL2hc2MbpsCcmSupport` 分别读 `l2hcV3_enable`/`l2hc2Mbps_enable`。

### 3. 握手阶段真正会发的 HCI 私有包（Huawei UHD 控制器特征协商）
这是“发现对面是华为耳机/支持 UHD 特性时会发包”的唯一握手路径，但包是 host↔controller 的 HCI VSC/Event：
- `HwUhdReadBtcPrivFeature`（0x365800）：先发 **HCI VSC 0xFC4A**（w1=0，无参数）读本机 controller 16 字节 private features。`HwUhdReadBtcPrivFeatureCb`（0x365858）要求返回 len≥0x11、status=0，复制 16 字节；非零则发 **HCI VSC 0xFC4F**（w1=0x10，带 16 字节 mask）。
- 本地资格：`HwUhdSetPrivFeatureSupport`（0x365784）要求 manufacturer==0x10f 且 LMP version/subversion 高位满足，写全局 `g_btcSupportUhd`；`HwUhdReadPeerPrivFeature`（0x365aa8）进一步要求 `HwUhdIsBtcSupportTx()`（controller feature byte0 bit5/6 = 2M/4M PHY）。
- 在 `btm_process_remote_version_complete`（0x3a8828）完成远端版本读取后，若对端 `(int16)lmp_subversion < 0` 且 manufacturer==0x10f，调用 `HwUhdReadPeerPrivFeature` → 发 **HCI VSC 0xFC4B**，参数 2 字节 `handle`（ACL connection handle，LE）。
- controller 查询完上发 **HCI vendor event 0xFE**（`btu_hcif_process_event` event table index 0xFE）；`HwUhdReadPeerPrivFeatureEvt`（0x366f70）解析 payload：
  `status(1) | conn_handle(2 LE) | host_features(8) | device_features(8)`（长度至少 0x13）。
  要求 host/device 两个 8 字节非零且相等；再从 device mask 第 2 字节（payload[12] / lcb+0x4a）bit5/bit6 取 2M/4M PHY 支持并写回 ACL 链路控制。
- 相关 vendor event：0xFC = `HwUhdDeviceAutoRateEvt`，0xFD = `HwUhdLinkPhyUpdateEvt`。
- 私有特征位：local mask 字节2 low nibble==0xF = UHD2（`HwUhdIsBtcSupportUhd2`），bits4-5==0x30 = Polar（`HwUhdIsBtcSupportPolar`）；`HwTwsDdmIsL2HCV3` 还要求 `HwTwsDdmIsUhd2andPolar()`。

### 4. 结论/影响
- 空口侧没有“HVS 能力握手包”；HVS 由本机 AAM 标 cap 后走 MBB，L2HC 3/4 复用 `0x4c37` 的 AVDTP 能力块 + 本地属性/编码库。
- 华为把 L2HC 3/4 的 1.5M/2.3M 及 UHD2/Polar 绑定在自家 controller 私有 HCI 特征握手上；小米机器的非华为 controller 不能执行 0xFC4A/0xFC4F/0xFC4B/0xFE，因此完整 V3/V4 的 UHD 路径无法照搬。960k 等 L2HC2 档位原本就在 `0f 70` 掩码内，不需要这套握手。
- 对“2B 59 不来”：Mate80P 不存在一条我们漏发的 HVS 握手包；重点应转向耳机回复 59 的前置条件（例如 MBB 状态、BLE/iConnect 或其他私有通道），而非继续找 HVS 握手。
## 2026-12-21 19:10 AAM16 完整 MBB 流程复核：2B 59 可能走 iConnect 裸包（极昼D）

### AAM16 源码给出的 HVS 命令时序（`tmp\aam16_jadx`）
- 空间状态入口 `SpatialAudioApi.J0(mac, true)`：双耳佩戴且 `U0(workMac)==1`（跟随模式）时，先注册高频监听 `s5.a.r().z(mac, ..., N0)`，再调用 `m00.b.e(1, 0)`；`m00.b.e` 最终经 `wy.b.j1` 发送 `2B 58 01 01 01`（`protocol.mbb.i.x(1)`）。
- `2B 58` 响应：`wy.b.e2` 要求 `2B 58 02 01 <result>` 且 `result==0` 才算成功；失败时 `m00.b.n` 每 3200ms 重试，最多 3 次；成功后设置 `imuMode=1`，并调用 `o00.c.b/c` 打本机 cap / 低延迟标记（仅本机内存表，不发空口握手）。
- 佩戴状态 `2B 25` 由 `SpatialAudioApi.q.onNotify` 处理；`2B A7 04 ...` 表示耳机主动查询空间状态，AAM16 只回 `2B A7 01 01 <mode>`（`protocol.mbb.i.y`，5 字节裸 TLV，不带额外 OS 版本 TLV；当前 SmartAudio bridge 发的 16 追加 TLV 是兼容 16.0.11.331 的旧逻辑）。
- `2B 5A` 响应解析：`wy.b.c0 -> i.onValue` 只认 TLV `type=1,len=1,value=1` 为支持；`2B B4` 是独立空间音频 feature 24 控制，不参与 HVS IMU。

### 2B 59 的真实通道/格式（关键）
- `mbb.e` 的普通 MBB 接收路径是 `0x5A` 帧（`5A | len(2) | type(1) | payload | crc(2)`）；SPP `spp.c` 先由 `mbb.e` 拆 5A 帧，再对 payload 调 `w5.i.U(payload)`。
- 但 AAM16 的 **iConnect 路径** `y5.d.q0(raw)` 在交给 `mbb.e` 之前先调 `w5.i.U(raw)`；`w5.i.U` 直接识别两种“裸 payload”：
  - `2B AC ...`（SmartRecord/高频）
  - `2B 59 01 04 ...`（IMU 四元数高频上报）
- `SpatialAudioApi.N0` 用 `t.q(bArr, 2, ...)` 从 `2B 59` 后解析 TLV：`type=1,len=4` 是小端 int32 order；`type=2,len=16` 是 4 个小端 float 四元数。整包即 `2B 59 01 04 <order4> 02 10 <quat16>`，固定 26 字节、**无 5A 帧头、无外层 CRC**。
- 结论：如果耳机只在 iConnect/Nearby 通道裸发 59，旧模块的 SPP 解析器只扫描 0x5A 帧，会把这些字节当垃圾直接丢掉，日志里自然看不到任何 59。

### 已做的代码调整（极昼D）
- `L2hcMbbProtocol.java`：新增 `RAW_IMU_LEN=26`、`isRawImuPrefix()`、`wrapRawPayload()`（把裸 `2B 59 ...` 包成标准 5A 帧，复用 CRC/四元数解析）。
- `L2hcMbbSpatial.java`（Session.frameEnd/splitFrames）与 `HuaweiSmartAudioBridge.java`（splitMbbFramesLocked）：遇到 `2B 59 01 04` 裸前缀时按 26 字节截取并包装；若包不完整则保留到下次读取，避免跨 chunk 丢包。这样即使 59 从 SPP/RFCOMM 裸发出来也能进 `rx_imu` 路径。
- `HvsBleProbe.java`：新增 `probeWithScan()`，先做 5 秒 BLE 广播扫描，打印 `stage=ble_scan event=adv`（地址/名称/RSSI/ServiceUUIDs/ServiceData），命中经典 MAC/FD9A/FDEE/FreeClip 名称后自动选地址发起 GATT 探测；避免 BLE 地址与经典地址不同时直接 connectGatt 失败。
- `L2hcFeature.java`：`HVS_BLE_PROBE` 新增 `--ez scan true` 开关；不传时保持原有直接连接行为。

### 真机恢复后的验证命令
```powershell
adb shell su -c 'am broadcast -p com.android.bluetooth -a io.github.wxxsfxyzm.codecinjector.action.HVS_BLE_PROBE --ez scan true --ez notify true --ei hold_ms 20000'
adb logcat -d -v brief | Select-String 'CodecInjector.*(stage=ble_scan|stage=ble_probe|rx_imu|rx cmd=59)'
```
- 先看 `stage=ble_scan event=adv` 是否有 FD9A/FDEE ServiceData 或不同 BLE MAC；再看 `stage=ble_probe event=service/char` 枚举出的厂商服务与可写/可通知特征；若出现 `event=notify raw=...` 且含 `2B 59`，即可确认 59 走 BLE GATT。
- 当前 APK：`app/build/outputs/apk/debug/app-debug.apk`，9,079,129 B，sha256 `94eda0c8ae1fb759db1d0b56c9411f96cad7a19f0d4141e59443fb0a47b02e5a`（构建成功，真机 `ed35afed` 仍离线，尚未安装验证）。
## 2026-12-22 09:10 复盘：FD9A 是 iConnect TrustPair SPP、FDEE 是 CloseRange 信标；HVS 59 通道仍未打通（极昼D）

### 本轮真机结果（ed35afed 在线）
- `HVS_UUID_PROBE --es uuid 0000FD9A... --ez listen true --ei hold_ms 10000`：RFCOMM 连接成功，**连接后约 50ms 耳机主动发来一帧 `5A 00 03 00 01 06 3E BD`**（标准 5A 帧，payload `01 06`，CRC16 正确）；之后监听 10s 保持连接、无 EOF。
- 同一通道发送 `5A 00 03 00 01 07 2E 9C`（对应 01 07）、`5A 00 06 00 2B 58 01 01 01 42 09`、裸 `2B 58 01 01 01`：均无响应，也收不到 `2B 59`；连接一直保持到 hold_ms 结束。
- `0000FDEE...` RFCOMM：SDP 查询直接 `FAILURE scn:0`，无法连接；自定义 UUID `9664AA26-D76C-43AD-9775-D310F253A408` 同样 SDP `FAILURE scn:0`。
- BLE 广播仍为 `addr=C0:E5:79:96:48:4E name=HUAWEI FreeClip 2 典藏版 sdata=0000fdee...:010203DF0C00000173050353AB6464F290`；GATT `TRANSPORT_LE` 直连仍 30s 超时 `GATT_CONN_TIMEOUT(147)`。
- 当前模块/SmartAudio 状态仍为 L2HC 48k/24bit/STEREO，`Streaming: true`；`hvs_control` 显示 `status=enabled=1 mode=1 ... tracking=1 mbb=tracking=1 ... owner=1 owner_spp=1`；SmartAudio bridge 未收到 `rx_imu`/`rx cmd=59`。

### 反编译结论（Mate80P 固件 + iConnect）
- **FD9A 不是 HVS/iConnect 数据通道，而是 iConnect 的 TrustPair SPP**：`com.huawei.iconnect.trustpair.TrustPairManagerWrapper` 重连逻辑明确调用 `z.a.i(ctx).h(dev, "0000FD9A-...")` / `z.a.f(dev, callback, FD9A)`；`z.a`（日志 tag `BrApi`）只是 `BluetoothSocket` 的 connect/send/recv 封装。TrustPair 流程包含 `startFirstPair/startSecondPair/writeInquiryCap/writeInquiryDevInfo/writeInquiryToken` 等配对/信任流程，不是 AAM 的 2B 59 音频 IMU 通道。
- **FDEE 是 Nearby CloseRange 信标 UUID**：`com.huawei.nearbysdk.closeRange.CloseRangeProtocol.UUID_NEARBY_CLOSERANGE` 固定为 `0000FDEE-...`；其 ServiceData 是 CloseRange 广播字段（ModelId/电量/信号等），不是 RFCOMM 数据服务；`BluetoothSocketTransport` 也没有 FDEE 的 SDP record。
- **Nearby BR 实际按动态 RFCOMM 端口连接**：`com.huawei.nearbysdk.BluetoothSocketTransport$BluetoothSocketClient.initBluetoothSocket()` 从 `InternalNearbySocket.getPort()` 取 **port**，反射调用 `BluetoothDevice.createRfcommSocket(int)` 或 `createInsecureRfcommSocket(int)`；`BluetoothSocketTransport` 服务端用 `BluetoothServerSocket` 的 `getPort()` 得到端口。它不是按 UUID 的 SPP，因此用 `createRfcommSocketToServiceRecord(FDEE)` 必然找不到 SDP。
- **iConnect 数据通道依赖华为 Nearby 全家桶**：iConnect `ConnectService` 绑定 `com.huawei.nearby.NearbyProvider`；AAM16 的 `y5.d.q0(raw)` 从 iConnect 收到的是**裸 MBB payload**（如 `2B 59...`），不是 5A 帧；`mbb.e.p(raw, 20001)` 直接把它当 MBB payload 分发。On-device 的 Nearby 实现位于 Mate80P 固件：
  - `/system/app/HwNearby/HwNearby.apk`（`com.huawei.nearby`，`sharedUserId="android.uid.dsoftbus"`，声明了大量华为系统权限与 `NearbyProvider`/softbus 服务；含 `NearbySocket`、OpenHarmony softbus 发现代码、`libdatabus_session.so`；minSdk/targetSdk 31）。
  - `/system/priv-app/HwDDMP/HwDDMP.apk`（`com.huawei.hwddmp`，含 `NearbyInterface`、`DataBusSessionNative`、`libdatabus_session.so`）。
  - `/system/framework/nearbysdk.jar` / `nearbysdk.vdex`（`com.huawei.nearbysdk.*`，含 `BluetoothSocketTransport`、`NearbySocket`、`CloseRangeProtocol`、`BluetoothNearbySocket`、认证 `AuthListenerTransport`/`SecureManager`）。
- 结论：`2B 59` 很可能只在 **iConnect 经 Nearby/DDMP 建立的裸 payload 通道**上上报；标准 SPP 1101 通道即使 `2B 58` 返回成功，耳机也不会在 1101 发 59。继续在 1101/FD9A 上找 59 的方向可以判定为死路。

### 下一步可选方向（按成本/风险）
1. **复刻 Nearby BR 端口+DDMP/iConnect**：需要从耳机 FDEE/其他发现通道拿到动态 RFCOMM port，再用 `createRfcommSocket(port)` 连接并实现 Nearby/DDMP 认证/会话与 iConnect 通道握手；工作量最大，但理论可行。
2. **在 KSU 模块中移植 HwNearby + HwDDMP + iConnect（或其最小客户端）**：HwNearby 依赖 `android.uid.dsoftbus` 共享 UID、大量华为权限/服务与隐藏 API，HwDDMP 还依赖 softbus/分布式服务；直接安装运行风险高、需要大量 framework/权限兼容工作。
3. **继续从 HwNearby 的 CloseRange/FDEE 广播与 NearbySocket port 字段入手**，确认 BT 端口是否在广播/其他 GATT 特征里；若确认端口可穷举，可先用 `createRfcommSocket(port)` 探测耳机侧 Nearby server 是否可达。
4. 若目标是“可用即可”，可回头评估**独立空间音频（耳机内置渲染/头部追踪）** 与 L2HC 的互斥是否能在固件层或模块层规避（但当前 FreeClip2 实测互斥，且与高清空间音频不是同一路径）。

### 当前 APK
- `app/build/outputs/apk/debug/app-debug.apk`，9,079,129 B，sha256 `ec886236ec2978891cce627958bd061c9ad899b072576795d26c455af248c0cf`（含裸 59 解析、BLE scan、UUID listen-only；已安装到 ed35afed）。

## 2026-12-22 12:05 关键突破：2B59 IMU 走 HID 中断通道（PSM 0x0013），已在蓝牙进程加 HID 报告 hook（极昼D）

### 抓包定位（btsnoop）
- 2B59 不在 SPP 1101 (RFCOMM) 上，而在 ACL handle 2、L2CAP CID 0x005E 上；payload 为 A1（HIDP DATA 头）+ 裸 2B 59 01 04 <order:4 LE> 02 10 <quat:16 LE>（共 24+2 字节 HID 报告）。
- 翻 10:29/10:35 btsnoop：10:34:50.629 耳机主动发起 L2CAP CONN_REQ PSM=0x0013（HID_Interrupt，SCID 0x4064），手机回 DCID=0x005E；同时 HID Control PSM 0x0011 也建立。10:34:49.796 的 SDP 记录说明耳机标准 HID 描述符只声明了 report ID 2 (mouse) 和 3 (consumer)，**没有 0x2B**；0x2B 是未声明输入报告，Android HID Host 收下后交给 UHID，内核因描述符无此 report id 丢弃，所以 Java 层和 /dev/hidraw 都看不见，也不走 SPP。
- 之前漏掉的原因：第一版 HCI 搜索只打印最后 30 条，2B59 都集中在前面；实际 10:35:04–10:36:15、11:24:07–11:24:09、11:30:32–11:31:54 都在 HID CID 0x5E 上，共 4,843 帧，约 36 Hz，四元数连续。
- **2B59 只在 A2DP 播放期间上报**：逐帧时间比对，所有 2B59 帧距最近一个 A2DP 包（CID 0x6A，手机→耳机）≤21.7ms；11:31:54.188 A2DP 停流，11:31:54.208 2B59 立即停；11:37–11:42 双耳佩戴、58 ACK 成功但没有播放音乐，所以没有 59。验证时必须持续播放音乐。
- 佩戴与 A7 OS 版本此前已排除；iConnect/Nearby 不是这条通道的必要条件：这条 HID 通道是耳机自己建立的，标准 Android HID Host 已接管（dumpsys bluetooth_manager 有 FreeClip2 HIDH connected，input event11 为鼠标/consumer 复合设备）。

### 模块实现（space 分支，极昼D）
- 新增 codec-l2hc/src/main/cpp/hvs_hid_hook.h/.cpp：在蓝牙进程 codec bind 时按修饰名 _Z14bta_hh_co_datahPht 从 libbluetooth_jni.so 的 .gnu_debugdata 解析 ta_hh_co_data(unsigned char, unsigned char*, unsigned short)（当前小米库偏移 0x62fcac）并用现有 port::add_hook inline hook；在 ta_hh_data_act 把 HID 报告交给 UHID 前先看到 2B 59 ...。
- 解析逻辑与 Java L2hcMbbProtocol.parseImuReport 一致：TLV1 type=1 len=4 读 int32 order；TLV2 type=2 len=16 读 4 个 LE float；order==-1 丢弃；映射 HVS {w,x,y,z}={f0,f2,-f3,-f1} 后直接调用 l2hc::hvs::set_quaternion（同一 libcodecinjector.so 内），仅在 hvs::enabled() 且 mode=1 时有实际效果。
- l2hc_codec.cpp 的 ind_encoder() 在 cho::install(stack) 后调用 hvs_hid::install(stack)；失败只打日志不致命。日志：stage=module event=hvs_hid_symbols/installed/imu/parse_failed/symbol_missing（tag CodecInjector），hvs_hid_imu 首 3 帧、之后每 360 帧一条。
- CMakeLists.txt 加入 hvs_hid_hook.cpp。pp-debug.apk 已重新构建：sha256 3113f929fca4ba84eeec56e95b20a05d9f9320475c7db2f2cb2454ed8b6d06a4，9081673 B。手机当前离线，尚未安装到 ed35afed。

### 真机验证步骤
1. db install -r app-debug.apk，关再开蓝牙（或 su -c killall com.android.bluetooth）让新 libcodecinjector.so 加载；确认 HVS 已开启且模式=跟随（broadcast HVS_ON / HVS_MODE --ei mode 1）。
2. 播放音乐并确认 A2DP 在播（dumpsys bluetooth_manager | grep -E 'Streaming|Current Codec'），耳机双耳佩戴；db logcat -s CodecInjector | grep hvs_hid 应看到 hvs_hid_installed 后持续 hvs_hid_imu n=...。
3. 摇头听声场变化；如只有 hvs_hid_installed 没 hvs_hid_imu，先确认 A2DP 是否在放音乐（2B59 只在播放期间发），再抓 btsnoop 看是否有 2B 59 与 ta_hh_co_data 符号。
## 2026-12-22 低延迟模式逆向与实现（极昼D）

### 官方 setLowLatencyMode 实际做了什么
- AAM16 `o00.c.c(mac, true/false)` 反射调用 `BluetoothDeviceAdapterEx.setLowLatencyMode(device, 1/2, "")`。
- 华为框架 `HwAdapterServiceEx.setLowLatencyMode`：
  1) 写 `mlowLatencySwitchStatusMap` 并调用 native `HwSetLowLatencySwitchStatusByAddr`；
  2) `hwCorrectSpatialSoundEffectCodecInfoByAddr` 在空间效果场景下把编码配置强制为 L2HC（codecType 10）+ 48k（sampleRate 2）；
  3) `initCurrentScene()` → native `btif_av_codec_config_change`：空间能力+低延迟同时为真时把 `app_type` 改为 3、sampleRate 字段设为 2（48k），并异步重提 L2HC 用户配置；游戏场景才走 `L2hcV2UpdateStateSwitchGameScene` 调 192k，普通音乐场景不会改码率；
  4) Handler 3000 → `sendSceneTypeChange` → `sendAudioScene`：处于空间效果场景时覆盖为 `HIECHO_SCENE_GAME (17)`，经 `HwHiechoServiceEx.hwHiechoSendAudioScene` → native `HiechoSendScene(0x356d6c)` 发到耳机。
- native `HwGetLowLatencySwitchStatusByAddr` 只被 `btif_av_report_source_codec_state`、`BtifHwGetCurrentSubGameSceneType`、`btif_av_codec_config_change` 读取；`HwBtuHcifSendLowLatencyStatus` 属于另一个 A2DP 游戏低延迟/控制器节能路径，不是空间低延迟必需项。
- 结论：空间低延迟在手机侧的关键外部动作 = **保证 L2HC 48k**（模块 HVS 启动已强制）+ **Hiecho AudioMgmt 场景 17**（之前遗漏，之前也没发过任何 Hiecho msgid 2）。

### 模块实现（space 分支）
- `l2c_echo_protocol.h`：新增 `kSvcAudioScene=0x02 / kCmdAudioScene=0x01 / kMsgAudioScene=0x02`，帧形如 `3F 02 01 02 01 00 <scene> <crc16le>`（对应原生 `HiechoSendScene` 构造的 `[02 01 00 scene]`）。
- `l2c_echo_hook` 新增 `send_audio_scene(bd, scene)`；`L2hcNative.nativeSendHiechoAudioScene(byte[6], scene)` 在蓝牙进程调用。
- `HuaweiSmartAudioBridge`：2B58 Follow 发送成功后广播 `ACTION_HIECHO_SCENE`（17）；暂停虚拟停止、切固定/关闭、SPP 断开时恢复 0（SPP 断开同时清缓存，重连后重新发 17）。`L2hcFeature` 接收广播并按当前 active device 的 RawAddress（地址逆序）调用 native。
- 已构建 `app/build/outputs/apk/debug/app-debug.apk`；本轮手机 `ed35afed` 离线（adb 只剩 emulator-5554），尚未安装与真机验证。真机验证看日志 `hvs_control event=hiecho_scene scene=17 ok=1`、`echo_req_sent`（svc=2, len=9）与耳机应答 `echo_rx_rsp`。
## 2026-12-22 暂停/恢复后头部追踪原点未重置排查（极昼D）

- 现象：播放中暂停再恢复，空间音频仍偏向暂停前的歪头方向，未回到正前方。
- 官方 AAM16 对照结论：
  - 暂停时 HVS AudioEffect 上报 stop work，仅记录 `lastStopTime` 并向耳机保持 Follow（`imuMode=1`），**不发送物理 `2B 58 00`**。
  - 恢复时仅当 `now - lastStopTime >= 1900ms` 或 `imuMode != 1` 才重发 `2B 58 01 01 01`（Follow，重新居中）；暂停 <1900ms 官方有意保持原声场锚点。
  - 物理 `2B 58 00` 仅在关闭空间音频/切设备/切固定模式等 K0 路径发送。
- 模块差异：
  1. `HuaweiSmartAudioBridge.handleHvsStreamState` 与 `L2hcMbbSpatial.handleSelfHvsStreamState` 在 600ms 虚拟停止时把 `hvsImuMode` 清 0，导致恢复时无论暂停多久都重发 Follow；暂停 600–1900ms 时耳机 IMU 尚活跃，重复 Follow 可能只回 ACK 不重置原点。
  2. `hvs_stage.cpp::reset_stream_locked()` 只清 PCM FIFO/prefill，不清 HVS 算法内部 `g_state`（滤波器/姿态平滑/参考）与 `g_quat`；暂停/恢复又不走编码器 init/cleanup，`begin_stream/end_stream` 不调用，因此恢复后 HVS 继续沿用暂停前姿态状态。
  3. 旧暂停路径还在 stream stop 时发 Hiecho AudioMgmt scene 0，与官方低延迟标志跨暂停保持的行为不一致。
- 本次修复：
  - 暂停虚拟停止不再清 `hvsImuMode`，恢复条件与官方一致（>=1900ms 或 imuMode!=1 才重发 Follow）；Hiecho scene 17 不在普通暂停时清 0。
  - `L2hcMbbSpatial.onHvsStreamState(true)` 在满足归零条件（首次或 since_stop>=1900ms）时，Follow 发出成功后立即同步调用 `L2hcNative.nativeHvsRecenter()`（恢复 2026-12-23 的旧版有效时序，避免等 ACK/异步 post 后落在新 2B59 流之后）。
  - `hvs::recenter()`：重置 `g_quat` 为 identity，清 FIFO/prefill，重新 `g_init(g_state,g_scratch)` 并重新 `ensure_room_locked()` 应用 room 参数，恢复 MultiCh upmix 窗口表；下一次 `set_quaternion` 打一条 `stage=hvs event=q_after_recenter` 日志。
- 2026-12-24 复核与调整（极昼D）：
  - 移除 12-24 19:59 加的手机侧 `g_quat_base` 相对四元数基准和 `recenterPending` 门控；四元数恢复官方 raw 直通（归一化后直接送 HVS）。
  - `HuaweiSmartAudioBridge` 恢复 Follow 确认（ACK 0 或首个 order==1）即发 `ACTION_HVS_RECENTER`，不再依赖 pending。
  - `hvs_stage.cpp::set_enabled(true/false)` 增加 `g_init` 重初始化（启用时重新加载 room），对齐官方 wrapper 在 `EFFECT_CMD_ENABLE/DISABLE` 调 `AudioHvsInit` 的行为。
- 待真机验证：暂停 >=3s 后恢复应看到 `event=hvs_recenter reset=1`（legacy）或 `hvs_recenter_requested`/`hvs_recenter_ack reset=1`（SmartAudio），并观察 `q_after_recenter` 与声场原点。
## 2026-12-23 蓝牙重启后头追失效：对齐 AAM16 重连/佩戴/ACK/重试链（极昼D）

对照 AAM16 `SpatialAudioApi.q.b / J0 / I0 / N0 / c1` 与 `m00.b`（EarSensorManager），发现模块在重连与佩戴切换时漏了以下状态机，已离线修改并构建：

- `HuaweiSmartAudioBridge`：
  - 新增 `imuFollowPending / imuStopPending / imuRetryCount / imuRetryGen` 与 `IMU_ACK_TIMEOUT_MS=3200ms / IMU_MAX_RETRIES=3`。
  - `doSendImuFollow`（2B58 01 01 01）发送成功后不再立即置 `hvsImuMode=1`，改为等待 2B58 响应 `frame[6]==0x02 && frame[8]==0` 才置 1、发 recenter、通知 Hiecho scene 17；3.2s 未收到 ACK 按官方重试，最多 3 次；result==1 继续重试，result==2 中止。
  - 双耳佩戴 `wear_both` 强制重置 `hvsImuMode=0` 并重新走 5A/A7 握手，800ms 后强制重发 Follow，不再被 `already_on` 跳过。
  - 非双耳佩戴时按官方 `q.b -> bVarD.l(false)` 发送物理 `2B 58 01 01 00` 并把 `hvsImuMode` 清 0；恢复双耳后再强制 Follow。
  - 停止响应 ACK 与 Follow 响应 ACK 用 pending 标志区分；模式切到关闭时取消 pending/重试并发送 stop。
- `hvs_hid_hook.cpp`：
  - 无论 HVS 开关状态都统计 `2B 59` 帧，前 3 帧输出 `hvs_hid_seen`，用于区分“耳机根本没上报”与“上报但解析/order 异常”。
  - `order == -1` 首次输出 `hvs_hid_order_abnormal`，恢复后输出 `hvs_hid_order_recovered`；有效帧仍只在 `n<=3 || n%360==0` 输出 `hvs_hid_imu`。
- 待真机验证：重启蓝牙后应观察到 `imu_wear_force_reset`、`imu_proxy_on`、`imu_follow_ack ok=1 pending=1`、`hvs_recenter_ack reset=1` 以及 `hvs_hid_seen`/`hvs_hid_imu`；若只有 `hvs_hid_seen` 没有 `hvs_hid_imu`，看是否 `hvs_hid_order_abnormal`；若连 `hvs_hid_seen` 都没有，说明耳机侧未上报 2B59，需继续查握手/耳机状态。
## 2026-12-23 蓝牙重启后头追失效修复：阻止手机抢发 HID + 真机验证（极昼D）

### 根因（btsnoop 对照）
- 失败会话 10:17：手机在 ACL 建链后先发起 HID Control psm=0x0011、HID Interrupt psm=0x0013；耳机 10:17:53.814 接受后，10:17:53.863106 由耳机侧主动发 L2CAP Disconnect Request 关闭 interrupt（`06 46 04 00 43 00 1f 40`，dcid=0x0043/scid=0x401f），手机只回 Disconnect Response。断开前手机在 HID 通道上没有发任何 HIDP 请求，模块也尚未发 HVS/SPP 包；HyperOS 之后保留 `HIDH_DEV_CONNECTED` 假状态且不自动重建。
- 正常会话 10:22：由耳机侧主动发起 HID Control(psm=0x11)/Interrupt(psm=0x13) 时，手机接受后通道保持，2B59 正常上报。
- 结论：直接触发是耳机固件在“手机主动发起 HID”时序下关闭 interrupt；模块无责，HyperOS 未自愈。

### 模块修复
- `L2hcFeature.registerHvsHidGuard` hook `com.android.bluetooth.hid.HidHostService.connect(BluetoothDevice)`：当 HVS 开启且目标为 `BluetoothClass.Device.Major.AUDIO_VIDEO` 时返回 false，阻止手机侧主动 connect；耳机入站 HID 连接不经过该 Java 方法，不受影响。
- 日志：`stage=hvs_hid_guard installed=1`、`stage=hvs_hid_guard event=skip_phone_connect addr=... name=...`。

### 真机验证（ed35afed，2026-12-23 10:50）
- 重启蓝牙后未手动连接：`10:50:09.586` HEADSET 自动 CONNECTING，`10:50:10.679` CONNECTED，`10:50:11.142` A2DP CONNECTED。
- `10:50:09.686` `skip_phone_connect addr=C0:E5:79:96:48:4E`；btsnoop 确认由耳机（DEV->PHONE）发起 HID Control/Interrupt，手机本地 `control_cid=0x0048, intr_cid=0x004a` 保持 CONNECTED。
- `10:50:11.804` `hvs_stream_start mode=1`；`10:50:12.502` `imu_follow_ack ok=1`；`10:50:12.505` `hvs_recenter_ack reset=1`；`10:50:12.523` 收到 `2B59` 并输出 `hvs_hid_imu a=1`；L2HC 48k 正常。
- 结论：重启蓝牙→自动回连→HID 保持→2B59 进 HVS 已通过链路/数据验证；实际佩戴摇头听感由用户确认（用户反馈有效果）。

### 低延迟模式现状（未完成）
- `HuaweiSmartAudioBridge` 在 Follow ACK 后请求 `hiecho_scene scene=17`，但 native `send_audio_scene` 调用 `find_lcb_by_bd()` 返回 null：日志 `echo_lcb_missing`、`echo_audio_scene a=0 b=17`、`hvs_control event=hiecho_scene scene=17 ok=false`。
- 因此低延迟场景值 17 尚未实际发到耳机；需继续查 L2CAP Echo LCB 在握手后不可用的原因，或确认华为真机低延迟场景使用的通道。此项与 HID guard 无关。

## 2026-12-23 低延迟模式离线复核：补齐官方 Hiecho 场景状态机（极昼D）

对照官方 `HwAdapterServiceEx` 与 AAM16 `SpatialAudioApi`，本轮发现并修复以下遗漏：

1. **Hiecho 场景值不完整**：官方 `sendAudioScene` 在 HVS 开启时把普通前台（音乐/桌面等）映射为 `17`，把游戏前台（appType==9）映射为 `21=HIECHO_SCENE_SPATIAL_GAME`；关闭 HVS 后按音乐/游戏/默认分别可发 `16/17/0`。此前模块只允许 `17/0`，缺少 `16/21`。
2. **固定空间模式漏发 scene**：AAM16 在 `mode==1`（跟随）和 `mode==2`（固定）都调用 `setLowLatencyMode(true)`；此前 `HuaweiSmartAudioBridge` 仅在 Follow ACK 且 `spatialMode==1` 时发 17，固定模式反而发 0，等于把耳侧低延迟关掉。现固定模式在 A7 同步成功后同样保持 17，只有 `mode==0` 才恢复 0。
3. **发送时机过晚**：官方在 HVS 状态变化后异步发 `sendSceneTypeChange`，不等待 2B58 Follow ACK；模块改为蓝牙进程 `applySmartSpatial` 立即发 scene，并在 SmartAudio A7 同步成功时再发一次（dedup 由 SmartAudio 桥完成）。同时连接建立后 2.5s 补发一次，覆盖蓝牙重启 + 持久化 HVS 已开启的场景。
4. **佩戴/单耳停止误清 scene**：`doSendImuStop` 发物理 `2B58 00` 时曾同时发 scene 0；官方单耳停止 IMU 不等于关闭低延迟模式，现只停 IMU，不改变 scene。
5. **LCB 解析兜底**：`send_audio_scene` 用 Java MAC 转换的 RawAddress 曾在真机返回 `find_lcb_by_bd()==null`，而握手回调地址可成功。`send_request` 增加 6 字节逆序兜底并记一次 `echo_lcb_order_flip`，同时兼容两种字节序。

未完成/后续真机确认：
- 当前 HyperOS 无华为 AWARE `getAppType` 服务，模块暂不识别“游戏前台→21”，HVS 开启时统一发 17；后续若接入游戏前台检测再切 21。
- 智慧音频“游戏低延迟/智能游戏低延迟”卡片走 MBB `2B 6C 01 01 01/00`（查询 `2B 6C 02 00/03 00`），与 Hiecho AudioMgmt scene 17 是两条独立路径；本轮未改其 UI/能力门禁，真机需确认点击后 SPP 日志出现 `rx_other cmd=6c` 及耳侧延迟变化。
- 本轮已离线构建 `app-debug.apk` 成功；待手机连接后验证 `echo_lcb_order_flip`/`echo_req_sent`（svc=2）、`hvs_control event=hiecho_scene scene=17 ok=1`，再测试游戏前后台切换是否需要补 21。
### 低延迟场景真机验证（ed35afed，2026-12-23 13:51）
- 新 APK 安装并重启蓝牙后：`echo_lcb_order_flip`（逆序地址兜底命中）、`echo_req_sent a=9 b=2`、`echo_audio_scene a=1 b=17`、`echo_rx_rsp a=513 b=9`（耳机应答 AudioMgmt 0x0201），Hiecho scene 17 已真正送达。
- 用户反馈低延迟模式听感正常，但偶发短暂断音。同期 BQR 多次上报 `A2DP choppy(0x03)`（mGlitchCount 1~3，RSSI -50~-59，linkQuality=MEDIUM，retransmission/noRx 偏高），未见 codec fallback/reconfigure 或 Hiecho 场景重复发送；初步判断为 640k L2HC 在中等链路质量下的空口 choppy，而非低延迟场景逻辑本身。

## 2026-12-23 HVS 代码质量复核：隔离 HVS 目标设备，避免影响 SSC / AAC-ELD（极昼D）

复核 `space` 分支相对 `main` 的 HVS / 低延迟改动，重点检查单连 SSC 与 L2HC + SSC 双连接场景。结论：没有改动 SSC / AAC-ELD 的 codec 注册或编码路径（`l2hc_interface.cpp` 的 `hvs::begin_stream/process_24bit/end_stream` 只在 L2HC 编码器 init/send/cleanup 内调用，SSC/ALED 不经过）；风险集中在 `L2hcFeature` 使用进程级 `hvsEnabled` 等全局状态、却没有按设备隔离，导致 HVS 开启且连接非目标设备时可能发生跨设备副作用：

- `HidHostService.connect(BluetoothDevice)` HID 守卫对任何 `AUDIO_VIDEO` 设备生效，单连 SSC 时若 HVS 状态残留会拦截手机侧 HID 连接。
- `registerAutoSelect` 的 HVS 干净重连修复会断开当前设备的 A2DP；若当前是支持 L2HC 的非目标设备或 HVS 状态残留，可能误断。
- `sendHiechoScene` 与 SmartAudio `ACTION_HIECHO_SCENE` 广播都取 `host.activeDevice()` 发 Hiecho scene；双连接时 active 可能是 SSC/ALED 设备。
- `L2hcMbbSpatial` 的 MAC supplier、`onDeviceConnected` 对所有设备生效；HVS 开启时会对刚连接的非目标设备尝试打开 SPP/RFCOMM 或改写 `currentMac`。
- 连接监听对任意设备 2.5s 后补发 scene 17；`registerQuality` 的 48 kHz 强制分支只按 `hvsEnabled` 判断，未绑定目标设备。

本次修复（`L2hcFeature.java`）：

1. 新增持久化的 HVS 目标设备 `hvs_target_addr` 与内存 `hvsTargetConnected`；由 `isHuaweiHvsCandidate`（AAM16 产品名映射命中）、HVS 开启时的 L2HC 当前设备、L2HC 协商回调或连接回调共同登记；`rememberHvsTarget` 写回 Prefs。
2. HID 守卫、autoSelect HVS 修复、48 kHz 强制分支、L2HC 握手补登记/场景重试、`connected_retry` scene 17 均只在 HVS 目标设备上执行；非目标设备直接 log `skip_non_target_connected` 并走原逻辑。
3. `sendHiechoScene` 改为只向 `hvsTargetAddr` 发送，未登记时仅允许从华为产品名候选设备补登记，绝不回落到任意 `activeDevice`；SmartAudio 的 `ACTION_HIECHO_SCENE` 广播复用同一路径。
4. `L2hcMbbSpatial` supplier 在目标已登记时只返回该目标（在线或 active 匹配时），不向 SSC/ALED active 回落；连接监听只对目标设备调用 `mbb.onDeviceConnected`，非目标不建立 SPP/跟踪；断开仅清目标在线标记。
5. `applySmartSpatial` 开启时仅在当前设备是华为产品候选或当前为 L2HC 时更新目标，避免在 SSC/ALED 连接上误记目标。
6. 兼容旧安装未存目标地址：首次连接或 L2HC codec 回调按产品名补登记，并补做 MBB 会话与 scene 17；蓝牙重启恢复 Prefs 后若 active 已是目标，会重新标记在线并触发 `onDeviceConnected`。

未改动/确认无影响：`l2hc_codec.cpp` 的 `hvs_hid::install` 只观察并原样转发 `bta_hh_co_data`，不拦截其他 HID；`l2c_echo_hook` 的 LCB 逆序兜底只影响 Hiecho 主动请求发送，且在回调里始终转发原 `l2c_echo_data_cb`；`HuaweiSmartAudioBridge` 仅注入 `com.huawei.smartaudio` 进程，不 hook 系统蓝牙服务。遗留：`HuaweiSmartAudioBridge` 心跳会让 MBB 让出 SPP，但只影响目标 MBB，不影响 SSC/ALED；HVS 关闭时若仅连接 SSC，不再有任何 HVS 主动动作。

构建：`gradle :app:assembleDebug` 通过（仅有既有 deprecated API 注记）；未改动真机/未安装，待下次手机连接回归单连 SSC 与双连接。
---

## HVS 俯仰响度异常（低头变大）根因定位（2026-12-23，极昼D）

- 现象：真机/模拟中低头（`2B59` raw `f2>0`）时 HVS 总 RMS 变大；独立空间音频则是低头变小。
- 根因一（数据链路）：`p60p/tools/erofs.py` 未处理 EROFS `LZ4_0PADDING`。压缩 pcluster 右对齐在 4 KiB 块尾，前面有任意长度 0 填充；旧读取器只跳过 0/1 个零，导致 ODM 的 `hvs_config.xml`/`reverbConfig.bin` 及 `libaudio_hvs_1_5.so` 尾部数据被误当作 plain/零填充。已新增 `G:\DB\huawei-spatial-audio\tools\erofs_fixed.py`（遍历前导零后 LZ4 解码），重提取后 64 位 HVS 的 backward twiddle 表与 32 位库逐字节一致，`repair_hvs_elf.py` 报 0/480 修复。
- 根因二（配置版本）：此前 `deploy/hvs` 使用的是 AAM 云端 03 包（`VERSION="6.4"`），而 Mate80 Pro ODM 自带的是 `VERSION="6.3"`。AAM16 `ConfigDownloadManager` 在检测到 `/odm/etc/hvs/{hrtfConfig.bin,reverbConfig.bin,hvs_config.xml}` 时优先认为 ODM 文件可用；官方手机用的是同固件配套的 ODM 6.3 配置，而非云 6.4。
- Unicorn 验证（`Audio HVS 3.0.1` + room_05，AAM16 映射 `{f0,f2,-f3,-f1}`，输入 440/1000 Hz 8 块）：

| 资源 | identity TOT | 低头 x=+0.5 TOT | 抬头 x=-0.5 TOT |
|---|---:|---:|---:|
| 云 03（v6.4，旧部署） | 0.143260 | 0.149050（+4.0%，变大） | 0.113838 |
| ODM 6.3（新部署） | 0.170566 | 0.164128（-3.8%，变小） | 0.133262 |

- 处理：部署资源已切换为从 `u_odm.img` 正确重提取的 ODM 6.3 资产（`hvs_config.xml`/`reverbConfig.bin`/`room_00..24.bin`/`hrtfConfig.bin`）与干净重构建的 `libaudio_hvs_1_5.so`；旧云 6.4 部署备份在 `G:\DB\huawei-spatial-audio\deploy\hvs-cloud03-backup`。代码已恢复官方 AAM16 映射 `{f0,f2,-f3,-f1}`，不再翻转俯仰轴。
- 注意：资产位于手机 `/data/misc/bluetooth/hvs/`，需重新执行 `deploy_hvs_to_device.py <serial>` 推送，仅重装 APK 不会更新资源。

---

## 头部追踪代码离线复核修复（2026-12-23，极昼D）

- 原生 MBB（`L2hcMbbSpatial`）Follow 改为与官方/SmartAudio 桥一致：发送 `2B 58 01 01 01` 后保持 pending，收到 `2B 58` ACK `result==0` 才置 `hvsImuMode=1` 并调用 `nativeHvsRecenter()`；`result==2` 中止，`result==1`/超时走 3.2s 重试。
- 修复 SPP 会话晚于播放流建立时漏 recenter：会话建立后重发 Follow，由 ACK 统一触发 `recenter()`；同时在会话关闭/断开/心跳让出/模式切固定时清理 pending 状态。
- `order == -1` 三路径对齐：HID hook 立即把旧四元数回退为 identity；SmartAudio 桥接在 Follow 活跃时发送 `2B 58 01 01 00` 停 IMU；蓝牙进程 MBB 保持停止跟踪。
- `hvs::set_quaternion()` 增加 `std::isfinite` 检查，拒绝 NaN/Inf 四元数并回退 identity。
- 待真机验证日志：`event=imu_follow_ack ok=1 reset=1 path=legacy_ack`、`event=hvs_recenter ... path=legacy_ack`、`event=imu_retry ... reason=ack_timeout`；SmartAudio 路径 IMU 异常应出现 `imu_abnormal` + `imu_stream_cmd on=0 reason=imu_abnormal`。
## 2026-12-24 HVS 多设备与链路隔离收口（极昼D）

- 目标锁定：`HvsController.rememberTarget` 在已有 `hvs_target_addr` 后拒绝被其他设备覆盖；耳机连接监听与 `onL2hcCurrent` 仅在目标未登记时采纳华为候选设备，目标离线时其他华为耳机连接不会抢占目标、不会改写 HVS 状态。
- HID 守卫收窄：`HvsLinkGuard` 的 `HidHostService.connect(BluetoothDevice)` 仅拦截已登记的 HVS 目标地址，不再按 `AUDIO_VIDEO` 或华为产品名兜底，也不再在守卫里补登记目标；`HvsTargets.isTargetDevice` 不再在目标未知时回落候选设备。
- 48k 隔离：`HvsRateGuard.effectiveRateHz()` 仅对 HVS 目标设备返回 48k；`L2hcFeature` 的 autoSelect/质量纠偏/干净重连修复均改用它。HVS 开关不再改写全局持久化 `rate_hz`，只切换 native 运行时速率并在目标断开/关闭 HVS 时恢复基础偏好；旧版本遗留的 `rate_hz_before_hvs` 在恢复阶段迁回用户基础速率。
- `vetoDebugCodecSelect` 的 HVS 保护也收窄到目标设备。
- 已离线构建并通过 `:codec-l2hc:testDebugUnitTest :app:assembleDebug`；真机安装与回归待执行。