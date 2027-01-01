#!/usr/bin/env bash
# Builds bcc-vpn-<version>.tar.gz (folder with PKGBUILD + files) for the BCC server and GitHub.
# Usage: bash pack.sh 1.0.0   (output folder: $BCC_VPN_OUT or ./dist)
set -euo pipefail
VER=${1:?version is missing}
HERE=$(cd "$(dirname "$0")" && pwd)
OUT=${BCC_VPN_OUT:-$HERE/dist}
CA="$HERE/../../android/app/src/main/res/raw/bcc_root.crt"
STAGE=$(mktemp -d); D="$STAGE/bcc-vpn-$VER"; mkdir -p "$D" "$OUT"
for f in bcc-vpn 90-bcc-vpn bcc-vpn.service bcc-vpn.timer bcc-vpn.install; do sed 's/\r$//' "$HERE/$f" > "$D/$f"; done
sed 's/\r$//' "$CA" > "$D/bcc-root-ca.crt"
chmod 755 "$D/bcc-vpn" "$D/90-bcc-vpn"
SHA=$(cd "$D" && for f in bcc-vpn 90-bcc-vpn bcc-vpn.service bcc-vpn.timer bcc-root-ca.crt; do printf "'%s' " "$(sha256sum "$f" | cut -d' ' -f1)"; done)
sed -e "s/@VER@/$VER/" -e "s/@SHA@/${SHA% }/" "$HERE/PKGBUILD.in" | sed 's/\r$//' > "$D/PKGBUILD"
tar -C "$STAGE" -czf "$OUT/bcc-vpn-$VER.tar.gz" "bcc-vpn-$VER"
rm -rf "$STAGE"
echo "$OUT/bcc-vpn-$VER.tar.gz"
