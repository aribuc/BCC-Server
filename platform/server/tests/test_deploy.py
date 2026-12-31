"""Verwaltung > Freigaben: releases from the chats, approval needs the admin password; chat keys."""
import json

from conftest import H, add_user


def admin(client):
    add_user("admin", "geheim123", role="admin")
    assert client.post("/api/admin/login", json={"name": "admin", "password": "geheim123"}, headers=H).status_code == 200


def test_waiting_release_needs_password(client, env):
    admin(client)
    rid = "20261117-150000-ab12"
    (env["tmp"] / "deploy" / "requests" / f"{rid}.json").write_text(json.dumps(
        {"id": rid, "kind": "server", "status": "waiting", "sha": "a" * 40, "created": 1, "subjects": ["abc Neu: Kalender"], "diffstat": []}))
    (env["tmp"] / "deploy" / "logs" / f"{rid}.log").write_text("12:00 == Tests\n")
    d = client.get("/api/admin/deploy").json()
    assert [r["id"] for r in d["waiting"]] == [rid] and d["history"] == []
    assert client.get(f"/api/admin/deploy/{rid}/log").json()["log"].startswith("12:00")
    # wrong password -> nothing happens
    assert client.post(f"/api/admin/deploy/{rid}/approve", json={"password": "falsch"}, headers=H).status_code == 403
    assert not env["log"].exists() or f"deploy-approve {rid}" not in env["log"].read_text()
    assert client.post(f"/api/admin/deploy/{rid}/approve", json={"password": "geheim123"}, headers=H).json() == {"ok": True}
    assert f"deploy-approve {rid} admin" in env["log"].read_text()
    # bad ids never reach the helper
    assert client.post("/api/admin/deploy/..%2Fx/approve", json={"password": "geheim123"}, headers=H).status_code in (400, 404)
    assert client.get("/api/admin/deploy/x/log").status_code == 400


def test_look_for_an_update(client, env, monkeypatch):
    from bcc import config
    admin(client)
    f = env["tmp"] / "release"
    monkeypatch.setattr(config, "RELEASE", str(f))
    assert client.get("/api/admin/deploy").json()["version"] is None
    f.write_text("1798220668 4269de7\n")
    d = client.post("/api/admin/deploy/check", headers=H).json()
    assert (d["version"], d["waiting"]) == (1798220668, [])
    assert "update-check" in env["log"].read_text()
    client.cookies.clear()
    assert client.post("/api/admin/deploy/check", headers=H).status_code == 401


def test_release_pages_need_admin(client, env):
    add_user("anna", "4817")
    tok = client.post("/api/nas/login", json={"name": "anna", "password": "4817"}, headers=H).json()["token"]
    client.cookies.clear()
    a = {**H, "Authorization": "Bearer " + tok}
    assert client.get("/api/admin/deploy", headers=a).status_code == 401
    assert client.post("/api/admin/devkeys", json={"name": "x", "key": "ssh-ed25519 AAAA"}, headers=a).status_code == 401


def test_devkeys(client, env):
    admin(client)
    assert client.get("/api/admin/devkeys").json() == {"keys": []}
    assert client.post("/api/admin/devkeys", json={"name": "mia pc", "key": "ssh-ed25519 AAAAC3x"}, headers=H).json()["comment"] == "mia-pc"
    assert client.post("/api/admin/devkeys/remove", json={"fingerprint": "kaputt"}, headers=H).status_code == 400
