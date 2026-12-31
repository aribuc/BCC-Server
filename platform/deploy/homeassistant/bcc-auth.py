#!/usr/bin/env python3
"""Home Assistant login with the BCC accounts (auth provider "command_line").

HA starts this with the environment variables "username" and "password". It asks bcc-api on the
server itself; exit code 0 = login ok. The printed lines give HA the display name and the group:
the BCC admin becomes HA administrator, the family members normal users.
"""
import json
import os
import sys
import urllib.error
import urllib.request

KEY_FILE = "/config/bcc/auth-key"


def main() -> int:
    name = os.environ.get("username", "").strip().lower()
    pw = os.environ.get("password", "")
    if not name or not pw:
        return 1
    try:
        with open(KEY_FILE) as f:
            key = f.read().strip()
        req = urllib.request.Request("http://127.0.0.1:8100/api/ha/check", data=json.dumps({"name": name, "password": pw}).encode(),
                                     headers={"Content-Type": "application/json", "X-BCC-HA-Key": key}, method="POST")
        with urllib.request.urlopen(req, timeout=15) as r:
            d = json.load(r)
    except (OSError, ValueError, urllib.error.URLError):
        return 1
    if not d.get("ok"):
        return 1
    print(f"name = {d['display']}")
    print(f"group = {'system-admin' if d.get('admin') else 'system-users'}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
