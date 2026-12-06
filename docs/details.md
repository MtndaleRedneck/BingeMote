# Details

Back to the [README](../README.md).

## Screens

| | |
|---|---|
| ![BingeMote home screen with playback controls](screenshots/main.png) | ![Touchpad mode for mouse control](screenshots/mouse.png) |
| ![Keyboard panel for typing on the PC](screenshots/keyboard.png) | ![Settings screen](screenshots/settings.png) |

## How it works

### Architecture

```
Android app  --(BingeMote PC HTTPS, port 8490, token, relays VLC control)-->  BingeMote PC  --(127.0.0.1 only)-->  VLC
VLC on the PC  <--(loopback relay, pinned HTTPS)--  Android app's movie stream (phone-held movies)
Android app  --(BingeMote PC HTTPS, port 8490, token)-->  BingeMote PC (mouse/keyboard)
Android app  --(UDP broadcast, port 8489)          -->  BingeMote PC discovery
```

VLC's own web interface listens on this PC only (127.0.0.1) and its password never leaves the PC: the
phone controls VLC through the BingeMote PC connection (HTTPS with a pinned key). Movies held on the phone
are served over HTTPS with a key kept in the phone's Android Keystore; the PC pins that key. Use only
on a trusted private network, and never forward these ports to the internet.

### The Android app

Kotlin + Jetpack Compose, single module, minSdk 31.

- `Vlc.kt` - VLC's built-in HTTP interface client. Polls `status.json` once a second while
  open; commands are the standard `command=...&val=...` requests. Volume uses VLC's raw
  scale (256 = 100%). The volume buttons control Windows system volume and mute through BingeMote PC; VLC volume is the fallback when it is unreachable, capped at 100%.
- `HelperClient.kt` - the BingeMote PC API plus UDP broadcast discovery
  (`BINGEMOTE_DISCOVER_V1` / `BINGEMOTE_HERE_V1`).
- `RemoteState.kt` - holds the latest VLC status, fan-out of commands, mute bookkeeping
  (tap-to-mute restores the previous volume on unmute), and reconnect + rediscovery.
- `Store.kt` - settings in SharedPreferences; the VLC password and pairing token in
  EncryptedSharedPreferences.
- `Updater.kt` - once per open, asks the GitHub releases API for the latest release,
  compares versions, downloads the APK over HTTPS with a size cap and optional SHA-256
  check, verifies package name, version bump and the signing certificate, and hands the
  file to Android's installer. Silent on any network failure; no auto-install.
- Screens: `MainScreen` (remote), `MoviesScreen` (folder browser + D-pad), `MouseScreen`
  (touchpad gesture machine), `SettingsScreen`, `SetupScreen` (first-run pairing), `YourPCScreen`.

### BingeMote PC (Windows)

.NET 10, Windows Forms, single self-contained exe (installed as "BingeMote.exe"; the code
still calls itself BingeMoteHelper internally). The "BingeMote PC" label lives only on the
release downloads, to tell them apart from the phone app.

- HTTPS on 8490: `/ping`, `/pair`, `/mouse/move`, `/mouse/button`, `/mouse/scroll`,
  `/mouse/zoom`, `/key`, `/type`. Every request except `/pair` needs
  `X-BingeMote-Token`. Only private addresses (loopback, RFC1918, link-local) are served.
- Pairing: the PC window shows a 4-digit code. `/pair` trades it (single use, 10-minute
  expiry, 5 strikes locks until restart) for a random 256-bit token. Each phone gets its
  own token, so several phones can stay paired at once (capped at 8); the tokens live in
  `%LOCALAPPDATA%\BingeMote\config.json` (per-user directory; an older `BingeMoteHelper` folder is moved there on first launch), and a 1.x
  single-token config migrates on first launch.
- Input playback is `SendInput`, serialized behind one lock so two phones tapping at the
  same instant cannot interleave a gesture: relative mouse moves, button down/up, wheel
  for scroll, Ctrl+wheel for zoom, unicode key events for typed text.
- Firewall: setup (one UAC prompt, run by the installer or by the exe on first run) adds new,
  uniquely named inbound allow rules with `New-NetFirewallRule`: TCP 8490 and UDP 8489, in two
  variants (one accepts any device on the network, the other only devices on this PC's own
  subnet, `LocalSubnet4`; Windows applies the one for your network type). VLC listens on this PC
  only (127.0.0.1) and needs no inbound rules, so setup creates none for `vlc.exe`; the VLC rules
  that versions before 1.11.0 journaled are removed by this setup through the same journal-proven
  check uninstall uses, and the even older pre-journal rule named exactly "BingeMote VLC" is removed
  by name when it reads back as exactly one inbound allow rule for a vlc.exe path (anything else stays). BingeMote never changes your Windows network type.
  Setup never deletes or rewrites any other rule it did not create, including rules from older
  versions (an older "BingeMote VLC" rule is left as it is). Every rule it creates is
  recorded in a journal, and uninstall removes only those, and only if each still matches
  what was recorded. Both
  devices must be on the same Wi-Fi, and some guest and hotel networks block device-to-device
  traffic ("client isolation"); BingeMote cannot change that.
- Autostart is an `HKCU\...\Run` entry ("BingeMote"; the 1.x "BingeMoteHelper" entry is
  removed); it lives in the tray.

### Controls

- Play/pause, fullscreen, subtitles, volume and adjustable skip buttons.
- Hold the seek bar to unlock seeking. Tap the volume percentage to mute.
- Movies: arrows select, OK opens; phone volume keys move the highlight.
- Mouse: touchpad, click buttons, scroll strip, pinch zoom and keyboard.
- The app offers updates when it opens. Android confirms each installation.

### VLC quirks worth knowing

- Relative seek: `val=+5s` (the `+` must be URL-encoded as `%2B`) or `-5s`.
- Subtitle selection: `command=subtitle_track&val=N` where N is the "Stream N" number from
  status.json; `-1` turns subtitles off. VLC does not reliably report the active track, so
  the app remembers the last pick per title.
- `browse.json?dir=` lists any folder VLC can read; playing a file is
  `command=in_play&input=<uri>`.

## Privacy

BingeMote requires pairing and accepts private-network addresses only. Several phones can pair with the same PC - each phone pairs once with its own code. The BingeMote PC connection is HTTPS and the token travels inside it. VLC's web interface listens on the PC only and is reached through the BingeMote connection. Use only on a trusted network. Do not forward these ports to the internet.

Uninstalling BingeMote removes the program, its start-with-Windows entry, and the firewall rules, listen permission and watchdog task that setup recorded in its journal, each only when it still matches what was recorded. Anything that no longer matches, or that setup did not create (rules or startup entries from older versions), is left in place and noted in the helper log. The plain exe has no uninstaller of its own: if you ran it without the installer, the rules, listen permission and task that setup created stay until the installer's uninstaller runs the same journal-based cleanup.

## Known limits

- Runs on Android 12 or newer and 64-bit Windows 10/11.
- Both devices must be on the same trusted home network. Some guest and hotel Wi-Fi blocks device-to-device traffic.
- VLC's own web interface is not encrypted, so never forward its ports or BingeMote's to the internet.

## Building

`.github/workflows/build.yml` runs the unit tests, builds the signed release APK from the
`KEYSTORE_B64` / `KEYSTORE_PASSWORD` repository secrets, and publishes BingeMote PC.
Android and PC release separately: `android-vX.Y.Z` (latest) ships
`BingeMote-Android-X.Y.Z.apk`, `pc-vX.Y.Z` (never latest) ships the
`BingeMote-PC-X.Y.Z.exe` installer. Publishing is a manual workflow dispatch with
`publish=true` and a target, after review signs off on the exact commit.
