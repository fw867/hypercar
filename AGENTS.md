# 项目约定

## 本地编译、安装与版本号

- 本地准备重新编译并安装 APK 时，同步更新仓库根 `version.properties`：显示版本 `versionName` 的末段和安装编号 `versionCode` 各递增一次。本地和 CI 始终读取这一份文件，不另设本地版本号。
- **同一批未提交改动只升级一次。** 编译前对照 `HEAD` 检查该文件，包括暂存区和未暂存的修改；两项版本值已经升级，就沿用当前版本。该批改动提交前，即使继续修改代码、修复编译错误、多次编译或覆盖安装，也不再加号。仅修改注释不算已经升级版本。
- 当前改动提交后，下一批需要编译安装的新改动再升级一次。仅修改文档、运行测试或 CI 重跑，不因此增加版本号。
- 编译验证通过后自动覆盖安装到已连接的 HyperCar 手机，保留应用数据和配对记录。手机未连接时明确说明安装未完成。
- 发布时随代码一起提交版本文件；CI 不自行递增版本，也不覆盖已由其它提交使用的发布标签。
- 未经用户明确要求，不自行提交或推送代码。

## 浏览器投屏（Web Cast）

改动 `app/src/main/java/**/webcast/`、`app/src/main/assets/webcast/`、`BrowserCastSection` 或相关集成点前，
先读 **[docs/WEB-CAST.md](docs/WEB-CAST.md)**（架构、协议、背压与自愈、验收范围），并随改动同步更新。

- 改前端后至少跑：`node --check app/src/main/assets/webcast/app.js`；涉及触摸/按钮的改动要用触屏模拟
  （CDP `setTouchEmulationEnabled`）验证，headless 默认走非触屏分支；除「主页」HTML 按钮和地图卡片外，
  还要验证**首页 Compose 按钮**（如音乐卡片「选择应用」）与**子页的「主页」返回**（设置/应用页）；
- 触摸/按键走 **app 侧分发**：`CarUiCaster.dispatchIndependentTouch` 与 `onConsoleKey` → `CarHomeWindow.dispatchConsoleKey`
  （BACK 经 `backDispatcher` → Activity 的 `onBackPressedDispatcher`）；不要用 `SpikeShell.touchEvent` 注入虚拟屏——
  首页 Compose 与子页按键收不到；
- 文本消息统一由 `BrowserCastProtocol` 解析后按 `t` 分发；**不要用子串匹配**：按键 `{"t":"key","k":...}` 与关键帧请求
  `{"t":"keyframe"}` 曾因 `contains("\"t\":\"key\"")` 冲突，主页/返回/方向键全部被吞；
- 浮层 `#float/#hud/#pinLayer/#hint` 要互相不遮挡；「主页 / 全屏 / 声音 / 调试」统一放可收起、可拖动的 `#float` 工具条，
  新增按钮加到 `#floatPanel`，不要另起固定浮层；
- 视频按 **150ms 攒片**（`Fmp4Muxer(maxFragmentHoldMs)`），分片可从 P 帧开始，`0x05`=关键帧起始 / `0x02`=非关键帧起始；
  `WebCastHub` 后台线程负责静止尾帧 flush（空闲 ≥800ms）；样本时长（含异常 PTS 差与「下一帧触发封片」）硬上限 1s。
  背压是「切流」：视频积压 8 片丢旧音视频并等关键帧（Hub 立即请求 IDR），音频积压 48 片丢新片；新客户端/INIT 变化也等关键帧；
- **每个新客户端注册都要主动出 IDR**：`WebCastServer.Listener.onClientJoined(continued)` 在首个/接管刷新/宽限期重连时都回调；
  `WebCastHub` 在注册回调里立即请求 IDR（不能只在 emit 时请求——全屏地图静止没有新帧；按 0.5s 最小间隔限流，
  不要把限流清零，防止重连风暴刷大 IDR），随后补发音频档位；`stop()`/`registerClient` 在 `clientsLock` 内原子迁移；
  暂停中的会话/新页面不再依赖 `startSessionGranted` 的 `requestKeyFrame`。全屏地图 `requestKeyFrame` 必须
  `mapCaster.requestSyncFrame()` + `mapOverlay.refreshFrame()`（`MapKeyframeRefresh`），只打同步帧标记不会产帧；
- 浏览器只记 `0x05` 分片的 `keyTimes`，seek 只跳关键帧；**落后优先用 `playbackRate` 轻微加速追平（≤1.30x，不 seek 不闪屏）**，
  硬阈值 `SEEK_LAG=4.0` 才跳关键帧（目标 ≥ `buffered.start+0.05`，`keyTimes` 随 remove 同步裁剪）；**纯数据断供/冻结不请求 IDR**，
  落后且无关键帧可跳时才发 `{"t":"keyframe"}`（服务端 3s 限流）；卡住 ≥1.5s 自愈、≥5s 重连 WS；
  **源端静止**必须已有可播缓冲（无缓冲不是静止：首帧等待 2.5s 后周期请求 `keyframe`、8s 自愈重连）；
  `diag` 有 `idle`/`wf`/`rate` 字段；
- **音频不要按视频 lag 频繁换档**：自动档固定 Opus 96k（链路停顿时降 48k），20s 冷却、不自动升档
  （换档=重建音频 MediaCodec，实测 10 分钟 9 次重启 → 音频断断续续）；省流档只提供 Opus 24k；
  已移除 FLAC 与不可达的 Opus 160/省流 48k（`BrowserAudioEncoder`/`BrowserCastAudioPolicy`/设置 UI/前端 codec 2）；
  新浏览器接入沿用合法档位避免重启；浏览器音频抖动缓冲目标 180ms/上限 800ms，超限丢弃新段（不要归零排期与旧节点重叠）；
  策略在 `BrowserCastAudioPolicy`；
- **新客户端时间轴归零**：`Listener.onClientJoining()`（`replayInit` 之前）→ `WebCastHub.resetClientTimeline()` →
  `Fmp4Muxer.resetTimeline()`（清 pending、`nextBaseTimescale=0`、`streamStarted=false`，保留 init 缓存）：reset 后 P 帧丢弃，
  首个交付分片必为 IDR 且 `tfdt=0`；否则运行中会话被新页面接管时 MSE `currentTime=0` 卡在 buffered 之前数秒；前端 `SYNC`（>0.05s）兜底；
- **视频源切换（首页 ↔ 全屏地图/恢复首页）必须只认关键帧**：`CarUiCaster.notifyVideoSourceSwitch` → Controller →
  `WebCastHub.awaitKeyframe`：在 **muxer 之前**丢新源 IDR 前的 P 帧（800ms 无 IDR 再请求），**不要**用服务端
  `awaitingKeyframe` 拦（会把旧源 pending 分片一起丢 → `tfdt` 空洞/误判链路停顿/降音频）；`SpikeCaster` admission 同样要求关键帧；
- **首页窗口不能丢**：`CarHomeActivity` 有 root BACK 兜底（不结束首页 Activity），`onDestroy` 在投屏仍运行时通知
  `CarUiCaster.onHomeActivityDestroyed` → `ensureHomeWindow` 防抖重拉（`requestKeyFrame`/`onConsoleKey`/`resumeHomeVideo` 也会触发）；
  manifest 的 `configChanges` 覆盖 keyboard/navigation/density/fontScale/touchscreen，避免切换应用时重建首页；
- **音频/会话状态属于当前会话**：静音 `audioSuspended`、`audioUnsupported`、`BrowserAudioEncoder.unavailable` 在
  `start/stop`、`Hub.start/stop`、新客户端接入时复位（新页面默认未静音）；档位在 `start()`/用户切设置时回默认，新客户端接入时
  仍在允许范围内则沿用（不重启编码器），否则回默认；不要让它们跨页面泄漏；
- **生命周期**：`BrowserCastSessionGeneration` + 会话锁管理代际/启动中/会话安装（旧协程收尾不得清新启动、stop 后不得装回）；
  控制器 startSession/startSessionGranted 都校验 `WebCastHub.running && clientCount>0`；`pendingStart` 可取消；
  `CarUiCaster.startForBrowserCast/startForYadea` 用 `CastSourceLaunch` 保证异常/未运行时清理 sink 与 `browserCastActive`；
- `BrowserCastService` 在 `onCreate()` 里发布前台通知（满足 FGS 5s 合同，启动后立刻停止也安全）；`stop()` 用 `stopService`；
- 编码器 `KEY_I_FRAME_INTERVAL` 在 OMX qcom 按**帧数**生效（静止界面 2–5fps → 自然 GOP 10–20s），不要假设 1–2s 有关键帧；
  `df/tf` 在部分车机浏览器恒 0，看 rVFC 帧间隔（阈值 1.5s；静止界面 250–500ms 正常）；
- 画面源复用 `CarUiCaster.startForBrowserCast` 独立 sink 路径，**不要**另建自有 Presentation（会绕过地图初始化）；
  与 CarPlay / 雅迪互斥：`HyperCarRepo`（`automaticConnectionAllowed` / `keepIdleIdentity` / `startAutomaticListening` /
  `connect` / `selectHeadUnitProfile` / `setProjectionTarget`）与 `CarUiCaster.start`/`startForYadea` 都有守卫；
- 卡片、通知、音频设置与错误文案放 `res/values*/webcast_strings.xml`（中英双语，`AppLanguageResourcesTest` 校验键集/格式参数），
  不要硬编码中文；`BrowserCastService` 通知 id 独立（不占 CarPlay 待机 1 / 雅迪 8888），`START_NOT_STICKY`；
- 自适应阈值按实测 `lag` 基线校准（稳态约 0.3–0.7s；历史教训：150ms 永远达不到，450ms 阈值会把稳态当拥塞）；
- 合上游后先重编 Rust（`jniLibs` 不入库）再装包。
