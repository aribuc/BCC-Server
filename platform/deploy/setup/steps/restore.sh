#!/bin/bash
# Everything comes back from the backup. stdin: backup key. The work is done by ../restore.sh (also usable by hand).
. "$(dirname "${BASH_SOURCE[0]}")/lib.sh"
progress 0 "Das Backup wird gesucht …"
[ "$SETUP_DATA_KEEP" = 1 ] || mounted_nas || fail "Die neue Platte für deine Dateien ist nicht da. Steck sie wieder an und versuch es noch einmal."
want=$(readlink -f "$SETUP_SOURCE" || true)
# find names the disk, run wants the number of the file system with the backup on it
source=$(bash "$SETUP/restore.sh" find </dev/null | python3 -I -c '
import json, os, re, sys
want = sys.argv[1]
for x in json.load(sys.stdin):
    dev = os.path.realpath(x["disk"])
    if dev == want or re.fullmatch(re.escape(want) + r"p?\d+", dev):
        print(x["id"])
        break' "$want")
[ -n "$source" ] || fail "Die Backup-Platte ist nicht da. Steck sie wieder an und versuch es noch einmal."
trap - ERR
exec bash "$SETUP/restore.sh" run --source "$source" --version "$SETUP_VERSION" --nas "$([ "$SETUP_DATA_KEEP" = 1 ] && echo keep || echo new)" >&3
