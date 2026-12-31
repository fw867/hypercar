# HyperCar

[简体中文](README.md) · **English**

HyperCar brings maps, music, and apps from an Android phone to a [wireless CarPlay head unit](#first-carplay-connection), a [browser on your local network](#browser-projection), or a [Yadea instrument cluster](#yadea-instrument-cluster-projection). On CarPlay and Yadea you can use the HyperCar interface or project Xiaomi CarWith, OPPO or realme Car+, or system CarLife+. Browser projection uses the HyperCar interface.

[Website](https://hypercar.cc/) · [Download APK](https://github.com/fw867/hypercar/releases/latest) · [Wiki guide (Chinese)](https://github.com/fw867/hypercar/wiki) · [Report an issue](https://github.com/fw867/hypercar/issues)

![HyperCar home screen with the app dock on the left, map in the center and music controls on the right](docs/images/carui-home-redacted.png)

HyperCar home screen · Map replaced for privacy · [More screenshots](#interface-examples) · [Theme authoring guide (Chinese)](themes/README.md)

[Open the online theme editor](https://hypercar.cc/editor.html?lang=en) · [Download the theme editor for Windows](https://github.com/fw867/hypercar/raw/refs/heads/main/tools/HyperCar-Theme-Studio.exe)

[Choose a source](#phone-requirements-and-projection-sources) · [Head unit profiles](#head-unit-profiles) · [Display and sound](#display-and-sound) · [Cluster maps and HUD](#cluster-maps-and-hud) · [Calls and voice](#calls-and-voice)

## Before you start

**Performance varies by phone and head unit.** Hardware codecs, background limits, Bluetooth, Wi-Fi, and audio policies affect projection. Pair while parked and check video, touch, and sound separately.

**Check your phone’s streaming assessment** under **Streaming assessment and connection guide** on Home. HyperCar compares the selected source and hardware codecs with the head unit’s resolution and frame-rate limits. It checks the target head unit first, then the last one connected successfully if no target is set. **Awaiting assessment** means capability data is missing. Confirm actual performance in the vehicle.

**Submit regular logs through [GitHub Issues](https://github.com/fw867/hypercar/issues). We do not reply to emails.** Export a complete TXT log from **Diagnostics** immediately after the problem occurs and follow the [reporting instructions](#documentation-and-feedback) to redact it. Issues that cannot be diagnosed without a complete log may be closed. Owners also share Chinese-language tutorials on Douyin.

## Features

- **Theme store** (v0.1.0.730 and later) lets you browse landscape and portrait themes under Settings → Car UI on your phone. Preview day and night colors and share themes by QR code, link, or file. Select a downloaded theme to apply it on the next connection.
- The **HyperCar interface** has an interactive map, music card, and Dock. When the two cards are side by side, drag the divider to resize them or double-tap it to restore the default layout. The phone app and the projected interface both use Liquid Glass. Choose light, dark, or the system theme on the phone. The projected interface has its own colors and wallpaper and can follow the vehicle’s day/night mode.
- **[Browser projection](#browser-projection)** lets you use the map, listen to audio, and control the interface from a browser on your local network. Connect with the eight-digit PIN on your phone.
- **Yadea instrument cluster projection** supports hotspot scanning, Wi-Fi Direct, and manual IP entry. Use the navigation preview on your phone to control the map. [Yadea setup](#yadea-instrument-cluster-projection)
- **Maps and navigation** support Amap, Baidu Maps, and Google Maps. Choose an installed app under **Settings → Navigation → Default map** on the head unit. The card and full-screen views share the same map task. Compatible vehicles can also show [cluster maps or HUD directions](#cluster-maps-and-hud).
- **Music controls** include play, pause, track changes, favorites where supported, and autoplay on connection. When the head unit subscribes to iAP2 media updates and requests progress, HyperCar updates playback progress every second during playback.
- **Synced lyrics** require notification access. Tap the center of the album art to view them. Tap again to return to track details. The card shows up to five lines and highlights the current one. Support varies by track and version of QQ Music, NetEase Cloud Music, Kugou Music, and Qishui Music. Opening lyrics in Qishui Music loads its official share page and may use mobile data. [Music card details](docs/CARUI-REDESIGN.md)
- **Music card projection** lets you continue using an app when you return Home. Select apps under **Settings → Car UI → Projection apps** on the phone. Open an app from **More apps** on the head unit to start playback. Use the expand button in the card header to return to the larger window. Closing a projected music player restores the music card and lets playback continue.
- **Audio and calls** support automatic selection, PCM, or preferred AAC, with an optional separate navigation channel. Compatible receivers can play a built-in ringtone and use the vehicle’s speakers and microphone for calls. [Calls and voice](#calls-and-voice)
- **Auto-connect and diagnostics** include target selection, enhanced discovery, standby notifications, and reconnection. Pause or resume standby listening from the ongoing notification. Connecting manually also resumes listening. Diagnostics show connection stages and streaming parameters and can export logs.

## Head unit profiles

Choose a profile and target device under **Settings → My head unit**. The 19 built-in profiles work offline. You can also update remote profiles in the app. The models below are reference platforms. Compatibility varies by head unit hardware and firmware version.

| Profile | Head unit | Connection behavior |
| --- | --- | --- |
| **BMW** | ID7–ID8.5 (MGU-86 / MGU-55) | The head unit initiates wireless CarPlay and uses the MGU Bluetooth-to-Wi-Fi handoff. |
| **BMW ID9** | IDC23 / ID9 | Supports IPv6. Activates the session once the main screen and HID are ready. |
| **BMW ID6** | NBT Evo | Activates the session once audio and the main screen are ready. Can attempt one outbound connection if the paired target advertises iAP2. |
| **Volkswagen** | VW4131 / VW4211, including reference units from the ID.7 and 2025 Passat | Keeps Bluetooth and head unit Wi-Fi active while waiting for the current CarPlay invitation. |
| **Audi MHI2Q** | MIB2 High Qualcomm with the luka-dev or kamgurgul patch | Experimental wireless CarPlay and cluster maps. The custom AMap UI supports left roller zoom and 15/30 FPS, capped by the receiver. |
| **Audi MIB3** | MMI 6318 / 9310 / 3315 | Supports mDNS discovery and late-arriving `0x4301` endpoints. |
| **Audi HCP3** | A5L / E3 1.2, Porsche Macan Electric | A user reported a successful connection with a Galaxy S24+ and Macan Electric on 0.1.0.699. A5L verification is pending. By default, skips EA session requests and keeps Bluetooth audio after RFCOMM connects. Includes three test modes. |
| **Mercedes-Benz** | MBUX (MB_D-PP / MB_E-P) | Keeps Bluetooth active and negotiates video and audio from the head unit's declared capabilities. |
| **Citroën (generic)** | Based on the Versailles C5 X (Marelli) | Keeps Bluetooth active while waiting for the head unit to initiate CarPlay. |
| **Citroën Visteon** | Crony 1.2 (`CITROEN_CAR`) | Waits for the head unit to initiate Bluetooth. On iAP2 v1, MFi authentication precedes identification. |
| **Toyota** | Wildlander (Hangsheng T1-5500) | Waits for the head unit to send the current CarPlay endpoint or connection invitation. |
| **Lincoln (generic)** | Based on the Nautilus with Yanfeng Visteon SYNC4 | The head unit initiates the Bluetooth connection and supplies the current CarPlay endpoint or invitation. |
| **Honda (generic)** | Alpine HFT1 (8A250-30A) | Follow the head unit’s pairing prompts. In-vehicle compatibility still needs confirmation. |
| **Hyundai ccNC** | IONIQ 5 N (Mobis ccNC) | Experimental profile. Keeps Bluetooth calls and media connected. Requests main audio when playback starts and prefers supported AAC in automatic mode. |
| **Cadillac (generic)** | 2024 CT4 (GM / Cinemo) | Keeps Bluetooth calling and media connected. The phone initiates iAP2. Start the connection in HyperCar before adding a device on the head unit. |
| **Lantonda T113** | **First choice for aftermarket Linux head units**, including NFCK | Pair in Android Bluetooth settings first, then select the target device in HyperCar. Supports ColorOS Car+. |
| **Generic (0.27)** | Receivers without a dedicated profile | Uses mDNS first and tries port 7000 if discovery finds no endpoint. |
| **Wireless CarPlay Box** | Luxianxing SmartBox (Angle), masnuo CarPlayBox, Magic-Car-Link-1.00 (JYBOX-60) | Select this profile under General and pair with the adapter over Bluetooth. Uses H.264 and real-time audio. Compatibility varies by adapter and firmware. |
| **ZhiduoJing AIBox** | Fourth-generation wireless adapter | Select separately under General. Opens the video connection early and waits for screen ownership before sending video. Vehicle validation is pending. |
| **Generic motorcycle** | AlienRider M2PRO | **Tested and working.** Uses H.264 and keeps audio off the head unit. CarWith prefers native Bluetooth headset output and can fall back to local playback through the headset. |
| **WinPlay** | WinPlay and DiPlay | Negotiates video, touch, and secondary screens from the receiver's capabilities. |

Choose by hardware platform. Use **BMW ID9** for IDC23 and **BMW ID6** for NBT Evo. For aftermarket Linux head units, try **Lantonda T113** first. For other unidentified platforms, start with **Generic (0.27)**. [Profile details](docs/HEADUNIT-PROFILES.md)

## Phone requirements and projection sources

- An **arm64-v8a** phone running **Android 12 or later**.
- For CarPlay, a head unit that supports wireless Apple CarPlay. Keep Bluetooth and Wi-Fi enabled on the phone.
- Choose a source under **Settings → Display and sound → Projection source**. CarWith and Car+ share an entry that shows the service available on your phone. For Yadea, follow the [separate setup instructions](#yadea-instrument-cluster-projection).

| Projection source | Requirements | Setup and behavior |
| --- | --- | --- |
| **HyperCar interface** | Install and start Shizuku, then authorize HyperCar. Install the map and music apps you want to use. | On the head unit, choose the default map and music apps, autoplay, day/night theme, and wallpaper. Grant notification access for album art, track details, and playback controls. |
| **Xiaomi CarWith** | A compatible Xiaomi phone with system CarWith (`com.miui.carlink`) enabled and the CarLife+ plug-in installed. | The CarWith interface adapts to the head unit display. Basic projection works without Shizuku. Android may prompt on first Wi-Fi join or when entering Bluetooth discoverable mode. |
| **OPPO / realme Car+** | A phone with a compatible built-in Car+ service enabled. | Select Car+ and start the connection. HyperCar opens the system car interface. Basic projection works without Shizuku. |
| **System CarLife+** | A phone with built-in wireless CarLife+ that can connect. | Open the phone's car connectivity settings, start a wireless CarLife+ connection, and leave it waiting. Basic projection works without Shizuku and uses the phone microphone by default. |

On Xiaomi, download the CarLife+ plug-in under **Settings → More connectivity options → CarWith → CarLife connection**. Some automatic Wi-Fi joins and Bluetooth reconnection features need Shizuku or system permissions. Menus for system CarLife+ vary by phone. [System CarLife+ setup](docs/SYSTEM-CARLIFE-SOURCE.md#使用)

**Shizuku is required** for the HyperCar interface, browser projection, capturing Amap for the instrument cluster from a phone’s car interface, and experimental vehicle calls. Start Shizuku, authorize HyperCar under **Authorized applications**, and check the status under **Settings → Permissions and background**.

## First CarPlay connection

1. Install HyperCar, enable Bluetooth and Wi-Fi, and grant the permissions requested on Home. Android 12 and 12L also require location permission and location services. Choose a projection source and check the model under **Settings → My head unit → Head unit profile**. For the HyperCar interface, complete first-time setup in your map and music apps on the phone. [Download APK](https://github.com/fw867/hypercar/releases/latest)
2. If the phone and head unit were previously paired and you need to pair them again, forget the car in the phone's Bluetooth settings and remove the phone from **Mobile devices** on the head unit. Skip this step for a first pairing.
3. **Before pairing, tap Start connection on Home or enable Auto-connect when entering the car.** Then open **Connect new device** on the head unit and select your phone. The head unit checks for Apple CarPlay support. Follow the pairing, permission, and Wi-Fi prompts on both devices. For model-specific steps, open **Streaming assessment and connection guide → Show first-time connection steps** on Home.
4. If the head unit cannot find the phone, tap **Make Bluetooth discoverable for 30 seconds** on Home if available, then confirm the system prompt. You can also leave **Settings → Bluetooth** open on the phone and search again from the head unit. Once connected, check the picture, touch, and sound.

On later trips, enable **Auto-connect when entering the car** or tap **Start connection** **before unlocking the vehicle**. Auto-connect requires the **Display over other apps** permission. On Android 13 and later, you can also grant **Enhanced discovery** for the target head unit.

When the head unit hotspot has no internet access, HyperCar uses that network and other apps use the default network. If Android hides the Wi-Fi name, check **Precise location (optional)** under **Settings → Permissions and background** and turn on location services to help identify the hotspot.

### Hands-free connection for paired cars

Use your phone’s automation feature to open HyperCar and connect when you get in the car. This option is available for CarPlay only and is off by default.

1. Complete one successful connection first. In **Settings → My head unit**, enable **Auto-connect when entering the car**, allow **Display over other apps**, then enable **Auto-connect on app launch** just below it. The change takes effect **the next time you open the app**.
2. Create a phone automation that opens **HyperCar** when Bluetooth connects to your head unit. If the phone blocks the automation while locked, check whether it allows apps to open windows from the background.
3. Return to HyperCar’s **Home** tab before leaving the app. The next time the automation opens HyperCar or you tap its launcher icon, HyperCar will try to connect to the paired car without a Bluetooth discoverability prompt. First-time pairing and manual connections still support the prompt.

**Didn’t connect?** Returning from recent apps or reopening HyperCar while another tab is selected won’t trigger a connection. Manual disconnection pauses auto-connect for 10 minutes, and existing retry delays still apply. To connect immediately, tap **Start connection** on Home.

## Browser projection

Use a browser that supports H.264, Media Source Extensions, WebSocket, and Web Audio. The connected browser receives audio and can control the interface. Connect while parked, use a trusted device and local network, and keep the port off the public internet.

1. Start Shizuku, authorize HyperCar, and disconnect any active projection. In **Settings → My head unit → Head unit profile**, choose **Browser projection** below the desktop receiver entry. This pauses CarPlay standby listening and keeps your selected profile and pairings.
2. Connect the receiver to the phone’s hotspot or put both devices on a Wi-Fi network that allows them to reach each other. On Home, select the phone’s IPv4 address for that network and tap **Start projection**.
3. Open the HTTPS address shown on the phone. Compare the certificate’s SHA-256 fingerprint with the one on the phone. **Stop if you cannot verify it or the fingerprints differ.** Enter the eight-digit PIN using the on-screen keypad and connect. If audio is silent, tap the picture and check mute.
4. Tap **Stop projection** on the phone or in the notification. Choose **Return to CarPlay** to resume vehicle connections.

The service waits up to five minutes for the first connection and keeps the picture source alive for 30 seconds after a disconnect so you can refresh. When a new browser window takes over, the old one loses control. [Browser requirements and limits](docs/WEB-CAST.md)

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
| **My head unit** | Auto-connect, head unit profile, and target device. Browser projection and Yadea are available in the profile picker. |
| **Display and sound** | Projection source, instrument cluster map, display settings, audio format, calls, ringtone, and screen resource management. |
| **Car UI** | Appears only when the HyperCar interface is selected. Set the default map and music apps, music card content, projection apps, and voice assistant. Voice options include Phone mic, Wake XiaoDe with Amap installed, and Cloud AI. |
| **Appearance** | App language and Liquid Glass Light, Dark, or system theme. Choose the head unit theme separately. |
| **Permissions and background** | System permissions, notification access, background operation, and Shizuku authorization. |
| **Advanced settings** | Startup update checks, manual Bluetooth address, and clearing pairing identities. |

**Updates** are checked on startup by default, with one reminder per new version. Turn off automatic checks in **Settings → Advanced settings** or check manually in **About**. Choose **Download in background** or **Download in browser**. Track or cancel a background download from the notification or **About**. Interrupted downloads retry automatically and resume when the server supports it and the file matches. Disconnect projection before confirming installation of the verified APK.

**Diagnostics** shows session details and exports logs. Set maps, music, day/night themes, and wallpaper in the settings of the HyperCar interface on the head unit.

### Display and sound

- **Video format and frame rate** are configurable. HyperCar prefers HEVC when the phone supports hardware encoding and the receiver accepts it for the session. Otherwise it uses H.264. Some profiles require H.264.
- **Dynamic frame rate** follows changes on screen. When the interface or map is still, HyperCar reduces redundant rendering and encoding while repeating occasional frames. Dragging a map, playing animations, or updating navigation can raise the frame rate. The full-screen map prioritizes new frames after touch input. [One full-screen map test](docs/MAP-PROVIDERS.md) measured about 12 fps at rest and 60 fps while dragging. Results depend on content, phone performance, and the negotiated frame rate.
- **Encoder fallback** applies when the phone cannot encode in real time. HyperCar starts with the head unit’s resolution or the configured fallback (default **1920 × 1080**). It can lower the target frame rate or scale down the canvas before trying software encoding. A lower frame rate only at rest is usually no reason to reduce resolution.
- **CarWith passthrough** preserves the source stream when its canvas, crop, and codec match the receiver. The requested frame rate can differ from the source output. For example, if you select 30 fps and CarWith sends 60 fps, HyperCar keeps the stream running without restarting the source or transcoding solely to cap the frame rate. It still scales, crops, or converts codecs when needed.
- **Displays with asymmetric safe areas** keep the CarWith, Car+, or system CarLife+ picture in the area reported by the receiver. HyperCar preserves the aspect ratio and maps touch input to the displayed picture.
- **Force full screen** is off by default and shared across CarWith, Car+, and system CarLife+. Leave it off if the picture already fills the screen. For unwanted borders, disconnect, enable it in **Display and sound**, and reconnect. It can stretch the picture or require transcoding and more power. If audio and video stutter or drift apart, disable it and reconnect. [Sizing and fallback](docs/CARWITH-SOURCE.md)
- **Separate navigation audio channel.** Off by default. Navigation prompts mix into the media channel and temporarily lower music volume. If the head unit supports a separate channel, enable it under **Display and sound** and reconnect. If music goes silent after enabling it, turn it off and reconnect.

### Auto-connect and vehicle integration

- **Automatic device selection** filters out Bluetooth accessories such as headphones. If your paired head unit is missing, select the target manually in **Settings → My head unit**.
- **Connection and reconnection** prioritize the current invitation or iAP2 endpoint. Once HyperCar receives the current hotspot details and binds to that network, it can try a verified mDNS endpoint on the same network once if neither arrives within five seconds. With auto-connect enabled, manual disconnection pauses it for 10 minutes. Tap **Start connection** to resume immediately.
- **Screen resource management.** Supported profiles can open or release the video channel based on the state of the head unit's main screen while keeping audio and controls active.

### Cluster maps and HUD

| What you want to see | Requirements and setup |
|---|---|
| **Cluster map with the HyperCar interface** | The receiver must offer a CarPlay map display. Start Shizuku, authorize HyperCar and select Amap, Amap Auto or Baidu Maps. Turn prompts and ETA stay in the safe area. |
| **Cluster maps from CarWith, Car+, or system CarLife+** | Disconnect, start Shizuku, and authorize HyperCar. Enable **Instrument cluster map** under **Settings → Display and sound → Projection source**, then reconnect. The switch defaults to on for CarWith and Car+ and off for system CarLife+. System CarLife+ needs a separate Amap window. |
| **Turn instructions on the HUD or cluster** | The head unit must subscribe to navigation data. The source must supply the current maneuver, remaining trip distance, and ETA. Turn guidance and the full map can work independently. |

**Baidu Maps support is experimental.** Xiaomi CarWith can supply the cluster map from a dedicated Baidu Maps window. Only the HyperCar interface uses Baidu notifications for HUD directions. Allow driving notifications in Baidu Maps and grant HyperCar notification access. HyperCar can supplement a turn notification with trip details from the matching projected map window. The cluster map works independently when the turn or trip details are missing. Vehicle testing is still pending.

If HyperCar cannot verify the map window, it skips capture to avoid using the phone’s main display. BMW ID8.5 owners have reported both cluster maps and HUD directions in the vehicle. DiPlay has been tested with a secondary display and turn data subscriptions. Car+ updates at intersections and system CarLife+ display support still need testing on individual phones. [Navigation and cluster details](docs/NAVIGATION.md)

### Calls and voice

- **Cellular call alerts and ringing** require phone state permission. **Display and sound → Car ringtone** is on by default. Compatible head units can play the built-in ringtone even when the phone is silent or vibrating. Changes take effect on the next connection.
- **Cellular calls** require Shizuku authorization, phone support, and two-way audio on the receiver. CarWith negotiates support automatically. **Car+ calls** is on by default and saved separately for each head unit profile. For the HyperCar interface or system CarLife+, enable the experimental calls switch under the selected source and reconnect.
- **Phone audio during cellular calls** is managed automatically when vehicle calls are enabled. There is no separate mute compatibility switch. If the receiver omits its control port or never sends a control packet, HyperCar checks two-way audio and playback progress for the current call before trying to mute the phone. The phone stays audible if those checks fail. HyperCar releases its temporary mute if feedback stops or the call ends. Some phones remain audible even at minimum volume. See [call safeguards](docs/AUDIO.md#蜂窝通话).
- **WeChat voice calls (experimental)** are available in the HyperCar interface. Notification access allows the incoming call dialog to display the caller’s name when available. On Android 17 or later, enable **Calls in the HyperCar interface (experimental)** to try two-way audio. Answer, decline, and steering wheel phone controls depend on the actions exposed by WeChat and system permissions. Lock-screen behavior still needs testing.
- **Voice assistant (HyperCar UI)** is available in phone settings when you select the HyperCar interface. **Phone mic** and **Wake XiaoDe** use the phone microphone. **Cloud AI** requires a configured service and API key, sends recognition and chat requests to that service, and prefers the car microphone. Grant microphone permission for phone input and fallback.
- **Assistant audio** uses separate microphone and reply streams (types 107 and 106) when supported. A single bidirectional type 100 stream is also supported. [Input and voice](docs/INPUT-AND-VOICE.md) · [Calls and audio](docs/AUDIO.md)

## Interface examples

<details>
<summary>View navigation and music settings, themes and the app launcher</summary>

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

[Connection diagnostics](docs/HANDSHAKE-DIAGNOSTICS.md) · [References](docs/REFERENCE-REVIEW.md)

**Submit regular logs through [GitHub Issues](https://github.com/fw867/hypercar/issues).** Attach the complete TXT log from the standard **Diagnostics** export. Remove device identifiers, Wi-Fi details, routes, and authentication data before uploading. Include the app version, phone model and OS version, head unit model and profile, projection source, whether this was a first connection or reconnection, steps to reproduce, and the time of the incident.

For aftermarket Linux head units, try the **Lantonda T113** profile first. If the problem persists, attach a redacted log from that attempt.

For cellular call delays or echo, include the projection source and whether vehicle calls are enabled. Mention whether the problem occurs only at pickup or throughout the call, whether both devices play audio, and whether the phone volume returns to its previous level after hangup. Keep the `CALL-AUDIO` and `CALL-STATE` entries in the redacted log. No call recording is needed.

**Email is only for MFi certificate attachments. We do not reply to emails.** For certificate failures, enable logging, reproduce the issue, and select **Diagnostics → Export → Include certificates** in the same session. Email the TXT file to the address shown in the export dialog or in **About**. The `MFI-CERT` section can contain unique head unit identifiers. **Never upload this file publicly.** Keep the problem description and follow-up discussion in the GitHub issue.

HyperCar is an open-source protocol research and interoperability project licensed under the GPL-3.0. It is unaffiliated with Apple, vehicle manufacturers, or map and music providers. CarPlay, AirPlay, and other trademarks belong to their respective owners. [GPL-3.0 license](LICENSE)
