# HVS 代码质量收尾方案（space 分支，极昼D）

日期：2026-12-24
状态：**HVS-Q1 主架构与 HvsSppRouter/单测已完成（2026-12-25），剩余 SSC 回归验收；Q2~Q5 未实施**
目标：收掉 2026-12-24 复核发现的三个结构性问题，不改变 HVS 听感、头追、低延迟、SSC/AAC-ELD 隔离的现有行为。
前置基线：当前工作区；`:codec-l2hc:testDebugUnitTest` 通过。


## 0. 实施进度（2026-12-24）

- HVS-Q1 已落地：`HuaweiSmartAudioBridge` 删除本地 `HvsImuPolicy`、Follow/Stop/recenter/重试/同步状态，只保留 UI hooks、SPP 无状态拆帧与收发代理（`ACTION_SPP_TX/RX/TX_RESULT`，带 `epoch + txId`）。
- 蓝牙进程 `L2hcMbbSpatial` 持有唯一 `HvsImuPolicy`，直连与代理共用同一套帧解析/Follow/recenter/重试逻辑；代理模式 recenter 延后到 Follow 写入回执成功之后；`2B A7` 查询回复也统一由蓝牙进程发出。
- `HvsController` 接收器改为转发代理帧/回执并传递 `spp_epoch`。
- 已通过 `:codec-l2hc:testDebugUnitTest :app:assembleDebug`；未做真机与 SSC 回归（无设备）。
- 2026-12-25：已拆出 `HvsSppRouter`（owner 心跳超时、SPP ready、epoch/txId/回执、握手代次），`L2hcMbbSpatial` 的代理状态全部迁移；`HvsSppRouterTest` 4 个用例通过。`HvsImuController` 拆分与 `HuaweiSmartAudioBridge` 文件拆分留待 HVS-Q2。
## 1. 问题与边界

### 1.1 双进程状态所有权不唯一

现状：

- 蓝牙进程：`HvsController` + `L2hcMbbSpatial`（持有 `HvsImuPolicy`）负责 Follow/Stop/recenter/重试、播放监测、MBB SPP。
- SmartAudio 进程：`HuaweiSmartAudioBridge`（也持有 `HvsImuPolicy`）在它持有 SPP 时再跑一套 Follow/Stop/recenter/重试。
- 两边靠 `ACTION_STATE`、`ACTION_HVS_STREAM`、`ACTION_HVS_RECENTER`、`ACTION_IMU`、`ACTION_HIECHO_SCENE`、`ACTION_SPP_HEARTBEAT` 同步。

规则虽然已经统一到 `HvsImuPolicy`，但“谁做决策、谁发帧、谁超时重试”仍有两份实现。`HuaweiSmartAudioBridge` 1929 行、`L2hcMbbSpatial` 1048 行，后续加功能很容易再次分叉。

### 1.2 类职责过重

- `HuaweiSmartAudioBridge`：UI DexKit hook、卡片注入、SPP 代理、状态机、通知、SharedPreferences 混在一起。
- `L2hcMbbSpatial`：SPP socket/reader、track 线程、播放轮询、Follow 重试、目标选择混在一起。

### 1.3 native 房间切换的文件 I/O 在 `g_lock` 内

`hvs_stage.cpp` 的 `g_lock` 同时保护：

- `process_24bit()` 的音频块处理；
- `set_room()` → `ensure_room_locked()` → 读取 `room_XX.bin` + `g_set_para()`；
- `recenter()` → `reinit_algorithm_locked()` + `ensure_room_locked()`。

首次启用已经在控制线程预加载，但**播放中切房间/切声场**仍会在音频锁内读文件并下发参数，存在阻塞音频线程的风险。

### 非目标

- 不改 HVS 算法、四元数映射、room 映射、2B58/2B59/2B5A/2BA7/B4 协议内容。
- 不改 Hiecho scene 17/0/21 语义。
- 不改 SSC/AAC-ELD 的 codec 注册与编码路径。
- 不做运行时双路径开关；每个阶段独立提交、可单独 revert。
- 不处理“未知产品名”的设备识别扩展；此项另列 P2。

## 2. 目标架构

### 2.1 唯一状态源：蓝牙进程

`HvsController`（可拆出 `HvsImuController`）是唯一 HVS 状态与决策源，持有：

- 配置：`enabled/mode/userRoom/room/wear/target/connected/fault`
- 会话：`streamActive`、`followPending/stopPending/imuMode/retryCount/unbounded/lastStopAt`
- 输出：期望的 Follow/Stop/recenter、Hiecho scene、独立空间音频 off
- 定时器：3.2s ACK 超时、3 次上限、result==2 无限重试、600ms 停止去抖、1900ms 恢复判定

只有它能调用 `L2hcNative.nativeHvsRecenter()`、决定何时发送 2B58，并选择用哪个 SPP 通道。

### 2.2 SmartAudio 进程降级为 UI + 传输代理

`HuaweiSmartAudioBridge` 最终只保留：

- UI hook / 卡片状态注入；
- 用户操作转成既有意图广播（`ACTION_SPATIAL_SET`、`ACTION_ROOM_SET`、`ACTION_QUALITY_SET`）；
- SPP 代理：上报心跳、代发蓝牙进程要求的原始 MBB 帧、把收到的完整 MBB 帧原样/拆帧后回传蓝牙进程；
- 故障通知（可再拆出 `HvsSmartAudioNotifications`）；
- 删除本进程的 `HvsImuPolicy`、Follow/Stop 决策、IMU 重试定时器、`ACTION_HVS_RECENTER` 触发逻辑。

SmartAudio 只做**无状态拆帧**（复用 `L2hcMbbProtocol` 的纯帧边界逻辑），不解释 ACK/2B59/2B25 业务语义。

### 2.3 传输路由

蓝牙进程新增 `HvsSppRouter`：

- 两个实现：
  - `MbbSppTransport`：现有 RFCOMM/MBB 直连；
  - `SmartAudioProxyTransport`：通过带 `epoch + txId + frame` 的广播委托 SmartAudio 发送，结果通过 `ACTION_SPP_TX_RESULT` 回传。
- 选路规则：SmartAudio 心跳有效且 `sppReady=true` 时优先代理；否则走 MBB。切换 owner 时：
  - `epoch++`；
  - 清空旧 pending/重试定时器；
  - 由 `HvsController` 按当前状态重新下发一次需要同步的状态（不重放旧帧）。
- RX 统一入口：代理收到的完整帧带 `epoch` 回传；`epoch` 不匹配直接丢弃。两种传输最终都进入同一个业务解析入口。
- 高频四元数：HID 2B59 继续在蓝牙进程 native 直写；SmartAudio 若经 SPP 收到四元数，仅把数据转发给蓝牙进程写 native，不参与状态决策。

### 2.4 文件拆分

状态所有权切换完成后再做纯结构拆分：

- 蓝牙进程：
  - `HvsController`：生命周期、配置、目标、scene、路由装配；
  - `HvsImuController`：播放流监测、Follow/Stop/recenter、重试，使用 `HvsImuPolicy`；
  - `HvsSppRouter`：传输选择与 epoch；
  - `HvsMbbClient`：从 `L2hcMbbSpatial` 拆出的 socket/reader/track 生命周期；
  - `HvsPlaybackMonitor`：从 `L2hcMbbSpatial` 拆出的播放活动检测。
- SmartAudio 进程：
  - `HvsSmartAudioUiHooks`：DexKit + 卡片；
  - `HvsSmartAudioSppProxy`：SPP 发送/收帧/心跳；
  - `HvsSmartAudioNotifications`：故障通知；
  - `HuaweiSmartAudioBridge`：只保留安装、上下文、receiver 和装配，目标 200–300 行。

### 2.5 native room 预缓存

在 `ensure_init_locked()` 成功加载某一组资产后，控制线程一次性把 25 个 `room_XX.bin` 全部读入内存（25 × 14,936 B ≈ 365 KiB），并保持 fail-closed：

- 任一 room 读取失败或大小不符 → 本组初始化失败，继续尝试下一组；两组都失败仍保持 disabled + fault。
- `ensure_room_locked()` / `recenter()` / `set_room()` 之后只做 memcpy 和 `g_set_para()`，不再在 `g_lock` 内读文件。
- `g_lock` 仍覆盖 `g_set_para()` 与音频处理，避免状态并发；但不再包含磁盘 I/O。

## 3. 分阶段落地

### Phase 1：IPC 与状态所有权切换（主要改动）

范围：

1. 蓝牙进程新增 `HvsSppRouter` 与两个 transport；新增/调整 `ACTION_SPP_TX`、`ACTION_SPP_TX_RESULT`、`ACTION_SPP_RX`（具体常量名实现时定）。
2. `HvsImuController` 接入 `HvsController`，蓝牙进程统一驱动 Follow/Stop/recenter/重试；保留 HID 2B59 直写 native。
3. SmartAudio 删除本地 `HvsImuPolicy` 与 Follow/Stop/recenter 决策，只保留 UI + SPP 代理 + 收帧转发。
4. 切换 owner、重连、目标变化时 epoch 递增并清理旧 pending。

验收：

- SmartAudio 持有 SPP：Follow/ACK/recenter 只由蓝牙进程触发；日志中不再出现 SmartAudio 侧 `doSendImuFollow`/`imu_follow_retry` 决策日志。
- SmartAudio 被杀/重启/让权：MBB 接手发送，头追不中断；重新接管后不重复 Follow。
- 日志确认任意一次 Follow 序列只发一帧 `2B 58 01 01 01`（重试除外），没有被两个进程各发一次。
- 2B59 HID 四元数路径时延不回归；暂停 <1900ms 保持、>=1900ms 重置原点的行为不变。
- `:codec-l2hc:testDebugUnitTest :app:assembleDebug` 通过；新增 router/epoch 单测。

### Phase 2：文件拆分（纯重构，不改行为）

**状态（2026-12-25）**：SmartAudio 侧拆分完成：`HuaweiSmartAudioBridge` 249 行（≤300），拆出 `HvsSmartAudioUiHooks`、`HvsSmartAudioSppProxy`、`HvsSmartAudioNotifications`、`HvsSmartAudioReflect`。蓝牙侧已拆出 `HvsPlaybackMonitor`、`HvsSppRouter`、`HvsMbbSession`、`HvsMbbClient`、`HvsImuController`；`L2hcMbbSpatial` 约 857 行，保留 lifecycleLock/trackLoop 作为生命周期协调器，Q2 拆分到此收口。

范围：按 §2.4 拆 `HuaweiSmartAudioBridge` 和 `L2hcMbbSpatial`；删除不再使用的字段/方法；更新 `docs/hvs-refactor-plan.md` 状态。

验收：

- Phase 1 的验收项全部重跑通过。
- `HuaweiSmartAudioBridge` 目标 ≤300 行；`L2hcMbbSpatial` 不再存在或只保留兼容门面（由 `HvsController` 装配新类）。
- 无新增 lint/编译警告；无反射签名和 hook 行为变化。

### Phase 3：native room 预缓存

**状态（2026-12-25）**：代码已落地，等待真机切 room 回归。

范围：按 §2.5 修改 `hvs_stage.cpp`，增加 25 room 缓存与初始化失败语义；去掉 `ensure_room_locked()` 中运行时文件读取。

验收：

- 静态检查：`g_lock` 内的 `ensure_room_locked()`/`set_room()` 路径无文件 I/O。
- 播放中连续切换 room 0..24 无 `out_underflow`、无 `setpara_failed`、无蓝牙进程崩溃；听感切换正常。
- 资产缺失/损坏时仍保持原 fail-closed 与故障通知。
- 内存增量约 365 KiB；启用时初始化日志仍显示 `init_ok`，切房间日志显示 `room_loaded`。

### Phase 4（P2，后续按需）

- HVS 目标设备更换：已完成受控入口 `HvsController.clearTarget()` / `reclaimTarget()`，仅 HVS 关闭时生效，debug 广播 `HVS_TARGET_CLEAR` / `HVS_TARGET_SET --es mac`；已登记目标仍锁定不抢占。
- 轮询优化评估：已评估，保留 `HvsPlaybackMonitor` 200ms 监测与 track 线程 300ms 唤醒；当前无可安全事件化的低风险路径，无实测收益前不改。

## 4. 风险与回滚

- Phase 1 风险最高：跨进程广播时序、SPP owner 切换、Follow/recenter 先后顺序。
  - 回滚方式：单独 revert Phase 1 提交；不改 native、不改协议。
  - 重点验证：Follow 后 first 2B59 前同步 recenter 的旧行为不能丢；若 SmartAudio 代理发送与本地 recenter 时序无法稳定复现旧行为，先在 BT 进程内保持 recenter 同步调用，再调代理发送顺序。
- Phase 2 纯搬迁：行为不变，失败直接 revert。
- Phase 3 仅影响 room 加载：失败 revert 到现有 `ensure_room_locked()` 读取路径。
- 全程不触碰 SSC/AAC-ELD 代码；静态核对 `codec-ssc`、`codec-aeld`、`core` 无 diff。
