# 手机与画面来源

按手机实际提供的系统入口选择画面来源。某个品牌的机型有成功记录，只说明该组合经过测试。系统菜单名称可能随 ROM 和地区变化。源端的设置与车机档案是两项独立选择。

| 手机或系统 | 可以从这里开始 | 配置要点 |
| --- | --- | --- |
| 小米、Redmi | CarWith 或自绘 UI | 进入手机「设置 → 更多连接 → CarWith → CarLife 连接」，下载安装系统 CarLife+ 插件。回到 HyperCar 选 CarWith |
| OPPO、一加、realme | 支持时选 Car+，也可以用自绘 UI | HyperCar 能识别可用的 `com.oplus.ocar` 及对应入口时显示 Car+。型号或 ROM 缺少入口时，按实际能力选自绘或系统 CarLife+ |
| vivo、iQOO | 系统 CarLife+ 或自绘 UI | 选择 CarLife+ 后可用「打开 Jovi 无线连接页」快捷入口，进入手机车联启动连接。入口不可用时手动进入系统页面 |
| 荣耀 | 系统 CarLife+ 或自绘 UI | 已识别的荣耀车联可从快捷入口打开。仍需进入车联系统的 CarLife+ 无线连接页面，启动并保持等待 |
| 华为 | 能安装 Android APK 且满足条件时，可测试自绘 UI。系统提供 CarLife+ 时也可测试该来源 | 先确认设备和系统仍支持 Android 应用及所需服务。使用纯鸿蒙应用生态的系统不能直接运行 Android APK |
| 三星 | 设备提供无线 CarLife+ 时可优先试该来源，也可测试自绘 | 在手机车联里手动开启无线连接。不同地区和 One UI 版本的入口与能力可能不同 |
| Pixel、类原生 Android、努比亚及其它品牌 | 以设备实际提供的入口为准。没有兼容互联系统时使用自绘 UI | 先验证 Shizuku、地图能否在自绘屏打开，以及锁屏前后是否持续出帧 |

[系统 CarLife+ 接入说明](https://github.com/fw867/hypercar/blob/main/docs/SYSTEM-CARLIFE-SOURCE.md) · [CarWith 接入说明](https://github.com/fw867/hypercar/blob/main/docs/CARWITH-SOURCE.md) · [手机与车机验证边界](https://github.com/fw867/hypercar/blob/main/docs/VALIDATION.md)

## ROM 权限与锁屏问题

1. **手机连不上车机或锁屏后断开**。检查 HyperCar 是否还能在后台运行，再按 ROM 提供的设置打开自启动、悬浮窗和后台运行权限。需要时加入电池优化白名单。厂商设置里没有相同的选项时，从 HyperCar「权限与后台」查看能打开的入口。
2. **小米自绘地图打不开**。先在手机打开地图完成首次引导。若日志显示关联启动被拦截，再按 HyperOS 的权限管理设置核对 HyperCar 和地图应用的关联启动。
3. **锁屏后车机画面停住、变黑或显示锁屏页**。记录是哪一种、解锁后是否恢复、此时画面在地图卡还是全屏。若手机有系统 CarLife+，可以在同一车机上用它对照自绘路径。Shizuku 授权后仍可能受到 ROM 的虚拟屏和进程管理限制。
4. **目标车机找不到或只出现蓝牙电话和媒体**。确认 HyperCar 已启动监听、档案与当前平台匹配、手机可发现。高级设置里填过自定义蓝牙 MAC 时核对是否填错，平常使用默认身份设置即可。

[锁屏问题反馈 #210](https://github.com/fw867/hypercar/issues/210) · [首次配对与重连](Getting-Started) · [常见问题与日志](Troubleshooting)
