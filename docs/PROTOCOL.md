# 当前协议与资源管理

本页记录 HyperCar 的协议行为。车机端的分支及实车证据见 [BMW 固件分析](BMW-FIRMWARE-ANALYSIS.md)。

## 蓝牙与 iAP2

车机热点通过 `WifiNetworkSpecifier` 的局域网请求接入。HyperCar 的 TCP/UDP 绑定该 Network，其它应用继续使用系统互联网网络。已确认可复用的网络优先。新请求可优先使用本轮确认的 AP 或同车同 SSID 的成功记录。历史 BSSID 仅作定向提示，遇本轮信道冲突即跳过；短窗内没有关联进展时在原总期限内回退一次 SSID-only。已关联而在等地址时保留请求。Shizuku 能按应用 UID、名称和 SSID 协助匹配，Android 系统是否需要用户确认由 ROM 决定。

普通车机档案的本轮信道定向请求，在首次扫描没有提供其它信道候选时，最多等 12 秒做关联复核，再给迟到回调留出 650 ms。只有确认没有关联进展时，才用原 SSID 和凭据、不固定信道或扫描所得 BSSID 重试一次。多 STA 设备的公开状态不明确时，Shizuku 已就绪但还未选择 AP 可作为辅助证据。车机明确声明的 AP BSSID 仍按本轮声明验证。

手机主 RFCOMM UUID 为 `00000000-deca-fade-deca-deafdecacafe`，附件端 UUID 为 `00000000-deca-fade-deca-deafdecacaff`。主监听使用安全 RFCOMM。蓝牙重启或监听异常后按代次恢复，旧回调不能覆盖新监听。

设备显示名使用当前系统蓝牙名，无法读取或为空时回退到机型名，再回退到 `HyperCar`。蓝牙 iAP2 在握手开始时读取名称；AirPlay 建链时读取并将同一快照用于 SETUP `name` 和该会话的 Wi-Fi iAP2 `0x4E09`。这只改变显示名，不改变 MAC、设备 UUID、配对密钥或协议型号；会话期间修改蓝牙名在下次建链生效。

Detect 标记 `FF550200EE10` 与后续 SYN/SYNACK 是不同阶段。蓝牙与 Wi-Fi iAP2 各自协商链路序列、窗口和 Session ID；不能把某次日志的控制 Session ID 固定成所有车机通用值。

CSM 格式为 `40 40 | total_len(u16BE) | message_id(u16BE) | parameters`，总长度包含 6 字节头。参数的长度包含自身 4 字节头。消息 `0xAA06` 是认证序列的一部分；认证失败消息是 `0xAA04`。

当前兼容流程在 AA05 后发送问候及相关能力消息。AA05 表示握手走到相应阶段，完整 Apple 证书和签名验证有独立的验收边界。热点凭据交换 `0x5702/0x5703` 在经典蓝牙入网前使用。采用新式端点的车机也可用 `0x4301` 携带凭据及会话端点。遇到迟到、重复或更新的凭据时先核对本轮网络及端点归属。

## 控制广播与网络

控制服务为 `_carplay-ctrl._tcp`。ID8.5 使用本轮手机名作为实例名，其它档案默认使用 `sender`。TXT 含手机身份的 `id` 和 `srcvers`。蓝牙和 Wi-Fi 共享 `0x4E0C` 设备 UUID，AirPlay 按会话分配 `sessionUUID`。API 33+ 可通过 `NsdServiceInfo.setNetwork` 指定网络，使用当前车机 Network 的成功注册回调确认就绪。

健康注册保留监听端口。网络、身份、凭据变化或注册失效时按本轮状态重建，旧回调会被丢弃和清理。

每轮 SessionSocketLease 固定 Network；TCP/UDP 在连接前绑定，DNS 与 IPv6 scope 使用同一网络。失效后终止旧租约，不尝试任意默认网络。IPv4 与 link-local IPv6 同时存在是正常状态，现有日志未证明 IPv6 导致重连失败。

## AirPlay 与 Wi-Fi iAP2

已知宝马流程由本轮控制邀请（如 `/ctrl-int/1/connect`）或当前 iAP2 端点推进。内置档案与当前下发配置均要求激活；远程字段已支持完整解析和导出，见[车机档案](HEADUNIT-PROFILES.md)。发现 AirPlay 服务不等于已收到连接邀请。持久控制身份与接收端配对资料分开存储；本地存在凭据不等于车机仍认可。

Wi-Fi iAP2 从事件和控制通道接收 `POST /command`，plist 中 `type=iAPSendMessage`、`params.data` 承载链路包，出站经客户端控制通道。RTSP 应答、iAP2 链路 ACK 与 CSM 业务各自确认。Wi-Fi 首次认证和重认证都保留 `0x4E0C` 及 READY 顺序，Wi-Fi 侧省略 `0x5702`。盒子样本中视频可早于 Wi-Fi 认证完成。

资源 take / borrow / return 与 modes 影响屏幕、音频归属。`requestUI` 的方向必须区分：手机主动发出时请求车机原生界面，车机发给手机时请求手机界面；均不等于断连。当前电话状态回应不伪造 SIM、信号或通话能力；不保留未定义的参数 18。

UDP 心跳、feedback 与屏幕保活是不同机制，当前周期分别为 5 秒、1 秒和 1 秒。不能凭断开间隔直接认定某一心跳缺失。

## FD、任务与关闭

ParcelFileDescriptor 从 Java Socket 取得原生 FD 后 detach；Rust 接管该 FD，Java 原 Socket 在 finally 中关闭，不再全局永久保留。手机 loopback 已验证 TCP、UDP 的副本仍能工作，原生 TCP FD 关闭后对端收到 EOF。

App 主动结束当前连接、重试旧轮次或撤销旧目标的未完成协商时，调用 `nativeStopGracefully`。原生引擎按有界预算收尾媒体，再按已建立的音频与屏幕流做 TEARDOWN。控制仍可用时，再发零字节正文的整会话 TEARDOWN，独立等待最多 1.5 秒，随后关闭控制连接。Wi‑Fi 释放或解绑在该流程返回之后执行。`SESSION-CLOSE` 日志记录会话轮次、退出入口、RTSP 状态码和 CSeq，可与下一次上车的车机日志对照。引擎收尾完成和车机确认 TEARDOWN 是两个独立结果。

故障 nativeStop 不发 TEARDOWN。退出信号持久保存，避免早于等待者时丢失；完成守卫处理正常、取消与异常退出。

对端先关闭控制时，关闭诊断记明整会话请求无法送达。车机侧旧设备实例何时归位，需结合车机日志判断。

媒体资源、本地音频恢复及车机麦克风的适用范围见 [视频](VIDEO-STREAM-REVIEW.md)、[音频](AUDIO.md)和 [输入与语音](INPUT-AND-VOICE.md)。
