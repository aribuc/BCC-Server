"""What the person chose: is it possible, what will be erased, and what the steps need to know."""
import re

import disks as dk

PARTS = {"samba": ("samba",), "vaultwarden": ("vaultwarden",), "homeassistant": ("homeassistant",), "night": ("nightmode", "dnsfilter")}
NAME = re.compile(r"^[a-z][a-z0-9-]{1,30}\Z")                       # the rules of server/bcc/auth.py and helper/bcc-priv
TAKEN = {"root", "nas", "admin", "fbadmin", "bccsysusr", "users", "familie", "trash"}
MIN_PIN = 4
SERIOUS = {"bcc-backup", "bcc-data", "bcc-system"}                 # erased only after a second, separate yes
# A new server starts with what every computer manages. Password manager and smart home are chosen on purpose, also later.
FRESH = {"kind": "new", "name": "", "system": None, "data": None, "keep": False, "backup": None,
         "parts": {"samba": True, "vaultwarden": False, "homeassistant": False, "night": True}, "source": None, "version": None, "page": "hello"}


class Bad(Exception):
    """The input can't be used. The text is for the person."""


def clean(raw: dict) -> dict:
    """Takes only known fields of the right kind - everything the page sends comes through here."""
    if not isinstance(raw, dict):
        raise Bad("Ungültige Eingabe.")
    out = {**FRESH, "parts": dict(FRESH["parts"])}
    for k in ("system", "data", "backup", "source", "version"):
        v = raw.get(k)
        if v is None or v == "":
            continue
        if not isinstance(v, str) or len(v) > 300 or not re.fullmatch(r"[A-Za-z0-9._:@%+=/ -]+", v):
            raise Bad("Ungültige Eingabe.")
        out[k] = v
    if raw.get("kind") not in (None, "new", "restore", "change"):
        raise Bad("Ungültige Eingabe.")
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
        return "2 bis 31 Zeichen: Kleinbuchstaben und Ziffern, am Anfang ein Buchstabe. Keine Umlaute, keine Leerzeichen."
    return f"Den Namen „{name}“ braucht der Server selbst. Nimm bitte einen anderen." if name in TAKEN else None


def check_secret(what: str, text) -> str | None:
    if not isinstance(text, str) or not text.isprintable() or len(text) > 200:
        return "Diese Zeichen gehen hier nicht."
    if what == "pin" and len(text) < MIN_PIN:
        return f"Mindestens {MIN_PIN} Zeichen."
    return None if text.strip() else "Bitte ausfüllen."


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
            errors.append("Es fehlt noch die Platte für das System.")
        elif not system.get("starts", True):
            errors.append(f"Von {system['model']} kann dieser Computer so nicht starten. Nimm eine andere Platte für das System, oder starte den Stick über den Eintrag mit „UEFI“.")
        elif system["size"] < (dk.MIN_BOTH if data == "system" else dk.MIN_SYSTEM):
            errors.append(f"{system['model']} ist zu klein: Das System braucht mindestens {'64 GB, wenn deine Dateien mit darauf sollen' if data == 'system' else '32 GB'}.")
    if kind != "change":
        if not data:
            errors.append("Es fehlt noch die Platte für deine Fotos und Dateien.")
        elif data != "system" and data not in by:
            errors.append("Die Platte für deine Fotos und Dateien ist nicht mehr da. Steckt das Kabel noch?")
    if backup and backup not in by:
        errors.append("Die Backup-Platte ist nicht mehr da. Steckt das Kabel noch?")
    if backup and backup in (data, plan["system"]):
        errors.append("Das Backup braucht eine eigene Platte. Sonst wäre es mit weg, wenn die Platte kaputtgeht.")
    keep = plan["keep"] and data in by and by[data]["content"]["keep"]
    if plan["keep"] and data in by and not by[data]["content"]["keep"]:
        errors.append("Auf dieser Platte liegen keine Dateien eines BCC-Servers, die man behalten könnte.")
    if kind == "restore":
        if not plan["source"] or plan["source"] not in by:
            errors.append("Die Platte mit dem Backup ist nicht mehr da. Steckt das Kabel noch?")
        elif backup != plan["source"]:
            errors.append("Die Platte mit dem Backup bleibt die Backup-Platte.")
        if not plan["version"]:
            errors.append("Es fehlt noch der Stand, der zurückgeholt werden soll.")
        room = (system["size"] - dk.MIN_SYSTEM if system else 0) if data == "system" else by[data]["size"] if data in by else 0
        if needed and room and not keep and room * 0.98 < needed:
            errors.append(f"Das Backup braucht {dk.size_text(needed)}. So viel Platz ist auf der ausgewählten Platte nicht.")

    target = system if data == "system" else by.get(data or "")
    if kind != "change" and not backup and not errors:
        hints.append("Ohne Backup-Platte: Geht die Platte einmal kaputt, sind deine Fotos und Dateien weg. Du kannst später jederzeit eine Platte dazustecken.")
    if backup in by and target and backup != plan["source"] and by[backup]["size"] < target["size"] * 0.9:
        hints.append(f"Die Backup-Platte ist kleiner als die Platte für deine Dateien. Das reicht, solange weniger als etwa {dk.size_text(int(by[backup]['size'] * 0.9))} darauf liegen.")
    if keep and kind == "new":
        hints.append("Von der alten Platte bleiben die Dateien aus dem Familienordner. Alles andere darauf war verschlüsselt und gehört zu den alten Konten. "
                     "Es lässt sich nur mit „Aus Backup wiederherstellen“ wieder öffnen.")

    for what, d in (("system", system), ("data", None if keep or data == "system" else by.get(data or "")),
                    ("backup", None if backup == plan["source"] else by.get(backup or ""))):
        if d and (kind != "change" or what == "backup"):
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
            "backup": ident(plan["backup"]), "backup_keep": bool(plan["backup"]) and plan["backup"] == plan["source"],
            "source": plan["source"], "version": plan["version"], "needed": needed}


def environment(plan: dict) -> dict[str, str]:
    """The choices for the step scripts. No secrets in here: those go through stdin."""
    def disk(name, d):
        d = d if isinstance(d, dict) else {}
        return {f"SETUP_{name}_DISK": d.get("id", ""), f"SETUP_{name}_SERIAL": d.get("serial", ""), f"SETUP_{name}_SIZE": str(d.get("size", ""))}
    features = [f"{f}={'on' if plan['parts'][p] else 'off'}" for p, fs in PARTS.items() for f in fs]
    return {"SETUP_MODE": plan["mode"], "SETUP_KIND": plan["kind"], "SETUP_NAME": plan["name"], "SETUP_FEATURES": " ".join(features),
            **disk("SYSTEM", plan["system"]), **disk("DATA", plan["data"]), **disk("BACKUP", plan["backup"]),
            "SETUP_DATA": "system" if plan["data"] == "system" else "disk" if plan["data"] else "",
            "SETUP_DATA_KEEP": "1" if plan["keep"] else "0", "SETUP_BACKUP_KEEP": "1" if plan["backup_keep"] else "0",
            "SETUP_SOURCE": plan["source"] or "", "SETUP_VERSION": plan["version"] or ""}
