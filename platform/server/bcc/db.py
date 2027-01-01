"""SQLite storage for accounts and sessions."""
import os
import sqlite3
import threading
import time

from . import config

_local = threading.local()
setup = threading.RLock()       # tables are made and changed by one thread at a time: after an update several open the database at once

SCHEMA = """
CREATE TABLE IF NOT EXISTS users (
    name        TEXT PRIMARY KEY,
    pw_hash     TEXT,                 -- NULL: not migrated yet, verify against Samba once
    role        TEXT NOT NULL CHECK (role IN ('user', 'admin')),
    created_at  INTEGER NOT NULL,
    last_login  INTEGER
);
CREATE TABLE IF NOT EXISTS sessions (
    token_hash  TEXT PRIMARY KEY,
    user        TEXT NOT NULL REFERENCES users(name) ON DELETE CASCADE,
    app         TEXT NOT NULL,        -- 'admin' | 'nas'
    created_at  INTEGER NOT NULL,
    last_seen   INTEGER NOT NULL,
    ip          TEXT
);
CREATE TABLE IF NOT EXISTS events (
    id          INTEGER PRIMARY KEY AUTOINCREMENT,
    ts          INTEGER NOT NULL,
    kind        TEXT NOT NULL,        -- 'login_ok' | 'login_failed' | 'admin_action'
    user        TEXT,
    ip          TEXT,
    detail      TEXT
);
CREATE INDEX IF NOT EXISTS events_ts ON events(ts);
CREATE TABLE IF NOT EXISTS file_owner (
    key         TEXT PRIMARY KEY,     -- 'fam/<path in Familie>' | 'usr/<user>/<path>'
    user        TEXT NOT NULL,        -- who uploaded / created it via website or app
    ts          INTEGER NOT NULL
);
CREATE TABLE IF NOT EXISTS vpn_profiles (
    id          INTEGER PRIMARY KEY AUTOINCREMENT,
    user        TEXT REFERENCES users(name) ON DELETE CASCADE,   -- NULL = stock (Vorrat), any new device may take it
    label       TEXT NOT NULL,        -- e.g. "Mum's phone"
    endpoint    TEXT,                 -- FRITZ!Box address (shown in the administration)
    blob        TEXT,                 -- encrypted config; NULL once the app has picked it up
    created_at  INTEGER NOT NULL,
    claimed_at  INTEGER,
    claimed_by  TEXT,                 -- app/device that picked it up
    keyhash     TEXT,                 -- sha256 of the device key: the same file is not stored twice
    pool        INTEGER NOT NULL DEFAULT 0   -- 1 = came from the stock
);
CREATE TABLE IF NOT EXISTS cal_push (      -- devices that ring for the calendar although it is closed (push.py)
    id          TEXT PRIMARY KEY,     -- made by the browser
    session     TEXT NOT NULL UNIQUE REFERENCES sessions(token_hash) ON DELETE CASCADE,   -- signed out: no more messages
    user        TEXT NOT NULL REFERENCES users(name) ON DELETE CASCADE,
    name        TEXT NOT NULL,        -- e.g. "Safari · iPad"
    endpoint    TEXT NOT NULL UNIQUE, -- address at the push service of the browser maker
    p256dh      TEXT NOT NULL,        -- the browser's keys for the encryption of the message (RFC 8291)
    auth        TEXT NOT NULL,
    card        TEXT NOT NULL,        -- key, time zone and hidden calendars of the device, only readable for the person's devices
    rev         INTEGER NOT NULL DEFAULT 1,   -- counts new cards; a list made for an older one is refused
    fresh       INTEGER NOT NULL DEFAULT 0,   -- 1 = the list fits the card and the calendars the person may see
    seq         INTEGER NOT NULL DEFAULT 0,   -- change number of the calendar the list was made from
    made        INTEGER NOT NULL DEFAULT 0,   -- the list covers this time (ms) ...
    until       INTEGER NOT NULL DEFAULT 0,   -- ... until this one
    stale       INTEGER NOT NULL DEFAULT 0,   -- needs a new list since (ms), 0 = no
    nudges      INTEGER NOT NULL DEFAULT 0,   -- how often it was asked to open the calendar because of that
    nudged      INTEGER NOT NULL DEFAULT 0,   -- ... and when last (ms)
    error       TEXT NOT NULL DEFAULT '',     -- why the last message did not get through
    created_at  INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS cal_push_user ON cal_push(user);
CREATE TABLE IF NOT EXISTS cal_push_queue (
    device      TEXT NOT NULL REFERENCES cal_push(id) ON DELETE CASCADE,
    id          TEXT NOT NULL,        -- says nothing about the event
    at          INTEGER NOT NULL,     -- rings then (ms)
    exp         INTEGER NOT NULL,     -- pointless after that
    box         TEXT NOT NULL,        -- what the device shows, sealed for it; empty once it is sent
    due         INTEGER NOT NULL,     -- next try
    tries       INTEGER NOT NULL DEFAULT 0,
    sent        INTEGER NOT NULL DEFAULT 0,   -- when (ms); the row stays for a while so that nothing rings twice
    PRIMARY KEY (device, id)
);
CREATE INDEX IF NOT EXISTS cal_push_due ON cal_push_queue(due) WHERE sent = 0;
"""
# a session that carries calendar reminders: its login ends like every other one, but the row stays - the reminders hang on it
RINGS = "EXISTS (SELECT 1 FROM cal_push WHERE session = sessions.token_hash)"


def conn() -> sqlite3.Connection:
    c, path = getattr(_local, "conn", None), config.DB_PATH
    if c is None or getattr(_local, "path", None) != path:
        with setup:
            c = _open(path)
        _local.conn, _local.path = c, path
    return c


def _open(path: str) -> sqlite3.Connection:
    os.makedirs(os.path.dirname(path), exist_ok=True)
    c = sqlite3.connect(path, timeout=10, isolation_level=None)
    c.row_factory = sqlite3.Row
    c.execute("PRAGMA foreign_keys = ON")
    c.execute("PRAGMA journal_mode = WAL")
    c.executescript(SCHEMA)
    cols = {r["name"] for r in c.execute("PRAGMA table_info(users)")}
    if "smb_synced" not in cols:   # 1 = Samba password matches the PIN (network drive works)
        c.execute("ALTER TABLE users ADD COLUMN smb_synced INTEGER NOT NULL DEFAULT 0")
    if "kind" not in cols:         # 'person' = own NAS folder; 'device' = family device, network drive only
        c.execute("ALTER TABLE users ADD COLUMN kind TEXT NOT NULL DEFAULT 'person'")
    if "srp_v" not in cols:        # SRP-6a verifier (login without sending the PIN, see srp.py); NULL = old login only
        c.execute("ALTER TABLE users ADD COLUMN srp_salt TEXT")
        c.execute("ALTER TABLE users ADD COLUMN srp_iter INTEGER")
        c.execute("ALTER TABLE users ADD COLUMN srp_v TEXT")
    scols = {r["name"] for r in c.execute("PRAGMA table_info(sessions)")}
    if "agent" not in scols:       # browser / app / program of the session (shown under "Devices")
        c.execute("ALTER TABLE sessions ADD COLUMN agent TEXT NOT NULL DEFAULT ''")
    if "device" not in scols:      # paired device of the session (E2E keys); revoking it ends the session
        c.execute("ALTER TABLE sessions ADD COLUMN device TEXT")
    if _vpn_old(c):   # VPN stock: user may be empty -> rebuild the table
        c.execute("PRAGMA foreign_keys = OFF")
        try:
            c.execute("BEGIN IMMEDIATE")   # one writer: another thread may have rebuilt it meanwhile
            if not _vpn_old(c):
                c.execute("COMMIT")
                raise _Done
            c.execute("DROP TABLE IF EXISTS vpn_profiles_new")
            c.execute("CREATE TABLE vpn_profiles_new " + _VPN_COLS)
            c.execute("INSERT INTO vpn_profiles_new (id, user, label, endpoint, blob, created_at, claimed_at, claimed_by) "
                      "SELECT id, user, label, endpoint, blob, created_at, claimed_at, claimed_by FROM vpn_profiles")
            c.execute("DROP TABLE vpn_profiles")
            c.execute("ALTER TABLE vpn_profiles_new RENAME TO vpn_profiles")
            c.execute("COMMIT")
        except _Done:
            pass
        except Exception:
            c.execute("ROLLBACK")   # old table stays untouched
            raise
        finally:
            c.execute("PRAGMA foreign_keys = ON")
    # the same FRITZ!Box file never twice, even when two uploads come at the same moment
    c.execute("CREATE UNIQUE INDEX IF NOT EXISTS vpn_keyhash ON vpn_profiles(keyhash) WHERE keyhash IS NOT NULL")
    return c


class _Done(Exception):
    """Another thread finished the rebuild first."""


def _vpn_old(c) -> bool:
    cols = {r["name"]: r for r in c.execute("PRAGMA table_info(vpn_profiles)")}
    return "pool" not in cols or bool(cols["user"]["notnull"])


# columns of vpn_profiles (same as in SCHEMA), used to rebuild old tables
_VPN_COLS = SCHEMA.split("CREATE TABLE IF NOT EXISTS vpn_profiles ", 1)[1].split("\n);", 1)[0] + "\n)"


def log_event(kind: str, user: str | None = None, ip: str | None = None, detail: str = "") -> None:
    c = conn()
    c.execute("INSERT INTO events (ts, kind, user, ip, detail) VALUES (?, ?, ?, ?, ?)",
              (int(time.time()), kind, user, ip, detail[:500]))
    # keep 90 days
    c.execute("DELETE FROM events WHERE ts < ?", (int(time.time()) - 90 * 86400,))
