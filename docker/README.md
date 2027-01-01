# Google TV with TV Bridge

Run one headless Google TV emulator in Docker Compose. The Linux AMD64
image contains Java 17, Android SDK tools and a 1080p TV virtual device.
The entrypoint installs TV Bridge at startup. No APK or signing key is
needed in the build context.

## Start

From the repository root, with Docker Compose v2 installed, run

```sh
cd docker
docker compose up --build
```

Building downloads several GB and accepts the Android SDK licenses.
Review the terms before building. Allow extra RAM beyond the guest's
default 2048 MB. The first boot can take many minutes, especially without
KVM. Watch for the host ADB instructions in the logs. The health check
requires completed setup and Android's boot flag. It does not test relay
connectivity.

## Pair privately

Install Android platform-tools on the host. In another terminal, run

```sh
adb connect localhost:5555
adb devices
umask 077
adb -s localhost:5555 exec-out screencap -p > "$HOME/pairing.png"
```

Use the serial printed by `adb devices` if it differs. Open the PNG in your home directory
privately. If Android shows setup or an authorization dialog, complete it
using a trusted display client such as scrcpy or the container's own ADB
connection. To capture directly through Compose from the docker directory,
run

```sh
docker compose exec -T tv-bridge-emulator adb -s emulator-5554 exec-out screencap -p > "$HOME/pairing.png"
```

Open **TV Bridge** and scan its QR code. Send the **full URL**, including
the fragment after `#`, privately to the trusted agent. The URL is a
password. Delete the screenshot, keep it out of Git and logs, and generate
a new code in the app if it leaks. Protect the Android volume as well.
There is no VNC server. The guest needs outbound HTTPS to the relay even
when installation works offline.

**Never expose ADB to the internet.** Compose binds only to host
127.0.0.1. Inside Docker, port 15555 forwards to emulator ADB on loopback
5555. Keep untrusted containers off this network. Console 5554 stays
internal. The agent only needs the pairing URL. For remote administration,
use an SSH tunnel, optionally over Tailscale, then connect locally.

```sh
ssh -N -L 127.0.0.1:1555:127.0.0.1:5555 user@docker-host
# In a second terminal
adb connect 127.0.0.1:1555
```

## Linux acceleration

On an x86-64 Linux host, check `ls -l /dev/kvm` and enable virtualization
in the firmware if needed. When the device exists, create
`docker-compose.override.yml` alongside the Compose file with

```yaml
services:
  tv-bridge-emulator:
    devices:
      - /dev/kvm:/dev/kvm
    group_add:
      - "${KVM_GID}"
```

Run `export KVM_GID=$(stat -c %g /dev/kvm)` before Compose commands in
that shell. This grants the non-root emulator process the device group.
Check acceleration with
`docker compose exec tv-bridge-emulator emulator -accel-check`.
Remove the override on hosts without KVM.

## macOS

Docker Desktop runs Linux in a VM without direct access to the Mac's
hypervisor through /dev/kvm. Software emulation is slow. On Apple Silicon
the AMD64 container adds another translation layer and may fail to boot.
Prefer Android Studio's native emulator on Mac. Create a Google TV device
with a system image matching the host architecture, start it and install
the same [release APK](https://github.com/hcesar/tv-bridge/releases/latest)
with `adb -e install -r /path/to/tv-bridge-VERSION.apk`. Follow the
[app setup instructions](../README.md#install) for permissions and pairing.

## Updates and saved state

Each startup checks GitHub's latest release for `tv-bridge-<version>.apk`.
A changed asset ID triggers a download, including replacements within a
release. A failed check or download falls back to the saved APK.
The first start needs GitHub access or a local file.

- Run `docker compose restart` to check for updates and reapply permissions.
- Run `FORCE_UPDATE=1 docker compose up -d --force-recreate` to download again.
- To use a trusted local APK, add the following to an override file.
  Merge it under the same service if using KVM. Ensure the mounted file
  exists and is readable by the container user. Run `docker compose up -d`.
  Remove these entries to resume release checks.

```yaml
services:
  tv-bridge-emulator:
    volumes:
      - /absolute/path/to/tv-bridge.apk:/local.apk:ro
    environment:
      APK_PATH: /local.apk
```

Set `API_LEVEL=31` in a local `.env` file in this directory and run
`docker compose up --build` for Android 12. Use `API_LEVEL=33` for the
default Android 13. Each API has its own Android volume and pairing state.
Both share the APK cache. Use `docker compose down` to retain state.
**`docker compose down -v` deletes project volumes**, including saved
Android data, pairing credentials and cached downloads.

## Troubleshooting

- **Boot timeout** — Check the logs and KVM permissions. Increase
  `BOOT_TIMEOUT=3600` (seconds) in `.env` for software emulation.
  Adjust `MEMORY_MB` to fit Docker's memory limit. Apply environment
  changes with `docker compose up -d --force-recreate`.
- **Slow restarts** — Try `SNAPSHOT=1` for Quick Boot where supported.
  Stop with `docker compose stop` so the emulator can save state.
  Return to `SNAPSHOT=0` for a cold boot after image or GPU changes.
- **Black screen** — Check boot progress, wake the screen with
  `adb -s localhost:5555 shell input keyevent KEYCODE_WAKEUP`, and try
  `GPU=software` if the emulator rejects the default `swiftshader_indirect`.
  `GPU=host` needs compatible GPU access inside Docker. Protected video
  may always appear black in captures.
- **Accessibility off after update** — Restart the service. Setup preserves
  other enabled services and requests secure settings and notification
  access for TV Bridge. Check Android's Accessibility and Notification
  access screens and the [restricted settings notes](../README.md#android-1314-the-accessibility-switch-keeps-turning-itself-off).
- **Install rejected** — Check for a downgrade or signing key mismatch.
  Use a compatible signed APK to keep existing app data.
