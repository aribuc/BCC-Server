"""Login without sending the PIN (SRP-6a, /api/auth/srp/*) and personal E2E keys with device pairing (/api/keys/*).

The server never sees a PIN on the new login and never sees a key: it stores the SRP verifier, public keys and
blocks that only the person's devices can open.
"""
import json
import secrets
import threading
import time

from fastapi import APIRouter, HTTPException, Request, Response
from pydantic import BaseModel

from . import auth, db, quota, srp

srp_router = APIRouter(prefix="/api/auth/srp", tags=["auth"])

SID_TTL = 60
# app -> session kind; "sync" depends on the account kind (person -> pcsync, family device -> dev)
SRP_APPS = ("nas", "photos", "calendar", "sync", "admin", "browser")
_pending: dict[str, dict] = {}
_plock = threading.Lock()


class StartIn(BaseModel):
    name: str
    app: str


class FinishIn(BaseModel):
    sid: str
    A: str
    M1: str
    device: str | None = None


class VerifierIn(BaseModel):
    salt: str
    iter: int
    v: str


def _csrf(request: Request) -> None:
    if request.headers.get("x-bcc-request") != "1":
        raise HTTPException(403, "Ungültige Anfrage.")


def _throttled(ip: str) -> None:
    wait = auth.throttle.check(ip)
    if wait:
        raise HTTPException(429, f"Zu viele Fehlversuche. Bitte in {max(1, wait // 60)} Minute(n) erneut versuchen.")


def _allowed(row, app: str) -> bool:
    if app == "admin":
        return row["role"] == "admin"
    if row["role"] != "user":
        return False
    return app == "sync" or row["kind"] != "device"


@srp_router.post("/start")
def start(body: StartIn, request: Request):
    """{"mode": "srp", ...} or {"mode": "legacy"} (unknown name and accounts without verifier look the same)."""
    _csrf(request)
    ip = auth.client_ip(request)
    _throttled(ip)
    if body.app not in SRP_APPS:
        raise HTTPException(400, "Unbekannte App.")
    name = (body.name or "").strip().lower()
    row = db.conn().execute("SELECT srp_salt, srp_iter, srp_v FROM users WHERE name = ?", (name,)).fetchone()
    if row is None or not row["srp_v"]:
        return {"mode": "legacy"}
    v = int.from_bytes(srp.b64d(row["srp_v"]), "big")
    b, B = srp.server_start(v)
    sid = secrets.token_urlsafe(18)
    now = time.time()
    with _plock:
        for k in [k for k, p in _pending.items() if p["exp"] < now]:
            del _pending[k]
        if len(_pending) > 1000:
            raise HTTPException(429, "Zu viele Anmeldungen gleichzeitig.")
        _pending[sid] = {"name": name, "app": body.app, "v": v, "b": b, "B": B, "exp": now + SID_TTL}
    return {"mode": "srp", "sid": sid, "salt": row["srp_salt"], "iter": row["srp_iter"], "B": srp.b64e(srp.pad(B))}


@srp_router.post("/finish")
def finish(body: FinishIn, request: Request, response: Response):
    _csrf(request)
    ip = auth.client_ip(request)
    _throttled(ip)
    with _plock:
        p = _pending.pop(body.sid, None)
    m2 = None
    if p is not None and p["exp"] >= time.time():
        try:
            A, m1 = int.from_bytes(srp.b64d(body.A), "big"), srp.b64d(body.M1)
            m2 = srp.server_finish(p["v"], p["b"], p["B"], A, m1)
        except ValueError:
            m2 = None
    name = p["name"] if p else "?"
    row = db.conn().execute("SELECT role, kind, srp_v FROM users WHERE name = ?", (name,)).fetchone() if p else None
    if m2 is not None and row is not None and (not row["srp_v"] or int.from_bytes(srp.b64d(row["srp_v"]), "big") != p["v"]):
        m2 = None        # the PIN was changed since the first step
    if m2 is None or row is None or not _allowed(row, p["app"]):
        auth.throttle.fail(ip)
        db.log_event("login_failed", name[:40], ip, f"srp {p['app'] if p else '?'}")
        raise HTTPException(401, "Benutzername oder PIN falsch.")
    auth.throttle.success(ip)
    app = p["app"]
    device = row["kind"] == "device"
    kind = ("dev" if device else "pcsync") if app == "sync" else app
    dev_id = (body.device or "")[:64] or None
    if dev_id and kconn().execute("SELECT 1 FROM devices WHERE person = ? AND id = ? AND revoked_at IS NOT NULL",
                                  (name, dev_id)).fetchone():
        db.log_event("login_failed", name[:40], ip, f"srp {app}: entferntes Gerät")
        raise HTTPException(401, "Dieses Gerät wurde entfernt.")
    token = auth.create_session(name, kind, ip, request.headers.get("user-agent", ""), dev_id)
    if kind in ("nas", "admin"):
        auth.set_cookie(response, kind, token)
    db.log_event("login_ok", name, ip, f"{app} (ohne PIN-Übertragung)")
    out = {"user": name, "token": token, "M2": srp.b64e(m2)}
    if app == "sync":
        from .routes_accounts import device_folder   # noqa: PLC0415
        out.update(kind="device" if device else "person",
                   folder=f"{quota.FAMILY}/{device_folder(name)}" if device else None)
    return out


@srp_router.post("/register")
def register(body: VerifierIn, request: Request,
             s: auth.Session = auth.session_for(("nas", "photos", "calendar", "pcsync", "dev", "admin"))):
    """After an old login (PIN sent one last time) the client stores its verifier; from then on it logs in via SRP."""
    # only once: an open session alone must not be enough to replace the PIN (new PIN: Verwaltung, which stores a new verifier)
    if db.conn().execute("SELECT srp_v FROM users WHERE name = ?", (s.user,)).fetchone()["srp_v"]:
        raise HTTPException(409, "Die Anmeldung ist für dieses Konto schon eingerichtet.")
    auth.store_srp(s.user, body.model_dump())
    db.log_event("login_ok", s.user, auth.client_ip(request), "Anmeldung ohne PIN-Übertragung eingerichtet")
    return {"ok": True}


# ---------------------------------------------------------------- personal keys + devices
keys_router = APIRouter(prefix="/api/keys", tags=["keys"])

KEY_APPS = ("nas", "photos", "calendar", "pcsync")       # sessions of persons (family devices have no personal key)
KEYS = auth.session_for(KEY_APPS)
PAIRING = auth.session_for(KEY_APPS + ("browser",))      # the extension may only fetch and pair, not approve, revoke or rekey
PAIR_TTL = 10 * 60
PAIR_ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZ23456789"
MAX_PENDING_PAIRS = 5
MAX_DEVICES = 50

KEYS_SCHEMA = """
CREATE TABLE IF NOT EXISTS devices (
    person      TEXT NOT NULL REFERENCES users(name) ON DELETE CASCADE,
    id          TEXT NOT NULL,        -- random id made by the device
    name        TEXT NOT NULL,        -- "Pixel 8 (BCC-App)", "Chrome auf Windows"
    pub         TEXT,                 -- device's own public key (pairing), base64url
    paired_at   INTEGER NOT NULL,
    last_seen   INTEGER,
    revoked_at  INTEGER,
    PRIMARY KEY (person, id)
);
CREATE TABLE IF NOT EXISTS key_pairs (
    code        TEXT PRIMARY KEY,     -- short code shown as QR on the new device
    person      TEXT NOT NULL REFERENCES users(name) ON DELETE CASCADE,
    req_token   TEXT NOT NULL,        -- session hash of the new device: only it may pick up the result
    device      TEXT NOT NULL,        -- JSON {id, name, pub} of the new device
    wrap        TEXT,                 -- master key wrapped for the new device (ECIES bcc-pair-v1), set on approval
    created_at  INTEGER NOT NULL
);
CREATE TABLE IF NOT EXISTS key_challenges (
    id          TEXT PRIMARY KEY,
    person      TEXT NOT NULL REFERENCES users(name) ON DELETE CASCADE,
    eph_d       TEXT NOT NULL,        -- server's one-time private key (hex); answer = ECDH with the person key
    created_at  INTEGER NOT NULL
);
"""
REKEY_TTL = 5 * 60


def kconn():
    from .routes_calendar import conn as cal_conn   # noqa: PLC0415 - cal_keys lives there
    c = cal_conn()
    if getattr(kconn, "_ready", None) != db.config.DB_PATH:
        c.executescript(KEYS_SCHEMA)
        kconn._ready = db.config.DB_PATH
    return c


def _b64(v: str | None, limit: int) -> str:
    from .routes_calendar import _b64 as cal_b64    # noqa: PLC0415
    return cal_b64(v, limit, "Schlüssel-Daten")


class DeviceIn(BaseModel):
    id: str
    name: str
    pub: str | None = None


class KeysIn(BaseModel):
    pub: str
    priv: str
    mk_rc: str | None = None
    kdf: str | None = None
    device: DeviceIn


class RcIn(BaseModel):
    mk_rc: str
    kdf: str


class PairIn(BaseModel):
    device: DeviceIn


class WrapIn(BaseModel):
    wrap: str


class RekeyIn(BaseModel):
    id: str
    proof: str
    priv: str
    mk_rc: str
    kdf: str


def _device(d: DeviceIn) -> dict:
    from .routes_calendar import _id   # noqa: PLC0415
    name = "".join(ch for ch in (d.name or "") if ch.isprintable())[:80].strip()
    if not name:
        raise HTTPException(400, "Gerätename fehlt.")
    return {"id": _id(d.id), "name": name, "pub": _b64(d.pub, 200) if d.pub else None}


def _add_device(c, person: str, d: dict, token: str | None = None) -> None:
    now = int(time.time())
    if c.execute("SELECT COUNT(*) FROM devices WHERE person = ? AND revoked_at IS NULL", (person,)).fetchone()[0] >= MAX_DEVICES:
        raise HTTPException(409, "Zu viele Geräte – bitte alte Geräte entfernen.")
    c.execute("INSERT INTO devices (person, id, name, pub, paired_at, last_seen) VALUES (?,?,?,?,?,?) "
              "ON CONFLICT(person, id) DO UPDATE SET name = excluded.name, pub = COALESCE(excluded.pub, pub), "
              "last_seen = excluded.last_seen, revoked_at = NULL", (person, d["id"], d["name"], d["pub"], now, now))
    if token:
        c.execute("UPDATE sessions SET device = ? WHERE token_hash = ? AND device IS NULL", (d["id"], auth._th(token)))


def _keys(c, user: str):
    r = c.execute("SELECT pub, priv, mk_pw, mk_rc, kdf, updated_at FROM cal_keys WHERE user = ?", (user,)).fetchone()
    if not r:
        return None
    return {"pub": r["pub"], "priv": r["priv"], "mk_rc": r["mk_rc"], "kdf": r["kdf"], "has_pw": r["mk_pw"] is not None,
            "updated_at": r["updated_at"]}


def _devices(c, person: str) -> list[dict]:
    rows = c.execute("SELECT id, name, pub, paired_at, last_seen FROM devices WHERE person = ? AND revoked_at IS NULL "
                     "ORDER BY paired_at, id", (person,)).fetchall()
    return [dict(r) for r in rows]


@keys_router.get("/me")
def keys_me(s: auth.Session = PAIRING):
    c = kconn()
    return {"user": s.user, "keys": _keys(c, s.user), "devices": _devices(c, s.user)}


@keys_router.put("")
def set_keys(body: KeysIn, s: auth.Session = PAIRING):
    """First device of a person: stores the new key pair (private part encrypted with the device-held master key).
    With an existing key only the same public key is accepted (another app on an already paired phone)."""
    from .routes_calendar import _kdf, tx   # noqa: PLC0415
    c = kconn()
    pub, priv = _b64(body.pub, 200), _b64(body.priv, 1024)
    rc = _b64(body.mk_rc, 1024) if body.mk_rc else None
    kdf = _kdf(body.kdf) if body.kdf else None
    d = _device(body.device)
    old = _keys(c, s.user)
    if old and old["pub"] != pub:
        raise HTTPException(409, "Für dieses Konto gibt es schon einen BCC-Schlüssel – bitte das Gerät koppeln.")
    with tx(c):
        if not old:
            c.execute("INSERT INTO cal_keys (user, pub, priv, mk_pw, mk_rc, kdf, updated_at) VALUES (?,?,?,NULL,?,?,?)",
                      (s.user, pub, priv, rc, kdf, int(time.time())))
        _add_device(c, s.user, d, s.token)
    return {"ok": True}


@keys_router.post("/rc")
def set_recovery(body: RcIn, s: auth.Session = KEYS):
    from .routes_calendar import _kdf   # noqa: PLC0415
    from .routes_store import conn as store, keep_old_code   # noqa: PLC0415
    c = kconn()
    old = _keys(c, s.user)
    if not old:
        raise HTTPException(404, "Noch kein BCC-Schlüssel eingerichtet.")
    keep_old_code(store(), s.user, old["kdf"])
    c.execute("UPDATE cal_keys SET mk_rc = ?, kdf = ?, updated_at = ? WHERE user = ?",
              (_b64(body.mk_rc, 1024), _kdf(body.kdf), int(time.time()), s.user))
    return {"ok": True}


@keys_router.get("/people")
def people(s: auth.Session = KEYS):
    rows = kconn().execute("SELECT u.name, k.pub FROM users u LEFT JOIN cal_keys k ON k.user = u.name "
                           "WHERE u.role = 'user' AND u.kind = 'person' ORDER BY u.name").fetchall()
    return {"people": [{"name": r["name"], "pub": r["pub"], "me": r["name"] == s.user} for r in rows]}


@keys_router.get("/devices")
def devices(s: auth.Session = KEYS):
    return {"devices": _devices(kconn(), s.user)}


@keys_router.delete("/devices/{dev_id}")
def revoke_device(dev_id: str, request: Request, s: auth.Session = KEYS):
    """Remove a paired device: it is logged out everywhere and can't fetch anything any more."""
    c = kconn()
    r = c.execute("UPDATE devices SET revoked_at = ? WHERE person = ? AND id = ? AND revoked_at IS NULL",
                  (int(time.time()), s.user, dev_id))
    if not r.rowcount:
        raise HTTPException(404, "Gerät nicht gefunden.")
    c.execute("DELETE FROM sessions WHERE user = ? AND device = ?", (s.user, dev_id))
    db.log_event("admin_action", s.user, auth.client_ip(request), f"Gerät {dev_id} entfernt")
    return {"ok": True}


def _pair(c, code: str, person: str):
    code = (code or "").strip().upper()
    r = c.execute("SELECT * FROM key_pairs WHERE code = ? AND person = ?", (code, person)).fetchone()
    if r is None or r["created_at"] < time.time() - PAIR_TTL:
        raise HTTPException(404, "Code unbekannt oder abgelaufen.")
    return r


@keys_router.post("/pair")
def pair_start(body: PairIn, s: auth.Session = PAIRING):
    """New device: leaves its one-time public key and gets a short code (shown as QR) for an already paired device."""
    c = kconn()
    c.execute("DELETE FROM key_pairs WHERE created_at < ?", (int(time.time()) - PAIR_TTL,))
    # the page was opened again and again on this device: its oldest code makes room (only the shown one counts)
    c.execute("DELETE FROM key_pairs WHERE code IN (SELECT code FROM key_pairs WHERE person = ? AND req_token = ? "
              "ORDER BY created_at DESC, rowid DESC LIMIT -1 OFFSET ?)", (s.user, auth._th(s.token), MAX_PENDING_PAIRS - 2))
    if c.execute("SELECT COUNT(*) FROM key_pairs WHERE person = ?", (s.user,)).fetchone()[0] >= MAX_PENDING_PAIRS:
        raise HTTPException(429, "Zu viele offene Kopplungen – bitte 10 Minuten warten.")
    d = _device(body.device)
    if not d["pub"]:
        raise HTTPException(400, "Gerät ohne Schlüssel.")
    code = "".join(secrets.choice(PAIR_ALPHABET) for _ in range(8))
    c.execute("INSERT INTO key_pairs (code, person, req_token, device, created_at) VALUES (?,?,?,?,?)",
              (code, s.user, auth._th(s.token), json.dumps(d), int(time.time())))
    return {"code": code, "expires_in": PAIR_TTL}


@keys_router.get("/pair/{code}")
def pair_info(code: str, s: auth.Session = KEYS):
    r = _pair(kconn(), code, s.user)
    return {"code": r["code"], "device": json.loads(r["device"]), "approved": r["wrap"] is not None}


@keys_router.post("/pair/{code}/approve")
def pair_approve(code: str, body: WrapIn, request: Request, s: auth.Session = KEYS):
    c = kconn()
    r = _pair(c, code, s.user)
    if r["req_token"] == auth._th(s.token):
        raise HTTPException(403, "Bitte auf einem anderen, schon gekoppelten Gerät freigeben.")
    c.execute("UPDATE key_pairs SET wrap = ? WHERE code = ?", (_b64(body.wrap, 1024), r["code"]))
    db.log_event("admin_action", s.user, auth.client_ip(request), "Gerät gekoppelt")
    return {"ok": True}


@keys_router.get("/pair/{code}/result")
def pair_result(code: str, s: auth.Session = PAIRING):
    """New device picks up its wrapped master key once; then the pairing is gone and the device is listed."""
    from .routes_calendar import tx   # noqa: PLC0415
    c = kconn()
    r = _pair(c, code, s.user)
    if r["req_token"] != auth._th(s.token):
        raise HTTPException(404, "Code unbekannt oder abgelaufen.")
    if r["wrap"] is None:
        return {"waiting": True}
    with tx(c):
        c.execute("DELETE FROM key_pairs WHERE code = ?", (r["code"],))
        _add_device(c, s.user, json.loads(r["device"]), s.token)
    return {"wrap": r["wrap"]}


# ---------------------------------------------------------------- new master key (a device that can still open the key)
@keys_router.post("/rekey/challenge")
def rekey_challenge(s: auth.Session = KEYS):
    """One-time server key: the device proves it holds the person's private key (ECDH) without sending it."""
    from cryptography.hazmat.primitives.asymmetric import ec   # noqa: PLC0415
    from cryptography.hazmat.primitives.serialization import Encoding, PublicFormat   # noqa: PLC0415
    from .e2ecrypto import b64   # noqa: PLC0415
    c = kconn()
    if not _keys(c, s.user):
        raise HTTPException(404, "Noch kein BCC-Schlüssel eingerichtet.")
    now = int(time.time())
    k = ec.generate_private_key(ec.SECP256R1())
    cid = secrets.token_urlsafe(16)
    c.execute("DELETE FROM key_challenges WHERE created_at < ? OR id IN (SELECT id FROM key_challenges WHERE person = ? "
              "ORDER BY created_at DESC LIMIT -1 OFFSET 4)", (now - REKEY_TTL, s.user))
    c.execute("INSERT INTO key_challenges (id, person, eph_d, created_at) VALUES (?,?,?,?)",
              (cid, s.user, format(k.private_numbers().private_value, "064x"), now))
    return {"id": cid, "eph": b64(k.public_key().public_bytes(Encoding.X962, PublicFormat.UncompressedPoint))}


@keys_router.post("/rekey")
def rekey(body: RekeyIn, request: Request, s: auth.Session = KEYS):
    """New master key (and recovery code) for the same key pair: the private key gets sealed again. Devices that only
    know the old master key must pair again. Needs the answer to a fresh challenge (proof of the private key)."""
    import hmac   # noqa: PLC0415
    from cryptography.hazmat.primitives.asymmetric import ec   # noqa: PLC0415
    from .e2ecrypto import b64, hkdf, unb64   # noqa: PLC0415
    from .routes_calendar import _kdf   # noqa: PLC0415
    from .routes_store import conn as store, keep_old_code   # noqa: PLC0415
    c = kconn()
    priv, rc, kdf = _b64(body.priv, 1024), _b64(body.mk_rc, 1024), _kdf(body.kdf)
    # one use, also when the answer is wrong (atomic: two requests with the same id can't both get it)
    r = c.execute("DELETE FROM key_challenges WHERE id = ? RETURNING person, eph_d, created_at", (body.id,)).fetchone()
    old = _keys(c, s.user)
    if not r or r["person"] != s.user or r["created_at"] < time.time() - REKEY_TTL or not old:
        raise HTTPException(403, "Bestätigung abgelaufen – bitte noch einmal.")
    eph = ec.derive_private_key(int(r["eph_d"], 16), ec.SECP256R1())
    pub = ec.EllipticCurvePublicKey.from_encoded_point(ec.SECP256R1(), unb64(old["pub"]))
    want = b64(hkdf(eph.exchange(ec.ECDH(), pub), "bcc-rekey-v1:" + body.id))
    if not hmac.compare_digest(want, body.proof):
        raise HTTPException(403, "Dieses Gerät hat den BCC-Schlüssel nicht.")
    keep_old_code(store(), s.user, old["kdf"])
    c.execute("UPDATE cal_keys SET priv = ?, mk_rc = ?, kdf = ?, updated_at = ? WHERE user = ? AND pub = ?",
              (priv, rc, kdf, int(time.time()), s.user, old["pub"]))
    db.log_event("admin_action", s.user, auth.client_ip(request), "BCC-Schlüssel neu gesichert (neuer Wiederherstellungs-Code)")
    return {"ok": True}
