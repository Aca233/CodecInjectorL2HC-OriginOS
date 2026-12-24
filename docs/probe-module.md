# CodecInjector Probe：独立全量探测模块（极昼D）

## 目的

在主 `CodecInjector` 模块禁用后，用独立 LSPosed 模块继续只读观察：

- `com.android.bluetooth`：A2DP 连接/编解码器状态与能力、`setCodecConfigPreference` 调用、A2DP connect/disconnect、HID Host 连接/状态调用、已连接 profile、已配对设备能力、音频输出设备；
- `com.huawei.smartaudio`：跨版本 DexKit 定位 SPP 原始收发、拆帧解析 CRC/TLV/IMU 摘要；观察高清空间音频卡片能力查询、显隐、模式/房间、独立 HVS 回调与声音质量优先门禁返回值；可临时通过广播让 SmartAudio 当前 SPP 通道发送只读 MBB 查询；
- MBB 探测：`2B 5A` 空间查询、`2B B4` 独立空间音频状态/能力、按 `FeatureMbbState.values()` 枚举全部 feature 并发送官方 `getSwitchMbb` / `queryAbilityMbb` 查询、通用 0..255 feature 状态遍历。

**边界：** 本模块不加载 native 库、不注入 codec、不注册 SystemServer hook、不改任何 hook 返回值，所有观察型 hook 都原样 `proceed()`；只有用户发广播命令时才主动发送 MBB 查询帧（其中 `MBB_INDHVS_SET_MODE` / `MBB_INDHVS_SET_ROOM` / `MBB_RAW_SEND` 会改变耳机或链路状态，需明确知道自己在做什么）。

## 构建与安装

构建（输出已生成）：

```powershell
$env:JAVA_HOME='G:\L2HC\work\tools\jdk-25.0.5.1+2'
$env:GRADLE_USER_HOME='G:\DB\CodecInjector\.gradle-home'
& 'G:\L2HC\work\tools\gradle-9.9.2-extract\gradle-9.9.2\bin\gradle.bat' `
  -p 'G:\DB\CodecInjector' -I 'G:\DB\CodecInjector\.cache\proxy-init-build-g.gradle' `
  '-Dorg.gradle.jvmargs=-Xmx2g -Dfile.encoding=UTF-8 -Djava.io.tmpdir=G:\DB\CodecInjector\.cache\tmp' `
  :probe:assembleDebug --no-daemon
```

APK：`G:\DB\CodecInjector\probe\build\outputs\apk\debug\probe-debug.apk`

安装：

```powershell
$adb='G:\L2HC\work\tools\android-sdk\platform-tools\adb.exe'
& $adb install -r 'G:\DB\CodecInjector\probe\build\outputs\apk\debug\probe-debug.apk'
```

LSPosed 中启用 **CodecInjector Probe**，作用域勾选：

- `com.android.bluetooth`
- `com.huawei.smartaudio`

建议先在 LSPosed 中禁用主 **CodecInjector** 模块（或至少不要与 Probe 同时启用对 Bluetooth/SmartAudio 的 hook），避免两套 hook 相互干扰；然后重启蓝牙/SmartAudio 进程或重启手机，等待日志出现 `event=receiver_registered` 和 `event=sa_hook ...`。

## 查看日志

所有日志 tag 固定为 `CodecInjectorProbe`：

```powershell
$adb='G:\L2HC\work\tools\android-sdk\platform-tools\adb.exe'
& $adb logcat -c
& $adb logcat -v threadtime -s CodecInjectorProbe:I
```

建议把输出重定向到 G 盘文件（例如 `G:\DB\CodecInjector\.cache\probe.log`）。模块没有 native 日志，也没有写文件，**logcat 就是完整记录**。

## 广播命令

action 前缀：`io.github.wxxsfxyzm.codecinjector.probe.action.`

### 1. 快照

```powershell
$adb='G:\L2HC\work\tools\android-sdk\platform-tools\adb.exe'
# 蓝牙进程状态：已连接 profile、已配对设备、音频输出、codec 能力快照
& $adb shell am broadcast -p com.android.bluetooth -a io.github.wxxsfxyzm.codecinjector.probe.action.SNAPSHOT
# 智慧音频进程状态：SPP 就绪、收发计数、版本、蓝牙状态
& $adb shell am broadcast -p com.huawei.smartaudio -a io.github.wxxsfxyzm.codecinjector.probe.action.SNAPSHOT
```

如果 adb shell 没有 DUMP 权限，用 `adb shell su -c "am broadcast -p ... -a ..."`。

### 2. 通过 SmartAudio 现有 SPP 通道发送 MBB 查询（推荐，耳机只允许一条 SPP）

前置：打开一次智慧音频 App，确认日志里有 `event=sa_spp_state state=3 ready=true` 或 `event=sa_spp_ready_inferred_from_rx`。

```powershell
$adb='G:\L2HC\work\tools\android-sdk\platform-tools\adb.exe'
$p='com.huawei.smartaudio'
$a='io.github.wxxsfxyzm.codecinjector.probe.action.'

# 空间能力/状态查询：2B 5A 01 00
& $adb shell am broadcast -p $p -a "${a}MBB_SPATIAL_QUERY"
# 独立空间音频状态查询：2B B4 01 01 18 02 00 03 00
& $adb shell am broadcast -p $p -a "${a}MBB_INDHVS_STATUS"
# 独立空间音频能力查询：2B B4 16 01 00
& $adb shell am broadcast -p $p -a "${a}MBB_INDHVS_ABILITY"
# 单个 feature 状态查询（默认 24）
& $adb shell am broadcast -p $p -a "${a}MBB_FEATURE_STATUS" --ei feature 24
# 通用 feature 0..63 状态遍历（每帧间隔 200ms）
& $adb shell am broadcast -p $p -a "${a}MBB_FEATURE_SWEEP" --ei start 0 --ei end 63 --ei delayMs 200
# 枚举 SmartAudio FeatureMbbState.values()，打印官方 TLV 定义并只读发送状态查询
# kind: state（默认）| ability | both | none（只打印定义，不发包）
& $adb shell am broadcast -p $p -a "$a SA_FEATURE_DUMP" --es kind state --ei delayMs 200
# 原始十六进制帧（危险选项，仅用于手工排查）
& $adb shell am broadcast -p $p -a "${a}MBB_RAW_SEND" --es hex "5A0005002B5A01009A76"
```

SmartAudio 进程收到响应时会在日志打印 `event=sa_rx ...`，包含 `len/svc/cmd/crc/tlv` 与 `raw=`。

### 3. 蓝牙进程独立 SPP 通道（SmartAudio 未运行 / 未占 SPP 时）

SmartAudio 不占用 SPP 时，可直接用 `-p com.android.bluetooth` 发上面的 `MBB_*` 动作（相同 action）。蓝牙进程的 SPP 客户端会按 UUID 顺序尝试建立 RFCOMM 连接，使用自己的会话收发并在日志打印 `event=bt_mbb_rx ...` / `event=bt_sweep_rx ...`。

注意：如果 SmartAudio 正在前台运行并连接着耳机，耳机侧通常拒绝第二条 SPP，蓝牙进程会打印 `event=mbb_error ... err=connect_failed`，此时应改用 SmartAudio 进程发包或先关闭 SmartAudio。

### 4. 明确会改变状态的动作（非只读，按需使用）

```powershell
# 设置耳机侧独立空间音频：0=关 1=跟随/头部跟踪 2=固定
& $adb shell am broadcast -p com.huawei.smartaudio -a "${a}MBB_INDHVS_SET_MODE" --ei mode 1
# 设置独立空间音频声场 0..3
& $adb shell am broadcast -p com.huawei.smartaudio -a "${a}MBB_INDHVS_SET_ROOM" --ei room 3
```

这两个动作与主模块 `INDHVS_SET_MODE` 语义一致，仅用于手工探测；Probe 不会自动发送。

## 日志字段速查

- `event=package_ready` / `event=module_loaded`：模块注入目标进程；
- `event=receiver_registered`：广播接收器已注册；
- `event=a2dp_hook` / `event=a2dp_hook_missing` / `event=a2dp_hooks`：A2DP hook 安装结果；
- `event=a2dp_state_before/after`：A2DP 连接状态变化（含设备信息、reason）；
- `event=codec_status`：codec 配置变化（当前 / selectable / local 能力）；
- `event=codec_preference_called`：有人调用 `setCodecConfigPreference`；
- `event=hid_*_called/result`：HID Host 连接/断开/状态回调；
- `event=audio_outputs`：当前音频输出设备（排查扬声器/耳机路由）；
- `event=sa_hook` / `event=sa_lookup_failed`：SmartAudio DexKit 符号解析结果（版本升级后若 `lookup_failed` 说明匹配规则需更新）；
- `event=sa_spp_state`：SPP 状态（3=ready）；
- `event=sa_rx` / `event=sa_tx`：非高频 MBB 帧完整 TLV + raw；
- `event=sa_rx_imu n=... order=... f=...`：2B59 高频上报摘要（默认前 2 帧及每 100 帧）；
- `event=sa_rx_ac_summary`：0xAC 高频大帧汇总（5 秒一条）；
- `event=sa_device_ability`：SmartAudio 的 `getFunctionAbility(mac, tag, default)` 实际返回值；
- `event=sa_spatial_*`：高清空间音频卡片显隐/模式/房间/独立 HVS 回调；
- `event=sa_quality_*`：声音质量优先相关门禁；
- `event=sa_feature_def/tx`：FeatureMbbState 定义和发送的查询帧；
- `event=sa_tx_request/result/error`：广播触发的发包映射与结果。

## 未验证项（等待真机 + 主模块禁用后回归）

1. 本 APK 已静态编译成功；尚未在真机 LSPosed 中启用验证。
2. SmartAudio 16.0.x 上各 DexKit 匹配规则沿用主模块已验证的日志字符串；若新版本返回 `sa_lookup_failed`，按日志补充匹配特征即可。
3. Probe 不加载 `libcodecinjector.so`，因此不观测 HVS 渲染/四元数写入 native；HVS 算法侧仍由主模块日志与 btsnoop 覆盖。