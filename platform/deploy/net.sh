# This server's place in the home network - found by itself, nothing to set on the router.
# Sourced by the setup wizard (setup/steps/lib.sh), install.sh and bcc-netcheck. Saved in /etc/bcc/net.conf:
#   BCC_IFACE=enp2s0  BCC_IP=192.168.178.89  BCC_LAN=192.168.178.0/24  BCC_GW=192.168.178.1
# The repo files are written for the first server (192.168.178.89 in 192.168.178.0/24); netsub turns them
# into this server's values while installing.
BCC_NET_FILE="${BCC_NET_FILE:-/etc/bcc/net.conf}"

# from the default route: interface, own address, home network, router
bcc_net_detect() {
  local cidr
  read -r BCC_GW BCC_IFACE < <(ip -4 route show default 2>/dev/null |
    awk '{g=""; d=""; for (i = 1; i < NF; i++) { if ($i == "via") g = $(i+1); if ($i == "dev") d = $(i+1) }; print g, d; exit}')
  [ -n "${BCC_IFACE:-}" ] || return 1
  cidr=$(ip -4 -o addr show dev "$BCC_IFACE" scope global 2>/dev/null | awk '{print $4; exit}')
  [ -n "$cidr" ] || return 1
  BCC_IP=${cidr%/*}
  BCC_LAN=$(python3 -c 'import ipaddress, sys; print(ipaddress.ip_interface(sys.argv[1]).network)' "$cidr")
}

bcc_ip_present() { ip -4 -o addr show scope global 2>/dev/null | awk '{print $4}' | grep -q "^$1/"; }

# saved values while the address is still ours, else detect again and save (the router gave a new one)
bcc_net_resolve() {
  if [ -s "$BCC_NET_FILE" ]; then
    . "$BCC_NET_FILE"
    bcc_ip_present "${BCC_IP:-x}" && return 0
  fi
  bcc_net_detect || return 1
  if [ ! -s "$BCC_NET_FILE" ] && [ "$BCC_IP" != 192.168.178.89 ] && bcc_ip_present 192.168.178.89; then
    # the first server: keep the address everything was built for, even if another port has the default route
    BCC_IP=192.168.178.89 BCC_LAN=192.168.178.0/24
    BCC_IFACE=$(ip -4 -o addr show scope global | awk '$4 ~ /^192\.168\.178\.89\// {print $2; exit}')
  fi
  bcc_net_save
}

bcc_net_save() {
  install -d -m 755 "$(dirname "$BCC_NET_FILE")"
  printf 'BCC_IFACE=%s\nBCC_IP=%s\nBCC_LAN=%s\nBCC_GW=%s\n' "$BCC_IFACE" "$BCC_IP" "$BCC_LAN" "$BCC_GW" > "$BCC_NET_FILE.new"
  chmod 644 "$BCC_NET_FILE.new" && mv "$BCC_NET_FILE.new" "$BCC_NET_FILE"
}

# repo values -> this server's values (stdin -> stdout)
netsub() {
  sed -e "s#192\.168\.178\.89#${BCC_IP}#g" -e "s#192\.168\.178\.0/24#${BCC_LAN}#g"
}

# install a file with this server's values: netinstall MODE SRC DEST
netinstall() {
  netsub < "$2" > "$3.new" && install -m "$1" -o root -g root "$3.new" "$3" && rm -f "$3.new"
}
