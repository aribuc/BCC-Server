#!/bin/bash
# Install / update the BCC platform. Run as root with the release in $1 (default /tmp/bcc-deploy):
#   server/  helper/bcc-priv  dist/{home,admin,nas}  deploy/{Caddyfile,bcc-api.service}
set -euo pipefail
trap 'echo "FAILED (code $?) in line $LINENO: $BASH_COMMAND"' ERR        # the command as it is written here, without values
SRC="${1:-/tmp/bcc-deploy}"
. "$SRC/deploy/features.sh"   # switchable parts (/etc/bcc/features, missing = on)
. "$SRC/deploy/net.sh"        # own address + home network, found by itself (/etc/bcc/net.conf)
bcc_net_resolve || { echo "No network found (no default route) - check the cable or the Wi-Fi"; exit 1; }
export BCC_IFACE BCC_IP BCC_LAN BCC_GW
# Starts the containers of a folder. What goes wrong stays readable in the log. After a power cut docker can take a port for used
# that is free ("port is already allocated"), until it starts again. The containers are made new then, their data lies outside of them.
# A power cut while compose replaces a container leaves it behind under another name. "up" then calls that fine, but nobody finds it.
named() {
  local name
  for name in $(sed -n 's/^ *container_name: *//p' "$1/docker-compose.yml"); do docker container inspect "$name" >/dev/null 2>&1 || return; done
}
up() {
  (cd "$1" && docker compose --progress quiet up -d) && named "$1" && return
  echo "containers of $1 did not start, making them again"
  (cd "$1" && docker compose --progress quiet down) || true
  systemctl restart docker
  (cd "$1" && docker compose --progress quiet up -d) || return    # "return": the line that called shows up as FAILED
}
echo "== network: $BCC_IP in $BCC_LAN (router $BCC_GW, $BCC_IFACE) =="
FIRST_RUN=false
[ -f /etc/systemd/system/bcc-api.service ] || FIRST_RUN=true

echo "== code =="
install -d -m 755 /opt/bcc
rm -rf /opt/bcc/server.new && cp -r "$SRC/server" /opt/bcc/server.new
rm -rf /opt/bcc/server.new/tests
find /opt/bcc/server.new -name __pycache__ -prune -exec rm -rf {} +
rm -rf /opt/bcc/server && mv /opt/bcc/server.new /opt/bcc/server
chown -R root:root /opt/bcc && chmod -R go-w /opt/bcc
netinstall 750 "$SRC/helper/bcc-priv" /usr/local/sbin/bcc-priv

echo "== permissions =="
cat > /etc/sudoers.d/bcc-api <<'EOF'
# bcc-api (user nas) may run exactly one root helper
nas ALL=(root) NOPASSWD: /usr/local/sbin/bcc-priv
EOF
chmod 440 /etc/sudoers.d/bcc-api
visudo -cq
install -d -o nas -g nas -m 2770 /srv/nas/trash
install -d -o nas -g nas -m 2700 /var/lib/bcc          # the database: every account of the family is in group nas, they must not read it
# previews: pictures (Pillow, HEIC/AVIF via libheif), still pictures of videos (ffmpeg), office files -> PDF (LibreOffice without screen)
# photo library: capture date, place, camera of photos and videos (exiftool)
# python3-onnxruntime + numpy: the eraser service bcc-inpaint (LaMa), Debian packages only
for pkg in python3-cryptography python3-onnxruntime python3-numpy; do
  dpkg -s $pkg >/dev/null 2>&1 || NEED="${NEED:-} $pkg"
done
[ -n "${NEED:-}" ] && DEBIAN_FRONTEND=noninteractive apt-get -o DPkg::Lock::Timeout=600 -y -q --no-install-recommends install $NEED >/dev/null
# Previews, photo index and office previews were made on the server before the end-to-end changeover (2026-11).
# Now the devices make them, so the tools for it are gone (less to update, less to attack).
OLD_PKGS=""
for pkg in libimage-exiftool-perl python3-pil libheif-examples libheif-plugin-libde265 libheif-plugin-dav1d ffmpeg libreoffice-writer-nogui libreoffice-calc-nogui libreoffice-impress-nogui; do
  dpkg -s $pkg >/dev/null 2>&1 && OLD_PKGS="$OLD_PKGS $pkg"
done
if [ -n "$OLD_PKGS" ]; then
  DEBIAN_FRONTEND=noninteractive apt-get -o DPkg::Lock::Timeout=600 -y -q purge $OLD_PKGS >/dev/null
  DEBIAN_FRONTEND=noninteractive apt-get -o DPkg::Lock::Timeout=600 -y -q autoremove --purge >/dev/null
  echo "removed:$OLD_PKGS"
fi
rm -rf /srv/cache/bcc-thumbs /var/lib/bcc/thumbs /var/lib/bcc/media.db /var/lib/bcc/media.db-wal /var/lib/bcc/media.db-shm

echo "== accounts =="
sudo -u nas python3 -I - <<'PY'
import sys
sys.path.insert(0, "/opt/bcc/server")
from bcc import db
c = db.conn()
users = [tuple(r) for r in c.execute("SELECT name, role, pw_hash IS NOT NULL FROM users")]
print("accounts:", ", ".join(f"{n} ({r}{'' if h else ', NO PIN'})" for n, r, h in users))
PY
chmod 600 /var/lib/bcc/bcc.db*

echo "== web =="
for app in home admin nas; do
  rm -rf "/srv/www/$app.new" && install -d -m 755 "/srv/www/$app.new"
  cp -r "$SRC/dist/$app/." "/srv/www/$app.new/"
  # the websites name the first server's address in links and texts -> this server's address
  [ "$BCC_IP" = 192.168.178.89 ] || { grep -rlF 192.168.178.89 "/srv/www/$app.new" || true; } | while read -r f; do
    netsub < "$f" > "$f.tmp" && mv "$f.tmp" "$f"; done
  rm -rf "/srv/www/$app" && mv "/srv/www/$app.new" "/srv/www/$app"
done
chmod -R a+rX /srv/www

echo "== old server VPN (WireGuard) removed - the FRITZ!Box VPN is used =="
# FRITZ!Box VPN clients get home network addresses (192.168.178.x), so the normal LAN rules cover them.
if [ -d /etc/wireguard ] || systemctl is-enabled -q wg-quick@wg0 2>/dev/null; then
  systemctl disable --now wg-quick@wg0 >/dev/null 2>&1 || true
  if [ -d /etc/wireguard ]; then
    install -d -m 700 /root/old-wireguard
    tar -C /etc -czf "/root/old-wireguard/wireguard-$(date +%F).tgz" wireguard && rm -rf /etc/wireguard
  fi
fi
ufw delete allow 443/udp >/dev/null 2>&1 || true
for port in 22 53 445; do ufw delete allow in on wg0 from 10.8.0.0/24 to any port $port >/dev/null 2>&1 || true; done
for spec in "port 22 proto tcp" "port 80,443 proto tcp" "port 445 proto tcp"; do
  ufw delete allow in on wg0 from 10.8.0.0/24 to any $spec >/dev/null 2>&1 || true
done
ufw route delete allow in on wg0 from 10.8.0.0/24 to 192.168.178.0/24 >/dev/null 2>&1 || true
rm -f /etc/sysctl.d/90-wireguard.conf        # Docker switches forwarding on by itself
[ -f /etc/dnsmasq.d/bcc.conf ] && grep -q '^interface=wg0' /etc/dnsmasq.d/bcc.conf && sed -i '/^interface=wg0$/d' /etc/dnsmasq.d/bcc.conf && systemctl restart dnsmasq
dpkg -s wireguard-tools >/dev/null 2>&1 && DEBIAN_FRONTEND=noninteractive apt-get -o DPkg::Lock::Timeout=600 -y -q purge wireguard wireguard-tools >/dev/null 2>&1 || true

echo "== VPN profiles for the BCC app (encrypted while waiting) =="
install -d -m 755 /etc/bcc
[ -s /etc/bcc/vpn-key ] || ( umask 027; head -c 48 /dev/urandom | base64 | tr -d '/+=\n' > /etc/bcc/vpn-key )
chown nas:root /etc/bcc/vpn-key && chmod 400 /etc/bcc/vpn-key

echo "== server messages (own service in bcc-api; ntfy removed) =="
[ -s /etc/bcc/alerts-key ] || ( umask 027; head -c 32 /dev/urandom | base64 | tr -dc 'A-Za-z0-9' > /etc/bcc/alerts-key )
chown nas:root /etc/bcc/alerts-key && chmod 400 /etc/bcc/alerts-key
install -m 755 "$SRC/deploy/bcc-notify" /usr/local/sbin/bcc-notify
install -m 755 "$SRC/deploy/bcc-remind" /usr/local/sbin/bcc-remind      # calendar reminders before the server switches itself off
if [ -d /srv/stacks/ntfy ]; then
  (cd /srv/stacks/ntfy && docker compose down >/dev/null 2>&1) || docker rm -f ntfy >/dev/null 2>&1 || true
  install -d -m 700 /root/old-ntfy
  tar -C /srv/stacks -czf "/root/old-ntfy/ntfy-$(date +%F).tgz" ntfy && rm -rf /srv/stacks/ntfy
  docker image rm binwiederhier/ntfy:latest >/dev/null 2>&1 || true
fi
rm -f /etc/bcc/ntfy-token

echo "== chat access: git only (user bccgit), releases through bcc-dev =="
# Chats push code and ask for releases - nothing else. Server/website releases wait for the admin's approval
# in the administration; app releases run tests + build in sealed containers.
id bccgit >/dev/null 2>&1 || useradd --system --home-dir /srv/git --no-create-home --shell /usr/bin/git-shell bccgit
id bccbuild >/dev/null 2>&1 || useradd --system --home-dir /nonexistent --no-create-home --shell /usr/sbin/nologin bccbuild
grep -qx /usr/bin/git-shell /etc/shells || echo /usr/bin/git-shell >> /etc/shells
install -d -m 755 -o root -g root /srv/git /srv/git/.ssh /srv/git/git-shell-commands
[ -f /srv/git/.ssh/authorized_keys ] || install -m 644 -o root -g root /dev/null /srv/git/.ssh/authorized_keys
chown root:root /srv/git/.ssh/authorized_keys && chmod 644 /srv/git/.ssh/authorized_keys
rm -f /srv/git/git-shell-commands/*
install -m 755 "$SRC"/deploy/git-shell-commands/* /srv/git/git-shell-commands/
if [ -d /srv/git/bcc-platform.git ]; then
  chown -R bccgit:bccgit /srv/git/bcc-platform.git
  install -m 755 -o bccgit -g bccgit "$SRC/deploy/git-post-receive" /srv/git/bcc-platform.git/hooks/post-receive
  runuser -u bccgit -- git --git-dir /srv/git/bcc-platform.git config receive.denyNonFastForwards true
  runuser -u bccgit -- git --git-dir /srv/git/bcc-platform.git config receive.denyDeletes true
  runuser -u bccgit -- git --git-dir /srv/git/bcc-platform.git symbolic-ref HEAD refs/heads/main   # "git clone" checks out main
fi
install -m 755 "$SRC/deploy/bcc-dev" /usr/local/sbin/bcc-dev
install -d -m 755 /usr/local/share/bcc
install -m 644 "$SRC"/deploy/build/*.Dockerfile /usr/local/share/bcc/
[ ! -f "$SRC/deploy/update-signers" ] || install -m 644 "$SRC/deploy/update-signers" /usr/local/share/bcc/update-signers
D=/var/lib/bcc-deploy
install -d -m 755 $D $D/work /srv/bcc-deploy-cache
# The build cache moved to /srv (2026-12-10): /var is small. The old copy is only a cache - Gradle/npm fill the new one again.
rm -rf "$D/cache"
# R8 mappings: only the last 3 BCC-App builds (bcc-dev keeps 3 from now on)
{ ls -1 $D/mappings 2>/dev/null || true; } | sort | head -n -3 | while read -r m; do rm -f "$D/mappings/$m"; done
install -d -m 750 -g nas $D/requests $D/logs
install -d -m 700 $D/uploads $D/keys $D/mappings
# Android signing key: only root and the signing container ever read it (moved from the old build user)
if [ ! -f $D/keys/android/release.jks ] && [ -f /home/bccsysusr/.bcc-android/release.jks ]; then
  install -d -m 700 $D/keys/android
  install -m 600 /home/bccsysusr/.bcc-android/release.jks /home/bccsysusr/.bcc-android/password $D/keys/android/
fi
printf 'bccgit ALL=(root) NOPASSWD: /usr/local/sbin/bcc-dev\nDefaults:bccgit !requiretty\n' > /etc/sudoers.d/40-bcc-dev.new
chmod 440 /etc/sudoers.d/40-bcc-dev.new
visudo -cqf /etc/sudoers.d/40-bcc-dev.new && mv /etc/sudoers.d/40-bcc-dev.new /etc/sudoers.d/40-bcc-dev || rm -f /etc/sudoers.d/40-bcc-dev.new
rm -f /etc/sudoers.d/50-bcc-app-publish          # replaced by "ssh bcc-git publish-app"
cat > /etc/systemd/system/bcc-deploy@.service <<'EOF'
[Unit]
Description=BCC release %i (bcc-dev)
After=docker.service
[Service]
Type=oneshot
ExecStart=/usr/local/sbin/bcc-dev run %i
TimeoutStartSec=3h
Nice=10
EOF
# signed updates from GitHub: only looks and tells, installing needs a yes in the administration
cat > /etc/systemd/system/bcc-update-check.service <<'EOF'
[Unit]
Description=BCC: is there a new version? (and go on with one that a power cut interrupted)
Wants=network-online.target
After=network-online.target docker.service
[Service]
Type=oneshot
ExecStart=/usr/local/sbin/bcc-dev update-check
[Install]
WantedBy=multi-user.target
EOF
cat > /etc/systemd/system/bcc-update-check.timer <<'EOF'
[Unit]
Description=BCC: look for a new version every night
[Timer]
OnCalendar=*-*-* 03:00
RandomizedDelaySec=2h
Persistent=true
[Install]
WantedBy=timers.target
EOF
systemctl daemon-reload
systemctl enable bcc-update-check.service >/dev/null 2>&1
systemctl enable --now bcc-update-check.timer >/dev/null 2>&1

echo "== publishing own apps (bcc-app-publish) =="
netinstall 755 "$SRC/deploy/bcc-app-publish" /usr/local/sbin/bcc-app-publish
install -d -m 755 /srv/stacks/caddy/site/updates /srv/stacks/caddy/site/updates/apps /srv/stacks/caddy/site/updates/browser /srv/stacks/caddy/site/apps
[ -s /srv/stacks/caddy/site/updates/apps.json ] || echo '{"apps": []}' > /srv/stacks/caddy/site/updates/apps.json
chmod 644 /srv/stacks/caddy/site/updates/apps.json
# the start page offers only the parts that are switched on
printf '{"features": [%s]}\n' "$(for f in $BCC_FEATURES; do ! feature "$f" || printf '"%s" ' "$f"; done | sed 's/ $//; s/ /, /g')" > /srv/stacks/caddy/site/updates/server.json
chmod 644 /srv/stacks/caddy/site/updates/server.json
bcc-app-publish --reindex || echo "WARN: list of programs not written again"
# AI models of the photo editor (322 MB, only what is missing): in the background, nobody waits for them. Without internet again later.
install -m 644 "$SRC/deploy/models.txt" /usr/local/share/bcc-models.txt
cat > /etc/systemd/system/bcc-models.service <<'EOF'
[Unit]
Description=BCC: load missing AI models of the photo editor
After=network-online.target
Wants=network-online.target
[Service]
Type=exec
ExecStart=/usr/local/sbin/bcc-app-publish --trusted --fetch-models /usr/local/share/bcc-models.txt
Restart=on-failure
RestartSec=30min
Nice=10
[Install]
WantedBy=multi-user.target
EOF
systemctl daemon-reload
systemctl enable bcc-models.service >/dev/null 2>&1
systemctl restart --no-block bcc-models.service

echo "== auto-restart of crashed services =="
for svc in dnsmasq fail2ban smartmontools; do
  install -d "/etc/systemd/system/$svc.service.d"
  cat > "/etc/systemd/system/$svc.service.d/bcc-restart.conf" <<'EOF'
# BCC: start again automatically if the service crashes (max. 5 times in 10 minutes)
[Unit]
StartLimitIntervalSec=600
StartLimitBurst=5
[Service]
Restart=on-failure
RestartSec=5
EOF
done

echo "== power sensor =="
cat > /etc/tmpfiles.d/bcc-rapl.conf <<'EOF'
# BCC: let bcc-api (group nas) read the CPU energy counter for the power display
z /sys/class/powercap/intel-rapl:0/energy_uj 0440 root nas -
EOF

echo "== service =="
install -m 644 "$SRC/deploy/bcc-api.service" /etc/systemd/system/bcc-api.service
systemctl daemon-reload
systemctl enable bcc-api >/dev/null 2>&1
# eraser of the photo editor: own service without network, started by its socket on the first job
install -m 644 "$SRC/deploy/bcc-inpaint.socket" "$SRC/deploy/bcc-inpaint.service" /etc/systemd/system/
systemctl daemon-reload
systemctl enable bcc-inpaint.socket >/dev/null 2>&1
# a changed socket unit is only applied by a restart (enable --now leaves an active socket alone)
systemctl stop bcc-inpaint.service
systemctl restart bcc-inpaint.socket
systemctl restart bcc-api
SUBNET=$(docker network inspect proxy -f '{{(index .IPAM.Config 0).Subnet}}')
ufw allow from "$SUBNET" to any port 8100 proto tcp comment 'bcc-api from caddy' >/dev/null
for i in $(seq 1 90); do curl -sf http://127.0.0.1:8100/api/health >/dev/null && break; sleep 1; done
curl -sf http://127.0.0.1:8100/api/health       # no "&&" behind it: that would hide the failure, and a broken update would count as installed
echo " api up"

echo "== caddy =="
CD=/srv/stacks/caddy
grep -q '"8443:8443/tcp"' $CD/docker-compose.yml || \
  sed -i 's|^      - "443:443/tcp".*|&\n      - "8443:8443/tcp"   # NAS by IP (Android app)\n      - "8444:8444/tcp"   # administration by IP (Android app)|' $CD/docker-compose.yml
install -m 644 "$SRC/deploy/download.html" $CD/site/download.html
[ -f "$SRC/dist/android/BCC.apk" ] && install -m 644 "$SRC/dist/android/BCC.apk" $CD/site/bcc.apk && echo "app published: $(du -h $CD/site/bcc.apk | cut -f1)"
# the old ntfy port is gone (server messages now come through the BCC app)
if grep -q '"8091:8091/tcp"' $CD/docker-compose.yml; then
  sed -i '/"8091:8091\/tcp"/d' $CD/docker-compose.yml
fi
grep -q '/srv/www:/srv/www' $CD/docker-compose.yml || sed -i 's#^      - ./site:/srv/site:ro$#      - ./site:/srv/site:ro\n      - /srv/www:/srv/www:ro#' $CD/docker-compose.yml
grep -q 'host.docker.internal' $CD/docker-compose.yml || \
  sed -i '/^    container_name: caddy$/a\    extra_hosts:\n      - "host.docker.internal:host-gateway"' $CD/docker-compose.yml
[ -f $CD/Caddyfile.pre-platform ] || cp $CD/Caddyfile $CD/Caddyfile.pre-platform
cp $CD/Caddyfile $CD/Caddyfile.last
up $CD
sleep 2
# write in place: the file is bind-mounted, replacing the inode would hide the change from the container
netsub < "$SRC/deploy/Caddyfile" > $CD/Caddyfile
if ! docker exec caddy caddy validate --config /etc/caddy/Caddyfile --adapter caddyfile >/tmp/caddy-validate.log 2>&1; then
  cat $CD/Caddyfile.last > $CD/Caddyfile
  tail -5 /tmp/caddy-validate.log
  echo "Caddyfile invalid – old config restored"; exit 1
fi
docker exec caddy caddy reload --config /etc/caddy/Caddyfile --adapter caddyfile 2>&1 | grep -i error || true
echo "caddy reloaded"
# the root certificate every device installs once (Caddy makes it at its very first start)
if [ ! -s $CD/site/bcc-root-ca.crt ]; then
  for i in $(seq 1 30); do [ -s $CD/data/caddy/pki/authorities/local/root.crt ] && break; sleep 1; done
  install -m 644 $CD/data/caddy/pki/authorities/local/root.crt $CD/site/bcc-root-ca.crt && echo "root certificate published"
fi

if $FIRST_RUN; then
  echo "== retire File Browser + old admin panel =="
  (cd /srv/stacks/filebrowser 2>/dev/null && docker compose down >/dev/null 2>&1) || true
  systemctl disable --now bcc-admin >/dev/null 2>&1 || true
  rm -f /etc/systemd/system/bcc-admin.service /usr/local/sbin/bcc-admin /usr/local/sbin/bcc-nas-user
  systemctl daemon-reload
  ufw delete allow from "$SUBNET" to any port 8095 proto tcp >/dev/null 2>&1 || true
  rm -f /etc/fail2ban/jail.d/bcc-admin.local /etc/fail2ban/filter.d/bcc-admin.conf /etc/fail2ban/filter.d/bcc-filebrowser.conf
fi

if feature samba; then
echo "== network drive: only the family folder (Samba) =="
dpkg -s samba >/dev/null 2>&1 || DEBIAN_FRONTEND=noninteractive apt-get -o DPkg::Lock::Timeout=600 -y -q install samba >/dev/null
groupadd -f --system nasdev
[ -f /etc/samba/bcc-devices.conf ] || install -m 644 /dev/null /etc/samba/bcc-devices.conf
netsub < "$SRC/deploy/smb.conf" > /etc/samba/smb.conf && chmod 644 /etc/samba/smb.conf
testparm -s >/dev/null 2>&1 || { echo "smb.conf invalid"; exit 1; }
# family devices: own share each (only their folder in Familie); moves older devices out of group nas
DEVICES=$(sudo -u nas python3 -I -c 'import sys; sys.path.insert(0, "/opt/bcc/server")
from bcc import db
print(" ".join(r[0] for r in db.conn().execute("SELECT name FROM users WHERE kind = '"'"'device'"'"'")))')
/usr/local/sbin/bcc-priv device-shares $DEVICES
echo "device shares: ${DEVICES:-none}"
systemctl disable --now nmbd >/dev/null 2>&1 || true
install -d /etc/systemd/system/smbd.service.d
printf '[Unit]\nStartLimitIntervalSec=600\nStartLimitBurst=5\n[Service]\nRestart=on-failure\nRestartSec=5\n' > /etc/systemd/system/smbd.service.d/bcc-restart.conf
systemctl daemon-reload
systemctl enable smbd >/dev/null 2>&1
systemctl reset-failed smbd >/dev/null 2>&1 || true
systemctl restart smbd
ufw allow from $BCC_LAN to any port 445 proto tcp comment 'SMB family (LAN)' >/dev/null
cat > /etc/fail2ban/filter.d/bcc-samba.conf <<'EOF'
[Definition]
failregex = Auth: \[[^]]*\] user \[[^]]*\]\\\[[^]]*\] at \[[^]]*\] with \[[^]]*\] status \[NT_STATUS_(WRONG_PASSWORD|NO_SUCH_USER|LOGON_FAILURE)\].* remote host \[ipv4:<HOST>:\d+\]
ignoreregex =
EOF
cat > /etc/fail2ban/jail.d/bcc-nas.local <<'EOF'
# network drive: 10 wrong PINs within 10 minutes -> device blocked for 15 minutes
[bcc-samba]
enabled  = true
filter   = bcc-samba
backend  = systemd
journalmatch = _SYSTEMD_UNIT=smbd.service
maxretry = 10
findtime = 10m
bantime  = 15m
EOF
else
echo "== network drive (Samba): switched off in /etc/bcc/features =="
# data in /srv/nas stays; switching it on again (sudo bash deploy/setup.sh) brings everything back
systemctl disable --now smbd nmbd >/dev/null 2>&1 || true
ufw delete allow from $BCC_LAN to any port 445 proto tcp >/dev/null 2>&1 || true
rm -f /etc/fail2ban/jail.d/bcc-nas.local
fi

cat > /etc/fail2ban/filter.d/bcc-flood.conf <<'EOF2'
[Definition]
# only a line that begins with it (after computer and program[number]): nobody can put it into the middle of another one
failregex = ^\s*(?:\S+ )?[^\s:]+: RATE LIMIT from <HOST> \(
ignoreregex =
EOF2
cat > /etc/fail2ban/jail.d/bcc-flood.local <<EOF2
# flood protection: an address that hits the API rate limit 3 times within 2 minutes is blocked for 30 minutes
# (website traffic goes to the Caddy container -> block in the DOCKER-USER chain)
[bcc-flood]
enabled  = true
filter   = bcc-flood
backend  = systemd
journalmatch = _SYSTEMD_UNIT=bcc-api.service
maxretry = 3
findtime = 2m
bantime  = 30m
ignoreip = 127.0.0.1/8 ::1 $BCC_IP
banaction = iptables-allports
chain    = DOCKER-USER
EOF2
systemctl restart fail2ban
install -d -o nas -g nas -m 2770 /srv/nas/backups
install -d -o nas -g nas -m 2770 /srv/nas/galerie    # gallery app photos (photo API only, not shared)
install -d -o nas -g nas -m 2770 /srv/nas/store      # end-to-end encrypted blocks (only readable on the devices)

if feature vaultwarden; then
echo "== password manager (Vaultwarden) =="
VW=/srv/stacks/vaultwarden
install -d -m 750 $VW $VW/data
install -d -m 755 /etc/bcc
if [ ! -s /etc/bcc/vaultwarden.token ]; then
  ( umask 027; openssl rand -base64 48 | tr -d '/+=\n' > /etc/bcc/vaultwarden.token )
fi
chown nas:root /etc/bcc/vaultwarden.token && chmod 400 /etc/bcc/vaultwarden.token
install -m 644 "$SRC/deploy/vaultwarden-compose.yml" $VW/docker-compose.yml
( umask 077; cat > $VW/vaultwarden.env <<EOF2
DOMAIN=https://$BCC_IP:8445
SIGNUPS_ALLOWED=false
INVITATIONS_ALLOWED=true
INVITATION_ORG_NAME=BCC Familie
SHOW_PASSWORD_HINT=false
PASSWORD_HINTS_ALLOWED=false
LOGIN_RATELIMIT_SECONDS=60
LOGIN_RATELIMIT_MAX_BURST=10
ADMIN_RATELIMIT_SECONDS=60
ADMIN_RATELIMIT_MAX_BURST=30
IP_HEADER=X-Forwarded-For
ADMIN_TOKEN=$(cat /etc/bcc/vaultwarden.token)
EOF2
)
grep -q '"8445:8445/tcp"' $CD/docker-compose.yml || \
  sed -i 's|^      - "443:443/tcp".*|&\n      - "8445:8445/tcp"   # password manager (Vaultwarden)|' $CD/docker-compose.yml
up $VW
up $CD
sleep 2
docker exec caddy caddy reload --config /etc/caddy/Caddyfile --adapter caddyfile 2>&1 | grep -i error || true
for i in $(seq 1 60); do curl -sf http://127.0.0.1:8095/alive >/dev/null && break; sleep 1; done
sudo -u nas python3 -I - <<'PY'
import sys
sys.path.insert(0, "/opt/bcc/server")
from bcc import db, vault
persons = [r[0] for r in db.conn().execute("SELECT name FROM users WHERE role = 'user' AND kind = 'person'")]
try:
    print("vault accounts invited:", vault.sync(persons)["invited"] or "none new")
except Exception as e:
    print("vault sync:", e)
PY

else
echo "== password manager (Vaultwarden): switched off in /etc/bcc/features =="
# the vault data in /srv/stacks/vaultwarden/data stays
(cd /srv/stacks/vaultwarden 2>/dev/null && docker compose down >/dev/null 2>&1) || true
fi

echo "== monitoring + backup =="
DEBIAN_FRONTEND=noninteractive apt-get -o DPkg::Lock::Timeout=600 -y -q install borgbackup >/dev/null
# emergency key of the encrypted backup (made once, never changed - old backups need it)
if [ ! -s /etc/bcc/borg-passphrase ]; then
  install -d -m 755 /etc/bcc
  ( umask 077; python3 -c "import secrets,base64; k=base64.b32encode(secrets.token_bytes(20)).decode(); print('-'.join(k[i:i+4] for i in range(0,32,4)))" > /etc/bcc/borg-passphrase )
fi
chmod 600 /etc/bcc/borg-passphrase
install -m 755 "$SRC/deploy/bcc-healthcheck" /usr/local/sbin/bcc-healthcheck
install -d -m 755 /usr/local/share/bcc && install -m 644 "$SRC/deploy/features.sh" /usr/local/share/bcc/features.sh
# the first server has these two units since before install.sh existed: only written where they are missing.
# -s and not -f, here and everywhere in this file: after a power cut a file can be there and empty
if [ ! -s /etc/systemd/system/bcc-healthcheck.service ] || [ ! -s /etc/systemd/system/bcc-healthcheck.timer ]; then
  cat > /etc/systemd/system/bcc-healthcheck.service <<'EOF'
[Unit]
Description=BCC: are disks, services and the last backup all right?
[Service]
Type=oneshot
ExecStart=/usr/local/sbin/bcc-healthcheck
EOF
  cat > /etc/systemd/system/bcc-healthcheck.timer <<'EOF'
[Unit]
Description=BCC: check every 15 minutes
[Timer]
OnBootSec=10min
OnUnitActiveSec=15min
[Install]
WantedBy=timers.target
EOF
fi
systemctl daemon-reload
systemctl enable --now bcc-healthcheck.timer >/dev/null 2>&1
install -m 755 "$SRC/deploy/bcc-backup" /usr/local/sbin/bcc-backup
cat > /etc/systemd/system/bcc-backup.service <<'EOF'
[Unit]
Description=BCC backup (NAS + server config -> /srv/backup, borg)
RequiresMountsFor=/srv/backup /srv/nas
[Service]
Type=oneshot
Nice=10
IOSchedulingClass=idle
ExecStart=/usr/local/sbin/bcc-backup
EOF
cat > /etc/systemd/system/bcc-backup.timer <<'EOF'
[Unit]
Description=BCC backup every night at 03:30
[Timer]
OnCalendar=*-*-* 03:30
Persistent=true
RandomizedDelaySec=10m
[Install]
WantedBy=timers.target
EOF
# in between, every hour: the accounts onto the data disk (only if it is encrypted, see bcc-backup)
cat > /etc/systemd/system/bcc-backup-copy.service <<'EOF'
[Unit]
Description=BCC: hourly copy of the accounts on the encrypted data disk
[Service]
Type=oneshot
Nice=10
IOSchedulingClass=idle
ExecStart=/usr/local/sbin/bcc-backup copy
EOF
cat > /etc/systemd/system/bcc-backup-copy.timer <<'EOF'
[Unit]
Description=BCC: hourly copy of the accounts
[Timer]
OnCalendar=hourly
RandomizedDelaySec=5m
[Install]
WantedBy=timers.target
EOF
systemctl daemon-reload
systemctl enable --now bcc-backup-copy.timer >/dev/null 2>&1
if mountpoint -q /srv/backup; then systemctl enable --now bcc-backup.timer >/dev/null 2>&1; echo "backup timer active"; fi

echo "== verified container updates (weekly) =="
netinstall 755 "$SRC/deploy/bcc-container-update" /usr/local/sbin/bcc-container-update
cat > /etc/systemd/system/bcc-container-update.service <<'EOF2'
[Unit]
Description=BCC: verified updates of Caddy, Vaultwarden, Home Assistant (rollback on problems)
After=docker.service network-online.target
Wants=network-online.target
[Service]
Type=oneshot
Nice=10
ExecStart=/usr/local/sbin/bcc-container-update
EOF2
cat > /etc/systemd/system/bcc-container-update.timer <<'EOF2'
[Unit]
Description=BCC: container updates every Sunday 04:30
[Timer]
OnCalendar=Sun *-*-* 04:30
Persistent=true
RandomizedDelaySec=20m
[Install]
WantedBy=timers.target
EOF2
systemctl daemon-reload
systemctl enable --now bcc-container-update.timer >/dev/null 2>&1

if feature dnsfilter; then
echo "== DNS filter for the BCC VPN (dnsmasq + HaGeZi lists) =="
# Only phones in the BCC travel VPN use it (the app sets 192.168.178.89 as DNS in the tunnel, the FRITZ!Box as fallback);
# the home network keeps the FRITZ!Box DNS. Port 53 only from the home network - the FRITZ!Box forwards nothing.
install -m 755 "$SRC/deploy/bcc-dns-filter" /usr/local/sbin/bcc-dns-filter
# dnsmasq already answers in the home network (/etc/dnsmasq.d/bcc.conf) - no extra listen options
# (an extra cache-size line stopped dnsmasq: "illegal repeated keyword")
rm -f /etc/dnsmasq.d/bcc-filter.conf
ufw allow from $BCC_LAN to any port 53 proto udp comment 'DNS filter (LAN/VPN)' >/dev/null
ufw allow from $BCC_LAN to any port 53 proto tcp comment 'DNS filter (LAN/VPN)' >/dev/null
cat > /etc/systemd/system/bcc-dns-filter.service <<'EOF2'
[Unit]
Description=BCC: update the DNS block lists (HaGeZi Pro + Native Tracker Xiaomi)
After=network-online.target dnsmasq.service
Wants=network-online.target
[Service]
Type=oneshot
Nice=10
ExecStart=/usr/local/sbin/bcc-dns-filter
EOF2
cat > /etc/systemd/system/bcc-dns-filter.timer <<'EOF2'
[Unit]
Description=BCC: DNS block lists every Saturday 05:00
[Timer]
OnCalendar=Sat *-*-* 05:00
Persistent=true
RandomizedDelaySec=30m
[Install]
WantedBy=timers.target
EOF2
systemctl daemon-reload
systemctl enable bcc-dns-filter.timer >/dev/null 2>&1
systemctl start bcc-dns-filter.timer >/dev/null 2>&1 || true
[ -s /etc/dnsmasq.d/bcc-block.conf ] || /usr/local/sbin/bcc-dns-filter || echo "DNS lists not loaded yet (timer tries again)"
# safety: the home DNS (*.bcc.home.arpa) must keep running - without our files if dnsmasq refuses them
systemctl reset-failed dnsmasq 2>/dev/null || true
if ! dnsmasq --test >/dev/null 2>&1 || ! systemctl restart dnsmasq; then
  echo "dnsmasq refused the DNS filter - removed again. Reason:"
  journalctl -u dnsmasq -n 30 --no-pager -o cat 2>/dev/null | grep -viE 'query|reply|forwarded|cached|config ' | tail -12
  echo "-- dnsmasq options (without block list):"
  grep -hvE '^\s*(#|$|local=/|server=/)' /etc/dnsmasq.conf /etc/dnsmasq.d/* 2>/dev/null | head -30
  echo "-- port 53:"; ss -lntup 'sport = :53' 2>/dev/null | tail -n +2
  rm -f /etc/dnsmasq.d/bcc-filter.conf /etc/dnsmasq.d/bcc-block.conf
  systemctl reset-failed dnsmasq 2>/dev/null || true
  systemctl restart dnsmasq || true
fi

else
echo "== DNS filter: switched off in /etc/bcc/features =="
systemctl disable --now bcc-dns-filter.timer >/dev/null 2>&1 || true
if [ -f /etc/dnsmasq.d/bcc-block.conf ]; then rm -f /etc/dnsmasq.d/bcc-block.conf; systemctl restart dnsmasq || true; fi
fi

if feature homeassistant; then
echo "== smart home (Home Assistant) =="
HA=/srv/stacks/homeassistant
install -d -m 750 $HA $HA/config $HA/config/bcc $HA/config/themes
[ -s /etc/bcc/ha-key ] || ( umask 027; openssl rand -base64 48 | tr -d '/+=\n' > /etc/bcc/ha-key )
chown nas:root /etc/bcc/ha-key && chmod 400 /etc/bcc/ha-key
install -m 600 /etc/bcc/ha-key $HA/config/bcc/auth-key
install -m 755 "$SRC/deploy/homeassistant/bcc-auth.py" $HA/config/bcc/bcc-auth.py
install -m 644 "$SRC/deploy/homeassistant-compose.yml" $HA/docker-compose.yml
if [ ! -s $HA/config/configuration.yaml ]; then
  cat > $HA/config/configuration.yaml <<'EOF'
# BCC: written once by install.sh - change freely in Home Assistant afterwards (this file is kept).
default_config:

homeassistant:
  name: BCC Zuhause
  time_zone: Europe/Berlin
  country: DE
  language: de
  unit_system: metric
  currency: EUR
  # family logs in with BCC name + PIN (admin -> HA administrator); the HA owner account stays as fallback
  auth_providers:
    - type: command_line
      name: BCC account (name + PIN)
      command: /config/bcc/bcc-auth.py
      meta: true
    - type: homeassistant
      name: Home Assistant account

recorder:
  purge_keep_days: 14

frontend:
  themes: !include_dir_merge_named themes
automation: !include automations.yaml
script: !include scripts.yaml
scene: !include scenes.yaml
EOF
  for f in automations.yaml; do [ -s $HA/config/$f ] || echo "[]" > $HA/config/$f; done
  for f in scripts.yaml scenes.yaml; do [ -f $HA/config/$f ] || : > $HA/config/$f; done
fi
# its port 8123 only for Caddy (Docker network); from the home network it goes through https://...:8446
ufw allow from 172.16.0.0/12 to any port 8123 proto tcp comment 'Home Assistant via Caddy' >/dev/null
grep -q '"8446:8446/tcp"' $CD/docker-compose.yml || \
  sed -i 's|^      - "443:443/tcp".*|&\n      - "8446:8446/tcp"   # smart home (Home Assistant)|' $CD/docker-compose.yml
# BCC Surf (own browser, until 12/2026) is gone, BCC Browser-Sync took over: its port, its sync data, blocklists and downloads
sed -i '/"8447:8447\/tcp"/d' $CD/docker-compose.yml
python3 - <<'PY'
import sqlite3
c = sqlite3.connect("/var/lib/bcc/bcc.db", timeout=30)
there = {r[0] for r in c.execute("SELECT name FROM sqlite_master WHERE type = 'table'")}
users = [r[0] for r in c.execute("SELECT DISTINCT user FROM surf_entities WHERE deleted = 0")] if "surf_entities" in there else []
if len(users) > 1:      # only one person used it (12/2026): data of others is not deleted without asking
    print("BCC Surf: Daten von mehreren Konten (" + ", ".join(sorted(users)) + ") - NICHT geloescht, erst nachfragen")
else:
    for t in ("surf_entities", "surf_store", "surf_tokens", "surf_qr"):
        c.execute(f"DROP TABLE IF EXISTS {t}")
    c.commit()
    if users:
        print("BCC Surf: synchronised data deleted (1 account)")
PY
rm -f /var/lib/bcc/safebrowsing.bin
[ ! -d $CD/site/apps/surf ] || bcc-app-publish --remove surf
(cd $HA && docker compose pull -q >/dev/null 2>&1) || true
up $HA
up $CD
for i in $(seq 1 120); do curl -sf -o /dev/null http://127.0.0.1:8123/manifest.json && break; sleep 2; done
curl -sf -o /dev/null http://127.0.0.1:8123/manifest.json && echo "home assistant up" || echo "home assistant: not up yet (first start takes a while)"
# Since HA 2026.11 the HTTP settings live in .storage/http; YAML ones are only "tried" for 5 minutes and then
# reverted unless confirmed. Store the reverse-proxy settings as the confirmed ("stable") config instead.
HTTPCONF=$HA/config/.storage/http
if [ -f $HTTPCONF ] && ! python3 -c 'import json, sys; sys.exit(0 if json.load(open(sys.argv[1]))["data"]["stable"].get("use_x_forwarded_for") else 1)' $HTTPCONF; then
  (cd $HA && docker compose stop >/dev/null 2>&1)
  python3 - $HTTPCONF <<'PY'
import json, sys
d = json.load(open(sys.argv[1]))
d["data"]["stable"].update({"use_x_forwarded_for": True, "trusted_proxies": ["172.16.0.0/12"], "ip_ban_enabled": True,
                            "login_attempts_threshold": 10, "error": None, "error_message": None})
d["data"]["pending"] = None
d["data"]["yaml_migration_done"] = True
json.dump(d, open(sys.argv[1], "w"), indent=2)
PY
  up $HA
  echo "home assistant: reverse proxy settings stored"
fi

else
echo "== smart home (Home Assistant): switched off in /etc/bcc/features =="
# the Home Assistant config in /srv/stacks/homeassistant stays
(cd /srv/stacks/homeassistant 2>/dev/null && docker compose down >/dev/null 2>&1) || true
fi

echo "== NAS disk encryption (one-time changeover, started from the administration) =="
# cryptsetup tool + systemd unlock at boot (crypttab). No recommends: no initramfs hooks (the NAS is not the root disk).
dpkg -s cryptsetup-bin >/dev/null 2>&1 || DEBIAN_FRONTEND=noninteractive apt-get -o DPkg::Lock::Timeout=600 -y -q --no-install-recommends install cryptsetup-bin >/dev/null
# Debian 13 ships the unlock helper as its own package; older releases have it inside systemd
if [ ! -x /usr/lib/systemd/systemd-cryptsetup ] && [ ! -x /lib/systemd/systemd-cryptsetup ]; then
  DEBIAN_FRONTEND=noninteractive apt-get -o DPkg::Lock::Timeout=600 -y -q --no-install-recommends install systemd-cryptsetup >/dev/null 2>&1 || echo "WARN: systemd-cryptsetup not installable"
fi
install -m 750 -o root -g root "$SRC/deploy/bcc-encrypt-nas" /usr/local/sbin/bcc-encrypt-nas
cat > /etc/systemd/system/bcc-encrypt-nas.service <<'EOF'
[Unit]
Description=BCC: encrypt the NAS disk (one-time, started from the administration)
RequiresMountsFor=/srv/backup
[Service]
Type=oneshot
ExecStart=/usr/local/sbin/bcc-encrypt-nas run
TimeoutStartSec=infinity
EOF
systemctl daemon-reload
# resume after a power cut during the changeover: the step marker says where it stopped
if [ -s /var/lib/bcc/encrypt-nas.step ] && ! systemctl is-active -q bcc-encrypt-nas; then
  echo "NAS encryption was interrupted - resuming"; systemctl start --no-block bcc-encrypt-nas.service
fi

echo "== finished one-time jobs (photo index, end-to-end changeover) =="
for unit in bcc-media-scan bcc-store-migrate; do
  if [ -e /etc/systemd/system/$unit.timer ] || [ -e /etc/systemd/system/$unit.service ]; then
    systemctl disable --now $unit.timer $unit.service >/dev/null 2>&1 || true
    rm -f /etc/systemd/system/$unit.timer /etc/systemd/system/$unit.service
    systemctl daemon-reload
    echo "removed $unit"
  fi
done

if feature nightmode; then
echo "== night mode (switch off at night, wake in the morning) =="
install -m 755 "$SRC/deploy/bcc-autooff" /usr/local/sbin/bcc-autooff
rm -f /etc/systemd/system/bcc-autooff.service
cat > /etc/systemd/system/bcc-autooff@.service <<'EOF2'
[Unit]
Description=BCC: switch off for the night (rule %i, wake alarm for the morning)
[Service]
Type=oneshot
ExecStart=/usr/local/sbin/bcc-autooff %i
EOF2
# convert the settings (one rule -> list of rules) and recreate the timers
/usr/local/sbin/bcc-priv schedule-get | python3 -c "import json,sys; d=json.load(sys.stdin); print(json.dumps({'rules': d['rules']}))" \
  | /usr/local/sbin/bcc-priv schedule-set >/dev/null
systemctl daemon-reload

else
echo "== night mode: switched off in /etc/bcc/features =="
for t in /etc/systemd/system/bcc-autooff*.timer; do [ -e "$t" ] && systemctl disable --now "$(basename "$t")" >/dev/null 2>&1; done
true
fi

echo "== cleanup of old leftovers =="
(cd /srv/stacks/filebrowser 2>/dev/null && docker compose down >/dev/null 2>&1) || true
rm -rf /srv/stacks/filebrowser
docker image rm filebrowser/filebrowser:latest hello-world:latest >/dev/null 2>&1 || true
rm -f /srv/stacks/caddy/Caddyfile.pre-platform /srv/stacks/caddy/site/index.html /srv/stacks/caddy/data/logs/nas-access.log
rm -f /etc/bcc/admin.pw /etc/bcc/admin.setup /usr/local/sbin/wg-add-peer
rm -rf /home/bccsysusr/bcc-test

echo "== network follows the router: own address checked at every start =="
# dnsmasq name for the home network (written by the setup) points at the current address
[ -f /etc/dnsmasq.d/bcc.conf ] && sed -i "s#^address=/bcc.home.arpa/.*#address=/bcc.home.arpa/$BCC_IP#" /etc/dnsmasq.d/bcc.conf &&   { systemctl restart dnsmasq 2>/dev/null || true; }
# keep this release so bcc-netcheck can set the server up again if the router hands out a new address
install -d -m 755 /opt/bcc
rm -rf /opt/bcc/src.new && cp -r "$SRC" /opt/bcc/src.new && rm -rf /opt/bcc/src.new/.git /opt/bcc/src.new/apps
rm -rf /opt/bcc/src && mv /opt/bcc/src.new /opt/bcc/src && chown -R root:root /opt/bcc/src && chmod -R go-w /opt/bcc/src
# a cloned copy has no version in it yet, "git archive" writes it only into packed ones
if [ -e "$SRC/../.git" ]; then git -c safe.directory='*' -C "$SRC" log -1 --format='%ct %h' > /opt/bcc/src/deploy/release || true; fi
install -m 755 "$SRC/deploy/bcc-netcheck" /usr/local/sbin/bcc-netcheck
cat > /etc/systemd/system/bcc-netcheck.service <<'EOF2'
[Unit]
Description=BCC: own address still the same? Otherwise set the server up for the new one
Wants=network-online.target
After=network-online.target docker.service
[Service]
Type=oneshot
ExecStart=/usr/local/sbin/bcc-netcheck
[Install]
WantedBy=multi-user.target
EOF2
systemctl daemon-reload
systemctl enable bcc-netcheck.service >/dev/null 2>&1

# made with the stick: it looks after the network and the drivers itself (somebody's own Debian has its own ways)
if [ -f /etc/systemd/network/20-bcc-lan.network ]; then
  install -m 755 "$SRC/deploy/bcc-wlan" /usr/local/sbin/bcc-wlan
  install -m 755 "$SRC/deploy/bcc-drivers" /usr/local/sbin/bcc-drivers
  bcc-drivers || true
fi

bash "$SRC/deploy/harden.sh"
bash "$SRC/deploy/power.sh"
bash "$SRC/deploy/usbguard.sh"
SRC="$SRC" bash "$SRC/deploy/selfcare.sh"
systemctl is-active bcc-api
echo "== DONE =="
