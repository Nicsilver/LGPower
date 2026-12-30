# faketv: a fake LG webOS TV for the emulator

A stand-in for a real webOS TV so LG Power can be driven end to end on an Android
emulator with no TV on the network. Used for the Play Store screenshots and the app-tour
video, and handy for poking at UI without walking to the living room.

`faketv.py` speaks enough SSAP (the webOS websocket protocol) that the app pairs, shows
a green connection dot, reads volume, brightness, picture mode, sound mode, inputs and
the app list, and sees its own commands change that state. Every handler carries a
comment pointing at the exact `WebOsClient.kt` line that parses the reply, so if the app
changes, the fake can be kept honest.

## What it serves

| Port | What | Notes |
|---|---|---|
| 3001 | `wss://` SSAP command socket | self-signed cert, generated on first run (the app trusts any cert) |
| 3001 `/pointer` | pointer input socket | d-pad, OK, volume keys arrive here as `type:button` frames and are logged |
| 3002 | `http://` app icons | 128x128 PNGs with two-letter labels, generated on first run |
| 3002 `/desc.xml` | UPnP device description | carries `<UDN>uuid:...</UDN>`, which the app fingerprints a TV by |
| udp 1900 | SSDP responder | answers an M-SEARCH for the webOS second-screen service with the description's address; `--udn`, `--ssdp-bind`, `--ssdp-port`, `--no-ssdp` |

Handled URIs: register (any client key is accepted, no pairing prompt), `getPowerState`
subscription, `getVolume` subscription and `setVolume` / `volumeUp` / `volumeDown` /
`setMute`, `getSystemSettings` / `setSystemSettings` for picture and sound, the
`createAlert` / `closeAlert` luna trick the app uses to write settings, `getExternalInputList`
/ `switchInput`, `system.launcher/launch`, `insertText` / `deleteCharacters` / `sendEnterKey` / `registerRemoteKeyboard` (see below), `getSystemInfo`, `getCurrentSWInformation`, `getForegroundAppInfo`, `listLaunchPoints` (12 apps),
`turnOffScreen` / `turnOnScreen` / `system/turnOff` (with the real Active to Active
Standby transition timing), and `connectionmanager/getinfo`. Anything else gets
`returnValue: true` and an `UNHANDLED URI` log line.

## Run it

```
cd tools/faketv
python faketv.py --host 10.0.2.2
```

Needs Python 3.11 with `websockets` and `Pillow`, and `openssl` on the PATH (Git for
Windows ships one). `--host` only controls the hostname baked into icon URLs; the emulator
reaches the host machine at `10.0.2.2`. `--port` and `--icon-port` exist if 3001 or 3002
are taken.

`--bind <address>` listens on one address instead of 0.0.0.0. The apps always dial port 3001, so a second copy (the phonelab runner does this on its own) binds the PC's LAN address next to one on 0.0.0.0 and the device is pointed at that address.

SSDP binds `127.0.0.1:1900` with address reuse, because the emulator's `10.0.2.2` arrives on the host's loopback and
Windows' own SSDP service already holds the wildcard and loopback address on 1900. If another process wins the
port the fake logs it and runs on without SSDP; the app then sees no UDN, as for a TV saved without one.
Multicast from the emulator never reaches the host, so only the app's unicast ask to `10.0.2.2` is answered.

If it fails to bind, a previous copy is still running. Find the PID with
`netstat -ano | findstr :3001` and stop that PID. Never kill by image name.

`python selftest.py` spawns its own server, runs register, getVolume, listLaunchPoints,
the pointer socket and an icon fetch, then stops that child by PID. Run it after touching
`faketv.py`. If a stray server is already on 3001 the selftest talks to that one instead
and the icon fetch fails, which is the hint.

`--extra-apps 70` reports that many apps on top of the usual 12, some with long names and light icons.

`--model OLED55B9SLA` changes the `modelName` in `getSystemInfo` (default a C4), which decides the app's picture mode list. `--os-release 11.1.0` is the webOS version in the `hello` reply, which tells a 2026 6-series OLED from a 2016 one, and `--picture-mode personalized` is the mode the TV starts in.

### Volume and picture flags

Each picture mode keeps its own backlight level. `--mode-delay <ms>` makes reads give the old mode
and level for that long after a switch, like a set that needs a moment. Subscriptions to `getVolume`
and `getSystemSettings` are pushed every change; `--no-level-push` stops that. `--tv-remote-file <path>`
is the TV's own remote: write lines of `volume <n>`, `mute on|off`, `backlight <n>` or `picture <mode>`
to it.

`--level-delays 150,10,60` makes each volume or backlight write take that long, cycling through the
list, before it is applied and answered. Writes sent on top of each other then finish out of order, so
an app that does not send them one at a time can end a drag on an older level.

### webOS 1 mode

`--webos1` behaves like a 2014 set on webOS 1.4: `getPowerState`, `turnOffScreen`, `turnOnScreen`,
`getSystemSettings`, `setSystemSettings`, `createAlert` and `closeAlert` answer
`{"type":"error","error":"404 no such service or method","payload":{}}`, and `getSystemInfo` reports
a 55UB850V-ZA. `deleteCharacters` takes one character per call whatever `count` says, and the
greeting names webOS 1.4.0 unless `--os-release` is given. `system/turnOff` pushes nothing: a second later the open command sockets stop
answering and new ones are refused. Restart the fake to turn that TV back on, or run it with
`--wake-delays` and wake it from the app.

### Play state flags

The `com.webos.media/getForegroundAppInfo` subscription, which the Play/Pause button goes by, answers
an empty list unless `--play-state playing|paused|unloaded|starting|loaded` is given. `--media-deny`
rejects it with a 401 error. `--media-file <path>` changes it while running: write `<state|none> [appId]`
to that file and the new report is pushed. PLAY and PAUSE pointer keys are logged but do not change it.
`--app-file <path>` does the same for which app is in front (`com.webos.applicationManager/getForegroundAppInfo`):
write an app id to the file. A `launch` pushes it too.

### Keyboard flags

`--kbd-focus field|none|cycle` sets what `registerRemoteKeyboard` reports: a focused text
field (default), none (the sheet shows "Select a text field on the TV first"), or flipping
every 5 s. The first reply and the pushes carry `{"subscribed":true,"currentWidget":{"focus":true,"contentType":"text","cursorPosition":n,
"surroundingTextLength":n,...},"focusChanged":true}`. `--kbd-deny write|all` answers
`insertText`, `deleteCharacters` and `sendEnterKey` (and with `all` the subscription too) with
the 401 frame webOS 26 is suspected to send: `{"type":"error","id":..,"error":"401
insufficient permissions","payload":{}}`.

`--kbd-quirk bool|need-sub` and `--kbd-luna works` mimic the other suspected webOS 26 failures:
`bool` rejects a non-boolean `replace` with `returnValue:false`, `need-sub` answers `insertText` OK
but only types while someone holds the `registerRemoteKeyboard` subscription, and `works` lets the
createAlert `onclose` route run the IME `insertText` (the 401 fallback in the app). `--sw-deny`
makes `getCurrentSWInformation` answer the 401 frame, `--sw-minor` changes the version it reports
(restart the fake to simulate a firmware update). `system.launcher/open` logs `OPEN target=...`
and puts the browser in front.

The focused field is real: `insertText` appends to it, `deleteCharacters` takes `count`
backspaces off its end the way the C4 does (a flag, a skin-toned or a joined emoji goes in one,
loose accents one by one), the reported length counts UTF-16 units like the C4's, `sendEnterKey` logs `SUBMIT '<text>'`, every change logs
`FIELD '<text>'` and pushes a focus frame with the new length. `--kbd-out <file>` also writes
the text to a file, so a test can compare it with what was typed. `--kbd-delay <ms>` answers
the three calls late, like a slow TV. `--kbd-control <file>` changes things while running:
write lines to that file (it is removed once read): `deny=write` (refuses typing) or
`deny=none`, `focus=none` or `focus=field`, `hidden=1` (a password field: no text length), `delay=300`, `text=<field contents>`,
`move=<contents>` (focus goes straight to another field: the C4 repeats the old field with
`focusChanged:true`, then reports the new one, with no `focus:false` between), `max=5` (a field
with a maxlength) or `url=1` (the browser's address bar, which also claims `focusChanged:true`
after every backspace), `power=Active Standby` (the reported power state) or `quietpower=Active`
(the same without telling the subscribers).

### Touchpad timing flags

`--timeline <file>` appends one line per pointer frame and SSAP request with a millisecond
wall clock (`<unix time> ptr move <dx> <dy> <port>`, `ptr-open`, `ptr-close`, `cmd <type> <uri>`),
so gaps in a long touchpad drag can be lined up against what else happened. Move frames then
stay out of the console log. `--drop-cmd-every <s>` aborts every open command socket at that
interval and leaves the pointer socket alone, like a Wi-Fi blip that only hits the command
connection. `--reg-delay <ms>` holds the `register` and `getPointerInputSocket` replies by that long,
like a slow 2025 webOS 25 entry set whose handshake takes a while. `--hang-new-every <n>` holds
every nth new websocket connection (command or pointer) for about 10 s before the handshake
completes, like the C4's occasional hung connect; the timeline gets a `conn-hang` line when it
does. A continuous drag for either: a `monkey -f` script of `DispatchPointer` moves
10 ms apart, which `input swipe` can't do without lifting the finger.

## Point the app at it

Skip discovery by seeding the app's `webos` preferences on a debug build. The values only
have to be non-empty; the fake accepts any client key.

```
adb -s emulator-5574 shell "run-as com.nic.lgpower sh -c 'cat > shared_prefs/webos.xml'" <<'EOF'
<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map>
    <string name="tv_ip">10.0.2.2</string>
    <string name="tv_mac">AA:BB:CC:DD:EE:FF</string>
    <string name="client_key">faketv-key-123</string>
    <int name="last_seen_version" value="33" />
</map>
EOF
adb -s emulator-5574 shell am force-stop com.nic.lgpower
adb -s emulator-5574 shell am start -n com.nic.lgpower/.MainActivity
```

Set `last_seen_version` to the current versionCode so the what's-new sheet does not pop
up over the first screenshot. Force-stop before relaunching if the app was already
running, otherwise it keeps the dead socket from before the server started.

Wake-on-LAN cannot reach the host from the emulator, so the "TV off" path in the app
still works (the fake answers `launch` while in standby) but nothing is actually woken.

## Screenshots

`capture.sh` wraps the adb input and screencap calls. Set the serial and an output dir:

```
export ANDROID_SERIAL=emulator-5574 OUT=/tmp/shots
./capture.sh tap 802 632 2          # keyboard button, wait 2 s
./capture.sh text "planet%searth"
./capture.sh 04_keyboard            # -> /tmp/shots/04_keyboard.png
```

Coordinates are for the 1080x2400 pixel_6 AVD the emulator skill creates. If the AVD has
a `wm size` override, reset it first (`adb shell wm size reset; adb shell wm density reset`).

For a clean status bar (12:00, Wi-Fi, battery, nothing else) put SystemUI in demo mode:

```
adb shell settings put global sysui_demo_allowed 1
adb shell am broadcast -a com.android.systemui.demo -e command enter
adb shell am broadcast -a com.android.systemui.demo -e command clock -e hhmm 1200
adb shell am broadcast -a com.android.systemui.demo -e command battery -e level 100 -e plugged false
adb shell am broadcast -a com.android.systemui.demo -e command network -e wifi show -e level 4 -e fully true
adb shell am broadcast -a com.android.systemui.demo -e command network -e mobile hide
adb shell am broadcast -a com.android.systemui.demo -e command notifications -e visible false
```

The upstream Play Store assets under `store/` are not included in this fork. The helper scripts remain for contributors: `store/screenshots/_frame.py` turns raw 1080x2400 captures into 1080x1920 Play
frames, driven by `store/screenshots/_captions.json` (single phone, three-phone fan, or
three-phone row). `python _frame.py <raw_dir> <out_dir>`.

## Things that bit

- The touchpad locks when the Touchpad button is held still for 1 s. A swipe with the
  same start and end point and a 1400 ms duration does it. Moving cancels the lock and the
  overlay closes on release.
- A picker selection closes its own sheet, so an extra BACK after it quits the app. The
  keyboard sheet stays open after Send; BACK hides the keyboard and a second BACK closes it.
- The numpad and colour row close with the same button that opened them, or a tap
  outside; give them 2 s.
- Record video with `scrcpy -s <serial> --no-playback --record=out.mp4 --time-limit=34`.
  `adb shell screenrecord` stops early when the app is backgrounded.
- After reinstalling the APK, existing home screen widgets keep their old click target
  until the launcher refreshes them. Re-add the widget rather than tapping the stale one.
- Trampoline activities that finish after async work must not use `Theme.NoDisplay`
  (crash on resume). `Theme.Translucent.NoTitleBar` is the one that works.

## App-tour video

The rendered `store/video/` files are not included in this fork; the recorder and producer scripts remain.

`rec_tour.sh` drives a ~40 s scripted tour (d-pad, sliders, touchpad, keyboard, numpad,
colour row, pickers, shortcuts, theme switch, screen off) while scrcpy records, and logs
every tap and swipe with a timestamp. `produce.py` turns that into the 1080x1920 clip in
`store/video/`: title card, phone in a bezel on a dark glow, a caption per section, an
white pulse on every tap and a ring that travels along drags (injected taps are invisible
to Android's own "show touches", so they are drawn in post from the tap log), a theme
montage cut in at the "montage" mark from the stills in `store/video/themes/`, and an end
card. Taps are sent as 130 ms presses so the app's pressed state renders; typing taps the
Gboard keys so each letter gets a pulse; recording and output are 60 fps.

```
export ANDROID_SERIAL=emulator-5574 OUT=/tmp/tour
bash rec_tour.sh                       # writes tour_raw.mp4, marks.txt, taps.txt in $OUT
python produce.py /tmp/tour/tour_raw.mp4 /tmp/tour/marks.txt /tmp/tour/tour_produced.mp4 ../../store/video/themes
```

Before recording: theme on Dark, `last_seen_version` in the prefs equal to the current
versionCode (or the what's-new sheet sits over the first section), and a freshly started
faketv so the power state is Active. `LAG` in `produce.py` is the delay between the script's
clock and scrcpy actually capturing; 0.72 s measured here (sample the d-pad wedge
brightness in the raw video and compare with the hold's time in taps.txt), re-measure if
captions or pulses drift.

Slider drags in the video are not touch input at all: debug builds of the app listen for
`am broadcast -a com.nic.lgpower.DEMO_DRAG --es pill volume --ei from 18 --ei to 90 --ei ms 700`
(`pill` is `volume` or `brightness`) and animate the pill with a decelerate curve, sending
the real setVolume / brightness calls as they go. `adb input swipe` emits too few move
events to look smooth, and raw `sendevent` needs root and is too slow per event.
`qr_play.png` is the Play-listing QR used on the end card.
