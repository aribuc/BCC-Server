"""End-to-end encrypted storage (/api/store/*): own files, phone backups, gallery and the family folder.

The server only sees encrypted blocks: names, photo data and contents are encrypted on the devices (design:
platform/docs/verschluesselung.md). It checks rights (space membership), limits and quota,
keeps the change feed, the trash and groups files with the same secret fingerprint (duplicates).

Spaces: "own:<person>" (only that person) and "family" (all persons + approved family devices).
A member is a person name or "dev:<name>" for a family device.
"album:<id>": a shared album (Gallerie Paket 3) - chosen persons only; its entries are links (nodes.src) to a photo
elsewhere, with the file key re-wrapped for the album and the encrypted chunks hardlinked. Shown only to clients
that ask with v=2 (older apps do not know `src`).
"""
import errno
import os
import re
import secrets
import time
from contextlib import contextmanager

from fastapi import APIRouter, HTTPException, Request
from fastapi.responses import FileResponse, Response
from pydantic import BaseModel, Field

from . import auth, config, db, quota

router = APIRouter(prefix="/api/store", tags=["store"])

PERSON_APPS = ("nas", "photos", "calendar", "pcsync")
STORE = auth.session_for(PERSON_APPS + ("dev",))

CHUNK = 4 * 1024 * 1024          # plaintext bytes per chunk
TAG = 16                         # AES-GCM tag
MAX_META = 22 * 1024             # base64url text of an encrypted meta block (~16 KB)
MAX_WRAP = 1024
MAX_THUMB = 512 * 1024
THUMB_SIZES = ("256", "1024")
MAX_SIZE = 256 * 1024 ** 3       # one file
FEED_LIMIT = 2000
HALF_UPLOAD_TTL = 24 * 3600
AHEAD = 10_000_000               # a device can be this far ahead of the change numbers (database from a backup)
PURGE_STEP = 500                 # items deleted for good per transaction
NODE_RE = re.compile(r"^[A-Za-z0-9_-]{16,64}$")
B64_RE = re.compile(r"^[A-Za-z0-9_-]+={0,2}$")
FP_RE = re.compile(r"^[A-Za-z0-9_-]{16,88}$")
DEVICE_RE = re.compile(r"^[A-Za-z0-9_-]{4,64}$")
PREF_RE = re.compile(r"^[a-z0-9-]{1,40}$")
MAX_PREF = 1024 * 1024  # "backup-skip" der Gallerie: eine SHA-256 je gesperrtem Foto, versiegelt

SCHEMA = """
CREATE TABLE IF NOT EXISTS spaces (
    id          TEXT PRIMARY KEY,     -- 'own:<person>' | 'family'
    pub         TEXT NOT NULL,        -- public part of the space key pair (server-side wrapping during the switch)
    created_by  TEXT NOT NULL,
    created_at  INTEGER NOT NULL
);
CREATE TABLE IF NOT EXISTS space_members (
    space       TEXT NOT NULL REFERENCES spaces(id) ON DELETE CASCADE,
    member      TEXT NOT NULL,        -- person name | 'dev:<name>'
    wrap        TEXT NOT NULL,        -- space key wrapped for this member (ECIES bcc-space-wrap-v1)
    granted_by  TEXT NOT NULL,
    created_at  INTEGER NOT NULL,
    PRIMARY KEY (space, member)
);
CREATE INDEX IF NOT EXISTS space_members_member ON space_members(member);
CREATE TABLE IF NOT EXISTS devices_pending (
    device      TEXT PRIMARY KEY,     -- family device account name
    pub         TEXT NOT NULL,
    requested_at INTEGER NOT NULL
);
CREATE TABLE IF NOT EXISTS nodes (
    id          TEXT PRIMARY KEY,     -- random, made by the device (also for folders)
    space       TEXT NOT NULL REFERENCES spaces(id),
    parent      TEXT,                 -- folder node in the same space, NULL = top level
    kind        TEXT NOT NULL CHECK (kind IN ('dir', 'file')),
    meta        TEXT NOT NULL,        -- AES-GCM(FK): name, times, photo data, plaintext SHA-256
    fkwrap      TEXT NOT NULL,        -- file key wrapped with the space key (rk) or its public key (pub)
    fkwrap_kind TEXT NOT NULL CHECK (fkwrap_kind IN ('rk', 'pub')),
    size        INTEGER NOT NULL DEFAULT 0,   -- plaintext size rounded up to 4 KiB
    chunks      INTEGER NOT NULL DEFAULT 0,
    got         INTEGER NOT NULL DEFAULT 0,   -- chunks received so far
    complete    INTEGER NOT NULL DEFAULT 0,   -- 1 = all chunks there (only then in the feed)
    fp          TEXT,                 -- HMAC(space fingerprint key, plaintext SHA-256): same content -> same fp
    by          TEXT NOT NULL,        -- who uploaded ("Hochgeladen von")
    created_at  INTEGER NOT NULL,
    updated_at  INTEGER NOT NULL,
    deleted_at  INTEGER,
    seq         INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS nodes_space_seq ON nodes(space, seq);
CREATE INDEX IF NOT EXISTS nodes_parent ON nodes(parent);
CREATE INDEX IF NOT EXISTS nodes_fp ON nodes(space, fp);
CREATE TABLE IF NOT EXISTS store_chunks (
    node        TEXT NOT NULL,
    n           INTEGER NOT NULL,
    PRIMARY KEY (node, n)
);
CREATE TABLE IF NOT EXISTS node_flags (
    person      TEXT NOT NULL,
    node        TEXT NOT NULL,
    favorite    INTEGER NOT NULL DEFAULT 0,
    archived    INTEGER NOT NULL DEFAULT 0,
    seq         INTEGER NOT NULL,
    PRIMARY KEY (person, node)
);
CREATE INDEX IF NOT EXISTS node_flags_node ON node_flags(node);     -- purge looks both up per item (big trash: 60x faster)
CREATE TABLE IF NOT EXISTS albums (
    id          TEXT PRIMARY KEY,
    owner       TEXT NOT NULL,
    space       TEXT NOT NULL REFERENCES spaces(id),
    meta        TEXT NOT NULL,        -- album name, encrypted with the space's name key
    shared      INTEGER NOT NULL DEFAULT 0,
    cover       TEXT,
    deleted_at  INTEGER,
    seq         INTEGER NOT NULL
);
CREATE TABLE IF NOT EXISTS album_items (
    album       TEXT NOT NULL REFERENCES albums(id) ON DELETE CASCADE,
    node        TEXT NOT NULL,
    added       INTEGER NOT NULL,
    PRIMARY KEY (album, node)
);
CREATE INDEX IF NOT EXISTS album_items_node ON album_items(node);
CREATE TABLE IF NOT EXISTS store_meta (
    k           TEXT PRIMARY KEY,     -- 'seq' | 'purged'
    v           INTEGER NOT NULL
);
CREATE TABLE IF NOT EXISTS store_left (     -- family files somebody took into the own files: the others drop them
    node        TEXT NOT NULL,
    space       TEXT NOT NULL,        -- where it was
    kind        TEXT NOT NULL,
    seq         INTEGER NOT NULL,
    at          INTEGER NOT NULL,     -- kept 30 days
    PRIMARY KEY (node, space)
);
CREATE INDEX IF NOT EXISTS store_left_seq ON store_left(space, seq);
CREATE TABLE IF NOT EXISTS lock_devices (   -- devices that may open 'locked:<person>' (space key wrapped per device)
    person      TEXT NOT NULL,
    id          TEXT NOT NULL,
    name        TEXT NOT NULL,
    pub         TEXT NOT NULL,
    wrap        TEXT,                 -- NULL = waiting for approval by another device
    created_at  INTEGER NOT NULL,
    PRIMARY KEY (person, id)
);
CREATE TABLE IF NOT EXISTS lock_meta (
    person      TEXT PRIMARY KEY,
    rc_wrap     TEXT,                 -- space key wrapped with the recovery code
    rc_kdf      TEXT,                 -- set = rc_wrap still belongs to an older code: how to derive that one's key
    renewed     INTEGER NOT NULL DEFAULT 0    -- 1 = set up anew once: every write has to name the key it was sealed for
);
CREATE TABLE IF NOT EXISTS store_prefs (    -- encrypted personal settings (opaque blobs)
    person      TEXT NOT NULL,
    k           TEXT NOT NULL,
    blob        TEXT NOT NULL,
    seq         INTEGER NOT NULL,
    PRIMARY KEY (person, k)
);
"""


def conn():
    c = db.conn()
    if getattr(conn, "_ready", None) != db.config.DB_PATH:
        with db.setup:
            c.executescript(SCHEMA)
            if "src" not in {r["name"] for r in c.execute("PRAGMA table_info(nodes)")}:
                c.execute("ALTER TABLE nodes ADD COLUMN src TEXT")       # shared album entry -> content of this node
            if "rc_kdf" not in {r["name"] for r in c.execute("PRAGMA table_info(lock_meta)")}:
                c.execute("ALTER TABLE lock_meta ADD COLUMN rc_kdf TEXT")
                c.execute("ALTER TABLE lock_meta ADD COLUMN renewed INTEGER NOT NULL DEFAULT 0")
            c.execute("CREATE INDEX IF NOT EXISTS nodes_src ON nodes(src)")
            conn._ready = db.config.DB_PATH
    return c


@contextmanager
def tx(c):
    """Write transaction; BEGIN IMMEDIATE keeps change numbers in commit order (same as the calendar)."""
    c.execute("BEGIN IMMEDIATE")
    try:
        yield c
    except BaseException:
        c.execute("ROLLBACK")
        raise
    c.execute("COMMIT")


def _seq(c) -> int:
    return c.execute("INSERT INTO store_meta (k, v) VALUES ('seq', 1) ON CONFLICT(k) DO UPDATE SET v = v + 1 RETURNING v").fetchone()["v"]


def _meta_v(c, k: str) -> int:
    r = c.execute("SELECT v FROM store_meta WHERE k = ?", (k,)).fetchone()
    return r["v"] if r else 0


# ---------------------------------------------------------------- helpers
def who(s: auth.Session) -> str:
    return f"dev:{s.user}" if s.app == "dev" else s.user


def _b64(v: str | None, limit: int, what: str = "Daten") -> str:
    if not v or not B64_RE.match(v):
        raise HTTPException(400, f"Ungültige {what}.")
    if len(v) > limit:
        raise HTTPException(413, f"{what} zu groß.")
    return v


def _nid(v: str) -> str:
    if not NODE_RE.match(v or ""):
        raise HTTPException(400, "Ungültige Kennung.")
    return v


def _is_member(c, space: str, member: str) -> bool:
    return c.execute("SELECT 1 FROM space_members WHERE space = ? AND member = ?", (space, member)).fetchone() is not None


def _need_member(c, space: str, member: str) -> None:
    if not _is_member(c, space, member):
        raise HTTPException(404, "Nicht gefunden.")   # 404: foreign spaces are not even visible


def _my_spaces(c, member: str, v2: int = 0) -> list[str]:
    return [r["space"] for r in c.execute("SELECT space FROM space_members WHERE member = ?", (member,))
            if v2 or not r["space"].startswith("album:")]


def _is_album(space: str) -> bool:
    return space.startswith("album:")


def _album_owner(c, space: str) -> str:
    r = c.execute("SELECT created_by FROM spaces WHERE id = ?", (space,)).fetchone()
    return r["created_by"] if r else ""


def _album_touch(c, space: str) -> None:
    """The album row of a shared album gets a new number (clients reload its item list)."""
    c.execute("UPDATE albums SET seq = ? WHERE id = ?", (_seq(c), space.split(":", 1)[1]))


def _tombstone(c, nid: str) -> None:
    """A shared album entry is gone for good at once: empty row (clients drop it, like a locked one), files away."""
    now = int(time.time())
    c.execute("UPDATE nodes SET meta = '', fkwrap = '', deleted_at = COALESCE(deleted_at, ?), updated_at = ?, seq = ? WHERE id = ?",
              (now, now, _seq(c), nid))
    c.execute("DELETE FROM album_items WHERE node = ?", (nid,))
    c.execute("DELETE FROM node_flags WHERE node = ?", (nid,))
    _remove_files(nid)


def _node(c, nid: str, member: str):
    r = c.execute("SELECT * FROM nodes WHERE id = ?", (_nid(nid),)).fetchone()
    if r is None or not _is_member(c, r["space"], member):
        raise HTTPException(404, "Nicht gefunden.")
    return r


def _node_out(r) -> dict:
    return {k: r[k] for k in ("id", "space", "parent", "kind", "meta", "fkwrap", "fkwrap_kind", "size", "chunks", "fp",
                              "by", "created_at", "updated_at", "deleted_at", "seq", "src")}


def _dir(nid: str) -> str:
    return os.path.join(config.STORE, nid[:2], nid)


def _remove_files(nid: str) -> None:
    d = _dir(nid)
    if os.path.isdir(d):
        for f in os.listdir(d):
            try:
                os.unlink(os.path.join(d, f))
            except OSError:
                pass
        try:
            os.rmdir(d)
        except OSError:
            pass


def _quota(c, space: str, incoming: int) -> None:
    if incoming <= 0:
        return
    if space == "family":
        quota.check("", quota.FAMILY, incoming)
    else:
        quota.check(space.split(":", 1)[1], "", incoming)


def _space_ok(space: str) -> str:
    if space == "family" or (space.startswith(("own:", "locked:")) and auth.NAME_RE.match(space.split(":", 1)[1])):
        return space
    if space.startswith("album:") and NODE_RE.match(space[6:]):
        return space
    raise HTTPException(400, "Unbekannter Bereich.")


# ---------------------------------------------------------------- spaces
class SpaceIn(BaseModel):
    id: str
    pub: str
    wrap: str


class GrantIn(BaseModel):
    member: str
    wrap: str


class PubIn(BaseModel):
    pub: str


@router.get("/spaces")
def spaces(locked: int = 0, v: int = 0, s: auth.Session = STORE):
    """My spaces with my wrapped space key, members, persons without access yet, waiting family devices.
    Shared albums (album:*) only for clients that ask with v=2, with their owner."""
    from .routes_keys import kconn   # noqa: PLC0415 - person public keys (cal_keys)
    c = kconn()
    conn()                           # on a new server this is the first request: creates the store's tables
    me = who(s)
    out = []
    for r in c.execute("SELECT s.id, s.pub, s.created_by, m.wrap FROM spaces s JOIN space_members m ON m.space = s.id "
                       "WHERE m.member = ? ORDER BY s.id", (me,)).fetchall():
        if r["id"].startswith("locked:"):       # the locked room: only when asked for, and never with a key
            if locked and s.app != "dev":
                out.append({"id": r["id"], "pub": r["pub"]})
            continue
        if _is_album(r["id"]) and v < 2:
            continue
        members = [m["member"] for m in c.execute("SELECT member FROM space_members WHERE space = ? ORDER BY member", (r["id"],))]
        item = {"id": r["id"], "pub": r["pub"], "wrap": r["wrap"], "members": members, "missing": [], "pending_devices": []}
        if _is_album(r["id"]):
            item["owner"] = r["created_by"]
        if r["id"] == "family":
            item["missing"] = [{"name": p["name"], "pub": p["pub"]} for p in c.execute(
                "SELECT u.name, k.pub FROM users u JOIN cal_keys k ON k.user = u.name WHERE u.role = 'user' "
                "AND u.kind = 'person' ORDER BY u.name") if p["name"] not in members]
            item["pending_devices"] = [{"name": d["device"], "pub": d["pub"], "requested_at": d["requested_at"]}
                                       for d in c.execute("SELECT * FROM devices_pending ORDER BY requested_at")]
        out.append(item)
    have = {r["id"] for r in c.execute("SELECT id FROM spaces")}
    creatable = [] if s.app == "dev" else [x for x in (f"own:{s.user}", "family") if x not in have]
    # "mode"/"migration": read by app versions from the changeover (2026-11); everybody uses the store since
    return {"spaces": out, "creatable": creatable, "mode": "store", "migration": []}


@router.post("/spaces")
def create_space(body: SpaceIn, request: Request, s: auth.Session = STORE):
    c = conn()
    sid = _space_ok(body.id)
    if s.app == "dev" or (sid != "family" and sid != f"own:{s.user}" and not _is_album(sid)):
        raise HTTPException(403, "Diesen Bereich kannst du nicht anlegen.")
    pub, wrap = _b64(body.pub, 200, "Schlüssel-Daten"), _b64(body.wrap, MAX_WRAP, "Schlüssel-Daten")
    now = int(time.time())
    with tx(c):
        if c.execute("SELECT 1 FROM spaces WHERE id = ?", (sid,)).fetchone():
            raise HTTPException(409, "Den Bereich gibt es schon.")
        c.execute("INSERT INTO spaces (id, pub, created_by, created_at) VALUES (?,?,?,?)", (sid, pub, s.user, now))
        c.execute("INSERT INTO space_members (space, member, wrap, granted_by, created_at) VALUES (?,?,?,?,?)",
                  (sid, s.user, wrap, s.user, now))
    db.log_event("admin_action", s.user, auth.client_ip(request), f"Verschlüsselter Bereich {sid} angelegt")
    return {"ok": True}


@router.post("/spaces/{space}/grant")
def grant(space: str, body: GrantIn, request: Request, s: auth.Session = STORE):
    """A member hands the space key to a person (with BCC key) or an approved family device."""
    from .routes_keys import kconn   # noqa: PLC0415
    c = kconn()
    conn()
    space = _space_ok(space)
    if space.startswith("locked:"):
        raise HTTPException(403, "Der gesperrte Ordner wird nur über die Geräte-Verwaltung freigegeben.")
    _need_member(c, space, who(s))
    member = (body.member or "").strip().lower()
    wrap = _b64(body.wrap, MAX_WRAP, "Schlüssel-Daten")
    if member.startswith("dev:"):
        if _is_album(space):
            raise HTTPException(403, "Geteilte Alben gibt es nur für Personen.")
        if space != "family" or not c.execute("SELECT 1 FROM devices_pending WHERE device = ?", (member[4:],)).fetchone():
            raise HTTPException(404, "Dieses Gerät wartet nicht auf Freischaltung.")
    else:
        if space != "family" and space != f"own:{member}" and not _is_album(space):
            raise HTTPException(403, "Eigene Dateien bleiben privat.")
        if not c.execute("SELECT 1 FROM cal_keys k JOIN users u ON u.name = k.user WHERE k.user = ? AND u.kind = 'person'",
                         (member,)).fetchone():
            raise HTTPException(404, "Diese Person hat noch keinen BCC-Schlüssel.")
    with tx(c):
        # never replace a member's key wrap: a member could otherwise lock another one out (clients only grant the missing)
        if not c.execute("INSERT INTO space_members (space, member, wrap, granted_by, created_at) VALUES (?,?,?,?,?) "
                         "ON CONFLICT(space, member) DO NOTHING", (space, member, wrap, s.user, int(time.time()))).rowcount:
            return {"ok": True, "existing": True}
        if member.startswith("dev:"):
            c.execute("DELETE FROM devices_pending WHERE device = ?", (member[4:],))
        if _is_album(space):     # the new member gets everything of the album through /changes
            for n in c.execute("SELECT id FROM nodes WHERE space = ?", (space,)).fetchall():
                c.execute("UPDATE nodes SET seq = ? WHERE id = ?", (_seq(c), n["id"]))
            _album_touch(c, space)
    db.log_event("admin_action", s.user, auth.client_ip(request), f"Zugang zu {space} für {member} freigegeben")
    return {"ok": True}


@router.delete("/spaces/{space}/members/{member}")
def remove_member(space: str, member: str, request: Request, s: auth.Session = STORE):
    """Shared album: the owner takes a person out, any other member leaves. The server refuses every later fetch."""
    c = conn()
    space, me = _space_ok(space), who(s)
    if not _is_album(space):
        raise HTTPException(400, "Nur aus geteilten Alben lassen sich Personen entfernen.")
    _need_member(c, space, me)
    owner = _album_owner(c, space)
    member = (member or "").strip().lower()
    if me != owner and member != me:
        raise HTTPException(403, "Nur wer das Album angelegt hat, kann Personen entfernen.")
    if member == owner:
        raise HTTPException(400, "Wer das Album angelegt hat, kann es nur löschen.")
    with tx(c):
        if not c.execute("DELETE FROM space_members WHERE space = ? AND member = ?", (space, member)).rowcount:
            raise HTTPException(404, "Diese Person ist nicht im Album.")
    db.log_event("admin_action", s.user, auth.client_ip(request), f"{member} aus {space} entfernt")
    return {"ok": True}


@router.get("/persons")
def persons(s: auth.Session = STORE):
    """Family persons with a BCC key (to share an album with), without me."""
    from .routes_keys import kconn   # noqa: PLC0415
    c = kconn()
    return {"persons": [{"name": p["name"], "pub": p["pub"]} for p in c.execute(
        "SELECT u.name, k.pub FROM users u JOIN cal_keys k ON k.user = u.name WHERE u.role = 'user' AND u.kind = 'person' "
        "AND u.name != ? ORDER BY u.name", (s.user,))]}


@router.post("/devices/request")
def device_request(body: PubIn, s: auth.Session = auth.session_for("dev")):
    """Family device (BCC-Sync): leaves its public key and waits until a person approves it."""
    c = conn()
    if _is_member(c, "family", who(s)):
        return {"ok": True, "member": True}
    c.execute("INSERT INTO devices_pending (device, pub, requested_at) VALUES (?,?,?) "
              "ON CONFLICT(device) DO UPDATE SET pub = excluded.pub, requested_at = excluded.requested_at",
              (s.user, _b64(body.pub, 200, "Schlüssel-Daten"), int(time.time())))
    return {"ok": True, "member": False}


# ---------------------------------------------------------------- locked room, settings
class LockDeviceIn(BaseModel):
    id: str
    name: str
    pub: str
    wrap: str | None = None


class LockCreateIn(BaseModel):
    pub: str
    device: LockDeviceIn
    replace: bool = False      # set it up anew (no device can open it any more): only while nothing is in it


class WrapIn(BaseModel):
    wrap: str


class PrefIn(BaseModel):
    blob: str
    seq: int | None = None     # expected seq (0 = not there yet); a mismatch gives 409. None = last writer wins (old clients)


def _person(s: auth.Session) -> str:
    """Locked room and settings belong to a person; family devices never touch them."""
    if s.app == "dev":
        raise HTTPException(403, "Das geht nur mit deinem eigenen Zugang.")
    return s.user


def _lock_device(d: LockDeviceIn) -> tuple[str, str, str]:
    name = (d.name or "").strip()
    if not DEVICE_RE.match(d.id or "") or not 1 <= len(name) <= 60:
        raise HTTPException(400, "Ungültiges Gerät.")
    return d.id, name, _b64(d.pub, 200, "Schlüssel-Daten")


def _did(did: str) -> str:
    if not DEVICE_RE.match(did or ""):
        raise HTTPException(400, "Ungültiges Gerät.")
    return did


def _need_locked(c, me: str) -> None:
    if not c.execute("SELECT 1 FROM spaces WHERE id = ?", (f"locked:{me}",)).fetchone():
        raise HTTPException(404, "Den gesperrten Ordner gibt es noch nicht.")


def _locked_empty(c, sid: str) -> bool:
    """Nothing in there that the person still has: what is deleted or was never finished does not count."""
    return c.execute("SELECT 1 FROM nodes WHERE space = ? AND deleted_at IS NULL AND complete = 1 LIMIT 1", (sid,)).fetchone() is None


def _right_room(c, me: str, skey: str | None) -> None:
    """A device that still has the old folder open would lock a photo away with a key nobody has any more. So a write names
    the public key it was sealed for; apps that do not know this yet may only write as long as the folder is the first one."""
    r = c.execute("SELECT s.pub, COALESCE(m.renewed, 0) AS renewed FROM spaces s LEFT JOIN lock_meta m ON m.person = ? WHERE s.id = ?",
                  (me, f"locked:{me}")).fetchone()
    if r is None:
        raise HTTPException(404, "Nicht gefunden.")
    if skey is None and r["renewed"]:
        raise HTTPException(409, "Der gesperrte Ordner wurde neu eingerichtet. Bitte lade die Seite neu oder aktualisiere die BCC Gallerie.")
    if skey is not None and skey != r["pub"]:
        raise HTTPException(409, "Der gesperrte Ordner wurde neu eingerichtet. Bitte sperre ihn und öffne ihn noch einmal.")


def keep_old_code(c, person: str, kdf: str | None) -> None:
    """The person gets a new recovery code (call this before the old one is replaced). The emergency copy of the locked folder stays
    sealed with the old one until the folder is open again somewhere, so the way from that code to its key is kept.
    A second new code changes nothing: the copy still belongs to the first."""
    if kdf:
        c.execute("UPDATE lock_meta SET rc_kdf = ? WHERE person = ? AND rc_wrap IS NOT NULL AND rc_kdf IS NULL", (kdf, person))


@router.get("/locked")
def locked_get(s: auth.Session = STORE):
    """My locked room: its public key, the devices with their wrapped key (NULL = waiting) and the recovery wrap."""
    c = conn()
    me = _person(s)
    sp = c.execute("SELECT pub FROM spaces WHERE id = ?", (f"locked:{me}",)).fetchone()
    if sp is None:
        return {"exists": False, "pub": None, "devices": [], "rc_wrap": None, "rc_kdf": None, "empty": True}
    devs = [{"id": d["id"], "name": d["name"], "pub": d["pub"], "wrap": d["wrap"], "created_at": d["created_at"]}
            for d in c.execute("SELECT * FROM lock_devices WHERE person = ? ORDER BY created_at, id", (me,))]
    rc = c.execute("SELECT rc_wrap, rc_kdf FROM lock_meta WHERE person = ?", (me,)).fetchone()
    return {"exists": True, "pub": sp["pub"], "devices": devs, "rc_wrap": rc["rc_wrap"] if rc else None,
            "rc_kdf": rc["rc_kdf"] if rc else None, "empty": _locked_empty(c, f"locked:{me}")}


@router.post("/locked")
def locked_create(body: LockCreateIn, request: Request, s: auth.Session = STORE):
    """Create my locked room. Its key is never wrapped with the person key: the person row says "-".
    With replace=true an empty one that no device can open any more makes room for a new one, all in one step."""
    c = conn()
    me = _person(s)
    sid = f"locked:{me}"
    pub = _b64(body.pub, 200, "Schlüssel-Daten")
    dev_id, dev_name, dev_pub = _lock_device(body.device)
    dev_wrap = _b64(body.device.wrap, MAX_WRAP, "Schlüssel-Daten")
    now = int(time.time())
    with tx(c):
        there = c.execute("SELECT 1 FROM spaces WHERE id = ?", (sid,)).fetchone() is not None
        if there and not body.replace:
            raise HTTPException(409, "Den gesperrten Ordner gibt es schon.")
        if there:
            if not _locked_empty(c, sid):
                raise HTTPException(409, "Im gesperrten Ordner liegen noch Fotos. Neu einrichten geht nur, wenn er leer ist.")
            _purge_rows(c, [r["id"] for r in c.execute("SELECT id FROM nodes WHERE space = ?", (sid,)).fetchall()])
            c.execute("DELETE FROM lock_devices WHERE person = ?", (me,))
            c.execute("INSERT INTO lock_meta (person, renewed) VALUES (?, 1) "
                      "ON CONFLICT(person) DO UPDATE SET rc_wrap = NULL, rc_kdf = NULL, renewed = 1", (me,))
            c.execute("UPDATE spaces SET pub = ?, created_at = ? WHERE id = ?", (pub, now, sid))
        else:
            c.execute("INSERT INTO spaces (id, pub, created_by, created_at) VALUES (?,?,?,?)", (sid, pub, me, now))
            c.execute("INSERT INTO space_members (space, member, wrap, granted_by, created_at) VALUES (?,?,?,?,?)",
                      (sid, me, "-", me, now))
        c.execute("INSERT INTO lock_devices (person, id, name, pub, wrap, created_at) VALUES (?,?,?,?,?,?)",
                  (me, dev_id, dev_name, dev_pub, dev_wrap, now))
    db.log_event("admin_action", me, auth.client_ip(request),
                 "Leeren gesperrten Ordner neu eingerichtet" if there else "Gesperrter Ordner angelegt")
    return {"ok": True}


@router.post("/locked/devices")
def locked_device(body: LockDeviceIn, s: auth.Session = STORE):
    """A device asks for access: it waits (wrap NULL) until a device that has the key hands it over.
    The key of an approved device never changes (else the server could swap it): a new pub for it gives 409."""
    c = conn()
    me = _person(s)
    dev_id, dev_name, dev_pub = _lock_device(body)
    with tx(c):
        _need_locked(c, me)
        old = c.execute("SELECT pub, wrap FROM lock_devices WHERE person = ? AND id = ?", (me, dev_id)).fetchone()
        if old is not None and old["wrap"] is not None:
            if old["pub"] != dev_pub:
                raise HTTPException(409, "Dieses Gerät ist schon mit einem anderen Schlüssel freigegeben.")
            c.execute("UPDATE lock_devices SET name = ? WHERE person = ? AND id = ?", (dev_name, me, dev_id))
            return {"ok": True}
        c.execute("INSERT INTO lock_devices (person, id, name, pub, wrap, created_at) VALUES (?,?,?,?,NULL,?) "
                  "ON CONFLICT(person, id) DO UPDATE SET name = excluded.name, pub = excluded.pub, wrap = NULL",
                  (me, dev_id, dev_name, dev_pub, int(time.time())))
    return {"ok": True}


@router.post("/locked/devices/{did}/grant")
def locked_grant(did: str, body: WrapIn, request: Request, s: auth.Session = STORE):
    c = conn()
    me = _person(s)
    _did(did)
    wrap = _b64(body.wrap, MAX_WRAP, "Schlüssel-Daten")
    with tx(c):
        if not c.execute("UPDATE lock_devices SET wrap = ? WHERE person = ? AND id = ? AND wrap IS NULL",
                         (wrap, me, did)).rowcount:
            if c.execute("SELECT 1 FROM lock_devices WHERE person = ? AND id = ?", (me, did)).fetchone():
                raise HTTPException(409, "Dieses Gerät ist schon freigegeben.")
            raise HTTPException(404, "Dieses Gerät wartet nicht auf Freischaltung.")
    db.log_event("admin_action", me, auth.client_ip(request), "Gesperrter Ordner: Gerät freigegeben")
    return {"ok": True}


@router.delete("/locked/devices/{did}")
def locked_remove(did: str, request: Request, s: auth.Session = STORE):
    c = conn()
    me = _person(s)
    _did(did)
    with tx(c):
        d = c.execute("SELECT wrap FROM lock_devices WHERE person = ? AND id = ?", (me, did)).fetchone()
        if d is None:
            raise HTTPException(404, "Dieses Gerät gibt es nicht.")
        if d["wrap"] is not None:
            others = c.execute("SELECT COUNT(*) AS n FROM lock_devices WHERE person = ? AND id != ? AND wrap IS NOT NULL",
                               (me, did)).fetchone()["n"]
            rc = c.execute("SELECT rc_wrap FROM lock_meta WHERE person = ?", (me,)).fetchone()
            if not others and (rc is None or rc["rc_wrap"] is None):
                raise HTTPException(409, "Das ist das letzte freigegebene Gerät und es gibt keine Notfallkopie – "
                                         "ohne es wären die gesperrten Fotos für immer verloren.")
        c.execute("DELETE FROM lock_devices WHERE person = ? AND id = ?", (me, did))
    db.log_event("admin_action", me, auth.client_ip(request), "Gesperrter Ordner: Gerät entfernt")
    return {"ok": True}


@router.put("/locked/recovery")
def locked_recovery(body: WrapIn, request: Request, s: auth.Session = STORE):
    c = conn()
    me = _person(s)
    wrap = _b64(body.wrap, MAX_WRAP, "Schlüssel-Daten")
    with tx(c):
        _need_locked(c, me)
        c.execute("INSERT INTO lock_meta (person, rc_wrap) VALUES (?,?) "
                  "ON CONFLICT(person) DO UPDATE SET rc_wrap = excluded.rc_wrap, rc_kdf = NULL", (me, wrap))     # sealed with the code of today
    db.log_event("admin_action", me, auth.client_ip(request), "Gesperrter Ordner: Wiederherstellungscode erneuert")
    return {"ok": True}


@router.get("/prefs")
def prefs_get(s: auth.Session = STORE):
    c = conn()
    me = _person(s)
    rows = c.execute("SELECT k, blob, seq FROM store_prefs WHERE person = ?", (me,)).fetchall()
    return {"prefs": {r["k"]: r["blob"] for r in rows}, "seqs": {r["k"]: r["seq"] for r in rows}}


@router.put("/prefs/{key}")
def prefs_put(key: str, body: PrefIn, s: auth.Session = STORE):
    c = conn()
    me = _person(s)
    if not PREF_RE.match(key):
        raise HTTPException(400, "Ungültiger Name.")
    blob = _b64(body.blob, MAX_PREF, "Einstellung")
    with tx(c):
        if body.seq is not None:
            r = c.execute("SELECT seq FROM store_prefs WHERE person = ? AND k = ?", (me, key)).fetchone()
            if (r["seq"] if r else 0) != body.seq:
                raise HTTPException(409, "Die Einstellung wurde inzwischen geändert.")
        seq = _seq(c)
        c.execute("INSERT INTO store_prefs (person, k, blob, seq) VALUES (?,?,?,?) "
                  "ON CONFLICT(person, k) DO UPDATE SET blob = excluded.blob, seq = excluded.seq", (me, key, blob, seq))
    return {"ok": True, "seq": seq}


# ---------------------------------------------------------------- nodes
class NodeIn(BaseModel):
    space: str
    parent: str | None = None
    kind: str
    meta: str
    fkwrap: str
    fkwrap_kind: str = "rk"
    size: int = 0
    chunks: int = 0
    fp: str | None = None
    skey: str | None = None     # locked folder only: public key of the folder this was sealed for


def _bring_back(c, folder: str | None, now: int) -> None:
    """Something is put into a folder that another device threw away meanwhile: the folder (and those above it) comes back.
    Else the new file would be in no list and go for good together with the folder."""
    while folder is not None:
        p = c.execute("SELECT parent, deleted_at FROM nodes WHERE id = ?", (folder,)).fetchone()
        if p is None:
            return
        if p["deleted_at"] is not None:
            c.execute("UPDATE nodes SET deleted_at = NULL, updated_at = ?, seq = ? WHERE id = ?", (now, _seq(c), folder))
        folder = p["parent"]


def _chunks_for(size: int) -> int:
    return -(-size // CHUNK)


@router.put("/nodes/{nid}")
def put_node(nid: str, body: NodeIn, s: auth.Session = STORE):
    """Create a folder/file or change it (rename = new meta, move = new parent/space). Size and chunk count of a
    file are fixed once created (new content = new node)."""
    c = conn()
    nid, me = _nid(nid), who(s)
    space = _space_ok(body.space)
    _need_member(c, space, me)
    if _is_album(space):
        raise HTTPException(400, "Fotos kommen nur über Teilen in geteilte Alben.")
    if body.kind not in ("dir", "file") or body.fkwrap_kind not in ("rk", "pub"):
        raise HTTPException(400, "Ungültige Angaben.")
    meta = _b64(body.meta, MAX_META, "Metadaten")
    fkwrap = _b64(body.fkwrap, MAX_WRAP, "Schlüssel-Daten")
    if body.fp is not None and not FP_RE.match(body.fp):
        raise HTTPException(400, "Ungültiger Fingerabdruck.")
    if body.kind == "file":
        if not 0 <= body.size <= MAX_SIZE or body.size % 4096 or body.chunks != _chunks_for(body.size):
            raise HTTPException(400, "Größe und Stückzahl passen nicht zusammen.")
    elif body.size or body.chunks or body.fp:
        raise HTTPException(400, "Ordner haben keinen Inhalt.")
    now = int(time.time())
    with tx(c):
        if space.startswith("locked:") and (body.kind != "file" or body.parent is not None):
            raise HTTPException(400, "Im gesperrten Ordner gibt es nur einzelne Dateien.")
        if space.startswith("locked:"):
            _right_room(c, me, body.skey)
        if body.parent is not None:
            p = c.execute("SELECT space, kind, deleted_at FROM nodes WHERE id = ?", (_nid(body.parent),)).fetchone()
            if p is None or p["space"] != space or p["kind"] != "dir" or body.parent == nid:
                raise HTTPException(400, "Den Zielordner gibt es in diesem Bereich nicht.")
        old = c.execute("SELECT * FROM nodes WHERE id = ?", (nid,)).fetchone()
        if old is None or old["deleted_at"] is None:
            _bring_back(c, body.parent, now)
        if old is None:
            if body.kind == "file":
                _quota(c, space, body.size)
            done = 1 if body.kind == "dir" or body.chunks == 0 else 0
            c.execute("INSERT INTO nodes (id, space, parent, kind, meta, fkwrap, fkwrap_kind, size, chunks, complete, fp, by, "
                      "created_at, updated_at, seq) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                      (nid, space, body.parent, body.kind, meta, fkwrap, body.fkwrap_kind, body.size, body.chunks, done,
                       body.fp, s.user, now, now, _seq(c)))
            return {"ok": True, "created": True}
        if not _is_member(c, old["space"], me):
            raise HTTPException(404, "Nicht gefunden.")
        if _is_album(old["space"]):
            raise HTTPException(400, "Fotos kommen nur über Teilen in geteilte Alben.")
        if old["kind"] != body.kind or (body.kind == "file" and (old["size"] != body.size or old["chunks"] != body.chunks)):
            raise HTTPException(409, "Art, Größe und Stückzahl lassen sich nicht ändern.")
        if old["space"] != space:
            if old["space"].startswith("locked:") and space != f"own:{me}":
                raise HTTPException(403, "Gesperrte Fotos lassen sich nur zurück in „Meine Dateien“ verschieben.")
            if space.startswith("locked:") and old["space"] != f"own:{me}":
                raise HTTPException(403, "Nur eigene Fotos lassen sich sperren.")
            if body.kind == "dir":
                raise HTTPException(400, "Ordner lassen sich nicht in einen anderen Bereich verschieben.")
            if {old["space"].split(":", 1)[0], space.split(":", 1)[0]} != {"own", "locked"}:   # own <-> locked: same person
                _quota(c, space, old["size"])
        if body.kind == "dir" and body.parent is not None:     # no folder inside itself
            cur = body.parent
            while cur is not None:
                if cur == nid:
                    raise HTTPException(400, "Ein Ordner kann nicht in sich selbst liegen.")
                cur = c.execute("SELECT parent FROM nodes WHERE id = ?", (cur,)).fetchone()["parent"]
        c.execute("UPDATE nodes SET space = ?, parent = ?, meta = ?, fkwrap = ?, fkwrap_kind = ?, fp = COALESCE(?, fp), "
                  "updated_at = ?, seq = ? WHERE id = ?",
                  (space, body.parent, meta, fkwrap, body.fkwrap_kind, body.fp, now, _seq(c), nid))
        c.execute("DELETE FROM store_left WHERE node = ? AND space = ?", (nid, space))
        if old["space"] == "family" and space != "family":
            c.execute("INSERT OR REPLACE INTO store_left (node, space, kind, seq, at) VALUES (?,?,?,?,?)",
                      (nid, old["space"], old["kind"], _seq(c), now))
        if space.startswith("locked:") and old["space"] != space:     # hidden photos leave favorites and albums
            for a in c.execute("SELECT DISTINCT album FROM album_items WHERE node = ?", (nid,)).fetchall():
                c.execute("DELETE FROM album_items WHERE album = ? AND node = ?", (a["album"], nid))
                c.execute("UPDATE albums SET seq = ? WHERE id = ?", (_seq(c), a["album"]))     # clients get the new item list
            for f in c.execute("SELECT person FROM node_flags WHERE node = ?", (nid,)).fetchall():
                c.execute("UPDATE node_flags SET favorite = 0, archived = 0, seq = ? WHERE person = ? AND node = ?",
                          (_seq(c), f["person"], nid))                                          # the cleared flag reaches clients
            for ln in c.execute("SELECT id, space FROM nodes WHERE src = ? AND meta != ''", (nid,)).fetchall():
                _tombstone(c, ln["id"])          # a locked photo leaves every shared album at once
                _album_touch(c, ln["space"])
    return {"ok": True, "created": False}


class LinkIn(BaseModel):
    src: str
    space: str
    meta: str
    fkwrap: str
    fp: str


@router.post("/nodes/{nid}/link")
def link(nid: str, body: LinkIn, s: auth.Session = STORE):
    """Share one of my photos into a shared album: a new entry (own meta and file key under the album key) whose
    encrypted content is the original's, hard-linked on the disk (no copy, no re-encryption)."""
    c = conn()
    nid, me = _nid(nid), who(s)
    space = _space_ok(body.space)
    if not _is_album(space):
        raise HTTPException(400, "Teilen geht nur in geteilte Alben.")
    _need_member(c, space, me)
    meta = _b64(body.meta, MAX_META, "Metadaten")
    fkwrap = _b64(body.fkwrap, MAX_WRAP, "Schlüssel-Daten")
    if not FP_RE.match(body.fp or ""):
        raise HTTPException(400, "Ungültiger Fingerabdruck.")
    now = int(time.time())
    with tx(c):
        o = _node(c, body.src, me)
        if o["kind"] != "file" or not o["complete"] or o["deleted_at"] is not None or o["space"].startswith("locked:") \
                or not o["meta"]:
            raise HTTPException(400, "Dieses Foto lässt sich nicht teilen.")
        src = o["src"] or o["id"]
        dup = c.execute("SELECT id FROM nodes WHERE space = ? AND fp = ? AND src = ? AND deleted_at IS NULL",
                        (space, body.fp, src)).fetchone()
        if dup:
            return {"id": dup["id"], "created": False}
        if c.execute("SELECT 1 FROM nodes WHERE id = ?", (nid,)).fetchone():
            raise HTTPException(409, "Diese Nummer ist schon vergeben.")
        c.execute("INSERT INTO nodes (id, space, parent, kind, meta, fkwrap, fkwrap_kind, size, chunks, got, complete, fp, by, "
                  "created_at, updated_at, seq, src) VALUES (?,?,NULL,'file',?,?,'rk',?,?,?,1,?,?,?,?,?,?)",
                  (nid, space, meta, fkwrap, o["size"], o["chunks"], o["got"], body.fp, me, now, now, _seq(c), src))
        require_disk()
        os.makedirs(_dir(nid), exist_ok=True)
        d = _dir(o["id"])
        try:
            for f in (os.listdir(d) if os.path.isdir(d) else []):
                os.link(os.path.join(d, f), os.path.join(_dir(nid), f))
        except OSError:
            _remove_files(nid)     # the row rolls back; no half-linked folder stays behind
            raise
        c.execute("INSERT OR IGNORE INTO album_items (album, node, added) VALUES (?,?,?)", (space[6:], nid, now))
        _album_touch(c, space)
    return {"id": nid, "created": True}


@router.get("/nodes/{nid}")
def get_node(nid: str, s: auth.Session = STORE):
    """One node; for an unfinished upload also the chunk numbers still missing (to resume)."""
    c = conn()
    r = _node(c, nid, who(s))
    out = _node_out(r)
    out["complete"] = bool(r["complete"])
    if not r["complete"]:
        have = {x["n"] for x in c.execute("SELECT n FROM store_chunks WHERE node = ?", (r["id"],))}
        out["missing"] = [n for n in range(r["chunks"]) if n not in have]
    return out


async def _read_body(request: Request, limit: int) -> bytes:
    n = int(request.headers.get("content-length") or 0)
    if n > limit:
        raise HTTPException(413, "Zu groß.")
    buf = bytearray()
    async for part in request.stream():
        buf += part
        if len(buf) > limit:
            raise HTTPException(413, "Zu groß.")
    return bytes(buf)


def require_disk() -> None:
    """The NAS SSD must be mounted (and unlocked) - else writes would silently land on the system disk."""
    if config.NAS_MOUNT and not os.path.ismount(config.NAS_MOUNT):
        raise HTTPException(503, "Die NAS-Platte ist gerade nicht verbunden. Bitte später erneut versuchen.")


def _write(path: str, data: bytes) -> None:
    require_disk()
    os.makedirs(os.path.dirname(path), exist_ok=True)
    tmp = f"{path}.{secrets.token_hex(4)}.part"
    try:
        with open(tmp, "wb") as f:
            f.write(data)
            f.flush()
            os.fsync(f.fileno())
        os.replace(tmp, path)
    except OSError as e:
        try:
            os.unlink(tmp)       # a full disk must not fill up further with every new try
        except OSError:
            pass
        if e.errno == errno.ENOSPC:
            raise HTTPException(507, "Die NAS-Platte ist voll. Bitte erst Dateien löschen und den Papierkorb leeren.") from e
        raise


def _still_there(c, nid: str):
    """Call inside tx after writing a file of the node: it may have been removed for good meanwhile (upload cancelled)."""
    r = c.execute("SELECT complete FROM nodes WHERE id = ?", (nid,)).fetchone()
    if r is None:
        _remove_files(nid)
        raise HTTPException(404, "Nicht gefunden.")
    return r


@router.put("/nodes/{nid}/chunks/{n}")
async def put_chunk(nid: str, n: int, request: Request, s: auth.Session = STORE):
    c = conn()
    r = _node(c, nid, who(s))
    if r["src"]:
        raise HTTPException(400, "Geteilte Fotos lassen sich nicht ändern.")
    if r["kind"] != "file" or not 0 <= n < r["chunks"]:
        raise HTTPException(400, "Ungültige Stück-Nummer.")
    data = await _read_body(request, CHUNK + TAG)
    last = n == r["chunks"] - 1
    plain = len(data) - TAG
    if plain <= 0 or (not last and plain != CHUNK):
        raise HTTPException(400, "Falsche Stückgröße.")
    _write(os.path.join(_dir(r["id"]), f"c{n}"), data)
    with tx(c):
        if not _still_there(c, r["id"])["complete"] and \
                c.execute("INSERT OR IGNORE INTO store_chunks (node, n) VALUES (?, ?)", (r["id"], n)).rowcount:
            got = c.execute("UPDATE nodes SET got = got + 1 WHERE id = ? RETURNING got, chunks, complete", (r["id"],)).fetchone()
            if got["got"] >= got["chunks"] and not got["complete"]:
                c.execute("UPDATE nodes SET complete = 1, updated_at = ?, seq = ? WHERE id = ?", (int(time.time()), _seq(c), r["id"]))
                c.execute("DELETE FROM store_chunks WHERE node = ?", (r["id"],))
    return {"ok": True}


@router.put("/nodes/{nid}/thumbs/{size}")
async def put_thumb(nid: str, size: str, request: Request, s: auth.Session = STORE):
    c = conn()
    r = _node(c, nid, who(s))
    if r["src"]:
        raise HTTPException(400, "Geteilte Fotos lassen sich nicht ändern.")
    if r["kind"] != "file" or size not in THUMB_SIZES:
        raise HTTPException(400, "Ungültige Vorschau.")
    data = await _read_body(request, MAX_THUMB)
    if len(data) <= TAG:
        raise HTTPException(400, "Leere Vorschau.")
    _write(os.path.join(_dir(r["id"]), f"t{size}"), data)
    with tx(c):
        _still_there(c, r["id"])
    return {"ok": True}


def _blob(path: str):
    if not os.path.isfile(path):
        raise HTTPException(404, "Nicht vorhanden.")
    return FileResponse(path, media_type="application/octet-stream",
                        headers={"Cache-Control": "private, max-age=31536000, immutable"})


@router.get("/nodes/{nid}/chunks/{n}")
def get_chunk(nid: str, n: int, s: auth.Session = STORE):
    r = _node(conn(), nid, who(s))
    if not 0 <= n < r["chunks"]:
        raise HTTPException(404, "Nicht vorhanden.")
    return _blob(os.path.join(_dir(r["id"]), f"c{n}"))


@router.get("/nodes/{nid}/thumbs/{size}")
def get_thumb(nid: str, size: str, s: auth.Session = STORE):
    r = _node(conn(), nid, who(s))
    if size not in THUMB_SIZES:
        raise HTTPException(404, "Nicht vorhanden.")
    return _blob(os.path.join(_dir(r["id"]), f"t{size}"))


class ThumbsIn(BaseModel):
    size: str
    ids: list[str] = Field(min_length=1, max_length=64)


@router.post("/thumbs")
def get_thumbs(body: ThumbsIn, s: auth.Session = STORE):
    """Many previews in one answer (a fast scrolled photo grid would otherwise run into the rate limit). In the order of
    the ids: 4 bytes length (big endian), then the encrypted bytes; length 0 = there is none (or not mine)."""
    if body.size not in THUMB_SIZES:
        raise HTTPException(400, "Ungültige Vorschau.")
    c, me, out = conn(), who(s), []
    for i in body.ids:
        data = b""
        try:
            with open(os.path.join(_dir(_node(c, i, me)["id"]), f"t{body.size}"), "rb") as f:
                data = f.read(MAX_THUMB)
        except (HTTPException, FileNotFoundError):
            pass
        out += (len(data).to_bytes(4, "big"), data)
    return Response(b"".join(out), media_type="application/octet-stream", headers={"Cache-Control": "no-store"})


# ---------------------------------------------------------------- change feed
@router.get("/changes")
def changes(since: int = 0, limit: int = FEED_LIMIT, locked: int = 0, v: int = 0, s: auth.Session = STORE):
    """Everything that changed after `since` in my spaces (nodes incl. deleted ones, my flags, albums).
    `purged` = up to which number items were removed for good; a client whose copy is older than a new `purged`
    value clears its copy and starts again from 0 (pages of that new walk never reset)."""
    c = conn()
    me = who(s)
    limit = max(1, min(limit, FEED_LIMIT))
    since = max(0, min(since, 2 ** 62))
    if 0 < since - _meta_v(c, "seq") <= AHEAD:
        # the database came back from a backup and its numbers with it: this device would see no change until they catch up.
        # The numbers go on above it, and every device builds its copy again.
        with tx(c):
            if _meta_v(c, "seq") < since:
                c.execute("INSERT INTO store_meta (k, v) VALUES ('seq', ?) ON CONFLICT(k) DO UPDATE SET v = excluded.v", (since,))
                _mark_purged(c)
    c.execute("BEGIN")
    try:
        all_ = _my_spaces(c, me, v2=v >= 2)     # shared albums only for new clients; nodes of the locked room still come, but as tombstones, without locked=1
        spaces_ = [x for x in all_ if locked or not x.startswith("locked:")]
        marks = ",".join("?" * len(spaces_)) or "NULL"
        nodes = c.execute(f"SELECT * FROM nodes WHERE space IN ({','.join('?' * len(all_)) or 'NULL'}) AND complete = 1 "
                          "AND seq > ? ORDER BY seq LIMIT ?", (*all_, since, limit + 1)).fetchall()
        flags = c.execute("SELECT f.node, f.favorite, f.archived, f.seq, n.space FROM node_flags f LEFT JOIN nodes n ON n.id = f.node "
                          "WHERE f.person = ? AND f.seq > ? ORDER BY f.seq LIMIT ?", (me, since, limit + 1)).fetchall()
        albums = c.execute(f"SELECT * FROM albums WHERE space IN ({marks}) AND (owner = ? OR shared = 1) AND seq > ? "
                           "ORDER BY seq LIMIT ?", (*spaces_, me, since, limit + 1)).fetchall()
        left = c.execute(f"SELECT * FROM store_left l WHERE space IN ({marks}) AND seq > ? AND NOT EXISTS (SELECT 1 FROM nodes n "
                         "JOIN space_members m ON m.space = n.space AND m.member = ? WHERE n.id = l.node) ORDER BY seq LIMIT ?",
                         (*spaces_, since, me, limit + 1)).fetchall()
        items = [("node", r["seq"], r) for r in nodes] + [("flag", r["seq"], r) for r in flags] + \
                [("album", r["seq"], r) for r in albums] + [("left", r["seq"], r) for r in left]
        items.sort(key=lambda x: x[1])
        more = len(items) > limit
        items = items[:limit]
        # a table that hit its limit may hold smaller numbers than the merged cut -> stop at the smallest such end
        cut = min([x[-1]["seq"] for x in (nodes, flags, albums, left) if len(x) > limit] or [None]) if more else None
        if cut is not None:
            items = [i for i in items if i[1] <= cut]
        top = items[-1][1] if more and items else _meta_v(c, "seq")
        out = {"nodes": [], "flags": [], "albums": [], "seq": max(top, since), "more": more,
               "purged": _meta_v(c, "purged")}
        for kind, _, r in items:
            if kind == "node":
                if r["space"].startswith("locked:") and not locked:
                    # the photo went into the locked room: other devices drop it like a deleted one (nothing of it is shown)
                    out["nodes"].append({"id": r["id"], "space": f"own:{me}", "parent": None, "kind": r["kind"], "meta": "",
                                         "fkwrap": "", "fkwrap_kind": "rk", "size": 0, "chunks": 0, "fp": None, "by": r["by"],
                                         "created_at": r["created_at"], "updated_at": r["updated_at"],
                                         "deleted_at": r["updated_at"], "seq": r["seq"]})
                else:
                    out["nodes"].append(_node_out(r))
            elif kind == "left":        # taken out of the family folder: gone for me, nothing is said about where it is now
                out["nodes"].append({"id": r["node"], "space": r["space"], "parent": None, "kind": r["kind"], "meta": "", "fkwrap": "",
                                     "fkwrap_kind": "rk", "size": 0, "chunks": 0, "fp": None, "by": "", "created_at": r["at"],
                                     "updated_at": r["at"], "deleted_at": r["at"], "seq": r["seq"]})
            elif kind == "flag":
                if v < 2 and _is_album(r["space"] or ""):
                    continue     # old clients know no shared albums
                out["flags"].append({"node": r["node"], "favorite": bool(r["favorite"]), "archived": bool(r["archived"])})
            else:
                its = [x["node"] for x in c.execute("SELECT node FROM album_items WHERE album = ? ORDER BY added, node", (r["id"],))]
                out["albums"].append({"id": r["id"], "owner": r["owner"], "space": r["space"], "meta": r["meta"],
                                      "shared": bool(r["shared"]), "cover": r["cover"], "deleted": r["deleted_at"] is not None,
                                      "items": its})
        return out
    finally:
        c.execute("COMMIT")


# ---------------------------------------------------------------- trash
class IdsIn(BaseModel):
    ids: list[str]


def _subtree(c, nid: str) -> list[str]:
    out, todo = [], [nid]
    while todo:
        cur = todo.pop()
        out.append(cur)
        todo += [r["id"] for r in c.execute("SELECT id FROM nodes WHERE parent = ?", (cur,))]
    return out


def _nodes_for(c, ids: list[str], me: str, locked: int = 0) -> list:
    """Trash, restore, purge. Photos of the locked room only when the locked UI says so (locked=1): an ordinary client
    (e.g. the BCC app mirroring a phone deletion) must never throw them away."""
    if not 1 <= len(ids) <= 5000:
        raise HTTPException(400, "Ungültige Auswahl.")
    rows = [_node(c, i, me) for i in ids]
    if not locked and any(r["space"].startswith("locked:") for r in rows):
        raise HTTPException(409, "Fotos im gesperrten Ordner lassen sich hier nicht löschen.")
    return rows


def _no_album(rows: list) -> list:
    """Shared album entries have no trash: restore and purge do not apply."""
    if any(_is_album(r["space"]) for r in rows):
        raise HTTPException(400, "Geteilte Fotos haben keinen Papierkorb.")
    return rows


@router.post("/delete")
def delete(body: IdsIn, locked: int = 0, s: auth.Session = STORE):
    """Into the trash (folders with everything inside). Stays restorable for 30 days."""
    c = conn()
    me = who(s)
    now = int(time.time())
    with tx(c):
        for r in _nodes_for(c, body.ids, me, locked):
            if _is_album(r["space"]):     # shared album entry: the one who shared it or the album owner; gone at once
                if r["by"] != me and _album_owner(c, r["space"]) != me:
                    raise HTTPException(403, "Nur wer das Foto geteilt hat oder das Album angelegt hat, kann es entfernen.")
                if r["meta"]:
                    _tombstone(c, r["id"])
                    _album_touch(c, r["space"])
                continue
            for nid in _subtree(c, r["id"]):
                c.execute("UPDATE nodes SET deleted_at = ?, updated_at = ?, seq = ? WHERE id = ? AND deleted_at IS NULL",
                          (now, now, _seq(c), nid))
    return {"ok": True}


@router.post("/restore")
def restore(body: IdsIn, locked: int = 0, s: auth.Session = STORE):
    """Back from the trash, with its content and the folders above it."""
    c = conn()
    now = int(time.time())
    with tx(c):
        for r in _no_album(_nodes_for(c, body.ids, who(s), locked)):
            todo = _subtree(c, r["id"])
            p = r["parent"]
            while p is not None:
                todo.append(p)
                p = c.execute("SELECT parent FROM nodes WHERE id = ?", (p,)).fetchone()["parent"]
            for nid in todo:
                c.execute("UPDATE nodes SET deleted_at = NULL, updated_at = ?, seq = ? WHERE id = ? AND deleted_at IS NOT NULL",
                          (now, _seq(c), nid))
    return {"ok": True}


def _mark_purged(c) -> None:
    c.execute("INSERT INTO store_meta (k, v) VALUES ('purged', ?) ON CONFLICT(k) DO UPDATE SET v = excluded.v", (_seq(c),))


def _purge_rows(c, ids: list[str], tell: bool = True) -> None:
    """tell=False: no device has these items in its copy (space without members), nobody needs to reload."""
    gone = False
    for nid in ids:
        r = c.execute("SELECT seq FROM nodes WHERE id = ?", (nid,)).fetchone()
        if r is None:
            continue
        gone = True
        c.execute("DELETE FROM nodes WHERE id = ?", (nid,))
        c.execute("DELETE FROM store_chunks WHERE node = ?", (nid,))
        c.execute("DELETE FROM node_flags WHERE node = ?", (nid,))
        c.execute("DELETE FROM album_items WHERE node = ?", (nid,))
    if gone and tell:
        # a NEW number, above everything any device has seen: the item's own number can be older than an earlier
        # purge (30-day cleanup), and then no device would notice and it would stay in their trash for ever
        _mark_purged(c)
    for nid in ids:
        _remove_files(nid)


@router.post("/purge")
def purge(body: IdsIn, locked: int = 0, s: auth.Session = STORE):
    """Delete for good (only what is in the trash)."""
    c = conn()
    with tx(c):
        # already gone (a device with an old copy): nothing to do for those, the rest still goes
        left = [i for i in body.ids if c.execute("SELECT 1 FROM nodes WHERE id = ?", (_nid(i),)).fetchone()]
        if len(left) < len(body.ids):     # that device still shows removed items: tell all devices to reload
            _mark_purged(c)
        if not left:
            return {"ok": True}
        ids = []
        for r in _no_album(_nodes_for(c, left, who(s), locked)):
            if r["deleted_at"] is None:
                raise HTTPException(409, "Nur Dateien im Papierkorb lassen sich endgültig löschen.")
            ids += _subtree(c, r["id"])
        _purge_rows(c, ids)
    return {"ok": True}


def cleanup(now: int | None = None) -> int:
    """Housekeeping: trash older than 30 days, unfinished uploads older than 24 h and spaces nobody is a member of any
    more (deleted account, deleted shared album: there is no key left that opens them) are removed."""
    c = conn()
    require_disk()        # without the disk only the rows would go - the files would stay on it for ever
    now = now or int(time.time())
    n = _purge_where(c, "(deleted_at IS NOT NULL AND deleted_at < ?) OR (complete = 0 AND created_at < ?)",
                     (now - config.TRASH_DAYS * 86400, now - HALF_UPLOAD_TTL))
    with tx(c):
        if c.execute("DELETE FROM store_left WHERE at < ?", (now - config.TRASH_DAYS * 86400,)).rowcount:
            _mark_purged(c)       # a device that has not been here since then starts again from 0
    for sp in c.execute("SELECT id FROM spaces WHERE id NOT IN (SELECT space FROM space_members)").fetchall():
        if sp["id"] == "family" and _family_files(c):
            continue      # never by itself
        kind, _, owner = sp["id"].partition(":")
        if kind in ("own", "locked") and c.execute("SELECT 1 FROM users WHERE name = ?", (owner,)).fetchone():
            continue      # the account still exists: whatever happened to its membership, its files are not ours to remove
        n += _purge_where(c, "space = ?", (sp["id"],), tell=False)
        with tx(c):
            c.execute("DELETE FROM albums WHERE space = ?", (sp["id"],))
            c.execute("DELETE FROM spaces WHERE id = ?", (sp["id"],))
    return n


def _purge_where(c, where: str, args: tuple, tell: bool = True) -> int:
    """In small steps: deleting many files takes a while, and uploads wait as long as a transaction runs."""
    n = 0
    while True:
        with tx(c):       # chosen and removed in one go: never something that was restored or completed in between
            ids = [r["id"] for r in c.execute(f"SELECT id FROM nodes WHERE {where} LIMIT {PURGE_STEP}", args)]
            _purge_rows(c, ids, tell)
        n += len(ids)
        if len(ids) < PURGE_STEP:
            return n


# ---------------------------------------------------------------- deleted accounts
def _family_files(c) -> bool:
    return c.execute("SELECT 1 FROM nodes WHERE space = 'family' AND kind = 'file' AND complete = 1 "
                     "AND deleted_at IS NULL").fetchone() is not None


def _family_persons(c) -> list[str]:
    return [r["member"] for r in c.execute("SELECT member FROM space_members WHERE space = 'family' AND member NOT LIKE 'dev:%'")]


def last_family_key(name: str) -> bool:
    """Only this person can open the family folder (the server never has its key; a family device cannot let anybody in)."""
    c = conn()
    return _family_persons(c) == [name] and _family_files(c)


def forget(c, name: str) -> bool:
    """The account goes (call inside tx): takes it out of all spaces; what then belongs to nobody is removed by cleanup().
    Shared albums stay for the others, the member who is in there longest takes them over. True = own files are left."""
    me = (name, f"dev:{name}")
    c.execute("DELETE FROM space_members WHERE member IN (?,?)", me)
    c.execute("DELETE FROM devices_pending WHERE device = ?", (name,))
    c.execute("DELETE FROM node_flags WHERE person IN (?,?)", me)
    for table in ("store_prefs", "lock_devices", "lock_meta"):
        c.execute(f"DELETE FROM {table} WHERE person = ?", (name,))
    c.execute("DELETE FROM albums WHERE owner = ? AND shared = 0", (name,))
    for a in c.execute("SELECT id, space FROM albums WHERE owner = ?", (name,)).fetchall():
        heir = c.execute("SELECT member FROM space_members WHERE space = ? AND member NOT LIKE 'dev:%' ORDER BY created_at, member",
                         (a["space"],)).fetchone()
        if heir:
            c.execute("UPDATE albums SET owner = ?, seq = ? WHERE id = ?", (heir["member"], _seq(c), a["id"]))
            if _is_album(a["space"]):
                c.execute("UPDATE spaces SET created_by = ? WHERE id = ?", (heir["member"], a["space"]))
    if not _family_persons(c) and not _family_files(c):       # an empty one that only devices can open: the next person makes a new one
        c.execute("DELETE FROM space_members WHERE space = 'family'")
    return c.execute("SELECT 1 FROM spaces WHERE id IN (?,?)", (f"own:{name}", f"locked:{name}")).fetchone() is not None


# ---------------------------------------------------------------- duplicates, fingerprints, rewrap
class ExistsIn(BaseModel):
    space: str
    fps: list[str]


class RewrapItem(BaseModel):
    id: str
    fkwrap: str
    fp: str | None = None


class RewrapIn(BaseModel):
    items: list[RewrapItem]


@router.post("/exists")
def exists(body: ExistsIn, s: auth.Session = STORE):
    """Which of these fingerprints the space already has (photo sync doesn't upload twice)."""
    c = conn()
    space = _space_ok(body.space)
    if space.startswith("locked:"):
        raise HTTPException(400, "Im gesperrten Ordner gibt es keine Duplikate-Suche.")
    _need_member(c, space, who(s))
    if len(body.fps) > 5000:
        raise HTTPException(400, "Zu viele auf einmal.")
    fps = [f for f in body.fps if FP_RE.match(f or "")]
    have = set()
    for i in range(0, len(fps), 500):
        part = fps[i:i + 500]
        have |= {r["fp"] for r in c.execute(
            f"SELECT DISTINCT fp FROM nodes WHERE space = ? AND complete = 1 AND deleted_at IS NULL AND fp IN ({','.join('?' * len(part))})",
            (space, *part))}
    return {"have": sorted(have)}


@router.get("/duplicates")
def duplicates(space: str, s: auth.Session = STORE):
    """Groups of files with identical content (same secret fingerprint) in one space – point 6 of the gallery."""
    c = conn()
    space = _space_ok(space)
    if space.startswith("locked:"):
        raise HTTPException(400, "Im gesperrten Ordner gibt es keine Duplikate-Suche.")
    _need_member(c, space, who(s))
    groups: dict[str, list[str]] = {}
    for r in c.execute("SELECT id, fp FROM nodes WHERE space = ? AND kind = 'file' AND complete = 1 AND deleted_at IS NULL "
                       "AND fp IN (SELECT fp FROM nodes WHERE space = ? AND fp IS NOT NULL AND complete = 1 AND deleted_at IS NULL "
                       "GROUP BY fp HAVING COUNT(*) > 1) ORDER BY fp, created_at, rowid", (space, space)):
        groups.setdefault(r["fp"], []).append(r["id"])
    return {"groups": list(groups.values())}


@router.post("/rewrap")
def rewrap(body: RewrapIn, s: auth.Session = STORE):
    """After the switch: a device repacks file keys the server wrapped with the public space key onto the
    space key itself (from then on only devices can open them) and adds the fingerprint."""
    c = conn()
    me = who(s)
    if len(body.items) > 1000:
        raise HTTPException(400, "Zu viele auf einmal.")
    done = 0
    with tx(c):
        for it in body.items:
            r = _node(c, it.id, me)
            if r["fkwrap_kind"] != "pub":
                continue
            if it.fp is not None and not FP_RE.match(it.fp):
                raise HTTPException(400, "Ungültiger Fingerabdruck.")
            c.execute("UPDATE nodes SET fkwrap = ?, fkwrap_kind = 'rk', fp = COALESCE(?, fp), seq = ? WHERE id = ?",
                      (_b64(it.fkwrap, MAX_WRAP, "Schlüssel-Daten"), it.fp, _seq(c), r["id"]))
            done += 1
    return {"ok": True, "done": done}


# ---------------------------------------------------------------- favorites, albums, usage
class FlagIn(BaseModel):
    id: str
    favorite: bool | None = None
    archived: bool | None = None


class AlbumIn(BaseModel):
    space: str
    meta: str
    shared: bool = False
    cover: str | None = None


class AlbumItemsIn(BaseModel):
    add: list[str] = []
    remove: list[str] = []


@router.post("/flags")
def flags(body: FlagIn, s: auth.Session = STORE):
    c = conn()
    me = who(s)
    r = _node(c, body.id, me)
    if r["space"].startswith("locked:"):
        raise HTTPException(400, "Gesperrte Fotos haben keine Favoriten.")
    with tx(c):
        old = c.execute("SELECT favorite, archived FROM node_flags WHERE person = ? AND node = ?", (me, r["id"])).fetchone()
        fav = int(body.favorite if body.favorite is not None else (old["favorite"] if old else 0))
        arc = int(body.archived if body.archived is not None else (old["archived"] if old else 0))
        c.execute("INSERT INTO node_flags (person, node, favorite, archived, seq) VALUES (?,?,?,?,?) "
                  "ON CONFLICT(person, node) DO UPDATE SET favorite = excluded.favorite, archived = excluded.archived, seq = excluded.seq",
                  (me, r["id"], fav, arc, _seq(c)))
    return {"ok": True}


def _album(c, aid: str, me: str, write: bool = True):
    r = c.execute("SELECT * FROM albums WHERE id = ?", (_nid(aid),)).fetchone()
    if r is None or not _is_member(c, r["space"], me) or (r["owner"] != me and not r["shared"]):
        raise HTTPException(404, "Album nicht gefunden.")
    if write and r["owner"] != me:
        raise HTTPException(403, "Nur wer das Album angelegt hat, kann es ändern.")
    return r


@router.put("/albums/{aid}")
def put_album(aid: str, body: AlbumIn, s: auth.Session = STORE):
    c = conn()
    me = who(s)
    space = _space_ok(body.space)
    if space.startswith("locked:"):
        raise HTTPException(400, "Im gesperrten Ordner gibt es keine Alben.")
    _need_member(c, space, me)
    meta = _b64(body.meta, MAX_META, "Metadaten")
    shared = int(body.shared)
    if _is_album(space):     # a shared album: one album row, same id as its room, always shared
        if _nid(aid) != space[6:]:
            raise HTTPException(400, "Das Album gehört zu einem anderen Raum.")
        shared = 1
    with tx(c):
        old = c.execute("SELECT owner, space FROM albums WHERE id = ?", (_nid(aid),)).fetchone()
        if old is None:
            if _is_album(space) and _album_owner(c, space) != me:
                raise HTTPException(403, "Nur wer das Album angelegt hat, kann es ändern.")
            c.execute("INSERT INTO albums (id, owner, space, meta, shared, cover, seq) VALUES (?,?,?,?,?,?,?)",
                      (aid, me, space, meta, shared, body.cover, _seq(c)))
        else:
            _album(c, aid, me)
            if old["space"] != space:
                raise HTTPException(400, "Alben bleiben in ihrem Bereich.")
            c.execute("UPDATE albums SET meta = ?, shared = ?, cover = ?, deleted_at = NULL, seq = ? WHERE id = ?",
                      (meta, shared, body.cover, _seq(c), aid))
    return {"ok": True}


@router.delete("/albums/{aid}")
def delete_album(aid: str, s: auth.Session = STORE):
    """Delete an album. A shared album also loses its entries (gone for good) and all its members."""
    c = conn()
    me = who(s)
    with tx(c):
        sp = f"album:{_nid(aid)}"
        if not c.execute("SELECT 1 FROM albums WHERE id = ?", (_nid(aid),)).fetchone() and _album_owner(c, sp) == me:
            # the album row never came (app stopped between the two steps): take the empty room away
            for n in c.execute("SELECT id FROM nodes WHERE space = ? AND meta != ''", (sp,)).fetchall():
                _tombstone(c, n["id"])
            c.execute("DELETE FROM space_members WHERE space = ?", (sp,))
            return {"ok": True}
        a = _album(c, aid, me)
        aid = a["id"]
        if _is_album(a["space"]):
            for n in c.execute("SELECT id FROM nodes WHERE space = ? AND meta != ''", (a["space"],)).fetchall():
                _tombstone(c, n["id"])
        c.execute("DELETE FROM album_items WHERE album = ?", (aid,))
        c.execute("UPDATE albums SET deleted_at = ?, seq = ? WHERE id = ?", (int(time.time()), _seq(c), aid))
        if _is_album(a["space"]):
            c.execute("DELETE FROM space_members WHERE space = ?", (a["space"],))
    return {"ok": True}


@router.put("/albums/{aid}/items")
def album_items(aid: str, body: AlbumItemsIn, s: auth.Session = STORE):
    c = conn()
    me = who(s)
    if len(body.add) + len(body.remove) > 5000:
        raise HTTPException(400, "Zu viele auf einmal.")
    now = int(time.time())
    with tx(c):
        a = _album(c, aid, me, write=False)
        if _is_album(a["space"]):
            raise HTTPException(400, "Fotos kommen nur über Teilen in geteilte Alben.")
        for nid in body.add:
            n = _node(c, nid, me)
            if n["space"] != a["space"]:
                raise HTTPException(400, "Das Foto liegt in einem anderen Bereich.")
            c.execute("INSERT OR IGNORE INTO album_items (album, node, added) VALUES (?,?,?)", (aid, n["id"], now))
        for nid in body.remove:
            c.execute("DELETE FROM album_items WHERE album = ? AND node = ?", (aid, _nid(nid)))
        c.execute("UPDATE albums SET seq = ? WHERE id = ?", (_seq(c), aid))
    return {"ok": True}


@router.get("/usage")
def usage(s: auth.Session = STORE):
    """Storage use like today (old folders + encrypted store)."""
    if s.app == "dev":
        return {"own": 0, "limit_own": 0, "family": quota.family_used(), "limit_family": quota.family_share()}
    return {"own": quota.user_used(s.user), "limit_own": quota.share(),
            "family": quota.family_used(), "limit_family": quota.family_share()}


def store_bytes(space: str) -> int:
    """Encrypted bytes of a space for the quota (trash not counted, like today; unfinished uploads reserve their size)."""
    try:
        r = conn().execute("SELECT COALESCE(SUM(size), 0) AS n FROM nodes WHERE space = ? AND deleted_at IS NULL", (space,)).fetchone()
        return r["n"]
    except Exception:  # noqa: BLE001
        return 0

