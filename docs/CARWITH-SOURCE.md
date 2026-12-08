# CarWith 画面与音频源

小米 CarWith 依赖已安装且启用的 com.miui.carlink，使用 4.1 加密协议。手机系统自带的无线画面来源见[系统 CarLife+](SYSTEM-CARLIFE-SOURCE.md)。

## 本机七通道

| 通道 | 端口 | 用途 |
|---|---|---|
| CMD | 7240 | 版本、身份、挑战、功能、加密及编码控制 |
| VIDEO | 8240 | H.264 |
| MEDIA / TTS | 9240 / 9241 | 音乐、提示音PCM |
| VR | 9242 | 独立语音回复PCM下行；启用投屏音频时，按识别请求加密上行麦克风 PCM |
| CTRL | 9340 | 触摸与硬键 |
| DATA | 9440 | CarWith附加数据 |

HyperCar 以车机角色主动拨本机端口，CMD/CTRL/DATA用8字节头，媒体用12字节头。一轮拥有七个socket，部分失败清理本轮再重连。不能把“入口启动请求已发送”当成七通道就绪。

挑战认证、通道准入和加密准备是不同门槛；通过后才发送视频START。选择小米 CarWith 且启用投屏音频时，HyperCar 声明 CONTENT_ENCRYPTION=1 和 VOICE_MIC=0。实际录音源由 CarWith 自己的麦克风设置和录音状态决定。触摸及语音硬键共用CTRL串行加密写入，不跨线程直接拼写socket。

CarWith 菜单「返回车机」在已启动的 CMD 会话发 0x10021（GO_TO_DESKTOP），由本轮 AirPlay 控制通道发 POST /command（requestUI）。可按 CARWITH-UI 的入队结果和 AIRPLAY 的应答核对，屏幕是否切换仍需在车机上确认。

## 视频与触摸

按源轮次重组分片及access unit，缓存有界，完整参数与IDR到位才输出。新轮次清除旧SPS/PPS和片段，不混用参数；reset输出配置不重置已有AirPlay加密帧计数，避免nonce复用。时间戳映射到单调时钟，不能直接把CarWith Unix秒当AirPlay PTS。

CarWith画布请求按接收端比例且最大2560×2560，实际VIDEO_INIT_DONE和SPS仍是来源尺寸证据。触摸用实际源像素，DOWN/MOVE/UP分别封装，不假设同一触摸消息ID。RESET请求走CMD 0x1800B，视频心跳是另一条消息，不能混用。

所有车机档案使用同一套CarWith输出尺寸策略：主屏任一边超过2560像素时，即使源与主屏宽高比偏差不超过3%，也尝试硬件转码到车机上报的主屏尺寸；较小主屏仍按既有3%宽高比规则决定是否拉伸。源端画布请求和触摸坐标继续采用实际源尺寸。编码器无法创建或运行失败时沿用已有原流回退机制，不把修改VideoConfig宽高当作实际缩放。此规则只作用CarWith，自绘源不启用该转码路径。

键盘配置仅作用自绘虚拟屏，不修改CarWith屏幕。媒体与语音键见[输入](INPUT-AND-VOICE.md)，声音来源及归属见[音频](AUDIO.md)。

## 已确认与排查边界

手机实测完成七通道、挑战认证、加密及视频和媒体入流。实车曾确认有画面和声音。排查重连时分别检查本轮视频参数和屏幕 SETUP 应答。

CarWith入口可能使用手机蓝牙名称显示设备；该显示名不是AirPlay deviceID、控制TXT id或MFi身份，不应为改显示名破坏认证字段。7240持续Connection refused时优先确认实际入口Activity、CarWith版本和启动限制，不先改车机媒体协议。

实现：`carlife.rs`、`carlife/session.rs`、`carlife/video.rs`。

## VR 回复音频

本机CarWith/CarLife源码确认：RemoteVRAudioProcessor→CarLifeAudioManager→TTSPCMUtil→VRAudioManager将助手回复写到9242。0x50002的初始化正文是CarlifeTTSInit（字段1采样率、2声道数、3样本位数），0x50003是PCM16数据，两者按现有AES会话解密；0x50004是空明文STOP。外层PCMPackageHead只有一层12字节头。它与送入麦克风的0x58001不同，不能因通道叫VR就丢弃所有下行。

接收器在认证、准入、加密及源开始条件满足后处理消息，要求先有效INIT再接DATA，拒绝不支持的格式、坏加密和未对齐PCM。手机麦克风与车机麦克风共用回复接收器；麦克风仍由原有单writer写入，不因回复开始而启用录音。未知FEED_END/INTERRUPT仅统计；未找到当前发送端必须接收新DONE回执的依据，因此不新增回执。

MEDIA、导航 TTS 和助手 VR 各自保留输入队列。VR 收到 STOP 后关闭本段输入并排完尾音，新 INIT 清除旧参数和队列。接收端声明相应能力时，VR 回复使用 Opus 24 kHz 主 speechRecognition 流、TTS 使用 Opus 48 kHz AltAudio/default 流，MEDIA 继续使用已协商的 PCM 或 AAC。新源重置会关闭两路旧辅助输入。回复接收本身不会启用录音。资源与混音回退规则见[音频](AUDIO.md)。


## 车机麦克风

启用投屏音频的小米 CarWith 会话请求使用车机麦克风。CarWith 自身的「使用手机麦克风」设置可以覆盖该请求。已完成认证、准入并开始视频的会话收到 CMD 0x10024（MIC_RECORD_RECOG_START）后启动收音，0x10023 结束。持续唤醒词请求 0x10022 不启动收音。

优先协商接收端声明的 type107 / speechRecognition 输入，按 Opus 16 kHz、24 kHz 顺序选择。缺少兼容的 type107 时，共享 type100 按同一条记录的双向声明选择 Opus 或 PCM16，并优先使用 16 kHz。解码后的 PCM 按实际采样率重采样至 16 kHz 单声道 PCM16，保持跨缓冲区相位连续，按 1024 字节分包。VR使用12字节媒体头、service_type=0x58001，正文沿用当前CarLife AES密钥和PKCS7加密（1024明文→1040密文）。VR 上行由单写入任务串行处理。

队列最多8包，250ms以上旧音频丢弃，写入预算500ms。请求重复开始幂等，结束/新轮次更新代号并清空缓存；迟到输入和旧捕获任务的清理不能取消下一次识别。单次最长20秒、无认证RTP5秒和中断3秒退出，RTSP 按本次输入流选择性清理，VR发送0x58009输入结束标记。写入任务取消、源重建和整个会话停止均退休输入。输入故障不会主动拆AirPlay音乐或画面流；VR socket失效依旧遵循原7通道一轮重建策略。

诊断查看CARWITH-MIC（RECOG_START、VR_DATA包数和VR_AUDIO_DONE）与MIC-PROBE（输入SETUP、认证/解码和PCM电平）。这些计数不等于小爱识别成功；需要真实车机说话测试确认CarWith选用了HuMicRecorder、能显示正确识别文本并执行操作。

### CarWith 录音源选择

接口核对样本为 CarWith 4.0.23-20261016（104000023）和配套 CarLife 8.8.5（274）。

**确定的消费接口链**：CarLife `NormalVehicleRecordToolImpl.record`从9242读取12字节头、按头部长度读正文、AES解密；`ReadCarRecordDataThread.writeAudioData`在 `isVrWakeUp && isDingDongFinish && isMix && getUsePhoneVr` 时调用 `MixScreenManager.onReceiveAudioStream(pcm,16000,4,2)`。这里4/2分别是Android单声道输入/PCM16枚举，不是4声道或2位音频。CarWith `CarlifeAudioListener.onReceiveAudioStream`加入 `h1.a/AssistantHuMic` 队列；`ae.j/HuMicRecorder`从 `DataBusClient.readAssistantRecorderData`读取，交给 `ae.f/AudioRecordTask`，最后进入 `SpeechEngineTask/EngineBridge`。我们现有1024字节PCM加密为1040字节、12字节头的封装与该读取路径相符，未发现需要为了“启动识别”盲加VR初始化包的依据。

**两个独立选择不能混淆**：

- `usePhoneVr`选择混合模式使用的小爱/手机助手还是CarLife自身引擎；它不是“使用手机麦克风”。若未处于相应语音会话或提示音尚未结束，收到的PCM不会沿上述分支进入CarWith队列。
- 实际麦克风由CarWith `o1.a.d → e2.a.p`决定，结果true选 `ae.k/NativeRecorder`，false选 `ae.j/HuMicRecorder`。`e2.a.u`还读取私有偏好 `ucar_settings_data_bg/carlife_is_use_phone_mic`（NONE/TRUE/FALSE三态）以及内部回调查询 `carlife_vr_use_phone_mic → is_use_phone_mic`、`carlife_vr_hu_wake_up_enable → hu_wake_up_enable`。CarLife返回值又受VOICE_MIC和用户麦克风开关/车型名单影响。故VOICE_MIC=0只是输入声明，不能直接当成HuMicRecorder已启用的回执。

`HuMicRecorder.startRecording`还调用 `setVoiceAssistantActive(true)` 与 `startAssistantRecorder(true)`；后者经内部CarLife混合回调产生语音状态请求。CarLife `sendStartRecogMsgToVehicle`先确保读音频线程运行，再发CMD 0x10024；结束0x10023。当前HyperCar按这两条控制收音的方向正确。应按以下分界核实现场：VR_START写出 → 小爱会话/提示音结束 → 收到10024 → 107认证RTP/解码PCM → 加密VR写出 → CarlifeAudio收到字节 → HuMicRecorder实际读取 → ASR结果；任何前一阶段成功都不能替代后续阶段。

该版本的 DataBusService 没有向第三方导出。导出的 VoiceService 具有文件评测入口，普通后台启动尝试被系统拒绝。当前实时收音走已认证的 VR 通道。
