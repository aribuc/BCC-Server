#!/bin/bash
# The disk for photos and files (/srv/nas, encrypted from the first byte) and the backup disk (/srv/backup).
# stdin: recovery key of an old data disk, only if one is kept and it is encrypted.
#
# EVERY command that erases gets its device from the_disk(): the disk the person confirmed, by name, serial number and size, checked
# again right before. Or it is the empty partition "bcc-daten" that to-disk.sh made on the system disk.
# The data disk ends up exactly like after deploy/bcc-encrypt-nas: LUKS2 "bcc-nas" on the device, /dev/mapper/nas, ext4 "nas",
# key file /etc/bcc/nas.key, recovery key /etc/bcc/nas-recovery - so the administration shows "encrypted".
# With a RAID the "device" is /dev/md/bcc-nas: the same data disk, only made of several disks.
. "$(dirname "${BASH_SOURCE[0]}")/lib.sh"
naskey=$(head -n 1 | tr -d '\r\n')
KEY=/etc/bcc/nas.key RECOVERY=/etc/bcc/nas-recovery MAP=nas MNT=/srv/nas
exec 0</dev/null

progress 2 "Looking at the disks …"
udevadm settle -t 20 || true
install -d -m 755 /etc/bcc "$MNT"
grep -qw aes /proc/cpuinfo || echo "note: this processor has no AES instructions - encryption works, but copying is slower"

# closes everything that was opened from <device>: volumes first, then volume groups. Mounted things were refused before.
close_all() {
  local vg name
  for vg in $(for p in $(lsblk -nrpo NAME,FSTYPE "$1" | awk '$2 == "LVM2_member" { print $1 }'); do pvs --noheadings -o vg_name "$p" 2>/dev/null || true; done | awk 'NF && !n[$1]++ { print $1 }'); do
    vgchange -an "$vg" || true
  done
  for name in $(lsblk -nrpo NAME,TYPE "$1" | awk '$2 != "disk" && $2 != "part" { print $1 }' | tac); do
    case $name in /dev/mapper/*) dmsetup remove --retry "$name" || true ;; esac
  done
  for name in $(lsblk -nrpo NAME "$1" | awk '/^\/dev\/md/' | tac); do mdadm --stop "$name" || true; done
  udevadm settle -t 10 || true
  [ -z "$(lsblk -nro MOUNTPOINTS "$1" | tr -d '[:space:]')" ] || fail "A disk is in use at the moment. Nothing was erased. Restart the server and try again."
}
erase() {   # <whole disk from the_disk()>
  local p
  close_all "$1"
  echo "erasing $1:"; lsblk -o NAME,SIZE,TYPE,FSTYPE,LABEL,PARTLABEL "$1"
  for p in $(lsblk -nrpo NAME,TYPE "$1" | awk '$2 == "part" { print $1 }'); do wipefs -af "$p"; done
  wipefs -af "$1"
  partprobe "$1" 2>/dev/null || blockdev --rereadpt "$1" || true
  udevadm settle -t 20 || true
}

new_keys() {
  ( umask 077
    head -c 64 /dev/urandom > "$KEY.new"
    [ -n "${1:-}" ] && printf '%s\n' "$1" > "$RECOVERY.new" ||
      python3 -I -c "import secrets,base64; k=base64.b32encode(secrets.token_bytes(25)).decode(); print('-'.join(k[i:i+5] for i in range(0,40,5)))" > "$RECOVERY.new" )
  chmod 400 "$KEY.new"; chmod 600 "$RECOVERY.new"
  mv "$KEY.new" "$KEY"; mv "$RECOVERY.new" "$RECOVERY"; sync
}
unlock_at_start() {   # <source for crypttab> [<options>]
  put_line /etc/crypttab 1 "$MAP" "$MAP $1 $KEY ${2:-luks,discard,nofail}"
  chmod 600 /etc/crypttab
  put_line /etc/fstab 2 "$MNT" "/dev/mapper/$MAP $MNT ext4 defaults,noatime,nofail 0 2"
  systemctl daemon-reload
}
tell_administration() {
  python3 -I -c 'import json, os, time
t = int(time.time()); p = "/var/lib/bcc/encrypt-nas.json"; f = open(p + ".new", "w")
json.dump({"status": "done", "step": "The NAS disk has been encrypted since the setup (LUKS2, AES-256).", "percent": 100, "started": t, "updated": t}, f, ensure_ascii=False); f.flush(); os.fsync(f.fileno()); f.close()   # a power cut must not leave it empty
os.chmod(p + ".new", 0o644); os.replace(p + ".new", p)'
}

make_encrypted() {   # <device or file> - it is empty or was erased above
  local dev=$1
  new_keys
  slowly 20 45 12 "Encrypting your disk …" cryptsetup luksFormat --type luks2 --batch-mode --cipher aes-xts-plain64 --key-size 512 \
    --pbkdf argon2id --label bcc-nas --key-file "$KEY" "$dev"
  tr -d '\n' < "$RECOVERY" | cryptsetup luksAddKey --batch-mode --key-file "$KEY" "$dev" -
  cryptsetup open --key-file "$KEY" --allow-discards "$dev" "$MAP"
  slowly 45 60 10 "Preparing the disk …" mkfs.ext4 -q -F -L nas -m 0 "/dev/mapper/$MAP"
}
mount_nas() {
  mountpoint -q "$MNT" || mount "$MNT"
  [ "$(findmnt -no SOURCE "$MNT" | head -n 1)" = "${1:-/dev/mapper/$MAP}" ] || fail "The disk for your files could not be opened. Please try again."
  chown nas:nas "$MNT"; chmod 2770 "$MNT"
}

# ---------------------------------------------------------------- several disks together (RAID)
# the disk number <n> that was chosen for it, erased: its device in DEV
raid_disk() {
  local id=SETUP_RAID$1_DISK serial=SETUP_RAID$1_SERIAL size=SETUP_RAID$1_SIZE
  the_disk "${!id}" "${!serial}" "${!size}"
  made "raid$1" "${!id}" "${!serial}" "${!size}" new
  erase "$DEV"
  the_disk "${!id}" "${!serial}" "${!size}"
}
# <device>, already erased: joins it with the other disks to $RAID. Two are a mirror, from three on any one of them may break.
raid_new() {
  local all=("$1") i
  OOPS="One of the disks for your files makes trouble. Check the cables and try again. If it fails again, a disk is probably broken."
  for i in $(seq "$SETUP_RAID"); do raid_disk "$i"; all+=("$DEV"); done
  # "any": belongs to whatever computer it is plugged into. --force: all disks count from the start, the first alignment runs in the background
  mdadm --create $RAID --run --force --level="$([ ${#all[@]} -gt 2 ] && echo 5 || echo 1)" --raid-devices=${#all[@]} \
    --metadata=1.2 --homehost=any --name=bcc-nas --bitmap=internal "${all[@]}"
  udevadm settle -t 20 || true
  raid_note
}
raid_note() {   # the system starts it by its number, under the same name every time
  install -d /etc/mdadm
  put_line /etc/mdadm/mdadm.conf 2 $RAID "ARRAY $RAID UUID=$(mdadm --detail --export $RAID | sed -n 's/^MD_UUID=//p')"
}
# a server that already runs: a new disk takes the place of a broken one
raid_repair() {
  local md need
  md=$(basename "$(readlink -f $RAID)")
  [ -d "/sys/class/block/$md/md" ] || fail "This server has no RAID that a disk could be added to. Nothing was erased."
  [ "$(cat "/sys/class/block/$md/md/degraded")" != 0 ] || { echo "the RAID is complete"; return; }
  need=$(($(cat "/sys/class/block/$md/md/component_size") * 1024))
  [ "$SETUP_RAID1_SIZE" -gt "$need" ] || fail "The new disk is too small for the RAID. Nothing was erased."
  progress 20 "Adding the new disk to the RAID …"
  raid_disk 1
  mdadm --manage $RAID --remove failed || true; mdadm --manage $RAID --remove detached || true
  mdadm --manage $RAID --add "$DEV"
}

# ---------------------------------------------------------------- photos and files
data_new() {
  local dev
  if mountpoint -q "$MNT" && made data-ready; then echo "the data disk is ready"; return; fi
  if mountpoint -q "$MNT" && made data; then umount "$MNT"; fi              # the power went right after mounting
  ! mountpoint -q "$MNT" || fail "There is already a disk at /srv/nas that does not come from this setup. Nothing was erased."
  [ ! -e "/dev/mapper/$MAP" ] || cryptsetup close "$MAP"                 # a try that was interrupted, nothing is on it yet
  rm -rf "$STATE/restore"                                                # notes of a restore onto a disk that is about to be new
  if [ "$SETUP_DATA" = disk ]; then
    OOPS="The disk for your files makes trouble. Check its cable and try again. If it fails again, the disk is probably broken."
    the_disk "$SETUP_DATA_DISK" "$SETUP_DATA_SERIAL" "$SETUP_DATA_SIZE"; dev=$DEV
    progress 10 "Preparing the disk …"
    made data "$SETUP_DATA_DISK" "$SETUP_DATA_SERIAL" "$SETUP_DATA_SIZE" new                    # noted first: after a power cut this disk is known as ours
    erase "$dev"
    the_disk "$SETUP_DATA_DISK" "$SETUP_DATA_SERIAL" "$SETUP_DATA_SIZE"; dev=$DEV
    if [ "$SETUP_RAID" != 0 ]; then raid_new "$dev"; dev=$RAID; fi
    make_encrypted "$dev"
    unlock_at_start "UUID=$(cryptsetup luksUUID "$dev")"
  elif [ "$SETUP_MODE" = stick ]; then
    dev=$(python3 -I -c 'import json, sys; print(json.load(open(sys.argv[1]))["data"] or "")' "$STATE/to-disk.json")
    [ -n "$dev" ] && [ -b "$dev" ] || fail "The space for your files on the system disk is missing. Please set the server up from the stick once more."
    dev=$(readlink -f "$dev")
    [ "$(lsblk -dnro PARTLABEL "$dev")" = bcc-daten ] && [ "$(lsblk -dnro PKNAME "$dev")" = "$(lsblk -dnro PKNAME "$(findmnt -no SOURCE /)")" ] \
      || fail "The space for your files is not where it should be. Nothing was erased."
    made data "$SETUP_DATA_DISK" "$SETUP_DATA_SERIAL" "$SETUP_DATA_SIZE" new
    close_all "$dev"; wipefs -af "$dev"
    if [ "$SETUP_RAID" != 0 ]; then raid_new "$dev"; dev=$RAID; fi
    make_encrypted "$dev"
    unlock_at_start "UUID=$(cryptsetup luksUUID "$dev")"
  else
    # own Debian with one disk: an encrypted file takes the free space, except what the system needs itself
    local file=/srv/nas.luks free size
    rm -f "$file"
    free=$(df -B1 --output=avail /srv | tail -n 1); size=$((free - 20000000000 > free * 85 / 100 ? free * 85 / 100 : free - 20000000000))
    [ $size -ge 10000000000 ] || fail "There is too little space for your files on the system disk: at least 30 GB must be free."
    made data "$SETUP_DATA_DISK" "$SETUP_DATA_SERIAL" "$SETUP_DATA_SIZE" new
    ( umask 077; fallocate -l $((size / 1048576 * 1048576)) "$file" )
    make_encrypted "$file"
    unlock_at_start "$file" luks,nofail
  fi
  mount_nas
  made data-ready "$SETUP_DATA_DISK" "$SETUP_DATA_SERIAL" "$SETUP_DATA_SIZE" new
  tell_administration
}

# files of an earlier server stay. Nothing on the disk is erased; what belonged to the old accounts goes into a folder of its own.
data_keep() {
  local dev luks vg slot
  if ! mountpoint -q "$MNT" || ! made data-ready; then
    if mountpoint -q "$MNT" && made data; then umount "$MNT"; fi
    OOPS="The old disk cannot be opened. Check its cable and try again. Nothing was erased."
    the_disk "$SETUP_DATA_DISK" "$SETUP_DATA_SERIAL" "$SETUP_DATA_SIZE"; dev=$DEV
    progress 10 "Opening the old disk with your files …"
    made data "$SETUP_DATA_DISK" "$SETUP_DATA_SERIAL" "$SETUP_DATA_SIZE" kept
    raid_open "$dev"; [ ! -b $RAID ] || raid_note
    luks=$(luks_on "$dev") vg=$(vg_on "$dev" nas-vg)
    if [ -n "$luks" ]; then
      [ -n "$naskey" ] || fail "The key of this disk is missing."
      printf '%s' "$naskey" | cryptsetup open --test-passphrase --key-file - "$luks" || fail "The key does not fit this disk. Nothing was changed."
      new_keys "$naskey"
      printf '%s' "$naskey" | cryptsetup luksAddKey --batch-mode --pbkdf argon2id --key-file - "$luks" "$KEY"
      [ -e "/dev/mapper/$MAP" ] || cryptsetup open --key-file "$KEY" --allow-discards "$luks" "$MAP"
      # the key file of the old server no longer opens this disk: only the new one and the recovery key do
      for slot in $(cryptsetup luksDump --dump-json-metadata "$luks" | python3 -I -c 'import json, sys; print(*json.load(sys.stdin)["keyslots"])'); do
        cryptsetup open --test-passphrase --key-slot "$slot" --key-file "$KEY" "$luks" 2>/dev/null && continue
        printf '%s' "$naskey" | cryptsetup open --test-passphrase --key-slot "$slot" --key-file - "$luks" 2>/dev/null && continue
        cryptsetup luksKillSlot --batch-mode --key-file "$KEY" "$luks" "$slot" || true
      done
      dev=/dev/mapper/$MAP
    elif [ -n "$vg" ]; then
      vgchange -ay "$vg"; udevadm settle -t 10 || true
      dev=/dev/$vg/$(lvs --noheadings -o lv_name "$vg" | xargs -n1 | head -n 1)
      info "The old disk is not encrypted. You can do that later in the administration under “Settings”."
    else
      fail "There are no files of a BCC server on this disk that could be kept."
    fi
    fsck -p "$dev" || [ $? -le 2 ] || fail "The old disk has errors that cannot be repaired automatically. Nothing was erased. Please use another disk."
    if [ -n "$luks" ]; then unlock_at_start "UUID=$(cryptsetup luksUUID "$luks")"; tell_administration
    else put_line /etc/fstab 2 "$MNT" "$dev $MNT ext4 defaults,noatime,nofail 0 2"; systemctl daemon-reload; fi
    mountpoint -q "$MNT" || mount "$MNT"
    mountpoint -q "$MNT" || fail "The old disk could not be opened. Nothing was erased."
    made data-ready "$SETUP_DATA_DISK" "$SETUP_DATA_SERIAL" "$SETUP_DATA_SIZE" kept
  fi
  local old=$MNT/.vom-alten-server d
  for d in "$MNT"/* "$MNT"/.server "$MNT"/.nach-dem-backup; do
    [ -e "$d" ] || continue
    case $d in "$MNT/familie"|"$MNT/lost+found") continue ;; esac
    install -d -m 700 -o root -g root "$old"
    if [ -e "$old/${d##*/}" ]; then mv "$d" "$old/${d##*/}.$(date +%s)"; else mv "$d" "$old/"; fi
  done
  slowly 45 58 20 "Putting the family folder in its place …" bash -c '[ ! -d "$1/familie" ] || chown -Rh nas:nas "$1/familie"' _ "$MNT"      # the numbers of the old server
  chown nas:nas "$MNT"; chmod 2770 "$MNT"
}

if [ "$SETUP_KIND" != change ] && [ -n "$SETUP_DATA" ]; then
  if [ "$SETUP_DATA_KEEP" != 1 ]; then data_new
  elif [ "$SETUP_KIND" = new ]; then data_keep
  else                                       # the restore opens it, but does not know about RAID
    the_disk "$SETUP_DATA_DISK" "$SETUP_DATA_SERIAL" "$SETUP_DATA_SIZE"
    raid_open "$DEV"; [ ! -b $RAID ] || raid_note
  fi
fi
if [ "$SETUP_KIND" = change ] && [ "$SETUP_RAID" != 0 ]; then raid_repair; fi

# ---------------------------------------------------------------- backup
if [ -n "$SETUP_BACKUP_DISK" ] && [ "$SETUP_BACKUP_KEEP" != 1 ]; then
  if mountpoint -q /srv/backup && made backup-ready; then
    echo "the backup disk is ready"
  else
    if mountpoint -q /srv/backup && made backup; then umount /srv/backup; fi
    ! mountpoint -q /srv/backup || fail "There is already a backup disk in use. Nothing was erased."
    OOPS="The backup disk makes trouble. Check its cable and try again. If it fails again, the disk is probably broken."
    progress 65 "Preparing the backup disk …"
    the_disk "$SETUP_BACKUP_DISK" "$SETUP_BACKUP_SERIAL" "$SETUP_BACKUP_SIZE"; dev=$DEV
    made backup "$SETUP_BACKUP_DISK" "$SETUP_BACKUP_SERIAL" "$SETUP_BACKUP_SIZE" new
    erase "$dev"
    the_disk "$SETUP_BACKUP_DISK" "$SETUP_BACKUP_SERIAL" "$SETUP_BACKUP_SIZE"; dev=$DEV
    vg=backup-vg; ! vgs "$vg" >/dev/null 2>&1 || vg=backup-vg-$(date +%s)     # another old backup disk is plugged in as well
    pvcreate -q -y -ff "$dev"
    vgcreate -q "$vg" "$dev"
    lvcreate -q -y -W y -l 100%FREE -n backup "$vg"
    slowly 75 92 10 "Preparing the backup disk …" mkfs.ext4 -q -F -L backup -m 0 "/dev/$vg/backup"
    install -d -m 700 /srv/backup
    put_line /etc/fstab 2 /srv/backup "UUID=$(blkid -p -s UUID -o value "/dev/$vg/backup") /srv/backup ext4 defaults,noatime,nofail 0 2"
    systemctl daemon-reload
    mountpoint -q /srv/backup || mount /srv/backup
    mountpoint -q /srv/backup || fail "The backup disk could not be opened. Please try again."
    chmod 700 /srv/backup
    made backup-ready "$SETUP_BACKUP_DISK" "$SETUP_BACKUP_SERIAL" "$SETUP_BACKUP_SIZE" new
  fi
fi
# a disk on a USB cable that came later must also be allowed after the next start (usbguard.sh knows only what was there before)
if [ "$SETUP_KIND" = change ] && systemctl is-active -q usbguard; then
  { usbguard list-devices | grep -E 'with-interface (08:|\{ (08:[0-9a-f:]+ )+\})' || true; } | cut -d: -f1 | while read -r n; do usbguard allow-device -p "$n" || true; done
fi
progress 100 "The disks are ready."
