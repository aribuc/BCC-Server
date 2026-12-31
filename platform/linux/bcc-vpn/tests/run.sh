#!/usr/bin/env bash
# Tests for bcc-vpn with fake nmcli/ip/curl/ping/logger/flock. Run: bash linux/bcc-vpn/tests/run.sh
set -u
HERE=$(cd "$(dirname "$0")" && pwd)
SCRIPT="$HERE/../bcc-vpn"
PASS=0; FAIL=0

setup() {   # fresh fake world in $W
  W=$(mktemp -d); mkdir -p "$W/bin" "$W/state"
  for c in nmcli ip curl ping logger flock wg systemctl; do
    cat > "$W/bin/$c" <<EOF
#!/usr/bin/env bash
echo "$c \$*" >> "$W/calls"
W="$W"
$(case $c in
  nmcli) cat <<'N'
case "$*" in
  "-t -f NAME connection show --active") [ -f "$W/active" ] && echo "BCC-VPN"; echo "Heim-WLAN"; exit 0;;
  "-t -f NAME connection show") [ -f "$W/exists" ] && echo "BCC-VPN"; echo "Heim-WLAN"; exit 0;;
  "connection up BCC-VPN") touch "$W/active";;
  "connection down BCC-VPN") rm -f "$W/active";;
  "connection import type wireguard file "*) touch "$W/exists"; echo "Verbindung »bcc-vpn« (1111-2222) erfolgreich hinzugefügt."; cp "${@: -1}" "$W/imported";;
  "connection delete BCC-VPN") rm -f "$W/exists" "$W/active";;
  "-g connection.uuid connection show bcc-vpn") echo "0f1e2d3c-1111-2222-3333-444455556666";;
esac
exit 0
N
  ;;
  ip) cat <<'N'
case "$*" in
  "-4 route show default") cat "$W/routes" 2>/dev/null;;
  "neigh show "*) cat "$W/neigh" 2>/dev/null;;
esac
exit 0
N
  ;;
  curl) echo 'exit $(cat "$W/curl_rc" 2>/dev/null || echo 7)';;
  wg) echo 'cat "$W/handshake" 2>/dev/null; exit 0';;
  ping) echo 'exit $(cat "$W/ping_rc" 2>/dev/null || echo 0)';;
  *) echo 'exit 0';;
esac)
EOF
    chmod +x "$W/bin/$c"
  done
  export PATH="$W/bin:$PATH" BCC_VPN_STATE="$W/state" BCC_VPN_CA="$W/ca.crt" BCC_VPN_LOCK="$W/lock" BCC_VPN_SETTLE=0 BCC_VPN_TEST=1
}
check() {   # name, condition
  if eval "$2"; then PASS=$((PASS+1)); echo "ok   $1"; else FAIL=$((FAIL+1)); echo "FAIL $1"; sed 's/^/     /' "$W/calls" 2>/dev/null; fi
}
HOME_MAC="aa:bb:cc:dd:ee:01"
route_home() { echo "default via 192.168.178.1 dev wlan0 proto dhcp src 192.168.178.40 metric 600" > "$W/routes"; }
neigh() { echo "192.168.178.1 lladdr $1 REACHABLE" > "$W/neigh"; }

setup; touch "$W/exists" "$W/active"; route_home; neigh "$HOME_MAC"; echo "$HOME_MAC" > "$W/state/home-gateway"
bash "$SCRIPT" pruefen
check zu_hause_aus '[ ! -f "$W/active" ] && grep -q "connection down BCC-VPN" "$W/calls"'

setup; touch "$W/exists"; echo "default via 10.0.0.1 dev wlan0 metric 600" > "$W/routes"; echo "10.0.0.1 lladdr 11:22:33:44:55:66 STALE" > "$W/neigh"; echo "$HOME_MAC" > "$W/state/home-gateway"
bash "$SCRIPT" pruefen
check unterwegs_an '[ -f "$W/active" ]'

setup; touch "$W/exists"; route_home; neigh "$HOME_MAC"; echo 0 > "$W/curl_rc"
bash "$SCRIPT" pruefen
check lernt_router '[ "$(cat "$W/state/home-gateway" 2>/dev/null)" = "$HOME_MAC" ] && [ ! -f "$W/active" ]'

setup; touch "$W/exists"; route_home; neigh "$HOME_MAC"; echo 7 > "$W/curl_rc"
bash "$SCRIPT" pruefen
check fremdes_178_netz '[ ! -f "$W/state/home-gateway" ] && [ -f "$W/active" ]'

setup; touch "$W/exists" "$W/active"; : > "$W/routes"
bash "$SCRIPT" pruefen
check offline '[ -f "$W/active" ] && ! grep -q "connection up\|connection down" "$W/calls"'

setup; route_home; neigh "$HOME_MAC"
bash "$SCRIPT" pruefen
check ohne_einrichtung '! grep -q "connection up\|connection down\|^ip " "$W/calls"'

setup; touch "$W/exists" "$W/active"; echo "$HOME_MAC" > "$W/state/home-gateway"
printf 'default dev bcc-vpn proto static scope link metric 50\ndefault via 192.168.178.1 dev wlan0 proto dhcp metric 600\n' > "$W/routes"; neigh "$HOME_MAC"
bash "$SCRIPT" pruefen
check vpn_route_ignoriert '[ ! -f "$W/active" ]'

setup; touch "$W/exists"; route_home; : > "$W/neigh"; echo "$HOME_MAC" > "$W/state/home-gateway"
bash "$SCRIPT" pruefen
check mac_unbekannt_gilt_unterwegs '[ -f "$W/active" ] && grep -q "^ping .*-I wlan0" "$W/calls"'

setup; printf '[Interface]\nPrivateKey = x\n[Peer]\nEndpoint = a.myfritz.net:51820\n' > "$W/My Arch PC.conf"
bash "$SCRIPT" einrichten "$W/My Arch PC.conf" > "$W/out" 2>&1
check einrichten_importiert '[ -f "$W/exists" ] && grep -q "connection modify 0f1e2d3c-1111-2222-3333-444455556666 connection.id BCC-VPN connection.interface-name bcc-vpn connection.autoconnect no" "$W/calls" && grep -q "PrivateKey" "$W/imported" && grep -qi "löschen" "$W/out"'

setup; echo "kein profil" > "$W/x.conf"
bash "$SCRIPT" einrichten "$W/x.conf" > "$W/out" 2>&1; rc=$?
check einrichten_falsche_datei '[ $rc -ne 0 ] && [ ! -f "$W/exists" ]'

setup; touch "$W/exists" "$W/active"; echo "$HOME_MAC" > "$W/state/home-gateway"
bash "$SCRIPT" entfernen > /dev/null 2>&1
check entfernen '[ ! -f "$W/exists" ] && [ ! -f "$W/state/home-gateway" ]'


setup; touch "$W/exists"; echo "default dev ppp0 proto static scope link metric 700" > "$W/routes"; echo "$HOME_MAC" > "$W/state/home-gateway"
bash "$SCRIPT" pruefen
check route_ohne_router_gilt_unterwegs '[ -f "$W/active" ]'

setup; touch "$W/exists" "$W/active"; route_home; neigh "$HOME_MAC"; echo 7 > "$W/curl_rc"
bash "$SCRIPT" pruefen
check lernen_ohne_vpn_abbruch '! grep -q "connection down" "$W/calls" && grep -q "^curl .*--interface wlan0" "$W/calls"'

setup; touch "$W/exists" "$W/active"; route_home; neigh "$HOME_MAC"; echo 7 > "$W/curl_rc"; bash "$SCRIPT" pruefen; : > "$W/calls"
bash "$SCRIPT" pruefen
check lernen_nicht_bei_jedem_mal '! grep -q "^curl " "$W/calls"'

setup; touch "$W/exists" "$W/active"; echo "default via 10.0.0.1 dev wlan0 metric 600" > "$W/routes"; echo "10.0.0.1 lladdr 11:22:33:44:55:66 STALE" > "$W/neigh"; echo "$HOME_MAC" > "$W/state/home-gateway"
printf 'pubkey=\t%s\n' "$(( $(date +%s) - 600 ))" | tr '=' ' ' > "$W/handshake"; echo 0 > "$W/state/started"; echo 1 > "$W/ping_rc"
bash "$SCRIPT" pruefen
check handshake_alt_neustart 'grep -q "connection down BCC-VPN" "$W/calls" && [ -f "$W/active" ]'

setup; touch "$W/exists" "$W/active"; echo "default via 10.0.0.1 dev wlan0 metric 600" > "$W/routes"; echo "10.0.0.1 lladdr 11:22:33:44:55:66 STALE" > "$W/neigh"; echo "$HOME_MAC" > "$W/state/home-gateway"
printf 'pubkey\t%s\n' "$(( $(date +%s) - 20 ))" > "$W/handshake"; echo 0 > "$W/state/started"
bash "$SCRIPT" pruefen
check handshake_frisch_bleibt '! grep -q "connection down" "$W/calls"'

setup; touch "$W/exists"; route_home; neigh "$HOME_MAC"; echo "$HOME_MAC" > "$W/state/home-gateway"; touch "$W/active"
bash "$SCRIPT" pruefen

setup; touch "$W/exists"; echo "default via 10.0.0.1 dev wlan0 metric 600" > "$W/routes"; BCC_VPN_BIN="$SCRIPT" CONNECTION_ID=BCC-VPN bash "$HERE/../90-bcc-vpn" bcc-vpn up 2>/dev/null; sleep 2
check dispatcher_ignoriert_bcc_vpn '! grep -q "connection up\|connection down" "$W/calls" 2>/dev/null'

setup; touch "$W/exists"; echo "default via 10.0.0.1 dev wlan0 metric 600" > "$W/routes"; echo "10.0.0.1 lladdr 11:22:33:44:55:66 STALE" > "$W/neigh"
BCC_VPN_BIN="$SCRIPT" CONNECTION_ID=Hotel-WLAN bash "$HERE/../90-bcc-vpn" wlan0 up; for i in 1 2 3 4 5 6 7 8 9 10; do [ -f "$W/active" ] && break; sleep 0.5; done
check dispatcher_prueft_bei_netzwechsel '[ -f "$W/active" ]'

setup; out=$(cd "$HERE/.." && BCC_VPN_OUT="$W" bash pack.sh 1.0.0 2>&1); tar -tzf "$W/bcc-vpn-1.0.0.tar.gz" > "$W/list" 2>/dev/null
check pack_enthaelt_dateien '(for f in PKGBUILD bcc-vpn.install bcc-vpn 90-bcc-vpn bcc-vpn.service bcc-vpn.timer bcc-root-ca.crt; do grep -q "/$f$" "$W/list" || exit 1; done)'

echo "$PASS ok, $FAIL fehlgeschlagen"
[ "$FAIL" = 0 ]
