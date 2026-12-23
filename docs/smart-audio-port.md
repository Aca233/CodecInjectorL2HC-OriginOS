# 华为智慧音频（com.huawei.smartaudio）跨版本联动（极昼D）

对象：`G:\DB\华为智慧音频.apk`，package `com.huawei.smartaudio`，versionName `2.0.7.321`，17 个 dex + ArkUI-X 容器；核心逻辑仍在 Java dex 中。

本次在 `G:\DB\CodecInjector` 新增 `HuaweiSmartAudioBridge.java`，并修改 `L2hcFeature.java`，实现：

1. 开启“本机设置 -> 音质偏好 -> 声音质量优先 / 连接质量优先”。
2. 开启主页“高清空间音频”卡片（关闭/跟随/固定 + 空间模式：默认/听书/影院/音乐厅）。
3. 两个开关分别与蓝牙进程的 L2HC 码率档位、HVS 1.5 / MBB 高清空间音频联动。

## 跨版本符号解析

沿用上游 `codec-ssc/.../BudsSettingsBridge.java` 的 DexKit 方式：`System.loadLibrary("dexkit")` + `DexKitBridge.create(apkPath)`，在 `L2hcFeature.onPackage` 里仅对 `com.huawei.smartaudio` 调用 `HuaweiSmartAudioBridge.install`。所有入口均按日志字符串或签名定位，查找失败只打印 `lookup_failed`/`resolve_failed` 并跳过，不影响 App 其它功能（日志统一走 logcat tag `CodecInjectorSmartAudio`）。

### SmartAudio 进程内 hook 列表

| 目标（2.0.7.321 观察位置） | DexKit 匹配方式 | 拦截行为 |
| --- | --- | --- |
| `SoundQuality.isSupportSmart()` | 类名 + `name("isSupportSmart")` + `boolean()` | 返回 `true`，让音质偏好开关走创建 presenter/绑定点击的路径 |
| `SoundPreferenceView.h3(boolean,boolean,boolean)`（`pp.a` 展示回调） | 由类内日志 `smartHdView report isSupport:` 定位类名，再按 `(boolean,boolean,boolean)->void` 匹配（不依赖方法名） | 强制显示卡片与 `quality_switch`/`quality_title`，按本地 `qualityPreferred` 调用 `MultiUsageTextView.setCheckedState`，不再被 `z12` 隐藏 |
| `QualityModeRepository.Qg(String)`（`qp.e`） | 字符串 `querySupportHDCodec` + `(String)->void` | 不再走 MBB/厂商反射查询；直接用当前 `qualityPreferred` 回调 presenter `h3(true,true,pref)` |
| `QualityModeRepository.oa(String,boolean)`（`qp.e`） | 字符串 `setHdSoundState:` + `(String,boolean)->void` | 拦截 `mn` 的下发；保存偏好、广播 `SMART_AUDIO_QUALITY_SET` 给蓝牙进程，并刷新控件 |
| `SpatialAudioWidget.X5(boolean)`（显示入口） | 字符串 `isShowIndHvs = %s, isShow = %s` + `(boolean)->void` | `chain.proceedWith(true)`，跳过 `f3()` / AAM SDK / `tn()` 等门禁；记录 widget 引用，并在主线程调用 `refreshSpatialWidget` 刷新模式/房间选中态 |
| `SpatialAudioWidget.X1()`（卡片刷新） | 字符串 `spatialAudioRoomState = %s` + `void()` | 记录 widget 引用并允许原逻辑执行；桥接在状态变化时主动反射调用，等价于原 AAM 回调后的 `F5(roomState) + G5()`，让主页“空间模式”文案即时更新 |
| `SpatialAudio.getWidgetType()`（设备配置卡片类型） | `name("getWidgetType")` + `int()` | 强制返回 `1`（三档卡片）；否则若设备配置是 `widget_type=2`，体验页只会出现“关闭/固定”，跟随模式会被隐藏 |
| `SpatialAudioWidget.setIndHvs(boolean)` / `setIndHvsFromMbb(boolean)`（独立空间音频入口） | `name("setIndHvs")` / `name("setIndHvsFromMbb")` + `(boolean)->void` | 只放行 `false`，`true` 直接拦截并记 `block_indhvs_widget` / `block_indhvs_mbb`；保证 `P` 始终为 false，不切到“空间音频（独立 HVS）”形态 |
| `SpatialAudioWidget.Xl(boolean)`（独立 HVS 回调） | 字符串 `spatial audio already active, skip hideWidget from INDHVS callback` + `(boolean)->void` | 不执行原独立 HVS 逻辑，改为调用 `X5(true)` 显示手机侧高清空间音频 |
| `as.p.xn(service,connected,support)`（实验室开关回调） | `addInvoke("...SpatialAudioWidgetService;->hideWidget()V")` + `STATIC` | 强制调用 `service.showWidget(connected)`，防止外部 AAM 的实验室开关把卡片藏回 |
| `as.p.yn(String)`（独立空间音频能力探测） | 字符串 `isSupport INDHVS: %s` + `(String)->void` | 直接返回，阻止 `setIndHvsFromMbb(true)`，避免 FreeClip2 走与 L2HC 互斥的独立 HVS |
| `SpatialAudioRepository.p(String,xr.b)`（AAM 能力查询） | 字符串 `getAamSupportSpatialAudio` + `returnType("void")` | 直接反射回调 `xr.b.a(true)`，绕过 AAM SDK 未安装/未连接 |
| `SpatialAudioRepository.q0(String,api.b.d)`（设置模式） | 字符串 `setSpatialAudio()` + `returnType("boolean")` | 取参数 `d.getMode()`（0=OFF/1=FOLLOW/2=FIXED），广播 `SMART_AUDIO_SPATIAL_SET`，返回 `true` |
| `SpatialAudioRepository.J(String)`（查询模式） | 字符串 `getSpatialAudioState()` + `(String)->int` | 返回 SmartAudio 进程缓存的 0/1/2 |
| `SpatialAudioRepository.J3(EnumC0159b)` / `D(String)`（声场/房间） | 字符串 `setSpatialAudioRoomState()` / `getSpatialAudioRoomState()` | 设置/返回缓存的用户声场模式（0..4），并广播 `SMART_AUDIO_ROOM_SET`；最终 HVS 索引由蓝牙进程 `HvsRoomMapper` 换算 |

说明：因为 DexKit `usingStrings` 默认是 `Contains`，`querySupportHDCodec` 同时会匹配到同类的 `onFailed(int)`，所以配合 `paramTypes("java.lang.String")` 精确定位到 `Qg`。

## 跨进程联动

SmartAudio 进程不加载 `libcodecinjector.so`（native 只在蓝牙进程加载），因此用显式广播 + `getSentFromPackage()` 校验传递状态：

- SmartAudio -> 蓝牙（显式 `setPackage("com.android.bluetooth")`，`BroadcastOptions.setShareIdentityEnabled(true)`）：
  - `io.github.wxxsfxyzm.codecinjector.action.SMART_AUDIO_QUERY`
  - `...SMART_AUDIO_QUALITY_SET`（extra `quality_preferred`）
  - `...SMART_AUDIO_SPATIAL_SET`（extra `spatial_mode`：0/1/2）
  - `...SMART_AUDIO_ROOM_SET`（extra `spatial_room`：用户声场模式 0=默认/1=听书/2=影院/3=音乐厅/4=LOWPOWER 调试）
- 蓝牙 -> SmartAudio：
  - `...SMART_AUDIO_STATE`，附带 `quality_preferred`、`quality_mode`、`hvs_enabled`、`spatial_mode`、`hvs_mode`、`spatial_room`（这里回传的是用户声场模式 0..4，不是最终 HVS 索引，避免换佩戴分组后单选态错位）
- 校验：蓝牙侧只接受发送包名为 `com.huawei.smartaudio`（额外允许 `com.android.shell` 供 adb 调试）；SmartAudio 侧只接受 `com.android.bluetooth`（或 `android`）。接收器注册为 `Context.RECEIVER_EXPORTED`，不声明权限。

### 质量偏好映射

- `quality_preferred=true`（声音质量优先）→ 按 `nativeDisplayEntries()` 找 `role=3`（偏重音频质量）的显示表索引；退化顺序 `3 -> 2 -> 1 -> 0`。
- `quality_preferred=false`（连接质量优先）→ 找 `role=1`（偏重连接质量）；退化选最低非超频档，最后 `0` 自适应。
- 结果调用现有 `setQualityMode(ctx, index, prefs)`，写入 native 并持久化 `quality_mode` / `smart_quality_preferred`，并照原逻辑向 `com.android.settings` 发 `ACTION_STATE`。
- 开发者选项/设置改档位时会由 role 反推并同步 `smart_quality_preferred`（role 1→false，role 3/4→true），下次打开 SmartAudio 或收到状态广播时更新开关。

### 高清空间音频映射

高清空间音频在 SmartAudio 里有两层“模式”，模块都已接入并复用现有 HVS 1.5 / MBB 逻辑：

**① 控制模式（关闭 / 跟随 / 固定）**

- `0=OFF` → `hvsEnabled=false`（保留上次 `hvsMode`）。
- `1=FOLLOW` → `hvsEnabled=true, hvsMode=1`（MBB 跟随模式，会发 `2B A7` + `2B 58 on`，由 `L2hcMbbSpatial` 自动协商 SPP）。
- `2=FIXED` → `hvsEnabled=true, hvsMode=2`（固定模式，identity 四元数）。

**② 声场模式（默认 / 听书 / 影院 / 音乐厅）**

SmartAudio 的 `EnumC0159b` 取值：`DEFAULT=0`、`BOOK=1`、`MOVIE=2`、`RECORD=3`（`RECORD` 的 `getMode()==3`，大数据 key 为 `ROOM_MUSIC`，即对应 AAM 旧常量 `STANDARD/THEATER/CINEMA/MUSIC`）。这 4 个模式对应云端 03 包（`hvs_config.xml` v6.4，`SCENE=5`、`PRODUCT_COUNT=5`）里每组佩戴方式的 `FIDELITY / BOOK / MOVIE / MUSIC` 四个 NV。

模块新增 `HvsRoomMapper.java`（极昼D），复刻 AAM 16 `l00.a`（`ExtendedRoomModeUtil.b(userRoomMode, mac)`）的选区逻辑，不再把 SmartAudio 的 0..3 直接当成最终索引：

```
roomIndex = userRoomMode + SCENE * wearingIndex
若 wearingIndex >= PRODUCT_COUNT，则回退 roomIndex = userRoomMode
```

- `SCENE` / `PRODUCT_COUNT` 优先从 `/data/misc/bluetooth/hvs/hvs_config.xml` 头部读取；文件不存在（当前模块只推 `room_XX.bin`）时缺省为 5 / 5，与 03 包一致。
- 佩戴分组（AAM 的 `WEARING_MODE_KEY`）：`inEar=0 / halfInEar=1 / headset=2 / glasses=3 / otherWearingMode=4`。AAM 16 `l00.a` 的字段缺省值是 `inEar`，但**产品配置优先**：AAM 16 APK `assets/000167.json`（FreeClip 2，`Robin`/`ZAAS`）与 `assets/000173.json`（FreeClip 2 典藏版，`Robin-H`/`ZAB2`）的 `singleValueConfigMap.wearingMode` 都是 `halfInEar`，`00014B.json`（FreeClip，`DOVE`/`ZAAI`）也是 `halfInEar`。因此本项目默认佩戴分组改为 **`halfInEar=1`**（`HvsRoomMapper.DEFAULT_WEAR`），不再沿用 AAM 的字段缺省 `inEar`。
- 对应 25 组 NV：

| wearingIndex | 分组 | 索引范围 | 默认/听书/影院/音乐厅 |
| --- | --- | --- | --- |
| 0 | inEar | 0..4 | `room_00..03`（4 = LOWPOWER，仅调试） |
| 1 | halfInEar | 5..9 | `room_05..08` |
| 2 | headset | 10..14 | `room_10..13` |
| 3 | glasses | 15..19 | `room_15..18` |
| 4 | others | 20..24 | `room_20..23` |

- `L2hcFeature` 维护 `hvsUserRoom`（SmartAudio 传来的声场模式）与 `hvsWearMode`（佩戴分组），通过 `applySmartAudioRoom()` → `HvsRoomMapper.mapRoomIndex()` → `applyHvsRoom()` 复用 `L2hcNative.nativeSetHvsRoom(roomIndex)` 重载对应 `room_XX.bin`。
- 自动匹配：未手动覆盖时，连接耳机后按设备名匹配 AAM 16 产品配置表（`HvsRoomMapper.wearingModeForProductName`，如 FreeClip / FreeClip 2 / 典藏版 → `halfInEar`，FreeBuds Pro/6i/7 系列 → `inEar`），未命中回退 `halfInEar`。
- 持久化：`hvs_enabled` / `hvs_mode` / `hvs_user_room` / `hvs_room`（最终索引）/ `hvs_wear_mode` / `hvs_wear_manual`；自动模式重启后仍为 `halfInEar`，手动值只在 `hvs_wear_manual=true` 时恢复。
- 原有 `HVS_ROOM --ei room 0..24` 仍保留为最终索引的直接调试入口；`HVS_WEAR --ei wear 0..4` 手动切换佩戴分组并自动重算（置 `hvs_wear_manual=true`）；`HVS_WEAR --ei wear -1` 清除手动覆盖，回到按连接设备名自动匹配。
- SmartAudio 的“空间模式”文字（主页卡片）和 4 个声场选项在 `SpatialAudioExperienceFragment` 中：`J3/D` 读写状态 → 广播到蓝牙；蓝牙回传 `SMART_AUDIO_STATE` 后 `refreshSpatialWidget()` 反射调用 `X1()` 刷新卡片文本与关闭/固定/跟随选中态。
### 独立空间音频（普通空间音频）在 App 里的形态与复刻策略

SmartAudio 2.0.7.321 中“独立空间音频”不是另一个单独开关，而是**同一张主页卡片的另一种互斥形态**：

- 普通/独立 HVS（`SpatialAudioWidget.P=true`）：标题由 `高清空间音频` 改为 `空间音频`（`spatial_audio_ind_hvs_title`），`setIndHvs(true)` 会隐藏 `ll_music` 体验专区行、隐藏体验页音乐推荐，只保留 `关闭 / 固定 / 跟随`；状态改走耳机 MBB 的 `INDEPENDENT_SPATIAL_AUDIO` FeatureState（`api.a.n()` 查询、`api.a.Q()` 下发），首次打开跟随还会弹“影响耳机续航”确认框。
- 高清空间音频（`P=false`）：标题为 `高清空间音频`，显示“空间模式”入口及 `ll_music` 体验专区，控制走手机侧 `getSpatialAudioState / setSpatialAudio / setSpatialAudioRoomState`，体验页有 4 个声场模式（默认/听书/影院/音乐厅）。
- 两者的优先级在原码里靠布尔状态机而不是一个显式“手机支持高清就隐藏普通”的判断：
  - HD 显示入口 `X5()` 在 `T=true`（独立 HVS 已激活）时直接 return；`Xl(false)` 在 `S=true`（手机侧已激活）时跳过隐藏，记录 `spatial audio already active, skip hideWidget from INDHVS callback`。
  - 耳侧能力回调 `as.p.yn()` 返回 true 时，`setIndHvsFromMbb(true)` → `Xl(true)` 会令 `T=S=true` 并调用 `service.setIndHvs(true)`，从而由独立形态覆盖 HD 卡片。
  - 因此华为手机上“HD 优先、普通不显示”实际依赖 AAM/耳机能力上报与上述状态机配合；APK 里没有看到独立的“机型支持 HD → 强制隐藏 INDHVS”单行条件。

本模块的复刻方式是**直接实现 HD 优先**：手机侧 HVS 1.5 始终可用，所以

1. `as.p.yn()` 继续直接返回，阻断 `setIndHvsFromMbb(true)` 的第一个入口；
2. `SpatialAudioWidget.Xl(boolean)` 继续改走 `X5(true)` 显示 HD，不执行原 `service.setIndHvs(true)`；
3. 新增 `setIndHvs(true)` / `setIndHvsFromMbb(true)` 两个 hook 直接吞掉，确保 `P` 永远为 false（`sg()` 返回 false，`I5()` 不注册独立 FeatureState 监听，标题保持 `高清空间音频`，`ll_music` 与四档声场保持可见）。

这样在非华为手机上也能稳定呈现“只有高清空间音频、没有普通空间音频”的效果；若以后要调试独立 HVS，可临时移除/关闭 `setIndHvs` 与 `setIndHvsFromMbb` 两个拦截再走上游 `L2hcMbbSpatial` 的独立能力探测。
## 安装与验证

1. 编译产物：`G:\DB\CodecInjector\app\build\outputs\apk\debug\app-debug.apk`（`codec-l2hc` 已加入 `implementation "org.luckypray:dexkit:2.3.1"`，APK 内已确认包含 `lib/arm64-v8a/libdexkit.so`）。
2. LSPosed 中启用 CodecInjector 后，**作用域需同时勾选 `com.huawei.smartaudio`（华为智慧音频）**；已运行的话强制停止并重新打开 App。
3. 看日志：
   ```powershell
   adb logcat -s CodecInjectorSmartAudio CodecInjector
   ```
   正常应看到 `stage=smart_audio_quality event=installed ...`、`stage=smart_audio_spatial event=installed ...`（各项不为 `null`），以及 `stage=smart_audio event=state ...`。
4. 蓝牙进程也可用 adb 直接验证联动（`com.android.shell` 被允许）：
   ```powershell
   adb shell am broadcast -p com.android.bluetooth -a io.github.wxxsfxyzm.codecinjector.action.SMART_AUDIO_QUALITY_SET --ez quality_preferred false
   adb shell am broadcast -p com.android.bluetooth -a io.github.wxxsfxyzm.codecinjector.action.SMART_AUDIO_SPATIAL_SET --ei spatial_mode 1
   adb shell am broadcast -p com.android.bluetooth -a io.github.wxxsfxyzm.codecinjector.action.SMART_AUDIO_ROOM_SET --ei spatial_room 1
   adb shell am broadcast -p com.android.bluetooth -a io.github.wxxsfxyzm.codecinjector.action.HVS_WEAR --ei wear 1   # FreeClip 2 = halfInEar；-1=自动
   # 开启/关闭高清空间音频会自动把 L2HC 采样率偏好切到 48 kHz / 恢复原值；日志关键字 stage=l2hc_rate hvs_rate_force / hvs_restore_prev_hz
   adb shell am broadcast -p com.android.bluetooth -a io.github.wxxsfxyzm.codecinjector.action.HVS_MBB_STATUS
   ```
5. 打开华为智慧音频：设备详情 -> 本机设置应出现“音质偏好”及声音质量/连接质量开关；主页应出现“高清空间音频”卡片（关闭/固定/跟随 + 空间模式）。点卡片上的“空间模式”进入体验页，可看到 4 个声场模式（默认/听书/影院/音乐厅）；切换后看 `HVS_MBB_STATUS` 与 `stage=hvs_room event=smart_mapped user_room=... room_index=...` / `stage=smart_audio_spatial event=applied`。

## 已知限制 / 待真机确认

- 本次为离线 hook 与构建，尚未接手机/耳机验证；以下两点若真机遇到需再补：
  - 若“本机设置”页的 `SoundPreferenceView.z1(ConfigBean)` 收到 `ConfigBean == null` 或 `getSoundQuality() == null`，原逻辑会直接 `setVisibility(8)` 返回，不会创建 presenter，本次 hook 不会触发；需要额外兜底构造/放行该卡片。
  - 主页 `SpatialAudioWidget` 需由 App 自身卡片框架先 `initView` 创建；若某些版本在非华为机上根本不创建该卡片，hook 不会生效。
- 当前只走手机侧 HVS 1.5/MBB 渲染；已禁用 SmartAudio 的独立空间音频分支。SmartAudio 仅作 UI/控制面，不参与算法执行（算法仍在 `libcodecinjector.so` 的 `hvs_stage.cpp`）。
- 声场模式已按 AAM 16 `ExtendedRoomModeUtil` 换算为 25 组 NV 索引。AAM 16 产品配置已确认 FreeClip 2（`000167.json: wearingMode=halfInEar`）与典藏版（`000173.json`）属于 `halfInEar=1`，模块默认已改为 `halfInEar`（用户声场 0..3 → `room_05..08`）；后续仍建议上机用 `HVS_MBB_STATUS` 核对 `room_index=5..8` 听感，必要时 `HVS_WEAR --ei wear N` 固定或 `--ei wear -1` 恢复自动。AAM 中是否开启扩展房间模式取决于 HVS 固件能力与文件状态，本模块因已具备 25 个 `room_XX.bin`，统一按扩展模式换算。
- 96 kHz 采样率与高清空间音频：HVS 1.5 原生只支持 48 kHz（原厂限制），`hvs_stage.cpp` 对非 48 kHz 会话直接旁路。现在模块已接入“开启空间音频 → 自动切 48 kHz”策略：开启时暂存原采样率偏好（`rate_hz_before_hvs`），把 L2HC 偏好设为 48 kHz，并通过与开发者选项相同的 `A2dpService.setCodecConfigPreference(device, config)` 对当前 L2HC 设备下发 `SAMPLE_RATE_48000`（触发栈重协商，由既有 rate watchdog 观察帧输出，异常时走物理重连兜底）；关闭空间音频时恢复原偏好并重协商。HVS 开启期间即使开发者选项被切到 96 kHz，`rateTask` 也会强制纠正回 48 kHz，避免“UI 显示已开启但实际旁路”。
- SmartAudio 的 `RECORD` 枚举名是历史遗留，实际 `getMode()==3` 对应 NV 的 `MUSIC`；`LOWPOWER(4)` 未在 SmartAudio UI 暴露，仅保留给模块调试。
- 已新增的 `SpatialAudioExperienceFragment` 模式页交互依赖 `SpatialAudioRepository` 的 `J3/D` 与 `l4→q0` hook；若真机点“空间模式”无响应，优先查 `lookup_failed target=spatial_repo_set_room/get_room/set_mode`。

## 真机修复记录（极昼D，2026-12-21）
- 静态作用域 `scope.list` 加 `com.huawei.smartaudio` 后，当前 LSPosed 不会自动重导已安装模块 scope，需要手工在 `modules_config.db` 写 scope 行并重启（已完成）。
- 主页 `SpatialAudioWidget` 已出现：强制 `gs.e.h` 的 `SpatialAudioWidget` tag=1；修复 `proceedWith(thisObject,args)`；从 `X5` 实现类反射 hook `setIndHvs/setIndHvsFromMbb`；hook `SpatialAudioWidget.sc(boolean)` 强制 true 解决“设备断连”置灰。
- HVS lib/资源已推送到设备 `/data/misc/bluetooth/`，`libaudio_hvs_1_5.so` 需用 `repair_hvs_elf.py` 修复后的版本（见 `docs/hvs-port.md`）。真机已成功 `init_ok` + `enabled`。


## 2026-12-21 13:10 主页只有“高清空间音频”可点、其余功能灰显的根因与 SPP 代理修复（极昼D）

### 根因
- 真机日志与抓包证明：FreeClip 2 的经典蓝牙 SPP（RFCOMM 1101）同一时刻只接受一条连接。模块的 MBB 头追连接（`stage=mbb open_ok uuid=1101`）与智慧音频 `com.huawei.audiodevicekit.audiobluetooth.layer.device.spp` 抢同一条 SPP。
- 智慧音频启动时 SPP 建链失败（`Connect rfComm socket failed: ConnectSocketFailed... read ret: -1`），状态机打印 `Disconnected: auto reconnect false` 后不再自动重连，持续报 `Device data channel not connected!`；依赖数据通道的“音效 / 手势控制 / 头部控制 / 语音控制 / 佩戴检测”等行全部灰显，只有本地 hook 出来的“高清空间音频”卡片可用。
- 之前还发现 MBB `Session` 的读线程在远端断开/EOF 时没有置 `closed`，导致连接对象僵死、`connected=1` 假在线，用户切到智慧音频或耳机主动断开后头追会静默失效。

### 修复（`HuaweiSmartAudioBridge.java` / `L2hcMbbSpatial.java` / `L2hcFeature.java`）
1. **SmartAudio 独占 SPP + 存活心跳**：在 SmartAudio 进程 hook `SPPDevice.r0(int)`、`p0(byte[])`、`k()`，通过 `spatialStatusSync/imuReport` 同协议代理；初始化后每 1s 向蓝牙进程发送 `SMART_AUDIO_SPP_HEARTBEAT`（含 `spp_ready`）。蓝牙进程 `L2hcMbbSpatial.onSmartAudioHeartbeat()` 收到后置 6s owner 截止时间，立即关闭并让出当前 MBB SPP 会话，trackLoop 在 owner 有效期内只休眠等待。
2. **SmartAudio 自动重连**：若初次 SPP 建链失败（或状态为 0），心跳每约 2s 调一次 `SPPDevice.k()` 重试；连接中（state 1/2）给 4s 保护窗口，避免反复创建。
3. **IMU 代理**：SmartAudio 端在 `spatialMode==1` 且 SPP ready 时，经自身 SPP 发送 `2B A7`（16 版帧+OS TLV）和 `2B 58 01`；hook `p0(byte[])` 解析收到的 5A 原始帧，校验 CRC 后把合法 `2B 59` 四元数经 `SMART_AUDIO_IMU` 广播给蓝牙进程，由 `L2hcFeature` 调 `nativeSetHvsQuaternion()`。切到固定/关闭时发 `2B 58 00` 与对应 A7 状态。
4. **MBB 会话 EOF 修复**：`Session` 读线程收到 EOF/异常时 `finally { closed = true; }`，`readFrames` 在 closed 且队列空时立即返回；trackLoop 检测 `!session.isOpen()` 后 `session_eof/session_closed` 退出并重连，不再出现僵尸 session。
5. **兜底**：SmartAudio 进程退出/心跳停止 6s 后，MBB 自动恢复自己直连 SPP 做头追。

### 真机验证（2026-12-21 13:07）
- 蓝牙重启后 MBB 先连上 SPP；启动智慧音频（pid 31636）后日志：`stage=smart_audio_spp event=ready epoch=1` → `stage=mbb event=smart_audio_owner active=1` → `yield_close_session` → `session_closed`；随后 SmartAudio 通过自身 SPP 发出 `A7/58 01` 并收到 `A7 7F/58 02/AC`，`Device data channel not connected` 计数为 0。
- 截图确认：顶部电量 100%/74%、“已连接本机”亮起、高清空间音频选中“头部跟踪”的同时，“音效”“手势控制”“头部控制”“语音控制”“佩戴检测”等均恢复正常可点，不再灰显。
- 智慧音频退后台后其进程与心跳仍保持，蓝牙进程保持 `owner=1 owner_spp=1 connected=0`，不再抢 SPP。
- 待真机佩戴耳机验证：hook 日志已能收到并解析 SPP 原始帧，但当时耳机未佩戴、未产生 `2B 59` IMU 帧，尚需实戴播放确认 `stage=smart_audio_spp event=rx_imu` 与 `stage=mbb event=rx_imu_proxy` 及头追听感。


## 2026-12-21 13:30 高清空间音频开启时蓝牙重启回落 AAC 的处理（极昼D）

- 现象：13:07 重启蓝牙后 `dumpsys bluetooth_manager` 显示 `Current Codec: AAC`（44100/16bit）。日志 `stage=l2hc_autosel_check reason=codec_cb sel=false`（此时手机侧 L2HC 能力尚未经 Echo1 上报，selectable 只有 AAC）→ 随后 `sel=true cur=false`，但按 12-14 的 `kRespectPeerCodec=true` 策略输出 `stage=l2hc_auto_select ... respect_peer=1` 不抢切，于是停在 AAC。
- 处理：在 `L2hcFeature.registerAutoSelect()` 中保留 `kRespectPeerCodec=true` 给“未启用高清空间音频”场景，但当 `hvsEnabled==true` 且 L2HC 已可选、当前不是 L2HC 时，改用与 `SELECT_CODEC` 相同的 `host.selectCodec(device, 16)` 强制切回 L2HC；连接后兜底检查点扩为 `500/1500/3500/6500ms`。
- 验证：重装 APK 并重启蓝牙后 `Current Codec: L2HC`、`mCodecConfig` 为 L2HC 48000/24bit，日志 `l2hc_encoder_init 48000/480`、`hvs_keep_48k`，`HVS_MBB_STATUS` 仍为 `hvs=1 mode=1 owner=1 owner_spp=1`。手动 `SELECT_CODEC index=16` 也从 AAC 无痛切回 L2HC 48k，验证该入口在播放中可用。

## 2026-12-21 13:35 播一会音乐后无声的根因与 SELECT_CODEC 防护（极昼D）

- 现象：用户反馈“播了一会音乐之后现在没声了”。检查 `dumpsys bluetooth_manager`：`Current Codec: L2HC`、`mAudioState: 10`（播放状态），但 `A2DP Source State: Streaming: false / State Machine: Opened`，`TxQueue Counts (enqueue/dequeue/readbuf)` 停在 `2581 / 2578 / 5157` 不再增长；`AudioFlinger` 的 `AudioOut_2D5` 仍在写 PCM（网易云 AudioTrack `maxAmplitude` 非零），说明 PCM 到蓝牙 HAL 前正常，是 A2DP 流被挂起。
- 根因（bluetooth_manager 事件日志）：`13:30:22.509 SELECT_CODEC` 调试广播（当时播放中，测试切 AAC index=1）→ `13:30:22.514 A2DP Codec reconfig` → `13:30:22.538 Stream stopped BTA_AV_SUSPEND_EVT(0xf)`，之后再也没有 `START_EVT`。与 `L2hcFeature.registerRateSwitchReconnect` 注释里已记录的 ROM 缺陷一致：当前连接上原地 `setCodecConfigPreference` 会触发 reconfig→SUSPEND，而本 ROM reconfig 完成后不恢复 PCM 采集/流启动。蓝牙进程未崩溃（pid 30154 存活）。
- 处理：
  1. `CodecFeature` 增加 `vetoDebugCodecSelect(host,index)` 默认钩子；`PortRuntime` 的 `SELECT_CODEC` 接收器先询问各 feature。`L2hcFeature` 实现：当前 codec 已等于请求 index 时直接跳过；HVS 开启且当前是 L2HC 时禁止通过调试广播切到非 L2HC（避免原地 reconfig 把 A2DP 流挂死）。日志 `stage=codec_select veto=1 reason=same_codec|hvs_needs_l2hc`。
  2. `HuaweiSmartAudioBridge.handleSppMbbFrame` 对高频大帧 `0xAC` 不再逐帧打印完整 hex（原逻辑刷屏且拖慢 SmartAudio），改为 `event=rx_ac n=... bad=... last_len=...` 每 5 秒最多一条。
- 恢复与验证：重装 APK 并重启蓝牙后 `Current Codec: L2HC`、`Streaming: true`、`State Machine: Started`、TxQueue 持续增长；播放中再发 `SELECT_CODEC index=1` 输出 `stage=codec_select veto=1 reason=hvs_needs_l2hc index=1`，`Streaming` 保持 `true`，未再触发 reconfig/SUSPEND。APK sha256 `6c6d88c04f05a89503ee0f3368fbe1cee47928a5aa705281cf193c87ea8d930b`。

## 2026-12-21 14:28 本机设置“声音质量优先 / 连接稳定优先”卡片修复（极昼D）

- 现象：用户反馈本机设置里没有“声音质量优先”，此前的 hook 没有生效。
- 静态定位：`SoundPreferenceView` 里原有的 `quality_switch` 是“智能高清”，不是用户要的音质偏好；真正对应的是 `SmartHdView` 的两个单选行 `nemo_smart_hd_quality_first`（声音质量优先）和 `nemo_smart_hd_stability_first`（连接稳定优先）。非华为机没有华为 HdSdkService 回调，`SmartHdView` 在 `j5()` 后一直 GONE；且 `SoundPreferenceView.z1(ConfigBean)` 在 `ConfigBean/SoundQuality` 为空时会把整张卡片 `setVisibility(8)`，而本机设置卡片列表由 `audio_param`/服务端配置下发，若缺少 `smart_radiobutton` 卡片，`SoundPreferenceView` 根本不会被创建，所有针对子视图的 hook 都不会触发。
- 处理（`HuaweiSmartAudioBridge.installQualityHooks`）：
  1. `SoundQuality.isSmartHdInQualityActivity()` 强制 true、`isNeedHideHeadSetsSmartHDOnOtherPhone()` 强制 false；不再把 `isSupportSmart` 强行置 true。
  2. 新增 `SoundPreferenceView.j5(Bundle)` 和 `z1(ConfigBean)` 兜底：进入后即使整张卡片被隐藏也强制 VISIBLE，定位 `sound_smart_hd` 并用当前设备 mac/productId 反射调用 `SmartHdView.j5(Bundle)`，0/300/900ms 多次刷新。
  3. 新增 `SmartHdView.j5(Bundle)` 和全部 `void(int)` / `void(int,boolean,int)` 状态回调（当前版本 n=5，含 e1/u4/A1/h2/w1）的本地渲染 hook：强制视图和两个单选项可见可点、`setCheckedState(qualityPreferred/!qualityPreferred)`、清空 `f15850q` gate、显示父容器 `quality_title`。
  4. 新增 `mp.e.Rh(String,boolean,boolean)` hook：点击单选行时不再走华为 MBB，改为写入 `codecinjector_smart_audio` 的 `quality_preferred` 并发送 `ACTION_QUALITY_SET` 给蓝牙进程，同时刷新单选项；日志 `stage=smart_audio_quality event=user_set preferred=... src=smart_hd`。
  5. 新增 `AudioGroupView.m(boolean, SettingsCardGroupBean, bc.a)` 前置检查：日志打印每个卡片组的 `group_cards tag=... types=...`；若服务端下发的组里没有 `smart_radiobutton` 卡片，则用反射构造一张 `type=smart_radiobutton`、`tag=smart_hd_non_huawei` 的 `BaseCardBean` 追加到该组（1.5s 去重），保证 `SoundPreferenceView` 一定被创建；已日志确认 `group_inject`。
- 构建与安装：`BUILD SUCCESSFUL`，`adb install -r` 成功，APK sha256 `145b10433ddff346a8a2e967af26845933b28fd8066b73a41996c0f51484ec5c`。14:24 重启 SmartAudio 后日志确认 `inline_hook`、`inline_z1_hook`、`group_hook`、`state_hooks n=5`、`smart_hd_j5`、`smart_hd_rh=mp.e.Rh` 全部安装。
- 验证：手机处于图案锁屏，无法在真机界面实际点击；用 root 启动带合成 `audio_param` 的 `DetailSettingsActivity` 验证了 `group_cards tag=quality types=smart_radiobutton` 以及缺少卡片时的 `group_inject`。待手机解锁后打开本机设置确认卡片显示、两项切换、日志 `user_set` 与 `quality_preferred` 持久化。

- 2026-12-21 14:28 真机解锁验证通过：本机设置 → 音质偏好卡片正常显示“连接稳定优先 / 声音质量优先”两项；首次点“连接稳定优先”日志 `user_set preferred=false` → 蓝牙 `applied preferred=false mode=1 entries=6`；再点“声音质量优先”日志 `user_set preferred=true` → 蓝牙 `applied preferred=true mode=3 entries=6`，`codecinjector_smart_audio.xml` 最终 `quality_preferred=true`。当前蓝牙 `Current Codec: L2HC`、`Streaming: true`、`State Machine: Started`。

## 2026-12-21 15:50 回连后声音回落到扬声器的根因、修复与真机验证（极昼D）

- 现象：耳机回连后若先协商 AAC，`L2hcFeature` 的 `conn+500 hvs_force=1` 会立即调用 `host.selectCodec(device,16)` 在原地把 AAC 切到 L2HC；蓝牙栈 reconfig 虽然成功，但小米 `MiAudioPolicyManager.handleDeviceConfigChange()` 在设备连接上报时失败：`Hal2AidlMapper setDevicePortConnectedState Failed`、`APM ... error enabling connection state: -38`、`A2DP ... codec=AUDIO_FORMAT_(2130706432)`（`0x7F000000`），随后 A2DP 被移出音频策略，结果 `Current Codec: L2HC` 但 `State Machine: Opened`、`Streaming: false`、`STREAM_MUSIC Devices: speaker(2)`。15:42 日志见 `tmp\logs\all_1542.txt`。
- 修复（`L2hcFeature.registerAutoSelect`）：HVS 开启且当前非 L2HC 时不再原地 reconfig，而改为安全重连流程：
  1. 从 `getCodecsSelectableCapabilities()` 选取 L2HC 候选并以 `BluetoothHost.codecConfig(candidate, sampleRateBit(savedRateHz()))` 缓存配置，记 `hvs_reconnect_repair=1` 后调用 `host.disconnectA2dp(device)`；同一 addr 15s 冷却，避免反复断连（`hvs_repair_skip_recent=1`）。
  2. A2DP 进入 `STATE_DISCONNECTED` 时（若为 repair pending），延迟 800ms 在断开状态写入 L2HC preference（`repair_pref_set`），再调用 `host.connectA2dp(device)`（`repair_connect_sent`），使耳机从初始协商就直接走 L2HC，避开运行中 AAC→L2HC 的 APM 动态改配缺陷；若重连仍回落 AAC，则冷却期内保留 AAC（能正常出声，不出扬声器）。
- 真机验证：新增调试广播 `io.github.wxxsfxyzm.codecinjector.action.HVS_RECONNECT_TEST`（复用同一 `hvsRepairPending` 流程，用于不依赖真实回连时序地验证机制）。实机日志依次 `repair_test disconnect_sent addr=C0:E5:79:96:48:4E cfg=true` → `repair_disconnected` → `repair_pref_set` → `repair_connect_sent`，约 8 秒后 `Current Codec: L2HC`、`Streaming: true`、`State Machine: Started`、`STREAM_MUSIC Devices: bt_a2dp(80)`，未再出现 APM -38 与扬声器回落。验证后已恢复用户原先的空间音频关闭状态（`spatial_mode=0`）。
- 头部追踪未解决（上下文）：SmartAudio SPP 代理发出 `2B A7`（已改为携带 `resolveHarmonyVersion()`=4.2 TLV）与 `2B 58`，耳机回复 `5A 00 06 00 2B 58 02 01 00 0B 78`（成功），但会话内 `rx_imu` 始终为 0，从未收到 `2B 59` 帧；仅见周期 `0x25`（13 字节）与 `0xAC` 大帧（约 148 字节）。AAM16 的 `wy.b.j1/k1`、`m00.b` 与模块协议一致，怀疑 FreeClip 2 的 IMU 上报还依赖 L2HC 3.0/4.0 或未捕获的华为侧 feature 握手，需同款耳机在华为手机上的完整抓包或低码率 L2HC 3.0 验证。
- 当前 APK sha256：`44b550dd2a0fa7e35e6b5cdf5600e0016cb9f20ece85f65ebe3f00402dacb21b`。

## 2026-12-21 19:10 补充：AAM16 iConnect/MBB 与 2B 59 裸包兼容（极昼D）

- AAM16 的 MBB 发送统一走 `v5.f.x()`（`y5.d` IConnectDevice），SPP 只是兜底；iConnect 由系统 `iConnect.apk` / Huawei Nearby SDK 承载，vdex 里可见 `0000FD9A`、`0000FDEE`、`BluetoothNearbySocket`、`LINK_TYPE_BLE/BR`。
- AAM16 `w5.i.U()` 在 iConnect 裸流里直接识别 `2B AC` 与 `2B 59 01 04`（IMU 四元数高频包，26 字节、无 5A 帧头/CRC）；`SpatialAudioApi.N0` 解析其中 TLV1 order(4B LE) 和 TLV2 quat(16B 四个 LE float)。
- 模块已在 `L2hcMbbSpatial.java` 和 `HuaweiSmartAudioBridge.java` 补齐裸 `2B 59` 识别与标准帧包装；`HvsBleProbe.java` 新增 BLE 广播扫描（`HVS_BLE_PROBE --ez scan true`），用于确认 FreeClip2 的 BLE 地址及 FD9A/FDEE GATT 通道。详见 `docs/hvs-port.md` 最新章节。
## 2026-12-22 09:10 补充：HVS 59 通道已定位到 Nearby/iConnect 方向（极昼D）
- 真机验证：FD9A 是 iConnect TrustPair SPP（耳机连接后主动发 `5A 00 03 00 01 06 3E BD`，但不响应 2B 5A/A7/58，也不会发 2B 59）；FDEE 是 Nearby CloseRange 信标 UUID（无 SDP RFCOMM 记录）；BLE GATT 直连 147 超时。
- 反编译 Mate80P 固件：iConnect 数据依赖 `com.huawei.nearby.NearbyProvider`（HwNearby.apk + HwDDMP.apk + nearbysdk.jar），Nearby BR 通过动态 RFCOMM port（`createRfcommSocket(int)`）建立，而非 UUID SPP。
- 详细分析、真机日志与下一步选项见 `docs/hvs-port.md` 章节“2026-12-22 09:10 复盘：FD9A 是 iConnect TrustPair SPP、FDEE 是 CloseRange 信标；HVS 59 通道仍未打通（极昼D）”。

## 2026-12-22 12:05 补充：59 的真实通道是 HID Interrupt（PSM 0x0013），模块已加 HID 报告 hook（极昼D）
- btsnoop 证实 2B59 走耳机主动建立的 HID Interrupt L2CAP 通道（CID 0x5E，payload A1 + 2B 59 ...，report id 0x2B 未在 HID 描述符中声明），并非 SPP 1101 或 Nearby/iConnect；A2DP 停流时 2B59 同步停止（所有 59 帧距 A2DP 包 ≤21.7ms），所以之前无音乐测试收不到 59。
- 已在蓝牙进程加 native inline hook ta_hh_co_data（_Z14bta_hh_co_datahPht，来自 .gnu_debugdata）直接解析 2B59 并调用 l2hc::hvs::set_quaternion；实现见 codec-l2hc/src/main/cpp/hvs_hid_hook.cpp，构建已通过，APK sha256 3113f929fca4ba84eeec56e95b20a05d9f9320475c7db2f2cb2454ed8b6d06a4，真机待安装/验证。