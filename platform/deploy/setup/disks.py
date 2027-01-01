"""Which disks are there, what is on them, which one is good for what - and is this really still the same disk?

A disk is only ever named by /dev/disk/by-id/... plus serial number and size; "sda" may be another disk after the next start.
guard() checks that again right before anything is erased:   python3 -I disks.py guard <by-id path> <serial> <bytes>
"""
import json
import os
import re
import shutil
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
        return f"{int(t) if t == int(t) else t} TB"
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
    return model or "Disk without a name"


def _kind(d: dict) -> tuple[str, str]:
    """-> (ssd | hdd | usb | stick | card, word for people)"""
    tran, name = d.get("tran") or "", d["kname"]
    if tran == "usb":
        return ("stick", "USB stick") if d.get("rm") and d["size"] < 200 * GB else ("usb", "USB disk")
    if name.startswith("mmcblk"):
        return ("card", "Memory card") if d.get("rm") else ("ssd", "Built-in storage")
    return ("hdd", "Hard disk") if d.get("rota") else ("ssd", "SSD")


def _names(nodes: list[dict]) -> str:
    """The name a person gave the disk helps most to recognise it."""
    names = [x for x in dict.fromkeys(" ".join((n.get("label") or "").split()) for n in nodes) if x and x.isprintable() and len(x) <= 32]
    return f" (“{'”, “'.join(names[:2])}”)" if names else ""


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
    member = any((n.get("fstype") or "") == "linux_raid_member" and (n.get("label") or "").split(":")[-1] == "bcc-nas" for n in nodes)
    # what "bcc-system" looks like is decided by stick/to-disk.sh (name of the partition or of its file system)
    system = any(x.startswith("bcc-") and "nas" not in x and "backup" not in x for x in labels) and len(parts) > 1
    out = {"what": "unknown", "text": "unknown content", "keep": False, "locked": False}
    if any(v.startswith("backup-vg") for v in vg):
        out.update(what="bcc-backup", text="Backup of a BCC server")
    elif system:
        out.update(what="bcc-system", text="BCC server (system and files)" if data or plain or member else "BCC server (system)")
    elif data or plain or member:
        out.update(what="bcc-data", text="Files of a BCC server" + (" (RAID)" if member else ""), keep=True, locked=bool(data or member))
    elif "iso9660" in fs:
        out.update(what="stick", text="Installation stick")
    elif fs & {"linux_raid_member", "zfs_member", "ddf_raid_member", "isw_raid_member"}:
        out.update(what="raid", text="Part of a group of disks (RAID)")
    elif {"bitlocker"} & fs or any("microsoft reserved" in k or "windows recovery" in k for k in kinds):
        out.update(what="windows", text="Windows")
    elif {"apfs", "hfsplus"} & fs:
        out.update(what="mac", text="Mac")
    elif {"ext2", "ext3", "ext4", "btrfs", "xfs", "f2fs", "swap", "lvm2_member", "crypto_luks"} & fs:
        system = {"swap", "lvm2_member", "crypto_luks"} & fs or len(parts) > 1
        out.update(what="linux" if system else "files", text="Linux" if system else "Files" + _names(nodes))
    elif {"ntfs", "exfat", "vfat"} & fs:
        out.update(what="files", text="Files" + _names(nodes))
    elif not fs and not parts:
        out.update(what="empty", text="empty")
    if len(parts) > 1 and out["what"] not in ("empty", "files", "bcc-data", "bcc-backup"):
        out["text"] += f", {len(parts)} partitions"
    return out


def build(tree: list[dict], vgs: dict[str, str], links: dict[str, list[str]], real, old_bios: bool = False,
          arrays: dict[str, dict] | None = None) -> list[dict]:
    """The list for the page. links: kname -> its by-id names (udev), real: by-id name -> kname it points to right now.
    old_bios = started without UEFI: such a computer finds its system on SATA and USB disks, but not on NVMe (then the copied system would never start).
    arrays: device -> {"id", "level", "disks"} of the RAID it is a part of."""
    out, arrays = [], arrays or {}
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
            role, why = "stick", "This is the installation stick."
        elif any(m in ("/", "/boot", "/usr", "/var", "/boot/efi") for m in mounts):
            role, why = "system", "The system is running from it."
        elif "/srv/nas" in mounts:
            role, why = "data", "The files of your server are on it."
        elif "/srv/backup" in mounts:
            role, why = "backup", "This is the backup disk of your server."
        elif mounts:
            role, why = "used", "In use at the moment."
        elif d.get("ro"):
            role, why = "used", "Write-protected."
        elif not good:
            role, why = "used", ("Two disks report the same name. Please unplug one of them." if links.get(d["kname"])
                                 else "Has no unique name, so it cannot be recognised for sure.")
        elif kind in ("stick", "card"):
            role, why = "used", f"{word}: does not last long enough for a server."
        out.append({"id": good[0] if good else "", "dev": d["kname"], "model": _name(d), "serial": (d.get("serial") or "").strip(),
                    "size": int(d["size"]), "size_text": size_text(int(d["size"])), "kind": kind, "kind_text": word,
                    "content": content, "role": role, "why": why, "raid": next((arrays[n["path"]] for n in _nodes(d) if n["path"] in arrays), None), "starts": not (old_bios and d["kname"].startswith("nvme"))})
    return sorted(out, key=lambda x: (-x["size"], x["dev"]))


def _json(*cmd: str) -> dict:
    p = subprocess.run(cmd, capture_output=True, text=True, timeout=60)
    try:
        return json.loads(p.stdout)
    except ValueError:
        return {}


def _array(path: str) -> dict:
    p = subprocess.run(["mdadm", "--examine", "--export", path], capture_output=True, text=True, timeout=20)
    v = dict(x.split("=", 1) for x in p.stdout.splitlines() if "=" in x)
    return {"id": v.get("MD_UUID", ""), "level": v.get("MD_LEVEL", ""), "disks": int(v.get("MD_DEVICES") or 0)}


def scan() -> list[dict]:
    tree = _json("lsblk", "-J", "-b", "-o", COLUMNS).get("blockdevices", [])
    links = {}
    for d in tree:
        p = subprocess.run(["udevadm", "info", "-q", "property", "-n", f"/dev/{d['kname']}"], capture_output=True, text=True, timeout=20)
        found = re.search(r"^DEVLINKS=(.*)$", p.stdout, re.M)
        links[d["kname"]] = [x for x in (found[1].split() if found else []) if x.startswith(BYID)]
    rows = (_json("pvs", "--reportformat", "json", "-o", "pv_name,vg_name").get("report") or [{}])[0].get("pv", [])
    vgs = {r["pv_name"]: r["vg_name"] for r in rows if r.get("vg_name")}
    members = [n["path"] for d in tree for n in _nodes(d) if n.get("fstype") == "linux_raid_member"] if shutil.which("mdadm") else []
    return build(tree, vgs, links, lambda x: os.path.basename(os.path.realpath(x)), not os.path.isdir("/sys/firmware/efi"), {x: _array(x) for x in members})


# ---------------------------------------------------------------- the suggestion
def free(disks: list[dict]) -> list[dict]:
    """Disks that may be chosen at all, biggest first."""
    return [d for d in disks if not d["role"]]


def _for_system(ds: list[dict]) -> dict | None:
    """The smallest one that is good for the system: inside the case, then SSD."""
    ds = [d for d in ds if d["size"] >= MIN_SYSTEM and d.get("starts", True)]
    inside = [d for d in ds if d["kind"] != "usb"] or ds
    fast = [d for d in inside if d["kind"] == "ssd"] or inside
    return min(fast, key=lambda d: d["size"], default=None)


def equal(ds: list[dict]) -> bool:
    """Good for a RAID together: every disk only counts as much as the smallest one."""
    sizes = [d["size"] for d in ds]
    return min(sizes) >= max(sizes) * 0.98


def raid(disks: list[dict], source: str | None = None, fixed_system: bool = False) -> dict | None:
    """Like suggest(), but disks of the same size hold the files together and one of them may break: two are a mirror (RAID 1), more share the
    safety copy (RAID 5). Their other member is on the system disk if there are only two disks. None = nothing here is good for that."""
    pool = [d for d in free(disks) if d["id"] != source and d["content"]["what"] != "bcc-backup" and not d["content"]["keep"]]
    inside = [d for d in pool if d["kind"] != "usb"]               # a cable that can be pulled out is no place for a RAID
    system = None if fixed_system else _for_system(inside)
    if not system and not fixed_system:
        return None
    rest = [d for d in inside if d is not system]
    groups = [[x for x in rest if x["size"] <= d["size"] and equal([x, d])] for d in rest]
    group = max((g for g in groups if len(g) > 1), key=lambda g: (len(g) - 1) * g[-1]["size"], default=None)
    if group:
        data, more = group[0]["id"], group[1:]
    else:
        more = [d for d in rest if system and equal([d, system])]
        if not more or system["size"] < MIN_BOTH:
            return None
        data = "system"
    used = {data, *(d["id"] for d in more), system["id"] if system else ""}
    room = len(more) * more[-1]["size"]
    left = [d for d in pool if d["id"] not in used and d["size"] * 4 >= room]
    return {"system": system["id"] if system else None, "data": data, "raid": [d["id"] for d in more], "keep": False,
            "backup": source or (left[0]["id"] if left else None)}


def suggest(disks: list[dict], source: str | None = None, fixed_system: bool = False) -> dict:
    """-> {"system": id | None, "data": id | "system" | None, "keep": bool, "backup": id | None}
    source = backup disk a restore reads from: it stays the backup disk. fixed_system = the system is already installed."""
    all_ = free(disks)
    # a backup is never suggested for erasing; files of an earlier server stay where they are
    pool = [d for d in all_ if d["id"] != source and d["content"]["what"] != "bcc-backup"]
    old = next((d for d in pool if d["content"]["keep"]), None)
    others = [d for d in pool if d is not old and not (d["content"]["keep"] and d["raid"] and d["raid"] == old["raid"])]      # a RAID stays together
    if old and (fixed_system or others):
        pool = others
    else:
        old = None
    out = {"system": None, "data": None, "keep": bool(old), "backup": source}

    if fixed_system:
        rest = pool
        out["data"] = old["id"] if old else rest[0]["id"] if rest else "system"
        rest = [d for d in rest if d["id"] != out["data"]]
    elif old:
        s = _for_system(pool)
        out.update(system=s["id"] if s else None, data=old["id"])
        rest = [d for d in pool if d is not s]
    elif len(pool) == 2 and not source:
        a, b = pool
        if _for_system(pool) and (b["size"] * 2 >= a["size"] or _for_system(pool) is a):
            # system + files on one disk, the other one for the backup; a disk on a USB cable is no place for the system
            s = next((d for d in pool if d["kind"] != "usb" and d["size"] >= MIN_BOTH and d.get("starts", True)), a if a.get("starts", True) else _for_system(pool))
            out.update(system=s["id"], data="system")
            rest = [d for d in pool if d is not s and d["size"] * 4 >= s["size"]]
        else:
            s = _for_system(pool)
            out.update(system=s["id"] if s else None, data=a["id"] if s else None)
            rest = []
    elif len(pool) >= 2:
        s = _for_system(pool)
        rest = [d for d in pool if d is not s]
        out.update(system=s["id"] if s else None, data=rest[0]["id"])
        rest = rest[1:]
    else:
        s = _for_system(pool)
        out.update(system=s["id"] if s else None, data="system" if s else None)
        rest = []
    if not source and rest:
        out["backup"] = rest[0]["id"]
    return out


# ---------------------------------------------------------------- before erasing
def guard(disks: list[dict], ident: str, serial: str, size: int) -> dict:
    """The disk with exactly this identity, free to be erased - or Wrong."""
    if not re.fullmatch(re.escape(BYID) + r"[A-Za-z0-9._:@%+=-]{3,200}", ident or ""):
        raise Wrong("The disk has no unique name.")
    hits = [d for d in disks if d["id"] == ident]
    if len(hits) != 1:
        raise Wrong("The chosen disk is gone. Is its cable still plugged in?")
    d = hits[0]
    if d["serial"] != serial or d["size"] != size:
        raise Wrong("This name now belongs to another disk than before. Nothing was erased.")
    if d["role"]:
        raise Wrong(f"{d['model']}: {d['why']} Nothing was erased.")
    twins = [x for x in disks if x is not d and (x["model"], x["serial"], x["size"]) == (d["model"], d["serial"], d["size"])]
    if twins:
        raise Wrong("Two disks look exactly the same and report the same number. Please unplug one of them.")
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
