# HVS 头部追踪：与华为 AAM16 / ODM 6.3 的全量差异复核（极昼D）

日期：2026-12-23
范围：离线对照 AudioAccessoryManager 16（`<workspace>/huawei-spatial-audio\tmp\aam16_jadx\sources`）与 HVS 包装/核心（`decomp_hvsproc`、`decomp_hvsalgo`），检查本模块三条链路：SmartAudio Java 桥接、蓝牙进程 MBB SPP、HID `2B59` hook。

## 本轮已对齐并修复

1. **Follow 成功确认以 ACK `result==0` 或首个 `order==1` 上报为准**
   - 官方：`SpatialAudioApi.c0` 解析 `2B59` 时，`order==1` 调用 `m()` 将 `imuMode=1`；`m00.b` 收到 `2B58 ACK result==0` 同样 `m()`。
   - 修复：`HuaweiSmartAudioBridge` 与 `L2hcMbbSpatial` 都在 ACK 0 或首个 `order==1` 上报时进入 `imuMode=1`，不再出现“SPP 已 ACK、但 HID 通道单独上报导致本地仍 pending”的状态分叉。

2. **ACK `result==2` 不再直接终止 Follow**
   - 官方：`m00.b.i()` 对 `result==2` 返回 `-2`，不进入重试上限判断，3.2s 定时器会继续重发。
   - 修复：两条路径新增 `unbounded` 语义，`result==2` 后保持 pending 并无限重试（直到关闭或成功）；`result==1`/无 ACK 仍受 3 次重试上限约束。

3. **ACK 成功后不再因看不到 `2B59` 而反复重发 Follow**
   - 官方：`imuMode==1` 后不重试；SPP 与 HID 分离时 SPP 可能永远收不到 `2B59`。
   - 修复：删除 `L2hcMbbSpatial` 的 `reportTimeout` 重发路径；仅 `pending` 超时才重试。避免周期重置耳机零点。

4. **重复 ACK 幂等**
   - 官方 `m()` 置 1 后再次确认是 no-op；当前重复 ACK / `order==1` 不会重复触发 recenter（legacy 路径在流启动时同步 recenter 一次，bridge 在 Follow 确认时通知一次）。

5. **结果入口覆盖**
   - 现在 Java 桥接和 MBB 路径都同时处理 `ACK 0/1/2`、`order==1`、`order==-1`，并记录 `imu_follow_confirm` / `imu_cmd_retry` 日志便于真机核对。

## 已核实但暂保留的差异（有意规避或需真机复测）

1. **单耳/非双耳佩戴时发物理 `2B58 00`**
   - 官方 `q.b` 只调用 `bVarD.l(false)` 本地清 `imuMode=0`，不发物理帧；双耳后 `H0 -> L -> J0` 立即 Follow，无 800ms 延迟。
   - 当前模块保留物理 `00`、`scheduleSppForceSync("wear_both")`、`2B5A + 16 格式 2BA7 + 800ms`，是此前 FreeClip 2 真机单耳切双耳不恢复的规避。
   - 结论：非 AAM16 原样，已把误导性注释改为“历史兼容策略”；如真机回归有空，建议逐项去掉做 A/B。

2. **手机侧 HVS recenter（有意保留的偏差）**
   - 官方 `m()` 只改状态并打日志，不重新初始化 HVS；`i00.b.M` 把 `{q0,q2,-q3,-q1}` 原样送入 HVS，包装层只在 effect ENABLE/DISABLE、`param 7`、bypass、格式变化时调用 `AudioHvsInit`。
   - 当前为满足 FreeClip 2 暂停恢复原点重置，恢复旧版有效时序：`L2hcMbbSpatial` 在 Follow 发出后立即同步 `nativeHvsRecenter()`；`HuaweiSmartAudioBridge` 在 ACK `result==0` 或首个 `order==1` 确认后发 `ACTION_HVS_RECENTER`，不再依赖 `recenterPending`。
   - 四元数已恢复官方行为：只归一化后 raw 直通，不做手机侧基准减法（2026-12-24 移除 `g_quat_base` 相对基准）。
   - 同时对齐官方 effect 生命周期：`hvs_stage.cpp` 在 `set_enabled(true/false)` 时重新 `g_init` 并在启用后重新加载 room（对应 `AudioHvsInit` on ENABLE/DISABLE）。

3. **A7/5A 握手格式**
   - 官方 `i.y` 的 `2BA7` 是短帧 `{2B,A7,01,01,mode}`，且主要响应查询；当前仍主动发 `2B5A` 与带 OS TLV 的 16 格式 `2BA7`，属于旧版智慧音频/ODM 兼容策略。

4. **`2B59 abnormal (order==-1)` 处理**
   - 官方 `K0(workMac)` 只在首次异常时注销监听并向耳机发 `2B58 00`，不直接写 identity、不关闭 SPP。
   - 当前 HID hook 直接写 identity 后继续等后续帧自动恢复；MBB 路径仍 `stopTrackingInternal(true)` 关闭 SPP。三条链路仍不完全一致，且 MBB 关闭 SPP 可能导致重连抖动。

5. **SPP 会话启动时不解析 `2B25` 佩戴**
   - 官方 `J0` 在启动 Follow 前要求 `U0==1` 且双耳佩戴；当前 bridge 仅在收到 `2B25` 时更新 wear，MBB 不解析 `2B25`。若耳机未主动上报，单耳启动播放仍可能直接 Follow。

6. **HVS wrapper 参数更新频率**
   - 官方 wrapper 每块调用 `AudioHvsSetPara`；当前仅在 room 加载/切换时调用。这是与头部追踪 quaternion 无直接关系的性能取舍，暂不改。

## 构建验证（极昼D）

- 命令：离线 `:codec-l2hc:testDebugUnitTest :app:assembleDebug --offline`
- 结果：`BUILD SUCCESSFUL in 21s`，单测通过，APK 已重新生成于 `app/build/outputs/apk/debug/app-debug.apk`。