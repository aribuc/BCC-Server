from conftest import H, add_user


def login_admin(client):
    add_user("admin", "adminpass1", role="admin")
    assert client.post("/api/admin/login", json={"name": "admin", "password": "adminpass1"}, headers=H).status_code == 200


def test_status_works(client, env):
    login_admin(client)
    s = client.get("/api/admin/status").json()
    assert {"cpu", "memory", "temps", "disks", "services", "history", "smart"} <= s.keys()


def test_create_change_delete_user(client, env):
    login_admin(client)
    r = client.post("/api/admin/users", json={"name": "Anna", "pin": "4817"}, headers=H)
    assert r.status_code == 200 and r.json()["name"] == "anna"
    assert "user-create anna" in env["log"].read_text()
    assert [u["name"] for u in client.get("/api/admin/users").json()] == ["anna"]
    assert client.post("/api/admin/users", json={"name": "anna", "pin": "4817"}, headers=H).status_code == 409
    assert client.post("/api/admin/users", json={"name": "admin", "pin": "4817"}, headers=H).status_code == 400
    assert client.post("/api/admin/users", json={"name": "bob", "pin": "12"}, headers=H).status_code == 400

    # the new account works on the NAS
    from fastapi.testclient import TestClient
    from bcc.main import app
    nas = TestClient(app, base_url="https://testserver")
    assert nas.post("/api/nas/login", json={"name": "anna", "password": "4817"}, headers=H).status_code == 200

    assert client.post("/api/admin/users/anna/pin", json={"pin": "5926"}, headers=H).status_code == 200
    assert nas.get("/api/nas/me").status_code == 401                 # old sessions ended after PIN change
    assert client.post("/api/admin/users/anna/delete", json={"confirm": "nein"}, headers=H).status_code == 400
    assert client.post("/api/admin/users/anna/delete", json={"confirm": "anna"}, headers=H).status_code == 200
    assert "user-delete anna" in env["log"].read_text()
    assert client.get("/api/admin/users").json() == []


def test_unban_clears_login_locks(client, env):
    from bcc import auth
    login_admin(client)
    for _ in range(10):
        auth.throttle.fail("10.0.0.9")
    assert client.get("/api/admin/security").json()["login_locks"][0]["ip"] == "10.0.0.9"
    assert client.post("/api/admin/security/unban", headers=H).status_code == 200
    assert client.get("/api/admin/security").json()["login_locks"] == []


def test_change_admin_password(client, env):
    login_admin(client)
    assert client.post("/api/admin/settings/password", json={"current": "x", "new": "neuesPasswort"}, headers=H).status_code == 400
    assert client.post("/api/admin/settings/password", json={"current": "adminpass1", "new": "kurz"}, headers=H).status_code == 400
    assert client.post("/api/admin/settings/password", json={"current": "adminpass1", "new": "neuesPasswort"}, headers=H).status_code == 200
    client.post("/api/admin/logout", headers=H)
    assert client.post("/api/admin/login", json={"name": "admin", "password": "neuesPasswort"}, headers=H).status_code == 200


def test_admin_endpoints_need_admin_session(client, env):
    for path in ["/api/admin/status", "/api/admin/users", "/api/admin/security"]:
        assert client.get(path).status_code == 401
    assert client.post("/api/admin/power", json={"action": "reboot", "password": "x"}, headers=H).status_code == 401
    assert client.post("/api/admin/services/dnsmasq/restart", headers=H).status_code == 401


def test_power_requires_password(client, env):
    login_admin(client)
    assert client.post("/api/admin/power", json={"action": "reboot", "password": "falsch"}, headers=H).status_code == 400
    assert client.post("/api/admin/power", json={"action": "selfdestruct", "password": "adminpass1"}, headers=H).status_code == 400
    assert "power" not in env["log"].read_text() if env["log"].exists() else True
    assert client.post("/api/admin/power", json={"action": "reboot", "password": "adminpass1"}, headers=H).status_code == 200
    assert "power reboot" in env["log"].read_text()


def test_power_off_until_a_time(client, env):
    login_admin(client)
    ask = lambda **x: client.post("/api/admin/power", json={"action": "poweroff", "password": "adminpass1", "until": 1800000000, **x}, headers=H)
    assert ask(password="falsch").status_code == 400
    assert ask(action="reboot").status_code == 400
    assert ask(until="morgen").status_code == 422
    assert not env["log"].exists() or "power" not in env["log"].read_text()
    r = ask()
    assert r.status_code == 200 and r.json() == {"ok": True, "wake": 1800000000}
    assert env["log"].read_text().split() == ["power-until", "1800000000"]          # no plain power off besides it
    assert any(e["detail"].startswith("Server: Herunterfahren bis ") for e in client.get("/api/admin/security").json()["events"])
    # the helper refuses (a backup is running): its reason reaches the user and nothing is noted as done
    r = ask(until=1000000000)
    assert r.status_code == 409 and r.json()["detail"] == "Gerade läuft: Backup."
    assert sum(e["detail"].startswith("Server: Herunterfahren bis ") for e in client.get("/api/admin/security").json()["events"]) == 1


def test_restart_service_and_container_whitelist(client, env):
    login_admin(client)
    assert client.post("/api/admin/services/dnsmasq/restart", headers=H).status_code == 200
    assert "service-restart dnsmasq" in env["log"].read_text()
    assert client.post("/api/admin/services/sshd%3Brm/restart", headers=H).status_code == 404
    assert client.post("/api/admin/services/cron/restart", headers=H).status_code == 404
    assert client.post("/api/admin/containers/vaultwarden/restart", headers=H).status_code == 200
    assert client.post("/api/admin/containers/postgres/restart", headers=H).status_code == 404



def test_notify_test(client, env):
    login_admin(client)
    assert client.post("/api/admin/notify/test", headers=H).status_code == 200
    assert "notify-test" in env["log"].read_text()


def test_ssh_keys(client, env):
    login_admin(client)
    assert client.get("/api/admin/ssh").json()["config"]["passwordauthentication"] == "no"
    r = client.post("/api/admin/ssh/keys", json={"name": "mia laptop", "key": "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIabc x"}, headers=H)
    assert r.status_code == 200
    assert "ssh-key-add mia-laptop" in env["log"].read_text()        # name sanitised, key only via stdin
    assert "AAAAC3" not in env["log"].read_text()
    bad = client.post("/api/admin/ssh/keys", json={"name": "x", "key": "hallo"}, headers=H)
    assert bad.status_code == 400 and "kein unterstützter" in bad.json()["detail"]
    assert client.post("/api/admin/ssh/keys", json={"name": "", "key": "ssh-ed25519 AAAA"}, headers=H).status_code == 400
    ok_fp = "SHA256:" + "A" * 43
    assert client.post("/api/admin/ssh/keys/remove", json={"fingerprint": ok_fp}, headers=H).status_code == 200
    last = client.post("/api/admin/ssh/keys/remove", json={"fingerprint": "SHA256:LAST" + "0" * 39}, headers=H)
    assert last.status_code == 400 and "letzte" in last.json()["detail"]
    assert client.post("/api/admin/ssh/keys/remove", json={"fingerprint": "rm -rf"}, headers=H).status_code == 400


def test_cert_qr(client, env):
    assert client.get("/api/admin/cert-qr").status_code == 401
    login_admin(client)
    r = client.get("/api/admin/cert-qr").json()
    assert r["url"] == "http://192.168.178.89" and "<svg" in r["svg"]


def test_network_drive_sync_and_backup(client, env):
    from bcc import db
    from fastapi.testclient import TestClient
    from bcc.main import app
    login_admin(client)
    client.post("/api/admin/users", json={"name": "neu", "pin": "4817"}, headers=H)
    assert client.get("/api/admin/users").json()[0]["network_drive"] is True    # set at creation
    # an older account without Samba password gets it at the next NAS login
    db.conn().execute("UPDATE users SET smb_synced = 0 WHERE name = 'neu'")
    log_before = env["log"].read_text()
    nas = TestClient(app, base_url="https://testserver")
    assert nas.post("/api/nas/login", json={"name": "neu", "password": "4817"}, headers=H).status_code == 200
    assert "user-passwd neu" in env["log"].read_text()[len(log_before):]
    assert client.get("/api/admin/users").json()[0]["network_drive"] is True
    # second login: nothing to do
    log_before = env["log"].read_text()
    nas.post("/api/nas/login", json={"name": "neu", "password": "4817"}, headers=H)
    assert "user-passwd" not in env["log"].read_text()[len(log_before):]
    # PIN change always updates the network drive password
    client.post("/api/admin/users/neu/pin", json={"pin": "5926"}, headers=H)
    assert env["log"].read_text().count("user-passwd neu") == 2
    assert client.post("/api/admin/backup/run", headers=H).status_code == 200
    assert "backup-now" in env["log"].read_text()


def test_backup_status_in_overview(client, env):
    import json
    from bcc import config
    login_admin(client)
    assert client.get("/api/admin/status").json()["backup"] is None
    with open(config.BACKUP_STATE, "w") as f:
        json.dump({"last_ok": 123, "result": "ok", "versions": 3}, f)
    assert client.get("/api/admin/status").json()["backup"]["versions"] == 3


def test_store_refuses_when_disk_missing(client, env, tmp_path, monkeypatch):
    from bcc import config, routes_store
    monkeypatch.setattr(config, "NAS_MOUNT", str(tmp_path))          # a plain folder, not a mount point
    try:
        routes_store._write(str(tmp_path / "store" / "x"), b"x")
    except Exception as e:  # noqa: BLE001
        assert getattr(e, "status_code", 0) == 503 and "nicht verbunden" in e.detail
    else:
        raise AssertionError("written although the NAS disk is missing")
    assert not (tmp_path / "store" / "x").exists()


def test_family_device(client, env):
    from fastapi.testclient import TestClient
    from bcc.main import app
    login_admin(client)
    r = client.post("/api/admin/users", json={"name": "familien-laptop", "pin": "4817", "kind": "device"}, headers=H)
    assert r.status_code == 200 and r.json()["folder"] == "Familie/Familien-Laptop"
    assert "device-create familien-laptop" in env["log"].read_text()
    assert not (env["users"] / "familien-laptop").exists()                  # no own NAS folder
    dev = [u for u in client.get("/api/admin/users").json() if u["name"] == "familien-laptop"][0]
    assert dev["kind"] == "device" and dev["network_drive"] is True
    # a family device cannot log into the NAS website / app
    nas = TestClient(app, base_url="https://testserver")
    assert nas.post("/api/nas/login", json={"name": "familien-laptop", "password": "4817"}, headers=H).status_code == 401
    assert client.post("/api/admin/users", json={"name": "x2", "pin": "4817", "kind": "root"}, headers=H).status_code == 400
    client.post("/api/admin/users/familien-laptop/pin", json={"pin": "5926"}, headers=H)
    assert "user-passwd familien-laptop" in env["log"].read_text()
    assert client.post("/api/admin/users/familien-laptop/delete", json={"confirm": "familien-laptop"}, headers=H).status_code == 200
    assert "device-delete familien-laptop" in env["log"].read_text()
    assert "user-delete familien-laptop" not in env["log"].read_text()


def test_family_device_has_own_share(client, env):
    login_admin(client)
    expected = "\\\\192.168.178.89\\familien-laptop"
    r = client.post("/api/admin/users", json={"name": "familien-laptop", "pin": "4817", "kind": "device"}, headers=H).json()
    assert r["share"] == expected
    dev = [u for u in client.get("/api/admin/users").json() if u["name"] == "familien-laptop"][0]
    assert dev["share"] == expected and dev["folder"] == "Familie/Familien-Laptop"



def test_connected_devices_list_and_end(client, env):
    from fastapi.testclient import TestClient
    from bcc.main import app
    from conftest import make_home
    add_user("anna", "4817")
    make_home(env, "anna")
    nas = TestClient(app, base_url="https://testserver")
    assert nas.post("/api/nas/login", json={"name": "anna", "password": "4817"},
                    headers={**H, "User-Agent": "Mozilla/5.0 (Windows NT 10.0) Chrome/130"}).status_code == 200
    login_admin(client)
    data = client.get("/api/admin/sessions").json()
    anna = [x for x in data["sessions"] if x["user"] == "anna"][0]
    assert anna["app_label"].startswith("NAS") and "Chrome" in anna["agent"] and "Windows" in anna["agent"]
    assert any(x["current"] for x in data["sessions"])
    assert client.post(f"/api/admin/sessions/{anna['id']}/end", headers=H).json() == {"ok": True}
    assert nas.get("/api/nas/me").status_code == 401


def test_nas_encryption_status_start_and_key(client, env, monkeypatch):
    assert client.get("/api/admin/nas-encryption").status_code == 401
    login_admin(client)
    st = client.get("/api/admin/nas-encryption").json()
    assert st["ok"] is True and st["encrypted"] is False
    # start needs the admin password; nothing reaches the root helper without it
    r = client.post("/api/admin/nas-encryption/start", json={"password": "falsch"}, headers=H)
    assert r.status_code == 400
    assert "encrypt-start" not in (env["log"].read_text() if env["log"].exists() else "")
    assert client.post("/api/admin/nas-encryption/start", json={"password": "adminpass1"}, headers=H).status_code == 200
    assert "encrypt-start" in env["log"].read_text()
    # recovery key: password required, error text passed on while the disk is not encrypted yet
    assert client.post("/api/admin/nas-encryption/key", json={"password": "falsch"}, headers=H).status_code == 400
    r = client.post("/api/admin/nas-encryption/key", json={"password": "adminpass1"}, headers=H)
    assert r.status_code == 400 and "noch nicht verschlüsselt" in r.json()["detail"]
    (env["tmp"] / "nas-key").write_text("x")
    monkeypatch.setenv("BCC_NAS_KEY", str(env["tmp"] / "nas-key"))
    assert client.post("/api/admin/nas-encryption/key", json={"password": "adminpass1"}, headers=H).json()["key"] == "ABCDE-FGHIJ"


def test_known_harmless_boot_messages_are_hidden(client, env, monkeypatch):
    from bcc import priv
    entries = [
        {"ts": 1, "unit": "kernel", "priority": 3, "message": "usbhid 1-6:1.3: couldn't find an input interrupt endpoint"},
        {"ts": 2, "unit": "kernel", "priority": 3, "message": "ACPI Error: AE_NOT_FOUND, During name lookup/catalog (20240827/psobject-220)"},
        {"ts": 3, "unit": "kernel", "priority": 3, "message": "ACPI BIOS Error (bug): Could not resolve symbol [\\_SB.PC00.TXHC.RHUB.SS02], AE_NOT_FOUND (20240827/dswload2-162)"},
        {"ts": 4, "unit": "kernel", "priority": 3, "message": "ACPI BIOS Error (bug): Could not resolve symbol [\\_SB.PC00.LPCB.EC0], AE_NOT_FOUND"},
        {"ts": 5, "unit": "kernel", "priority": 3, "message": "usb 2-1: device descriptor read/64, error -71"},
        {"ts": 6, "unit": "smbd.service", "priority": 3, "message": "usbhid 1-6:1.3: couldn't find an input interrupt endpoint"},
    ]
    monkeypatch.setattr(priv, "run_json", lambda *a, **k: entries)
    login_admin(client)
    assert [e["ts"] for e in client.get("/api/admin/errors").json()] == [4, 5, 6]   # other errors stay visible


def test_pages_live_when_one_part_does_not_answer(client, env, monkeypatch):
    """The network drive did not answer: the list of signed-in devices failed with it, and nobody could sign out a lost phone."""
    from bcc import priv
    add_user("admin", "geheim123", role="admin")
    assert client.post("/api/admin/login", json={"name": "admin", "password": "geheim123"}, headers=H).status_code == 200

    def broken(*a, **kw):
        raise priv.PrivError("Zeitüberschreitung")
    monkeypatch.setattr(priv, "run", broken)
    r = client.get("/api/admin/sessions")
    assert r.status_code == 200 and len(r.json()["sessions"]) == 1 and r.json()["smb"] == []
    for page in ("errors", "usb", "schedule"):
        r = client.get(f"/api/admin/{page}")
        assert r.status_code == 503 and "Zeitüberschreitung" in r.json()["detail"], page
    assert client.get("/api/admin/status").status_code == 200
