"""Accounts, password hashing, sessions and login throttling."""
import hashlib
import hmac
import re
import secrets
import threading
import time
from dataclasses import dataclass

from argon2 import PasswordHasher
from argon2.exceptions import InvalidHash, VerificationError
from fastapi import Depends, HTTPException, Request, Response

from . import config, db
from .safety import say

NAME_RE = re.compile(r"^[a-z][a-z0-9-]{1,30}\Z")
_ph = PasswordHasher()

# "dev" = family device (e.g. family laptop) in the PC sync program: may only sync into its own family folder
# "pcsync" = person in the PC sync program: may only upload/list/trash in its sync folders (no downloads, no website)
# "alerts" = server messages in the Android app (admin password, only the message stream)
# "calendar" = calendar app: only /api/calendar/* (end-to-end encrypted blocks)
# "browser" = browser extension: only /api/browser/* and what it needs to open the person's own key, no files
# "photos" = photo sorting app: only /api/photos/* (own files, Familie, Handy-Backup), no website, no Verwaltung
COOKIE = {"admin": "bcc_admin", "nas": "bcc_nas", "dev": "bcc_dev", "pcsync": "bcc_pcsync", "photos": "bcc_photos", "alerts": "bcc_alerts", "calendar": "bcc_calendar", "browser": "bcc_browser"}
ROLE_FOR_APP = {"admin": "admin", "nas": "user", "dev": "user", "pcsync": "user", "photos": "user", "alerts": "admin", "calendar": "user", "browser": "user"}


# ---------------------------------------------------------------- passwords
def hash_pw(pw: str) -> str:
    return _ph.hash(pw)


def _verify_scrypt(stored: str, pw: str) -> bool:
    # legacy format of the old admin panel: scrypt$<salt hex>$<hash hex>
    try:
        _, salt, h = stored.split("$")
        calc = hashlib.scrypt(pw.encode(), salt=bytes.fromhex(salt), n=2 ** 15, r=8, p=1,
                              maxmem=64 * 1024 * 1024).hex()
        return hmac.compare_digest(calc, h)
    except ValueError:
        return False


def verify_user_pw(name: str, pw: str) -> bool:
    """Check a password. Migrates legacy/unknown hashes to Argon2 on success."""
    row = db.conn().execute("SELECT pw_hash, role FROM users WHERE name = ?", (name,)).fetchone()
    if row is None or not pw or "\n" in pw:
        return False
    stored = row["pw_hash"]
    good = False
    if stored is None:
        return False  # no PIN set (admin must set one in the Verwaltung)
    if stored.startswith("scrypt$"):
        good = _verify_scrypt(stored, pw)
    else:
        try:
            good = _ph.verify(stored, pw)
        except (VerificationError, InvalidHash):
            good = False
    if good and (stored.startswith("scrypt$") or _ph.check_needs_rehash(stored)):
        db.conn().execute("UPDATE users SET pw_hash = ? WHERE name = ?", (hash_pw(pw), name))
    return good


def parse_srp(d: dict | None) -> tuple[str, int, str] | None:
    """Check a verifier {salt, iter, v} sent by a client -> (salt, iter, v) as stored, or 400."""
    from . import srp   # noqa: PLC0415
    if d is None:
        return None
    try:
        salt, v, iters = srp.b64d(str(d["salt"])), srp.b64d(str(d["v"])), int(d["iter"])
    except (KeyError, TypeError, ValueError) as e:
        raise HTTPException(400, "Ungültige Anmeldedaten.") from e
    vi = int.from_bytes(v, "big")
    if not 16 <= len(salt) <= 64 or len(v) != srp.NBYTES or not 1 < vi < srp.N - 1 or not config.SRP_MIN_ITER <= iters <= 10_000_000:
        raise HTTPException(400, "Ungültige Anmeldedaten.")
    return srp.b64e(salt), iters, srp.b64e(v)


def store_srp(name: str, d: dict | None) -> None:
    """Save the SRP verifier the client computed (None: forget it, the old login applies again)."""
    p = parse_srp(d) or (None, None, None)
    db.conn().execute("UPDATE users SET srp_salt = ?, srp_iter = ?, srp_v = ? WHERE name = ?", (*p, name))


def validate_name(name: str) -> str:
    name = (name or "").strip().lower()
    if not NAME_RE.match(name):
        raise HTTPException(400, "Name: 2–31 Zeichen, Kleinbuchstaben, Ziffern und -, beginnt mit einem Buchstaben.")
    if name in config.RESERVED_NAMES:
        raise HTTPException(400, f"Der Name „{name}“ ist reserviert.")
    return name


def validate_pin(pw: str, minimum: int = config.MIN_PIN) -> str:
    if pw is None or len(pw) < minimum:
        raise HTTPException(400, f"Mindestens {minimum} Zeichen.")
    if "\n" in pw or "\r" in pw or len(pw) > 256:
        raise HTTPException(400, "Ungültige Zeichen im Passwort.")
    return pw


# ---------------------------------------------------------------- login throttling
class Throttle:
    """Counts failed logins per client IP. Only blocks the login endpoint."""

    def __init__(self):
        self.fails: dict[str, list[float]] = {}
        self.locked: dict[str, float] = {}
        self.lock = threading.Lock()

    def check(self, ip: str) -> int:
        """Seconds until unlocked (0 = allowed)."""
        with self.lock:
            until = self.locked.get(ip, 0)
            if until > time.time():
                return int(until - time.time()) + 1
            self.locked.pop(ip, None)
            return 0

    def fail(self, ip: str) -> None:
        now = time.time()
        with self.lock:
            lst = [t for t in self.fails.get(ip, []) if t > now - config.LOGIN_WINDOW] + [now]
            self.fails[ip] = lst
            if len(lst) >= config.LOGIN_MAX_FAILS:
                self.locked[ip] = now + config.LOGIN_LOCK
                self.fails.pop(ip, None)

    def success(self, ip: str) -> None:
        with self.lock:
            self.fails.pop(ip, None)

    def status(self) -> list[dict]:
        now = time.time()
        with self.lock:
            return [{"ip": ip, "seconds_left": int(t - now) + 1} for ip, t in self.locked.items() if t > now]

    def clear(self) -> None:
        with self.lock:
            self.fails.clear()
            self.locked.clear()


throttle = Throttle()


# ---------------------------------------------------------------- sessions
def client_ip(request: Request) -> str:
    # Caddy appends the real address as the LAST entry; earlier entries could be made up by the client
    xff = request.headers.get("x-forwarded-for", "")
    return xff.split(",")[-1].strip() or (request.client.host if request.client else "?")


def _th(token: str) -> str:
    return hashlib.sha256(token.encode()).hexdigest()


def create_session(user: str, app: str, ip: str, agent: str = "", device: str | None = None) -> str:
    token = secrets.token_urlsafe(32)
    now = int(time.time())
    db.conn().execute("INSERT INTO sessions (token_hash, user, app, created_at, last_seen, ip, agent, device) VALUES (?,?,?,?,?,?,?,?)",
                      (_th(token), user, app, now, now, ip, (agent or "")[:200], device))
    db.conn().execute("UPDATE users SET last_login = ? WHERE name = ?", (now, user))
    return token


def set_cookie(response: Response, app: str, token: str) -> None:
    kw = dict(httponly=True, secure=True, samesite="strict", path="/")
    if app == "admin":
        response.set_cookie(COOKIE[app], token, **kw)                       # session cookie: gone when browser closes
    else:
        response.set_cookie(COOKIE[app], token, max_age=config.NAS_IDLE, **kw)


def clear_cookie(response: Response, app: str) -> None:
    response.delete_cookie(COOKIE[app], path="/", secure=True, httponly=True, samesite="strict")


def end_session(token: str) -> None:
    db.conn().execute("DELETE FROM sessions WHERE token_hash = ?", (_th(token),))


def end_user_sessions(user: str) -> None:
    db.conn().execute("DELETE FROM sessions WHERE user = ?", (user,))


@dataclass
class Session:
    user: str
    app: str
    token: str


def _token_from(request: Request, app: str) -> str | None:
    auth = request.headers.get("authorization", "")
    if auth.lower().startswith("bearer "):
        return auth[7:].strip()
    return request.cookies.get(COOKIE[app])


def _expired(row, now: int) -> bool:
    if row["app"] == "admin":
        return now - row["last_seen"] > config.ADMIN_IDLE or now - row["created_at"] > config.ADMIN_MAX
    return now - row["last_seen"] > config.NAS_IDLE


def session_for(app: str | tuple):
    """FastAPI dependency: the logged-in session for `app` (or one of several apps), else 401."""
    apps = (app,) if isinstance(app, str) else tuple(app)

    def dep(request: Request) -> Session:
        # CSRF: browsers cannot send custom headers cross-site without CORS (which we never allow)
        if request.method not in ("GET", "HEAD") and request.headers.get("x-bcc-request") != "1":
            raise HTTPException(403, "Ungültige Anfrage.")
        token = _token_from(request, apps[0])
        if not token:
            print(f"auth 401 {apps} {say(request.url.path)}: no token ({say(client_ip(request))})", flush=True)
            raise HTTPException(401, "Nicht angemeldet.")
        now = int(time.time())
        c = db.conn()
        row = c.execute("SELECT s.*, u.role FROM sessions s JOIN users u ON u.name = s.user WHERE token_hash = ?",
                        (_th(token),)).fetchone()
        if row is None or row["app"] not in apps or row["role"] != ROLE_FOR_APP[row["app"]] or _expired(row, now):
            why = "unknown token" if row is None else f"app={row['app']} role={row['role']} expired={_expired(row, now)}"
            print(f"auth 401 {apps} {say(request.url.path)}: {why} ({say(client_ip(request))})", flush=True)
            if row is not None and _expired(row, now):     # wrong app: refuse, but keep the session
                c.execute(f"DELETE FROM sessions WHERE token_hash = ? AND NOT {db.RINGS}", (_th(token),))
            raise HTTPException(401, "Sitzung abgelaufen – bitte neu anmelden.")
        # automatic refreshes (dashboard polling) must not keep an idle session alive
        if now - row["last_seen"] > 30 and request.headers.get("x-bcc-background") != "1":
            c.execute("UPDATE sessions SET last_seen = ?, ip = ? WHERE token_hash = ?", (now, client_ip(request), _th(token)))
        return Session(user=row["user"], app=row["app"], token=token)

    return Depends(dep)


def login(request: Request, response: Response, app: str, name: str, pw: str) -> dict:
    ip = client_ip(request)
    if request.headers.get("x-bcc-request") != "1":
        raise HTTPException(403, "Ungültige Anfrage.")
    wait = throttle.check(ip)
    if wait:
        raise HTTPException(429, f"Zu viele Fehlversuche. Bitte in {max(1, wait // 60)} Minute(n) erneut versuchen.")
    name = (name or "").strip().lower()
    row = db.conn().execute("SELECT role, kind FROM users WHERE name = ?", (name,)).fetchone()
    # family devices (e.g. the family laptop) only use the network drive, never the NAS website
    if row is not None and app == "nas" and row["kind"] == "device":
        row = None
    if row is None or row["role"] != ROLE_FOR_APP[app] or not verify_user_pw(name, pw):
        throttle.fail(ip)
        db.log_event("login_failed", name[:40], ip, app)
        raise HTTPException(401, "Benutzername oder PIN falsch.")
    throttle.success(ip)
    if app == "nas":
        sync_samba(name, pw)
    token = create_session(name, app, ip, request.headers.get("user-agent", ""))
    set_cookie(response, app, token)
    db.log_event("login_ok", name, ip, app)
    return {"user": name, "token": token}


def sync_samba(name: str, pw: str, force: bool = False) -> bool:
    """Give the account the same password for the family network drive (Samba).
    Only possible while we know the plain PIN: at creation, PIN change, or the next NAS login."""
    from . import priv  # local import: priv is only needed here
    row = db.conn().execute("SELECT smb_synced FROM users WHERE name = ? AND role = 'user'", (name,)).fetchone()
    if row is None or (row["smb_synced"] and not force):
        return bool(row and row["smb_synced"])
    ok = priv.ok("user-passwd", name, stdin=pw + "\n")
    db.conn().execute("UPDATE users SET smb_synced = ? WHERE name = ?", (1 if ok else 0, name))
    return ok
