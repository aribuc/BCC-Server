# shellcheck shell=bash
# Common parts of the step scripts (sourced). They are started by the wizard (machine.py) as root and speak its protocol on stdout:
#   PROGRESS <0-100> <text> | WAIT <text> | INFO <text> | ERROR <text> and exit code 1. Everything else goes to stderr = /var/log/bcc-setup.log.
# Every step may run again at any time. The choices are in SETUP_* (plan.environment), secrets come through stdin.
set -Eeuo pipefail
umask 022
exec 3>&1 1>&2                    # fd 3: the wizard. Output of programs never gets in between.
STEPS=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
SETUP=$(dirname "$STEPS")
PAYLOAD=${SETUP_PAYLOAD:-$(cd "$SETUP/../.." && pwd)}
STATE=${SETUP_STATE:-/var/lib/bcc-setup}
MADE=$STATE/made.json             # disks this setup has opened: "new" = made empty by it, nothing of a person is on it yet
CADDY=/srv/stacks/caddy
RAID=/dev/md/bcc-nas
. "$PAYLOAD/deploy/features.sh"
. "$PAYLOAD/deploy/net.sh"
export DEBIAN_FRONTEND=noninteractive LC_ALL=C.UTF-8 LVM_SUPPRESS_FD_WARNINGS=1
APT=(apt-get -o DPkg::Lock::Timeout=600 -y -q)

progress() { printf 'PROGRESS %s %s\n' "$1" "$2" >&3; echo "[$1 %] $2"; }
waiting()  { printf 'WAIT %s\n' "$1" >&3; echo "WAIT $1"; sleep 5; }      # goes on by itself, in a loop around it
info()     { printf 'INFO %s\n' "$1" >&3; echo "INFO $1"; }
fail()     { trap - ERR; printf 'ERROR %s\n' "$1" >&3; echo "ERROR $1"; exit 1; }
trap 'fail "${OOPS:-Something went wrong in this step. Trying again usually helps.}"; ' ERR

# slowly <from> <to> <seconds> <text> <command …>: moves the bar while a command runs that says nothing about its progress
slowly() {
  local from=$1 to=$2 all=$3 text=$4 pid t=0; shift 4
  progress "$from" "$text"
  "$@" 3>&- & pid=$!
  while kill -0 $pid 2>/dev/null; do
    sleep 1; t=$((t + 1))
    [ $((t % 3)) != 0 ] || progress $((from + (to - from) * t / (t + all / 2 + 1))) "$text"      # never reaches the end by itself
  done
  wait $pid
}

network() {   # after a restart a step begins at once, the WLAN needs a moment longer
  for _ in $(seq 10); do bcc_net_resolve && return; sleep 2; done
  until bcc_net_resolve; do waiting "No connection to the router. Check the cable or the Wi-Fi, then it goes on by itself."; done
}

online() {   # <address …>: one of them answers
  local u
  for u in "$@"; do curl -sS -o /dev/null --connect-timeout 8 --max-time 20 "$u" && return 0; done
  return 1
}

# the partition or disk below <disk> that holds the encrypted files of a BCC server
luks_on() {
  lsblk -nrpo NAME,FSTYPE,LABEL "$1" 2>/dev/null | awk '$2 == "crypto_LUKS" && $3 == "bcc-nas" && !n++ { print $1 }'
}
# volume group on <disk> whose name starts with <text>
vg_on() {
  local p
  for p in $(lsblk -nrpo NAME "$1"); do pvs --noheadings -o vg_name "$p" 2>/dev/null || true; done | awk -v t="$2" 'index($1, t) == 1 && !n++ { print $1 }'
}

# the files of a BCC server may lie on several disks together (RAID): starts them if <disk> is one of them, also when another one is missing
raid_open() {   # <disk> [--readonly]
  local part md uuid
  part=$(lsblk -nrpo NAME,FSTYPE,LABEL "$1" 2>/dev/null | awk '$2 == "linux_raid_member" && $3 ~ /:bcc-nas$/ && !n++ { print $1 }')
  [ -n "$part" ] || return 0
  uuid=$(mdadm --examine --export "$part" | sed -n 's/^MD_UUID=//p')
  for md in $(lsblk -nrpo NAME "$part" | awk '/^\/dev\/md/ && !n++'); do      # the system already has it, perhaps waiting for the missing disk
    case $(cat "/sys/class/block/$(basename "$md")/md/array_state") in
      inactive) mdadm --stop "$md" ;;
      readonly) [ -n "${2:-}" ] || mdadm --readwrite "$md" ;;
    esac
  done
  [ -n "$(lsblk -nrpo NAME "$part" | awk '/^\/dev\/md/')" ] || mdadm --assemble --run ${2:-} "$RAID" --uuid="$uuid"
  udevadm settle -t 20 || true
}

# still exactly the disk the person chose? -> its device in DEV. Stops with the reason if not. (Not in $(…): fail must end the step.)
the_disk() {   # <by-id> <serial> <size>
  DEV=
  DEV=$(python3 -I "$SETUP/disks.py" guard "$1" "$2" "$3" 2>&1) || fail "$DEV"
  [[ $DEV =~ ^/dev/[a-z0-9]+$ ]] || fail "The disk has no unique name. Nothing was erased."
}

# one line for this mount point (fstab, column 2) or name (crypttab, column 1)
put_line() {   # <file> <column> <value> <line>
  touch "$1"
  awk -v c="$2" -v v="$3" '/^[[:space:]]*#/ || $c != v' "$1" > "$1.bcc-new"
  printf '%s\n' "$4" >> "$1.bcc-new"
  chmod --reference="$1" "$1.bcc-new"
  mv "$1.bcc-new" "$1"
}

made() {   # <data|raid1 …|backup> [<by-id> <serial> <size> <new|kept>]: notes a disk / asks whether it is there
  python3 -I - "$MADE" "$@" <<'PY'
import json, os, sys
path, what, *disk = sys.argv[1:]
try:
    have = json.load(open(path))
except (OSError, ValueError):
    have = {}
if not disk:
    sys.exit(0 if what in have else 1)
have[what] = {"id": disk[0], "serial": disk[1], "size": int(disk[2] or 0), "new": disk[3] == "new"}
with os.fdopen(os.open(path + ".new", os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600), "w") as f:
    json.dump(have, f)
os.replace(path + ".new", path)
PY
}

mounted_nas() {   # the data disk may need a moment after a start
  local i
  for i in $(seq 45); do
    mountpoint -q /srv/nas && return 0
    [ $((i % 10)) != 5 ] || mount /srv/nas 2>/dev/null || true
    sleep 1
  done
  return 1
}
