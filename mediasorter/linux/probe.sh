#!/bin/bash
# Tries the finished package in a fresh Arch the way somebody uses it: install, view photos, edit,
# delete, remove. Takes screenshots. Only for a throw-away computer (GitHub, mediasorter-arch.yml), runs as root.
#   probe.sh <package> <folder for pictures>
set -euo pipefail
if [ "${1:-}" != inside ]; then
  package=$(realpath "$1"); mkdir -p "$2"; pictures=$(realpath "$2")
  pacman -U --noconfirm --disable-sandbox "$package"
  pacman -Qkk mediasorter; pacman -Qi mediasorter | grep -E '^(Version|Depends On|Installed Size|Packager)'
  ! ldd /usr/bin/mediasorter | grep 'not found'
  # Tools only after that: so it shows when the package itself lacks something
  pacman -S --noconfirm --needed --disable-sandbox dbus desktop-file-utils imagemagick libheif mesa openbox pacman-contrib xdotool xorg-server-xvfb xorg-xprop
  desktop-file-validate /usr/share/applications/mediasorter.desktop
  useradd -m probe; chown probe "$pictures"
  runuser -u probe -- env HOME=/home/probe XDG_RUNTIME_DIR="$(d=$(mktemp -d); chown probe "$d"; chmod 700 "$d"; echo "$d")" \
    xvfb-run -a -s '-screen 0 1600x1000x24' dbus-run-session -- "$(realpath "$0")" inside "$pictures"
  pacman -R --noconfirm mediasorter
  if command -v mediasorter || [ -e /usr/share/mediasorter ] || [ -e /usr/share/applications/mediasorter.desktop ]; then echo 'Something is left after removing it'; exit 1; fi
  echo 'removed, everything all right'; exit
fi

pictures=$2; folder="$HOME/Bilder/Urlaub in Österreich"; mkdir -p "$folder"
fail() { shot fail; echo "ERROR: $*"; cat /tmp/program.log; exit 1; }
shot() { import -window root "$pictures/$1.png"; }
click_at() { xdotool mousemove --window "$f" "$1" "$2"; sleep 0.3; xdotool click "${3:-1}"; sleep "${4:-2}"; }
press() { xdotool key "$1"; sleep "${2:-2}"; }
# Font from the source: a fresh Arch has none installed, and for the program it should stay that way
font=$(realpath "$(dirname "$0")/../assets/fonts/NotoSans-Bold.ttf")
photo() { magick -size "$3" "gradient:$4-white" -font "$font" -pointsize 500 -fill black -annotate +300+700 "$2" "$1"; }

i=0
for color in SteelBlue Orange SeaGreen Crimson; do
  i=$((i + 1)); size=4000x3000; [ $i = 2 ] && size=3000x4000
  photo "$folder/Größe & Übung $i.jpg" "Foto $i" $size $color; touch -d "2026-08-2$((9 - i)) 12:00" "$folder/Größe & Übung $i.jpg"
done
photo /tmp/heic.jpg 'iPhone' 4000x3000 Purple; heif-enc -q 60 /tmp/heic.jpg -o "$folder/iPhone 5.heic" > /dev/null; touch -d '2026-08-24 12:00' "$folder/iPhone 5.heic"
ffmpeg -v error -f lavfi -i testsrc2=s=1280x720:d=3:r=25 -pix_fmt yuv420p "$folder/Film.mp4"; touch -d '2026-08-23 12:00' "$folder/Film.mp4"

openbox & sleep 1
# A file manager that only listens: it gets the address of the file it should select
dbus-test-tool echo --session --name=org.freedesktop.FileManager1 & dbus-monitor --session "interface='org.freedesktop.FileManager1'" > /tmp/filemanager.log &
mediasorter "$folder" > /tmp/program.log 2>&1 & p=$!
f=$(timeout 40 xdotool search --sync --onlyvisible --class '^mediasorter$' | tail -1) || { f=; fail 'no window with the id mediasorter'; }
sleep 8; shot photos; xprop -id "$f" WM_CLASS _NET_WM_NAME

click_at 376 204; shot photo
click_at 700 500 3 1; shot menu; click_at 815 804; grep -A3 ShowItems /tmp/filemanager.log || fail 'file manager was not called'
press e 3; shot editor; press ctrl+r; press ctrl+s 4; shot saved
press Delete; shot delete; press Return 4; shot deleted
left=$(find "$folder" -name '*.jpg' | wc -l); binned=$(find "$HOME/.local/share/Trash/files" -name 'Größe*.jpg' | wc -l)
[ "$left" = 3 ] && [ "$binned" = 1 ] || fail "Deleting: still $left photos in the folder, $binned in the bin"
press Right; press Right; press Right 3; shot heic
press Escape; click_at 80 589; shot nas; click_at 844 594; shot nas-sign-in; press Escape

echo "Opened photos, edited and deleted one: $left left, $binned in the bin, $(awk '/VmRSS/{print int($2/1024)}' /proc/$p/status) MB"
# Everything the program has loaded must come from a package that it brings along itself
pactree -lu mediasorter | sort > /tmp/own
awk '$6 ~ /\.so/ {print $6}' /proc/$p/maps | sort -u | (xargs pacman -Qqo 2>/dev/null || true) | sort -u | comm -23 - /tmp/own | tr '\n' ' ' | sed 's/^/loaded, but not named in the package: /'; echo
xdotool windowquit "$f"; for _ in $(seq 30); do kill -0 $p 2>/dev/null || break; sleep 0.5; done
kill -0 $p 2>/dev/null && fail 'MediaSorter does not close'
cat /tmp/program.log
