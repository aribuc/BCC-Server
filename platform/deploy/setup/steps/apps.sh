#!/bin/bash
# Start page and BCC Store of the new server offer all apps (apps.py).
. "$(dirname "${BASH_SOURCE[0]}")/lib.sh"
progress 2 "Getting the apps ready …"
python3 -I "$STEPS/apps.py" "$PAYLOAD/apps"
progress 100 "The apps are ready."
