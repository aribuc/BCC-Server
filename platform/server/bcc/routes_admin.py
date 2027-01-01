"""API for the Verwaltung (admin app): /api/admin/*"""
import hashlib
import os
import re
import ssl
import time

from fastapi import APIRouter, BackgroundTasks, HTTPException, Request, Response
from pydantic import BaseModel

from . import auth, config, db, netconf, priv, quota, routes_calendar, routes_store, system, vault

router = APIRouter(prefix="/api/admin", tags=["admin"])
ADMIN = auth.session_for("admin")


class LoginIn(BaseModel):
    name: str = "admin"
    password: str


class NewUserIn(BaseModel):
    name: str
    pin: str
    srp: dict | None = None   # verifier computed in the admin's browser (login without sending the PIN)
    kind: str = "person"   # 'person' | 'device' (family device: network drive + own folder in Familie)


SHARE_PREFIX = "\\\\" + netconf.IP + "\\"   # Windows address of a family device's own share


def device_folder(name: str) -> str:
    """Same rule as bcc-priv: familien-laptop -> Familien-Laptop"""
    return "-".join(p.capitalize() for p in name.split("-"))


class PinIn(BaseModel):
    pin: str
    srp: dict | None = None


class AdminPwIn(BaseModel):
    current: str
    new: str
    srp: dict | None = None


class DeleteIn(BaseModel):
    confirm: str


@router.post("/login")
def login(body: LoginIn, request: Request, response: Response):
    return auth.login(request, response, "admin", body.name, body.password)


@router.post("/logout")
def logout(response: Response, s: auth.Session = ADMIN):
    auth.end_session(s.token)
    auth.clear_cookie(response, "admin")
    return {"ok": True}


@router.get("/me")
def me(s: auth.Session = ADMIN):
    return {"user": s.user, "idle_timeout": config.ADMIN_IDLE}


# ---------------------------------------------------------------- status
@router.get("/status")
def status(s: auth.Session = ADMIN):
    out = system.overview()
    try:
        q = quota.overview()
        out["storage"] = q
        try:
            import json as _json
            with open(os.path.join(os.path.dirname(config.DB_PATH), "container-updates.json")) as f:
                out["container_updates"] = _json.load(f)
        except (OSError, ValueError):
            out["container_updates"] = None
        out["problems"] = out["problems"] + [
            f"Speicher: {'der Familienordner' if n == quota.FAMILY else n} hat seinen Anteil am NAS überschritten" for n in q["over"]]
    except Exception:  # noqa: BLE001 – NAS disk missing: status page must still work
        out["storage"] = None
    return out


APP_LABEL = {"admin": "Verwaltung", "nas": "NAS (Website / App)", "pcsync": "PC-Sync", "dev": "PC-Sync (Familien-Gerät)", "photos": "Foto-App", "alerts": "Server-Nachrichten (App)", "calendar": "Kalender-App", "browser": "Browser-Erweiterung"}


def _agent_label(ua: str) -> str:
    """Short, readable name of the browser/app/program."""
    ua = ua or ""
    if ua.startswith("BCC-Sync"):
        return "BCC-Sync " + (ua.split("(", 1)[1].rstrip(")") if "(" in ua else "")
    if ua.startswith("BCC-App") or "BCCApp" in ua:
        return "BCC-App " + (ua.split("(", 1)[1].split(")")[0] if "(" in ua else "")
    os_ = next((n for k, n in (("Windows", "Windows"), ("Android", "Android"), ("iPhone", "iPhone"), ("iPad", "iPad"),
                               ("Mac OS", "Mac"), ("Linux", "Linux")) if k in ua), "")
    br = next((n for k, n in (("Edg/", "Edge"), ("Firefox/", "Firefox"), ("Chrome/", "Chrome"), ("Safari/", "Safari"),
                              ("okhttp", "BCC-App")) if k in ua), "")
    return " · ".join(x for x in (br, os_) if x) or (ua[:40] or "unbekannt")


@router.get("/sessions")
def sessions(request: Request, s: auth.Session = ADMIN):
    """Logged-in devices (website, app, PC sync) + network drive connections. rings: calendar reminders go there (until the session ends)."""
    now = int(time.time())
    me = auth._th(s.token)
    rows = db.conn().execute(f"SELECT token_hash, user, app, created_at, last_seen, ip, agent, {db.RINGS} AS rings FROM sessions ORDER BY last_seen DESC").fetchall()
    out = [{"id": r["token_hash"], "user": r["user"], "app": r["app"], "app_label": APP_LABEL.get(r["app"], r["app"]),
            "created_at": r["created_at"], "last_seen": r["last_seen"], "ip": r["ip"], "agent": _agent_label(r["agent"]),
            "current": r["token_hash"] == me, "active": now - r["last_seen"] < 600, "rings": bool(r["rings"])} for r in rows]
    try:
        smb = priv.run_json("smb-status") or {}
    except priv.PrivError:       # the network drive does not answer: the list of sign-ins is needed all the same
        smb = {}
    return {"sessions": out, "smb": smb.get("sessions", []) if isinstance(smb, dict) else []}


@router.post("/sessions/{sid}/end")
def end_session(sid: str, request: Request, s: auth.Session = ADMIN):
    if not re.fullmatch(r"[0-9a-f]{64}", sid):
        raise HTTPException(400, "Ungültige Sitzung.")
    row = db.conn().execute("SELECT user, app FROM sessions WHERE token_hash = ?", (sid,)).fetchone()
    if row is None:
        raise HTTPException(404, "Diese Anmeldung gibt es nicht mehr.")
    db.conn().execute("DELETE FROM sessions WHERE token_hash = ?", (sid,))
    db.log_event("admin_action", s.user, auth.client_ip(request), f"Abgemeldet: {row['user']} ({APP_LABEL.get(row['app'], row['app'])})")
    return {"ok": True}


@router.post("/sessions/user/{name}/end")
def end_user(name: str, request: Request, s: auth.Session = ADMIN):
    if name == s.user:
        raise HTTPException(400, "Dich selbst meldest du über „Abmelden“ ab.")
    n = db.conn().execute("DELETE FROM sessions WHERE user = ?", (name,)).rowcount
    db.log_event("admin_action", s.user, auth.client_ip(request), f"Alle Geräte von {name} abgemeldet ({n})")
    return {"ended": n}


@router.get("/usb")
def usb_devices(s: auth.Session = ADMIN):
    return _priv_json("usb-list", what="USB-Geräte nicht lesbar", code=503) or {"active": False, "devices": []}


@router.post("/usb/{dev}/allow")
def usb_allow(dev: int, request: Request, s: auth.Session = ADMIN):
    try:
        priv.run("usb-allow", str(dev))
    except priv.PrivError as e:
        raise HTTPException(400, str(e)) from e
    db.log_event("admin_action", s.user, auth.client_ip(request), f"USB-Gerät {dev} dauerhaft erlaubt")
    return {"ok": True}


@router.get("/storage")
def storage(s: auth.Session = ADMIN):
    return quota.overview()


@router.get("/errors")
def errors(s: auth.Session = ADMIN):
    try:
        return system.errors()
    except priv.PrivError as e:
        raise HTTPException(503, f"Protokoll nicht lesbar: {e}") from e


# ---------------------------------------------------------------- users
def _dir_size(path: str) -> int:
    total = 0
    for root, dirs, files in os.walk(path):
        if root == path and "Familie" in dirs:
            dirs.remove("Familie")
        for f in files:
            try:
                total += os.lstat(os.path.join(root, f)).st_size
            except OSError:
                pass
    return total


@router.get("/users")
def users(s: auth.Session = ADMIN):
    rows = db.conn().execute("SELECT name, created_at, last_login, smb_synced, kind FROM users WHERE role = 'user' "
                             "ORDER BY kind DESC, name").fetchall()
    out = []
    for r in rows:
        device = r["kind"] == "device"
        folder = os.path.join(config.NAS_FAMILY, device_folder(r["name"])) if device else os.path.join(config.NAS_USERS, r["name"])
        out.append({"name": r["name"], "kind": r["kind"], "created_at": r["created_at"], "last_login": r["last_login"],
                    "network_drive": bool(r["smb_synced"]),
                    "folder": f"Familie/{device_folder(r['name'])}" if device else None,
                    "share": SHARE_PREFIX + r["name"] if device else None,
                    "size": system.cached(f"size:{r['name']}", 300, lambda p=folder: _dir_size(p))})
    return out


@router.post("/users")
def create_user(body: NewUserIn, request: Request, s: auth.Session = ADMIN):
    name = auth.validate_name(body.name)
    pin = auth.validate_pin(body.pin)
    auth.parse_srp(body.srp)
    if body.kind not in ("person", "device"):
        raise HTTPException(400, "Unbekannte Kontoart.")
    if db.conn().execute("SELECT 1 FROM users WHERE name = ?", (name,)).fetchone():
        raise HTTPException(409, f"„{name}“ gibt es schon.")
    if _forget_account(name):       # files of an earlier account with this name: nobody can open them, and they would block the new one
        routes_store.cleanup()
    cmd = "user-create" if body.kind == "person" else "device-create"
    try:
        priv.run(cmd, name, stdin=pin + "\n")   # also sets the network drive password
    except priv.PrivError as e:
        raise HTTPException(500, f"Konto konnte nicht angelegt werden: {e}") from e
    db.conn().execute("INSERT INTO users (name, pw_hash, role, created_at, smb_synced, kind) VALUES (?, ?, 'user', ?, 1, ?)",
                      (name, auth.hash_pw(pin), int(time.time()), body.kind))
    auth.store_srp(name, body.srp)
    if body.kind == "person" and vault.available():
        try:
            vault.invite(name)        # password manager account, master password is set by the person
        except Exception as e:  # noqa: BLE001 – the BCC account must not fail because of the vault
            print(f"vault invite {name}: {e}", flush=True)
    what = "Benutzer" if body.kind == "person" else "Familien-Gerät"
    db.log_event("admin_action", s.user, auth.client_ip(request), f"{what} {name} angelegt")
    return {"ok": True, "name": name, "kind": body.kind,
            "folder": f"Familie/{device_folder(name)}" if body.kind == "device" else None,
            "share": SHARE_PREFIX + name if body.kind == "device" else None}


@router.post("/users/{name}/pin")
def set_pin(name: str, body: PinIn, request: Request, s: auth.Session = ADMIN):
    name = auth.validate_name(name)
    pin = auth.validate_pin(body.pin)
    auth.parse_srp(body.srp)
    if not db.conn().execute("SELECT 1 FROM users WHERE name = ? AND role = 'user'", (name,)).fetchone():
        raise HTTPException(404, "Unbekannter Benutzer.")
    db.conn().execute("UPDATE users SET pw_hash = ? WHERE name = ?", (auth.hash_pw(pin), name))
    auth.store_srp(name, body.srp)
    auth.sync_samba(name, pin, force=True)
    auth.end_user_sessions(name)  # log out everywhere with the old PIN
    db.log_event("admin_action", s.user, auth.client_ip(request), f"PIN von {name} geändert")
    return {"ok": True}


def _forget_account(name: str) -> bool:
    """Account, memberships and rights in one go. Calendars shared with others stay for them: an editor takes over
    (else the whole family would lose its calendar together with the person who once made it). True = own files are left."""
    c = routes_calendar.conn()
    routes_store.conn()
    with routes_store.tx(c):
        for cal in c.execute("SELECT id FROM cal_calendars WHERE owner = ?", (name,)).fetchall():
            heir = c.execute("SELECT user FROM cal_members WHERE calendar = ? AND user != ? ORDER BY role = 'editor' DESC, user",
                             (cal["id"], name)).fetchone()
            if heir:
                c.execute("UPDATE cal_members SET role = 'owner' WHERE calendar = ? AND user = ?", (cal["id"], heir["user"]))
                c.execute("UPDATE cal_calendars SET owner = ? WHERE id = ?", (heir["user"], cal["id"]))
        left = routes_store.forget(c, name)
        c.execute("DELETE FROM users WHERE name = ?", (name,))
    return left


@router.post("/users/{name}/delete")
def delete_user(name: str, body: DeleteIn, request: Request, background: BackgroundTasks, s: auth.Session = ADMIN):
    name = auth.validate_name(name)
    if body.confirm.strip().lower() != name:
        raise HTTPException(400, f"Zum Bestätigen muss genau „{name}“ eingegeben werden.")
    row = db.conn().execute("SELECT kind FROM users WHERE name = ? AND role = 'user'", (name,)).fetchone()
    if not row:
        raise HTTPException(404, "Unbekannter Benutzer.")
    if routes_store.last_family_key(name):
        raise HTTPException(409, f"Nur „{name}“ kann den Familienordner öffnen – ohne dieses Konto wären alle Dateien darin verloren. "
                                 "Bitte zuerst eine andere Person in der BCC-App oder auf der NAS-Website anmelden (oder den Familienordner leeren).")
    try:
        priv.run("user-delete" if row["kind"] == "person" else "device-delete", name)
    except priv.PrivError as e:
        raise HTTPException(500, f"Löschen fehlgeschlagen, nichts gelöscht: {e}") from e
    _forget_account(name)
    background.add_task(routes_store.cleanup)       # the encrypted files (can be many); interrupted: the hourly clean-up goes on
    db.log_event("admin_action", s.user, auth.client_ip(request),
                 f"{'Benutzer' if row['kind'] == 'person' else 'Familien-Gerät'} {name} gelöscht")
    if row["kind"] == "person" and vault.available():
        try:
            vault.remove(name)
        except Exception as e:  # noqa: BLE001
            print(f"vault remove {name}: {e}", flush=True)
    return {"ok": True}


# ---------------------------------------------------------------- password manager
@router.get("/vault")
def vault_status(s: auth.Session = ADMIN):
    persons = [r[0] for r in db.conn().execute("SELECT name FROM users WHERE role = 'user' AND kind = 'person' ORDER BY name")]
    if not vault.available():
        return {"available": False, "url": vault.PUBLIC_URL, "accounts": []}
    try:
        have = {u["email"]: u for u in vault.users()}
    except vault.VaultError as e:
        return {"available": True, "error": str(e), "url": vault.PUBLIC_URL, "accounts": []}
    acc = [{"name": p, "email": vault.email(p), "state": "fehlt" if vault.email(p) not in have
            else "eingeladen" if have[vault.email(p)]["invited"] else "aktiv"} for p in persons]
    return {"available": True, "url": vault.PUBLIC_URL, "accounts": acc}


@router.post("/vault/sync")
def vault_sync(request: Request, s: auth.Session = ADMIN):
    persons = [r[0] for r in db.conn().execute("SELECT name FROM users WHERE role = 'user' AND kind = 'person'")]
    try:
        r = vault.sync(persons)
    except vault.VaultError as e:
        raise HTTPException(503, str(e))
    db.log_event("admin_action", s.user, auth.client_ip(request), f"Passwort-Manager abgeglichen ({len(r['invited'])} neu)")
    return r


# ---------------------------------------------------------------- security
@router.get("/security")
def security(s: auth.Session = ADMIN):
    events = db.conn().execute(
        "SELECT ts, kind, user, ip, detail FROM events ORDER BY ts DESC LIMIT 60").fetchall()
    try:
        bans = priv.run_json("bans")
    except priv.PrivError:
        bans = {}
    return {"login_locks": auth.throttle.status(), "bans": bans, "events": [dict(e) for e in events]}


@router.post("/security/unban")
def unban(request: Request, s: auth.Session = ADMIN):
    auth.throttle.clear()
    try:
        priv.run("unban")
    except priv.PrivError as e:
        raise HTTPException(500, f"Sperren konnten nicht aufgehoben werden: {e}") from e
    db.log_event("admin_action", s.user, auth.client_ip(request), "Alle Sperren aufgehoben")
    return {"ok": True}


# ---------------------------------------------------------------- system control
class PowerIn(BaseModel):
    action: str
    password: str
    until: int | None = None      # unix time; only with "poweroff": the server starts again by itself then


LABELS = {s: label for s, label in system.SERVICES}
CONTAINERS = {"caddy", "vaultwarden", "homeassistant"}


@router.post("/power")
def power(body: PowerIn, request: Request, s: auth.Session = ADMIN):
    if body.action not in ("reboot", "poweroff") or (body.until is not None and body.action != "poweroff"):
        raise HTTPException(400, "Unbekannte Aktion.")
    if not auth.verify_user_pw(s.user, body.password):
        raise HTTPException(400, "Passwort ist falsch.")
    if body.until is not None:
        try:
            wake = priv.run_json("power-until", str(body.until))["wake"]
        except priv.PrivError as e:
            raise HTTPException(409, str(e)) from e
        db.log_event("admin_action", s.user, auth.client_ip(request), "Server: Herunterfahren bis " + time.strftime("%d.%m. %H:%M", time.localtime(wake)))
        return {"ok": True, "wake": wake}
    text = "Neustart" if body.action == "reboot" else "Herunterfahren"
    db.log_event("admin_action", s.user, auth.client_ip(request), f"Server: {text}")
    try:
        priv.run("power", body.action)
    except priv.PrivError as e:
        raise HTTPException(500, f"{text} fehlgeschlagen: {e}") from e
    return {"ok": True}


# ---------------------------------------------------------------- automations: night mode
class RuleIn(BaseModel):
    name: str = ""
    enabled: bool
    off: str
    on: str
    days: list[int]


class ScheduleIn(BaseModel):
    rules: list[RuleIn]


@router.get("/schedule")
def schedule(s: auth.Session = ADMIN):
    return _priv_json("schedule-get", what="Nachtmodus nicht lesbar", code=503) or {}


@router.post("/schedule")
def schedule_set(body: ScheduleIn, request: Request, s: auth.Session = ADMIN):
    import json as _json
    try:
        r = priv.run_json("schedule-set", stdin=_json.dumps(body.model_dump()))
    except priv.PrivError as e:
        raise HTTPException(400, str(e)) from e
    active = [f"{r.name} ({r.off}–{r.on})" for r in body.rules if r.enabled]
    db.log_event("admin_action", s.user, auth.client_ip(request), "Nachtmodus: " + (", ".join(active) or "aus"))
    return r


class TestIn(BaseModel):
    password: str


@router.post("/schedule/test")
def schedule_test(body: TestIn, request: Request, s: auth.Session = ADMIN):
    if not auth.verify_user_pw(s.user, body.password):
        raise HTTPException(400, "Passwort ist falsch.")
    db.log_event("admin_action", s.user, auth.client_ip(request), "Test: aus und in 3 Minuten wieder an")
    try:
        priv.run("autooff-test")
    except priv.PrivError as e:
        raise HTTPException(500, str(e)) from e
    return {"ok": True}


@router.post("/services/{sid}/restart")
def restart_service(sid: str, request: Request, s: auth.Session = ADMIN):
    if sid not in LABELS:
        raise HTTPException(404, "Unbekannter Dienst.")
    try:
        priv.run("service-restart", sid)
    except priv.PrivError as e:
        raise HTTPException(500, f"Neustart von {LABELS[sid]} fehlgeschlagen: {e}") from e
    system._cache.pop("services", None)
    db.log_event("admin_action", s.user, auth.client_ip(request), f"Dienst {LABELS[sid]} neu gestartet")
    return {"ok": True}


@router.post("/containers/{name}/restart")
def restart_container(name: str, request: Request, s: auth.Session = ADMIN):
    if name not in CONTAINERS:
        raise HTTPException(404, "Unbekannter Container.")
    try:
        priv.run("container-restart", name)
    except priv.PrivError as e:
        raise HTTPException(500, f"Neustart von {name} fehlgeschlagen: {e}") from e
    system._cache.pop("docker", None)
    db.log_event("admin_action", s.user, auth.client_ip(request), f"Container {name} neu gestartet")
    return {"ok": True}


def _priv_json(*args: str, what: str, code: int = 500):
    try:
        return priv.run_json(*args)
    except priv.PrivError as e:
        raise HTTPException(code, f"{what}: {e}") from e


# ---------------------------------------------------------------- SSH keys
class SshKeyIn(BaseModel):
    name: str
    key: str


class SshRemoveIn(BaseModel):
    fingerprint: str


@router.get("/ssh")
def ssh_info(s: auth.Session = ADMIN):
    return _priv_json("ssh-info", what="SSH-Status nicht lesbar")


@router.post("/ssh/keys")
def ssh_add(body: SshKeyIn, request: Request, s: auth.Session = ADMIN):
    name = re.sub(r"[^A-Za-z0-9._@-]", "-", (body.name or "").strip())[:40].strip("-")
    if not name:
        raise HTTPException(400, "Bitte einen Namen für das Gerät angeben, z. B. mia-laptop.")
    key = (body.key or "").strip()
    if not key or len(key) > 16000:
        raise HTTPException(400, "Bitte den öffentlichen Schlüssel einfügen.")
    try:
        out = priv.run_json("ssh-key-add", name, stdin=key)
    except priv.PrivError as e:
        raise HTTPException(400, str(e)) from e
    db.log_event("admin_action", s.user, auth.client_ip(request), f"SSH-Schlüssel {name} hinzugefügt")
    return out


@router.post("/ssh/keys/remove")
def ssh_remove(body: SshRemoveIn, request: Request, s: auth.Session = ADMIN):
    if not re.match(r"^SHA256:[A-Za-z0-9+/]{43}\Z", body.fingerprint or ""):
        raise HTTPException(400, "Ungültiger Fingerabdruck.")
    try:
        priv.run("ssh-key-remove", body.fingerprint)
    except priv.PrivError as e:
        raise HTTPException(400, str(e)) from e
    db.log_event("admin_action", s.user, auth.client_ip(request), f"SSH-Schlüssel {body.fingerprint[:20]}… entfernt")
    return {"ok": True}


# ---------------------------------------------------------------- backup
@router.post("/backup/run")
def backup_now(request: Request, s: auth.Session = ADMIN):
    try:
        priv.run("backup-now")
    except priv.PrivError as e:
        raise HTTPException(500, f"Backup konnte nicht gestartet werden: {e}") from e
    db.log_event("admin_action", s.user, auth.client_ip(request), "Backup gestartet")
    return {"ok": True}


class KeyIn(BaseModel):
    password: str


@router.post("/backup/key")
def backup_key(body: KeyIn, request: Request, s: auth.Session = ADMIN):
    """Show the emergency key of the encrypted backup (admin password required, logged)."""
    if not auth.verify_user_pw(s.user, body.password):
        raise HTTPException(400, "Passwort ist falsch.")
    db.log_event("admin_action", s.user, auth.client_ip(request), "Backup-Notfallschlüssel angezeigt")
    try:
        return priv.run_json("backup-key")
    except priv.PrivError as e:
        raise HTTPException(500, str(e)) from e


# ---------------------------------------------------------------- NAS disk encryption (one-time changeover)
@router.get("/nas-encryption")
def nas_encryption(s: auth.Session = ADMIN):
    """Is the NAS disk encrypted? Can the changeover start? Progress while it runs."""
    try:
        return priv.run_json("encrypt-check") or {}
    except priv.PrivError as e:
        raise HTTPException(500, str(e)) from e


@router.post("/nas-encryption/start")
def nas_encryption_start(body: KeyIn, request: Request, s: auth.Session = ADMIN):
    """Start the changeover (admin password required, logged). NAS + network drive pause for a while."""
    if not auth.verify_user_pw(s.user, body.password):
        raise HTTPException(400, "Passwort ist falsch.")
    try:
        priv.run("encrypt-start")
    except priv.PrivError as e:
        raise HTTPException(400, str(e)) from e
    db.log_event("admin_action", s.user, auth.client_ip(request), "NAS-Verschlüsselung gestartet")
    return {"ok": True}


@router.post("/nas-encryption/key")
def nas_encryption_key(body: KeyIn, request: Request, s: auth.Session = ADMIN):
    """Show the recovery key of the encrypted NAS disk (admin password required, logged)."""
    if not auth.verify_user_pw(s.user, body.password):
        raise HTTPException(400, "Passwort ist falsch.")
    db.log_event("admin_action", s.user, auth.client_ip(request), "NAS-Notfallschlüssel angezeigt")
    try:
        return priv.run_json("nas-key")
    except priv.PrivError as e:
        raise HTTPException(400, str(e)) from e


# ---------------------------------------------------------------- certificate for new devices
CERT_URL = "http://" + netconf.IP


def server_code(pem: str) -> str:
    """Code of this server for the apps: the first 80 bits of SHA-256 over its root certificate, 5 bits per character."""
    der = ssl.PEM_cert_to_DER_cert(pem.strip() + "\n")
    n = int.from_bytes(hashlib.sha256(der).digest()[:10], "big")
    code = "".join("0123456789ABCDEFGHJKMNPQRSTVWXYZ"[n >> s & 31] for s in range(75, -1, -5))
    return "-".join(code[i:i + 4] for i in range(0, 16, 4))


@router.get("/server-code")
def get_server_code(s: auth.Session = ADMIN):
    """What an app asks for at its first sign-in to this server (it compares it with the certificate it gets)."""
    try:
        with open(config.ROOT_CA) as f:
            return {"code": server_code(f.read()), "address": netconf.IP}
    except (OSError, ValueError) as e:
        raise HTTPException(503, "Das Zertifikat des Servers ist noch nicht da. Versuch es in ein paar Minuten noch einmal.") from e


@router.get("/cert-qr")
def cert_qr(s: auth.Session = ADMIN):
    """QR code (SVG) that opens the certificate download – works on devices without BCC DNS."""
    import subprocess
    try:
        svg = subprocess.run(["qrencode", "-t", "SVG", "-m", "2", "-o", "-", CERT_URL],
                             capture_output=True, text=True, timeout=10, check=True).stdout
    except (OSError, subprocess.SubprocessError) as e:
        raise HTTPException(500, "QR-Code konnte nicht erzeugt werden.") from e
    return {"url": CERT_URL, "svg": svg}


# ---------------------------------------------------------------- notifications
@router.post("/notify/test")
def notify_test(request: Request, s: auth.Session = ADMIN):
    _priv_json("notify-test", what="Testnachricht konnte nicht gesendet werden")
    db.log_event("admin_action", s.user, auth.client_ip(request), "Testnachricht gesendet")
    return {"ok": True}


# ---------------------------------------------------------------- settings
@router.post("/settings/password")
def change_admin_pw(body: AdminPwIn, request: Request, s: auth.Session = ADMIN):
    if not auth.verify_user_pw(s.user, body.current):
        raise HTTPException(400, "Aktuelles Passwort ist falsch.")
    new = auth.validate_pin(body.new, config.MIN_ADMIN_PW)
    auth.parse_srp(body.srp)
    db.conn().execute("UPDATE users SET pw_hash = ? WHERE name = ?", (auth.hash_pw(new), s.user))
    auth.store_srp(s.user, body.srp)
    db.conn().execute("DELETE FROM sessions WHERE user = ? AND token_hash != ?",
                      (s.user, auth._th(s.token)))
    db.log_event("admin_action", s.user, auth.client_ip(request), "Admin-Passwort geändert")
    return {"ok": True}
