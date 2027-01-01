"""API for the BCC calendar app: /api/calendar/*

End-to-end encrypted: the server never sees titles, times, places or calendar names. It stores
  * per person: public key (readable, for sharing) + the private key and master key, encrypted on the phone
  * per calendar: an encrypted block (name, color) and, per member, the calendar key wrapped for that member
  * per event: an encrypted block, who changed it last and a change number (seq) for syncing
and decides who may see what. Restricted login like the photo API (session type "calendar").
For reminders on devices whose calendar is closed it also stores when something rings there, see push.py.
"""
import base64
import re
import time
from contextlib import contextmanager

from cryptography.hazmat.primitives.asymmetric import ec
from fastapi import APIRouter, HTTPException, Request
from pydantic import BaseModel

from . import auth, db, push
from .routes_alerts import only_here

router = APIRouter(prefix="/api/calendar", tags=["calendar"])
# the calendar app (bearer token) and the NAS website (its cookie: "nas" first) - both decrypt only on the device
CAL = auth.session_for(("nas", "calendar"))

TRASH_DAYS = 30
MAX_BLOB = 64 * 1024            # one encrypted event / calendar block (base64url text)
MAX_WRAP = 1024                 # wrapped keys
MAX_CALENDARS = 200             # calendars a person can own
ID_RE = re.compile(r"^[A-Za-z0-9_-]{8,64}\Z")
B64_RE = re.compile(r"^[A-Za-z0-9_-]+={0,2}\Z")
ROLES = ("reader", "editor")

SCHEMA = """
CREATE TABLE IF NOT EXISTS cal_keys (
    user        TEXT PRIMARY KEY REFERENCES users(name) ON DELETE CASCADE,
    pub         TEXT NOT NULL,        -- P-256 public key (raw, base64url) - readable for sharing
    priv        TEXT NOT NULL,        -- private key, AES-GCM with the master key (made on the phone)
    mk_pw       TEXT,                 -- master key wrapped with the calendar password (PBKDF2); NULL: keys made by
                                      -- device pairing (/api/keys, no password)
    mk_rc       TEXT,                 -- master key wrapped with the recovery code (NULL: not set up yet)
    kdf         TEXT,                 -- JSON: salts + rounds for both wraps
    updated_at  INTEGER NOT NULL
);
CREATE TABLE IF NOT EXISTS cal_calendars (
    id          TEXT PRIMARY KEY,
    owner       TEXT NOT NULL REFERENCES users(name) ON DELETE CASCADE,
    blob        TEXT NOT NULL,        -- name, color (encrypted with the calendar key)
    seq         INTEGER NOT NULL,
    created_at  INTEGER NOT NULL
);
CREATE TABLE IF NOT EXISTS cal_members (
    calendar    TEXT NOT NULL REFERENCES cal_calendars(id) ON DELETE CASCADE,
    user        TEXT NOT NULL REFERENCES users(name) ON DELETE CASCADE,
    role        TEXT NOT NULL CHECK (role IN ('owner', 'editor', 'reader')),
    key         TEXT NOT NULL,        -- calendar key wrapped for this member (ECIES with the member's public key)
    seq         INTEGER NOT NULL DEFAULT 0,   -- change number when the person got the calendar: who synced before that gets all of it
    PRIMARY KEY (calendar, user)
);
CREATE INDEX IF NOT EXISTS cal_members_user ON cal_members(user);
CREATE TABLE IF NOT EXISTS cal_events (
    id          TEXT PRIMARY KEY,
    calendar    TEXT NOT NULL REFERENCES cal_calendars(id) ON DELETE CASCADE,
    blob        TEXT NOT NULL,
    seq         INTEGER NOT NULL,
    by          TEXT NOT NULL,        -- who changed it last (the phone builds "Mama hat ... geändert" from it)
    deleted_at  INTEGER                -- in the trash since (kept 30 days, then removed)
);
CREATE INDEX IF NOT EXISTS cal_events_seq ON cal_events(calendar, seq);
CREATE TABLE IF NOT EXISTS cal_gone (
    id          TEXT NOT NULL,        -- event that was moved to another calendar ...
    calendar    TEXT NOT NULL REFERENCES cal_calendars(id) ON DELETE CASCADE,   -- ... from here: who can't see the other one loses it
    blob        TEXT NOT NULL,        -- as it was here
    seq         INTEGER NOT NULL,
    by          TEXT NOT NULL,
    at          INTEGER NOT NULL,     -- kept 30 days
    PRIMARY KEY (id, calendar)
);
CREATE INDEX IF NOT EXISTS cal_gone_seq ON cal_gone(calendar, seq);
CREATE TABLE IF NOT EXISTS cal_meta (
    k           TEXT PRIMARY KEY,
    v           INTEGER NOT NULL      -- 'seq': last change number, 'purged': highest number removed for good
);
-- whatever the way a person loses a calendar (unshared, left, deleted, its owner's account removed): nothing of it may ring any more on
-- the person's devices, and no list counts that was made before (their next sync makes new ones)
CREATE TRIGGER IF NOT EXISTS cal_push_lost AFTER DELETE ON cal_members BEGIN
    UPDATE cal_meta SET v = v + 1 WHERE k = 'seq';
    DELETE FROM cal_push_queue WHERE sent = 0 AND device IN (SELECT id FROM cal_push WHERE user = OLD.user);
    UPDATE cal_push SET fresh = 0, seq = (SELECT v FROM cal_meta WHERE k = 'seq') WHERE user = OLD.user;
END;
"""


def conn():
    c = db.conn()
    if getattr(conn, "_ready", None) != db.config.DB_PATH:
        with db.setup:
            c.executescript(SCHEMA)
            if any(r["notnull"] for r in c.execute("PRAGMA table_info(cal_keys)") if r["name"] == "mk_pw"):
                # 2026-11: keys without calendar password (device pairing) -> wraps become optional
                c.executescript("""
                    BEGIN;
                    CREATE TABLE cal_keys_new (user TEXT PRIMARY KEY REFERENCES users(name) ON DELETE CASCADE,
                        pub TEXT NOT NULL, priv TEXT NOT NULL, mk_pw TEXT, mk_rc TEXT, kdf TEXT, updated_at INTEGER NOT NULL);
                    INSERT INTO cal_keys_new SELECT user, pub, priv, mk_pw, mk_rc, kdf, updated_at FROM cal_keys;
                    DROP TABLE cal_keys;
                    ALTER TABLE cal_keys_new RENAME TO cal_keys;
                    COMMIT;""")
            if "seq" not in {r["name"] for r in c.execute("PRAGMA table_info(cal_members)")}:
                c.execute("ALTER TABLE cal_members ADD COLUMN seq INTEGER NOT NULL DEFAULT 0")
            conn._ready = db.config.DB_PATH
    return c


@contextmanager
def tx(c):
    """Write transaction. BEGIN IMMEDIATE serializes writers, so change numbers become visible in order
    (a reader at cursor N has every change <= N)."""
    c.execute("BEGIN IMMEDIATE")
    try:
        yield c
    except BaseException:
        c.execute("ROLLBACK")
        raise
    c.execute("COMMIT")


def _next_seq(c) -> int:
    return c.execute("INSERT INTO cal_meta (k, v) VALUES ('seq', 1) ON CONFLICT(k) DO UPDATE SET v = v + 1 RETURNING v").fetchone()["v"]


def _meta(c, k: str) -> int:
    r = c.execute("SELECT v FROM cal_meta WHERE k = ?", (k,)).fetchone()
    return r["v"] if r else 0


def _id(v: str) -> str:
    if not ID_RE.match(v or ""):
        raise HTTPException(400, "Ungültige Kennung.")
    return v


def _b64(v: str, limit: int, what: str = "Daten") -> str:
    if not v or len(v) > limit or not B64_RE.match(v):
        raise HTTPException(400 if len(v or "") <= limit else 413, f"Ungültige {what}.")
    try:
        base64.urlsafe_b64decode(v + "=" * (-len(v) % 4))
    except Exception:  # noqa: BLE001
        raise HTTPException(400, f"Ungültige {what}.")
    return v


def _role(c, calendar: str, user: str) -> str | None:
    r = c.execute("SELECT role FROM cal_members WHERE calendar = ? AND user = ?", (calendar, user)).fetchone()
    return r["role"] if r else None


def _need(c, calendar: str, user: str, *roles: str) -> str:
    role = _role(c, calendar, user)
    if role is None:
        raise HTTPException(404, "Kalender nicht gefunden.")
    if role not in roles:
        raise HTTPException(403, "Dafür fehlen dir die Rechte in diesem Kalender." if role != "reader" else "Diesen Kalender kannst du nur ansehen.")
    return role


def _person(c, name: str):
    return c.execute("SELECT name FROM users WHERE name = ? AND role = 'user' AND kind = 'person'", (name,)).fetchone()


def purge(now: int | None = None) -> int:
    """Remove events that are in the trash (or were moved away) for more than 30 days (housekeeping)."""
    c = conn()
    cutoff = (now or int(time.time())) - TRASH_DAYS * 86400
    r = c.execute("SELECT MAX(seq) AS m, COUNT(*) AS n FROM (SELECT seq FROM cal_events WHERE deleted_at IS NOT NULL AND deleted_at < ? "
                  "UNION ALL SELECT seq FROM cal_gone WHERE at < ?)", (cutoff, cutoff)).fetchone()
    if not r["n"]:
        return 0
    with tx(c):
        c.execute("DELETE FROM cal_events WHERE deleted_at IS NOT NULL AND deleted_at < ?", (cutoff,))
        c.execute("DELETE FROM cal_gone WHERE at < ?", (cutoff,))
        c.execute("INSERT INTO cal_meta (k, v) VALUES ('purged', ?) ON CONFLICT(k) DO UPDATE SET v = MAX(v, excluded.v)", (r["m"],))
    return r["n"]


# ---------------------------------------------------------------- login
class LoginIn(BaseModel):
    name: str
    password: str


@router.post("/login")
def login(body: LoginIn, request: Request):
    """Name + PIN (same as the NAS). The token only works for /api/calendar/*."""
    if request.headers.get("x-bcc-request") != "1":
        raise HTTPException(403, "Ungültige Anfrage.")
    ip = auth.client_ip(request)
    wait = auth.throttle.check(ip)
    if wait:
        raise HTTPException(429, f"Zu viele Fehlversuche. Bitte in {max(1, wait // 60)} Minute(n) erneut versuchen.")
    name = (body.name or "").strip().lower()
    row = db.conn().execute("SELECT role, kind FROM users WHERE name = ?", (name,)).fetchone()
    if row is None or row["role"] != "user" or row["kind"] == "device" or not auth.verify_user_pw(name, body.password):
        auth.throttle.fail(ip)
        db.log_event("login_failed", name[:40], ip, "calendar")
        raise HTTPException(401, "Benutzername oder PIN falsch.")
    auth.throttle.success(ip)
    token = auth.create_session(name, "calendar", ip, request.headers.get("user-agent", ""))
    db.log_event("login_ok", name, ip, "calendar")
    return {"user": name, "token": token}


@router.post("/logout")
def logout(s: auth.Session = CAL):
    auth.end_session(s.token)
    return {"ok": True}


# ---------------------------------------------------------------- keys
def _keys(c, user: str):
    r = c.execute("SELECT pub, priv, mk_pw, mk_rc, kdf, updated_at FROM cal_keys WHERE user = ?", (user,)).fetchone()
    return dict(r) if r else None


def _keep_old_code(user: str, kdf: str | None) -> None:
    from .routes_store import conn as store, keep_old_code   # noqa: PLC0415 - the locked folder's emergency copy
    keep_old_code(store(), user, kdf)


@router.get("/me")
def me(s: auth.Session = CAL):
    return {"user": s.user, "keys": _keys(conn(), s.user)}


class KeysIn(BaseModel):
    pub: str
    priv: str
    mk_pw: str
    mk_rc: str
    kdf: str
    reset: bool = False


def _kdf(v: str) -> str:
    if not v or len(v) > 1000:
        raise HTTPException(400, "Ungültige Schlüssel-Daten.")
    import json
    try:
        o = json.loads(v)
    except ValueError:
        raise HTTPException(400, "Ungültige Schlüssel-Daten.")
    if not isinstance(o, dict):
        raise HTTPException(400, "Ungültige Schlüssel-Daten.")
    return v


@router.put("/keys")
def set_keys(body: KeysIn, s: auth.Session = CAL):
    """First setup of the person's keys. With reset=true (password AND code lost): new keys, the old calendar
    keys can't be opened any more, so the person's own calendars are deleted and shared ones left."""
    c = conn()
    vals = (_b64(body.pub, 200, "Schlüssel-Daten"), _b64(body.priv, MAX_WRAP, "Schlüssel-Daten"),
            _b64(body.mk_pw, MAX_WRAP, "Schlüssel-Daten"), _b64(body.mk_rc, MAX_WRAP, "Schlüssel-Daten"), _kdf(body.kdf))
    old = _keys(c, s.user)
    if old and not body.reset:
        raise HTTPException(409, "Der Kalender ist für dieses Konto schon eingerichtet.")
    if old:
        from .routes_store import conn as store_conn   # noqa: PLC0415 - avoid an import cycle
        if store_conn().execute("SELECT 1 FROM space_members WHERE member = ?", (s.user,)).fetchone():
            # since 2026-11 this key opens the person's files as well: with a new one all of them would be lost
            raise HTTPException(409, "Mit neuen Schlüsseln wären alle deine Dateien auf dem NAS verloren. Bitte aktualisiere die Kalender-App.")
        _keep_old_code(s.user, old["kdf"])
    with tx(c):
        if old:
            c.execute("DELETE FROM cal_calendars WHERE owner = ?", (s.user,))
            c.execute("DELETE FROM cal_members WHERE user = ?", (s.user,))
            db.log_event("admin_action", s.user, None, "calendar keys reset")
        c.execute("INSERT INTO cal_keys (user, pub, priv, mk_pw, mk_rc, kdf, updated_at) VALUES (?,?,?,?,?,?,?) "
                  "ON CONFLICT(user) DO UPDATE SET pub=excluded.pub, priv=excluded.priv, mk_pw=excluded.mk_pw, "
                  "mk_rc=excluded.mk_rc, kdf=excluded.kdf, updated_at=excluded.updated_at", (s.user, *vals, int(time.time())))
    return {"ok": True}


class WrapsIn(BaseModel):
    mk_pw: str | None = None
    mk_rc: str | None = None
    kdf: str


@router.post("/keys/wraps")
def set_wraps(body: WrapsIn, s: auth.Session = CAL):
    """New calendar password and/or new recovery code: only the wrappings of the master key change."""
    c = conn()
    if not _keys(c, s.user):
        raise HTTPException(404, "Der Kalender ist noch nicht eingerichtet.")
    if not body.mk_pw and not body.mk_rc:
        raise HTTPException(400, "Nichts zu ändern.")
    kdf = _kdf(body.kdf)
    if body.mk_rc:
        _keep_old_code(s.user, _keys(c, s.user)["kdf"])
    with tx(c):
        if body.mk_pw:
            c.execute("UPDATE cal_keys SET mk_pw = ? WHERE user = ?", (_b64(body.mk_pw, MAX_WRAP, "Schlüssel-Daten"), s.user))
        if body.mk_rc:
            c.execute("UPDATE cal_keys SET mk_rc = ? WHERE user = ?", (_b64(body.mk_rc, MAX_WRAP, "Schlüssel-Daten"), s.user))
        c.execute("UPDATE cal_keys SET kdf = ?, updated_at = ? WHERE user = ?", (kdf, int(time.time()), s.user))
    return {"ok": True}


@router.get("/people")
def people(s: auth.Session = CAL):
    """Family members (persons) and their public key (null: calendar not set up yet - can't share with them)."""
    rows = conn().execute("SELECT u.name, k.pub FROM users u LEFT JOIN cal_keys k ON k.user = u.name "
                          "WHERE u.role = 'user' AND u.kind = 'person' ORDER BY u.name").fetchall()
    return {"people": [{"name": r["name"], "pub": r["pub"], "me": r["name"] == s.user} for r in rows]}


# ---------------------------------------------------------------- calendars
class CalendarIn(BaseModel):
    id: str
    blob: str
    key: str            # calendar key wrapped for the owner


class BlobIn(BaseModel):
    blob: str


class MemberIn(BaseModel):
    role: str
    key: str            # calendar key wrapped for that member


def _calendar(c, cid: str, user: str) -> dict:
    r = c.execute("SELECT c.id, c.owner, c.blob, c.seq, m.role, m.key FROM cal_calendars c "
                  "JOIN cal_members m ON m.calendar = c.id AND m.user = ? WHERE c.id = ?", (user, cid)).fetchone()
    members = c.execute("SELECT user, role FROM cal_members WHERE calendar = ? ORDER BY role = 'owner' DESC, user", (cid,)).fetchall()
    return {**dict(r), "members": [dict(m) for m in members]}


@router.post("/calendars")
def create_calendar(body: CalendarIn, s: auth.Session = CAL):
    c = conn()
    cid = _id(body.id)
    blob, key = _b64(body.blob, MAX_BLOB, "Kalender-Daten"), _b64(body.key, MAX_WRAP, "Schlüssel-Daten")
    if not _keys(c, s.user):
        raise HTTPException(409, "Bitte zuerst den Kalender einrichten.")
    if c.execute("SELECT COUNT(*) AS n FROM cal_calendars WHERE owner = ?", (s.user,)).fetchone()["n"] >= MAX_CALENDARS:
        raise HTTPException(400, f"Höchstens {MAX_CALENDARS} Kalender.")
    if c.execute("SELECT 1 FROM cal_calendars WHERE id = ?", (cid,)).fetchone():
        if _role(c, cid, s.user) == "owner":            # repeated request (offline queue): fine
            return _calendar(c, cid, s.user)
        raise HTTPException(409, "Diese Kennung ist schon vergeben.")
    with tx(c):
        seq = _next_seq(c)
        c.execute("INSERT INTO cal_calendars (id, owner, blob, seq, created_at) VALUES (?,?,?,?,?)", (cid, s.user, blob, seq, int(time.time())))
        c.execute("INSERT INTO cal_members (calendar, user, role, key, seq) VALUES (?,?,?,?,?)", (cid, s.user, "owner", key, seq))
    return _calendar(c, cid, s.user)


@router.put("/calendars/{cid}")
def update_calendar(cid: str, body: BlobIn, s: auth.Session = CAL):
    c = conn()
    _need(c, _id(cid), s.user, "owner")
    with tx(c):
        c.execute("UPDATE cal_calendars SET blob = ?, seq = ? WHERE id = ?", (_b64(body.blob, MAX_BLOB, "Kalender-Daten"), _next_seq(c), cid))
    return _calendar(c, cid, s.user)


@router.delete("/calendars/{cid}")
def delete_calendar(cid: str, s: auth.Session = CAL):
    """Owner: delete the calendar with all events. Member: leave it."""
    c = conn()
    role = _need(c, _id(cid), s.user, "owner", "editor", "reader")
    with tx(c):
        if role == "owner":
            c.execute("DELETE FROM cal_calendars WHERE id = ?", (cid,))
        else:
            c.execute("DELETE FROM cal_members WHERE calendar = ? AND user = ?", (cid, s.user))
    return {"ok": True, "left": role != "owner"}


@router.put("/calendars/{cid}/members/{user}")
def share(cid: str, user: str, body: MemberIn, s: auth.Session = CAL):
    c = conn()
    _need(c, _id(cid), s.user, "owner")
    user = (user or "").strip().lower()
    if body.role not in ROLES:
        raise HTTPException(400, "Rolle muss „reader“ oder „editor“ sein.")
    if user == s.user:
        raise HTTPException(400, "Du bist schon Besitzer dieses Kalenders.")
    if not _person(c, user):
        raise HTTPException(404, "Diese Person gibt es nicht.")
    if not _keys(c, user):
        raise HTTPException(409, f"{user} hat den Kalender noch nicht eingerichtet.")
    key = _b64(body.key, MAX_WRAP, "Schlüssel-Daten")
    with tx(c):
        seq = _next_seq(c)
        c.execute("INSERT INTO cal_members (calendar, user, role, key, seq) VALUES (?,?,?,?,?) "
                  "ON CONFLICT(calendar, user) DO UPDATE SET role = excluded.role, key = excluded.key", (cid, user, body.role, key, seq))
        c.execute("UPDATE cal_calendars SET seq = ? WHERE id = ?", (seq, cid))
    return _calendar(c, cid, s.user)


@router.delete("/calendars/{cid}/members/{user}")
def unshare(cid: str, user: str, s: auth.Session = CAL):
    c = conn()
    _need(c, _id(cid), s.user, "owner")
    user = (user or "").strip().lower()
    if user == s.user:
        raise HTTPException(400, "Den Besitzer kann man nicht entfernen.")
    with tx(c):
        c.execute("DELETE FROM cal_members WHERE calendar = ? AND user = ?", (cid, user))
        c.execute("UPDATE cal_calendars SET seq = ? WHERE id = ?", (_next_seq(c), cid))
    return _calendar(c, cid, s.user)


# ---------------------------------------------------------------- events
class EventIn(BaseModel):
    calendar: str
    blob: str
    base: int | None = None     # seq the phone changed; another seq on the server -> 409 (someone else was faster)


def _event(r) -> dict:
    return {"id": r["id"], "calendar": r["calendar"], "blob": r["blob"], "seq": r["seq"], "by": r["by"], "deleted": r["deleted_at"] is not None}


@router.get("/sync")
def sync(since: int = 0, calendar: str | None = None, s: auth.Session = CAL):
    """All calendars of the person (always complete) and the event changes after `since` (or of one calendar, from 0).
    A calendar the person got after `since` comes with all its events. moved=true: the event is now in a calendar the person can't see.
    reset=true: `since` is older than removed trash entries - throw the local copy away and start from 0.
    push: devices of the person that need a new list of reminders (see push.py), only if there are any."""
    c = conn()
    cursor = _meta(c, "seq")        # first of all: what changes from here on has a higher number and comes with the next sync
    cals = {r["calendar"]: r["seq"] for r in c.execute("SELECT calendar, seq FROM cal_members WHERE user = ?", (s.user,))}
    if since and since < _meta(c, "purged"):
        return {"reset": True, "cursor": cursor, "calendars": [], "events": []}
    if calendar and _id(calendar) not in cals:
        raise HTTPException(404, "Kalender nicht gefunden.")
    events = []
    for cid in ([calendar] if calendar else cals):
        part = (cid, 0 if cals[cid] > since else since, cursor)
        events += [_event(r) for r in c.execute("SELECT * FROM cal_events WHERE calendar = ? AND seq > ? AND seq <= ?", part)]
        events += [{**{k: r[k] for k in ("id", "calendar", "blob", "seq", "by")}, "deleted": True, "moved": True} for r in c.execute(
            "SELECT * FROM cal_gone g WHERE calendar = ? AND seq > ? AND seq <= ? AND NOT EXISTS (SELECT 1 FROM cal_events e "
            "JOIN cal_members m ON m.calendar = e.calendar WHERE e.id = g.id AND m.user = ?)", (*part, s.user))]
    events.sort(key=lambda e: e["seq"])
    out = {"reset": False, "cursor": cursor, "calendars": [_calendar(c, x, s.user) for x in cals], "events": events}
    needs = None if calendar else push.needs(c, s.user)
    return {**out, "push": needs} if needs else out


@router.put("/events/{eid}")
def put_event(eid: str, body: EventIn, s: auth.Session = CAL):
    """Create, change, move to another calendar or restore from the trash."""
    c = conn()
    eid, cal = _id(eid), _id(body.calendar)
    blob = _b64(body.blob, MAX_BLOB, "Termin-Daten")
    _need(c, cal, s.user, "owner", "editor")
    with tx(c):
        old = c.execute("SELECT * FROM cal_events WHERE id = ?", (eid,)).fetchone()
        if old is not None:
            if _role(c, old["calendar"], s.user) not in ("owner", "editor"):
                raise HTTPException(403 if _role(c, old["calendar"], s.user) else 404,
                                    "Diesen Termin kannst du nicht ändern." if _role(c, old["calendar"], s.user) else "Termin nicht gefunden.")
            if body.base is not None and body.base != old["seq"]:
                raise HTTPException(409, {"message": f"Der Termin wurde inzwischen von {old['by']} geändert.", "event": _event(old)})
        seq = _next_seq(c)
        c.execute("DELETE FROM cal_gone WHERE id = ? AND calendar = ?", (eid, cal))
        if old is not None and old["calendar"] != cal:
            c.execute("INSERT OR REPLACE INTO cal_gone (id, calendar, blob, seq, by, at) VALUES (?,?,?,?,?,?)",
                      (eid, old["calendar"], old["blob"], seq, s.user, int(time.time())))
        c.execute("INSERT INTO cal_events (id, calendar, blob, seq, by, deleted_at) VALUES (?,?,?,?,?,NULL) "
                  "ON CONFLICT(id) DO UPDATE SET calendar=excluded.calendar, blob=excluded.blob, seq=excluded.seq, by=excluded.by, deleted_at=NULL",
                  (eid, cal, blob, seq, s.user))
    return {"id": eid, "seq": seq}


@router.delete("/events/{eid}")
def delete_event(eid: str, s: auth.Session = CAL):
    """Into the trash: the encrypted block stays 30 days (restore = PUT again), then it is removed for good."""
    c = conn()
    old = c.execute("SELECT * FROM cal_events WHERE id = ?", (_id(eid),)).fetchone()
    if old is None or _role(c, old["calendar"], s.user) is None:
        raise HTTPException(404, "Termin nicht gefunden.")
    _need(c, old["calendar"], s.user, "owner", "editor")
    if old["deleted_at"] is not None:
        return {"id": eid, "seq": old["seq"]}
    with tx(c):
        seq = _next_seq(c)
        c.execute("UPDATE cal_events SET deleted_at = ?, seq = ?, by = ? WHERE id = ?", (int(time.time()), seq, s.user, eid))
    return {"id": eid, "seq": seq}


# ---------------------------------------------------------------- reminders on devices whose calendar is closed (push.py)
class DeviceIn(BaseModel):
    name: str = ""
    endpoint: str       # address at the push service of the browser maker
    p256dh: str         # the browser's keys for the encryption on the way
    auth: str
    card: str           # sealed for the person's own devices: key, time zone, hidden calendars


class ItemIn(BaseModel):
    id: str
    at: int             # rings then (ms, UTC)
    exp: int            # pointless after that
    box: str            # sealed for the device


class ListIn(BaseModel):
    seq: int            # cursor of the sync the list was made from
    rev: int
    start: int          # complete for everything that rings after start
    until: int
    items: list[ItemIn]


class TestIn(BaseModel):
    id: str
    box: str


class FlushIn(BaseModel):
    until: int          # seconds


_tests: dict[str, float] = {}


def _short(v: str) -> str:
    """Id of a reminder: goes along with the message as its topic, there 32 characters are the limit."""
    if len(_id(v)) > 32:
        raise HTTPException(400, "Ungültige Kennung.")
    return v


def _own_device(c, did: str, user: str):
    d = c.execute("SELECT * FROM cal_push WHERE id = ? AND user = ?", (_id(did), user)).fetchone()
    if d is None:
        raise HTTPException(404, "Auf diesem Gerät sind keine Erinnerungen eingeschaltet.")
    return d


@router.get("/push")
def push_devices(s: auth.Session = CAL):
    """The server's public key (a browser needs it to sign up) and the devices of the person that ring."""
    c = conn()
    return {"key": push.public_key(), "devices": [
        {"id": d["id"], "name": d["name"], "here": d["session"] == auth._th(s.token), "created_at": d["created_at"], "waiting": d["n"],
         "until": d["until"], "error": d["error"]}
        for d in c.execute("SELECT d.*, (SELECT COUNT(*) FROM cal_push_queue WHERE device = d.id AND sent = 0) AS n "
                           "FROM cal_push d WHERE user = ? ORDER BY created_at, id", (s.user,))]}


@router.put("/push/{did}")
def push_register(did: str, body: DeviceIn, s: auth.Session = CAL):
    """Switch the reminders on for the browser that asks (or renew what the server knows about it). They hang on its sign-in:
    signing out, here or in the Verwaltung, switches them off."""
    c = conn()
    did = _id(did)
    if not push.address(body.endpoint):
        raise HTTPException(400, "Den Dienst für Mitteilungen dieses Browsers kennt der Server nicht.")
    p256dh, secret = _b64(body.p256dh, 200, "Schlüssel-Daten"), _b64(body.auth, 100, "Schlüssel-Daten")
    try:
        ec.EllipticCurvePublicKey.from_encoded_point(ec.SECP256R1(), push.unb64(p256dh.rstrip("=")))
    except ValueError:
        raise HTTPException(400, "Ungültige Schlüssel-Daten.")
    if len(push.unb64(secret.rstrip("="))) != 16:
        raise HTTPException(400, "Ungültige Schlüssel-Daten.")
    card = _b64(body.card, push.MAX_CARD, "Geräte-Daten")
    name = re.sub(r"[^\w .·-]", "", body.name)[:60] or "Browser"
    try:
        with tx(c):
            d = push.register(c, did, s.user, auth._th(s.token), name, body.endpoint, p256dh.rstrip("="), secret.rstrip("="), card)
    except push.Refused as e:
        raise HTTPException(*e.args)
    # key: a browser that signed up with another one (server set up anew) notices it and signs up again
    return {"id": did, "rev": d["rev"], "fresh": bool(d["fresh"]), "key": push.public_key()}


@router.delete("/push/{did}")
def push_remove(did: str, s: auth.Session = CAL):
    conn().execute("DELETE FROM cal_push WHERE id = ? AND user = ?", (_id(did), s.user))
    return {"ok": True}


@router.put("/push/{did}/list")
def push_list(did: str, body: ListIn, s: auth.Session = CAL):
    """What rings when on one device of the person, made by any of the person's devices. An older state never replaces a newer one."""
    c = conn()
    if len(body.items) > push.MAX_ITEMS:
        raise HTTPException(413, f"Höchstens {push.MAX_ITEMS} Erinnerungen.")
    for i in body.items:
        _short(i.id)
        _b64(i.box, push.MAX_BOX)
    try:
        with tx(c):
            n = push.replace(c, _own_device(c, did, s.user), min(body.seq, _meta(c, "seq")), body.rev, body.start, body.until, body.items)
    except push.Refused as e:
        raise HTTPException(*e.args)
    push.sender.wake.set()
    return {"waiting": n}


@router.post("/push/{did}/test")
def push_test(did: str, body: TestIn, s: auth.Session = CAL):
    """A reminder to try it out, right now and the real way: server -> push service -> device."""
    c = conn()
    d = _own_device(c, did, s.user)
    now = push.ms()
    if now - _tests.get(did, 0) < 5000:
        raise HTTPException(429, "Bitte warte ein paar Sekunden.")
    _tests[did] = now
    status, _ = push.post(d, {"id": _short(body.id), "at": now, "exp": now + push.HOUR, "box": _b64(body.box, push.MAX_BOX)}, 3600, body.id)
    if 200 <= status < 300:
        c.execute("UPDATE cal_push SET error = '' WHERE id = ?", (did,))
        return {"ok": True}
    if push.sender.gone(c, did, status):
        _tests.pop(did, None)                # the browser signs up anew and tries again at once
        raise HTTPException(410, "Dieses Gerät ist für Mitteilungen nicht mehr angemeldet. Schalte die Erinnerungen aus und wieder ein.")
    if not status or status == 429 or status >= 500:
        raise HTTPException(503, "Der Dienst für Mitteilungen ist gerade nicht erreichbar. Hat der Server Internet? Versuche es später noch einmal.")
    raise HTTPException(503, f"Der Dienst für Mitteilungen hat die Probe abgelehnt (Antwort {status}). Schalte die Erinnerungen aus und wieder ein.")


@router.post("/push/flush")
def push_flush(body: FlushIn, request: Request):
    """The server is about to switch itself off (bcc-remind): send now what would ring until it is back."""
    only_here(request)
    now = push.ms()
    sent, left = push.sender.deliver(upto=min(body.until * 1000, now + 26 * push.HOUR), seconds=20)
    return {"sent": sent, "left": left}
