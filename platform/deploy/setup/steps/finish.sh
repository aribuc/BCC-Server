#!/bin/bash
# Does everything really answer? And a friendly screen for later.
. "$(dirname "${BASH_SOURCE[0]}")/lib.sh"
network
CA=$CADDY/site/bcc-root-ca.crt
progress 5 "Alles wird noch einmal geprüft …"
[ -s $CA ] || install -m 644 $CADDY/data/caddy/pki/authorities/local/root.crt $CA
answers() { curl -sf -o /dev/null --max-time 10 --cacert $CA "$1"; }
wait_for() {   # <what> <address>
  local i
  for i in $(seq 40); do answers "$2" && return 0; sleep 2; done
  fail "$1 antwortet noch nicht. Warte eine Minute und versuch es noch einmal."
}
wait_for "Die Startseite" "https://$BCC_IP/"
progress 25 "Alles wird noch einmal geprüft …"
wait_for "Die Seite für Fotos und Dateien" "https://$BCC_IP:8443/api/health"
wait_for "Die Verwaltung" "https://$BCC_IP:8444/api/health"
progress 45 "Alles wird noch einmal geprüft …"
if feature vaultwarden; then wait_for "Der Passwort-Manager" "https://$BCC_IP:8445/alive"; fi
if feature homeassistant; then
  up=; for i in $(seq 60); do answers "https://$BCC_IP:8446/manifest.json" && { up=1; break; }; sleep 3; done
  [ -n "$up" ] || info "Smart Home braucht beim ersten Mal etwas länger. Schau in ein paar Minuten noch einmal danach."
fi
progress 80 "Alles wird noch einmal geprüft …"
systemctl reset-failed || true
/usr/local/sbin/bcc-healthcheck || true
[ ! -s /var/lib/bcc/health.state ] || echo "health: $(cat /var/lib/bcc/health.state)"
if [ "$SETUP_MODE" = stick ]; then
  # what the screen shows from now on, also if the address changes later
  printf '\n  \\e{bold}BCC-Server\\e{reset}\n\n  Startseite:   https://\\4{%s}\n  Verwaltung:   https://\\4{%s}:8444\n\n  Hier ist nichts mehr zu tun. Bildschirm und Tastatur kannst du abziehen.\n\n' "$BCC_IFACE" "$BCC_IFACE" > /etc/issue
fi
progress 100 "Alles läuft."
