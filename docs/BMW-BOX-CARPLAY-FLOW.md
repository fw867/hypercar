# 宝马 ID8.5 盒子流程证据

本文对应 MGU-55 实车与盒子的成功连接。盒子代表手机内容源，作为 Wi-Fi STA 加入车机热点。固件里的手机侧 USB gadget 和车机侧 CarPlay 是两条路径。宝马原厂车机的分析另见[宝马车机固件](BMW-FIRMWARE-ANALYSIS.md)，iPhone 样本见[苹果手机 HCI 与网络抓包](IPHONE-HCI-CAPTURE.md)。

## 音频用途匹配

`xiap2` 的 `parseAudioFormats` 在 `0x20ad4` 读取 `audioType`，缺失时在 `0x20b00` 使用 `compatibility`。用途表位于 `0xc6d58`，查找函数 `0x18a1c` 比较流类型、字符串长度和内容。主用途查找点为 `0x2169c`，未命中才走 `0x218d0`、`0x21948`。按所选记录检查收发掩码后，`0x21858` 保存原用途，`0x1f7f8` 取出并传给 SETUP，`0x41998` 写入 `audioType`。HyperCar 的适用范围见[音频用途匹配](AUDIO.md#车机声明的音频用途)。

## 样本与定位

| 资料 | 可复核范围 |
|---|---|
| 原始盒子固件，110840394 字节，SHA-256 `4b7dc91d4ee353a9f1f1acc6ae2c0e69b94b598355379545362856e6a27dff8e` | `xiap2`、`fscsdkbw123`、`libAirPlay`、`libAirPlaySupport`、`libscreenrecord`、`zlink_server`，下文使用按原始 ELF 零基址核过的地址。 |
| `iap2-flow-summary.json` 的 085004、090040 | 两轮完整交接的 iAP2 摘要。多数帧只保存前 16 字节，适合比对方向、消息编号、长度、序号和 ACK。 |
| `hct_xiap2_20260811_085004.log`，摘要 `iap2-flow-second-entry-20261031.json`，原 xiap2 样本 SHA-256 `bec8f90cf70e8e37376ea43d67521706e14135d57ad2249ba8d43b2352a0707c` | 二次上车。原日志行 648–692 覆盖 RECORD 到取得主屏 dataPort。该段使用单独的时钟与链路序号。 |

原始资料保存在仓库外。摘要生成工具见 [summarize-box-iap2.py](../tools/summarize-box-iap2.py)。静态路径用于解释构包和分支，日志用于确认对应行为是否发生。

<a id="discovery-and-invitation"></a>

## 发现与邀请

| 二次上车时间（秒） | 原盒子日志观察 |
|---:|---|
| 34.541 | 发送 `AT-LK1` 准备接入。 |
| 48.695 | 车机发起蓝牙连接，使用已有配对 link key。 |
| 49.419 → 49.470 | 蓝牙 0x5702 请求 → 0x5703 凭据。 |
| 49.772 → 49.990 | Wi-Fi 就绪，发布控制服务，发现 AirPlay 服务。 |
| 51.598 → 51.606 | 收到新的 HTTP 控制邀请，连接端点并 pair-verify。 |
| 52.102 → 52.231 | 会话 SETUP 和 RECORD。 |
| 52.308 → 52.329 | 主屏归属变为 controller，屏幕 SETUP 获得 dataPort，连接视频 TCP。 |
| 52.351 → 52.899 | 车机发来 WLAN Detect，Wi-Fi iAP2 独立协商并开始媒体订阅。最后记录蓝牙断开。 |

启动脚本 `S37CarPlay` 先运行 `hct_mdnsd`，再启动 `xiap2` 和 `zlink_server`。蓝牙模块设置见 `S42HCTBluetooth`，`AT-LK1/0` 发送在 `0x4ed30–0x4ed70`，模块精确扫描模式仍待确认。成功日志显示无线设备为 USB `aic3581bu` / `air0`，提取的启动脚本中还有 SDIO `aic3581bs` / `wlan0`、`ap0` 的配置。两者的接口名与接入条件应就样本核对。

Bonjour 路径为 `0x34cfc` Browse → `0x256d8` Resolve → `0x27dc4` GetAddrInfo，`0x27dc0` 选择 IPv4 与 IPv6。调用按接口索引绑定，保留 Bonjour connection/dispatch source。控制服务注册在 `0x343ec–0x344f4`，实例名来自设备身份，使用本轮接口及 HTTP 端口，`_carplay-ctrl._tcp` 的 TXT 字段是 `id` 与 `srcvers=770.8.1`。盒子静态的网络连接入口为 `0x5d3dc`。该成功轮控制连接明确来自本轮新邀请。

### 蓝牙记录与控制会话

- Wireless iAP 同一 SDP 记录的 `0x0001` 为 ServiceClassIDList，声明 `00000000-deca-fade-deca-deafdecacafe`，`0x0004` 给出 RFCOMM 通道，`0x0009` 声明 SPP 1.2（UUID `0x1101`，版本 `0x0102`）。盒子蓝牙模块 `fscsdkbw123` 的模板文件偏移分别为 `0x84930`（`0x0001`）、`0x84995`（`0x0009`）。iPhone 实车 HCI 的定向查询返回通道 1，通用浏览返回 `09 00 09 35 08 35 06 19 11 01 09 01 02`。HyperCar 594 保留配对时的失败样本与重新配对后的成功样本都返回相同的 486 字节服务列表，`…cafe` 项仅有 `0x0001`。它证明描述有差异，宝马是否据此缓存 CarPlay 能力仍未证实。
- 盒子 `iAP2BtLinkConnected`（`0x4d9d4`）查 service 0 的控制版本。在 `0x4db24` 处控制 v1 以空参数 AA00 请求证书，v2 发 1D00。085004 早期 v1 链在 17.821 s 请求证书，18.292 s 连续发 AA05、1D00，18.319 s 发 1D02，随后可见 AE00、4C00、4C03。329.356 s 才出现实际交接所用的另一条 v2 链。普通 BMW Apps 链与 CarPlay 引导链按连接分别读。
- Xiaomi/MGU-55 原始 HCI `103519.log`，SHA-256 `e18e81991cd9c894a3465fad99310c1e690e83e0174501e4a691480e9ec9e0f4`，两轮普通 BMW Apps v1 后均出现新 ACL 和 CarPlay v2 SYN。对两轮 v1 的 AA01/AA02/AA03 离线验签通过 Apple Accessories CA 00000002，64 字节签名对应本轮 32 字节挑战，替换挑战后均拒绝。iPhone/IDC23 的两轮会话表只有控制 v2 `(175, kind=0, v2)` 与 EA v1 `(234, kind=2, v1)`，两次首条控制消息都是 1D00。
- 供凭据的盒子蓝牙 v2 链在识别、认证后发送 AA05、4E0C、4E0D、4E0A、4E09、4E0B，约 100 ms 后发 0x5702，随后收 0x5703。三轮成功样本均无主动 0xEA00 或凭据成功后的 0x4300。BMW 档案在本轮收发清单明确为旧式凭据交换时按此时序，继续处理入站 HID 和订阅。有效 0x5703 立即交给入网和邀请流程。重新识别改为新式协议时，接受新清单后立即探测 0x4300，忽略改报后到达的旧 0x5703。切回明确的旧式清单时重新请求 0x5702，即使此前已经收到过热点凭据。有效 0x5703 发布前暂不接受 0x4301，清单仍声明 0x4301 时也一样。
- 固件品牌记录 `vehicleCfgSave`（`0x8d614/0x8d774 → 0x8d650`）按 BMW/MINI 写 `0x8100/0x8200` 到记录 +134。生效链 `0x63730 → vehicleCfgIsAccConnectOnly (0x8cba8) → bt_succ (0x4f0f0)` 发送 `AT-LP`、`AT-NL`。模块 `fscsdkbw123` 的 `0x35720 → app_disallow_rec (0x3bc3c)` 写配对记录 +0x1d，`0x3bebe` 与 `0x3c7cc` 读取它并排除自动重连候选。显式 `btAPI_IAP_Connect` 仍可调用。导出 `vehicleCfgIsBMW` 未发现静态调用者，`0x55f28` 的 `0x8cac0` 是 `0x55ef8` 用来计算全局地址 `0xe29c0` 的字面值。已确认的品牌分支仅覆盖这条自动重连策略。

### EA 声明和无线可用性

盒子 `xiap2` 在 `0x5ed5c–0x5ede4` 读取识别参数 7（车机可收消息），在 `0x6362c–0x63698` 保存数量与消息 ID。通用问候循环 `0x5bf0c` 调用 `iap2_dev_msg_is_supported`（`0x5ba40`）逐项检查，通过后才在 `0x5c154–0x5c16c` 组装 `0x4E0D`，参数 0 为单字节 1。上述 MGU 成功样本的顺序以支持该消息为前提。

[#344 的日志](https://github.com/fw867/hypercar/issues/344)中，Entry Evo 连续 13 次声明了 `com.bmw.carplay`，编号 17 仅标识本次清单中的 EA 协议。可收清单没有 `0x4E0D`，也没有无线组件或 `0x57xx`、`0x43xx` 会话能力。没有这台车的成功对照，无法由协议名推断必须发 `0xEA00`。

HyperCar 在通用问候路径按完整清单识别这种情况。车机声明 EA 协议及 `0xEA00`、缺少无线传输声明时，按本轮 iAP2 链路记录 `0x4E0D` 的支持和发送状态。认证期间补报支持，等认证通过后紧跟 `0x4E0C` 发送。首次问候后补报支持，收到有效清单就补发一次。即使同一条清单还补报了热点能力，Wi-Fi 超时重试和保活阶段也不重复发送。链路重新协商后重新判断。

首轮已声明热点交换的 NBT Evo 仍按 `0x5702 → 0x4E0D` 发送。MGU 的专用问候和超时重发顺序保持不变。

通用蓝牙和 Wi-Fi 问候各自读取本轮有效的 `0x1D01`。车机明确可收 `0x4300`、可发 `0x4301` 且未声明旧式热点交换时，按参数 7 逐项筛选原有问候。清单缺失、残缺或仍使用 `0x5702/0x5703` 时沿用兼容流程。宝马专用档案和林肯保留各自的引导顺序。上述筛选不改变热点请求和车辆状态订阅。

## Wi-Fi iAP2 交接

| 观察点 | 085004 | 090040 |
|---|---:|---:|
| 蓝牙收到 0x5703 → 车机发 WLAN Detect | 3.106 s | 5.348 s |
| 首次 WLAN Detect → 车机发 SYN | 0.935 s | 0.845 s |
| 车机首个 0x6800、0x5000，随后盒子回 0x5001 | 334.664、334.669、334.674 s | 39.947、39.952、39.959 s |

两轮 Wi-Fi 各自从 Detect、SYN 进入识别与认证。两次成功摘要的 40 条非 ACK WLAN 消息 ID 顺序一致。认证后的开头为 AA05、4E0C、A100、4E0A、4E09、4E0B，然后有 AE00/AE01 与 4154/4155、4157/4158、4170/4171。二次上车原日志 52.351 s 收 Detect，52.356 s 发 SYN、52.361 s 应答，52.897 s 发 5001，52.899 s 才记录蓝牙断开。另有成功段 39.605 s 开屏幕而 39.853 s 才收到 Wi-Fi AA03。视频链路和 WLAN 认证可并行。

| 固件路径 | 样本中的实现 |
|---|---|
| 无线标志和工作器 | 共享 CSM 处理 `0x5e22c/0x65e14` 在模式 3 的 AA01/AA02 后置无线标志 +0x29，调用 CarplayStart。`0x25094 → 0x6c0dc → 0x6b69c` 按无线标志创建 runloop、链路和线程。 |
| Detect 与状态机 | `0xa74cc` 初始化，`0xa7bd0/0xa7e34` 运行，`0xa7d88 → 0xa40d0` 发附着事件。状态表 `iAP2LinkDeviceStates=0xc7198` 的 state 1/event 1 经 `0xa339c` 进入不发包的 state 2。`0xa563c` 接收 Detect 后触发 event 17，`0xa6718 → 0x6a9f4` 回 6 字节 Detect，并启用每秒重发。计时器在 `0xaac1c` 创建时尚未开启。 |
| 独立认证 | `0x6b394` 按控制版本先识别或先认证。`0x65e14` 在 AA03 后发 AA05，WLAN 模式 4 置认证标志 +0x44、就绪 +0x3c。状态更新 `0x5ce68` 要求有线状态 `0x85`，或无线状态 `0x96` 且 WLAN 已就绪，再置 `0xf31de`。`WirelessCarplayReady (0x2983c)` 是空函数。 |
| 远端命令与本地退场 | `0x2993c → 0x47a48` 刷新资源，分别调度远端 disableBluetooth、ScreenInit 和本地蓝牙动作。`0x434a0` 用 `getDeviceId (0x26428)` 填远端命令，`0x42dc8 → 0x50598 → 0x4c7ec` 在本地状态满足时设置预期退场并安排 800 ms 动作 3，经 `0x4eb98 → 0x4d574` 停止。`0x507f8` 据标志区分结束本轮蓝牙链路与异常重启。两轮 iAP2 摘要缺远端命令精确写出时间。 |
| 接口身份 | `0x2cbb0` 从当前 Wi-Fi 接口取站点 MAC 到 +0x38，失败按设备身份回退。`0x257a0` 用设备身份填 `deviceID`，用 +0x38 填 `macAddress`。 |
| 事件与控制承载 | 车机经事件 `/command` 的 `iAPSendMessage` 发入，盒子经控制通道回程。`eventCommand (0x45df4)` 按输入协议回 HTTP/1.1 或 RTSP/1.0，判断字面值 `0xb3d48` 为 `HTTP`。空 `Data` 可入队后由 `0x6adb4` 跳过，外层仍回 200。 |

<a id="cumulative-ack"></a>

### 累计 ACK

| 观察点 | 盒子 085004 | 盒子 090040 |
|---|---|---|
| 4155/4158/4171 发出时的序号 | 154/155/156 | 15/16/17 |
| 首个覆盖 4158 与 4171 的对端 ACK | 6800 携 ACK 157，距两条消息分别 44/41 ms | 5200 携 ACK 17，距两条分别 9/7 ms |
| 5001 与封面文件建立包序号 | 158、159 | 19、20 |
| 首个覆盖 5001 的对端 ACK | 文件通道回 ACK 159，距 5001 14 ms | 文件通道回 ACK 20，距 5001 13 ms |
| 后续 | ACK 160，仍有 A101 | ACK 21，仍有 A101 |

iAP2 累计 ACK 有时由后续业务包携带。MGU-55 样本分别出现 `0x5001` 获得 RTSP 200 后控制连接关闭、以及链接确认后仍关闭的情形。首个 H.264 IDR 已就绪的样本也可能在连接关闭前没有写出视频。RTSP 回执、iAP2 链路确认和业务处理各有独立证据，车机关闭原因仍待确认。

## 已配对车机换钥与重配

085004 二次上车日志第 347–374 行显示，盒子先执行 `pair-verify`、`pair find succ`、`pair-verify ok`，再发 `auth-setup`、SETUP 和 `get info`。该日志只覆盖正常重连。以下失败分支来自同一固件的静态分析。

- `xiap2` 从车辆配置加载配对记录（`0x2bea4`）。`libxCoreUtils.so` 的客户端解密 M2 后按标识查钥（`0x8be34`，盒子回调 `0x25314`），随后执行 Ed25519 验签（`0x8bf3c`）。
- `xiap2` 的验证交换返回错误（`0x2ba40–0x2ba48`）后，`0x2bfb8–0x2bfcc` 标记需要重配，调度状态 `0x20`，延迟 100 ms。`0x34e98 → 0x34f40–0x35024` 重建控制连接并启动 `pair-setup`。
- `libxCoreUtils.so` 在 M6 验签通过后调用保存回调（`0x8e7e4 → 0x8e838`）。`xiap2` 在 `0x2b228` 写车辆配置，再调度 `pair-verify`。

HyperCar 的[主线恢复流程](../rust-core/src/airplay.rs)只对已配对实车、结构完整且解密成功的 M2 签名不匹配启用。经[本轮蓝牙和热点校验](../app/src/main/java/io/github/hypercar/session/ReceiverKeyRecovery.kt)后，同一条 RFCOMM 最多允许一次换钥重配。新连接直接执行 Pair-Setup，以签名有效的 M6 标识和公钥验证本轮 Pair-Verify。车机可在重配时再次换钥。加密会话的 `/info` 若带 `pk`，须与新钥一致，早期已声明的 `pk` 也不能消失。待蓝牙和 Wi-Fi 的 MFi 身份一致且会话仍有效后才替换原凭证。日志 `pin pending` 表示仍在核对，`stage=pin_recovered` 表示本地凭证已更新。

如果 ctrl 邀请早于蓝牙认证，M2 签名不匹配后最多等 1.5 秒，让移交时已存在的同车 RFCOMM 收到本轮热点凭据。等待期间不拨号，超时或链路失效就保留旧凭证。恢复过程中即使主屏先报 `VIDEO_CHANNEL_READY`，也要等新公钥写入后再发布 `connected`。Android 收齐这两个事件后才结束激活并清理本轮凭据。正常验签通过的连接沿用原时序。

## RTSP、资源与视频

- `0x2c8c4` 在 pair-verify 后调用 SAP，`0x257a0` 进入会话 SETUP。能力构造 `0x25b38–0x25bcc` 声明 uiContext、viewAreas、cornerMasks、focusTransfer、altScreen、enhancedSiri、hevc。启用 HEVC 由 SETUP 回执 `enabledFeatures` 决定（`0x2d830 → 0x39e28`）。
- `0x33490 → 0x2a9e4` 准备无正文的 RECORD，HTTPClientSendMessage 报发送成功后可调度 `0x2993c`，RECORD 的完成/失败另由 `0x2d8d4` 处理。主屏经 50 ms 定时器 `0x42df4 → 0x28cb8 → 0x7d034` 发 Take，priority=500、takeConstraint=500、borrowConstraint=100。启停回调在 `0x2e93c` 注册 `0x235a4/0x2359c`，`0x79a90` 按资源结果触发。`0x235a4 → 0x3cc48 → 0x3a998` 开始屏幕 SETUP，另见 `carplay_video_start → 0x3ad34`。
- `0x2c4ac` 生成会话随机 ID，`0x2c4c8–0x2c4f4` 把绝对 URI 写入会话对象 +0x1c8。`0x2c7d0` 的 IPv6 路径通过 `inet_ntop` 后使用同一拼接区。会话 SETUP（`0x2587c`）、RECORD（`0x2aaa8`）、屏幕 SETUP（`0x3aa6c`）、屏幕 TEARDOWN（`0x38ccc`）复用该 URI。
- 屏幕 SETUP 在 `0x3ab70–0x3abd4` 创建单元素流数组，`0x3ab7c–0x3abb8` 写入 type=110、64 位 streamConnectionID、uuid 和 latencyMs=75，延迟字面量位于 `0x3abac`。streamConnectionID 由独立的 UUIDGet 生成，uuid 从 `/info` 的当前显示器读取（`0x2f2d4`、`0x2f4b8–0x2f4f8`）。`0x3aa68–0x3aac4` 写 SETUP、RTSP/1.0、User-Agent AirPlay/770.8.1 与动态 CSeq，`0x3abe4` 序列化二进制 plist。`0x3939c` 验证 SETUP 回执属于本轮后连接视频端口。
- `0x3c908` 做约 500 ms 预热，`libscreenrecord:0x3308` 创建 kmssrc/mpph264enc 等管线。`0x38114` 启动录屏，个别源未就绪分支等待约 100 × 5 ms，之后还有可选 70 ms。手机桥接来源在 `zlink_server:0x34250` 注册回调，`0x30ca0` 启动 producer，`0x332bc` 处理 AirPlay 源启停。二次上车日志在 52.329 s 连接视频，52.402 s 有 SPS，52.404 s 送 IDR，52.409 s 写重试成功，52.804 s 才发 Wi-Fi AA05。此处可确认发送端写出，接收端解码时刻未记录。
- 视频 TCP 就绪后，`0x3939c` 装入 `screenKeepLiveTimer (0x3b420)`，首次 2 s 后触发、后续周期 1 s。`0x65e3c` 建立约 30 s 反馈看门狗，`0x43690` 在反馈完成时重置，`0x59a1c` 失活时进入重启。固件 `0x3bb80`、`0x3bca0–0x3bd88` 将 VPS/SPS/PPS 组织成 hvcC 与 94 字节 hvc1 前缀，HEVC config 标志为 `header[6]=0x1e, [7]=1`，帧标志 `[5]=0x10`。
- `changeUIContext (0x46f28)` 读取 `params.url` 并记录，再走空体应答 `0x45f44/0x46268`。`requestUI (0x46564)` 调用 `ResourceManager_RequestUi`，原日志 53.076 s 收到请求，53.077 s 更新主屏归属。`showUI`、`stopUI`、`setLimitedUI`、`updateDisplayPanels`、`accessoryGiveFocus` 走观察与普通应答分支。`changeModes` 应用模式并构造业务状态。

## 媒体、输入与车辆状态

| 功能 | 可复核证据 |
|---|---|
| 电源 AE00/AE01 | 完整蓝牙日志中 AE00 请求 0/1/4/5/6，`0x610fc–0x61224` 按请求为字段 4/5/6 各建一条 AE01，值宽 1/1/2 字节。两轮 WLAN 摘要也有三条 AE01，整帧 21/21/22 字节。 |
| 车辆 A100/A101 | `0x600bc–0x601cc` 读车辆组件能力，`0x5bfcc–0x5c2bc` 依能力发订阅。两轮 A100 均 36 字节，随后各有四条 A101。原日志打印 rangeWarning、outsideTemperature、range。 |
| 同步状态 | 以实车请求代入 `0x621c0–0x62428`，4157 要求 0/1/9/17 时，4158 逐项回 u8 值 5/4/0/0。以请求 1/3/4 代入 `0x61824–0x61868`，4171 只命中请求字段 1，回 TLV `00 05 00 00 00`。摘要独立可核实 4158 整帧 36 字节、4171 21 字节。 |
| 媒体库 | 085004 早期蓝牙 18.525 s 收空 4C00，回 91 字节 4C01。18.608 s 收 4C03，回三条 4C04（71/71/81 字节）。`0x624e0` 建库信息，`0x64158–0x6417c` 比较库标识，`0x65174–0x652e8` 检查请求字段 5/6/4，再选择更新。样本覆盖库信息和更新交换。 |
| Now Playing | `0x62924/0x6293c` 处理 5000 并设订阅标志 `0xf31e0`，`0x62fcc` 发首次 5001，`0x66218 → 0x5c3d4` 的持续更新还检查车机声明支持 5001 及状态更新标志 `0xf31de`，`0x6457c` 处理 5002。组 0 核心为 1/title、4/duration、6/album、12/artist、26/artworkId，组 1 为 0/status、1/elapsed、7/appName。字符串含末尾 NUL。附加请求分支见 `0x629c0–0x62c80`、`0x62c90–0x62f18`（播放信息 `0x62cf4–0x62e98`）、`0x62f20–0x62f84`。位置更新能力见 `0x5c610–0x5c644`。 |
| 封面文件 | 两轮 5000/5001 整帧分别为 196/224 字节，只留前 16 字节。二次上车原日志在 52.898 s 启动封面文件交换，文件大小为 0。`0x5acc0` 构造 id、命令 4、u64 大小与 u16 类型 2。 |
| iAP2 HID | `0x626d8–0x62740` 读 6800 参数 0/1/2/4，`0x64f94–0x64fe0` 建 HID 后直接返回。`0x64504–0x64558 → 0x654b0` 从 6802 取组件 0 和报告 1，再进入 `HidSim_Input`，`0x8a6a8` 用描述符位偏移和宽度取值。盒子两轮均注册 B0/B5/B6，样本未录到实际的 6802 按键边沿。 |
| AirPlay HID 与桥接 | `eventCommand (0x45df4)` 将 `hidSendReport` 的 uuid 和报告送入 `HidSim_Input (0x36c50)`，`0x36cf8 → 0x35e70 → 0x35de0 → 0x8a1e0` 解码并映射。根据来源走 Linux 虚拟输入或 `0x8fec0` 的 `XZ_KEY`，后者在 `zlink_server:0x2ac40` 进入对应源分支。盒子手机侧 `iap2_sim_hid_start` 另用 `/dev/hidg0`。 |
| Usage 表 | `0xb1a68` 与桥接表 `0xbcf94` 可对照 B5→Linux 0xa3、B6→0xa5、CD→0xa4，XZ_KEY 分别为 4/5/3。Consumer 0224 为返回，Button 01 为确认，方向轴独立处理。原始表 `0xb1ac8` 的 B0 与 `0xb1af0` 的 B9 均映射到 0xcf（播放）。`0xb1ae8` 的 B7 映射到 0x80（停止）。 |
| Siri 与导航音频 | `audio_start (0x1ea34)` 和 `0x1ed20` 区分 MEDIA/TEL/SIRI/NAVI/REC/RING，导航用独立 alt AudioDef。`0x41998` 写 SETUP 的 audioType。Siri 为 type 100/speechRecognition，导航为 type 101/default。type 101 在 SETUP 前发 `duckAudio`（`0x41670 → 0x41bc0`），在 TEARDOWN 前发 `unduckAudio`（`0x41f40 → 0x42188`）。两个命令的渐变参数均为 100 ms。libAirPlay 的 `AirPlayAudioFormatToASBD (0x1dc64)` 中，`0x1df3a` 为 bit 29/24 kHz/480 帧，`0x1df4e` 为 bit 30/48 kHz/960 帧，均为 20 ms。`_AirPlay_SendAudio (0x40bc8)` 用 ASBD 的帧数推进 RTP 时钟。现有成功日志只覆盖能力和监听，未采集独立 Siri/导航播放闭环。 |

## 收屏、会话停止与重新邀请

- 活动会话中 `0x38c08` 以 `streams=[{type:110, uuid}]` 发屏幕 TEARDOWN，`0x41ed8` 以 `streams=[{type}]` 发音频 TEARDOWN。两者复用会话 URI，要求活动字节 +2 非零、停止字节 +3 为零。
- `CarplayStop (0x2a5e8)` 停定时器，并在无线标志有效时调用 `wlan_disconnect (0x746b0)` 断接口，然后调度 `0x294b8`。`_EventStop (0x28e2c)` 清 +2、置 +3 后进入 `CarplaySimSessionStop (0x48bec)`，先停音频再停视频，故活动会话的两条单流发包分支在此跳过。外层再回收 HID、资源管理、Wi-Fi iAP2、事件和 HTTP 客户端。错误入口 `0x2da90` 也可先关 fd 再投递停止。`XB_CONNECT=0,0,0,0` 属于交给 `h_send_to_fmt` 的内部通知。
- `carplay_restart (0x2a780)` 的 `0x2a888` 先调用 CarplayStop，再处理 switch timer 和 USB 停止。盒子存在局部 SETUP 与重启路径。现有样本缺主动停止前的完整 RTSP 及失败覆盖，对整场 TEARDOWN 报文和旧端点重拨策略只能用对应抓包继续确认。二次上车正向样本的控制连接由新邀请触发。

## 实车日志中可重复核对的边界

- MGU-55 的 HyperCar 581 累计日志有五轮新邀请。10:46 首轮 5703 早于交接命令应答约 6.7 s，Wi-Fi 收到 Detect 并发出 5001。其余四轮 5703 晚于应答 0.74–1.06 s，Wi-Fi 工作器无入站帧。10:47 的旧蓝牙 HS#1 已结束，持续到手动停止的是新 HS#2。另外三轮手停后先出现普通 BMW Apps 链，接着另有声明无线能力的新蓝牙链及新邀请。日志行 15427、15599、16673、17212、17226、19188、19201、20813、20830 可定位。区别应归到具体连接，车机发 WLAN 首包的内部条件未知。
- 上一组中 10:46 与 10:47 两轮的 4300（seq 124）和 4E0E（seq 125）均获蓝牙累计 ACK，且都在各轮唯一的 5703 后面。两份盒子 iAP2 摘要均未记录 5703 后的这两条报文。Wi-Fi 工作器计数只描述已路由的负载，事件通道的触摸和 UI 命令也可独立正常。
- 同车的活动会话中，`requestUI` 可在持有主屏时再次出现。车机收回主屏后，先只释放 type 110，返回 200 并收到 `changeUIContext(mobilephone)`。约 2 s 后才发生控制和事件 EOF。单流释放、归属变化、整场结束各有自己的事件。
- `hypercar-log-20261116-182446.txt` 的 IDC23 是另一车型样本。按控制连接及 CSeq 配对，36 次有响应的主屏 SETUP 全为空体 400。31 次为相对 URI、25 ms，5 次为绝对 URI、75 ms。请求均是同样四项流字段。在新轮控制连接 #3/#5（行 12438–12518、12773–12853）先拒绝屏幕、尚未 RECORD。历史 #17（行 8844–8872、9066–9095）已获 RECORD 200 并收到车机归还借屏，仍拒绝屏幕。样本的拒绝早于视频 TCP 与首帧，URI、延迟及 RECORD 先后的单独影响均未确定。
