"""Login without sending the PIN (/api/auth/srp/*) and the invisible switch from the old login."""
import secrets

import pytest

from bcc import srp
from conftest import H, add_user


@pytest.fixture(autouse=True)
def fast_kdf(monkeypatch, env):
    from bcc import config
    monkeypatch.setattr(config, "SRP_MIN_ITER", 1000)


def register(client, token, name, pin, iters=1000):
    salt = secrets.token_bytes(16)
    v = srp.verifier(name, pin, salt, iters)
    r = client.post("/api/auth/srp/register", json={"salt": srp.b64e(salt), "iter": iters, "v": srp.b64e(srp.pad(v))},
                    headers={**H, "Authorization": "Bearer " + token})
    return r


def old_login(client, name, pin, path="/api/calendar/login"):
    r = client.post(path, json={"name": name, "password": pin}, headers=H)
    assert r.status_code == 200, r.text
    client.cookies.clear()
    return r.json()["token"]


def srp_login(client, name, pin, app="calendar", device=None):
    r = client.post("/api/auth/srp/start", json={"name": name, "app": app}, headers=H)
    assert r.status_code == 200, r.text
    st = r.json()
    if st["mode"] != "srp":
        return st, None
    a = secrets.randbits(256)
    A, m1, k = srp.client_proof(name, pin, srp.b64d(st["salt"]), st["iter"], a, int.from_bytes(srp.b64d(st["B"]), "big"))
    body = {"sid": st["sid"], "A": srp.b64e(srp.pad(A)), "M1": srp.b64e(m1)}
    if device:
        body["device"] = device
    r = client.post("/api/auth/srp/finish", json=body, headers=H)
    client.cookies.clear()
    if r.status_code == 200:
        assert srp.b64d(r.json()["M2"]) == srp.H(srp.pad(A), m1, k)
    return st, r


def test_start_unknown_is_legacy(client):
    st, _ = srp_login(client, "niemand", "1234")
    assert st == {"mode": "legacy"}


def test_start_without_verifier_is_legacy(client):
    add_user("anna", "4817")
    st, _ = srp_login(client, "anna", "4817")
    assert st == {"mode": "legacy"}


def test_register_then_login(client):
    add_user("anna", "4817")
    tok = old_login(client, "anna", "4817")
    assert register(client, tok, "anna", "4817").status_code == 200
    st, r = srp_login(client, "anna", "4817")
    assert st["mode"] == "srp" and r.status_code == 200, r.text
    me = client.get("/api/calendar/me", headers={**H, "Authorization": "Bearer " + r.json()["token"]})
    assert me.status_code == 200
    _, r = srp_login(client, "anna", "4817", app="nas")
    assert r.status_code == 200 and r.json()["user"] == "anna"


def test_wrong_pin_fails_and_throttles(client):
    from bcc import config
    add_user("anna", "4817")
    register(client, old_login(client, "anna", "4817"), "anna", "4817")
    for _ in range(config.LOGIN_MAX_FAILS):
        _, r = srp_login(client, "anna", "0000")
        assert r.status_code == 401
    r = client.post("/api/auth/srp/start", json={"name": "anna", "app": "calendar"}, headers=H)
    assert r.status_code == 429


def test_sid_single_use(client):
    add_user("anna", "4817")
    register(client, old_login(client, "anna", "4817"), "anna", "4817")
    st = client.post("/api/auth/srp/start", json={"name": "anna", "app": "calendar"}, headers=H).json()
    A, m1, _ = srp.client_proof("anna", "4817", srp.b64d(st["salt"]), st["iter"], 99, int.from_bytes(srp.b64d(st["B"]), "big"))
    body = {"sid": st["sid"], "A": srp.b64e(srp.pad(A)), "M1": srp.b64e(m1)}
    assert client.post("/api/auth/srp/finish", json=body, headers=H).status_code == 200
    assert client.post("/api/auth/srp/finish", json=body, headers=H).status_code == 401


def test_device_not_for_calendar(client):
    from bcc import db
    add_user("laptop", "9999")
    db.conn().execute("UPDATE users SET kind = 'device' WHERE name = 'laptop'")
    tok = client.post("/api/sync/login", json={"name": "laptop", "password": "9999"}, headers=H).json()["token"]
    assert register(client, tok, "laptop", "9999").status_code == 200
    _, r = srp_login(client, "laptop", "9999", app="calendar")
    assert r.status_code == 401
    _, r = srp_login(client, "laptop", "9999", app="sync")
    assert r.status_code == 200 and r.json()["kind"] == "device"


def test_admin_login(client):
    add_user("admin", "geheim123", role="admin")
    tok = old_login(client, "admin", "geheim123", "/api/admin/login")
    assert register(client, tok, "admin", "geheim123").status_code == 200
    _, r = srp_login(client, "admin", "geheim123", app="admin")
    assert r.status_code == 200
    _, r = srp_login(client, "admin", "geheim123", app="nas")
    assert r.status_code == 401


def test_register_needs_session(client):
    r = client.post("/api/auth/srp/register", json={"salt": "AA", "iter": 1000, "v": "AA"}, headers=H)
    assert r.status_code == 401


def test_register_rejects_weak_kdf(client, monkeypatch):
    from bcc import config
    monkeypatch.setattr(config, "SRP_MIN_ITER", 100000)
    add_user("anna", "4817")
    assert register(client, old_login(client, "anna", "4817"), "anna", "4817", iters=1000).status_code == 400


def test_set_pin_resets_verifier(client):
    from test_admin import login_admin
    add_user("anna", "4817")
    register(client, old_login(client, "anna", "4817"), "anna", "4817")
    login_admin(client)
    hdr = H
    assert client.post("/api/admin/users/anna/pin", json={"pin": "5555"}, headers=hdr).status_code == 200
    client.cookies.clear()
    st, _ = srp_login(client, "anna", "5555")
    assert st == {"mode": "legacy"}


def test_set_pin_with_verifier(client):
    from test_admin import login_admin
    add_user("anna", "4817")
    login_admin(client)
    hdr = H
    salt = secrets.token_bytes(16)
    v = srp.verifier("anna", "5555", salt, 1000)
    r = client.post("/api/admin/users/anna/pin", headers=hdr,
                    json={"pin": "5555", "srp": {"salt": srp.b64e(salt), "iter": 1000, "v": srp.b64e(srp.pad(v))}})
    assert r.status_code == 200
    client.cookies.clear()
    _, r = srp_login(client, "anna", "5555")
    assert r.status_code == 200


def test_an_open_session_cannot_replace_the_pin(client):
    """Whoever got hold of a session (borrowed tablet, copied token of the photo app) could set a new login for the account."""
    add_user("anna", "4817")
    add_user("admin", "geheim123", role="admin")
    assert register(client, old_login(client, "anna", "4817"), "anna", "4817").status_code == 200
    tok = srp_login(client, "anna", "4817")[1].json()["token"]
    assert register(client, tok, "anna", "9999").status_code == 409
    assert srp_login(client, "anna", "9999")[1].status_code == 401
    assert srp_login(client, "anna", "4817")[1].status_code == 200
    # the Verwaltung: a new password needs the old one, this way must not go around it
    r = client.post("/api/admin/login", json={"name": "admin", "password": "geheim123"}, headers=H)
    client.cookies.clear()
    assert register(client, r.json()["token"], "admin", "geheim123").status_code == 200
    assert register(client, r.json()["token"], "admin", "eigenes-pw").status_code == 409


def test_a_login_begun_with_the_old_pin_ends_with_it(client):
    """PIN changed between the two steps of a login: the old PIN still opened a session that nobody signed out any more."""
    from bcc import auth
    add_user("anna", "4817")
    assert register(client, old_login(client, "anna", "4817"), "anna", "4817").status_code == 200
    st = client.post("/api/auth/srp/start", json={"name": "anna", "app": "calendar"}, headers=H).json()
    A, m1, _ = srp.client_proof("anna", "4817", srp.b64d(st["salt"]), st["iter"], 12345, int.from_bytes(srp.b64d(st["B"]), "big"))
    salt = secrets.token_bytes(16)
    auth.store_srp("anna", {"salt": srp.b64e(salt), "iter": 1000, "v": srp.b64e(srp.pad(srp.verifier("anna", "1357", salt, 1000)))})
    r = client.post("/api/auth/srp/finish", json={"sid": st["sid"], "A": srp.b64e(srp.pad(A)), "M1": srp.b64e(m1)}, headers=H)
    assert r.status_code == 401
