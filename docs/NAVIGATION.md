# HUD / 仪表导航

自绘 UI 优先使用高德 Link 结构化数据，持续导航通知提供有限的兜底。CarWith 和可提供结构化导航消息的系统 CarLife+ 使用本轮 CarLife 通道。车机通过当前 iAP2 会话订阅后接收导航，投屏视频独立工作。

HUD 按车机 iAP2 导航接收消息声明和本轮 `0x5200` 订阅输出，车道等扩展数据另核对对应消息支持。系统 CarLife+ 的路线数据补全不按车型限制。仪表地图按车机 `/info` 的副屏、地图 URL 和会话 `altScreen` 授权协商，实际建流仍需有效的地图选择及可用画面来源；车型档案不屏蔽车机明确声明的副屏。BMW 已声明的 IC UUID 保留固件专用 URL 和恢复时序，未知副屏不会套用固定 UUID。

## 自绘 UI 与高德 Link

自绘首页地图卡直接展示 Link 的转向/路名、`routeRemainDist`、`routeRemainTime` 及 type14 车道。`backLane` 是可行动作，`frontLane` 是推荐动作，255 不推荐。车道图标按高德 LaneAction 编码绘制。停止、到达、过期或绑定代次变化会清除提示，车道更新不能延长旧转向的有效期。

Link 的 onAmapCallbackWithFd 先接收 metadata 字符串，再接收 FD。读取上限为 4 MiB，按绑定代次关闭 FD，并有界重组分块。授权并注册后才用服务签发的 token 请求导航关键数据刷新和结构查询。参见[高德 Android Link 接口](https://lbs.amap.com/api/aiot-sdk/guide/strong-ties/amaplinkclient-api)。

实测收到 160620 字符的大包，解封装后有完整路线数据，及每秒一次的 type4 导航更新。curManeuverID、segmentRemainDist 和 nextRouteName 分别提供转向、本路段剩余距离和下一条道路。routeRemainDist 是到终点的距离。转向按[高德 ManeuverIconID](https://a.amap.com/amapauto/static/bl/500/android/api/classcom_1_1autonavi_1_1gbl_1_1guide_1_1model_1_1_maneuver_icon_i_d.html) 映射。

type100 表示取消，type200 表示到达。type7 导航模式快照和同批 type4 提示可同时生效。显式停止时清除旧通知兜底。参见[高德数据类型说明](https://lbs.amap.com/api/aiot-sdk/faq-old)。

持续通知源复用 MusicNotificationListener 的「通知使用权」，仅处理默认地图为高德时的高德导航通知。解析明确的转向、距离、到达和重规划，忽略仅写「正在导航」的通知。在高德 17.02.0.2010 的一次真实导航中，通知没有提供转向、距离或道路字段。移除通知或 90 秒未收到有效更新时清理通知源，Link 的转向有效期为 15 秒。地图卡可显示自绘来源数据，无需车机订阅。

高德车联 UI 还通过 UCarMapConnector 发出 IUCarMapService.showNavInfo，服务发现检查系统或合作方签名。HyperCar 直接以自己的应用身份绑定 AmapLinkService。该服务按自身策略决定是否接受无 API Key 的兼容客户端。绑定、授权和订阅按代次隔离并限时重试。

实测 Xiaomi M154FF（Android 17 / HyperOS 4，高德 17.02.0.2010）注册后持续收到 bizType=113，记录达到 1024 次并持续解封装，约每秒三次。另一次绑定失败时，MIUI WakePathChecker 记录了关联启动拒绝。服务能否绑定取决于 ROM 的关联启动设置和高德进程状态。当前代码使用 HyperCar 的 ServiceConnection，系统拒绝时等待地图正常启动或允许关联启动。

## CarLife 结构化来源

小米 CarWith 可通过配套 CarLife SDK 发出 CarlifeNaviNextTurnInfo（`0x10030`）。字段 1 至 6 依次为 action、nextTurn、roadName、totalDistance、remainDistance、turnIconData。action 1/2/3 分别表示开始、更新和停止或隐藏。totalDistance 是路段信息。桌面导航卡片和 CarLife 来源订阅有各自的启用条件。

本轮视频启动后查询 `0x18043` 模块 0 能力。收到匹配的 `0x10044` 且确认支持后发送一次 `0x18045`。CMD 或 DATA 的有效 `0x10030` 按当前协议模式解析，4.1 需先通过认证和加密准入。DATA 支持分片重组。未知 `0x10047` 提示只作诊断，图标内容不传给 Kotlin。

转向按 CarLife 与 CarPlay 的不同枚举显式转换。停止、源断开、会话重置或旧引擎代次失效时清理，静止时保留当前有效的结构化提示。手机地图包名没有出现在该消息里。

小米 CarWith 会话同时订阅高德 Link 数据，为需要完整路线元数据的 BMW HUD 补充 ETA、全程剩余距离和时间。首次关联需要在当前 CarWith 路线开始后收到 Link 样本，两侧采样都在 5 秒内，转向和非空的下一道路名一致，路口距离通常相差最多 5 米。一侧已报 0 米时，另一侧最多可距路口 10 米。异步采样时，如果较新样本的距离更小，最多允许相差 20 米。匹配后记录 CarWith 路线、Link 路线和 Link 绑定代次。相同路口的距离组合可以由新鲜 Link 样本复核，进入同路名、同方向的下一路口时需要 CarWith 的新样本才能确认新的路口匹配。取消、断开或代次替换会撤回补充字段。

OPPO / 真我 Car+ 可用本轮结构化转向匹配高德 Link 的真实行程数据。Link 首次完整路口样本允许比 Car+ 开始早至多 1 秒。Link 图标无法识别时，两边的下一道路名必须非空且一致，路口距离相差最多 5 米，转向仍取 Car+。仅路口匹配时合并有效车道，行程延续期间不借用其他路口的车道或预告。取消、换路线、Link 重绑或路径变更会撤回旧匹配。车道事件不刷新行程时间，车道输出仍需车机声明并订阅相应消息。此逻辑不改变仪表视频源或自绘导航的归属。

BMW ID8.5 的 CarWith 在最近一次路口匹配后的 30 秒内，允许对已关联的同一路线继续使用 5 秒内的 Link 行程字段。全程剩余距离须没有回升，且能覆盖两路各自报告的路口距离。路口暂时不同步时，转向和路口距离继续取自 CarWith。Link 绑定变动或数据失效后，需要重新匹配。

所有档案的 HUD 都需要当前路线的有效 ETA 和全程剩余距离。缺少任一项时发送 inactive 清除旧引导，等两个字段恢复后再输出转向。BMW ID8.5 / MGU22 会保留已接收的可选字段，这项统一策略避免用上一次的行程数据启用本轮 HUD。仪表地图视频与该条件独立。详见 [BMW 固件分析](BMW-FIRMWARE-ANALYSIS.md)。

自绘通知回退使用同一条导航通知里的路口和完整行程摘要。高德读取明确标为全程剩余的距离及预计用时。Google 地图读取持续导航通知中的明确转向，以及包含预计用时、全程距离和到达时刻的摘要。ETA 按通知发布时间和源端预计用时计算。只有路口距离、只有到达时刻、摘要冲突或字段缺失时不会启用 HUD。

系统 CarLife+ 可将当前会话的结构化转向与匹配的高德 Link 路线关联，补充 ETA 和全程剩余距离。DiPlay 也使用同一 HUD 条件。

DiPlay 通过 iAP2 组件 42 订阅导航，可从 `0x5202` 和 `0x5201` 解析出转向和路口距离。Beam Pro 上可以验证这一接收过程，实体 HUD 的显示还取决于车端输出服务。

DiPlay 在认证后的 `/info` 中声明自己的 type 111 副屏 UUID。若该屏的 `initialURL` 已选择 `maps:/car/instrumentcluster/map`，自绘、CarWith 或 Car+ 的高德画面就绪后即可建流，无需等到发起导航。其他页面按车机对该 UUID 的 `showUI` 或 `stopUI` 处理。

OPPO / 真我 Car+ 的仪表地图需要在连接前授权 Shizuku。只从本轮 `com.oplus.ocar` 创建的虚拟屏中选择唯一符合条件的高德 `UcarMapActivity` 窗口。取图前后核对屏幕身份和窗口，只读取高德 UID 的图层。Car+ 按地图中心取图，不套用小米全屏导航的左侧面板估算。没有可用画面时仍可独立发送结构化导航。

排查时先看 `CLUSTER: /info` 中的 `type111_ids` 和 `peer_enabled`。若车机已提供并允许副屏，再看 `CARWITH-MAP` 中的 `provider=Car+` 和画面尺寸。等待期间的 `no_virtual_display` 表示未发现符合条件的 Car+ 虚拟屏，`unverified_owner` 表示无法确认独立归属，`no_unique_amap_window` 表示没有唯一可用的高德窗口。

`type 111` 共用首帧流程。协商 `altScreen`、唯一确认仪表目标且本轮已发出地图建议时，App 可以先申请流，在有效的 `SETUP 200` 后等待 `showUI`。500 毫秒后仍未收到才发送探针首帧。提前获得选屏授权时直接发送正式地图，探针后收到 `showUI` 时沿用已分配的流和编码器。车机通过 `stopUI` 结束仪表显示。

仪表编码画布采用车机声明的 `widthPixels` 和 `heightPixels`。视图切换按车机的 `viewAreas` 更新背景范围和提示安全区，编码画布大小保持固定。手机编码器须支持车机声明的尺寸。

底图铺满当前视图。取图时左右移动裁剪框，在源图边界内尽量让地图中心与安全区中心的横坐标对齐。高德在宽屏上全屏导航时，若有足够的横向裁剪余量且安全区较窄，会按源宽的四分之一估算左侧导航面板宽度。这个估算来自实车画面，卡片和巡航使用整幅源图的中心。安全区下沿内收时，转向提示与 ETA 置于安全区顶部，指南针移至提示条下方。

仪表地图随地图卡和全屏切换时，同一会话内可重绑的地图源沿用 type 111 和编码器，以新画面的 IDR 恢复推流。巡航与导航场景变化也触发 IDR。确需重建时，先让接收端确认只拆除 type 111，再释放旧副屏 TCP。DiPlay 等接收端可能把提前收到的 EOF 视为整场投屏断开。

排查仪表停更时，将同一轮的 `CLUSTER: source progress` 与 `type111 progress` 按时间对照。正常采样时两者约每 15 秒输出一次。

- `grid_unchanged_ms` 表示叠加提示前，底图裁剪区内 48 个采样点连续未变化的时长。当前无可用图时记为 -1。静止车辆也可能长时间保持相同画面，采样结果仅用于诊断。
- `capture_misses`、`codec_timeouts`、`discarded_callbacks` 分别累计未取得有效底图、等候编码超时和丢弃回调的次数。
- 对照同一 `connection` 的 `expired_samples`、`tcp_written_frames` 和 `write_age_ms`，可以判断样本是否过期、发送是否仍在推进。TCP 写入成功无法证明车机已解码显示。

## 车机订阅及发送

蓝牙及 Wi-Fi 各自维护本轮 iAP2 的订阅。校验 `0x5200` 开始和 `0x5203` 结束消息的 TLV 和 u16 组件 ID，最多保留四个组件。车机声明不支持 Route Guidance 时停止发布，缺少组件号的空订阅会被拒绝。Wi-Fi 认证 READY 后才发送排队的更新。

首次订阅、路口变化或关联车道变化时，先发布适用的 `0x5204` 和 `0x5202`，再发送引用它们的 `0x5201`。同一路口的距离及 ETA 变化只更新 `0x5201`，描述去重以实际写出的 `0x5202` 为准。车道索引由 `0x5201` 引用。当前道路名、转向后的道路名和转向文案按各订阅组件声明的字节上限截断。没有路线时仍可报告支持导航，来源和支持标志按车机的订阅选项分别发布。

各组件独立应用 `0x001E` 的路口缓存容量和车道引导组容量。明确声明为零时省略对应描述及引用，未声明时沿用原有协商。一个车道引导组可包含多个车道。

高德 Link 双路口预告把 type 2 的高亮路线 `segmentInfo` 与 type 4 的 `pathID`、`curSegIdx` 和当前转向核对后，只取紧接的下一段。第二路口距离使用两路口间的路段长度。路径变化、重规划、转向不匹配、距离不一致和终止导航均撤回预告。CarWith 和系统 CarLife+ 只有当前路口仍与 Link 匹配时才转发这一预告。

仅给明确声明至少两个路口槽位的组件发送第二条 `0x5202`，随后由 `0x5201` 引用两条。顺时针环岛的进出图标和小环岛的左转、右转、直行、掉头使用高德已定义的图标含义，掉头有独立 CarPlay 类型。对缺少源数据的出口编号、出口角度和道路通行方向不补猜测值。

车机确认路线归属后的重放逐个记录路口槽位。已写出主路口、尚未写出预告时，重连后先补预告，再发送引用它的状态。

常规刷新最多每秒一次，活动路线相同内容每 10 秒发送一次。订阅和旧路线按本轮链路及来源代次清理。`HUD` 日志记录来源、状态、组件、方向及距离，`QUEUED` 表示进入发送队列。实车核对订阅、发送与车机 HUD/仪表显示，取消导航或断开后检查旧箭头是否清除。

## 协议对照资料

- [mhi2-carplay-cluster 的导航 TLV 定义](https://github.com/maxim-smirnov/mhi2-carplay-cluster/blob/main/hook/routeguidance/rgd_tlv.h)：核对消息方向、组件字段及路线状态。
- [CPC200 消息目录](https://github.com/lvalen91/CPC200-CCPA_resources/blob/main/documentation/02_Protocol_Reference/iap2_message_catalog.md)：交叉核对状态/路口字段；没有搬用其盒子包装帧的特殊长度与尾字节。
- [dotnet/macios CarPlay 绑定](https://github.com/dotnet/macios/blob/main/src/carplay.cs)：核对基础 CPManeuverType 数值。未知转向不映射成任意默认箭头。
