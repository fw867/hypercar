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

CarWith 和 Car+ 默认按手机的编解码能力选择画面尺寸。若手机能力受限且源画面宽高比接近车机，优先直通。未受限时，主屏任一边超过 2560 像素或宽高比偏差超过 3% 才按车机尺寸尝试缩放。

Car+、CarWith 和系统 CarLife+ 共用「画面与声音 → 强制铺满全屏」，不限手机品牌，默认关闭。画面已自动全屏时无需开启。部分车机会把小尺寸画面自动放大，部分车机会居中留边，仅凭宽高比无法区分。开启后可能把已由车机放大的小尺寸画面改为手机转码，增加耗电。

断开投屏后开启时，应用根据上次车机显示参数、预计的 H.264 源尺寸、转码帧率和输出格式检查手机硬件解码及编码能力。实际源格式和运行负载要到投屏时才能确定。点击「继续开启」才保存，下次连接生效。

开启强制铺满时，手机会在重新连接时重新查询编解码能力。CarWith 和 Car+ 的来源尺寸和帧率评估只在本轮命令连接内复用。转码中途失败时，发送端丢弃待发送的旧编码帧，保留可直接用于回退的源关键帧。新画面写出后再启用对应的触摸映射。

开启后仅在车机允许的区域内铺满，画面可能被拉伸。原本可直通且尺寸已覆盖屏幕、宽高比相符的画面不会因开关额外缩放。触摸映射跟随实际发出的画面。普通全屏转码失败后用源关键帧恢复直通。车机要求限定区域合成时仍遵守显示边界，合成失败按原策略重试，不能安全显示时不发送未经合成的画面。可对照 `CARWITH-SIZE` 和 `CARWITH-TRANSCODE` 日志核实源尺寸、输出尺寸和回退原因。

在外部投屏的主屏安全区适配中，HyperCar 根据当前 `viewArea` 内的 `safeArea` 判断是否需要避让异形边缘。左右或上下两侧的留边相差超过 10 像素时，即使车机允许在安全区外绘制，或手机开启了强制铺满，也会将完整画面按比例居中放入安全区。视区外的车机工具栏不参与判断。缺少有效安全区声明时沿用原有策略。

排查时可对照 `VIEW-AREA: external fit-only` 中的视区和安全区，以及 `CARWITH-VIEWPORT` 中实际写出的画面位置。触摸按已写出的画面反向映射，留白区域不响应点击。

键盘配置仅作用自绘虚拟屏，不修改CarWith屏幕。媒体与语音键见[输入](INPUT-AND-VOICE.md)，声音来源及归属见[音频](AUDIO.md)。

## 跟随车机昼夜

在小米 CarWith 的「主题深浅色切换」里选择「跟随车机系统自动切换」。选择跟随时间、固定浅色或固定深色时，CarWith 保留自己的设置。

HyperCar 优先使用车机主屏的 `uiAppearanceMode` 和 `uiAppearanceUpdate`，没有主屏外观时使用整车 `nightMode` 和 `setNightMode`。地图专用外观和仪表信号不改变主屏主题。没有有效信号时不指定颜色。

CMD 在视频 START 后发送 `0x18078`，字段 1 为白天 0、夜间 1。同一连接仅在颜色变化时更新，CMD 重连后补发当前值。日志 `CARLIFE-THEME: TX` 表示已写出命令，实际显示还取决于手机端。此功能不向 Car+ 发送主题命令。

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

共享 type100 识别期间，只有本轮新开始的 VR 播放（0x50002、0x50003、0x50004）进入同流下行。收到匹配的 SETUP 成功应答后，从收音套接字向车机应答的 dataPort 发 RTP。即使 DiPlay 上行来自另一端口，也沿用应答的下行端口。下行用 Output 密钥，每 20 ms 发送一包，多个回复共用同一条流的加密计数。没有回复就不发音频，MEDIA 和导航 TTS 保持原路径。正常结束收音时，未发送的样本交还原播放路径。新 VR 初始化会淘汰前一段残留。日志中 `CARWITH-VR: shared type100 reply packets` 记录本机成功发送的包数，车内是否出声仍需实测。

VR INIT 在收包时记录识别轮次。走共享 type100 时，从接受 0x10024 起即可暂存本轮 VR 音频，即使主音频授权还在等待。新一轮识别会淘汰旧轮次的待播数据。使用独立 type107 时，若车机同时声明可用的 type106，VR 回复按识别轮次独立发送，否则沿用原播放路径。107 确认回退到共享输入后，后续 INIT 交给本轮双向 type100。共享 SETUP 确认流 ID 和有效 dataPort 后将 UDP 标为活动，直到对应清理得到确认。

若共享收音停止后才收到 VR INIT，回复沿用普通播放路径，仍归上一轮。再次唤醒时，即使新一轮 VR INIT 还没到，旧回复也会停止播放。旧回复的独立播放 SETUP 如果尚未写出则撤回，如果已经开始写入则写完该请求，随后按原 `streamConnectionID` 清理，不必等旧 SETUP 回包。TEARDOWN 按 CSeq 匹配，允许空正文的 200。若回执包含 streams，则必须确认对应的 type 100 和流 ID。清理确认后才恢复音乐并释放主音频资源，迟到的旧回包不能替代本轮确认。

VR 写入任务等待结束标记期间发生重启时，只能取走当前轮次的麦克风数据。复用 CarWith 音源时，旧引擎退出只能释放自己持有的收音权限。

对照 `CARWITH-VOICE`、`CARWITH-MIC: VR_AUDIO_DONE` 和同流 RTP 日志时，按同一连接内的 `generation` 匹配。`phase=capture` 统计收音期间，`phase=after` 统计结束后最多 3 秒，下一轮开始会提前结算。MEDIA 和 VR 分别记录字节数、非零样本数和距该阶段开始的首次非零时间（毫秒）。`mediaActiveBefore=true` 仅说明该阶段开始前 1 秒内同一 MEDIA 通道出现过非零样本。MEDIA 内容始终标为 `unknown`，不凭时间重合判断助手回复。VR 只统计匹配轮次、经 VR INIT 确认格式的下行数据。这些诊断不保存音频。

当 CarWith 使用占用主音频的共享 type100 麦克风且迟迟没有收到 0x10023 时，按本轮认证解码后的单声道 PCM 判断停顿。每 20 ms 计算一次 RMS，达到 400 时累计 20 ms，未达到时扣减 20 ms，最低为零。累计达到 240 ms 后，若连续 1200 ms 的 RMS 不超过 128 且没有可发送的同流回复帧，就结束采集，按原流程释放麦克风并恢复媒体。等待数据的时间不计入停顿。明确停止、资源收回和原有超时仍可中断双向收发。独立 type107 和自绘语音识别不使用这项判断。较长的说话停顿可能提前结束本轮，环境噪音也可能使本轮等到原有超时。

小米 CarWith 的提示音准备握手只在已认证的车机麦克风会话中启用。收到本轮 `0x10024` 后，空体 `0x10071` 与首个成功写入 VR 通道的录音包都到达，才在原 CMD 连接上回复一次空体 `0x18072`。同轮重复开始不重建收音流。没有识别请求时不缓存准备请求。收到 `0x10023` 或退回后台唤醒状态的 `0x10022` 后撤销待发回执。后台请求自身不会启动或停止收音。系统 CarLife+ 即使协商到 4.1 也不启用这项握手。

回执绑定 CMD 连接和收音轮次。写入前先检查排队中的结束命令，已知无关命令的分片正文不阻塞回执。若 8 字节回执只写出一部分，只能在原连接和原轮次内续写。此时若已取消、通话抢占或 250 ms 内无法写完，按 CMD 连接异常处理，避免新命令拼接到残缺帧上。

诊断时按 `CARWITH-MIC` 的 `generation` 对照 RECOG_START、RX 0x10071、first VR_DATA written、TX 0x18072 和 VR_AUDIO_DONE。`prepareMs` 表示收到首次准备请求到写完回执的耗时。`MIC-PROBE` 记录输入 SETUP、认证、解码和 PCM 电平。写入成功并不能证明小爱收到音频，仍需实车确认 CarWith 选用了 HuMicRecorder 并能识别、执行指令。

### CarWith 录音源选择

接口核对样本为 CarWith 4.0.23-20261016（104000023）和配套 CarLife 8.8.5（274）。

**确定的消费接口链**：CarLife `NormalVehicleRecordToolImpl.record`从9242读取12字节头、按头部长度读正文、AES解密；`ReadCarRecordDataThread.writeAudioData`在 `isVrWakeUp && isDingDongFinish && isMix && getUsePhoneVr` 时调用 `MixScreenManager.onReceiveAudioStream(pcm,16000,4,2)`。这里4/2分别是Android单声道输入/PCM16枚举，不是4声道或2位音频。CarWith `CarlifeAudioListener.onReceiveAudioStream`加入 `h1.a/AssistantHuMic` 队列；`ae.j/HuMicRecorder`从 `DataBusClient.readAssistantRecorderData`读取，交给 `ae.f/AudioRecordTask`，最后进入 `SpeechEngineTask/EngineBridge`。我们现有1024字节PCM加密为1040字节、12字节头的封装与该读取路径相符，未发现需要为了“启动识别”盲加VR初始化包的依据。

**两个独立选择不能混淆**：

- `usePhoneVr`选择混合模式使用的小爱/手机助手还是CarLife自身引擎；它不是“使用手机麦克风”。若未处于相应语音会话或提示音尚未结束，收到的PCM不会沿上述分支进入CarWith队列。
- 实际麦克风由CarWith `o1.a.d → e2.a.p`决定，结果true选 `ae.k/NativeRecorder`，false选 `ae.j/HuMicRecorder`。`e2.a.u`还读取私有偏好 `ucar_settings_data_bg/carlife_is_use_phone_mic`（NONE/TRUE/FALSE三态）以及内部回调查询 `carlife_vr_use_phone_mic → is_use_phone_mic`、`carlife_vr_hu_wake_up_enable → hu_wake_up_enable`。CarLife返回值又受VOICE_MIC和用户麦克风开关/车型名单影响。故VOICE_MIC=0只是输入声明，不能直接当成HuMicRecorder已启用的回执。

`HuMicRecorder.startRecording`还调用 `setVoiceAssistantActive(true)` 与 `startAssistantRecorder(true)`；后者经内部CarLife混合回调产生语音状态请求。CarLife `sendStartRecogMsgToVehicle`先确保读音频线程运行，再发CMD 0x10024；结束0x10023。当前HyperCar按这两条控制收音的方向正确。应按以下分界核实现场：VR_START写出 → 小爱会话/提示音结束 → 收到10024 → 107认证RTP/解码PCM → 加密VR写出 → CarlifeAudio收到字节 → HuMicRecorder实际读取 → ASR结果；任何前一阶段成功都不能替代后续阶段。

该版本的 DataBusService 没有向第三方导出。导出的 VoiceService 具有文件评测入口，普通后台启动尝试被系统拒绝。当前实时收音走已认证的 VR 通道。
