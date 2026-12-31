"""Server messages for the Android app (/api/alerts/*)."""
import json

from conftest import H, add_user, make_home


def test_alerts_need_the_admin_password(client, env, monkeypatch):
    from bcc import config, db
    key = env["tmp"] / "alerts-key"
    key.write_text("secret")
    monkeypatch.setattr(config, "ALERTS_KEY", str(key))
    add_user("admin", "geheim123", role="admin")
    add_user("anna", "4817")
    make_home(env, "anna")
    assert client.post("/api/alerts/login", json={"password": "4817"}, headers=H).status_code == 401
    assert client.post("/api/alerts/login", json={"password": "geheim123"}).status_code == 403
    tok = client.post("/api/alerts/login", json={"password": "geheim123", "device": "Pixel"}, headers=H).json()["token"]
    a = {**H, "Authorization": "Bearer " + tok}
    # publishing only from the server itself (the test client is not 127.0.0.1)
    assert client.post("/api/alerts/publish", json={"title": "x"}, headers={"X-BCC-Alert-Key": "secret"}).status_code == 403
    from bcc import routes_alerts
    c = routes_alerts._c()
    c.execute("INSERT INTO alerts (time, title, message, priority) VALUES (1, 'BCC: Platte fast voll', 'noch 5 %', 4)")
    lines = [json.loads(l) for l in client.get("/api/alerts/stream", params={"since": "0", "wait": "false"}, headers=a).text.splitlines()]
    assert lines[0]["event"] == "open"
    assert lines[1]["event"] == "message" and lines[1]["title"] == "BCC: Platte fast voll" and lines[1]["priority"] == 4
    # an unknown id (from the old ntfy) -> only new messages, nothing old again
    assert len(client.get("/api/alerts/stream", params={"since": "jHBYk0j0AMGo", "wait": "false"}, headers=a).text.splitlines()) == 1
    assert client.get("/api/alerts/stream", params={"since": "../x"}, headers=a).status_code == 400
    # the token is good for nothing else - not even the Verwaltung
    assert client.get("/api/admin/status", headers=a).status_code == 401
    # a NAS login can't read the messages
    nas = client.post("/api/nas/login", json={"name": "anna", "password": "4817"}, headers=H).json()["token"]
    client.cookies.clear()
    assert client.get("/api/alerts/stream", headers={**H, "Authorization": "Bearer " + nas}).status_code == 401
    assert client.post("/api/alerts/logout", headers=a).status_code == 200
    assert client.get("/api/alerts/stream", headers=a).status_code == 401


def _phone(client, env):
    from bcc import routes_alerts
    add_user("admin", "geheim123", role="admin")
    tok = client.post("/api/alerts/login", json={"password": "geheim123", "device": "Pixel"}, headers=H).json()["token"]
    return tok, routes_alerts


def test_a_signed_out_phone_gets_no_more_messages(client, env, monkeypatch):
    """Signed out in the Verwaltung (lost phone): its open connection went on delivering for as long as it lasted."""
    import asyncio
    tok, ra = _phone(client, env)
    from bcc import auth, db

    async def go():
        async def no_wait(_):
            return None
        r = await ra.stream(since="", wait=True, s=auth.Session("admin", "alerts", tok))
        it = r.body_iterator
        assert json.loads(await it.__anext__())["event"] == "open"
        monkeypatch.setattr(ra.asyncio, "sleep", no_wait)
        ra._c().execute("INSERT INTO alerts (time, title, message, priority) VALUES (1, 'eins', '', 3)")
        assert json.loads(await it.__anext__())["title"] == "eins"
        db.conn().execute("UPDATE sessions SET last_seen = 5")
        assert json.loads(await it.__anext__())["event"] == "keepalive"
        assert db.conn().execute("SELECT last_seen FROM sessions").fetchone()["last_seen"] > 5     # in use: does not run out
        auth.end_session(tok)
        ra._c().execute("INSERT INTO alerts (time, title, message, priority) VALUES (2, 'geheim', '', 3)")
        return [x async for x in it]
    assert asyncio.run(go()) == []


def test_messages_after_a_restored_backup(client, env):
    """The phone knows number 500, the restored database is at 1: every new message was taken for an old one."""
    tok, ra = _phone(client, env)
    ra._c().execute("INSERT INTO alerts (time, title, message, priority) VALUES (1, 'Platte fast voll', '', 4)")
    for since in ("500", "9" * 32):
        r = client.get("/api/alerts/stream", params={"since": since, "wait": "false"}, headers={**H, "Authorization": "Bearer " + tok})
        assert [json.loads(x).get("title") for x in r.text.splitlines()] == [None, "Platte fast voll"]
