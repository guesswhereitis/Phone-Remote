#!/usr/bin/env python3
"""Operator CLI: send commands to the phone and print what it answers.

Config: PHONE_URL / PHONE_KEY env vars, or the file .relay in the project root
(url=..., key=...). Uses the local daemon (tools/opd.mjs, port 8765) when it
runs, which keeps the connection open; otherwise calls the relay directly.

Targets: a number is an element index from the last screen; anything else is
text (visible text, description or view id) — the phone finds it, scrolling
the page if needed.

  phone.py status
  phone.py ui [--full]                  screen (--full: keyboard, system bars)
  phone.py shot [max]                   screenshot -> shots/latest.jpg
  phone.py tap 12 | tap "Язык" | tap X Y
  phone.py long 12 | long "текст"
  phone.py type "text" [target] [--enter] [--append]
  phone.py swipe X1 Y1 X2 Y2 [ms]
  phone.py scroll down|up|left|right [target]
  phone.py key back|home|recents|notifications|quick|power|lock|screenshot
  phone.py launch telegram              by name or package
  phone.py open locale|wifi|bluetooth|battery|display|sound|apps|app-info PKG|...
  phone.py intent ACTION [DATA]
  phone.py waitfor "текст" [ms] [--gone]
  phone.py seq 'tap Язык; waitfor Применить; tap Применить'
  phone.py url https://...   |  apps  |  wake  |  wait [ms]  |  log [n]
  phone.py state                        screen on/locked, network, battery, app in front
  phone.py notifs [n]                   recent notifications (text)
  phone.py waitchange [ms] ["текст"]    block until the screen changes / text appears

Flags: --shot (add a screenshot), --noui, --exact, --noscroll, --settle MS
  --pkg PKG     act only if PKG is in front (checked on the phone, no extra trip)
  --q TEXT      screen: only lines containing TEXT     --click  only interactive lines
  --len N       longer texts in the screen (default 90)
  --crop X1,Y1,X2,Y2  cut the screenshot on the phone   --webp  smaller screenshot
  --ifchanged   no screen text if it is the same as last time
"""
import base64, json, os, shlex, subprocess, sys, time, urllib.request, urllib.error

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
DAEMON = "http://127.0.0.1:" + os.environ.get("OPD_PORT", "8765")

SETTINGS = {
    "settings": "android.settings.SETTINGS",
    "locale": "android.settings.LOCALE_SETTINGS",
    "language": "android.settings.LOCALE_SETTINGS",
    "wifi": "android.settings.WIFI_SETTINGS",
    "bluetooth": "android.settings.BLUETOOTH_SETTINGS",
    "mobile": "android.settings.DATA_ROAMING_SETTINGS",
    "airplane": "android.settings.AIRPLANE_MODE_SETTINGS",
    "display": "android.settings.DISPLAY_SETTINGS",
    "sound": "android.settings.SOUND_SETTINGS",
    "battery": "android.intent.action.POWER_USAGE_SUMMARY",
    "apps": "android.settings.APPLICATION_SETTINGS",
    "notifications": "android.settings.ALL_APPS_NOTIFICATION_SETTINGS",
    "accessibility": "android.settings.ACCESSIBILITY_SETTINGS",
    "date": "android.settings.DATE_SETTINGS",
    "location": "android.settings.LOCATION_SOURCE_SETTINGS",
    "security": "android.settings.SECURITY_SETTINGS",
    "storage": "android.settings.INTERNAL_STORAGE_SETTINGS",
    "about": "android.settings.DEVICE_INFO_SETTINGS",
    "developer": "android.settings.APPLICATION_DEVELOPMENT_SETTINGS",
    "keyboard": "android.settings.INPUT_METHOD_SETTINGS",
    "nfc": "android.settings.NFC_SETTINGS",
    "vpn": "android.settings.VPN_SETTINGS",
}
APP_PAGES = {
    "app-info": "android.settings.APPLICATION_DETAILS_SETTINGS",
    "app-notifications": "android.settings.APP_NOTIFICATION_SETTINGS",
}


def config():
    url, key = os.environ.get("PHONE_URL"), os.environ.get("PHONE_KEY")
    path = os.path.join(ROOT, ".relay")
    if (not url or not key) and os.path.exists(path):
        for line in open(path):
            k, _, v = line.strip().partition("=")
            if k == "url" and not url: url = v
            if k == "key" and not key: key = v
    if not url or not key:
        sys.exit("нет PHONE_URL/PHONE_KEY и файла .relay")
    return url.rstrip("/"), key


def _post(url, body, headers, timeout):
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(url, data=data, method="POST" if data else "GET", headers=headers)
    with urllib.request.urlopen(req, timeout=timeout) as r:
        return json.load(r)


_spawned = False


def _start_daemon():
    """Start tools/opd.mjs in the background (one warm WebSocket for all commands)."""
    global _spawned
    if _spawned: return False
    _spawned = True
    try:
        log = open(os.path.join(ROOT, "shots", "opd.log"), "a") if os.path.isdir(os.path.join(ROOT, "shots")) else subprocess.DEVNULL
        subprocess.Popen(["node", os.path.join(ROOT, "tools", "opd.mjs")], stdout=log, stderr=log,
                         stdin=subprocess.DEVNULL, start_new_session=True, cwd=ROOT)
    except OSError:
        return False
    for _ in range(40):
        time.sleep(0.1)
        try:
            urllib.request.urlopen(DAEMON + "/health", timeout=1).read(); return True
        except Exception:
            pass
    return False


def call(path, body=None, timeout=130):
    # 1) local daemon with a warm connection (started on demand)
    for attempt in range(2):
        try:
            return _post(DAEMON + path, body if body is not None else {}, {"Content-Type": "application/json"}, timeout)
        except (urllib.error.URLError, ConnectionError, OSError):
            if attempt or os.environ.get("NO_OPD") or not _start_daemon(): break
    # 2) direct to the relay
    url, key = config()
    headers = {"Authorization": "Bearer " + key, "Content-Type": "application/json",
               "User-Agent": "phone-remote-cli/0.2"}
    try:
        return _post(url + path, body, headers, timeout)
    except urllib.error.HTTPError as e:
        try: return json.load(e)
        except Exception: return {"ok": False, "error": f"HTTP {e.code}"}
    except (urllib.error.URLError, TimeoutError, OSError) as e:
        return {"ok": False, "error": f"сервер недоступен: {getattr(e, 'reason', e)}"}


def num(s):
    return float(s) if "." in s else int(s)


def isnum(s):
    try: num(s); return True
    except ValueError: return False


def target(cmd, s):
    if isnum(s): cmd["i"] = int(s)
    else: cmd["t"] = s


def build(args, flags):
    """Turn one command line (list of words) into a command dict."""
    op, rest = args[0], args[1:]
    cmd = {"op": op}
    if op in ("tap", "long"):
        if len(rest) == 2 and isnum(rest[0]) and isnum(rest[1]):
            cmd["x"], cmd["y"] = num(rest[0]), num(rest[1])
        else:
            target(cmd, " ".join(rest))
        if "--gesture" in flags: cmd["gesture"] = True
    elif op == "type":
        cmd["text"] = rest[0]
        if len(rest) > 1: target(cmd, " ".join(rest[1:]))
        if "--enter" in flags: cmd["enter"] = True
        if "--append" in flags: cmd["append"] = True
    elif op == "swipe":
        cmd.update(x1=num(rest[0]), y1=num(rest[1]), x2=num(rest[2]), y2=num(rest[3]))
        if len(rest) > 4: cmd["ms"] = int(rest[4])
    elif op == "scroll":
        cmd["dir"] = rest[0] if rest else "down"
        if len(rest) > 1: target(cmd, " ".join(rest[1:]))
    elif op == "key":
        cmd["key"] = rest[0]
    elif op == "launch":
        cmd["app"] = " ".join(rest)
    elif op == "open":
        page = rest[0]
        if page in APP_PAGES:
            pkg = rest[1] if len(rest) > 1 else "dev.remote.phone"
            cmd = {"op": "intent", "action": APP_PAGES[page], "data": "package:" + pkg}
            if page == "app-notifications":
                cmd = {"op": "intent", "action": APP_PAGES[page],
                       "extras": {"android.provider.extra.APP_PACKAGE": pkg}}
        elif page in SETTINGS:
            cmd = {"op": "intent", "action": SETTINGS[page]}
        else:
            sys.exit("неизвестная страница: " + page + " (есть: " + ", ".join(list(SETTINGS) + list(APP_PAGES)) + ")")
    elif op == "intent":
        cmd["action"] = rest[0]
        if len(rest) > 1: cmd["data"] = rest[1]
    elif op in ("waitfor", "wait_for"):
        cmd = {"op": "wait_for", "t": rest[0]}
        if len(rest) > 1: cmd["timeout"] = int(rest[1])
        if "--gone" in flags: cmd["gone"] = True
    elif op == "url":
        cmd["url"] = rest[0]
    elif op == "shot":
        if rest: cmd["max"] = int(rest[0])
    elif op == "wait":
        cmd["ms"] = int(rest[0]) if rest else 1000
    elif op in ("log", "notifs"):
        if rest: cmd["n"] = int(rest[0])
    elif op == "waitchange":
        cmd = {"op": "wait_change", "timeout": int(rest[0]) if rest and isnum(rest[0]) else 30000}
        txt = [r for r in rest if not isnum(r)]
        if txt: cmd["t"] = " ".join(txt)
    if "--exact" in flags: cmd["exact"] = True
    if "--noscroll" in flags: cmd["scroll"] = False
    if fval(flags, "--pkg"): cmd["pkg"] = fval(flags, "--pkg")
    return cmd


VALUED = ("--settle", "--pkg", "--q", "--len", "--crop")


def split_flags(words):
    """Returns (args, flags, settle); valued flags land in flags as '--name=value'."""
    flags, args, settle, i = set(), [], None, 0
    while i < len(words):
        w = words[i]
        if w == "--settle": settle = int(words[i + 1]); i += 2; continue
        if w in VALUED: flags.add(w + "=" + words[i + 1]); i += 2; continue
        if w.startswith("--"): flags.add(w)
        else: args.append(w)
        i += 1
    return args, flags, settle


def fval(flags, name):
    for f in flags:
        if f.startswith(name + "="): return f.split("=", 1)[1]
    return None


HASH_FILE = os.path.join(ROOT, "shots", ".ui_hash")


def cmd(op, **kw):
    """Python API: phone.cmd("tap", x=1, y=2, pkg="com.chess", ui=False) -> reply dict."""
    c = {"op": op, **kw}
    t = c.get("timeout")
    return call("/cmd", c, timeout=(t / 1000 + 10) if t else 130)


def main(argv):
    if not argv or argv[0] in ("-h", "--help"):
        print(__doc__); return
    args, flags, settle = split_flags(argv)
    op = args[0]

    if op == "status":
        print(json.dumps(call("/status"), ensure_ascii=False, indent=1)); return

    if op == "seq":
        steps = []
        for part in " ".join(args[1:]).split(";"):
            if not part.strip(): continue
            a, f, s = split_flags(shlex.split(part))
            st = build(a, f)
            if s is not None: st["settle"] = s
            steps.append(st)
        cmd = {"op": "seq", "steps": steps, "timeout": 60000}
    else:
        cmd = build(args, flags)
        if settle is not None: cmd["settle"] = settle
    if "--shot" in flags: cmd["shot"] = True
    if "--noui" in flags: cmd["ui"] = False
    if "--full" in flags: cmd["ui"] = "full"
    if fval(flags, "--pkg"): cmd["pkg"] = fval(flags, "--pkg")
    if fval(flags, "--q"): cmd["q"] = fval(flags, "--q")
    if fval(flags, "--len"): cmd["len"] = int(fval(flags, "--len"))
    if "--click" in flags: cmd["only"] = "click"
    if fval(flags, "--crop"): cmd["crop"] = [int(v) for v in fval(flags, "--crop").split(",")]
    if "--webp" in flags: cmd["fmt"] = "webp"
    if "--ifchanged" in flags and os.path.exists(HASH_FILE): cmd["since"] = open(HASH_FILE).read().strip()

    t0 = time.time()
    res = call("/cmd", cmd, timeout=(cmd.get("timeout", 0) / 1000 + 15) if cmd.get("timeout") else 130)
    total = int((time.time() - t0) * 1000)

    shot = res.pop("shot", None)
    ui = res.pop("ui", None)
    apps = res.pop("apps", None)
    log = res.pop("log", None)
    notifs = res.pop("notifs", None)
    if res.get("ui_hash"):
        try:
            os.makedirs(os.path.dirname(HASH_FILE), exist_ok=True); open(HASH_FILE, "w").write(res["ui_hash"])
        except OSError: pass
    ok = res.get("ok")
    head = "OK" if ok else "ОШИБКА: " + str(res.get("error"))
    timing = f"всего {total} мс, телефон {res.get('phone_ms', '?')} мс"
    extra = {k: v for k, v in res.items() if k not in ("ok", "error", "id", "phone_ms", "relay_ms", "ui_hash")}
    print(f"{head}  ({timing}){'  ' + json.dumps(extra, ensure_ascii=False) if extra else ''}")
    if shot:
        p = save_shot(shot)
        off = f" + ({shot['x0']},{shot['y0']})" if "x0" in shot else ""
        print(f"скриншот: {p} ({shot['w']}x{shot['h']}, масштаб {shot['scale']:.3f} — "
              f"координаты экрана = пиксели / масштаб{off})")
    if notifs: print("\n".join(notifs))
    if res.get("ui_same"): print("(экран не изменился)")
    if res.get("changed") is False: print("ВНИМАНИЕ: после действия экран тот же — похоже, нажатие не сработало")
    if apps: print("\n".join(apps))
    if log: print(log)
    if ui: print(ui.rstrip())


def save_shot(shot, name="latest"):
    """Write a screenshot from a reply to shots/<name>.jpg|.webp and return the path (old file removed first)."""
    os.makedirs(os.path.join(ROOT, "shots"), exist_ok=True)
    ext = "webp" if "webp" in shot else "jpg"
    for e in ("jpg", "webp"):
        try: os.remove(os.path.join(ROOT, "shots", f"{name}.{e}"))
        except OSError: pass
    p = os.path.join(ROOT, "shots", f"{name}.{ext}")
    with open(p, "wb") as f: f.write(base64.b64decode(shot[ext]))
    return p


if __name__ == "__main__":
    main(sys.argv[1:])
