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
  domains), `click_text`, `click_xy`, `type_text`, `type_keyboard`, `key`
  (back/home/D-pad/ok/play-pause and digits, see below), `volume`, `media`, `wait`,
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

### Control and screenshots

With TV Bridge 1.7 and the updated relay, batches containing keys, volume,
media, `type_text` or clicks go ahead of pending screenshots and state reads. Controls
remain FIFO. Each POST is a batch that stops at its first error. A standalone
screenshot can run alongside controls. The first result reports relay and
device queue time (`relayQueueMs`, `tvQueueMs`) separately from command `ms`.
Navigation returns the current focus immediately. Use `wait_for_text` when
a later step depends on a screen transition.

Screenshot defaults are `maxWidth: 960` (320–1280), `quality: 70` (30–95)
and `maxBytes: 460800` (16384–460800). With `skipUnchanged: true`, pass
the last received `frameHash` as `previousHash` on the next request.
An identical JPEG returns `unchanged: true` and its byte count without
`base64`. Omit the hash to request a fresh image.

### `type_text`: send a whole text

`{"cmd":"type_text","text":"Coração Valente","submit":false,"append":false}`

The one way to type: TV Bridge (1.9+) picks the route from what is on screen.
TV Remote's text box and AI agents both use it. The route is, in order:

1. **Focused text field:** the text is set directly (`via: "setText"`),
   accents, capitals and symbols included.
2. **On-screen keyboard** (Disney+, Max), recognised by at least 20 different
   letter keys: typed key by key (`via: "keyboard"`). Also used if the focused
   field does not accept the text.
3. **The only visible text field**, when nothing is focused and there is no
   keyboard: it is clicked and set.

Otherwise it fails with nothing typed.

- `text`: 1 to 200 characters, not only spaces. Line breaks and tabs become one
  space (they never submit); curly quotes, long dashes and `…` become ASCII.
- `append` (default `false`): by default the old content is **replaced**. On a
  keyboard this uses its clear key, or backspace. If the old text cannot be
  read, backspace is pressed 40 times (`cleared: "blindBackspace"`), so a longer
  old search is not fully removed.
- `submit` (default `false`): presses the field's IME enter or the keyboard's
  enter/done key; `submitted` says whether something accepted it.

Result `data`: `via`, `typed`, `chars`, `verified`, and when relevant
`normalized` (`["ç→c"]`), `skipped` + `skippedCount`, `caseNotPreserved`,
`cleared`, `retried`, `mismatch` + `fieldText`, `submitted`. `ok: true` with
`verified: false` means the keys were accepted but there was no readable field
to check: look at the screen. `mismatch: true` means the field still differs
after one correction. For password fields the text and characters are not
echoed, only counts.

Keyboard limitations:

- An accent without its own key is dropped (`ã`→`a`, `ç`→`c`).
- A character without a key is skipped and reported. Symbol/number layouts
  are not switched to (`123`, `#+=`).
- Capitals need a shift key whose labels visibly change; otherwise the letter
  is typed as shown on the keyboard.
- If it stops midway, the error says how many characters went in. Typing takes
  roughly half a second per character, so wait for the result (up to two
  minutes).

`set_text` and `type_keyboard` remain as low-level commands for old shortcuts.

### `key`: navigation and number keys

`{"cmd":"key","key":"<name>"}` accepts `back`, `home`, `up`, `down`,
`left`, `right`, `ok`, `play_pause`, a digit (`"0"` to `"9"`) or a string
of up to 32 digits typed in order, for a channel number, PIN or search:
`{"cmd":"key","key":"1234"}`.

The result carries `via`: `focusedField`, `clipboardPaste`,
`screenKeypad`, or several joined with `+`. A single digit also returns
`key` and `focusedLabel` (only the class name if an editable field is
focused). A sequence returns `digits` (how many were typed) instead: it
is never echoed, and neither `data` nor `screen` carries a focused label,
because results stay on the relay for a while.

Digits are **not** real remote key presses: an accessibility service cannot
inject `KEYCODE_0`..`KEYCODE_9` into another app. Each digit is either

1. inserted at the cursor of the focused editable field,
2. pasted, if that field is masked (password/PIN) and already has text
   that cannot be read back (e.g. one digit per command), or
3. clicked on an on-screen numeric keypad, recognised only when all ten
   digits are visible as separate keys that accept an accessibility click.

Otherwise the command fails. Earlier digits of a sequence stay typed; the
error says how many. So a video player that only listens to the remote's
number buttons (live TV channel change with nothing on screen) cannot be
driven this way.

**Clipboard.** The paste route puts that one digit on the TV's clipboard
(marked sensitive on Android 13+), pastes it and checks that the masked
length grew. Afterwards the previous clip is restored if TV Bridge can
read it; Android 10+ normally hides it from background apps, so in
practice **the clipboard is left empty** and what was there is lost. It
needs a field that offers the paste action; otherwise the keypad is tried.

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

**After an update installed from a file** (Downloader, file manager,
`adb install` of a downloaded APK) the `appops` grant is reset and
Android turns accessibility off again. Updating through the app's own
**Check for updates** button should *not* reset it (see the AOSP notes
below) — prefer that route. When accessibility does end up off,
TV Bridge handles everything except that one command:

- On the TV, the main screen shows the exact command(s) to run whenever
  accessibility is off. TV Remote (1.1+) shows the same instruction when
  the TV reports accessibility off.
- It re-enables itself as soon as the grant is back: right after an
  update (`MY_PACKAGE_REPLACED`), after boot, after its own in-app
  update, and every ~10 s while the app screen is open.

**What stays manual, and why.** An app cannot grant itself this appop:
`AppOpsManager.setMode` needs `MANAGE_APP_OPS_MODES`
(`signature|installer|verifier`, not available to normal apps), and
`OPSTR_ACCESS_RESTRICTED_SETTINGS` is a SystemApi, with its status even
hidden from unprivileged readers. `WRITE_SECURE_SETTINGS` does not
cover appops.

**What the AOSP source shows (android14-release).**
- `InstallPackageHelper` sets the appop to `MODE_ERRORED` on install/update
  only when the session's `packageSource` is `PACKAGE_SOURCE_LOCAL_FILE` or
  `PACKAGE_SOURCE_DOWNLOADED_FILE` (these are set by the system installer
  for file installs). The value comes straight from
  `SessionParams.packageSource`; there is no permission check and no
  installer-identity check. The in-app `Updater` leaves it at the default
  (`PACKAGE_SOURCE_UNSPECIFIED`), which does *not* trigger the restriction,
  so `setPackageSource(STORE)` would change nothing and is not used. If the
  reset still happens after an in-app update on the TV, the OEM ROM differs
  from AOSP (to be checked on the device); updates through a file manager
  or Downloader are the ones expected to reset it.
- Writing `enabled_accessibility_services` directly does **not** bypass the
  block: `AccessibilityManagerService.updateServicesLocked` calls
  `isAccessibilityTargetAllowed`, which requires the appop to be
  `MODE_ALLOWED` (when `config_enhancedConfirmationModeEnabled` is true);
  otherwise it calls `disableAccessibilityServiceLocked` and skips the bind.
  So the retries only take effect after the manual allow; they are a
  convenience, not a workaround.

**Design for a future ADB route (not implemented).** The app (or TV
Remote) would act as a Wireless-debugging client: pair once with the
code shown in *Developer options → Wireless debugging* (TLS 1.3 plus
SPAKE2 over Edwards25519, password = pairing code + TLS exporter
"adb-label"), discover the port via mDNS (`_adb-tls-pairing._tcp`,
`_adb-tls-connect._tcp`), connect with the ADB wire protocol
(CNXN/STLS/AUTH with an RSA key) and open `shell:appops set …`. It
would go in a new `AdbClient` class called from `SelfEnable`. Missing:
SPAKE2/Ed25519 implementation (a few hundred lines of crypto, no
library available without Gradle), Conscrypt exporter access, and the
fact that Wireless debugging must still be switched on (and the
pairing dialog open) by hand on the TV. Reboot/update survival of the
pairing was not verified.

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
cd relay && npm install && npm test && npx wrangler deploy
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
