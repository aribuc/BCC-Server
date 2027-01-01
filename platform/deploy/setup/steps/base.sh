#!/bin/bash
# Address, accounts, folders, firewall, names in the home network: what deploy/install.sh expects to find.
. "$(dirname "${BASH_SOURCE[0]}")/lib.sh"
progress 5 "Der Server sieht sich im Heimnetz um …"
network
echo "network: $BCC_IP in $BCC_LAN, router $BCC_GW, card $BCC_IFACE"
for f in $SETUP_FEATURES; do feature_set "${f%=*}" "${f#*=}"; done

if [ "$SETUP_KIND" != change ]; then
  progress 20 "Konten und Ordner werden angelegt …"
  id bccsysusr >/dev/null 2>&1 || useradd -m -s /bin/bash -G sudo -c "BCC-Server" bccsysusr
  id nas >/dev/null 2>&1 || useradd --system --home-dir /var/lib/bcc --no-create-home --shell /usr/sbin/nologin nas
  install -d -m 755 /srv /srv/stacks /srv/www /etc/bcc
  install -d -o nas -g nas -m 2700 /var/lib/bcc
  install -d -m 755 /srv/nas

  # own Debian: only bccsysusr may sign in by SSH from now on (harden.sh). Whoever is setting this up keeps the way in with the same keys.
  if [ "$SETUP_MODE" = own ]; then
    me=$(cat "$STATE/started-by" 2>/dev/null || true)
    keys=$(getent passwd "${me:-root}" | cut -d: -f6)/.ssh/authorized_keys
    if [ -s "$keys" ] && [ ! -s /home/bccsysusr/.ssh/authorized_keys ]; then
      install -d -m 700 -o bccsysusr -g bccsysusr /home/bccsysusr/.ssh
      install -m 600 -o bccsysusr -g bccsysusr "$keys" /home/bccsysusr/.ssh/authorized_keys
    fi
    info "Per SSH kann sich ab jetzt nur noch der Benutzer bccsysusr anmelden. Sein Passwort steht auf dem Notfall-Zettel."
    # a laptop keeps running with the lid closed (the stick brings this file along)
    install -d /etc/systemd/logind.conf.d
    printf '[Login]\nHandleLidSwitch=ignore\nHandleLidSwitchExternalPower=ignore\nHandleLidSwitchDocked=ignore\n' > /etc/systemd/logind.conf.d/bcc.conf
    systemctl kill -s HUP systemd-logind || true
  else
    # a new server: SSH only with a key (Verwaltung > SSH-Zugang adds one). The password on the emergency sheet is for keyboard and screen.
    cat > /etc/ssh/sshd_config.d/80-bcc-keys.conf <<'E'
# BCC: no passwords over the network
PasswordAuthentication no
KbdInteractiveAuthentication no
PermitRootLogin no
E
  fi

  timedatectl set-timezone Europe/Berlin 2>/dev/null || ln -sfn /usr/share/zoneinfo/Europe/Berlin /etc/localtime
  if ! locale -a 2>/dev/null | grep -qix 'de_DE.utf8' && command -v locale-gen >/dev/null; then
    sed -i 's/^# *\(de_DE.UTF-8 UTF-8\)/\1/' /etc/locale.gen 2>/dev/null || true
    grep -qx 'de_DE.UTF-8 UTF-8' /etc/locale.gen 2>/dev/null || echo 'de_DE.UTF-8 UTF-8' >> /etc/locale.gen
    locale-gen || true
  fi
  printf 'APT::Periodic::Update-Package-Lists "1";\nAPT::Periodic::Unattended-Upgrade "1";\n' > /etc/apt/apt.conf.d/20auto-upgrades
  # a computer whose disks have no self-test must not count as broken
  printf '# BCC: keep running, also if no disk can be watched\nsmartd_opts="--quit=never"\n' > /etc/default/smartmontools
fi

progress 45 "Die Firewall wird eingeschaltet …"
ufw default deny incoming
ufw default allow outgoing
ufw allow from "$BCC_LAN" to any port 22 proto tcp comment 'SSH (LAN)'
ufw allow from "$BCC_LAN" to any port "$SETUP_PORT" proto tcp comment 'BCC setup (temporary)'
ufw --force enable

if [ "$SETUP_KIND" != change ]; then
  # names in the home network (*.bcc.home.arpa). bind-dynamic: also works if the router gives the address only after the start
  cat > /etc/dnsmasq.d/bcc.conf <<E
# BCC: home names, answered only in the home network
interface=$BCC_IFACE
bind-dynamic
domain-needed
bogus-priv
no-resolv
server=$BCC_GW
address=/bcc.home.arpa/$BCC_IP
E
  # small logs from the first container on (the same settings as in selfcare.sh)
  if [ ! -s /etc/docker/daemon.json ]; then
    install -d /etc/docker
    printf '{"log-driver": "json-file", "log-opts": {"max-size": "10m", "max-file": "3"}}\n' > /etc/docker/daemon.json
    systemctl is-active -q docker && systemctl restart docker || true
  fi
fi

progress 70 "Die Dienste werden gestartet …"
systemctl daemon-reload
systemctl enable --now ssh docker systemd-timesyncd smartmontools || true
systemctl enable fail2ban dnsmasq unattended-upgrades
systemctl restart dnsmasq || echo "dnsmasq does not start yet - install.sh tries again"
systemctl restart ssh
for i in $(seq 30); do docker info >/dev/null 2>&1 && break; sleep 1; done
docker info >/dev/null 2>&1 || fail "Der Dienst für die Programme (Docker) startet nicht. Versuch es noch einmal."
progress 100 "Die Grundlagen stehen."
