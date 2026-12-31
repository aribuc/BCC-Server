#!/bin/bash
# Builds mpeg4.wasm from mpeg4.c. Needs clang and lld (Arch: pacman -S clang lld). Only after changing mpeg4.c;
# mpeg4.wasm is part of the repository, so the server does not need a compiler.
set -e
cd "$(dirname "$0")"
clang --target=wasm32 -std=gnu17 -O3 -fwrapv -msimd128 -mbulk-memory -nostdlib -fno-builtin-memset -fno-builtin-memcpy \
  -fvisibility=hidden -Wall -Wextra -Wno-unused-parameter -Wno-sign-compare \
  -Wl,--no-entry -Wl,--export-dynamic -Wl,--strip-all -Wl,--lto-O3 -Wl,-z,stack-size=65536 -Wl,--max-memory=1073741824 \
  -o mpeg4.wasm mpeg4.c
# the test compares this with the source: nobody forgets to build again
sha256sum mpeg4.c | cut -d' ' -f1 > mpeg4.wasm.source
ls -l mpeg4.wasm | awk '{print $5 " bytes"}'
