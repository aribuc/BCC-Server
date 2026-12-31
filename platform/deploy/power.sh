#!/bin/bash
# BCC power saving (idempotent, run as root by install.sh). Only safe settings:
#  - CPU energy profile "balance_power" (still turbo when needed, less eager)
#  - SATA link power "min_power" (backup SSD; wakes in milliseconds)
#  - Bluetooth radio off (not used)
# Not touched on purpose: PCIe ASPM (the Realtek LAN chip is known to drop the link with it),
# USB power saving of the NAS SSD and of the USB keyboard/audio adapter.
set -euo pipefail

install -m 755 /dev/stdin /usr/local/sbin/bcc-power <<'EOF'
#!/bin/sh
for f in /sys/devices/system/cpu/cpu*/cpufreq/energy_performance_preference; do
  [ -w "$f" ] && echo balance_power > "$f" 2>/dev/null || true
done
for f in /sys/class/scsi_host/host*/link_power_management_policy; do
  [ -w "$f" ] && echo min_power > "$f" 2>/dev/null || true
done
for r in /sys/class/rfkill/rfkill*; do
  [ "$(cat "$r/type" 2>/dev/null)" = bluetooth ] && echo 1 > "$r/soft" 2>/dev/null || true
done
exit 0
EOF

cat > /etc/systemd/system/bcc-power.service <<'EOF'
[Unit]
Description=BCC: power saving settings
After=multi-user.target
[Service]
Type=oneshot
RemainAfterExit=yes
ExecStart=/usr/local/sbin/bcc-power
[Install]
WantedBy=multi-user.target
EOF
systemctl daemon-reload
systemctl enable bcc-power >/dev/null 2>&1
systemctl restart bcc-power
echo "power settings applied"
