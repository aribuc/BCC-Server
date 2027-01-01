"""What the person chose: is it possible, what will be erased, and what the steps need to know."""
import re

import disks as dk

PARTS = {"samba": ("samba",), "vaultwarden": ("vaultwarden",), "homeassistant": ("homeassistant",), "night": ("nightmode", "dnsfilter")}
NAME = re.compile(r"^[a-z][a-z0-9-]{1,30}\Z")                       # the rules of server/bcc/auth.py and helper/bcc-priv
TAKEN = {"root", "nas", "admin", "fbadmin", "bccsysusr", "users", "familie", "trash"}
MIN_PIN = 4
SERIOUS = {"bcc-backup", "bcc-data", "bcc-system"}                 # erased only after a second, separate yes
# A new server starts with what every computer manages. Password manager and smart home are chosen on purpose, also later.
FRESH = {"kind": "new", "name": "", "system": None, "data": None, "keep": False, "raid": [], "backup": None,
         "parts": {"samba": True, "vaultwarden": False, "homeassistant": False, "night": True}, "source": None, "version": None, "page": "hello"}


class Bad(Exception):
    """The input can't be used. The text is for the person."""


def clean(raw: dict) -> dict:
    """Takes only known fields of the right kind - everything the page sends comes through here."""
    if not isinstance(raw, dict):
        raise Bad("Invalid input.")
    out = {**FRESH, "parts": dict(FRESH["parts"])}
    for k in ("system", "data", "backup", "source", "version"):
        v = raw.get(k)
        if v is None or v == "":
            continue
        if not isinstance(v, str) or len(v) > 300 or not re.fullmatch(r"[A-Za-z0-9._:@%+=/ -]+", v):
            raise Bad("Invalid input.")
        out[k] = v
    more = raw.get("raid") or []
    if not isinstance(more, list) or len(more) > 15 or not all(isinstance(x, str) and re.fullmatch(r"/dev/disk/by-id/[A-Za-z0-9._:@%+=-]{3,200}", x) for x in more):
        raise Bad("Invalid input.")
    out["raid"] = list(dict.fromkeys(more))
    if raw.get("kind") not in (None, "new", "restore", "change"):
        raise Bad("Invalid input.")
    out["kind"] = raw.get("kind") or "new"
    out["keep"] = raw.get("keep") is True
    out["name"] = str(raw.get("name") or "").strip().lower()[:40]
    out["page"] = str(raw.get("page") or "hello")[:20] if re.fullmatch(r"[a-z]{1,20}", str(raw.get("page") or "hello")) else "hello"
    parts = raw.get("parts") if isinstance(raw.get("parts"), dict) else {}
    out["parts"] = {k: parts.get(k, on) is not False for k, on in FRESH["parts"].items()}
    if out["kind"] == "restore":                                   # not asked there: the choice of the old server is in its backup
        out["parts"] = dict.fromkeys(PARTS, True)
    if out["data"] and out["data"] == out["system"]:
        out["data"] = "system"
    return out


def check_name(name: str) -> str | None:
    if not NAME.match(name):
        return "2 to 31 characters: lower-case letters a to z and digits, starting with a letter. No spaces."
    return f"The server needs the name “{name}” itself. Please choose another one." if name in TAKEN else None


def check_secret(what: str, text) -> str | None:
    if not isinstance(text, str) or not text.isprintable() or len(text) > 200:
        return "These characters do not work here."
    if what == "pin" and len(text) < MIN_PIN:
        return f"At least {MIN_PIN} characters."
    return None if text.strip() else "Please fill this in."


def secrets_for(plan: dict, disks: list[dict]) -> list[str]:
    """What must never be written down and is asked again after a restart if the page was closed."""
    if plan["kind"] == "restore":
        return ["backupkey"]
    if plan["kind"] == "change":
        return []
    d = next((d for d in disks if d["id"] == plan["data"]), None)
    return ["pin"] + (["naskey"] if plan["keep"] and d and d["content"]["locked"] else [])


def review(plan: dict, disks: list[dict], mode: str, needed: int = 0, system_ready: bool = False) -> dict:
    """-> {"errors", "erase", "hints", "roles"} for the last page before the start.
    mode: stick | own | change; system_ready = the system is already on its disk (own Debian, or after the restart)."""
    by = {d["id"]: d for d in dk.free(disks)}
    errors, hints, erase = [], [], []
    kind, data, backup = plan["kind"], plan["data"], plan["backup"]
    system = None if system_ready else by.get(plan["system"] or "")

    if kind == "new":
        e = check_name(plan["name"])
        if e:
            errors.append("Name: " + e)
    if not system_ready:
        if not system:
            errors.append("The disk for the system is still missing.")
        elif not system.get("starts", True):
            errors.append(f"This computer cannot start from {system['model']} this way. Choose another disk for the system, or start the stick through the entry with “UEFI”.")
        elif system["size"] < (dk.MIN_BOTH if data == "system" else dk.MIN_SYSTEM):
            errors.append(f"{system['model']} is too small: the system needs at least {'64 GB if your files go there as well' if data == 'system' else '32 GB'}.")
    if kind != "change":
        if not data:
            errors.append("The disk for your photos and files is still missing.")
        elif data != "system" and data not in by:
            errors.append("The disk for your photos and files is gone. Is its cable still plugged in?")
    if backup and backup not in by:
        errors.append("The backup disk is gone. Is its cable still plugged in?")
    if backup and backup in (data, plan["system"]):
        errors.append("The backup needs a disk of its own. Otherwise it is gone as well when that disk breaks.")
    keep = plan["keep"] and data in by and by[data]["content"]["keep"]
    if plan["keep"] and data in by and not by[data]["content"]["keep"]:
        errors.append("There are no files of a BCC server on this disk that could be kept.")
    more = [by.get(x) for x in plan["raid"]]
    if more and kind != "change":
        group = [system if data == "system" else by.get(data or ""), *more]
        if None in more:
            errors.append("A disk of the RAID is gone. Is its cable still plugged in?")
        elif plan["keep"] or (data == "system" and mode != "stick"):
            errors.append("A RAID needs empty disks of its own here. Choose other disks, or turn the RAID off.")
        elif set(plan["raid"]) & {data, plan["system"], backup, plan["source"]}:
            errors.append("Every disk of the RAID can only have this one job.")
        elif group[0] and not dk.equal(group):
            errors.append("The disks of a RAID must be of the same size.")
    elif len(more) > 1 or None in more or (backup and backup in plan["raid"]):
        errors.append("The new disk for the RAID is gone or has another job. Please choose again.")
    if keep and by[data]["raid"]:                                  # one disk of a RAID may be missing, not more
        left = [d for d in disks if d["raid"] == by[data]["raid"] and d["id"] not in (plan["system"] if not system_ready else None, backup)]
        if len(left) < (1 if by[data]["raid"]["level"] == "raid1" else by[data]["raid"]["disks"] - 1):
            errors.append("Your old files are on several disks together (RAID). Too many of them are missing or chosen for something else.")
    if kind == "restore":
        if not plan["source"] or plan["source"] not in by:
            errors.append("The disk with the backup is gone. Is its cable still plugged in?")
        elif backup != plan["source"]:
            errors.append("The disk with the backup stays the backup disk.")
        if not plan["version"]:
            errors.append("Please choose which backup to bring back.")
        room = (system["size"] - dk.MIN_SYSTEM if system else 0) if data == "system" else by[data]["size"] if data in by else 0
        room *= len(more) or 1                                    # a RAID holds as much as all its disks but one
        if needed and room and not keep and room * 0.98 < needed:
            errors.append(f"The backup needs {dk.size_text(needed)}. The chosen disk does not have that much space.")

    target = system if data == "system" else by.get(data or "")
    if kind != "change" and not backup and not errors:
        hints.append("A RAID is not a backup: what somebody deletes or a virus destroys is gone on all its disks at once. You can add a backup disk at any time." if more else
                     "Without a backup disk your photos and files are gone when the disk breaks. You can add a disk at any time.")
    if backup in by and target and backup != plan["source"] and by[backup]["size"] < target["size"] * (len(more) or 1) * 0.9:
        hints.append(f"The backup disk has less space than your files could take. That is fine as long as they are smaller than about {dk.size_text(int(by[backup]['size'] * 0.9))}.")
    if keep and kind == "new":
        hints.append("The files of the family folder stay on the old disk. Everything else on it was encrypted and belongs to the old accounts. "
                     "Only “Restore from a backup” can open it again.")

    for what, d in (("system", system), ("data", None if keep or data == "system" else by.get(data or "")),
                    *(("raid", d) for d in more), ("backup", None if backup == plan["source"] else by.get(backup or ""))):
        if d and (kind != "change" or what in ("backup", "raid")):
            erase.append({"id": d["id"], "role": what, "model": d["model"], "size_text": d["size_text"], "kind_text": d["kind_text"], "text": d["content"]["text"],
                          "empty": d["content"]["what"] == "empty", "serious": d["content"]["what"] in SERIOUS})
    return {"errors": errors, "hints": hints, "erase": erase}


def freeze(plan: dict, disks: list[dict], mode: str, needed: int) -> dict:
    """The confirmed plan as it is stored: every disk with its full identity, checked again before it is erased."""
    by = {d["id"]: d for d in disks}

    def ident(i):
        d = by.get(i or "")
        return {k: d[k] for k in ("id", "serial", "size", "model")} if d else None
    return {"kind": plan["kind"], "mode": mode, "name": plan["name"], "parts": plan["parts"], "system": ident(plan["system"]),
            "data": "system" if plan["data"] == "system" else ident(plan["data"]), "keep": plan["keep"],
            "raid": [ident(x) for x in plan["raid"]], "backup": ident(plan["backup"]), "backup_keep": bool(plan["backup"]) and plan["backup"] == plan["source"],
            "source": plan["source"], "version": plan["version"], "needed": needed}


def environment(plan: dict) -> dict[str, str]:
    """The choices for the step scripts. No secrets in here: those go through stdin."""
    def disk(name, d):
        d = d if isinstance(d, dict) else {}
        return {f"SETUP_{name}_DISK": d.get("id", ""), f"SETUP_{name}_SERIAL": d.get("serial", ""), f"SETUP_{name}_SIZE": str(d.get("size", ""))}
    features = [f"{f}={'on' if plan['parts'][p] else 'off'}" for p, fs in PARTS.items() for f in fs]
    return {"SETUP_MODE": plan["mode"], "SETUP_KIND": plan["kind"], "SETUP_NAME": plan["name"], "SETUP_FEATURES": " ".join(features),
            **disk("SYSTEM", plan["system"]), **disk("DATA", plan["data"]), **disk("BACKUP", plan["backup"]),
            "SETUP_RAID": str(len(plan.get("raid") or [])), **{k: v for i, d in enumerate(plan.get("raid") or [], 1) for k, v in disk(f"RAID{i}", d).items()},
            "SETUP_DATA": "system" if plan["data"] == "system" else "disk" if plan["data"] else "",
            "SETUP_DATA_KEEP": "1" if plan["keep"] else "0", "SETUP_BACKUP_KEEP": "1" if plan["backup_keep"] else "0",
            "SETUP_SOURCE": plan["source"] or "", "SETUP_VERSION": plan["version"] or ""}
