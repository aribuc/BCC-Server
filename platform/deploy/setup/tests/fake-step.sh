#!/bin/bash
# Stand-in for steps/<step>.sh, to-disk.sh and restore.sh in the pretend mode: the same protocol and about the same duration, touches nothing.
#   fake-step.sh <step> <speed> ok|fail
step=$1 speed=$2 how=$3
secrets=$(cat)
# only for the tests: which secrets arrived, in which order
printf '%s|%s|%s\n' "$step" "$(printf '%s' "$secrets" | tr '\n' ',')" "$(env | grep '^SETUP_' | sort | tr '\n' ' ')" >> "$SETUP_STATE/pretend-steps.txt"
echo "some output for the log of $step" >&2
walk() { # <seconds> <texts …>: moves from 0 to 100, every text for its share
  local all=$1 n=0 i; shift
  for i in $(seq 0 4 100); do
    n=$((i * $# / 101))
    echo "PROGRESS $i ${@:n+1:1}"
    [ "$how" = fail ] && [ "$i" -ge 48 ] && fail
    sleep "$(awk "BEGIN { print $all / 26 / $speed }")"
  done
}
fail() {
  echo "a longer technical message about $step" >&2
  case $step in
    to-disk) echo "ERROR Der Stick ist beschädigt oder nicht richtig beschrieben. Beschreibe ihn bitte neu oder nimm einen anderen. Es wurde nichts gelöscht." ;;
    containers) echo "ERROR Das Internet ist gerade nicht erreichbar. Ist der Router online? Danach einfach noch einmal versuchen." ;;
    disks) echo "ERROR Die Platte „WDC WD40EFRX“ antwortet nicht mehr. Prüfe ihr Kabel und versuch es noch einmal." ;;
    restore) echo "ERROR Die Backup-Platte ist nicht da. Steck sie wieder an und versuch es noch einmal." ;;
    *) echo "ERROR Bei diesem Schritt ist etwas schiefgegangen. Meistens hilft es, es noch einmal zu versuchen." ;;
  esac
  exit 1
}
case $step in
  to-disk) walk 210 "Der Stick wird geprüft …" "Die Platte wird vorbereitet …" "Das System wird kopiert …" "Das System wird kopiert …" "Der Start wird vorbereitet …" "Letzte Handgriffe …" ;;
  packages) walk 5 "Alle Programme sind da." ;;
  base) walk 15 "Konten und Ordner werden angelegt …" "Die Firewall wird eingeschaltet …" ;;
  disks) walk 40 "Deine Platte wird verschlüsselt …" "Die Platte wird vorbereitet …" "Die Backup-Platte wird vorbereitet …" ;;
  restore) walk 600 "Das Backup wird geöffnet …" "Fotos und Dateien kommen zurück: 120,4 von 412,0 GB" "Fotos und Dateien kommen zurück: 260,9 von 412,0 GB" "Jetzt wird alles geprüft …"
    echo "INFO Alles ist wieder auf dem Stand vom 24.12.2026 um 03:00 Uhr. Was danach dazukam oder geändert wurde, fehlt (zum Beispiel neue Termine oder Passwörter)."
    echo "INFO Der Server hat jetzt die Adresse 192.168.0.17, vorher war es 192.168.0.9. Am einfachsten gibst du ihm im Router wieder die alte Adresse." ;;
  containers) walk 150 "Der Webserver wird geladen …" "Der Passwort-Manager wird geladen …" "Smart Home wird geladen …" ;;
  web) walk 180 "Die Websites werden gebaut …" ;;
  install) walk 150 "Der Server wird eingerichtet …" "Die Webseiten kommen an ihren Platz …" "Sicherheit wird eingestellt …" "Strom sparen wird eingestellt …" ;;
  apps) walk 15 "Die Apps werden bereitgelegt …" ;;
  admin) walk 6 "Dein Konto wird angelegt …" ;;
  finish) walk 25 "Alles wird noch einmal geprüft …" ;;
esac
