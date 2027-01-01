"""Verwaltung: updates from GitHub and releases from the chats (approve server/website releases), chat keys (git-only access).

Releases are written by bcc-dev (root) into /var/lib/bcc-deploy/requests (readable for group nas).
Approving needs the admin password again - a stolen session alone can't put code live.
"""
import json
import os
import re

from fastapi import APIRouter, HTTPException, Request
from pydantic import BaseModel

from . import auth, config, db, priv

router = APIRouter(prefix="/api/admin", tags=["deploy"])
ADMIN = auth.session_for("admin")
ID_RE = re.compile(r"^\d{8}-\d{6}-[a-z0-9]{4}\Z")


def _requests() -> list[dict]:
    d = os.path.join(config.DEPLOY_DIR, "requests")
    out = []
    try:
        names = sorted((n for n in os.listdir(d) if n.endswith(".json")), reverse=True)[:60]
    except OSError:
        return out
    for n in names:
        try:
            with open(os.path.join(d, n)) as f:
                r = json.load(f)
        except (OSError, ValueError):
            continue
        r.pop("file", None)
        out.append(r)
    return out


def _version() -> int | None:
    try:
        with open(config.RELEASE) as f:
            m = re.match(r"\d{10}", f.read())
        return int(m[0]) if m else None
    except OSError:
        return None


@router.get("/deploy")
def deploy_list(s: auth.Session = ADMIN):
    rs = _requests()
    return {"version": _version(), "waiting": [r for r in rs if r.get("status") == "waiting"], "history": [r for r in rs if r.get("status") != "waiting"]}


@router.post("/deploy/check")
def deploy_check(s: auth.Session = ADMIN):
    try:
        priv.run("update-check")
    except priv.PrivError as e:
        raise HTTPException(502, str(e)) from e
    return deploy_list(s)


@router.get("/deploy/{rid}/log")
def deploy_log(rid: str, s: auth.Session = ADMIN):
    if not ID_RE.match(rid):
        raise HTTPException(400, "Ungültige Nummer.")
    try:
        with open(os.path.join(config.DEPLOY_DIR, "logs", f"{rid}.log"), errors="replace") as f:
            text = f.read()
    except OSError:
        text = ""
    return {"log": text[-60000:]}


class ApproveIn(BaseModel):
    password: str


@router.post("/deploy/{rid}/approve")
def deploy_approve(rid: str, body: ApproveIn, request: Request, s: auth.Session = ADMIN):
    if not ID_RE.match(rid):
        raise HTTPException(400, "Ungültige Nummer.")
    ip = auth.client_ip(request)
    if auth.throttle.check(ip):
        raise HTTPException(429, "Zu viele Fehlversuche – bitte später erneut.")
    if not auth.verify_user_pw(s.user, body.password):
        auth.throttle.fail(ip)
        db.log_event("login_failed", s.user, ip, "deploy-approve")
        raise HTTPException(403, "Admin-Passwort falsch.")
    auth.throttle.success(ip)
    try:
        priv.run("deploy-approve", rid, s.user)
    except priv.PrivError as e:
        raise HTTPException(400, str(e)) from e
    db.log_event("admin_action", s.user, ip, f"Release {rid} freigegeben")
    return {"ok": True}


@router.post("/deploy/{rid}/reject")
def deploy_reject(rid: str, request: Request, s: auth.Session = ADMIN):
    if not ID_RE.match(rid):
        raise HTTPException(400, "Ungültige Nummer.")
    try:
        priv.run("deploy-reject", rid, s.user)
    except priv.PrivError as e:
        raise HTTPException(400, str(e)) from e
    db.log_event("admin_action", s.user, auth.client_ip(request), f"Release {rid} abgelehnt")
    return {"ok": True}


# ---------------------------------------------------------------- chat keys (git only)
class KeyIn(BaseModel):
    name: str
    key: str


class KeyRemoveIn(BaseModel):
    fingerprint: str


@router.get("/devkeys")
def devkeys(s: auth.Session = ADMIN):
    try:
        return priv.run_json("devkey-info")
    except priv.PrivError as e:
        raise HTTPException(500, f"Schlüssel nicht lesbar: {e}") from e


@router.post("/devkeys")
def devkey_add(body: KeyIn, request: Request, s: auth.Session = ADMIN):
    name = re.sub(r"[^A-Za-z0-9._@-]", "-", (body.name or "").strip())[:40].strip("-")
    key = (body.key or "").strip()
    if not name or not key or len(key) > 16000:
        raise HTTPException(400, "Bitte Namen und öffentlichen Schlüssel angeben.")
    try:
        out = priv.run_json("devkey-add", name, stdin=key)
    except priv.PrivError as e:
        raise HTTPException(400, str(e)) from e
    db.log_event("admin_action", s.user, auth.client_ip(request), f"Chat-Schlüssel {name} hinzugefügt")
    return out


@router.post("/devkeys/remove")
def devkey_remove(body: KeyRemoveIn, request: Request, s: auth.Session = ADMIN):
    if not re.match(r"^SHA256:[A-Za-z0-9+/]{43}\Z", body.fingerprint or ""):
        raise HTTPException(400, "Ungültiger Fingerabdruck.")
    try:
        priv.run("devkey-remove", body.fingerprint)
    except priv.PrivError as e:
        raise HTTPException(400, str(e)) from e
    db.log_event("admin_action", s.user, auth.client_ip(request), f"Chat-Schlüssel {body.fingerprint[:20]}… entfernt")
    return {"ok": True}
