# Switchable parts of the BCC server (sourced by install.sh, the setup wizard and the maintenance scripts).
# /etc/bcc/features holds lines "name=on" / "name=off". A missing file or key means ON,
# so a server installed before this file existed keeps everything it has.
#   samba          network drive (Windows/phone folder sharing)
#   vaultwarden    password manager
#   homeassistant  smart home
#   nightmode      switch off at night, wake in the morning
#   dnsfilter      ad/tracker filter for the BCC travel VPN
BCC_FEATURES_FILE="${BCC_FEATURES_FILE:-/etc/bcc/features}"
BCC_FEATURES="samba vaultwarden homeassistant nightmode dnsfilter"

# feature NAME -> true unless the file says NAME=off
feature() {
  local v
  [ -f "$BCC_FEATURES_FILE" ] || return 0
  v=$(sed -n "s/^[[:space:]]*$1[[:space:]]*=[[:space:]]*\([a-z]*\).*/\1/p" "$BCC_FEATURES_FILE" | tail -n 1)
  [ "$v" != "off" ]
}

# feature_set NAME on|off -> rewrite the line for NAME, keep the others
feature_set() {
  case "$2" in on|off) ;; *) echo "feature_set: on or off" >&2; return 1 ;; esac
  install -d -m 755 "$(dirname "$BCC_FEATURES_FILE")"
  touch "$BCC_FEATURES_FILE"
  sed -i "/^[[:space:]]*$1[[:space:]]*=/d" "$BCC_FEATURES_FILE"
  echo "$1=$2" >> "$BCC_FEATURES_FILE"
  chmod 644 "$BCC_FEATURES_FILE"
}
