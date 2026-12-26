# space 分支 HVS 重构计划（极昼D）

> 范围：`<workspace>/CodecInjector` 的 `space` 分支相对 `main` 的全部改动（29 files, +7105 / -19）。
> 目标：清理排障期遗留代码，按职责整合分散实现，尽量贴近上游 `SscFeature` / `BudsSettingsBridge` 的组织方式，同时消除 HVS 对蓝牙主线程、音频线程和 SmartAudio 进程的额外开销。
> 本文件只描述计划，不改变当前已真机验证的行为。
>
> 进度（2026-12-24）：
> - Phase 1 已完成并提交（`b8914a9`）：清理 BLE/UUID 探针、A7 覆盖与 native stream 回调死链。
> - Phase 2/3 已完成并提交：按上游 `SscFeature` 同包拆类的做法，在 `io.github.wxxsfxyzm.codecinjector.l2hc` 同包新增 `HvsTargets` / `HvsRateGuard` / `HvsLinkGuard` / `HvsController` / `HvsDebugReceiver`，`L2hcFeature` 只保留薄接入点；共享协议切包与 SmartAudio 状态机统一留给 Phase 4。
> - Phase 4 部分完成（状态机统一第一步）：新增纯 Java `HvsImuPolicy`，统一 `L2hcMbbSpatial` 与 `HuaweiSmartAudioBridge` 的 HVS 流启停/600ms 去抖/1900ms recenter/2B58 ACK 确认/result==2 无限重试/3.2s 最多 3 次重试/异常与断连重置规则；两边删除重复状态字段和分散分支，改为调用同一策略类。`HvsImuPolicyTest` 覆盖核心转移。
> - Phase 5 部分完成：HVS 关闭时停止 200ms 播放监测轮询；native `g_enabled` 原子无锁快路径、四元数独立锁、控制线程预加载房间、移除音频路径逐样本诊断。
> - 无 SSC 真机，SSC 隔离仅做静态核对；Phase 4 剩余（SmartAudio 只保留 UI/SPP 代理、蓝牙进程唯一状态源、文件拆分与共享帧读取器）、Phase 5 其余项与 Phase 6 待续。

## 1. 复盘结论

### 1.1 当前代码分布

| 文件 | 行数/增量 | 现状问题 |
|---|---:|---|
| `L2hcFeature.java` | 1863 行（+1144） | 原有 L2HC 逻辑与 HVS 状态、Prefs、HID 守卫、A2DP 修复、48k 限速、SmartAudio 广播、17 个调试广播全部混在一个类；HVS 字段和 helper 分散在核心 codec 逻辑前后 |
| `HuaweiSmartAudioBridge.java` | 1920 行 | 一个类同时承担 UI DexKit hook、质量卡片/空间卡片注入、SPP 代理、MBB 状态机、IMU Follow/ACK 重试、场景同步、Prefs 和 IPC；与蓝牙进程重复维护一套 HVS 状态 |
| `L2hcMbbSpatial.java` | 1144 行 | 蓝牙进程 MBB 客户端 + SPP 会话 + 播放起停轮询 + 独立空间音频探测 + UUID 探测 + 调试 probe + SmartAudio 让权；与 SmartAudio 桥接重复帧解析、IMU 重试、recenter 和场景逻辑 |
| `HvsBleProbe.java` | 496 行 | 已证伪的 BLE GATT/iConnect 探针，仅 `HVS_BLE_PROBE` 调试广播使用 |
| `L2hcMbbProtocol.java` | 342 行 | 纯协议编解码，适合作为共享基础类；但含裸 2B59/iConnect 兼容和 B4 调试 helper |
| `HvsRoomMapper.java` | 183 行 | 纯映射表，基本可保留，建议移入 HVS 子包 |
| `hvs_stage.cpp` | 636 行 | HVS 1.5 薄封装；存在音频线程内文件 I/O/初始化、热路径锁竞争、生产路径诊断计算 |
| `hvs_hid_hook.cpp` | 128 行 | HID 2B59 旁路观察，结构简单；`hvs::enabled()` 会取与音频线程相同的 mutex |
| `hvs_jni_bridge.h` / `jni_l2hc.cpp` | +115 行 | 保留了 native→Java 的 stream 回调，但 Java 侧 `onNativeHvsEncoderState` 只打日志，实际未参与状态机 |
| `decomp_out.c`、`push-hvs-assets.ps1` | 仓库根目录 | 排障临时文件/个人脚本被提交，需清理或移出主源码树 |

### 1.2 核心架构问题

1. **两套 HVS 状态机**：蓝牙进程 `L2hcFeature` + `L2hcMbbSpatial` 维护 `hvsEnabled/hvsMode/hvsStreamActive/hvsImuMode/recenter/retry/scene`；SmartAudio 进程 `HuaweiSmartAudioBridge` 又维护 `spatialMode/hvsStreamActive/hvsImuMode/imuFollowPending/imuRetry*/hiechoScene/pendingIndependentOff`。两边逻辑已经多次分叉，需要靠广播互相纠正（`ACTION_STATE`、`ACTION_HVS_STREAM`、`ACTION_HVS_RECENTER`、`ACTION_HIECHO_SCENE`、`ACTION_IMU`）。
2. **同一套协议实现两遍**：`L2hcMbbSpatial.Session.frameEnd/splitFrames` 与 `HuaweiSmartAudioBridge.onSppRawData/splitMbbFramesLocked` 都在做 5A 帧切包、裸 2B59 兼容、缓冲拼接；OS 版本解析也有 `resolvedOsVersion()`（BT 进程）和 `resolveHarmonyVersion()`（SmartAudio 进程）两份，默认值甚至不同（0.0 vs 6.0）。
3. **调试代码混入生产路径**：`HvsBleProbe`、`HVS_UUID_PROBE`（约 200 行含 A5 包装）、`HVS_QUAT`、`HVS_TRACKING_ON/OFF`、`HVS_RECONNECT_TEST`、`HVS_A7_VERSION`、`INDHVS_QUERY_*`、`Settings.Global` 的 `codecinjector_hvs_os` 覆盖，以及 `HvsMbbSpatial` 的 `probe/probeExecutor/statusLine/explicitTracking/includeOsVersionTlv` 配置。部分受 `Manifest.permission.DUMP` 保护，但常驻注册和分支仍增加维护成本。
4. **性能热点**：
   - `L2hcMbbSpatial.startPlaybackActivityWatch()` 在蓝牙进程主 Handler 上每 200ms 轮询一次，永不停止，并每 tick 调用 JNI `nativeMsSinceLastFrame()`；HVS 关闭、只连非 L2HC 设备时也照跑。
   - `HuaweiSmartAudioBridge.startSppHeartbeat()` 在 SmartAudio 进程主线程每 1s 执行：发广播心跳、调用 `maybeRetrySpp()` 反射重连、`scheduleSppSync()` 提交 executor、`maybeRetryHvsImu()`；进程存活期间一直运行。`maybeRetrySpp()` 在 SPP 未就绪时每 1.5~4s 反射调用连接。
   - `hvs_stage.cpp` 的 `process_24bit()` 每帧（100Hz）获取全局 `g_lock`；即使 HVS 关闭也会先取锁再判断，`hvs::enabled()` 在 36Hz HID 回调和 100Hz 音频路径里都取同一把锁；`set_quaternion()` 也取同一把锁，与 DSP `g_apply` 竞争。
   - `process_24bit()` 内 `ensure_init_locked()` / `ensure_room_locked()` 首次会做 `dlopen`、读取 `hrtfConfig.bin/reverbConfig.bin/room_XX.bin`、`malloc` 和 `SetPara`，这些文件 I/O 发生在音频线程回调里；切换房间后的 `SetPara` 也在音频线程首次 `process_24bit()` 才触发。
   - `process_24bit()` 对每个样本做 4 次 `double fabs` 峰值/接近削波诊断，只在 200 块后偶尔打印，属于生产路径无收益 CPU 开销。
   - `L2hcMbbSpatial.openSession()` 每次重连按候选列表尝试 8 个 UUID × secure/insecure 两轮，并在失败间 `sleep(150ms)`；文档已证明 FreeClip 2 MBB 走 SPP 1101，FD9A/FDEE/FED0/FEA0/HUAWEI_ENG/OBEX 等是排障残留。
   - 蓝牙进程 `L2hcFeature` 的调试 receiver 常驻监听 17 个 action；SmartAudio 进程 `x5` hook 每次调用都打印日志并 post UI 刷新；`scheduleInlineQualityEnsure()` 在 `j5/z1` 回调里重复投递 0/300/900ms 多次任务。
5. **上游风格偏差**：上游 `SscFeature` 只做 feature 编排（~300 行），具体逻辑拆在 `BudsSettingsBridge`、`BudsController` 等小类里，注释简洁英文/Javadoc；当前 L2HC 侧把 HVS 全部塞进 `L2hcFeature`，`HuaweiSmartAudioBridge` 又把 UI hook、协议、传输和状态机塞在 1920 行里，且部分“跨版本符号解析”仍写死混淆名（`j5/z1/m/h3/X1/bc.a`）或按签名宽泛 hook `SmartHdView` 所有 `void(int)`/`void(int,boolean,int)` 方法。

## 2. 目标结构

按上游按关注点拆类的方式，在 `io.github.wxxsfxyzm.codecinjector.l2hc.hvs` 子包中组织 HVS；`L2hcFeature` 只保留原 L2HC codec 逻辑加极薄的 HVS 接入点。

```text
l2hc/
  L2hcFeature.java                 # 保持上游 L2HC 职责，HVS 接入 < 40 行
  L2hcNative.java                  # 仅 L2HC 自身 native 接口
  hvs/
    HvsNative.java                 # HVS native JNI（从 L2hcNative 迁出）
    HvsProtocol.java               # 纯协议（由 L2hcMbbProtocol 改名/收敛）
    HvsMbbFrameReader.java         # 共享 5A 帧切包/缓冲，仅供蓝牙和 SmartAudio 复用
    HvsRoomMapper.java             # 现有映射表
    HvsSettings.java               # HVS 持久化状态：enabled/mode/userRoom/wear/manual/target
    HvsTargets.java                # MAC 规范化、候选设备判断、目标设备解析
    HvsController.java             # 蓝牙进程唯一 HVS 状态源：apply/room/target/scene/stream
    HvsRateGuard.java              # 48k 强制与恢复，复用 L2HC rate API
    HvsLinkGuard.java              # HID guard + AAC→L2HC 干净重连修复 + autoSelect 接入
    HvsImuPolicy.java              # 纯状态：follow/recenter/暂停去抖/ACK 重试，可单测
    HvsMbbClient.java              # 蓝牙进程 SPP 长连接传输（无业务状态决策）
    HvsPlaybackMonitor.java        # 播放起停检测（只在 HVS 需要时运行）
    HvsDebugReceiver.java          # 仅 debug 构建/开关启用的调试广播与探针
    HvsSmartAudioBridge.java       # SmartAudio 入口：context/prefs/IPC 状态同步
    HvsSmartAudioUiHooks.java      # DexKit 符号定位 + 质量卡片/空间卡片 UI hook
    HvsSmartAudioSppProxy.java     # SmartAudio 进程 SPP 传输代理（只收发帧/转发事件）
```

### 2.1 状态所有权（关键决策）

**蓝牙进程的 `HvsController` 作为唯一状态源**：
- 持有 enabled/mode/userRoom/wear/manual/roomIndex/targetAddr/targetConnected/scene/imuPolicy 状态与 Prefs。
- `L2hcMbbSpatial` 保留为「SmartAudio 不在时的 SPP 备选客户端」；`HvsSmartAudioSppProxy` 只是「SmartAudio 在时的 SPP 字节通道」。
- SmartAudio 进程只保留 UI 需要的轻量缓存（选中态/文案），用户改模式/声场/质量优先时发送意图给蓝牙进程；蓝牙进程决定 A7/2B58/B4/Hiecho scene 等协议动作，再通过广播把待发帧交给当前 SPP 持有者（SmartAudio proxy 或蓝牙 `HvsMbbClient`）发送。
- 低频控制事件（2B58 ACK、2B25 佩戴、A7 查询）由当前 SPP 持有者转发回蓝牙进程；2B59 IMU 正常走 HID native hook，不经过广播（需先用真机日志确认 SmartAudio SPP 是否还会收到 2B59；若确认没有，可删除 `ACTION_IMU` 36Hz 转发路径）。

这样可以删除 SmartAudio 进程里重复的 `hvsImuMode/imuFollowPending/imuRetry*/hiechoScene/pendingIndependentOff/syncSppMbbState/handleWearState` 逻辑，所有 recenter、暂停 <1900ms 保持、去抖 600ms、ACK 3.2s×3、scene 17/0、独立空间音频 B4 off 都只有一份实现。

### 2.2 L2hcFeature 的最终接入点

`L2hcFeature` 只在以下位置保留 HVS 调用：
- `onPackage()`：`HvsSmartAudioBridge.install(...)`。
- `onBluetooth()`：`HvsController.install(host, prefs)`、`HvsLinkGuard.install(host)`（内部注册 HID guard、connection listener、SmartAudio/调试 receiver）。
- `vetoDebugCodecSelect()`：`return HvsController.isCodecLocked(...)`。
- `registerAutoSelect()`：`if (HvsLinkGuard.tryRepairToL2hc(...)) return;`。
- `registerQuality()` codec 回调：`HvsController.onL2hcCurrent(device)` 与 `if (HvsRateGuard.shouldHold48k(device)) ...`，具体 48k 纠偏/恢复逻辑放 `HvsRateGuard`，复用 `savedRateHz()` / `setRatePreference()`。

`L2hcFeature` 目标行数回到 ~750 行（`main` 约 729 行 + 少量接入），不再含 HVS 字段、Prefs key、MAC helper、HID hook、房间映射和场景发送。

## 3. 清理清单（无功能变化项）

### 3.1 直接删除/移出仓库

| 项目 | 处理 | 依据 |
|---|---|---|
| `HvsBleProbe.java` 全部 | 删除 | 文档已确认 BLE GATT/FDEE 非数据通道，仅调试探测 |
| `HVS_BLE_PROBE` receiver 分支 | 删除 | 同上 |
| `HVS_UUID_PROBE` 分支、`a5Wrap`、`parseHexBytes` | 删除（或移到独立 debug 文件） | 仅离线探测 UUID/A5 格式，正常链路只走 SPP 1101 |
| `decomp_out.c` | 删除 | 反编译临时产物误提交 |
| `push-hvs-assets.ps1` | 移到 `tools/` 或删除 | 个人部署脚本，不应放仓库根目录；资产推送方式写入 docs |
| `/data/local/tmp/libaudio_hvs_1_5.so`、`/data/local/tmp/hvs` 路径 | 生产加载移除，仅 debug 构建可选 | 临时加载路径，正式应走 `/data/misc/bluetooth` 及规范目录 |
| `sibling_dir()` | 与 `sibling_path()` 合并 | 重复实现 |
| `HVS_QUAT` / `HVS_TRACKING_ON` / `HVS_TRACKING_OFF` / `HVS_RECONNECT_TEST` / `HVS_A7_VERSION` | 移到 `HvsDebugReceiver`，仅 debug 开关启用 | 调试入口，不应常驻生产 receiver |
| `HVS_MBB_STATUS` / `INDHVS_QUERY_*` / `INDHVS_SET_ROOM` | 移到 debug 文件；保留 `independentSetMode(0)` 生产 helper | 仅排障/离线探测；`setMode(0)` 仍由 `requestIndependentOff` 使用 |
| `Settings.Global codecinjector_hvs_os`、`osMajorOverride/osMinorOverride`、`setA7Config` | 删除 | 已确认 16.0.11.331 默认带 OS TLV；测试覆盖入口不需要常驻 |
| `L2hcMbbSpatial.probe()` / `probeExecutor` / `setExplicitTracking()` / `statusLine()` | 删除或移到 debug 类 | 仅在调试广播/状态查询使用；显式跟踪已被 HVS follow 路径替代 |
| `notify_hvs_stream_state` / `g_hvs_vm` / `onNativeHvsStreamState` / `onNativeHvsEncoderState` | 删除整条 native→Java 回调链 | Java 回调只打日志，实际状态机由 `HvsPlaybackMonitor` 判断，属死代码 |
| `L2hcMbbProtocol` 中未使用的 B4 查询、raw IMU 兼容 | 先以日志确认无 SmartAudio SPP 裸 2B59 后删除；若仍需要则抽成唯一共享 reader | 目前两处重复解析裸 2B59；正常 2B59 已由 HID hook 接收 |
| 死 UUID 候选（FD9A/FDEE/FED0/FEA0/HUAWEI_ENG/OBEX/BR_INSECURE/`PROFILE_UUIDS`） | 收敛为 SPP `00001101-...`，保留一个可由 SDP 结果补充的列表 | 多 UUID 串行连接会拖慢重连并产生无意义 RFCOMM 尝试 |
| `L2hcFeature` 中未使用的 imports/常量/临时注释 | 随拆分清理 | 包括 `Manifest`、`BluetoothClass` 等仅用于迁移部分的引用 |

### 3.2 保留但 debug 隔离

- `HVS_MBB_STATUS` 和 `HVS_ON/OFF/MODE/ROOM/WEAR` 可保留为 debug-only 操作（用 `BuildConfig.DEBUG` 或模块内 `HVS_DEBUG_ACTIONS=false` 编译期开关控制）；生产构建只注册 SmartAudio 所需的 `ACTION_QUERY/QUALITY_SET/SPATIAL_SET/ROOM_SET/SPP_HEARTBEAT/HVS_STREAM/HVS_RECENTER/HIECHO_SCENE`。
- 调试 receiver 继续要求 `Manifest.permission.DUMP`，并移出 `L2hcFeature` 到 `HvsDebugReceiver`，避免主类被 300 行广播分支撑大。
- `HVS_A7_VERSION` 如果后续还需要对比 15/16 格式，放 debug 文件即可，但 `HvsProtocol.spatialStatusSync` 的 `includeOsVersion` 保持可参数化（便于单测）。

## 4. 性能优化清单（按收益/风险排序）

| 优先级 | 位置 | 现状开销 | 优化方案 | 预期效果 |
|---|---|---|---|---|
| P0 | `L2hcMbbSpatial.startPlaybackActivityWatch` | 主 Handler 每 200ms 跑一次，永远运行；每次跨 JNI | 改为 `HvsPlaybackMonitor`：仅在 `hvsEnabled && hvsMode==1 && 目标设备在线` 时启动；HVS 关闭/切固定/断开/被 SmartAudio 接管时移除 callback；活跃播放 200ms、刚停 500ms 宽限、空闲停止；或由 native 帧时间戳在 Java 端按 200→500→1000ms 退避 | HVS 关闭/固定模式时蓝牙主线程 0 定时唤醒与 0 JNI 调用；跟随播放时仍保持原延迟 |
| P0 | `HuaweiSmartAudioBridge.startSppHeartbeat` + `maybeRetrySpp` | 1Hz 主线程广播+executor 提交+反射重连；SPP 断开时 1.5~4s 反复重试 | 心跳降到 3s（BT 侧 owner 超时 9~10s，或保留 6s 超时但心跳 2s）；`scheduleSppSync` 先在调用线程比较状态签名，未变化不提交 executor；SPP 重试指数退避 2→4→8→15s，且仅在 SmartAudio 看到已连接/曾连过华为设备或用户打开空间页面时启用；HVS 关闭且无待同步状态时不发 SPP 业务帧 | 减少 SmartAudio 进程常驻唤醒、广播和反射调用；无设备时不再每 1.5s 尝试 SPP |
| P0 | `hvs_stage.cpp` 热路径锁 | `process_24bit` 每 100Hz 取 `g_lock`；HID 36Hz `enabled()` 取同锁；`set_quaternion` 36Hz 取同锁，可能被 DSP Apply 阻塞 | `g_enabled` 改 `std::atomic<bool>`，`process_24bit` 和 HID hook 先无锁快速判断；四元数用独立轻量锁或原子 float/seqlock，音频线程只在块开始拷贝一次；DSP Apply 期间不再与 HID/set_quaternion 竞争 | 关闭 HVS 时音频路径零锁；开启时降低 HID→音频 jitter 和潜在掉帧 |
| P0 | `hvs_stage.cpp` 懒加载 | `dlopen`/读 HRTF/reverb/room 文件/`malloc`/`SetPara` 首次发生在 `process_24bit` 音频线程；切房间后首次也在音频线程 | `set_enabled()` 在控制线程完成 `ensure_init_locked()`；`set_room()` 在控制线程预加载目标 room（可在锁内完成文件 I/O + SetPara）；`process_24bit` 只做 `g_apply`，未 ready 直接返回 false 透传；房间切换可保留双缓冲 config | 消除开 HVS/切房间时的音频线程阻塞和潜在 xrun |
| P0 | `hvs_stage.cpp` 诊断循环 | 每样本 4 次 `double fabs` 和阈值比较，仅 200 块汇总打印一次 | 生产路径删除 `g_diag_peak_*`/`g_diag_near_*` 统计；如需 debug，用 `#if HVS_DEBUG_DIAG` 编译开关并降频；同时把 `HvsApplyArg` 的零初始化和 meta 循环改为预置模板只更新 quat | 降低每帧 DSP 外围 CPU，保持输出位精确不变 |
| P1 | `L2hcMbbSpatial.openSession` | 8 个 UUID 串行 secure/insecure 尝试，失败 sleep 150ms，每次重连都可能跑满 | 默认只尝试 SPP 1101；SDP 返回的非 profile UUID 仅在 debug 启用；成功后缓存 UUID；失败直接重试主通道 | 重连启动从秒级尝试降为单次连接，减少 RFCOMM 资源占用 |
| P1 | `L2hcMbbSpatial.trackLoop` | SmartAudio 占用期间每 300ms 唤醒循环 | 改为等待条件/1s 慢轮询；或 SmartAudio owner 生效时停止 track 线程，owner 超时后再启动 | 减少常驻线程唤醒；切换 owner 仍保持 6~10s 级恢复 |
| P1 | `HuaweiSmartAudioBridge` UI hooks | `x5` 每次调用打日志并 post `refreshSpatialWidget`；`j5/z1` 重复 0/300/900ms 任务；宽泛 hook SmartHdView 所有 `void(int)`/`void(int,boolean,int)` 方法 | 日志降为 debug；刷新按 `(mode, room)` 状态去重；`scheduleInlineQualityEnsure` 用 pending 标记合并；状态 hook 改为 DexKit 字符串/签名精确匹配，减少无关方法 hook | 降低 SmartAudio UI 主线程重复布局/刷新和日志开销；减少 hook 误中 |
| P1 | `ACTION_IMU` 广播（待验证） | 若 SmartAudio SPP 收到 2B59，则每帧 4 个 float extra 广播给蓝牙进程（36Hz） | 用真机日志确认 SmartAudio 是否收到 `CMD_IMU_DATA`；若 2B59 只走 HID（当前证据如此），删除 SmartAudio 的 IMU 广播路径；若偶发走 SPP，按包聚合或仅在 HID 无上报时转发 | 避免潜在 36Hz 跨进程广播；减少重复设置四元数 |
| P2 | `HvsProtocol.hex` / `describeFrame` / 日志 | `String.format` 每字节拼接，部分日志在正常路径高频调用 | 日志用 debug 开关/懒求值；hex 改 `StringBuilder` 查表或直接 `%02X` 批量格式；保留真机排障需要的低频日志 | 降低日志字符串分配和 logcat 压力，不影响功能 |
| P2 | `L2hcMbbSpatial.Session` / `SmartAudioBridge.sppRxBuf` | 每次读/拼接都 `new byte[]` + 两次 `System.arraycopy` | 用共享 `HvsMbbFrameReader`（滑动缓冲/ByteArrayOutputStream），两进程共用单测 | 减少控制帧解析分配和代码重复 |
| P2 | `L2hcFeature` 调试 receiver | 17 个 action 常驻过滤器 | 按 3.2 拆分 debug-only receiver；生产构建只注册 SmartAudio 所需 action | 减少广播分发面和代码体积 |

## 5. 分阶段执行计划

每个阶段都可独立编译、独立提交、真机回归；不把清理和架构迁移混在一个大提交里。

### Phase 0：基线与防回归（不改行为）

- 确认当前 `space` 工作区干净，保存当前 `app-debug.apk` 作为回退基线。
- 在 `docs/hvs-port.md` 固化本次真机验证矩阵记录；新增：
  - `L2hcMbbProtocolTest` 扩展现有测试：5A 帧构造、CRC、TLV、2B25/2B59/2B58/A7 解析、裸帧兼容（若保留）。
  - `HvsRoomMapper` 单测：4 种用户声场 × 5 种佩戴分组 → 0..24 索引。
- 建一个离线/dev 检查清单（`logcat` 关键字、`dumpsys` 状态、HVS 关闭/固定/跟随/暂停/重启/双连接场景）。

### Phase 1：删除死代码与排障残留（低风险）

- 删除 `HvsBleProbe.java`、`HVS_BLE_PROBE`、`HVS_UUID_PROBE`、`a5Wrap`、`parseHexBytes`、`decomp_out.c`；`push-hvs-assets.ps1` 移出或删除。
- 移除 native stream 回调链；移除 `Settings.Global` A7 override、`setA7Config`、`probe/probeExecutor/explicitTracking/statusLine`。
- 将调试广播迁到 `HvsDebugReceiver`（用编译期开关/`BuildConfig.DEBUG` 隔离）；生产 receiver 只留 SmartAudio 协议 action。
- 收敛 UUID 列表到 SPP 1101；移除 `/data/local/tmp` 加载路径和重复 `sibling_dir`。
- 验证：编译 + 单测 + 短真机回归（HVS 跟随、固定、暂停/恢复、重启蓝牙）。

### Phase 2：抽出纯类与共享协议（低风险、不改行为）

- 新建 `l2hc.hvs` 包；迁入 `HvsRoomMapper`、`HvsProtocol`（由 `L2hcMbbProtocol` 改名，保留必要静态方法）、`HvsMbbFrameReader`、`HvsSettings`、`HvsTargets`、`HvsOsVersion`。
- 将 `L2hcFeature` 的 `normalizeAddr`/`macToRawAddress`/`safeDeviceName`/候选判断/目标解析移入 `HvsTargets`/`HvsProtocol`；将 native 方法迁到 `HvsNative`。
- 将蓝牙进程和 SmartAudio 进程的帧切包统一为 `HvsMbbFrameReader`；将 OS 版本解析统一为一份；删除重复实现。
- 验证：单测覆盖纯类；编译通过；真机行为不变。

### Phase 3：拆分蓝牙进程 L2hcFeature（中风险）

- 新建 `HvsController`：接管 `hvsEnabled/hvsMode/hvsRoom/hvsUserRoom/hvsWearMode/hvsWearManual/hvsTargetAddr/hvsTargetConnected`、Prefs 恢复/持久化、`applySmartSpatial`、`applyHvsRoom`、`applySmartAudioRoom`、`setHvsWearMode`、`sendHiechoScene`、SmartAudio receiver 和连接监听。
- 新建 `HvsLinkGuard`：接管 `registerHvsHidGuard` 和 `registerAutoSelect` 里的 HVS 修复分支（提供 `tryRepairToL2hc` 返回是否已发起修复）；保留 `registerQuality` 的 HVS 48k 分支调用 `HvsRateGuard.shouldHold48k`。
- 新建 `HvsRateGuard`：封装 `saveRateBeforeHvs/enforceHvsRate/restoreRateAfterHvs`，通过接口/静态方法复用 `L2hcFeature` 原有 `savedRateHz/setRatePreference/sampleRateBit`，不改变 rate 持久化语义。
- `L2hcFeature` 只留 §2.2 的薄接入点；目标回到 ~750 行。
- 验证：重点跑 HVS + L2HC 率切换、HVS 开关/模式/声场、AAC→L2HC 修复、重启蓝牙；同时跑单连 SSC 与 L2HC+SSC 双连接确认无回归。

### Phase 4：拆分 MBB/SmartAudio 并统一状态源（中高风险，建议单独分支/提交窗口）

- 拆分 `HuaweiSmartAudioBridge` 为：
  - `HvsSmartAudioBridge`：安装入口、context/prefs、广播 receiver、状态查询。
  - `HvsSmartAudioUiHooks`：DexKit 符号表 + 质量优先卡片 + 空间卡片 hook。
  - `HvsSmartAudioSppProxy`：SPP 状态监听、发送代理、收到帧转发给蓝牙进程。
- 拆分 `L2hcMbbSpatial` 为 `HvsMbbClient`（只负责 SPP socket/reader/write/track 生命周期与目标连接）和 `HvsPlaybackMonitor`（播放起停判定）；删除重复的 follow/recenter/retry 状态实现。
- 按 §2.1 让蓝牙进程 `HvsController` + `HvsImuPolicy` 成为唯一状态机；SmartAudio 仅作为 UI + SPP 传输层；如果一次切换风险过高，可先落地共享 `HvsImuPolicy` 类让两边调用同一策略，再在下一提交去掉 SmartAudio 副本。
- 验证矩阵额外加入：SmartAudio 存活/杀掉/重开、SPP 抢占与让权、双耳佩戴切换、2B58 ACK 重试、scene 17/0/21、B4 独立空间音频 off、蓝牙重启后 SPP 恢复。

### Phase 5：性能优化（低到中风险）

按 §4 顺序落地：
1. `HvsPlaybackMonitor` 按需启动/停止；
2. SmartAudio heartbeat/SPP 重试退避与 executor 去抖；
3. native 原子 fast-path + quaternion 解耦；
4. native 控制线程预加载/初始化 + 移除音频线程诊断；
5. UUID 收敛、trackLoop owner 等待、日志与 UI hook 优化。
- 验证：除功能矩阵外，记录 HVS 关闭/固定/跟随的 `dumpsys cpuinfo`、主线程定时任务数量（可通过临时计数日志确认不会常驻）、native 无 `out_underflow`/xrun、听感与低延迟表现与基线一致。

### Phase 6：上游风格收敛与文档收尾

- 统一新文件头部 `// 作者：极昼D`，Javadoc/注释尽量简洁英文或短中文，历史排障过程保留在 `docs/hvs-port.md` 而不是每条注释里。
- `HvsSmartAudioUiHooks` 全部改为 DexKit 字符串/签名 matcher（保留反射 fallback 时放统一 `Symbols` 表），去除写死混淆名 `j5/z1/m/h3` 和 `bc.a`。
- 对齐构建：`build-g.sh` 的 JDK 选择如只是本机路径差异，改成优先 JDK25、回退 JDK21 或从环境变量读取，避免污染上游脚本。
- 清理临时测试脚本、未使用 imports、过期常量；更新 `docs/hvs-port.md` 的架构小节和 `docs/smart-audio-port.md` 的职责边界。
- 最终完整回归并打 tag/提交。

## 6. 验收清单

- **功能**：HVS off / fixed(2) / follow(1) 正常；2B58 Follow ACK、2B59 HID 四元数、recenter、暂停 <1900ms 保持、>=1900ms 重置、600ms 停止去抖、2B25 双耳/单耳逻辑与官方一致；Hiecho scene 17/0 与低延迟模式正常；A7 带 OS 版本、房间 0..24 映射正确；B4 independent off 在开启/调模式/调声场时发送。
- **跨设备隔离**：HVS 状态开启但只连 SSC/AAC-ELD 时，无 HID 拦截、无 A2DP 修复断连、无发往非目标的 Hiecho scene、无 MBB SPP/RFCOMM、无 48k 强制；L2HC + SSC 双连接切换 active 时，SSC/ALED 播放和协商不受影响。
- **进程联动**：SmartAudio 正常/被杀/重开时 UI 与 SPP 代理/蓝牙 fallback 切换正常，心跳不会泄漏，SPP 不出现双方同时抢通道。
- **性能**：HVS 关闭时无 200ms 主线程轮询和 1Hz 常驻业务心跳；音频线程不执行文件 I/O/初始化；HVS 关闭时音频回调无锁快路径；日志不再出现高频逐帧/逐字节格式化。
- **质量**：`L2hcFeature` 回到接近上游规模；`HuaweiSmartAudioBridge` 与 `L2hcMbbSpatial` 各自职责可单测；无新增 lint/编译警告；临时文件全部清理。

## 7. 与现有 TODO 的对应

- TODO #1「收敛独立空间音频 B4 调试代码（保留 setMode 兜底）」→ Phase 1。
- TODO #2「清理 HVS 临时加载路径与发布前脚本/调试入口」→ Phase 1、Phase 5/6。
- TODO #3「清理失败的 BLE 与 UUID 探针代码」→ Phase 1。
- TODO #4「清理失效的 HVS OS 版本覆盖与旧调试入口」→ Phase 1。
- TODO #5「清理后重新构建并回归验证 HVS」→ 每个 Phase 的验证门槛 + Phase 6 总回归。