"""BCC Browser-Sync (extension for Firefox and Chromium, web/apps/browser): bookmarks, history and open tabs.

The server keeps sealed records only. A record id says its kind and nothing else: "b:" bookmark (random id), "h:" history
(HMAC of the address, key only on the person's devices), "t:" open tabs of one device. Everything readable (address,
title, folder, time) is inside the blob, encrypted on the device with a key derived from the person's own space key.

Devices read the feed (/changes since the last number) and write with the number they know for a record (base); if
somebody else was faster, the record comes back as a conflict and the device merges it first.
"""
import re
import secrets
import time

from fastapi import APIRouter, Depends, HTTPException
from pydantic import BaseModel, Field

from . import auth, db
from .routes_store import _b64, tx

router = APIRouter(prefix="/api/browser", tags=["browser"])
BROWSER = auth.session_for("browser")

ID_RE = re.compile(r"^[bht]:[A-Za-z0-9_-]{1,64}\Z")
MAX_BLOB = {"b": 64 * 1024, "h": 16 * 1024, "t": 1024 * 1024}
MAX_ITEMS = 150_000                 # per person
MAX_PUSH = 500
PAGE = 1000
HISTORY_DAYS = 90                   # like Chromium itself

SCHEMA = """
CREATE TABLE IF NOT EXISTS browser_feed (
    person      TEXT PRIMARY KEY REFERENCES users(name) ON DELETE CASCADE,
    epoch       TEXT NOT NULL,        -- new after "delete everything": devices start again from zero
    seq         INTEGER NOT NULL DEFAULT 0
);
CREATE TABLE IF NOT EXISTS browser_items (
    person      TEXT NOT NULL REFERENCES users(name) ON DELETE CASCADE,
    id          TEXT NOT NULL,
    blob        TEXT,                 -- sealed record, NULL = deleted
    seq         INTEGER NOT NULL,
    updated_at  INTEGER NOT NULL,
    PRIMARY KEY (person, id)
);
CREATE INDEX IF NOT EXISTS browser_items_seq ON browser_items (person, seq);
"""


class Item(BaseModel):
    id: str
    blob: str | None = None
    base: int | None = None           # the seq this device knows (0 = new); None = just write (own tabs, history)


class PushIn(BaseModel):
    epoch: str
    items: list[Item] = Field(max_length=MAX_PUSH)


def conn():
    c = db.conn()
    if getattr(conn, "_ready", None) != db.config.DB_PATH:
        c.executescript(SCHEMA)
        conn._ready = db.config.DB_PATH
    return c


def _feed(c, me: str):
    c.execute("INSERT OR IGNORE INTO browser_feed (person, epoch) VALUES (?, ?)", (me, secrets.token_urlsafe(9)))
    return c.execute("SELECT epoch, seq FROM browser_feed WHERE person = ?", (me,)).fetchone()


# ---------------------------------------------------------------- old and new copy in one browser
# Up to 1.1 the extension was loaded by hand. The one that updates itself counts as another extension for the browser, so for
# a while both can be installed there. Both would save every new bookmark, and it would be there twice: the old one pauses as
# long as the new one is in use on the same device (= same address). Only the new one tells its version; it is noted
# behind the name of the browser in the list of sign-ins.
MARK = " BCC-Browser-Sync/"
TOGETHER = 15 * 60                  # seconds; both ask every 5 minutes


def _others(s: auth.Session, new: bool) -> list:
    """The new copies or the old ones of this person that were in use on the same device just now (ids of their tabs)."""
    return [r["device"] for r in db.conn().execute(
        "SELECT o.device FROM sessions o JOIN sessions m ON m.token_hash = ? AND o.token_hash != m.token_hash AND o.user = m.user AND o.ip = m.ip "
        "WHERE o.app = 'browser' AND o.last_seen > ? AND (instr(o.agent, ?) > 0) = ?",
        (auth._th(s.token), int(time.time()) - TOGETHER, MARK, new))]


def _new_copy(s: auth.Session, version: str | None = None) -> bool:
    c, me = db.conn(), auth._th(s.token)
    agent = c.execute("SELECT agent FROM sessions WHERE token_hash = ?", (me,)).fetchone()["agent"]
    if version and not agent.endswith(MARK + version):
        agent = agent.split(MARK)[0] + MARK + version
        c.execute("UPDATE sessions SET agent = ? WHERE token_hash = ?", (agent, me))
    return MARK in agent


def _active(s: auth.Session = BROWSER) -> auth.Session:
    if not _new_copy(s) and _others(s, new=True):
        raise HTTPException(410, "Auf diesem Gerät läuft schon die neue Fassung der Erweiterung. Bitte diese alte entfernen.")
    return s


ACTIVE = Depends(_active)


def _drop_tabs(c, me: str, devices: list) -> None:
    """Otherwise the tabs of an old copy would stand there for another month as those of a further device."""
    for d in devices:
        with tx(c):
            seq = _feed(c, me)["seq"] + 1
            if c.execute("UPDATE browser_items SET blob = NULL, seq = ?, updated_at = ? WHERE person = ? AND id = ? AND blob IS NOT NULL",
                         (seq, int(time.time()), me, f"t:{d}")).rowcount:
                c.execute("UPDATE browser_feed SET seq = ? WHERE person = ?", (seq, me))


@router.get("/key")
def key(s: auth.Session = BROWSER):
    """The person's own space key, wrapped for the person (the extension derives its key from it). No other spaces."""
    from .routes_store import conn as store_conn   # noqa: PLC0415
    r = store_conn().execute("SELECT s.pub, m.wrap FROM spaces s JOIN space_members m ON m.space = s.id AND m.member = ? "
                             "WHERE s.id = ?", (s.user, f"own:{s.user}")).fetchone()
    if r is None:
        raise HTTPException(404, "Öffne zuerst einmal „Meine Dateien“ in der BCC-App oder auf der NAS-Website.")
    return dict(r)


@router.get("/changes")
def changes(since: int = 0, deleted: int = 0, v: str = "", s: auth.Session = BROWSER):
    """deleted=1: also deleted records when reading from the start (a device that had stopped syncing for a while).
    v = version of the extension (from 1.2 on). old in the answer: an old copy is still installed on this device."""
    c, me = conn(), s.user
    old = []
    if _new_copy(s, v if re.fullmatch(r"[0-9.]{1,20}", v) else None):
        old = _others(s, new=False)
        _drop_tabs(c, me, old)
    else:
        _active(s)
    f = _feed(c, me)
    # a new device (since = 0) does not need to hear about deleted records
    rows = c.execute("SELECT id, blob, seq FROM browser_items WHERE person = ? AND seq > ? AND (blob IS NOT NULL OR ?) "
                     "ORDER BY seq LIMIT ?", (me, since, since > 0 or deleted, PAGE + 1)).fetchall()
    more = len(rows) > PAGE
    rows = rows[:PAGE]
    return {"epoch": f["epoch"], "items": [dict(r) for r in rows], "seq": rows[-1]["seq"] if more else f["seq"], "more": more,
            **({"old": True} if old else {})}


@router.post("/push")
def push(body: PushIn, s: auth.Session = ACTIVE):
    c, me, now = conn(), s.user, int(time.time())
    for i in body.items:
        if not ID_RE.match(i.id):
            raise HTTPException(400, "Ungültiger Eintrag.")
        if i.blob is not None:
            _b64(i.blob, MAX_BLOB[i.id[0]], "Eintrag")
    done, conflicts = [], []
    with tx(c):
        f = _feed(c, me)
        if f["epoch"] != body.epoch:
            raise HTTPException(409, "Die Browser-Daten wurden gelöscht.")
        seq = f["seq"]
        known = {}
        for k in range(0, len(body.items), 200):
            ids = [i.id for i in body.items[k:k + 200]]
            known.update((r["id"], r) for r in c.execute(
                f"SELECT id, seq, blob IS NULL AS gone FROM browser_items WHERE person = ? AND id IN ({','.join('?' * len(ids))})", (me, *ids)))
        fresh = sum(1 for i in body.items if i.id not in known)
        if fresh and c.execute("SELECT COUNT(*) AS n FROM browser_items WHERE person = ?", (me,)).fetchone()["n"] + fresh > MAX_ITEMS:
            raise HTTPException(413, "Zu viele Browser-Daten.")
        for i in body.items:
            k = known.get(i.id)
            if i.base is not None and (k["seq"] if k else 0) != i.base:
                conflicts.append(i.id)
                continue
            if i.blob is None and (k is None or k["gone"]):      # nothing to delete
                done.append({"id": i.id, "seq": k["seq"] if k else 0})
                continue
            seq += 1
            c.execute("INSERT INTO browser_items (person, id, blob, seq, updated_at) VALUES (?,?,?,?,?) ON CONFLICT(person, id) "
                      "DO UPDATE SET blob = excluded.blob, seq = excluded.seq, updated_at = excluded.updated_at", (me, i.id, i.blob, seq, now))
            known[i.id] = {"seq": seq, "gone": i.blob is None}
            done.append({"id": i.id, "seq": seq})
        c.execute("DELETE FROM browser_items WHERE person = ? AND id >= 'h:' AND id < 'h;' AND updated_at < ?", (me, now - HISTORY_DAYS * 86400))
        c.execute("UPDATE browser_feed SET seq = ? WHERE person = ?", (seq, me))
    return {"done": done, "conflicts": conflicts}


@router.delete("")
def wipe(s: auth.Session = BROWSER):
    """Everything of this person goes; the browsers themselves keep what they have."""
    c, me = conn(), s.user
    with tx(c):
        _feed(c, me)
        c.execute("DELETE FROM browser_items WHERE person = ?", (me,))
        c.execute("UPDATE browser_feed SET epoch = ?, seq = 0 WHERE person = ?", (secrets.token_urlsafe(9), me))
    return {"ok": True}


@router.post("/logout")
def logout(s: auth.Session = BROWSER):
    auth.end_session(s.token)
    return {"ok": True}
