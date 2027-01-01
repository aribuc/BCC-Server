#!/bin/bash
# Web server, password manager and smart home run in containers: the only big thing that comes from the internet.
. "$(dirname "${BASH_SOURCE[0]}")/lib.sh"
network
progress 2 "Checking the connection to the internet …"
docker network inspect proxy >/dev/null 2>&1 || docker network create proxy
install -d -m 755 $CADDY $CADDY/site $CADDY/data $CADDY/config
[ -s $CADDY/Caddyfile ] || netsub < "$PAYLOAD/deploy/Caddyfile" > $CADDY/Caddyfile
[ -s $CADDY/docker-compose.yml ] || cat > $CADDY/docker-compose.yml <<'E'
services:
  caddy:
    image: caddy:2
    container_name: caddy
    restart: unless-stopped
    ports:
      - "80:80/tcp"
      - "443:443/tcp"
    volumes:
      - ./Caddyfile:/etc/caddy/Caddyfile:ro
      - ./site:/srv/site:ro
      - ./data:/data
      - ./config:/config
    networks:
      - proxy

networks:
  proxy:
    external: true
E
# A power cut while loading leaves half-written files behind that docker takes for complete. Then every image is read once
# (docker save checks all of its files) and loaded again if something is broken.
CUT=; [ ! -e "$STATE/loading" ] || CUT=1
touch "$STATE/loading"; sync "$STATE/loading" "$STATE"
whole() { [ -z "$CUT" ] || docker save "$1" > /dev/null || { docker image rm -f "$1"; return 1; }; }
image() { sed -n 's/^ *image: *//p' "$1" | head -n 1; }
# <image>|<what the person reads>|<share of the time>
list=("$(image $CADDY/docker-compose.yml)|Downloading the web server …|10")
! feature vaultwarden || list+=("$(image "$PAYLOAD/deploy/vaultwarden-compose.yml")|Downloading the password manager …|20")
! feature homeassistant || list+=("$(image "$PAYLOAD/deploy/homeassistant-compose.yml")|Downloading smart home (this is the biggest part) …|110")
total=0; for x in "${list[@]}"; do total=$((total + ${x##*|})); done
SERVICES=(https://registry-1.docker.io/v2/ https://ghcr.io/v2/)
at=4
for x in "${list[@]}"; do
  IFS='|' read -r image text share <<<"$x"
  to=$((at + 95 * share / total)); try=1
  until slowly $at $to "$share" "$text" docker pull -q "$image" && whole "$image"; do
    if [ $try -lt 3 ]; then sleep $((try * 5)); try=$((try + 1)); continue; fi
    if docker image inspect "$image" >/dev/null 2>&1 && whole "$image"; then break; fi       # loaded earlier: good enough
    ! online "${SERVICES[@]}" || fail "The service the programs come from does not answer properly right now. Wait a few minutes and try again."
    until online "${SERVICES[@]}"; do waiting "No internet. Is the router online? As soon as it is back, it goes on by itself."; done
    try=1
  done
  at=$to
done
sync; rm -f "$STATE/loading"
progress 100 "All programs are there."
