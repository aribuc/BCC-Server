"""Home Assistant login with BCC accounts (/api/ha/check)."""
import pytest
from fastapi import HTTPException
from starlette.requests import Request

from conftest import add_user


def req(host="127.0.0.1", headers=None):
    hdrs = [(k.lower().encode(), v.encode()) for k, v in (headers or {}).items()]
    return Request({"type": "http", "method": "POST", "path": "/api/ha/check", "headers": hdrs, "client": (host, 5555)})


def test_ha_login_check(client, env, monkeypatch):
    from bcc import config, db, routes_ha
    key = env["tmp"] / "ha-key"
    key.write_text("k123")
    monkeypatch.setattr(config, "HA_KEY", str(key))
    add_user("admin", "geheim123", role="admin")
    add_user("anna", "4817")
    add_user("familien-laptop", "1111")
    db.conn().execute("UPDATE users SET kind = 'device' WHERE name = 'familien-laptop'")
    ok = {"X-BCC-HA-Key": "k123"}
    body = routes_ha.CheckIn
    assert routes_ha.check(body(name="anna", password="4817"), req(headers=ok)) == {"ok": True, "admin": False, "display": "Anna"}
    assert routes_ha.check(body(name="Admin", password="geheim123"), req(headers=ok))["admin"] is True
    assert routes_ha.check(body(name="anna", password="0000"), req(headers=ok)) == {"ok": False}
    assert routes_ha.check(body(name="familien-laptop", password="1111"), req(headers=ok)) == {"ok": False}
    # only from the server itself, with the key, never through Caddy
    for r in (req(headers={"X-BCC-HA-Key": "wrong"}), req(host="192.168.178.50", headers=ok),
              req(headers={**ok, "X-Forwarded-For": "1.2.3.4"})):
        with pytest.raises(HTTPException):
            routes_ha.check(body(name="anna", password="4817"), r)
    # through the network (test client) -> refused
    assert client.post("/api/ha/check", json={"name": "anna", "password": "4817"}, headers=ok).status_code == 403
    # 10 wrong PINs lock the name
    for _ in range(10):
        routes_ha.check(body(name="anna", password="0000"), req(headers=ok))
    assert routes_ha.check(body(name="anna", password="4817"), req(headers=ok))["ok"] is False
