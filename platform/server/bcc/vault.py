"""Password manager (Vaultwarden): keeps its accounts in step with the BCC accounts.

Every person gets a vault account "<name>@bcc.home.arpa" (invited; the person sets an own master password
on the first visit – the PIN is far too weak for a password vault). Deleting a person deletes the vault account.
Talks to the Vaultwarden admin API on 127.0.0.1 only (the admin panel is blocked in Caddy).
"""
import http.cookiejar
import json
import os
import urllib.error
import urllib.parse
import urllib.request

from . import netconf

ADMIN_URL = os.environ.get("BCC_VAULT_ADMIN", "http://127.0.0.1:8095")
TOKEN_FILE = os.environ.get("BCC_VAULT_TOKEN", "/etc/bcc/vaultwarden.token")
PUBLIC_URL = f"https://{netconf.IP}:8445"
DOMAIN = "bcc.home.arpa"


class VaultError(Exception):
    pass


def email(name: str) -> str:
    return f"{name}@{DOMAIN}"


def available() -> bool:
    return os.path.exists(TOKEN_FILE)


_cached: list = [None, 0.0]   # admin session (cookie) is reused for 10 minutes


def _opener():
    import time
    if _cached[0] is not None and time.time() - _cached[1] < 600:
        return _cached[0]
    try:
        token = open(TOKEN_FILE).read().strip()
    except OSError:
        raise VaultError("Passwort-Manager ist nicht eingerichtet.")
    jar = http.cookiejar.CookieJar()
    op = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(jar))
    data = urllib.parse.urlencode({"token": token}).encode()
    try:
        op.open(urllib.request.Request(ADMIN_URL + "/admin", data=data, method="POST"), timeout=10).read()
    except Exception as e:  # noqa: BLE001
        raise VaultError(f"Passwort-Manager nicht erreichbar ({e})")
    if not any(c.name == "VW_ADMIN" for c in jar):
        raise VaultError("Anmeldung am Passwort-Manager fehlgeschlagen.")
    _cached[0], _cached[1] = op, time.time()
    return op


def _call(op, path: str, body: dict | None = None):
    req = urllib.request.Request(ADMIN_URL + path, data=None if body is None else json.dumps(body).encode(),
                                 method="GET" if body is None else "POST",
                                 headers={"Content-Type": "application/json", "Accept": "application/json"})
    try:
        with op.open(req, timeout=15) as r:
            text = r.read().decode() or "null"
    except urllib.error.HTTPError as e:
        _cached[0] = None          # e.g. admin session expired -> log in again next time
        raise VaultError(f"Passwort-Manager: Fehler {e.code}")
    return json.loads(text) if text.strip()[:1] in "[{" else None


def users() -> list[dict]:
    """Vault accounts: email, name, created / invited (no password set yet)."""
    op = _opener()
    out = []
    for u in _call(op, "/admin/users") or []:
        out.append({"id": u.get("id") or u.get("Id"), "email": (u.get("email") or u.get("Email") or "").lower(),
                    "invited": bool(u.get("_status") == 1 or u.get("userEnabled") is False and not u.get("lastActive")),
                    "last_active": u.get("lastActive") or u.get("LastActive")})
    return out


def invite(name: str) -> None:
    op = _opener()
    if any(u["email"] == email(name) for u in users()):
        return
    _call(op, "/admin/invite", {"email": email(name)})


def remove(name: str) -> None:
    op = _opener()
    for u in users():
        if u["email"] == email(name) and u["id"]:
            _call(op, f"/admin/users/{u['id']}/delete", {})


def sync(persons: list[str]) -> dict:
    """Invite every person that has no vault account yet."""
    have = {u["email"] for u in users()}
    added = [p for p in persons if email(p) not in have]
    for p in added:
        invite(p)
    return {"invited": added}
