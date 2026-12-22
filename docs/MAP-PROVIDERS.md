# 地图、全屏与输入法

首次使用先在手机完成地图应用自身的授权和初始化。

| 地图 | 包名 | 已对照的车联入口 |
|---|---|---|
| 高德 | com.autonavi.minimap | UcarSplashActivity |
| 高德车机版 | com.autonavi.amapauto | MainMapActivity |
| 百度 | com.baidu.BaiduMap | HiCarWelcomeScreen / HiCarMapsActivity，UCAR action/category |

入口与具体地图版本有关，不代表所有版本兼容。MapPreview 使用一个持久虚拟屏：卡片接 TextureView，全屏改接编码 Surface，保持 DPI 和地图任务。返回首页不销毁导航；切换提供方会结束旧任务。全屏暂停首页编码，退出恢复首页，触摸目标同步切换。

## 高德车机版使用车机 GPS

在手机「设置 → 车机界面」选择高德车机版后，可打开「向高德车机版发送车机 GPS 和轮速」。默认关闭。高德需支持后端融合。HyperCar 仅在该地图的自绘虚拟屏运行期间转发车机通过 iAP2 实际提供的信号，不写入 Android 系统定位，不修改高德权限。

车机提供 `PASCD` 时，HyperCar 按[高德 LocPulse 接口](https://a.amap.com/amapauto/static/bl/500/android/api/classcom_1_1autonavi_1_1gbl_1_1pos_1_1model_1_1_loc_pulse.html)将轮速从 m/s 换算为 km/h，倒车取负值。宝马 MGU22 固件 24.51.3 每 900 毫秒定时发送一批轮速，包内采样间隔可变。每批只转发最新一点，发送的 `interval` 取车机采样时间差。高德 9.5 内部会按调用到达时间重新计算间隔。GPS 失效时仍可发送有效轮速，不用 GPS 速度或手机传感器补点。日志中的 `AMAP-AUTO: wheel pulse AIDL TX` 表示轮速已发出，不能单凭这条日志确认高德已采用。`sampleDeltaMs` 是前后两次转发的采样点在车机上的时间差，`txDeltaMs` 是手机两次调用的时间差，单位均为毫秒。

已在高德车机版 9.5.0.600013 上验证以下配置。车厂定制版可能优先读取自己的定位设置。如果车机版已启用后端融合，可跳过手动配置。

1. 停车后退出导航，记下高德车机版原有的存储读取权限。确认它能读取共享存储中的文本文件。此权限可能允许读取其它文件，请自行决定是否授权。
2. 检查内部共享存储根目录下的 `amapautoadapter/locationMode.txt`。保留已有配置。如果没有这个文件，可用文件管理器新建纯文本文件，第一行只写数字 `3`。这是该版本的调试文件取值。
3. 完全退出高德车机版并重新启动。连接车机后检查位置和方向是否与实际一致。日志中的 `AMAP-AUTO: GPS AIDL TX` 只表示已发送，高德是否采用请看地图。
4. 要恢复原状，关闭发送开关，恢复原文件或删除自己新建的文件，恢复原读取权限，再重启高德车机版。

## 首页卡片触摸

608 起首页地图卡片直接转发原生触摸，不再覆盖点击进入全屏的区域；只有 Dock 地图图标进入全屏。应用列表选择地图后回到首页卡片。TextureView 使用局部像素坐标按实际地图屏尺寸换算，原样保留 DOWN/MOVE/UP/CANCEL、时间及已收到的多指信息，按顺序在后台经 shell 注入，不阻塞UI；车机上游若只提供单指信息，这里不会凭空构造多指。

每次卡片 Surface 重绑都产生新的输入归属，旧手势不能跨越重绑、全屏、换图或断开。资源交接与触摸注入共用锁，切换前向旧目标发送 CANCEL；丢弃旧队列事件，避免把迟到坐标注入新尺寸窗口。地图手势期间禁止父视图拦截；UI收到的CANCEL不会再被改成UP。

## 重连与视角

普通断开只拆除首页、编码器、浮层和地图输出 Surface，保留地图进程、任务及虚拟屏；重新连接先按提供方名称查找 shell 服务持有的地图屏，再绑定新输出。同一布局不重新发送启动 Intent；断开时若为全屏，回到首页卡片时只更新原 Activity 的布局。旧会话清理与重连串行执行，全屏切换也串行处理，避免旧清理销毁新输出。切换提供方或改用 CarWith 时才结束自绘地图任务。输出异常仅回收输出资源，不强停导航。

卡片对照本机 CarWith 的 CardMiniMapView：高德使用 UCAR action、MAP_PREVIEW category、screenMode=2，虚拟屏从第一次启动就使用卡片真实尺寸，由地图原生排版，不能裁切或缩放完整全屏界面冒充卡片。进入全屏才切换 UCAR category、screenMode=1 与编码尺寸，同一 UcarMapActivity 保留导航。百度继续使用已验证的 HiCar 入口及 screenMode=1。

605 修正竖向布局泄漏：本项目复用同一地图 Activity，isUCarNaviUseVerticalScreenLayout 必须始终为 false。高德只在 NewMapActivity.loadMainMap 首次读取该选项，后续 onNewIntent 更新 screenMode 不会重读；照搬 CarWith 卡片的 true 会令横向全屏沿用竖向排版，搜索框/历史地点过大且底部组件越界。原生 MAP_PREVIEW 仍负责卡片布局，不需要竖向导航选项。旧任务若已以 true 初始化，仅再发 false 不会立即改变其内部配置；需下一次地图窗口初始化后验证，不能通过强停正在导航的进程硬改。

高德的手机首页与车联窗口共享应用资源。自绘保留高德车联入口默认的副屏显示配置。实测传入 `isActivityMetricsFirst=false` 会把手机的密度用于车机导航控件，导致控件放大和触摸错位。手机首页仍可能出现左侧窄栏，现有 UCar 入口尚未找到能让两块屏幕分别使用各自配置的参数。

全屏静止约 12fps 本身不表示限帧：地图静止少更新，编码器还会每 100ms 补发上一帧；本机实测拖动时升至 60.1fps，保持当前策略，不用重复帧人为填满 60fps。操作中仍低帧率需另行检查来源绘制和编码耗时。

只有卡片/全屏真正切换才发送布局 Intent；同布局的 Surface 重绑不重复发送，相同尺寸也跳过 resize，DPI 在整个保留任务期间保持不变。横屏兼容开关会杀应用，故只在手机版入口回退首次启动时使用，正常 Ucar 不反复开关。

手动 2D/3D 和缩放由仍在运行的地图任务保留，不强制改写未确认的私有配置。地图自身的导航智能缩放仍由地图控制；系统杀进程、Shizuku 重启、APK 升级或重启手机后不能保证原路线和视角仍在。

## 手机端车联提示页的接入边界

用户希望手机高德也进入 CarWith 连接时的车机导航提示页，而不是普通地图。现有 MAP_PREVIEW/UCAR 参数只证明副屏布局可用，不能据此宣称已经接入手机端联动页；LinkSDK 导航数据订阅也不是 UCAR 车联宿主协议。

对照本机高德 17.02.0.2010：UCarMapConnector 通过 kv6 查找 ucar.service.MAP_SERVICE，再经 jv6 验证宿主签名；服务连接后注册 IUCarMapCallback。CarWith 的对应宿主为 com.miui.carlink/com.ucar.map.service.UCarMapService，由 onCarConnect/onCarDisconnect 启停，本次自绘会话现场该组件为 disabled。HyperCar 目前没有这套宿主协议，普通应用自行声明同名 action 也不能证明可通过高德的宿主认证。以上是已发现的协议差异，尚未证明它就是手机提示页的唯一触发条件；不能通过启用 CarWith 的宿主、注入未验证 URI 或改 Intent 参数声称完成原生联动。尚未修改自绘模式的导航行为。

## 返回主页按钮

全屏浮动主页按钮在触摸时显示，空闲约四秒隐藏。用户已确认每次触摸均可出现，这属于自动隐藏行为，不能直接解释为按钮不稳定。返回首页继续显示地图卡片，导航保持运行。

## 键盘

Shizuku UserService 从系统读回虚拟屏实际授予的 TRUSTED 标志，再在启动地图前设置并读回 `DISPLAY_IME_POLICY_LOCAL`。地图屏调整尺寸或复用时再次读回，只有策略已经变化时才恢复。日志 `ime=local` 表示策略为本地显示，`restored_from` 记录恢复前的值。ROM 拒绝请求时保留地图画面，并记录 `unavailable`。

排查时对照 `MAP-IME` 的输入目标屏、系统绑定的输入法屏和实际键盘窗口所在屏。有些 ROM 的诊断只提供其中一部分字段。触摸验证以实际显示的键盘为准。

依据：[AOSP 多屏输入法](https://source.android.com/docs/core/display/multi_display/ime-support)。持续回归：搜索输入、收起键盘、卡片/全屏往返、重连及不同输入法。

## 巡航

跟随地图自身设置，不维护独立自动巡航定时器，也不强写未确认 URI/私有配置。检查过的高德17.02.0.2010、百度22.1.20接口不能证明具备通用读写能力。

实现：`MapPreview`、`MapController`、`MapHomeOverlay`、`ShellDisplayIme`。尺寸与触摸原则见[视频](VIDEO-STREAM-REVIEW.md)。
