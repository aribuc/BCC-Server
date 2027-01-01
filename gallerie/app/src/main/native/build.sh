#!/bin/bash
# Builds libbccavi.so for the phone (arm64) and for the test phone and the tests on the PC (x86_64). Needs only clang and lld
# (Arch: pacman -S clang lld), no NDK. Only necessary if a .c file changes here; the finished files are included.
# mpeg4.c belongs to the NAS website (platform/web/apps/nas/src/video/mpeg4): change it there and copy it here.
set -e
cd "$(dirname "$0")"
for target in arm64-v8a:aarch64 x86_64:x86_64; do
  out="../jniLibs/${target%%:*}"; mkdir -p "$out"
  clang --target="${target##*:}-linux-android29" -std=gnu17 -O3 -fwrapv -fPIC -shared -nostdlib -fuse-ld=lld -fvisibility=hidden \
    -fno-builtin-memset -fno-builtin-memcpy -fno-stack-protector -Wall -Wextra -Wno-unused-parameter -Wno-sign-compare \
    -Wl,-soname,libbccavi.so -Wl,-z,max-page-size=16384 -Wl,-z,noexecstack -Wl,-z,relro -Wl,-z,now -Wl,--no-undefined \
    -Wl,--hash-style=both -Wl,--build-id=sha1 -Wl,--strip-all -o "$out/libbccavi.so" bccavi.c ac3.c
  ls -l "$out/libbccavi.so" | awk '{print $9 ": " $5 " bytes"}'
done
# NativeTest compares this with the sources: so nobody forgets to build again
cat ac3.c ac3.h bccavi.c mpeg4.c | sha256sum | cut -d' ' -f1 > sources.sha256
