# HyperCar

[简体中文](README.md) · **English**

HyperCar connects an Android phone to a wireless CarPlay head unit or a Yadea instrument cluster. Use the HyperCar interface or project your phone’s built-in car interface, including Xiaomi CarWith, OPPO or realme Car+, and system CarLife+.

[Download APK](https://github.com/fw867/hypercar/releases/latest) · [Wiki guide (Chinese)](https://github.com/fw867/hypercar/wiki) · [User and developer docs (Chinese)](docs/README.md) · [Validation results](docs/VALIDATION.md) · [Report an issue](https://github.com/fw867/hypercar/issues)

[Choose a source](#phone-requirements-and-projection-sources) · [Connect to CarPlay](#first-carplay-connection) · [Yadea setup](#yadea-instrument-cluster-projection) · [Cluster maps and HUD](#cluster-maps-and-hud) · [Calls and voice](#calls-and-voice)

## Recent changes

- [0.1.0.689](https://github.com/fw867/hypercar/releases/tag/v0.1.0.689) introduced the Liquid Glass design and experimental WeChat calls in the HyperCar interface. Recent releases also restored app projection in the music card and added Car+ cluster maps and a built-in ringtone.
- **Dynamic frame rate** reduces repeated encoding when the HyperCar interface is idle and prioritizes fresh frames as you drag the map. [How frame rates work](#display-and-sound)
- **Development build 0.1.0.690** adds a cluster map switch and Shizuku permission guidance. It improves Car+ turn updates after intersections, virtual display selection, and audio stutter diagnostics. The AlienRider M2PRO video workaround still needs an in-vehicle test. This guide covers the current source tree. Check the [release history](https://github.com/fw867/hypercar/releases) for features in a particular APK.

## Before you start

**Performance varies by phone and head unit.** Hardware codecs, background limits, Bluetooth, Wi-Fi, and audio policies affect projection. Pair while parked and check video, touch, and sound separately.

**Check your phone’s streaming assessment** under **Streaming assessment and connection guide** on Home. HyperCar compares the selected source and hardware codecs with the head unit’s resolution and frame-rate limits. It checks the target head unit first, then the last one connected successfully if no target is set. **Awaiting assessment** means capability data is missing. Confirm actual performance in the vehicle.

**Attach a complete, redacted log when reporting a problem.** Export a TXT file from **Diagnostics** immediately after the problem occurs and follow the [reporting instructions](#documentation-and-feedback). Issues that cannot be diagnosed without a complete log may be closed. Owners also share Chinese-language tutorials on Douyin.

## Features

- The **HyperCar interface** has an interactive map, music card, and Dock. The phone app and the projected interface both use Liquid Glass. Choose light, dark, or the system theme on the phone. The projected interface has its own colors and wallpaper and can follow the vehicle’s day/night mode.
- **Yadea instrument cluster projection** supports hotspot scanning, Wi-Fi Direct, and manual IP entry. Use the navigation preview on your phone to control the map. [Yadea setup](#yadea-instrument-cluster-projection)
- **Maps and navigation** support Amap, Baidu Maps, and Google Maps. Choose an installed app under **Settings → Navigation → Default map** on the head unit. The card and full-screen views share the same map task. Compatible vehicles can also show [cluster maps or HUD directions](#cluster-maps-and-hud).
- **Music controls** include play, pause, track changes, favorites where supported, and autoplay on connection. When the head unit subscribes to iAP2 media updates and requests progress, HyperCar updates playback progress every second during playback.
- **Music card projection** lets you continue using an app when you return Home. Select apps under **Settings → Projection apps** on the phone. Open an app from **More apps** on the head unit to start playback. Use the expand button in the card header to return to the larger window. Closing a projected music player restores the music card and lets playback continue.
- **Audio and calls** support automatic selection, PCM, or preferred AAC, with an optional separate navigation channel. Compatible receivers can play a built-in ringtone and use the vehicle’s speakers and microphone for calls. [Calls and voice](#calls-and-voice)
- **Auto-connect and diagnostics** include target selection, enhanced discovery, standby notifications, and reconnection. Pause or resume standby listening from the ongoing notification. Connecting manually also resumes listening. Diagnostics show connection stages and streaming parameters and can export logs.

## Head unit profiles

Choose a profile and target device under **Settings → My head unit**. The 16 built-in profiles work offline. You can also update remote profiles in the app. The models below are reference platforms. Check the [validation results](docs/VALIDATION.md) for tested combinations.

| Profile | Head unit | Connection behavior |
| --- | --- | --- |
| **BMW** | ID7–ID8.5 (MGU-86 / MGU-55) | The head unit initiates wireless CarPlay and uses the MGU Bluetooth-to-Wi-Fi handoff. |
| **BMW ID9** | IDC23 / ID9 | Supports IPv6. Activates the session once the main screen and HID are ready. |
| **BMW ID6** | NBT Evo | Activates the session once audio and the main screen are ready. Can attempt one outbound connection if the paired target advertises iAP2. |
| **Volkswagen** | VW4131 / VW4211, including reference units from the ID.7 and 2025 Passat | Keeps Bluetooth and head unit Wi-Fi active while waiting for the current CarPlay invitation. |
| **Audi MIB3** | MMI 6318 / 9310 / 3315 | Supports mDNS discovery and late-arriving `0x4301` endpoints. |
| **Audi HCP3** | A5L / E3 1.2 | Awaiting vehicle verification. By default, skips EA session requests and keeps Bluetooth audio after RFCOMM connects. Includes three test modes. |
| **Mercedes-Benz** | MBUX (MB_D-PP / MB_E-P) | Keeps Bluetooth active and negotiates video and audio from the head unit's declared capabilities. |
| **Citroën (generic)** | Based on the Versailles C5 X (Marelli) | Keeps Bluetooth active while waiting for the head unit to initiate CarPlay. |
| **Citroën Visteon** | Crony 1.2 (`CITROEN_CAR`) | Waits for the head unit to initiate Bluetooth. On iAP2 v1, MFi authentication precedes identification. |
| **Toyota** | Wildlander (Hangsheng T1-5500) | Waits for the head unit to send the current CarPlay endpoint or connection invitation. |
| **Lincoln (generic)** | Based on the Nautilus with Yanfeng Visteon SYNC4 | The head unit initiates the Bluetooth connection and supplies the current CarPlay endpoint or invitation. |
| **Honda (generic)** | Alpine HFT1 (8A250-30A) | Follow the head unit’s pairing prompts. In-vehicle compatibility still needs confirmation. |
| **Cadillac (generic)** | 2024 CT4 (GM / Cinemo) | Keeps Bluetooth calling and media connected. The phone initiates iAP2. Start the connection in HyperCar before adding a device on the head unit. |
| **Generic (0.27)** | Receivers without a dedicated profile | Uses mDNS first and tries port 7000 if discovery finds no endpoint. |
| **Wireless CarPlay Box** | Wireless adapters | Select this profile under General and pair with the adapter. Uses H.264 and real-time audio for adapters with black screens or unresponsive touch. [Vehicle testing pending](https://github.com/fw867/hypercar/issues/340) |
| **Generic motorcycle** | AlienRider M2PRO | Uses H.264 and sends no audio to the head unit. CarWith prefers native Bluetooth headset audio and supports local headset replay. The development build can open a video connection early on a verified M2PRO and waits for a keyframe request before sending video. [Test status](https://github.com/fw867/hypercar/issues/320) |
| **WinPlay** | WinPlay and DiPlay | Negotiates video, touch, and secondary screens from the receiver's capabilities. |

Choose by hardware platform. Use **BMW ID9** for IDC23 and **BMW ID6** for NBT Evo. For an unknown head unit, start with **Generic (0.27)**. [Profile details](docs/HEADUNIT-PROFILES.md) · [Validation results](docs/VALIDATION.md)

## Phone requirements and projection sources

- An **arm64-v8a** phone running **Android 12 or later**.
- For CarPlay, a head unit that supports wireless Apple CarPlay. Keep Bluetooth and Wi-Fi enabled on the phone.
- Choose a source under **Settings → Display and sound → Projection source**. CarWith and Car+ share an entry that shows the service available on your phone. For Yadea, follow the [separate setup instructions](#yadea-instrument-cluster-projection).

| Projection source | Requirements | Setup and behavior |
| --- | --- | --- |
| **HyperCar interface** | Install and start Shizuku, then authorize HyperCar. Install the map and music apps you want to use. | On the head unit, choose the default map and music apps, autoplay, day/night theme, and wallpaper. Music artwork and controls require notification access. |
| **Xiaomi CarWith** | A compatible Xiaomi phone with system CarWith (`com.miui.carlink`) enabled and the CarLife+ plug-in installed. | The CarWith interface adapts to the head unit display. Basic projection works without Shizuku. Android may prompt on first Wi-Fi join or when entering Bluetooth discoverable mode. |
| **OPPO / realme Car+** | A phone with a compatible built-in Car+ service enabled. | Select Car+ and start the connection. HyperCar opens the system car interface. Basic projection works without Shizuku. |
| **System CarLife+** | A phone with built-in wireless CarLife+ that can connect. | Open the phone's car connectivity settings, start a wireless CarLife+ connection, and leave it waiting. Basic projection works without Shizuku and uses the phone microphone by default. |

On Xiaomi, download the CarLife+ plug-in under **Settings → More connectivity options → CarWith → CarLife connection**. Some automatic Wi-Fi joins and Bluetooth reconnection features need Shizuku or system permissions. Menus for system CarLife+ vary by phone. [System CarLife+ setup](docs/SYSTEM-CARLIFE-SOURCE.md#使用)

**Shizuku is required** for the HyperCar interface, capturing Amap for the instrument cluster from a phone’s car interface, and experimental vehicle calls. Start Shizuku, authorize HyperCar under **Authorized applications**, and check the status under **Settings → Permissions and background**.

## First CarPlay connection

1. Install HyperCar, enable Bluetooth and Wi-Fi, and grant the permissions requested on Home. Android 12 and 12L also require location permission and location services. Choose a projection source and check the model under **Settings → My head unit → Head unit profile**. For the HyperCar interface, complete first-time setup in your map and music apps on the phone. [Download APK](https://github.com/fw867/hypercar/releases/latest)
2. If the phone and head unit were previously paired and you need to pair them again, forget the car in the phone's Bluetooth settings and remove the phone from **Mobile devices** on the head unit. Skip this step for a first pairing.
3. **Before pairing, tap Start connection on Home or enable Auto-connect when entering the car.** Then open **Connect new device** on the head unit and select your phone. The head unit checks for Apple CarPlay support. Follow the pairing, permission, and Wi-Fi prompts on both devices. For model-specific steps, open **Streaming assessment and connection guide → Show first-time connection steps** on Home.
4. If the head unit cannot find the phone, tap **Make Bluetooth discoverable for 30 seconds** on Home if available, then confirm the system prompt. You can also leave **Settings → Bluetooth** open on the phone and search again from the head unit. Once connected, check the picture, touch, and sound.

On later trips, enable **Auto-connect when entering the car** or tap **Start connection** **before unlocking the vehicle**. Auto-connect requires the **Display over other apps** permission. On Android 13 and later, you can also grant **Enhanced discovery** for the target head unit.

When connected locally to a head unit hotspot without internet access, HyperCar binds its connection to the vehicle's network. Other apps use the system's default network. Wi-Fi authorization and mobile data availability depend on Android settings.

## Yadea instrument cluster projection

1. Under **Settings → My head unit → Head unit profile → Electric vehicles**, open **Yadea instrument cluster**, select the cluster as the projection target, and choose hotspot scan, Wi-Fi Direct scan, or manual IP. Manual IP defaults to `192.168.7.1`. Connect the phone to the cluster's network first and change the address if needed.
2. Under **Display and sound → Projection source**, choose the HyperCar interface, CarWith, Car+, or CarLife+. Return to Home and tap **Start connection**. The HyperCar interface requires Shizuku. In hotspot mode, scan for a `YD…ICM` hotspot or select a paired Bluetooth device to derive the hotspot from its MAC address. In Wi-Fi Direct mode, enable projection Wi-Fi Direct on the cluster first, then select it from the scan results.
3. For CarLife+, follow the Home prompt to open the phone's car connectivity page, start the wireless CarLife+ connection, and return to HyperCar. When the picture appears in **Phone navigation preview**, tap or drag on it directly. Stop projection from Home or the foreground notification.

In manual IP mode, you can ping the cluster from its settings. If the cluster does not respond or Android prevents the app from sending a ping, HyperCar still attempts to reach the projection service on `TCP 8888` and reports the two results separately.

Hotspot scan derives the password from the SSID and BSSID. The paired Bluetooth option derives the hotspot from the device MAC address. The cluster uses `192.168.7.1` in hotspot mode. Both scan modes show all results by default. In the Yadea settings, you can filter the list to names starting with `YD` and ending with `ICM`.

For vehicle Bluetooth audio, pair with the vehicle in Android Bluetooth settings, enable media audio, and choose the output under **Media audio** in the Yadea settings. The phone and cluster negotiate resolution and frame rate. Home shows the cluster settings, the requested source size, and the actual source size. After ending the Yadea session, choose the CarPlay head unit as the target to return to your previous projection source, profile, and auto-connect settings.

Test Wi-Fi Direct, phone preview touch, vehicle Bluetooth audio, and projection with the phone screen off on your specific cluster and phone. For troubleshooting, export a log from **Diagnostics** or use ADB to view `YadeaP2p`, `YadeaNetwork`, and `YadeaTouch` logs. [Build and device testing](docs/BUILD.md#雅迪仪表投屏)

| Cluster size | Recommended connection method | Recommended minimum cluster firmware |
| --- | --- | --- |
| 5-inch | Hotspot scan | 1.44 |
| 6-inch | Hotspot scan | 1.28 |
| 7-inch | Try Wi-Fi Direct scan first, then hotspot scan | 1.94 |

## Settings

| Section | What you can configure |
| --- | --- |
| **My head unit** | CarPlay auto-connect, head unit profile, and target device. Find Yadea under the electric vehicle category in head unit profiles. |
| **Display and sound** | Projection source, instrument cluster map, display settings, audio format, calls, ringtone, and screen resource management. |
| **Projection apps** | Apps available through **More apps** in the HyperCar interface. |
| **Appearance** | App language and Liquid Glass Light, Dark, or system theme. Choose the head unit theme separately. |
| **Permissions and background** | System permissions, notification access, background operation, and Shizuku authorization. |
| **Advanced settings** | Manual Bluetooth address and clearing pairing identities. |

**Diagnostics** shows session details and exports logs. Set maps, music, day/night themes, and wallpaper in the settings of the HyperCar interface on the head unit.

### Display and sound

- **Video format and frame rate** are configurable. HyperCar prefers HEVC when the phone supports hardware encoding and the receiver accepts it for the session. Otherwise it uses H.264. Some profiles require H.264.
- **Dynamic frame rate** follows changes on screen. When the interface or map is still, HyperCar reduces redundant rendering and encoding while repeating occasional frames. Dragging a map, playing animations, or updating navigation can raise the frame rate. The full-screen map prioritizes new frames after touch input. [One full-screen map test](docs/MAP-PROVIDERS.md) measured about 12 fps at rest and 60 fps while dragging. Results depend on content, phone performance, and the negotiated frame rate.
- **Encoder fallback** applies when the phone cannot encode in real time. HyperCar starts with the head unit’s resolution or the configured fallback (default **1920 × 1080**). It can lower the target frame rate or scale down the canvas before trying software encoding. A lower frame rate only at rest is usually no reason to reduce resolution.
- **CarWith passthrough** preserves the source stream when its canvas, crop, and codec match the receiver. The requested frame rate can differ from the source output. For example, if you select 30 fps and CarWith sends 60 fps, HyperCar keeps the stream running without restarting the source or transcoding solely to cap the frame rate. It still scales, crops, or converts codecs when needed.
- **Source sizing** for CarWith depends on the head unit’s canvas and the phone’s hardware, with a maximum of 2,560 pixels on the longest edge. CarWith and system CarLife+ use the actual output dimensions to map touch coordinates.
- **Separate navigation audio channel.** Off by default. Navigation prompts mix into the media channel and temporarily lower music volume. If the head unit supports a separate channel, enable it under **Display and sound** and reconnect. If music goes silent after enabling it, turn it off and reconnect.

### Auto-connect and vehicle integration

- **Connection and reconnection** prioritize the current invitation or iAP2 endpoint. Once HyperCar receives the current hotspot details and binds to that network, it can try a verified mDNS endpoint on the same network once if neither arrives within five seconds. With auto-connect enabled, manual disconnection pauses it for 10 minutes. Tap **Start connection** to resume immediately.
- **Screen resource management.** Supported profiles can open or release the video channel based on the state of the head unit's main screen while keeping audio and controls active.

### Cluster maps and HUD

| What you want to see | Requirements and setup |
|---|---|
| **Amap on the cluster** | The receiver must offer a CarPlay map display. The map fills the declared viewing area. Turn prompts and ETA stay in the safe area. Select Amap when using the HyperCar interface. |
| **Cluster maps from CarWith, Car+, or system CarLife+** | Disconnect, start Shizuku, and authorize HyperCar. Enable **Instrument cluster map** under **Settings → Display and sound → Projection source**, then reconnect. The switch defaults to on for CarWith and Car+ and off for system CarLife+. System CarLife+ needs a separate Amap window. |
| **Turn instructions on the HUD or cluster** | The head unit must subscribe to navigation data. The source must supply the current maneuver, remaining trip distance, and ETA. Turn guidance and the full map can work independently. |

If HyperCar cannot verify the Amap window, it skips capture to avoid using the phone’s main display. BMW ID8.5 owners have reported both cluster maps and HUD directions in the vehicle. DiPlay has been tested with a secondary display and turn data subscriptions. Car+ updates at intersections and system CarLife+ display support still need testing on individual phones. [Navigation and cluster details](docs/NAVIGATION.md)

### Calls and voice

- **Cellular call alerts and ringing** require phone state permission. **Display and sound → Car ringtone** is on by default. Compatible head units can play the built-in ringtone even when the phone is silent or vibrating. Changes take effect on the next connection.
- **Cellular calls** require Shizuku authorization, phone support, and two-way audio on the receiver. For the HyperCar interface or system CarLife+, enable the experimental calls switch under the selected source and reconnect.
- **WeChat voice calls (experimental)** are available in the HyperCar interface. Notification access allows the incoming call dialog to display the caller’s name when available. On Android 17 or later, enable **Calls in the HyperCar interface (experimental)** to try two-way audio. Answer, decline, and steering wheel phone controls depend on the actions exposed by WeChat and system permissions. Lock-screen behavior still needs testing.
- **Voice assistants** prefer a dedicated microphone channel. Compatible receivers can also carry microphone input and replies on one audio stream. [Input and voice](docs/INPUT-AND-VOICE.md) · [Calls and audio](docs/AUDIO.md)

## Interface examples

These examples show the HyperCar interface. Styling varies by version. A placeholder hides real locations, place names, and routes on the home map.

![HyperCar interface home screen](docs/images/carui-home-redacted.png)

<details>
<summary>More interface examples</summary>

![Navigation and music settings](docs/images/carui-settings.png)

![Head unit theme and wallpaper](docs/images/carui-settings-theme.png)

![More apps](docs/images/carui-apps.png)

</details>

## Build and development

Kotlin and Compose handle the interface, Bluetooth, network, and session management. Shizuku provides the virtual display, touch injection, and system playback capture used by the HyperCar interface. Rust handles AirPlay control and audio/video transport. Android `MediaCodec` handles hardware encoding and decoding on the phone.

You need JDK 17, Android SDK 35, NDK r27c, Rust, and cargo-ndk. On Windows, use the repository script to build a debug APK.

```powershell
pwsh -File tools\build-local.ps1

# For Kotlin or resource changes, when the required native libraries already exist
pwsh -File tools\build-local.ps1 -SkipRust
```

See the build guide for signing, versioning, testing, and installation. For CarWith's CarLife channel, authentication, and encryption, see the CarWith projection guide. [Build guide](docs/BUILD.md) · [CarWith projection guide](docs/CARWITH-SOURCE.md)

| Directory | Contents |
| --- | --- |
| `app/` | Android interface, sessions, Bluetooth, networking, and the HyperCar interface |
| `rust-core/` | AirPlay control and media transport |
| `profiles/` | Remote head unit profiles |
| `tools/` | Build and diagnostic tools |
| `docs/` | Setup, protocol, compatibility, and validation notes |

## Documentation and feedback

Start with the documentation index. For connection problems, use the connection diagnostics guide. Check the validation results for the combinations tested. [Documentation index](docs/README.md) · [Connection diagnostics](docs/HANDSHAKE-DIAGNOSTICS.md) · [Validation results](docs/VALIDATION.md) · [References](docs/REFERENCE-REVIEW.md)

[Report an issue](https://github.com/fw867/hypercar/issues) with the app version, phone model and OS version, head unit model and profile, projection source, first connection or reconnection, steps to reproduce, and time of the incident. Attach the complete TXT log exported from **Diagnostics**. Remove device identifiers, Wi-Fi details, routes, and authentication data before sharing.

HyperCar is an open-source protocol research and interoperability project licensed under the GPL-3.0. It is unaffiliated with Apple, vehicle manufacturers, or map and music providers. CarPlay, AirPlay, and other trademarks belong to their respective owners. [GPL-3.0 license](LICENSE)
