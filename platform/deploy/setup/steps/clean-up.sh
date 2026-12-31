#!/bin/bash
# The wizard goes away completely. Started by machine.py through systemd-run, because it also stops the wizard itself.
#   clean-up.sh <new|restore|change|none> <port> <state folder> <payload>
# Stays: /var/log/bcc-setup.log (root only, no secrets).
set -u
kind=$1 port=$2 state=$3 payload=$4
sleep 6                                        # the page and the screen show the last picture first
if command -v ufw >/dev/null; then
  while n=$(ufw status numbered | sed -n "s/^\[ *\([0-9]*\)\] $port\/tcp .*BCC setup.*/\1/p" | tail -n 1) && [ -n "$n" ]; do ufw --force delete "$n" || break; done
fi
systemctl disable bcc-setup.service bcc-setup-screen.service 2>/dev/null
systemctl stop bcc-setup.service bcc-setup-screen.service 2>/dev/null
rm -f /etc/systemd/system/bcc-setup.service /etc/systemd/system/bcc-setup-screen.service
rm -rf /etc/systemd/system/bcc-setup.service.d /etc/systemd/system/dnsmasq.service.d/bcc-setup.conf
[ "$(readlink /etc/systemd/system/getty@tty1.service)" != /dev/null ] || rm -f /etc/systemd/system/getty@tty1.service
systemctl unmask --runtime autovt@.service 2>/dev/null
systemctl daemon-reload
case $state in /var/lib/bcc-setup) rm -rf -- "$state" ;; esac
case $payload in /opt/bcc-setup) rm -rf -- "$payload" ;; esac      # only the copy of the stick, never somebody's own folder
rm -rf /run/bcc-setup /run/bcc-restore /run/bcc-restore.lock
if [ "$kind" = new ] || [ "$kind" = restore ]; then
  systemctl start --no-block getty@tty1.service
  dmesg --console-on 2>/dev/null
  # the first backup right away, not only next night
  mountpoint -q /srv/backup && systemctl start --no-block bcc-backup.service
fi
rm -f /run/bcc-setup-clean-up.sh
exit 0
