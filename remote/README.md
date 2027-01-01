# TV Remote (phone app)

An Android phone remote for a TV running TV Bridge. It shows the TV screen
(refreshed every 2 seconds) and has a D-pad with OK, Back, Home, Play/Pause,
Volume and number keys 0-9 (below the D-pad in portrait, beside it in
landscape; they need TV Bridge 1.6+ and work only where the TV screen has a
focused text field or a numeric keypad). A text box sends a whole text (Send button or
the phone keyboard's Send/Enter; needs TV Bridge 1.9+). In a PIN field each extra digit is
pasted on the TV, which clears the TV's clipboard. Tapping the picture clicks that point on the TV. It talks to the
same relay as any other TV Bridge controller, so the phone does not need to be
on the TV's network. Requires Android 7.0 (API 24) or newer.

## Connect

The pairing link (`https://<relay>/r/<roomId>#<token>`) is shown by TV Bridge
on the TV. **It is a password.** Any of these works:

- **Paste it** into the first screen and tap *Connect*.
- **Scan QR code** button: uses an installed ZXing-compatible scanner app
  (e.g. *Barcode Scanner*). The app ships no camera code or libraries.
- **No scanner app:** scan the TV's QR with the phone camera or Google Lens,
  then *Share* the link to *TV Remote*, or copy and paste it.
- **Open the link:** for the default relay the app also handles the link
  itself. Android 12+ sends web links to the browser unless you allow it under
  *App info → Open by default → Add link*.

The link is kept only in the app's private storage (excluded from backups).
The app connects straight away next time. *Disconnect* erases it.

## Graph

In TV Remote 1.6+, tap **Graph** beside **Send** while the TV is online.
Each tap on **Refresh** requests a new accessibility tree from the active
TV window (`read_screen`, up to 900 nodes). The preview continues independently.
The header shows the package, local read time, received and reported node
counts, and **truncated** when the TV reports reaching the limit.

Indentation shows the hierarchy. Each line includes the class, available
labels, flags and screen bounds. **▶** marks input or accessibility focus.
Some apps, including Netflix and Prime Video, may expose only an unlabeled
root or no nodes at all. Check the preview in that case.

**Copy** and **Share** use the formatted text. **Copy JSON** copies the
original response's `data` object with indentation. Review labels for private
information before sharing. **Close** returns to the controls.

## TV setup (ADB auto-fix)

TV Remote 1.5+ unblocks TV Bridge's accessibility from the phone, for TVs where TV Bridge
cannot do it by itself (see the main README, *Automatic unblock over ADB*).
Phone and TV must be on the same Wi-Fi, with *Network debugging* on.

1. Tap **TV setup**, type the TV's local address and tap **Pair**.
2. On the TV tick *Always allow from this computer*, then *Allow*.

Keep Network debugging on. At pairing and whenever the TV reports
accessibility off while TV Remote is open, the phone runs two fixed commands:

```sh
appops set com.henrique.tvbridge ACCESS_RESTRICTED_SETTINGS allow
pm grant com.henrique.tvbridge android.permission.WRITE_SECURE_SETTINGS
```

TV Bridge can then turn accessibility back on automatically. Retries start
after a minute and back off to 15 minutes. If either command fails, check
the error and follow the fallback steps in TV Bridge.
*Unblock now* in the same dialog does it on demand. The RSA key stays in the
app's private storage. This is the only part of the app that talks to the TV
directly; nothing about it goes through the relay.

## Behaviour

- Screenshots are requested only while the app is in the foreground. If one is
  slow, cycles are skipped instead of piling up. Remote 1.3 sends buttons
  and taps in order on a separate thread. With TV Bridge 1.7 the preview
  requests a 640 px JPEG at quality 55 (96 KiB maximum). Identical frames
  keep the previous picture without transferring the JPEG again.
- Buttons are disabled while the TV is offline or not responding, so no key
  press is accepted while disconnected. The updated relay rejects offline
  requests and gives Remote commands a five-second queue lifetime.
- Send types the box's text on the TV with `type_text` (up to 200 characters,
  replacing what was there; it does not press the TV's enter). Open the app's
  search first. Buttons and taps are disabled while it types. The line below
  shows the route used, whether it was verified, and changed or skipped
  characters. The box is emptied only on success; it keeps the text on failure,
  on a mismatch, or if you leave the app before the answer arrives.
- DRM-protected video shows as a black picture. That is expected.
- The next preview request discards the previous result on updated relays.
  Older relays use a zero-length `wait` with the same ID to replace the image.
  Remaining results expire after ten minutes.

## Build

```sh
bash remote/build.sh   # needs JDK 17 + Android SDK build-tools 34
```

Produces `remote/tv-remote.apk`. It is signed with `app/debug.keystore` when
present (CI restores it there), otherwise with a generated
`remote/debug.keystore`. Install it by sideloading.
