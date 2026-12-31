#!/usr/bin/env bash
# Sets up the test server once: Python packages, AI models, websites. Can be run again, it only fetches what is missing.
#   ./einrichten.sh            everything
#   ./einrichten.sh --webs     build the websites again (after a change in platform/web)
set -euo pipefail
cd "$(dirname "$(readlink -f "$0")")"

echo "1/3 Python-Pakete"
[ -x venv/bin/python ] || python3 -m venv venv
venv/bin/pip install -q --disable-pip-version-check --only-binary :all: -r requirements.txt

echo "2/3 KI-Modelle (322 MB, einmalig)"
M=daten/site/updates/models
mkdir -p "$M"
model() {   # name, sha256, address
  local f="$M/$1-${2:0:8}.onnx"
  [ -s "$f" ] || { curl -fL --retry 2 --progress-bar -o "$f.part" "$3"
    echo "$2  $f.part" | sha256sum -c --quiet || { rm -f "$f.part"; echo "$1: Prüfsumme falsch" >&2; exit 1; }
    mv "$f.part" "$f"; }
  printf '"%s": {"file": "%s", "sha256": "%s", "size": %s}' "$1" "$(basename "$f")" "$2" "$(stat -c %s "$f")"
}
list=""
while read -r name sha url; do
  entry=$(model "$name" "$sha" "$url"); list="$list${list:+, }$entry"
done < <(grep -v '^#' ../platform/deploy/models.txt)
echo "{$list}" > daten/site/updates/models.json

echo "3/3 Websites"
if [ "${1:-}" != --webs ] && [ -s daten/www/nas/index.html ]; then echo "  schon da"
elif ! command -v npm >/dev/null; then echo "  übersprungen, dafür fehlt Node.js (npm). Die App braucht sie nicht."
else
  B=$(mktemp -d); trap 'rm -rf -- "$B"' EXIT       # built in a copy, nothing lands in platform/web
  cp -r ../platform/web/. "$B/"
  (cd "$B" && npm install --ignore-scripts --no-audit --no-fund --loglevel=error
   npm run --silent typecheck
   for w in home admin nas; do npm run --silent "build:$w" -- --logLevel warn; done)
  rm -rf daten/www; cp -r "$B/dist" daten/www
fi
echo "Fertig. Starten: venv/bin/python run.py"
