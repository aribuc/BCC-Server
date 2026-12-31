#!/bin/bash
# Probiert das fertige Paket in einem frischen Arch aus, so wie jemand es benutzt: installieren, Fotos ansehen, bearbeiten,
# löschen, entfernen. Legt Bildschirmfotos ab. Nur für einen Wegwerf-Rechner (GitHub, mediasorter-arch.yml), läuft als root.
#   probe.sh <paket> <ordner für bilder>
set -euo pipefail
if [ "${1:-}" != innen ]; then
  paket=$(realpath "$1"); mkdir -p "$2"; bilder=$(realpath "$2")
  pacman -U --noconfirm --disable-sandbox "$paket"
  pacman -Qkk mediasorter; pacman -Qi mediasorter | grep -E '^(Version|Depends On|Installed Size|Packager)'
  ! ldd /usr/bin/mediasorter | grep 'not found'
  # Werkzeuge erst danach: So fällt auf, wenn dem Paket selbst etwas fehlt
  pacman -S --noconfirm --needed --disable-sandbox dbus desktop-file-utils imagemagick libheif mesa openbox pacman-contrib xdotool xorg-server-xvfb xorg-xprop
  desktop-file-validate /usr/share/applications/mediasorter.desktop
  useradd -m probe; chown probe "$bilder"
  runuser -u probe -- env HOME=/home/probe XDG_RUNTIME_DIR="$(d=$(mktemp -d); chown probe "$d"; chmod 700 "$d"; echo "$d")" \
    xvfb-run -a -s '-screen 0 1600x1000x24' dbus-run-session -- "$(realpath "$0")" innen "$bilder"
  pacman -R --noconfirm mediasorter
  if command -v mediasorter || [ -e /usr/share/mediasorter ] || [ -e /usr/share/applications/mediasorter.desktop ]; then echo 'Nach dem Entfernen ist noch etwas da'; exit 1; fi
  echo 'entfernt, alles in Ordnung'; exit
fi

bilder=$2; ordner="$HOME/Bilder/Urlaub in Österreich"; mkdir -p "$ordner"
fehler() { bild fehler; echo "FEHLER: $*"; cat /tmp/programm.log; exit 1; }
bild() { import -window root "$bilder/$1.png"; }
klick() { xdotool mousemove --window "$f" "$1" "$2"; sleep 0.3; xdotool click "${3:-1}"; sleep "${4:-2}"; }
taste() { xdotool key "$1"; sleep "${2:-2}"; }
# Schrift aus dem Quelltext: Im frischen Arch ist keine installiert, und das soll für das Programm auch so bleiben
schrift=$(realpath "$(dirname "$0")/../assets/fonts/NotoSans-Bold.ttf")
foto() { magick -size "$3" "gradient:$4-white" -font "$schrift" -pointsize 500 -fill black -annotate +300+700 "$2" "$1"; }

i=0
for farbe in SteelBlue Orange SeaGreen Crimson; do
  i=$((i + 1)); groesse=4000x3000; [ $i = 2 ] && groesse=3000x4000
  foto "$ordner/Größe & Übung $i.jpg" "Foto $i" $groesse $farbe; touch -d "2026-08-2$((9 - i)) 12:00" "$ordner/Größe & Übung $i.jpg"
done
foto /tmp/heic.jpg 'iPhone' 4000x3000 Purple; heif-enc -q 60 /tmp/heic.jpg -o "$ordner/iPhone 5.heic" > /dev/null; touch -d '2026-08-24 12:00' "$ordner/iPhone 5.heic"
ffmpeg -v error -f lavfi -i testsrc2=s=1280x720:d=3:r=25 -pix_fmt yuv420p "$ordner/Film.mp4"; touch -d '2026-08-23 12:00' "$ordner/Film.mp4"

openbox & sleep 1
# Ein Dateimanager, der nur zuhört: Er bekommt die Adresse der Datei, die er markieren soll
dbus-test-tool echo --session --name=org.freedesktop.FileManager1 & dbus-monitor --session "interface='org.freedesktop.FileManager1'" > /tmp/dateimanager.log &
mediasorter "$ordner" > /tmp/programm.log 2>&1 & p=$!
f=$(timeout 40 xdotool search --sync --onlyvisible --class '^mediasorter$' | tail -1) || { f=; fehler 'kein Fenster mit der Kennung mediasorter'; }
sleep 8; bild fotos; xprop -id "$f" WM_CLASS _NET_WM_NAME

klick 376 204; bild foto
klick 700 500 3 1; bild menue; klick 815 804; grep -A3 ShowItems /tmp/dateimanager.log || fehler 'Dateimanager nicht gerufen'
taste e 3; bild editor; taste ctrl+r; taste ctrl+s 4; bild gespeichert
taste Delete; bild loeschen; taste Return 4; bild geloescht
da=$(find "$ordner" -name '*.jpg' | wc -l); korb=$(find "$HOME/.local/share/Trash/files" -name 'Größe*.jpg' | wc -l)
[ "$da" = 3 ] && [ "$korb" = 1 ] || fehler "Löschen: noch $da Fotos im Ordner, $korb im Papierkorb"
taste Right; taste Right; taste Right 3; bild heic
taste Escape; klick 80 589; bild nas; klick 844 594; bild nas-anmelden; taste Escape

echo "Fotos geöffnet, eins bearbeitet und gelöscht: $da übrig, im Papierkorb $korb, $(awk '/VmRSS/{print int($2/1024)}' /proc/$p/status) MB"
# Alles, was das Programm geladen hat, muss aus einem Paket kommen, das es selbst mitbringt
pactree -lu mediasorter | sort > /tmp/eigene
awk '$6 ~ /\.so/ {print $6}' /proc/$p/maps | sort -u | (xargs pacman -Qqo 2>/dev/null || true) | sort -u | comm -23 - /tmp/eigene | tr '\n' ' ' | sed 's/^/geladen, aber nicht im Paket genannt: /'; echo
xdotool windowquit "$f"; for _ in $(seq 30); do kill -0 $p 2>/dev/null || break; sleep 0.5; done
kill -0 $p 2>/dev/null && fehler 'MediaSorter schließt sich nicht'
cat /tmp/programm.log
