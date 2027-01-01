"""One of the first two accounts, made exactly like the administration does it. Started as user nas; stdin: PIN or password.

  <name>   the person: files, photos, calendar, network drive (PIN)
  admin    the account of the administration (its sign-in page knows only this name)
May run again: an account that is there gets the PIN or password that was given now.
"""
import sys
import time

sys.path.insert(0, "/opt/bcc/server")
from fastapi import HTTPException  # noqa: E402

from bcc import auth, config, db, priv, vault  # noqa: E402


def main(name):
    pw, admin = sys.stdin.readline().rstrip("\n"), name == "admin"
    try:
        if admin:
            auth.validate_pin(pw, config.MIN_ADMIN_PW)
        else:
            name = auth.validate_name(name)
            auth.validate_pin(pw)
    except HTTPException as e:
        sys.exit(str(e.detail))
    c, now = db.conn(), int(time.time())
    if not admin:
        new = c.execute("SELECT 1 FROM users WHERE name = ?", (name,)).fetchone() is None
        priv.run("user-create" if new else "user-passwd", name, stdin=pw + "\n")       # folders, network drive
    c.execute("INSERT INTO users (name, pw_hash, role, created_at, smb_synced, kind) VALUES (?, ?, ?, ?, 1, 'person') "
              "ON CONFLICT(name) DO UPDATE SET pw_hash = excluded.pw_hash, srp_salt = NULL, srp_iter = NULL, srp_v = NULL",
              (name, auth.hash_pw(pw), "admin" if admin else "user", now))
    if not admin and vault.available():
        try:
            vault.invite(name)
        except Exception as e:  # noqa: BLE001 - the account must not fail because of the password manager
            print(f"vault: {type(e).__name__}: {e}")
    print(f"account: {name}")


main(sys.argv[1])
