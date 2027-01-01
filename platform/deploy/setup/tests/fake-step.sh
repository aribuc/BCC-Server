#!/bin/bash
# Stand-in for steps/<step>.sh, to-disk.sh and restore.sh in the pretend mode: the same protocol and about the same duration, touches nothing.
#   fake-step.sh <step> <speed> ok|fail
step=$1 speed=$2 how=$3
secrets=$(cat)
# only for the tests: which secrets arrived, in which order
printf '%s|%s|%s\n' "$step" "$(printf '%s' "$secrets" | tr '\n' ',')" "$(env | grep '^SETUP_' | sort | tr '\n' ' ')" >> "$SETUP_STATE/pretend-steps.txt"
echo "some output for the log of $step" >&2
walk() { # <seconds> <texts …>: moves from 0 to 100, every text for its share
  local all=$1 n=0 i; shift
  for i in $(seq 0 4 100); do
    n=$((i * $# / 101))
    echo "PROGRESS $i ${@:n+1:1}"
    [ "$how" = fail ] && [ "$i" -ge 48 ] && fail
    sleep "$(awk "BEGIN { print $all / 26 / $speed }")"
  done
}
fail() {
  echo "a longer technical message about $step" >&2
  case $step in
    to-disk) echo "ERROR The stick is damaged or was not written properly. Please write it again or use another one. Nothing was erased." ;;
    containers) echo "ERROR The internet cannot be reached right now. Is the router online? Then simply try again." ;;
    disks) echo "ERROR The disk “WDC WD40EFRX” no longer answers. Check its cable and try again." ;;
    restore) echo "ERROR The backup disk is not there. Plug it in again and try once more." ;;
    *) echo "ERROR Something went wrong in this step. Trying again usually helps." ;;
  esac
  exit 1
}
case $step in
  to-disk) walk 210 "Checking the stick …" "Preparing the disk …" "Copying the system …" "Copying the system …" "Preparing the start …" "Finishing touches …" ;;
  packages) walk 5 "All programs are there." ;;
  base) walk 15 "Creating accounts and folders …" "Switching on the firewall …" ;;
  disks) walk 40 "Encrypting your disk …" "Preparing the disk …" "Preparing the backup disk …" ;;
  restore) walk 600 "Opening the backup …" "Bringing back photos and files: 120.4 of 412.0 GB" "Bringing back photos and files: 260.9 of 412.0 GB" "Checking everything now …"
    echo "INFO Everything is back as it was on 24 Dec 2026 at 03:00. What was added or changed afterwards is missing (new appointments or passwords, for example)."
    echo "INFO The server now has the address 192.168.0.17, before it was 192.168.0.9. The easiest way is to give it the old address again in the router." ;;
  containers) walk 150 "Downloading the web server …" "Downloading the password manager …" "Downloading smart home …" ;;
  web) walk 180 "Building the websites …" ;;
  install) walk 150 "Setting up the server …" "Putting the websites in their place …" "Setting up security …" "Setting up power saving …" ;;
  apps) walk 15 "Getting the apps ready …" ;;
  admin) walk 6 "Creating your account …" ;;
  finish) walk 25 "Checking everything once more …" ;;
esac
