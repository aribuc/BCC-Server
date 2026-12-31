"""Login check for Home Assistant (/api/ha/check): HA lets the family log in with their BCC name + PIN.

Only Home Assistant on the server itself may ask (direct connection from 127.0.0.1 + key in /etc/bcc/ha-key).
Wrong PINs count towards the normal login lock (10 wrong in 10 minutes -> 15 minutes locked).
"""
import hmac

from fastapi import APIRouter, HTTPException, Request
from pydantic import BaseModel

from . import auth, config, db

router = APIRouter(prefix="/api/ha", tags=["homeassistant"])


class CheckIn(BaseModel):
    name: str
    password: str


def _key() -> str:
    try:
        with open(config.HA_KEY) as f:
            return f.read().strip()
    except OSError:
        return ""


@router.post("/check")
def check(body: CheckIn, request: Request):
    local = request.client is not None and request.client.host in ("127.0.0.1", "::1")
    key = _key()
    if not local or "x-forwarded-for" in request.headers or not key or \
            not hmac.compare_digest(request.headers.get("x-bcc-ha-key", ""), key):
        raise HTTPException(403, "Nicht erlaubt.")
    name = (body.name or "").strip().lower()
    lock = f"ha:{name}"                         # every HA login comes from 127.0.0.1 -> lock per name
    wait = auth.throttle.check(lock)
    if wait:
        return {"ok": False, "wait": wait}
    row = db.conn().execute("SELECT role, kind FROM users WHERE name = ?", (name,)).fetchone()
    ok = row is not None and row["kind"] != "device" and auth.verify_user_pw(name, body.password)
    if not ok:
        auth.throttle.fail(lock)
        db.log_event("login_failed", name[:40], "homeassistant", "homeassistant")
        return {"ok": False}
    auth.throttle.success(lock)
    db.log_event("login_ok", name, "homeassistant", "homeassistant")
    admin = row["role"] == "admin"
    return {"ok": True, "admin": admin, "display": "Admin" if admin else name.capitalize()}
