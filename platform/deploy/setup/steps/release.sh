#!/bin/bash
# "Back to the questions" after an error: puts away what an unfinished setup has already opened, so that the disks can be chosen again.
# Only before the setup was ever finished; nothing of a person is on this server yet. Erases no disk.
. "$(dirname "${BASH_SOURCE[0]}")/lib.sh"
[ "$SETUP_KIND" != change ] || exit 0
[ -e "$MADE" ] || [ -d "$STATE/restore" ] || exit 0
systemctl stop bcc-api bcc-inpaint.socket smbd bcc-backup.timer bcc-backup-copy.timer bcc-healthcheck.timer bcc-nas-heal.timer bcc-backup.service bcc-cleanup.service 2>/dev/null || true
for c in caddy vaultwarden homeassistant; do docker stop "$c" 2>/dev/null || true; done
for m in /srv/nas /srv/backup; do
  if mountpoint -q $m; then umount -R $m || { sleep 3; umount -R $m; } || fail "A disk is still in use. Restart the server and try again."; fi
  sed -i -E "\|[[:space:]]$m(/[^[:space:]]*)?[[:space:]]|d" /etc/fstab
done
[ ! -e /dev/mapper/nas ] || cryptsetup close nas
[ ! -b $RAID ] || mdadm --stop $RAID
[ ! -f /etc/mdadm/mdadm.conf ] || sed -i '\|^ARRAY /dev/md/bcc-nas |d' /etc/mdadm/mdadm.conf
[ ! -f /etc/crypttab ] || sed -i -E '/^nas[[:space:]]/d' /etc/crypttab
systemctl daemon-reload
rm -rf "$STATE/restore"
rm -f /var/lib/bcc/bcc.db*                      # accounts of the try before
if [ "$SETUP_KIND" = restore ]; then            # what had already come back: it is still in the backup, and must not mix with a new start
  for c in caddy vaultwarden homeassistant; do docker rm -f "$c" 2>/dev/null || true; done
  rm -rf /srv/stacks/caddy /srv/stacks/vaultwarden /srv/stacks/homeassistant /srv/git /root/vom-alten-server
  find /etc/bcc -mindepth 1 -maxdepth 1 ! -name net.conf ! -name features -exec rm -rf {} +
fi
