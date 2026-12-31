#!/usr/bin/env bash
# Starts the test phone. It can reach the test server, but nothing in the home network.
#   ./emulator.sh            without a window
#   ./emulator.sh --fenster  with a window
# Everything after that goes to the emulator, e.g. a picture for the camera: -camera-back imagefile:/path/qr.png
set -euo pipefail
here=$(dirname "$(readlink -f "$0")")
SDK=${ANDROID_HOME:-$(sed -n 's/^sdk.dir=//p' "$here/../gallerie/local.properties")}
AVD=Gallerie_Test
export ANDROID_SERIAL=emulator-5580
adb=$SDK/platform-tools/adb

if [ ! -d "$HOME/.android/avd/$AVD.avd" ]; then
  echo no | "$SDK/cmdline-tools/latest/bin/avdmanager" create avd -n "$AVD" \
    -k "system-images;android-36;google_apis;x86_64" -d pixel_7
fi

window=(-no-window)
if [ "${1:-}" = --fenster ]; then window=(); shift; fi
if ! "$adb" get-state >/dev/null 2>&1; then
  setsid "$SDK/emulator/emulator" -avd "$AVD" -port 5580 -no-audio -no-boot-anim -no-snapshot \
    -gpu swiftshader_indirect "${window[@]}" "$@" > "$here/emulator.log" 2>&1 < /dev/null &
fi
# Without the block below the phone must not go on running, whatever goes wrong before it is set.
trap 'echo "Heimnetz nicht gesperrt, Test-Handy wird ausgeschaltet" >&2; "$adb" emu kill || true' EXIT
"$adb" wait-for-device
until [ "$("$adb" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = 1 ]; do sleep 2; done
for try in 1 2 3 4 5; do "$adb" root >/dev/null 2>&1 && break; sleep 2; done
sleep 2
"$adb" wait-for-device

# Nothing may reach a real server by mistake: block home networks before anything is started.
for net in 192.168.0.0/16 172.16.0.0/12; do
  "$adb" shell "iptables -C OUTPUT -d $net -j REJECT 2>/dev/null || iptables -I OUTPUT -d $net -j REJECT"
  "$adb" shell iptables -S OUTPUT | grep -- "-d $net -j REJECT" >/dev/null || exit 1
done
trap - EXIT
for p in 8443:8443 8444:8444 443:8442; do "$adb" reverse "tcp:${p%:*}" "tcp:${p#*:}" >/dev/null; done
echo "Test-Handy bereit ($ANDROID_SERIAL). Adresse in der App: 127.0.0.1"
