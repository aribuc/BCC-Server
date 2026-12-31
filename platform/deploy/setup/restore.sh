#!/bin/bash
# restore.sh – brings a complete BCC server back from its nightly backup. Used by the setup wizard, works by hand as well:
#   restore.sh find                                             which backups are on the disks of this machine (JSON)
#   restore.sh check --source ID                                key + versions + needed space (JSON), key on stdin
#   restore.sh run --source ID --version NAME --nas new|keep    puts everything back, key on stdin (PROGRESS/INFO/ERROR lines)
# The work is done in restore.py (same folder); what is saved and how it comes back: docs/wiederherstellen.md
exec python3 -I "$(dirname "$(readlink -f "$0")")/restore.py" "$@"
