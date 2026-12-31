import os
import stat
import sys
import time

import pytest

sys.path.insert(0, os.path.dirname(os.path.dirname(__file__)))

FAKE_PRIV = """#!/bin/sh
# test double for bcc-priv: records calls, creates folders
echo "$@" >> "$BCC_TEST_LOG"
case "$1" in
  user-create) mkdir -p "$BCC_NAS_USERS/$2/Familie" "$BCC_NAS_TRASH/$2" ;;
  user-delete) rm -rf "$BCC_NAS_USERS/$2" ;;
  device-create) echo '{"folder": "x"}' ;;
  bans) echo '{"sshd": []}' ;;
  power-until) [ "$2" = 1000000000 ] && { echo "Gerade läuft: Backup." >&2; exit 1; } || echo '{"wake": '$2'}' ;;
  schedule-get) echo '{"rules": [{"name": "Jede Nacht", "enabled": true, "off": "23:00", "on": "06:30", "days": [0, 1, 2, 3, 4], "next": ""}], "rtc": true, "last": {"time": 1798000000, "result": "von Hand ausgeschaltet, Wecker 23.12. 07:00"}}' ;;
  smart|docker|journal) echo '[]' ;;
  encrypt-check) echo '{"ok": true, "problems": [], "encrypted": false, "running": false, "resume": false, "state": null, "used": 1000}' ;;
  nas-key) [ -f "$BCC_NAS_KEY" ] && echo '{"key": "ABCDE-FGHIJ", "label": "bcc-nas", "type": "LUKS2"}' || { echo "Die NAS-Platte ist noch nicht verschlüsselt." >&2; exit 1; } ;;
  devkey-info) echo '{"keys": []}' ;;
  devkey-add) read k; echo '{"fingerprint": "SHA256:x", "type": "ED25519", "bits": 256, "comment": "'$2'"}' ;;
  deploy-approve|deploy-reject) [ -f "$BCC_DEPLOY_DIR/requests/$2.json" ] || { echo "Unbekannte Nummer" >&2; exit 1; } ;;
  ssh-info) echo '{"user": "bccsysusr", "keys": [], "logins": [], "failed_30d": 0, "config": {"passwordauthentication": "no"}}' ;;
  ssh-key-add) read k; case "$k" in "ssh-ed25519 AAAA"*) echo '{"fingerprint": "SHA256:x", "type": "ED25519", "bits": 256, "comment": "'$2'"}' ;; *) echo "Das ist kein unterstützter öffentlicher SSH-Schlüssel" >&2; exit 1 ;; esac ;;
  ssh-key-remove) [ "$2" = "SHA256:LAST000000000000000000000000000000000000000" ] && { echo "Das ist der letzte Schlüssel" >&2; exit 1; } || true ;;
esac
"""


@pytest.fixture()
def env(tmp_path, monkeypatch):
    users, family, trash = tmp_path / "users", tmp_path / "familie", tmp_path / "trash"
    for d in (users, family, trash):
        d.mkdir()
    priv = tmp_path / "bcc-priv"
    priv.write_text(FAKE_PRIV)
    priv.chmod(priv.stat().st_mode | stat.S_IEXEC)
    log = tmp_path / "priv.log"
    monkeypatch.setenv("BCC_TEST_LOG", str(log))
    monkeypatch.setenv("BCC_NAS_USERS", str(users))
    monkeypatch.setenv("BCC_NAS_TRASH", str(trash))
    from bcc import config, auth, system
    monkeypatch.setattr(config, "DB_PATH", str(tmp_path / "bcc.db"))
    monkeypatch.setattr(config, "NAS_USERS", str(users))
    monkeypatch.setattr(config, "NAS_FAMILY", str(family))
    monkeypatch.setattr(config, "STORE", str(tmp_path / "store"))
    monkeypatch.setattr(config, "PRIV", str(priv))
    from bcc import vault
    monkeypatch.setattr(vault, "TOKEN_FILE", str(tmp_path / "no-vault-token"))   # no password manager in tests
    monkeypatch.setattr(config, "USE_SUDO", False)
    monkeypatch.setattr(config, "HEALTH_STATE", str(tmp_path / "health.state"))
    monkeypatch.setattr(config, "BACKUP_STATE", str(tmp_path / "backup.json"))
    monkeypatch.setattr(config, "NAS_MOUNT", "")
    monkeypatch.setattr(config, "ALERTS_KEY", str(tmp_path / "no-alerts-key"))
    monkeypatch.setattr(config, "HA_KEY", str(tmp_path / "no-ha-key"))
    (tmp_path / "vpn-key").write_text("testkey-0123456789abcdef0123456789abcdef")
    monkeypatch.setattr(config, "VPN_KEY", str(tmp_path / "vpn-key"))
    (tmp_path / "deploy" / "requests").mkdir(parents=True)
    (tmp_path / "deploy" / "logs").mkdir()
    monkeypatch.setattr(config, "DEPLOY_DIR", str(tmp_path / "deploy"))
    monkeypatch.setenv("BCC_DEPLOY_DIR", str(tmp_path / "deploy"))
    auth.throttle.clear()
    system._cache.clear()
    return {"tmp": tmp_path, "users": users, "family": family, "trash": trash, "log": log}


def add_user(name, pw, role="user", pw_hash=True):
    from bcc import auth, db
    db.conn().execute("INSERT INTO users (name, pw_hash, role, created_at) VALUES (?,?,?,?)",
                      (name, auth.hash_pw(pw) if pw_hash else None, role, int(time.time())))


def make_home(env, name):
    home = env["users"] / name
    (home / "Familie").mkdir(parents=True, exist_ok=True)
    # emulate the bind mount with a symlink-free copy: point Familie at the shared folder via bind is not
    # possible in tests, so the family folder content lives directly in home/Familie here
    (env["trash"] / name).mkdir(exist_ok=True)
    return home


@pytest.fixture()
def client(env):
    from fastapi.testclient import TestClient
    from bcc import safety
    from bcc.main import app
    safety.BURST = 10 ** 9      # all tests come from one address and are faster than the flood protection allows
    with TestClient(app, base_url="https://testserver") as c:
        yield c


H = {"X-BCC-Request": "1"}
