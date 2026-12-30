# Third-party notices

LG Power is distributed under the **GNU Affero General Public License v3.0**
(see `LICENSE`). This repository is the public fork `tirth0jain/LGPower` of
[Nicsilver/LGPower](https://github.com/Nicsilver/LGPower); the upstream app and
its original code remain under AGPL-3.0. Parts of the screen-casting
implementation come from the projects below.

## Upstream LG Power

- Source: <https://github.com/Nicsilver/LGPower>
- License: **AGPL-3.0** — see `LICENSE`
- This fork builds on the upstream remote app (version 1.45.0) and adds native
  screen casting, TV log capture with per-install keys and auto-clear, and the
  Logs & diagnostics ZIP. Upstream remains the source of the original app,
  remote UX, themes, widgets and layouts.

## Kite

- Source: <https://github.com/itsHenry35/Kite> (commit `9fa2d6e5`, 2026-12-29)
- License: **GNU Lesser General Public License v3.0** — full text in
  `licenses/Kite-LGPL-3.0.txt`
- Used in: `:airplay` and `:capture` modules and the AirPlay ESP logic in
  `:app` (`CastService`, `CastReceiverProbe`, `SharedPrefsCredentialStore`,
  `MirrorPump`). Local modifications: repackaged as Gradle modules for
  LGPower's Kotlin 2.3.21 / AGP 8.9.1 toolchain, Android 10+ gating,
  `SharedPreferences` credential persistence, direct-IP receiver probing, and
  AAC-ELD-only audio negotiation (verified hardware MediaCodec ELD first, then a
  bundled software FDK ELD encoder; ALAC negotiation/encoders were removed) plus
  60 fps mirroring and full-range colour signalling.

In accordance with LGPL-3.0 §4(b), the corresponding source for these modules
is included in this repository, and the combined work is distributed under
AGPL-3.0. The GNU GPL v3.0 text is included in `licenses/GPL-3.0.txt` for the
LGPL's incorporated terms.

## Upstream work referenced by Kite

Kite ports or follows protocol behaviour from these open-source projects; the
preserved notices in Kite's source files and its LICENSE apply:

- **doubletake** — <https://github.com/omarroth/doubletake> (AirPlay sender,
  LGPL-3.0) — Kite's modern AirPlay sender flow is a Kotlin port of parts of
  doubletake.
- **UxPlay** — <https://github.com/FDH2/UxPlay> (GPL-3.0) — legacy AirPlay
  SETUP/FairPlay behaviour reference.
- **pyatv** — <https://github.com/postlund/pyatv> (MIT) — AirPlay 2 protocol
  reference.
- **shairport-sync** — <https://github.com/mikebrady/shairport-sync> (MIT) —
  pairing and timing reference.
- **openairplay/airplay-spec** — <https://github.com/openairplay/airplay-spec>
  — early protocol documentation.

## CastMirror

- Source: <https://github.com/indigane/android-screen-to-chromecast> (v0.3.0,
  clone checked 2026-12-29)
- License: **MIT No Attribution** — full text in
  `licenses/CastMirror-MIT-0.txt`
- Used in: `:chromecast` (the Cast Streaming protocol core and the Android
  `ScreenCapture`, `LetterboxCompositor`, `AudioPlaybackCapture` and
  `VideoEncoderFrameSource` / `AudioEncoderFrameSource` helpers), plus
  `ChromecastService` and `CastActivity` in `:app`. Local modifications:
  repackaged as a Gradle library module, Android 10+ gating for playback
  capture, and a foreground-service adapter for LGPower's TV and state model.

CastMirror's protocol core is an independent Kotlin re-implementation of the
Google Cast Streaming sender that follows the Open Screen Library
(`openscreen`) and Chromium implementations. The applicable BSD-3-Clause
notices and licence texts are reproduced in
`licenses/openscreen-BSD-3-Clause.txt` and
`licenses/chromium-BSD-3-Clause.txt`.

## Schwupp

- Source: <https://github.com/misc-de/Schwupp> (v0.8.0, commit `a266bf1`, 2026-12-26)
- License: **MIT** — full text in `licenses/Schwupp-MIT.txt`
- Used in: the AirPlay full-range colour approach in `:airplay`
  (`ColorRange.kt`, `MirrorPump.kt`, `ScreenEncoder.kt`). The H.264 SPS VUI
  patcher (`h264SpsFullRange`) is a Kotlin port of Schwupp's
  `airplay_stream/h264.py:with_full_range`; `hevcSpsFullRange` follows the same
  approach for HEVC. Schwupp's LG field notes identified that AirPlay receivers
  expect full-range BT.709 while MediaTek encoders tag limited range.

## ConnectSDK / LG Cast (LG proprietary binaries included in this fork)

- Source: most of `connectsdk/` is vendored from
  [readycast](https://github.com/serifpersia/readycast)'s fork of
  [ConnectSDK/Connect-SDK-Android-Core](https://github.com/ConnectSDK/Connect-SDK-Android-Core)
  (commit `2f7ebbc7`). readycast's wrapper code and ConnectSDK itself are Apache-2.0.
- **LG proprietary parts:** the `com.connectsdk.service.webos.lgcast.*`
  packages carry `SPDX-License-Identifier: LicenseRef-LGE-Proprietary`, and the
  bundled `connectsdk/libs/lgcast-android-lib.jar` plus
  `connectsdk/jniLibs/*/libgstreamer-appcast.so`, `libgstreamer_android.so`
  and `libc++_shared.so` are LG Electronics binaries fetched from ConnectSDK
  upstream by readycast's `fetch-deps.sh`.
- **Redistribution status:** these LG Electronics binaries are **not
  redistributable** under LG's terms; LG grants no licence to copy or
  redistribute them. They are included in this public fork **at the
  maintainer's choice** so LG Cast works out of the box, and this fork claims
  no right or licence in them. This fork is not affiliated with, sponsored by
  or endorsed by LG Electronics. If you fork, redistribute or need a clean
  build, remove `:connectsdk` and the LG Cast mode (or replace it with a
  clean-room implementation of LG's appcasting protocol). Use of these files
  is at your own risk.
- Used in: the `:connectsdk` module, `LgCastController` / `LgCastService`, and
  the **LG Cast / Screen Share** connection on the Cast screen. LG Cast needs
  no root on the phone and no SSH/root on the TV; it drives the TV's stock
  `com.webos.service.appcasting` receiver over the saved TV IP.
- ConnectSDK's transitive libraries: Java-WebSocket (MIT), JmDNS
  (Apache-2.0), dd-plist (MIT), Nimbus SRP6a (Apache-2.0), EdDSA (CC0),
  AndroidX LocalBroadcastManager (Apache-2.0). Their upstream licences apply.

## Fraunhofer FDK AAC (bundled software AAC-ELD encoder)

- Source: <https://github.com/mstorsjo/fdk-aac> (commit
  `ec82feb39662ac77e24ee9b324d5962e91bc79c5`), vendored unmodified under
  `third_party/fdk-aac/` together with its build script and notices. The
  complete source is included in this repository to meet the licence's
  source-availability condition.
- License: **Software License for The Fraunhofer FDK AAC Codec Library for
  Android** — full text in `third_party/fdk-aac/NOTICE` and
  `licenses/FDK-AAC-NOTICE.txt`. This is **not an OSI licence**, and it grants
  **no patent licence**: AAC patent licensing (Via Licensing / Fraunhofer) may
  be required for commercial distribution. The encoder is bundled in this fork
  at the maintainer's choice; review the terms and any patent obligations
  before redistributing, publishing in a store or using commercially.
- Used in: `:capture` — `libfdkeld.so` (`arm64-v8a`, `armeabi-v7a`) under
  `capture/src/main/jniLibs/`, built from `third_party/fdk-aac/` plus
  `capture/src/main/cpp/`, and the `FdkEldNative` / `FdkEldAudioEncoder` /
  `AirPlayEldAudioSource` Kotlin wrappers. It produces the 44.1 kHz stereo
  480-sample AAC-ELD stream LG's AirPlay receiver plays when the phone has no
  verified hardware MediaCodec AAC-ELD encoder; `AirPlayEldAudioSource` tries
  verified hardware ELD first and falls back to FDK at runtime. It runs only on
  the phone and communicates only with the TV.

## Libraries used by the casting, diagnostics and TV-log features

- **BouncyCastle** (`bcprov-jdk18on`) — MIT-style licence,
  <https://www.bouncycastle.org/licence.html>
- **JmDNS** (`org.jmdns:jmdns`) — Apache License 2.0
- **Kotlin Coroutines** — Apache License 2.0
- **AndroidX Core / AppCompat / Activity / Lifecycle / DynamicAnimation / LocalBroadcastManager / Palette / RecyclerView** — Apache License 2.0
- **OkHttp** — Apache License 2.0
- **Shizuku API/Provider** (`dev.rikka.shizuku:api` and `:provider` 13.1.5) —
  Apache License 2.0, <https://github.com/RikkaApps/Shizuku-API>. Used only by
  the optional **System logs (Shizuku)** switch and the optional Shizuku mute
  fallback; releases are fetched from Maven Central at build time and are not
  vendored in this repository.
- **JSch** (`com.github.mwiede:jsch:0.2.18`) — BSD-style licence (Atsuhiko
  Yamanaka / JCraft; the wrapper's bundled jBCrypt/JZlib parts are ISC-style);
  full text in `licenses/JSch-BSD.txt`. Used only by the optional **TV logs
  (root / Dev mode)** feature to read logs on the user's own TV over SSH
  (port 22 root key or port 9922 Developer Mode password), plus the optional
  after-fetch clearing of the TV's two log files (root SSH only). On first
  use the app generates a **per-install** RSA keypair on the phone; the
  private key stays in app-private storage and the public half is shown so the
  user can authorize it on their own TV. The Developer Mode passphrase is
  stored in app-private preferences. **No shared or embedded TV SSH key is
  shipped in this repository or APK.**
- **AndroidX Test** and **JUnit** — test-only dependencies under their
  respective licences.

The rest of LG Power's dependencies are listed in `app/build.gradle` and are
distributed under their respective open-source licences.

## Key material and secrets

This repository contains no signing keystore, no private TV SSH key and no
embedded/shared TV access key. Release signing material is supplied only
through CI secrets when a signed release is built; `.gitignore` excludes
`*.keystore`, `*.jks`, `*.p12`, `*.pem`, `*.key`, `sshkeys/`, `tv_access_id_rsa`,
`.env`, `keys.properties` and `local.properties`.
