#!/bin/bash
# The platform itself: deploy/install.sh, the same program that brings every update. Its headlines ("== web ==") move the bar.
. "$(dirname "${BASH_SOURCE[0]}")/lib.sh"
network
if [ "$SETUP_KIND" != change ] || grep -q '[[:space:]]/srv/nas[[:space:]]' /etc/fstab; then
  mounted_nas || fail "Die Platte für deine Dateien ist nicht da. Prüfe ihr Kabel und versuch es noch einmal."
fi
src=$PAYLOAD
# a restored server may already have had newer software than this stick (restore.py says so)
newer=$(python3 -I -c 'import json, sys; print(json.load(open(sys.argv[1])).get("release") or "")' "$STATE/restore/result.json" 2>/dev/null || true)
if [ "$SETUP_KIND" = restore ] && [ -n "$newer" ] && [ -s "$newer/deploy/install.sh" ]; then src=$newer; echo "using the newer release in $src"; fi
at=2; text="Der Server wird eingerichtet …"
progress $at "$text"
OOPS="Beim Einrichten ist etwas schiefgegangen. Ist der Router online? Versuch es noch einmal."
bash "$src/deploy/install.sh" "$src" </dev/null 2>&1 3>&- | while IFS= read -r line; do
  printf '%s\n' "$line"
  case $line in
    "== network:"*) at=4 ;;
    "== web"*) at=8 text="Die Webseiten kommen an ihren Platz …" ;;
    "== chat access"*) at=12 ;;
    "== service"*) at=16 text="Der Server startet zum ersten Mal …" ;;
    "== caddy"*) at=22 ;;
    "== network drive: only"*) at=28 text="Das Netzlaufwerk wird eingerichtet …" ;;
    "== password manager"*) at=34 text="Der Passwort-Manager wird eingerichtet …" ;;
    "== monitoring"*) at=42 text="Backup und Überwachung werden eingerichtet …" ;;
    "== DNS filter"*) at=48 text="Der Werbefilter wird eingerichtet …" ;;
    "== smart home"*) at=54 text="Smart Home startet zum ersten Mal …" ;;
    "== NAS disk"*) at=80 text="Letzte Einstellungen …" ;;
    "== kernel"*) at=86 text="Sicherheit wird eingestellt …" ;;
    "== NAS self-repair"*) at=94 text="Strom sparen und Selbsthilfe werden eingestellt …" ;;
    "== DONE"*) at=99 ;;
    *) continue ;;
  esac
  progress $at "$text"
done
progress 100 "Der Server ist eingerichtet."
