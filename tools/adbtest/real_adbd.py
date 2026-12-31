#!/usr/bin/env python3
"""AdbClient against a real adbd (the Linux build in Debian/Ubuntu's "adbd" package).

Plays the part of Android's framework (the "Allow debugging?" dialog) and fakes
`appops` and `pm`, so it proves the protocol and the authorization flow, not what
Android does with the commands.

Debian patches that adbd to never require authentication. Give the address of its
`auth_required` flag in ADBD_AUTH_FLAG and it is set back in the running process:
`objdump -d adbd`, find the `cmpb $0x0` on a global just before the code that
logs "authentication not required" (0x6a680 for 34.0.5-12build1 amd64).

Run as root in a THROWAWAY container only (it writes /data/misc/adb/adb_keys):
    ADBD=/path/to/adbd ADBD_AUTH_FLAG=0x... [LD_LIBRARY_PATH=...] python3 -I tools/adbtest/real_adbd.py
"""
import os, pathlib, shutil, socket, subprocess, sys, tempfile, threading, time

ROOT = pathlib.Path(__file__).resolve().parents[2]
PORT = "15555"
KEYS = pathlib.Path("/data/misc/adb/adb_keys")

mode = "deny"   # what the person does in the dialog: deny | once | always
prompts = []


def framework(conn):
    while True:
        data = conn.recv(65536)
        if not data:
            return
        if data[:2] != b"PK":
            continue
        prompts.append(data[2:])
        if mode == "deny":
            conn.send(b"NO")    # "Cancel" in the dialog
            continue
        if mode == "always":
            KEYS.write_bytes(data[2:].rstrip(b"\0") + b"\n")
        conn.send(b"OK")


def require_auth(pid, binary, flag):
    for line in open(f"/proc/{pid}/maps"):
        if line.rstrip().endswith(binary):
            base = int(line.split("-")[0], 16)
            break
    else:
        sys.exit("adbd is not running")
    with open(f"/proc/{pid}/mem", "r+b", buffering=0) as mem:
        mem.seek(base + flag)
        mem.write(b"\1")


def main():
    global mode
    adbd = os.environ["ADBD"]
    if KEYS.exists():
        sys.exit("adbd files already exist; use a throwaway container")
    java_home = os.environ.get("JAVA_HOME") or os.path.expanduser("~/workspace/tools/android/jdk")
    work = pathlib.Path(tempfile.mkdtemp())
    SOCK = work / "adbd.sock"
    KEYS.parent.mkdir(parents=True, exist_ok=True)
    proc = None
    try:
        classes = work / "classes"
        src = ROOT / "tools/adbtest/com/henrique/tvbridge"
        subprocess.run([f"{java_home}/bin/javac", "-d", str(classes),
                        str(ROOT / "app/src/com/henrique/tvbridge/AdbClient.java"),
                        str(src / "AdbRealDriver.java")], check=True)
        shim = work / "shim.so"
        subprocess.run(["gcc", "-shared", "-fPIC", "-o", str(shim),
                        str(ROOT / "tools/adbtest/shim.c")], check=True)
        fake = work / "bin"
        fake.mkdir()
        ran = work / "ran.log"
        for name in ("appops", "pm"):
            (fake / name).write_text(
                f'#!/bin/sh\necho "{name} $*" >> {ran}\n'
                f'[ -e {work}/fail-{name} ] && {{ echo "Error: refused"; exit 255; }}\nexit 0\n')
            (fake / name).chmod(0o755)

        server = socket.socket(socket.AF_UNIX, socket.SOCK_SEQPACKET)
        server.bind(str(SOCK))
        server.listen(4)
        env = dict(os.environ, ADBD_PORT=PORT, LD_PRELOAD=str(shim),
                   ANDROID_SOCKET_adbd=str(server.fileno()),
                   PATH=f"{fake}:{os.environ['PATH']}")
        log = open(work / "adbd.log", "wb")
        proc = subprocess.Popen([adbd], env=env, pass_fds=[server.fileno()],
                                stdout=log, stderr=log)
        time.sleep(1.5)
        dialog = socket.socket(socket.AF_UNIX, socket.SOCK_SEQPACKET)
        dialog.connect(str(SOCK))
        threading.Thread(target=framework, args=(dialog,), daemon=True).start()
        require_auth(proc.pid, os.path.realpath(adbd), int(os.environ["ADBD_AUTH_FLAG"], 0))

        def client(op):
            out = subprocess.run(
                [f"{java_home}/bin/java", "-Djava.net.preferIPv4Stack=true", "-cp", str(classes),
                 "com.henrique.tvbridge.AdbRealDriver", str(work / "key"), PORT, op],
                capture_output=True, text=True, timeout=60)
            print(f"  [{mode}] {op}: {out.stdout.strip() or out.stderr.strip()}")
            return out.stdout.strip()

        def commands():
            return ran.read_text().splitlines() if ran.exists() else []

        assert client("check").startswith("NOT_AUTHORIZED") and not prompts
        assert client("allow").startswith("NOT_AUTHORIZED") and not prompts and not commands()
        assert client("pair").startswith("PROMPT NOT_AUTHORIZED") and len(prompts) == 1
        mode = "once"
        r = client("pair")
        assert r.startswith("PROMPT NOT_AUTHORIZED") and "Always allow" in r, r
        mode = "always"
        assert client("pair") == "PROMPT OK"
        assert b"test@host" in prompts[-1] and KEYS.exists()
        shown = len(prompts)
        assert client("check") == "OK"
        assert client("allow") == "OK"
        assert commands() == [
            "appops set com.henrique.tvbridge ACCESS_RESTRICTED_SETTINGS allow",
            "pm grant com.henrique.tvbridge android.permission.WRITE_SECURE_SETTINGS"], commands()
        for name in ("appops", "pm"):
            failure = work / f"fail-{name}"
            failure.touch()
            r = client("allow")
            assert r.startswith("COMMAND_FAILED") and "Error: refused" in r, r
            failure.unlink()
        assert len(prompts) == shown, "a dialog appeared without the person asking"
        KEYS.unlink()   # "Revoke USB debugging authorizations"
        assert client("allow").startswith("NOT_AUTHORIZED") and len(prompts) == shown
        print("real_adbd.py: all scenarios passed")
    finally:
        if proc:
            proc.kill()
        KEYS.unlink(missing_ok=True)
        shutil.rmtree(work, ignore_errors=True)


if __name__ == "__main__":
    main()
