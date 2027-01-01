#!/bin/bash
# First person and the account of the administration. stdin: PIN (handed on through stdin, never on a command line).
# The password of the administration is made for the emergency sheet (machine.py), until then nobody knows it.
. "$(dirname "${BASH_SOURCE[0]}")/lib.sh"
progress 10 "Creating your account …"
OOPS="Your account could not be created. Please try again."
mounted_nas || fail "The disk for your files is not there. Check its cable and try again."
for i in $(seq 30); do curl -sf -o /dev/null http://127.0.0.1:8100/api/health && break; sleep 1; done
# read by root here: the user nas must not need access to the payload folder
sudo -u nas python3 -I -c "$(cat "$STEPS/admin.py")" "$SETUP_NAME"
head -c 32 /dev/urandom | base64 | sudo -u nas python3 -I -c "$(cat "$STEPS/admin.py")" admin
progress 100 "Your account is there."
