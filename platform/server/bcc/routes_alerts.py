"""Server messages in the BCC Android app: /api/alerts/*   (own small message service, no ntfy)

Server scripts send a message with /usr/local/sbin/bcc-notify -> POST /api/alerts/publish
(only from the server itself, with the key in /etc/bcc/alerts-key). Messages are kept 7 days.
A phone is switched on once with the admin password (session type "alerts": only this stream,
no Verwaltung) and keeps one connection open; new messages arrive within about a second.
"""
import asyncio
import hmac
import json
import re
import time

from fastapi import APIRouter, HTTPException, Request
from fastapi.responses import StreamingResponse
from pydantic import BaseModel

from . import auth, config, db

router = APIRouter(prefix="/api/alerts", tags=["alerts"])
ALERTS = auth.session_for("alerts")
KEEP = 7 * 86400
KEEPALIVE = 45          # seconds between keepalive lines (the app reconnects after 120 s of silence)

SCHEMA = """
CREATE TABLE IF NOT EXISTS alerts (
    id INTEGER PRIMARY KEY AUTOINCREMENT, time INTEGER NOT NULL, title TEXT NOT NULL,
    message TEXT NOT NULL, priority INTEGER NOT NULL);
"""


def _c():
    c = db.conn()
    c.executescript(SCHEMA)
    return c


def _event(r) -> str:
    return json.dumps({"id": str(r["id"]), "time": r["time"], "event": "message", "title": r["title"],
                       "message": r["message"], "priority": r["priority"]}, ensure_ascii=False) + "\n"


class LoginIn(BaseModel):
    password: str
    device: str = ""


@router.post("/login")
def login(body: LoginIn, request: Request):
    """Admin password -> {"token"} for this phone (stays valid while the phone connects at least every 30 days)."""
    if request.headers.get("x-bcc-request") != "1":
        raise HTTPException(403, "Ungültige Anfrage.")
    ip = auth.client_ip(request)
    wait = auth.throttle.check(ip)
    if wait:
        raise HTTPException(429, f"Zu viele Fehlversuche. Bitte in {max(1, wait // 60)} Minute(n) erneut versuchen.")
    admins = [r["name"] for r in db.conn().execute("SELECT name FROM users WHERE role = 'admin'").fetchall()]
    name = next((a for a in admins if auth.verify_user_pw(a, body.password)), None)
    if name is None:
        auth.throttle.fail(ip)
        db.log_event("login_failed", "admin", ip, "alerts")
        raise HTTPException(401, "Admin-Passwort falsch.")
    auth.throttle.success(ip)
    device = re.sub(r"[^\w .-]", "", body.device)[:60]
    agent = request.headers.get("user-agent", "")
    token = auth.create_session(name, "alerts", ip, agent)
    db.log_event("admin_action", name, ip, f"Server-Nachrichten in der App eingeschaltet ({device or agent[:60]})")
    return {"token": token}


@router.post("/logout")
def logout(s: auth.Session = ALERTS):
    auth.end_session(s.token)
    return {"ok": True}


class PublishIn(BaseModel):
    title: str
    message: str = ""
    priority: int = 3


def _key() -> str:
    try:
        with open(config.ALERTS_KEY) as f:
            return f.read().strip()
    except OSError:
        return ""


def only_here(request: Request) -> None:
    """Only for the server's own scripts (bcc-notify, bcc-remind): direct connection from 127.0.0.1 + key."""
    local = request.client is not None and request.client.host in ("127.0.0.1", "::1")
    key = _key()
    if not local or "x-forwarded-for" in request.headers or not key or \
            not hmac.compare_digest(request.headers.get("x-bcc-alert-key", ""), key):
        raise HTTPException(403, "Nicht erlaubt.")


@router.post("/publish")
def publish(body: PublishIn, request: Request):
    """A message of the server for the phones (bcc-notify)."""
    only_here(request)
    c = _c()
    now = int(time.time())
    cur = c.execute("INSERT INTO alerts (time, title, message, priority) VALUES (?,?,?,?)",
                    (now, body.title[:200], body.message[:4000], max(1, min(5, body.priority))))
    c.execute("DELETE FROM alerts WHERE time < ?", (now - KEEP,))
    return {"id": str(cur.lastrowid)}


@router.get("/stream")
async def stream(since: str = "", wait: bool = True, s: auth.Session = ALERTS):
    """Newline-separated JSON, one line per event: first {"event": "open"}, then "message" events
    (id, time, title, message, priority 1-5) and a "keepalive" about every 45 s.
    since = id of the last message the phone has -> everything after it comes first.
    wait=false: only what is there, then the answer ends (for polling)."""
    if since and not re.match(r"^[A-Za-z0-9]{1,32}\Z", since):
        raise HTTPException(400, "Ungültiger Wert für since.")
    c = _c()
    newest = c.execute("SELECT coalesce(max(id), 0) FROM alerts").fetchone()[0]
    last = int(since) if since.isdigit() else newest      # unknown id (e.g. from the old ntfy) -> only new ones
    if last > newest:
        last = 0              # database from a backup: the numbers started again below the one the phone knows

    async def lines():
        nonlocal last
        yield json.dumps({"id": str(newest), "time": int(time.time()), "event": "open"}) + "\n"
        quiet = 0.0
        while True:
            # signed out in the Verwaltung (lost phone) or password changed: the open connection ends, too
            if wait and not db.conn().execute("SELECT 1 FROM sessions WHERE token_hash = ?", (auth._th(s.token),)).fetchone():
                return
            rows = db.conn().execute("SELECT * FROM alerts WHERE id > ? ORDER BY id LIMIT 200", (last,)).fetchall()
            for r in rows:
                last = r["id"]
                yield _event(r)
            if not wait:
                return
            if rows:
                quiet = 0.0
            await asyncio.sleep(1)
            quiet += 1
            if quiet >= KEEPALIVE:
                quiet = 0.0
                now = int(time.time())       # a phone that stays connected for weeks is in use, its sign-in does not run out
                db.conn().execute("UPDATE sessions SET last_seen = ? WHERE token_hash = ? AND last_seen < ?", (now, auth._th(s.token), now - 3600))
                yield json.dumps({"id": str(last), "time": int(time.time()), "event": "keepalive"}) + "\n"

    return StreamingResponse(lines(), media_type="application/x-ndjson",
                             headers={"Cache-Control": "no-store", "X-Content-Type-Options": "nosniff"})
