#!/bin/bash
# Makes all symbols from icon.svg anew: icon.png (app and setup), app.ico and app.res (exe symbol for Windows).
# Needs rsvg-convert, Python with Pillow (PYTHON=…) and llvm-rc.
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
