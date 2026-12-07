# 构建与反馈

## 本地构建

当前项目使用 JDK 17、Android SDK 35、NDK r27c、Rust stable 与 `cargo-ndk`。Gradle 工程的 `minSdk=31`、`targetSdk=34`、`compileSdk=35`。正式 APK 构建 `arm64-v8a` 原生库。Windows 脚本默认从 `D:\devtools` 查找工具链，并处理非 ASCII 路径兼容。

```powershell
# Debug 包，含 Rust 原生库
pwsh -File tools\build-local.ps1

# 已有相符的原生库，只构建 Android 层
pwsh -File tools\build-local.ps1 -SkipRust

# 正式签名 APK，预先配置本地 keystore.properties
pwsh -File tools\build-local.ps1 -Release
```

本地与 CI 读取仓库根目录 `version.properties`。准备编译安装含新改动的 APK 时，先对照 HEAD 升级 `versionName` 末段与 `versionCode`，同一批未提交改动只升一次。只改文档或重跑测试无需升级。覆盖安装应使用相同签名和不低于原安装的版本号，保留已有数据和配对记录。

```powershell
.\gradlew.bat :app:testReleaseUnitTest :app:lintRelease
adb install -r app/build/outputs/apk/release/app-release.apk
```

原生回归的 Android 交叉编译与测试启动器见构建文档。构建通过、测试通过和实车验证应分别记录。[构建与测试](https://github.com/fw867/hypercar/blob/main/docs/BUILD.md) · [版本约定](https://github.com/fw867/hypercar/blob/main/AGENTS.md) · [发布记录](https://github.com/fw867/hypercar/releases)

## 反馈问题

发帖时请附上这些内容：

1. HyperCar 版本和 `versionCode`，以及手机型号、Android / ROM 版本。
2. 车机型号和固件、实际接收端、所选档案、画面来源。使用互联盒子时附盒子型号。
3. 首次配对还是保持配对重连。按顺序给出操作和发生时刻，注明时区。
4. 在「诊断」导出的完整文本日志。偶发故障最好提供一个同设置的成功轮次和一个失败轮次，注明车机有没有出画、实际听到哪路声音、触摸是否可用。
5. 公开前检查日志及附件的 Wi-Fi 标识、设备地址、位置和个人信息。

[提交 Issue](https://github.com/fw867/hypercar/issues/new/choose) · [常见问题与日志](Troubleshooting)

### 新车机的 iPhone 对照抓包

在需要定位新车机或无线重连时，可用普通 iPhone 在同一台车上记录两轮。一轮新配对，一轮保留配对后再次上车。两轮各抓一份 HCI / sysdiagnose，注明 iPhone 型号、系统版本和 UTC+8 时间。蓝牙描述文件、抓取方法和需要保留的文件见项目说明。原始抓包请留在本地，按需提供脱敏片段。[iPhone HCI 抓取指南](https://github.com/fw867/hypercar/blob/main/docs/IPHONE-HCI-CAPTURE.md)
