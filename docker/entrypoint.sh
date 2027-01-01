#!/usr/bin/env bash
set -euo pipefail

pkg=com.henrique.tvbridge
cache="$HOME/cache"
ready=/tmp/bridge-ready
log() { echo "[tv-bridge] $*" >&2; }
device() { adb -s emulator-5554 "$@"; }
booted() { [[ $(timeout 8 adb -s emulator-5554 shell getprop sys.boot_completed 2>/dev/null) == 1 ]]; }

if [[ ${1:-} == health ]]; then
    [[ -f $ready ]] && booted || exit 1
    exit 0
fi

shutdown() {
    trap - EXIT TERM INT
    rm -f "$ready"
    if [[ -n ${proxy:-} ]]; then kill "$proxy" 2>/dev/null || true; fi
    if [[ -n ${emu:-} ]] && kill -0 "$emu" 2>/dev/null; then
        log "Stopping emulator..."
        timeout 10 adb -s emulator-5554 emu kill || kill -TERM "$emu" || true
        wait "$emu" || true
    fi
}

start_emulator() {
    local args=(-avd tvbridge -port 5554 -no-window -no-audio
                -gpu "${GPU:-swiftshader_indirect}" -memory "${MEMORY_MB:-2048}")
    if [[ ${SNAPSHOT:-0} != 1 ]]; then args+=(-no-snapshot); fi
    if [[ ! -r /dev/kvm || ! -w /dev/kvm ]]; then
        log "No usable /dev/kvm. Software emulation can take many minutes."
        args+=(-accel off)
    fi
    adb start-server
    emulator "${args[@]}" &
    emu=$!
    # The emulator's ADB socket listens on container loopback.
    socat TCP4-LISTEN:15555,reuseaddr,fork TCP4:127.0.0.1:5555 &
    proxy=$!
}

wait_for_boot() {
    local start=$SECONDS limit=${BOOT_TIMEOUT:-1800}
    until booted; do
        if ! kill -0 "$emu" 2>/dev/null; then log "Emulator exited during boot."; return 1; fi
        if (( SECONDS - start >= limit )); then log "Boot timed out."; return 1; fi
        log "Waiting for Android ($((SECONDS - start))s / ${limit}s)..."
        sleep 10 &
        wait $!
    done
}

fetch_release() {
    local asset id url size
    asset=$(curl -fsSL --max-time 30 https://api.github.com/repos/hcesar/tv-bridge/releases/latest |
        jq -er '[.assets[] | select(.name | test("^tv-bridge-.*[.]apk$"))] |
            select(length == 1) | .[0] | [.id,.browser_download_url,.size] | @tsv') || return 1
    IFS=$'\t' read -r id url size <<< "$asset"
    [[ $id =~ ^[0-9]+$ && $url == https://github.com/hcesar/tv-bridge/releases/download/* ]] || return 1
    if [[ ${FORCE_UPDATE:-0} != 1 && -s $cache/bridge.apk && -f $cache/id &&
          $(cat "$cache/id") == "$id" ]]; then return 0; fi
    log "Downloading TV Bridge release asset $id..."
    curl -fsSL --max-time 180 "$url" -o "$cache/download.part" || return 1
    [[ $(stat -c %s "$cache/download.part") == "$size" ]] || return 1
    unzip -tq "$cache/download.part" >/dev/null || return 1
    mv "$cache/download.part" "$cache/bridge.apk" || return 1
    echo "$id" > "$cache/id"
}

install_bridge() {
    local apk=${APK_PATH:-$cache/bridge.apk}
    if [[ -z ${APK_PATH:-} ]] && ! fetch_release; then
        log "Release unavailable. Trying the cached APK."
    fi
    if [[ ! -s $apk || ! -r $apk ]]; then
        log "No readable APK at $apk. Check network access or mount a local APK."
        return 1
    fi
    device install -r "$apk"
}

configure_bridge() {
    local service="$pkg/$pkg.TvAccessibilityService" enabled
    if (( $(device shell getprop ro.build.version.sdk) >= 33 )); then
        device shell appops set "$pkg" ACCESS_RESTRICTED_SETTINGS allow || log "Restricted settings unchanged."
    fi
    device shell pm grant "$pkg" android.permission.WRITE_SECURE_SETTINGS || log "Automatic repair unavailable."
    enabled=$(device shell settings get secure enabled_accessibility_services)
    [[ $enabled != null ]] || enabled=
    case ":$enabled:" in
        *":$service:"*|*":$pkg/.TvAccessibilityService:"*) ;;
        *) device shell settings put secure enabled_accessibility_services "${enabled:+$enabled:}$service" ;;
    esac
    device shell settings put secure accessibility_enabled 1
    device shell cmd notification allow_listener "$pkg/$pkg.MediaListener" || log "Grant notification access manually."
    device shell am start -W -n "$pkg/.MainActivity"
}

rm -f "$ready"
trap shutdown EXIT
trap 'exit 0' TERM INT
start_emulator
wait_for_boot
install_bridge
configure_bridge
touch "$ready"
log "Host ADB: adb connect localhost:5555"
log "View TV Bridge on screen or capture privately with adb -s localhost:5555 exec-out screencap -p > pairing.png"
log "Scan the QR code and send the full URL privately to your trusted agent. It is a password. Delete the screenshot."
wait -n "$emu" "$proxy"
