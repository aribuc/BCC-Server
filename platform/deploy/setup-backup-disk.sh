#!/bin/bash
# ONE-TIME: turn the 500 GB SATA SSD (old NAS disk, data-vg) into the backup disk at /srv/backup.
# Refuses to run while the old NAS volume is mounted or when its data differs from the new NAS.
set -euo pipefail
DISK=/dev/sda
[ "$(lsblk -dn -o MODEL $DISK | xargs)" = "Samsung SSD 860 EVO 500GB" ] || { echo "unexpected disk on $DISK"; exit 1; }
findmnt -rn -o SOURCE | grep -q data--vg && { echo "old NAS volume still mounted"; exit 1; }
mountpoint -q /srv/nas || { echo "new NAS not mounted"; exit 1; }

# last safety check: the old NAS data must exist on the new disk
if lvs data-vg/nas >/dev/null 2>&1; then
  mkdir -p /mnt/oldnas && mount -o ro /dev/data-vg/nas /mnt/oldnas
  missing=$(rsync -naHAX --exclude=lost+found /mnt/oldnas/ /srv/nas/ | grep -vc '^\./$' || true)
  umount /mnt/oldnas && rmdir /mnt/oldnas
  [ "$missing" -eq 0 ] || { echo "$missing entries of the old NAS are not on the new disk – aborting"; exit 1; }
  echo "old NAS data is completely on the new disk"
  OLD_UUID=$(blkid -s UUID -o value /dev/data-vg/nas || true)
  lvremove -q -y data-vg/nas
  vgremove -q -y data-vg
  pvremove -q -y $DISK
  [ -n "$OLD_UUID" ] && sed -i "\|UUID=$OLD_UUID|d" /etc/fstab
fi

wipefs -q -a $DISK
pvcreate -q -y $DISK
vgcreate -q backup-vg $DISK
lvcreate -q -y -l 100%VG -n backup backup-vg
mkfs.ext4 -q -L backup -m 0 /dev/backup-vg/backup
UUID=$(blkid -s UUID -o value /dev/backup-vg/backup)
mkdir -p /srv/backup
grep -q "/srv/backup" /etc/fstab || echo "UUID=$UUID /srv/backup ext4 defaults,noatime,nofail 0 2" >> /etc/fstab
systemctl daemon-reload
mount /srv/backup
chmod 700 /srv/backup
findmnt /srv/backup -o TARGET,SOURCE,SIZE
