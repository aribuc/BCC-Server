#!/bin/bash
# The platform itself: deploy/install.sh, the same program that brings every update. Its headlines ("== web ==") move the bar.
. "$(dirname "${BASH_SOURCE[0]}")/lib.sh"
network
if [ "$SETUP_KIND" != change ] || grep -q '[[:space:]]/srv/nas[[:space:]]' /etc/fstab; then
  mounted_nas || fail "The disk for your files is not there. Check its cable and try again."
fi
src=$PAYLOAD
# a restored server may already have had newer software than this stick (restore.py says so)
newer=$(python3 -I -c 'import json, sys; print(json.load(open(sys.argv[1])).get("release") or "")' "$STATE/restore/result.json" 2>/dev/null || true)
if [ "$SETUP_KIND" = restore ] && [ -n "$newer" ] && [ -s "$newer/deploy/install.sh" ]; then src=$newer; echo "using the newer release in $src"; fi
at=2; text="Der Server wird eingerichtet …"
progress $at "$text"
OOPS="Something went wrong while setting up. Is the router online? Please try again."
bash "$src/deploy/install.sh" "$src" </dev/null 2>&1 3>&- | while IFS= read -r line; do
  printf '%s\n' "$line"
  case $line in
    "== network:"*) at=4 ;;
    "== web"*) at=8 text="Putting the websites in their place …" ;;
    "== chat access"*) at=12 ;;
    "== service"*) at=16 text="The server starts for the first time …" ;;
    "== caddy"*) at=22 ;;
    "== network drive: only"*) at=28 text="Setting up the network drive …" ;;
    "== password manager"*) at=34 text="Setting up the password manager …" ;;
    "== monitoring"*) at=42 text="Setting up backup and monitoring …" ;;
    "== DNS filter"*) at=48 text="Setting up the ad filter …" ;;
    "== smart home"*) at=54 text="Smart home starts for the first time …" ;;
    "== NAS disk"*) at=80 text="Last settings …" ;;
    "== kernel"*) at=86 text="Setting up security …" ;;
    "== NAS self-repair"*) at=94 text="Setting up power saving and self-repair …" ;;
    "== DONE"*) at=99 ;;
    *) continue ;;
  esac
  progress $at "$text"
done
progress 100 "The server is set up."
