#!/bin/bash
# Fetches the ONNX Runtime from Microsoft (fixed checksum) and puts it into the folder for the setup (MS_SETUP_DIST), with the licenses.
# Only for building on GitHub (mediasorter.yml).
set -euo pipefail
cd "$(dirname "$0")/.."; T=${RUNNER_TEMP:?}; N=onnxruntime-win-x64-1.31.0
curl -sSfL --retry 3 -o "$T/ort.zip" "https://github.com/microsoft/onnxruntime/releases/download/v1.31.0/$N.zip"
echo "3958d8a44984160692c1b4ffd0de3cb48f8c39f9d34bb31e433db06e30b82195 *$T/ort.zip" | sha256sum -c
7z x -bso0 -o"$T/ort" "$T/ort.zip"
d=$(cygpath -u "${MS_SETUP_DIST:?}"); mkdir -p "$d/licenses/onnxruntime"
cp "$T/ort/$N/lib/onnxruntime.dll" "$T/ort/$N/lib/onnxruntime_providers_shared.dll" "$d/"
cp "$T/ort/$N/LICENSE" "$T/ort/$N/ThirdPartyNotices.txt" "$d/licenses/onnxruntime/"
cp assets/geo/ATTRIBUTION.txt assets/fonts/*-OFL.txt assets/GPL-3.0.txt ../LICENSE "$d/licenses/"
python tools/licenses.py x86_64-pc-windows-msvc > "$d/licenses/libraries.txt"
