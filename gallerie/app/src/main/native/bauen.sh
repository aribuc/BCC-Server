#!/bin/bash
# Baut libbccavi.so für das Handy (arm64) und für das Test-Handy und die Tests am PC (x86_64). Braucht nur clang und lld
# (Arch: pacman -S clang lld), kein NDK. Nur nötig, wenn sich hier eine .c-Datei ändert; die fertigen Dateien liegen dabei.
# mpeg4.c gehört zur NAS-Website (bcc-platform/web/apps/nas/src/video/mpeg4): dort ändern und hierher kopieren.
set -e
cd "$(dirname "$0")"
for ziel in arm64-v8a:aarch64 x86_64:x86_64; do
  aus="../jniLibs/${ziel%%:*}"; mkdir -p "$aus"
  clang --target="${ziel##*:}-linux-android29" -std=gnu17 -O3 -fwrapv -fPIC -shared -nostdlib -fuse-ld=lld -fvisibility=hidden \
    -fno-builtin-memset -fno-builtin-memcpy -fno-stack-protector -Wall -Wextra -Wno-unused-parameter -Wno-sign-compare \
    -Wl,-soname,libbccavi.so -Wl,-z,max-page-size=16384 -Wl,-z,noexecstack -Wl,-z,relro -Wl,-z,now -Wl,--no-undefined \
    -Wl,--hash-style=both -Wl,--build-id=sha1 -Wl,--strip-all -o "$aus/libbccavi.so" bccavi.c ac3.c
  ls -l "$aus/libbccavi.so" | awk '{print $9 ": " $5 " Bytes"}'
done
# NativeTest vergleicht das mit den Quellen: so vergisst niemand, neu zu bauen
cat ac3.c ac3.h bccavi.c mpeg4.c | sha256sum | cut -d' ' -f1 > quellen.sha256
