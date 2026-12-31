#!/usr/bin/env python3
"""Fake LG webOS TV server for exercising the LGPower remote app (com.nic.lgpower)
on an emulator with no real TV attached.

Every handler below is checked against the exact line in WebOsClient.kt that
parses the corresponding reply, so field names/shapes match what the app reads
rather than what a real webOS TV happens to return. File reference:
C:\\Programming\\LGPowerWidget\\app\\src\\main\\java\\com\\nic\\lgpower\\WebOsClient.kt

Usage:
    python faketv.py --host 10.0.2.2

--host controls only the hostname baked into icon URLs handed back from
listLaunchPoints (the emulator reaches the host machine at 10.0.2.2). The
pointer-socket URL is derived from the Host header of the connecting client,
so it works unmodified whether the app dials in via 10.0.2.2, localhost, or
a LAN IP.
"""
import argparse
import asyncio
import json
import os
import shutil
import socket
import ssl
import struct
import subprocess
import sys
import time
from collections import defaultdict
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

import websockets
from PIL import Image, ImageDraw, ImageFont

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
CERT_FILE = os.path.join(SCRIPT_DIR, "cert.pem")
KEY_FILE = os.path.join(SCRIPT_DIR, "key.pem")
ICON_DIR = os.path.join(SCRIPT_DIR, "icons")

CLIENT_KEY = "faketv-key-123"
TV_PORT = 3001  # WebOsClient.kt:896 `const val TV_PORT = 3001`

GET_VOLUME_URI = "ssap://audio/getVolume"
GET_POWER_STATE_URI = "ssap://com.webos.service.tvpower/power/getPowerState"
MEDIA_URI = "ssap://com.webos.media/getForegroundAppInfo"
APP_URI = "ssap://com.webos.applicationManager/getForegroundAppInfo"


# ── logging ──────────────────────────────────────────────────────────────────

def log(msg: str) -> None:
    print(f"[{time.strftime('%H:%M:%S')}] {msg}", flush=True)


# --timeline: one line per pointer frame and SSAP request with a millisecond wall clock,
# so gaps in a continuous touchpad drag can be lined up against what else was going on
TIMELINE = None

# --reg-delay / --hang-new-every: a slow set (2025 webOS 25 entry model) and the C4's
# occasional connection that accepts and then goes quiet for ~10 s.
REG_DELAY = 0.0
HANG_NEW_EVERY = 0
HANG_SECONDS = 10.0
_new_conns = 0


def timeline(kind: str, detail: str) -> None:
    if TIMELINE is not None:
        TIMELINE.write(f"{time.time():.3f} {kind} {detail}\n")
        TIMELINE.flush()


def _compact(obj) -> str:
    s = json.dumps(obj, separators=(",", ":"))
    return s if len(s) <= 200 else s[:200] + "..."


# ── in-memory TV state ───────────────────────────────────────────────────────

class TvState:
    def __init__(self):
        # --level-delays: seconds each volume or settings write takes, in turn, so a later one can finish first
        self.level_delays = []
        self.level_writes = 0
        self.volume = 18
        self.muted = False
        self.sound_output = "tv_speaker"
        # each picture mode keeps a backlight level of its own
        self.brightness_by_mode = {"vivid": 100, "normal": 80, "eco": 55, "cinema": 40, "sports": 90,
                                   "game": 65, "filmMaker": 30, "expert1": 70, "expert2": 35}
        # --mode-delay: seconds after a mode change during which reads still give the old mode and level
        self.mode_delay = 0.0
        self.stale_picture = None
        # --no-level-push: a TV that answers a volume or settings subscription once and never again
        self.level_push = True
        # WebOsClient.kt:1191 shows "expert1" ("Expert (Bright Room)") is a
        # real picture-mode id the app's picker offers, used as the initial value.
        self.picture_mode = "expert1"
        self.model = "OLED65C4PUA"
        self.os_release = "9.2.2"
        self.sound_mode = "standard"
        self.current_input = "HDMI_1"
        # "Screen Off" is a value of the *same* state field webOS reports for
        # power, not a separate flag — WebOsClient.kt:452 `val screenOff get() = state == "Screen Off"`.
        self.power_state = "Active"
        self.power_processing = None
        # Standby with the network chip asleep: every command socket is refused until
        # a Wake-on-LAN packet arrives (only when --wake-delays is given).
        self.off = False
        self.mac_address = "AA:BB:CC:DD:EE:FF"
        # A real TV reports the MAC of both interfaces whichever one is plugged in;
        # --wired makes this one the live interface instead of Wi-Fi.
        self.other_mac = "20:3D:BD:DE:49:12"
        self.wired = False
        self.ip_address = "192.168.1.50"
        # IME state behind registerRemoteKeyboard: whether the TV has a text field focused
        # and what is typed into it so far.
        self.kbd_focus = True
        self.kbd_text = ""
        # seconds before insertText / deleteCharacters / sendEnterKey are answered
        self.kbd_delay = 0.0
        # a deleteCharacters sooner than this many seconds after the last one is answered but not applied
        self.kbd_drop_under = 0.0
        self.kbd_deleted_at = 0.0
        # a password field: the frames carry no text length
        self.kbd_hidden = False
        # the focused field's maxlength, 0 for none
        self.kbd_max = 0
        # the browser's address bar rather than a field in a page
        self.kbd_url = False
        # where the focused field's text is written after every change, when --kbd-out is given
        self.kbd_out = ""
        # none: the IME service answers everything; write: insertText / deleteCharacters /
        # sendEnterKey get a 401; all: registerRemoteKeyboard does too.
        self.kbd_deny = "none"
        # none | bool (insertText rejects a non-boolean replace) | need-sub (insertText answers OK but
        # the text only lands while some client holds a registerRemoteKeyboard subscription)
        self.kbd_quirk = "none"
        # works: the createAlert onclose route can run luna://com.webos.service.ime/insertText
        self.kbd_luna = "none"
        # webOS 26 refuses getCurrentSWInformation with a permission error
        self.sw_deny = False
        self.sw_minor = "40.43"
        self.foreground = "com.webos.app.browser"
        # playing / paused / unloaded / starting / loaded, or None for nothing loaded
        self.play_state = None
        self.media_app = "youtube.leanback.v4"
        self.media_deny = False
        # ok / deny / ignore: what a launch of the factory menu app does
        self.factory = "ok"
        # webOS 1.x (2014 sets): the calls in WEBOS1_MISSING do not exist
        self.webos1 = False

    @property
    def brightness(self):
        return self.brightness_by_mode.get(self.picture_mode, 50)

    @brightness.setter
    def brightness(self, level):
        self.brightness_by_mode[self.picture_mode] = level


STATE = TvState()
ALERTS: dict[str, dict] = {}
_alert_seq = 0

# uri -> {(websocket, sub_id)}; CONN_SUBS mirrors it per-connection so we can
# clean up on close/unsubscribe (unsubscribe messages carry no uri — WebOsClient.kt:285
# `ws?.send(JSONObject().put("id", id).put("type", "unsubscribe").toString())`).
SUBSCRIPTIONS: dict[str, set] = defaultdict(set)
CONN_SUBS: dict[object, dict] = defaultdict(dict)
# (websocket, sub_id) -> the query of a settings subscription, which its pushes answer
SETTINGS_QUERIES: dict[tuple, dict] = {}
SETTINGS_URI = "ssap://settings/getSystemSettings"


class Config:
    def __init__(self, host, port, icon_port):
        self.host = host
        self.port = port
        self.icon_port = icon_port


CONFIG = Config("10.0.2.2", TV_PORT, 3002)


# ── app / icon catalog ───────────────────────────────────────────────────────
# id/title pairs per the task spec; icon files generated at startup with Pillow.
LAUNCH_POINTS_SRC = [
    ("netflix", "Netflix", "netflix", "N", "#E50914"),
    ("youtube.leanback.v4", "YouTube", "youtube", "YT", "#FF0000"),
    ("com.disney.disneyplus-prod", "Disney+", "disneyplus", "D+", "#113CCF"),
    ("amazon", "Prime Video", "primevideo", "PV", "#00A8E1"),
    ("com.hbo.hbomax", "HBO Max", "hbomax", "HM", "#5B2A8C"),
    ("com.apple.appletv", "Apple TV", "appletv", "TV", "#2B2B2B"),
    ("spotify-beehive", "Spotify", "spotify", "SP", "#1DB954"),
    ("cdp-30", "Plex", "plex", "PX", "#E5A00D"),
    ("com.stremio.tv", "Stremio", "stremio", "ST", "#7B5BF5"),
    ("twitch", "Twitch", "twitch", "TW", "#9146FF"),
    ("com.webos.app.browser", "Browser", "browser", "BR", "#4C8BF5"),
    ("com.webos.app.lgchannels", "LG Channels", "lgchannels", "LG", "#A50034"),
]


# Names for --extra-apps: real webOS ids where the app colours them by brand, and icons in colours
# that are hard to put white text on
EXTRA_APPS = [
    ("viaplay.tvapp", "Viaplay", "#E4173E"), ("com.skyshowtime.skyshowtime", "SkyShowtime", "#3D2A8F"),
    ("com.mb.jellyfin", "Jellyfin", "#00A4DC"), ("crunchyroll.leanback.v4", "Crunchyroll", "#F47521"),
    ("dk.tv2.play", "TV 2 Play", "#FFDD00"), ("drtv.webos", "DRTV", "#111111"), ("tv.rakuten", "Rakuten TV", "#BF0000"),
    ("com.example.white", "Arte", "#F5F5F5"), ("com.example.yellow", "Pluto TV", "#FFF200"),
    ("com.example.cyan", "Amazon Prime Video Kids", "#00E5FF"), ("com.example.lime", "Molotov", "#B6FF00"),
]


def add_extra_apps(count: int):
    for i in range(count):
        if i < len(EXTRA_APPS):
            app_id, title, color = EXTRA_APPS[i]
        else:
            app_id, title = f"com.example.app{i}", f"Channel app {i}"
            color = "#%02X%02X%02X" % ((i * 67) % 256, (i * 131) % 256, (i * 29) % 256)
        LAUNCH_POINTS_SRC.append((app_id, title, f"extra{i}", title[:2].upper(), color))


def icon_url(icon_file: str) -> str:
    return f"http://{CONFIG.host}:{CONFIG.icon_port}/icon/{icon_file}.png"


def build_launch_points():
    points = []
    for app_id, title, icon_file, _label, _color in LAUNCH_POINTS_SRC:
        url = icon_url(icon_file)
        points.append({
            "id": app_id,
            "title": title,
            "icon": url,
            "largeIcon": url,
            "visible": True,
        })
    return points


LAUNCH_POINTS = build_launch_points()


# ── icon generation (Pillow) ─────────────────────────────────────────────────

def _load_font(size: int):
    candidates = [
        r"C:\Windows\Fonts\arialbd.ttf",
        r"C:\Windows\Fonts\segoeuib.ttf",
        r"C:\Windows\Fonts\arial.ttf",
    ]
    for path in candidates:
        if os.path.isfile(path):
            return ImageFont.truetype(path, size)
    return ImageFont.load_default()


def generate_icons():
    os.makedirs(ICON_DIR, exist_ok=True)
    font = _load_font(48)
    for _app_id, _title, icon_file, label, color in LAUNCH_POINTS_SRC:
        path = os.path.join(ICON_DIR, f"{icon_file}.png")
        if os.path.isfile(path):
            continue
        size = 128
        img = Image.new("RGB", (size, size), color)
        draw = ImageDraw.Draw(img)
        draw.rounded_rectangle([0, 0, size - 1, size - 1], radius=26, fill=color)
        bbox = draw.textbbox((0, 0), label, font=font)
        w, h = bbox[2] - bbox[0], bbox[3] - bbox[1]
        draw.text(((size - w) / 2 - bbox[0], (size - h) / 2 - bbox[1]),
                   label, font=font, fill="#FFFFFF")
        img.save(path, "PNG")
    log(f"icons ready in {ICON_DIR}")


# ── icon HTTP server (port 3002) ─────────────────────────────────────────────

class IconHTTPHandler(BaseHTTPRequestHandler):
    def do_GET(self):
        if self.path.split("?", 1)[0] == "/desc.xml":
            data = device_description().encode()
            self.send_response(200)
            self.send_header("Content-Type", "text/xml")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)
            return
        if not self.path.startswith("/icon/"):
            self.send_response(404)
            self.end_headers()
            return
        filename = os.path.basename(self.path[len("/icon/"):].split("?", 1)[0])
        filepath = os.path.join(ICON_DIR, filename)
        if not os.path.isfile(filepath):
            self.send_response(404)
            self.end_headers()
            return
        with open(filepath, "rb") as f:
            data = f.read()
        self.send_response(200)
        self.send_header("Content-Type", "image/png")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def log_message(self, fmt, *args):
        log(f"[http] {self.address_string()} {fmt % args}")


# ── SSDP: what the app's TvDiscovery asks a TV for ────────────────────────────
# TvDiscovery.kt `ssdpSearch` sends an M-SEARCH for the webOS second-screen service, reads the
# LOCATION header of the reply and takes the <UDN> from the document behind it (`udnFrom`).
# The app also asks one address directly (`fingerprint`), which is how a TV the multicast
# cannot reach, such as this one from the emulator, is recognised.

SSDP_ST = "urn:lge-com:service:webos-second-screen:1"
UDN = "faketv-0000-0000-0000-000000000001"


def device_description() -> str:
    return (
        '<?xml version="1.0"?><root xmlns="urn:schemas-upnp-org:device-1-0"><device>'
        "<deviceType>urn:schemas-upnp-org:device:Basic:1</deviceType>"
        "<friendlyName>[LG] webOS TV (fake)</friendlyName><manufacturer>LG Electronics</manufacturer>"
        f"<UDN>uuid:{UDN}</UDN></device></root>"
    )


def start_ssdp_responder(bind: str, port: int):
    import threading

    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    try:
        sock.bind((bind, port))
    except OSError as e:
        log(f"[ssdp] cannot bind {bind}:{port} ({e}); the app will not get a UDN from this fake")
        return
    if bind == "0.0.0.0":
        mreq = struct.pack("4sl", socket.inet_aton("239.255.255.250"), socket.INADDR_ANY)
        sock.setsockopt(socket.IPPROTO_IP, socket.IP_ADD_MEMBERSHIP, mreq)

    def loop():
        while True:
            data, addr = sock.recvfrom(2048)
            text = data.decode(errors="replace")
            if not text.startswith("M-SEARCH") or not any(st in text for st in (SSDP_ST, "ssdp:all", "upnp:rootdevice")):
                continue
            reply = (
                "HTTP/1.1 200 OK\r\nCACHE-CONTROL: max-age=1800\r\nEXT:\r\n"
                f"LOCATION: http://{CONFIG.host}:{CONFIG.icon_port}/desc.xml\r\n"
                f"ST: {SSDP_ST}\r\nUSN: uuid:{UDN}::{SSDP_ST}\r\nSERVER: faketv\r\n\r\n"
            )
            sock.sendto(reply.encode(), addr)
            log(f"[ssdp] answered M-SEARCH from {addr[0]}")

    threading.Thread(target=loop, daemon=True).start()
    log(f"[ssdp] answering on udp {bind}:{port} as uuid:{UDN}")


def start_icon_server(port: int, bind: str = "0.0.0.0"):
    server = ThreadingHTTPServer((bind, port), IconHTTPHandler)
    import threading
    t = threading.Thread(target=server.serve_forever, daemon=True)
    t.start()
    log(f"icon http server on 0.0.0.0:{port}")
    return server


# ── self-signed cert ─────────────────────────────────────────────────────────

def ensure_cert():
    if os.path.isfile(CERT_FILE) and os.path.isfile(KEY_FILE):
        return
    openssl = shutil.which("openssl") or r"C:\Program Files\Git\usr\bin\openssl.exe"
    if not (openssl == "openssl" or os.path.isfile(openssl)):
        raise RuntimeError("openssl not found on PATH or at the Git Bash fallback path")
    cmd = [
        openssl, "req", "-x509", "-newkey", "rsa:2048", "-nodes",
        "-keyout", KEY_FILE, "-out", CERT_FILE, "-days", "365", "-subj", "/CN=faketv",
    ]
    log(f"generating self-signed cert via {openssl}")
    subprocess.run(cmd, check=True, capture_output=True)


# ── settings mutation shared by ssap://settings/setSystemSettings and the
#    luna://com.webos.settingsservice/setSystemSettings alert trick ──────────

def apply_settings(category: str, settings: dict):
    if category == "picture":
        if "pictureMode" in settings and settings["pictureMode"] != STATE.picture_mode:
            switch_picture_mode(settings["pictureMode"])
        if "backlight" in settings:
            try:
                STATE.brightness = max(0, min(100, int(settings["backlight"])))
                STATE.stale_picture = None
                push_settings()
            except (TypeError, ValueError):
                pass
    elif category == "sound":
        if "soundMode" in settings:
            STATE.sound_mode = settings["soundMode"]


def switch_picture_mode(mode: str):
    before = (STATE.picture_mode, STATE.brightness)
    STATE.picture_mode = mode
    log(f"[picture] mode={mode} backlight={STATE.brightness}")
    if not STATE.mode_delay:
        push_settings()
        return
    STATE.stale_picture = stale = STATE.stale_picture or before

    def caught_up():
        # A later switch or a backlight write ends this wait early
        if STATE.stale_picture is stale and STATE.picture_mode == mode:
            STATE.stale_picture = None
            push_settings()

    asyncio.get_running_loop().call_later(STATE.mode_delay, caught_up)


def push_settings():
    """Tell the picture settings subscribers what a read would give now."""
    if not STATE.level_push:
        return
    for (ws, sub_id), query in list(SETTINGS_QUERIES.items()):
        if query.get("category") == "picture":
            asyncio.create_task(push_one(ws, sub_id, h_get_system_settings(query, ws)))


async def push_one(ws, sub_id, payload):
    try:
        await ws.send(json.dumps({"type": "response", "id": sub_id, "payload": {"returnValue": True, **payload}}))
    except websockets.ConnectionClosed:
        SETTINGS_QUERIES.pop((ws, sub_id), None)


def tv_remote(command: str, value: str):
    """What someone does with the TV's own remote: volume <n>, mute on|off, backlight <n>, picture <mode>."""
    log(f"[remote] {command} {value}")
    if command in ("volume", "mute"):
        if command == "volume":
            STATE.volume = max(0, min(100, int(value)))
        else:
            STATE.muted = value == "on"
        asyncio.create_task(push_subscribers(GET_VOLUME_URI))
    elif command == "backlight":
        apply_settings("picture", {"backlight": value})
    elif command == "picture":
        apply_settings("picture", {"pictureMode": value})


async def _tv_remote_file_loop(path: str):
    while True:
        await asyncio.sleep(0.1)
        if not os.path.exists(path):
            continue
        try:
            with open(path) as f:
                lines = f.read().splitlines()
            os.remove(path)
        except OSError:
            continue
        for line in lines:
            if len(line.split()) == 2:
                tv_remote(*line.split())


# ── SSAP / luna handlers ──────────────────────────────────────────────────────
# Each handler: (payload: dict, ws) -> dict merged into {"returnValue": True, ...}

def h_connectionmanager_getinfo(payload, ws):
    live, idle = STATE.mac_address, STATE.other_mac
    wifi, wired = (idle, live) if STATE.wired else (live, idle)
    return {
        "wifiInfo": {"macAddress": wifi},
        "wiredInfo": {"macAddress": wired},
    }


def h_turn_off_screen(payload, ws):
    # WebOsClient.kt:529 `fun turnOffScreen() = execute(...turnOffScreen)`
    STATE.power_state = "Screen Off"
    STATE.power_processing = None
    asyncio.create_task(push_subscribers(GET_POWER_STATE_URI))
    return {}


def h_turn_on_screen(payload, ws):
    # WebOsClient.kt:530 `fun turnOnScreen() = execute(...turnOnScreen)`
    STATE.power_state = "Active"
    STATE.power_processing = None
    asyncio.create_task(push_subscribers(GET_POWER_STATE_URI))
    return {}


async def _simulate_webos1_turn_off():
    # Nothing announces it, and at worst the sockets just stop answering
    await asyncio.sleep(1.0)
    STATE.off = True
    conns = list(OPEN_CONNS)
    for conn in conns:
        SILENT.add(conn)
        conn.transport.pause_reading()
    log(f"[power] webOS 1 standby: {len(conns)} command sockets silent, new ones refused")


async def _simulate_turn_off():
    # Mirrors the observed transition documented at WebOsClient.kt:901-904:
    # "Active"+processing "Request Power Off" -> "Active Standby"+processing
    # "Request/Prepare Active Standby" -> lands on "Active Standby" ~3s later.
    STATE.power_state = "Active"
    STATE.power_processing = "Request Power Off"
    await push_subscribers(GET_POWER_STATE_URI)
    await asyncio.sleep(0.3)
    STATE.power_state = "Active Standby"
    STATE.power_processing = "Request Active Standby"
    await push_subscribers(GET_POWER_STATE_URI)
    await asyncio.sleep(1.3)
    STATE.power_processing = "Prepare Active Standby"
    await push_subscribers(GET_POWER_STATE_URI)
    await asyncio.sleep(1.3)
    STATE.power_processing = None
    await push_subscribers(GET_POWER_STATE_URI)
    if WAKE_DELAYS:
        STATE.off = True
        log("[power] standby, network asleep: refusing sockets until a WoL packet arrives")
        for conn in list(OPEN_CONNS):
            try:
                await conn.close()
            except Exception:
                pass


# ── Wake-on-LAN (only with --wake-delays) ─────────────────────────────────────
# The app sends the magic packet to UDP 9 (WebOsClient.kt sendWakeOnLan), three
# targets per tap, so one wake is scheduled per off-period, not per packet.

WAKE_DELAYS: list[float] = []
OPEN_CONNS: set = set()
_wake_idx = 0
_wake_pending = False


async def _wake(delay: float):
    global _wake_pending
    log(f"[wol] TV comes back in {delay:g}s")
    await asyncio.sleep(delay)
    STATE.off = False
    STATE.power_state = "Active"
    STATE.power_processing = None
    _wake_pending = False
    log("[wol] TV is on")


class _WolProtocol(asyncio.DatagramProtocol):
    def datagram_received(self, data, addr):
        global _wake_idx, _wake_pending
        if len(data) < 102 or data[:6] != b"\xff" * 6:
            return
        mac = ":".join(f"{b:02X}" for b in data[6:12])
        log(f"[wol] magic packet from {addr[0]} for {mac}")
        if mac != STATE.mac_address.upper():
            log("[wol] not the live interface's MAC, ignored")
            return
        if not STATE.off or _wake_pending:
            return
        _wake_pending = True
        delay = WAKE_DELAYS[_wake_idx % len(WAKE_DELAYS)]
        _wake_idx += 1
        asyncio.create_task(_wake(delay))


async def start_wol_listener():
    loop = asyncio.get_running_loop()
    await loop.create_datagram_endpoint(_WolProtocol, local_addr=("0.0.0.0", 9), allow_broadcast=True)
    log(f"[wol] listening on udp/9, wake delays {WAKE_DELAYS} (cycling)")


def h_system_turn_off(payload, ws):
    # WebOsClient.kt:531 `fun turnOff() = execute("ssap://system/turnOff")`
    asyncio.create_task(_simulate_webos1_turn_off() if STATE.webos1 else _simulate_turn_off())
    return {}


def h_get_power_state(payload, ws):
    # WebOsClient.kt:499-503 reads payload.optString("state") and
    # payload.optString("processing") directly (not nested).
    out = {"state": STATE.power_state}
    if STATE.power_processing:
        out["processing"] = STATE.power_processing
    return out


def _volume_payload():
    # WebOsClient.kt:550-556: nested "volumeStatus" wins when present, else
    # falls back to flat "volume"/"muted" — we send both so either path works.
    return {
        "volumeStatus": {
            "volume": STATE.volume,
            "muteStatus": STATE.muted,
            "soundOutput": STATE.sound_output,
            "adjustVolume": STATE.sound_output == "tv_speaker",
        },
        "volume": STATE.volume,
        "muted": STATE.muted,
    }


def h_get_volume(payload, ws):
    return _volume_payload()


def h_set_volume(payload, ws):
    # WebOsClient.kt:574-577 `execute("ssap://audio/setVolume", {"volume": level})`
    if STATE.sound_output != "tv_speaker":
        # A receiver on ARC acks setVolume but only follows the volume keys
        log(f"setVolume ignored (soundOutput={STATE.sound_output})")
        return {}
    try:
        STATE.volume = max(0, min(100, int(payload.get("volume", STATE.volume))))
    except (TypeError, ValueError):
        pass
    asyncio.create_task(push_subscribers(GET_VOLUME_URI))
    return {}


def h_volume_up(payload, ws):
    # Not called directly by the app (it uses the pointer-socket VOLUMEUP key,
    # WebOsClient.kt:539), included per spec for completeness/extension.
    STATE.volume = min(100, STATE.volume + 1)
    asyncio.create_task(push_subscribers(GET_VOLUME_URI))
    return {}


def h_volume_down(payload, ws):
    STATE.volume = max(0, STATE.volume - 1)
    asyncio.create_task(push_subscribers(GET_VOLUME_URI))
    return {}


def h_set_mute(payload, ws):
    # Not called directly (muteToggle() at WebOsClient.kt:541 uses pointer key
    # "MUTE" instead), included per spec for completeness/extension.
    STATE.muted = bool(payload.get("mute", not STATE.muted))
    asyncio.create_task(push_subscribers(GET_VOLUME_URI))
    return {}


def h_get_system_settings(payload, ws):
    # WebOsClient.kt:582-586 (backlight), :672-677 (pictureMode), :722-726
    # (soundMode) all read payload.optJSONObject("settings")?.optString(key).
    category = payload.get("category", "")
    keys = payload.get("keys", []) or []
    settings = {}
    mode, backlight = STATE.stale_picture or (STATE.picture_mode, STATE.brightness)
    for k in keys:
        if k == "backlight":
            settings[k] = str(backlight)
        elif k == "pictureMode":
            settings[k] = mode
        elif k == "soundMode":
            settings[k] = STATE.sound_mode
        elif k == "energySaving":
            settings[k] = "off"
        else:
            settings[k] = ""
    return {"category": category, "settings": settings}


def h_set_system_settings(payload, ws):
    # Not called directly by the app (WRITE_SETTINGS isn't granted to the flat
    # manifest — see the comment above buildRegistration at WebOsClient.kt:89-92
    # and lunaRequest at :687-717 for the alert-based workaround it uses
    # instead). Included as a plain ssap:// handler per spec for completeness.
    category = payload.get("category", "")
    settings = payload.get("settings", {}) or {}
    apply_settings(category, settings)
    return {"category": category, "settings": settings}


def h_get_external_input_list(payload, ws):
    # WebOsClient.kt:645-653 reads payload.optJSONArray("devices"), each with
    # optString("id") and optString("label").
    devices = [
        {"id": "HDMI_1", "label": "PlayStation 5", "port": 1},
        {"id": "HDMI_2", "label": "Apple TV", "port": 2},
        {"id": "HDMI_3", "label": "HDMI 3", "port": 3},
        {"id": "HDMI_4", "label": "HDMI 4", "port": 4},
    ]
    return {"devices": devices}


def h_switch_input(payload, ws):
    # WebOsClient.kt:658-661 `execute("ssap://tv/switchInput", {"inputId": id})`
    input_id = payload.get("inputId")
    if input_id:
        STATE.current_input = input_id
    return {}


FACTORY_APP = "com.webos.app.factorywin"


def h_launch(payload, ws):
    # WebOsClient.kt:729-733; execute() only checks returnValue, no fields parsed.
    app_id = payload.get("id", "")
    log(f"LAUNCH app={app_id!r} params={_compact(payload.get('params'))}")
    if app_id == FACTORY_APP:
        # --factory deny answers like a TV with no such app; ignore says yes and does nothing
        if STATE.factory == "deny":
            raise SsapDenied("404 application not found")
        if STATE.factory == "ignore":
            return {"id": app_id}
    set_foreground(app_id)
    return {"id": app_id}


def h_close(payload, ws):
    app_id = payload.get("id", "")
    log(f"CLOSE app={app_id!r}")
    if STATE.foreground == app_id:
        STATE.foreground = "com.webos.app.browser"
    return {}


KBD_URI = "ssap://com.webos.service.ime/registerRemoteKeyboard"
KBD_WRITE_URIS = tuple(f"ssap://com.webos.service.ime/{name}"
                       for name in ("insertText", "deleteCharacters", "sendEnterKey"))


class SsapDenied(Exception):
    """webOS answers a call the client has no permission for with a type:error frame that
    carries the text in a top-level `error` field and an empty payload (not payload.errorText)."""


_TAKES_SKIN_TONE = [
    (0x261D, 0x261D), (0x26F9, 0x26F9), (0x270A, 0x270D), (0x1F385, 0x1F385), (0x1F3C2, 0x1F3C4), (0x1F3C7, 0x1F3C7),
    (0x1F3CA, 0x1F3CC), (0x1F442, 0x1F443), (0x1F446, 0x1F450), (0x1F466, 0x1F478), (0x1F47C, 0x1F47C),
    (0x1F481, 0x1F483), (0x1F485, 0x1F487), (0x1F48F, 0x1F48F), (0x1F491, 0x1F491), (0x1F4AA, 0x1F4AA),
    (0x1F574, 0x1F575), (0x1F57A, 0x1F57A), (0x1F590, 0x1F590), (0x1F595, 0x1F596), (0x1F645, 0x1F647),
    (0x1F64B, 0x1F64F), (0x1F6A3, 0x1F6A3), (0x1F6B4, 0x1F6B6), (0x1F6C0, 0x1F6C0), (0x1F6CC, 0x1F6CC),
    (0x1F90C, 0x1F90C), (0x1F90F, 0x1F90F), (0x1F918, 0x1F91F), (0x1F926, 0x1F926), (0x1F930, 0x1F939),
    (0x1F93C, 0x1F93E), (0x1F977, 0x1F977), (0x1F9B5, 0x1F9B6), (0x1F9B8, 0x1F9B9), (0x1F9BB, 0x1F9BB),
    (0x1F9CD, 0x1F9CF), (0x1F9D1, 0x1F9DD), (0x1FAC3, 0x1FAC5), (0x1FAF0, 0x1FAF8)]
_EMOJI = [(0x2190, 0x2BFF), (0x3030, 0x303D), (0x3297, 0x3299), (0x1F000, 0x1FAFF)]
_VARIATION = [(0xFE00, 0xFE0F), (0xE0100, 0xE01EF)]
_SKIN_TONE = [(0x1F3FB, 0x1F3FF)]
_REGIONAL = [(0x1F1E6, 0x1F1FF)]


def tv_backspace(text):
    """The text after one backspace in a field of the C4: a flag, a skin-toned or a joined emoji goes in
    one press, loose accents one by one (Chromium's rules, compared with the TV)."""
    def at(i, ranges):
        return i > 0 and any(a <= ord(text[i - 1]) <= b for a, b in ranges)

    def skip_variation(i):
        return i - 1 if at(i, _VARIATION) else i

    n = len(text)
    if n == 0:
        return ""
    i = n - 1
    if at(n, _REGIONAL):
        run = 0
        while at(n - run, _REGIONAL):
            run += 1
        return text[:n - 2] if run % 2 == 0 else text[:n - 1]
    if text[-1] == "\u20e3":
        base = skip_variation(i)
        return text[:base - 1] if base > 0 and text[base - 1] in "0123456789#*" else text[:i]
    if at(n, _SKIN_TONE):
        base = skip_variation(i)
        return text[:base - 1] if at(base, _TAKES_SKIN_TONE) else text[:i]
    elif at(n, _VARIATION):
        if i == 0 or at(i, _VARIATION):
            return text[:i]
        if not at(i, _EMOJI):
            return text[:i - 1]
        i -= 1
    elif not at(n, _EMOJI):
        return text[:i]
    while i > 0 and text[i - 1] == "\u200d":
        j = skip_variation(i - 1)
        if at(j, _SKIN_TONE):
            base = skip_variation(j - 1)
            return text[:base - 1] if at(base, _TAKES_SKIN_TONE) else text[:j - 1]
        if not at(j, _EMOJI):
            break
        i = j - 1
    return text[:i]


def _kbd_widget():
    if not STATE.kbd_focus:
        return {"focus": False}
    # The C4 counts UTF-16 units, so an emoji is 2 or more
    n = len(STATE.kbd_text.encode("utf-16-le")) // 2
    if STATE.kbd_hidden:
        return {"focus": True, "contentType": "text", "hiddenText": True}
    return {"focus": True, "contentType": "url" if STATE.kbd_url else "text", "hasSurroundingText": n > 0, "cursorPosition": n,
            "surroundingTextLength": n, "hasSelection": False, "enterKeyType": 6,
            "predictionEnabled": False, "correctionEnabled": False}


def _kbd_set(text, moved=False):
    changed = text != STATE.kbd_text
    STATE.kbd_text = text
    log(f"FIELD {text!r}")
    if STATE.kbd_out:
        with open(STATE.kbd_out, "w", encoding="utf-8", newline="") as f:
            f.write(text)
    # The TV reports nothing when the text stayed the same
    if changed or moved:
        _kbd_changed(moved)


def _kbd_move(text):
    """Focus goes straight to another field holding [text]: the C4 first repeats the old field with
    focusChanged:true, then reports the new one with focusChanged:false."""
    _kbd_changed(True)
    STATE.kbd_text = text
    log(f"FIELD {text!r} (another field)")
    _kbd_changed()


def apply_kbd_control(spec: str):
    """Lines of key=value: deny=none|write|all, focus=field|none, hidden=0|1, delay=<ms>, text=<field contents>,
    move=<contents of the field the focus jumps to>, max=<maxlength, 0 = none>, url=0|1 (the browser's address bar),
    power=<state>, quietpower=<state> (the state changes but nothing is pushed)."""
    for line in spec.splitlines():
        key, _, value = line.partition("=")
        key = key.strip()
        if key == "deny":
            STATE.kbd_deny = value.strip()
        elif key == "focus":
            STATE.kbd_focus = value.strip() == "field"
            _kbd_changed(True)
        elif key == "hidden":
            STATE.kbd_hidden = value.strip() == "1"
            _kbd_changed()
        elif key == "delay":
            STATE.kbd_delay = float(value) / 1000.0
        elif key == "text":
            _kbd_set(value)
        elif key == "move":
            _kbd_move(value)
        elif key == "max":
            STATE.kbd_max = int(value)
        elif key in ("power", "quietpower"):
            STATE.power_state, STATE.power_processing = value.strip(), None
            if key == "power":
                asyncio.create_task(push_subscribers(GET_POWER_STATE_URI))
        elif key == "url":
            STATE.kbd_url = value.strip() == "1"
        elif key:
            log(f"[kbd] unknown control line {line!r}")
            continue
        log(f"[kbd] control {line!r}")


async def _kbd_control_loop(path: str):
    while True:
        await asyncio.sleep(0.2)
        if not os.path.exists(path):
            continue
        try:
            with open(path, encoding="utf-8") as f:
                spec = f.read()
            os.remove(path)
        except OSError:
            continue
        apply_kbd_control(spec)


def _kbd_frame(moved):
    return {"subscribed": True, "currentWidget": _kbd_widget(), "focusChanged": bool(moved)}


def _kbd_changed(moved=False):
    asyncio.create_task(push_subscribers(KBD_URI, _kbd_frame(moved)))


def _kbd_write_gate():
    if STATE.kbd_deny in ("write", "all"):
        raise SsapDenied("401 insufficient permissions")


def h_register_remote_keyboard(payload, ws):
    # The C4 answers the subscription with focus:false while nothing is focused (measured with the
    # keyboard dismissed). The OSE ime source omits currentWidget there, and the apps read a missing
    # currentWidget as "unknown" on purpose, so leaving it out would never show the hint.
    if STATE.kbd_deny == "all":
        raise SsapDenied("401 insufficient permissions")
    if ws is None:
        return {"subscribed": True, "currentWidget": _kbd_widget(), "focusChanged": True}
    return {"subscribed": True, "currentWidget": _kbd_widget()}


def _kbd_type(text):
    if not STATE.kbd_focus or (STATE.kbd_quirk == "need-sub" and not SUBSCRIPTIONS[KBD_URI]):
        log(f"TEXT IGNORED by the TV: {text!r}")
        return
    log(f"TEXT LANDED: {text!r}")
    new = STATE.kbd_text + str(text)
    _kbd_set(new[:STATE.kbd_max] if STATE.kbd_max else new)


def h_insert_text(payload, ws):
    # WebOsClient.kt sendText: {"text": text, "replace": false}
    _kbd_write_gate()
    log(f"INSERT TEXT text={payload.get('text', '')!r} replace={payload.get('replace')!r}")
    if STATE.kbd_quirk == "bool" and not isinstance(payload.get("replace", False), bool):
        return {"returnValue": False, "errorCode": -1000, "errorText": "Invalid parameters: replace must be a boolean"}
    _kbd_type(payload.get("text", ""))
    return {}


def h_launcher_open(payload, ws):
    # WebOsClient.kt openInBrowser: {"target": url}
    log(f"OPEN target={payload.get('target')!r}")
    set_foreground("com.webos.app.browser")
    return {"id": "com.webos.app.browser"}


def h_delete_characters(payload, ws):
    _kbd_write_gate()
    count = int(payload.get("count", 1))
    log(f"DELETE CHARACTERS count={count}")
    now = time.monotonic()
    early = now - STATE.kbd_deleted_at < STATE.kbd_drop_under
    STATE.kbd_deleted_at = now
    if early:
        log("DELETE dropped, too soon after the last")
        return {}
    if STATE.kbd_focus:
        text = STATE.kbd_text
        # webOS 1.4 deletes one per call, whatever count says
        for _ in range(min(count, 1) if STATE.webos1 else count):
            text = tv_backspace(text)
        # The C4's address bar claims a focus change after a backspace; page fields do not
        _kbd_set(text, moved=STATE.kbd_url)
    return {}


def h_send_enter_key(payload, ws):
    _kbd_write_gate()
    log("SEND ENTER KEY")
    if STATE.kbd_focus:
        log(f"SUBMIT {STATE.kbd_text!r}")
    return {}


def h_get_system_info(payload, ws):
    return {"features": {"3d": True}, "receiverType": "dvb", "modelName": STATE.model}


def h_get_sw_information(payload, ws):
    if STATE.sw_deny:
        raise SsapDenied("401 insufficient permissions")
    return {"product_name": "webOS", "model_name": "HE_DTV_W24P_AFADATAA", "sw_type": "FIRMWARE",
            "major_ver": "04", "minor_ver": STATE.sw_minor, "country": "DK", "device_id": "AA:BB:CC:DD:EE:FF",
            "auth_flag": "N", "ignore_disable": "N", "eco_info": "01", "config_key": "00",
            "language_code": "en-GB"}


def h_get_foreground_app_info(payload, ws):
    return {"appId": STATE.foreground, "windowId": "", "processId": ""}


def h_get_media_foreground_app_info(payload, ws):
    if STATE.media_deny:
        raise SsapDenied("401 insufficient permissions")
    if STATE.play_state is None:
        return {"foregroundAppInfo": []}
    return {"foregroundAppInfo": [{"appId": STATE.media_app, "playState": STATE.play_state,
                                   "type": "media", "mediaId": "_fake", "windowId": ""}]}


def set_play_state(spec: str):
    """'<state|none> [appId]', pushed to subscribers."""
    state, _, app = spec.partition(" ")
    STATE.play_state = None if state == "none" else state
    if app.strip():
        STATE.media_app = app.strip()
    log(f"[media] playState={STATE.play_state} app={STATE.media_app}")
    asyncio.create_task(push_subscribers(MEDIA_URI))


def set_foreground(app_id: str):
    """The app in front, pushed to subscribers."""
    STATE.foreground = app_id
    asyncio.create_task(push_subscribers(APP_URI))


async def _app_file_loop(path: str):
    while True:
        await asyncio.sleep(0.1)
        if not os.path.exists(path):
            continue
        try:
            app_id = open(path).read().strip()
            os.remove(path)
        except OSError:
            continue
        if app_id:
            log(f"[app] foreground={app_id}")
            set_foreground(app_id)


async def _media_file_loop(path: str):
    while True:
        await asyncio.sleep(0.1)
        if not os.path.exists(path):
            continue
        try:
            spec = open(path).read().strip()
            os.remove(path)
        except OSError:
            continue
        if spec:
            set_play_state(spec)


async def _kbd_focus_cycle():
    while True:
        await asyncio.sleep(5)
        STATE.kbd_focus = not STATE.kbd_focus
        if not STATE.kbd_focus:
            STATE.kbd_text = ""
        log(f"[kbd] focus -> {STATE.kbd_focus}")
        await push_subscribers(KBD_URI)


def h_list_launch_points(payload, ws):
    # WebOsClient.kt:754-768: reads payload.optJSONArray("launchPoints"); each
    # obj.optBoolean("visible", true), optString("appId") ?: optString("id"),
    # title, and largeIcon ?: icon.
    return {"launchPoints": LAUNCH_POINTS}


def h_get_pointer_input_socket(payload, ws):
    # WebOsClient.kt:352-353 `json.optJSONObject("payload")?.optString("socketPath")`
    # Reuse whatever host:port the client dialed in on so this works whether
    # it connected via 10.0.2.2 (emulator), localhost, or a LAN IP.
    host_header = None
    try:
        if ws is not None and ws.request is not None:
            host_header = ws.request.headers.get("Host")
    except Exception:
        host_header = None
    if not host_header:
        host_header = f"{CONFIG.host}:{CONFIG.port}"
    return {"socketPath": f"wss://{host_header}/pointer"}


def h_create_alert(payload, ws):
    # WebOsClient.kt:692-701 (inside lunaRequest): creates an alert whose
    # "onclose"/"onfail" reference a luna:// URI + params; the app immediately
    # calls closeAlert next, which is expected to trigger that luna call.
    global _alert_seq
    _alert_seq += 1
    alert_id = f"alert_{_alert_seq}"
    action = payload.get("onclose") or payload.get("onfail")
    if action:
        ALERTS[alert_id] = action
    return {"alertId": alert_id}


def h_close_alert(payload, ws):
    # WebOsClient.kt:709-712 `session.send(..., {"alertId": alertId})`
    alert_id = payload.get("alertId")
    action = ALERTS.pop(alert_id, None) if alert_id else None
    if action:
        uri = action.get("uri", "")
        params = action.get("params", {}) or {}
        if uri == "luna://com.webos.settingsservice/setSystemSettings":
            apply_settings(params.get("category", ""), params.get("settings", {}) or {})
        elif uri == "luna://com.webos.service.ime/insertText" and STATE.kbd_luna == "works":
            log(f"INSERT TEXT (luna) text={params.get('text', '')!r}")
            _kbd_type(params.get("text", ""))
    return {}


HANDLERS = {
    "ssap://com.webos.service.connectionmanager/getinfo": h_connectionmanager_getinfo,
    "ssap://com.webos.service.tvpower/power/turnOffScreen": h_turn_off_screen,
    "ssap://com.webos.service.tvpower/power/turnOnScreen": h_turn_on_screen,
    "ssap://system/turnOff": h_system_turn_off,
    GET_POWER_STATE_URI: h_get_power_state,
    GET_VOLUME_URI: h_get_volume,
    "ssap://audio/setVolume": h_set_volume,
    "ssap://audio/volumeUp": h_volume_up,
    "ssap://audio/volumeDown": h_volume_down,
    "ssap://audio/setMute": h_set_mute,
    "ssap://settings/getSystemSettings": h_get_system_settings,
    "ssap://settings/setSystemSettings": h_set_system_settings,
    "ssap://tv/getExternalInputList": h_get_external_input_list,
    "ssap://tv/switchInput": h_switch_input,
    "ssap://system.launcher/launch": h_launch,
    "ssap://system.launcher/close": h_close,
    "ssap://system.launcher/open": h_launcher_open,
    "ssap://com.webos.service.ime/insertText": h_insert_text,
    "ssap://com.webos.service.ime/deleteCharacters": h_delete_characters,
    "ssap://com.webos.service.ime/sendEnterKey": h_send_enter_key,
    KBD_URI: h_register_remote_keyboard,
    MEDIA_URI: h_get_media_foreground_app_info,
    "ssap://system/getSystemInfo": h_get_system_info,
    "ssap://com.webos.service.update/getCurrentSWInformation": h_get_sw_information,
    APP_URI: h_get_foreground_app_info,
    "ssap://com.webos.applicationManager/listLaunchPoints": h_list_launch_points,
    "ssap://com.webos.service.networkinput/getPointerInputSocket": h_get_pointer_input_socket,
    "ssap://system.notifications/createAlert": h_create_alert,
    "ssap://system.notifications/closeAlert": h_close_alert,
}


# Calls a 55UB850V on webOS 1.4 answers with 404: it exposes no tvpower or settings service,
# and of system.notifications only createToast
WEBOS1_MISSING = {
    "ssap://com.webos.service.tvpower/power/getPowerState",
    "ssap://com.webos.service.tvpower/power/turnOffScreen",
    "ssap://com.webos.service.tvpower/power/turnOnScreen",
    "ssap://settings/getSystemSettings",
    "ssap://settings/setSystemSettings",
    "ssap://system.notifications/createAlert",
    "ssap://system.notifications/closeAlert",
}


# closeAlert is what makes the TV run a settings write
LEVEL_WRITE_URIS = {"ssap://audio/setVolume", "ssap://system.notifications/closeAlert"}


async def push_subscribers(uri: str, payload=None):
    if uri == GET_VOLUME_URI and not STATE.level_push:
        return
    handler = HANDLERS.get(uri)
    if handler is None:
        return
    resp_payload = {"returnValue": True, **((handler({}, None) if payload is None else payload) or {})}
    dead = []
    for entry in list(SUBSCRIPTIONS.get(uri, ())):
        ws, sub_id = entry
        try:
            await ws.send(json.dumps({"type": "response", "id": sub_id, "payload": resp_payload}))
        except Exception:
            dead.append(entry)
    for entry in dead:
        SUBSCRIPTIONS[uri].discard(entry)


def cleanup_connection(ws):
    subs = CONN_SUBS.pop(ws, {})
    for sub_id, uri in subs.items():
        SUBSCRIPTIONS[uri].discard((ws, sub_id))
        SETTINGS_QUERIES.pop((ws, sub_id), None)


def cleanup_one_subscription(ws, sub_id):
    uri = CONN_SUBS.get(ws, {}).pop(sub_id, None)
    if uri:
        SUBSCRIPTIONS[uri].discard((ws, sub_id))
        SETTINGS_QUERIES.pop((ws, sub_id), None)


# ── command (SSAP) connection ─────────────────────────────────────────────────

async def handle_command_message(ws, raw: str):
    try:
        msg = json.loads(raw)
    except json.JSONDecodeError:
        log(f"<- invalid json: {raw[:200]!r}")
        return

    mtype = msg.get("type")
    mid = msg.get("id")
    uri = msg.get("uri")
    payload = msg.get("payload") or {}
    log(f"<- type={mtype} id={mid} uri={uri} payload={_compact(payload)}")
    timeline("cmd", f"{mtype} {uri}")

    if mtype == "hello":
        await ws.send(json.dumps({"type": "hello", "id": mid, "payload": {
            "protocolVersion": 1, "deviceType": "tv", "deviceOS": "webOS",
            "deviceOSVersion": "4.1.0", "deviceOSReleaseVersion": STATE.os_release,
        }}))
        return

    if mtype == "register":
        # Always reply "registered" immediately, whether or not the incoming
        # payload carries a saved "client-key" — never challenge/prompt, so a
        # returning client doesn't get stuck waiting on a pairing accept that
        # will never come. WebOsClient.kt:176 reads
        # `json.optJSONObject("payload")?.optString("client-key")` from this reply.
        if REG_DELAY:
            await asyncio.sleep(REG_DELAY)
        await ws.send(json.dumps({
            "type": "registered", "id": mid, "payload": {"client-key": CLIENT_KEY},
        }))
        return

    if mtype == "unsubscribe":
        cleanup_one_subscription(ws, mid)
        return

    if mtype not in ("request", "subscribe"):
        log(f"UNHANDLED message type: {mtype!r}")
        return

    if STATE.webos1 and uri in WEBOS1_MISSING:
        log(f"-> 404 (webOS 1) {uri}")
        await ws.send(json.dumps({"type": "error", "id": mid, "error": "404 no such service or method", "payload": {}}))
        return

    if STATE.level_delays and uri in LEVEL_WRITE_URIS:
        delay = STATE.level_delays[STATE.level_writes % len(STATE.level_delays)]
        STATE.level_writes += 1

        async def write_later():
            await asyncio.sleep(delay)
            result = HANDLERS[uri](payload, ws) or {}
            log(f"[level] write id={mid} took {delay * 1000:.0f} ms: volume={STATE.volume} backlight={STATE.brightness}")
            try:
                await ws.send(json.dumps({"type": "response", "id": mid, "payload": {"returnValue": True, **result}}))
            except websockets.ConnectionClosed:
                pass
        asyncio.create_task(write_later())
        return

    handler = HANDLERS.get(uri)
    if handler is None:
        log(f"UNHANDLED URI: {uri!r} (payload={_compact(payload)})")
        resp_payload = {"returnValue": True}
    else:
        try:
            resp_payload = {"returnValue": True, **(handler(payload, ws) or {})}
        except SsapDenied as denied:
            await ws.send(json.dumps({"type": "error", "id": mid, "error": str(denied), "payload": {}}))
            return

    if REG_DELAY and uri == "ssap://com.webos.service.networkinput/getPointerInputSocket":
        await asyncio.sleep(REG_DELAY)

    if STATE.kbd_delay and uri in KBD_WRITE_URIS:
        # Answered later without holding up the other requests; the field has already changed
        async def reply_later():
            await asyncio.sleep(STATE.kbd_delay)
            log(f"-> reply id={mid} after {STATE.kbd_delay * 1000:.0f} ms")
            try:
                await ws.send(json.dumps({"type": "response", "id": mid, "payload": resp_payload}))
            except websockets.ConnectionClosed:
                pass
        asyncio.create_task(reply_later())
        return

    # WebOsClient.kt:187,199-200: both plain responses and the first subscribe
    # reply are type "response" carrying the same "id" the request/subscribe used.
    await ws.send(json.dumps({"type": "response", "id": mid, "payload": resp_payload}))

    if mtype == "subscribe" and uri:
        SUBSCRIPTIONS[uri].add((ws, mid))
        CONN_SUBS[ws][mid] = uri
        if uri == SETTINGS_URI:
            SETTINGS_QUERIES[(ws, mid)] = payload


async def command_connection(ws):
    peer = ws.remote_address
    if STATE.off:
        log(f"[cmd] refused {peer} (TV asleep)")
        await ws.close()
        return
    log(f"[cmd] connected {peer}")
    OPEN_CONNS.add(ws)
    try:
        async for raw in ws:
            if _reset_if_armed(ws):
                break
            if ws in SILENT:
                continue
            await handle_command_message(ws, raw)
    except websockets.exceptions.ConnectionClosed:
        pass
    finally:
        OPEN_CONNS.discard(ws)
        cleanup_connection(ws)
        log(f"[cmd] closed {peer}")


# Sockets that went silent through --stale-file: their reads are paused, so neither requests
# nor pings get an answer and pointer frames never reach the handler, like a half-open TCP link
SILENT = set()
OPEN_PTRS = set()
# Silenced sockets that answer the first thing the phone writes with a TCP reset, like a TV that
# closed them while the phone dozed
RST_ON_READ = set()


def _reset_if_armed(ws) -> bool:
    if ws not in RST_ON_READ:
        return False
    RST_ON_READ.discard(ws)
    try:
        ws.transport.get_extra_info("socket").setsockopt(
            socket.SOL_SOCKET, socket.SO_LINGER, struct.pack("ii", 1, 0))
    except (AttributeError, OSError):
        pass
    ws.transport.abort()
    log(f"[stale] reset on first read from {ws.remote_address}")
    timeline("stale-rst", str(ws.remote_address[1]))
    return True


async def _stale_file_loop(path: str):
    # Modes: silent (default, every open socket stops answering), abort (every socket reset now),
    # silent-ptr (only pointer sockets stop answering), silent-rst (like silent, then a second
    # 'rst-arm' write starts reading again and resets each socket on the first thing it receives)
    while True:
        await asyncio.sleep(0.1)
        if not os.path.exists(path):
            continue
        try:
            mode = open(path).read().strip() or "silent"
            os.remove(path)
        except OSError:
            continue
        if mode == "rst-arm":
            armed = [ws for ws in SILENT if ws in OPEN_CONNS or ws in OPEN_PTRS]
            for ws in armed:
                SILENT.discard(ws)
                RST_ON_READ.add(ws)
                ws.transport.resume_reading()
            log(f"[stale] rst-arm {len(armed)} sockets")
            timeline("stale", f"rst-arm {len(armed)}")
            continue
        conns = list(OPEN_PTRS) if mode == "silent-ptr" else list(OPEN_CONNS) + list(OPEN_PTRS)
        for ws in conns:
            if mode == "abort":
                ws.transport.abort()
            else:
                SILENT.add(ws)
                ws.transport.pause_reading()
        log(f"[stale] {mode} {len(conns)} open sockets")
        timeline("stale", f"{mode} {len(conns)}")


async def _drop_cmd_loop(every: float):
    while True:
        await asyncio.sleep(every)
        for ws in list(OPEN_CONNS):
            log(f"[cmd] dropping {ws.remote_address} (--drop-cmd-every)")
            timeline("cmd-drop", str(ws.remote_address[1]))
            ws.transport.abort()


# ── pointer connection ────────────────────────────────────────────────────────
# WebOsClient.kt:398-401: plain-text frames "type:button\nname:X\n\n" etc, no
# JSON, no registration on this socket (registration happened on the socket
# that requested getPointerInputSocket, which is then closed).

def _parse_pointer_frame(text: str) -> dict:
    fields = {}
    for line in text.strip("\n").split("\n"):
        if ":" in line:
            k, v = line.split(":", 1)
            fields[k.strip()] = v.strip()
    return fields


async def handle_pointer_message(raw: str, peer=None):
    fields = _parse_pointer_frame(raw)
    timeline("ptr", f"{fields.get('type')} {fields.get('dx', fields.get('name', ''))} {fields.get('dy', '')} {peer[1] if peer else ''}")
    if fields.get("type") == "move" and TIMELINE is not None:
        return
    log(f"[pointer] <- {fields}")
    if fields.get("type") == "button":
        name = fields.get("name", "")
        if name == "VOLUMEUP":
            STATE.volume = min(100, STATE.volume + 1)
            await push_subscribers(GET_VOLUME_URI)
        elif name == "VOLUMEDOWN":
            STATE.volume = max(0, STATE.volume - 1)
            await push_subscribers(GET_VOLUME_URI)
        elif name == "MUTE":
            STATE.muted = not STATE.muted
            await push_subscribers(GET_VOLUME_URI)


async def pointer_connection(ws):
    peer = ws.remote_address
    log(f"[pointer] connected {peer}")
    timeline("ptr-open", str(peer[1]))
    OPEN_PTRS.add(ws)
    try:
        async for raw in ws:
            if _reset_if_armed(ws):
                break
            if ws in SILENT:
                continue
            await handle_pointer_message(raw, peer)
    except websockets.exceptions.ConnectionClosed:
        pass
    finally:
        OPEN_PTRS.discard(ws)
        log(f"[pointer] closed {peer}")
        timeline("ptr-close", str(peer[1]))


async def hang_new_connections(connection, request):
    global _new_conns
    _new_conns += 1
    if HANG_NEW_EVERY and _new_conns % HANG_NEW_EVERY == 0:
        timeline("conn-hang", f"{_new_conns} {request.path}")
        await asyncio.sleep(HANG_SECONDS)
    return None


# ── router ────────────────────────────────────────────────────────────────────

async def router(ws):
    path = ws.request.path if ws.request is not None else "/"
    if path.startswith("/pointer"):
        await pointer_connection(ws)
    else:
        await command_connection(ws)


# ── main ──────────────────────────────────────────────────────────────────────

def main():
    global UDN
    # A Windows console or a redirected log may not take the emoji that gets typed
    sys.stdout.reconfigure(errors="backslashreplace")
    parser = argparse.ArgumentParser(description="Fake LG webOS TV for LGPower app testing")
    parser.add_argument("--host", default="10.0.2.2",
                         help="host baked into icon URLs (emulator reaches the host machine at 10.0.2.2)")
    parser.add_argument("--bind", default="0.0.0.0",
                        help="address to listen on. A specific LAN address lets a second copy run next to one on 0.0.0.0, "
                             "because the apps always dial port 3001")
    parser.add_argument("--port", type=int, default=TV_PORT, help="WSS port for SSAP (default 3001)")
    parser.add_argument("--icon-port", type=int, default=3002, help="HTTP port for app icons (default 3002)")
    parser.add_argument("--udn", default=UDN, help="UDN this TV reports over SSDP and in its description")
    parser.add_argument("--ssdp-bind", default="127.0.0.1",
                        help="address for the SSDP responder. The emulator's 10.0.2.2 lands on the host's 127.0.0.1; "
                             "0.0.0.0 also joins the multicast group, for a TV on the real LAN")
    parser.add_argument("--ssdp-port", type=int, default=1900, help="UDP port for the SSDP responder (default 1900)")
    parser.add_argument("--no-ssdp", action="store_true", help="do not answer SSDP at all, like a TV that was saved without a UDN")
    parser.add_argument("--wake-delays", default="",
                         help="comma-separated seconds; after turnOff the TV refuses sockets until a WoL "
                              "packet arrives, then comes back after the next delay in the list (cycles)")
    parser.add_argument("--webos1", action="store_true",
                        help="behave like a 2014 set on webOS 1.4: the power state, screen off and on, picture and sound "
                             "settings and alerts answer 404, and turnOff leaves the sockets silent without saying so")
    parser.add_argument("--extra-apps", type=int, default=0, metavar="N", help="report N more apps than the usual 12")
    parser.add_argument("--model", default="OLED65C4PUA", help="modelName in getSystemInfo, which picks the app's picture mode list")
    parser.add_argument("--os-release", default="9.2.2", help="deviceOSReleaseVersion in the hello reply (3.x for a 2016 set, 11.x for a 2026 one)")
    parser.add_argument("--picture-mode", default="expert1", help="picture mode the TV starts in")
    parser.add_argument("--sound-output", default="tv_speaker",
                         help="soundOutput reported by getVolume; anything but tv_speaker (e.g. external_arc) "
                              "makes setVolume a no-op while the volume keys still work, like a receiver on ARC")
    parser.add_argument("--wired", action="store_true",
                         help="TV is on a network cable: only a magic packet for the wiredInfo MAC wakes it")
    parser.add_argument("--kbd-deny", choices=["none", "write", "all"], default="none",
                         help="answer the IME calls with a real-looking 401 (top-level error, empty payload): "
                              "write = insertText/deleteCharacters/sendEnterKey, all = registerRemoteKeyboard too")
    parser.add_argument("--kbd-quirk", choices=["none", "bool", "need-sub"], default="none",
                        help="bool = insertText rejects a non-boolean replace, need-sub = insertText answers OK but "
                             "only types while a registerRemoteKeyboard subscription is held")
    parser.add_argument("--kbd-luna", choices=["none", "works"], default="none",
                        help="works = the createAlert onclose route can run the IME insertText")
    parser.add_argument("--sw-deny", action="store_true",
                        help="getCurrentSWInformation answers 401 like webOS 26")
    parser.add_argument("--sw-minor", default="40.43", help="minor_ver in getCurrentSWInformation")
    parser.add_argument("--kbd-focus", choices=["none", "field", "cycle"], default="field",
                         help="registerRemoteKeyboard state: a text field focused (default), none, or flipping every 5 s")
    parser.add_argument("--kbd-delay", type=float, default=0, metavar="MS",
                        help="answer insertText / deleteCharacters / sendEnterKey this many ms late, like a slow TV")
    parser.add_argument("--kbd-drop-under", type=float, default=0, metavar="MS",
                        help="lose a deleteCharacters that comes sooner than this after the last one, as webOS 1.4 "
                             "does (50 is a fair value)")
    parser.add_argument("--kbd-out", default="", metavar="PATH",
                        help="write the focused field's text to this file after every change")
    parser.add_argument("--kbd-control", default="", metavar="PATH",
                        help="when this file appears, apply its deny= / focus= / delay= / text= lines and remove it")
    parser.add_argument("--factory", choices=["ok", "deny", "ignore"], default="ok",
                         help="launching com.webos.app.factorywin: ok opens it (foreground app changes), "
                              "deny answers with an error, ignore answers success but never opens it")
    parser.add_argument("--timeline", default="",
                         help="append a millisecond timeline of pointer frames and SSAP requests to this file "
                              "(move frames then stay out of the console log)")
    parser.add_argument("--reg-delay", type=float, default=0, metavar="MS",
                         help="delay the register and getPointerInputSocket replies by this many ms")
    parser.add_argument("--hang-new-every", type=int, default=0, metavar="N",
                         help="hold every Nth new connection (command or pointer) ~10 s before the websocket handshake completes")
    parser.add_argument("--drop-cmd-every", type=float, default=0,
                         help="abort every open SSAP command socket this often (seconds), like a Wi-Fi drop "
                              "that only hits the command connection; the pointer socket is left alone")
    parser.add_argument("--stale-file", default="", metavar="PATH",
                        help="when this file appears, every socket open at that moment goes stale: 'silent' (default "
                             "content) stops reading it, no replies or pongs, 'abort' resets it, 'silent-ptr' silences only "
                             "pointer sockets, 'silent-rst' then 'rst-arm' resets silenced sockets on their first read; "
                             "the file is then removed")
    parser.add_argument("--play-state", default="none",
                        help="playState getForegroundAppInfo reports: playing, paused, unloaded, ... or none (empty list)")
    parser.add_argument("--media-deny", action="store_true", help="answer the media getForegroundAppInfo with a 401 error")
    parser.add_argument("--app-file", default="", metavar="PATH",
                        help="write an app id to this file and it becomes the app in front")
    parser.add_argument("--media-file", default="", metavar="PATH",
                        help="when this file appears, its '<state|none> [appId]' replaces the play state and is pushed; "
                             "the file is then removed")
    parser.add_argument("--mode-delay", type=int, default=0, metavar="MS",
                        help="how long reads still give the old picture mode and backlight after a switch")
    parser.add_argument("--level-delays", default="", metavar="MS,...",
                        help="how long each volume or backlight write takes, cycling, so 150,10 lets a later one finish first")
    parser.add_argument("--no-level-push", action="store_true",
                        help="never push volume or picture settings to a subscriber, only answer it once")
    parser.add_argument("--tv-remote-file", default="", metavar="PATH",
                        help="when this file appears, each line is done as by the TV's own remote: 'volume <n>', "
                             "'mute on|off', 'backlight <n>' or 'picture <mode>'; the file is then removed")
    args = parser.parse_args()
    global REG_DELAY, HANG_NEW_EVERY
    REG_DELAY = args.reg_delay / 1000.0
    HANG_NEW_EVERY = args.hang_new_every
    if args.timeline:
        global TIMELINE
        TIMELINE = open(args.timeline, "a", encoding="utf-8")
    STATE.kbd_deny = args.kbd_deny
    STATE.kbd_quirk = args.kbd_quirk
    STATE.kbd_luna = args.kbd_luna
    STATE.sw_deny = args.sw_deny
    STATE.sw_minor = args.sw_minor
    STATE.factory = args.factory
    STATE.kbd_focus = args.kbd_focus != "none"
    STATE.kbd_delay = args.kbd_delay / 1000.0
    STATE.kbd_drop_under = args.kbd_drop_under / 1000.0
    STATE.kbd_out = args.kbd_out
    STATE.sound_output = args.sound_output
    STATE.webos1 = args.webos1
    STATE.model = "55UB850V-ZA" if args.webos1 and args.model == parser.get_default("model") else args.model
    STATE.os_release = "1.4.0" if args.webos1 and args.os_release == parser.get_default("os_release") else args.os_release
    STATE.picture_mode = args.picture_mode
    STATE.mode_delay = args.mode_delay / 1000
    STATE.level_push = not args.no_level_push
    if args.level_delays:
        STATE.level_delays = [float(x) / 1000 for x in args.level_delays.split(",")]
    STATE.wired = args.wired
    STATE.play_state = None if args.play_state == "none" else args.play_state
    STATE.media_deny = args.media_deny

    CONFIG.host = args.host
    CONFIG.port = args.port
    CONFIG.icon_port = args.icon_port
    if args.wake_delays:
        WAKE_DELAYS.extend(float(x) for x in args.wake_delays.split(","))
    global LAUNCH_POINTS
    add_extra_apps(args.extra_apps)
    LAUNCH_POINTS = build_launch_points()

    UDN = args.udn
    ensure_cert()
    generate_icons()
    start_icon_server(CONFIG.icon_port, args.bind)
    if not args.no_ssdp:
        start_ssdp_responder(args.ssdp_bind, args.ssdp_port)

    ssl_ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    ssl_ctx.load_cert_chain(CERT_FILE, KEY_FILE)

    async def run():
        async with websockets.serve(router, args.bind, CONFIG.port, ssl=ssl_ctx,
                                    process_request=hang_new_connections, open_timeout=30):
            if WAKE_DELAYS:
                await start_wol_listener()
            if args.stale_file:
                asyncio.create_task(_stale_file_loop(args.stale_file))
            if args.media_file:
                asyncio.create_task(_media_file_loop(args.media_file))
            if args.tv_remote_file:
                asyncio.create_task(_tv_remote_file_loop(args.tv_remote_file))
            if args.app_file:
                asyncio.create_task(_app_file_loop(args.app_file))
            if args.drop_cmd_every > 0:
                asyncio.create_task(_drop_cmd_loop(args.drop_cmd_every))
            if args.kbd_control:
                asyncio.create_task(_kbd_control_loop(args.kbd_control))
            if args.kbd_focus == "cycle":
                asyncio.create_task(_kbd_focus_cycle())
            log(f"faketv listening wss://{args.bind}:{CONFIG.port} "
                f"(icons at http://{CONFIG.host}:{CONFIG.icon_port}/icon/<id>.png)")
            await asyncio.Future()

    try:
        asyncio.run(run())
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
