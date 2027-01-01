#!/bin/bash
# Copies the running live system of the installation stick to a disk and makes it start from there.
#
#   to-disk.sh --disk /dev/disk/by-id/<name> [--data-here] [--serial <text> --size <bytes>] [--state /var/lib/bcc-setup]
#
#   --disk        the whole disk, only by its by-id name (never /dev/sdX: that may be another disk after the next start)
#   --serial/--size   what the person saw when choosing (lsblk SERIAL and SIZE in bytes): anything else is refused
#   --data-here   leave the rest of the disk as an empty LVM partition for the files (partition name "bcc-daten")
#   --state       folder of the setup wizard, copied along; syspw.hash in it = password hash of the user bccsysusr
#   --check       only the checks: exit code 0 = this disk could be used. Nothing is changed.
#
# EVERYTHING on that disk is erased. The question whether that is wanted is asked by the wizard, not here.
#
# Output (deploy/setup reads it): PROGRESS <0-100> <text> | INFO <text> | at the end ERROR <text> and exit code 1. Details: $LOG.
# It does not restart the computer. Can be repeated after a failure.
#
# The disk afterwards (GPT):  1 bcc-bios    1 MiB    GRUB for an old BIOS
#                             2 bcc-efi     512 MiB  FAT32, GRUB for UEFI (Secure Boot: signed by Debian)
#                             3 bcc-system           ext4 /
#                             4 bcc-daten            LVM type, empty (only with --data-here)
# Both ways of starting are always installed, so the disk also works in another computer. /boot/bcc-server is written as the very
# last thing: with it the boot menu of the stick knows that a finished server is on this disk and starts that one.
set -Eeuo pipefail
umask 022
export LC_ALL=C.UTF-8 PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin

LOG=${BCC_SETUP_LOG:-/var/log/bcc-setup.log}
MEDIUM=/run/live/medium           # the stick, mounted by live-boot
LAYERS=(0-system 1-server)        # 2-live is only for the stick
T=/run/bcc-target                 # the new system while it is being made
GB=1000000000
MIN_SYSTEM=$((28 * GB)) MIN_BOTH=$((56 * GB))      # "32 GB" and "64 GB" disks are a little smaller than their name

DISK='' DATA='' SERIAL='' SIZE='' STATE=/var/lib/bcc-setup CHECK=''
while [ $# -gt 0 ]; do
  case $1 in
    --disk) DISK=${2:-}; shift 2 ;;
    --serial) SERIAL=${2:-}; shift 2 ;;
    --size) SIZE=${2:-}; shift 2 ;;
    --state) STATE=${2:-}; shift 2 ;;
    --data-here) DATA=1; shift ;;
    --check) CHECK=1; shift ;;
    *) echo "ERROR Unbekannte Angabe: $1"; exit 1 ;;
  esac
done

[ "$(id -u)" = 0 ] || { echo "ERROR Das geht nur als Administrator (root)."; exit 1; }
exec 3>&1 >>"$LOG" 2>&1           # people and the wizard read fd 3, everything else is only interesting when something fails

say()      { printf '%s\n' "$*" >&3; printf 'to-disk: %s\n' "$*"; }
progress() { say "PROGRESS $1 $2"; }
# slowly <from> <to> <text> <command>: for a command that says nothing about its progress, the bar moves a little every 2 seconds
slowly() {
  local n=$1 to=$2 text=$3 pid; shift 3
  "$@" & pid=$!
  while kill -0 $pid 2>/dev/null; do
    sleep 2
    if [ "$n" -lt "$to" ]; then n=$((n + 1)); progress $n "$text"; fi
  done
  wait $pid
}
fail()     { trap - ERR; say "ERROR $*"; exit 1; }
trap 'fail "Beim Kopieren ist etwas schiefgegangen (Schritt ${STEP:-0}, Zeile $LINENO). Versuch es noch einmal. Klappt es wieder nicht, ist wahrscheinlich die Platte oder der Stick defekt."' ERR

leave() {
  cd /
  if mountpoint -q "$T"; then umount -R "$T" || umount -R -l "$T"; fi
  if [ -d "$T" ]; then rmdir "$T" || true; fi
}

exec 9>/run/bcc-to-disk.lock
flock -n 9 || fail "Das Kopieren läuft schon."
echo "=== to-disk $(date '+%F %T')  disk=$DISK data=${DATA:-0} ==="

# ---------------------------------------------------------------- is it really this disk?
# every whole disk below a device ("sda3", "dm-0" …), as kernel names
disks_of() { lsblk -nsro KNAME,TYPE "$1" 2>/dev/null | awk '$2 == "disk" || $2 == "rom" || $2 == "loop" { print $1 }' | sort -u; }

# Sets DEV (/dev/sda), HAVE_SIZE, HAVE_SERIAL. Stops with a clear sentence if anything about the disk is not as expected.
look() {
  local link name n kname
  [[ $DISK =~ ^/dev/disk/by-id/[A-Za-z0-9._:@%+=#-]{3,200}$ && ! $DISK =~ -part[0-9]+$ ]] \
    || fail "Die Platte ist nicht eindeutig benannt. Es wurde nichts gelöscht."
  [ -b "$DISK" ] || fail "Die ausgewählte Platte ist nicht mehr da. Steckt das Kabel noch? Es wurde nichts gelöscht."
  DEV=$(readlink -f "$DISK") kname=${DEV#/dev/}
  [ "$(lsblk -dnro TYPE "$DEV")" = disk ] || fail "Das ist keine ganze Platte. Es wurde nichts gelöscht."

  # two disks that claim the same name (cheap USB cases do that): nobody can tell which one is meant
  link=${DISK#/dev/} n=0
  for name in $(lsblk -dnro KNAME,TYPE | awk '$2 == "disk" { print $1 }'); do
    if udevadm info -q symlink -n "/dev/$name" 2>/dev/null | tr ' ' '\n' | grep -qxF -- "$link"; then n=$((n + 1)); fi
  done
  [ "$n" = 1 ] || fail "Zwei Platten melden sich mit demselben Namen. Zieh eine davon ab. Es wurde nichts gelöscht."

  HAVE_SIZE=$(lsblk -dnbro SIZE "$DEV")
  HAVE_SERIAL=$(lsblk -dno SERIAL "$DEV" | sed 's/^[[:space:]]*//; s/[[:space:]]*$//')
  if { [ -n "$SIZE" ] && [ "$SIZE" != "$HAVE_SIZE" ]; } || { [ -n "$SERIAL" ] && [ "$SERIAL" != "$HAVE_SERIAL" ]; }; then
    fail "Unter diesem Namen steckt jetzt eine andere Platte als vorhin. Es wurde nichts gelöscht."
  fi

  if disks_of "$SOURCE" | grep -qx -- "$kname"; then fail "Das ist der Installations-Stick selbst. Es wurde nichts gelöscht."; fi
  [ "$(lsblk -dnro RO "$DEV")" = 0 ] || fail "Diese Platte ist schreibgeschützt."
  if lsblk -nro MOUNTPOINTS "$DEV" | grep -q '[^[:space:]]'; then fail "Diese Platte wird gerade benutzt. Es wurde nichts gelöscht."; fi
  if [ "$HAVE_SIZE" -lt "$([ -n "$DATA" ] && echo $MIN_BOTH || echo $MIN_SYSTEM)" ]; then
    fail "Diese Platte ist zu klein: Nötig sind mindestens $([ -n "$DATA" ] && echo 64 || echo 32) GB. Es wurde nichts gelöscht."
  fi
}

STEP=1
[ -d "$MEDIUM/bcc" ] || fail "Das geht nur, wenn der Computer vom Installations-Stick gestartet ist."
SOURCE=$(findmnt -no SOURCE "$MEDIUM")
for l in "${LAYERS[@]}"; do [ -s "$MEDIUM/bcc/$l.squashfs" ] || fail "Auf dem Stick fehlen Dateien. Beschreibe ihn bitte neu."; done
mountpoint -q "$T" && leave       # left over from a try that was stopped
look
if [ -n "$CHECK" ]; then say "INFO $DEV passt ($HAVE_SIZE Byte)"; exit 0; fi

HASH=''
if [ -f "$STATE/syspw.hash" ]; then
  HASH=$(tr -d '\r\n' < "$STATE/syspw.hash")
  [[ $HASH =~ ^\$(y|6|2b|gy|7)\$[./A-Za-z0-9=,\$]{20,200}$ ]] || fail "Das Kennwort für den Server-Benutzer ist unlesbar gespeichert."
fi
trap leave EXIT

# ---------------------------------------------------------------- 2. the stick, before anything is erased
# Cheap sticks lose data without saying so. Afterwards everything is in memory, so the copy itself is faster: hardly any lost time.
STEP=2
progress 1 "Der Stick wird geprüft …"
python3 -I - "$MEDIUM/bcc" "${LAYERS[@]/%/.squashfs}" <<'PY' >&3 || fail "Der Stick ist beschädigt oder nicht richtig beschrieben. Beschreibe ihn bitte neu oder nimm einen anderen. Es wurde nichts gelöscht."
import hashlib, os, sys
folder, names = sys.argv[1], sys.argv[2:]
want = dict(reversed(line.split()) for line in open(f"{folder}/SHA256SUMS"))
total, done, shown = sum(os.path.getsize(f"{folder}/{n}") for n in names), 0, 1
for n in names:
    h = hashlib.sha256()
    with open(f"{folder}/{n}", "rb", buffering=0) as f:
        while block := f.read(4 << 20):
            h.update(block)
            done += len(block)
            if (p := 1 + 17 * done // total) > shown:
                shown = p
                print(f"PROGRESS {p} Der Stick wird geprüft …", flush=True)
    if h.hexdigest() != want[n]:
        sys.exit(f"{n}: wrong checksum")
PY

# ---------------------------------------------------------------- 3. erase: everything about the disk is checked once more
STEP=3
progress 19 "Die Platte wird vorbereitet …"
look
echo "erasing $DEV = $DISK, serial '$HAVE_SERIAL', $HAVE_SIZE bytes:"
lsblk -o NAME,SIZE,TYPE,FSTYPE,LABEL,PARTLABEL "$DEV"

# volumes on it that something opened (nothing is mounted, look() made sure of that): close them, the innermost first
volumes() { lsblk -nro KNAME,TYPE "$DEV" | awk '$2 != "disk" && $2 != "part" { print $1 }' | tac | awk '!seen[$0]++'; }
for _ in 1 2 3; do
  [ -n "$(volumes)" ] || break
  for name in $(volumes); do
    case $name in
      dm-*) dmsetup remove --retry "$(cat "/sys/block/$name/dm/name")" || true ;;
      md*) echo idle > "/sys/block/$name/md/array_state" 2>/dev/null || true; echo clear > "/sys/block/$name/md/array_state" || true ;;
    esac
  done
  udevadm settle -t 10 || true
done
[ -z "$(volumes)" ] || fail "Diese Platte wird gerade benutzt. Starte den Computer neu und versuch es noch einmal."

for part in $(lsblk -nrpo NAME,TYPE "$DEV" | awk '$2 == "part" { print $1 }'); do wipefs -af "$part"; done
wipefs -af "$DEV"

MIB=1048576
if [ -n "$DATA" ]; then      # a quarter of the disk for the system, at least 24 GB, at most 64 GB
  root=$((HAVE_SIZE / 4))
  [ $root -ge $((24 * GB)) ] || root=$((24 * GB))
  [ $root -le $((64 * GB)) ] || root=$((64 * GB))
  sizes="size=$((root / MIB))MiB, type=0FC63DAF-8483-4772-8E79-3D69D8477DE4, name=bcc-system
type=E6D6D379-F507-44C2-A23C-238F2A3DF928, name=bcc-daten"
else
  sizes="type=0FC63DAF-8483-4772-8E79-3D69D8477DE4, name=bcc-system"
fi
sfdisk --wipe always --wipe-partitions always "$DEV" <<EOT
label: gpt
size=1MiB, type=21686148-6449-6E6F-744E-656564454649, name=bcc-bios
size=512MiB, type=C12A7328-F81F-11D2-BA4B-00A0C93EC93B, name=bcc-efi
$sizes
EOT
BIOS=1
[ ! -d /sys/firmware/efi ] || BIOS=''
# some old BIOSes only start a disk that has one partition marked as active; UEFI must not see that mark
[ -z "$BIOS" ] || parted -s "$DEV" disk_set pmbr_boot on || true
udevadm settle -t 20 || true

part() { case $DEV in *[0-9]) echo "${DEV}p$1" ;; *) echo "$DEV$1" ;; esac; }
last=$([ -n "$DATA" ] && echo 4 || echo 3)
for _ in $(seq 40); do [ -b "$(part "$last")" ] && break; sleep 0.25; done
[ -b "$(part "$last")" ] || fail "Die Platte nimmt die neue Einteilung nicht an. Wahrscheinlich ist sie defekt."
wipefs -af "$(part 1)" "$(part 2)" "$(part 3)" ${DATA:+"$(part 4)"}

mkfs.vfat -F 32 -n BCC-EFI "$(part 2)"
mkfs.ext4 -F -q -L bcc-system -m 1 "$(part 3)"
udevadm settle -t 20 || true

mkdir -p "$T"
mount -o noatime "$(part 3)" "$T"
mkdir -p "$T/boot/efi"
mount -o umask=0077 "$(part 2)" "$T/boot/efi"

# ---------------------------------------------------------------- 4. copy
STEP=4
from=24
for l in "${LAYERS[@]}"; do
  to=$([ "$l" = "${LAYERS[0]}" ] && echo 64 || echo 70)
  progress $from "Das System wird kopiert …"
  shown=$from
  unsquashfs -f -percentage -d "$T" "$MEDIUM/bcc/$l.squashfs" | while read -r p; do
    [[ $p =~ ^[0-9]+$ ]] || { echo "$p"; continue; }
    n=$((from + (to - from) * p / 100))
    if [ $n -gt "$shown" ]; then shown=$n; progress $n "Das System wird kopiert …"; fi
  done
  from=$to
done
[ -x "$T/usr/sbin/update-initramfs" ] && [ -d "$T/opt/bcc-setup" ] || fail "Das Kopieren ist nicht vollständig. Versuch es noch einmal."

# ---------------------------------------------------------------- 5. what makes it a system of its own
STEP=5
progress 71 "Das System wird eingerichtet …"
uuid() { blkid -p -s UUID -o value "$1"; }
ROOT_UUID=$(uuid "$(part 3)") EFI_UUID=$(uuid "$(part 2)")
[ -n "$ROOT_UUID" ] && [ -n "$EFI_UUID" ]
cat > "$T/etc/fstab" <<EOT
# disks are named by their own numbers, so cables and slots may change
UUID=$ROOT_UUID / ext4 defaults,noatime,errors=remount-ro 0 1
UUID=$EFI_UUID /boot/efi vfat umask=0077,nofail,x-systemd.device-timeout=10 0 2
EOT
: > "$T/etc/machine-id"
systemd-machine-id-setup --root="$T"
rm -f "$T"/etc/ssh/ssh_host_*
ssh-keygen -A -f "$T"
echo "# <target name> <source device> <key file> <options>" > "$T/etc/crypttab"

# the folder of the wizard goes along (choices, setup code), but never the password hash: that one is in /etc/shadow
install -d -m 700 -o root -g root "$T/var/lib/bcc-setup"
if [ -d "$STATE" ]; then cp -a --no-preserve=ownership "$STATE/." "$T/var/lib/bcc-setup/"; fi
rm -f "$T/var/lib/bcc-setup/syspw.hash"
chmod 700 "$T/var/lib/bcc-setup"

for d in dev proc sys; do mount --rbind --make-rslave "/$d" "$T/$d"; done
mkdir -p "$T/run/udev"; mount --bind --make-slave /run/udev "$T/run/udev"
printf '#!/bin/sh\nexit 101\n' > "$T/usr/sbin/policy-rc.d"; chmod 755 "$T/usr/sbin/policy-rc.d"     # nothing may start in here
in_new() { chroot "$T" /usr/bin/env -i HOME=/root TERM=dumb LC_ALL=C.UTF-8 DEBIAN_FRONTEND=noninteractive PATH="$PATH" "$@"; }

if ! in_new id bccsysusr >/dev/null 2>&1; then in_new useradd -m -s /bin/bash -G sudo -c "BCC-Server" bccsysusr; fi
if [ -n "$HASH" ]; then printf 'bccsysusr:%s\n' "$HASH" | in_new chpasswd -e; else in_new usermod -L bccsysusr; fi
in_new passwd -l root

progress 73 "Das System wird eingerichtet …"
conf=$T/etc/initramfs-tools/update-initramfs.conf      # not now: a fresh initramfs is made below
cp -p "$conf" "$conf.bcc"; sed -i 's/^update_initramfs=.*/update_initramfs=no/' "$conf"
in_new dpkg --purge live-boot live-boot-initramfs-tools squashfs-tools
mv "$conf.bcc" "$conf"
# services the setup switches on itself as soon as their settings are there
systemctl --root="$T" disable smbd.service nmbd.service usbguard.service usbguard-dbus.service || true
systemctl --root="$T" enable ssh.service docker.service fstrim.timer systemd-networkd.service systemd-resolved.service
systemctl --root="$T" enable bcc-setup.service bcc-setup-screen.service
# the WLAN chosen at the screen (bcc-wlan): it must be there again after the restart
for c in /etc/wpa_supplicant/wpa_supplicant-*.conf; do
  [ -f "$c" ] || continue
  install -m 600 "$c" "$T/etc/wpa_supplicant/"
  card=$(basename "$c" .conf)
  systemctl --root="$T" enable "wpa_supplicant@${card#wpa_supplicant-}.service"
done

# ---------------------------------------------------------------- 6. start
STEP=6
progress 76 "Der Start wird vorbereitet …"
for v in "$T"/lib/modules/*; do slowly 76 87 "Der Start wird vorbereitet …" in_new update-initramfs -c -k "$(basename "$v")"; done
progress 88 "Der Start wird vorbereitet …"
# The package of the way this computer starts keeps GRUB up to date later. The other way is installed once and does not need
# updates to work: it only reads /boot/grub/grub.cfg.
if [ -n "$BIOS" ]; then
  in_new debconf-set-selections <<EOT
grub-pc grub-pc/install_devices multiselect $DISK
grub-pc grub-pc/install_devices_empty boolean false
EOT
  in_new sh -c 'dpkg -i /usr/share/bcc-stick/grub-pc_*.deb'
else
  in_new debconf-set-selections <<EOT
grub-efi-amd64 grub2/force_efi_extra_removable boolean true
grub-efi-amd64 grub2/update_nvram boolean true
EOT
  in_new sh -c 'dpkg -i /usr/share/bcc-stick/grub-efi-amd64_*.deb'
fi
in_new grub-install --target=i386-pc --recheck "$DEV"
progress 91 "Der Start wird vorbereitet …"
efi=(grub-install --target=x86_64-efi --efi-directory=/boot/efi --bootloader-id=debian --force-extra-removable --recheck)
if [ -n "$BIOS" ]; then
  in_new "${efi[@]}" --no-nvram
elif ! in_new "${efi[@]}"; then     # firmware without room for another entry: the fallback EFI/BOOT/BOOTX64.EFI starts it as well
  echo "no entry in the firmware, only the fallback"
  in_new "${efi[@]}" --no-nvram
fi
in_new update-grub
[ -s "$T/boot/efi/EFI/BOOT/BOOTX64.EFI" ] && [ -s "$T/boot/grub/i386-pc/core.img" ] && grep -q "root=UUID=$ROOT_UUID" "$T/boot/grub/grub.cfg" \
  || fail "Der Start von der Platte ließ sich nicht einrichten. Versuch es noch einmal."

# ---------------------------------------------------------------- 7. finish
STEP=7
progress 95 "Letzte Handgriffe …"
rm -rf "$T/usr/share/bcc-stick" "$T/usr/sbin/policy-rc.d"
rm -f "$T"/var/lib/systemd/random-seed "$T"/etc/network/interfaces
in_new dpkg --audit
data=$([ -n "$DATA" ] && echo "$DISK-part4" || true)
python3 -I - "$T/var/lib/bcc-setup/to-disk.json" "$DISK" "$HAVE_SERIAL" "$HAVE_SIZE" "$([ -n "$BIOS" ] && echo bios || echo uefi)" "$ROOT_UUID" "$EFI_UUID" "$data" <<'PY'
import json, os, sys, time
path, disk, serial, size, boot, root, efi, data = sys.argv[1:]
with open(path, "w") as f:
    json.dump({"v": 1, "disk": disk, "serial": serial, "size": int(size), "boot": boot, "root_uuid": root, "efi_uuid": efi,
               "data": data or None, "time": int(time.time())}, f, indent=1)
os.chmod(path, 0o600)
PY
umount -R "$T/run/udev" "$T/sys" "$T/proc" "$T/dev"
progress 97 "Letzte Handgriffe …"
sync -f "$T"
echo "=== copied, the rest of this log is written by the installed system $(date '+%F %T') ==="
cp "$LOG" "$T/var/log/bcc-setup.log"; chmod 600 "$T/var/log/bcc-setup.log"
# last: from now on the boot menu of the stick starts this disk
printf 'BCC-Server, eingerichtet am %s\n' "$(date '+%d.%m.%Y %H:%M')" > "$T/boot/bcc-server"
sync -f "$T"
umount -R "$T"
blockdev --flushbufs "$DEV"
progress 100 "Das System ist auf der Platte."
