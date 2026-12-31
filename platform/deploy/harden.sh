#!/bin/bash
# BCC system hardening (idempotent, run as root by install.sh). Nothing here removes a function.
set -euo pipefail

echo "== kernel network/security settings =="
cat > /etc/sysctl.d/90-bcc-hardening.conf <<'EOF'
# no ICMP redirects / source routing, log impossible addresses, SYN flood protection
net.ipv4.conf.all.accept_redirects = 0
net.ipv4.conf.default.accept_redirects = 0
net.ipv6.conf.all.accept_redirects = 0
net.ipv6.conf.default.accept_redirects = 0
net.ipv4.conf.all.send_redirects = 0
net.ipv4.conf.default.send_redirects = 0
net.ipv4.conf.all.accept_source_route = 0
net.ipv6.conf.all.accept_source_route = 0
# loose reverse path filter (the server is in the home network by cable and Wi-Fi)
net.ipv4.conf.all.rp_filter = 2
net.ipv4.conf.default.rp_filter = 2
net.ipv4.conf.all.log_martians = 1
net.ipv4.tcp_syncookies = 1
net.ipv4.icmp_echo_ignore_broadcasts = 1
# hide kernel internals from normal users
kernel.kptr_restrict = 2
kernel.dmesg_restrict = 1
kernel.unprivileged_bpf_disabled = 1
net.core.bpf_jit_harden = 2
kernel.yama.ptrace_scope = 1
fs.protected_symlinks = 1
fs.protected_hardlinks = 1
fs.protected_fifos = 2
fs.protected_regular = 2
EOF
sysctl -q --system >/dev/null

echo "== console: no automatic login =="
# whoever sits at the server's keyboard must log in with the password (it was logging in bccsysusr by itself)
AL=/etc/systemd/system/getty@tty1.service.d/override.conf
if [ -f $AL ] && grep -q -- "--autologin" $AL; then
  rm -f $AL
  rmdir --ignore-fail-on-non-empty /etc/systemd/system/getty@tty1.service.d
  systemctl daemon-reload
  systemctl restart getty@tty1.service
  echo "automatic console login removed"
fi

echo "== SSH =="
cat > /etc/ssh/sshd_config.d/90-bcc-hardening.conf <<'EOF'
# only the admin user and the chat access (git only, its own keys), only with key; no tunnels through the server
AllowUsers bccsysusr bccgit
AllowTcpForwarding no
AllowAgentForwarding no
AllowStreamLocalForwarding no
X11Forwarding no
PermitTunnel no
LoginGraceTime 30
MaxSessions 4
ClientAliveInterval 300
ClientAliveCountMax 2
Match User bccgit
  PermitTTY no
  AuthenticationMethods publickey
EOF
sshd -t && systemctl reload ssh

echo "== network drive: no old NetBIOS port, no unused winbind =="
systemctl disable --now winbind >/dev/null 2>&1 || true
systemctl mask winbind >/dev/null 2>&1 || true

echo "== firewall for the Docker ports (Docker bypasses ufw) =="
sed "s|192.168.178.0/24|${BCC_LAN:-192.168.178.0/24}|" <<'EOF' | install -m 755 /dev/stdin /usr/local/sbin/bcc-docker-firewall
#!/bin/sh
# Website ports run in Docker containers; Docker's NAT skips ufw. Allow them only from the home network (FRITZ!Box VPN clients get home addresses).
set -e
iptables -N BCC-DOCKER 2>/dev/null || true
iptables -F BCC-DOCKER
iptables -A BCC-DOCKER -m conntrack --ctstate RELATED,ESTABLISHED -j RETURN
iptables -A BCC-DOCKER -s 192.168.178.0/24 -j RETURN
iptables -A BCC-DOCKER -s 172.16.0.0/12 -j RETURN
iptables -A BCC-DOCKER -s 127.0.0.0/8 -j RETURN
iptables -A BCC-DOCKER -m conntrack --ctstate NEW -j DROP
iptables -N DOCKER-USER 2>/dev/null || true
iptables -C DOCKER-USER -j BCC-DOCKER 2>/dev/null || iptables -A DOCKER-USER -j BCC-DOCKER
EOF
cat > /etc/systemd/system/bcc-docker-firewall.service <<'EOF'
[Unit]
Description=BCC: Docker ports only from the home network
After=docker.service
Requires=docker.service
PartOf=docker.service
[Service]
Type=oneshot
RemainAfterExit=yes
ExecStart=/usr/local/sbin/bcc-docker-firewall
[Install]
WantedBy=docker.service
EOF
systemctl daemon-reload
systemctl enable bcc-docker-firewall >/dev/null 2>&1
systemctl restart bcc-docker-firewall
echo "== containers: no privilege escalation inside =="
for svc in caddy vaultwarden; do
  f=/srv/stacks/$svc/docker-compose.yml
  [ -f "$f" ] || continue
  if ! grep -q "no-new-privileges" "$f"; then
    sed -i "s|^    container_name: $svc\$|&\n    security_opt:\n      - no-new-privileges:true|" "$f"
    (cd /srv/stacks/$svc && docker compose up -d >/dev/null 2>&1)
  fi
done
/usr/local/sbin/bcc-docker-firewall >/dev/null 2>&1 || true

echo "== security updates also for Docker itself =="
cat > /etc/apt/apt.conf.d/51bcc-unattended <<'EOF'
// BCC: besides Debian, also install updates of Docker (docker.com repository) automatically
Unattended-Upgrade::Origins-Pattern {
        "origin=Docker,label=Docker CE";
};
Unattended-Upgrade::Automatic-Reboot "false";
EOF
echo "hardening done"
