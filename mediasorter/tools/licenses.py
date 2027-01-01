#!/usr/bin/env python3
"""Prints the licence texts of every Rust library inside the finished MediaSorter: most licences want them to come along.

    python3 tools/licenses.py [target] > licenses.txt          (used by mediasorter.yml and linux/PKGBUILD)
"""
import json, os, re, subprocess, sys

ROOT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..")
TARGET = ["--target", sys.argv[1]] if len(sys.argv) > 1 else []


def cargo(*args: str) -> str:
    return subprocess.run(["cargo", *args, "--locked"], cwd=ROOT, check=True, stdout=subprocess.PIPE, encoding="utf-8").stdout


inside = set(cargo("tree", "--workspace", "-e", "normal", "--prefix", "none", "-f", "{p}", *TARGET).replace(" (*)", "").splitlines()) - {""}
inside = {tuple(line.split()[:2]) for line in inside}
texts: dict[str, list[str]] = {}
for p in json.loads(cargo("metadata", "--format-version", "1", *(["--filter-platform", *TARGET[1:]] if TARGET else [])))["packages"]:
    if p["source"] is None or (p["name"], "v" + p["version"]) not in inside:
        continue
    folder = os.path.dirname(p["manifest_path"])
    files = sorted(f for f in os.listdir(folder) if re.match(r"(?i)(licen[cs]e|copying|notice|unlicense)", f) and os.path.isfile(os.path.join(folder, f)))
    name = f"{p['name']} {p['version']} ({p['license'] or 'see the text'}) {p['repository'] or ''}".strip()
    if not files:                                         # the package says which licence, but brings no text along
        texts.setdefault("The text of this licence: https://spdx.org/licenses/. Authors: see the address of the library.", []).append(name)
    for f in files:
        with open(os.path.join(folder, f), encoding="utf-8", errors="replace") as t:
            texts.setdefault(t.read().strip().replace("\r\n", "\n"), []).append(name)
if len(texts) < 20:
    sys.exit("That cannot be all of them.")
sys.stdout.reconfigure(encoding="utf-8", newline="\n")
print("MediaSorter is part of BCC Server, AGPL-3.0. Source code: https://github.com/aribuc/BCC-Server\nIt contains these libraries of other people:\n")
for text, names in sorted(texts.items(), key=lambda x: (-len(x[1]), x[1])):
    print("=" * 100, *sorted(set(names)), "-" * 100, text, "", sep="\n")
