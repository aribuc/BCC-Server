#!/bin/bash
# Only from the stick: the system goes onto its disk. The work and all checks are in deploy/stick/to-disk.sh.
. "$(dirname "${BASH_SOURCE[0]}")/lib.sh"
[ "${SETUP_LIVE:-0}" = 1 ] || fail "This only works when the computer was started from the installation stick."
export BCC_SETUP_LOG=$SETUP_LOG
trap - ERR
exec bash "$PAYLOAD/deploy/stick/to-disk.sh" --disk "$SETUP_SYSTEM_DISK" --serial "$SETUP_SYSTEM_SERIAL" --size "$SETUP_SYSTEM_SIZE" --state "$STATE" \
  $([ "$SETUP_DATA" = system ] && echo --data-here) >&3
