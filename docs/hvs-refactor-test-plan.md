# HVS 重构验证与测试方案（极昼D）

> 适用提交：`space` 分支 `d83fea6`（Phase 2/3 拆类 + Phase 5 部分 native/轮询优化）。
> 目标：验证重构后 HVS 行为与重构前一致，确认蓝牙进程与 `com.huawei.smartaudio` 联动正常，并确认关闭 HVS 时不再有常驻轮询/锁开销。
> 已知限制：当前没有 SSC / AAC-ELD 耳机，跨设备隔离只做静态审查和日志验收，不做 SSC 真机回归。

## 1. 测试环境

| 项目 | 值 |
|---|---|
| 工作副本 | `G:\DB\CodecInjector`，分支 `space` |
| 手机 | Xiaomi 17 Pro Max（HyperOS 4 / Android 17，构建 4.0.8.0.XPBCNXM） |
| ADB 目标 | `ed35afed` |
| 耳机 | FreeClip 2 典藏版，MAC `C0:E5:79:96:48:4E`，固件 `HarmonyOS 7.0.0.536(F003H003C01)` |
| APK 路径 | `G:\DB\CodecInjector\app\build\outputs\apk\debug\app-debug.apk` |
| ADB | `G:\L2HC\work\tools\android-sdk\platform-tools\adb.exe` |
| 日志标签 | `CodecInjector`（蓝牙与 SmartAudio 进程） |
| 调试广播 | `io.github.wxxsfxyzm.codecinjector.action.HVS_*`（需 DUMP 权限） |

## 2. 安全与操作约束

1. 不主动发送媒体键（`input keyevent 126/127` 等），避免意外外放或打断当前播放；需要播放/暂停时由用户手动操作。
2. 不无故重启蓝牙；只有用例明确要求“重启蓝牙”时，才执行强停 `com.android.bluetooth`。
3. 测试期间不要修改非项目文件；抓取日志/截图统一放到 `G:\DB\CodecInjector\.cache\test-runs\` 或 `G:/DB/` 下。
4. 区分“链路状态正常”和“佩戴听感正常”：不能只看 2B59 是否出现判断佩戴，也不能只看 UI 判断是否真的走 L2HC/48k。
5. 修改采样率或开启 HVS 前先记录当前 L2HC 采样率/模式，测试结束后如需恢复则按用户要求处理。

## 3. 构建与安装检查（P0）

### T0.1 静态与单测

```powershell
$env:JAVA_HOME='G:\L2HC\work\tools\jdk-25.0.5.1+2'
$env:GRADLE_USER_HOME='G:\DB\CodecInjector\.gradle-home'
& 'G:\L2HC\work\tools\gradle-9.9.2-extract\gradle-9.9.2\bin\gradle.bat' `
  -p 'G:\DB\CodecInjector' `
  -I 'G:\DB\CodecInjector\.cache\proxy-init-build-g.gradle' `
  '-Dorg.gradle.jvmargs=-Xmx2g -Dfile.encoding=UTF-8 -Djava.io.tmpdir=G:\DB\CodecInjector\.cache\tmp' `
  :codec-l2hc:testDebugUnitTest :app:assembleDebug --no-daemon --quiet
```

通过标准：
- `BUILD SUCCESSFUL`，单测无失败；
- `L2hcFeature.java` 中不再出现 `hvsEnabled/hvsMode/hvsTargetAddr` 等状态字段，HVS 逻辑位于 `HvsController/HvsRateGuard/HvsLinkGuard/HvsTargets/HvsDebugReceiver`。

### T0.2 安装与重启作用域

```powershell
$adb='G:\L2HC\work\tools\android-sdk\platform-tools\adb.exe'
& $adb -s ed35afed push 'G:\DB\CodecInjector\app\build\outputs\apk\debug\app-debug.apk' /data/local/tmp/codecinjector-debug.apk
& $adb -s ed35afed shell su -c 'pm install -r /data/local/tmp/codecinjector-debug.apk'
& $adb -s ed35afed shell su -c 'am force-stop com.android.bluetooth'
& $adb -s ed35afed shell su -c 'am force-stop com.huawei.smartaudio'
```

通过标准：
- `Success`，`versionName=1.0.7` 或当前构建版本；
- 蓝牙进程自动重启（`pidof com.android.bluetooth` 返回 PID）；
- 打开华为智慧音频后 SmartAudio 进程出现，并加载模块日志。

## 4. 功能回归矩阵

### A. HVS 关闭基线

| 用例 | 操作 | 预期日志/现象 |
|---|---|---|
| A1 | 关闭高清空间音频（UI 或 `HVS_OFF`） | 日志 `stage=smart_audio_spatial event=applied enabled=false mode=0`；`stage=hvs_control event=hiecho_scene scene=0 ... reason=spatial_off`；耳机仍有声音，且不是空间音频染色 |
| A2 | 保持 HVS 关闭，正常播放/暂停数分钟 | 不出现 `event=hvs_playback_watch active=1` 的常驻循环；无 `event=out_underflow`；蓝牙主线程无持续 200ms HVS 轮询（可通过临时计数或 `dumpsys cpuinfo` 辅助确认） |
| A3 | HVS 关闭时查看 MBB 状态 | `HVS_MBB_STATUS` 显示 `hvs_enabled=false`；无 2B58/2B59 持续跟踪副作用 |

### B. HVS 开启与模式

| 用例 | 操作 | 预期日志/现象 |
|---|---|---|
| B1 | 智慧音频打开高清空间音频固定模式（mode=2） | `stage=smart_audio_spatial event=applied enabled=true mode=2`；`hiecho_scene scene=17`；房间/佩戴映射写入 persistent；声音明显不同于关闭，固定朝向不随头动 |
| B2 | 切换跟随头动（mode=1） | `applied enabled=true mode=1`；出现 `event=hvs_playback_watch active=1`；2B58 Follow 下发；2B59 四元数进入 native |
| B3 | 再次切回固定（mode=2） | 仍保持 HVS 开启、scene=17；`event=hvs_playback_watch` 可停止/退避（按实现只要求行为无异常、无持续误触发）；声音恢复固定声场 |
| B4 | 关闭 HVS | `enabled=false`；采样率从 48k 恢复开启前偏好（如 96k，若原本是 96k）；无残留 2B58 Stop 抖动 |

### C. 头部追踪与暂停/佩戴

| 用例 | 操作 | 预期日志/现象 |
|---|---|---|
| C1 | 跟随模式播放，左右摇头 | 声音声像随头动；HID 2B59 持续解析；无 `hvs_playback_watch_error` |
| C2 | 播放中暂停后 1 秒内恢复播放 | 日志 `since_stop_ms` 小于 1900；不重置原点/不发多余 Follow，恢复后头部追踪保持连续 |
| C3 | 暂停 ≥ 2 秒再恢复 | `since_stop_ms >= 1900` 或 `imu_mode != 1`，重新下发 2B58 Follow；原点重置后正前方声源居中 |
| C4 | 暂停后保持停止 ≥ 600ms | 出现一次 `hvs_stream_stop_debounced`/2B58 Stop，停止期间无重复发送 |
| C5 | 双耳佩戴/摘下单耳/放回盒内再佩戴 | 2B25 佩戴状态与播放策略符合原行为；重新佩戴后可恢复播放和 HVS；左耳破音/单边异常不复发 |

### D. 房间、佩戴和智慧音频 UI 联动

| 用例 | 操作 | 预期日志/现象 |
|---|---|---|
| D1 | UI 依次点击 4 种声场模式 | `stage=hvs_room event=smart_mapped user_room=0..3 ... room_index=...`；25 组映射与重构前一致（4×5 组合抽查） |
| D2 | 手动切换佩戴分组（含 auto `-1`） | `event=wear_changed ... manual=true/false`；FreeClip 2 自动命中产品名映射；`room_index` 随佩戴变化 |
| D3 | 智慧音频里切换声音质量优先/连接质量优先 | `stage=smart_audio_quality event=applied preferred=true/false`；`stage=l2hc_quality applied=... smart_pref=...`；主页状态与模块一致 |
| D4 | 关闭再打开智慧音频、杀掉 SmartAudio 进程重开 | 重开后 `ACTION_QUERY` → `ACTION_STATE` 返回当前 HVS enabled/mode/room/quality；UI 不显示“设备断连”，电量/音效可正常加载 |
| D5 | 在智慧音频中修改空间模式，蓝牙端状态同步 | 蓝牙日志 `stage=smart_audio event=action=...` 后跟 `applySmartSpatial`/`applySmartAudioRoom`；不会出现 UI 与蓝牙状态分叉 |

### E. 链路保护与采样率

| 用例 | 操作 | 预期日志/现象 |
|---|---|---|
| E1 | 开启 HVS 时当前 L2HC 为 96k | 不改写全局 `rate_hz` 基础偏好；目标设备 `hvs_rate_force`/`hvs_force_48k`/`hvs_keep_48k` 成功，实际 L2HC 协商到 48k；非目标 L2HC 设备仍用基础偏好 |
| E2 | 关闭 HVS | `hvs_restore_base native_hz=<基础偏好>`；若目标当前仍为 L2HC 则 `hvs_restore_force ... to=<基础偏好>`；重启蓝牙后基础偏好不变 |
| E3 | 连接时耳机抢跑 AAC，HVS 开启 | `stage=l2hc_auto_select ... hvs_reconnect_repair=1` → `repair_disconnect_sent` → `repair_disconnected` → `repair_pref_set` → `repair_connect_sent`；新连接直接协商 L2HC，不回落扬声器 |
| E4 | 短时间内重复 AAC→L2HC 触发 | 15 秒内出现 `hvs_repair_skip_recent=1`，不反复断开 A2DP |
| E5 | 重启蓝牙（HVS 开启持久化） | 重启后自动恢复 HVS 状态；`hvs_hid_guard installed=1`；`connected_retry` 后重新 scene 17；手机侧 HID 抢连被跳过（`event=skip_phone_connect`），头部追踪可用 |
| E6 | 重启蓝牙（HVS 关闭） | `hvs_hid_guard` 不拦截正常连接；`stage=l2hc_auto_select` 无 HVS 修复分支；采样率恢复原偏好 |

### F. 性能与 native 回归

| 用例 | 操作 | 预期日志/现象 |
|---|---|---|
| F1 | HVS 关闭播放 5 分钟，观察音频/蓝牙日志 | 无 `event=hvs_playback_watch active=1` 循环；无 `out_underflow`、`apply_failed`、`asset_loaded` 在音频线程突发；播放稳定 |
| F2 | 开启 HVS 并播放，观察 native 初始化时机 | `event=enabled`/`room_loaded` 出现在启用或切房间的控制路径；切房间时不再在音频回调里首次读 `room_XX.bin`（日志中 `asset_loaded name=room_...` 出现在 `room_pending` 附近） |
| F3 | HVS 跟随模式连续播放 10 分钟，晃动头部/切换歌曲 | 音频无 xrun/断音；无高频 `peak maxL=...` 诊断日志（该逐样本诊断已移除）；左耳/右耳听感一致，无新破音 |
| F4 | 开启 HVS 后 CPU/定时器粗测 | HVS 关闭时主线程无 200ms HVS 轮询；跟随模式下轮询仍在；`dumpsys cpuinfo` 相对旧版无升高 |
| F5 | recenter（重新居中） | `stage=hvs_control event=hvs_recenter_ack reset=1`；随后 `q_after_recenter` 四元数日志正常；声源回到正前方 |

## 5. 跨设备隔离静态验收（无 SSC 硬件）

由于没有 SSC / AAC-ELD 耳机，本项只做代码与日志核对，真机回归留待有硬件时补测：

1. `HvsTargets.isTargetDevice/isTargetAddr`：只匹配已登记的 HVS 目标地址；目标为空时不回落华为候选设备（候选只在首次登记目标时使用）。`HvsController.rememberTarget` 登记后锁定，目标离线时其他华为耳机不能覆盖。
2. `HvsLinkGuard.install`：仅对已登记的 HVS 目标地址拦截 HID `connect(BluetoothDevice)`，不再按 `AUDIO_VIDEO` 或华为产品名兜底。
3. `HvsLinkGuard.tryRepairToL2hc`：只有 `HvsController.isEnabled() && HvsController.isTargetDevice(device)` 才触发 A2DP 修复；非目标设备继续走 `respect_peer`。
4. `HvsRateGuard.handleHvsRate`：非 HVS 目标不强制 48k，继续原 L2HC 采样率纠偏。
5. `HvsController.sendHiechoScene`：只发给 `hvsTargetAddr`，不会回落到 `activeDevice` 发往非目标设备。
6. `HvsController.onL2hcCurrent`：只在华为候选设备且 `(target == null || !targetConnected)` 时补登记/重试场景，不对普通 L2HC 设备触发。
7. 若同时存在 SSC 设备，确认日志中不会出现对 SSC 设备的 `skip_phone_connect`、`hvs_reconnect_repair`、`hvs_rate_force` 或 `hiecho_scene`。

## 6. 测试记录模板

```text
日期：
测试人：
APK MD5：
设备/耳机：
HVS 测试结果：
- A 关闭基线：PASS / FAIL
- B 模式：PASS / FAIL
- C 头追/暂停：PASS / FAIL
- D 房间/UI 联动：PASS / FAIL
- E 链路/限速：PASS / FAIL
- F 性能/native：PASS / FAIL
遗留问题：
关键日志路径：
```

## 7. 失败时采集

```powershell
$adb='G:\L2HC\work\tools\android-sdk\platform-tools\adb.exe'
$out='G:\DB\CodecInjector\.cache\test-runs\run1'
New-Item -ItemType Directory -Force -Path $out | Out-Null
& $adb -s ed35afed logcat -d -v threadtime -s CodecInjector > "$out\codecinjector.log"
& $adb -s ed35afed logcat -d -v threadtime > "$out\full.log"
& $adb -s ed35afed shell su -c 'dumpsys media.audio_policy' > "$out\audio_policy.txt"
& $adb -s ed35afed shell su -c 'dumpsys bluetooth_manager' > "$out\bluetooth_manager.txt"
```

如涉及链路时序，再抓 btsnoop；尽量在复现窗口前后记录时间戳，并保留 `stage=l2hc_auto_select` / `stage=hvs_control` / `stage=smart_audio*` 关键字上下文。