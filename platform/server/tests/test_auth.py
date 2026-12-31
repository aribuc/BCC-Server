import time

from conftest import H, add_user, make_home


def test_admin_login_and_logout(client, env):
    add_user("admin", "adminpass1", role="admin")
    r = client.post("/api/admin/login", json={"name": "admin", "password": "adminpass1"}, headers=H)
    assert r.status_code == 200
    assert "bcc_admin" in client.cookies
    assert "max-age" not in r.headers["set-cookie"].lower()  # session cookie: ends with the browser
    assert client.get("/api/admin/me").json()["user"] == "admin"
    assert client.post("/api/admin/logout", headers=H).status_code == 200
    assert client.get("/api/admin/me").status_code == 401


def test_login_requires_csrf_header(client, env):
    add_user("admin", "adminpass1", role="admin")
    r = client.post("/api/admin/login", json={"name": "admin", "password": "adminpass1"})
    assert r.status_code == 403


def test_wrong_password_and_unknown_user(client, env):
    add_user("admin", "adminpass1", role="admin")
    assert client.post("/api/admin/login", json={"name": "admin", "password": "nope"}, headers=H).status_code == 401
    assert client.post("/api/admin/login", json={"name": "x", "password": "nope"}, headers=H).status_code == 401


def test_family_user_cannot_use_admin_and_admin_cannot_use_nas(client, env):
    add_user("admin", "adminpass1", role="admin")
    add_user("anna", "4817", role="user")
    assert client.post("/api/admin/login", json={"name": "anna", "password": "4817"}, headers=H).status_code == 401
    assert client.post("/api/nas/login", json={"name": "admin", "password": "adminpass1"}, headers=H).status_code == 401
    assert client.post("/api/nas/login", json={"name": "Anna", "password": "4817"}, headers=H).status_code == 200


def test_nas_cookie_is_persistent(client, env):
    add_user("anna", "4817")
    r = client.post("/api/nas/login", json={"name": "anna", "password": "4817"}, headers=H)
    assert "max-age" in r.headers["set-cookie"].lower()


def test_admin_cookie_does_not_work_for_nas(client, env):
    add_user("admin", "adminpass1", role="admin")
    r = client.post("/api/admin/login", json={"name": "admin", "password": "adminpass1"}, headers=H)
    token = r.json()["token"]
    assert client.get("/api/nas/me", headers={"Authorization": f"Bearer {token}"}).status_code == 401


def test_admin_idle_timeout(client, env, monkeypatch):
    from bcc import config, db
    add_user("admin", "adminpass1", role="admin")
    client.post("/api/admin/login", json={"name": "admin", "password": "adminpass1"}, headers=H)
    db.conn().execute("UPDATE sessions SET last_seen = ?", (int(time.time()) - config.ADMIN_IDLE - 5,))
    assert client.get("/api/admin/me").status_code == 401


def test_background_polling_does_not_extend_admin_session(client, env):
    from bcc import config, db
    add_user("admin", "adminpass1", role="admin")
    client.post("/api/admin/login", json={"name": "admin", "password": "adminpass1"}, headers=H)
    old = int(time.time()) - config.ADMIN_IDLE + 60
    db.conn().execute("UPDATE sessions SET last_seen = ?", (old,))
    assert client.get("/api/admin/me", headers={"X-BCC-Background": "1"}).status_code == 200
    assert db.conn().execute("SELECT last_seen FROM sessions").fetchone()[0] == old
    client.get("/api/admin/me")
    assert db.conn().execute("SELECT last_seen FROM sessions").fetchone()[0] > old


def test_throttle_blocks_only_login_after_10_failures(client, env):
    add_user("anna", "4817")
    for _ in range(10):
        client.post("/api/nas/login", json={"name": "anna", "password": "0000"}, headers=H)
    r = client.post("/api/nas/login", json={"name": "anna", "password": "4817"}, headers=H)
    assert r.status_code == 429
    assert client.get("/api/health").status_code == 200


def test_account_without_pin_cannot_log_in(client, env):
    # without a stored PIN nobody can log in (Samba fallback was removed with the network drive)
    add_user("mia", None, pw_hash=False)
    make_home(env, "mia")
    assert client.post("/api/nas/login", json={"name": "mia", "password": "irgendwas"}, headers=H).status_code == 401
    assert "smb-verify" not in (env["log"].read_text() if env["log"].exists() else "")


def test_legacy_scrypt_admin_hash(client, env):
    import hashlib
    from bcc import db
    salt = b"0123456789abcdef"
    h = hashlib.scrypt(b"oldadmin99", salt=salt, n=2 ** 15, r=8, p=1, maxmem=64 * 1024 * 1024).hex()
    db.conn().execute("INSERT INTO users (name, pw_hash, role, created_at) VALUES ('admin', ?, 'admin', 0)",
                      (f"scrypt${salt.hex()}${h}",))
    assert client.post("/api/admin/login", json={"name": "admin", "password": "oldadmin99"}, headers=H).status_code == 200
    assert db.conn().execute("SELECT pw_hash FROM users WHERE name='admin'").fetchone()[0].startswith("$argon2")
