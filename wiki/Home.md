# HyperCar 使用指南

HyperCar 将 Android 手机上的地图、音乐和应用画面送到支持无线 Apple CarPlay 的车机，也支持单独连接部分雅迪仪表。App 可回传车机触摸和部分旋钮、方向盘操作。语音、通话、HUD、仪表地图与音乐封面按手机、画面来源及车机实际能力启用。

## 开始使用

1. 从 [GitHub Releases](https://github.com/fw867/hypercar/releases/latest) 下载 APK。
2. 在[首次配对与重连](Getting-Started)里选画面来源、核对权限并启动连接。
3. 按[手机与画面来源](Phone-Setup)打开对应的手机车联入口，在[车机档案与雅迪仪表](Head-Units)选择合适的档案。

## 使用与排查

- [画面、导航、音乐和通话](Media-and-Navigation)
- [常见问题与日志](Troubleshooting)
- [工作原理](Architecture)
- [构建与反馈](Development)

不同 Android 手机的芯片和 ROM 对后台运行、蓝牙、Wi-Fi、音频采集与编码都有影响。同一台车搭配不同手机时，出画、重连和声音表现可能不同。首页「评估与连接说明」可先查看推流能力。车机档案和社区成功案例适合用来选择测试起点，具体体验请以相同车机、手机、ROM、App 版本和画面来源的实测为准。[项目验证记录](https://github.com/fw867/hypercar/blob/main/docs/VALIDATION.md)

感谢车友 **指舞如歌** 整理《HyperCar 项目深度调研与全品牌落地使用书》。本指南以项目源码、仓库文档和可核对的实车反馈校订。项目按 GPL-3.0 开源。[项目仓库](https://github.com/fw867/hypercar) · [许可证](https://github.com/fw867/hypercar/blob/main/LICENSE)
