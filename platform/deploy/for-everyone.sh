#!/bin/bash
# Programs for everybody: takes the certificate and the address of the first server out of this checkout, before building.
# Without them an app knows no server until somebody scans the code or confirms the certificate of their own.
# Only for a checkout that is thrown away afterwards (the workflows apps.yml and mediasorter*.yml).
#   for-everyone.sh                 prepares the checkout (outside of GitHub: for-everyone.sh here)
#   for-everyone.sh check <file>…   is there really nothing of the first server in the finished programs?
set -euo pipefail
FROM=$PWD; cd "$(dirname "$(readlink -f "$0")")/../.."
CERTS=(gallerie/app/src/main/res/raw/bcc_ca.pem platform/calendar-android/app/src/main/res/raw/bcc_ca.pem
  platform/store-android/app/src/main/res/raw/bcc_ca.pem mediasorter/installer/assets/bcc_root.crt)
FIRST='192\.168\.178\.89'

if [ "${1:-}" = check ]; then
  shift; bad=0
  body=$(git -c safe.directory='*' show "HEAD:${CERTS[0]}" | grep -v -- ----- | tr -d '\r\n')
  T=$(mktemp -d); trap 'rm -rf -- "$T"' EXIT
  for f in "$@"; do
    case $f in /*) ;; *) f=$FROM/$f ;; esac
    rm -rf "$T/x"; mkdir "$T/x"
    case $f in *.apk | *.zip) unzip -q "$f" -d "$T/x" ;; *.tar.gz) tar -xzf "$f" -C "$T/x" ;; *) cp "$f" "$T/x/" ;; esac
    # the certificate as text (its second line is enough) or in its binary form, the address as it stands
    if grep -raqF -- "${body:64:60}" "$T/x" || grep -raqE "$FIRST" "$T/x" ||
       BODY=$body python3 -I - "$T/x" <<'P'
import base64, os, sys
der = base64.b64decode(os.environ["BODY"])
sys.exit(not any(der in open(os.path.join(d, n), "rb").read() for d, _, names in os.walk(sys.argv[1]) for n in names))
P
    then echo "Something of the first server is in: $f" >&2; bad=1; else echo "nothing of the first server: $f"; fi
  done
  exit $bad
fi

[ -n "${GITHUB_ACTIONS:-}" ] || [ "${1:-}" = here ] || { echo "This changes the source code. In a copy that is only for building: $0 here" >&2; exit 1; }
for f in "${CERTS[@]}"; do [ -f "$f" ]; : > "$f"; done
install -d platform/android/app/src/main/res/raw
: > platform/android/app/src/main/res/raw/bcc_root.crt                  # the first server puts its own one here (bcc-dev)
sed -i "s/FIRST = \"$FIRST\"/FIRST = \"\"/" platform/android/app/src/main/java/net/bcc/app/Server.kt \
  platform/calendar-android/app/src/main/java/de/bccfamilie/kalender/Server.kt platform/store-android/app/src/main/java/de/bccfamilie/store/Server.kt \
  platform/web/apps/admin/src/address.ts
sed -i "s#\"https://$FIRST\(:8443\)\?\"#\"\"#" gallerie/app/src/main/java/de/bcc/fotos/data/Nas.kt mediasorter/src/nas.rs mediasorter/installer/src/bcc.rs
git -c safe.directory='*' --no-pager diff --stat
