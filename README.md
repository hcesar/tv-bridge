# TV Bridge

TV Bridge lets an AI assistant (or any HTTP client you trust) pilot an
Android TV / Google TV device remotely: read the screen, click elements,
type on the on-screen keyboard, open streaming apps, search for a title
and press play — and confirm that playback actually started.

It was built so a person with low vision can simply ask for a program
("I want to watch Naked and Afraid") and have it open in the right
streaming app, on the last episode they were watching, without touching
the remote.

## How it works

```
You / your AI assistant ──HTTPS──▶ Relay (Cloudflare Worker) ──long-poll──▶ TV Bridge app on the TV
```

- The app on the TV generates a random room id + token and shows them as
  a QR code / URL: `https://<relay>/r/<roomId>#<token>`.
- **That URL is a password.** Whoever has the full URL (including the
  part after `#`) can pilot the TV. The relay only stores a SHA-256 hash
  of the token.
- The app connects *outbound* to the relay and long-polls for commands,
  so no port forwarding, VPN or Tailscale is needed.
- Commands are a closed list (no shell, no arbitrary intents):
  `state`, `read_screen`, `read_windows`, `screenshot`, `open_app`
  (allowlisted streaming apps), `open_url` (allowlisted streaming
  domains), `click_text`, `click_xy`, `type_keyboard`, `key`
  (back/home/D-pad/ok/play-pause), `volume`, `media`, `wait`,
  `wait_for_text`, and saved **shortcuts** — sequences of primitive steps
  recorded on the device, e.g. "search Disney+ for *Return of the Jedi*
  and press play", replayable with one command.
- Screen reading and clicking use an Android **AccessibilityService**;
  playback state comes from the media session (notification access).
  Screenshots of DRM-protected video come back black — that is expected.
- Prefer each app's own **search** over navigating rows: layouts change,
  search does not.

The pilot protocol is documented in the relay source
(`relay/src/worker.js`) and `pilot.py` is a small reference client.

## Requirements

- Android TV / Google TV device on **Android 11 (API 30) or newer**
  (developed and tested on a Xiaomi TV Stick 4K 2nd gen, Android 14,
  and a TCL Google TV, Android 12).
- For a Samsung/LG TV (Tizen/webOS have no accessibility service an app
  can use), plug an Android TV stick/box into HDMI and let CEC switch
  the TV to that input. Fire TV sticks running Vega OS cannot install
  Android APKs at all; Fire OS 8 (Android 11) models work.

## Install

Installation is manual (sideloading). This app is not distributed
through Google Play: it uses an accessibility service to read and
operate *other* apps' screens and to take screenshots on command,
which falls under Google Play's restricted accessibility / sensitive
permissions policies and would not pass review for general
distribution. That is also why Android shows extra warnings when
installing and enabling it — they are expected for this kind of tool,
and you should only install builds you trust (your own, or from this
repo's releases).

1. Download `tv-bridge.apk` from the
   [latest release](https://github.com/hcesar/tv-bridge/releases) and
   install it on the TV (Downloader app, Send Files to TV, USB stick,
   or `adb install`). If Play Protect blocks the install, temporarily
   turn off *Play Store → Settings → Play Protect → Scan apps*, install,
   then turn it back on.
2. Open **TV Bridge**. It shows a QR code and the pairing URL.
3. Enable accessibility: in the app, tap **Accessibility**, find
   **TV Bridge** and turn it on. Also grant **notification access**
   (used to confirm what is playing).
4. Scan the QR code with your phone and give the URL to whoever will
   pilot the TV. Keep it private — it is a password. Generate a new
   code in the app to invalidate the old one.

### Android 13/14: the accessibility switch keeps turning itself off

Apps installed from a file are "restricted": on Android TV 13/14 there is
no *Allow restricted settings* menu, and the accessibility switch
silently turns back off. Fix it once over ADB (a phone app such as
atvTools works — enable *Developer options → Network debugging* on the
TV and connect from the phone on the same Wi-Fi):

```sh
appops set com.henrique.tvbridge ACCESS_RESTRICTED_SETTINGS allow
pm grant com.henrique.tvbridge android.permission.WRITE_SECURE_SETTINGS
```

Then open TV Bridge once; it enables its own accessibility service.
The second command also lets it re-enable itself after a reboot
(Android TV 14 turns accessibility services off on restart).
Note: **updating the APK resets the first grant** — run the `appops`
command again after each update.

## Build from source

No Gradle. The build is `javac → d8 → aapt2 → zipalign → apksigner`:

```sh
python3 -m pip install pillow   # only to generate launcher icons
python3 tools/make_icon.py
bash app/build.sh               # needs JDK 17 + Android SDK build-tools 34
```

`JAVA_HOME` and `ANDROID_HOME` are honored; without them the script
falls back to a local toolchain under `~/workspace/tools/android`.

## Releases (CI)

Every push to `main` that touches `app/**` or `tools/**` builds the APK
on GitHub Actions and publishes it as a GitHub Release automatically.
The tag comes from `--version-name` in `app/build.sh` (`1.3` becomes
`v1.3.0`); if that release already exists, its APK asset is replaced.
Bump the version in `app/build.sh` for a new release. The *Release*
workflow can also be run manually with an explicit tag.

Signing: the keystore is stored encrypted in `ci/keystore.enc.b64`
(AES-256, PBKDF2) and the repository secret `KEYSTORE_PASSPHRASE`
decrypts it in CI, so releases are signed with the same key
(password `android`, alias `debug`) and can update each other. Without
the secret, CI generates a throwaway debug key per run and each release
must be installed fresh.

## Relay

`relay/` is a Cloudflare Worker (one Durable Object per room, HTTP
long-poll, logs off). Commands expire after 5 minutes, results after
10, and a room with no activity for 30 days is deleted — the app
re-registers itself with the same URL when it comes back.

```sh
cd relay && npm install && npx wrangler deploy
```

Then point `RELAY_BASE` in `RemotePilot.java` at your Worker.

## Privacy & safety

- The pairing URL is a password; treat it like one and regenerate it
  after sharing.
- The command list is closed and allowlisted — no shell, no arbitrary
  apps or URLs.
- Screenshots and screen reads happen only on command; nothing is
  recorded continuously.
- Never rent, buy or subscribe to content through automation: if a
  title is not in an existing subscription, stop and say so.
