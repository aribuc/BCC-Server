#!/usr/bin/env bash
# Offers an APK as an update on the test server, like "publish-app" does on a real one.
#   ./update.sh app.apk "Was ist neu"
# The app only shows it if its versionCode is higher and both are signed with the same key.
set -euo pipefail
here=$(dirname "$(readlink -f "$0")")
SDK=${ANDROID_HOME:-$(sed -n 's/^sdk.dir=//p' "$here/../gallerie/local.properties")}
site=$here/daten/site
info=$("$(ls -d "$SDK"/build-tools/*/ | tail -1)aapt2" dump badging "$1" | sed -n 1p)      # not head: it stops reading and pipefail takes that for an error
code=$(sed -E "s/.* versionCode='([0-9]+)'.*/\1/" <<<"$info"); version=$(sed -E "s/.* versionName='([^']+)'.*/\1/" <<<"$info")
mkdir -p "$site/apps/fotos/android" "$site/updates/apps"
cp "$1" "$site/apps/fotos/android/fotos-$version.apk"
python3 - "$site" "$code" "$version" "${2:-Test-Update}" <<'P'
import hashlib, json, pathlib, sys, time
site, code, version, notes = sys.argv[1:]
url = f"/apps/fotos/android/fotos-{version}.apk"
data = pathlib.Path(site + url).read_bytes()
pathlib.Path(site, "updates/apps/fotos-android.json").write_text(json.dumps({
    "app": "fotos", "name": "BCC Gallerie", "platform": "android", "version": version, "code": int(code),
    "sha256": hashlib.sha256(data).hexdigest(), "size": len(data), "url": url, "notes": notes,
    "minor": False, "popupFrom": int(code), "published": int(time.time())}, ensure_ascii=False))
P
echo "Update $version (Code $code) steht bereit. Zurücknehmen: rm '$site/updates/apps/fotos-android.json'"
