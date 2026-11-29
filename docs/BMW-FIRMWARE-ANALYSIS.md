# BMW MGU22 / ID8.5 固件分析

本文汇总车机侧的设备管理、无线 CarPlay、Wi-Fi iAP2、通话及导航。车机固件的分支、盒子实际收发和 HyperCar 的实现分别列明。ID6、ID9 或其它 MGU 版本的行为以对应设备的声明和实车样本为准。

## 样本与复核

本轮从 `swfl_00009FC6` 的 `ivi_fs.zip` 读取下列文件。路径以压缩包内 `ivi_fs/rootfs/` 为起点。版本来自包元数据，偏移为对应文件的字符串偏移，便于定位反汇编交叉引用。

| 文件 | 版本或 SHA-256 |
|---|---|
| `usr/bin/devicemanager` | `2:2208+gitr3846+4849e7d-r0.2` · `b5c1f7cbcdff8f415a65909f74e9b41ffa263fb6e233317521a2def2a8303a21` |
| `usr/bin/carplay` | `24.51.3+gitr0+35e7aa2885-r0.2` · `40e6fa6e09222add968aa4f6743033c14adb12afaf1501ec20a7a339ad1fec1a` |
| `usr/lib/cinemo/libNmeIAP.so` | `75666c0de067b4ba21b322547bdd907f8be379bafef13e4558dbea92ac15b836` |
| `usr/lib/cinemo/libNmeCarPlay.so` | `040efbd11f8223c1d78ab093018ab52e29c6a9277dd4788ebd4429c48e0918c2` |

实车报文用 [MGU-55 盒子成功样本](BMW-BOX-CARPLAY-FLOW.md)与 [iPhone HCI 采集](IPHONE-HCI-CAPTURE.md)交叉核对。字符串用于定位处理分支。分支是否在某轮运行、字段实际取值以及车机界面结果，以对应实车日志和抓包确认。

## 设备身份、首次配对与二次上车

### 车机侧阶段

| 阶段 | 固件可复核入口 | 能确认的行为 |
|---|---|---|
| 设备记录与角色 | `CarPlayHandler::isCarPlayCapable`（`devicemanager +0x16b00c0`）、`startConnection`（`+0x16b0128`） | 先按设备记录判断 CarPlay 能力，存在不可用时重新调度和结束的分支。点击已有条目的 CarPlay 图标从该设备的连接状态进入。 |
| 蓝牙实例与拨号 | `BtConnecting::tryConnecting`（`+0x15cc330`）、`cbConnecting`（`+0x15cc2f0`）、`CarPlayHandler::connectIAP`（`+0x16b0340`） | 连接过程区分 IAP2 已连接、IAP2 未连接和蓝牙后端缺失。SDP 和 RFCOMM 属于后续可单独观测的阶段。 |
| 记录关联 | `WiFi IAP Identification ID`（`+0x16b06d8`）、`IAP Device ID:`（`+0x16b06f8`）、`Merge Device - New Device ID:`（`+0x16b0708`） | Wi-Fi iAP2 识别和设备记录归并存在显式路径。同一手机的蓝牙子记录、无线子记录、投屏身份需分别追踪。 |
| 停止与回连 | `disconnectCarPlay`（`+0x16b0310`）、`IAP2 Connect State`（`+0x16b0870`）、`IAP2 is not Connected on this device Record`（`+0x16b0888`） | 断连读取特定设备记录的 IAP2 状态，并有有界重试和 lastActiveId 更新路径。清理状态需要按设备实例观察。 |

旧配对条目点击后立即报“连接失败，请检查移动设备上的蓝牙和 WiFi 设置”的样本，需对齐车机 `tryConnecting → cbConnecting`、设备记录 ID、ACL、SDP 和 RFCOMM。当前固件能定位 `IAP2 already connected`（`+0x16b0378`）、`BluetoothBackend not found`（`+0x16b0390`）和 `SDP_ERROR`（`+0x1701bb0`）。该样本缺少车机侧逐段日志，蓝牙错误 7 是否在本次 RFCOMM 拨号前返回、是否映射为 `eTEMPORARY_ERROR` 并触发该弹窗，仍待同轮验证。“已连接”分支会影响是否再发起 IAP 连接，现有证据无法确定该次点击命中了它。

### HyperCar 首配与回连使用的身份

| 字段 | 来源与生命周期 |
|---|---|
| 配对蓝牙地址、`0x4300` 的蓝牙组件地址、ctrl TXT `id` 和 AirPlay `deviceID` | 使用可信的手机蓝牙身份；回连可按实际配对车机复用该车已确认的身份。显示名是独立字段。Android 无法读出真实地址时，应结合日志核对该轮实际使用值。 |
| `0x4E0C` 设备 UUID | 蓝牙和 Wi-Fi 使用同一共享设备 UUID，另有本轮 AirPlay `sessionUUID`。 |
| AirPlay SETUP `macAddress` | 取本轮可核实的 Wi-Fi 站点地址；该字段与蓝牙 `deviceID` 各有用途。 |
| 车机热点 SSID、BSSID、频率 | 热点信息和配对身份分开。固件含 `Bssid2g`、`Bssid5g`（`devicemanager +0x1675198/+0x16751c0`）以及更新 Wi-Fi MAC 的路径（`+0x16a6050`）。已知 SSID 可帮助快速复用，本轮 Network 仍是提交 ctrl 及会话的归属。 |

HyperCar 以车机及精确 SSID 保存成功会话实测的 BSSID、频率。与本轮信道冲突时跳过历史定向提示；定向请求无关联进展时在原总期限内回退一次 SSID-only。已关联而等地址时继续等待。换网、掉线和新凭据会使先前的 ctrl 证明失效。RFCOMM 的取消、首写、socket 关闭和首个 `0x4301` 交接均按连接归属处理。

关联代码见 [手机身份](../app/src/main/java/io/github/hypercar/net/PhoneIdentitySnapshot.kt)、[ctrl 网络证明](../app/src/main/java/io/github/hypercar/net/CtrlNetworkProof.kt)、[RFCOMM](../app/src/main/java/io/github/hypercar/iap2/Iap2Bluetooth.kt)、[热点选择](../app/src/main/java/io/github/hypercar/net/WifiJoiner.kt)。

## ACL、RFCOMM 到 Wi-Fi iAP2

1. **ACL 和 SDP。** ACL 仅证明底层蓝牙连接，SDP 记录、RFCOMM 通道、socket 接通和 iAP2 Detect 分开记录。一个 HCI 样本里的同 UUID 双记录只有第二条包含 `ProtocolDescriptorList`，Android 返回 `scn:0` 的那次没有拨入第二条记录的通道。
2. **蓝牙 iAP2。** Detect、SYN/SYN|ACK 和链路 ACK 建立本轮会话表，再处理 `0x1D00/0x1D01/0x1D02` 和 MFi。有效的新 `0x1D01` 按当前认证阶段确认，同一声明只确认，冲突或截断的声明沿用上一份有效能力。控制 v1 回连等待本轮 `0x1D00` 的实际回复。
3. **热点和端点。** `0x5702/0x5703` 用于蓝牙入网前的旧式热点凭据交换。`0x4300/0x4301` 对应无线可用性和 CarPlay 会话；`0x4301` 也可携带热点信息。多组参数保留组边界，先核对各组显式凭据及单值字段，再汇集地址。换凭据后旧端点失效。MGU 成功样本中，手机可在只收到 `0x5703` 时经热点上的 ctrl 邀请继续。
4. **控制邀请与 AirPlay。** 在本轮网络上发布 `_carplay-ctrl._tcp` 并监听，按本轮证明接受 `/ctrl-int/1/connect`。NSD 注册、车机解析、TCP 接入、HTTP 200 写出和邀请移交是不同阶段。AirPlay 配对、会话 SETUP、资源与媒体继续按档案进行。
5. **Wi-Fi iAP2。** AirPlay 事件和控制入口都可能承载 `iAPSendMessage`，业务数据进入同一轮链路。重认证时，首个 ACK 必须对应本轮实际写完的 SYN|ACK。MFi 期间有效识别更新暂存，认证完成后按顺序回 `0x1D02`。保留 `0x4E0C` 和 READY 顺序；所有档案在 Wi-Fi 首次认证及重认证均省略 `0x5702`。蓝牙入网前的凭据请求仍按档案工作。

报文实现见 [CSM 字段与数组解析](../app/src/main/java/io/github/hypercar/iap2/Iap2Messages.kt)、[蓝牙会话](../app/src/main/java/io/github/hypercar/iap2/Iap2SenderSession.kt)、[Wi-Fi iAP2](../app/src/main/java/io/github/hypercar/iap2/WifiIap2Protocol.kt)。

## Wi-Fi 状态订阅、通话与音乐卡片

固件 `libNmeIAP.so` 有电源、蓝牙连接、通话、通信及 Now Playing 的订阅或回调。定位点包括 `StartBluetoothConnectionUpdates`（`+0x1e6d38`）、`StartCallStateUpdates`（`+0x1e6e40`）、`OnCommunicationsUpdate`（`+0x1e8198`）、`OnNowPlayingUpdate`（`+0x208328`）和 `OnNowPlayingCoverArt`（`+0x201578`）。

| 交互 | 现行答复与检查点 |
|---|---|
| `0xA100 → 0xA101`，`0xA102` 停止 | 车况更新按实际已写出的订阅接收。车机撤回接收 `0xA102` 的能力时保留待停止状态，有效恢复后补一次。 |
| `0xAE00 → 0xAE01`，`0xAE03` 相关状态 | 相同请求复用当前订阅，首条之后按变化发送；可选布尔字段仅在请求且有效时回 0/1。 |
| `0x4E03 → 0x4E04`，`0x4E05` 停止 | 在当前车机声明可收 `0x4E04` 时回组件 ID 和空标记。撤回后挡住未起发回复，已起发的分片和必要重传照常完成。 |
| `0x4154 → 0x4155`，`0x4156` 停止 | 以本次订阅的新鲜可信采样答首条，通话状态在参数 2。查询失败保留等待；已写出后才记首答。 |
| `0x4157 → 0x4158`，`0x4159` 停止 | 后台采样绑定 SIM 和订阅代次。只答请求且可确认的字段；字段 9 是麦克风静音状态。信号和注册状态缺失时省略。 |
| `0x415A`–`0x415D`、`0x415F`、`0x4160` | 车机有发起、接听、挂断、交换、保持、静音路径。App 仅在本轮通话、实际权限和动作条件成立时交给 Android Telecom。 |
| `0x5000 → 0x5001` | 状态与媒体元数据按订阅发送。固件分开收取元数据和封面文件。先确认封面 SETUP 可入队，再让线上先写的 `0x5001` 带封面 ID；SETUP 写出后启动超时。换歌按本轮传输 ID 丢弃未起发旧图并按序发送取消。 |

通话音频有独立的 AirPlay `Telephony` 资源路径，`libNmeCarPlay.so +0xfc068` 可定位 `OnSessionDisableBluetooth`。HFP/SCO 由设备管理侧管理，`devicemanager +0x1704bb8/+0x17047f8` 可定位 HFP 配置和 SCO 超时。手机蓝牙页面显示已断开、`disableBluetooth` 已写出、Wi-Fi iAP2 READY 三项都不足以判断来电时 HFP 始终在线还是由系统恢复。用同轮 HFP Profile、SCO 实际路由及同一通电话的 AirPlay 起流和回执区分。应用图标和 VoiceOver 状态、焦点光标仍按未接入能力处理。

实现见 [状态订阅](../app/src/main/java/io/github/hypercar/iap2/Iap2StatusSubscriptions.kt)、[通话控制](../app/src/main/java/io/github/hypercar/iap2/Iap2CallControl.kt)、[音乐与封面](../app/src/main/java/io/github/hypercar/iap2/Iap2NowPlaying.kt)和 [通话实车验证](VALIDATION.md)。

## HUD、仪表和目的地交接

| 功能 | 固件定位 | HyperCar 行为 |
|---|---|---|
| HUD 路线状态 | `libNmeIAP.so` 的 `OnRouteGuidanceUpdate` 和 `OnLaneGuidanceInformation`（`+0x1e83e0/+0x1e8418`）。`carplay +0x5c7b88` 记录原生导航活跃或订阅停止时忽略车道更新。 | 车机 `0x5200` 按组件开始，`0x5203` 停止。先写支持的 `0x5204` 车道、`0x5202` 路口，再由 `0x5201` 引用。状态字段分别携带真实 ETA、剩余时间、米数、显示文本和单位。公里单位为 0，米为 2。同名道路换路口、切源或导航结束按代次清掉旧引用及缓存，已起发的分片写完整。 |
| 仪表地图流 | `ICDisplay::onSuggestUiUrls`、`ShowUI(...alternateDisplayUuid)`、`StopUI(...alternateDisplayUuid)`（`carplay +0x53f4a0/+0x53f6d8/+0x53ef18`）。 | `suggestUI` 按实际导航代次去重。用本轮仪表 UUID、RTSP 连接及命令次序接受 `showUI/stopUI`。首字节前复核授权和导航代次。旧流清理确认后才建新流，视频帧同时绑定取帧时的卡片实例。 |
| 目的地交接 | `carplay +0x53b480` 发起接收，`+0x53b620` 显示原生导航不可用时关闭交接，`+0x5c3170/+0x5c3220` 为目的地处理及 locale 拒绝线索。 | `0x10DA` 订阅，`0x10DB` 发送本轮明确授权的目的地，携带独立交接 ID、坐标组和 locale，可带真实目的地名、地址。`0x10DA` 带空参数 0 请求来源名称时，且名称真实可用，才带 `0x10DB` TLV 7。`0x10DC` 撤回；`0x10DD` 回执只在完整写出及本轮授权确认后提交。 |

HUD 是 iAP2 路线数据，仪表地图是独立视频会话。车机订阅仅建立报文接收范围。导航资源申请由实际路线驱动，原生导航优先。主屏资源、HUD 与仪表的授权分别检查。

实现见 [HUD 路线报文](../app/src/main/java/io/github/hypercar/iap2/RouteGuidanceSession.kt)、[目的地交接](../app/src/main/java/io/github/hypercar/iap2/Iap2DestinationSession.kt)和[仪表视频](../rust-core/src/cluster_screen.rs)。

## 实车复核边界

- 保留原配对，分别记录首次配对、二次上车自动回连、二次上车点击旧条目的时间。车机手动点击后的主动拨入单列。对齐 HCI、`BT-ACCEPT`、`BT-CAFF`、`CTRL-DIAG`、`WIFI-IAP` 和两侧断连，逐段确认连接停在哪一层。
- 通话按铃响、接听、挂断或切换分段，记录同车的 HFP/SCO 归属、AirPlay Telephony 和手机本地音量恢复。缺查询结果时保留未知状态。
- HUD、仪表和目的地交接分别验收真实显示、清空和回执。写出报文、收到链路 ACK 或 RTSP 200 是可复核的中间状态，车机业务结果由实际表现和业务回执确认。
