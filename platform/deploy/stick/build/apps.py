#!/usr/bin/env python3
"""Collects the newest finished apps from the releases of the GitHub repository (tag "apps-…", made by deploy/apps-release.sh).

  apps.py <output folder> [--repo owner/name] [--dry]        needs "gh", signed in (in a workflow: GH_TOKEN)

For the installation stick with the files. --dry: only the list, for the signed updates - the servers fetch the files themselves.

Writes the files and apps.json: [{"app", "platform", "version", "name", "notes", "file", "url", "sha256"}]. The files are already signed;
the setup wizard hands them to deploy/bcc-app-publish on the new server (the BCC app itself has its own place there).
Every file is checked against the checksum GitHub calculated at the upload.

Not in here: BCC-Sync for Windows and BCC VPN for Linux. The address and the root certificate of the first server are built into both,
that must not happen to somebody with another server.
"""
import hashlib
import json
import os
import re
import subprocess
import sys

# app id on the server, platform, name, file name (group 1 = version)
APPS = [
    ("bcc", "android", "BCC", r"BCC-App-([\d.]+)\.apk"),
    ("fotos", "android", "BCC Gallerie", r"BCC-Gallerie-([\d.]+)\.apk"),
    ("kalender", "android", "BCC Calendar", r"BCC-(?:Calendar|Kalender)-([\d.]+)\.apk"),
    ("store", "android", "BCC Store", r"BCC-Store-([\d.]+)\.apk"),
    ("browser-sync", "browser", "BCC Browser-Sync", r"BCC-Browser-Sync-([\d.]+)-chromium\.zip"),
    ("mediasorter", "windows", "MediaSorter", r"MediaSorter-Setup-([\d.]+)\.exe"),
    ("mediasorter", "linux", "MediaSorter", r"mediasorter-([\d.]+)-\d+-x86_64\.pkg\.tar\.gz"),
]
TAG = "apps-"
MAX_NOTES = 600             # limit of bcc-app-publish


def number(version: str) -> tuple[int, ...]:
    return tuple(int(x) for x in version.split(".") if x)


def plain(text: str) -> str:
    """Release text -> a few plain sentences: no Markdown, no checksums, no commands, cut at the end of a sentence."""
    out = []
    for line in (text or "").replace("\r", "").split("\n"):
        line = line.strip()
        if not line or line.startswith(("#", "```", "|", ">", "![")) or re.match(r"(?i)\**sha-?256\b", line) or "`" in line:
            continue
        line = re.sub(r"^[-*•]\s+", "", line)
        line = re.sub(r"\[([^\]]+)\]\([^)]*\)", r"\1", line)
        line = re.sub(r"\*\*|__", "", line).strip()
        if line:
            out.append(line if line[-1] in ".!?:" else line + ".")
    text = " ".join(out)
    if len(text) <= MAX_NOTES:
        return text
    cut = text[:MAX_NOTES]
    end = max(cut.rfind(". "), cut.rfind("! "), cut.rfind("? "))
    return cut[:end + 1] if end > 100 else cut.rsplit(" ", 1)[0] + " …"


def newest(releases: list[dict], pattern: str) -> tuple[dict, dict, str] | None:
    """-> (release, file, version) of the highest finished version that really has such a file."""
    best = None
    for r in releases:
        if r.get("draft") or r.get("prerelease") or not r["tag_name"].startswith(TAG):
            continue
        for a in r["assets"]:
            m = re.fullmatch(pattern, a["name"])
            if m and a.get("state", "uploaded") == "uploaded" and (best is None or number(m[1]) > number(best[2])):
                best = (r, a, m[1])
    return best


def gh(*args: str, **kw) -> bytes:
    return subprocess.run(["gh", *args], check=True, stdout=subprocess.PIPE, **kw).stdout


def main(argv: list[str]) -> int:
    repo = argv[argv.index("--repo") + 1] if "--repo" in argv else os.environ.get("GITHUB_REPOSITORY", "aribuc/BCC-Server")
    dry = "--dry" in argv
    folder = os.path.abspath(argv[0])
    os.makedirs(folder, exist_ok=True)
    pages = json.loads(gh("api", "--paginate", "--slurp", f"repos/{repo}/releases?per_page=100"))
    releases = [r for page in pages for r in page]
    if not any(newest(releases, pattern) for *_, pattern in APPS):
        print("No app is released yet: so there are none in here (setup/steps/apps.py says so while setting up).")
        return 0
    out, total = [], 0
    for app, platform, name, pattern in APPS:
        found = newest(releases, pattern)
        if not found:
            print(f"MISSING: {name} for {platform} (no release {TAG}* with {pattern})", file=sys.stderr)
            return 1
        release, asset, version = found
        want = str(asset.get("digest") or "").removeprefix("sha256:")
        entry = {"app": app, "platform": platform, "version": version, "name": name, "notes": plain(release.get("body") or ""),
                 "file": asset["name"], "url": asset["browser_download_url"], "sha256": want}
        if not dry:
            path = os.path.join(folder, asset["name"])
            gh("release", "download", release["tag_name"], "-R", repo, "-p", asset["name"], "-O", path, "--clobber")
            with open(path, "rb") as f:
                have = hashlib.file_digest(f, "sha256").hexdigest()
            if os.path.getsize(path) != asset["size"] or (want and have != want):
                print(f"{asset['name']}: damaged download", file=sys.stderr)
                return 1
            entry["sha256"] = have
        total += asset["size"]
        out.append(entry)
        print(f"{name:18} {platform:8} {version:14} {asset['size'] / 1e6:6.1f} MB  {entry['notes'][:70]}")
    with open(os.path.join(folder, "apps.json"), "w", encoding="utf-8") as f:
        json.dump(out, f, ensure_ascii=False, indent=1)
        f.write("\n")
    print(f"{len(out)} apps, {total / 1e6:.0f} MB")
    return 0


if __name__ == "__main__":
    if not sys.argv[1:] or sys.argv[1].startswith("-"):
        sys.exit(__doc__)
    sys.exit(main(sys.argv[1:]))
