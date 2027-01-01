"""VPN profiles (FRITZ!Box WireGuard) handed to the BCC app, so nobody has to scan a QR code on the phone.

Flow: the admin creates a connection per device in the FRITZ!Box, uploads its config file in the administration and
assigns it to a person. The BCC app of that person picks it up once (only from the home network) and the
server deletes it right away. The FRITZ!Box stays the only place where VPN access is granted or revoked -
the server never gets the FRITZ!Box password.

While waiting, the config (it contains the device's private key) is stored encrypted with /etc/bcc/vpn-key
(stdlib only: HMAC-SHA256 as keystream + HMAC-SHA256 tag, encrypt-then-MAC).
"""
import base64
import hashlib
import hmac
import ipaddress
import re
import secrets
import sqlite3
import time

from fastapi import APIRouter, HTTPException, Request
from pydantic import BaseModel

from . import auth, config, db, netconf

admin = APIRouter(prefix="/api/admin/vpn", tags=["vpn"])
router = APIRouter(prefix="/api/nas/vpn", tags=["vpn"])
ADMIN = auth.session_for("admin")
NAS = auth.session_for("nas")
HOME_NET = netconf.LAN
B64KEY = re.compile(r"^[A-Za-z0-9+/]{42}[AEIMQUYcgkosw048]=\Z")


# ---------------------------------------------------------------- encryption at rest
def _keys() -> tuple[bytes, bytes]:
    try:
        with open(config.VPN_KEY, "rb") as f:
            raw = f.read().strip()
    except OSError:
        raw = b""
    if len(raw) < 32:
        raise HTTPException(503, "The key for VPN access is missing on the server (install an update).")
    return (hmac.new(raw, b"bcc-vpn-enc", hashlib.sha256).digest(), hmac.new(raw, b"bcc-vpn-mac", hashlib.sha256).digest())


def _stream(key: bytes, nonce: bytes, n: int) -> bytes:
    out = bytearray()
    i = 0
    while len(out) < n:
        out += hmac.new(key, nonce + i.to_bytes(8, "big"), hashlib.sha256).digest()
        i += 1
    return bytes(out[:n])


def seal(text: str) -> str:
    ek, mk = _keys()
    nonce = secrets.token_bytes(16)
    data = text.encode()
    ct = bytes(a ^ b for a, b in zip(data, _stream(ek, nonce, len(data))))
    tag = hmac.new(mk, nonce + ct, hashlib.sha256).digest()
    return base64.b64encode(nonce + tag + ct).decode()


def unseal(blob: str) -> str:
    ek, mk = _keys()
    raw = base64.b64decode(blob)
    nonce, tag, ct = raw[:16], raw[16:48], raw[48:]
    if not hmac.compare_digest(tag, hmac.new(mk, nonce + ct, hashlib.sha256).digest()):
        raise HTTPException(500, "This VPN access is damaged. Please upload it again in the administration.")
    return bytes(a ^ b for a, b in zip(ct, _stream(ek, nonce, len(ct)))).decode()


# ---------------------------------------------------------------- checking an uploaded config
def parse(text: str) -> dict:
    """Minimal check of a WireGuard config (wg-quick format of the FRITZ!Box). Returns endpoint + warning."""
    if not text or len(text) > 4000:
        raise HTTPException(400, "This is not a WireGuard file of a FRITZ!Box.")
    sec, seen = None, {}
    for line in text.replace("\r", "").split("\n"):
        line = line.split("#", 1)[0].strip()
        if not line:
            continue
        if line.startswith("["):
            sec = line.strip("[]").strip().lower()
            continue
        if "=" in line and sec in ("interface", "peer"):
            k, v = line.split("=", 1)
            seen.setdefault(f"{sec}.{k.strip().lower()}", v.strip())
    if not B64KEY.match(seen.get("interface.privatekey", "")) or not seen.get("interface.address"):
        raise HTTPException(400, "The device key is missing in the file. Is this the file for a single device?")
    if not B64KEY.match(seen.get("peer.publickey", "")):
        raise HTTPException(400, "The key of the FRITZ!Box is missing in the file.")
    ep = seen.get("peer.endpoint", "")
    host = ep.rsplit(":", 1)[0].strip("[]") if ":" in ep else ""
    if not host:
        raise HTTPException(400, "The address of the FRITZ!Box (Endpoint) is missing in the file.")
    warn = None
    try:
        ipaddress.ip_address(host)
        warn = (f"The file has a fixed IP address ({host}) instead of the MyFRITZ address. After the nightly change of the IP address "
                "it would stop working. Better set up MyFRITZ and create the connection again.")
    except ValueError:
        pass
    key = seen["interface.privatekey"]
    return {"endpoint": ep[:200], "warning": warn, "keyhash": hashlib.sha256(key.encode()).hexdigest()}


DUPLICATE = "This file has already been added."
POOL_MAX = 20


def _known(keyhash: str) -> bool:
    return db.conn().execute("SELECT 1 FROM vpn_profiles WHERE keyhash = ?", (keyhash,)).fetchone() is not None


# ---------------------------------------------------------------- administration
def _row(r) -> dict:
    return {"id": r["id"], "user": r["user"], "label": r["label"], "endpoint": r["endpoint"], "created_at": r["created_at"],
            "claimed_at": r["claimed_at"], "claimed_by": r["claimed_by"], "waiting": r["blob"] is not None,
            "pool": bool(r["pool"])}


@admin.get("")
def vpn_list(s: auth.Session = ADMIN):
    rows = db.conn().execute("SELECT * FROM vpn_profiles ORDER BY created_at DESC, id DESC").fetchall()
    left = db.conn().execute("SELECT COUNT(*) FROM vpn_profiles WHERE user IS NULL AND blob IS NOT NULL").fetchone()[0]
    return {"profiles": [_row(r) for r in rows], "pool_left": left}


class AddIn(BaseModel):
    user: str
    label: str
    config: str


@admin.post("")
def vpn_add(body: AddIn, request: Request, s: auth.Session = ADMIN):
    user = (body.user or "").strip().lower()
    row = db.conn().execute("SELECT kind FROM users WHERE name = ?", (user,)).fetchone()
    if row is None or row["kind"] == "device":
        raise HTTPException(400, "Unknown person.")
    label = " ".join((body.label or "").split())[:60]
    if not label:
        raise HTTPException(400, "Please enter a name, for example “Mum's phone”.")
    info = parse(body.config)
    if _known(info["keyhash"]):
        raise HTTPException(400, DUPLICATE)
    try:
        cur = db.conn().execute("INSERT INTO vpn_profiles (user, label, endpoint, blob, created_at, keyhash) VALUES (?,?,?,?,?,?)",
                                (user, label, info["endpoint"], seal(body.config.strip() + "\n"), int(time.time()), info["keyhash"]))
    except sqlite3.IntegrityError:
        raise HTTPException(400, DUPLICATE)
    db.log_event("admin_action", s.user, auth.client_ip(request), f"VPN access “{label}” added for {user}")
    return {"id": cur.lastrowid, "warning": info["warning"]}


class PoolFile(BaseModel):
    name: str
    config: str


class PoolIn(BaseModel):
    files: list[PoolFile]


@admin.post("/pool")
def vpn_pool(body: PoolIn, request: Request, s: auth.Session = ADMIN):
    """Many FRITZ!Box files at once as stock (no person): every new device takes one by itself."""
    if not body.files or len(body.files) > POOL_MAX:
        raise HTTPException(400, f"Please upload 1 to {POOL_MAX} files at a time.")
    added, errors, warnings, seen = 0, [], [], set()
    now = int(time.time())
    for f in body.files:
        name = (f.name or "")[:200]
        try:
            info = parse(f.config)
            if info["keyhash"] in seen or _known(info["keyhash"]):
                raise HTTPException(400, DUPLICATE)
        except HTTPException as e:
            errors.append({"name": name, "error": e.detail})
            continue
        seen.add(info["keyhash"])
        label = " ".join(re.sub(r"\.conf$", "", name, flags=re.I).split())[:60] or "Vorrat"
        try:
            db.conn().execute("INSERT INTO vpn_profiles (user, label, endpoint, blob, created_at, keyhash) VALUES (NULL,?,?,?,?,?)",
                              (label, info["endpoint"], seal(f.config.strip() + "\n"), now, info["keyhash"]))
        except sqlite3.IntegrityError:
            errors.append({"name": name, "error": DUPLICATE})
            continue
        added += 1
        if info["warning"] and info["warning"] not in warnings:
            warnings.append(info["warning"])
    if added:
        db.log_event("admin_action", s.user, auth.client_ip(request), f"{added} VPN accesses added as a reserve")
    return {"added": added, "errors": errors, "warnings": warnings}


@admin.post("/{pid}/delete")
def vpn_delete(pid: int, request: Request, s: auth.Session = ADMIN):
    r = db.conn().execute("SELECT label, user FROM vpn_profiles WHERE id = ?", (pid,)).fetchone()
    if r is None:
        raise HTTPException(404, "Not found.")
    db.conn().execute("DELETE FROM vpn_profiles WHERE id = ?", (pid,))
    db.log_event("admin_action", s.user, auth.client_ip(request), f"VPN access “{r['label']}” ({r['user'] or 'reserve'}) removed")
    return {"ok": True}


# ---------------------------------------------------------------- BCC app
def _take_from_stock(c, user: str, now: int, agent: str):
    """Oldest stock profile for a person (not a family device), at most one per hour. Returns the row or None."""
    kind = c.execute("SELECT kind FROM users WHERE name = ?", (user,)).fetchone()
    if kind is None or kind["kind"] != "person":
        return None
    for _ in range(3):   # another device may take the same one at the same moment: try the next
        r = c.execute("SELECT id, label, blob FROM vpn_profiles WHERE user IS NULL AND blob IS NOT NULL ORDER BY id LIMIT 1").fetchone()
        if r is None:
            return None
        # one statement: the hour check and taking it cannot be split by a second device of the same person
        if c.execute("UPDATE vpn_profiles SET user = ?, pool = 1, blob = NULL, claimed_at = ?, claimed_by = ? "
                     "WHERE id = ? AND user IS NULL AND blob IS NOT NULL AND NOT EXISTS ("
                     "SELECT 1 FROM vpn_profiles WHERE user = ? AND pool = 1 AND claimed_at > ?)",
                     (user, now, agent, r["id"], user, now - STOCK_PAUSE)).rowcount == 1:
            return r
        if c.execute("SELECT 1 FROM vpn_profiles WHERE user = ? AND pool = 1 AND claimed_at > ?",
                     (user, now - STOCK_PAUSE)).fetchone():
            return None   # already got one this hour
    return None


STOCK_PAUSE = 3600   # one profile from the stock per person and hour


@router.post("/claim")
def vpn_claim(request: Request, s: auth.Session = NAS):
    """The app of the logged-in person picks up its waiting VPN profile (oldest first). Only inside the home network."""
    try:
        home = ipaddress.ip_address(auth.client_ip(request)) in HOME_NET
    except ValueError:
        home = False
    if not home:
        return {"config": None}
    c = db.conn()
    now = int(time.time())
    agent = request.headers.get("user-agent", "")[:200]
    r = c.execute("SELECT id, label, blob FROM vpn_profiles WHERE user = ? AND blob IS NOT NULL ORDER BY id LIMIT 1",
                  (s.user,)).fetchone()
    if r is not None:
        # delete the secret at once - only one device can ever get it
        if c.execute("UPDATE vpn_profiles SET blob = NULL, claimed_at = ?, claimed_by = ? WHERE id = ? AND blob IS NOT NULL",
                     (now, agent, r["id"])).rowcount != 1:
            return {"config": None}
    else:
        r = _take_from_stock(c, s.user, now, agent)
        if r is None:
            return {"config": None}
    text = unseal(r["blob"])
    db.log_event("vpn_claimed", s.user, auth.client_ip(request), f"VPN access “{r['label']}” picked up")
    return {"config": text, "label": r["label"]}
