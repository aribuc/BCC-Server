#!/bin/bash
# Renders the home screen icons from app.svg and the symbol of reminders from badge.svg into public/app (needs rsvg-convert).
# Run by hand after changing a drawing.
set -e
cd "$(dirname "$0")"
out=../public/app
for s in 180 192 512; do rsvg-convert -w $s -h $s app.svg -o $out/icon-$s.png; done
# Android cuts a circle or a rounded square out of this one: the same drawing with more room around it
sed 's/viewBox="0 0 72 72"/viewBox="-9 -9 90 90"/; s/<rect width="72" height="72" fill="url(#bg)"/<rect x="-9" y="-9" width="90" height="90" fill="url(#bg)"/' app.svg | rsvg-convert -w 512 -h 512 -o $out/icon-maskable-512.png
rsvg-convert -w 96 -h 96 badge.svg -o $out/badge-96.png
