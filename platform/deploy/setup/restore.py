#!/usr/bin/python3 -I
"""Brings a complete BCC server back from its nightly backup (made by deploy/bcc-backup). Started through restore.sh.

  find                                            JSON: the backups on the disks of this machine
  check --source ID                               JSON: does the key fit, which versions are there, what do they need
  run --source ID --version NAME --nas new|keep   puts everything back (PROGRESS / INFO / ERROR lines); NAME or "latest"
                                                  new  = photos and files too, onto the new data disk mounted at /srv/nas
                                                  keep = the old data disk is fine: it is opened and stays as it is
The key of the backup comes on stdin (check, run) - never on a command line, never into a log.

How it stays safe:
- The backup disk is only read. borg has to write a little (a lock, its index after a power cut), so it works on a
  throw-away layer above the disk. The first real change is the new server's own nightly backup.
- Everything is collected in a side folder first and moved into place at the end. After a power cut the same call goes on.
- Names count, not numbers: accounts may have other numbers here than on the old server.
- A server that is already in use is never overwritten.
Afterwards deploy/install.sh brings code and services up, as after every update. What is saved, what comes back how, and the
format of the answers: docs/wiederherstellen.md
"""
import argparse
import contextlib
import errno
import fcntl
import json
import os
import re
import shutil
import signal
import sqlite3
import subprocess
import sys
import threading
import time
from datetime import datetime

ROOT = os.environ.get("BCC_ROOT", "")            # only for tests: a pretend root folder


def at(path):
    return ROOT + path


HERE = os.path.dirname(os.path.realpath(__file__))
WORK = at("/var/lib/bcc-setup/restore")          # side folder; the wizard removes /var/lib/bcc-setup when all is done
STAGE = f"{WORK}/stage"
RUN = at("/run/bcc-restore")                     # mounts and small things that only live while this program runs
LOG = at("/var/log/bcc-setup.log")
NAS, STORE, BACKUP = at("/srv/nas"), at("/srv/nas/store"), at("/srv/backup")
OLD = at("/root/vom-alten-server")               # what was saved but has no place on the new server (old /etc, /root)
HOURLY = f"{NAS}/.server"                        # copy of the accounts, every hour (bcc-backup copy)
ASIDE = ".nach-dem-backup"                       # on the data disk: files whose keys were lost with the old server
ASIDE_DAYS = 60
LAYER = "bcc-restore"                            # device mapper name of the throw-away layer
REPO = "borg-v2"
DISK_FS = {"ext2", "ext3", "ext4", "xfs", "btrfs", "vfat", "exfat", "ntfs"}
SERVICES = ("bcc-api", "bcc-inpaint.socket", "smbd", "bcc-backup.timer", "bcc-backup-copy.timer", "bcc-healthcheck.timer", "bcc-nas-heal.timer")
CONTAINERS = ("caddy", "vaultwarden", "homeassistant")
# Counters the devices remember jump ahead by "seconds since 2025-06-15": always more than any number given out before,
# also when the same backup is restored twice, and still small enough for every program.
EPOCH = 1_750_000_000


# ---------------------------------------------------------------- talking
class Stop(Exception):
    """Something the person has to know: the text is German and says what to do."""


class WrongKey(Exception):
    pass


class Damaged(Exception):
    pass


OUT = sys.stdout                                 # find and check answer with JSON there: their progress goes to stderr
NOTES = []
_shown = (0, "")


def say(line):
    try:
        print(line, file=OUT, flush=True)
    except OSError:                              # nobody listens any more (the wizard was restarted): go on all the same
        os.dup2(os.open(os.devnull, os.O_WRONLY), OUT.fileno())


def progress(percent, text):
    global _shown
    now = (max(_shown[0], min(100, int(percent))), text)
    if now != _shown:
        say(f"PROGRESS {now[0]} {text}")
    _shown = now


def info(text):
    NOTES.append(text)
    say(f"INFO {text}")


def log(text):
    with contextlib.suppress(OSError):
        os.makedirs(os.path.dirname(LOG), exist_ok=True)
        with open(os.open(LOG, os.O_WRONLY | os.O_APPEND | os.O_CREAT, 0o600), "a", errors="surrogateescape") as f:
            f.write(f"{time.strftime('%F %T')} restore: {text}\n")


def sh(*cmd, check=True):
    """Runs a program and returns its output. What goes wrong is in the log; check=False: it may fail."""
    try:
        r = subprocess.run(cmd, stdin=subprocess.DEVNULL, capture_output=True, text=True, errors="surrogateescape")
        out, err, code = r.stdout, r.stderr.strip(), r.returncode
    except OSError as e:
        out, err, code = "", str(e), 127
    if code:
        log(f"{' '.join(cmd)}: exit {code} {err[-600:]}")
        if check:
            raise RuntimeError(f"{cmd[0]}: {err[-300:]}")
    return out


def works(*cmd):
    return shutil.which(cmd[0]) is not None and subprocess.run(cmd, stdin=subprocess.DEVNULL, capture_output=True).returncode == 0


def gb(n):
    return f"{n / 1e9:.1f}".replace(".", ",")


def nice_size(n):
    return f"{gb(n)} GB" if n >= 1e8 else f"{max(1, round(n / 1e6))} MB"


def count(n, one, many):
    return f"{n:,}".replace(",", ".") + f" {one if n == 1 else many}"


def nice_time(t):
    return datetime.fromtimestamp(t).strftime("%d.%m.%Y um %H:%M Uhr")


def stamp(t):
    return datetime.fromtimestamp(t).astimezone().isoformat(timespec="seconds")


# ---------------------------------------------------------------- small file helpers
def read(path, default=""):
    try:
        with open(path, errors="surrogateescape") as f:
            return f.read()
    except OSError:
        return default


def write(path, text, mode=0o644):
    """Whole or not at all, also when the power goes in between."""
    os.makedirs(os.path.dirname(path), exist_ok=True)
    tmp = f"{path}.neu"
    with contextlib.suppress(FileNotFoundError):
        os.unlink(tmp)
    with open(os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), "w", errors="surrogateescape") as f:
        f.write(text)
        os.fchmod(f.fileno(), mode)
        f.flush()
        os.fsync(f.fileno())
    os.replace(tmp, path)


def remove(path):
    if os.path.isdir(path) and not os.path.islink(path):
        shutil.rmtree(path)
    else:
        with contextlib.suppress(FileNotFoundError):
            os.unlink(path)


def move(src, dst):
    """src takes the place of dst, with owner, rights and times."""
    os.makedirs(os.path.dirname(dst), exist_ok=True)
    if os.path.lexists(dst):
        remove(f"{dst}.weg")
        os.rename(dst, f"{dst}.weg")
    try:
        os.rename(src, dst)
    except OSError as e:
        if e.errno != errno.EXDEV:               # another file system, e.g. an own /var
            raise
        remove(f"{dst}.neu")
        sh("cp", "-a", "--", src, f"{dst}.neu")
        os.rename(f"{dst}.neu", dst)
        remove(src)
    remove(f"{dst}.weg")


def take(path):
    """Moves something out of the side folder to its place. Not there (older backup, or done before a power cut): nothing."""
    if os.path.lexists(f"{STAGE}{path}"):
        move(f"{STAGE}{path}", at(path))


def like(path, model):
    """Owner and rights of another file."""
    s = os.stat(model)
    os.chown(path, s.st_uid, s.st_gid)
    os.chmod(path, s.st_mode & 0o7777)


def rewrite(path, text):
    """New text, same owner and rights."""
    write(f"{path}.text", text, 0o600)
    like(f"{path}.text", path)
    os.replace(f"{path}.text", path)


def entries(path, sep=":"):
    """passwd, group: name -> fields"""
    return {f[0]: f for f in (line.split(sep) for line in read(path).splitlines()) if len(f) > 2}


def table(path):
    """fstab, crypttab: the fields of every line that is not a comment"""
    return [line.split() for line in read(path).splitlines() if line.strip() and not line.lstrip().startswith("#")]


def put_line(path, column, value, line, mode=0o644):
    """Exactly one line for this mount point (fstab) or name (crypttab)."""
    rest = [x for x in read(path).splitlines() if x.lstrip().startswith("#") or x.split()[column:column + 1] != [value]]
    write(path, "\n".join([*rest, line]) + "\n", mode)


def space(path):
    s = os.statvfs(path)
    return s.f_blocks * s.f_frsize, s.f_bavail * s.f_frsize


def query(path, sql):
    """Rows of a database file, None if it can't be read."""
    try:
        c = sqlite3.connect(f"file:{path}?mode=ro", uri=True)
        try:
            return c.execute(sql).fetchall()
        finally:
            c.close()
    except sqlite3.Error:
        return None


def healthy(path):
    """A database of the server that is complete."""
    return query(path, "PRAGMA quick_check") == [("ok",)] and bool(query(path, "SELECT 1 FROM users LIMIT 1"))


# ---------------------------------------------------------------- disks
def disks():
    """Every disk and every part of it, once; "disk" is the real disk it lies on."""
    out, seen = [], set()

    def walk(n, disk):
        if n["name"] in seen:
            return
        seen.add(n["name"])
        n["disk"] = disk or n
        n["mounts"] = [m for m in n.get("mountpoints") or [] if m]
        out.append(n)
        for c in n.get("children") or []:
            walk(c, n["disk"])

    for n in json.loads(sh("lsblk", "-J", "-b", "-p", "-o", "NAME,TYPE,SIZE,MODEL,SERIAL,FSTYPE,LABEL,UUID,MOUNTPOINTS"))["blockdevices"]:
        walk(n, None)
    return out


def lasting_name(dev):
    """/dev/disk/by-id/… of a disk: /dev/sdX changes with every plug."""
    folder, real = "/dev/disk/by-id", os.path.realpath(dev)
    names = [n for n in (os.listdir(folder) if os.path.isdir(folder) else []) if os.path.realpath(f"{folder}/{n}") == real]
    names.sort(key=lambda n: (n.startswith(("wwn-", "nvme-eui", "nvme-nvme", "scsi-3", "dm-", "lvm-")), len(n), n))
    return f"{folder}/{names[0]}" if names else dev


def about(disk):
    return {"disk": lasting_name(disk["name"]), "model": (disk["model"] or "Festplatte").strip(), "size": disk["size"],
            "serial": (disk["serial"] or "").strip()}


@contextlib.contextmanager
def lvm_on():
    """Disks of the old server use LVM: switch their parts on to look inside, and off again if they were off."""
    parts = [line.split() for line in sh("lvs", "--noheadings", "-o", "lv_full_name,lv_active", check=False).splitlines()]
    off = [p[0] for p in parts if len(p) == 1]
    for lv in off:
        sh("lvchange", "-ay", lv, check=False)
    if off:
        sh("udevadm", "settle", check=False)
    try:
        yield
    finally:
        for lv in off:
            sh("lvchange", "-an", lv, check=False)


def is_repo(path):
    return os.path.isdir(f"{path}/data") and "[repository]" in read(f"{path}/config")[:200]


def look_options(fs):
    """Only reading - also no repair of the file system, which even a normal read-only mount would write."""
    return {"ext3": "ro,noload", "ext4": "ro,noload", "xfs": "ro,norecovery"}.get(fs, "ro")


@contextlib.contextmanager
def looked_into(node):
    """The folder where this part of a disk can be read, or None."""
    if node["mounts"]:
        yield node["mounts"][0]
        return
    top = f"{RUN}/look"
    os.makedirs(top, exist_ok=True)
    if not works("mount", "-o", look_options(node["fstype"]), node["name"], top):
        yield None
        return
    try:
        yield top
    finally:
        sh("umount", top, check=False)


def find():
    """All backups on the disks here. Nothing is written, nothing stays mounted."""
    out = []
    with lvm_on():
        nodes = disks()
        locked = next((n for n in nodes if n["fstype"] == "crypto_LUKS" and n["label"] == "bcc-nas"), None)
        data = locked or next((n for n in nodes if n["name"] == "/dev/mapper/nas--vg-nas"), None)
        for n in nodes:
            if n["fstype"] not in DISK_FS or not n["uuid"]:
                continue
            with looked_into(n) as top:
                if not top or not is_repo(f"{top}/{REPO}"):
                    continue
                last = max((e.stat().st_mtime for e in os.scandir(f"{top}/{REPO}") if e.name.startswith(("index.", "hints."))), default=None)
            out.append({"id": n["uuid"], **about(n["disk"]), "last": last and stamp(last), "encrypted_nas": bool(locked) if data else None,
                        "nas": data and {**about(data["disk"]), "encrypted": bool(locked)}})
    return out


# ---------------------------------------------------------------- the backup
def key_forms(typed):
    """As typed, and as it was printed: capital letters in groups of four. 0, 1 and 8 do not exist in it, so they are O, I, B."""
    bare = re.sub(r"[^A-Z0-9]", "", typed.upper()).translate(str.maketrans("018", "OIB"))
    return [k for k in dict.fromkeys([typed.strip(), "-".join(bare[i:i + 4] for i in range(0, len(bare), 4))]) if k]


class Contents:
    """What a version holds: how much space it needs, and the encrypted files of the store by their number."""
    ITEM = re.compile(rb"srv/nas/store/[^/]+/([^/]+)/([^/]+)")

    def __init__(self):
        self.nas = self.rest = self.files = 0    # bytes on a disk (blocks of 4 KB)
        self.store = {}                          # number -> {file: size}

    def add(self, item):
        mode, size, path = item.split(b" ", 2)
        kind = mode[:1]                          # - file, d folder, h another name of a file that came before (hard link)
        used = -(-int(size) // 4096) * 4096 if kind == b"-" else 4096 if kind == b"d" else 0
        if path != b"srv/nas" and not path.startswith(b"srv/nas/"):
            self.rest += used
            return
        self.nas += used
        self.files += kind == b"-"
        m = kind in b"-h" and self.ITEM.fullmatch(path)
        if m:
            self.store.setdefault(os.fsdecode(m[1]), {})[sys.intern(os.fsdecode(m[2]))] = int(size)


class Source:
    """The backup, opened so that nothing on its disk changes."""

    def __init__(self, sid):
        self.sid = sid
        self.key = ""
        self.repaired = False

    def __enter__(self):
        tidy()
        if not shutil.which("borg"):
            raise Stop("Auf diesem Server fehlt das Programm „borg“. Bitte zuerst das Paket borgbackup installieren.")
        self._lvm = lvm_on()
        self._lvm.__enter__()
        try:
            self.node = next((n for n in disks() if n["uuid"] == self.sid), None)
            if self.node is None:
                raise Stop("Die Backup-Platte ist nicht da. Steck sie wieder an und versuch es noch einmal.")
            self.path = f"{self._layer()}/{REPO}"
            if not is_repo(self.path):
                raise Stop("Auf dieser Platte ist kein BCC-Backup.")
            self._borg("break-lock")             # left behind by a server that died during its backup
        except BaseException:
            self.__exit__()
            raise
        return self

    def __exit__(self, *_):
        tidy()
        self._lvm.__exit__(None, None, None)

    def _layer(self):
        node, top = self.node, f"{RUN}/backup"
        os.makedirs(top, exist_ok=True)
        if node["mounts"]:
            base = node["mounts"][0]
        else:
            layer = f"{WORK}/layer"
            with open(layer, "wb") as f:         # sparse: takes only what is really written (a repair needs most)
                f.truncate(max(1 << 28, min(20 << 30, space(WORK)[1] * 3 // 4)) & ~0xfffff)
            sh("modprobe", "dm_snapshot", check=False)
            loop = sh("losetup", "--find", "--show", layer, check=False).strip()
            sectors = sh("blockdev", "--getsz", node["name"]).strip()
            if loop and works("dmsetup", "create", LAYER, "--table", f"0 {sectors} snapshot {node['name']} {loop} N 16"):
                sh("udevadm", "settle", check=False)
                sh("mount", "-o", "noatime", f"/dev/mapper/{LAYER}", top)
                return top
            log("no device mapper snapshot here, taking overlayfs")
            base = f"{RUN}/disk"
            os.makedirs(base, exist_ok=True)
            sh("mount", "-o", look_options(node["fstype"]), node["name"], base)
        for d in (f"{top}/{REPO}", f"{RUN}/up", f"{RUN}/tmp"):
            os.makedirs(d, exist_ok=True)
        sh("mount", "-t", "overlay", "overlay", "-o", f"lowerdir={base}/{REPO},upperdir={RUN}/up,workdir={RUN}/tmp", f"{top}/{REPO}")
        return top

    def _borg(self, *args, cwd=None, on=None, out=None):
        """Runs borg. on(message) gets every message at once, out(stream) the output. Returns (output, messages)."""
        env = {k: v for k, v in os.environ.items() if k in ("PATH", "TZ")}
        env.update(HOME=RUN, LANG="C.UTF-8", LC_ALL="C.UTF-8", BORG_REPO=self.path, BORG_PASSPHRASE=self.key, BORG_BASE_DIR=f"{RUN}/borg",
                   BORG_RELOCATED_REPO_ACCESS_IS_OK="yes", BORG_CHECK_I_KNOW_WHAT_I_AM_DOING="YES")
        # setpriv: if this program is killed, borg must not go on by itself
        p = subprocess.Popen(["setpriv", "--pdeathsig", "KILL", "borg", "--log-json", *args], stdin=subprocess.DEVNULL,
                             stdout=subprocess.PIPE, stderr=subprocess.PIPE, env=env, cwd=cwd)
        messages = []

        def listen():
            for line in p.stderr:
                try:
                    m = json.loads(line)
                except ValueError:
                    m = {"type": "log_message", "message": line.decode(errors="replace").rstrip()}
                if m.get("type") == "log_message" and not m["message"].startswith("Include pattern"):     # asked for a file that is not there
                    messages.append(m)
                if on:
                    on(m)

        ear = threading.Thread(target=listen)
        ear.start()
        try:
            result = out(p.stdout) if out else p.stdout.read()
        except BaseException:
            p.kill()
            raise
        finally:
            p.stdout.close()
            ear.join()
            code = p.wait()
        if code < 0 or code >= 2 and not 100 <= code <= 127:         # 1 and 100-127 are warnings
            self._failed(args[0], code, messages)
        return result, messages

    @staticmethod
    def _failed(what, code, messages):
        if any(m.get("msgid") == "PassphraseWrong" for m in messages):
            raise WrongKey
        text = " | ".join(m["message"] for m in messages)[-1500:]
        log(f"borg {what}: exit {code} {text}")
        if "usage: borg" in text or any(m.get("msgid") in ("CommandError", "LockTimeout", "LockError") for m in messages):
            raise RuntimeError(f"borg {what} did not start")          # a mistake of this program or of the computer, not of the backup
        if "No space left on device" in text:
            raise Stop("Die Platte ist voll, darum ging es nicht weiter. Es wird eine größere Platte gebraucht.")
        raise Damaged

    def solid(self, *args, **kw):
        """Runs borg. If the backup turns out to be damaged, the copy in the throw-away layer is repaired once, then again."""
        try:
            return self._borg(*args, **kw)
        except Damaged:
            if self.repaired:
                raise Stop("Das Backup ist beschädigt und ließ sich nicht reparieren. Versuch es mit einer älteren Version.") from None
        log("the backup is damaged - repairing the copy in the layer")
        text = "Im Backup sind kaputte Stellen. Sie werden repariert, das dauert etwas"
        progress(0, f"{text} …")

        def on(m):
            if m.get("type") == "progress_percent" and m.get("total"):
                progress(0, f"{text}: {100 * (m.get('current') or 0) // m['total']} %")
        try:
            self._borg("check", "--repair", "--progress", on=on)
        except Damaged:
            raise Stop("Das Backup ist so stark beschädigt, dass es sich nicht lesen lässt.") from None
        self.repaired = True
        return self._borg(*args, **kw)

    def unlock(self, typed):
        """Checks the key and returns the versions, newest first."""
        if not typed.strip():
            raise Stop("Bitte gib den Backup-Schlüssel ein.")
        for self.key in key_forms(typed):
            try:
                text, _ = self.solid("list", "--json", "--format", "{comment}{NL}")
            except WrongKey:
                continue
            out = []
            for a in json.loads(text)["archives"]:
                facts = dict(re.findall(r"(\w+)=(\w+)", a.get("comment") or ""))         # written by bcc-backup
                out.append({"name": a["name"], "ts": datetime.fromisoformat(a.get("time") or a["start"]).timestamp(),
                            "nas": int(facts["nas"]) if facts.get("nas", "").isdigit() else None, "board": facts.get("board")})
            if not out:
                raise Stop("In diesem Backup ist noch nichts gespeichert.")
            return sorted(out, key=lambda v: v["ts"], reverse=True)
        raise Stop("Dieser Schlüssel passt nicht zu dem Backup. Schau noch einmal genau hin: Es sind 8 Gruppen mit je 4 Zeichen.")

    def contents(self, name):
        def parse(stream):
            c, rest = Contents(), b""
            while block := stream.read(1 << 20):
                *items, rest = (rest + block).split(b"\0")
                for i in items:
                    c.add(i)
            return c
        return self.solid("list", "--format", "{mode} {size} {path}{NUL}", f"::{name}", out=parse)[0]

    def extract(self, name, to, paths=(), options=(), bar=None):
        """Files of a version -> folder, what is already there is replaced. Returns the files that are broken in the backup."""
        def on(m):
            if bar and m.get("type") == "progress_percent" and m.get("total"):
                bar(m.get("current") or 0, m["total"])
        _, messages = self.solid("extract", *(["--progress"] if bar else []), *options, f"::{name}", *paths, cwd=to, on=on)
        for m in messages:
            log(f"borg extract: {m['message']}")
        # borg 1.4 only says "<path>: backup error", 1.2 has no msgid but names the damage
        return [m["message"].split(": ", 1)[0] for m in messages if m.get("msgid") == "BackupError" or "damaged (all-zero) chunks" in m["message"]]


def tidy():
    """Puts away what a run left behind (also one that was killed)."""
    places = [f"{RUN}/backup/{REPO}", f"{RUN}/backup", f"{RUN}/disk", f"{RUN}/look"]
    for m in places:
        if os.path.ismount(m):
            sh("umount", m, check=False)
    if os.path.exists(f"/dev/mapper/{LAYER}"):
        sh("dmsetup", "remove", "--retry", LAYER, check=False)
    layer = f"{WORK}/layer"
    if os.path.exists(layer):
        for line in sh("losetup", "-j", layer, check=False).splitlines():
            sh("losetup", "-d", line.split(":")[0], check=False)
        remove(layer)
    if not any(os.path.ismount(m) for m in places):
        remove(RUN)
    os.makedirs(RUN, mode=0o700, exist_ok=True)


def read_key():
    if sys.stdin.isatty():
        import getpass   # noqa: PLC0415 - by hand on the console
        return getpass.getpass("Backup-Schlüssel: ")
    return sys.stdin.readline()


# ---------------------------------------------------------------- check
def check(sid):
    """Key, versions and what the old server was. Nothing is changed anywhere."""
    typed = read_key()
    with Source(sid) as src:
        versions = src.unlock(typed)
        newest = versions[0]
        if newest["nas"] is None:                # made before the size was noted: count
            newest["nas"] = src.contents(newest["name"]).nas
        peek = f"{WORK}/peek"
        remove(peek)
        os.makedirs(peek, mode=0o700)
        server = {}
        try:
            src._borg("extract", f"::{newest['name']}", "etc/hostname", "etc/fstab", "etc/crypttab", "etc/bcc/net.conf", "etc/bcc/nas.key", "var/lib/bcc/bcc.db.backup", cwd=peek)
            fstab, crypt, dev = old_data_disk(peek)
            server = {"name": read(f"{peek}/etc/hostname").strip(), "address": old_net(peek)["BCC_IP"],
                      "persons": [r[0] for r in query(f"{peek}/var/lib/bcc/bcc.db.backup", "SELECT name FROM users WHERE kind = 'person' ORDER BY name") or []],
                      "encrypted_nas": crypt is not None,
                      "keep": dev is not None and (crypt is None or opens(f"{peek}/etc/bcc/nas.key", dev))}
        except (Damaged, OSError, KeyError, IndexError) as e:    # only facts for the page. Repairing takes long and is done by the restore itself.
            log(f"no facts about the old server: {type(e).__name__} {e}")
        finally:
            remove(peek)
    return {"ok": True, "server": server, "versions": [
        {"name": v["name"], "time": stamp(v["ts"]), "size": v["nas"] or newest["nas"], "needed": disk_for(v["nas"] or newest["nas"])} for v in versions]}


def disk_for(used):
    """Smallest data disk for this much data: the file system itself needs some, and a full disk is no fun."""
    return int(used * 1.05) + (2 << 30)


def old_net(top):
    """Address and home network of the old server (the first server had no net.conf before December 2026)."""
    return {"BCC_IP": "192.168.178.89", "BCC_LAN": "192.168.178.0/24", **dict(re.findall(r"^(BCC_\w+)=(\S+)$", read(f"{top}/etc/bcc/net.conf"), re.M))}


def old_data_disk(top):
    """The disk with the photos and files, as the old server knew it: (line of fstab, line of crypttab, device if it is connected)"""
    fstab = next((f for f in table(f"{top}/etc/fstab") if f[1:2] == ["/srv/nas"]), None)
    crypt = next((f for f in table(f"{top}/etc/crypttab") if f[0] == "nas" and len(f) > 1), None)
    name = (crypt[1] if crypt else fstab[0]) if fstab else None
    if name and "=" in name:
        name = sh("findfs", name, check=False).strip()
    return fstab, crypt, name if name and os.path.exists(name) else None


def opens(key, dev):
    return works("cryptsetup", "open", "--test-passphrase", "--key-file", key, dev)


# ---------------------------------------------------------------- run
class Job(dict):
    """Notes on the disk how far this restore is: the same call goes on after a power cut."""
    FILE = f"{WORK}/job.json"

    def __init__(self):
        with contextlib.suppress(ValueError):
            self.update(json.loads(read(self.FILE)))

    def note(self, **kw):
        self.update(kw)
        write(self.FILE, json.dumps(self), 0o600)


def run(sid, version, nas):
    typed = read_key()
    job = Job()
    if job.get("done") and job["source"] == sid and version in (job["version"], "latest") and job["nas"] == nas:
        for n in job["notes"]:                   # finished before: say the same again, touch nothing
            info(n)
        return progress(100, "Alles ist wieder da.")
    if (not job or job.get("done")) and query(at("/var/lib/bcc/bcc.db"), "SELECT 1 FROM users LIMIT 1"):
        raise Stop("Auf diesem Server gibt es schon Konten. Wiederherstellen geht nur auf einem neu aufgesetzten Server.")
    if nas == "new" and not ROOT and not os.path.ismount(NAS):
        raise Stop("Die neue Platte für Fotos und Dateien ist nicht eingerichtet (/srv/nas).")
    progress(0, "Das Backup wird geöffnet …")
    with Source(sid) as src:
        versions = src.unlock(typed)
        v = versions[0] if version == "latest" else next((x for x in versions if x["name"] == version), None)
        if v is None:
            raise Stop("Diese Version ist nicht im Backup.")
        if [job.get(k) for k in ("source", "version", "nas")] != [sid, v["name"], nas]:
            begin(job, source=sid, version=v["name"], nas=nas, state=int(v["ts"]))
        progress(2, "Es wird nachgesehen, was im Backup ist …")
        c = src.contents(v["name"])
        settings_back(src, v, c, job)
        if nas == "keep":
            open_old_disk()
            renumber(job)
            if v is versions[0]:                 # somebody who takes an older version wants exactly that state
                newer_copy(job)
        files_back(src, v, c, job)
        progress(92, "Konten, Schlüssel und Apps kommen an ihren Platz …")
        apply(src.key, v, job)
        node = src.node
    tell(job)
    progress(98, "Die Backup-Platte wird für die nächsten Backups eingerichtet …")
    backup_disk_stays(node)
    remove(STAGE)
    write(f"{WORK}/result.json", json.dumps({"version": v["name"], "time": stamp(job["state"]), "nas": nas, **job["result"], "notes": NOTES},
                                            ensure_ascii=False, indent=1), 0o600)
    job.note(done=int(time.time()), notes=NOTES)
    progress(100, "Alles ist wieder da.")


def begin(job, **what):
    """A new restore, or another version after one that did not get through."""
    if what["nas"] == "new":
        if not job.get("filled") and any(files for _, _, files in os.walk(NAS)):
            raise Stop("Auf der Platte für Fotos und Dateien liegt schon etwas. Wiederherstellen geht nur auf eine leere Platte.")
        for name in os.listdir(NAS) if job.get("filled") else []:                # from the try before, nothing else was there
            if name != "lost+found":
                remove(f"{NAS}/{name}")
    remove(STAGE)
    job.clear()
    job.note(**what, filled=what["nas"] == "new", broken=[], result={})


def settings_back(src, v, c, job):
    """Everything except the photos and files -> side folder."""
    if job.get("settings"):
        return
    need, free = c.rest + (500 << 20), space(WORK)[1]
    if free < need and not os.path.isdir(STAGE):
        raise Stop(f"Auf der Systemplatte ist zu wenig Platz: Gebraucht werden {nice_size(need)}, frei sind {nice_size(free)}.")
    text = "Einstellungen, Konten und Apps kommen zurück …"
    progress(4, text)
    os.makedirs(STAGE, mode=0o700, exist_ok=True)
    src.extract(v["name"], STAGE, ["etc/passwd", "etc/group"])
    accounts()                                   # first: borg gives every file to the account with the right name
    broken = src.extract(v["name"], STAGE, options=["--exclude", "pp:srv/nas"], bar=lambda now, all_: progress(4 + 8 * now // all_, text))
    if not healthy(f"{STAGE}/var/lib/bcc/bcc.db.backup"):
        raise Stop("In dieser Version fehlt die Liste mit den Konten, oder sie ist beschädigt. Versuch es mit einer anderen Version.")
    os.sync()
    job.note(settings=True, broken=broken)


def accounts():
    """The persons, the family devices and the service accounts, with their old numbers where those are free."""
    users, groups = entries(f"{STAGE}/etc/passwd"), entries(f"{STAGE}/etc/group")
    group_of = {f[2]: n for n, f in groups.items()}

    def add(kind, name, number, *more):
        have = entries(at(f"/etc/{kind}"))
        if name not in have:
            tool, flag = ("useradd", "-u") if kind == "passwd" else ("groupadd", "-g")
            sh(tool, *(["-r"] if int(number) < 1000 else []), *([flag, number] if all(f[2] != number for f in have.values()) else []), *more, name)

    for name in ("nas", "nasdev"):
        if name in groups:
            add("group", name, groups[name][2])
    for name, f in users.items():
        if name in ("nas", "bccgit", "bccbuild") or 1000 <= int(f[2]) < 60000 and name != "bccsysusr":
            group = group_of.get(f[3], name)
            add("group", group, f[3])
            add("passwd", name, f[2], "-M", "-d", f[5] or "/nonexistent", "-s", f[6] or "/usr/sbin/nologin", "-g", group)
    there = entries(at("/etc/passwd"))
    for name in ("nas", "nasdev"):
        for member in filter(None, groups[name][3].split(",") if name in groups else []):
            if member in there and member not in entries(at("/etc/group"))[name][3].split(","):
                sh("usermod", "-aG", name, member)


# ---------------------------------------------------------------- the data disk
def switch_on(path):
    """Mounts it the way it will happen at every start (fstab)."""
    sh("systemctl", "daemon-reload", check=False)
    sh("systemctl", "start", sh("systemd-escape", "-p", "--suffix=mount", path, check=False).strip(), check=False)
    if not os.path.ismount(path):
        sh("mount", path)


def open_old_disk():
    """--nas keep: finds the old data disk by what the backup knows about it, opens and mounts it for good."""
    progress(12, "Die alte Platte mit deinen Fotos und Dateien wird geöffnet …")
    instead = "nimm eine neue Platte, dann kommen alle Dateien aus dem Backup."
    fstab, crypt, dev = old_data_disk(STAGE)
    if os.path.ismount(NAS):
        if dev and os.path.realpath(dev) in sh("lsblk", "-nspo", "KNAME", sh("findmnt", "-no", "SOURCE", NAS).strip()).split():
            return
        sh("umount", "-R", NAS)                  # the new, empty disk of a try before
        if os.path.exists("/dev/mapper/nas"):
            sh("cryptsetup", "close", "nas")
    if dev is None:
        raise Stop(f"Die alte Platte mit den Fotos wurde nicht gefunden. Steck sie an und versuch es noch einmal. Oder {instead}" if fstab else
                   f"Im Backup steht nicht, welche Platte zu den Fotos gehört. Bitte {instead}")
    if crypt:
        if not opens(f"{STAGE}/etc/bcc/nas.key", dev):
            raise Stop(f"Die alte Platte lässt sich mit dem Schlüssel aus diesem Backup nicht öffnen. Versuch es mit einer neueren Version. Oder {instead}")
        for name in ("nas.key", "nas-recovery"):
            if os.path.exists(f"{STAGE}/etc/bcc/{name}"):
                shutil.copy2(f"{STAGE}/etc/bcc/{name}", at(f"/etc/bcc/{name}.neu"))
                like(at(f"/etc/bcc/{name}.neu"), f"{STAGE}/etc/bcc/{name}")
                os.replace(at(f"/etc/bcc/{name}.neu"), at(f"/etc/bcc/{name}"))
        put_line(at("/etc/crypttab"), 0, "nas", " ".join(crypt), 0o600)
        sh("systemctl", "daemon-reload", check=False)
        if not os.path.exists("/dev/mapper/nas") and not works("systemctl", "start", "systemd-cryptsetup@nas.service"):
            sh("cryptsetup", "open", "--key-file", at("/etc/bcc/nas.key"), "--allow-discards", dev, "nas")
        dev = "/dev/mapper/nas"
    # the server may have died in the middle of writing: small repairs are normal, more is not
    r = subprocess.run(["fsck", "-p", dev], capture_output=True, text=True, stdin=subprocess.DEVNULL)
    log(f"fsck {dev}: exit {r.returncode} {(r.stdout + r.stderr).strip()[-600:]}")
    if r.returncode & ~3:
        raise Stop(f"Die alte Platte mit den Fotos hat Fehler, die sich nicht von selbst beheben lassen. Bitte {instead}")
    put_line(at("/etc/fstab"), 1, "/srv/nas", " ".join(fstab))
    os.makedirs(NAS, exist_ok=True)
    switch_on(NAS)


def renumber(job):
    """The old disk knows the old numbers of the accounts: its files go to the same names here."""
    maps = []
    for kind in ("passwd", "group"):
        old, new = entries(f"{STAGE}/etc/{kind}"), entries(at(f"/etc/{kind}"))
        maps.append({int(f[2]): int(new[n][2]) for n, f in old.items()
                     if n in new and f[2] != new[n][2] and (n in ("nas", "nasdev") or 1000 <= int(f[2]) < 60000)})
    if not any(maps) or job.get("numbers") == "home":
        return
    hop = 1 << 30                                # by way of unused numbers, so that two swapped accounts cannot mix
    for step in ("away", "home"):
        if job.get("numbers") == step:
            continue
        users, groups = ({o: o + hop for o in m} if step == "away" else {o + hop: n for o, n in m.items()} for m in maps)
        for top, dirs, files in os.walk(NAS):
            for path in [top, *(f"{top}/{n}" for n in files), *(f"{top}/{n}" for n in dirs if os.path.islink(f"{top}/{n}"))]:
                s = os.lstat(path)
                if s.st_uid in users or s.st_gid in groups:
                    os.chown(path, users.get(s.st_uid, -1), groups.get(s.st_gid, -1), follow_symlinks=False)
                    if s.st_mode & 0o6000 and not os.path.islink(path):
                        os.chmod(path, s.st_mode & 0o7777)       # chown takes the "same group for new files" bit away
        os.sync()
        job.note(numbers=step)


def newer_copy(job):
    """The old server put a copy of its accounts onto the data disk every hour: newer than the backup of last night."""
    db = f"{HOURLY}/bcc.db"
    if job.get("files") or not os.path.exists(db) or os.stat(db).st_mtime <= job["state"]:
        return
    if not healthy(db):
        return log("the hourly copy of the accounts is damaged, taking the one from the backup")
    for name, path in (("bcc.db", "var/lib/bcc/bcc.db.backup"), ("vault.sqlite3", "srv/stacks/vaultwarden/data/db-backup.sqlite3"),
                       ("samba-users", "root/.bcc-backup/samba-users"), ("passwd", "etc/passwd"), ("group", "etc/group")):
        if os.path.exists(f"{HOURLY}/{name}") and os.path.isdir(os.path.dirname(f"{STAGE}/{path}")):
            shutil.copy2(f"{HOURLY}/{name}", f"{STAGE}/{path}.neu")
            os.replace(f"{STAGE}/{path}.neu", f"{STAGE}/{path}")
    accounts()                                   # somebody may have been added since the night
    job.note(state=int(os.stat(db).st_mtime))


def files_back(src, v, c, job):
    """Photos and files. new: all of them; keep: only what the old disk lacks."""
    if job.get("files"):
        return
    if job["nas"] == "new":
        size, text = space(NAS)[0], "Fotos und Dateien kommen zurück"
        if size < c.nas:
            raise Stop(f"Die Platte für Fotos und Dateien ist zu klein: Gebraucht werden {nice_size(disk_for(c.nas))}, sie hat {nice_size(size)}.")
        progress(12, f"{text} …")
        options = []
        if job.get("filling"):                   # the power was gone: the encrypted files that are complete need not come again (compare below)
            write(f"{WORK}/rest", "+ re:^srv/nas/store(/[^/]+){0,2}$\n- re:^srv/nas/store/\n", 0o600)
            options = ["--patterns-from", f"{WORK}/rest"]
        job.note(filling=True)
        job.note(broken=job["broken"] + src.extract(v["name"], ROOT or "/", ["srv/nas"], options, bar=lambda now, all_: progress(
            12 + 76 * now // all_, f"{text}: {gb(now)} von {gb(all_)} GB")))
    progress(88, "Jetzt wird alles geprüft …")
    missing, foreign = compare(c)
    if missing:
        need, text = sum(c.store[i][f] for i, f in missing), "Fehlende Dateien kommen aus dem Backup …"
        if space(NAS)[1] < need:
            raise Stop(f"Auf der Platte fehlen {nice_size(need)} aus dem Backup, und dafür ist kein Platz mehr. Nimm eine größere, neue Platte.")
        log(f"{len(missing)} files of the store are not on the disk - fetching them")
        folders = {x for i, _ in missing for x in (f"srv/nas/store/{i[:2]}", f"srv/nas/store/{i[:2]}/{i}")}        # with their owner and rights
        write(f"{WORK}/want", "".join(f"+ pf:{x}\n" for x in [*sorted(folders), *(f"srv/nas/store/{i[:2]}/{i}/{f}" for i, f in missing)]) + "- fm:*\n", 0o600)
        job.note(broken=job["broken"] + src.extract(v["name"], ROOT or "/", options=["--patterns-from", f"{WORK}/want"],
                                                    bar=lambda now, all_: progress(88 + 3 * now // all_, text)))
        missing, foreign = compare(c)
        log("still not there: " + " ".join(f"{i}/{f}" for i, f in missing[:200]))
    if "unknown" not in job["result"]:           # a power cut in the middle of putting them aside must not change the number
        job["result"].update(files=c.files, missing=len({i for i, _ in missing}), unknown=len(foreign), unknown_bytes=sum(foreign.values()))
        job.note()
    set_aside(foreign)
    os.sync()
    job.note(files=True)


def compare(c):
    """The store on the disk against the database with the accounts: what is missing (but in the backup), what does nobody know?"""
    known = {r[0] for r in query(f"{STAGE}/var/lib/bcc/bcc.db.backup", "SELECT id FROM nodes WHERE kind = 'file'") or []}
    missing, foreign, seen = [], {}, set()
    for two in os.scandir(STORE) if os.path.isdir(STORE) else []:
        for d in os.scandir(two.path) if two.is_dir(follow_symlinks=False) else []:
            have = {f.name: f.stat(follow_symlinks=False).st_size for f in os.scandir(d.path)}
            if d.name not in known:
                foreign[d.name] = sum(have.values())
                continue
            seen.add(d.name)                     # c0, c1 …: parts of the file; t…: previews, a newer one may stay
            missing += [(d.name, f) for f, size in c.store.get(d.name, {}).items() if f not in have or have[f] != size and (f[0] == "c" or not have[f])]
    return missing + [(i, f) for i in known - seen for f in c.store.get(i, {})], foreign


def set_aside(foreign):
    """Files the server does not know: they came after the last backup, and their keys were only in the lost database.
    Nobody can open them, but nothing is deleted behind anyone's back: they wait in a folder of their own for a while."""
    if not foreign:
        return
    os.makedirs(f"{NAS}/{ASIDE}", mode=0o700, exist_ok=True)
    for i in foreign:
        for f in os.scandir(f"{STORE}/{i[:2]}/{i}"):
            os.utime(f.path)                     # the days count from now
        move(f"{STORE}/{i[:2]}/{i}", f"{NAS}/{ASIDE}/{i}")
    write(at("/etc/tmpfiles.d/bcc-restore.conf"), "# BCC: files from after the last backup, nobody has their keys (deploy/setup/restore.py)\n"
                                                  f"e /srv/nas/{ASIDE} 0700 root root {ASIDE_DAYS}d\n")


# ---------------------------------------------------------------- putting it in place
def apply(key, v, job):
    """Everything from the side folder goes to its place. Every step may run again."""
    for s in SERVICES:
        if works("systemctl", "is-active", "-q", s):
            sh("systemctl", "stop", s, check=False)
    for c in CONTAINERS:                         # they may have been started with an empty setup already; install.sh starts them again
        if works("docker", "inspect", c):
            sh("docker", "stop", c, check=False)
    r = job["result"]
    if "address" not in r:                       # what is only known as long as everything is in the side folder
        net, here = old_net(STAGE), new_net()
        r.update(name=read(f"{STAGE}/etc/hostname").strip(), old_address=net["BCC_IP"], old_lan=net["BCC_LAN"], lan=here.get("BCC_LAN"),
                 network_drive=drive_passwords(), night_mode=night_mode(v), release=newer_release(), address=here.get("BCC_IP"))
        job.note()
    databases(r["network_drive"], v["ts"])
    old_states(job["nas"], v, r["release"])
    settings(key, r)
    for name in os.listdir(f"{STAGE}/srv/stacks") if os.path.isdir(f"{STAGE}/srv/stacks") else []:
        take(f"/srv/stacks/{name}")
    for path in ("/srv/git", "/var/lib/bcc", *(f"/var/lib/bcc-deploy/{n}" for n in ("keys", "requests", "logs", "state.json"))):
        take(path)
    if r["release"]:
        take("/opt/bcc/src")
    family_folders()
    if shutil.which("docker") and not works("docker", "network", "inspect", "proxy"):
        sh("docker", "network", "create", "proxy", check=False)      # the containers expect it
    leftovers()
    os.sync()


def databases(drive, saved):
    """The copies made for the backup are complete; the live files next to them were saved while somebody wrote."""
    top, vault = f"{STAGE}/var/lib/bcc", f"{STAGE}/srv/stacks/vaultwarden/data"
    if os.path.exists(f"{top}/bcc.db.backup"):
        renew_database(f"{top}/bcc.db.backup", drive)
        os.chown(f"{top}/bcc.db.backup", os.stat(top).st_uid, os.stat(top).st_gid)
        os.chmod(f"{top}/bcc.db.backup", 0o660)
        for f in ("bcc.db-wal", "bcc.db-shm"):
            remove(f"{top}/{f}")
        os.replace(f"{top}/bcc.db.backup", f"{top}/bcc.db")
    if os.path.exists(f"{vault}/db-backup.sqlite3") and os.stat(f"{vault}/db-backup.sqlite3").st_mtime > saved - 3600:      # not an old one
        if os.path.exists(f"{vault}/db.sqlite3"):
            like(f"{vault}/db-backup.sqlite3", f"{vault}/db.sqlite3")
        for f in ("db.sqlite3-wal", "db.sqlite3-shm"):
            remove(f"{vault}/{f}")
        os.replace(f"{vault}/db-backup.sqlite3", f"{vault}/db.sqlite3")


def renew_database(path, drive):
    """The server goes back in time, the devices do not: they remember up to which change number they know everything.
    New numbers therefore start far above the old ones, and every device is told to read its list again from the start.
    (Twice after a power cut does no harm.)"""
    now = int(time.time())
    jump = now - EPOCH
    c = sqlite3.connect(path, isolation_level=None)
    try:
        c.execute("BEGIN IMMEDIATE")
        tables = {r[0] for r in c.execute("SELECT name FROM sqlite_master WHERE type = 'table'")}
        put = "INSERT INTO {} (k, v) VALUES (?, ?) ON CONFLICT(k) DO UPDATE SET v = excluded.v"
        for t in {"store_meta", "cal_meta"} & tables:
            for (seq,) in c.execute(f"SELECT v FROM {t} WHERE k = 'seq'").fetchall():
                c.execute(put.format(t), ("seq", seq + jump))
                c.execute(put.format(t), ("purged", seq + jump))
        if "store_meta" in tables:               # /api/sync/info: the phones look which of their photos the server has lost
            c.execute(put.format("store_meta"), ("restored", now))
        if "browser_feed" in tables:             # server/bcc/routes_browser.py
            c.execute("CREATE TABLE IF NOT EXISTS browser_gap (person TEXT NOT NULL REFERENCES users(name) ON DELETE CASCADE, "
                      "lo INTEGER NOT NULL, hi INTEGER NOT NULL)")
            c.execute("INSERT INTO browser_gap (person, lo, hi) SELECT person, seq, seq + ? FROM browser_feed", (jump,))
            c.execute("UPDATE browser_feed SET seq = seq + ?", (jump,))
        if "alerts" in tables:
            c.execute("UPDATE sqlite_sequence SET seq = seq + ? WHERE name = 'alerts'", (jump,))
        if not drive and any(r[1] == "smb_synced" for r in c.execute("PRAGMA table_info(users)")):
            c.execute("UPDATE users SET smb_synced = 0")         # the Verwaltung then says who has to set the PIN again
        c.execute("COMMIT")
    finally:
        c.close()


def drive_passwords():
    """Network drive: the password list saved by bcc-backup. False = not in this backup (made before December 2026)."""
    saved = f"{STAGE}/root/.bcc-backup/samba-users"
    return os.path.exists(saved) and works("pdbedit", "-i", f"smbpasswd:{saved}")


def night_mode(v):
    """Switching off at night only works if the computer wakes up by itself: on another computer nobody knows that yet."""
    path = f"{STAGE}/etc/bcc/power-schedule.json"
    try:
        conf = json.loads(read(path))
        on = [r for r in conf.get("rules", [conf]) if r.get("enabled")]
    except (ValueError, TypeError, AttributeError):
        on = []
    if not on:
        return "off"
    board = sh("sh", "-c", "cd /sys/class/dmi/id && cat product_uuid sys_vendor product_name board_name 2>/dev/null | sha256sum | cut -c1-12",
               check=False).strip()              # as in bcc-backup
    if v["board"] and v["board"] == board and os.path.exists("/sys/class/rtc/rtc0/wakealarm"):
        return "on"
    for r in on:
        r["enabled"] = False
    rewrite(path, json.dumps(conf))
    return "paused"


def newer_release():
    """The old server had newer software than this stick: install.sh should take that one, not go back."""
    def made(top):                               # deploy/release: git writes the time of the commit into it while exporting
        m = re.match(r"\d+", read(f"{top}/deploy/release"))
        return int(m[0]) if m else 0
    ours = made(os.path.dirname(os.path.dirname(HERE)))
    return at("/opt/bcc/src") if ours and made(f"{STAGE}/opt/bcc/src") > ours else None


def new_net():
    """Address and home network of this server, found like in install.sh."""
    text = sh("bash", "-c", '. "$1"; bcc_net_detect && printf "BCC_IP=%s\nBCC_LAN=%s\n" "$BCC_IP" "$BCC_LAN"', "-",
              f"{os.path.dirname(HERE)}/net.sh", check=False)
    return dict(re.findall(r"^(BCC_\w+)=(\S+)$", text, re.M))


def old_states(nas, v, release):
    """What was going on in the old computer in the moment of the backup must not start anything here."""
    top = f"{STAGE}/var/lib/bcc"
    if os.path.isdir(top):
        for name in ("encrypt-nas.step", "encrypt-nas.dev", "encrypt-nas.fstab", "autoreboot.pending", "health.state", "nas-heal",
                     "power-schedule-state.json", "borg-base"):
            remove(f"{top}/{name}")
        mine = at("/var/lib/bcc/encrypt-nas.json")
        if nas == "new":                         # the state of the new disk counts, not the one of the old disk
            remove(f"{top}/encrypt-nas.json")
            if os.path.exists(mine):
                shutil.copy2(mine, f"{top}/encrypt-nas.json")
        try:
            state = json.loads(read(f"{top}/backup.json"))
        except ValueError:
            state = {}
        state.update(last_run=int(v["ts"]), last_ok=int(v["ts"]), result="ok", message="Aus diesem Backup wurde der Server wiederhergestellt.")
        write(f"{top}/backup.json", json.dumps(state))
    requests = f"{STAGE}/var/lib/bcc-deploy/requests"                            # releases waiting for approval, tests …
    for path in [f"{requests}/{n}" for n in os.listdir(requests)] if os.path.isdir(requests) else []:
        with contextlib.suppress(ValueError):
            r = json.loads(read(path))
            if r.get("status") in ("waiting", "queued", "running"):
                r.update(status="cancelled", finished=int(time.time()), result="Der Server wurde aus dem Backup wiederhergestellt")
                rewrite(path, json.dumps(r, ensure_ascii=False, indent=1))
    state = f"{STAGE}/var/lib/bcc-deploy/state.json"
    if os.path.exists(state) and not release:    # the server gets the software of the stick, not the one noted there
        with contextlib.suppress(ValueError):
            rewrite(state, json.dumps({k: x for k, x in json.loads(read(state)).items() if k != "server_sha"}, indent=1))


def settings(key, r):
    """Keys, passwords and switches in /etc/bcc, the SSH keys and the name of the server. The rest of the old /etc belongs
    to the old computer (disks, network card, USB list) and is made new by install.sh."""
    saved = f"{STAGE}/etc/bcc"
    if os.path.isdir(saved):
        if not os.path.exists(f"{saved}/features"):                              # no list = everything on
            remove(at("/etc/bcc/features"))
        for name in os.listdir(saved):           # the network is another one, the keys of the data disk: open_old_disk
            if name not in ("net.conf", "borg-passphrase", "nas.key", "nas-recovery"):
                take(f"/etc/bcc/{name}")
    write(at("/etc/bcc/borg-passphrase"), key + "\n", 0o600)
    # the same SSH identity as before (no warning at the PCs), and the keys that may sign in
    for name in os.listdir(f"{STAGE}/etc/ssh") if os.path.isdir(f"{STAGE}/etc/ssh") else []:
        if name.startswith("ssh_host_"):
            take(f"/etc/ssh/{name}")
    login_keys()
    keys = f"{STAGE}/srv/git/.ssh/authorized_keys"
    if os.path.exists(keys) and r["lan"]:
        rewrite(keys, read(keys).replace(f'from="{r["old_lan"]}"', f'from="{r["lan"]}"'))
    if re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9.-]{0,62}", r["name"]) and r["name"] != read(at("/etc/hostname")).strip():
        write(at("/etc/hostname"), r["name"] + "\n")
        write(at("/etc/hosts"), "\n".join([*(x for x in read(at("/etc/hosts")).splitlines() if not x.startswith("127.0.1.1")),
                                           f"127.0.1.1 {r['name']}"]) + "\n")
        sh("hostname", r["name"], check=False)
    sh("systemctl", "try-restart", "ssh", check=False)


def login_keys():
    """SSH keys of the login user: added to those that are there."""
    user = entries(at("/etc/passwd")).get("bccsysusr")
    saved = read(f"{STAGE}/home/bccsysusr/.ssh/authorized_keys").splitlines()
    if user and saved:
        folder = at(f"{user[5]}/.ssh")
        path = f"{folder}/authorized_keys"
        os.makedirs(folder, mode=0o700, exist_ok=True)
        write(path, "\n".join(dict.fromkeys(x for x in read(path).splitlines() + saved if x.strip())) + "\n", 0o600)
        for p in (folder, path):
            os.chown(p, int(user[2]), int(user[3]))


def family_folders():
    """The family folder shows up in every person's own folder (bind mounts, see helper/bcc-priv)."""
    nas = entries(at("/etc/passwd")).get("nas")
    for f in table(f"{STAGE}/etc/fstab"):
        if len(f) < 4 or "bind" not in f[3].split(",") or not (f[0].startswith("/srv/nas/") and f[1].startswith("/srv/nas/")):
            continue
        for path in (at(f[0]), at(f[1])):
            if not os.path.isdir(path):
                os.makedirs(path)
                os.chown(path, int(nas[2]), int(nas[3]))
                os.chmod(path, 0o2770)
        put_line(at("/etc/fstab"), 1, f[1], " ".join(f))
        if not os.path.ismount(at(f[1])):
            switch_on(at(f[1]))


def leftovers():
    """What was saved but has no place on the new server stays readable for root: old /etc, /root, own scripts."""
    for path in ("etc/shadow", "etc/shadow-", "etc/gshadow", "etc/gshadow-", "root/.bcc-backup", f"root/{os.path.basename(OLD)}", "home",
                 "srv/stacks", "var/lib/bcc-deploy", "opt"):
        remove(f"{STAGE}/{path}")
    for d in os.listdir(STAGE):
        if any(files for _, _, files in os.walk(f"{STAGE}/{d}")):
            os.makedirs(OLD, mode=0o700, exist_ok=True)
            move(f"{STAGE}/{d}", f"{OLD}/{d}")


def backup_disk_stays(node):
    """The new server goes on with the same archive: the disk gets its place at /srv/backup for good."""
    if os.path.ismount(BACKUP):
        return
    if node["fstype"] not in ("ext3", "ext4", "xfs", "btrfs"):
        return info("Für die nächsten Backups braucht der Server noch eine eigene Backup-Platte.")
    put_line(at("/etc/fstab"), 1, "/srv/backup", f"UUID={node['uuid']} /srv/backup {node['fstype']} defaults,noatime,nofail 0 2")
    if node["type"] == "lvm":
        sh("lvchange", "-ay", node["name"], check=False)
        sh("udevadm", "settle", check=False)
    os.makedirs(BACKUP, exist_ok=True)
    switch_on(BACKUP)


def tell(job):
    """What the person has to know, most important first."""
    r = job["result"]
    info(f"Alles ist wieder auf dem Stand vom {nice_time(job['state'])}. Was danach dazukam oder geändert wurde, fehlt "
         "(zum Beispiel neue Termine oder Passwörter).")
    if r["address"] and r["address"] != r["old_address"]:
        info(f"Der Server hat jetzt die Adresse {r['address']}, vorher war es {r['old_address']}. Am einfachsten gibst du ihm im Router wieder die "
             "alte Adresse. Dann musst du an den Handys und PCs nichts umstellen.")
    if r["unknown"]:
        info(f"{count(r['unknown'], 'Datei', 'Dateien')} ({nice_size(r['unknown_bytes'])}) auf der alten Platte kamen erst danach dazu. "
             "Ihre Schlüssel gab es nur auf dem alten Server, darum kann sie niemand mehr öffnen. Fotos, die noch auf den Handys sind, laden die "
             f"Apps von selbst noch einmal hoch. Die alten Reste löscht der Server nach {ASIDE_DAYS} Tagen.")
    broken = len(set(job["broken"])) + r["missing"]
    if broken:
        info(f"{count(broken, 'Datei war', 'Dateien waren')} schon im Backup beschädigt. Welche das sind, steht in /var/log/bcc-setup.log. "
             "Tausch die Backup-Platte bald aus.")
        log("damaged in the backup: " + ", ".join(job["broken"]))
    if not r["network_drive"] and "samba=off" not in read(at("/etc/bcc/features")).replace(" ", ""):
        info("Netzlaufwerk: Die Passwörter dafür waren noch nicht in diesem Backup. Setz in der Verwaltung unter „Personen“ für jede Person die PIN einmal neu.")
    if r["night_mode"] == "paused":
        info("Der Nachtmodus ist erst einmal aus. Probier in der Verwaltung aus, ob dieser Computer von selbst wieder angeht, und schalte ihn dann ein.")


# ---------------------------------------------------------------- start
def main():
    global OUT
    p = argparse.ArgumentParser(prog="restore.sh", description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = p.add_subparsers(dest="do", required=True)
    sub.add_parser("find")
    a = sub.add_parser("check")
    a.add_argument("--source", required=True)
    a = sub.add_parser("run")
    a.add_argument("--source", required=True)
    a.add_argument("--version", required=True)
    a.add_argument("--nas", required=True, choices=("new", "keep"))
    o = p.parse_args()
    if os.geteuid() != 0:
        sys.exit("restore.sh: bitte als root starten (sudo)")
    if o.do != "run":
        OUT = sys.stderr
    os.umask(0o022)
    signal.signal(signal.SIGTERM, lambda *_: sys.exit(1))        # put the backup disk away properly
    for d in (RUN, WORK):
        os.makedirs(d, mode=0o700, exist_ok=True)
    lock = open(at("/run/bcc-restore.lock"), "w")
    fcntl.flock(lock, fcntl.LOCK_EX)             # never two at the same time (they share the mounts)
    try:
        if o.do == "run":
            run(o.source, o.version, o.nas)
        else:
            print(json.dumps(find() if o.do == "find" else check(o.source), ensure_ascii=False))
        return 0
    except Exception as e:  # noqa: BLE001
        text = str(e)
        if not isinstance(e, Stop):
            import traceback   # noqa: PLC0415
            log(traceback.format_exc())
            text = "Das hat nicht geklappt. Starte den Vorgang bitte noch einmal. Was genau los war, steht in /var/log/bcc-setup.log."
        if o.do == "run":
            say(f"ERROR {text}")
            return 1
        print(json.dumps({"ok": False, "error": text} if o.do == "check" else [], ensure_ascii=False))
        return 0


if __name__ == "__main__":
    sys.exit(main())
