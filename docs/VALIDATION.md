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
| 奥迪 HCP3 | [#345](https://github.com/fw867/hypercar/issues/345) 的 A5L 在 MIB3 档案下完成 MFi 后未收到 `0x4301`。新档案尚待实车验证。 | 保持同一目标、配对和网络设置，断开后依次测试 1、2、3 档。核对 `HCP3: trial`、无主动 `0xEA00`、第 2 档起 RFCOMM 建立后无主动断开 HFP/A2DP。第 3 档遇到业务静默时检查 `fallback=flat` 和 `fallback=dual`，记录首次有效 `0x4301`、入网和画面结果。 |
| 大众 MIB | 有单车音画和方向盘切歌成功反馈。CarLetter 接收端另有音频切换问题记录。 | 复测音源切换、长按、语音和恢复，按日志里的真实接收端区分样本。 |
| 雪铁龙凡尔赛 C5 X | Marelli CARLINE_1 的日志记录 `0x5703` 凭据、控制邀请及 TCP 7000 投屏成功。 | 用新档案复测冷启动和蓝牙通话后恢复。见 [#122](https://github.com/fw867/hypercar/issues/122)。 |
| 通用摩托车 / M2PRO | [#320](https://github.com/fw867/hypercar/issues/320) 仅已核实的 M2PRO 在车机初始持有主屏且接管、借用均为 Never 时预建 type 110。[#326](https://github.com/fw867/hypercar/issues/326) 本轮主屏 `forceKeyFrame` 与连接就绪后先发 `disableBluetooth`，正式归还后在原连接发 VideoConfig 和新 IDR。300 ms 内未归还则放行临时视频，已写出的交接命令不重发。归还早于首个关键帧请求时仍走首帧后交接。 | 实车对照 `pre-video handoff`、`disableBluetooth written`、`screen Untake` 和首帧的顺序、连接 ID 及画面。确认正常归还无 TEARDOWN 或第二次 SETUP，实际索回能停流，预建不授予触摸或仪表权限。记录蓝牙断开后画面是否持续、是否仍有 `peer_eof`。另见 [#115](https://github.com/fw867/hypercar/issues/115) 和 [#156](https://github.com/fw867/hypercar/issues/156)。 |
| M2PRO 耳机 | CarWith 关闭 AirPlay 音频时，`M2PRO: headset system` 记录系统媒体音量、静音和播放状态。焦点归属未知时记为 `unknown`。仅本地回放时，`headset lane` 分 MEDIA 和 TTS 记录 PCM 出队和 AudioTrack 接受的样本数、峰值与 RMS dBFS。 | 对照原生输出与本地回放的听感。以系统路由和实际耳机为准，写入电平无法证明耳机端响度。 |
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
