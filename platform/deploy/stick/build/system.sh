#!/bin/bash
# Stage 1 of the installation stick: the Debian system with every package, made with live-build.
#   system.sh <output folder>          as root in a privileged debian:trixie container (see .github/workflows/server-stick.yml)
# Result: 0-system.squashfs, vmlinuz, initrd.img, packages.txt
# This is the slow part (about 10 minutes). It only depends on this folder and the two package lists, so the workflow keeps the
# result; everything of the BCC server itself is added by iso.sh in a second layer.
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
OUT=$(realpath -m "${1:?output folder}")
LEVEL=${BCC_SQUASHFS_LEVEL:-19}
export DEBIAN_FRONTEND=noninteractive LC_ALL=C.UTF-8
umask 022

apt-get update -q
apt-get install -y -q --no-install-recommends live-build squashfs-tools ca-certificates xz-utils >/dev/null

W=/var/tmp/bcc-live
rm -rf "$W" "$OUT"; mkdir -p "$W" "$OUT"; cd "$W"

# minbase + our own lists: only what is asked for, nothing the Debian installer would add by habit
lb config noauto \
  --mode debian --distribution trixie --architecture amd64 \
  --archive-areas "main contrib non-free non-free-firmware" \
  --debootstrap-options "--variant=minbase" \
  --security true --updates true --backports false \
  --apt-recommends false --apt-indices false --apt-source-archives false \
  --linux-packages linux-image --linux-flavours amd64 \
  --firmware-chroot false --firmware-binary false \
  --initramfs live-boot --initsystem systemd --system live \
  --debian-installer none --memtest none --checksums none \
  --cache false --cache-packages false

sed 's/#.*//' "$HERE/../packages-server.list" | xargs -n1 > config/package-lists/bcc-server.list.chroot
sed 's/#.*//' "$HERE/../packages-stick.list" | xargs -n1 > config/package-lists/bcc-stick.list.chroot
printf 'live-boot\nsystemd-sysv\n' > config/package-lists/live.list.chroot      # instead of live-build's own (without live-config)
cp "$HERE/7000-bcc.hook.chroot" config/hooks/normal/
rm -f config/hooks/normal/*remove-python-pyc*      # compiled Python stays: the server starts faster

lb bootstrap
lb chroot

C=$W/chroot
# --- what live-build changes for a live system and an installed one must not keep
ln -sfn ../usr/lib/os-release "$C/etc/os-release"
printf '# made by to-disk.sh\n' > "$C/etc/fstab"
: > "$C/etc/machine-id"                             # empty = made at the start, and not a "first boot"
rm -f "$C"/etc/ssh/ssh_host_* "$C"/var/lib/systemd/random-seed "$C"/var/lib/dbus/machine-id "$C"/etc/resolv.conf "$C"/root/.bash_history
rm -rf "$C"/var/cache/apt/*.bin "$C"/var/lib/apt/lists/* "$C"/var/log/*.log "$C"/var/log/apt "$C"/usr/share/bcc-stick/partial
find "$C/var/log" -type f -delete
[ -s "$C/usr/lib/locale/locale-archive" ] || { echo "no German locale"; exit 1; }

cp chroot.packages.live "$OUT/packages.txt"
KERNEL=$(basename "$(ls -d "$C"/lib/modules/* | sort -V | tail -1)")
[ "$(ls -d "$C"/lib/modules/* | wc -l)" = 1 ] || { echo "more than one kernel"; exit 1; }
cp "$C/boot/vmlinuz-$KERNEL" "$OUT/vmlinuz"
cp "$C/boot/initrd.img-$KERNEL" "$OUT/initrd.img"
chmod 644 "$OUT"/*

# the initramfs is not in the layer: to-disk.sh makes a fresh one without the live parts
mksquashfs "$C" "$OUT/0-system.squashfs" -noappend -comp zstd -Xcompression-level "$LEVEL" -b 256K -no-progress -wildcards \
  -e "boot/initrd.img-*" "initrd.img*" "vmlinuz*" "proc/*" "sys/*" "dev/*" "run/*" "tmp/*" "var/tmp/*"
echo "kernel $KERNEL, $(wc -l < "$OUT/packages.txt") packages, $(du -sh --apparent-size "$C" | cut -f1) unpacked"
ls -l "$OUT"
