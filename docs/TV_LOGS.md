# TV logs guide

**Logs & diagnostics** can include logs from the TV itself in the ZIP you share for troubleshooting. It is optional: the remote, casting and app-side logs work with no TV setup, no root and no SSH.

## What you get

When TV logs are on and the app can reach the TV over SSH, **Share ZIP** adds:

- bounded tails of `/var/log/legacy-log` (current and rotated) and `/var/log/messages`;
- access and system checks (Homebrew / Developer Mode / appcasting presence, log listing, and `dmesg` where permitted);
- matching TV lines merged into the audio/video/cast views, plus a `logs/tv-diagnostics.txt` report.

The app runs a fixed set of bounded log commands (read-only except for the optional after-fetch clear described below) with timeouts and size limits; nothing else on the TV is written. Without SSH access it adds only a metadata-only TV detection report to the ZIP and reads no TV log content.

## Setup paths

Open **Logs & diagnostics** → **How to set up TV logs**. The app detects root SSH (port 22) and Developer Mode SSH (port 9922) on your saved TV and shows which one is reachable.

### Developer Mode (no root)

1. Install **Developer Mode** from the LG Content Store on the TV, sign in with an LG account and enable it (the TV restarts).
2. Open the Developer Mode app on the TV and note the passphrase.
3. In LG Power's **How to set up TV logs** dialog, enter that passphrase and save it.

The app connects as user `prisoner` on SSH port 9922. On webOS, `/var/log/legacy-log` and `/var/log/messages` are world-readable, so the non-root user can read them; root-only paths and usually `dmesg` are unavailable.

Developer Mode is time-limited and LG controls it: the passphrase can expire or change, and the app is not offered on every model or region. If SSH stops authenticating, re-open the Developer Mode app for the current passphrase and enter it again. The app cannot enable Developer Mode for you.

### Rooted TV (root SSH on port 22)

The TV must already run root SSH (for example Homebrew/dropbear on port 22) with `root` login. LG Power does not root the TV, install Homebrew, enable SSH or edit the TV's SSH files for you.

1. Open **How to set up TV logs**. On first use LG Power generates a **per-install RSA keypair** on the phone and shows the public key line (comment `lgpower-app@android`).
2. Copy the one-line command from the dialog and run it from a terminal that can already SSH to the TV as root:

   ```sh
   mkdir -p /home/root/.ssh && chmod 700 /home/root/.ssh
   echo 'ssh-rsa AAAA... lgpower-app@android' >> /home/root/.ssh/authorized_keys
   ```

3. Tap **Refresh**. Root SSH should now connect and include the root-readable logs.

Only the public key line is added to the TV. The private key never leaves the phone.

### No TV SSH

Leave **TV logs (root / Dev mode)** off, or expect only the metadata detection report. Casting and app-side diagnostics are unaffected. The app cannot read the TV's logs through AirPlay, Cast or SSAP; there is no public API for them.

## Per-install key and security

- The app generates its own RSA key on the phone and keeps the private key in app-private storage. It is never shown, logged, or included in the ZIP. Uninstalling the app removes it.
- **No shared or embedded TV SSH key is shipped** in this fork. Each install has its own key.
- Revoke access at any time by deleting the `lgpower-app@android` line from the TV's `/home/root/.ssh/authorized_keys` (and/or turning the TV-logs switch off).
- The Developer Mode passphrase is stored in app-private settings (unencrypted), is never written to logs or the ZIP, and can be cleared from its dialog.
- The app does not pin the TV's SSH host key: it trusts the TV answering at the saved IP address on your LAN.
- The private key and passphrase stay on the phone; the app only uses them to authenticate to your TV.

## Clear TV logs after fetching

TV logs accumulate on the TV and can fill its limited storage. **Clear TV logs after fetching** (default **on**) keeps them in check:

- Runs **only over root SSH**, and **only after a successful fetch** returned content from at least one legacy-log/messages section (at least one log line).
- Truncates `/var/log/legacy-log` and `/var/log/messages` and removes `/var/log/legacy-log.[0-9]*.gz`, `/var/log/messages.[0-9]*.gz` and plain `/var/log/messages.[0-9]*`.
- Never runs when the switch is off, over Developer Mode / non-root, on a failed connection or empty fetch, when the SSH session closed first, or when less than 1 s of capture budget remains.
- Writes or deletes nothing else on the TV.
- Share ZIP diagnostics record the outcome as `TV log cleanup: cleared on TV (...)` or `TV log cleanup: not cleared (<reason>)`; the cleanup command also appears as a `[SKIPPED]` / `[OK] Clear fetched TV logs (root only)` row in `logs/tv-diagnostics.txt`.

Turn the switch off if you want the TV's logs left in place (for example, while diagnosing something yourself). The switch sits in the TV-logs card in **Logs & diagnostics**, directly below the **TV logs (root / Dev mode)** row and its **How to set up TV logs** link.

## Limits and caveats

- TV logs need reachable SSH (port 22 with the per-install key, or port 9922 with a saved Developer Mode passphrase). The TV must be on and reachable from the phone's network.
- The app cannot enable Developer Mode or root, install keys, change TV settings, or restart TV services.
- Developer Mode alone gives the world-readable logs and metadata, not root-level visibility. Some models or firmware may expose less.
- TV logs can contain LAN IPs, MACs, SSIDs, app names and TV state. The app redacts and bounds them, but **review the ZIP before sharing**.
- The ZIP is created only when you tap **Share ZIP** and is handed to your phone's share sheet; nothing is uploaded by LG Power.

For contributors: the TV diagnostics live tests are opt-in and skipped by default. They expect `LG_LIVE_TEST=1`, `LG_LIVE_TV_IP` (the TV's address) and `LG_TV_TEST_KEY` (path to an RSA private key already authorized on the TV); the log-clearing live test runs last and only when `LG_LIVE_CLEAR_LOGS=1` is also set.

## Troubleshooting

| Status | Meaning / next step |
|---|---|
| `root SSH (22) is open, but LGPower's key isn't authorized` | Run the public-key command from **How to set up TV logs** on the TV, then tap **Refresh**. |
| `Developer Mode SSH (9922) is open but no passphrase is saved` | Enter the current passphrase from the TV's Developer Mode app. |
| `both closed` | The TV is off, on another network, or has no SSH server enabled. Casting and app logs still work. |
| Developer Mode was working, now rejected | The passphrase expired or changed; re-open the Developer Mode app on the TV and update it. |
| No TV log lines | Check that the TV-logs switch is on; open **Share ZIP** while the TV is reachable; see `logs/tv-diagnostics.txt` for command outcomes. |

Support: open an issue at [tirth0jain/LGPower issues](https://github.com/tirth0jain/LGPower/issues). See also [CASTING.md](CASTING.md) and [privacy.html](privacy.html).
