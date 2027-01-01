"""Everything that touches the real computer. tests/pretend.py has the same methods for trying the page without one."""
import base64
import hashlib
import ipaddress
import json
import os
import re
import secrets
import signal
import sqlite3
import subprocess
import threading
import time

import disks as dk
import plan as pl

HERE = os.path.dirname(os.path.abspath(__file__))
PAYLOAD = os.path.dirname(os.path.dirname(HERE))                  # /opt/bcc-setup: server/ helper/ deploy/ dist/ apps/
LOG = "/var/log/bcc-setup.log"
PORT = 8099
RUN = "/run/bcc-setup"
ROOT_CA = "/srv/stacks/caddy/data/caddy/pki/authorities/local/root.crt"
SYSUSER = "bccsysusr"
QUIET = 10 * 60                   # seconds without any sign of work before a step counts as stuck
B32 = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"


def tidy_key(text: str, group: int, length: int) -> str:
    """Keys on the emergency sheet are base32 in groups: spaces, dashes, small letters and 0/1/8 for O/I/B do not matter."""
    k = re.sub(r"[\s\-–—]", "", text or "").upper().translate(str.maketrans("018", "OIB"))
    return "-".join(k[i:i + group] for i in range(0, length, group)) if len(k) == length and set(k) <= set(B32) else text.strip()


def server_code(pem: str) -> str:
    """Code of this server for the apps: first 80 bits of SHA-256 over its root certificate (docs/server-code.md)."""
    der = base64.b64decode("".join(re.search(r"-----BEGIN CERTIFICATE-----(.*?)-----END CERTIFICATE-----", pem, re.S)[1].split()))
    n = int.from_bytes(hashlib.sha256(der).digest()[:10], "big")
    code = "".join("0123456789ABCDEFGHJKMNPQRSTVWXYZ"[n >> s & 31] for s in range(75, -1, -5))
    return "-".join(code[i:i + 4] for i in range(0, 16, 4))


def sh(*cmd: str, input: str | None = None, timeout: int = 60) -> subprocess.CompletedProcess:
    return subprocess.run(cmd, input=input, capture_output=True, text=True, timeout=timeout)


def qr_svg(text: str) -> str:
    return sh("qrencode", "-t", "SVG", "-m", "2", "-o", "-", input=text, timeout=10).stdout


def work_done() -> tuple[int, float]:
    """What the computer has done so far: bytes over the network and from/to disks, seconds of processor work. For finding a step that hangs."""
    moved = 0
    with open("/proc/net/dev") as f:
        for name, _, rest in (x.partition(":") for x in f.readlines()[2:]):
            if name.strip() != "lo":
                n = rest.split()
                moved += int(n[0]) + int(n[8])
    with open("/proc/diskstats") as f:
        moved += 512 * sum(int(n[5]) + int(n[9]) for n in map(str.split, f) if re.fullmatch(r"(sd[a-z]+|vd[a-z]+|nvme\d+n\d+|mmcblk\d+)", n[2]))
    with open("/proc/stat") as f:
        n = [int(x) for x in f.readline().split()[1:9]]
    return moved, (n[0] + n[1] + n[2] + n[5] + n[6]) / os.sysconf("SC_CLK_TCK")


class Watch:
    """Has the computer been doing next to nothing for a while? A download on a slow line or a big disk is work, waiting for nothing is not."""

    def __init__(self, seconds: float):
        self.seconds, self.last, self.at = seconds, work_done(), time.monotonic()

    def stuck(self) -> bool:
        now, passed = work_done(), time.monotonic() - self.at
        if now[0] - self.last[0] > 10_000 * self.seconds or now[1] - self.last[1] > 0.15 * self.seconds:
            self.last, self.at = now, time.monotonic()
            return False
        return passed > self.seconds


class Machine:
    pretending = False
    log_file, run_folder, port = LOG, RUN, PORT

    def __init__(self, folder: str):
        self.folder = folder
        self.live = os.path.isdir("/run/live/medium") or " boot=live" in " " + open("/proc/cmdline").read()
        self.child: subprocess.Popen | None = None
        self.before_step = lambda step: None
        os.makedirs(self.run_folder, mode=0o700, exist_ok=True)

    # ------------------------------------------------------------ what is here
    def mode(self) -> str:
        """For a new state file: from the stick, a server that already runs, or somebody's own Debian."""
        if self.live:
            return "stick"
        try:
            db = sqlite3.connect("file:/var/lib/bcc/bcc.db?mode=ro", uri=True, timeout=10)
            if db.execute("SELECT 1 FROM users WHERE role = 'admin'").fetchone() and os.path.exists("/etc/systemd/system/bcc-api.service"):
                return "change"
        except sqlite3.Error:
            pass
        return "own"

    def network(self) -> dict:
        """-> {"ip", "lan", "iface"} or {"problem": "cable" | "address"}"""
        def ip(*a):
            try:
                return json.loads(sh("ip", "-j", "-4", *a, timeout=10).stdout or "[]")
            except (ValueError, OSError, subprocess.SubprocessError):
                return []
        addr = {}
        for i in ip("addr", "show", "scope", "global"):
            for a in i.get("addr_info", []):
                if a.get("local") and not a["local"].startswith("169.254."):
                    addr.setdefault(i["ifname"], (a["local"], a["prefixlen"]))
        routes = sorted((r for r in ip("route", "show", "default") if r.get("dev") in addr), key=lambda r: r.get("metric", 0))
        cards = [n for n in sorted(os.listdir("/sys/class/net")) if os.path.exists(f"/sys/class/net/{n}/device")]
        dev = routes[0]["dev"] if routes else next((n for n in cards if n in addr), None)
        if dev:
            own, bits = addr[dev]
            return {"ip": own, "lan": str(ipaddress.ip_interface(f"{own}/{bits}").network), "iface": dev}

        def plugged(n):
            try:
                return open(f"/sys/class/net/{n}/carrier").read().strip() == "1"
            except OSError:
                return False
        return {"problem": "address" if any(plugged(n) for n in cards) else "cable"}

    def disks(self) -> list[dict]:
        self._allow_usb_disks()
        sh("udevadm", "settle", "--timeout=15", timeout=30)
        found = dk.scan()
        try:
            mine = json.load(open(f"{self.folder}/made.json")).values()
        except (OSError, ValueError):
            mine = []
        for d in found:                                   # prepared by a try before that did not get through: nothing of anybody is on it
            if d["serial"] and not d["role"] and any(m["new"] and (d["serial"], d["size"]) == (m["serial"], m["size"]) for m in mine):
                d["content"] = {"what": "empty", "text": "empty, prepared by this setup", "keep": False, "locked": False}
        return found

    @staticmethod
    def _allow_usb_disks() -> None:
        """A server that already runs blocks new USB devices (usbguard.sh). A disk somebody just plugged in for the backup must be seen
        here - only devices that are nothing but a disk, and only until the next start; steps/disks.sh makes it lasting."""
        if not os.path.exists("/usr/bin/usbguard") or sh("systemctl", "is-active", "-q", "usbguard").returncode:
            return
        allowed = False
        for line in sh("usbguard", "list-devices", "-b").stdout.splitlines():
            m = re.match(r"(\d+): block .* with-interface (?:08:[0-9a-f:]+|\{ (?:08:[0-9a-f:]+ )+\})(?: |$)", line)
            if m:
                allowed |= sh("usbguard", "allow-device", m[1]).returncode == 0
        if allowed:
            time.sleep(4)                                 # the disk behind it needs a moment

    def release(self, env: dict) -> None:
        """Back to the questions after an error: closes the disks that were already opened."""
        self.step("release", env, "", lambda line: None)

    def open_firewall(self, lan: str) -> None:
        """Only if a firewall is on: this port from the home network, until clean-up.sh takes the rule away again."""
        try:
            if "ENABLED=yes" in open("/etc/ufw/ufw.conf").read():
                sh("ufw", "allow", "from", lan, "to", "any", "port", str(self.port), "proto", "tcp", "comment", "BCC setup (temporary)")
        except OSError:
            pass

    def websites(self) -> bool:
        return os.path.isdir(f"{PAYLOAD}/dist/home")

    def ram(self) -> float:
        """GB. A bit less than what is built in: firmware and graphics take their share."""
        return os.sysconf("SC_PAGE_SIZE") * os.sysconf("SC_PHYS_PAGES") / 2**30

    def current(self) -> dict:
        """The choices of a server that already runs."""
        off = set()
        try:
            for line in open("/etc/bcc/features"):
                m = re.match(r"\s*([a-z]+)\s*=\s*off", line)
                off |= {m[1]} if m else set()
        except OSError:
            pass
        return {"parts": {p: not set(fs) <= off for p, fs in pl.PARTS.items()}, "backup": os.path.ismount("/srv/backup"), "raid": self._raid()}

    @staticmethod
    def _raid() -> dict | None:
        """The disks that hold the files together. need = what a new disk must have at least."""
        md = f"/sys/class/block/{os.path.basename(os.path.realpath('/dev/md/bcc-nas'))}/md"
        try:
            missing, size = (int(open(f"{md}/{x}").read()) for x in ("degraded", "component_size"))
            busy = open(f"{md}/sync_action").read().strip() == "recover"           # a new disk is already being filled
        except (OSError, ValueError):
            return None
        return {"missing": 0 if busy else missing, "need": size * 1024 + 1}

    # ------------------------------------------------------------ backup disk and old disks (restore.sh belongs to the backup part)
    def _restore(self, *args: str, key: str | None = None, timeout: int = 900):
        tool = f"{HERE}/restore.sh"
        if not os.path.exists(tool):
            return None
        p = sh("bash", tool, *args, input=None if key is None else key + "\n", timeout=timeout)
        if p.stderr.strip():
            self.log(f"restore.sh {args[0]}: {p.stderr.strip()[-1500:]}")
        try:
            return json.loads(p.stdout)
        except ValueError:
            return None

    def sources(self) -> list[dict]:
        found = self._restore("find") or []
        return [{"id": str(x["id"]), "disk": str(x.get("disk") or ""), "encrypted_nas": x.get("encrypted_nas")} for x in found]

    def same_disk(self, d: dict, source: dict) -> bool:
        """restore.sh may name the disk by any path."""
        dev = os.path.basename(os.path.realpath(source["disk"])) if source.get("disk") else ""
        return dev == d["dev"] or (dev.startswith(d["dev"]) and re.fullmatch(r"p?\d+", dev[len(d["dev"]):]) is not None)

    def check_backup(self, source: str, key: str) -> dict:
        try:
            return self._restore("check", "--source", source, key=tidy_key(key, 4, 32)) or {"ok": False}
        except subprocess.TimeoutExpired:
            return {"ok": False, "error": "The backup does not answer. Is the cable of the disk plugged in properly?"}

    def check_nas_key(self, disk: str, key: str) -> bool:
        dev = sh("bash", "-c", '. "$1"; raid_open "$2" --readonly; luks_on "$2" >&3', "_", f"{HERE}/steps/lib.sh", disk).stdout.strip()
        return bool(dev) and sh("cryptsetup", "open", "--test-passphrase", "--key-file", "-", dev, input=tidy_key(key, 5, 40)).returncode == 0

    # ------------------------------------------------------------ steps
    def command(self, step: str) -> list[str]:
        return ["bash", f"{HERE}/steps/{step}.sh"]

    def step(self, step: str, env: dict, stdin: str, on_line) -> str | None:
        """Runs steps/<step>.sh. -> None, or the German text of what went wrong."""
        self.before_step(step)
        if stdin and env["SETUP_KIND"] == "restore":
            stdin = tidy_key(stdin, 4, 32) + "\n"
        elif stdin and step == "disks":
            stdin = tidy_key(stdin, 5, 40) + "\n"
        self.log(f"=== {step}")
        env = {"PATH": "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin", "LANG": "C.UTF-8", "HOME": "/root", "DEBIAN_FRONTEND": "noninteractive",
               "SETUP_STATE": self.folder, "SETUP_PAYLOAD": PAYLOAD, "SETUP_LOG": self.log_file, "SETUP_PORT": str(self.port), "SETUP_LIVE": "1" if self.live else "0", **env}
        with open(self.log_file, "a") as log:
            p = self.child = subprocess.Popen(self.command(step), stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=log,
                                              text=True, env=env, cwd="/", start_new_session=True)
        try:
            p.stdin.write(stdin)
            p.stdin.close()
        except BrokenPipeError:
            pass
        error, watch = "", Watch(QUIET)

        def listen():
            nonlocal error, watch
            for line in p.stdout:
                line = line.rstrip("\n")
                if self.child is not p:
                    return                                         # given up below
                if line.startswith("ERROR "):
                    error = line[6:].strip()[:500]
                else:
                    if line.startswith("WAIT "):                   # for the network, as long as it takes: that is not stuck
                        watch = Watch(QUIET)
                    on_line(line)

        ear = threading.Thread(target=listen, daemon=True)
        ear.start()
        while True:
            ear.join(5)
            if not ear.is_alive():
                break
            if watch.stuck():
                self.child = None
                self.log(f"=== {step}: nothing happened for {QUIET} seconds, giving up")
                self.log(sh("ps", "-eo", "pid,ppid,stat,wchan:20,etimes,args", "--forest").stdout[-6000:])
                gone = False
                for sig in (signal.SIGTERM, signal.SIGKILL):
                    try:
                        os.killpg(p.pid, sig)
                        p.wait(15)
                        gone = True
                    except ProcessLookupError:
                        gone = True
                    except subprocess.TimeoutExpired:
                        pass                                       # waits for a disk that does not answer
                minutes = round(QUIET / 60)
                return (f"Nothing has moved here for {minutes} minutes. Check that the Wi-Fi is there and all cables are tight, then try again."
                        if gone else "A disk no longer answers. Check its cables, turn the server off and on again. Then it goes on here.")
        code = p.wait()
        self.child = None
        if code == 0:
            os.sync()              # "done" is saved at once: after a power cut nobody would do again what was still only in memory
        self.log(f"=== {step}: {'done' if code == 0 else f'failed ({code}) {error}'}")
        return None if code == 0 else error or "Something went wrong."

    def stop(self) -> None:
        if self.child:
            try:
                os.killpg(self.child.pid, signal.SIGTERM)
            except OSError:
                pass

    def reboot(self) -> None:
        def later():
            time.sleep(5)                                 # every open page hears of it first
            sh("sync")
            sh("systemctl", "reboot")
            time.sleep(60)
            sh("systemctl", "reboot", "--force")
        threading.Thread(target=later, daemon=True).start()

    # ------------------------------------------------------------ the end
    def sheet(self, plan: dict) -> dict:
        """Values for the last page. The passwords of the server user and the administration are made here, only their hashes stay on the server."""
        def read(path):
            try:
                return open(path).read().strip()
            except OSError:
                return ""
        net = self.network()
        out = {"ip": net.get("ip") or "", "date": time.strftime("%d %b %Y"), "name": plan["name"], "kind": plan["kind"], "sysuser": SYSUSER, "syspw": "", "adminpw": "",
               "code": server_code(read(ROOT_CA)), "backupkey": read("/etc/bcc/borg-passphrase"), "backup": os.path.ismount("/srv/backup"),
               "naskey": read("/etc/bcc/nas-recovery") if os.path.exists("/dev/mapper/nas") else "", "parts": plan["parts"], "own": plan["mode"] != "stick"}
        out["qr"] = qr_svg(f"http://{out['ip']}/")          # deploy/download.html, the page for new devices
        out["appqr"] = qr_svg(f"bccserver:{out['ip']}/{out['code']}")          # what the apps scan, the same as in the administration
        if plan["kind"] != "change":
            pw = "".join(secrets.choice("abcdefghjkmnpqrstuvwx23456789") for _ in range(16))
            p = sh("chpasswd", input=f"{SYSUSER}:{pw}\n")
            self.log(f"password of {SYSUSER}: {'new' if p.returncode == 0 else p.stderr.strip()}")
            out["syspw"] = pw if p.returncode == 0 else ""
        if plan["kind"] == "new":
            pw = "-".join("".join(secrets.choice("abcdefghjkmnpqrstuvwx23456789") for _ in range(4)) for _ in range(4))
            with open(f"{HERE}/steps/admin.py") as f:
                p = sh("sudo", "-u", "nas", "python3", "-I", "-c", f.read(), "admin", input=pw + "\n")
            self.log(f"password of the administration: {'new' if p.returncode == 0 else p.stderr.strip()}")
            if p.returncode:
                raise RuntimeError("no password for the administration")
            out["adminpw"] = pw
        return out

    def clean_up(self, plan: dict) -> None:
        """steps/clean-up.sh removes the wizard - from outside, because it also stops this program."""
        self.log("=== clean-up")
        with open(f"{HERE}/steps/clean-up.sh") as src, open("/run/bcc-setup-clean-up.sh", "w") as dst:
            dst.write(src.read())
        sh("systemd-run", "--collect", "--unit=bcc-setup-clean-up", "bash", "/run/bcc-setup-clean-up.sh", plan["kind"], str(self.port), self.folder, PAYLOAD)

    def leave(self) -> None:
        """Nobody came (own Debian): stop, nothing was changed."""
        self.clean_up({"kind": "none"})

    def show(self, view: dict) -> None:
        """For the program on the screen (screen.py)."""
        with os.fdopen(os.open(f"{self.run_folder}/screen.json.new", os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600), "w") as f:
            json.dump(view, f, ensure_ascii=False)
        os.replace(f"{self.run_folder}/screen.json.new", f"{self.run_folder}/screen.json")

    def log(self, text: str) -> None:
        with os.fdopen(os.open(self.log_file, os.O_WRONLY | os.O_CREAT | os.O_APPEND, 0o640), "a") as f:
            f.write(f"{time.strftime('%F %T')} {text}\n")

    def log_tail(self) -> list[str]:
        try:
            with open(self.log_file, "rb") as f:
                f.seek(max(0, os.path.getsize(self.log_file) - 6000))
                lines = f.read().decode("utf-8", "replace").splitlines()
        except OSError:
            return []
        return ["".join(c for c in x if c.isprintable())[:300] for x in lines if x.strip()][-14:]
