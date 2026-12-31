#!/bin/bash
# Erzeugt aus icon.svg alle Symbole neu: icon.png (App und Setup), app.ico und app.res (Exe-Symbol für Windows).
# Braucht rsvg-convert, Python mit Pillow (PYTHON=…) und llvm-rc.
set -e
cd "$(dirname "$0")"
tmp=$(mktemp -d)
for s in 16 20 24 32 40 48 64 128 256; do rsvg-convert -w $s -h $s icon.svg -o "$tmp/$s.png"; done
cp "$tmp/256.png" icon.png
cp icon.png ../installer/assets/icon.png
"${PYTHON:-python3}" - "$tmp" <<'PY'
import sys
from PIL import Image
sizes = [16, 20, 24, 32, 40, 48, 64, 128, 256]
images = [Image.open(f"{sys.argv[1]}/{s}.png").convert("RGBA") for s in sizes]
images[-1].save("app.ico", sizes=[(s, s) for s in sizes], append_images=images[:-1])
PY
llvm-rc /fo app.res app.rc
