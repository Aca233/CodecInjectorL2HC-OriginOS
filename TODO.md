# TODO

> 状态基准：**2026-12-14 09:53**，分支 `fix` @ `e2fe44c`（已推 `origin/fix`），工作区干净。
> R2.1 已由 commit `5d77777` 实现；R2.2 当前实现已于 2026-12-25 复审发现回归并重开（并入 M1）；R3 门控收窄已由 `e2fe44c` 实现（下方 foo 项保留原始需求描述作档案，
> 已完成项见各条 `[x]` 标注）；实时状态以 `docs/HANDOVER.md` §10 为准。
> 本清单按 **PR #2 review 意见**整体重写（见 [PR-REVIEW-20261214](#pr-review-原文与核对)）；
> 12-11/12-12 的旧待办（P3 `FindPeerSink`、A2 修复过程等）已随实验结束作废，历史留在
> `docs/HANDOVER.md`、`docs/INVESTIGATION-SUMMARY-20261212.md` 与 git log，不再在此追踪。
>
> 优先级：**P0** = PR 合入阻塞项（reviewer 明确不放行）；**P1** = 合入前应补的护栏；**P2** = 后续清理。
> 勾选框留空即未完成；做完把 `[ ]` 改成 `[x]` 并在括号里写验证方式。

## 2026-12-26 HVS 质量偏好/互斥收尾（space，极昼D）

- [x] **恢复原厂双向互斥** — 删除自写 AlertDialog/双连接查询流程；只补原厂 `is_dual_connect_mutual_exclusion` 标志（`SoundQuality.isDualConnectDHMutualExclusion`、`SmartHdView.j5`/内联 Bundle、`setDualConnectDHMutualExclusion`），点击完全走原厂 `mp.e.Rh → q5/uk` 与 `DualConnectSwitchCard.V → u0` 流程；真机验证两个方向原厂弹窗与互斥正常。
- [x] **HVS 自动切声音质量优先同步原厂缓存** — 通过原厂 `np.g$a.c` 更新 `HdStatusBean.hdSwitch`，并在智慧音频收到状态时补同步，`DualConnectSwitchCard.V()` 能正确识别 `QUALITY_FIRST` 进入原厂互斥确认。
- [x] **HVS 开启自动关闭多设备连接** — 多设备/音频连接自动切换为开时打开 HVS，调用原厂 `q9.b.v().u0` 查询、`Y0(false)` 关闭，同步 `lg.k` 缓存并刷新双连接卡片；真机日志 `dual_ensure_status=1 → dual_disable_sent → onSuccess → dual_card_refresh checked=false` 验证通过。
- [x] **版本号对齐上游** — `1.0.7 / 132`。
- [x] **第二轮代码审查修复（极昼D）** — 修复目标清空后被旧 `hvsTargetAddr` 回退残留；`syncPreferredCodec` 已登记目标时严格只处理目标，避免误切第二副 FreeClip；`route_generic_encoder` 只让声明 `needs_start_handle_fix` 的 L2HC 走插件 encoder，SSC/AAC-ELD 回退原 dispatcher；`route_start_req` 仅在 `handles[0]==0` 且唯一活跃 SCB 时重试，多 SCB 歧义 fail-closed；HVS 自动偏置只持久化 `smart_quality_preferred`，不再改用户 `qualityMode`/自适应档，并移除隐式 HVS 激活期锁定；`setDualConnectDHMutualExclusion` 改为原厂 setter 直接传 `true`；双连接查询加 2s 超时、节流按 MAC；清理未使用查找与同步质量偏好文档。
- [x] **验证** — `:app:assembleDebug` 成功；`:codec-l2hc:testDebugUnitTest` 与 `:core:testDebugUnitTest` 通过。
- [x] **第三轮代码审查修复（极昼D）** — 去除智慧音频路径固定混淆类名（`q9.b`、`lg.k`、`fg.a`、`xf.a`、`bc.a`、`ed.a`），改为 DexKit 日志字符串锚点/接口契约定位并 fail-closed；`SmartHdView` 状态回调改为 `u4/A1/h2` 字符串锚定 + `e1` 签名唯一消歧，`AtomicInteger` 与质量 presenter 字段要求唯一匹配；`HvsLinkGuard` 动态解析 HidHostService 的 InputDevice Map 字段并删除 `kInPlaceCodecSwitch=false` 死代码；卡片注入节流改为按分组对象；双连接查询加在途防重入、3 秒超时并重试一次后再降级关闭。
- [x] **验证（第三轮）** — `:app:assembleDebug` 成功；`:codec-l2hc:testDebugUnitTest` 与 `:core:testDebugUnitTest` 通过；SSC/AAC-ELD 无设备仅静态与构建检查。
- [x] **第三轮真机回归修复（极昼D）** — 现场日志显示 DexKit `cancelLogCollect success = %s` 锚点命中的是 `q9.b$g1` 内部类而非 MBB 管理器 `q9.b`，导致 `dual_ensure_status` 恒 `-1`、`disableDualConnect` 静默退出；已改为沿 `getEnclosingClass()` 取最外层类。`SmartHdView` 的 `AtomicInteger` 字段匹配误把超类静态字段算入导致 `field_type_ambiguous n=2`，已改为跳过 static 并优先取最具体声明类的唯一实例字段。
---

## 合 main 前最终审查待办（2026-12-25，space @ 18f33e7，极昼D）

> 基线：`upstream/main...space`（`a2d652f...18f33e7`），只对比上游与 `space`，不对比 fork 的 `main`。
> 已确认不列入待办：`l2hc_vendor.cpp` 的 `kVendorValidationOn=false` 宽松校验是洁净室 so 调试期预期状态；`probe/` 模块已按用户指示删除（含 `settings.gradle` 引用与 `docs/probe-module.md`）。
> 本轮只登记待办与删除 probe，未修改运行时模块代码。

### P0 — 合并 main 前必须修复

- [x] **M1 恢复 SSC/AAC-ELD 会话重建，隔离范围收窄到 L2HC**
  - 文件：`core/src/main/cpp/stack.cpp`（`kIsolateL2hcHooks`、`note_encoder_rate`、`observe_setup_codec`）、`codec-ssc/src/main/cpp/ssc_codec.cpp`、`codec-aeld/src/main/cpp/aeld_codec.cpp`。
  - 现状：`kIsolateL2hcHooks=true` 时通用 `note_encoder_rate()` 不再置 `encoder_rate_pending`，但 SSC/AAC-ELD 仍调用它，导致 `configured_rate=0`、`session_registered=false`；48↔96 采样率切换失去 `session_restart`，software/offload 身份切换失去 `session_switch`，可能锁 48k/变调或切回 AAC 无声/回外放。这是相对上游的明确行为回退。
  - 做法：恢复 SSC/AAC-ELD 的 `encoder_rate_pending` 与 `session_registered` 语义；只把 L2HC 特有的 START 句柄修复、generic encoder 特殊路由、WRITE 日志、codec_info 覆盖限制在 L2HC（或按 `CodecPlugin` 能力声明）。
  - 验收：SSC UHQ 48↔96、AAC-ELD 48k、SSC/ALED↔AAC/LDAC 往返切换行为与上游一致；L2HC 48↔96 不回归；SSC/AAC-ELD 日志不再缺失会话重建事件。

- [x] **M2 `route_codec_info` 改为按 codec 提供配置，禁止无差别写 24-bit**
  - 文件：`core/src/main/cpp/stack.cpp`（`route_codec_info`、`install_codec_info`）。
  - 现状：任何命中的 plugin 都被覆盖为 `bits=0x02`（24-bit）、`channels=0x02`，采样率取 L2HC 的全局 `g_preferred_rate`；AAC-ELD 实际是 16-bit/48k，SSC 自身有 48/96 协商。
  - 影响：ALED 可能按 24-bit 配置失败或异常；SSC 被 L2HC 全局率偏好影响；属于公共路径回归。
  - 做法：给 `CodecPlugin` 增加 bits/channels/rate 能力声明，只让 L2HC 走当前偏好；ALED 固定 16-bit/48k，SSC 使用自身能力或保留原始 provider 返回值。
  - 验收：dumpsys/日志确认 ALED 16-bit/48k、SSC 自身 48/96、L2HC 当前配置不回归。

- [x] **M3 收紧 `l2hc_encoder_active` 生命周期，避免残留到其它 codec**
  - 文件：`core/src/main/cpp/stack.cpp`（`route_generic_encoder`、`route_start_req`、`observe_setup_codec` / 会话结束路径）。
  - 现状：`l2hc_encoder_active` 只在下一次调用 `route_generic_encoder` 时更新；若从 L2HC 切到不走该函数的 offload codec（AAC/LDAC），标记可能残留 `true`，之后其它 codec 的 START 失败会误入 L2HC 的 SCB 重试/`0x1fe` 读写路径。
  - 做法：在 `observe_setup_codec` / `observe_end_session` 按当前是否 L2HC 显式清零；START 重试同时要求当前 L2HC 软件会话仍活跃。
  - 验收：L2HC→AAC/LDAC 切换后，其它 codec 的 START 失败日志中没有 `start_retry`/`handle_writeback`。

### P1 — 跨设备、跨更新与稳定性

- [x] **M4 SmartAudio 空间音频 UI hook 加目标设备门控**
  - 文件：`codec-l2hc/.../HvsSmartAudioUiHooks.java`。
  - 现状：`spatial_connect_state`、`x5`、`xn`、`setMode`、`setRoom`、`setIndHvs*` 等在 SmartAudio 进程全局生效，未判断当前设备是否 HVS 目标、HVS 是否开启；会影响同一 SmartAudio 下其它华为耳机的独立空间音频与能力显示。
  - 做法：所有空间音频 UI/状态 hook 先校验 `HvsController` 目标设备与 HVS 开关；非目标设备直接 `chain.proceed()`。
  - 验收：连非目标华为耳机时，SmartAudio 原生独立空间音频入口与行为不被改写；目标 FreeClip2 行为不变。

- [x] **M5 SmartAudio SPP 代理绑定目标设备，过滤非目标 2B59/MBB 帧**
  - 文件：`HvsSmartAudioSppProxy.java`、`L2hcMbbSpatial.java`（`onProxyFrame` / `handleMbbFrame`）。
  - 现状：所有 SPP 原始帧都会转发到蓝牙进程，`onProxyFrame()` 调用 `handleMbbFrame(frame, null)` 不校验来源设备；其它华为耳机的 IMU/MBB 帧可能污染 HVS 姿态状态。
  - 做法：代理侧携带 SPP 对端设备地址/标识；蓝牙进程只接受 `hvsTargetAddr` 对应设备的代理帧；`handleMbbFrame` 的 IMU 路径增加来源校验。
  - 验收：连其它华为耳机并产生 SPP/MBB 数据时，HVS 四元数/状态机无变化；目标设备代理帧正常。

- [x] **M6 SmartAudio 心跳与 SPP 重试节流、加门控**
  - 文件：`HvsSmartAudioSppProxy.java`（`startSppHeartbeat`、`maybeRetrySpp`）。
  - 现状：SmartAudio 进程启动后每 1 秒发一次心跳；SPP 未 ready 时约每 4 秒无限重试，没有 HVS 目标/前台状态/最大次数/退避门控。
  - 做法：心跳延长到 5–10 秒并仅在 HVS 有目标且活跃时发送；SPP 重试加指数退避与最大次数；无 HVS 需求时停止心跳/重试。
  - 验收：HVS 关闭或无目标时无心跳/重试日志；目标连接异常时重试有上限且不常驻耗电。

- [x] **M7 收窄 HVS 候选目标与 HID guard 的影响面**
  - 文件：`codec-l2hc/.../HvsTargets.java`、`HvsLinkGuard.java`。
  - 现状：候选名单覆盖 FreeBuds/FreeClip/FreeLace/Eyewear/SAX 等较宽华为产品线；成为目标后即使 HVS 关闭，`HvsLinkGuard` 仍会拦截该设备的 phone-initiated `HidHostService.connect`。
  - 做法：仅对已验证 HVS 型号自动锁目标，或仅在用户显式启用 HVS 后启用 HID guard；非 HVS 设备回退原生 HID 连接。
  - 验收：普通华为耳机连接/HID 手势行为与原生一致；FreeClip2 的 HID 保活不回归。

- [x] **M8 `route_write_req` 日志按 L2HC 与 debug 门控**
  - 文件：`core/src/main/cpp/stack.cpp`（`install_write_req` / `route_write_req`）。
  - 现状：所有 codec 每 200 个包打印一次 `write_req`，SSC/ALED/AAC 播放期间也会持续输出并增加每包 hook 开销。
  - 做法：仅在 L2HC 活跃且调试日志开启时统计/打印，或只保留异常分支。
  - 验收：SSC/ALED/AAC 播放日志无 `write_req` 周期输出；L2HC 调试时仍可观测。

- [x] **M9 HVS 资产释放移出蓝牙主线程**
  - 文件：`HvsAssetInstaller.java`、`HvsController.install()`。
  - 现状：首次安装/升级时约 17MB 内置资产在 `HvsController.install()` 中同步删除、解压、写文件，阻塞蓝牙进程启动。
  - 做法：后台线程释放并暴露 readiness 状态，完成前 HVS fail-closed，不阻塞蓝牙主线程。
  - 验收：首次安装/升级时蓝牙启动不被资产 IO 长时间阻塞；资产未就绪时 HVS 明确拒绝且随后可恢复。

- [x] **M10 收紧无权限 exported receiver 与调试入口**
  - 文件：`HvsController.java`（`registerSmartAudioReceiver`）、`L2hcFeature.java`、`HuaweiSmartAudioBridge.java`、`L2hcSettingsQualityBridge.java`、`PortRuntime.java`（`registerDebugControls`）。
  - 现状：多个 receiver 使用 `RECEIVER_EXPORTED` 且无权限，仅靠 `getSentFromPackage()` 校验；`PortRuntime` 调试广播在 release 也注册（仅 DUMP 权限保护）。
  - 做法：加 signature/privileged 权限或改 not-exported/显式绑定；调试控制入口叠加 `BuildConfig.DEBUG` 或显式编译开关。
  - 验收：第三方应用无法投递这些广播；SmartAudio/设置页正常联动不回归。

- [x] **M11 `HvsMbbSession` 缓冲上限与并发可见性**
  - 文件：`HvsMbbSession.java`（`readFrames`、`closed`）。
  - 现状：持续收到非 SOF 噪声时 `consumed=0` 可能不触发压缩，`buf` 无限增长并重复全缓冲扫描；`closed` 非 `volatile`。
  - 做法：无有效帧时丢弃无效前缀并设硬上限；`closed` 改 `volatile`/原子状态。
  - 验收：异常流下内存有界、无平方级扫描；停止会话可见性正确。

- [x] **M12 `HvsMbbClient.openSession` 支持超时、取消与 generation 校验**
  - 文件：`HvsMbbClient.java`（`openSession`）。
  - 现状：9 个 UUID 顺序尝试 secure/insecure 阻塞 `connect()`，无超时/取消/候选间 generation 检查；目标断连或 HVS 关闭后线程可能仍卡在连接。
  - 做法：连接超时、可取消；每个 UUID 尝试前检查 generation；会话关闭时中断/关闭 socket。
  - 验收：快速关闭/切换目标时后台 track 线程及时退出，不继续尝试旧 UUID。

- [x] **M13 SmartAudio 反射匹配收紧，避免更新后误 hook**
  - 文件：`HvsSmartAudioReflect.java`、`HvsSmartAudioUiHooks.java` 中 `findMethodByParams` / `findBooleanVoidMethod` 调用点。
  - 现状：按参数类型取第一个匹配，不校验方法名/所属类语义；SmartAudio 更新后可能命中错误重载。
  - 做法：增加方法名/类名/日志字符串/调用上下文约束，匹配不唯一时记录并跳过（fail-closed）。
  - 验收：构造/注入同名同参多方法时只命中预期；SmartAudio 页面联动正常。

### P2 — 清理、代码质量与跨版本加固

- [x] **M14 `stack.cpp` `+0x1fe` 偏移增加跨版本保护**
  - 文件：`core/src/main/cpp/stack.cpp`（`route_start_req`）。
  - 现状：镜像路径已动态解析，但 SCB state 仍用 Android 17 固定偏移；Android 16 或布局变化时可能误读。
  - 做法：增加版本/结构校验或特征验证，无法确认布局时 fail-closed 跳过 START 重试。
  - 验收：非 Android 17 布局下不访问 `0x1fe` 重试；A17 行为不变。

- [x] **M15 明确 `kRateSwitchReconnectOn=false` 死分支去留**
  - 文件：`L2hcFeature.java` 及相关 rate reconnect 代码。
  - 现状：开关关闭后大段物理重连逻辑成为死代码，长期存在 bit-rot 风险。
  - 做法：确认保留为实验回退还是删除/归档；若保留，在文档和日志中明确。
  - 验收：代码路径与开关语义一致，无未使用的隐藏入口。

- [x] **M16 消除 `L2hcSettingsQualityBridge` 的隐式安装顺序与 50ms 锚点依赖**
  - 文件：`L2hcSettingsQualityBridge.java`（约 87–117 行）及设置页 feature 注册顺序相关代码。
  - 现状：质量桥假设 SSC bridge 先安装，并以 SSC 项的 order 为锚点、延时 50ms 查找；若 feature 注册顺序变化、SSC bridge 改名或安装失败，会退回以 LDAC 为锚点，属于跨维护脆弱点。
  - 做法：改为显式 feature/稳定 key 查找，不依赖注册顺序和固定 delay；失败时记录明确日志并保持 SSC 原设置项不变。
  - 验收：调整 feature 顺序或临时缺失 SSC bridge 时，L2HC 质量项仍挂在预期分组且不影响 SSC 设置项。

- [ ] **M17 收敛超大文件与单文件编排复杂度**
  - 进展（极昼D）：已把 `HvsSmartAudioUiHooks` 的质量优先 hooks 拆到 `HvsSmartAudioQualityHooks`（原文件约 881 行降到约 430 行，2026-12-26 互斥/缓存修复后该文件增至约 700 行）；`HvsController` / `L2hcMbbSpatial` / `L2hcFeature` / `hvs_stage.cpp` 的进一步拆分留作后续纯重构提交，避免与本次行为修复混在一起。
  - 文件：`L2hcFeature.java`（约 871 行）、`L2hcMbbSpatial.java`（约 924 行）、`HvsSmartAudioUiHooks.java`（约 829 行）、`HvsController.java`（约 625 行）、`codec-l2hc/src/main/cpp/hvs_stage.cpp`（约 855 行）。
  - 现状：HVS 功能已拆出部分类，但上述文件仍承担大量反射、状态编排或 native 分支，阅读、审查和回滚成本偏高。
  - 做法：按职责继续拆分为小状态类/纯函数（不改变协议与 hook 顺序），补齐现有单测覆盖；纯重构单独提交，不与行为修复混在一起。
  - 验收：核心文件行数与职责明显下降；现有单测、native 夹具和真机行为结果不变。

- [x] **M18 明确合 main 时调查性文档与 `build-g.sh` 的去留**
  - 文件：`docs/*`（`PR-DRAFT.md`、`PR-FULL.md`、`RELEASE-NOTES-draft.md`、`HANDOVER.md` 等约 30 个调查文档）、`build-g.sh`。
  - 现状：不影响运行，但包含大量过程性/一次性调查内容，合入 main 后容易形成过期说明和维护噪声。
  - 做法：区分必须保留的设计/对齐/测试文档与过程档案；过程档案迁出或归档，保留精简索引；明确 `build-g.sh` 是本地环境脚本还是可复用构建脚本。
  - 验收：main 上只保留当前有效文档与可执行构建说明，历史调查内容仍可在分支或归档中追溯。

## space 分支 HVS 收尾待办（2026-12-24，极昼D）

> 当前优先；下方 P0/P1 为历史 PR review 条目，暂不混做。所有条目单独提交、可单独回滚，不触碰 SSC、AAC-ELD 代码。

### 质量重构 HVS-Q

> 方案见 `docs/hvs-quality-refactor-plan.md`。本组不改 HVS 协议/四元数/room 映射/Hiecho scene。

- [x] **HVS-Q1 状态所有权统一（Phase 1，主要改动）** — 主架构、`HvsSppRouter`（owner/epoch/txId/回执）与 4 个 router 单测已完成（2026-12-25）；SSC+L2HC 双连仅静态验收（无 SSC 设备）
  - 蓝牙进程 `HvsController`/`HvsImuController` 成为唯一决策源；SmartAudio 删除本地 `HvsImuPolicy`、Follow/Stop/recenter 决策和 IMU 重试，只保留 UI + SPP 代理 + 无状态拆帧/转帧。
  - 蓝牙进程新增 `HvsSppRouter`（MBB 直连 / SmartAudio 代理），TX/RX 带 `epoch + txId`；owner 切换、重连、目标变化时 `epoch++` 并清旧 pending。
  - 验证：SmartAudio 持有 SPP、被杀/重开/让权、MBB 接管、双连 SSC+L2HC 下，一次 Follow 序列只有一个发送方；暂停 <1900ms 保持、>=1900ms 重置原点不回归；新增 router/epoch 单测。

- [x] **HVS-Q2 文件拆分（Phase 2，纯重构）** — 部分完成（2026-12-25）：`HuaweiSmartAudioBridge` 已缩至 249 行（≤300），拆出 `HvsSmartAudioUiHooks`、`HvsSmartAudioSppProxy`、`HvsSmartAudioNotifications`、`HvsSmartAudioReflect`；蓝牙侧拆出 `HvsPlaybackMonitor`、`HvsSppRouter`、`HvsMbbSession`、`HvsMbbClient`、`HvsImuController`（Follow/Stop/recenter/重试编排）；`L2hcMbbSpatial` 约 857 行，保留 lifecycleLock/trackLoop 作为生命周期协调器（不再继续硬拆）。
  - 验证：HVS-Q1 验收项全部重跑；无 hook/反射签名行为变化；无新增编译/lint 警告。

- [x] **HVS-Q3 native room 预缓存（Phase 3）** — 代码完成（2026-12-25）：`load_assets_dir_locked()` 一次性缓存 25 个 room，`ensure_room_locked()` 只做 memcpy；待真机切 room 0..24 回归。
  - `hvs_stage.cpp` 初始化时由控制线程一次性缓存 25 个 `room_XX.bin`（约 365 KiB），`ensure_room_locked()`/`recenter()`/`set_room()` 不再在 `g_lock` 内读文件；任一 room 缺失保持 fail-closed。
  - 验证：静态检查 `g_lock` 路径无文件 I/O；播放中连续切 room 0..24 无 `out_underflow`/`setpara_failed`/崩溃；资产缺失仍触发故障通知。

- [x] **HVS-Q4（P2）HVS 目标设备更换入口** — 代码完成（2026-12-25）：`HvsController.clearTarget()/reclaimTarget()`，仅 HVS 关闭时生效；debug 广播 `HVS_TARGET_CLEAR` / `HVS_TARGET_SET --es mac`。
  - 提供清除/重新登记目标的受控入口，保持“不抢占已登记目标、不误发 SSC/ALED”。

- [x] **HVS-Q5（P2）轮询优化评估** — 已评估（2026-12-25）：保留 200ms 播放监测与 300ms track 唤醒；当前无低风险事件化收益，无实测数据前不降频。
  - 评估 HVS 开启时 200ms 播放监测与 track 线程 300ms 唤醒能否安全降频/事件化；无实测收益前不改。

### 官方行为对齐 HVS-A

> 依赖 HVS-Q1（状态收口到蓝牙进程）后实施，避免在旧双状态机上改两遍；A1/A2 共享 A7 发送 helper 但保持独立真机验证。
> 已确认不对齐、不列入待办：手机侧 HVS recenter 保留（FreeClip2 暂停恢复需要）；`SetPara` 不改成每块调用（仅服务动态 3DA 元数据，静态配置无收益）。

- [x] **HVS-A1 单耳/非双耳停止与恢复对齐** — 代码完成（2026-12-25，待真机复测）：非双耳仅本地清 imuMode 不发 2B58 00，双耳恢复立即 Follow，无 800ms 强制同步；单测/构建通过
  - 官方仅在本地清 `imuMode=0`，不发物理 `2B 58 00`；恢复双耳后立即 Follow，无 800ms 强制同步。
  - 当前模块保留物理 `2B58 00` + `scheduleSppForceSync("wear_both")` + 800ms 延迟，是此前 FreeClip2 单耳切双耳不恢复的规避。
  - 验证：单耳/摘耳/回戴/暂停恢复各 3 次，确认无 800ms 迟滞、无重复 Follow；A/B 若出现单耳切双耳不恢复，保留可回退开关并记录触发条件。

- [x] **HVS-A2 A7 握手格式对齐官方短帧** — 代码完成（2026-12-25）：默认 5 字节短帧；debug 广播 `HVS_A7_TLV --ei on 1` 可打开 OS TLV 对比；构建通过
  - 官方 AAM16 仅回 5 字节短帧 `2B A7 01 01 <state>`；当前默认发 16 字节 `2B A7 ... 02 01 major 03 01 minor`（OS TLV），且历史上该 TLV 从未解决过 2B59 缺失（真正原因是 2B59 走 HID）。
  - 改为默认短帧；`2B 5A` 查询保留；OS TLV 仅作为 debug 对比开关，不再默认发送；A1/A2 共用同一个状态同步 helper。
  - 验证：短帧下 `2B A7` 查询/同步正常、耳机回复正常、头追（HID 2B59）无回归；真机日志确认 TX 为 5 字节短帧。

- [x] **HVS-A3 `2B59 order==-1` 异常处理对齐** — 代码完成（2026-12-25）：MBB/代理路径首次异常只发一次 2B58 00，不关 SPP、后续 order==1 可恢复；HID hook 不再写 identity，仅停止喂入本帧待有效帧恢复；构建通过
  - 官方首次异常注销监听并只发 `2B 58 00`，不直接写 identity、不关闭 SPP。
  - 当前 HID hook 直接写 identity 后等恢复，MBB 路径仍 `stopTrackingInternal(true)` 关 SPP，三条链路不一致。
  - 改为统一语义：首次异常不写 identity、不因单帧异常关 SPP，仅停止本轮跟踪并保留后续恢复；HID 路径也遵循同一状态机。
  - 验证：注入/抓包 `order=-1` 单帧与连续帧，确认无 identity 写入、SPP 不关闭、后续有效帧可恢复；`HvsImuPolicyTest` 补用例。

- [x] **HVS-A4 `2B25` 佩戴门控对齐** — 代码完成（2026-12-25）：MBB 与代理统一在 handleMbbFrame 解析 2B25；Follow 前未知放行、明确非双耳阻止；双耳恢复立即 Follow；构建通过
  - 官方启动 Follow 前要求 `U0==1` 且双耳佩戴；当前 SmartAudio bridge 仅收到 `2B25` 时更新 wear，MBB 路径不解析 `2B25`。
  - 统一解析 `2B25`（MBB 与 SmartAudio 代理同一入口），启动/恢复 Follow 前明确非双耳才阻止；佩戴状态未知时保持现行为，不误拦截。
  - 验证：单耳、双耳、未知状态三组下发/上报场景；`2B25` 单测覆盖单耳/双耳/非法长度。
## 不可违反的项目约定

- **方案 3（接受 AAC 降级 / 一直 AAC）永久屏蔽**，不作为候选方案讨论或实施。
- **先落盘、不自顾动手**：改代码/装机前把方案写进文档给用户过目。
- **不要白名单**：门控只用运行时协商状态，不写死设备地址/型号。
- **单变量实验 + 可回滚开关**：每次只加一个改动，带编译期 `constexpr bool` 开关。
- **合 main 硬门槛**：洁净室 96k 未稳定前不合 main。稳定判据 = 真机耳朵 48k/96k 三档无杂音不回归
  + 蓝牙 `deviceIds` + `state=STARTED`；仅离线差分或反汇编不算。
- 验证只认：用户耳朵 + `dumpsys audio` 的 player `deviceIds`（非 `[3]`）；栈/HAL/Q6 日志单独不算。

---

## P0 — PR 合入阻塞项（reviewer 三条意见）

### R1. 编码器 so 的来源与加载路径

**reviewer**：华为的 `libl2hcV2.so` 不能进仓库，需要洁净室版实现；另外从 `/data/local/tmp` 这类目录加载
so 也不安全，而且现在会从多个公共目录甚至其他模块的目录去找 so。最好改成从用户自己放的固定位置加载，
找不到就跳过 L2HC。

- [x] **R1.2 so 加载路径收窄到单一固定位置** — 已实现（2026-12-25 核对）：默认仅 `/data/misc/bluetooth/libl2hcV2.so`（外置优先）+ 内置 sibling；已删除旧 `/system/lib64`、`/data/adb/modules`、`/data/local/tmp` fallback 数组与分支
  - 现状：`codec-l2hc/src/main/cpp/l2hc_vendor.cpp:30-36` `kFallbackPaths[]` 依次探
    `/system/lib64`、`/data/misc/bluetooth`、`/data/adb/modules/l2hc17/...`、
    `/data/adb/modules/l2hc/...`、`/data/local/tmp/`；再加 `:40-52` `sibling_path()`
    从模块自身 native-lib 目录找。= reviewer 说的"多个公共目录 + 其他模块目录"。
  - 做法：删掉 `kFallbackPaths` 全部条目与 `sibling_path()`；只留一个用户放置的固定路径
    （建议 `/data/adb/codecinjector/l2hc/libl2hcV2.so`，允许外部覆盖，不写死设备），
    一处 `dlopen`。单变量改动，加 `constexpr bool kFixedSoPathOnly = true;` 回退。
  - 验收：`grep -E 'data/local/tmp|data/adb/modules|/system/lib64' l2hc_vendor.cpp` 无命中；
    `adb logcat -s CodecInjector | grep l2hc_vendor_dlopen` 只出现一条路径尝试。

- [x] **R1.3 找不到 so 时跳过 L2HC，且不影响其它 codec** — 已满足（2026-12-25 核对）：`stack.cpp::bind_codecs()` 会剔除 `bind()` 返回 false 的插件，`l2hc::bind_encoder()` 在 `vendor_open()` 失败时返回 false，故 L2HC 不进 `set_codecs` 注册集，supports/协商不会出现 L2HC；外置/内置均缺失时仅记录 `l2hc_vendor_unavailable`
  - 现状：`vendor_open()`（`l2hc_vendor.cpp:101-112`）失败只打 `l2hc_vendor_unavailable`；
    plugin 仍注册，`supports/index` 仍答 true → 选中后无声/扬声器。
  - 做法：so 缺失时让 L2HC plugin 不进入注册集（或 `supports()` 返回 false），
    **优雅降级为"列表里没有 L2HC"**，不是"有 L2HC 但没声"。复用运行时状态，不写白名单。
  - 验收：移走 so → 设置里 L2HC 不可选、无 `l2hc_vendor_*` 报错、SSC/AAC-ELD 照常有声、
    无 player 落到 `[3]` speaker；放回 so → 重启作用域后 L2HC 恢复。

### R2. 公共代码不得影响 SSC 和 AAC-ELD

**reviewer**：`l2hc_encoder_active` 对所有 plugin 都会是 true，所以 START 失败后按固定偏移
（`0x1fe`/`0x8e4`）的重试，SSC 和 AAC-ELD 也会触发；session restart 也一样。
至少公共代码这块得保证不影响现有的 codec。

- [x] **R2.1 修 `l2hc_encoder_active` 的语义（根因）** — 已实现，commit `5d77777`（2026-12-14）；做法改为 `CodecPlugin.needs_start_handle_fix` 标志（比原计划的 plugin 身份判断更干净，core 不硬编码 codec）；L2HC 48k/96k 有声不回归已验证，SSC/AAC-ELD 真机回归待补
  - 现状：`stack.cpp:64` 全局 bool（12-07 `799ffa4` 引入）；`route_generic_encoder()`
    `:193-200` 里 `__atomic_store_n(&l2hc_encoder_active, plugin != nullptr, ...)`。
    `codec_for_info()`（`codec_registry.cpp:32-38`）遍历**所有注册 plugin** 做 `matches()`；
    `app/src/main/cpp/codecs.cpp:9-13` 从 baseline 就注册 SSC+AAC-ELD+L2HC 三个 →
    SSC/AAC-ELD 命中时这个标志**同样为 true**，reviewer 判断属实（并非只在 upstream 才成立）。
  - 但为何一直没暴露：`route_start_req()` `:210-246` 的重试只在原 START 返回非 0 时进入，
    SSC/AAC-ELD 是原生 codec、SCB 句柄正常，START 通常成功 → 不进重试分支。
    是"没有触发条件 + 没专门回归"，不是"门控正确"。门控本身仍是错的。
  - 做法：标志改名/改语义为"当前是否为 L2HC"，只在该 plugin 确为 L2HC 时置 true
    （按 plugin 身份或 codec index 判定，**不是** `plugin != nullptr`）。
    `route_start_req()` `:210-246` 的门控随之收紧。加 `constexpr bool kStartRetryL2hcOnly = true;`。
  - 验收：SSC/AAC-ELD 真机播放时 logcat 无 `start_retry` / `handle_writeback`；
    L2HC START 失败时仍命中重试、`deviceIds` 蓝牙、`STARTED`。

- [x] **R2.2 修 session restart 的误触发门控（已并入上方 M1 重做）** — ⚠️ 2026-12-25 复审更正：原判断“SSC/AAC-ELD 切采样率不应触发 session_restart”不成立；上游依赖该逻辑完成 SSC 48↔96 重建与 software/offload 身份切换。当前隔离实现使 SSC/AAC-ELD 的 `session_registered` 失效并回退会话重建，按上方 **M1** 恢复，不再按旧条目实现。

- [x] **R2.3 其余公共 hook 逐条过一遍"非 L2HC 短路"** — 已满足（2026-12-25 核对）：`VendorDispatch`、`route_codec_info`、`route_set_codec_config` 均先按 `codec_for_index/info` 命中本模块插件，否则走 original 且不打点
  - 范围：`vendor_dispatch.cpp`、`stack.cpp:364-433` 的 `route_codec_info` /
    `route_set_codec_config`、`:255-264` `observe_init`、`:368` `route_codec_info` 的
    `codec_for_index` 分支。逐条确认非本模块 codec 走 original、不打点、不改写 config。
  - 验收：SSC/AAC-ELD 在设置里选 codec、切码率、物理重连三类路径各 1 次，
    `codec_for_info` 命中日志与 `set_config_result` 不出现 SSC/AAC-ELD 的 index。

### R3. system_server 里拔插 A2DP 设备那段（A2 full cycle）

**reviewer**：system_server 里拔插 A2DP 设备那段，我也不太敢合。

- [x] **✅ 已删除（2026-12-14 用户拍板）**：第一轮 `kRespectPeerCodec=true` 停强切后 codec 身份不再发生 AAC→L2HC 切换，A2 门控（`codec==L2HC && last==AAC`）零命中＝死代码；采样率也已证实只靠蓝牙进程 native `session_restart`（§5.19）。已从代码移除 `OutputRebuildProbe`/`SystemServerDexKit`/`onSystemServerStarting`，`scope.list` 删 `system`。方案 `docs/framework-hook-removal-plan.md`。**以下为决策前的历史档案，保留备查。**
- [~] **R3.1 先定去留，不默认合** — 去留仍未决（待 maintainer）；但"按地址收窄影响面"已由 commit `e2fe44c` 实现（kPerDeviceCodecGate + sCodecByAddress + 槽空 last=0），双设备实测零串台零误触发。**未替换插拔机制本身，只是缩小其影响面**——穷举更轻替代（config-change -38 / 软重启 / 软重连无效）均失败，见 `docs/a2-fullcycle-lighter-alternatives.md` 等。
  - **它属于 A2 修复（断连重连首次 AAC→L2HC 扬声器无声），不是采样率切换本身。**
    采样率切换走的是另一条：`L2hcFeature.registerRateSwitchReconnect()`（`:141`）→
    `setCodecConfigPreference` reconfig 优先、poll 帧停滞才物理重连；只在物理重连后
    首次协商落 AAC→L2HC 时**借道**本段。触发点在 `OutputRebuildProbe:212-215`
    （`codec == L2HC && sLastA2dpCodec == AAC`），与采样率无关。
  - 现状：`core/src/main/java/.../core/OutputRebuildProbe.java` 的 A2 full cycle
    （`FORCE_FULL_CYCLE = true`，`OUTPUT_REBUILD_PROBE = true`）：在
    `BtHelper.getCodecWithFallback` 命中 AAC→L2HC 时反射调
    `makeA2dpDeviceUnavailableNow(address, AAC, false)` +
    `makeA2dpDeviceAvailable(btInfo, L2HC, "codecinjector_a2")`，作用于 system_server，
    涉及 services.jar 私有方法 + framework.jar APM 闸门（DexKit 匹配 + 精确签名兜底）。
    `docs/HANDOVER.md` §8.5 记它是当前唯一有效修复，但它同时是 reviewer 最不放心的一段。
  - 三条路落盘给用户/maintainer 选，**不自顾动手**：
    ① 默认关（`FORCE_FULL_CYCLE=false`）+ 独立实验开关，只在明确打开时启用；
    ② 拆成单独 PR，主 PR 只合编码器/公共代码隔离；
    ③ 补"对现有 codec 无影响"的证据后再谈合入（需 SSC/AAC-ELD 冷启 + 物理重连 + 切码率全绿）。
  - 验收（若最终合入）：坏路径指纹 `Ignore calling startSession()` 下
    `unavailable/available_l2hc` + `createAudioPatch` + 蓝牙 `deviceIds` + `STARTED 1track`
    五者齐全；同时 SSC/AAC-ELD 三条路径不触发 fullCycle。

---

## P1 — 合入前应补的护栏

- [x] **修 `codec-l2hc/src/test/cpp/l2hc_codec_info_test.cpp` 的夹具** — 已改真实 15B peer、索引 7/8 反例、宣告/公告掩码断言（2026-12-25）；NDK aarch64 交叉编译通过，2026-12-25 真机运行 EXIT=0
  - `kPeer` 由 12B 换真实 15B `0c 00 ff 7d 02 00 00 37 4c 02 14 01 60 08 00`；
    反例改破坏索引 7/8（现为 5/6，是空操作）；补"宣告掩码 == 公告掩码"断言；重跑 9 个全绿。
  - 依据与影响面见旧 TODO 原文（git show `HEAD~:TODO.md`）——测试文件不进 APK，改它不影响运行时。
- [ ] **CI/脚本加一道静态检查**（用户 2026-12-25 决定暂不做）：`git ls-files` 不得含 `*.so`（专有二进制防线），
    且 `l2hc_vendor.cpp` 不得出现公共/他人模块 so 路径（R1.2 防线）。

## P2 — 后续清理（不阻塞合入）

- [x] **消除首连采样率抖动：48k 先建链再纠偏到 96k** — 已满足（2026-12-25 核对）：`requested_rate_for()` 在 `request=0` 时直接用 `preferred_rate_hz`，无偏好仍回落 48k/耳机最高档
  - 现象：冷连/重连时栈 `request=0`、按 ROM 默认落 48k，持久化偏好却是 96k →
    观察器 `L2hcFeature.java:668` 的 `correct_hz` 把 48k 纠回 96k，中间约 1 秒窗口
    （`postDelayed 1000ms` + reconfig）。09:01 用户主动切换时无此问题（`request` 与偏好一致）。
  - 代码根因：`L2hcFeature.java:621-623` 注释已记录——栈重连时把 selectable 的 48|96 掩码
    写回 kUser，native `requested_rate_for()` 无显式请求时回落默认 48k。
  - 做法（待落独立方案、单变量 + 开关）：让 `requested_rate_for()`（l2hc_codec_state.cpp:139）
    在 `request=0` 时直接用 `preferred_rate()` 作为 want_hz，首连即按持久化偏好建链，
    省掉纠偏。需确认不破坏"无偏好时用耳机声明最高档"的原语义（`:615` 注释）。
  - 验收：冷连日志**无** `correct_hz`，首次 `l2hc_encoder_init` 即为持久化的 96k，耳朵有声、
    `deviceIds` 蓝牙；无偏好（首次安装）时仍按耳机最高档。
  - ⚠️ 独立优化，与 R2 隔离改动无关，不要混进 PR 的隔离提交。

- [~] 栈侧 vendor codec 表无 `0x4C37` 条目 → `Unsupported codec vendor_id: 0x27d` 刷屏；系统蓝牙栈自身 info 打印，本模块无法安全消除，确认不影响功能，先忽略。
- [x] `echo_lcb_missing` 每 ~5s 一行噪声 — 已改为首次缺失只打印一次，发送成功后复位（2026-12-25）
- [~] `stack.cpp` 硬编码 `/apex/.../libbluetooth_jni.so` 与偏移 — 镜像路径已改为 `dl_iterate_phdr` 记录实际 `dlpi_name`（不再写死 APEX 路径）；`+0x1fe` SCB state 偏移仍依赖 Android 17 布局，Android 16 需实机再校准。
- [x] host `clang++` 已装到 `G:\L2HC\work\tools\llvm-host\mingw64\bin`（clang 23.1.8），`scripts/host-tests.sh` 全部测试通过；Windows MinGW 无 ASan/UBSan 运行时，脚本检测不到时自动降级为无 sanitizer 构建并打印 NOTE；顺手修复 clang 23 下的默认成员初始化与 `M_PI`/未使用变量测试夹具兼容问题；分析机（Ubuntu 24.04，clang 18.1.3）以 ASan/UBSan 全量运行，`ssc_open_test` 因进程级静态 CELT mode 表仅对该测试关闭 LSan，其余全部通过（2026-12-26，极昼D）。

---
---

## PR review 原文与核对

> 以下为用户转述的 PR #2 reviewer 意见，逐条附本次代码核对结果（2026-12-14，分支 `fix` @ `9b49bdd`）。

1. 「华为的 `libl2hcV2.so` 不能进仓库。需要洁净室版实现。另外从 `/data/local/tmp` 这类目录加载 so
   也不太安全，而且现在会从多个公共目录甚至其他模块的目录去找 so。最好改成从用户自己放的固定位置加载，
   找不到就跳过 L2HC。」
   - ✅ 属实：`l2hc_vendor.cpp:30-36` 五个 fallback 路径含 `/data/local/tmp` 与两个
     `/data/adb/modules/<他人模块>/...`；`:40-52` 再从模块 so 同目录找；华为 so 打包在仓库。

2. 「改动波及到了 SSC 和 AAC-ELD。`l2hc_encoder_active` 对所有 plugin 都会是 true，所以 START 失败后
   那段按固定偏移（`0x1fe`/`0x8e4`）的重试，SSC 和 AAC-ELD 也会触发；session restart 也一样。
   至少公共代码这块得保证不影响现有的 codec。」
   - ✅ 属实（两处）：`codecs.cpp:9-13` 注册 SSC+AAC-ELD+L2HC 三 plugin，`codec_for_info` 遍历全部
     → `stack.cpp:195` 对 SSC/AAC-ELD 也置 true，`:210-246` 的 `0x1fe` 重试门控失效
     （但需 START 失败才进重试，故一直没暴露）；`note_encoder_rate` 三个调用点使
     `encoder_rate_pending` 对 SSC/AAC-ELD 也置位 → `:141` session restart 会误触发。
   - ⚠️ **更正 12-14 早间的错误说法**：此前写"fix 只有 L2HC 单 plugin、只在 upstream 暴露"是错的。
     三 plugin 从 baseline 就在，就在 fix 上可直接测；缺的是对 SSC/AAC-ELD 的专门回归。

3. 「system_server 里拔插 A2DP 设备那段，我也不太敢合。」
   - ✅ 对应 `OutputRebuildProbe.java` 的 A2 full cycle（反射改 AudioDeviceInventory +
     APM）。不做技术辩解，按 R3.1 三条路交给用户/maintainer 决策。
- [x] **跨版本通杀加固（第三轮已完成，极昼D）** — 质量偏好/双连接路径已去除 `q9.b`、`lg.k`、`fg.a`、`xf.a`、`bc.a`、`ed.a` 固定混淆类名，改为 DexKit 特征锚点/接口解析并 fail-closed 记录诊断；`SmartHdView` 状态回调、`AtomicInteger` 字段和 presenter 字段均去除宽泛启发式匹配。