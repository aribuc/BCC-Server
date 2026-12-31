"""Logins of the apps and websites, plus "who am I" and the storage quota.

The files themselves live in the end-to-end encrypted store (routes_store.py). The old file APIs of the NAS
website, the photo app and the PC sync were removed after the changeover (2026-11-29); only their logins stay,
because every app signs in through them:
  /api/nas/login     NAS website and BCC app (cookie or Bearer token, session type "nas")
  /api/sync/login    BCC-Sync for Windows: people and family devices (session "pcsync" / "dev")
  /api/photos/login  BCC Gallerie (session "photos")
"""
import os
import shutil

from fastapi import APIRouter, HTTPException, Request, Response
from pydantic import BaseModel

from . import auth, config, db, quota
from .safety import say

router = APIRouter(tags=["accounts"])
NAS = auth.session_for("nas")
PHOTOS = auth.session_for("photos")


class LoginIn(BaseModel):
    name: str
    password: str


class ReportIn(BaseModel):
    text: str


def device_folder(name: str) -> str:
    """familien-laptop -> Familien-Laptop (same rule as bcc-priv)"""
    return "-".join(p.capitalize() for p in name.split("-"))


def _app_request(request: Request) -> str:
    """Apps send X-BCC-Request: 1 (blocks forged form posts from other websites). Returns the client IP."""
    if request.headers.get("x-bcc-request") != "1":
        raise HTTPException(403, "Ungültige Anfrage.")
    ip = auth.client_ip(request)
    wait = auth.throttle.check(ip)
    if wait:
        raise HTTPException(429, f"Zu viele Fehlversuche. Bitte in {max(1, wait // 60)} Minute(n) erneut versuchen.")
    return ip


def _check_pin(ip: str, body: LoginIn, app: str, devices: bool) -> tuple[str, bool]:
    """(name, is a family device) - or 401 after a wrong name/PIN."""
    name = (body.name or "").strip().lower()
    row = db.conn().execute("SELECT role, kind FROM users WHERE name = ?", (name,)).fetchone()
    ok = row is not None and row["role"] == "user" and (devices or row["kind"] != "device")
    if not ok or not auth.verify_user_pw(name, body.password):
        auth.throttle.fail(ip)
        db.log_event("login_failed", name[:40], ip, app)
        raise HTTPException(401, "Benutzername oder PIN falsch.")
    auth.throttle.success(ip)
    db.log_event("login_ok", name, ip, app)
    return name, row["kind"] == "device"


# ---------------------------------------------------------------- NAS website + BCC app
@router.post("/api/nas/login")
def nas_login(body: LoginIn, request: Request, response: Response):
    return auth.login(request, response, "nas", body.name, body.password)


@router.post("/api/nas/logout")
def nas_logout(response: Response, s: auth.Session = NAS):
    auth.end_session(s.token)
    auth.clear_cookie(response, "nas")
    return {"ok": True}


@router.get("/api/nas/me")
def me(s: auth.Session = NAS):
    return {"user": s.user}


@router.get("/api/nas/usage")
def usage(s: auth.Session = NAS):
    du = shutil.disk_usage(os.path.dirname(config.NAS_USERS))
    return {"own": quota.user_used(s.user), "disk_total": du.total, "disk_free": du.free, **quota.summary(s.user)}


@router.get("/api/sync/info")
def info(s: auth.Session = NAS):
    return {"user": s.user, "photos": "Fotos", **quota.summary(s.user)}


@router.post("/api/app/report")
def app_report(body: ReportIn, request: Request):
    """Crash/error reports of the Android app -> server log (journalctl -u bcc-api). Home network (or VPN) only."""
    if request.headers.get("x-bcc-request") != "1":
        raise HTTPException(403, "Ungültige Anfrage.")
    print(f"APP REPORT from {say(auth.client_ip(request))}: " + say(body.text[:6000].replace("\n", " | ")), flush=True)
    return {"ok": True}


# ---------------------------------------------------------------- BCC-Sync for Windows
@router.post("/api/sync/login")
def sync_login(body: LoginIn, request: Request):
    """People (own files + family folder) and family devices (only their folder). The session is restricted:
    no NAS website, no Verwaltung (a stolen token is of little use)."""
    ip = _app_request(request)
    name, device = _check_pin(ip, body, "sync", devices=True)
    token = auth.create_session(name, "dev" if device else "pcsync", ip, request.headers.get("user-agent", ""))
    return {"user": name, "token": token, "kind": "device" if device else "person",
            "folder": f"{quota.FAMILY}/{device_folder(name)}" if device else None}


# ---------------------------------------------------------------- BCC Gallerie
@router.post("/api/photos/login")
def photos_login(body: LoginIn, request: Request):
    """Name + PIN of a person. Answer: {"user", "token"} - send the token as `Authorization: Bearer <token>`."""
    ip = _app_request(request)
    name, _ = _check_pin(ip, body, "photos", devices=False)
    return {"user": name, "token": auth.create_session(name, "photos", ip, request.headers.get("user-agent", ""))}


@router.post("/api/photos/logout")
def photos_logout(s: auth.Session = PHOTOS):
    auth.end_session(s.token)
    return {"ok": True}


@router.get("/api/photos/info")
def photos_info(s: auth.Session = PHOTOS):
    return {"user": s.user, "handy_backup": "Handy-Backup", "family": quota.FAMILY, "gallery": "Galerie",
            **quota.summary(s.user)}
