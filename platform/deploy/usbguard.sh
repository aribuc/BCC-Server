#!/bin/bash
# BCC: block new USB devices (protection against "BadUSB" sticks that act as a keyboard and type commands).
# Devices connected when this was set up (NAS SSD, Bluetooth, USB audio/HID adapter, hubs) stay allowed -
# matched by their identity (vendor, product, serial), so the NAS SSD may also be plugged into another port.
# New devices are blocked and reported to the phone; they can be allowed in Verwaltung -> Sicherheit.
set -euo pipefail

dpkg -s usbguard >/dev/null 2>&1 || DEBIAN_FRONTEND=noninteractive apt-get -o DPkg::Lock::Timeout=600 -y -q install usbguard >/dev/null
RULES=/etc/usbguard/rules.conf
if [ ! -s "$RULES" ] || ! grep -q "BCC" "$RULES"; then
  # without "parent-hash": the rule follows the device itself, not the USB port it is plugged into
  { echo "# BCC: devices present at setup ($(date +%F)) - everything else is blocked"
    usbguard generate-policy -P | sed 's/ parent-hash "[^"]*"//'; } > "$RULES.new"
  install -m 600 "$RULES.new" "$RULES" && rm -f "$RULES.new"
fi
CONF=/etc/usbguard/usbguard-daemon.conf
sed -i -e 's/^ImplicitPolicyTarget=.*/ImplicitPolicyTarget=block/' \
       -e 's/^PresentDevicePolicy=.*/PresentDevicePolicy=apply-policy/' \
       -e 's/^InsertedDevicePolicy=.*/InsertedDevicePolicy=apply-policy/' \
       -e 's/^PresentControllerPolicy=.*/PresentControllerPolicy=keep/' "$CONF"
systemctl enable usbguard >/dev/null 2>&1
systemctl restart usbguard

# message to the phone when a device is blocked
install -m 755 /dev/stdin /usr/local/sbin/bcc-usb-watch <<'EOF'
#!/bin/sh
usbguard watch 2>/dev/null | while read -r line; do
  case "$line" in
    *event=Insert*target=block*|*target=block*event=Insert*)
      name=$(echo "$line" | sed -n 's/.*name "\([^"]*\)".*/\1/p')
      /usr/local/sbin/bcc-notify 4 "BCC: USB-Gerät blockiert" "Ein unbekanntes USB-Gerät wurde eingesteckt und gesperrt: ${name:-ohne Namen}. Freigeben: Verwaltung → Sicherheit." >/dev/null 2>&1 || true ;;
  esac
done
EOF
cat > /etc/systemd/system/bcc-usb-watch.service <<'EOF'
[Unit]
Description=BCC: report blocked USB devices
After=usbguard.service
Requires=usbguard.service
[Service]
ExecStart=/usr/local/sbin/bcc-usb-watch
Restart=always
RestartSec=10
[Install]
WantedBy=multi-user.target
EOF
systemctl daemon-reload
systemctl enable bcc-usb-watch >/dev/null 2>&1
systemctl restart bcc-usb-watch
echo "usb protection active"
