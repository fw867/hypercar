# HyperCar

[简体中文](README.md) · **English**

HyperCar connects an Android phone to a wireless CarPlay head unit or a Yadea instrument cluster. It sends maps, audio, and app screens to the vehicle and relays touch input. Wireless CarPlay supports three projection sources: the **HyperCar interface**, **Xiaomi CarWith**, and **system CarLife+**. All three sources can also project navigation to a Yadea cluster, with touch controls in the phone preview.

[Download APK](https://github.com/fw867/hypercar/releases/latest) · [Wiki guide (Chinese)](https://github.com/fw867/hypercar/wiki) · [User and developer docs (Chinese)](docs/README.md) · [Validation results](docs/VALIDATION.md) · [Report an issue](https://github.com/fw867/hypercar/issues)

## Before you start

**Performance varies by phone.** Projection captures and transmits audio and video in real time while the app runs in the background. Some sources also require real-time transcoding. Chipsets, hardware codecs, and manufacturer changes to background operation, Bluetooth, Wi-Fi, and audio processing can affect connection stability, frame rate, and sound even when the head unit is the same.

**Check your phone's streaming assessment.** On Home, open **Streaming assessment and connection guide**. HyperCar compares the hardware codec capabilities reported by Android `MediaCodec` with the head unit's resolution and frame-rate limits for the selected projection source. Once the HyperCar interface starts streaming, it also considers the encoder configuration actually in use. It evaluates the target head unit first, or the last successfully connected head unit if no target is selected. When head unit data is missing, it shows **Awaiting assessment**. The results range from smooth playback to stuttering during interaction, severe stuttering, or failure to start. Confirm performance in the vehicle.

**Attach a log when reporting a problem.** Include the app version, head unit model and profile, projection source, steps to reproduce, and exact error. Export a TXT log from **Diagnostics** as soon as the problem occurs and attach it to the issue. Issues without a complete log may be closed if the problem cannot be diagnosed. Chinese-language videos from owners may also be available on Douyin. [GitHub Issues](https://github.com/fw867/hypercar/issues)

## Features

- **Three projection sources.** The HyperCar interface provides maps, a music card, and a Dock. CarWith projects Xiaomi's interface. System CarLife+ uses the phone's built-in wireless CarLife+ connection. [System CarLife+ setup and validation](docs/SYSTEM-CARLIFE-SOURCE.md)
- **Yadea instrument cluster projection.** Discover a cluster through Wi-Fi Direct or connect by IP. [Yadea setup](#yadea-instrument-cluster-projection)
- **Maps and navigation.** The HyperCar interface supports installed copies of Amap, Baidu Maps, and Google Maps. Select a default under **Settings → Navigation → Default map** on the head unit. Drag the map card directly or open the map full-screen from the Dock. Both views use the same map task, which stays running across brief disconnects. Structured Amap data can supply turn prompts on the map card.
- **Music controls.** Play, pause, skip tracks, and add favorites if the player allows it. Choose a default music app, start playback on connection, or open the player. After the head unit subscribes to iAP2 media updates and requests progress, progress updates once per second during playback. Seeking while paused and changing tracks trigger immediate updates. Progress-only updates reuse the current artwork.
- **Audio.** Choose **Automatic**, **PCM**, or **Prefer AAC**. Navigation prompts mix with music by default, with an option to use a separate channel. AAC and buffered audio are negotiated according to head unit capabilities.
- **Automatic connection and wake-up.** Select a target head unit, enable enhanced discovery, use standby notifications and the Home auto-connect switch, and recover from disconnects with bounded retries.
- **Appearance and diagnostics.** The phone app supports dark, HyperOS-style light, and system themes. Diagnostics show connection stages and streaming parameters and can export logs.

## Head unit profiles

Choose a profile and target device under **Settings → My head unit**. Built-in profiles work offline. The app can also fetch remote profile updates to adjust compatibility settings. New native features require an app update.

| Profile | Head unit | Connection behavior |
| --- | --- | --- |
| **BMW** | ID7–ID8.5 (MGU-86 / MGU-55) | The head unit initiates wireless CarPlay and uses the MGU Bluetooth-to-Wi-Fi handoff. |
| **BMW ID9** | IDC23 / ID9 | Supports IPv6. Activates the session once the main screen and HID are ready. |
| **BMW ID6** | NBT Evo | Activates the session once audio and the main screen are ready. Can attempt one outbound connection if the paired target advertises iAP2. |
| **Volkswagen** | VW4131 / VW4211, including reference units from the ID.7 and 2025 Passat | Keeps Bluetooth and head unit Wi-Fi active while waiting for the current CarPlay invitation. |
| **Audi MIB3** | MMI 6318 / 9310 / 3315 | Supports mDNS discovery and late-arriving `0x4301` endpoints. |
| **Mercedes-Benz** | MBUX (MB_D-PP / MB_E-P) | Keeps Bluetooth active and negotiates video and audio from the head unit's declared capabilities. |
| **Citroën (generic)** | Based on the Versailles C5 X (Marelli) | Keeps Bluetooth active while waiting for the head unit to initiate CarPlay. |
| **Toyota** | Wildlander (Hangsheng T1-5500) | Waits for the head unit to send the current CarPlay endpoint or connection invitation. |
| **Lincoln (generic)** | Based on the Nautilus with Yanfeng Visteon SYNC4 | The head unit initiates the Bluetooth connection and supplies the current CarPlay endpoint or invitation. |
| **Generic (0.27)** | Receivers without a dedicated profile | Uses mDNS first and tries port 7000 if discovery finds no endpoint. |
| **Generic motorcycle** | AlienRider M2PRO | Used to validate connection and the main screen. The dedicated M2PRO path currently has no audio transport. |
| **WinPlay** | WinPlay and DiPlay | Negotiates video, touch, and secondary screens from the receiver's capabilities. |

Choose by hardware platform. Use **BMW ID9** for IDC23 and **BMW ID6** for NBT Evo. For an unknown head unit, start with **Generic (0.27)**. [Profile details](docs/HEADUNIT-PROFILES.md) · [Validation results](docs/VALIDATION.md)

## Phone requirements and projection sources

- An **arm64-v8a** phone running **Android 12 or later**.
- For CarPlay, a head unit that supports wireless Apple CarPlay. Keep Bluetooth and Wi-Fi enabled on the phone.
- Grant the permissions requested on Home. Background operation, joining Wi-Fi without a prompt, and system audio capture depend on the Android build and app restrictions.

| Projection source | Requirements | Setup and behavior |
| --- | --- | --- |
| **HyperCar interface** | Install and start Shizuku, then authorize HyperCar. Install the map and music apps you want to use. | On the head unit, choose the default map and music apps, autoplay, day/night theme, and wallpaper. Music artwork and controls require notification access. |
| **Xiaomi CarWith** | A compatible Xiaomi phone with system CarWith (`com.miui.carlink`) enabled and the CarLife+ plug-in installed. | The CarWith interface adapts to the head unit display. Basic projection works without Shizuku. Android may prompt on first Wi-Fi join or when entering Bluetooth discoverable mode. |
| **System CarLife+** | A phone with built-in wireless CarLife+ that can connect. | Open the phone's car connectivity settings, start a wireless CarLife+ connection, and leave it waiting. Basic projection works without Shizuku and uses the phone microphone by default. |

On Xiaomi, download the CarLife+ plug-in under **Settings → More connectivity options → CarWith → CarLife connection**. Some automatic Wi-Fi joins and Bluetooth reconnection features need Shizuku or system permissions. Menus for system CarLife+ vary by phone. [System CarLife+ setup](docs/SYSTEM-CARLIFE-SOURCE.md#使用)

## First CarPlay connection

1. Install HyperCar, enable Bluetooth and Wi-Fi, and grant the permissions requested on Home. Android 12 and 12L also require location permission and location services. Choose a projection source and check the model under **Settings → My head unit → Head unit profile**. For the HyperCar interface, complete first-time setup in your map and music apps on the phone. [Download APK](https://github.com/fw867/hypercar/releases/latest)
2. If the phone and head unit were previously paired and you need to pair them again, forget the car in the phone's Bluetooth settings and remove the phone from **Mobile devices** on the head unit. Skip this step for a first pairing.
3. **Before pairing, tap Start connection on Home or enable Auto-connect when entering the car.** Then open **Connect new device** on the head unit and select your phone. The head unit checks for Apple CarPlay support. Follow the pairing, permission, and Wi-Fi prompts on both devices. For model-specific steps, open **Streaming assessment and connection guide → Show first-time connection steps** on Home.
4. If the head unit cannot find the phone, tap **Make Bluetooth discoverable for 30 seconds** on Home if available, then confirm the system prompt. You can also leave **Settings → Bluetooth** open on the phone and search again from the head unit. Once connected, check the picture, touch, and sound.

On later trips, enable **Auto-connect when entering the car** or tap **Start connection** **before unlocking the vehicle**. Auto-connect requires the **Display over other apps** permission. On Android 13 and later, you can also grant **Enhanced discovery** for the target head unit.

When connected locally to a head unit hotspot without internet access, HyperCar binds its connection to the vehicle's network. Other apps use the system's default network. Wi-Fi authorization and mobile data availability depend on Android settings.

## Yadea instrument cluster projection

1. Under **Settings → My head unit → Head unit profile → Electric vehicles**, open **Yadea instrument cluster**, select the cluster as the projection target, and choose hotspot scan, Wi-Fi Direct scan, or manual IP. Manual IP defaults to `192.168.7.1`. Connect the phone to the cluster's network first and change the address if needed.
2. Under **Display and sound → Projection source**, choose the HyperCar interface, CarWith, or CarLife+. Return to Home and tap **Start connection**. The HyperCar interface requires Shizuku. In hotspot mode, scan for a `YD…ICM` hotspot or select a paired Bluetooth device to derive the hotspot from its MAC address. In Wi-Fi Direct mode, enable projection Wi-Fi Direct on the cluster first, then select it from the scan results.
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
| **Display and sound** | Projection source, CarWith shortcut, display parameters, audio format, and screen resource management. |
| **Appearance** | Dark, light, or system theme for the phone app. Set the head unit theme from its own interface. |
| **Permissions and background** | System permissions, notification access, background operation, and Shizuku authorization. |
| **Advanced settings** | Manual Bluetooth address and clearing pairing identities. |

**Diagnostics** shows session details and exports logs. Set maps, music, day/night themes, and wallpaper in the settings of the HyperCar interface on the head unit.

### Display and sound

- **Video format and frame rate.** HyperCar prefers HEVC when the phone supports hardware encoding and the head unit accepts it for the session. Otherwise it uses H.264. The actual frame rate depends on the head unit limit, encoder performance, and how often the content changes.
- **HyperCar interface fallback.** Encoding starts with the head unit's reported resolution, or the fallback resolution in settings when unavailable (default **1920 × 1080**). If the phone cannot keep up, the app tries a lower frame rate or a proportionally smaller canvas. It tries supported hardware encoding options before software encoding.
- **CarWith and CarLife+ transcoding.** Scaling, frame-rate limits, and codec conversion depend on source output and head unit requirements. CarWith also selects the source dimensions and frame rate using the head unit canvas and phone hardware capabilities, with a maximum of **2,560 pixels** on the longest edge. Compatible streams pass through, and touch coordinates are mapped using the source's actual size.
- **Separate navigation audio channel.** Off by default. Navigation prompts mix into the media channel and temporarily lower music volume. If the head unit supports a separate channel, enable it under **Display and sound** and reconnect. If music goes silent after enabling it, turn it off and reconnect.

### Auto-connect and vehicle integration

- **Connection and reconnection.** The head unit profile determines the connection sequence. BMW and other profiles that require receiver activation wait for the invitation or iAP2 endpoint for that session. With auto-connect enabled, manually disconnecting pauses it for 10 minutes. Tap **Start connection** to resume immediately.
- **Screen resource management.** Supported profiles can open or release the video channel based on the state of the head unit's main screen while keeping audio and controls active.
- **Instrument cluster maps and HUD.** Cluster maps require a secondary display from the head unit, and HUD guidance requires a turn-data subscription. The HyperCar interface has displayed Amap on the cluster and sent HUD guidance on BMW ID8.5 in vehicle tests. Some sessions still stop at **Enable Apple CarPlay navigation**. DiPlay has been tested with a secondary display and turn-data subscription. CarWith and compatible system CarLife+ sources can send structured turn data. Display on the vehicle depends on the head unit and navigation source. Google Maps has been tested in both card and full-screen views on a phone secondary display. In-vehicle guidance and prompts still need testing. [Navigation, cluster maps, and HUD](docs/NAVIGATION.md)
- **Steering wheel buttons, voice, and calls.** Routing depends on the head unit and projection source. The incoming-call dialog in the HyperCar interface requires the **Phone state** permission. Answering, hanging up, and using the vehicle microphone and speakers also depend on system permissions and negotiation with the head unit. [Input and voice](docs/INPUT-AND-VOICE.md) · [Calls and audio](docs/AUDIO.md)

## Interface examples

These screenshots show the HyperCar interface. The home map area uses a placeholder with no real locations, place names, or routes. The other interface elements are from the original screenshots.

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

When reporting a problem, include the app version, head unit model and profile, projection source, whether it happened during first pairing or reconnection, what you observed, and the relevant logs. Remove device identifiers, Wi-Fi details, routes, and authentication data before sharing.

HyperCar is an open-source protocol research and interoperability project licensed under the GPL-3.0. It is unaffiliated with Apple, vehicle manufacturers, or map and music providers. CarPlay, AirPlay, and other trademarks belong to their respective owners. [GPL-3.0 license](LICENSE)
