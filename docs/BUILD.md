# 编译、安装与发布

当前默认分支为 `main`，使用 Android 自绘车机 UI 与 CarPlay / AirPlay。
自绘模式需要 Shizuku，无需安装 CarLife、CarWith 或 PC hub；CarWith 模式需要系统已安装并启用 `com.miui.carlink`。

## 构建环境

- JDK 17、Android SDK 35、NDK r27c。
- Rust stable、`aarch64-linux-android` 目标、cargo-ndk。
- 当前 APK 包含 arm64-v8a Rust 库；手机要求 Android 12+。

Windows 已有 `D:\devtools` 工具链时，优先使用仓库脚本：

```powershell
# Rust + 正式签名 APK；版本读取仓库 version.properties
pwsh -File tools\build-local.ps1 -Release

# 仅改 Kotlin / 资源，复用上次编译的 Rust 库
pwsh -File tools\build-local.ps1 -Release -SkipRust
```

脚本处理中文路径的 ASCII junction 和 Rust 产物目录。签名配置 `keystore.properties` 与密钥文件放在
本地，不提交仓库。正式 APK 为 `app/build/outputs/apk/release/app-release.apk`。

## 本地版本约定

准备本地编译并安装 APK 时，先对照 `HEAD` 检查 `version.properties`（包含已暂存、未暂存的修改）。如果这批改动尚未升级版本，将 `versionName` 末段和 `versionCode` 各增加一次；已经升级就继续使用，不能每次重编译都加号。同一批改动提交前继续修复、重编译、覆盖安装均沿用该版本；提交后的下一批编译安装再升级。仅改文档、运行测试或 CI 重跑不增加版本号。

本地验证通过后自动覆盖安装到已连接的 HyperCar 手机，保留数据及配对记录。完整执行约定见仓库根 [AGENTS.md](../AGENTS.md)。

## 手动构建与测试

```bash
rustup target add aarch64-linux-android
cargo install cargo-ndk
cd rust-core
cargo ndk -t arm64-v8a -o ../app/src/main/jniLibs build --release
cd ..
./gradlew :app:assembleRelease -Phypercar.officialBuild=true
./gradlew :app:testReleaseUnitTest
```

以上手动命令用于已配置好环境的终端。Windows 中文路径优先使用 build-local.ps1；手动运行 Gradle 时使用脚本建立的 ASCII 路径。本地与 CI 均读取仓库根 version.properties，不再传 BuildNumber 或 hypercar.buildNumber。

本项目 JNI 层依赖 Unix FD，完整 Rust crate 不能直接当作通用 Windows 程序测试。需要在 Android
执行 Rust 测试时，使用 `cargo ndk -t arm64-v8a test --release --lib --no-run`，将生成的测试可执行文件
推到 `/data/local/tmp/`、赋予执行权限后在手机运行。具体可执行文件路径以 cargo 输出为准。

## 安装与手机要求

```bash
adb install -r app/build/outputs/apk/release/app-release.apk
```

覆盖安装要求相同签名且 versionCode 不低于已安装版本。本地和 CI 共用 version.properties 中的 versionName、versionCode；重复编译或工作流重跑不会递增。同步代码时同时同步版本文件，不再另设本地编号。

本地每批需要编译安装的未提交改动先更新这一份文件一次，发布时随代码提交：显示版本按发布顺序递增，安装编号也必须增加。此次统一为显示版本 0.1.0.561、安装编号 10657，以便覆盖既有本地 656；两者不再通过固定偏移换算。之后每次发布分别递增即可，本地普通重编译保持原值。

同一发布标签只允许对应同一提交，CI 会拒绝用同一版本发布不同代码；修订后再次发布前须升级版本文件。普通开发构建仍可使用当前版本反复覆盖安装，不代表与之前构建的代码内容完全相同。

1. 在首页引导授予必需权限：附近设备、Android 13+ 通知；Android 12/12L 另需定位权限与定位服务。打开手机蓝牙和 Wi-Fi。
2. 选择画面来源：自绘 UI 需安装、启动 Shizuku 并成功授权 HyperCar；未安装入口打开 GitHub 最新发布页。CarWith 需系统已安装并启用 `com.miui.carlink`，不要求 Shizuku。条件未满足时不能启动连接。
3. 自绘 UI 建议安装高德地图并先完成其首次使用提示，以及所需音乐播放器；音乐卡片另需系统“通知使用权”。「上车自动连接」新安装默认开启，授予悬浮窗权限并完成启动条件后开始监听。电池与厂商自启动按 ROM 配置，属于建议优化。
4. 车机开启无线 Apple CarPlay。首次在车机侧选择手机并确认配对。自动回连机制已实现，二次上车可靠性仍在实车验证。
5. 增强发现（Android 13+）：在设置的“目标车机”列表直接点击车机，按 Android 系统弹窗授权。
   授权后，“已配对 · 时间”旁显示“增强发现”标签；取消授权仍会保留所选车机。授权可先完成，
   “上车自动连接”开启后才观察并唤醒应用。关闭自动连接会停止观察；切换目标会解除旧车关联。
   此功能补充现有 ACL/Wi-Fi 唤醒，不替代车机的本轮 CarPlay 激活。
6. “蓝牙回连唤醒”默认开启：已配对车机 Wi-Fi、广播与监听就绪 5 秒仍无会话时，通过 Shizuku
   尝试一次最多 30 秒经典可发现窗口。连接开始、停止或到期后清理；无 Shizuku 时跳过。
   详见 [会话控制](SESSION-CONTROL.md)与[验证记录](VALIDATION.md)。

自绘模式连接后 HyperCar 自动创建首页。地图使用手机已安装的高德地图、百度地图或 Google 地图，音乐通过 MediaSession 获取元数据与控制能力。CarWith 模式使用系统 CarWith 的画面与音频。
无需再进入 CarLife 的“无线连接”入口。首页／全屏地图切换保留导航；“返回车机”保持 CarPlay 连接。

## 分辨率与帧率

CarWith 模式无需手动设置分辨率。HyperCar 根据车机主屏尺寸，按比例将 CarWith 源画布限制在 2560×2560 内并向下对齐到偶数；没有可用车机尺寸时沿用默认档位。车机主屏与源视频宽高比的相对偏差超过 3% 时，HyperCar 按主屏尺寸尝试硬件转码和拉伸；BMW ID9 档案在主屏任一边超过 2560 时也会尝试铺满，即使宽高比接近。2560×2560 是源画布上限，不是车机输出上限。触摸仍映射到 CarWith 实际回复的源尺寸。

优先读取 `/info` 的有效像素尺寸；缺失时使用手机设置页的宽高。使用原生尺寸，仅做偶数向下对齐，
不再应用宽 1920、高 1080 或约 110 万像素上限。默认 30 fps，可在「画面与声音」中手动调整，下次连接生效。
H.264 level 由编码器按尺寸和帧率选择。详见 [推流检查记录](VIDEO-STREAM-REVIEW.md)。

## CI 与 GitHub Release

工作流：`.github/workflows/android-ci.yml`。

- 普通 push：编译 Rust → 正式签名 Release APK → 校验签名及 APK 内 Rust 库 → 上传 Artifact → 单元测试。
- 提交标题末尾加 `[release]` 或 `[publish]`：测试通过后自动创建 GitHub Release，并附 APK。
- 提交标题含 `[skip ci]`：跳过工作流任务；适合仅文档／截图的修改。
- Actions 手动运行并勾选 `publish` 也必须通过测试。
- 版本号与安装编号：统一读取仓库根 `version.properties`，Actions 运行次数不参与计算；本地脚本也不再单独指定构建号。
- 必需 Secrets：`KEYSTORE_BASE64`、`KEYSTORE_PASSWORD`、`KEY_ALIAS`、`KEY_PASSWORD`；可选
  `EXPECTED_CERT_SHA256`。缺失正式签名材料会失败，不会退回 debug 签名。
- Release 说明记录当前功能、环境要求、适配限制，以及本次提交、APK 大小和 SHA-256。

## 排查

- 在“诊断”页查看和导出会话日志；反馈时附版本、设备、ROM 和 SDK 信息，公开前移除位置及其他隐私。
- 自绘首页无法创建：先检查 Shizuku 是否运行并授权，再看 `CARUI` / `SHELL` 日志。
- 音乐元数据缺失：检查通知使用权，先在手机启动播放器并播放一首。
- 画面比例或触摸位置不匹配：检查 `/info` 像素尺寸、手动兜底尺寸，以及日志中的实际 `stream` 画布。
- `SETUP 403`：检查车机档案、设备身份和系统配对状态。
- 车机未打开 CarPlay 窗口：在原生移动设备菜单选中手机并启用 Apple CarPlay；不要通过反复清除身份解决所有连接问题。
- 红绿斑块：编码后的参考帧不应随机丢弃；已修复该风险，仍需结合实际接收端日志复测。

界面截图与使用方式见 [README](../README.md)；实现分工见 [架构](ARCHITECTURE.md)。

## 雅迪仪表投屏

1. 在「设置 → 我的车机 → 车机档案 → 电动车」打开「雅迪仪表」，选择「使用雅迪仪表」。可选择「手动 IP」（默认 `192.168.7.1`）、「P2P 扫描」或「AP 扫描」。AP 模式在主页扫描 `YD…ICM` 热点或选择已配对的蓝牙设备；P2P 模式待仪表开启投屏 Wi-Fi Direct 后在主页扫描并选择设备。P2P 与 AP 默认显示完整扫描结果，可在「雅迪仪表」设置中启用名称过滤，仅显示 `YD…ICM` 仪表。
2. 在「设置 → 画面与声音 → 画面来源」选择自绘界面、CarWith 或 CarLife+，再回主页点击「启动连接」。自绘界面需要 Shizuku 授权；使用 CarLife+ 时，按主页提示打开手机车联的 CarLife+ 无线连接，再返回 HyperCar。
3. 在主页的手机预览上点按或拖动。需要车辆蓝牙播放导航提示时，在 Android 蓝牙设置连接车辆并启用媒体音频，再到「雅迪仪表 → 媒体音频」选择设备并核对实际输出。
4. 从主页或前台通知停止会话。日志标签 `YadeaTouch` 可核对手机侧的按下、抬手和取消，HyperCar 诊断页的 `YADEA` 记录仪表参数与来源实际尺寸。

实机验收分别用自绘界面、CarWith 和 CarLife+ 检查出画、点按与拖动、蓝牙音频、锁屏五分钟后的画面更新和解锁后的操作。三种连接方式都使用 TCP 8888 和 UDP 8889。
