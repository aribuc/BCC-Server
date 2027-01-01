# 🧪 Test server

A complete BCC server to try things out, only on your own PC (`127.0.0.1`). It uses the real server code from
`platform/server`, but made-up accounts and its own data. It never talks to a real BCC server.

**Included:** sign-in, encrypted storage, photo backup, AI eraser, AI models, app updates, websites (photos/NAS, administration, start page).
**Not included:** real root commands (restart, disks, Samba; the administration gets stand-ins for them), VPN, password manager.

## What you need
- Linux with Python (tested with 3.14)
- Node.js (only for the websites)
- Android SDK with the emulator and the image `system-images;android-36;google_apis;x86_64` (only for the test phone).
  The path is in `gallerie/local.properties`.
- About 700 MB of space. The eraser needs about 1 GB of memory while it works.

## Setting it up (once)
```bash
testserver/setup.sh
```
Downloads the Python packages and three AI models (322 MB, the checksum is verified) and builds the websites. Everything goes to `testserver/venv`
and `testserver/data`, none of it ends up in the repository. After a change to the websites: `testserver/setup.sh --webs`.

| Model | What for | Source | License |
|---|---|---|---|
| LaMa | Eraser, runs on the server | huggingface.co/Carve/LaMa-ONNX | Apache-2.0 |
| MODNet | Blurred background, runs on the phone | huggingface.co/Xenova/modnet | Apache-2.0 |
| skyseg | Sky, runs on the phone | huggingface.co/voyagerfromeast/skyseg | MIT |

## Starting it
```bash
testserver/venv/bin/python testserver/run.py
```
It shows addresses, accounts and the **Server-Code**. Stop it with Ctrl+C. With `--fresh` all photos and sign-ins are deleted first.
With `--no-eraser` it behaves like a weak server that cannot erase: the phone then erases by itself.
The accounts `testa`, `testb` and `admin` and their password are at the top of `run.py`.

The browser shows a warning because it does not know the test server's certificate. For `127.0.0.1` you may skip it.

## Test phone
```bash
testserver/emulator.sh --window
```
Creates the phone `Gallerie_Test` the first time. It can reach the test server, but **nothing in your home network** (`192.168.x.x`, `172.16.x.x` to `172.31.x.x`): the script blocks that
before the app starts, so that nothing ends up on a real server while you try things out.

Building and installing the app:
```bash
cd gallerie && ./gradlew assembleDebug && adb -s emulator-5580 install -r app/build/outputs/apk/debug/app-debug.apk
```
In the app, enter `127.0.0.1` as the address, sign in with a test account and enter the Server-Code.
Or scan the QR code: take a screenshot of it in the administration under “Einstellungen” → “Geräte verbinden” (settings → connect devices) and start the
test phone with it as the camera picture: `testserver/emulator.sh --window -camera-back imagefile:/path/qr.png`
Stop it: `adb -s emulator-5580 emu kill`

## Trying an update
```bash
testserver/update.sh new-app.apk "What is new"
```
The app offers it the next time it starts if its `versionCode` is higher than that of the installed one.
