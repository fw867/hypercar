# 文档索引

文档记录当前实现、可复核的现场证据和待验收范围。逐轮排查与旧构建记录可从 Git 历史查询。

| 文档 | 内容 |
|---|---|
| [架构](ARCHITECTURE.md) | Android、shell、虚拟屏与Rust分工 |
| [构建](BUILD.md) | 编译、签名、安装与发布 |
| [会话控制](SESSION-CONTROL.md) | 首次引导、待机、主动Wi-Fi及退出 |
| [协议](PROTOCOL.md) | iAP2、AirPlay、资源及关闭边界 |
| [连接诊断](HANDSHAKE-DIAGNOSTICS.md) | 按阶段、事务与通道定位失败 |
| [车型档案](HEADUNIT-PROFILES.md) | 统一配置、覆盖及各车型证据 |
| [CarWith源](CARWITH-SOURCE.md) | 本机七通道、认证加密及视频入流 |
| [Jovi InCar 源](JOVI-SOURCE.md) | vivo 智能车载入口、自启服务与 SystemAuto 协议 |
| [系统 CarLife+ 源](SYSTEM-CARLIFE-SOURCE.md) | 第三种画面来源、公开协议与使用边界 |
| [自绘界面](CARUI-REDESIGN.md) | 首页、音乐与应用能力 |
| [地图与键盘](MAP-PROVIDERS.md) | 地图任务、全屏、返回按钮及IME |
| [视频与触摸](VIDEO-STREAM-REVIEW.md) | 真实尺寸、资源及端点生命周期 |
| [HUD、仪表与导航](NAVIGATION.md) | 导航源、路线报文和仪表地图 |
| [音频](AUDIO.md) | 采集、路由、资源申请与无声证据 |
| [方向盘与语音](INPUT-AND-VOICE.md) | HID、播放器派发与助手路由 |
| [日志采集](CAPTURE.md) | ADB、蓝牙记录、时间范围及隐私 |
| [iPhone HCI](IPHONE-HCI-CAPTURE.md) | 新车型第一次上车与二次上车的蓝牙抓取 |
| [BMW MGU22 / ID8.5 固件分析](BMW-FIRMWARE-ANALYSIS.md) | 配对记录、回连条件、iAP2、通话、音乐卡和 HUD |
| [宝马盒子证据](BMW-BOX-CARPLAY-FLOW.md) | 固定样本、时序及结论边界 |
| [CarPlay 接收端流程对照](CARPLAY-REFERENCE-FLOW.md) | R14G17、iAP2 样例与 HyperCar 的发现、邀请、会话和重入 |
| [参考实现](REFERENCE-REVIEW.md) | 源码版本、可借鉴机制与角色区别 |
| [验证](VALIDATION.md) | 实测、单测与尚未完成的闭环 |
| [审计基线](AUDIT.md) | 已知边界与重点回归路径 |

## 维护约定

按专题更新文档，测试与实车验收范围集中在 [验证记录](VALIDATION.md)。固件报告保留样本版本、定位线索和待验证问题。实车通过范围以具体车机、版本和已验证功能为准。
