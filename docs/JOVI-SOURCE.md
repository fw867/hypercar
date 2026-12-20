# vivo Jovi InCar 画面来源

「画面来源 → Jovi InCar」把 vivo / iQOO 手机自带的 Jovi 智能车载（`com.vivo.car.networking`）作为
CarWith / Car+ 同级的本机车联入口：选好来源后点「启动连接」，HyperCar 自动触发 Jovi 的 ADB 启动流程并接入，
不需要在系统设置里手动打开「百度 CarLife+ Wi-Fi Direct」或点「开始连接」，也不要求手机先连车机蓝牙。

Jovi InCar 本身支持 ICCOA Carlink、百度 CarLife+ 和亿连三种车机协议。本来源只使用其中的
**百度 CarLife+ 通道**（`com.baidu.carlife.vivo`）：Jovi 负责车机界面与画面，HyperCar 以 CarLife 车机端
身份接收，再通过无线 CarPlay 送到真实车机。ICCOA / 亿连不在本来源范围内。

## 要求：Shizuku 必须以 root 身份启动

Jovi 的车机桌面不会凭一次 CarLife 服务启动就出现。它要先收到一条「已接入设备 = Baidu ADB」的
`DeviceAttachEv(connectType=4)`，而写入这个状态的入口是 Jovi 的 `CarlifeAdbService`：

```
am startservice -n com.vivo.car.networking/com.vivo.car.networking.base.monitor.CarlifeAdbService
```

这个 Service 在 manifest 里受 `com.vivo.car.networking.CARLIFE_ADB`（`signature|privileged`）保护，
普通应用和 adb shell（uid 2000）都无权启动。**只有 root 身份的 Shizuku 才能执行它**：
在 Shizuku 里选择「通过 root 启动服务」，再在 HyperCar 里授权 Shizuku。所以本来源的启动条件
同时要求 `ShizukuTools.isReady` 与 `ShizukuTools.isRootReady`（`Shizuku.getUid() == 0`）：
Shizuku 未就绪，或 Shizuku 是无线调试（shell，uid 2000）启动的，都会提示
「用 root 启动 Shizuku 并授权 HyperCar（Jovi InCar 需要）」，首页不会放行「启动连接」；
设置页在检测到 shell 身份的 Shizuku 时还会提示改用 root 重新启动。

没有 root / Shizuku 时，HyperCar 仍会退回到直接 `startService(CarlifeConnectService)`：CarLife 会跑起来、
能建立 CarLife 会话，但 Jovi 的混流画面停在约 6–7 fps 的「请先在手机端点击同意智能车载用户协议」静态等待页，
而不是 Jovi 车机桌面。这不算可用，仅作文档说明。

## 使用

1. 手机是 vivo / iQOO，已启用 vivo 智能车载（`com.vivo.car.networking`、`com.vivo.carlauncher`、
   `com.baidu.carlife.vivo` 都在）。HyperCar 检测 `com.baidu.carlife.vivo` 的 `CarlifeConnectService` 入口是否可用。
2. 在 Shizuku 中选择通过 **root** 启动服务，回到 HyperCar 授权 Shizuku（设置 → 权限与后台）。
3. 「设置 → 画面与声音 → 画面来源」选 **Jovi InCar**。
4. 回首页点「启动连接」，按原有流程连无线 CarPlay 车机。本机车机显示协商完成后，HyperCar 会
   先用 Shizuku 执行 `CarlifeAdbService`，约 0.9 秒后再启动 `CarlifeConnectService`。
5. 断开后可重连或切换来源。Jovi 的「百度 CarLife+ Wi-Fi Direct」页面仍保留在「画面来源 → CarLife+」，
   供沿用 Jovi 无线直连流程（手机先连车机蓝牙）时使用。

## 入口与协议

HyperCar 启动的入口不是 `CarlifeActivity`：

| 顺序 | 入口 | 作用 |
| --- | --- | --- |
| 1 | `com.vivo.car.networking/com.vivo.car.networking.base.monitor.CarlifeAdbService`（需 root） | 写 `DeviceAttachEv(connectType=4, manufacturer=Baidu)`，走 Jovi 的 ADB 启动流程；Jovi 自己会带 bind 参数绑定 `CarlifeConnectService` |
| 2 | `com.baidu.carlife.vivo/com.baidu.carlife.service.CarlifeConnectService`（导出，无权限） | 等约 0.9 秒后由 HyperCar 再确认启动一次；extras 如下 |

`CarlifeConnectService` 的 extras：

| extra | 值 |
| --- | --- |
| `bindPackageName` | `com.vivo.car.networking` |
| `bindClassName` | `com.vivo.vivo_car_service.CarLifeMixingService` |
| `bindVersion` | `com.vivo.car.networking` 的 versionName（当前 7.0.0.9） |
| `manufacturer` | `vivo` |
| `usb_type` | `12`（CarLife `MixConstants.CONNECT_TYPE_ADB`，本机回环，不触发蓝牙 / Wi-Fi 发现） |

为什么不能只起 `CarlifeConnectService`：它收到上述参数后会绑定 vivo 的混流服务 `CarLifeMixingService`，
`prepareCast` 会创建虚拟屏（display 90002）并开始编码，但 `CarLifeMixingService` 同时在等 Jovi 的
`DeviceAttachEv` 才能把车机桌面（`com.vivo.carlauncher/.activity.CarLauncherActivity`）拉起来；没有
ADB 启动流程时，这块屏上是 Jovi 的静态等待页，空有 6–7 fps 的低码率画面。
`from_type=4` 只对 `CarlifeActivity` 生效，服务路径直接使用 `usb_type=12`；直接启动
`com.baidu.carlife.CarlifeActivity`（无论是否带 `com.vivo.car.action.adb.view`）虽然也监听 7240 等端口，
但不会绑定混流服务。

### 与「系统 CarLife+」的关系

Jovi InCar 入口背后是原版百度 CarLife+ 引擎，因此复用系统 CarLife+ 的整套协议与画布规则：

- 协议方言为 `SystemAuto`：先尝试 4.1 加密握手，再按 3.0 / 3.2 明文回退；`/info` 使用车机身份。
- 预热画布沿用设置里的手动分辨率（与「系统 CarLife+」相同），不启用 CarWith 的 4.1 加密画布缓存与转码策略。
- 车机昼夜主题、结构化转向 / 仪表地图（Shizuku 授权的系统高德窗口观察）、实验性车机通话与系统 CarLife+ 共用同一实现和开关；
  仪表地图与通话仍默认关闭。
- 只在启动失败时重开入口（与系统 CarLife+ 一致）；已出画后不会因为车机晚到显示参数而重开 Jovi 服务。
- 代码里 `systemEngine` 标记该入口背后的引擎类型：`CarLifeSourcePolicy.usesSystemEngine` 依据它选择
  SystemAuto、画布规则、主题与通话门槛。`CarWithSourceProvider.Jovi` 是唯一的 `systemEngine` 提供者。

## 免 root / 免 Shizuku 可行吗

**全自动、无用户交互的免 root 路径不存在。** Jovi 是否把车机桌面投到虚拟屏 90002，只取决于
`zb.a.f().d()`（`DeviceAttachEv`）是否非空（`CarLifeMixingService.b.run` 第一行只做非空判断）。
全仓能写这个状态的入口只有：

| 入口 | 保护 |
| --- | --- |
| `CarlifeAdbService` | `com.vivo.car.networking.CARLIFE_ADB`（signature\|privileged） |
| `CarProxyService` | `com.vivo.car.networking.CAR_PERMISSION`（signature\|privileged） |
| `CarAoaService` / `AoaReceiver` | `AOA_FILTER` / `BROADCAST`，或受保护的 USB 广播 |
| `CarLauncher` 的连接引导页（用户点「开始连接」后由 carlauncher 进程调 `CarProxyService`） | 页面 exported 无权限，但**需要用户手动点击并确认蓝牙设备** |

普通 app 和 adb shell（uid 2000）实测启动 `CarlifeAdbService` 会得到
`Error: Requires permission com.vivo.car.networking.CARLIFE_ADB`，所以 Shizuku 的无线调试（shell）模式也不够。
`CarLauncherActivity` 虽然 exported，但普通 app 只能把它拉到当前屏（手机主屏），无法指定 90002 虚拟屏，
也无法写入 attach。

**唯一免 root 的候选路线**（未验证能否与 HyperCar 配合）：让用户打开 Jovi 的
`CarLifeWlanConnectActivity`（`vivo.carlauncher.intent.action.CARLIFE_WLAN`）→ 车机蓝牙已连 + WLAN 开时点
「开始连接」→ carlauncher 以自身权限写 `DeviceAttachEv(manufacturer=Baidu, connectType=2)`。
问题：① 不是无感，每次要用户点页面并确认设备；② 走的是 WiFi P2P 的 CarLife 流程（`usb_type=1`），
与 HyperCar 本地接收（`usb_type=12`）是否兼容、会不会干扰 CarPlay 热点都未验证；
③ 实测 CarPlay 连着时该页仍显示「当前蓝牙：未连接」，按钮是灰的。没有用户点击 / BT / WLAN 时没有替代方案。

## 验证记录（vivo X100s Pro，2026-12-19）

设备：V2324HA，Android 17 / Funtouch OS 17，Jovi InCar 7.0.0.9，CarLife 8.8.4 / 273；接收端：另一台手机上的
DiPlay 0.2.22（2400×1080，H.264 30 fps，无线 CarPlay，`winplay` 档案）。HyperCar 0.1.0.707（debug）真机安装。

- **完整链路已跑通**：用 root 执行 `CarlifeAdbService` 后，HyperCar 的 `startService` 触发 CarLife 握手
  （`CARLIFE-HS: CMD connected` → 4.1 加密握手成功），日志出现
  `mixstep: onConnectEstablished` → `prepareCast real: CastConfig{width=3062, height=1440, dpi=320}` →
  `onCastPrepared, displayId = 90002` → 约 0.5 秒后 `Displayed com.vivo.carlauncher/.activity.CarLauncherActivity`；
  HyperCar 随后收到 H.264 视频（30 fps 左右，约 317 KB/s，`CARWITH-VIDEO` AU 序列）与 44.1 kHz 双声道媒体音频
  （`CARLIFE: MEDIA 音频初始化 44100Hz 2ch`，发包 136/s）。车机上 Jovi 车机桌面、地图/音乐界面可操作，画面与声音正常。
- **重连**：断开后 Jovi 会 `am_kill` CarLife（`stop by com.vivo.car.networking`）。直接再 `startService` 无法冷启动
  CarLife（vivo 拦截跨应用服务启动，7240 持续 Connection refused）；即使先用 shell 把 Carlife 进程拉起，缺
  `DeviceAttachEv` 时也只有 6–7 fps 静态等待页。重新以 root 执行 `CarlifeAdbService` 后重连，
  `CarLauncherActivity` 再次出现，视频 29.7 fps。这也是把 ADB 启动流程放进每次启动入口的原因。
- `CarlifeAdbService` 经 shell（uid 2000）启动会被 `CARLIFE_ADB` 拒绝；Shizuku 需以 root 身份启动。
- 未验证：其它 vivo / iQOO 机型、Jovi 版本升级后的入口兼容性、ICCOA Carlink / 亿连协议车机、
  长时间稳定性和仪表地图（需额外 Shizuku 授权 + 高德窗口观察）。
