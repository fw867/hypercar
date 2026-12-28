# BMW MGU22 / ID8.5 固件分析

本文汇总车机侧的设备管理、无线 CarPlay、Wi-Fi iAP2、通话及导航。车机固件的分支、盒子实际收发和 HyperCar 的实现分别列明。ID6、ID9 或其它 MGU 版本的行为以对应设备的声明和实车样本为准。

## 样本与复核

本轮从 `swfl_00009FC6` 的 `ivi_fs.zip` 读取下列文件。路径以压缩包内 `ivi_fs/rootfs/` 为起点。版本来自包元数据，偏移为对应文件的字符串偏移，便于定位反汇编交叉引用。

| 文件 | 版本或 SHA-256 |
|---|---|
| `usr/bin/devicemanager` | `2:2208+gitr3846+4849e7d-r0.2` · `b5c1f7cbcdff8f415a65909f74e9b41ffa263fb6e233317521a2def2a8303a21` |
| `usr/bin/Hmi8` | `9913ca569bfc78eb2b6174d0660855dc324a7b261667e0b9d20bc9352308062c` |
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

旧配对条目点击后报“连接失败。请检查移动设备上的蓝牙和WiFi设置。”的样本，需要对齐车机 `tryConnecting → cbConnecting`、设备记录 ID、ACL、SDP 和 RFCOMM。当前固件能定位 `IAP2 already connected`（`+0x16b0378`）、`BluetoothBackend not found`（`+0x16b0390`）和 `SDP_ERROR`（`+0x1701bb0`）。本次点击缺少车机侧逐段日志，尚不能确认 `connectIAP` 命中的分支及后端回调结果。

`BluetoothState::BtConnecting::tryConnecting` 的入口是 `0x7229d0`，`cbConnecting` 的入口是 `0x722630`。该回调的 `CommandResults` 值 7 经转换表 `0x15babe8` 跳到 `0x60d630`，名称为 `TIMEOUT`。诊断接口 `DtcDiagFrontend::setSIFDTC` 使用 `SifDtcErrorCause`，值 7 在该接口才对应 `DHCP_ERROR`（`0x14b5f44 → 0x14b60d8`）。

ID8.5 在可发现窗口结束后，可为仍有效的已知车机 ACL 补开一次窗口。要求 ACL 仍在十秒有效期内，目标与会话一致，且尚无 iAP2 或邀请。

### Hmi8 连接失败提示

`swfk_0000a6b1_007_023_004/rootfs/db/sqltext.db` 的 `texts` 表中，简体中文（`language = 11`）有三个资源使用同一句蓝牙和 WiFi 设置提示。以下代码地址为 `Hmi8` ELF 虚拟地址。

| 资源 ID / SID | 已定位的调用 |
|---|---|
| `0x19080` / `1OI9V` | `CComDLConnectionErrorActivity::onShowConnectingError` 在 `0x9830250` 构造 `0x20019080` 并设置标签。`onShowPairingState` 在 `0x982eff4` 也有一个分支使用同一资源。 |
| `0x1fb48` / `1OI9A` | `onShowPairingState` 在 `0x982f7e0` 和 `0x982f840` 构造 `0x2001fb48`。 |
| `0x17f20` / `402151` | 文本表中存在，调用点尚未确认。 |

车机能力启用状态从 `CDevComDeviceList::onEnableCapabilityStatusEvent`（`0x97413d0`）传给 `CComDeviceListService::onEnabledCapabilityStatus`（`0x9725b24`）。HMI 枚举值 4 为 `ePERMANENT_ERROR`，符合设备列表状态条件时，服务在 `0x9725d24–0x9725d78` 发布连接失败事件，错误界面在 `0x98318c0–0x983190c` 将该事件注册到 `onShowConnectingError`。无状态参数，或参数 `isNotInRange` 缺失或为 0 时，界面可选 `1OI9V`。该参数为真时，这条路径改用带设备名的超出范围提示 `1OI9L`（`0x216a8`）。

HMI 枚举值 3 为 `eTEMPORARY_ERROR`。同一个服务回调从 `0x9725d90` 走到 `openBtErrorCase(deviceId, 5)`，这一分支在 `0x971d650` 选择 `1OI2L`（`0x2e760`），文案为“移动设备不在有效范围内。请确保移动设备上的蓝牙已启动。” 两个状态分别解释各自的 HMI 分支。要定位本次旧设备点击的底层失败原因，仍需同一次复测中的设备记录 ID、角色、`EnableCapabilityStatusEvent` 和 `BtConnecting::cbConnecting` 结果。

### devicemanager 生成 `ePERMANENT_ERROR` 的路径

下面的地址均属于 `devicemanager`。能力启用状态由 `GlobalSequencer::checkAndNotifyEnableCapabilityStatus`（`0x11b9f34`）走前台通知路径。以下分支向该方法传入 `EnableCapabilityStatus(4)`。

| 阶段 | 已确认的分支 |
|---|---|
| 设备和角色前置检查 | `isEnableCapabilityNeeded` 可因车机设备记录不存在（`0x11be830`）、待删除（`0x11be8f4`）、蓝牙模式不允许（`0x11bea4c`）、车机蓝牙不可用（`0x11bf500`）、记录仍为半配对（`0x11bf614`），或角色无对应能力及记录不支持请求角色（`0x11bfaa4`、`0x11bfbdc`）报告此状态。具体检查受请求角色影响。 |
| CarPlay 技术启用检查 | `enableCapability` 的 CarPlay 路径中，车机启用 BT（`0x11c34d0`）或 Wi‑Fi（`0x11c375c`）失败时可直接报告此状态。该阶段可早于 iAP2 拨号。 |
| 车机启用队列超时 | `enableCapabilityQueueTimeout` 在 `0x11c0fc8` 重新检查 `isEnableCapabilityNeeded`。如果该角色仍需要启用，在 `0x11c0fe4 → 0x11c101c` 报状态 4。请求可能在队列里超时，尚未执行本轮 iAP2 拨号。 |
| 连接完成回调 | `cbEnableCapability` 收集失败角色，并区分取消（`isEnableCanceled`）。未取消且失败标志保留时，在 `0x11c6278 → 0x11c62a0` 发状态 4。这里的输入是启用流程的结果和角色列表。 |

`CarPlayHandler::startConnection` 对车机记录做能力检查后调用 `connectIAP`（`0x10eecb4`）。该方法有三个分支。

- 车机记录中的 iAP2 已连接时，以 `CommandResults::OK` 直接调用 `connectionResultIAP`（`0x10eef74 → 0x10eef7c`），跳过这次蓝牙拨号。后续仍会检查 Cinemo iAP 设备的就绪状态。
- iAP2 未连接且蓝牙后端存在时，从同一车机记录取 `BluetoothDeviceRecord::getCommonApiInstance`、绑定全局设备 ID，再发起 capability 5 的蓝牙连接（`0x10eee68 → 0x10eeef4`）。`BluetoothState::BtConnecting::cbConnecting` 在仍属当前连接状态时转发生效的 `CommandResults`（`0x7228b8 → 0x7228c0`）。`connectionResultIAP` 收到非 `OK`，或本轮已被取消，会记录 `IAP connection failed` 并调用 `disableDevice`（`0x10ef7e4 → 0x10ef830`）。随后报告的 HMI 枚举仍取决于上层启用流程和角色。另一个同名方法 `GlobalSequencer::cbConnecting` 对 `CommandResults::NOT_AVAILABLE`（值 12）有发状态 3 的分支（`0x11aad14 → 0x11aad68`）。
- 蓝牙后端缺失时，`connectIAP` 记录 `BluetoothBackend not found` 后返回（`0x10eefac → 0x10ef09c`）。该分支内没有发起蓝牙连接或发送能力状态。

以下分支返回连接失败结果，需结合上层启用状态判断是否触发这次弹窗。

- `CAPIWrapper::cbConnect` 在蓝牙连接失败后可按车机记录的 `isHalfPaired()` 状态终止重试，并将 BlueZ 错误映射后交回连接回调（`0x74c754 → 0x74c7f0`）。可按日志 `device is half paired, no need to retry` 和蓝牙实例确认。手机抓包中的链路密钥可以验证该 ACL 的认证，无法读取车机给该条目保存的配对状态。
- `enableCapability` 的回连分支还区分车机 Wi‑Fi 电源切换中与未激活。前者发出 `CarPlay Reconnection - WiFi Switching Power` 并调度定时任务（`0x11c3b00 → 0x11c3bc8`），后者发出 `Fail CarPlay Reconnection - WiFi Not Active` 并交回 `CommandResults::ERROR_NOT_POSSIBLE`（`0x11c3c18 → 0x11c3c40`）。这组分支与表中直接发状态 4 的技术启用失败分支分别处理。
- `connectionResultIAP` 收到成功后调用 `CinemoHandler::isCarPlaySupported`。该调用返回假时有转为 `ERROR_NOT_POSSIBLE` 的分支（`0x10ef338`、`0x10ef640 → 0x10ef664`）。若仍在 OOB 配对中且能力检查未成功或 iAP 设备尚未打开，还有定时复查及达到上限失败的分支（`0x10ef44c → 0x10ef634`）。另有 `connStatusTimeout` 按当前设备 ID 上报 `connStatusCarPlay(..., false, ...)`（`0x10f33f0 → 0x10f3440`）。

#### `Device not paired` 和 `Function not capable` 的实际判断

- `Device not paired`（`0x11bf5ec`）的条件是请求角色通过前面的检查、且非 `CARLIFE`（角色 `0x32`）、`BluetoothDeviceRecord::isPaired() == true` 及 `isHalfPaired() == true`（`0x11bf55c–0x11bf5c0`）。`isPaired` 读取蓝牙记录 `+0xb8`，`isHalfPaired` 检查 `+0xbc` 非零。`CAPIWrapper::cbPaired` 按蓝牙实例定位记录（`0x764bf8`），按车机配对回调设置半配对状态和 `paired`（`0x764dac`、`0x764dc0`、`0x764fd0`）。同步和持久化加载也是 `setPaired` 的写入来源。即使手机 HCI 有已知 Link Key 认证，这条旧条目仍可能挂着半配对状态。AirPlay `pair-verify` 属于后续会话，无法写入这个车机蓝牙字段。
- `Function not capable`（`0x11bfbb4`）在车机角色配置有对应 profile 后，调用 `GlobalDeviceRecord::isCapable(role)`（`0x11bfb6c`）。它读当前条目 `+0x828` 的角色状态数组，对 `CARPLAY`（角色 2）读取索引 2，值大于 0 才通过。默认 `createFunctionCapabilityMap` 的 CarPlay 条目关联 capability 6（`0x11f8120–0x11f815c`）。`UUIDInterpreter` 把 `2d8d2466-…`（CarPlay Phone）映射为 6，把 `…decacafe`（Wireless iAP）映射为 5（`0x8a303c–0x8a3098`）。蓝牙服务代理就绪时的 `serviceAvail` 把能力和实例写入车机记录并调用 `updateCapableFunctions`，后者按角色映射和记录内的能力调用 `setCapable`（`0x75fe38–0x75febc`、`0x76079c`、`0x760d08`）。`has no associated profiles` 则来自车机角色配置表的查找，在读取该记录角色状态之前就能失败。
- HyperCar 在 BMW ID8.5 使用 Android RFCOMM 服务注册两种 CarPlay 标记和 Wireless iAP。三次 511 字节的通用 SDP 响应均包含 `CarPlay Phone`、`CarPlay Discovery` 和 `…decacafe`，旧入口前的第一次响应与新列表成功后的响应字节一致。如果 App 停止 SDP 或注册失败，车机在重新探测时可能读不到建立 CarPlay 角色的输入。本次抓包可排除手机在这次通用 SDP 响应中漏发这三个 UUID，仍需车机日志确认它把哪条蓝牙实例的能力归到了哪个全局 ID。

`cbUUID` 和 `cbUUIDAttribute` 可以记录 UUID 及其映射，但这两个回调没有写入能力或角色。`serviceAvail` 在按蓝牙实例找不到有效全局记录时提前结束（`0x75fcc0–0x75fce8`）。它还会按车机编码拒绝写入无线 iAP 能力 5（`0x75fcfc–0x75fd68`，日志 `Coding does not allow BT IAP profile`）。`serviceDestroy` 有按蓝牙实例反查、删除该子能力再写回记录的分支（`0x75f36c–0x75f3e0`）。`eraseCapability` 修改子能力表，这条删除路径没有直接重算角色数组。`CarPlayHandler::isCarPlayCapable` 另检查角色技术处于启用状态、记录 ID 有效、同一记录仍持有子能力 6（`0x10ed8d4`、`0x10ed988–0x10ed9c8`）。因此单看 SDP、HMI 图标或其中一个状态无法判断拨号前检查是否通过。

能力 6 还有两条补写路径。`checkConnectionRequirementsPoll` 在进行 OOB 配对且能力 6 缺失时补写并重算角色（`0x74dfb0–0x74e0b8`）。`openIapConnection` 在读取 iAP 标识后询问 `CinemoHandler::isCarPlaySupported`，该调用返回真且能力 6 缺失时也补写并重算角色（`0x74f100–0x74f238`）。这两条路径给出了新设备流程重新补齐角色的可能方式，对照样本缺少车机回调日志，尚不能确定实际命中的路径。

`libNmeIAP` 将 `0x4E0D` 的单字节参数 0 写入无线支持状态（`0x1690d0 → 0x159ef0`、`0x1716d0–0x1716d4`、`0x17a3a0–0x17a3c4`）。`CinemoHandler::isCarPlaySupported` 从同一记录的能力 5 取 iAP URL（`0xaeb294–0xaeb2a0`），其 VFS 检查读取 `CINEMO_METANAME_VFS_IAP2_WIRELESS_CARPLAY_STATUS`（`0xb24554–0xb24588`）。这确认了 `0x4E0D` 属于能力上报，退出连接应沿用正常的会话释放流程。

### 旧设备 CarPlay 图标与新设备列表选手机

| 操作 | 固件入口与状态 |
|---|---|
| 点击旧设备的 CarPlay 图标 | `CComDeviceListWrapper::onConnectedDeviceClicked` 保存当前条目的设备 ID。投屏图标经 `switchProjectedModeDtbRoleStatus`（`Hmi8 0x9884140`）选择 CarPlay 角色（`ERole = 2`），普通启用分支经 `switchRoleStatus` 调用 `CComDeviceListService::enableCapability`（`0x9726380`）。该方法取已保存的设备 ID，按角色发起启用。 |
| 从“连接新设备”列表点手机名 | `CComDLSearchActivity::onClickDevice` 读取当前搜索结果行的设备 ID，并调用 `selectDevice`（`Hmi8 0x97ef768 → 0x9716dc8`）。后者调用 `internalSelectNewDevice`（`0x9716f70 → 0x9733000`），车机服务进入 `GlobalSequencer::selectNewDevice`（`devicemanager 0x1193804`）。该流程读取所选记录、检查蓝牙配对状态及蓝牙类型，再走添加设备流程中的连接或配对分支。经典蓝牙记录已配对时存在保留配对并继续的分支（`0x11942c4–0x119441c`）。 |

“连接新设备”也可作为旧条目启用失败弹窗的标题。`onShowConnectingError` 设置正文 `1OI9V` 后调用 `updateFeatureUI(0xbe)`（`Hmi8 0x983006c–0x9830074`）。无超出范围标记时，`updateFeatureUI` 在 `0x982ae48` 选择标题资源 `1OIJ2`（`0x1ddc8`），其简体中文即为“连接新设备”。搜索界面也使用同一标题资源。

`onShowPairingState` 也能使用正文 `1OI9V`（`0x982eff4`）。界面状态 `0x186`、`0x2c2` 和 `0xbe` 汇合到该分支，对应“WiFi”、“ANDROID AUTO”和可选用“连接新设备”标题的界面。`0xbe` 从 `0x982f050–0x982f054` 汇入，并于 `0x982f174–0x982f17c` 传到 `updateFeatureUI`。因此标题和正文的组合也可能由配对界面事件产生，现场可通过 Hmi8 的 `SShowPairingState` 与 `onShowConnectingError` 回调区分。旧图标入口已经确认走 `enableCapability`，尚未看到其失败时派发配对界面事件的实车证据。

`devicemanager` 中，旧条目的 `CarPlayHandler::startConnection` 在 `0x10edd60` 用传入的全局设备 ID 查记录，再把结果传给 `connectIAP`。新列表的 `GlobalSequencer::selectNewDevice` 在 `0x11938d4` 用搜索结果行传入的 ID 查记录。两者均调用 `getRecordById`，它逐条比较 `getGlobalId()` 并在找不到时返回空记录（`0x11241e8–0x1124290`）。这两个查找点没有调用旧 ID 映射；相比之下，断开或连接通知 `CinemoHandler::cbIAPConnectionStatus` 在找不到原记录时会调用 `getIDMatchOld` 再查（`0xaef384–0xaef47c`）。`metadataCarPlay` 的 Wi‑Fi iAP 元数据还支持按名称和 MAC 查候选记录，按 Wi‑Fi 和 iAP 标识条件走合并路径（`0x10f2260–0x10f2428`）。现场需要两个入口实际传入的 ID，才能确认是否涉及这条路径。

区分是否拨号可用两组车机日志。`IAP2 already connected` 表示该次 `connectIAP` 走本地成功回调，未调用蓝牙后端。接下来 `connectionResultIAP` 仍会按回调绑定的 ID 查记录（`0x10ef264`），检查 `CinemoHandler::isIAPDeviceOpen`（`0x10ef3ec`）。拨号路径取该记录的 `getCommonApiInstance`，底层 `CAPIWrapper::cbConnect` 会按该实例反查全局记录（`getRecordByBtCapiInstance`，调用点 `0x74c3cc`）。应将这条记录的 ID 与 `tryConnecting`、`cbConnecting` 以及发起请求的 ID 对齐。App 日志的 `BT-ACCEPT=0` 统计不到监听 socket 以下的 SDP 和 RFCOMM 请求。

RFCOMM 结束后，AirPlay 会话可以继续。已验证主动退出时整会话 `TEARDOWN` 获得 RTSP 200，App 随后清理持有的 RFCOMM。

同车 HCI 对照中，旧入口与新列表收到相同的通用 SDP 服务列表。旧入口只打开常规蓝牙服务，车机随后以 HCI `0x13` 结束 ACL。新列表走定向 `…decacafe` 查询并打开 Wireless iAP RFCOMM，AirPlay 复用原配对。实际命中的车机记录与拨号前分支仍需车机日志确认。Android ACL 句柄是临时链路编号，车机全局设备 ID 是独立的记录键。

### HyperCar 首配与回连使用的身份

| 字段 | 来源与生命周期 |
|---|---|
| 配对蓝牙地址、`0x4300` 的蓝牙组件地址、ctrl TXT `id` 和 AirPlay `deviceID` | 使用可信的手机蓝牙身份；回连可按实际配对车机复用该车已确认的身份。显示名是独立字段。Android 无法读出真实地址时，应结合日志核对该轮实际使用值。 |
| `0x4E0C` 设备 UUID | 蓝牙和 Wi-Fi 使用同一共享设备 UUID，另有本轮 AirPlay `sessionUUID`。 |
| AirPlay SETUP `macAddress` | 取本轮可核实的 Wi-Fi 站点地址；该字段与蓝牙 `deviceID` 各有用途。 |
| 车机热点 SSID、BSSID、频率 | 热点信息和配对身份分开。固件含 `Bssid2g`、`Bssid5g`（`devicemanager +0x1675198/+0x16751c0`）以及更新 Wi-Fi MAC 的路径（`+0x16a6050`）。已知 SSID 可帮助快速复用，本轮 Network 仍是提交 ctrl 及会话的归属。 |

HyperCar 以车机及精确 SSID 保存成功会话实测的 BSSID、频率。与本轮信道冲突时跳过历史定向提示；定向请求无关联进展时在原总期限内回退一次 SSID-only。已关联而等地址时继续等待。换网、掉线和新凭据会使先前的 ctrl 证明失效。RFCOMM 的取消、首写、socket 关闭和首个 `0x4301` 交接均按连接归属处理。

关联代码见 [手机身份](../app/src/main/java/io/github/hypercar/net/PhoneIdentitySnapshot.kt)、[ctrl 网络证明](../app/src/main/java/io/github/hypercar/net/CtrlNetworkProof.kt)、[RFCOMM](../app/src/main/java/io/github/hypercar/iap2/Iap2Bluetooth.kt)、[热点选择](../app/src/main/java/io/github/hypercar/net/WifiJoiner.kt)。

### 已配对身份、SDP 和断开状态

- **蓝牙已配对。** `CAPIWrapper::cbPaired` 以 BlueZ `CommonApiInstance` 查找车机记录（`0x764bf8`），将折算后的配对状态写到 `BluetoothDeviceRecord::setPaired`（`0x764fd0`），再更新全局记录。旧图标失败和新列表成功的抓包都显示手机复用已保存的 Link Key 并建立加密。
- **iAP2 服务能力。** `UUIDInterpreter` 将手机的 `00000000-deca-fade-deca-deafdecacafe` 映射到 capability 5（`0x8a303c–0x8a3064`）。`cafe` UUID 标识服务类型，SDP `ProtocolDescriptorList` 给出这次可拨的 RFCOMM 通道。历史 iPhone 6s 二次上车由宝马定向查 `cafe` 后拨通道 1，HyperCar 的新列表成功样本用同一个 UUID 拨通道 24。同车旧入口和新列表的通用 SDP 应答都包含 `cafe`、`CarPlay Phone` 和 `CarPlay Discovery` 三个 UUID。历史 iPhone 6s 通用浏览还带 SPP 1.2 描述符（SDP 属性 `0x0009`）。现有对照尚未证明该属性参与 ID8.5 的旧记录匹配。`0x4300` 等会话内字段发生在 iAP2 建链后，无法为本次尚未到手机的拨号提供前置信号。
- **车机识别断开。** `CAPIWrapper::cbConnected` 按蓝牙实例定位设备并更新 `BluetoothDeviceRecord::setConnected`（`0x761ab8`）。服务级 `cbStatusSub` 对 capability 5 的 `disconnected` 或 `error` 走单独分支（`0x762448–0x7624c0`），对相应设备查询 Cinemo iAP 是否仍打开，满足条件时调用 `closeIAPDevice`（`0x762898–0x762934`）。`CinemoHandler::cbIAPConnectionStatus` 处理 iAP 状态，必要时用旧 ID 映射定位合并后的记录。蓝牙设备连接、iAP2 服务连接和 AirPlay 会话连接各有独立的状态来源。

iPhone 与 ID9 的 HCI 样本确认车机先发 RFCOMM `DISC`，iPhone 回 `UA` 后结束 ACL。样本的 iAP2 帧未见 `RST` 或独立的断开业务消息，Wi‑Fi 上的 AirPlay 退出需要另行观测。iPhone 的 SDP 对照见[实车与盒子连接流程](BMW-BOX-CARPLAY-FLOW.md)。

### 合并后的设备 ID 与断开清理

`MainGlobalCommandInterface::mergeDevices` 优先选择带蓝牙技术记录的 ID 作为 `FinalID`（`0x13a15e8–0x13a1674`），另一个作为 `RemoveID`。`GlobalDeviceList::mergeDevices` 将子记录和能力合并到 `FinalID`。复制 USB 子记录时写入 `setOldGlobalID(RemoveID)`（`0x112a834–0x112a850`），复制蓝牙或 Wi‑Fi 子记录的分支均未写此字段。`getIDMatchOld` 逐条比较记录的 `OldGlobalID`（`0x1130628`），它只可找到已有该字段的记录。

#### 合并前后的配对与角色写入

| 操作 | 读取或写入的 ID |
|---|---|
| 蓝牙配对回调 | `CAPIWrapper::cbPaired` 用回调的 `CommonApiInstance` 调用 `getRecordByBtCapiInstance`（`0x764bf8`）。它修改返回副本内的配对字段，再以副本自己的全局 ID 更新列表（`0x764fd0 → 0x76501c`，显式目标 ID 为 0）。 |
| 蓝牙服务和 CarPlay 角色 | `CAPIWrapper::serviceAvail` 将服务实例映射为能力，再用对应的蓝牙设备实例调用同一个查询（`0x75fc6c → 0x75fcc0`）。同一记录副本先写能力和服务实例（`0x75fe38–0x75fe98`），再由 `updateCapableFunctions` 写角色（`0x75febc → 0x760d08 → 0x760e08`）。两个写入都用副本自己的全局 ID。 |
| 旧设备图标 | `CComDeviceListService::enableCapability` 使用当前条目保存的全局设备 ID。`isEnableCapabilityNeeded` 与 `CarPlayHandler::startConnection` 直接按该 ID 查记录。查找时没有按蓝牙实例反查或套用旧 ID 映射。 |

`getRecordByBtCapiInstance` 遍历当前列表，确认记录有蓝牙部分，然后比较其中保存的实例，匹配后返回副本（`0x11290c0–0x1129118`）。因此只含一条蓝牙记录的 BT/Wi‑Fi 合并，通常保留蓝牙 ID，合并后到达的这两类回调仍能找到 `FinalID`。若两条候选都有蓝牙技术，主合并函数优先选第一个参数（`0x13a1478`、`0x13a15e8–0x13a162c`），没有比较 `paired` 或 `halfPaired`。列表合并也仅在目标蓝牙子记录无效时复制来源的蓝牙子记录（`0x112a778–0x112a7c4`）；复制包含 `paired` 和 `halfPaired`（`0x59f3dc–0x59f3f4`）。如果两个子记录都有效，`FinalID` 保留自己的实例和配对字段。角色状态另按索引合并，`0x112a8e8–0x112a950` 取两个状态值的较大者，因此来源已经存在的 `CARPLAY` 能力状态会随合并保留。

列表的另一个风险是整条记录副本写回。两个回调都给 `updateRecord` 传入显式目标 ID `0`，因此该函数只用副本的 ID 找写入目标（`0x112a540–0x112a568`）。若目标 ID 已移除，`updateRecordInternal` 跳过空记录（`0x112a0e4–0x112a100`）；若 ID 还在而版本已改变，它记录 `List was updated after this copy was fetched! This will overwrite previous changes`，随后仍赋值，包括角色数组（`0x112a104–0x112a180`、`0x5a0010`）。这里确认的是固件的处理方式，尚未在这次实车日志看到写入与合并交错。主合并路径会调用前台合并通知（`0x13a1aa4`）并把 `RemoveID` 交给 `updateDataDeleted`（`0x13a1cd8–0x13a1ce8`），Hmi8 的 `onMergeEvent` 记录 `deviceID` 和 `mergedIDs`。如果旧图标请求确实还带 `RemoveID`，这组日志能直接确认入口和回调用了不同 ID。

`libNmeIAP` 的 `0x4E0C` 处理器读取参数 0 的 UUID 字符串（`0x169298 → 0x159db0`）。`OnDeviceUUID` 将它保存到 iAP 对象（`0x1714d4`），同一字段随后发布为 `NMEMETANAME_DEVICE_IDENTIFICATION`（`0x179ee8–0x179f14`）。`devicemanager` 的 `IAPDeviceHandler::getMetaDeviceInfo` 将此元数据读入 iAP 识别信息（`0xb320d8–0xb32130`）。蓝牙 `openIapConnection` 用它查其他记录的 iAP ID，未命中时存入当前记录（`0x74ee54 → 0x74ef04`、`0x74f070`）。Wi‑Fi `metadataCarPlay` 先按 MAC 或名称查候选，再将 Wi‑Fi iAP 的识别字符串与当前记录的 iAP ID 做逐字节比较。该分支还要求当前记录尚无 Wi‑Fi 子记录（`0x10f2174`、`0x10f2288–0x10f22e4`）。

按《Accessory Interface Specification R32》§34.2，`0x4E0C` 用于关联同时连接的 iAP2 传输。BMW 档案在蓝牙与 Wi‑Fi 交接、重认证和短暂断线时共用一个 UUID；最后一条链路断开满 60 秒后，下次建链生成新值。短时恢复记录使用手机启动次数和单调时钟，旧安装级 UUID 在升级后首次建链时被替换。诊断日志只记录 UUID 指纹。ID9 最小引导阶段仍由 Wi‑Fi iAP2 声明 UUID。

ID8.5 的 `0x4E0E` 由各条 iAP2 链路独立协商。车机识别消息的可接收清单明确列出它时，HyperCar 在设备问候中发送；重新识别首次加入它时也会上报。参数 0 是本轮手机蓝牙 MAC，参数 1 复用投射设备的 24 位逻辑有线标识，以同一蓝牙身份生成。固件 `libNmeIAP` 将两者分别发布为 `DTIN_BLUETOOTH_MAC_ADDR` 和 `DTIN_USB_SERIAL_NUMBER`。

#### 断开通知与旧 ID

合并前的 `updateMergedDeviceId` 由 USB 记录 ID 驱动（`0x13a1794–0x13a193c`）。它按旧 ID 查并迁移 Cinemo USB iAP 实例（`0xaeadb0–0xaeae88`）。`closeIAPDevice` 按传输类型及 ID 查对象，蓝牙用 `CinemoHandler +0x78`，USB 用 `+0x40`，Wi‑Fi 用 `+0xb0`。蓝牙服务级 `cbStatusSub` 还能按 `CommonApiInstance` 重新解析当前记录，因此合并保留原蓝牙子记录时，蓝牙断开通知仍可能更新 `FinalID`。

`cbIAPConnectionStatus` 和 `GlobalSequencer::connectionStatus` 都先查回调携带的 ID，直接查找失败后才调用 `getIDMatchOld`。未匹配时分别记录 `no record found device Id`（`0xaefba0`）和 `Record does not exist`（`0x11d43a0`）。纯蓝牙与 Wi‑Fi 合并后，若迟到的通知仍携带已被移除的 Wi‑Fi 记录 ID，以上分支可能无法将通知归到 `FinalID`。这体现为合并后漏更新，需要实车确认。若蓝牙记录本身是 `FinalID`，其蓝牙断开通知仍可能正确处理。下一轮 `connectIAP`（`0x10edd60 → 0x10edd78`）按 HMI 选中的 ID 读取能力状态；该处不查旧 ID 映射。

核对合并后的清理时，对齐 `FinalID/RemoveID`、断开回调的原始 ID、旧 ID 映射命中情况和下一轮 `connectIAP` 分支。需确认迟到的断开回调未更新仍标记 iAP2 已连接的记录，才能归因于合并后的漏清理。

### MGU22 量产日志出口与 OBD 诊断口

`ROOT_rootfs.zip` 中的 `etc/rvp-symlinks.ini` 为 `MGU_02_L` 及其硬件变体选用 `network_mgu22` 和 `dlt_MGU22.conf`。DLT 配置启用 TCP 和 UDP，将组播目标设为 `239.255.42.99`。`etc/systemd/network_mgu22/13-address-vlan73-mgu.network` 为 `vlan73` 配置了 `224.0.0.0/4` 路由，`etc/systemd/system/traffic-control.service` 在 `socnet0` 对发往该组播地址的 UDP 3490 做限速分类。按样本的默认路由，组播从 Linux `vlan73` 发出，经车内 `socnet0` 链路。实车的运行时路由和交换机配置尚未读取。

`etc/ethctrl/ethctrl_mgu.cfg` 的交换机应急配置另外把对应组播 MAC `01:00:5e:7f:2a:63` 配在 VLAN 69，端口成员值为 `32`，与同文件定义的 `bdc` 端口 5 位掩码相符。这说明固件有将该组播送向 BDC 的车内配置线索。该规则适用 VLAN 69，不能用于确认 Linux `vlan73` 在运行时如何映射，也不能证明 BDC 会将该组播复制到 OBD。`etc/nftables/firewall-node0-hw-node0-release.nft` 允许指定车内接口发送 DLT 组播，`external` 上可见的是 DoIP 13400 规则。样本的 `forward` 链没有显式的 DLT 转发规则；这也无法单独证明 BDC 丢包，因为缺少该车 BDC 的运行配置和 OBD 侧抓包。

`usr/bin/log-trace-manager` 包含把已有内部 trace 复制到 USB 的实现标识 `copyInternalTraceFiles`，还包含 `ExportCoreDumps`，两者分别处理运行追踪和崩溃转储。程序包含 Field/Plant 模式因内部追踪 SFA 未激活而拒绝启动追踪的分支，也管理外部追踪 SFA 状态。`etc/dlt-receiver-int.conf` 默认加密并压缩内部 trace。公开 BMW ISTA 资料可以核实车辆测试及故障存储读取，尚未核实 MGU22 原始 DLT/Log & Trace 有通用的只读导出菜单。配对问题复测应保留旧条目，并同步保存旧图标报错和新列表成功两个时间点。

#### CarPlay 热点与 DLT Viewer

实车测试中，HyperCar 在 CarPlay 热点上监听 UDP 3490 未收到数据，应用内 DLT Viewer 已移除。

`devicemanager` 的 `P2PProperties` 配置 `BridgeName=br67` 和 `Gateway=172.16.222.97`（`0xe3580c–0xe3583c`）。`network_mgu22` 把 `vlan67`、`veth67` 接入 `br67`，并给这个桥配置 `172.16.222.97/27`，与实车记录的 CarPlay 网关一致。ConnMan 管理 Wi-Fi/P2P。`muap0` 在此固件的默认配置中用于查找蓝牙和 Wi‑Fi 电源启用时要等待的接口（`DELAY_BT_WIFI_POWERON_INTERFACE_SEARCH`），无法凭这个字段确认 CarPlay 热点实际运行的无线接口名。

与车内 DLT 的 `vlan73` 组播路由相比，样本未见面向 `br67`、`vlan67` 或无线接口的 DLT 3490 转发规则，也未发现热点上的 DLT 组播代理。量产规则中出现的 DLT 组播出口是 `vlan73`、`vlan68` 和 `socnet0`。普通热点客户端能否收到 `MGHS` 广播仍需实车验证。COVESA DLT Viewer 可在指定客户端网卡加入 `239.255.42.99`、接收 UDP `3490`，并保存 `.dlt`。加入组播会由操作系统发送 IGMP 成员报告，属于接收订阅，不改变车机日志等级或配对。纯被动检查可先在同一网卡录制 pcapng，再按组播地址及端口过滤。若笔记本作为第二客户端连接，抓包可验证自身收到的组播，但无法用缺失的手机单播判断车机是否发起过邀请。

`ROOT_rootfs/usr/bin/dlt-daemon` 的 UDP 发送 socket 在 `0x15228–0x1525c` 把 `IP_MULTICAST_IF` 设置为 `INADDR_ANY`，发送使用 `sendto`（`0x15440–0x1545c`）。因此默认选出口的是内核组播路由，进程没有在这里指定 `br67`。`firewalldZ` 还包含运行时增删 DLT 3490 放行或阻止规则的逻辑；这类过滤规则本身不把 `vlan73` 的组播复制到热点桥。`dlt-daemon` 启动时还读取 `/run/udpDelayCoding.env` 提供的 `UDP_TRANSFER_DELAY`（`0x5458–0x5490`，由 `dlt-setenv-udp-delay.service` 读取 `COD_NETWORK_UDP_TRANSFER_DELAY`），到期时检查应用日志状态再启用 UDP（`0x9e5c–0x9ea4`）。固件默认缓冲配置为 10 秒，实车编码可覆盖。测得零包时应同时保留监听起止时间和车机启动时序。

#### 直接采集 `vlan73` 的边界

ROOT 样本由模拟器资料打包，包含 MGU 的 `release` 配置，现场 BDC 和车机的运行配置仍需实车证据。`etc/dlt_gateway.conf` 虽有 `PassiveNode1` 模板，`etc/dlt_MGU22.conf` 中的 `GatewayMode = 1` 处于注释状态，不能由此推断 OBD 提供 DLT 中继。`eth-diag.service` 启动的 `EthernetDiagnostics` 包含 `enablePortMirroring`、`initializePortMirroring` 及 `COD_VEHICLE_INFO_MIRRORING`，日志明确指向 APIX 端口的镜像功能。该线索没有证实 VLAN 73 会镜像到 BDC 的 OBD 侧，且启用镜像本身会改变配置状态，不属于被动采集。

已有授权的车机侧抓包环境或车内网络现成镜像时，可从 `vlan73` 或该镜像被动保存 UDP 3490。普通 ENET 只能验证 OBD 侧实际收到的报文，ICOM/ISTA 的已确认公开入口是车辆测试和故障存储读取。需要原始车机日志时，按 VIN 和 I‑Level 向售后确认能否只读导出已有的 MGU Log & Trace。复现期间保留配对，在同一时间轴对照旧条目的 `enableCapability` 请求 ID、新列表的 `selectNewDevice` ID，以及 `cbPaired`、`serviceAvail`、`FinalID/RemoveID`。

## ACL、RFCOMM 到 Wi-Fi iAP2

1. **ACL 和 SDP。** ACL 仅证明底层蓝牙连接，SDP 记录、RFCOMM 通道、socket 接通和 iAP2 Detect 分开记录。一个 HCI 样本里的同 UUID 双记录只有第二条包含 `ProtocolDescriptorList`，Android 返回 `scn:0` 的那次没有拨入第二条记录的通道。
2. **蓝牙 iAP2。** Detect、SYN/SYN|ACK 和链路 ACK 建立本轮会话表，再处理 `0x1D00/0x1D01/0x1D02` 和 MFi。有效的新 `0x1D01` 按当前认证阶段确认，同一声明只确认，冲突或截断的声明沿用上一份有效能力。控制 v1 回连等待本轮 `0x1D00` 的实际回复。
3. **热点和端点。** `0x5702/0x5703` 用于蓝牙入网前的旧式热点凭据交换。`0x4300/0x4301` 对应无线可用性和 CarPlay 会话；`0x4301` 也可携带热点信息。多组参数保留组边界，先核对各组显式凭据及单值字段，再汇集地址。换凭据后旧端点失效。MGU 成功样本中，手机可在只收到 `0x5703` 时经热点上的 ctrl 邀请继续。
4. **控制邀请与 AirPlay。** 在本轮网络上发布 `_carplay-ctrl._tcp` 并监听，按本轮证明接受 `/ctrl-int/1/connect`。NSD 注册、车机解析、TCP 接入、HTTP 200 写出和邀请移交是不同阶段。AirPlay 配对、会话 SETUP、资源与媒体继续按档案进行。
5. **Wi-Fi iAP2。** AirPlay 事件和控制入口都可能承载 `iAPSendMessage`，业务数据进入同一轮链路。重认证时，首个 ACK 必须对应本轮实际写完的 SYN|ACK。MFi 期间有效识别更新暂存，认证完成后按顺序回 `0x1D02`。保留 `0x4E0C` 和 READY 顺序；所有档案在 Wi-Fi 首次认证及重认证均省略 `0x5702`。蓝牙入网前的凭据请求仍按档案工作。

   MGU 的盒子抓包在 Wi-Fi iAP2 上显示 32 字节挑战和 64 字节签名。ID8.5 实车日志中记录过 MFi 3 验签通过。蓝牙及 Wi-Fi 只有在配件证书和本轮挑战签名均通过时才回复认证成功。AirPlay 的 SAP 另行验证配件对本轮两个临时公钥的签名；iAP2 验证结果不能代替 SAP 验证。

报文实现见 [CSM 字段与数组解析](../app/src/main/java/io/github/hypercar/iap2/Iap2Messages.kt)、[蓝牙会话](../app/src/main/java/io/github/hypercar/iap2/Iap2SenderSession.kt)、[Wi-Fi iAP2](../app/src/main/java/io/github/hypercar/iap2/WifiIap2Protocol.kt)。

### ID8.5 交接与主屏退出的对照

两份日志都来自 734，接收端和手机不同。表中时间以各自的 `disableBluetooth` 写完为零点。

| 观察项 | [MGU-56-BMW，11:54:33.133](https://github.com/user-attachments/files/36910293/hypercar-log-20261228-115525.txt) | [MGU-81，13:34:17.700](https://github.com/user-attachments/files/36911273/hypercar-log-20261228-133657.txt) |
| --- | --- | --- |
| 手机身份与端点 | 生成地址，控制器未核实，未取得 Wi-Fi 站点地址，mDNS 补拨 | 手动地址与控制器匹配，已取得 Wi-Fi 站点地址，ctrl 邀请 |
| 写命令时与 RTSP 回复 | `WAIT_PEER`，+98 ms 收到 200 | `WAIT_PEER`，+9 ms 收到 200 |
| Wi-Fi iAP2 | 到会话结束仍为零收包 | +63 ms 收到 Detect，+607 ms 进入 `READY_TRANSPORT` |
| RFCOMM 结束 | +17,944 ms，未完成交接 | +671 ms，已完成交接 |

MGU-56-BMW 四次非本地取消的 RFCOMM 均持续约 26 秒，结束前收到停止电源订阅的 `0xAE02`。其中一次重连没有新的 AirPlay 启动或 `disableBluetooth`，主屏也持续推流。固件 `devicemanager` 的 `+0x1193118` 附近确有 25,000 的计时参数，关联的是 `cbBTStartDisc` 的自动配对中止计时器，尚无证据表明它负责关闭本次 RFCOMM。

固件 `carplay` 的 `mobilephone:` 位于图形上下文处理区域（`+0x5be5e8`）。11:54:51.112 收到 `changeUIContext`，11:54:51.123 车机借用主屏（`unborrowConstraint=1000`），手机只拆视频流，11:54:53.193 车机正式索回主屏。上下文通知不能用来推断电话状态或触发重新申请主屏。

复测时保持原配对与档案，先只核实手机蓝牙地址，再对照 `SESSION-ORIGIN`、`BMW-HANDOFF`、`WIFI-IAP` 和 `MODES`。若同时启用 Shizuku，Wi-Fi 站点地址也可能变化，应分别记录。仅凭两份日志无法确定哪一个差异导致车机未发起 Wi-Fi iAP2。

## Wi-Fi 状态订阅、通话与音乐卡片

固件 `libNmeIAP.so` 有电源、蓝牙连接、通话、通信及 Now Playing 的订阅或回调。定位点包括 `StartBluetoothConnectionUpdates`（`+0x1e6d38`）、`StartCallStateUpdates`（`+0x1e6e40`）、`OnCommunicationsUpdate`（`+0x1e8198`）、`OnNowPlayingUpdate`（`+0x208328`）和 `OnNowPlayingCoverArt`（`+0x201578`）。

| 交互 | 现行答复与检查点 |
|---|---|
| `0xA100 → 0xA101`，`0xA102` 停止 | 车况更新按实际已写出的订阅接收。车机撤回接收 `0xA102` 的能力时保留待停止状态，有效恢复后补一次。 |
| `0xAE00 → 0xAE01`，`0xAE03` 相关状态 | 相同请求复用当前订阅，首条之后按变化发送；可选布尔字段仅在请求且有效时回 0/1。 |
| `0x4E03 → 0x4E04`，`0x4E05` 停止 | BMW ID8.5 只回复唯一匹配本轮车机地址且 HFP/A2DP 均已确认的组件。子参数 0/4 表示 HFP/A2DP 已连接。MGU 解码缺省组和空组均得到零位图（`libNmeIAP 0x15a0f0`），设备管理器将该位图写入缓存（`devicemanager 0xb30fd8`），所以未知时等待采样，两项均确认断开时才发空组。重识别后可恢复原订阅，`0x4E05` 整组停止。撤回后挡住未起发回复，已起发的分片和必要重传照常完成。 |
| `0x4154 → 0x4155`，`0x4156` 停止 | 以本次订阅的新鲜可信采样答首条，通话状态在参数 2。查询失败保留等待；已写出后才记首答。 |
| `0x4157 → 0x4158`，`0x4159` 停止 | 后台采样绑定 SIM 和订阅代次。只答请求且可确认的字段；字段 9 是麦克风静音状态。信号和注册状态缺失时省略。 |
| `0x415A`–`0x415D`、`0x415F`、`0x4160` | 车机有发起、接听、挂断、交换、保持、静音路径。发起仅支持 `Destination=0` 的电话号码，Service 省略时按 `Telephony=1` 处理。App 仅在本轮会话、实际权限和动作条件成立时交给 Android Telecom。 |
| `0x4161` | 参数 0 的单字节 `0…11` 对应 `0…9`、`*`、`#`，参数 1 可指定通话 UUID。未指定时要求唯一活跃通话。每位在同一 Android Telecom 通话上配对发送约 150 ms 的播放和停止命令，位间隔至少 70 ms。按首段入站时间判断有效期，跨通话状态变化的旧按键会丢弃。延迟播放前复核通话实例、状态、权限及 Wi-Fi iAP2 会话。 |
| `0x5000 → 0x5001` | 状态与媒体元数据按订阅发送。固件分开收取元数据和封面文件。先确认封面 SETUP 可入队，再让线上先写的 `0x5001` 带封面 ID；SETUP 写出后启动超时。换歌按本轮传输 ID 丢弃未起发旧图并按序发送取消。 |

`ivi_fs/rootfs/usr/bin/telephonymanager` 中，`IAPDeviceHandler::InitiateCall`（`0x60e7fc`）在 `0x60e8c0` 向 iAP 接口传入 Type 0、目标号码和 Service 1。`IAPDeviceHandler::SendDTMF`（`0x60f8e8`）先调用 `convertDTMFStrinValueToCinemoDTMFTone`（`0x60fbe0`），再在 `0x60f9d4` 传入音调枚举和通话字符串。Service 的可选性及 DTMF 字段定义见 CatPlay `core/catplay_csm/src/msg/iap2.rs` 的 `InitiateCall` 和 `SendDTMF`。缺省 Service 拨号及 DTMF 仍需 BMW ID8.5 实车验证。

通话音频有独立的 AirPlay `Telephony` 资源路径，`libNmeCarPlay.so +0xfc068` 可定位 `OnSessionDisableBluetooth`。HFP/SCO 由设备管理侧管理，`devicemanager +0x1704bb8/+0x17047f8` 可定位 HFP 配置和 SCO 超时。手机蓝牙页面显示已断开、`disableBluetooth` 已写出、Wi-Fi iAP2 READY 三项都不足以判断来电时 HFP 始终在线还是由系统恢复。用同轮 HFP Profile、SCO 实际路由及同一通电话的 AirPlay 起流和回执区分。应用图标和 VoiceOver 状态、焦点光标仍按未接入能力处理。

实现见 [状态订阅](../app/src/main/java/io/github/hypercar/iap2/Iap2StatusSubscriptions.kt)、[通话控制](../app/src/main/java/io/github/hypercar/iap2/Iap2CallControl.kt)、[音乐与封面](../app/src/main/java/io/github/hypercar/iap2/Iap2NowPlaying.kt)和 [通话实车验证](VALIDATION.md)。

## HUD、仪表和目的地交接

### MGU22 仪表刷新与接收诊断（#336）

本样本的 `ivi_fs/rootfs/etc/carplay.conf` 在主屏各配置中写有 `MAX_FPS` 30 或 60。`KOMBI_DISPLAY.AZV_HIGH` 给出 1920×900、物理尺寸 234×110 mm 和安全区 (514,192,612,526)，没有给出 `MAX_FPS`。`libNmeCarPlay.so` 的副屏字典构造路径（`0x97500–0x9757c`）写入类型 111、尺寸与可选 URL，这段也未写入 `maxFPS`。目前无法据此确定仪表解码帧率上限或最低刷新要求。

经本轮认证的宝马 IC 即使没有新转向信息，也按协商帧率请求底图。5 FPS 时每帧预算 200 ms，车机声明 1 FPS 时为 1 秒。从采样开始计时，取图、编码和写入计入该帧预算，超时不追赶补帧。共享纹理静止时可以额外等待新画面。普通仪表沿用每秒刷新及提示变化提前刷新逻辑。

复测时记录屏幕停更的时刻，按同一个 RTSP 和仪表连接 ID 对照以下记录。

- `CLUSTER: source progress` 与 `CLUSTER-PERF` 分别汇总[手机采样和发送耗时](NAVIGATION.md)。外部地图的像素网格在叠加提示前取样，静止画面本身不触发重建。
- `type111 progress` 记录本条 TCP 的累计确认字节、未发送字节、发送队列、重传、平均写帧率和最近的 IDR 间隔。ACK 只能确认对端 TCP 栈收到数据。
- `CLUSTER-FEEDBACK` 从已有的反馈回复中提取对应仪表的 `rfps` 和 `ltnc`。`CLUSTER-METRICS` 复用 ID8.5 实时主音频已有的统计请求，不增加轮询。没有符合条件的音频流时，可能只有前一条记录。字段缺失记为未知，明确返回 0 时保留 0。旧连接的回复不沿用到新连接。

### ID8.5 仪表黑屏排查（#440）

MGU22 的 `libNmeCarPlay.so` 在处理 `/feedback` 时有条件地获取 `metrics` 并写入 `statsDictionary`（`0xd4684–0xd46d0`），处理 `/metrics` 时可直接返回该字典（`0xd49bc–0xd49fc`）。只有匹配当前连接的统计才有参考意义。接收帧率仍不能证明仪表完成解码和显示。`carplay` 的 `ICDisplay` 分别记录关键帧超时、解码器超时和投影桥恢复事件，手机侧的 `stopUI` 本身不包含这些原因。

12 月 12 日的实车出图样本与 #440 均选择 1920×900，安全区为 (514,192,612,526)，编码器均报告 AVC profile=1、1.2 Mbps，配置为 33 字节，SPS 尺寸一致。两次实车测试的源画面和帧率不同，不能单凭时序差异推断黑屏原因。

| 观察点 | 12 月 12 日晚实车出图 | #440 导出日志 |
|---|---|---|
| 编码帧率设置 | 2 FPS | 5 FPS |
| 探针写出 IDR | 18:17:57.668 | 20:49:49.708 |
| 收到仪表 `showUI` | 18:17:57.798，复用探针连接 | 20:50:16.663，探针已结束，重新 SETUP |
| `showUI` 后写出实时 IDR | 391 ms | 824 ms |

开启调试日志后，ID8.5 的外部地图取图路径会输出 `CLUSTER-PIXELS`。在实际黑屏时记录手机时间，核对同一段的 `card`、`scene`、`night`、`guidance` 和仪表流 ID。

- `source` 是底图的 8×6 采样点，`source_row` 按居中裁剪和缩放反算出与 EGL 扫描线对应的源图采样点，`composed` 是编码前的 EGL 扫描线。至少间隔 5 秒轮换一条避开提示和指南针的扫描线，编码返回后再统计。读回失败记为 `unknown`，失败或耗时达到 8 毫秒时退避 30 秒。切换画面不会缩短间隔。清屏帧不参与。
- `black_hint` 要求同一画面连续三次轮换采样得到相同证据，每次间隔不超过 8 秒。`both` 表示源图采样点和合成行的 RGB 全为零，可优先查虚拟屏和源图。`composed_rows` 表示源图对应行有明显颜色而合成行全零，可检查合成路径。抽样无法证明整幅画面是否正常，静止时长和暗像素比例不参与判定，诊断不会触发重建。
- `CLUSTER-FEEDBACK` 和 `CLUSTER-METRICS` 只在请求和回包对应同一 RTSP 会话、仪表流和画面时记录。即使复用连接，也要等新画面成功写出再接收该画面的反馈。车机累计统计可能包含先前的帧，不能据此确认某一帧已显示。

| 功能 | 固件定位 | HyperCar 行为 |
|---|---|---|
| HUD 路线状态 | `libNmeIAP.so` 的 `OnRouteGuidanceUpdate` 和 `OnLaneGuidanceInformation`（`+0x1e83e0/+0x1e8418`）。`carplay +0x5c7b88` 记录原生导航活跃或订阅停止时忽略车道更新。 | 车机 `0x5200` 按组件开始，`0x5203` 停止。先写支持的 `0x5204` 车道、`0x5202` 路口，再由 `0x5201` 引用。状态字段分别携带真实 ETA、剩余时间、米数、显示文本和单位。公里单位为 0，米为 2。同名道路换路口、切源或导航结束按代次清掉旧引用及缓存，已起发的分片写完整。 |
| 仪表地图流 | `ICDisplay::onSuggestUiUrls`、`ShowUI(...alternateDisplayUuid)`、`StopUI(...alternateDisplayUuid)`（`carplay +0x53f4a0/+0x53f6d8/+0x53ef18`）。 | `suggestUI` 按实际导航代次去重。用本轮仪表 UUID、RTSP 连接及命令次序接受 `showUI/stopUI`。首字节前复核授权和导航代次。旧流清理确认后才建新流，视频帧同时绑定取帧时的卡片实例。 |
| 目的地交接 | `carplay +0x53b480` 发起接收，`+0x53b620` 显示原生导航不可用时关闭交接，`+0x5c3170/+0x5c3220` 为目的地处理及 locale 拒绝线索。 | `0x10DA` 订阅，`0x10DB` 发送本轮明确授权的目的地，携带独立交接 ID、坐标组和 locale，可带真实目的地名、地址。`0x10DA` 带空参数 0 请求来源名称时，且名称真实可用，才带 `0x10DB` TLV 7。`0x10DC` 撤回；`0x10DD` 回执只在完整写出及本轮授权确认后提交。 |

HUD 是 iAP2 路线数据，仪表地图是独立视频会话。车机订阅仅建立报文接收范围。导航资源申请由实际路线驱动，原生导航优先。主屏资源、HUD 与仪表的授权分别检查。

MGU22 的 `libNmeCarPlay.so` 在构造每个显示声明时写入 `viewAreas` 和 `initialViewArea`（`0x4f048/0x4f20c → 0x975e0`），在同一字典写入 `uiAppearanceMode/Setting`（`0x979e0`），按该屏配置写入 `mapAppearanceMode/Setting`（`0x97a48`）。切换时，`UpdateUIAppearance`（`0xa8f64 → 0x95d40`）和 `UpdateMapAppearance`（`0xa92a0 → 0x95f48`）分别构造 `uiAppearanceUpdate` 和 `mapAppearanceUpdate`，在 `params` 携带目标 `uuid`、`appearanceMode` 和 `appearanceSetting`。其中模式 0 为浅色，1 为深色。盒子 `xiap2` 的 `videoNightMode(bool)`（`0x46ba0`）另外保留了整车日夜通知。Apple 公开演示了仪表布局切换、分屏 UI 与地图外观，以及双向焦点交接。[WWDC19 显示集成](https://developer.apple.com/videos/play/wwdc2019/252/) · [WWDC23 车辆系统集成](https://developer.apple.com/videos/play/wwdc2023/10150/)

MGU22 在 `/command` 解析 `type` 和 `params`（`0xd4394–0xd443c`），将 `deviceOfferFocus` 交给焦点处理器（`0x95270 → 0xcfb90`）。处理器读取 `originXPixels`、`originYPixels`、`widthPixels`、`heightPixels`、`focusHeading`，再通知车机 HMI（`0xcfe80`）。车机接管后另发 `accessoryAcquireFocus`，该命令只含 `type`（`0xa8d74 → 0x95950`）。HyperCar 自绘界面保留高亮直至取得接管通知。焦点所有权和主屏视频所有权分别处理。

MGU22 的 AirTunes 450.14 在会话中的 `/info` 请求解析 `altScreenURLs`，将列表保存到当前控制连接（`libNmeCarPlay.so 0xd2de0、0xd2ee0–0xd2f08`）。`CopyAltScreenURLs` 从同一位置读取（`0xaa730 → 0x8d2ac`）。BMW ID8.5 在本轮接受 `altScreen` 后，随认证会话的 `/info` 声明本机可输出的 IC 地址，再发 `RECORD`。

同一个 `/info` 处理器把 `uiContextURLs` 存到会话的另一个字段（`0xd2f1c–0xd2f40 → CopyUIContextURLs 0x8d340`）。盒子 `xiap2` 在会话内首次查询发送 `X-Apple-ProtocolVersion: 1`，并独立按 `uiContext` 协商结果上报这组地址（`0x2610c、0x2627c–0x26344`）。HyperCar 在 BMW ID8.5 认证会话中沿用这个顺序，协商成功后上报 `maps:`、`mobilephone:` 和 `nowplaying:`。回包的 `uiContextLastOnDisplayURLs`、`uiContextNowOnDisplayURLs` 用于诊断。

车机的 `AlternateDisplays::onUiContextOwnersUpdate` 将地图归属变化交给 IC，IC 根据归属和当前状态决定是否复位（`carplay 0x107324–0x10733c → 0x1097d0`）。仪表选中状态仍由接收端的 `showUI` 和 `stopUI` 管理。

车机的 `OnSuggestUI` 把来包 URL 转交 `AlternateDisplays`（`libNmeCarPlay.so 0xab114–0xab2b0`，`carplay 0x1054b0–0x105524`）。`carplay.conf` 给 IC 配置了两个地址。IC 构造函数通过配置虚表槽 `+0x48/+0x50` 读取 `2ND_VIDEO_MAIN_SUGGEST_URL` 和 `2ND_VIDEO_MAP_SUGGEST_URL`，分别存入 `+0x138/+0x158`（配置加载 `0x4ad8ec–0x4ad9b4`，构造 `0x10e810–0x10e874`）。`ICDisplay::onSuggestUiUrls` 总是查找根地址 `maps:/car/instrumentcluster`，仅在配置标志 `+0x50` 置位时还查找 `maps:/car/instrumentcluster/map`。比较函数先核对字符串长度，再用 `memcmp` 比较全部字节（`0x10f99c–0x10f9b8`），因此建议使用配置里的裸地址。匹配后根据 IC 状态记录建议或调用 `suggestStream`（`0x10c3a0–0x10c484`）。

`onStatusHUDChanged` 更新 HUD active 标志，`setShowUiUrl` 在 HUD 关闭时取根地址，开启时取地图地址，再附加 IC 选项（`0x10d060–0x10d130`、`0x10cb8c–0x10cbc4`）。两个地址属于同一台仪表。HyperCar 在 `type 111` 共用流程中校验 `SETUP 200` 的仪表流和端口后等待 `showUI`。500 毫秒仍无选择时发送探针首帧。有效的 `showUI` 授权续推同一条流，`stopUI` 撤销授权。

`ICDisplay::onSuggestUiUrls` 会保存 URL 匹配结果。IC 尚未就绪时只记录建议（`0x10c3dc–0x10c438`）。`suggestStream` 也会在本机流状态为 2、3 或已有待处理操作时返回（`0x1095b8–0x109628`）。诊断记录实际发送的 URL、同一 RTSP 连接和 CSeq 的回包，以及等待 `showUI` 的结果。空字典回包不授予副屏，也不能用 HUD 的 iAP2 回执代替。

在已核对的 IC 分支中，`ProjectedModeStreamCommand` 的建流分支先校验流配置，再调用 `requestStream`（`carplay 0x10e404–0x10e458 → 0x10d3a4`）。`requestStream` 根据 IC 流状态和显示选项决定是否调用 `ShowUI`（`0x10d424–0x10d568`），这里与 `suggestStream` 都未直接检查 `appStateID=3`。`AudioHandler::reportModesChanged` 通过单独的音频管理代理分发应用与资源状态（`0x20fb68–0x20fc14`）。

MGU 的建议列表构造函数（`carplay 0x4a6950`）按状态提供空列表、根地址，或依次提供根地址和地图地址。HyperCar 对认证 IC 按收到的顺序选取支持的地址，同一路径只建议一次，按固件匹配规则使用裸地址；缺少整个字段时才使用配置里的两个地址兜底。可按同一 RTSP 连接比对 `/info altScreenSuggestUIURLs` 与 `map suggestion written`。前者保留已识别地址及其参数，其他值以占位符记录。

盒子发送端 `xiap2` 的 `0x49378` 将主屏上下文编码为 `changeUIContext`，地址位于 `params.url`。HyperCar 在协商了 `uiContext` 并确认 BMW IC 后，按实际全屏地图页面和主屏连接上报 `maps:`，主屏重建后会重新上报仍打开的地图页。车机接受上下文后，只要同一路线和主屏画面仍有效，App 等导航恢复可用后可为该路线补发一次 `suggestUI`。车机发来 `showUI` 或 `stopUI` 后由车机控制仪表地图。地图卡继续走原有的 `suggestUI`。会话内 `/info` 日志按 IC 和 Stage 区分 `initialURL`。

### 逐向导航与主音频归属

此版本的 `libNmeCarPlay.so` 在解析 `modesChanged` 前清零模式结构（`0x945e8–0x945ec`）。仅提供 `appStateID=3` 时，主音频当前及永久归属均保持为零。车机 `carplay` 的音频处理器分别转换这两个值（`0x21d458、0x21d464`），转换失败时写入 `EN_ACCESSORY=2`（`0x21d3e8–0x21d3ec`）。

离线执行上述 ARM64 解析与转换分支时，导航开始和结束省略主音频均得到车机持有。显式提供当前归属 2、永久归属 1 则能保留临时借用关系。验证止于音频服务代理调用前，最终扬声器路由仍需实车核对。各档案的发送规则见[独立助手和导航输出](AUDIO.md#独立助手和导航输出)。

### MGU22 HUD 的路线元数据门槛

同一 `ivi_fs.zip` 的 `carplay` 中，`updateServiceStatus`（代码 `0x457664`）调用 `0x45b280`：除当前路口列表非空外，`0x45b1a0` 要求缓存的 ETA、全程剩余距离、全程距离显示文本和单位均存在。缓存复制入口 `0x45cb60` 可将这四个存在标记对应到 `0x5201` 字段 `0x05/0x07/0x08/0x09`。`onRouteGuidanceUpdate`（`0x45790c`）仅在服务状态为 2 时处理路线，否则进入 `Not yet ready to process update` 分支（字符串 `+0x5c8b28`）。因此只有转向和路段距离的 CarWith 消息，即使获得 RTSP 200 和链路 ACK，也不足以启动该固件的 HUD 显示。目的地转换 `0x45e808` 还分别检查 ETA 和剩余时间。

同车对照中，CarWith 的路口与状态报文获得传输回执，但缺少全程路线元数据，HUD 未显示。自绘使用高德 Link 的完整路线数据，实车确认 HUD 显示。CarWith 的补充数据必须与当前路线匹配，换源、取消或失联时撤回。实际显示仍待验收。

实现见 [HUD 路线报文](../app/src/main/java/io/github/hypercar/iap2/RouteGuidanceSession.kt)、[目的地交接](../app/src/main/java/io/github/hypercar/iap2/Iap2DestinationSession.kt)和[仪表视频](../rust-core/src/cluster_screen.rs)。

## 实车复核边界

- 保留原配对，分别记录首次配对、二次上车自动回连、二次上车点击旧条目的时间。车机手动点击后的主动拨入单列。对齐 HCI、`BT-ACCEPT`、`BT-CAFF`、`CTRL-DIAG`、`WIFI-IAP` 和两侧断连，逐段确认连接停在哪一层。
- 通话按铃响、接听、挂断或切换分段，记录同车的 HFP/SCO 归属、AirPlay Telephony 和手机本地音量恢复。缺查询结果时保留未知状态。
- HUD、仪表和目的地交接分别验收真实显示、清空和回执。写出报文、收到链路 ACK 或 RTSP 200 是可复核的中间状态，车机业务结果由实际表现和业务回执确认。
