"""VPN profiles: Verwaltung uploads a FRITZ!Box WireGuard file, the BCC app picks it up once from the home network."""
from conftest import H, add_user
from test_admin import login_admin

CONF = """[Interface]
PrivateKey = oK56DE9Ue9zK76rAc8pBl6opph+1v36lm7cXXsQKrQM=
Address = 192.168.178.201/24
DNS = 192.168.178.1

[Peer]
PublicKey = GtL7fZc/bLnqZldpVofMCD6hDjrK28SsdLxevJ+qtKU=
PresharedKey = /UwcSPg38hW/D9Y3tcS1FOV0K1wuURMbS0sesJEP5ak=
AllowedIPs = 0.0.0.0/0
Endpoint = abcdefgh12345678.myfritz.net:51820
PersistentKeepalive = 25
"""
HOME = {**H, "X-Forwarded-For": "192.168.178.50"}


def test_vpn_profiles(client, env):
    from bcc import db
    login_admin(client)
    add_user("anna", "4817")
    # bad files are refused
    for bad in ("hallo", CONF.replace("PrivateKey", "Foo"), CONF.replace("Endpoint = abcdefgh12345678.myfritz.net:51820", "")):
        assert client.post("/api/admin/vpn", json={"user": "anna", "label": "Handy", "config": bad}, headers=H).status_code == 400
    assert client.post("/api/admin/vpn", json={"user": "niemand", "label": "Handy", "config": CONF}, headers=H).status_code == 400
    r = client.post("/api/admin/vpn", json={"user": "anna", "label": "Handy Anna", "config": CONF}, headers=H)
    assert r.status_code == 200 and r.json()["warning"] is None
    # a fixed IP gives a warning
    w = client.post("/api/admin/vpn", json={"user": "anna", "label": "Tablet", "config": conf(3).replace("abcdefgh12345678.myfritz.net", "84.10.1.2")}, headers=H)
    assert "fixed IP" in w.json()["warning"]
    client.post(f"/api/admin/vpn/{w.json()['id']}/delete", headers=H)
    lst = client.get("/api/admin/vpn").json()["profiles"]
    assert len(lst) == 1 and lst[0]["waiting"] and lst[0]["endpoint"] == "abcdefgh12345678.myfritz.net:51820"
    # stored encrypted: the private key is not in the database
    blob = db.conn().execute("SELECT blob FROM vpn_profiles").fetchone()["blob"]
    assert "oK56DE9" not in blob and "myfritz" not in blob
    client.cookies.clear()

    tok = client.post("/api/nas/login", json={"name": "anna", "password": "4817"}, headers=H).json()["token"]
    client.cookies.clear()
    a = {**HOME, "Authorization": "Bearer " + tok, "User-Agent": "BCC-App/1.0 (Android 15; Pixel)"}
    # not from outside the home network
    assert client.post("/api/nas/vpn/claim", headers={**a, "X-Forwarded-For": "84.1.2.3"}).json() == {"config": None}
    # not without login
    assert client.post("/api/nas/vpn/claim", headers=HOME).status_code == 401
    r = client.post("/api/nas/vpn/claim", headers=a).json()
    assert r["config"].strip() == CONF.strip() and r["label"] == "Handy Anna"
    # only once - the secret is gone afterwards
    assert client.post("/api/nas/vpn/claim", headers=a).json() == {"config": None}
    row = db.conn().execute("SELECT * FROM vpn_profiles").fetchone()
    assert row["blob"] is None and row["claimed_by"].startswith("BCC-App")
    # another person gets nothing
    add_user("ben", "1234")
    login_admin_again = client.post("/api/admin/login", json={"name": "admin", "password": "adminpass1"}, headers=H)
    assert login_admin_again.status_code == 200
    client.post("/api/admin/vpn", json={"user": "anna", "label": "Handy 2", "config": conf(2)}, headers=H)
    assert client.get("/api/admin/vpn").json()["profiles"][1]["claimed_by"].startswith("BCC-App")
    client.cookies.clear()
    tb = client.post("/api/nas/login", json={"name": "ben", "password": "1234"}, headers=H).json()["token"]
    client.cookies.clear()
    assert client.post("/api/nas/vpn/claim", headers={**HOME, "Authorization": "Bearer " + tb}).json() == {"config": None}


def test_vpn_tampered_or_no_key(client, env, monkeypatch):
    import pytest
    from fastapi import HTTPException
    from bcc import config, routes_vpn
    sealed = routes_vpn.seal("geheim")
    assert routes_vpn.unseal(sealed) == "geheim"
    import base64
    raw = bytearray(base64.b64decode(sealed))
    raw[-1] ^= 1
    with pytest.raises(HTTPException):
        routes_vpn.unseal(base64.b64encode(bytes(raw)).decode())
    monkeypatch.setattr(config, "VPN_KEY", str(env["tmp"] / "missing"))
    with pytest.raises(HTTPException):
        routes_vpn.seal("x")


def test_vpn_migrates_old_table(env, monkeypatch, tmp_path):
    """Old databases (user NOT NULL, no keyhash/pool) are rebuilt on start without losing rows."""
    import sqlite3
    from bcc import config, db
    path = str(tmp_path / "old.db")
    o = sqlite3.connect(path)
    o.executescript("""
    CREATE TABLE users (name TEXT PRIMARY KEY, pin_hash TEXT, created_at INTEGER);
    INSERT INTO users (name, pin_hash, created_at) VALUES ('anna', 'x', 1);
    CREATE TABLE vpn_profiles (id INTEGER PRIMARY KEY AUTOINCREMENT,
        user TEXT NOT NULL REFERENCES users(name) ON DELETE CASCADE, label TEXT NOT NULL, endpoint TEXT, blob TEXT,
        created_at INTEGER NOT NULL, claimed_at INTEGER, claimed_by TEXT);
    INSERT INTO vpn_profiles (user, label, endpoint, blob, created_at) VALUES ('anna', 'Handy', 'x:1', 'b', 5);
    """)
    o.commit(); o.close()
    monkeypatch.setattr(config, "DB_PATH", path)
    for _ in range(2):   # twice: the rebuild must be safe to run again
        db._local.conn = None
        c = db.conn()
        cols = {r["name"]: r for r in c.execute("PRAGMA table_info(vpn_profiles)")}
        assert "keyhash" in cols and "pool" in cols and cols["user"]["notnull"] == 0
        rows = c.execute("SELECT user, label, blob, pool FROM vpn_profiles").fetchall()
        assert [tuple(r) for r in rows] == [("anna", "Handy", "b", 0)]
    db._local.conn = None


KEYS = ["aK56DE9Ue9zK76rAc8pBl6opph+1v36lm7cXXsQKrQM=", "bK56DE9Ue9zK76rAc8pBl6opph+1v36lm7cXXsQKrQM=",
        "cK56DE9Ue9zK76rAc8pBl6opph+1v36lm7cXXsQKrQM=", "dK56DE9Ue9zK76rAc8pBl6opph+1v36lm7cXXsQKrQM="]


def conf(i: int) -> str:
    return CONF.replace("oK56DE9Ue9zK76rAc8pBl6opph+1v36lm7cXXsQKrQM=", KEYS[i])


def test_vpn_pool_upload(client, env):
    from bcc import db
    files = [{"name": "wg_handy1.conf", "config": conf(0)}, {"name": "wg_handy2.conf", "config": conf(1)},
             {"name": "kopie.conf", "config": conf(1)}, {"name": "kaputt.conf", "config": "hallo"},
             {"name": "wg_handy3.conf", "config": conf(2)}]
    assert client.post("/api/admin/vpn/pool", json={"files": files}, headers=H).status_code in (401, 403)
    login_admin(client)
    r = client.post("/api/admin/vpn/pool", json={"files": files}, headers=H)
    assert r.status_code == 200
    j = r.json()
    assert j["added"] == 3
    errs = {e["name"]: e["error"] for e in j["errors"]}
    assert set(errs) == {"kopie.conf", "kaputt.conf"} and "already been added" in errs["kopie.conf"]
    lst = client.get("/api/admin/vpn").json()
    assert lst["pool_left"] == 3
    labels = sorted(p["label"] for p in lst["profiles"])
    assert labels == ["wg_handy1", "wg_handy2", "wg_handy3"]
    assert all(p["user"] is None and p["pool"] is False and p["waiting"] for p in lst["profiles"])
    # stored encrypted, not twice
    for row in db.conn().execute("SELECT blob, keyhash FROM vpn_profiles"):
        assert "K56DE9" not in row["blob"] and len(row["keyhash"]) == 64
    again = client.post("/api/admin/vpn/pool", json={"files": [files[0]]}, headers=H).json()
    assert again["added"] == 0 and "already been added" in again["errors"][0]["error"]
    add_user("anna", "4817")
    assert client.post("/api/admin/vpn", json={"user": "anna", "label": "X", "config": conf(0)}, headers=H).status_code == 400
    # at most 20 files at once, nothing stored then
    many = [{"name": f"f{i}.conf", "config": conf(3)} for i in range(21)]
    assert client.post("/api/admin/vpn/pool", json={"files": many}, headers=H).status_code == 400
    assert client.get("/api/admin/vpn").json()["pool_left"] == 3
    # a fixed IP gives a warning, long names are cut
    w = client.post("/api/admin/vpn/pool", json={"files": [{"name": "x" * 80 + ".conf",
                    "config": conf(3).replace("abcdefgh12345678.myfritz.net", "84.10.1.2")}]}, headers=H).json()
    assert w["added"] == 1 and any("fixed IP" in x for x in w["warnings"])
    assert max(len(p["label"]) for p in client.get("/api/admin/vpn").json()["profiles"]) == 60


def test_vpn_pool_claim(client, env, monkeypatch):
    import time as _t
    from bcc import db
    login_admin(client)
    add_user("anna", "4817")
    add_user("ben", "1234")
    add_user("tv", "5555")
    db.conn().execute("UPDATE users SET kind = 'device' WHERE name = 'tv'")
    client.post("/api/admin/vpn/pool", json={"files": [{"name": "wg_a.conf", "config": conf(0)},
                                                      {"name": "wg_b.conf", "config": conf(1)}]}, headers=H)
    client.post("/api/admin/vpn", json={"user": "anna", "label": "Handy Anna", "config": conf(2)}, headers=H)
    client.cookies.clear()

    def token(name, pw):
        t = client.post("/api/nas/login", json={"name": name, "password": pw}, headers=H).json()["token"]
        client.cookies.clear()
        return {**HOME, "Authorization": "Bearer " + t, "User-Agent": "BCC-App/1.0"}
    a, b = token("anna", "4817"), token("ben", "1234")
    left = lambda: db.conn().execute("SELECT COUNT(*) FROM vpn_profiles WHERE user IS NULL AND blob IS NOT NULL").fetchone()[0]
    # own profile first
    assert client.post("/api/nas/vpn/claim", headers=a).json()["label"] == "Handy Anna"
    assert left() == 2
    # then the oldest of the stock, now belongs to anna
    r = client.post("/api/nas/vpn/claim", headers=a).json()
    assert r["label"] == "wg_a" and KEYS[0] in r["config"]
    row = db.conn().execute("SELECT user, pool, blob FROM vpn_profiles WHERE label = 'wg_a'").fetchone()
    assert (row["user"], row["pool"], row["blob"]) == ("anna", 1, None)
    # at most one from the stock per hour
    assert client.post("/api/nas/vpn/claim", headers=a).json() == {"config": None}
    # not from outside the home network
    assert client.post("/api/nas/vpn/claim", headers={**b, "X-Forwarded-For": "84.1.2.3"}).json() == {"config": None}
    assert left() == 1
    # family devices (network drive only) get nothing
    assert client.post("/api/nas/login", json={"name": "tv", "password": "5555"}, headers=H).status_code != 200
    client.cookies.clear()
    from bcc import routes_vpn
    assert routes_vpn._take_from_stock(db.conn(), "tv", int(_t.time()), "x") is None
    assert left() == 1
    # an hour later anna may take the next one; then the stock is empty
    now = _t.time()
    monkeypatch.setattr(_t, "time", lambda: now + 3601)
    assert client.post("/api/nas/vpn/claim", headers=a).json()["label"] == "wg_b"
    assert left() == 0
    assert client.post("/api/nas/vpn/claim", headers=b).json() == {"config": None}
    # the list shows who got what
    assert client.post("/api/admin/login", json={"name": "admin", "password": "adminpass1"}, headers=H).status_code == 200
    lst = client.get("/api/admin/vpn").json()
    assert lst["pool_left"] == 0
    assert {(p["label"], p["user"], p["pool"]) for p in lst["profiles"]} == {
        ("wg_a", "anna", True), ("wg_b", "anna", True), ("Handy Anna", "anna", False)}


def test_vpn_duplicate_race(client, env, monkeypatch):
    """Two uploads at the same moment both pass the first check: the database itself refuses the second copy."""
    from bcc import db, routes_vpn
    login_admin(client)
    monkeypatch.setattr(routes_vpn, "_known", lambda keyhash: False)   # as if both requests checked at once
    f = {"name": "wg_a.conf", "config": conf(0)}
    assert client.post("/api/admin/vpn/pool", json={"files": [f]}, headers=H).json()["added"] == 1
    j = client.post("/api/admin/vpn/pool", json={"files": [f]}, headers=H).json()
    assert j["added"] == 0 and "already been added" in j["errors"][0]["error"]
    add_user("anna", "4817")
    r = client.post("/api/admin/vpn", json={"user": "anna", "label": "X", "config": conf(0)}, headers=H)
    assert r.status_code == 400 and "already been added" in r.json()["detail"]
    assert db.conn().execute("SELECT COUNT(*) FROM vpn_profiles").fetchone()[0] == 1
