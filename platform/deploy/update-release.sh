#!/bin/bash
# Signed updates for all BCC servers. Runs on the owner's computer: only there is the key, GitHub never sees it.
#   update-release.sh key                 once: makes the key (asks for a passphrase) and writes whom the servers trust
#   update-release.sh test "What is new"  packs the pushed version, signs it, offers it only to test servers
#   update-release.sh all                 offers the version that was tried out to everybody, unchanged
#   update-release.sh dry <folder>        packs and signs into a folder, publishes nothing
set -euo pipefail
cd "$(dirname "$(readlink -f "$0")")/../.."
REPO=aribuc/BCC-Server
KEY=${BCC_UPDATE_KEY:-$HOME/.config/bcc/update-key}
SIGNERS=platform/deploy/update-signers
stop() { echo "$*" >&2; exit 1; }

case ${1:-} in
key)
  [ ! -e "$KEY" ] || stop "There already is a key: $KEY"
  install -d -m 700 "$(dirname "$KEY")"
  ssh-keygen -q -t ed25519 -C bcc-update -f "$KEY"
  echo "bcc-update namespaces=\"bcc-update\" $(cut -d' ' -f1,2 "$KEY.pub")" > "$SIGNERS"
  echo "Done. Copy $KEY to a USB stick and keep it safe: without it the servers get no more updates."
  exit ;;
all)
  tag=$(gh release list -R $REPO -L 100 --json tagName,isPrerelease --jq '[.[] | select(.isPrerelease and (.tagName | startswith("server-"))) | .tagName] | max // ""')
  [ -n "$tag" ] || stop "There is no version being tested right now."
  gh release edit "$tag" -R $REPO --prerelease=false --latest
  exit ;;
test)
  notes=${2:-}
  [ ${#notes} -ge 3 ] && [ ${#notes} -le 600 ] || stop 'Say what is new: update-release.sh test "What is new"'
  [ "$(git ls-remote "https://github.com/$REPO.git" refs/heads/main | cut -f1)" = "$(git rev-parse HEAD)" ] || stop "Push everything to GitHub first." ;;
dry) notes="Dry run"; out=$(realpath "${2:?folder missing}") ;;
*) sed -n '2,6s/^# \?//p' "$0"; exit 1 ;;
esac

[ -f "$KEY" ] || stop "The key is missing: $KEY"
[ "$(git show HEAD:$SIGNERS | cut -d' ' -f3,4)" = "$(cut -d' ' -f1,2 "$KEY.pub")" ] || stop "The servers trust a different key ($SIGNERS)."
T=$(mktemp -d); trap 'rm -rf -- "$T"' EXIT
git archive HEAD platform/server platform/helper platform/deploy platform/web | tar x --strip-components=1 -C "$T"      # only what is committed
echo "Building the websites …"
(cd "$T/web" && npm install --ignore-scripts --no-audit --no-fund --loglevel=error && npm run build) > "$T/web.log" 2>&1 || { tail -30 "$T/web.log"; exit 1; }
mv "$T/web/dist" "$T/dist"
find "$T/dist" -maxdepth 1 -type f -delete
python3 platform/deploy/stick/build/apps.py "$T/deploy" --dry                     # the list of the newest apps, signed along with everything else
rm -rf "$T/server/tests" "$T/deploy/setup/tests" "$T/deploy/stick/tests"
version=$(sed -n '1s/ .*//p' "$T/deploy/release")
[[ $version =~ ^[0-9]{10}$ ]] || stop "The version is missing in the package."
tar -C "$T" --sort=name --owner=0 --group=0 --numeric-owner --mtime="@$version" -czf "$T/bcc-update.tar.gz" server helper deploy dist
NOTES=$notes VERSION=$version SHA=$(git rev-parse HEAD) python3 -I - "$T/bcc-update.tar.gz" > "$T/bcc-update.json" <<'P'
import hashlib, json, os, sys
d = open(sys.argv[1], "rb").read()
print(json.dumps({"version": int(os.environ["VERSION"]), "sha": os.environ["SHA"], "sha256": hashlib.sha256(d).hexdigest(),
                  "size": len(d), "notes": os.environ["NOTES"]}, ensure_ascii=False))
P
ssh-keygen -q -Y sign -f "$KEY" -n bcc-update "$T/bcc-update.json"
ssh-keygen -q -Y verify -f $SIGNERS -I bcc-update -n bcc-update -s "$T/bcc-update.json.sig" < "$T/bcc-update.json"
files=("$T/bcc-update.tar.gz" "$T/bcc-update.json" "$T/bcc-update.json.sig")
if [ "$1" = dry ]; then cp "${files[@]}" "$out/"; ls -lh "$out"; exit; fi
gh release create "server-$version" "${files[@]}" -R $REPO --target "$(git rev-parse HEAD)" --prerelease \
  --title "BCC Server of $(date -d "@$version" +%F)" --notes "$notes"
echo "Test servers are now offered the update. If it works there, release it to everybody:  bash platform/deploy/update-release.sh all"
