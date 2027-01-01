#!/bin/bash
# Run forever without anyone: NAS self-repair, reboot after updates, TRIM, watchdog, bounded logs.
# Called by install.sh (every server release); safe to run again.
set -uo pipefail
SRC=${SRC:-/opt/bcc}

echo "== NAS self-repair (USB SSD drop-outs) =="
install -m 750 -o root -g root "$SRC/deploy/bcc-nas-heal" /usr/local/sbin/bcc-nas-heal
cat > /etc/systemd/system/bcc-nas-heal.service <<'U'
[Unit]
Description=BCC: bring the NAS disk back when the USB SSD dropped out
[Service]
Type=oneshot
ExecStart=/usr/local/sbin/bcc-nas-heal
TimeoutStartSec=5min
U
cat > /etc/systemd/system/bcc-raid.service <<'U'
[Unit]
Description=BCC: start the disks for the files although one of them is missing
[Service]
Type=oneshot
ExecStart=/usr/local/sbin/bcc-nas-heal raid
U
cat > /etc/systemd/system/bcc-raid.timer <<'U'
[Unit]
Description=BCC: look after the RAID 30 seconds after the start
[Timer]
OnBootSec=30s
AccuracySec=1s
[Install]
WantedBy=timers.target
U
cat > /etc/systemd/system/bcc-nas-heal.timer <<'U'
[Unit]
Description=BCC: check the NAS disk every 2 minutes
[Timer]
OnBootSec=3min
OnUnitInactiveSec=2min
AccuracySec=15s
[Install]
WantedBy=timers.target
U

echo "== reboot at night when updates need it =="
install -m 750 -o root -g root "$SRC/deploy/bcc-autoreboot" /usr/local/sbin/bcc-autoreboot
cat > /etc/systemd/system/bcc-autoreboot.service <<'U'
[Unit]
Description=BCC: restart for updates (only when needed and nothing runs)
[Service]
Type=oneshot
ExecStart=/usr/local/sbin/bcc-autoreboot
U
cat > /etc/systemd/system/bcc-autoreboot.timer <<'U'
[Unit]
Description=BCC: restart for updates at 04:45 when needed
[Timer]
OnCalendar=*-*-* 04:45
[Install]
WantedBy=timers.target
U
cat > /etc/systemd/system/bcc-autoreboot-after.service <<'U'
[Unit]
Description=BCC: report after a restart for updates
[Service]
Type=oneshot
ExecStart=/usr/local/sbin/bcc-autoreboot --after
U
cat > /etc/systemd/system/bcc-autoreboot-after.timer <<'U'
[Unit]
Description=BCC: report 5 minutes after boot (only after a restart for updates)
[Timer]
OnBootSec=5min
[Install]
WantedBy=timers.target
U
echo "== weekly tidy-up of all disks =="
install -m 750 -o root -g root "$SRC/deploy/bcc-cleanup" /usr/local/sbin/bcc-cleanup
cat > /etc/systemd/system/bcc-cleanup.service <<'U'
[Unit]
Description=BCC: tidy up all disks (caches, old logs, temp files, Docker leftovers) and TRIM the SSDs
[Service]
Type=oneshot
Nice=15
IOSchedulingClass=idle
ExecStart=/usr/local/sbin/bcc-cleanup
TimeoutStartSec=2h
U
cat > /etc/systemd/system/bcc-cleanup.timer <<'U'
[Unit]
Description=BCC: weekly disk tidy-up, Sunday 05:15
[Timer]
OnCalendar=Sun *-*-* 05:15
Persistent=true
[Install]
WantedBy=timers.target
U
systemctl daemon-reload
systemctl disable bcc-autoreboot-after.service >/dev/null 2>&1 || true
systemctl enable --now bcc-nas-heal.timer bcc-raid.timer bcc-autoreboot.timer bcc-cleanup.timer >/dev/null 2>&1
systemctl start --no-block bcc-cleanup.service 2>/dev/null || true   # free space right after an update, not only on Sunday
systemctl enable bcc-autoreboot-after.timer >/dev/null 2>&1

echo "== SSD care: TRIM every week =="
# USB bridges hide TRIM by default (provisioning_mode=full). Turn it on only when the bridge itself reports
# unmap support (SCSI Block Limits VPD page: maximum unmap LBA count > 0).
RULES=/etc/udev/rules.d/61-bcc-usb-trim.rules
: > "$RULES.new"
for dev in $(lsblk -dn -o NAME,TRAN | awk '$2=="usb"{print $1}'); do
  vpd=/sys/block/$dev/device/vpd_pgb0
  pm=$(ls /sys/block/$dev/device/scsi_disk/*/provisioning_mode 2>/dev/null | head -n 1)
  [ -r "$vpd" ] && [ -n "$pm" ] || continue
  max=$(od -An -tu1 -j20 -N4 "$vpd" | awk '{print $1*16777216 + $2*65536 + $3*256 + $4}')
  if [ "${max:-0}" -gt 0 ]; then
    vid=$(udevadm info -q property -n /dev/$dev | sed -n 's/^ID_VENDOR_ID=//p')
    pid=$(udevadm info -q property -n /dev/$dev | sed -n 's/^ID_MODEL_ID=//p')
    if [ -n "$vid" ] && [ -n "$pid" ]; then
      echo "ACTION==\"add|change\", SUBSYSTEM==\"scsi_disk\", ATTRS{idVendor}==\"$vid\", ATTRS{idProduct}==\"$pid\", ATTR{provisioning_mode}=\"unmap\"" >> "$RULES.new"
      echo unmap > "$pm" 2>/dev/null && echo "TRIM on for /dev/$dev ($vid:$pid)"
    fi
  else
    echo "/dev/$dev: USB bridge reports no TRIM support - left as is"
  fi
done
if [ -s "$RULES.new" ]; then mv "$RULES.new" "$RULES"; else rm -f "$RULES.new" "$RULES"; fi
udevadm control --reload 2>/dev/null || true
systemctl enable --now fstrim.timer >/dev/null 2>&1
mountpoint -q /srv/nas && fstrim -v /srv/nas 2>&1 | sed 's/^/fstrim: /' || true

echo "== watchdog: a hung server restarts by itself =="
mkdir -p /etc/systemd/system.conf.d
if [ -e /dev/watchdog ] || [ -e /dev/watchdog0 ]; then
  printf '[Manager]\nRuntimeWatchdogSec=60s\nRebootWatchdogSec=5min\n' > /etc/systemd/system.conf.d/bcc-watchdog.conf
  systemctl daemon-reexec
  echo "hardware watchdog active"
else
  rm -f /etc/systemd/system.conf.d/bcc-watchdog.conf
  echo "no hardware watchdog - only kernel panic reboot"
fi
echo "kernel.panic = 10" > /etc/sysctl.d/61-bcc-panic.conf
sysctl -q -p /etc/sysctl.d/61-bcc-panic.conf

echo "== logs never fill the disk =="
mkdir -p /etc/systemd/journald.conf.d
printf '[Journal]\nSystemMaxUse=500M\nMaxRetentionSec=3month\n' > /etc/systemd/journald.conf.d/bcc.conf
systemctl restart systemd-journald
changed=$(python3 - <<'PY'
import json, os
p = "/etc/docker/daemon.json"
d = json.load(open(p)) if os.path.exists(p) and os.path.getsize(p) else {}
want = {"log-driver": "json-file", "log-opts": {"max-size": "10m", "max-file": "3"}}
if any(d.get(k) != v for k, v in want.items()):
    d.update(want)
    os.makedirs("/etc/docker", exist_ok=True)
    json.dump(d, open(p + ".new", "w"), indent=2)
    os.replace(p + ".new", p)
    print("yes")
PY
)
if [ "$changed" = yes ]; then
  systemctl restart docker
  # log limits only apply to new containers: recreate the stacks once
  for f in /srv/stacks/*/docker-compose.yml; do
    (cd "$(dirname "$f")" && docker compose up -d --force-recreate >/dev/null 2>&1) || echo "WARN: $(dirname "$f") not recreated"
  done
  echo "docker log limit active"
fi
echo "selfcare done"
