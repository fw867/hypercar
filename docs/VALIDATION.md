# 验证记录与边界

## 车机和接收端

| 范围 | 已有证据 | 待验证 |
| --- | --- | --- |
| BMW ID6 / NBT Evo | 独立档案的启动顺序、44.1/48 kHz 编码和采样时钟经软件回归。有单车音画成功反馈。 | 补录成功样本的版本、车型和日志。复测二次上车、主屏归还和 iDrive 旋钮操作。 |
| BMW ID7–ID8.5 / MGU | 有 CarWith 和自绘音画成功反馈。ID8.5 单车样本已验证复用原配对并由车机主动邀请自动回连。MGU-55 声明 `type102/media/AAC-LC 48 kHz`，另有 PCM48 SETUP 200 和出声样本。 | 继续覆盖其它车型的首次配对、回连、音乐换源、通话和导航恢复。MGU-103-F 的入网和 AAC 恢复见 [#104](https://github.com/fw867/hypercar/issues/104)。 |
| BMW ID9 / IDC23 | 有单车音画成功反馈。早期样本显示 2544×848 并声明 `type102/103` AAC-LC48，但屏幕 SETUP 空 400、资源声明空 422。另一个 `IDC23-G68-BMW-25-07` 样本的 type103 请求未收到回包，当前对该精确型号首轮按声明用 type102 AAC-LC。见 [#150](https://github.com/fw867/hypercar/issues/150)。 | 分开复测屏幕、音频起播、资源归还和重连；`26-07` 等其它型号按各自声明与原回退路径验证。 |
| 奔驰 MBUX | MB_E-P-4 的 581 样本在 Wi-Fi iAP2 传输就绪前后均出现屏幕与 PCM/AAC SETUP 空 400。后续 588 样本达到屏幕和 PCM48 SETUP 200，并持续写出媒体。 | MB_D-PP 单次 RECORD 路径的车内显示和听感待验收。MB_E-P-4 复测首次入网、媒体开始及中断恢复。 |
| 奥迪 MIB3 | 有档案适配、软件回归和单车音画成功反馈。 | 补录车型、档案和构建版本，复测冷启动与重连。 |
| Wi-Fi iAP2 零收包的车机（含 NIU Play B022 / zlink3） | [#346](https://github.com/fw867/hypercar/issues/346) 首轮投屏成功，重连出现 M2 签名失配。主线按本轮蓝牙认证、0x5703 热点和 0x4301 端点识别，无厂商或型号限制。已补软件回归，待实车验证。 | 保留原配对，断电重连。两次 /info 均缺少 pk 时，核对同一 RFCOMM 最多一次重配。蓝牙恢复应见 `bluetoothRoute=true`、`verifies_prior_m2=true`、`bluetoothOnly=true allowed=true`、`stage=pin_recovered` 和首帧。若收到 Wi-Fi iAP2 数据，必须改用正常 Wi-Fi 认证。保持车机通电再连，检查能否直接验签。恢复失败时确认首页显示本车重配入口，原凭据仍在。 |
| 奥迪 HCP3 | [#345](https://github.com/fw867/hypercar/issues/345) 的 A5L 在 MIB3 档案下完成 MFi 后未收到 `0x4301`。另一次 A5L 实测使用 0.1.0.699 和 HCP3 档案，11 次下发的证书指纹一致，附件中偏移 256 和 384 的 128 字节块相同，证书解析失败。用户反馈同车 iPhone 有线可用，无线也失败。**另有用户反馈三星 Galaxy S24+ 搭配保时捷 Macan Electric 使用 0.1.0.699 和 HCP3 档案连接成功**，具体档位和重连情况未说明。 | 保持同一目标、配对和网络设置，断开后依次测试 1、2、3 档。核对 `HCP3: trial`、无主动 `0xEA00`、第 2 档起 RFCOMM 建立后无主动断开 HFP/A2DP。第 3 档遇到业务静默时检查 `fallback=flat` 和 `fallback=dual`，记录首次有效 `0x4301`、入网和画面结果。 |
| 大众 MIB | 有单车音画和方向盘切歌成功反馈。CarLetter 接收端另有音频切换问题记录。 | 复测音源切换、长按、语音和恢复，按日志里的真实接收端区分样本。 |
| 雪铁龙凡尔赛 C5 X | Marelli CARLINE_1 的日志记录 `0x5703` 凭据、控制邀请及 TCP 7000 投屏成功。 | 用新档案复测冷启动和蓝牙通话后恢复。见 [#122](https://github.com/fw867/hypercar/issues/122)。 |
| 通用摩托车 / M2PRO | [#320](https://github.com/fw867/hypercar/issues/320)/[#326](https://github.com/fw867/hypercar/issues/326) 的预建 type 110 方案在 [#388](https://github.com/fw867/hypercar/issues/388) 实车中保留预建流不出 CarWith 界面、替换为第二次 type 110 后约 2–3 秒稳定触发 `peer_eof`。当前实验 A 仅对已核实且初始主屏锁定为 `2/2 NEVER/NEVER` 的 M2PRO 改为不预建 type 110，在初始主屏决策后直接发出单次 `disableBluetooth`，待车机 `Untake` 后仅执行一次 `SCREEN_SETUP type=110`（软件环回已回归，零 `TEARDOWN`、`screen_rebuilds=0`）。其它车机档案与解锁初始主屏路径保持不变。 | 实车对照 `direct_handoff=true`、`direct disableBluetooth written`、`screen Untake`、单次 `SCREEN_SETUP`（核对应答是否含 `timingPort`）、零 `SCREEN_TEARDOWN` 与 `screen_rebuilds=0`。确认不预建 type 110 时车机是否仍会在约 7–14 ms 内下发 `Untake`、是否正常显示 CarWith 与响应触摸、以及蓝牙断开后画面是否持续超过 10 秒不再出现 3 秒 `peer_eof`。另见 [#115](https://github.com/fw867/hypercar/issues/115) 和 [#156](https://github.com/fw867/hypercar/issues/156)。 |
| M2PRO 耳机 | CarWith 关闭 AirPlay 音频时，`M2PRO: headset system` 记录系统媒体音量、静音和播放状态。焦点归属未知时记为 `unknown`。仅本地回放时，`headset lane` 分 MEDIA 和 TTS 记录 PCM 出队和 AudioTrack 接受的样本数、峰值与 RMS dBFS。另记录最近 10 秒内非静音 20 ms 块的匹配数、最长连续重复时长及间隔，并采样播放头、提交帧数、估算积压、缓冲区大小与容量、欠载次数。重复片段可能来自音源自身。 | 对照原生输出与本地回放的听感。以系统路由和实际耳机为准，写入电平无法证明耳机端响度。 |
| WinPlay / DiPlay | 桌面接收端已有音视频和触摸联调。DiPlay 验证了 2400×1080 HEVC 铺满、点击滑动，以及 `type101/default/Opus48k` 导航播报时音乐降低、播报后恢复。 | 高负载和断开重连，以及不同实体车机的等效表现待验证。 |

车型配置见[车机档案](HEADUNIT-PROFILES.md)。宝马固件与线上样本见[宝马固件分析](BMW-FIRMWARE-ANALYSIS.md)。

## 建链与媒体

### 已配对重连和主屏归还复测

| 场景 | 预期结果 |
| --- | --- |
| 奥迪 HCP3 在收到热点信息前短断 RFCOMM，或待机连接唤醒投屏后短断 | 同车同轮重拨时保留已受保护的 HFP/A2DP。 |
| 奥迪 MIB3 6318 缓存端口连接失败，先收到只含热点参数的 `0x4301`，再收到同热点的 `0x5703` | 在本轮已验证的热点上继续受限 mDNS 发现，不再拨失败的缓存端点。仅有缓存地址和存活的 Wi-Fi 时，配对恢复日志应为 `discovery=false`。 |
| 安装主屏流前车机已占屏，随后只发归还消息 | 静态页面也会请求同步帧。CarWith 硬件转码等新源 IDR 后再同步输出，直通保持直通。 |
| 林肯连续发 `requestUI`，在第二次回执前穿插 `forceKeyFrame` | 即使前一张 IDR 正在写入，后续仍能收到 VideoConfig 和新 IDR，沿用原连接。 |
| M2PRO 在 300 ms 超时边界归还主屏 | 超时前的图像和迟到的旧编码输出不能成为新画面。临时 IDR 已写出首字节时继续写完，临时 RESET 已写出时不立即重发。若归还后仍无首帧且画面静止，等待至少一秒后在保活时补试一次。 |
| M2PRO 的模式回执迟到或被拒绝 | 已安装且有效的连接仍能执行 300 ms 兜底。临时画面尚未写出就归还时丢弃旧图，已播放时沿用原流。新 IDR 写入后不再补发本轮排队的 `0x1800B`。 |

### 已有实测记录

- BMW ID8.5 一组二次上车 HCI 记录中，车机以原因码 `0x13` 结束蓝牙连接，应用随后在同一网络反复注册 mDNS。修正后，手机上的普通 Wi-Fi 测试确认重复请求保留 NSD 注册和监听端口，真实 TCP 邀请收到 HTTP 200。实车仍需记录同一轮的热点确认、有效网络、邀请、媒体启动和实际进入桌面。
- 其它 ID8.5 样本在 Wi-Fi 可用后约 1.35–2.65 秒收到请求 `onLost`，其中一轮仍能采样到原网络并收到车机应答。MGU-103-F 的另两轮停在 Wi-Fi 入网，第二轮报告 association code 1。收集同一 `WIFI-JOIN request_id` 的关联、认证、IP 配置和网络归属，配合系统日志判断断链。见 [#104](https://github.com/fw867/hypercar/issues/104)。
- 公共绝对会话 URI 已在 DiPlay 两轮联调中通过会话 SETUP、RECORD 和屏幕 SETUP，重连取得新 URI 并恢复 2400×1080 视频。停止轮复用原 URI 发出 TEARDOWN，控制连接在收到应答前关闭。
- 2732×794 是手机硬件转码后的合成输入解码验证尺寸之一。桌面接收端已见 2400×1080 实际画面和触摸，超宽实体屏仍需核对全屏显示、四角触摸、编码回退与重连。见[视频策略](VIDEO-STREAM-REVIEW.md)。

## 主屏、主音频和 iAP2 协商

- [现代 ccNC #401](https://github.com/fw867/hypercar/issues/401#issuecomment-7866783753) 的 iPhone 摘录中，首条 `modesChanged from MX` 早于第一条入站事件 7 ms。前 11 条事件体长度与 706 的 `iAPSendMessage` 逐一相同，摘录未解出事件类型。按 Apple Communication Plug-in R14G17 的 `AirPlayCommon.h`，车机用 `changeModes` 请求变更，手机用 `modesChanged` 通报归属。不要以收到车机 `modesChanged` 作为启动条件。
- ccNC 复测时先暂停音乐。按该车的双 Take 声明，若无现场变更，确认 RECORD 成功后先报主屏和主音频都归车机，再只接管主屏，回执成功后建立一条 type 110。若等待 RECORD 时车机已归还主屏，首份声明应直接反映最新归属。确认静音阶段能持续显示，再播放音乐，核对主音频申请和 type 102 SETUP。706 的首帧后 EOF 没有附带原因，需分阶段记录断开时间。
- [ccNC #401 单变量对照](https://github.com/fw867/hypercar/issues/401#issuecomment-7887178484) 只将主屏视频保活换为每秒一次的 `opcode=2 body=0B`。核对 `experiment=401` 与实际写入日志，观察画面能否持续至少 10 秒。若断开，按 `streamConnectionID` 分别记录 `channel=control` 和 `channel=event` 的 `first_keepalive_to_eof_ms`、`last_keepalive_to_eof_ms`。首包未写完时应为 `none`。707 三轮控制通道 EOF 距首次统计保活分别为 97、109、76 ms。iPhone 摘录里的会话级 `keepAliveType=2 Standard` 无法确认视频包的 opcode。
- 无线 CarPlay Box 分两组验证。主屏 `take=100` 时核对启动顺序为单次 `modesChanged`、视频 SETUP、视频 TCP、RECORD 200、控制通道 HID。车机持有主屏且 `take=borrow=1000` 时，确认 RECORD 后等待真实归还，未授权不发视频 SETUP。归还后确认仅建立一条视频流，重复 requestUI 不重复初始化 HID。两组均核对主屏绑定的 UUID 0、1、2 各初始化一次，跳过电话键 3，并核对实际出画、触摸、方向盘切歌和首条事件通道 HID 日志。
- 无线 CarPlay Box 初始主音频归盒子时，核对 MEDIA_INIT、全零 PCM、导航和语音均不申请主音频。播放音乐时第一次申请被拒后，连续有效音乐应在约 2 秒、再过 4 秒时最多重试两次。核对暂停、切歌、断线和车机 Take 使旧请求失效，车机索回后持续 PCM 不抢占，明确重新播放或归还时验证声音恢复。核对 RTSP 回执、归属变化和实际可听性。
- 对照同一 RTSP、流 ID 和音频授权代次下的 `AUDIO-FEEDBACK`。观察 `sampleTime`、已写 RTP 和最近一次同步包的 `boxSyncRtp`、`boxSyncNtpNs`、`boxSyncSent`，同时记录反馈前后的主屏归属。同步包写入成功只证明本地发送，仍需确认车内能听到音乐。
- 首配时让车机在 M2 返回临时错误 3、6、7，检查同一连接只重试一次。未指定等待时间时等 5 秒，指定 1 至 10 秒时按原值等候。真验签错误、畸形回复、已配对重连和取消中的会话不触发这次重试。
- 主会话 SETUP 成功后普通 GET `/info` 返回空体或空字典，核对 800 ms 后同一连接仅补查一次。配对前探测和 BMW 首个带版本头的请求各自维持原时序。主屏归还后按同一 RTSP 会话和 `screenGrant` 对照首个 `firstMapped=true` 的触摸报告。
- 让蓝牙 ACK 打开发送窗口的同时到达封面暂停、取消、退订或电源停订 `0xAE02`。核对旧数据未写出，已发送的包仍可正常确认。电话簿退订后立即重新订阅，上一轮查询晚返回时不覆盖新结果。
- 在仅声明 `type 101` 单声道 PCM16 的接收端分别测试 48 和 44.1 kHz，核对每包 352 帧和 RTP 时钟。播放两句导航并插入静音，确认短暂停顿复用流、结束后音乐音量恢复。
- 在初始 `resources` 里只给 `permanentEntity` 和约束，分别核对主屏和主音频的归属。与临时借用交错排列，归还后应回到原持有方。冲突声明不能部分生效，实时 `changeModes` 仍按原规则校验。
- SETUP 端口交替使用整数、整值实数和十进制数字串。负数、小数和 65536 应拒绝，不能拨到 65535。辅助输出和通话沿用可省略控制通道的约定。
- 主屏和仪表分别提供 `pixelWidth`、`pixelHeight` 和字符串 `maxFPS`，核对像素优先级、仪表安全区及 CarWith 直通。ID9 和无线 CarPlay Box 交错提供多种 HID 列表名，核对同设备只初始化一次，绑定冲突及非主屏设备不初始化。
- 普通蓝牙 `0x4154` 未订阅字段 2 时，不能主动报告通话断开。播放中以 `0x5000` 增订字段，核对 `0x5001` 只补本轮请求且尚未上报的缺省字段，重复订阅不重发首包。保留 MGU 首报策略。
- 蓝牙和 Wi-Fi 上分别用 `0x4170` 只指定数量或合并参数，核对近期和收藏只返回相应不可用标记，不读联系人或通话记录。显式订阅属性组时仍按权限读取。
- 在控制或事件通道的 `iAPSendMessage` 请求分片之间插入带完整链路帧的 RTSP 200。核对通道、CSeq、代次和校验和，不能串入半包。重复回执、旧会话及已拒绝代次的迟到回执不进入新链路。
- 仅在原先启用 `type 130` 的设备上验证。用不同方向密钥交错发送分片和连包，检查 `sync` 的 8 字节序号原样回到 `rply`，保活不占用 `comm` 序号。有效完整链路帧交给原认证流程，裸 CSM 仅作结构诊断。错误密钥或断线只回收当前隧道，重开不能携带旧半包。
- 连续两次导航播报，先回显流 ID 再省略，核对两次拆流分别带本轮 ID 和仅带类型。让 AAC 旧流和候选流同时待清理，迟到的旧应答不能确认另一条流。电话拆流检查 `telephony` 与对应 ID，确认后再恢复音乐。
- 对照初始 `nightMode` 和 `setNightMode`，分别发送 `"night"/"day"`、`"true"/"false"`、`"1"/"0"`。用字符串 `"1"/"2"/"3"` 验证 `requestSiri` 预热、按下及释放。未知字符串不得改变主题或唤醒助手。
- #372 BMW ID9 双副屏（待实车验证）。检查本轮 `/info` 返回 IDC23 和两块 `type 111`，仅全画布视口带内缩安全区、另一块为主屏同尺寸画布的局部视口且安全区等于视口时，预期出现 `source=idc23_layout`。交换顺序或等比改变分辨率，仪表选择应不变。两个全画布或声明不完整时等待车机指定。车机明确给出空建议列表时不主动探针。
- 在小米 CarWith 启动后开启高德导航，核对虚拟屏归属和地图可采样状态。有有效建议地址和地图源时，先检查 `suggestUI`，仅在仪表 SETUP 200 后仍等不到 `showUI` 时允许首帧探针。确认授权后持续出图、提示留在安全区、`stopUI` 后停流，并单独确认 HUD 转向。主屏出流不代表仪表已显示。
- 在 `/info.displays` 交错声明主屏和仪表，交叉使用 `uuid`、`UUID`、`displayUUID` 和 plist UID。核对主屏 SETUP、viewArea 和 HID 归属一致。字符串 `"111"` 与实数 `111.0` 均识别为仪表，保留普通档案和 ID9 各自的主屏优先级。流回执仍按原字段类型校验。
- 音频 SETUP 200 同一类型有多条时，交换条目顺序，确认只有唯一匹配本轮 64 位 `streamConnectionID` 的条目可提供端口。重复匹配、无匹配和本条业务错误均应拒绝。单条回复沿用原校验。覆盖主媒体、导航、通话和收音。
- 普通 Wi-Fi 认证后按 `0xAE00` 订阅的字段 4–6 首报，之后每 5 秒检查一次，只续报有变化的已知值。重复请求不推迟检查，MGU 保留 1 秒周期。核对 `0xAE02`、换订阅和断线均可撤销尚未起写的旧回复。
- 分片送达空体 `0x5203` 后，核对同一链路全部 HUD 组件停订，另一链路不受影响。立即重订同号组件应只收到新提示。另测带组件号停订、空体开始和损坏的非空报文。
- `changeModes` 按资源分别核对 `borrowID`。重复借用同一编号、归还未知编号和跨资源同号均不能提前恢复画面或音乐。交错归还以剩余借用中最严格的约束为准。无编号的临时借用逐层归还，车机已持有主屏时的匿名倒车影像仍只占一层。
- 已配对重连时检查蓝牙和 Wi-Fi 各自的问候清单，保留宝马引导时序。在仅提供文件会话 v1 的车机上核对 10 字节 SETUP、START、分块和 SUCCESS，切歌和换链路时核对新会话编号。软件测试覆盖握手和封面载荷，实际显示仍需实车验证。

## 导航、媒体卡与语音

- BMW ID8.5 已有自绘仪表地图和 HUD 实车显示反馈。CarWith 的仪表地图抓取和 HUD 路线数据仍需分别实车验收。两类来源均按当前车机订阅和导航状态转发。见[导航与仪表](NAVIGATION.md)。
- iAP2 媒体卡的软件回归覆盖首次订阅、空封面初始化及超时、暂停拖动、普通更新、停订、重认证和同地址重邀。BMW 样本已见媒体组件声明和注册，历史日志未见该轮实际切歌报告。区分播放器状态更新、封面完成确认和方向盘按键执行。见[输入与语音](INPUT-AND-VOICE.md)。
- BMW 自绘路径已见长按语音触发系统助手的手机侧记录。车机麦克风的认证、解码、语音请求归属有软件回归，仍需车上验证真实收音、识别结果、回复出声和音乐恢复。CarWith 语音与自绘助手分别验收。

## CarWith 通话

软件回归覆盖 AirPlay Telephony HID 按键沿、CarWith 原生硬键 2/3、来源隔离和认证准入，以及蜂窝通话双向 PCM 加密。手机探针确认小米系统有下行读取和上行注入接口。实车仍需验收按键接挂、双向声音及挂断后媒体恢复。见[电话键说明](INPUT-AND-VOICE.md)和[音频说明](AUDIO.md)。

## 系统 CarLife+ 与雅迪仪表

- 系统 CarLife+ 的 Android 原生回归覆盖握手、视频重配、音频格式切换、触摸、定位、语音命令和来源退出。三星、荣耀的系统引擎仍待真机验证。实验通话功能还需要手机系统接口和车机双向电话格式，见 [#124](https://github.com/fw867/hypercar/issues/124) 与[系统 CarLife+](SYSTEM-CARLIFE-SOURCE.md)。
- 雅迪仪表分别用 CarWith 和 CarLife+ 验收画面、触摸、蓝牙音频、五分钟锁屏后的画面更新与解锁后的交互。操作见[编译、安装与发布](BUILD.md#雅迪仪表投屏)。

## 软件验证和实车验收

记录构建版本、接收端实际型号、所选档案、手机系统、来源和首次配对或重连场景。控制连接、认证、屏幕归属、媒体协商、视频送达、车机画面及出声分别确认。日志里的 RTSP 200、TCP ACK、RTP 写出和 iAP2 传输就绪分别只证明对应步骤。单车反馈、模拟接收端、测试用例与签名 APK 本机安装的验证范围各自独立。排查入口见[连接诊断](HANDSHAKE-DIAGNOSTICS.md)。

Windows 下可使用 Android 原生测试启动器运行已编译的 arm64 测试。启动器隔离设备临时目录并保留退出码，默认绕过测试进程退出阶段 Codec2 全局析构的 mutex 竞态。验证平台自身析构时传 `-PlatformTeardown`。正式 APK 不包含该测试适配库。

```powershell
.\tools\run-android-native-tests.ps1 -TestBinary '<test executable>' -Serial '<adb serial>' -TestArguments @('engine::', '--test-threads=1')
```

本地和 CI 共用仓库根 `version.properties`。同一批未提交的本地编译安装只递增一次，单测和文档更新不递增。构建与安装步骤见[编译、安装与发布](BUILD.md)。
