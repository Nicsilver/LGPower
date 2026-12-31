<p align="center">
  <img src="store/readme/banner.svg" width="100%" alt="LG Power. A remote for LG webOS TVs.">
</p>

<p align="center">
  Your Android phone as the remote for your LG TV, over your own Wi-Fi.<br>
  Free and open source. No ads, no account, nothing tracked.
</p>

<p align="center">
  <a href="https://play.google.com/store/apps/details?id=com.nic.lgpower"><img src="store/readme/get-google-play.svg" width="49%" alt="Get LG Power on Google Play"></a>
  <a href="../../releases/latest"><img src="store/readme/get-github.svg" width="49%" alt="Download the APK from GitHub"></a>
</p>

### Tap, and the TV answers

<img src="store/readme/tv-answers.svg" width="100%" alt="Each tap on the phone changes the TV: power, arrows, volume, apps">

It talks to the TV over your own network, so there is nothing to point at. Power wakes the TV from standby, and a phone with an IR blaster has that as a fallback.

### Seven layouts

<img src="store/readme/layouts.png" width="100%" alt="The seven remote layouts, from the full remote to a plain touchpad">

Start with every button, or pick a simpler one. Each TV can have its own.

### Keyboard, numbers and media keys

<img src="store/readme/screens.png" width="100%" alt="The remote with media keys, the numpad, the keyboard and the settings">

Search by typing on the phone instead of hunting letters on the TV.

### Eight themes

<img src="store/readme/themes.svg" width="100%" alt="The remote in all eight themes">

Or make your own, with a live preview.

[Watch the 30 second promo with sound](https://www.youtube.com/watch?v=PsDJb3oJZoY)

<p align="center">
  <a href="../../releases/latest"><picture><source media="(prefers-color-scheme: dark)" srcset="https://img.shields.io/github/v/release/Nicsilver/LGPower?label=version&style=flat-square&labelColor=2B2B2B&color=E53935"><img alt="Latest version" src="https://img.shields.io/github/v/release/Nicsilver/LGPower?label=version&style=flat-square&labelColor=000000&color=E53935"></picture></a>
  <a href="https://play.google.com/store/apps/details?id=com.nic.lgpower"><picture><source media="(prefers-color-scheme: dark)" srcset="https://img.shields.io/badge/Android-8%20and%20up-0E5FA8?style=flat-square&labelColor=2B2B2B&color=0E5FA8"><img alt="Android 8 and up" src="https://img.shields.io/badge/Android-8%20and%20up-0E5FA8?style=flat-square&labelColor=000000&color=0E5FA8"></picture></a>
  <a href="https://play.google.com/store/apps/details?id=com.nic.lgpower"><picture><source media="(prefers-color-scheme: dark)" srcset="https://img.shields.io/badge/webOS-every%20version-0B7A55?style=flat-square&labelColor=2B2B2B&color=0B7A55"><img alt="Works on every webOS version" src="https://img.shields.io/badge/webOS-every%20version-0B7A55?style=flat-square&labelColor=000000&color=0B7A55"></picture></a>
  <a href="LICENSE"><picture><source media="(prefers-color-scheme: dark)" srcset="https://img.shields.io/github/license/Nicsilver/LGPower?label=licence&style=flat-square&labelColor=2B2B2B&color=5B2EA6"><img alt="Licence: AGPL-3.0" src="https://img.shields.io/github/license/Nicsilver/LGPower?label=licence&style=flat-square&labelColor=000000&color=5B2EA6"></picture></a>
</p>

<details>
<summary><b>Everything it does</b></summary>

- **Every webOS version**, including the 2025 and 2026 sets (webOS 25 and 26) that quietly broke pairing for most remote apps
- **Power** over the network: Wake-on-LAN turns the TV on from standby, and the status dot follows the TV's real power state. Hold the button to send the IR power code when Wi-Fi can't reach it.
- **Several TVs**: tap the name at the top to switch or add one. Each TV keeps its own pairing, shortcuts and layout.
- **Arrows, OK, Back, Home, Input and Mute**, with hold to repeat on the arrows
- **Volume and brightness** as sliders that follow the TV. Brightness can be swapped for channel buttons.
- **App shortcuts**: up to eight, picked from the apps on your TV
- **Touchpad**: drag from the button to move the pointer, or hold it to lock a full-screen pad
- **Keyboard**: type and send, or let every letter go straight to the TV, with Backspace and Enter. Works in the TV's search and browser.
- **Media keys** (rewind, play, pause, forward) and the four colour keys
- **Numpad** with channels, OK, LIST, Guide, Info, subtitles, Exit and Live TV
- **Picture mode, sound mode and input** pickers, and a Screen Off that blanks the panel while the TV stays on
- **Seven layouts**, and a button editor you can switch on under Settings › Advanced › Experimental features
- **Home screen widgets** for Power, Screen Off, OK and any app shortcut
- **Eight themes**, plus an editor for your own with a live preview
- **Service menu** (Settings › Advanced): EZ-Adjust and IN-Start over Wi-Fi, or over IR on a phone with a blaster. Careful in there.
- **Keep screen on** for a spare phone used as the remote, with a warning about OLED burn-in
- A short **guided tour** after setup, replayable from Settings › About

</details>

<details>
<summary><b>Setup</b></summary>

1. Put the phone on the same network as the TV. A TV connected to the phone's own hotspot works too.
2. Open the app. It searches the network and lists the TVs it finds.
3. Tap your TV, accept the pairing prompt on the TV screen, and give the TV a name.

Pairing is remembered, so later commands connect instantly. If the TV sits on another VLAN, or is wired through a dongle that discovery can't see, use **Enter IP address manually** on the setup screen. Across VLANs the phone needs to reach the TV on TCP port 3001, and Wake-on-LAN only crosses the boundary if your router forwards it.

</details>

<details>
<summary><b>If the TV doesn't turn on</b></summary>

The TV needs **Turn on via Wi-Fi** enabled: Settings › General › Devices › External Devices › TV On With Mobile. On 2025 and newer sets it is Support › IP control settings › Wake on LAN.

If waking only works for a few minutes after switching the TV off, also enable Quick Start+ (Always Ready on 2022 and newer models) so the network stays awake in standby.

</details>

<details>
<summary><b>What you need</b></summary>

- An LG webOS TV and an Android phone on the same network. Developed against a C4, confirmed by users on C3, C4, C6, G5 and older LCD sets.
- An IR blaster on the phone is optional. It only backs the power fallback and the IR service menu.

</details>

<details>
<summary><b>Build from source</b></summary>

```bash
./gradlew assembleDebug
```

Requires JDK 17 or newer. `tools/faketv` is a fake webOS TV for developing against an emulator without a real set.

</details>

LG Power is an independent hobby project. It is not affiliated with, endorsed by, or connected to LG Electronics. LG and webOS are trademarks of LG Electronics Inc.

The licence is [AGPL-3.0](LICENSE). The [privacy policy](https://nicsilver.github.io/LGPower/privacy.html) is short. There is also an [iPhone version](https://github.com/Nicsilver/Tiny-TV-Remote).
