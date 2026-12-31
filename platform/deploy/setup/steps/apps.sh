#!/bin/bash
# Start page and BCC Store of the new server offer all apps (apps.py).
. "$(dirname "${BASH_SOURCE[0]}")/lib.sh"
progress 2 "Die Apps werden bereitgelegt …"
python3 -I "$STEPS/apps.py" "$PAYLOAD/apps"
progress 100 "Die Apps liegen bereit."
