"""The apps of a list reach the start page: from the stick, or from GitHub with a signed update. Nothing with another checksum does."""
import hashlib
import json
import os
import pathlib
import subprocess
import sys

STEP = pathlib.Path(__file__).parents[1] / "steps/apps.py"
GITHUB = "https://github.com/aribuc/BCC-Server/releases/download/apps-1/"


def run(tmp_path, apps, files=(), web=()):
    """-> what it says, the names of the apps handed to bcc-app-publish"""
    for d in ("list", "web", "bin", "site/updates/apps", "up"):
        (tmp_path / d).mkdir(parents=True, exist_ok=True)
    for where, names in (("list", files), ("web", web)):
        for n in names:
            (tmp_path / where / n).write_text("program " + n)
    (tmp_path / "list/apps.json").write_text(json.dumps(apps))
    (tmp_path / "bin/curl").write_text(f'#!/bin/sh\nfor u; do :; done\ncp "{tmp_path}/web/${{u##*/}}" "{tmp_path}/list/"\n')
    (tmp_path / "bin/bcc-app-publish").write_text(f'#!/bin/sh\necho "$2 $3" >> "{tmp_path}/published"\n')
    for n in ("curl", "bcc-app-publish"):
        (tmp_path / "bin" / n).chmod(0o755)
    step = tmp_path / "apps.py"
    step.write_text(STEP.read_text().replace("/srv/stacks/caddy/site", f"{tmp_path}/site").replace("/var/lib/bcc-deploy/uploads", f"{tmp_path}/up"))
    p = subprocess.run(["bash", "-c", '"$0" -I "$1" "$2" 3>&1', sys.executable, step, tmp_path / "list"], capture_output=True, text=True, check=True,
                       env={"PATH": f"{tmp_path}/bin:{os.environ['PATH']}"})
    done = tmp_path / "published"
    return p.stdout, done.read_text().split("\n")[:-1] if done.exists() else []


def app(name, platform="windows", said=None, url=GITHUB):
    file = f"{name}.x"
    return {"app": name, "platform": platform, "version": "1.0.7", "name": name, "notes": "New", "file": file, "url": url + file,
            "sha256": hashlib.sha256((said or "program " + file).encode()).hexdigest()}


def test_from_the_stick_and_from_github(tmp_path):
    out, done = run(tmp_path, [app("one"), app("two"), app("bcc", "android")], files=["one.x"], web=["two.x", "bcc.x"])
    assert done == ["one windows", "two windows"] and "INFO" not in out
    assert json.loads((tmp_path / "site/updates/android.json").read_text())["versionCode"] == 7 and (tmp_path / "site/bcc.apk").is_file()
    assert sorted(p.name for p in (tmp_path / "list").iterdir()) == ["apps.json", "one.x"]          # what was fetched is gone again


def test_damaged_missing_or_from_elsewhere(tmp_path):
    out, done = run(tmp_path, [app("bad", said="something else"), app("gone"), app("foreign", url="https://example.com/"), app("good")],
                    web=["bad.x", "foreign.x", "good.x"])
    assert done == ["good windows"]
    assert "Not all apps could be made ready (bad, gone, foreign)" in out
