# 工作原理

## Kotlin 与 Rust 分工

| 层 | 主要职责 |
| --- | --- |
| Android / Kotlin | Compose 设置和诊断、权限、车机档案、蓝牙 iAP2、网络选择和绑定、自绘 UI 与媒体会话 |
| Shizuku 桥 | 自绘所用的虚拟屏、触摸注入和受系统权限限制的音频采集。部分入网、蓝牙发现和电话功能也使用此桥 |
| Rust 原生核心 | AirPlay 会话与媒体传输、媒体时钟、CarWith / 系统 CarLife+ 协商、屏幕和音频资源处理 |
| JNI 边界 | Kotlin 和 Rust 交换会话状态、HID/触摸和格式信息。投屏套接字按当前车机网络绑定，经 FD 移交给核心 |

手机同时连着车机 Wi-Fi 和移动网络时，由 Android 选定当前车机的 `Network`，投屏连接绑定到这条网络。原生层按本轮连接使用相应套接字，控制、事件、媒体和计时阶段也各自有状态。[架构文档](https://github.com/fw867/hypercar/blob/main/docs/ARCHITECTURE.md) · [协议文档](https://github.com/fw867/hypercar/blob/main/docs/PROTOCOL.md)

## 一次典型的无线连接

```mermaid
flowchart TD
    A["启动 HyperCar 监听，选择车机档案"] --> B["蓝牙配对与 iAP2<br/>车机拨入或档案允许的出站连接"]
    B --> C["按本轮凭据加入车机 Wi-Fi"]
    C --> D["车机激活邀请、iAP2 端点或 mDNS 发现<br/>按档案与本轮证据确认端点"]
    D --> E["AirPlay 配对与认证，建立控制会话"]
    E --> F["读取会话内 /info，协商显示与音频能力"]
    F --> G["资源声明、媒体 SETUP 和 RECORD<br/>顺序由车机平台决定"]
    G --> H["主屏、主音频与输入通道"]
    F --> I["协商仪表副屏，确认地图选择和来源画面"]
    I --> J["按需建立仪表视频 type 111"]
    B --> K["iAP2 导航与媒体订阅"]
    K --> L["按当前有效订阅发送导航和媒体数据"]
```

这张图用于定位阶段。首次配对与重连可以使用不同的认证路径。AirPlay 中 `/pair-setup` 的 SRP 配对建立长期凭据，`/pair-verify` 使用已知身份和本轮临时密钥建立受保护会话。蓝牙 iAP2 认证、AirPlay 安全会话、车机端点发现和媒体资源授权各有自己的状态。不同档案对启用消息、再次查询 `/info`、主屏授权及 SETUP / RECORD 顺序有不同要求。[连接诊断](https://github.com/fw867/hypercar/blob/main/docs/HANDSHAKE-DIAGNOSTICS.md) · [车机档案策略](https://github.com/fw867/hypercar/blob/main/docs/HEADUNIT-PROFILES.md)

## 画面来源与车机档案

- 自绘在手机上渲染车机界面，通过虚拟屏嵌入地图并编码输出。CarWith / 系统 CarLife+ 由手机系统来源提供视频。按车机尺寸、编码和帧率协商直通或转换。
- 远程档案定义在 `profiles/headunits.json`。同名档案的缺省字段可继承内置值，原生关键路径仍受 schema、App 版本及平台限制。新增原生能力需要更新 APK。
- HUD 和仪表视频各自协商。HUD 使用当前 iAP2 导航订阅，仪表视频需要有效的已声明副屏、地图选择与来源画面。音乐专辑封面也按车机声明及请求发布。

[视频策略](https://github.com/fw867/hypercar/blob/main/docs/VIDEO-STREAM-REVIEW.md) · [远程档案](https://github.com/fw867/hypercar/blob/main/profiles/headunits.json) · [导航说明](https://github.com/fw867/hypercar/blob/main/docs/NAVIGATION.md)
