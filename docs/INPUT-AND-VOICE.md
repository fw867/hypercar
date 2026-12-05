# 方向盘媒体键与语音

电话、媒体键和语音键共用会话输入入口，分别按来源路由。

## CarWith 电话键

CarWith 来源现接入 AirPlay `/info` 声明的 Telephony HID 页 `0x0B`：Hook Switch `0x20` 转成 CarLife CTRL `0x68008` 的硬键 2，Drop `0x26` 转成硬键 3。CarWith 原生回调在来电时接听，否则进入电话页面并发送自身的 CALL_UP；结束键挂断当前通话。空闲及拨号行为由 CarWith 版本自身决定，HyperCar 不猜通话状态或实现自动重拨。单键车机是否发送 Hook/Drop 必须观察真实描述符和报告，不能承诺任何电话图标键都自动具备两种行为。

解码沿用按设备、Report ID、位偏移、数组索引/位图以及按下沿隔离。电话页保留完整 Usage，与 Consumer 媒体 Usage 分离；重复按住、松开、数字键、Flash、Mute、删除及畸形报告不触发电话操作。缺少有效描述符时不猜电话报告；不放宽独立 iAP2 MediaPlaybackRemote 的组件过滤。

CarWith 电话命令只进入既有认证加密 CTRL writer，一秒过期，重连清队列；已结束的 CarWith 来源丢弃这些操作。自绘与系统 CarLife+ 使用下述本机通话控制。`PHONE-KEY` 日志区分识别、入队、写出和丢弃，不记录联系人、号码或通话内容。写出成功只证明传输，接听/挂断及声音、车机麦克风走向仍需实车验证。蜂窝通话音频见[音频](AUDIO.md)。

自绘和系统 CarLife+ 的电话 HID 复用当前通话弹窗的系统/通知操作。Hook 在响铃时接听，在活动或拨出通话时挂断；Drop 挂断当前可控通话。同一个电话键跨设备或 Report ID 的重复按下只派发一次，相关报告全部释放后才接受下一次按下；CarWith 保持原生电话命令分发。执行时重新核对原通话和本轮引擎，空闲时不发起拨号。

本机电话键在 AirPlay 收到报告时、进入 Rust 输入队列前捕获通话代次和一秒期限。队列等待或回调阻塞不重新计算期限，也不重新选中下一通电话；捕获失败直接丢弃。快进快退的曲目身份同样在输入入队前捕获。

系统 CarLife+ 的 `PHONE-HID` 日志记录本轮描述符声明的电话和中控 Report ID，并通过有界异步队列限量采样可确认的非触摸原始报告。带数字键或其他混合输入的报告只记录元数据，能明确识别为 Hook 或 Drop 的单项数组报告可以记录原始字节。电话操作沿用本轮引擎、通话代次和一秒执行期限校验。

蓝牙 iAP2 的最近通话与收藏订阅不按车型档案限制。实际读取和回复仍要求本轮认证完成、对端声明 CarPlay Profile B、目标车机已在 HyperCar 配对记录中，且链路代次和当前会话归属保持有效。最近通话需要通话记录权限，收藏需要联系人权限；权限不足时报告不可用。观察到权限或车机归属变化后，旧读取结果和未开始写出的回包永久作废，恢复权限后重新读取；停止订阅或重连后不沿用旧记录。

AirPlay HID 解码、触摸映射和按键派发诊断共用有界异步日志队列。队列满时丢弃诊断，输入继续按已有路由处理。

依据为本机 CarPlay R14G17 的 `HIDTelephony.c` 数组描述符，以及已反编译 CarLife 的 `CommonMsgTransmit.handleSpecialHardKey`、CarWith 的 `CarlifeHw.onKeyEvent` → `HwHelper` → `HomeActivity.f` 原生回调。盒子 xiap2 的 HID 描述符/虚拟输入路径仅作为输入分层对照。参见[验证记录](VALIDATION.md)。

## 媒体键

会话内 /info 的 hidDevices（兼容 hids/hid）按 UUID 读取 HID 描述符。Consumer 页按设备、Report ID 和 Input 位偏移解析，区分数组索引、位图、Usage 范围与常量补齐，支持全局 Push/Pop。非法、截断和超限报告不生成按键。

按设备及 Report ID 只转发新按下沿；重复按下不重复切歌，松开清除状态。无描述符时仅兼容明确的直接 Usage ID，不把 04 固定猜成下一曲；未识别短报告有限记录。媒体设备与既有触摸解析分离。

支持播放、暂停、播放/暂停、上一曲、下一曲、停止，以及按住连续快进/快退。快进/快退按本轮来源聚合按下和释放，每 250 ms 向原播放器发送重复按键。播放器只支持定位时，每步移动 5 秒。松开、HID 注册失效、断连、切歌或切换播放器后结束旧按键。Rust 接收任务随引擎关闭取消，经 JNI 进入 MusicBridge 主线程，优先派发到所选 MediaController；不存在、拒绝或异常时回退 Android 系统活跃媒体会话。CarWith 和自绘 UI 共用，不要求音乐卡片可见。

`HID-KEY` 记录描述符注册、原始候选及按下 Usage；`MEDIA-KEY` 记录 Android 键码、目标和路由。派发成功不表示播放器实际执行。

## 独立 iAP2 媒体通道

蓝牙与Wi-Fi CSM都解析IdentificationInformation的参数0x12，按组件ID隔离MediaPlaybackRemote(function=1)，只消费本轮明确声明的媒体组件。StartHID(6800)从参数4读取描述符；AccessoryHIDReport(6802)参数0定位组件、参数1取真实报告；StopHID(6803)释放注册。6801是描述符定义的设备输出报告，不作为通用ACK，不再向硬编码组件0发00报告。

媒体组件会话覆盖认证等待、初始凭据交换及持续保活，认证阶段完成前有界暂存。蓝牙按CSM线序处理，包括同次读取中的身份→注册，以及凭据等待期间晚到的重新识别；相同身份/相同描述符幂等，组件声明改变、停止、重置及传输重建清理旧状态。Wi-Fi的重新识别和链路重置同样需要重新登记组件。每一传输独立保存Report ID、按下/释放状态。

描述符解析支持数组/位图、Usage范围、逻辑最小值、常量补齐、Report ID和全局Push/Pop，受4096B描述符/输入大小、64字段/认证等待队列及组件数上限约束。未知组件、键盘/触摸、缺失注册、畸形或截断报告不猜Usage，04也不固定映射为下一曲。新按下沿通过既有MusicBridge派发到所选播放器，后台排队时再次核对连接尝试和蓝牙票据/Wi-Fi worker，已结束会话不能控制新会话。

AirPlay hidSendReport解码和大众已验证路径保持原行为。没有新增DETECT、强制HID启用或A2DP操作；仅具备组件声明不代表车机已发送StartHID，更不代表实车切歌已成功。诊断使用IAP2-MEDIA观察声明/注册/报告边沿，随后用MEDIA-KEY确认派发。

## iAP2 媒体卡

BMW 盒子固件及抓包记录了 StartHID 注册 B0/B5/B6 媒体键，以及订阅 0x5000 后发送更新 0x5001。实际消息与证据范围见[盒子流程证据](BMW-BOX-CARPLAY-FLOW.md)。

曲目信息与媒体按键分别处理：`5000` 订阅、`5001` 更新、`5002` 停止，不能作为切歌指令解释。蓝牙和 Wi-Fi 共用 Iap2NowPlayingSession；来源为 MusicBridge 的缓存快照，订阅后先回当前状态，稍后元数据到达继续补推，停止或重建后不继续旧订阅。

显式订阅字段 playback13（SetElapsedTimeAvailable）按当前播放器的 ACTION_SEEK_TO 能力上报，playback14（QueueListAvailable）保持 false。蓝牙和 Wi-Fi 支持 5003 的参数 0（毫秒进度），验证认证、订阅、曲目、播放器会话及本轮传输后执行定位，重复参数、队列操作及畸形长度不执行。排队超过一秒、停止订阅或重新认证后撤销旧请求。playback16来自当前MediaSession真实packageName，未选中或不可用时不保留旧播放器。legacy空订阅保持既有字段，未知请求仅记录组/字段ID，不伪造队列或记录曲名。

长按快进快退优先派发给所选媒体会话；没有可用会话或首次按下被拒绝时回退系统媒体键。一次手势固定发送路径，重复按下与松开配对；已接受的手势中途失败只结束原手势，不转给另一播放器。切歌、来电、连接更换或松开均结束旧手势。

媒体条目组包含歌名、时长、专辑（参数6）和歌手；播放组包含状态、进度及应用名。正文直接交给 CSM 编码器，避免双重帧头。封面编号只在存在可发送字节及已协商文件会话时声明；文件流独立于 CSM、按对端会话 ID 发送。SETUP 后等待 START，块大小服从对端 maxLength，最后等待 SUCCESS，拒绝或超时保留文字；旧图、旧编号不覆盖新图。一个传输最多使用255个不同编号，不循环污染车机缓存。

仅在车机订阅封面字段且本轮已协商文件传输会话后读取、编码封面，不按车型档案开关。没有封面能力的接收端继续获取所订阅的文字和进度，不启动图片转换。图像转换在单独线程完成，原始 Bitmap 仅弱引用缓存，限最长边320像素、256KiB；每次协议轮询最多两个文件块。文件重试最多一次，失败不主动销毁 CarPlay，也不伪造 ACK；HID、导航、认证及控制消息仍使用原有路径。诊断只记录 IAP2-NOWPLAYING 的状态、是否有封面和传输结果，不记录曲名。测试及实车边界见[验证记录](VALIDATION.md)。

## 语音入口与释放

CarWith VR 回复音频通过 0x50002 初始化、0x50003 传送 PCM16、0x50004 停止，与媒体和导航音频独立排队。回复和麦克风采集分别由各自的消息控制。详见[CarWith 来源](CARWITH-SOURCE.md)。

支持 AirPlay requestSiri 的 siriAction=1/2/3，以及 Consumer HID 0xCF。预热不启动；两条入口共享去重，重复按下不重复唤醒；无效动作忽略。十五秒无释放令旧状态失效，源重建清除状态。

语音键释放只清除物理按键状态。助手按静音检测、超时或用户取消结束识别。

## 按来源路由

| 会话来源 | 唤醒方式 | 麦克风与边界 |
|---|---|---|
| CarWith | 既有加密 CTRL 通道，0x68008，protobuf field1=0x21 VR_START | 启用投屏音频时声明 VOICE_MIC=0，由 CarWith 按识别状态和自身设置选择录音源 |
| 系统 CarLife+ | 明文模式使用 CMD 0x68008，加密模式使用 CTRL 硬键 | 使用手机麦克风 |
| 自绘 UI | 后台 Shizuku 执行系统 KEYCODE_VOICE_ASSIST=219，由 Android 选择默认助手 | 使用手机麦克风；遵守首次启用、锁屏与权限限制，助手界面不保证显示在车机 |

CarWith 保留 CONTENT_ENCRYPTION=1，配置项总数为2。语音命令两秒过期、重连清空，和触摸共用串行加密写入。自绘请求执行前检查当前连接标识；CarWith 失败不改为唤醒另一个助手。

## 证据与复测

手机实测系统语音键可以使默认小爱显示会话。CarWith 硬键和 VOICE_MIC 值按本地 CarLife CommonParams / FeatureConfigManager 核对。

需要实车分别验证：媒体键按一次/按住/松开，CarWith 语音界面、实际麦克风和识别结果，自绘默认助手唤醒、取消及再次唤醒。`VOICE-KEY` 的命令排队/写入成功不等于识别成功。最新测试结果统一记录在[验证](VALIDATION.md)。


## iAP2 语音键

蓝牙与 Wi-Fi iAP2 的 MediaPlaybackRemote HID 现支持 Consumer 0xCF。按组件和 Report ID 聚合按下状态；重复报告不重复启动，最后一个持键组件释放才产生内部释放边沿。StopHID、描述符替换、重新识别或链路重置会释放旧状态，仍要求本轮组件声明、认证和 StartHID 注册，非法报告不推测按键。HyperCarRepo 将这两个语音边沿经 JNI 送到原生同一个 VoiceKey 队列，与 AirPlay requestSiri/hidSendReport 共用去重、CarWith VR_START、自绘手机助手路由。释放只清物理按键状态，不停止识别。原生输入携带引擎 token；停止中、无引擎、旧 token 或非按下/释放动作均不接收，旧传输仍受现有 connectionAttempt/归属检查。

## 车机麦克风输入

CarWith 的识别开始请求优先使用独立 type107／Opus 16 kHz。当前 `/info` 缺少兼容的 type107 时，只有 type100／`speechRecognition` 同一条记录同时声明输入与输出的 Opus 16 kHz 或 PCM16 16 kHz 单声道格式，才允许在现有语音操作触发后申请共享主音频流。

车机确认识别资源后，先暂停并释放正在使用的主音频流，再发送 `input=true` 和本机绑定的 `dataPort`。共享流只接收来自应答端口的认证 RTP。停止、超时或资源收回时关闭收音，按输入连接 ID 选择性释放流，随后恢复原媒体格式。清理应答暂时失败时，新的媒体起点可触发恢复。收音样本最多处理 20 秒，不落盘。车机上的收音和识别仍需实测。

独立输入要求接收端声明 speechRecognition 的 Opus 16 kHz 单声道能力。Input 密钥验证 RTP，解析器按 CSRC 与扩展头长度定位密文，校验来源、认证标签及重放，解码为 PCM16。CarWith 的上行封装和录音源选择见[CarWith 来源](CARWITH-SOURCE.md)。

手机系统默认助手由 Android 语音键唤醒。测试机上的超级小爱具有外部 PCM 服务，但服务要求签名或系统特权，手机实测 shell 调用在权限检查处被拒绝。CarWith 内置助手通过其自身的 CarLife VR 通道消费车机输入。
