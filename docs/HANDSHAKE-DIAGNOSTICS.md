# 连接与媒体诊断

先找最后完成的阶段，再判断哪些代码实际执行过。

571新增诊断入口：

- `IAP2-NOWPLAYING: Start`只输出订阅字段ID，不含媒体文字；对照5001及文件传输是否仅包含已订阅字段。
- `WIFI-IAP ... END`含全部链路收发计数、最近seq/ACK、CSM类型、pending/outstanding及native入队量。详细LINK日志限128帧，摘要仍继续累计；队列接受不等于RTSP写出或车机业务接受。
- `IAP2-MEDIA: summary`每10秒记录starts/reports/parsed/rejected/edges。reports=0表示此iAP2媒体入口未收到报告；不能单凭StartHID注册认定按键已到。随后查`MEDIA-KEY-GATE`的会话过滤/排队/工作线程结果及原`MEDIA-KEY`播放器派发日志。
- `CARWITH-CHANNEL`每5秒记录MEDIA/TTS/VR入口字节、服务类型、解密API结果及PCM/转发计数；结合`signal_packets`与混音队列区分无输入、丢弃、未转发和纯静音。VR只观察，不接播放；decryptOk在未建立密钥时可能表示原样返回。
- `AUDIO-PACING`记录漏拍、跳过源帧和丢旧队列情况；低发包后集中追发已改为跳时恢复。仍应结合TCP RTT/重传/发送积压区分网络与调度问题，不能从本机UDP成功推算车机丢包率。

| 证据 | 可确认 | 尚不能确认 |
|---|---|---|
| 系统配对、ACL或入网 | 系统链路/网络存在 | iAP2、邀请和媒体可用 |
| CTRL_REGISTERED | 当前注册回调成功 | 车机已发现或已邀请 |
| BT-ACCEPT / RFCOMM首次读写 | socket已交付、开始字节交互 | Detect/SYN/识别完成 |
| ctrl GET或本轮iAP2端点 | 车机开始推进AirPlay | pair-verify通过 |
| RECORD 200 | 控制启动完成 | 屏幕/音频SETUP、真实音画 |
| video_tcp_ready / tcp_frames增长 | 数据socket和写出有进展 | 车机解码、显示 |
| audio_ready / rtp_packets增长 | 已建立音频流/有实际发包 | 非零音源和扬声器出声 |

导出头的ATTEMPT按source/profile/record/invite/milestones/reason看；CONTROL_READY只表示控制就绪，VIDEO_WRITING只表示本机已有视频写出。首页显示“控制已连接”，连接阶段单列当前等待环节；不能解释为车机已进入桌面。

ACTIVATION-GAP按引擎代次最多记录16次状态变化，附ATTEMPT中的经典iAP2启动、参数及CTRL邀请事实。PIPELINE每10秒或阶段改变时列出activation_gaps：控制、RECORD、资源应答、Wi-Fi iAP2、主屏归属、屏幕SETUP、TCP及首帧写出。Wi-Fi iAP2是独立观察，并非所有接收端的硬性前置条件；借还主屏可能是正常操作，不据此自动重试。即使所有观察项齐全，receiver_display/receiver_audio仍为unknown。

11月13日BMW iD8.5：CarWith两轮已有H264源但无主屏使用权、无视频TCP；自绘一轮已写出4187帧，仍不能从发送端确认桌面打开。全程Wi-Fi iAP2等待首包，HCI只有普通蓝牙连接，没有完整经典iAP2。已刷NFC；CarWith轮没有播放音乐，因此全零音源不能直接归为采集故障。缺口位于车机激活/交接，尚无证据确定车机为何没有推进iAP2；麦克风失败发生在已有视频TCP之后，不构成此前激活失败的证明。

## MFi 证书结构

蓝牙和 Wi-Fi iAP2 的 `0xAA01`、AirPlay 的 `/auth-setup` 共用结构诊断。先按会话和 `certificateSource` 区分实时回复与缓存，再对照 `certificateFp` 和 `certificateBytes`。指纹是输入数据的 SHA-256 前 8 字节。长度相同的两次回复也可能内容不同。

| 字段 | 含义 |
|---|---|
| `certificateFormat` | 按外层结构识别 `x509`、`pkcs7_signed_data` 或 `unknown`。仅提示封装类型。 |
| `derBytes`、`derBoundary` | DER 外层声明的总字节数（含头）与输入的关系。`exact` 等长，`truncated` 缺数据，`trailing` 有后续字节，`invalid` 无法读取有效 DER 序列头。 |
| `derTailBytes`、`derTail` | 首个 DER 序列之后的字节数和类别（全零、全 FF 或其它）。不据此裁剪原文。 |
| `innerCertBytes` | PKCS#7 证书集合中单个证书的长度，无法定位或含多份证书时为 `unknown`。 |
| `innerX509` | 仅当整包在 `certificate_parse` 阶段被拒绝且可定位单证书时单独试读。`parsed` 只说明系统能解析内层对象，整包仍被拒绝。`rejected` 表示内层解析也失败。 |

以 [#345](https://github.com/fw867/hypercar/issues/345) 为例，`certificate_parse` 后写出 `0xAA04` 时尚未发出挑战。只有证书策略、受信链和本轮挑战签名都通过才会发送 `0xAA05`。诊断不记录证书原文、序列号、挑战或签名。

MFi 3 的两项兼容处理都在成功解析证书之后生效。按 [Apple 的能力扩展规则](https://github.com/apple-oss-distributions/Security/blob/db15acbe6a7f257a859ad9a3bb86097bfe0679d9/OSX/sec/Security/SecCertificate.c#L6701-L6722) 读取标准格式或旧芯片的 32 字节掩码加两个零字节。能力扩展无效或验链明确报告有效期、策略等非签名错误时直接拒绝。

验链报告 `INVALID_SIGNATURE` 时可检查签名编码。`UNSPECIFIED` 还须有明确的验签失败依据。无下层异常的 `SignatureException` 或标明 `INVALID_SIGNATURE` 的直接原因符合条件。若直接原因仅为普通 `CertificateException`，则用同一把内置签发者公钥分别验证原证书和补零后的证书。原证书必须复现无嵌套的同类异常，补零后的证书必须验签成功。错误文案不参与判断。原因缺失、嵌套其他错误或两次验签不满足上述条件时保留首次拒绝结果。

只有叶证书的 P-256 签名整数缺少符号位前导零时，才参照 [Apple 的签名处理](https://github.com/apple-oss-distributions/Security/blob/db15acbe6a7f257a859ad9a3bb86097bfe0679d9/OSX/sec/Security/SecSignatureVerificationSupport.c#L142-L169) 修正外层签名编码。随后必须用原信任锚和策略重新完整验链一次，失败即终止。证书签名覆盖的内容、缓存原文和本轮挑战校验均保持不变。

## 蓝牙和邀请

BT-ACCEPT在门控前记录；BT-REJECT附旧代次、暂停、handoff、非目标、重复及worker未退出等原因。BT-GATE/HANDOFF记录前后状态，BT-WORKER记录真正执行资格，RFCOMM-IO记录字节数与本地取消，BT-HEALTH约15秒显示监听、线程和接入状态。

accepted=0时调查接入上游；ACCEPT后REJECT按原因排App门控。SDP registered或ACL加密不证明RFCOMM字节到达。HFP被拒不等于CarPlay RFCOMM失败；未抓到ACL也不能排除Wi-Fi活动。

核对真实蓝牙MAC、控制TXT id、长期AirPlay控制身份、接收端配对资料和当前Network。共享Wi-Fi名称不能作车机身份。主动候选与当前0x4301分别标记；WAITING_PROACTIVE_RETRY/RETRYING区分退避和纯邀请等待。

## 媒体与应答

RESOURCE、SCREEN_SETUP、AUDIO_SETUP以RTSP通道及CSeq关联，完整出站hex按offset/total重组并校验SHA256后解plist。分别看TX_PREPARED、TX_WRITTEN、RTSP状态、业务status和应答体。空体/缺status不是业务成功确认；本地EOF/超时不能反推一个未收到的车机拒绝码。

RECORD及初始资源声明继续兼容合法空应答，但200中的非零/非法业务status、非字典及损坏plist必须拒绝，不能进入下一接受里程碑。资源应答成功与主屏归属分开记录，不擅自绕过车机资源门控。

MIC-PROBE的SETUP返回先输出状态、字节数、根类型/status、streams类型/总数及最多8条结构摘要：type、status、input、audioType、audioFormat、连接ID是否匹配、dataPort/controlPort、spf。没有ID明文、密钥或音频内容。缺少107、重复107、业务拒绝、显式方向/格式/ID冲突均失败；缺少type不能按200猜成107。SETUP接受、首个认证RTP、首个解码PCM分开记录，均不代表识别成功。保留20秒探测及按type107和连接ID清理，不重建整条音视频会话。

音频看源peak/rms、active、路由、owner_phone、blocked_samples及RTP；按键看HID-KEY/MEDIA-KEY/VOICE-KEY。详细行为分别见[音频](AUDIO.md)、[输入](INPUT-AND-VOICE.md)。

## 日志范围

连续导出可能重叠，先核对日期、版本、会话和时间，再去重统计；不能把内部引擎重试当成多次上车。文件名或profile名称不能证明实际接收端型号。原始采集与隐私说明见[CAPTURE](CAPTURE.md)。
