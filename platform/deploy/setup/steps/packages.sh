#!/bin/bash
# Debian packages. On the stick all of them are part of the image, somebody's own Debian gets them now (deploy/stick/packages-server.list).
. "$(dirname "${BASH_SOURCE[0]}")/lib.sh"
progress 2 "Die Programme werden geprüft …"
mapfile -t want < <(sed 's/#.*//' "$PAYLOAD/deploy/stick/packages-server.list" | xargs -n1)
missing=()
for p in "${want[@]}"; do [ "$(dpkg-query -W -f '${db:Status-Status}' "$p" 2>/dev/null)" = installed ] || missing+=("$p"); done
if [ ${#missing[@]} -gt 0 ]; then
  echo "missing: ${missing[*]}"
  OOPS="Die Programme ließen sich nicht laden. Ist der Router online? Danach einfach noch einmal versuchen."
  # nothing may start before it has its settings: dnsmasq and Samba would answer the whole network, USBGuard would lock the keyboard out
  [ -s /usr/sbin/policy-rc.d ] || { printf '#!/bin/sh\n# BCC setup, removed again in a moment\nexit 101\n' > /usr/sbin/policy-rc.d; chmod 755 /usr/sbin/policy-rc.d; }
  trap 'grep -qs "BCC setup" /usr/sbin/policy-rc.d && rm -f /usr/sbin/policy-rc.d' EXIT
  dpkg --configure -a
  slowly 5 20 20 "Die Paketliste wird geladen …" "${APT[@]}" update
  slowly 20 96 180 "Die Programme werden geladen und eingerichtet …" "${APT[@]}" install --no-install-recommends "${missing[@]}"
  systemctl disable smbd.service nmbd.service usbguard.service >/dev/null 2>&1 || true
fi
docker compose version >/dev/null 2>&1 || fail "Das Programm „docker compose“ fehlt. Nimm bitte ein frisches Debian 13."
progress 100 "Alle Programme sind da."
