"""Which disks are there, what is on them, which one is good for what - and is this really still the same disk?

A disk is only ever named by /dev/disk/by-id/... plus serial number and size; "sda" may be another disk after the next start.
guard() checks that again right before anything is erased:   python3 -I disks.py guard <by-id path> <serial> <bytes>
"""
import json
import os
import re
import subprocess
import sys

GB = 1_000_000_000                  # like on the box of the disk
SMALLEST = 8 * GB                   # below: card readers, old sticks - not even shown
MIN_SYSTEM = 30 * GB                # sold as "32 GB"
MIN_BOTH = 60 * GB                  # system and files together, sold as "64 GB"
BYID = "/dev/disk/by-id/"
COLUMNS = "NAME,KNAME,PATH,TYPE,SIZE,MODEL,SERIAL,WWN,VENDOR,TRAN,ROTA,RM,RO,FSTYPE,LABEL,PARTLABEL,PARTTYPE,PARTTYPENAME,PTTYPE,MOUNTPOINTS"
LVM_TYPE = "e6d6d379-f507-44c2-a23c-238f2a3df928"
NO_DISK = re.compile(r"^(loop|ram|zram|sr|fd|nbd|dm-|md|mmcblk\d+(boot|rpmb|gp))")


class Wrong(Exception):
    """This must not be erased. The text is for the person."""


def size_text(n: int) -> str:
    if n >= 995 * GB:
        t = round(n / (1000 * GB), 1)
        return f"{int(t) if t == int(t) else str(t).replace('.', ',')} TB"
    return f"{round(n / GB)} GB"


# ---------------------------------------------------------------- what is there
def _nodes(node: dict):
    yield node
    for c in node.get("children") or []:
        yield from _nodes(c)


def _mounts(node: dict) -> list[str]:
    return [m for n in _nodes(node) for m in n.get("mountpoints") or [] if m]


def _name(d: dict) -> str:
    model = " ".join((d.get("model") or "").replace("_", " ").split())
    vendor = " ".join((d.get("vendor") or "").split())
    if vendor and vendor.upper() not in ("ATA", "NVME") and not vendor.startswith("0x") and vendor.lower() not in model.lower():
        model = f"{vendor} {model}".strip()
    return model or "Platte ohne Namen"


def _kind(d: dict) -> tuple[str, str]:
    """-> (ssd | hdd | usb | stick | card, German word)"""
    tran, name = d.get("tran") or "", d["kname"]
    if tran == "usb":
        return ("stick", "USB-Stick") if d.get("rm") and d["size"] < 200 * GB else ("usb", "USB-Platte")
    if name.startswith("mmcblk"):
        return ("card", "Speicherkarte") if d.get("rm") else ("ssd", "eingebauter Speicher")
    return ("hdd", "Festplatte") if d.get("rota") else ("ssd", "SSD")


def _names(nodes: list[dict]) -> str:
    """The name a person gave the disk helps most to recognise it."""
    names = [x for x in dict.fromkeys(" ".join((n.get("label") or "").split()) for n in nodes) if x and x.isprintable() and len(x) <= 32]
    return f" („{'“, „'.join(names[:2])}“)" if names else ""


def _content(d: dict, vgs: dict) -> dict:
    """What a person would say is on it. keep = data of an earlier BCC server that can stay; locked = needs its recovery key."""
    nodes = list(_nodes(d))
    parts = [n for n in nodes if n.get("type") == "part"]
    fs = {(n.get("fstype") or "").lower() for n in nodes} - {""}
    kinds = {(n.get("parttypename") or "").lower() for n in parts}
    labels = {(n.get(k) or "").lower() for n in nodes for k in ("label", "partlabel")} - {""}
    vg = {vgs.get(n["path"]) for n in nodes} - {None}
    data = next((n for n in nodes if (n.get("fstype") or "") == "crypto_LUKS" and (n.get("label") or "") == "bcc-nas"), None)
    plain = any(v.startswith("nas-vg") for v in vg)
    # what "bcc-system" looks like is decided by stick/to-disk.sh (name of the partition or of its file system)
    system = any(x.startswith("bcc-") and "nas" not in x and "backup" not in x for x in labels) and len(parts) > 1
    out = {"what": "unknown", "text": "unbekannter Inhalt", "keep": False, "locked": False}
    if any(v.startswith("backup-vg") for v in vg):
        out.update(what="bcc-backup", text="Backup eines BCC-Servers")
    elif system:
        out.update(what="bcc-system", text="BCC-Server (System und Dateien)" if data or plain else "BCC-Server (System)")
    elif data or plain:
        out.update(what="bcc-data", text="Dateien eines BCC-Servers", keep=True, locked=bool(data))
    elif "iso9660" in fs:
        out.update(what="stick", text="Installations-Stick")
    elif fs & {"linux_raid_member", "zfs_member", "ddf_raid_member", "isw_raid_member"}:
        out.update(what="raid", text="Teil eines Platten-Verbunds (RAID)")
    elif {"bitlocker"} & fs or any("microsoft reserved" in k or "windows recovery" in k for k in kinds):
        out.update(what="windows", text="Windows")
    elif {"apfs", "hfsplus"} & fs:
        out.update(what="mac", text="Mac")
    elif {"ext2", "ext3", "ext4", "btrfs", "xfs", "f2fs", "swap", "lvm2_member", "crypto_luks"} & fs:
        system = {"swap", "lvm2_member", "crypto_luks"} & fs or len(parts) > 1
        out.update(what="linux" if system else "files", text="Linux" if system else "Dateien" + _names(nodes))
    elif {"ntfs", "exfat", "vfat"} & fs:
        out.update(what="files", text="Dateien" + _names(nodes))
    elif not fs and not parts:
        out.update(what="empty", text="leer")
    if len(parts) > 1 and out["what"] not in ("empty", "files", "bcc-data", "bcc-backup"):
        out["text"] += f", {len(parts)} Bereiche"
    return out


def build(tree: list[dict], vgs: dict[str, str], links: dict[str, list[str]], real, old_bios: bool = False) -> list[dict]:
    """The list for the page. links: kname -> its by-id names (udev), real: by-id name -> kname it points to right now.
    old_bios = started without UEFI: such a computer finds its system on SATA and USB disks, but not on NVMe (then the copied system would never start)."""
    out = []
    claimed: dict[str, int] = {}
    for d in tree:
        for link in links.get(d["kname"], []):
            claimed[link] = claimed.get(link, 0) + 1
    order = ("nvme-", "ata-", "mmc-", "virtio-", "usb-", "scsi-", "wwn-")
    for d in tree:
        if d.get("type") != "disk" or NO_DISK.match(d["kname"]) or (d.get("size") or 0) < SMALLEST:
            continue
        kind, word = _kind(d)
        mounts = _mounts(d)
        good = [x for x in links.get(d["kname"], []) if claimed[x] == 1 and real(x) == d["kname"]]
        good = [x for x in good if not x[len(BYID):].startswith(("nvme-eui.", "nvme-nvme.", "dm-", "lvm-", "md-"))] or good
        good.sort(key=lambda x: (next((i for i, p in enumerate(order) if x[len(BYID):].startswith(p)), 99), len(x), x))
        content = _content(d, vgs)
        role = why = None
        if any(m == "/run/live/medium" or m.startswith(("/run/live/", "/lib/live/")) for m in mounts) or content["what"] == "stick":
            role, why = "stick", "Das ist der Installations-Stick."
        elif any(m in ("/", "/boot", "/usr", "/var", "/boot/efi") for m in mounts):
            role, why = "system", "Darauf läuft gerade das System."
        elif "/srv/nas" in mounts:
            role, why = "data", "Darauf liegen die Dateien deines Servers."
        elif "/srv/backup" in mounts:
            role, why = "backup", "Das ist die Backup-Platte deines Servers."
        elif mounts:
            role, why = "used", "Wird gerade benutzt."
        elif d.get("ro"):
            role, why = "used", "Ist schreibgeschützt."
        elif not good:
            role, why = "used", ("Zwei Platten melden sich mit demselben Namen. Zieh bitte eine davon ab." if links.get(d["kname"])
                                 else "Nennt keinen eindeutigen Namen und lässt sich deshalb nicht sicher wiedererkennen.")
        elif kind in ("stick", "card"):
            role, why = "used", f"{word}: für einen Server nicht haltbar genug."
        out.append({"id": good[0] if good else "", "dev": d["kname"], "model": _name(d), "serial": (d.get("serial") or "").strip(),
                    "size": int(d["size"]), "size_text": size_text(int(d["size"])), "kind": kind, "kind_text": word,
                    "content": content, "role": role, "why": why, "starts": not (old_bios and d["kname"].startswith("nvme"))})
    return sorted(out, key=lambda x: (-x["size"], x["dev"]))


def _json(*cmd: str) -> dict:
    p = subprocess.run(cmd, capture_output=True, text=True, timeout=60)
    try:
        return json.loads(p.stdout)
    except ValueError:
        return {}


def scan() -> list[dict]:
    tree = _json("lsblk", "-J", "-b", "-o", COLUMNS).get("blockdevices", [])
    links = {}
    for d in tree:
        p = subprocess.run(["udevadm", "info", "-q", "property", "-n", f"/dev/{d['kname']}"], capture_output=True, text=True, timeout=20)
        found = re.search(r"^DEVLINKS=(.*)$", p.stdout, re.M)
        links[d["kname"]] = [x for x in (found[1].split() if found else []) if x.startswith(BYID)]
    rows = (_json("pvs", "--reportformat", "json", "-o", "pv_name,vg_name").get("report") or [{}])[0].get("pv", [])
    vgs = {r["pv_name"]: r["vg_name"] for r in rows if r.get("vg_name")}
    return build(tree, vgs, links, lambda x: os.path.basename(os.path.realpath(x)), not os.path.isdir("/sys/firmware/efi"))


# ---------------------------------------------------------------- the suggestion
def free(disks: list[dict]) -> list[dict]:
    """Disks that may be chosen at all, biggest first."""
    return [d for d in disks if not d["role"]]


def suggest(disks: list[dict], source: str | None = None, fixed_system: bool = False) -> dict:
    """-> {"system": id | None, "data": id | "system" | None, "keep": bool, "backup": id | None}
    source = backup disk a restore reads from: it stays the backup disk. fixed_system = the system is already installed."""
    all_ = free(disks)
    # a backup is never suggested for erasing; files of an earlier server stay where they are
    pool = [d for d in all_ if d["id"] != source and d["content"]["what"] != "bcc-backup"]
    old = next((d for d in pool if d["content"]["keep"]), None)
    if old and (fixed_system or len(pool) > 1):
        pool = [d for d in pool if d is not old]
    else:
        old = None
    out = {"system": None, "data": None, "keep": bool(old), "backup": source}

    def small(ds):          # the smallest one that is good for the system: inside the case, then SSD
        ds = [d for d in ds if d["size"] >= MIN_SYSTEM and d.get("starts", True)]
        inside = [d for d in ds if d["kind"] != "usb"] or ds
        fast = [d for d in inside if d["kind"] == "ssd"] or inside
        return min(fast, key=lambda d: d["size"], default=None)

    if fixed_system:
        rest = pool
        out["data"] = old["id"] if old else rest[0]["id"] if rest else "system"
        rest = [d for d in rest if d["id"] != out["data"]]
    elif old:
        s = small(pool)
        out.update(system=s["id"] if s else None, data=old["id"])
        rest = [d for d in pool if d is not s]
    elif len(pool) == 2 and not source:
        a, b = pool
        if small(pool) and (b["size"] * 2 >= a["size"] or small(pool) is a):
            # system + files on one disk, the other one for the backup; a disk on a USB cable is no place for the system
            s = next((d for d in pool if d["kind"] != "usb" and d["size"] >= MIN_BOTH and d.get("starts", True)), a if a.get("starts", True) else small(pool))
            out.update(system=s["id"], data="system")
            rest = [d for d in pool if d is not s and d["size"] * 4 >= s["size"]]
        else:
            s = small(pool)
            out.update(system=s["id"] if s else None, data=a["id"] if s else None)
            rest = []
    elif len(pool) >= 2:
        s = small(pool)
        rest = [d for d in pool if d is not s]
        out.update(system=s["id"] if s else None, data=rest[0]["id"])
        rest = rest[1:]
    else:
        s = small(pool)
        out.update(system=s["id"] if s else None, data="system" if s else None)
        rest = []
    if not source and rest:
        out["backup"] = rest[0]["id"]
    return out


# ---------------------------------------------------------------- before erasing
def guard(disks: list[dict], ident: str, serial: str, size: int) -> dict:
    """The disk with exactly this identity, free to be erased - or Wrong."""
    if not re.fullmatch(re.escape(BYID) + r"[A-Za-z0-9._:@%+=-]{3,200}", ident or ""):
        raise Wrong("Die Platte ist nicht eindeutig benannt.")
    hits = [d for d in disks if d["id"] == ident]
    if len(hits) != 1:
        raise Wrong("Die ausgewählte Platte ist nicht mehr da. Steckt das Kabel noch?")
    d = hits[0]
    if d["serial"] != serial or d["size"] != size:
        raise Wrong("Unter diesem Namen steckt jetzt eine andere Platte als vorhin. Es wurde nichts gelöscht.")
    if d["role"]:
        raise Wrong(f"{d['model']}: {d['why']} Es wurde nichts gelöscht.")
    twins = [x for x in disks if x is not d and (x["model"], x["serial"], x["size"]) == (d["model"], d["serial"], d["size"])]
    if twins:
        raise Wrong("Zwei Platten sehen genau gleich aus und nennen dieselbe Nummer. Zieh bitte eine davon ab.")
    return d


def main(argv: list[str]) -> int:
    if len(argv) == 4 and argv[0] == "guard" and argv[3].isdigit():
        try:
            d = guard(scan(), argv[1], argv[2], int(argv[3]))
        except Wrong as e:
            print(e, file=sys.stderr)
            return 1
        print(f"/dev/{d['dev']}")
        return 0
    if argv == ["list"]:
        print(json.dumps(scan(), ensure_ascii=False, indent=1))
        return 0
    print(__doc__, file=sys.stderr)
    return 2


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
