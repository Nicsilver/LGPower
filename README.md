<img src="screenshots/v6/banner.png" width="100%" alt="LG Power: a remote for LG webOS TVs, with native screen casting.">

<p align="center">
  <a href="https://github.com/tirth0jain/LGPower/releases"><img src="https://img.shields.io/badge/Download-GitHub%20Releases-e63946?logo=github&logoColor=white" alt="Download from GitHub Releases"></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-AGPL--3.0-e63946" alt="License: AGPL-3.0"></a>
</p>

**LG Power** turns your Android phone into a remote for LG webOS TVs and, in this fork, a native screen-casting app. It controls your TV over your local network, wakes it with Wake-on-LAN (IR blaster as fallback), and can mirror your phone's screen and app audio to the TV with AirPlay, LG Cast or Chromecast.

This is the public fork **[tirth0jain/LGPower](https://github.com/tirth0jain/LGPower)** of **[Nicsilver/LGPower](https://github.com/Nicsilver/LGPower)**. The current release is **1.45.1**, based on upstream **1.45.0**, and adds the fork's native screen casting and diagnostics while keeping the upstream package ID `com.nic.lgpower`. No ads, no accounts, no analytics, no servers. It is **not** the Google Play app; see [Install](#install).

<p align="center">
  <img src="screenshots/v6/01_main_dark.png" width="24%" alt="The whole remote. One screen.">
  <img src="screenshots/v6/02_tvs.png" width="24%" alt="Every TV in the house.">
  <img src="screenshots/v6/03_touchpad.png" width="24%" alt="Swipe like a trackpad.">
  <img src="screenshots/v6/04_keyboard.png" width="24%" alt="Type with your phone.">
</p>
<p align="center">
  <img src="screenshots/v6/05_media.png" width="24%" alt="Play, pause, skip. Right there.">
  <img src="screenshots/v6/06_numpad.png" width="24%" alt="Numbers, guide and Live TV.">
  <img src="screenshots/v6/07_main_light.png" width="24%" alt="Eight themes. Or make your own.">
  <img src="screenshots/v6/08_settings.png" width="24%" alt="Your apps, one tap away.">
</p>

## Features

### Remote

- **Works with webOS across the years**, including recent 2025 and 2026 sets (webOS 25 and 26) that broke pairing for many remote apps.
- **Power over the network**: Wake-on-LAN turns the TV on from standby, and the status dot follows the TV's real power state. Long-press sends the IR power code when Wi-Fi can't reach it.
- **Several TVs**: tap the name at the top to switch TVs or add another. Each TV keeps its own pairing, shortcuts and layout.
- **D-pad, OK, Back, Home, Input, Mute**, with hold-to-repeat; volume and brightness sliders you can tap; brightness can be swapped for channel buttons.
- **Touchpad**: tap and drag straight from the button, or hold it to lock a full-screen cursor pad.
- **Keyboard**: type on the phone and send, or type letter by letter on the TV. Works in the TV's search and browser.
- **Media, colour and numpad keys**: rewind/play/pause/forward, colour keys, numbers, channel rocker, LIST, Guide, Info, subtitles, Exit and Live TV.
- **Picture mode, sound mode and input** pickers, plus Screen Off to blank the panel without standby.
- **App shortcuts**: up to eight, picked from the apps on your TV.
- **Remote layouts and button editing**: choose from seven layouts (Full remote, Big dial, Slabs, Streaming, One hand, Live TV, Touch) under **Settings › Appearance › Remote layouts**. Turn on **Edit buttons** in **Settings › Advanced › Experimental features** to show **Edit remote** under Appearance, where you can swap, add, remove and drag buttons per TV.
- **Home screen widgets**, **eight themes** with an editor, **service remote**, **keep screen on**, and a replayable **guided tour**.

### Screen casting

Tap the cast icon at the top right. The **Connection** sheet lists the three modes in speed order: **AirPlay** (default), **LG Cast**, then **Chromecast**. Pick **Video quality**, tap **Start casting**, and accept Android's screen-capture consent (and audio capture). Casting needs Android 10+ and a TV that supports the mode; it needs **no root and no TV-side setup**.

| Order | Connection | Label | First-time step | Video | Audio |
|---:|---|---|---|---|---|
| 1 (default) | **AirPlay** | **Fastest** | Enter the 4-digit code shown on the TV; remembered per TV | HEVC up to 4K at 60 fps and 30 Mbps in **Best** (native phone resolution), or H.264 1080p/720p at 60 fps | AAC-ELD: verified hardware encoder first, bundled FDK-AAC fallback |
| 2 | **LG Cast** (webOS Screen Share) | **Fast** | Accept the TV's on-screen prompt if one appears | 1080p60 H.264; 6 / 8 / 12 / 16 / 24 Mbps tiers (default 6 Mbps, recommended) | TV's Screen Share audio path |
| 3 | **Chromecast** | **Decent** | None | 1080p60 H.264 at 24 Mbps (720p60 at 12 Mbps); 1080p is the ceiling | AAC-LC |

- **AirPlay** is the lowest-latency option, with full-range BT.709 colour. Open **Video quality** to choose **Best**, **1080p** or **720p**; if the TV asks for a code again, its AirPlay *Require code* setting is likely "every time".
- **LG Cast** is LG-only and needs no root, no SSH and no AirPlay code. The TV's `appcasting` receiver runs 1080p60 SDR, so 4K/HDR are not available. Appcasting sends video over plain UDP without retransmission: the default 6 Mbps tier is the safest on Wi-Fi, and higher tiers suit strong, low-loss links.
- **Chromecast** uses the TV's built-in Cast receiver. It trails AirPlay and LG Cast by about half a second because of the TV receiver's own video pipeline, so pick AirPlay or LG Cast when latency matters.

**Volume and phone audio.** While casting, the phone's volume keys control the TV and the phone's media stream is muted; both are switchable under **Volume & phone audio** ("Link phone volume keys to the TV", "Mute phone media while casting"). If an app blocks playback capture, the status shows `audio: silent`; turn off *Mute phone media* to hear that app on the phone. Calls, alarms and microphone audio are not captured or muted. On phones that block background volume writes, LG Power can use the optional Shizuku app as a mute fallback; if mute still fails, the screen says `phone sound on (mute blocked)`.

## Setup

1. Connect the phone and TV to your network. Separate VLANs work as long as phone-to-TV traffic is routed; a TV on the phone's own hotspot works too.
2. Open the app, tap your TV in the list (or use **Enter IP address manually**), accept the pairing prompt on the TV and give it a name.
3. Pairing is remembered, so later commands connect straight away. For Wake-on-LAN, enable **Turn on via Wi-Fi** (on 2025 and newer sets: **Settings › Support › IP control settings › Wake on LAN**), and enable Quick Start+ / Always Ready so the TV keeps its network connection in standby.

## Requirements

- An LG webOS TV and an Android phone that can reach each other on your network. The remote works on Android 8.0+; screen casting needs **Android 10+**.
- A TV that supports the chosen mode: AirPlay, Chromecast built-in, or webOS Screen Share (LG Cast). The remote was confirmed by upstream users on C3, C4, C6, G5 and older LCD sets; casting was developed on a 2024 LG G4 (webOS 24) with an Android 14 phone.
- Optional: the [Shizuku](https://shizuku.rikka.app/) app for the mute fallback, and a phone IR blaster for the power fallback and service remote.
- If a secure VPN is active, exempt LG Power from it.

## Install

Download the APK from the [Releases](https://github.com/tirth0jain/LGPower/releases) page and allow installing from unknown sources when prompted. Release artifacts (APK and AAB) are attached by the tag workflow below; this repository is not published on Google Play.

> **Same app ID as upstream.** This fork keeps `com.nic.lgpower` and is signed with the fork's own key; until release-signing secrets are configured, tagged builds are debug-signed and a new debug build may need the previous debug install removed first. It is **not** the Play Store app and will not install over it: uninstall the Play Store or upstream LG Power first. Pairings, shortcuts and settings are not migrated from the Play Store install.

## Build from source

```bash
chmod +x gradlew
./gradlew assembleDebug        # debug APK
./gradlew bundleDebug          # debug AAB
./gradlew testDebugUnitTest    # JVM unit tests
```

Requires **JDK 17 or newer** (CI uses JDK 21) and the Android SDK (`compileSdk 36`). Modules:

- `:app`: remote UI, Cast screen, cast services, diagnostics, settings.
- `:airplay`: AirPlay pairing, RTSP/HAP and streaming (from Kite, LGPL-3.0).
- `:capture`: MediaProjection screen capture and H.264/HEVC/AAC-ELD encoding (from Kite, LGPL-3.0).
- `:chromecast`: Cast Streaming protocol and capture helpers (from CastMirror, MIT-0).
- `:connectsdk`: vendored ConnectSDK/readycast stack for LG Cast, including LG proprietary appcasting binaries (see caveats below).

The bundled FDK-AAC software encoder ships as prebuilt JNI libraries (`libfdkeld.so`, `arm64-v8a` and `armeabi-v7a`) under `capture/src/main/jniLibs/`; its complete source is under `third_party/fdk-aac/`, and rebuilding it needs the Android NDK (`third_party/fdk-aac/build-android.sh`). `tools/faketv` is a fake webOS TV for development without a real set.

**CI and releases.** `.github/workflows/ci.yml` runs `testDebugUnitTest` and `assembleDebug` on pushes and pull requests. `.github/workflows/release.yml` runs on `v*` tags: it runs the tests, then builds a signed release APK + AAB when the repository secrets `KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS` and `KEY_PASSWORD` are set, and otherwise builds and attaches a debug APK + AAB. The upstream Play publish step and workflows (`internal.yml`, `rollout.yml`) are kept, but stay inactive unless Play credentials are configured.

## Tests and known limitations

- **Tests**: JVM unit tests cover casting quality/pacing/latency, audio negotiation, volume/mute logic and diagnostics redaction. Live tests are opt-in.
- **Chromecast** tops out at 1080p60 on the TV's built-in receiver; 1440p/4K and HEVC/VP9 are not supported. Its ~0.5 s delay comes from the TV receiver and cannot be reduced from the phone.
- **LG Cast** is LG-only, 1080p60 SDR; packet loss on unretransmitted UDP can show until the next keyframe. LG's appcasting binaries are non-redistributable (below).
- **AirPlay** audio is AAC-ELD only; ALAC is not offered because LG's receiver plays it silently. Requires the TV's AirPlay receiver (and its code on first use).
- **Screen capture audio** cannot include DRM-protected content, calls, or apps that opt out. Use the app's own Cast button or system mirroring where available.
- **Phone mute** depends on Android/OEM volume behaviour; Shizuku is the fallback. Bluetooth/A2DP headsets can prevent mute.
- **No HDR** in mirrored video; mirrored video is SDR.

## Credits, licenses and caveats

LG Power is licensed under **AGPL-3.0** ([LICENSE](LICENSE)). This fork keeps the upstream project and the third-party notices; see [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) and `licenses/` for full texts.

- **Upstream**: [Nicsilver/LGPower](https://github.com/Nicsilver/LGPower): original app, remote, design and upstream 1.45.0 changes, under AGPL-3.0.
- **Kite** ([itsHenry35/Kite](https://github.com/itsHenry35/Kite), LGPL-3.0): `:airplay` and `:capture`; corresponding source is included in this repository.
- **CastMirror** ([indigane/android-screen-to-chromecast](https://github.com/indigane/android-screen-to-chromecast), MIT-0): `:chromecast`, with parts following openscreen and Chromium (BSD-3-Clause).
- **Schwupp** ([misc-de/Schwupp](https://github.com/misc-de/Schwupp), MIT): AirPlay full-range colour and SPS VUI patching approach.
- **ConnectSDK / readycast**: `:connectsdk` for LG Cast. The `com.connectsdk.service.webos.lgcast.*` packages and the bundled `lgcast-android-lib.jar`, `libgstreamer-appcast.so`, `libgstreamer_android.so` and `libc++_shared.so` are **LG Electronics proprietary binaries that LG does not permit redistributing**. They are included in this public fork at the maintainer's choice so LG Cast works out of the box; this fork claims no licence in them and is not affiliated with or endorsed by LG. If you redistribute or need a clean build, remove `:connectsdk` and the LG Cast mode.
- **Fraunhofer FDK AAC**: bundled under its custom licence (not an OSI licence, and it grants no patent licence). Complete source is included under `third_party/fdk-aac/`; AAC patent licensing may be required for commercial distribution; review before redeploying.
- **JSch** (`com.github.mwiede:jsch:0.2.18`, BSD-style): SSH client used by the optional TV logs feature; this repository ships no shared TV SSH key.
- Other libraries (BouncyCastle, JmDNS, Kotlin Coroutines, AndroidX, Shizuku API, OkHttp and others) are listed in `THIRD_PARTY_NOTICES.md` and `app/build.gradle`.

## Fork notes and support

This fork is maintained by [tirth0jain](https://github.com/tirth0jain). Differences from upstream include: native AirPlay/LG Cast/Chromecast screen casting, TV-log capture with per-install keys and auto-clear, the Logs & diagnostics ZIP, and removal of internal research docs. Upstream's tip jar, Contact row, `store/` assets and Play workflows (`internal.yml`, `rollout.yml`) are kept as they are. Because this fork is not published on Google Play, the optional tip jar may be unavailable in sideloaded builds; Contact emails the upstream developer. Upstream remains the source for the remote app; upstream does not support fork-only features.

- **Bugs and questions**: open an issue at [tirth0jain/LGPower issues](https://github.com/tirth0jain/LGPower/issues).
- **Privacy**: see [docs/privacy.html](docs/privacy.html).
- **Casting help**: [docs/CASTING.md](docs/CASTING.md).

## Disclaimer

LG Power is an independent hobby project. It is not affiliated with, endorsed by, or connected to LG Electronics, Apple, Google or the upstream author. LG and webOS are trademarks of LG Electronics Inc.; AirPlay is a trademark of Apple Inc.; Chromecast and Google Cast are trademarks of Google LLC. Use the app, TV Developer Mode/root access and the included LG binaries at your own risk.
