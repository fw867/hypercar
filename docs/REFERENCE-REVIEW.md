# 参考实现与证据边界

接收端与手机发送端的职责不同。以下固定版本用于核对源码中的机制。实车行为以实际报文、车辆型号和测试条件为准，HyperCar 的验证范围见[验证记录](VALIDATION.md)。

| 来源 | 参考范围 | 证据边界 |
|---|---|---|
| [CarDeck](https://github.com/shaonialife/cardeck/tree/503ed3730d5a9365272294b79306cea5fcce115b) | iAP2 问候、EA、可变 Session ID、奥迪记录 | 参考协议与日志需按实际车机复核 |
| [CatPlay](https://github.com/catplay-labs/catplay/tree/4e7846e5d0ed2c12da5bee91787e77ceb7eb5cb3) | 资源仲裁、流生命周期、关闭顺序和附加蓝牙 UUID | 区分手机和接收端，也区分 USB 模拟与无线会话。另查提交 `fc52bac7910a07ff3b6d94712175db6013528aa9` |
| [Showcase](https://github.com/amineross/showcase/tree/34980e930a0b3245ffb6b49f22187630dac525ab) | `source/carplay_services.m` 的资源变化和 VideoConfig，`carplay_pair.c` 的 HKDF、AAD 和 nonce | 越狱 iOS 接收端。视频统计及缓冲属于该接收端的实现 |
| [LIVI](https://github.com/f-io/LIVI/tree/739c889c92929babd0cce4e697672a440291e4bf) | 接收端邀请、IPv6、多屏和车辆协议 | 主动拨号和拆除 ACL 均为接收端策略 |
| [headunit-carplay](https://github.com/riazosama/headunit-carplay/tree/ec76e30a164cbfb9734be11b0383a9780500e6d2) | Android 车机栈桥接、依赖就绪和清理 | 依赖 Autochips 预装栈、MFi 和 root |
| [carplayd](https://github.com/lvalen91/carplayd) | 接收端每轮邀请、Wi-Fi 交接与 EOF 清理 | 主实现与 legacy 无线实验各自独立 |
| [xcertplay](https://github.com/shilapi/xcertplay/tree/1298fb35e29ee30e7bd849cb0e751b52aa22a13f) | 查找控制服务、发邀请和连接 `…cafe` 服务 | 接收端热点和认证策略相关 |
| [无线盒子逆向](https://github.com/ludwig-v/wireless-carplay-dongle-reverse-engineering/tree/b437135316275a5d3c375bdd1ceac2a6bcf1315b) | 固件、Wi-Fi Medium 和内部桥接 | 路径为手机无线接入盒子，再由盒子向车机输出 USB |
| [旧 SDK 镜像](https://github.com/maaiika/Carplay/tree/482d3d7ea289317cc827f9df29734daad49a8e17) | 会话失效、服务重解析、单流与整场 TEARDOWN | 旧附件 SDK 280.33.8 |
| [Wi-Fi extractor](https://github.com/HaToan/carplay-wifi-extractor/tree/42dd48aa801527256963d619579ed40f6b9fd4e2) | 蓝牙 0x5702/0x5703 凭据提取 | 覆盖凭据交换阶段 |

## 参考接收端的固件符号

`ARMiPhoneIAP2` 中可见 `CHudiAP2Medium_WiFi`、BT/USB Medium、`Switch to Wi-Fi iAP2` 和 `wirelessCarPlayTransportComponent`。`AppleCarPlay` 接收侧有 `iAPSendMessage` 与内部 transport 通知。上述符号可用于定位无线 iAP2 对象。内部消息编号 102 属于固件自己的命名空间。使用实车会话核对邀请与承载时，见[宝马盒子流程证据](BMW-BOX-CARPLAY-FLOW.md)和[宝马原厂车机固件分析](BMW-FIRMWARE-ANALYSIS.md)。

## BOX-OFF 8.1.1 与奔驰 MBUX

用户提供样本 `BOX-OFF-8.1.1-carplay.C-100022-debugfalse-r8.apk`，SHA-256 为 `e9c03b4de4ddde00b6a7ce4602a6212e9b28af4f41635866bf581703644ef462`。BuildConfig 给出的应用 ID 是 `com.baidu.carlife.xiaomi`，版本 `8.1.1-carplay.C` / 100022，`DEBUG=true`，`BUILD_TYPE=debug`。用户转述实车有画面和触控、无声音。静态分析所得的可选分支仍缺同一车机的 BOX-OFF RTSP 抓包核对。

反编译材料位于开发机仓库外的 `/mnt/d/devtools/hypercar-diagnostics/box-off-8.1.1/`，主实现见 `decompiled/sources/io/github/iamr0s/carplay/`。JADX 1.5.6 对主会话协程另有 simple 模式输出 `TestScreenSession-simple.java`，用它核对调用顺序和分支。

| 阶段 | APK 静态证据 |
|---|---|
| 认证和能力 | `TestScreenSession-simple.java:6525` 在初始 SETUP 前调用 auth-setup，已有配对且收到 404/501 时可继续。`Ct5NegotiationProfile.initialSetupFeatures()` 默认空，modern-base 声明 `viewAreas`。 |
| 屏幕 | `TestScreenSession-simple.java:5872/5964/5974/6026/6028` 为资源声明 → 屏幕 SETUP → 视频 TCP → RECORD。流使用 type 110、非零正连接 ID、100 ms 延迟，车机提供字符串显示 UUID 时纳入。 |
| 音频 | `RtspAudioControl.setup` 用相对 URI `/`，按 `/info` 的流类型、audioType 和输出格式选 PCM，写入 latency=100、spf=采样率/200、sr=采样率和 ct=1。静态证据只确认构包。 |
| 会话头 | `RtspConnection` 保存成功响应里的 Session 标识并用于后续请求，去掉分号后的参数。 |
| 接入重试 | `CarlifeConnectService.java:597/699/725/739` 和 `provider/ProviderRetry.java` 显示 Provider 保存 Surface，按目标蓝牙重连或退避重新启动单轮会话。`ConnectionService.java:973/988` 先完成本轮蓝牙引导再申请网络，`network/Ct5ExistingWifi.java:110` 按本轮 SSID、接收端标识、地址及路由复用已连网络。 |

独立的 HyperCar 基线 `e9773bb` 和 MBUX00081 实车导出 `hypercar-log-20261109-080432.txt` 可用于对照。08:02:45 和 08:03:29 两轮均在会话内 `/info`、RECORD 成功后收到屏幕和音频 SETUP 空 400，视频 TCP 写帧计数、音频包计数均为零。重组的四个出站资源 plist 均正确包含整数 `speechMode=-1`。车机返回的资源回复是空字典。实际启用的奔驰策略及实车验证见[车机档案](HEADUNIT-PROFILES.md)。
