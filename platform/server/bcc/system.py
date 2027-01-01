"""Server status for the administration: live metrics, history, disks, services, errors."""
import json
import os
import re
import subprocess
import threading
import time
from collections import deque

import psutil

from . import config, priv

MOUNTS = [("/", "System"), ("/var", "Logs and Docker"), ("/srv", "Server data"), ("/srv/nas", "Photos and files"), ("/srv/backup", "Backup")]
SERVICES = [("ssh", "SSH"), ("docker", "Docker"), ("dnsmasq", "DNS"),
            ("fail2ban", "Protection (fail2ban)"), ("bcc-api", "BCC API"), ("smbd", "Network drive"),
            ("unattended-upgrades", "Automatic updates"), ("smartmontools", "Disk monitoring")]
FEATURES_FILE = os.environ.get("BCC_FEATURES_FILE", "/etc/bcc/features")
FSTAB = os.environ.get("BCC_FSTAB", "/etc/fstab")
SYS = os.environ.get("BCC_SYSFS", "/sys")

HISTORY = deque(maxlen=360)       # 1 h at 10 s resolution
_cache: dict[str, tuple[float, object]] = {}
_lock = threading.Lock()


def cached(key: str, ttl: float, fn):
    with _lock:
        hit = _cache.get(key)
        if hit and hit[0] > time.time():
            return hit[1]
    try:
        val = fn()
    except Exception as e:  # noqa: BLE001 – status page must never crash
        val = {"error": str(e)[:200]}
    with _lock:
        _cache[key] = (time.time() + ttl, val)
    return val


def temps() -> dict:
    out = {"cpu": None, "nvme": None, "board": None}
    try:
        t = psutil.sensors_temperatures()
    except Exception:  # noqa: BLE001
        return out
    if t.get("coretemp"):
        out["cpu"] = max(x.current for x in t["coretemp"])
    if t.get("nvme"):
        out["nvme"] = t["nvme"][0].current
    if t.get("acpitz"):
        out["board"] = t["acpitz"][0].current
    return out


def _net_bytes():
    n = psutil.net_io_counters()
    return n.bytes_recv, n.bytes_sent


# ---------------------------------------------------------------- power (Intel RAPL)
# Measures the CPU package only (cores + GPU + memory controller), not the whole device.
RAPL = os.environ.get("BCC_RAPL", "/sys/class/powercap/intel-rapl:0")
POWER = {"watts": None, "energy_today_wh": 0.0, "day": None}


def _rapl_read() -> tuple[int, int] | None:
    try:
        with open(f"{RAPL}/energy_uj") as f:
            e = int(f.read())
        with open(f"{RAPL}/max_energy_range_uj") as f:
            rng = int(f.read())
        return e, rng
    except (OSError, ValueError):
        return None


def _power_step(prev: tuple[float, int] | None, now: float) -> tuple[float, int] | None:
    r = _rapl_read()
    if r is None:
        POWER["watts"] = None
        return None
    e, rng = r
    if prev is not None:
        de = e - prev[1]
        if de < 0:            # counter wrapped around
            de += rng
        dt = max(1e-3, now - prev[0])
        watts = de / 1e6 / dt
        POWER["watts"] = round(watts, 2)
        day = time.strftime("%Y-%m-%d", time.localtime(now))
        if POWER["day"] != day:
            POWER["day"], POWER["energy_today_wh"] = day, 0.0
        POWER["energy_today_wh"] += de / 1e6 / 3600
    return now, e


def sampler(stop: threading.Event) -> None:
    psutil.cpu_percent(None)
    last = (time.time(), *_net_bytes())
    p = _power_step(None, time.time())
    while not stop.wait(10):
        now = time.time()
        rx, tx = _net_bytes()
        dt = max(1e-3, now - last[0])
        p = _power_step(p, now)
        HISTORY.append({
            "t": int(now),
            "cpu": psutil.cpu_percent(None),
            "mem": psutil.virtual_memory().percent,
            "temp": temps()["cpu"],
            "rx": max(0, (rx - last[1]) / dt),
            "tx": max(0, (tx - last[2]) / dt),
            "power": POWER["watts"],
        })
        last = (now, rx, tx)


def feature(name: str) -> bool:
    """Same rule as deploy/features.sh: a part is on unless the file says "name=off"."""
    try:
        with open(FEATURES_FILE) as f:
            found = re.findall(rf"^\s*{re.escape(name)}\s*=\s*([a-z]*)", f.read(), re.M)
    except OSError:
        return True
    return not found or found[-1] != "off"


def services() -> list[dict]:
    wanted = [(s, label) for s, label in SERVICES if s != "smbd" or feature("samba")]
    r = subprocess.run(["systemctl", "is-active", *(s for s, _ in wanted)], capture_output=True, text=True)
    states = r.stdout.split()
    return [{"id": s, "label": label, "state": states[i] if i < len(states) else "unknown"}
            for i, (s, label) in enumerate(wanted)]


def _read(path: str) -> str:
    try:
        with open(path) as f:
            return f.read().strip()
    except OSError:
        return ""


def _block(path: str) -> str:
    """Kernel name of the block device a path is on ("" if there is none)."""
    try:
        d = os.stat(path).st_dev
    except OSError:
        return ""
    real = os.path.realpath(f"{SYS}/dev/block/{os.major(d)}:{os.minor(d)}")
    return os.path.basename(real) if os.path.isdir(real) else ""


def _below(dev: str) -> set[str]:
    """Everything a block device rests on, down to the real disks: encryption, LVM, RAID, image files, partitions."""
    base = os.path.realpath(f"{SYS}/class/block/{dev}")
    if not dev or not os.path.isdir(base):
        return set()
    under = os.listdir(f"{base}/slaves") if os.path.isdir(f"{base}/slaves") else []
    image = _read(f"{base}/loop/backing_file")
    if image:
        under.append(_block(image))
    if os.path.exists(f"{base}/partition"):
        under.append(os.path.basename(os.path.dirname(base)))
    return {dev}.union(*(_below(x) for x in under))


def _raid(dev: str) -> dict:
    md = f"{SYS}/class/block/{dev}/md"
    filling = _read(f"{md}/sync_action") == "recover"            # a new disk took the place of the missing one
    done = re.fullmatch(r"(\d+) / (\d+)", _read(f"{md}/sync_completed"))
    return {"level": _read(f"{md}/level").removeprefix("raid"), "disks": int(_read(f"{md}/raid_disks") or 0),
            "missing": 0 if filling else int(_read(f"{md}/degraded") or 0),
            "syncing": round(100 * int(done[1]) / max(1, int(done[2]))) if done and _read(f"{md}/sync_action") in ("resync", "recover") else 0 if filling else None}


def planned(path: str) -> bool:
    """Does this server have a disk for this place at all (connected or not)?"""
    return any(x.split()[1:2] == [path] for x in _read(FSTAB).splitlines() if not x.lstrip().startswith("#"))


def disks_usage() -> list[dict]:
    """One entry per real disk (or per group of disks that form a RAID) with everything that is stored on it."""
    out: dict[str, dict] = {}
    for path, label in MOUNTS:
        if path != "/" and not os.path.ismount(path):
            if planned(path):          # its disk belongs to this server but is not there
                out[path] = {"id": path, "name": label, "mounted": False, "raid": None, "parts": []}
            continue
        try:
            u = psutil.disk_usage(path)
        except OSError:
            continue
        below = _below(_block(path))
        real = sorted(x for x in below if os.path.isdir(f"{SYS}/block/{x}") and not re.match(r"(dm-|md|loop)", x))
        md = next((x for x in sorted(below) if x.startswith("md")), None)
        key = "+".join(real) or path
        if key not in out:
            names = [" ".join(_read(f"{SYS}/block/{x}/device/model").split()) or x for x in real] or [label]
            equal = len(names) > 1 and len(set(names)) == 1
            out[key] = {"id": key, "name": f"{len(names)} × {names[0]}" if equal else " + ".join(names), "mounted": True, "raid": None, "parts": []}
        out[key]["raid"] = out[key]["raid"] or (_raid(md) if md else None)
        out[key]["parts"].append({"path": path, "label": label, "total": u.total, "used": u.used, "free": u.free, "percent": u.percent})
    return list(out.values())


def updates() -> dict:
    r = subprocess.run(["apt-get", "-s", "-o", "Debug::NoLocking=1", "upgrade"], capture_output=True, text=True)
    count = sum(1 for l in r.stdout.splitlines() if l.startswith("Inst "))
    return {"pending": count, "reboot_required": os.path.exists("/var/run/reboot-required")}


def backup_status() -> dict | None:
    """Written by bcc-backup after every run (see deploy/bcc-backup)."""
    try:
        with open(config.BACKUP_STATE) as f:
            return json.load(f)
    except (OSError, ValueError):
        return None


def health_problems() -> list[str]:
    try:
        with open(config.HEALTH_STATE) as f:
            return [l for l in f.read().splitlines() if l.strip()]
    except OSError:
        return []


def overview() -> dict:
    vm, sw = psutil.virtual_memory(), psutil.swap_memory()
    la = os.getloadavg()
    return {
        "time": int(time.time()),
        "hostname": os.uname().nodename,
        "uptime": int(time.time() - psutil.boot_time()),
        "cpu": {"percent": psutil.cpu_percent(None), "cores": psutil.cpu_count(), "load": la},
        "memory": {"total": vm.total, "used": vm.total - vm.available, "percent": vm.percent,
                   "swap_used": sw.used, "swap_total": sw.total},
        "temps": temps(),
        "power": {"cpu_watts": POWER["watts"], "cpu_today_wh": round(POWER["energy_today_wh"], 1),
                  "available": POWER["watts"] is not None},
        "disks": disks_usage(),
        "services": cached("services", 10, services),
        "containers": cached("docker", 15, lambda: priv.run_json("docker")),
        "smart": cached("smart", 600, lambda: priv.run_json("smart", timeout=90)),
        "updates": cached("updates", 3600, updates),
        "problems": health_problems(),
        "backup": backup_status(),
        "backup_disk": planned("/srv/backup") or os.path.ismount("/srv/backup"),
        "samba": feature("samba"),
        "history": list(HISTORY),
    }


# Known harmless kernel messages at every start (checked 2026-11-26): the mainboard BIOS names two USB-3 ports
# that don't exist (ACPI tables), and one USB device has an extra interface Linux can't use as input.
# Hidden so that real errors stand out. Kept narrow on purpose: only these exact texts from the kernel.
IGNORED_ERRORS = (
    re.compile(r"^ACPI BIOS Error \(bug\): Could not resolve symbol \[\\_SB\.PC00\.TXHC\.RHUB\.SS\d+\], AE_NOT_FOUND"),
    re.compile(r"^ACPI Error: AE_NOT_FOUND, During name lookup/catalog"),
    re.compile(r"^usbhid \S+: couldn't find an input interrupt endpoint$"),
)


def _ignored(e: dict) -> bool:
    return e.get("unit") == "kernel" and any(p.search(e.get("message", "")) for p in IGNORED_ERRORS)


def errors() -> list[dict]:
    found = cached("journal", 30, lambda: priv.run_json("journal")) or []
    if isinstance(found, dict):
        raise priv.PrivError(found["error"])
    return [e for e in found if not _ignored(e)]
