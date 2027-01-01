#!/usr/bin/env python3
"""Complete runs of the installation stick in virtual machines, driven like a person would do it: photograph the QR code on the screen,
open the page in a browser, answer the questions, wait. Then look at everything a new server must be able to do.

  runs.py <run> <iso> <work folder>        run: two | one | plain | three | raid | debian | wifi | start | screen        needs net.sh up, /dev/kvm, node, chrome, zbarimg
The work folder keeps pictures and logs (output/), the disks lie beside it.

  two     UEFI with Secure Boot, SATA + NVMe, everything on; then: new kernel, accounts and files, the real backup - and from that
          a new computer (restore, with a power cut), a new system disk with the old data disk (keep), a damaged backup and a wrong key
  one     old BIOS, one NVMe disk; power cut while copying and during the second half; no cable at first
  three   UEFI, three disks with foreign data on them (Windows, LVM, files), some parts off; the stick stays in
  raid    three disks of the same size as a RAID 5: one goes missing, a new one takes its place; then the mirror on two disks, one goes missing
  debian  a Debian 13 somebody installed himself, deploy/setup.sh from a copy of the repository
"""
import json
import os
import re
import secrets
import shutil
import socket
import subprocess
import sys
import threading
import time
import traceback

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
sys.dont_write_bytecode = True
from vm import VM, Stuck, disk  # noqa: E402

DRIVE = os.path.join(HERE, "../../setup/tests/drive.mjs")
ME = {"name": "anna", "pin": f"{secrets.randbelow(9000) + 1000}-{secrets.token_hex(4)}"}         # looked for in logs later; "admin" = made by the server
RUN, ISO, WORK = sys.argv[1], os.path.abspath(sys.argv[2]), os.path.abspath(sys.argv[3])
OUT = os.path.join(WORK, "output")
os.makedirs(OUT, exist_ok=True)
begin = time.time()
bad: list[str] = []
machines: list[VM] = []


def say(text: str) -> None:
    line = f"[{(time.time() - begin) / 60:5.1f}] {text}"
    print(line, flush=True)
    with open(os.path.join(OUT, "result.txt"), "a") as f:
        f.write(line + "\n")


def check(ok, what: str, more="") -> bool:
    say(("ok      " if ok else "WRONG   ") + what + ("" if ok or not more else f"\n        {str(more)[:1500]}"))
    if not ok:
        bad.append(what)
    return bool(ok)


def D(name: str, gb: float, bus: str, serial: str) -> dict:
    path = os.path.join(WORK, name + ".raw")
    return {"file": path if os.path.exists(path) else disk(path, gb), "bus": bus, "serial": serial}


def machine(name: str, firmware: str, disks: list[dict], card: int, stick=ISO, **kw) -> VM:
    v = VM(name, OUT, firmware, disks, stick=stick, mac=f"52:54:00:bc:c0:0{card}", tap=f"tap{card}", ram=kw.pop("ram", 3300), **kw)
    v.ip = f"192.168.20.5{card}"
    machines.append(v)
    return v


class Person:
    """drive.mjs in the background."""
    count = 0

    def __init__(self, v: VM, url: str, *more: str):
        Person.count += 1
        self.log = os.path.join(OUT, f"{v.name}-browser-{Person.count}.log")
        self.f = open(self.log, "wb")
        self.p = subprocess.Popen(["node", DRIVE, url, "--name", ME["name"], "--pin", ME["pin"], "--minutes", "50",
                                   "--pictures", f"{OUT}/page-{v.name}-{Person.count}", "--port", str(9340 + Person.count), *more],
                                  stdout=self.f, stderr=subprocess.STDOUT)

    def wait(self, minutes: float = 60) -> dict:
        try:
            self.p.wait(minutes * 60)
        except subprocess.TimeoutExpired:
            self.p.kill()
        text = open(self.log).read()
        if self.p.returncode != 0:
            raise Stuck("the page did not get through: " + text[-1500:])
        out = json.loads(text[text.index("{"):])
        ME["admin"] = out["sheet"].get("Administration password") or ME.get("admin")           # a restored server keeps the old one
        return out

    def stop(self) -> None:
        self.p.kill()
        self.p.wait()


def setup_view(v: VM) -> dict:
    try:
        return json.loads(v.ask("cat /run/bcc-setup/screen.json 2>/dev/null", 12, picture=False)[1])
    except (Stuck, ValueError):                  # nobody answers while the computer restarts
        if v.proc.poll() is not None:
            raise Stuck(f"{v.name}: switched off") from None
        return {}


def wait_percent(v: VM, step: str, percent: float, minutes: float = 25, person=None) -> None:
    """percent = of the whole setup, as on the page"""
    end = time.time() + minutes * 60
    while time.time() < end:
        if person and person.p.poll() is not None:
            raise Stuck("the page stopped: " + open(person.log).read()[-1500:])
        r = setup_view(v).get("run") or {}
        if r.get("error"):
            raise Stuck(f"the setup stopped: {r['error']}")
        if r.get("step") == step and r.get("percent", 0) >= percent:
            return
        time.sleep(1)
    raise Stuck(f"{step} did not reach {percent} %")


def follow(v: VM) -> None:
    """Pictures of the machine's screen now and then, and the restart in between."""
    def work():
        last = None
        while v.following:
            try:
                r = setup_view(v)
                now = (r.get("stage"), (r.get("run") or {}).get("step"))
                if now != last and now[0]:
                    last = now
                    v.shot("-".join(x for x in now if x))
            except (Stuck, OSError, ValueError):
                pass
            time.sleep(6)
    v.following = True
    threading.Thread(target=work, daemon=True).start()


def curl(ca: str, url: str, *more: str) -> tuple[int, str]:
    p = subprocess.run(["curl", "-sS", "--max-time", "20", "--cacert", ca, "-w", "\n%{http_code}", *more, url], capture_output=True, text=True)
    body, _, code = p.stdout.rpartition("\n")
    return int(code or 0), body or p.stderr


def sign_in(v: VM, ca: str, app: str, name: str, pw: str) -> str | None:
    port, jar = {"admin": 8444, "nas": 8443}[app], f"{WORK}/{v.name}-{app}-{name}.jar"
    code, body = curl(ca, f"https://{v.ip}:{port}/api/{app}/login", "-c", jar, "-H", "X-BCC-Request: 1", "-H", "Content-Type: application/json",
                      "-d", json.dumps({"name": name, "password": pw}))
    return jar if code == 200 else None


ERASE = r"""python3 - <<'P'
import socket
n = 512 * 512
hole = bytes(200 < i // 512 < 300 and 200 < i % 512 < 300 for i in range(n))
rgb = b"".join(b"\0\0\0" if h else b"\x80\x80\x80" for h in hole)
s = socket.socket(socket.AF_UNIX); s.settimeout(150); s.connect("/run/bcc-inpaint/sock")
s.sendall((n * 4).to_bytes(4, "big") + rgb + hole)
f = s.makefile("rb"); out = f.read(int.from_bytes(f.read(4), "big"))
print(len(out), out[(250 * 512 + 250) * 3] if out else "")
P"""


def ai_ok(v: VM, ca: str) -> None:
    """The AI models come in the background after the setup. The server only erases itself where it has the memory for it."""
    models: dict = {}
    for _ in range(75):
        code, body = curl(ca, f"https://{v.ip}/updates/models.json")
        models = json.loads(body) if code == 200 else {}
        if {"modnet", "sky", "lama"} <= set(models):
            break
        time.sleep(4)
    log = v.run("systemctl status bcc-models --no-pager; journalctl -u bcc-models -u bcc-inpaint -n 20 --no-pager -o cat", check=False)
    check({"modnet", "sky", "lama"} <= set(models), f"{v.name}: the AI models are there", log)
    for name, m in models.items():
        head = curl(ca, f"https://{v.ip}/updates/models/{m['file']}", "-I")[1].lower()
        check(f"content-length: {m['size']}" in head, f"{v.name}: model {name} can be downloaded", head)
    strong = v.ram >= 4000
    is_on = v.run("systemctl is-active bcc-inpaint.socket", check=False).strip() == "active"
    check(is_on == strong, f"{v.name}: eraser on the server is {'on' if strong else 'off'}", log)
    if strong and is_on:
        out = v.run(ERASE, 180, check=False).split()
        check(len(out) == 2 and out[0] == str(512 * 512 * 3) and abs(int(out[1]) - 128) < 30, f"{v.name}: the server erases", (out, log))


def server_ok(v: VM, sheet: dict, parts: dict, backup: bool, admin: str | None = None, person=(ME["name"], ME["pin"])) -> None:
    """Everything a finished server must be able to do, seen from another computer and from inside."""
    admin = admin or ME["admin"]
    ca = f"{WORK}/{v.name}-ca.crt"
    for _ in range(40):
        subprocess.run(["curl", "-sf", "--max-time", "10", "-o", ca, f"http://{v.ip}/bcc-root-ca.crt"])
        if os.path.exists(ca) and curl(ca, f"https://{v.ip}/")[0] == 200 and curl(ca, f"https://{v.ip}:8443/api/health")[0] == 200:
            break
        time.sleep(4)
    places = {"start page": "/", "NAS": ":8443/", "administration": ":8444/", "programs": "/updates/apps.json", "BCC app": "/updates/android.json"}
    # a copy of the repository has no apps, a stick only once they are released
    if not parts.get("apps", True) or v.run("grep -ac 'no apps in this payload' /var/log/bcc-setup.log", check=False).strip() not in ("", "0"):
        del places["programs"], places["BCC app"]
    if parts.get("vaultwarden", True):
        places["password manager"] = ":8445/alive"
    r = subprocess.run(["curl", "-si", "--max-time", "10", "--cacert", ca, f"https://{v.ip}/geraet-ok"], capture_output=True, text=True).stdout.lower()
    check(" 204" in r[:20] and f"access-control-allow-origin: http://{v.ip}\n" in r.replace("\r", ""), f"{v.name}: the page “Connect this device” sees whether the certificate is there", r[:400])
    for what, where in places.items():
        code, body = curl(ca, f"https://{v.ip}{where}")
        check(code == 200, f"{v.name}: {what} answers with the new certificate", (code, body[:300]))
        if what == "programs" and code == 200:
            have = {(a["id"], p) for a in json.loads(body)["apps"] for p in a["platforms"]}
            check({("fotos", "android"), ("kalender", "android"), ("store", "android"), ("browser-sync", "browser"), ("mediasorter", "windows"), ("mediasorter", "linux")} <= have and not any(a == "bcc-vpn" for a, _ in have),
                  f"{v.name}: all apps are offered", have or v.run("grep -a -A40 '=== apps' /var/log/bcc-setup.log", check=False))
    if parts.get("homeassistant", True):
        for _ in range(60):
            code, body = curl(ca, f"https://{v.ip}:8446/manifest.json")
            if code == 200:
                break
            time.sleep(4)
        check(code == 200, f"{v.name}: smart home answers", (code, body[:300]))
    ai_ok(v, ca)
    jar = sign_in(v, ca, "admin", "admin", admin)
    check(jar, f"{v.name}: sign-in to the administration")
    if jar:
        code, body = curl(ca, f"https://{v.ip}:8444/api/admin/server-code", "-b", jar)
        check(code == 200 and json.loads(body)["code"] == sheet["Server-Code"] and json.loads(body)["address"] == v.ip, f"{v.name}: Server-Code is right", body)
        for page in ("status", "users", "cert-qr", "security", "automations"):
            code, body = curl(ca, f"https://{v.ip}:8444/api/admin/{page}", "-b", jar)
            if code != 404:
                check(code == 200, f"{v.name}: administration /{page}", (code, body[:300]))
    check(sign_in(v, ca, "nas", *person), f"{v.name}: sign-in with name and PIN")
    check(not sign_in(v, ca, "nas", person[0], "falsch-1234"), f"{v.name}: a wrong PIN is refused")

    check(v.run(f"runuser -u {person[0]} -- cat /var/lib/bcc/bcc.db /etc/bcc/vpn-key /etc/bcc/alerts-key 2>/dev/null | wc -c", check=False).strip() == "0",
          f"{v.name}: an account of the family cannot read the database and the keys")
    facts = v.run(r"""
echo "encrypted $(findmnt -no SOURCE /srv/nas)"
echo "nasstate $(python3 -c 'import json; print(json.load(open("/var/lib/bcc/encrypt-nas.json"))["status"])' 2>&1)"
echo "encryptcheck $(bcc-encrypt-nas check | python3 -c 'import json, sys; print(json.load(sys.stdin)["encrypted"])' 2>&1)"
echo "backup $(findmnt -no SOURCE /srv/backup)"
echo "health $(tr '\n' ' ' < /var/lib/bcc/health.state 2>/dev/null)"
echo "left $(ls -d /opt/bcc-setup /var/lib/bcc-setup /run/bcc-setup /etc/systemd/system/bcc-setup* /etc/systemd/system/getty@tty1.service /opt/bcc/src/apps 2>/dev/null | xargs)"
echo "port8099 $(ss -Hltn 'sport = :8099' | wc -l)$(ufw status | grep -c 8099)"
echo "timers $(systemctl list-timers --all --no-legend | grep -o 'bcc-[a-z-]*\.timer' | sort -u | xargs)"
echo "ufw $(ufw status | head -n 1)"
echo "docker-user $(iptables -S BCC-DOCKER | grep -c '192.168.20.0/24')"
echo "zone $(timedatectl show -p Timezone --value) $(. /etc/default/locale 2>/dev/null; echo "$LANG")"
echo "old $(grep -rIl '192\.168\.178\.' /etc /usr/local/sbin /srv/www /srv/stacks/caddy/Caddyfile /srv/stacks/caddy/docker-compose.yml 2>/dev/null | grep -v '^/etc/bcc/src' | xargs)"
echo "usbguard $(systemctl is-active usbguard)"
echo "smb $(systemctl is-active smbd)"
""", 180)
    f = dict((x.split(" ", 1) + [""])[:2] for x in facts.splitlines() if " " in x)
    check(f["encrypted"] == "/dev/mapper/nas" and f["nasstate"] == "done" and f["encryptcheck"] == "True", f"{v.name}: data disk is encrypted", facts)
    check(bool(f["backup"]) == backup, f"{v.name}: backup disk {'is there' if backup else 'does not exist'}", facts)
    check(not f["left"] and f["port8099"] == "00", f"{v.name}: nothing is left of the wizard", facts)
    check({"bcc-healthcheck.timer", "bcc-container-update.timer", "bcc-nas-heal.timer"} <= set(f["timers"].split()) and ("bcc-backup.timer" in f["timers"].split()) == backup,
          f"{v.name}: all timers run", facts)
    check("active" in f["ufw"] and f["docker-user"] == "1", f"{v.name}: firewall is on and knows the home network", facts)
    check(f["zone"].startswith("Europe/Berlin"), f"{v.name}: time zone", facts)
    check(not f["old"], f"{v.name}: the address of the first server is nowhere", f["old"])
    check(f["usbguard"] == "active" and (f["smb"] == "active") == parts.get("samba", True), f"{v.name}: USB protection on, network drive as wanted", facts)
    problems = [p for p in f["health"].split("  ") if p.strip()]
    check(not problems or "backup is older" in f["health"], f"{v.name}: self-check has no complaints", f["health"])
    lid = v.run("busctl get-property org.freedesktop.login1 /org/freedesktop/login1 org.freedesktop.login1.Manager HandleLidSwitch HandleLidSwitchExternalPower", check=False)
    check(lid.count('"ignore"') == 2, f"{v.name}: as a laptop it keeps running with the lid closed", lid)
    hidden = {"PIN": person[1], "administration password": admin, "backup key": sheet.get("Backup key"), "disk key": sheet.get("Key of the data disk"), "server password": sheet.get("Password")}
    for what, x in hidden.items():
        if x:
            v.put("/run/suche", x.encode() + b"\n", "600")
            hits = v.run("(grep -rlFf /run/suche /var/log --exclude-dir=journal; journalctl -o cat | grep -v 'bcc.test' | grep -Ff /run/suche | head -3; grep -lFf /run/suche /opt/bcc -r) 2>/dev/null; rm -f /run/suche", 180, check=False).strip()
            check(not hits, f"{v.name}: {what} is in no log", hits)
    if sheet.get("Password"):
        v.put("/run/pw", sheet["Password"].encode() + b"\n", "644")
        code, out = v.ask("runuser -u nobody -- su bccsysusr -c id < /run/pw; c=$?; rm -f /run/pw; exit $c")
        check(code == 0 and "bccsysusr" in out, f"{v.name}: server password from the emergency sheet is right", out)


def no_failed(v: VM, when: str) -> None:
    v.ask("timeout 150 systemctl is-system-running --wait", 200)
    out = v.run("systemctl --failed --no-legend --plain", check=False).strip()
    check(not out, f"{v.name}: {when}: no service has failed", out + "\n" + v.run(f"for u in $(systemctl --failed --no-legend --plain | cut -d' ' -f1); do journalctl -u $u -n 25 --no-pager -o cat; done", check=False)[-1500:])


def finish(v: VM, person: Person, parts=None, backup=True, stick_stays=False, **kw) -> dict:
    r = person.wait()
    v.following = False
    sheet = r["sheet"]
    say(f"{v.name}: erased according to the page: {r['erase']}")
    check(not r["errors"], f"{v.name}: no errors in the page", r["errors"])
    for _ in range(40):
        if v.ask("[ ! -e /opt/bcc-setup ] && [ ! -e /var/lib/bcc-setup ] && [ ! -e /run/bcc-setup-clean-up.sh ]")[0] == 0:
            break
        time.sleep(2)
    time.sleep(3)
    v.shot("done")
    no_failed(v, "right after the setup")
    if backup:
        v.run("for i in $(seq 100); do systemctl is-active -q bcc-backup || [ \"$(systemctl show -P ActiveState bcc-backup)\" = activating ] || break; sleep 3; done", 400)
        out = v.run("cat /var/lib/bcc/backup.json; journalctl -u bcc-backup -n 15 --no-pager -o cat", check=False)
        check('"result": "ok"' in out and '"message": "Backed up' in out, f"{v.name}: the first backup is made", out)
    server_ok(v, sheet, parts or {}, backup, **kw)
    v.off()
    if not stick_stays:
        v.stick = None
    v.start()
    before = 0
    v.ready = 0
    say(f"{v.name}: starts {'with' if stick_stays else 'without'} the stick from the disk after {v.wait_ready(before, 240):.0f} s")
    no_failed(v, "after the restart")
    v.shot("after-restart")
    check(v.run("findmnt -no SOURCE /srv/nas", check=False).strip() == "/dev/mapper/nas", f"{v.name}: data disk is there after the restart")
    server_ok(v, sheet, parts or {}, backup, **kw)
    return sheet


def scan(v: VM, seconds=240) -> str:
    v.start()
    v.ready = 0
    say(f"{v.name}: system answers after {v.wait_ready(0, seconds):.0f} s")
    url = v.qr(180)
    v.shot("qr-code")
    check(re.fullmatch(rf"http://{re.escape(v.ip)}:8099/#[0-9A-HJKMNP-TV-Z]{{16}}", url), f"{v.name}: read the QR code from the screen", url.split("#")[0])
    return url


# ---------------------------------------------------------------- what the family has on its server
SEED = r"""
import hashlib, json, os, random, sqlite3, time
random.seed(7); c = sqlite3.connect("/var/lib/bcc/bcc.db", timeout=30); now = int(time.time())
import pwd; u = pwd.getpwnam("nas")
space = ("family",)
c.execute("INSERT OR IGNORE INTO spaces (id, pub, created_by, created_at) VALUES ('family', 'pub', 'anna', ?)", (now,))
old = os.umask(0o007)
for i in range(1500):
    n = hashlib.sha256(b"n%d" % i).hexdigest()[:24]; data = random.randbytes(random.choice((3000, 40000, 200000)))
    d = f"/srv/nas/store/{n[:2]}/{n}"; os.makedirs(d, exist_ok=True); open(f"{d}/c0", "wb").write(data)
    c.execute("INSERT INTO nodes (id, space, kind, meta, fkwrap, fkwrap_kind, size, chunks, got, complete, by, created_at, updated_at, seq) VALUES (?, ?, 'file', 'm', 'w', 'rk', ?, 1, 1, 1, 'anna', ?, ?, ?)", (n, space[0], len(data), now, now, i + 1))
    c.execute("INSERT INTO store_chunks (node, n) VALUES (?, 0)", (n,))
c.execute("INSERT INTO cal_calendars VALUES ('cal1', 'anna', 'blob-kalender', 3, ?)", (now,))
c.execute("INSERT INTO cal_members VALUES ('cal1', 'anna', 'owner', 'k', 1)")
c.execute("INSERT INTO cal_events (id, calendar, blob, seq, by) VALUES ('ev1', 'cal1', 'blob-termin', 3, 'anna')")
c.commit()
os.makedirs("/srv/nas/familie/Urlaub", exist_ok=True); open("/srv/nas/familie/Urlaub/Liste äöü.txt", "w").write("Sonnencreme\n")
for t, ds, fs in os.walk("/srv/nas"):
    for x in [t, *(f"{t}/{f}" for f in fs)]:
        if "/lost+found" not in x and "/.server" not in x and not os.path.ismount(x): os.chown(x, u.pw_uid, u.pw_gid)
"""
PRINT = r"""
(cd /srv/nas && find store familie users backups -xdev -type f -exec sha256sum {} + | sort -k2 | sha256sum; find store familie -xdev -type f | wc -l; find store familie users -xdev -printf '%M %u %g %p\n' | sort | sha256sum)
python3 - <<'P'
import hashlib, sqlite3
c = sqlite3.connect("file:/var/lib/bcc/bcc.db?mode=ro", uri=True)
print(c.execute("SELECT name, role, kind, pw_hash FROM users ORDER BY name").fetchall())
for t, cols in (("nodes", "id, meta, size, by"), ("cal_events", "id, blob"), ("cal_members", "*")): print(t, hashlib.sha256(repr(c.execute(f"SELECT {cols} FROM {t} ORDER BY 1").fetchall()).encode()).hexdigest())
P
sha256sum /etc/bcc/borg-passphrase /etc/bcc/vpn-key /etc/bcc/alerts-key /etc/bcc/ha-key /etc/bcc/vaultwarden.token /srv/stacks/caddy/site/bcc-root-ca.crt /etc/ssh/ssh_host_ed25519_key.pub
pdbedit -L -w | cut -d: -f1,4 | sort
python3 -c 'import sqlite3; print("vault", sorted(r[0] for r in sqlite3.connect("file:/srv/stacks/vaultwarden/data/db.sqlite3?mode=ro", uri=True).execute("SELECT email FROM users")), sorted(r[0] for r in sqlite3.connect("file:/srv/stacks/vaultwarden/data/db.sqlite3?mode=ro", uri=True).execute("SELECT email FROM invitations")))'
grep -c Familie /etc/fstab
"""


def family(v: VM, ca: str) -> str:
    jar = sign_in(v, ca, "admin", "admin", ME["admin"])
    for name, kind in (("ben", "person"), ("familien-laptop", "device")):
        code, body = curl(ca, f"https://{v.ip}:8444/api/admin/users", "-b", jar, "-H", "X-BCC-Request: 1", "-H", "Content-Type: application/json",
                          "-d", json.dumps({"name": name, "pin": "ben-0815", "kind": kind}))
        check(code == 200, f"{v.name}: account {name} created", (code, body))
    v.put("/root/seed.py", SEED.encode())
    v.run("python3 /root/seed.py && rm /root/seed.py", 200)
    v.run("echo '{\"rules\": [{\"name\": \"Nacht\", \"enabled\": true, \"off\": \"23:30\", \"on\": \"06:30\", \"days\": [0,1,2,3,4,5,6]}]}' | bcc-priv schedule-set")
    check("bcc-autooff-0.timer" in v.run("systemctl list-timers --all --no-legend"), f"{v.name}: night mode sets its schedule")
    return v.run(PRINT, 200)


def compare(v: VM, was: str) -> None:
    now = v.run(PRINT, 200)
    a, b = was.splitlines(), now.splitlines()
    diff = [f"before {x}\n        after  {y}" for x, y in zip(a, b) if x != y]
    check(not diff and len(a) == len(b), f"{v.name}: files, rights, accounts, calendars, keys, certificate, network drive passwords as before", "\n        ".join(diff) or now)


# ---------------------------------------------------------------- the runs
def two() -> None:
    a = machine("two", "secure", [D("a1", 100, "sata", "SYSTEM01"), D("a2", 90, "nvme", "BACKUP02")], 1)
    url = scan(a)
    follow(a)
    sheet = finish(a, Person(a, url), backup=True, stick_stays=True)
    a.stick = None
    # updates of the kernel must keep working
    code, out = a.ask("apt-get -q update && DEBIAN_FRONTEND=noninteractive apt-get -y -q install --reinstall linux-image-$(uname -r) && update-grub", 500)
    check(code == 0, "two: kernel can be renewed with apt", out[-800:])
    was = family(a, f"{WORK}/two-ca.crt")
    a.run("systemctl start --wait bcc-backup; systemctl start --wait bcc-backup-copy", 400)
    check('"result": "ok"' in a.run("cat /var/lib/bcc/backup.json"), "two: backup with the files of the family", a.run("journalctl -u bcc-backup -n 20 --no-pager -o cat"))
    # after the backup: a file and an account more. The copy on the data disk (every hour) knows the account, the backup does not.
    a.run("mkdir -p /srv/nas/store/ff/ffffffffffffffffffffffff; echo spaeter > /srv/nas/store/ff/ffffffffffffffffffffffff/c0; chown -R nas:nas /srv/nas/store/ff")
    say(f"two: starts after the kernel change in {a.restart(240):.0f} s")
    no_failed(a, "after the kernel change")
    a.off()
    key = sheet["Backup key"]
    os.unlink(f"{WORK}/a1.raw")
    subprocess.run(["cp", "--sparse=always", f"{WORK}/a2.raw", f"{WORK}/a2-copy.raw"], check=True)
    space()

    # a new computer: other disks, other card, other address; only the backup disk comes along
    n = machine("new", "uefi", [D("n1", 40, "sata", "NEUSYS1"), D("n2", 80, "nvme", "NEUDAT2"), D("a2", 0, "usb", "BACKUP02")], 2, nic="virtio-net-pci")
    url = scan(n)
    ident = json.loads(n.run("bash /opt/bcc-setup/deploy/setup/restore.sh find", 100))
    check(len(ident) == 1, "new: the backup is found", ident)
    wrong = json.loads(n.run(f"echo AAAA-BBBB-CCCC-DDDD-EEEE-FFFF-GGGG-HHHH | bash /opt/bcc-setup/deploy/setup/restore.sh check --source {ident[0]['id']}", 200))
    check(wrong["ok"] is False and "does not fit" in wrong["error"], "new: a wrong key gets a clear answer", wrong)
    p = Person(n, url, "--restore", key)
    wait_percent(n, "restore", 0, person=p)
    n.pull_plug()
    say("new: power cut in the middle of restoring")
    n.stick = None
    n.start(); n.ready = 0; n.wait_ready(0, 240)
    follow(n)
    done = finish(n, p, backup=True)
    check(done["Backup key"] == key and done["Server-Code"] == sheet["Server-Code"], "new: backup key and Server-Code are the old ones")
    compare(n, was)
    ca = f"{WORK}/new-ca.crt"
    check(sign_in(n, ca, "nas", "ben", "ben-0815"), "new: Ben can sign in with his PIN too")
    check("PAUSED" not in n.run("cat /etc/bcc/power-schedule.json") and '"enabled": false' in n.run("cat /etc/bcc/power-schedule.json"), "new: night mode waits until somebody has tried waking up")
    n.ask("systemctl start --wait bcc-backup", 400)
    lst = n.run("BORG_PASSCOMMAND='cat /etc/bcc/borg-passphrase' BORG_BASE_DIR=/var/lib/bcc/borg-base borg list --short /srv/backup/borg-v2", check=False)
    state = n.run("cat /var/lib/bcc/backup.json; journalctl -u bcc-backup -n 20 --no-pager -o cat")          # (of one day only the last version stays)
    check(lst.strip() and '"result": "ok"' in state and '"message": "Backed up' in state, "new: continues the same backup archive", lst + state)
    n.off()
    os.unlink(f"{WORK}/n1.raw")
    space()

    # only the system disk died: a new one, with the old data disk and the backup
    k = machine("keep", "bios", [D("k1", 40, "sata", "NEUSYS4"), D("n2", 0, "sata", "NEUDAT2"), D("a2", 0, "sata", "BACKUP02")], 4)
    url = scan(k)
    follow(k)
    done = finish(k, Person(k, url, "--restore", key), backup=True)
    check(done["Server-Code"] == sheet["Server-Code"], "keep: Server-Code is the old one")
    compare(k, was)
    k.off()
    for x in ("k1", "n2", "a2"):
        os.unlink(f"{WORK}/{x}.raw")
    space()

    # a backup disk with damaged places: one in every big file, because a single one may hit something that no version needs any more
    s = machine("damage", "uefi", [D("s1", 80, "sata", "NEUSYS3"), {"file": f"{WORK}/a2-copy.raw", "bus": "sata", "serial": "BACKUP02"}], 3)
    s.start(); s.ready = 0; s.wait_ready(0, 240); s.qr(180)
    s.run("systemctl stop bcc-setup; vgchange -ay backup-vg; mkdir -p /mnt/b; mount /dev/backup-vg/backup /mnt/b; for f in $(find /mnt/b/borg-v2/data -type f -size +20M); do s=$(stat -c %s $f); "
          "dd if=/dev/urandom of=$f bs=1 seek=$((s / 2)) count=64 conv=notrunc status=none; echo damaged $f $s; done; umount /mnt/b; vgchange -an backup-vg; systemctl start bcc-setup")
    url = s.qr(60)
    follow(s)
    r = Person(s, url, "--restore", key).wait()
    s.following = False
    say("damage: " + s.run("grep -aE 'damaged|borg (list|extract|check)' /var/log/bcc-setup.log | cut -c1-300 | tail -8", check=False).replace("\n", "\n        "))
    notes = s.run("grep -a 'INFO' /var/log/bcc-setup.log | tail -8", check=False)
    say("damage: " + notes.replace("\n", "\n        "))
    check("damaged" in notes, "damage: the page says that something in the backup was broken", notes)
    check(r["sheet"]["Server-Code"] == sheet["Server-Code"], "damage: the server comes back anyway")
    s.off()


def space() -> None:
    d = shutil.disk_usage(WORK)
    say(f"space: {d.free / 1e9:.0f} GB free")


def live_log(v: VM) -> None:
    """The setup log over the network (net.sh: this computer is .1). The last lines before a power cut never reach the disk."""
    def work():
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s, open(f"{OUT}/{v.name}-live.txt", "ab", buffering=0) as f:
            s.bind(("192.168.20.1", 5514))
            while True:
                f.write(s.recv(65536))
    threading.Thread(target=work, daemon=True).start()


def one() -> None:
    v = machine("nvme", "bios", [D("e0", 70, "nvme", "NVME0001")], 1)
    v.start(); v.ready = 0; v.wait_ready(0, 240)
    v.shot("start")
    found = json.loads(v.run("python3 -I /opt/bcc-setup/deploy/setup/disks.py list"))
    check(any(d["dev"] == "nvme0n1" and not d["starts"] for d in found), "nvme: old boot mode and NVMe disk do not go together, this is noticed", found)
    v.pull_plug()
    v = machine("one", "bios", [D("e1", 70, "sata", "SATA0001")], 1, nic="rtl8139")
    v.start(); v.ready = 0
    v.qmp("set_link", name="n0", up=False)
    say(f"one: system answers after {v.wait_ready(0, 240):.0f} s")
    for _ in range(60):
        if setup_view(v).get("problem"):
            break
        time.sleep(2)
    time.sleep(2); v.shot("no-cable")
    check(setup_view(v).get("problem") == "cable", "one: without a cable the screen says so", setup_view(v))
    v.qmp("set_link", name="n0", up=True)
    url = v.qr(120)
    check(v.ip in url, "one: cable plugged in, it carries on by itself")
    off = "Smart home"
    p = Person(v, url, "--off", off)
    wait_percent(v, "to-disk", 12, person=p)
    v.pull_plug(); p.stop()
    say("one: power cut in the middle of copying")
    url = scan(v)                      # the stick starts again, half a copy does not count as a server
    p = Person(v, url, "--off", off, "--dark", "1")
    follow(v)
    wait_percent(v, "containers", 0, 40, person=p)
    end = time.time() + 300
    while "password manager" not in ((setup_view(v).get("run") or {}).get("text") or "") and time.time() < end:
        time.sleep(0.3)
    time.sleep(3)
    v.following = False
    v.pull_plug()
    say("one: power cut in the middle of loading the programs")
    v.stick = None
    v.start(); v.ready = 0
    v.qmp("set_link", name="n0", up=False)                # like a phone that stops sharing its network when the computer restarts
    say(f"one: system answers again after {v.wait_ready(0, 240):.0f} s")
    end = time.time() + 180
    while "goes on by itself" not in (r := setup_view(v).get("run") or {}).get("text", "") and time.time() < end:
        time.sleep(1)
    v.shot("no-network")
    check("goes on by itself" in r.get("text", "") and not r.get("error"), "one: without a network the setup waits", r)
    check("pin" not in r.get("wants", []), "one: nobody has to type the PIN again", r)
    v.qmp("set_link", name="n0", up=True)
    follow(v)
    wait_percent(v, "install", 10, 40, person=p)          # nobody presses a button
    say("one: " + v.run("grep -aE 'integrity|Error|Untagged' /var/log/bcc-setup.log | tail -5", check=False).strip())
    v.following = False
    v.pull_plug()
    say("one: power cut in the middle of the setup")
    live_log(v)
    # while the web server starts: after the restart nothing may be in its way. Every second time it gets the time to heal itself
    for moment in (0.2, 15, 0.4, 15, 0.5, 15, 0.7, 15) * 3:
        v.start(); v.ready = 0; v.wait_ready(0, 240)
        v.run("setsid bash -c 'tail -n 3 -F /var/log/bcc-setup.log | while IFS= read -r x; do printf \"%s\\n\" \"$x\" > /dev/udp/192.168.20.1/5514; done' > /dev/null 2>&1 &")
        end = time.time() + 300
        while not v.run("pgrep -f '[c]ompose --progress quiet up' || true").strip():
            if time.time() > end:
                raise Stuck("one: the web server was never started")
            time.sleep(0.1)
        time.sleep(moment)
        v.pull_plug()
        say(f"one: power cut {moment} s after the start of the web server")
    v.start(); v.ready = 0
    say(f"one: system answers again after {v.wait_ready(0, 240):.0f} s")
    v.shot("after-power-cut")
    follow(v)
    finish(v, p, {"homeassistant": False}, backup=False)
    with open(f"{OUT}/{v.name}-live.txt", errors="replace") as f:
        lines = f.read().splitlines()
    for i, x in enumerate(lines):
        if x.startswith("containers of "):
            say("one: containers made again, because: " + " | ".join(lines[max(0, i - 3):i]))
    v.off()


# An update made from the version that runs, signed with a key of this machine. curl hands out the files instead of GitHub.
UPDATE = r"""set -e
G=/root/github; mkdir -p $G
if [ ! -f /root/key ]; then
  ssh-keygen -q -t ed25519 -N '' -f /root/key
  echo "bcc-update namespaces=\"bcc-update\" $(cut -d' ' -f1,2 /root/key.pub)" > /usr/local/share/bcc/update-signers
  cat > /usr/local/bin/curl <<'C'
#!/bin/bash
for a; do case $a in https://api.github.com/*) f=list ;; https://github.com/*/bcc-update.*) f=${a##*/} ;; esac; done
[ -n "$f" ] || exec /usr/bin/curl "$@"
while [ "$1" != -o ]; do shift; done
cp "/root/github/$f" "$2"
C
  chmod 755 /usr/local/bin/curl
fi
v=$(( $(sed -n '1s/ .*//p' /opt/bcc/src/deploy/release) + 1 ))
T=$(mktemp -d); cp -r /opt/bcc/src/. $T; echo "$v probe" > $T/deploy/release; cp /usr/local/share/bcc/update-signers $T/deploy/
[ "$1" != broken ] || echo 'raise SystemExit("broken on purpose")' >> $T/server/bcc/main.py
tar -C $T -czf $G/bcc-update.tar.gz .; rm -rf $T
echo "[{\"tag_name\": \"server-$v\", \"prerelease\": false}]" > $G/list
echo "{\"version\": $v, \"sha\": \"probe\", \"notes\": \"Test\", \"size\": $(stat -c %s $G/bcc-update.tar.gz), \"sha256\": \"$(sha256sum $G/bcc-update.tar.gz | cut -d' ' -f1)\"}" > $G/bcc-update.json
rm -f $G/*.sig; ssh-keygen -q -Y sign -f /root/key -n bcc-update $G/bcc-update.json
echo $v
"""


def updates(v: VM) -> None:
    """One update that works and one whose server does not start, both through the administration."""
    ca = f"{WORK}/{v.name}-ca.crt"
    api, more = f"https://{v.ip}:8444/api/admin/deploy", ("-H", "X-BCC-Request: 1", "-H", "Content-Type: application/json", "-d")
    v.put("/root/update.sh", UPDATE.encode())
    old = int(v.run("sed -n '1s/ .*//p' /opt/bcc/src/deploy/release"))
    for kind, state in (("good", "done"), ("broken", "failed")):
        new = int(v.run(f"bash /root/update.sh {kind}").split()[-1])
        jar = sign_in(v, ca, "admin", "admin", ME["admin"])
        code, body = curl(ca, f"{api}/check", "-b", jar, *more, "{}")
        waiting = json.loads(body)["waiting"] if code == 200 else []
        check([r["version"] for r in waiting] == [new], f"{v.name}: update ({kind}) is offered", (code, body[:400]))
        if not waiting:
            return
        rid = waiting[0]["id"]
        code, body = curl(ca, f"{api}/{rid}/approve", "-b", jar, *more, json.dumps({"password": ME["admin"]}))
        check(code == 200, f"{v.name}: update ({kind}) approved", (code, body[:400]))
        begin, r = time.time(), {}
        while time.time() - begin < 1500 and r.get("status") not in ("done", "failed"):
            time.sleep(8)
            r = json.loads(v.run(f"cat /var/lib/bcc-deploy/requests/{rid}.json"))
        log = v.run(f"tail -n 60 /var/lib/bcc-deploy/logs/{rid}.log", check=False)
        check(r["status"] == state, f"{v.name}: update ({kind}) ends with {state} after {time.time() - begin:.0f} s: {r.get('result')}", log)
        old = new if kind == "good" else old
        now = v.run("sed -n '1s/ .*//p' /opt/bcc/src/deploy/release; curl -s -o /dev/null -w '%{http_code}' http://127.0.0.1:8100/api/health; echo; ls /var/lib/bcc-deploy/work | wc -l").split()
        check(now == [str(old), "200", "0"], f"{v.name}: after that the right version runs, nothing is left lying around", (old, now, log))
    no_failed(v, "after the updates")


def plain() -> None:
    """The most ordinary computer: one disk, and nothing goes wrong. Then two updates."""
    v = machine("plain", "uefi", [D("g1", 70, "sata", "SATA0009")], 1)
    v.start(); v.ready = 0
    say(f"plain: system answers after {v.wait_ready(0, 240):.0f} s")
    url = v.qr(120)
    follow(v)
    sheet = finish(v, Person(v, url), backup=False)
    updates(v)
    server_ok(v, sheet, {}, False)
    v.off()


# A WLAN inside the machine (mac80211_hwsim, two made-up cards): one is the access point and sits in a room of its own together with the
# real network card, so the system itself only has the other one and no cable.
AIR = r"""
[ -e /run/air.ok ] && exit 0
set -e
printf '[Match]\nType=ether\nKind=!*\n[Link]\nUnmanaged=yes\n' > /etc/systemd/network/10-test.network
for i in $(seq 200); do networkctl reload 2> /dev/null && break; sleep 0.2; done      # this channel is there long before D-Bus
modprobe mac80211_hwsim radios=2
for i in $(seq 100); do [ -e /sys/class/net/wlan1 ] && break; sleep 0.1; done
mkdir -p /run/air; cat > /run/air/ap.conf <<'C'
ctrl_interface=/run/air/ctrl
network={
  ssid="Zuhause & Büro"
  mode=2
  frequency=2437
  key_mgmt=WPA-PSK
  proto=RSN
  pairwise=CCMP
  psk="wlan12345"
}
C
card=$(basename "$(ls -d /sys/class/net/e*/device | head -1 | xargs dirname)")
ip netns add air
iw phy "$(cat /sys/class/net/wlan0/phy80211/name)" set netns name air
ip link set "$card" netns air
ip -n air link add br0 type bridge; ip -n air link set "$card" master br0; ip -n air link set "$card" up; ip -n air link set br0 up
ip netns exec air wpa_supplicant -B -D nl80211 -i wlan0 -b br0 -c /run/air/ap.conf
for i in $(seq 100); do ip netns exec air wpa_cli -p /run/air/ctrl -i wlan0 status | grep -q wpa_state=COMPLETED && break; sleep 0.1; done
ip -n air link set wlan0 master br0
touch /run/air.ok
"""


def wifi() -> None:
    """A laptop without a socket for the cable: the network comes from the list on its screen, and is still there after every restart."""
    v = machine("wifi", "uefi", [D("w1", 70, "sata", "SATA0011")], 1)
    v.start(); v.ready = 0
    say(f"wifi: system answers after {v.wait_ready(0, 240):.0f} s")
    # the system on the disk must not use the cable for a moment before the air is there
    v.run("sed -i '/^# the WLAN chosen at the screen/i cp /etc/systemd/network/10-test.network \"$T/etc/systemd/network/\"' /opt/bcc-setup/deploy/stick/to-disk.sh; "
          "grep -q 10-test /opt/bcc-setup/deploy/stick/to-disk.sh")
    v.run(AIR)

    def until(what: str, seconds: float) -> bool:
        end = time.time() + seconds
        while time.time() < end:
            if v.ask(what)[0] == 0:
                return True
            time.sleep(1)
        return False

    def type_(text: str) -> None:
        for c in text:
            v.key(c)
            time.sleep(0.15)
        v.key("ret")
    conf = "/etc/wpa_supplicant/wpa_supplicant-wlan1.conf"
    check(until("pgrep -f bcc-wlan", 40), "wifi: without a cable the list of networks comes by itself")
    time.sleep(8); v.shot("list")
    v.key("ret"); time.sleep(1)
    type_("falsch123")
    check(until(f"[ -e {conf} ]", 20), "wifi: network chosen, password typed")
    time.sleep(1); v.shot("connecting")
    check(until(f"[ ! -e {conf} ]", 100), "wifi: a wrong password is not kept")
    time.sleep(2); v.shot("wrong-password")
    type_("wlan12345")
    check(until("ip -4 route show default | grep -q 'dev wlan1'", 90), "wifi: connected with the right password")
    v.ip = v.run("ip -4 -o addr show dev wlan1 scope global | awk '{print $4}'").split("/")[0]
    time.sleep(6)
    url = v.qr(120)
    check(v.ip in url, "wifi: after that the QR code comes", url.split("#")[0])
    v.shot("qr-code")

    stop, ready = threading.Event(), v.wait_ready

    def air() -> None:                                      # the restart in the middle of the setup
        while not stop.wait(2):
            try:
                code, out = v.ask(AIR, 30, picture=False)
                if code:
                    say(f"wifi: the imitated Wi-Fi does not work: {out[-300:]}")
            except (Stuck, OSError):
                pass

    def wait(*a) -> float:                                  # and the one after it
        took = ready(*a)
        v.run(AIR)
        check(until("ip -4 route show default | grep -q 'dev wlan1'", 60), "wifi: connected again by itself after the restart")
        return took
    threading.Thread(target=air, daemon=True).start()
    v.wait_ready = wait
    follow(v)
    person = Person(v, url)
    sheet = person.wait()
    stop.set()
    person.wait = lambda: sheet
    finish(v, person, backup=False)
    check(v.run(f"stat -c '%a %U' {conf}").strip() == "600 root", "wifi: only root can read the Wi-Fi password")
    check("off" in v.run("iw dev wlan1 get power_save"), "wifi: the card does not fall asleep")
    check(v.ask("grep -rqs wlan12345 /var/log || journalctl --no-pager | grep -q wlan12345")[0] == 1, "wifi: the Wi-Fi password is in no log")
    check(v.ask("[ -x /usr/local/sbin/bcc-wlan ]")[0] == 0, "wifi: bcc-wlan is on the finished server")
    # a device whose firmware is not on the stick
    out = v.run("echo 'test: Direct firmware load for cmmb_vega_12mhz.inp failed with error -2' > /dev/kmsg; bcc-drivers; dpkg-query -W -f '${db:Status-Status}' firmware-siano", 300, check=False)
    check(out.endswith("installed"), "wifi: missing firmware is found and installed", out[-400:])
    v.off()


def three() -> None:
    d = [D("d1", 120, "usb", "USBGROSS"), D("d2", 40, "nvme", "KLEINSSD"), D("d3", 80, "sata", "MITTEL03")]
    # foreign data: Windows on the small one, a Linux with LVM on the middle one, somebody's files on the USB disk
    subprocess.run(["sfdisk", "-q", d[1]["file"]], input="label: gpt\nsize=100MiB, type=U\nsize=16MiB, type=E3C9E316-0B5C-4DB8-817D-F92DF00215AE\nsize=30GiB, type=EBD0A0A2-B9E5-4433-87C0-68B6B72699C7\n", text=True, check=True)
    subprocess.run(["mkfs.ext4", "-q", "-F", "-L", "Urlaub", d[0]["file"]], check=True)
    v = machine("three", "uefi", d, 1, ram=4096)          # the only one with enough memory for the eraser
    v.start(); v.ready = 0
    say(f"three: system answers after {v.wait_ready(0, 240):.0f} s")
    v.run("x=$(readlink -f /dev/disk/by-id/ata-*MITTEL03); pvcreate -q -y $x && vgcreate -q fremd $x && lvcreate -q -y -L 2G -n x fremd && mkfs.ext4 -q /dev/fremd/x; systemctl restart bcc-setup")
    time.sleep(5)
    url = v.qr(120); v.shot("qr-code")
    follow(v)
    v.off_parts = {"homeassistant": False, "vaultwarden": False, "samba": False, "night": False}
    finish(v, Person(v, url, "--off", "Smart home,Password manager,Network drive,Night mode"), v.off_parts, backup=True, stick_stays=True)
    where = v.run("lsblk -no SERIAL,MOUNTPOINTS -s $(findmnt -no SOURCE /) | xargs; echo; lsblk -nso SERIAL /dev/mapper/nas | xargs; lsblk -nso SERIAL $(findmnt -no SOURCE /srv/backup) | xargs")
    say("three: " + where.replace("\n", " | "))
    check("KLEINSSD" in where.splitlines()[0] and "USBGROSS" in where and "MITTEL03" in where.splitlines()[-1], "three: every disk has the job from the page", where)
    # too many requests: the computer that sends them is shut out for a while
    subprocess.run(["curl", "-skZ", "--parallel-max", "60", "--max-time", "60", "-o", "/dev/null", f"https://{v.ip}:8443/api/health?n=[1-3000]"], timeout=120)
    time.sleep(5)
    jail = v.run("fail2ban-client status bcc-flood; journalctl -u bcc-api -o short --no-pager | grep -a 'RATE LIMIT' | tail -2", check=False)
    check(re.search(r"Total failed:\s*[1-9]", jail), "three: flood protection sees too many requests", jail)
    v.run("fail2ban-client unban --all", check=False)
    # running the setup again on a finished server: shows the parts, erases nothing
    v.run("nohup setsid bash /opt/bcc/src/deploy/setup.sh > /dev/null 2>&1 < /dev/null & sleep 12")
    view = setup_view(v)
    check(view.get("stage") == "ask", "three: “setup.sh” on the finished server shows the page again", view)
    say("three: " + v.run("python3 -c 'import json; s = json.load(open(\"/var/lib/bcc-setup/state.json\")); print(s[\"mode\"], s[\"draft\"][\"parts\"])'"))
    v.off()


RAID = "mdadm --detail /dev/md/bcc-nas; cat /sys/class/block/$(basename $(readlink -f /dev/md/bcc-nas))/md/{level,raid_disks,degraded,sync_action} | xargs"


IN_STEP = "for i in $(seq 200); do [ \"$(cat /sys/class/block/$(basename $(readlink -f /dev/md/bcc-nas))/md/{degraded,sync_action} | xargs)\" = '0 idle' ] && exit 0; sleep 3; done; exit 1"


def raid() -> None:
    v = machine("raid", "uefi", [D("r0", 40, "nvme", "SYSTEM10"), *(D(f"r{i}", 20, "sata", f"GLEICH0{i}") for i in (1, 2, 3))], 1)
    sheet = finish(v, Person(v, scan(v), "--raid", "1"), backup=False)
    out = v.run(RAID)
    check(out.splitlines()[-1].startswith("raid5 3 0 "), "raid: three disks hold the files together", out)
    check(int(v.run("df --output=size -B1 /srv/nas | tail -1")) > 37e9, "raid: as much space as two of them")
    check(v.ask(IN_STEP, 700)[0] == 0, "raid: the disks are in step", v.run(RAID))       # only from now on one of them may go missing
    v.run("echo Sonnencreme > /srv/nas/familie/Liste.txt; sha256sum /srv/nas/familie/Liste.txt > /root/sum; sync")
    v.off()
    gone = v.disks.pop(2)
    v.start(); v.ready = 0
    say(f"raid: starts with a missing disk after {v.wait_ready(0, 240):.0f} s")
    check(v.ask("for i in $(seq 90); do mountpoint -q /srv/nas && exec sha256sum -c /root/sum; sleep 2; done; exit 1", 200)[0] == 0, "raid: the files are there although a disk is missing", v.run(RAID + "; lsblk; cat /etc/crypttab /etc/mdadm/mdadm.conf", check=False))
    no_failed(v, "with a missing disk")
    v.run("bcc-healthcheck")
    check("A disk of the RAID" in v.run("cat /var/lib/bcc/health.state"), "raid: the self-check says that a disk is missing")
    ca = f"{WORK}/raid-ca.crt"
    body = curl(ca, f"https://{v.ip}:8444/api/admin/status", "-b", sign_in(v, ca, "admin", "admin", ME["admin"]) or "")[1]
    check('"missing":1' in body.replace(" ", ""), "raid: the administration shows it", body[:900])
    v.off()
    v.disks.append(D("r4", 24, "sata", "NEUE0004"))
    v.start(); v.ready = 0; v.wait_ready(0, 240)
    v.run("for i in $(seq 90); do mountpoint -q /srv/nas && break; sleep 2; done; nohup setsid bash /opt/bcc/src/deploy/setup.sh > /root/screen.txt 2>&1 < /dev/null & for i in $(seq 90); do [ -s /run/bcc-setup/screen.json ] && break; sleep 2; done; sleep 4", 400)
    Person(v, setup_view(v)["url"], "--replace", "1").wait()
    check(v.ask(IN_STEP, 700)[0] == 0, "raid: the new disk is filled", v.run(RAID))
    say(f"raid: after the restart in {v.restart(240):.0f} s, without {gone['serial']}")
    v.run("for i in $(seq 90); do mountpoint -q /srv/nas && break; sleep 2; done")
    no_failed(v, "with the new disk")                    # also waits until everything has started
    check(v.ask("sha256sum -c /root/sum && systemctl start bcc-healthcheck && ! grep RAID /var/lib/bcc/health.state")[0] == 0, "raid: files and self-check are fine with the new disk", v.run(RAID))
    server_ok(v, sheet, {}, False)
    v.off()
    for i in range(5):
        os.path.exists(f"{WORK}/r{i}.raw") and os.unlink(f"{WORK}/r{i}.raw")

    m = machine("mirror", "bios", [D("s1", 70, "sata", "SPIEGEL1"), D("s2", 70, "sata", "SPIEGEL2")], 2)
    finish(m, Person(m, scan(m), "--raid", "1"), backup=False)
    out = m.run(RAID)
    check(out.splitlines()[-1].startswith("raid1 2 0 "), "mirror: the other disk holds a second copy of the files", out)
    m.run("echo Sonnencreme > /srv/nas/familie/Liste.txt; sha256sum /srv/nas/familie/Liste.txt > /root/sum; sync")
    system = m.run("lsblk -snro SERIAL $(findmnt -no SOURCE /) | xargs")      # the one with the system has to stay
    m.off()
    m.disks = [d for d in m.disks if d["serial"] in system]
    check(len(m.disks) == 1, "mirror: one of the two disks carries the system", system)
    m.start(); m.ready = 0; m.wait_ready(0, 240)
    check(m.ask("for i in $(seq 90); do mountpoint -q /srv/nas && exec sha256sum -c /root/sum; sleep 2; done; exit 1", 200)[0] == 0, "mirror: the files are there without the other disk", m.run(RAID, check=False))
    m.off()


def screen() -> None:
    """Only the picture on the screen, with every kind of firmware."""
    for i, (fw, card) in enumerate((("secure", "std"), ("uefi", "std"), ("bios", "virtio"), ("secure", "virtio"), ("uefi", "qxl")), 1):
        v = machine(f"screen-{fw}-{card}", fw, [D(f"x{i}", 40, "sata", f"LEER000{i}")], 1)
        v.screen = ["-vga", card]
        v.start(); v.ready = 0
        time.sleep(4)
        v.shot("menu")
        v.wait_ready(0, 240)
        time.sleep(20)
        say(f"{fw} {card}: " + v.run("cd /sys/class/graphics/fb0 && head name virtual_size stride bits_per_pixel modes 2>&1 | xargs; stty size < /dev/tty1; dmesg | grep -iE 'framebuffer|simple|efifb|vesafb|fb0|console: sw|drm' | head -20; systemctl status bcc-setup-screen --no-pager | tail -5; ls /sys/class/drm", check=False))
        v.shot("done")
        try:
            check(v.ip in v.qr(5), f"{fw} {card}: QR code is readable")
        except Stuck as e:
            check(False, f"{fw} {card}: QR code is readable", e)
        v.pull_plug()


def start() -> None:
    """Only the boot menu of the stick: does it find a finished server on the disk, on every kind of disk and firmware?"""
    for i, (fw, bus) in enumerate((("bios", "nvme"), ("bios", "sata"), ("bios", "usb"), ("uefi", "nvme")), 1):
        d = D(f"m{i}", 8, bus, f"FERTIG0{i}")
        subprocess.run(["sfdisk", "-q", d["file"]], input="label: gpt\nstart=2048, size=1MiB, type=21686148-6449-6E6F-744E-656564454649\nsize=4GiB\n", text=True, check=True)
        tree = f"{WORK}/tree{i}"
        os.makedirs(f"{tree}/boot/grub")
        open(f"{tree}/boot/bcc-server", "w").write("BCC-Server\n")
        open(f"{tree}/boot/grub/grub.cfg", "w").write("echo SERVER-STARTET\nsleep 60\n")
        subprocess.run(["mkfs.ext4", "-q", "-F", "-d", tree, "-E", f"offset={4096 * 512}", d["file"], "4096M"], check=True)
        v = machine(f"start-{fw}-{bus}", fw, [d], 1)
        v.start()
        time.sleep(7)
        v.shot("menu")
        time.sleep(1)
        v.key("c")
        time.sleep(1)
        for k in "ls":
            v.key(k)
        v.key("ret")
        time.sleep(4)
        v.shot("disks")
        v.pull_plug()


def debian() -> None:
    img = os.environ["DEBIAN_IMAGE"]
    subprocess.run(["qemu-img", "convert", "-O", "raw", img, f"{WORK}/g1.raw"], check=True)
    subprocess.run(["truncate", "-s", "60G", f"{WORK}/g1.raw"], check=True)
    # like after an installation by hand: the system fills its disk, and the questions of the very first start are answered
    subprocess.run(["bash", "-ec", """
sfdisk -q --relocate gpt-bak-std "$1"; echo ', +' | sfdisk -q -N 1 "$1"
L=$(sudo losetup -fP --show "$1"); sudo e2fsck -fp "${L}p1" || [ $? -le 2 ]; sudo resize2fs "${L}p1"
M=$(mktemp -d); sudo mount "${L}p1" "$M"; tr -d - < /proc/sys/kernel/random/uuid | sudo tee "$M/etc/machine-id"; sudo umount "$M"; sudo losetup -d "$L"
""", "_", f"{WORK}/g1.raw"], check=True)
    v = machine("debian", "uefi", [D("g1", 0, "virtio", "EIGENES"), D("g2", 70, "sata", "DATEN002")], 1, stick=None)
    v.start(); v.ready = 0
    say(f"debian: answers after {v.wait_ready(0, 240):.0f} s")
    v.run("for i in $(seq 60); do ip -4 addr show scope global | grep -q inet && break; sleep 1; done; "
          "df -h / | tail -1; ip -4 addr show scope global; systemctl is-system-running", 200, check=False)
    v.run("mkdir -p /root/platform && curl -sSf http://192.168.20.1:8000/platform.tar | tar -x -C /root/platform", 200)
    v.run("nohup setsid bash /root/platform/deploy/setup.sh > /root/screen.txt 2>&1 < /dev/null & sleep 1; for i in $(seq 90); do [ -s /run/bcc-setup/screen.json ] && break; sleep 2; done; sleep 4", 260)
    view = setup_view(v)
    check(view.get("url"), "debian: the wizard runs", v.run("cat /root/screen.txt | tail -c 600; journalctl -u bcc-setup -n 20 --no-pager; systemctl list-jobs; ps -ef --forest | tail -30", check=False))
    shown = v.run("cat /root/screen.txt", check=False)
    check(view.get("pretty", "?") in shown and "█" in shown, "debian: QR code and address are in the terminal", shown[-400:])
    follow(v)
    p = Person(v, view["url"], "--off", "Smart home")
    r = p.wait()
    v.following = False
    time.sleep(15)
    no_failed(v, "right after the setup")
    parts = {"homeassistant": False, "apps": False}
    try:
        server_ok(v, r["sheet"], parts, backup=False)
    except Stuck as e:
        check(False, "debian: check", e)
    check(v.ask("[ -d /root/platform/deploy ]")[0] == 0, "debian: the own folder is still there")
    say(f"debian: after the restart in {v.restart(240):.0f} s")
    no_failed(v, "after the restart")
    server_ok(v, r["sheet"], parts, backup=False)
    v.off()


def main() -> int:
    try:
        {"two": two, "one": one, "plain": plain, "three": three, "raid": raid, "debian": debian, "screen": screen, "start": start, "wifi": wifi}[RUN]()
    except Exception as e:  # noqa: BLE001
        bad.append(str(e)[:300])
        say("STOPPED " + (traceback.format_exc() if not isinstance(e, Stuck) else str(e)))
    for v in machines:                                     # whatever is still running tells what it knows
        v.following = False
        if v.proc and v.proc.poll() is None:
            try:
                v.shot("at-the-end")
                with open(f"{OUT}/{v.name}-protokoll.txt", "w") as f:
                    f.write(v.ask("tail -c 400000 /var/log/bcc-setup.log; echo; echo =====; systemctl --failed; journalctl -b -p warning --no-pager | tail -150; lsblk; cat /etc/fstab; df -h; free -m; docker ps -a; docker logs --tail 20 caddy; journalctl -b -u docker --no-pager | tail -40", 60)[1])
                # install.sh stops at the first error. For the developer: go through all of it once and show every line that fails.
                if v.ask("grep -aq '=== install: failed' /var/log/bcc-setup.log && ! grep -aq '=== install: done' /var/log/bcc-setup.log")[0] == 0:
                    code, out = v.ask("sed 's/^set -euo pipefail/set -uo pipefail/' /opt/bcc-setup/deploy/install.sh > /opt/bcc-setup/deploy/install-all.sh; "
                                      "bash /opt/bcc-setup/deploy/install-all.sh /opt/bcc-setup < /dev/null 2>&1", 1500)
                    open(f"{OUT}/{v.name}-install-alles.txt", "w").write(out)
                    say("all errors in install.sh:\n" + "\n".join(x for x in out.splitlines() if "FAILED" in x))
            except (Stuck, OSError) as e:
                say(f"{v.name}: no log ({e})")
            v.pull_plug()
    say(f"{len(bad)} errors" + "".join("\n    - " + x.splitlines()[0][:200] for x in bad))
    return 1 if bad else 0


if __name__ == "__main__":
    sys.exit(main())
