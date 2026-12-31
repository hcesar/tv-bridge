#!/usr/bin/env python3
"""Pilota o TV Bridge pelo relay. Uso: TVBRIDGE_URL=<url do QR> pilot.py '<json de comandos>'
Ex.: pilot.py '[{"cmd":"state"}]'  (ids são gerados se faltarem)
Imprime resultados resumidos; read_screen vira lista compacta de nós com texto/desc."""
import json, os, sys, time, urllib.request

url = os.environ["TVBRIDGE_URL"]
base, _, frag = url.partition("#")
room = base.rstrip("/").split("/r/")[-1]
origin = base.split("/r/")[0]
token = frag

def req(method, path, body=None):
    r = urllib.request.Request(origin + path, method=method,
        data=json.dumps(body).encode() if body is not None else None,
        headers={"Authorization": "Bearer " + token, "content-type": "application/json",
                 "User-Agent": "curl/8.0 TVBridgePilot/1.0"})
    with urllib.request.urlopen(r, timeout=70) as resp:
        return json.load(resp)

cmds = json.loads(sys.argv[1])
for i, c in enumerate(cmds):
    c.setdefault("id", f"c{int(time.time()*1000)%100000000}-{i}")
ids = [c["id"] for c in cmds]
print(req("POST", f"/r/{room}/commands", {"commands": cmds}))
deadline = time.time() + 180
got = {}
while time.time() < deadline and len(got) < len(ids):
    out = req("GET", f"/r/{room}/results?ids={','.join(ids)}&wait=55")
    got.update(out.get("results", {}))
    if out.get("pending"):
        print("pending:", out["pending"], "online:", out.get("deviceOnline"))
for cid in ids:
    r = got.get(cid)
    if r is None:
        print(cid, "SEM RESULTADO"); continue
    print(f"== {cid} {r.get('cmd')} ok={r.get('ok')} ms={r.get('ms')} screen={r.get('screen')}")
    if not r.get("ok"):
        print("  erro:", r.get("error")); continue
    data = r.get("data") or {}
    if r.get("cmd") == "read_screen":
        print("  pacote:", data.get("package"), "nós:", len(data.get("nodes", [])))
        for n in data.get("nodes", []):
            label = n.get("text") or n.get("desc")
            if label or n.get("focused"):
                flags = "".join(k[0].upper() for k in ("clickable","focusable","focused","editable","selected","scrollable") if n.get(k))
                print(f"  [{n['i']}] d{n['depth']} {n.get('class')} {flags} {n.get('bounds')} {label!r}")
    elif r.get("cmd") == "screenshot":
        b64 = data.pop("jpegBase64", "") or data.pop("base64", "")
        if b64:
            import base64
            path = "/tmp/tvbridge-shot.jpg"
            open(path, "wb").write(base64.b64decode(b64))
            print("  screenshot salvo em", path, len(b64), "chars b64")
        print(" ", json.dumps(data, ensure_ascii=False)[:2000])
    else:
        print(" ", json.dumps(data, ensure_ascii=False)[:4000])
