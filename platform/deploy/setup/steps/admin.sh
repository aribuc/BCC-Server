#!/bin/bash
# First person and the account of the Verwaltung. stdin: PIN (handed on through stdin, never on a command line).
# The password of the Verwaltung is made for the emergency sheet (machine.py), until then nobody knows it.
. "$(dirname "${BASH_SOURCE[0]}")/lib.sh"
progress 10 "Dein Konto wird angelegt …"
OOPS="Dein Konto ließ sich nicht anlegen. Versuch es bitte noch einmal."
mounted_nas || fail "Die Platte für deine Dateien ist nicht da. Prüfe ihr Kabel und versuch es noch einmal."
for i in $(seq 30); do curl -sf -o /dev/null http://127.0.0.1:8100/api/health && break; sleep 1; done
# read by root here: the user nas must not need access to the payload folder
sudo -u nas python3 -I -c "$(cat "$STEPS/admin.py")" "$SETUP_NAME"
head -c 32 /dev/urandom | base64 | sudo -u nas python3 -I -c "$(cat "$STEPS/admin.py")" admin
progress 100 "Dein Konto ist da."
