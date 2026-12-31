"""The finished apps of the payload (apps/apps.json) go where the start page and the BCC Store look for them. Started by apps.sh as root.

The files are already signed. The BCC app has a place of its own (like in deploy/bcc-dev), everything else goes through bcc-app-publish.
An app that is already there in this or a newer version (restored server) stays as it is.
"""
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys

SITE = "/srv/stacks/caddy/site"
UPLOADS = "/var/lib/bcc-deploy/uploads"        # the only place bcc-app-publish takes files from
FIRST_ONLY = {("bcc-vpn", "linux")}           # address and certificate of the first server are built in: useless and wrong elsewhere


def number(version):
    return tuple(int(x) for x in re.findall(r"\d+", version or ""))


def there(path, key):
    try:
        with open(path) as f:
            return number(str(json.load(f).get(key)))
    except (OSError, ValueError):
        return ()


def put(path, text):
    with open(path + ".neu", "w") as f:
        f.write(text)
    os.chmod(path + ".neu", 0o644)
    os.replace(path + ".neu", path)


def bcc_app(path, x):
    code = number(x["version"])[-1]
    shutil.copyfile(path, f"{SITE}/bcc.apk.neu")
    os.chmod(f"{SITE}/bcc.apk.neu", 0o644)
    os.replace(f"{SITE}/bcc.apk.neu", f"{SITE}/bcc.apk")
    put(f"{SITE}/updates/android.json", json.dumps({"versionCode": code, "versionName": x["version"], "sha256": x["sha256"], "url": "/bcc.apk",
                                                    "notes": x["notes"], "minor": False, "popupFrom": code}, ensure_ascii=False))


def main(folder):
    say = os.fdopen(3, "w", buffering=1)
    try:
        with open(f"{folder}/apps.json") as f:
            apps = json.load(f)
    except FileNotFoundError:
        print("no apps in this payload")
        say.write("INFO Die Apps sind in dieser Kopie nicht enthalten. Auf der Startseite stehen deshalb noch keine.\n")
        return
    bad = []
    for i, x in enumerate(apps):
        say.write(f"PROGRESS {5 + 90 * i // len(apps)} Die Apps werden bereitgelegt: {x['name']}\n")
        key = (x["app"], x["platform"])
        path = os.path.join(folder, os.path.basename(x["file"]))
        if key in FIRST_ONLY:
            continue
        own = key == ("bcc", "android")
        have = there(f"{SITE}/updates/android.json", "versionName") if own else there(f"{SITE}/updates/apps/{x['app']}-{x['platform']}.json", "version")
        if have >= number(x["version"]):
            print(f"{x['name']} {x['platform']}: {have} is already there")
            continue
        try:
            with open(path, "rb") as f:
                if hashlib.file_digest(f, "sha256").hexdigest() != x["sha256"]:
                    raise ValueError("wrong checksum")
            if own:
                bcc_app(path, x)
            else:
                os.makedirs(UPLOADS, mode=0o700, exist_ok=True)
                upload = f"{UPLOADS}/{os.path.basename(path)}"
                shutil.copyfile(path, upload)
                try:
                    subprocess.run(["bcc-app-publish", "--trusted", x["app"], x["platform"], upload, x["version"], "--name", x["name"],
                                    "--notes", x["notes"] or "Neu auf diesem Server."], check=True, stdin=subprocess.DEVNULL, stdout=sys.stderr)
                finally:
                    os.unlink(upload)
            print(f"{x['name']} {x['platform']} {x['version']}: ok")
        except (OSError, ValueError, subprocess.SubprocessError) as e:
            print(f"{x['name']} {x['platform']}: {e}")
            bad.append(x["name"])
    if bad:                                   # the server itself is fine: say it and go on
        say.write(f"INFO Nicht alle Apps ließen sich bereitlegen ({', '.join(dict.fromkeys(bad))}). Der Server läuft trotzdem.\n")


main(sys.argv[1])
