# 浏览器投屏（Browser Cast）

> 车机只需要一个浏览器：打开手机上的内置地址并输入 PIN，就能看到 HyperCar 的自绘车机界面，支持触控与声音，
> 不依赖蓝牙 / USB / CarPlay / MFi。本文档描述当前实现、协议与验收范围；实现随代码同步维护。

## 1. 总体结构

```
浏览器（车机 Chrome） ⇄ WebCastServer（手写 HTTP + RFC 6455 WS，端口 18080）
                              │
                        WebCastHub（攒片、广播、关键帧请求、音频编码）
                              │
              CarUiCaster.startForBrowserCast（复用自绘 UI 独立 sink 链路）
               ├─ 虚拟屏 + 编码器（SpikeCaster，H.264 1280×720@30，上限 2.8 Mbps）
               └─ 音频（BrowserAudioEncoder：Opus / PCM）
```

- **启动入口**：首页选中「浏览器接收端」档案时显示 `BrowserCastSection` 卡片（替代「等待上车」卡）。
  卡片负责地址、PIN、状态与启停；启动走 `BrowserCastController.startWithService`：先监听端口，成功后才拉起
  `BrowserCastService` 前台保活服务；失败（端口占用等）返回可展示的本地化错误文本，不会崩主线程。
- **按需出画面**：没人连浏览器时不启动编码器/虚拟屏；首个浏览器连接后才启动画面源，最后一个断开后宽限 20s 拆除。
  画面源启动失败（返回错误文本，而不是抛异常）时会通过页面提示层告知浏览器。
- **任意客户端接入都要处理**：`WebCastServer.Listener.onClientJoined(continued)` 在**每次**客户端注册时回调
  （首个、接管/刷新、宽限期重连）。`WebCastHub` 在客户端注册回调里按 0.5s 最小间隔**立即**请求一次 IDR
  （不把限流清零，防止重连风暴；也不依赖「有新分片 emit」——全屏地图静止时根本没有新帧），随后补发当前音频档位；控制器同步音频协商状态
  或安排启动画面源。会话代际状态机 `BrowserCastSessionGeneration` + 会话锁保证：旧启动收尾不会清掉新启动、
  已停止的会话不会被装回、`stop()` 会作废延时重建/启动任务。
- **失败清理**：`CarUiCaster.startForBrowserCast/startForYadea` 经 `CastSourceLaunch` 包装——`start()` 抛异常
  （如编码候选全失败 `EncoderFallbackExhausted`）或返回未运行时都清掉 `browserCastActive`/独立 sink；
  `BrowserCastSession.stop()` 只要任一侧仍持有状态就显式 `stopForBrowserCast()`；控制器异常分支也调用 `next.stop()`。
  - **首页窗口恢复**：`CarHomeActivity` 注册 root Back 兜底（消费 BACK、不结束首页 Activity）并在 `onDestroy` 通知
    `CarUiCaster.onHomeActivityDestroyed`；`CarUiCaster.ensureHomeWindow` 防抖重拉首页（`requestKeyFrame`/`onConsoleKey`/
    `resumeHomeVideo` 也会触发），恢复后请求 IDR。全屏应用切换/系统回收导致 `home=null` 时不再永久黑屏与首帧等待循环。
  - **BACK 路由**：`CarHomeActivity` 接线 `backDispatcher` → `onBackPressedDispatcher`（浏览器投屏/雅迪自绘共用）；
    CarPlay 的 `Presentation` 路径不接线，仍走 `superDispatchKeyEvent` 回退；Compose `BackHandler` 为预期机制。
  首连后「等 hello 400ms 再启动」的延时任务保存为 `pendingStart`，在停止、最后客户端断开、启动完成时统一校验
  「服务在监听且仍有客户端」，并可在 `stop()`/`onLastClient()` 取消——避免用户 200ms 内点停止后延时任务反向拉起
  `CarUiCaster`（旧实现会泄漏画面源且 `browserCastActive` 永久拦截 CarPlay/雅迪）。
- **与 CarPlay / 雅迪互斥**：
  - 选中浏览器档案时 `selectHeadUnitProfile` 会立即停掉 CarPlay 待机监听/通知，且 `automaticConnectionAllowed`、
    `keepIdleIdentity`、`startAutomaticListening`、`connect()` 都对浏览器档案关闭（不注册 SDP、不拉起会话）；
  - 浏览器投屏运行中，切换车机档案或投屏目标返回「请先断开/先停止」；`CarUiCaster.start` 与 `startForYadea`
    也对 `browserCastActive` 做最后一道拦截；
  - 反向同样有守卫：雅迪自绘来源持有会话（`HyperCarRepo.yadeaSourceOwned`）时 `CarUiCaster.startForBrowserCast`
    拒绝抢占；`BrowserCastSession` 只把 `CarUiCaster.browserCastActive && CarUiCaster.running` 视为本投屏会话
    （不会误认其它来源的 running，也不会在启动被拒时误停雅迪）。
- **前台服务**：`BrowserCastService` 用独立通知 id（不占 CarPlay 待机 1 / 雅迪 8888）、`connectedDevice` 类型、
  `START_NOT_STICKY`；通知栏「停止」走 `ACTION_STOP` 真正停控制器、释放 WakeLock、撤通知；卡片/`stopWithService`
  直接 `stopService`（不再 `startService(ACTION_STOP)` 瞬建空服务，`onDestroy` 兜底停控制器）；**`onCreate()` 里就
  发布前台通知**（满足 `startForegroundService()` 后 5s 内 `startForeground()` 的 FGS 合同；过期启动/启动后立刻停止
  也走同一条已入前台路径，不会触发 `ForegroundServiceDidNotStartInTimeException`）；`startForeground` 失败会回滚
  停掉投屏；`onConfigurationChanged` 刷新通知文案；视图数变化 1s 内更新通知。
- **鉴权**：每次启动服务用 `SecureRandom` 生成新的 6 位 PIN（停止时清空）；`/auth?pin=` 预检 + WS 升级时校验；
  比较用常量时间，空 PIN 一律拒绝；日志不输出明文 PIN。页面把 PIN 存 `sessionStorage`，URL 保持干净。
- **设置联动**：设置页切换音频档位会即时调用 `onAudioPreferenceChanged()`（投屏运行中不必重启）；投屏运行中
  设置页把「已连接」并入 `BrowserCastController.serving`，档案/投屏目标/画面源切换按钮置灰并提示先停止。
- **音频会话状态**：静音（`audioSuspended`）、浏览器解不了的编码（`audioUnsupported`）、编码器 `unavailable`
  属于**当前会话/当前浏览器**：`start()/stop()` 复位；新客户端接入时复位静音与不可用能力（新页面默认未静音、能力以
  当前浏览器为准）。档位在 `start()`/用户切换设置时回到设置默认；新客户端接入时若当前档位仍在设置范围内则**沿用**
  （不重启音频编码器），否则回默认。避免旧实现里「静音/audioFail 跨页面泄漏」导致新页面永久无声或永远退回 PCM。

## 2. 协议

**HTTP（仅 GET）**：`/`、`/index.html`、`/app.js`、`/style.css`、`/health`（`ok`）、`/auth?pin=XXXXXX`（200/403）、
`/ws`（WebSocket 升级，校验 `pin`）。页面不设限，数据通道必须带 PIN。

**WS 二进制（首字节类型）**

| 类型 | 名称 | 载荷 |
| --- | --- | --- |
| `0x01` | INIT | fMP4 init（ftyp+moov），新客户端/参数集变化时补发 |
| `0x02` | MEDIA | fMP4 媒体分片（moof+mdat），**可从 GOP 中间开始**（首样本 P 帧） |
| `0x05` | MEDIA_KEY | fMP4 媒体分片，**以关键帧（IDR）开头** |
| `0x03` | AUDIO_FORMAT | 9 字节：`codecId(1)` + `sampleRate(4 BE)` + `channels(4 BE)`；0=PCM、1=Ogg Opus |
| `0x04` | AUDIO | 音频分片（按当前 codecId 解释；Ogg Opus 每片自包含容器头，供 `decodeAudioData`） |

**WS 文本（JSON）**

| 方向 | 消息 | 说明 |
| --- | --- | --- |
| 浏览器→手机 | `{"t":"hello","w":1920,"h":1080}` | 上报屏幕物理像素；尺寸变化时重发 |
| | `{"t":"touch","a":"down\|move\|up\|cancel","x":0.5,"y":0.3,"id":0}` | 归一化到视频画面（扣黑边） |
| | `{"t":"key","k":"home\|back\|up\|down\|left\|right\|select"}` | 按键（`home`/`back` 映射 `CarConsoleKey.BACK`） |
| | `{"t":"lag","ms":210}` | 画面缓冲领先量（每秒一次，自适应信号） |
| | `{"t":"mute","on":true}` | 浏览器静音 / 取消静音（手机端停发/恢复音频） |
| | `{"t":"audioFail","codec":1}` | 解不了该编码 → 降级 PCM |
| | `{"t":"ping","ts":123}` | 服务端回 `{"t":"pong","ts":123}` |
| | `{"t":"diag",...}` | 每 3s 浏览器诊断（字段见 §6） |
| | `{"t":"log","m":"…"}` | 页面事件日志（同类 1s 限流） |
| | `{"t":"keyframe"}` | 按需请求 IDR（服务端 3s 限流）；**与按键 `key` 严格区分** |
| 手机→浏览器 | `{"t":"error","m":"…"}` | 失败原因（页面提示层展示） |
| | `{"t":"replaced","m":"…"}` | 被新窗口接管 |
| | `{"t":"audio","label":"Opus 96k"}` | HUD「音频」行 |

消息统一用 `JSONObject` 解析后按 `t` 精确分发（`BrowserCastProtocol`）；**不要用子串匹配**——历史回归中
`{"t":"key","k":"home"}` 曾被 `contains("\"t\":\"key\"")` 的关键帧分支吞掉，导致全屏地图/子页无法返回。

## 3. 视频链路

- **H.264 → fMP4**：`Fmp4Muxer` 纯 JVM 实现（init：ftyp+moov+avcC+SPS 解析；分片：moof+tfdt+trun+mdat；90kHz）。
- **150ms 攒片**：同一 GOP 内攒到 `FRAGMENT_MAX_HOLD_MS=150ms` 后，**等下一帧到达**、用其 PTS 给上一片最后一帧算
  精确时长再封片；关键帧一定封上一片并开新片。分片约 150–300ms（低帧率静态界面约 1 帧/片）。
- **合成时间轴**：每片起点 = 上一片结束，片内样本按真实 PTS 差排，`tfdt` 不依赖编码器绝对 PTS；因此定时 flush
  也不会在 MSE 时间轴上留下空隙/重叠。`trun.sample_flags` 按分片首样本如实标同步/非同步。
- **服务端生命周期**：`WebCastServer.stop()` 与 `registerClient` 用同一把 `clientsLock` 完成「关闭入口 + 快照/新增客户端」，
  避免 WS 升级线程在 running 检查之后、客户端清理之前把新连接加进已停止的服务（泄漏 socket/线程）。
- **发送顺序（INIT 必须先于媒体）**：首帧带 SPS/PPS 时 `initSegment()` 在 `push` 之前恒为 null，因此 Hub 在
  `push` **之后**立刻下发 INIT；参数集中途变化时顺序为 `INIT_old → 旧分片 → INIT_new → 新 IDR 分片`
  （旧分片发出时 `lastInit` 仍是旧 INIT，无需重发）。`flushLoop` 的 idle flush 前也会兜底发 INIT，
  `WebCastHubTest` 用回环 WS 客户端断言「首帧 = 0x01、随后才是 0x05」。
- **新客户端时间轴归零**：`WebCastServer.Listener.onClientJoining()`（在 `replayInit`/加入 clients **之前**）→
  `WebCastHub.resetClientTimeline()` → `Fmp4Muxer.resetTimeline()`（清 pending、`nextBaseTimescale=0`、`streamStarted=false`，
  保留 SPS/PPS/init 缓存）：reset 后 P 帧一律丢弃，**首个交付分片必为关键帧且 `tfdt=0`**；避免新页面 MSE `currentTime=0`
  却收到运行中会话几十~几百秒的 `tfdt` → 卡在 buffered 之前数秒（实测 98s 时间轴导致 4s 冻结/seek/音频误降档）。
  浏览器侧 `manageBuffer` 另有 `SYNC` 兜底（`buffered.start > 0.05` 且 `currentTime < start-0.03` 时直接对齐，不计 seek/冻结）。
- **视频源切换只认关键帧（在 muxer 之前拦）**：首页 ↔ 全屏地图（或恢复首页）时，`CarUiCaster.notifyVideoSourceSwitch` →
  Controller → `WebCastHub.awaitKeyframe`：Hub 在 **muxer 之前**丢弃新源 IDR 前的 P 帧（`annexBHasIdr` 检测），
  800ms 仍无 IDR 会再请求编码器 IDR；旧源 pending 的最后一个合法分片照常随新 IDR 封出并发送。**不能**改由服务端
  `awaitingKeyframe` 拦（那会把旧源 pending 分片一起丢掉 → `tfdt` 空洞 → `br>1`/误判链路停顿/降音频），
  `SpikeCaster` 的 `VideoFrameAdmission` 同样要求关键帧；避免跨编码器参考帧花屏/绿屏。
- **静止尾帧 flush**：`WebCastHub` 的后台线程每 100ms 检查 muxer 待输出样本；空闲 ≥800ms 就 flush。
  空闲时间只用**入队时钟** `nowUs`（`System.nanoTime()/1000`，`push(frame, ptsUs, nowUs)`）相减，不拿媒体 PTS
  与系统时钟相减（编码器 `presentationTimeUs` 不保证同纪元）。最后一段时长取 `min(上一帧间隔, 250ms)`
  （单帧分片退回默认 ~33ms）——合成时间轴保证下一片紧贴末尾、不留 MSE 空隙；短尾帧让静止后第一次点击
  不用等 800ms 尾帧播完。阈值 800ms 大于 2fps 的正常间隔，不会拖慢慢帧界面。
- **样本时长硬上限**：片内相邻帧 PTS 差与「下一帧触发封片」的尾样本时长都截到 **1s**（`MAX_SAMPLE_DURATION_US`）。
  正常 2fps（500ms）间隔不受影响；进程被冻结/系统休眠后异常大的 PTS 差不会把 `tfdt` 推向数小时后
  （否则 MSE 出现巨大 gap/长时间黑屏）。
- **关键帧**：浏览器投屏的 `KEY_I_FRAME_INTERVAL=2s`，但 OMX qcom 按**帧数**解释它——静止首页 2–5fps 时自然 GOP
  可达 10–20s。因此不假设「1–2s 必有关键帧」，而是按需请求 IDR：浏览器落后且缓冲里没有更靠后的关键帧
  （`{"t":"keyframe"}`，3s 限流）、时间轴出现缺口（5s 限流）、服务端切流/INIT 变化（Hub `needsKeyframe`）、
  **任意新客户端接入**（`onClientJoined`：按 0.5s 最小间隔请求，接管/刷新即时出 IDR；不把限流清零，
  防止持有 PIN 的客户端用重连风暴无限强制大 IDR）；浏览器首帧等待超过 2.5s 也会按 2.5s 间隔请求 `keyframe`。
  请求统一走 `CarUiCaster.requestKeyFrame()`：首页分支 `refreshFrame()`；**全屏地图分支同时
  `mapCaster.requestSyncFrame()` 与 `mapOverlay.refreshFrame()`**（`MapKeyframeRefresh`）——静止地图只打同步帧标记
  不会产生新帧，必须强制 overlay 刷一帧才能真正出 IDR。
- **码率**：浏览器投屏上限 2.8 Mbps、下限 800 kbps；画布按 `hello` 屏幕尺寸与编码计划推导（上限 1920×1080）。
- **全屏地图静止**：进入全屏地图瞬间主动 `overlay.refreshFrame()`（`CarUiCaster.isYadeaSource` 也适用）以立刻出首个
  IDR；此后地图停稳时编码器可以**合法地不出新帧**（没有 `CarHomeWindow` 心跳保底），由浏览器侧识别为源端静止（见 §5）。

## 4. 背压与发送

每客户端独立发送队列（容量 512）+ 音视频积压计数：

- **视频积压 ≥ `MEDIA_BACKLOG_LIMIT=8` 片**（约 1.5–2.5s）→ 丢掉队列里已积压的全部音视频（保留 INIT/文本），
  进入 `awaitingKeyframe`，由 Hub 请求编码器出 IDR；被丢帧计入 `droppedFrames`。
- **新客户端 / INIT 变化**也进入 `awaitingKeyframe`（只发关键帧起始分片，直到下一个 IDR）。
- **音频积压 ≥ `AUDIO_BACKLOG_LIMIT=48`** 片时丢新片；音频队列不会挤掉视频控制帧。
- 日志：`发送统计 #1 队列=…(视频… 音频…) 已发=…KB 写阻塞=累计…/最大…/慢写…次 丢弃=视频…/音频… 切流=…`；
  写阻塞 ≥200ms 单独记事件，切流/等到关键帧各有日志。

## 5. 浏览器播放（`assets/webcast/app.js`）

- MSE 播放 `0x02/0x05`；`0x01`（INIT 变化）重建 MSE；`mdhd` timescale 从 INIT 读取（90000 或样本的 15360）。
- `0x05` 分片 append 成功后把 `tfdt` 记入 `keyTimes`（关键帧时间轴）；seek 只跳关键帧。
- **追平不闪屏**：`CATCHUP_LAG=1.5s` 起用 `playbackRate` 轻微加速（1.0→≤1.30x，按领先量渐进）追平，
  回落到 `CATCHUP_EXIT=0.6s` 内恢复 1x；只有落后超过硬阈值 `SEEK_LAG=4s` 才跳「≤ end−0.15 且 ≥
  `buffered.start+0.05` 的最近关键帧」（不跳缓冲外/旧区间；没有更靠后的关键帧时发 `{"t":"keyframe"}` 等新 IDR，
  2s 限流）。旧 `SEEK_LAG=1.5s` 在稳态领先 0.6–1.3s 时每 10–20s 触发一次 seek → 闪屏/`EV waiting` 循环。
- 缺口（`buffered` 多段且相邻/首段已过期）提前 `GAP_AHEAD=0.8s` 跳到缺口后新区间内的首个关键帧；`keyTimes`
  随 `SourceBuffer.remove` 同步裁剪（`pruneKeyTimes(keepFrom)`），避免跳到已删关键帧/GOP 中间导致绿屏。
- 诊断：`diag` 增 `rate`（当前播放速率）、`ad`（音频排队超限丢弃段数）、`au`（音频欠载次数）；
  `__webcastStats` 增 `playbackRate/audioDropped/audioUnderruns/audioQueueLeadMs`。
- **源端静止（Source Idle）**：`wsOpen` 且心跳新鲜（`t - lastPongAt < 5s`）、待 append 队列为空、无多段缺口、
  **必须已有可播缓冲**（`buffered` 至少一段）、播放头贴住缓冲末尾（`end - ct ≤ 0.25s`）时视为「编码器暂无新帧」
  而不是卡死/断流：**不进入 FREEZE、HUD 不标 `断流`、不发 `NOFRAG`、不触发 5s 重连**；rVFC 帧间隔在近期（1.5s 内）
  判过静止时也不计入 `rvcMaxGap/rvcStalls`。心跳超时（≥5s）、仍有未消费积压（`end-ct > 0.4s`）、待 append 非空或
  多段缺口时按真卡顿处理。
- **首帧等待（`firstFrameWaiting`）**：还没有任何缓冲（新页面接管静止会话 / INIT 后首帧丢失 / 源端建屏中）且心跳正常时，
  **不当作源端静止**、也不立即 FREEZE/重连：宽限 2.5s 后每 2.5s 请求一次 `{"t":"keyframe"}`；等待 8s 仍无首帧 →
  自愈重连（新连接会再次触发服务端 IDR 请求 + 地图强制刷帧）。`diag` 增加 `wf`（首帧等待中=1），`__webcastStats`
  增加 `firstFrameWaiting/firstFrameWaitMs`。
- **自愈**：卡住 ≥1.5s → 缺口跳关键帧 / 缓冲够但播放头不动则重定位；卡住 ≥5s → 重连 WS + 重建 MSE（15s 限流）；
  append 失败才请求关键帧；**纯数据断供/冻结不请求 IDR**（服务端切流/新客户端自己会请求）。
  FREEZE 需持续 ≥1.5s 才计入 `fr/fms`（单 tick 的缓冲边界抖动/静止前缓冲尾巴流逝不计），避免静止切换产生假卡顿。
- 重连退避 1s→2s→4s→5s；重连/回前台复位关键帧时间轴与冻结状态。
- 调试 HUD（悬浮工具条「调试」切换）：状态/分辨率/帧率/码率/延迟/音频/缓冲/丢帧·帧距/卡顿/网络。
  `getVideoPlaybackQuality` 在部分车机浏览器恒 0，改用 `requestVideoFrameCallback` 帧间隔（`rvf/rvmax/rvs`，
  帧停顿阈值 1.5s；静止界面 2–4fps 的 250–500ms 间隔不算停顿）。
- 页面兼容性：不使用 CSS 变量、网格布局、`inset` 等新语法；flex 间距用 margin 兼容老 Chromium。

## 6. 音频与自适应

- 音频阶梯：`Opus 24 → 48 → 96`。**自动档默认 Opus 96k**，只在真实链路停顿时降一档到 48k（20s 冷却，不自动升档）；
  「省流优先」= Opus 24k。设置项在「画面与声音 → 浏览器投屏音频」。
  2026-12-16 精简：移除 FLAC（带宽 6–10x、车内无可闻收益、仅对采集 PCM “无损”得名不副实）与不可达的 Opus 160 / 省流 48k。
- 音频自适应（2026-12-16 重做）：**只在真实链路停顿**（服务端写阻塞/积压切流）时降一档，20s 冷却，**不自动升档**
  （避免锯齿与反复重建）；需要升档由用户显式选择档位或重启投屏；新浏览器接入时若当前档位仍在允许范围内则沿用
  （不重启编码器），否则回默认档（`BrowserCastAudioPolicy`，纯 JVM 单测）。
- 浏览器音频抖动缓冲：目标延迟 180ms、最大排队领先 800ms；超过上限**丢弃新段**（每段自包含、不破坏后续解码），
  不再把排期归零（旧实现会与仍在播放的节点重叠 → 叠音/断音），`audioUnderruns/audioDropped` 可在 stats/diag 观察。
  原生 PCM 兜底路径同样走该排期。
- 自适应信号：
  - 平滑 `lag`（EMA）：>1400ms 降 30%、>1000ms 降 15%、<700ms 且停顿冷却后每 3s 升 8%（上限 2.8M，下限 800k）；
  - **链路停顿信号**：服务端写阻塞事件增量、队列积压**切流次数**增量（不用总丢帧数——新客户端等关键帧
    期间丢的非关键帧也会计入 `droppedFrames`）、浏览器 diag 的 `fz=1`（已在源端静止时置 0）、`br>1`、
    `rvmax≥1.5s`（源端静止期间不计）。**`div`（距上次分片）不再单独判停顿**——全屏地图静止时它天然 >1.5s。
    命中后立刻降 25%（3s 内不重复降）、暂停升档 12s（音频冷却 20s）；
  - 阈值按当前追平策略下的稳态 lead（实测 0.6–1.3s）校准；旧 450ms 阈值会把稳态当拥塞。
- 上游历史：`auto` 曾常驻 FLAC；2026-12-16 起只保留 Opus（自动 96k/48k、省流 24k），FLAC 已移除。

## 7. 输入与视口

- **触摸/按键走 app 侧分发**：触摸 → `CarUiCaster.dispatchIndependentTouch`（首页 `CarHomeWindow.dispatchCarTouch`、
  全屏地图 `MapController.onTouch`）；按键 → `CarUiCaster` → `CarHomeWindow.dispatchConsoleKey`（BACK 经
  `backDispatcher` → Activity `onBackPressedDispatcher`）。**不要**用 `SpikeShell.touchEvent` 注入虚拟屏——
  首页 Compose 按钮与子页按键收不到。
- 浏览器手势：多指、拖拽由 `BrowserCastInput` 状态机维护（同一手势 downTime 一致、pointer index 与按序指针表匹配）；
  页面轻点/长按/滑动映射到 down/move/up，Esc/Backspace 映射 `back`。
- **视口**：`onFirstClient` 等 `hello` 最多 400ms；超时按回退画布启动。`updateViewport` 用纯函数
  `BrowserCastViewport.shouldRebuild` 比较「上一次 hello / 运行会话实际画布 / 目标画布」：首次 hello 晚到但会话
  已按回退画布运行时也会重建；`startSessionGranted` 启动后再比对一次覆盖「hello 在启动过程中到达」。
  `stop()` 重置视口/平滑 lag，避免换设备沿用上一台尺寸。

## 8. 文件划分

| 文件 | 职责 |
| --- | --- |
| `webcast/BrowserCastController.kt` | 总控：服务启停、PIN、mDNS、会话生命周期、视口、输入注入、自适应、错误上报 |
| `webcast/BrowserCastAudioPolicy.kt` | 音频档位策略（纯 JVM）：设置映射、链路停顿降档+冷却、新客户端沿用档位 |
| `webcast/BrowserCastProtocol.kt` | 文本消息解析/分类、视口重建判定、JSON 转义与 PIN 常量时间比较（纯 JVM，可单测） |
| `webcast/WebCastServer.kt` | HTTP/WS 服务、每客户端队列、切流背压、0x05 标记、写阻塞统计 |
| `webcast/WebCastHub.kt` | 攒片、广播、关键帧请求、静止尾帧 flush 线程、音频编码与格式下发 |
| `webcast/Fmp4Muxer.kt` | Annex-B → fMP4（init/分片/合成时间轴/精确时长/SPS 解析） |
| `webcast/BrowserCastInput.kt` | 触摸手势状态机与按键转发（时间源可注入） |
| `webcast/BrowserAudioEncoder.kt` | Opus/PCM 编码与降级；`OggOpusWriter.kt` 纯 JVM 容器 |
| `webcast/BrowserCastSession.kt` | 包装 `CarUiCaster.startForBrowserCast`，接视频/音频回调 |
| `webcast/BrowserCastService.kt` | 前台保活服务、通知与停止动作 |
| `ui/components/BrowserCastSection.kt` | 首页卡片（状态/地址/PIN/启停/错误与前置条件提示） |
| `assets/webcast/{index.html,app.js,style.css}` | 页面、播放器与悬浮工具条 |
| `res/values*/webcast_strings.xml` | 卡片/通知/音频设置/错误文案（中英双语，`AppLanguageResourcesTest` 校验键集一致） |

上游集成点：`HeadUnitProfile.BROWSER_CAST`（双语 `translations`）、
`profiles/headunits.json`（`versionedProfiles` 中 `minVersionCode=10796`、翻译文案）、`CarUiCaster`（独立 sink、2.8M 上限、IDR 2s、互斥守卫）、
`MapController`/`SpikeCaster`（IDR 间隔参数）、`HyperCarRepo`（档案/投屏目标/自动连接互斥）、
`HomeScreen`（卡片替代「等待上车」卡、自绘模式下的权限清单）、`CarBrandBadge`（`Language` 图标）。

## 9. 测试与验收

- 单测：`./gradlew :app:testDebugUnitTest`（全量 **2878**；webcast：`Fmp4MuxerTest` 13、`WebCastHubTest` 7、
  `WebCastServerTest` 19、`AudioContainerTest` 3、`BrowserAudioEncoderTest` 3、`BrowserCastInputTest` 8、
  `BrowserCastProtocolTest` 7、`BrowserCastSessionGenerationTest` 3、`BrowserCastAudioPolicyTest` 3；carui：
  `CastSourceLaunchTest` 3、`MapKeyframeRefreshTest` 1；另有 `RemoteProfilesTest` 门控、`AppLanguageResourcesTest`）。
  `WebCastHubTest` 起真实回环 server + WS 客户端断言 INIT/关键帧顺序、静止尾帧 flush、**接管新客户端时立即请求 IDR
  并复位静音/补发音频档位**、新客户端 IDR 请求的 0.5s 最小间隔（防重连风暴）；`Fmp4MuxerTest` 覆盖跨时钟域、
  尾帧 250ms 上限、**异常大 PTS 差 1s 钳制**。
- 前端：`node --check app/src/main/assets/webcast/app.js`；触屏/浏览器链路用 headless Chromium + 假服务端脚本验证。
- 发布构建：`./gradlew :app:assembleRelease :app:lintVitalRelease` 零错误；R8 不影响（无反射依赖）。
- 真机已验证（Mi 10 作发射端 + 1280×720 浏览器接收端，同一 Wi-Fi）：PIN 鉴权与每次启动轮换、画布 1280×720
  （含迟到 hello 重建）、2800 kbps、Opus 96k、约 150–300ms 分片、`seek=0`、冻结 0 次、HUD 四行、
  通知栏展开点 STOP 真正停服务、切换档案互斥、英文界面无中文残留；
  **浏览器端按键/触控端到端**：点左侧 Dock 进自绘设置页、点地图卡片进全屏地图后，用悬浮条「主页」都能返回首页
  （日志 `注入按键 home → BACK`，截图核验设置页/全屏地图/返回首页）。
- 前端 `diag-test`（假服务端 + headless Chromium，12 项）：数据断供但心跳正常 → 源端静止（idle=1、不计 FREEZE/NOFRAG/断流、
  不重连）；跳过 2 片 → GAP seek；长 GOP 突发 → KEYREQ catchup；心跳也停掉 11s → RECOVER reconnect。
- 前端 `firstframe-test`（假服务端只发 INIT 不发媒体，6 项）：首帧等待不被当作源端静止（`idle=0/wf=1`）、
  宽限后主动 `KEYREQ firstframe`、不计 FREEZE、8s 后 `RECOVER reconnect firstframe`、重连拿到首帧继续播放。
- 单测新增（2026-12-16 日志修复）：`BrowserCastAudioPolicyTest`（3）覆盖自动档只降不升/冷却/新客户端沿用档位；
  `WebCastHubTest.newClientGetsFreshTimelineSoMseDoesNotWaitBehindBuffered`（reset 后先 P 后 IDR 仍丢弃 P、首片 `tfdt=0`）；
  `WebCastHubTest.sourceSwitchDropsNonIdrBeforeMuxerSoTimelineHasNoGap`（源切换丢 P 帧不进 muxer、时间轴无空洞）；
  `WebCastHubTest` 7、`WebCastServerTest` 19。另 `BrowserCastAudioPolicyTest` 覆盖自动（96k→48k）/省流（24k）/旧 `lossless` 回落。
- 真机新增 `switch-audio-e2e`（Mi 10，2026-12-16）：全屏地图↔首页切换 3 轮（**门禁** `seek 增量≤1/freeze=0/rate≤1.3`），自动档音频保持 Opus 96k、
  `seek=0/freeze=0/rate=1`、`audioDropped=0/audioUnderruns=0`、`alen≈280ms`、无 `无首页窗口`、无音频编码器重启；
  源切换后 ~64–95ms 内等到关键帧恢复发送。另新增 `midjoin-mse-e2e`：页面 A 播放 14s（推高服务端时间轴）后页面 B
  打开同一地址接管（真实 MSE 双页面），B 从新时间轴播放、`seek≤1/freeze=0`、音频稳定（详见下）。
- 注：`onClientJoining` 在 `replayInit` 前归零时间轴；若 reset 后新源先来 P 帧，muxer（`streamStarted=false`）直接丢弃，
  首个交付分片必为 IDR 且 `tfdt=0`。
- 测试确定性：`WebCastHubTest` 的「新客户端 IDR 0.5s 最小间隔」用可注入假时钟 `keyframeClockMs` + `onClientJoined`
  计数验证，不依赖真实 sleep/调度顺序（慢负载下曾偶发失败，已消除）；连续 3 次 `--rerun-tasks` 通过。
- 真机补充验证（Mi 10）：连接 120ms 内断开不残留画面源；全屏地图静止时新客户端接管 ~0.9s 内拿到 `INIT → 0x05`；
  静音 + audioFail 后新页面接管恢复音频与 `Opus 96k` 档位；启动后 0.4s 内停止无 FGS 超时异常；全屏地图静止 >15s
  不出现 `断流`/降码率/黑屏重连。
- 尚待验证：真实车机（手机热点 2.4G/5G）下的长时稳定性与不同车机浏览器兼容性；发布通道安装后与旧版档案的
  升级兼容（`minVersionCode=10796` 已阻止旧版拉取）。

## 10. 已知限制

- 浏览器投屏固定投送自绘 UI，需要 Shizuku 授权；没有 Shizuku 时卡片会提示并禁用启动。
- 编码器无法保证低帧率下的自然 GOP 上限，依赖按需 IDR 追延迟；极端弱网下仍可能看到一次 IDR 等待。
- 车机浏览器若 `getVideoPlaybackQuality` 恒 0，丢帧只能用帧间隔近似；静音/暂停不影响自适应。
- 仅支持单浏览器窗口（新窗口接管旧窗口）；音频只能由浏览器播放，手机端同时静音/停发。
- **接收页目前为简体中文**：浏览器页面的界面/错误提示与 HUD 文案是中文（Android 应用内已中英双语）；
  英文车机用户会看到中文页面，页面级 i18n/语言切换留作后续。
- **音频延迟**：浏览器侧音频抖动缓冲目标 180ms（原 60ms）；音频相对视频可能略有领先/滞后（两者独立排期）；
  优先保证不断音，不做音画严格对齐。
- **安全边界（可信局域网）**：6 位 PIN 每次启动由 `SecureRandom` 轮换、停止即清空、常量时间比较、日志不输出明文；
  但 HTTP/WS 为**明文**且暂无失败限速/锁定，同网段者可嗅探或在启动期间暴力尝试 PIN。只应在可信手机热点/家庭局域网
  启动投屏，不要在公共 Wi-Fi 使用；不用时请停止投屏（同时会清空 PIN 与关闭端口）。
- **空载耗电**：投屏服务启动后即使尚无浏览器连接也会持有 `PARTIAL_WAKE_LOCK`（保证熄屏/后台时随时可接入），
  长时间空载会耗电；不需要投屏时请停止服务。
- 真机验证目前以 Mi 10 + headless Chromium（1280×720）为主，真实车机浏览器的长时间稳定性/兼容性仍待社区反馈；
  录音/音频在真实车机浏览器上的听感也以实车为准。
