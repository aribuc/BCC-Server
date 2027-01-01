#!/bin/bash
# Sets up a BCC server on a Debian 13 that is already installed, or changes one that already runs (parts on/off, add a backup disk):
#   sudo bash deploy/setup.sh
# The terminal shows a QR code and an address, all questions are answered on the phone or PC. Nothing is erased without a clear yes there.
# The easier way to a new server is the installation stick (INSTALLATION.md); how the wizard works: deploy/setup/README.md
set -euo pipefail
SRC="$(cd "$(dirname "$(readlink -f "$0")")/.." && pwd)"
[ "$(id -u)" -eq 0 ] || { echo "Bitte so starten:  sudo bash $0"; exit 1; }
. /etc/os-release
[ "${ID:-}" = debian ] && [ "${VERSION_ID%%.*}" -ge 13 ] 2>/dev/null || { echo "Das geht nur mit Debian 13 (oder neuer)."; exit 1; }
[ "$(uname -m)" = x86_64 ] || { echo "Das geht nur auf einem PC mit 64 Bit (Intel oder AMD)."; exit 1; }
[ -d /run/systemd/system ] || { echo "Das geht nur auf einem richtigen Computer, nicht in einem Container."; exit 1; }

if ! command -v qrencode >/dev/null || ! command -v python3 >/dev/null || ! command -v lsblk >/dev/null; then
  echo "Einen Moment, der Assistent wird vorbereitet (das kann ein paar Minuten dauern) …"
  export DEBIAN_FRONTEND=noninteractive
  { apt-get -o DPkg::Lock::Timeout=600 -q update && apt-get -o DPkg::Lock::Timeout=600 -y -q install --no-install-recommends qrencode python3 util-linux mdadm; } >/dev/null \
    || { echo "The programs could not be downloaded. Does the computer have internet?"; exit 1; }
fi

install -d -m 700 /var/lib/bcc-setup
printf '%s\n' "${SUDO_USER:-root}" > /var/lib/bcc-setup/started-by      # keeps the way in by SSH for this person (steps/base.sh)
# as a service: closing the terminal does not stop it, and after a power cut it goes on by itself
sed "s#/opt/bcc-setup#$SRC#g" "$SRC/deploy/setup/bcc-setup.service" > /etc/systemd/system/bcc-setup.service
systemctl daemon-reload
systemctl enable bcc-setup.service >/dev/null 2>&1
systemctl restart bcc-setup.service
for _ in $(seq 20); do [ -s /run/bcc-setup/screen.json ] && break; sleep 0.5; done
echo "The assistant goes on running even if you close this window."
exec python3 -I "$SRC/deploy/setup/screen.py" --terminal
