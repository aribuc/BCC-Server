#!/bin/bash
# Does everything really answer? And a friendly screen for later.
. "$(dirname "${BASH_SOURCE[0]}")/lib.sh"
network
CA=$CADDY/site/bcc-root-ca.crt
progress 5 "Checking everything once more …"
[ -s $CA ] || install -m 644 $CADDY/data/caddy/pki/authorities/local/root.crt $CA
answers() { curl -sf -o /dev/null --max-time 10 --cacert $CA "$1"; }
wait_for() {   # <what> <address>
  local i
  for i in $(seq 40); do answers "$2" && return 0; sleep 2; done
  fail "$1 does not answer yet. Wait a minute and try again."
}
wait_for "The start page" "https://$BCC_IP/"
progress 25 "Checking everything once more …"
wait_for "The page for photos and files" "https://$BCC_IP:8443/api/health"
wait_for "The administration" "https://$BCC_IP:8444/api/health"
progress 45 "Checking everything once more …"
if feature vaultwarden; then wait_for "The password manager" "https://$BCC_IP:8445/alive"; fi
if feature homeassistant; then
  up=; for i in $(seq 60); do answers "https://$BCC_IP:8446/manifest.json" && { up=1; break; }; sleep 3; done
  [ -n "$up" ] || info "Smart home takes a little longer the first time. Look again in a few minutes."
fi
progress 80 "Checking everything once more …"
systemctl reset-failed || true
/usr/local/sbin/bcc-healthcheck || true
[ ! -s /var/lib/bcc/health.state ] || echo "health: $(cat /var/lib/bcc/health.state)"
if [ "$SETUP_MODE" = stick ]; then
  # what the screen shows from now on, also if the address changes later
  printf '\n  \\e{bold}BCC-Server\\e{reset}\n\n  Start page:       https://\\4{%s}\n  Administration:   https://\\4{%s}:8444\n\n  There is nothing left to do here. You can unplug the screen and the keyboard.\n\n' "$BCC_IFACE" "$BCC_IFACE" > /etc/issue
fi
progress 100 "Everything is running."
