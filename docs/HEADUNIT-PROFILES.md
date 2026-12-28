# 车机档案与验证范围

远程档案由 [profiles/headunits.json](../profiles/headunits.json) 下发。

多数档案默认优先 HEVC。手机需要支持硬件 HEVC Main / Surface 编码，车机也需要在本轮会话中明确启用 HEVC。可手动选择 H.264。协商和回退规则见[视频策略](VIDEO-STREAM-REVIEW.md)。

会话 SETUP、屏幕 SETUP、RECORD 和 TEARDOWN 复用配对后最终控制会话生成的绝对 URI。音频 SETUP 使用音频端点 URI。详见[视频策略](VIDEO-STREAM-REVIEW.md)。

## 内置策略

| ID | iAP2 前主动断开 HFP/A2DP | 出站 iAP2 | 要求本轮激活 | 连接特点 |
|---|---|---|---|---|
| bmw_id85 | false | false | true | 由车机发起连接，支持恢复已配对车机的热点 |
| bmw_id6 | false | 定向兜底一次 | 等待入站；仅对已选中且已蓝牙配对、当前 SDP 声明 iAP2 的车机主动拨号。音频和屏幕就绪后激活会话 |
| bmw_id9 | false | true | true | 支持 IPv6，主屏、HID、视频 TCP 在 RECORD 前就绪 |
| generic | true | true | false | 优先通过 mDNS 找端点，找不到时尝试 7000 端口 |
| wireless_carplay_box | false | true | true | [#340](https://github.com/fw867/hypercar/issues/340)、[#361](https://github.com/fw867/hypercar/issues/361)、[#367](https://github.com/fw867/hypercar/issues/367) 无线转接盒。先按约束仲裁主屏，再发一次归属声明。已获授权时先建立视频 TCP，再发 RECORD。未获授权时先启用控制和音频，待车机归还后建立视频连接，复用原 RECORD。视频 TCP 和 RECORD 均就绪后，仅通过控制通道初始化盒子声明的主屏 HID UUID 0、1、2。保留盒子初始主音频归属，收到有效音乐 PCM 后申请，失败时按播放状态有限重试。H.264 仅经 `VideoConfig`（`avcC`）传递 SPS/PPS，IDR 帧内不再前缀内联 SPS/PPS（保证首 NAL 为 `0x65`，兼容盒子固件首 NAL 检测触发显示切换与触摸上报），保留单调时间戳和实时音频。 |
| zhiduojing_aibox | false | true | true | [#531](https://github.com/fw867/hypercar/issues/531) 智多鲸第四代 AIBox，手动选择。沿用无线盒子的认证、H.264、实时音频和 HID 0/1/2。先发 RECORD，再用实时归属发送 modesChanged，确认成功后建立 type 110 和 TCP。盒子持有主屏时视频只发保活。[#585](https://github.com/fw867/hypercar/issues/585) 初始主屏归属 2/2 且接管、借用均为 1000 时，TCP 就绪后等待 3.5 秒，若仍无主屏请求或归属变化且没有借用，最多补报一次实时 modesChanged。ACK 不代表主屏授权。归还后复用已连接的 TCP，初始化 HID，发送 VideoConfig 和实时 IDR。 |
| motorcycle_generic | false | false | true | 沿用 BMW 连接流程，默认跳过 `disableBluetooth`。仅已核实的 M2PRO 在车机初始独占主屏且接管/借用均为 Never 时（[#388](https://github.com/fw867/hypercar/issues/388) 实验 A），不再预建 type 110；在初始主屏决策（`WAIT_OWNERSHIP`）后直接发起一次 `disableBluetooth`（仅等写出，不阻塞应答），待车机下发 `Untake` 后仅执行单次 `SCREEN_SETUP type=110`（零拆流重建）并写出配置与实时 IDR。其它初始授权顺序保留首帧后交接，每轮最多发送一次。CarWith 关闭 AirPlay 音频时优先保留手机蓝牙耳机原生播放，回放 PCM 前检查 AudioTrack 实际输出设备。 |
| winplay | false | true | false | 校验 deviceID，优先使用 mDNS 公告端口 |
| audi_mib3 | true | true | false | mDNS 优先，兼容晚到的端点 |
| volkswagen_mib | false | true | true | 在当前目标 Wi-Fi 广播，等待本轮 ctrl 邀请 |
| citroen_generic | false | true | true | 等待车机邀请或当前 iAP2 端点，未声明端口时用 7000 |
| citroen_visteon | false | false | true | 由 Crony 1.2 发起蓝牙连接。iAP2 v1 先完成 MFi 认证再识别 |
| mercedes_mbux | false | true | true | 使用本轮 iAP2 端点，单次 RECORD 后协商屏幕与音频 |
| lincoln_generic | false | false | true | 车机主动拨入，接收本轮热点和 AirPlay 端点 |
| hyundai_ccnc | false | true | true | [#401](https://github.com/fw867/hypercar/issues/401) 现代 Mobis ccNC（IONIQ 5 N）实验档案。保留 HFP/A2DP、由手机主动发起 iAP2，并在会话 SETUP 前执行 MFi SAP（`/auth-setup`），启用屏幕资源生命周期，未声明端口时回退 7000。RECORD 后先报告主屏和主音频归车机，再接管主屏。收到有效媒体声音后才申请主音频并建流，自动模式优先使用车机声明的 type 102 AAC，保留手动 PCM 选择。 |
| gm_cadillac | false | true | true | 以 2024 款 CT4（GM / Cinemo）为蓝本，手机主动连车机的 iAP2 服务。未声明控制端口时用 7000。#306 对照保留建链前的 HFP/A2DP，主屏首帧写出、Wi-Fi iAP2 就绪且近期 feedback 成功后，向已验证的凯迪拉克请求一次 `disableBluetooth`。 |

MGU BMW/generic/Audi 启用0x4300、EA及0x4E0E；大众/奔驰启用0x4300、0x4E0E但不主动打开EA；WinPlay关闭三项。ID6 仅启用0x4300，不套用MGU的EA、传输标识及SAP引导；nbtAudioFirst只允许ID6启用，禁止与ID9/MBUX前置策略混用。全部回复电源更新，不因CarPlay窗口关闭就主动中止。音频配置保护只涉及HFP/A2DP，不能因此提前断掉RFCOMM控制链。

首次使用默认选 BMW。已选档案被移除或受版本限制时，保留选择和配对，等待用户重选或升级后再连接。档案 ID 不同，连接参数不能因同名 Wi-Fi 混用。真实接收端身份与 UI 所选档案需同时记录。

## 凯迪拉克 CT4 蓝牙交接对照（#306）

沿用原配对、凯迪拉克档案和自绘屏，保持手机蓝牙、HFP/A2DP 和音量设置不变。停车时播放同一首本地歌曲，确认播放器进度实际在走。与 #306 原日志对照，连续观察至少 90 秒，再用原配对重连一次。断开后也请导出诊断。

- 按同一 `attempt` 和 `engine` 查找 `CADILLAC:`。主屏首帧写出后最多等 15 秒，要求 Wi-Fi iAP2 就绪且最近 5 秒内收到成功的 feedback。以 `disable_bluetooth_written` 确认请求已发出，仅有 `queued` 或 `eligible=true` 的记录不能算作有效对照。
- 分别记录 `rtsp_status`、`business_status`、HFP/A2DP 状态、RFCOMM 断开时刻和 Wi-Fi 会话持续时间。业务状态缺失时保留未知。拒绝或超时均不重发。
- 对照 `CARUI-AUDIO` 的 `route`、`windowNonzero` 及 `AUDIO-LEVEL` 的 `mediaNonzero`，单独记录车内是否有声。若仍断开，核对事件通道建立到首个 EOF 的间隔及最后一次 feedback。

## 配置字段与覆盖

当前发布 schema 为 13。覆盖 `lincoln_generic` 需 schema 13，`bmw_id85` 需 12，`bmw_id6` 需 11，`mercedes_mbux` 需 10，`bmw_id9` 需 9，其余内置档案需 8。schema 13 以前的同 ID 远程档案使用当前内置说明，并保留有效的连接参数。新 ID 的连接参数默认继承 BMW 模板。`touchDisplay` 或 `pairingHint` 传空字符串可清除对应说明或兜底值。

| 字段组 | 内容 |
|---|---|
| iAP2 | validatesDeviceId、sendCarPlayAvailability、openEaSessions、sendTransportIdentifier、replyPowerUpdates、dropProfilesBeforeIap2、keepCallAudioProfile、allowOutboundIap2、dialOnCarBluetoothLink、abortWhenCarPlayWindowClosed |
| 激活/发现 | preferMdnsAirplay、requireAirplayActivation、allowProactiveWifiSession、advertiseOnCurrentWifi、requireFreshCtrlInvite、fallbackAirplayPorts |
| 画面 | touchDisplay、useScreenResourceLifecycle、mbuxScreenBootstrap、id9ScreenBootstrap |
| 说明 | id、label、model、notes、verified、pairingHint |
| 选择页 | category、brandId、brandName、vehicleModels、platformName、aliases |
| 多语言显示 | 可选的 `translations` 对象，以 BCP 47 语言标签为键。每种语言可写 `label`、`model`、`notes`、`pairingHint`、`brandName`、`platformName` 和字符串数组 `vehicleModels` |

例如，远程条目可添加 `"translations": {"en": {"label": "Ford SYNC", "vehicleModels": ["Mondeo"]}}`。按字段先选当前地区（如 `en-GB`），再选通用语言（`en`）；缺少译文时，随包提供的已知车型用语仍可离线翻译，自定义文字按原文显示。各语言的远程品牌、车型和别名均可搜索。档案 ID、配对记录和连接策略与显示语言无关。

useScreenResourceLifecycle 默认false；有效值为档案值 OR 用户开关，不改用户偏好。奔驰为true时设置页显示档案已启用且不可在该行关闭。旧 keepIap2AliveOnly 已移除，不恢复旧行为。

`keepCallAudioProfile` 默认 false，只在 `dropProfilesBeforeIap2` 生效时起作用：为 true 时拨号前只断开该车机的媒体/低功耗音频，保留通话（HFP）链路；通话与方向盘按键走系统原生蓝牙，CarPlay 只承载画面与媒体声音。`dialOnCarBluetoothLink` 默认 false，是被动档案（`allowOutboundIap2=false`）的「敲门」开关：车机蓝牙连上（或刚配对完成）时，手机先等 8 秒让车机自己连入，仍不连入才主动拨一次 iAP2；仅林肯冒险家档案启用该策略，每次连接最多尝试 3 次，失败后至少间隔 10 秒再试，期间不轮询其它已配对设备。启动时只在车机此刻在范围内（蓝牙链路已连，或手机正连着它的 Wi-Fi）才敲。车机会话已在途（CarPlay 已激活、Wi-Fi 链路或投屏已建立）时不敲；车机自己连入即让路。

「设置 → 我的车机 → 车机档案」按品牌浏览，也可以搜索车型、车机系统和别名。多个车型可以共用一个档案 ID，按 `vehicleModels` 填写即可。同一汽车品牌的条目共用 `brandId` 和 `brandName`。其他分类使用 `category` 的 `motorcycle`、`general` 或 `receiver`。新条目缺少品牌信息时仍可搜索，也会列在「未分类」。

### 远程档案的最低 App 版本

把带版本门槛的条目放在顶层 `versionedProfiles` 数组，每条填写正整数 `minVersionCode`。App 使用安装编号比较，`versionCode >= minVersionCode` 时生效。例如「通用摩托车」的远程条目要求 `10716`（`0.1.0.620`）及以上。

旧版 App 仍读取 `profiles`，因此这个数组用于无需版本门槛的条目。新版从缓存加载时也会检查版本。未达门槛时，远程新增条目不会出现，同 ID 的远程覆盖会回退到已有条目。能否覆盖内置档案仍需同时满足 `_schema`。同 ID 有多个符合条件的条目时，采用最后一条，`versionedProfiles` 排在 `profiles` 之后。

## 大众

必须明确目标车机才在当前Wi-Fi提前广播，不据此写入成功配对历史。ctrl邀请须属于当前Network且在20秒内，控制连接前后复核；过期候选关闭。20秒是兼容性经验，不是协议常量。失败后保留广播及蓝牙，等待新邀请，不能复用已消耗邀请。

CarLetter 接收端的音频处理见[音频](AUDIO.md)。

## 雪铁龙

「雪铁龙 Citroën Visteon」适用于 [#332 反馈的 Visteon Crony 1.2](https://github.com/fw867/hypercar/issues/332)。可搜索 `CITROEN_CAR` 或 `Crony 1.2`。先在 HyperCar 启动连接，再从车机的 Apple CarPlay 菜单选择手机。手机仅监听蓝牙入站，保留 HFP/A2DP。协商到 iAP2 Control v1 时，首配和重连都在验证证书与挑战签名、发送 `0xAA05` 后才发送 `0x1D00`。未声明 `0x4301` 时仍可通过 `0x5703` 获取热点凭据，等待本轮 AirPlay 激活。端口未声明时回退到 7000。

「雪铁龙 Citroën 通用」参考[凡尔赛 C5 X 的连接日志](https://github.com/fw867/hypercar/issues/122)。该样本的 Marelli CARLINE_1 车机通过 `0x5703` 提供热点凭据，随后发送控制邀请，并在 TCP 7000 上成功投屏。档案在同一轮连接中发送 CarPlay 可用性和传输标识，保留蓝牙配置文件。端口和音视频优先采用车机的有效声明，缺少控制端口时使用 7000。新档案标记为未实测，待验证冷启动能否一次连上，以及蓝牙通话后的媒体恢复。

## 奥迪

对照 CarDeck `503ed3730d5a9365272294b79306cea5fcce115b`。0x4300/0x4E0E只发送、不等ACK，EA仅对车机声明的协议尝试，缺EA回应不阻断。MMI6318可能只给热点凭据、端点靠mDNS；MMI9310的0x4301可能晚到2分35秒。保留两条发现路径，不套用大众新鲜邀请门槛。

不按品牌固定网关、控制Session ID、触摸尺寸或MFi挑战长度。3315首次403后等待新邀请成功的第三方记录，不能推广为明文降级安全或本项目已完成验证。

## 林肯

林肯通用以航海家延锋伟世通 SYNC4 为蓝本。参考 iPhone 抓包，蓝牙握手中收到顺序完整的 `0x1D01`、`0xAA06`、`0xAA01` 或 `0xAA03` 时，最多等待 100 ms 让下一条业务帧携带 ACK。对端协商的确认期限更短时按该期限补发裸 ACK。重复包和序号缺口仍立即确认，发出 `0xAA05` 后恢复普通 ACK。收到 `0x5703` 后发送含有线和无线两组的 `0x4300`。车机声明支持 `0x4E0E` 时，紧随其后报告蓝牙和有线标识，再等 `0x4301`。端口和 IP 采用本轮声明，端口缺失时尝试 7000。ACK 时序仍待实车对照。 [林肯航海家抓包与反馈](https://github.com/fw867/hypercar/issues/221)

入网可复用系统已连的同名热点，或使用系统局域网请求取得的句柄。Shizuku 可补查系统隐藏的 SSID。没有 Shizuku 时，如果已授予精确位置且系统位置已开启，HyperCar 还会通过系统网络回调核对当前唯一 Wi-Fi 句柄与本轮蓝牙公布的 SSID。收到地址并确认本轮凭据仍有效后才绑定。 [Android 网络回调说明](https://developer.android.com/reference/android/net/ConnectivityManager.NetworkCallback#FLAG_INCLUDE_LOCATION_INFO)

林肯 Corsair（SYNC+ / 德赛西威，`lincoln_zephyr_inbound`）握手仍按 `generic`。它保留蓝牙、打开 `keepCallAudioProfile` 与 `dialOnCarBluetoothLink`：车机蓝牙连上时只断媒体音频，接打电话与方向盘按键走系统原生蓝牙（无需 Shizuku）；手机先等 8 秒让车机自己连入，仍不连入才敲一次门（每次连上最多 3 次），会话已在途时不再敲。2026-12-15 实车连续三轮点火后自动连入；12-18 复测确认车机只在开机时自己发起 CarPlay，其余时候需在车机上点一次 Apple CarPlay。车机在 0x1D01 与 mDNS 里自报型号 `Lincoln Zephyr`，实车是 Corsair，档案 id 沿用车机自报型号。加多宝苏曦适配。

仅在 Corsair 独立档案下，本轮配对验签成功、SETUP 启用 `iAPChannel`，且本轮 `/info` 的林肯型号、主屏和仪表屏 UUID、触控和旋钮 HID 均匹配时，才尝试 type 130。特征不足时沿用 RTSP。车机明确拒绝建流，或确认已释放本次申请的流后，可以安全回退。分配状态不明时停止重试。诊断可查 `CORSAIR:`、`IAP-TUNNEL:` 和 `WIFI-IAP#`。

默认使用 AirPlay 媒体音频。投屏正常但无声时，先断开投屏，在「设置 → 我的车机」的 Corsair 档案下打开「蓝牙媒体音频（A2DP）兜底」，连接车机蓝牙媒体、在车机选择蓝牙音源，再重新投屏。此时保留 HFP 和 A2DP，暂停 AirPlay 主媒体和独立导航声道。自绘使用系统原生输出。CarWith、Car+ 和系统 CarLife+ 只有在确认对应音轨已被重定向、目标为本轮车机时才通过 AudioTrack 补播。系统隐藏路由且无法复核时会放弃补播。可对比 `AUDIO-RTP-LEVEL` 与 `CORSAIR: A2DP` 日志，发送电平不能证明车机实际发声。

## 奔驰 MBUX

MB_D-PP 和 MB_E-P 共用 `mercedes_mbux` 档案。流程为初始激活 → 资源声明 → 屏幕 SETUP/TCP → 音频 SETUP。音频加入及主屏归还时复用本轮激活。档案保留蓝牙，使用本轮车机端点和协商的尺寸及 UUID，并启用屏幕资源生命周期。档案固定关闭 `mbuxScreenBootstrap`，远程配置和缓存中的旧值会在运行时规范化。

### 媒体与保活

`mbux_media_compat` 由奔驰档案 ID 派生。所有 MBUX 在自动或 AAC 优先时均可提议 mainBuffered，会话 SETUP 明确拒绝后可撤回。仅在本轮会话内 /info 明确声明 103/media/AAC48 且封包兼容时尝试 TCP；103 失败时确认清理后回退可用的实时 AAC。整个会话只激活一次 RECORD。

初始媒体失败且发送时尚未 READY，可等待最多 3 秒并在本轮传输就绪后对失败流重试一次。屏幕首次 SETUP、READY 重试和归还后重建共用同一个绝对会话 URI。UDP 保活立即发首包，空闲每 10 秒发送，有媒体流时停止计时。

### 实车证据

MB_E-P-4 早期样本中，在手机 CarWith 已有视频 AU、Wi-Fi iAP2 传输已 READY 且收到车机 requestUI 的一轮，屏幕和音频 SETUP 仍收到空体 400。后续 588 样本在单次 RECORD、绝对会话 URI 和空闲 UDP 保活路径下记录了屏幕 SETUP 200、PCM 48 kHz SETUP 200 和持续媒体写出。SETUP 和发送日志不确认实际显示或出声。测试时同时记录所选档案与接收端自报身份。

## BMW ID9

配对完成后建立会话，从 /info 选择主屏及其 UUID，声明并按约束申请主屏，再执行 HID mode 0、主屏 SETUP、视频 TCP 和 RECORD。只有屏幕资源版本仍有效时才安装视频发送器。音频按本轮 /info 的已声明能力协商，当前实车验证见[验证记录](VALIDATION.md)。

代码见 [HeadUnitProfile](../app/src/main/java/io/github/hypercar/headunit/HeadUnitProfile.kt) 和 [RemoteProfiles](../app/src/main/java/io/github/hypercar/headunit/RemoteProfiles.kt)。
