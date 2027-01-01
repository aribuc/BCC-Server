#!/bin/bash
# Only for a copy from GitHub: the websites are not built yet. The stick already carries them.
. "$(dirname "${BASH_SOURCE[0]}")/lib.sh"
[ ! -d "$PAYLOAD/dist/home" ] || { progress 100 "The websites are there."; exit 0; }
OOPS="The websites could not be built. Is the router online? Then simply try again."
B=$(mktemp -d /var/tmp/bcc-web.XXXXXX)
trap 'rm -rf -- "$B"' EXIT
cp -r "$PAYLOAD/web/." "$B/"
chown -R 65534:65534 "$B"
slowly 2 96 150 "Building the websites …" docker run --rm --user 65534:65534 -e HOME=/tmp -e npm_config_cache=/tmp/npm -e npm_config_update_notifier=false \
  -v "$B:/src" -w /src node:22-alpine sh -c "npm install --no-audit --no-fund --loglevel=error && npm run build"
for app in home admin nas; do [ -s "$B/dist/$app/index.html" ] || fail "$OOPS"; done
rm -rf "$PAYLOAD/dist.new"; cp -r "$B/dist" "$PAYLOAD/dist.new"; chown -R root:root "$PAYLOAD/dist.new"
rm -rf "$PAYLOAD/dist"; mv "$PAYLOAD/dist.new" "$PAYLOAD/dist"
progress 100 "The websites are built."
