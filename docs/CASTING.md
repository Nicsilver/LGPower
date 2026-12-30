# Screen casting guide

LG Power can mirror your Android phone's screen and app audio to an LG webOS TV. There are three connections, tried in speed order on the **Cast screen**:

| Order | Connection | Label | First-time step | Picture | Audio |
|---:|---|---|---|---|---|
| 1 (default) | **AirPlay** | **Fastest** | Enter the 4-digit code the TV shows; remembered per TV | HEVC up to 4K at 60 fps (30 Mbps **Best**, native phone resolution), or H.264 1080p/720p at 60 fps | AAC-ELD (hardware encoder first, bundled software fallback) |
| 2 | **LG Cast** (webOS Screen Share) | **Fast** | Accept the TV prompt if one appears | 1080p60 H.264, SDR; 6 / 8 / 12 / 16 / 24 Mbps tiers (default 6 Mbps, recommended) | TV Screen Share audio path |
| 3 | **Chromecast** | **Decent** | None | 1080p60 H.264 at 24 Mbps (720p60 at 12 Mbps); 1080p ceiling | AAC-LC |

All three need **Android 10 or newer** on the phone and a TV with the matching receiver. None needs root on the phone or any TV-side setup. Casting uses the TV's saved IP address, so it works even when automatic discovery cannot see the TV.

## How to cast

1. Pair the TV in the app first (the remote needs the same pairing).
2. Tap the **cast icon** at the top right of the remote.
3. Open **Connection** and choose AirPlay, LG Cast or Chromecast. AirPlay is preselected.
4. Open **Video quality** and pick a tier:
   - AirPlay: **Best** (native resolution, up to 4K60 HEVC, 30 Mbps), **1080p** (H.264, 16 Mbps) or **720p** (H.264, 8 Mbps).
   - LG Cast: 6 Mbps (recommended), 8 Mbps (balanced), 12 Mbps (high), 16 Mbps (maximum), 24 Mbps (very strong links only).
   - Chromecast: 1080p (24 Mbps) or 720p (12 Mbps).
5. Tap **Start casting** and accept Android's screen-capture prompt. If a **Share audio / Record audio** switch appears, leave it on.
6. Accept any prompt on the TV: the AirPlay code (first cast only), the LG Cast/Screen Share prompt, or nothing for Chromecast.

While casting, the phone's volume keys control the TV and the phone's media stream is muted. Both can be changed under **Volume & phone audio** while casting.

## Which connection should I use?

- **AirPlay** — default, lowest latency, sharpest picture, full-range BT.709 colour. Best for everyday mirroring and video. Needs a one-time TV code.
- **LG Cast** — almost as fast as AirPlay and needs no AirPlay code. LG-only; no 4K/HDR; the 6 Mbps default is the safest on Wi-Fi because appcasting does not retransmit lost UDP packets.
- **Chromecast** — no pairing prompt, but the TV's built-in receiver adds about half a second of video delay and tops out at 1080p60. Fine for slides, photos and casual viewing.

If the TV asks for an AirPlay code on every cast, check the TV's AirPlay **Require code** setting (it may be set to *every time*) or re-pair.

## Network and VPN tips

- **Same network**: phone and TV on the same Wi-Fi/LAN. A TV on the phone's hotspot works. Guest networks and AP/client isolation block phone-to-TV traffic.
- **Secure VPN**: Android blocks apps from binding casting sockets to Wi-Fi behind a non-bypassable VPN. Exempt LG Power in your VPN app's bypass/split-tunnelling list (or use a bypassable VPN). This also helps automatic TV discovery and LG Cast stability.
- **Across VLANs**: casting uses unicast connections to the TV's saved IP — AirPlay TCP 7000, Chromecast TCP 8009, LG Cast/SSAP TCP 3001, plus the media ports negotiated with the TV. The router must allow phone-to-TV traffic and the TV's replies. Discovery (mDNS/SSDP) is only needed to find the TV; if it can't, add the TV with **Enter IP address manually**.
- **System screen mirroring** (the row below Start casting) opens your phone's own Cast/Miracast screen. That session is run by the phone. Miracast is Wi-Fi Direct and usually cannot cross VLANs.

## Audio, mute and fallbacks

- **Playback capture limits**: Android's `AudioPlaybackCapture` only receives media/game audio from apps that allow it. Apps can opt out, and DRM-protected audio and calls are not captured; video continues while the status says `audio: silent`. The phone's microphone is never recorded.
- **If an app blocks capture**: use the app's own Cast button (for example YouTube, which gives native 4K TV playback and full audio), turn off **Mute phone media** to hear it on the phone, or use **System screen mirroring**.
- **Phone still plays sound?** Android is blocking the mute/volume write on that phone (seen on some Vivo/OriginOS builds). Disconnect Bluetooth/A2DP headsets and grant the Shizuku fallback: open **Logs & diagnostics**, turn on **System logs (Shizuku)** once, and allow the Shizuku app. If the fallback is unavailable, the Cast screen says `phone sound on — mute blocked`.
- **Live audio indicator**: `audio: live` means app audio is reaching the encoder; `audio: silent` means the source app blocked capture; `audio: unavailable` means capture failed or permission was denied.

## Known limits

- AirPlay audio is **AAC-ELD only**; ALAC is not offered because LG's receiver plays it silently.
- Chromecast is **1080p60 SDR** on LG's built-in receiver; 1440p/4K and HEVC/VP9 are not supported, and its latency is fixed ~0.5 s by the TV receiver.
- LG Cast is **1080p60 SDR**, LG-only, and uses unretransmitted UDP: packet loss can show until the next keyframe. Raise the bitrate tier only on a strong, low-loss link; 16 Mbps is the maximum for most setups and 24 Mbps is for very strong links only.
- Mirrored video is **SDR** (Android's screen capture only provides an SDR image). For HDR titles, use the TV's own apps or the streaming app's Cast button.
- Casting needs **Android 10+**. The remote itself works on Android 8.0+.

## Troubleshooting

| Symptom | Try |
|---|---|
| TV not listed | Same Wi-Fi/LAN, disable AP isolation, exempt LG Power from VPN, or enter the TV's IP manually. |
| AirPlay stays on "Connecting" | Check the TV's AirPlay receiver is enabled and the phone can reach the TV on TCP 7000. |
| LG Cast has no picture or artifacts | Accept the TV prompt, lower the LG Cast quality tier, move closer to the router, or use AirPlay. |
| Sound comes from the phone, not the TV | Check `audio:` in the status line; turn off *Mute phone media* to confirm the app can be heard; grant Shizuku fallback for mute; disconnect Bluetooth headsets. |
| No sound from a specific app | The app blocks playback capture (common for DRM/streaming apps). Use its own Cast button or System screen mirroring. |
| Chromecast feels slow | Use AirPlay or LG Cast; Chromecast's delay is in the TV's receiver. |

For diagnostics, open **Logs & diagnostics** → **Share ZIP**. App logs are included with no setup; TV logs are optional (see [TV_LOGS.md](TV_LOGS.md)). Review the ZIP before sharing.
