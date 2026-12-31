#!/bin/bash
# A small home network for the test machines: "router" with DHCP, names and internet (NAT). Needs root.
#   net.sh up | down        cards: tap0 … tap4 on the bridge bccbr0, 192.168.20.1/24. The card …c0:0X always gets 192.168.20.5X.
set -euo pipefail
case ${1:-} in
  up)
    ip link add bccbr0 type bridge; ip addr add 192.168.20.1/24 dev bccbr0; ip link set bccbr0 up
    for i in 0 1 2 3 4; do ip tuntap add "tap$i" mode tap user "${SUDO_USER:-root}"; ip link set "tap$i" master bccbr0 up; done
    sysctl -qw net.ipv4.ip_forward=1
    iptables -t nat -A POSTROUTING -s 192.168.20.0/24 ! -d 192.168.20.0/24 -j MASQUERADE
    iptables -I FORWARD -i bccbr0 -j ACCEPT; iptables -I FORWARD -o bccbr0 -j ACCEPT
    dnsmasq --conf-file=/dev/null --interface=bccbr0 --bind-interfaces --except-interface=lo --dhcp-range=192.168.20.100,192.168.20.150,1h \
      $(for i in 1 2 3 4 5; do echo "--dhcp-host=52:54:00:bc:c0:0$i,192.168.20.5$i"; done) --pid-file=/run/bcc-test-dnsmasq.pid --log-dhcp --log-facility=/tmp/bcc-test-dnsmasq.log ;;
  down)
    kill "$(cat /run/bcc-test-dnsmasq.pid)" || true
    for i in 0 1 2 3 4; do ip link del "tap$i" || true; done; ip link del bccbr0 || true ;;
  *) echo "net.sh up|down"; exit 2 ;;
esac
