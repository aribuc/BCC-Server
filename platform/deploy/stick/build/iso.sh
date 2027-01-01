#!/bin/bash
# Stage 2 of the installation stick: puts the server on top of the Debian system and makes one file that starts everywhere.
#   iso.sh <folder from system.sh> <payload folder> <output.iso> [version text]      as root in a debian:trixie container
#
# The payload folder is what later lies in /opt/bcc-setup: server/ helper/ deploy/ dist/{home,admin,nas} apps/
# Layers of the live system (live-boot stacks them by name, later ones on top):
#   0-system   Debian with all packages (system.sh)
#   1-server   the payload, the services of the setup wizard, settings of the system (files/system)   -> to-disk.sh copies 0 and 1
#   2-live     only while running from the stick (files/live, services that stay off)
# The file is a hybrid: written to a stick it starts with an old BIOS (GRUB in the first sector) and with UEFI (small FAT partition with
# Debian's signed shim and GRUB, so Secure Boot may stay on). The same files are in the normal tree too, for tools that copy files
# to a FAT stick instead of writing the image (Rufus "ISO mode").
set -euo pipefail
HERE=$(cd "$(dirname "$0")/.." && pwd)
SYSTEM=$(realpath "$1") PAYLOAD=$(realpath "$2") ISO=$(realpath -m "$3") VERSION=${4:-$(date +%F)}
export DEBIAN_FRONTEND=noninteractive LC_ALL=C.UTF-8
umask 022

if ! command -v xorriso >/dev/null || ! command -v rsvg-convert >/dev/null; then
  apt-get update -q
  apt-get install -y -q --no-install-recommends xorriso mtools dosfstools squashfs-tools grub-common grub-pc-bin grub-efi-amd64-signed \
    shim-signed librsvg2-bin fonts-inter fontconfig >/dev/null
fi
W=/var/tmp/bcc-iso; rm -rf "$W"; mkdir -p "$W"/{1,2,iso/bcc,iso/boot/grub,iso/EFI/BOOT,iso/.disk,efi/EFI/BOOT,efi/boot/grub}

# ---------------------------------------------------------------- layer 1: the server
S=$W/1
cp -r "$HERE/files/system/." "$S/"
ln -sfn ../run/systemd/resolve/stub-resolv.conf "$S/etc/resolv.conf"
mkdir -p "$S/opt/bcc-setup"
cp -r "$PAYLOAD/." "$S/opt/bcc-setup/"
find "$S/opt/bcc-setup" -name __pycache__ -prune -exec rm -rf {} +
for need in server/bcc helper deploy/install.sh deploy/stick/to-disk.sh dist/home/index.html dist/admin/index.html dist/nas/index.html; do
  [ -e "$S/opt/bcc-setup/$need" ] || { echo "the payload has no $need"; exit 1; }
done
units=$(find "$S/opt/bcc-setup/deploy/setup" -maxdepth 1 -name 'bcc-setup*.service')
[ "$(wc -w <<<"$units")" = 2 ] || { echo "the setup wizard is not complete"; exit 1; }
mkdir -p "$S/etc/systemd/system" "$W/2/etc/systemd/system"
for u in $units; do install -m 644 "$u" "$S/etc/systemd/system/"; done
ln -sfn /dev/null "$S/etc/systemd/system/getty@tty1.service"      # the first screen belongs to the setup; steps/clean-up.sh gives it back
printf '{"version": "%s"}\n' "$VERSION" > "$S/opt/bcc-setup/stick.json"

# ---------------------------------------------------------------- layer 2: only on the stick
L=$W/2
cp -r "$HERE/files/live/." "$L/"
sed 's/#.*//' "$HERE/files/live-off.list" | xargs -n1 | while read -r u; do ln -sfn /dev/null "$L/etc/systemd/system/$u"; done
for u in $units; do
  for t in $(sed -n 's/^WantedBy=//p' "$u"); do
    mkdir -p "$L/etc/systemd/system/$t.wants"
    ln -sfn "/etc/systemd/system/$(basename "$u")" "$L/etc/systemd/system/$t.wants/"
  done
done

for n in 1-server:1 2-live:2; do
  mksquashfs "$W/${n#*:}" "$W/iso/bcc/${n%:*}.squashfs" -noappend -all-root -comp zstd -Xcompression-level 15 -b 256K -no-progress -quiet
done
cp "$SYSTEM/0-system.squashfs" "$SYSTEM/vmlinuz" "$SYSTEM/initrd.img" "$W/iso/bcc/"
(cd "$W/iso/bcc"; sha256sum ./*.squashfs | sed 's|\./||' > SHA256SUMS; cat SHA256SUMS)

# ---------------------------------------------------------------- boot menu
G=$W/iso/boot/grub
cp "$HERE/grub/grub.cfg" "$G/"
mkdir -p "$G/theme" "$G/fonts" "$G/i386-pc"
cp "$HERE/grub/theme/theme.txt" "$G/theme/"
rsvg-convert -w 1920 "$HERE/grub/theme/background.svg" -o "$G/theme/background.png"
# the selected line: a violet pill, cut into left end, middle and right end
pill() { printf '<svg xmlns="http://www.w3.org/2000/svg" viewBox="%s" width="%s" height="46"><rect x="0" y="0" width="200" height="46" rx="23" fill="#6231DD"/></svg>' "$1" "$2"; }
pill "0 0 23 46" 23 | rsvg-convert -o "$G/theme/select_w.png"
pill "90 0 4 46" 4 | rsvg-convert -o "$G/theme/select_c.png"
pill "177 0 23 46" 23 | rsvg-convert -o "$G/theme/select_e.png"
font() { fc-list ":family=Inter:style=$1" file | sed 's/: *$//' | grep -iE '\.(otf|ttf)$' | sort | head -1; }
grub-mkfont -s 20 -n Inter -r 0x20-0x17f,0x2010-0x2026,0x20ac-0x20ac -o "$G/theme/inter-20.pf2" "$(font Medium)"
grub-mkfont -s 16 -n Inter -r 0x20-0x17f,0x2010-0x2026,0x20ac-0x20ac -o "$G/theme/inter-16.pf2" "$(font Regular)"
for f in "$G"/theme/*.pf2; do echo "font in $(basename "$f"): $(strings -n 6 "$f" | head -4 | tr '\n' ' ')"; done
cp /usr/share/grub/unicode.pf2 "$G/fonts/"

# old BIOS: modules + the image the first sector loads
cp /usr/lib/grub/i386-pc/*.mod /usr/lib/grub/i386-pc/*.lst "$G/i386-pc/"
grub-mkimage -O i386-pc-eltorito -p /boot/grub -o "$G/i386-pc/eltorito.img" biosdisk iso9660 part_gpt part_msdos fat
# UEFI: shim (signed by Microsoft) -> GRUB (signed by Debian); the "cd" variant looks for its settings on the medium
cp /usr/lib/shim/shimx64.efi.signed "$W/iso/EFI/BOOT/BOOTX64.EFI"
cp /usr/lib/grub/x86_64-efi-signed/gcdx64.efi.signed "$W/iso/EFI/BOOT/grubx64.efi"
cp /usr/lib/shim/mmx64.efi.signed "$W/iso/EFI/BOOT/mmx64.efi"

ID=bcc-server-$(date +%s)
echo "BCC-Server $VERSION (Debian 13)" > "$W/iso/.disk/info"
echo "$VERSION" > "$W/iso/.disk/$ID"
cat > "$W/iso/LIESMICH.txt" <<'T'
Das ist der Installations-Stick des BCC-Servers.

Stick in den Computer stecken, der dein Server werden soll, Netzwerkkabel und Bildschirm
anschliessen und vom Stick starten. Ohne Netzwerkkabel fragt er nach deinem WLAN.
Den Rest zeigt der Bildschirm.

An diesem Computer hier ist nichts zu tun. Bitte nicht formatieren, wenn Windows danach fragt.
T
sed -i 's/$/\r/' "$W/iso/LIESMICH.txt"

# small FAT partition for UEFI. Its GRUB looks for exactly this medium, not for any other Debian stick.
cp -r "$W/iso/EFI" "$W/efi/"
printf 'search --no-floppy --file --set=root /.disk/%s\nset prefix=($root)/boot/grub\nsource $prefix/grub.cfg\n' "$ID" > "$W/efi/boot/grub/grub.cfg"
KB=$(( ($(du -s --apparent-size -k "$W/efi" | cut -f1) + 1024 + 2047) / 2048 * 2048 ))
mkfs.vfat -C -n BCC-EFI "$W/efi.img" "$KB" >/dev/null
mcopy -s -i "$W/efi.img" "$W/efi/EFI" "$W/efi/boot" ::/

# ---------------------------------------------------------------- one file (layout like the images of Debian and Ubuntu)
mkdir -p "$(dirname "$ISO")"; rm -f "$ISO"
xorriso -as mkisofs -o "$ISO" -V BCC-SERVER -A "BCC-Server $VERSION" -r -J -joliet-long -iso-level 3 \
  -partition_offset 16 --grub2-mbr /usr/lib/grub/i386-pc/boot_hybrid.img --mbr-force-bootable \
  -append_partition 2 28732ac11ff8d211ba4b00a0c93ec93b "$W/efi.img" -appended_part_as_gpt \
  -iso_mbr_part_type a2a0d0ebe5b9334487c068b6b72699c7 -c /boot/boot.cat \
  -b /boot/grub/i386-pc/eltorito.img -no-emul-boot -boot-load-size 4 -boot-info-table --grub2-boot-info \
  -eltorito-alt-boot -e --interval:appended_partition_2:all:: -no-emul-boot \
  "$W/iso"
xorriso -indev "$ISO" -report_system_area plain -report_el_torito plain 2>/dev/null
ls -l "$ISO" "$W/iso/bcc"
(cd "$(dirname "$ISO")"; sha256sum "$(basename "$ISO")" | tee "$(basename "$ISO").sha256")
