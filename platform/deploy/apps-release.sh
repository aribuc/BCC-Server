#!/bin/bash
# The programs for everybody as a release. Runs on the owner's computer: only there is the key of the Android apps, GitHub never sees it.
#   apps-release.sh key                 once: makes the key (asks for a passphrase) and writes down whose apps are genuine
#   apps-release.sh dry <folder>        fetches what the newest run of apps.yml built, signs and checks it, publishes nothing
#   apps-release.sh all "What is new"   the same, as a release: new sticks and the next server update bring it along
set -euo pipefail
cd "$(dirname "$(readlink -f "$0")")/../.."
REPO=aribuc/BCC-Server
KEY=${BCC_APPS_KEY:-$HOME/.config/bcc/apps.jks}
SIGNER=platform/deploy/apps-signer          # SHA-256 of the certificate
TOOLS=$(ls -d "${ANDROID_HOME:-/opt/android-sdk}"/build-tools/* | sort -V | tail -1)
stop() { echo "$*" >&2; exit 1; }

case ${1:-} in
key)
  [ ! -e "$KEY" ] || stop "There already is a key: $KEY"
  read -rsp "New passphrase, at least 10 characters (you don't see it while typing): " BCC_PW; echo
  read -rsp "The same once more: " again; echo
  [ "$BCC_PW" = "$again" ] || stop "The two are not the same. Nothing was made, please start again."
  [ ${#BCC_PW} -ge 10 ] && ! LC_ALL=C grep -q '[^ -~]' <<< "$BCC_PW" || stop "At least 10 characters, and none like ä ö ü ß €. Nothing was made, please start again."
  export BCC_PW
  install -d -m 700 "$(dirname "$KEY")"
  (umask 077; keytool -genkeypair -keystore "$KEY" -storetype PKCS12 -storepass:env BCC_PW -alias bcc -keyalg RSA -keysize 4096 -validity 36500 -dname "CN=BCC Server apps")
  keytool -exportcert -keystore "$KEY" -storepass:env BCC_PW -alias bcc 2>/dev/null | sha256sum | cut -d' ' -f1 > "$SIGNER"
  echo "Done. Copy $KEY to a USB stick and keep it safe: without it nobody can update the apps any more."
  exit ;;
dry) out=$(realpath "${2:?folder missing}") ;;
all) notes=${2:-}; [ ${#notes} -ge 3 ] && [ ${#notes} -le 600 ] || stop 'Say what is new: apps-release.sh all "What is new"' ;;
*) sed -n '2,5s/^# \?//p' "$0"; exit 1 ;;
esac

[ -f "$KEY" ] || stop "The key is missing: $KEY"
IFS=$'\t' read -r run sha < <(gh run list -R $REPO --workflow apps.yml --status success -L 1 --json databaseId,headSha --jq '.[]|[.databaseId,.headSha]|@tsv') || stop "There is no finished run of apps.yml."
T=$(mktemp -d); trap 'rm -rf -- "$T"' EXIT
gh run download "$run" -R $REPO -D "$T/all" -n android -n setup -n package
mkdir "$T/out"
find "$T/all" -type f ! -name '*.apk' -exec mv -t "$T/out" {} +
read -rsp "Passphrase of the key: " BCC_PW; echo; export BCC_PW
for apk in "$T"/all/android/*.apk; do
  signed=$T/out/$(basename "$apk")
  "$TOOLS/zipalign" -f -P 16 4 "$apk" "$T/aligned.apk"
  "$TOOLS/apksigner" sign --ks "$KEY" --ks-pass env:BCC_PW --out "$signed" "$T/aligned.apk"
  rm -f "$signed.idsig"
  "$TOOLS/apksigner" verify --print-certs "$signed" | grep -qi "SHA-256 digest: $(cat $SIGNER)" || stop "$(basename "$apk") is signed with another key."
done
unset BCC_PW
platform/deploy/for-everyone.sh check "$T"/out/*
ls -lh "$T/out"
if [ "$1" = dry ]; then cp "$T"/out/* "$out/"; exit; fi
gh release create "apps-$run" "$T"/out/* -R $REPO --target "$sha" --latest=false --title "BCC apps of $(date +%F)" --notes "$notes"
