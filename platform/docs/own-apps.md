# Your own apps on the BCC server (sign-in, files, distribution)

Everything an app of your own (e.g. BCC Gallerie, BCC Calendar) needs to know about the server.

**Files and photos** are stored end-to-end encrypted (`/api/store/*`). The server only sees encrypted
blocks; the device makes previews before encrypting. Format and process:
[`encryption.md`](encryption.md), test data for every app: `server/tests/vectors/store.json`.
The old file interfaces (`/api/nas/list`, `/api/photos/library`, `/api/sync/photo`, …) no longer exist since the conversion
(29 November 2026).

## Connection

| | |
|---|---|
| Base URL | `https://192.168.178.89:8443` (NAS website; the same server) |
| Reachable | only in the home network or through the FRITZ!Box VPN (not from the internet) |
| TLS | Certificate of the server's own BCC CA. The app has to trust this CA: ideally **only** this CA (pinning). Download: `https://192.168.178.89/bcc-root-ca.crt` (PEM). The server certificate is valid for the IP `192.168.178.89`. No name is needed. |
| Format | JSON (UTF-8), except for file uploads (raw bytes) and downloads |

**Required header on every request that changes something (POST/PUT):** `X-BCC-Request: 1`.
Without it the server answers 403 (protection against cross-site requests). It is allowed on GET requests. The easiest way is to always send it.

**Sign-in:** `Authorization: Bearer <token>` (see below). There are no cookies.

**Errors:** HTTP status ≠ 2xx, body `{"detail": "<German text for the user>"}`. The app can show the text as it is.

| Status | Meaning |
|---|---|
| 400 | invalid input (name, path, parameter) |
| 401 | not signed in (any more) → sign in again |
| 403 | no access (someone else's storage, missing header) |
| 404 | file/folder not found |
| 409 | conflict (already exists, or another device has just changed it) |
| 429 | too many wrong PINs/requests. Wait a moment (the text names the minutes). |
| 503 | the NAS disk is not connected right now |
| 507 | storage full (own share or family folder) |

**Limits:** about 40 requests per second per device (short peaks up to 400 are fine). Above that comes 429.
So send many changes in bundles.
Uploads have no size limit except the free space.

## Sign-in (example: BCC Gallerie)

`POST /api/photos/login`
```json
{"name": "mia", "password": "1234"}
```
→ `200 {"user": "mia", "token": "…"}`

* Same user name and same PIN as for the NAS. Family devices (e.g. `familien-laptop`) cannot sign in.
* The token is **only** valid for `/api/photos/*`, not for the NAS website, the administration or other apps. So a stolen token is of little use.
* It is valid for 30 days and is extended with every use. The app stores it safely (Android: EncryptedSharedPreferences/Keystore, Windows: DPAPI). It does **not** store the PIN.
* After 10 wrong PINs in 10 minutes the device is blocked for 15 minutes (429).
* The device appears in the administration under “Geräte” (devices) as “Foto-App” and can be signed out there. After that comes 401.

`POST /api/photos/logout` → `{"ok": true}` (the token becomes invalid)

### Info / storage

`GET /api/photos/info`
```json
{"user": "mia", "handy_backup": "Handy-Backup", "family": "Familie", "gallery": "Galerie",
 "quota": 400000000000, "used": 21000000000, "family_quota": 400000000000, "family_used": 5000000000, "parts": 5}
```
Bytes. `quota` and `used` are for the person's own share (own files + phone backup + gallery).

Other apps sign in the same way: NAS website and BCC app with `POST /api/nas/login`, BCC-Sync with `POST /api/sync/login`,
the calendar with `POST /api/calendar/login`. SRP works without transmitting the PIN (`/api/auth/srp/*`, see `server/bcc/routes_keys.py`).

## Distribution and updates

New versions of the photo app (Windows, Linux, later Android) reach the devices through the BCC server.
They are published through the Git access of the server (register a key: administration › SSH):
```bash
ssh bcc-git 'publish-app fotos windows 1.2.0 BCC-Fotos-Setup-1.2.0.exe --name "BCC Fotos" --notes "What is new"' < dist/BCC-Fotos-Setup-1.2.0.exe
```
* Put the whole command in single quotes, texts with spaces inside it in double quotes.
* Allowed are:
  * android: `.apk`
  * windows: `.exe` or `.msi`
  * linux: `.AppImage`, `.deb`, `.pkg.tar.zst` (finished Arch package) or `.tar.gz`. The start page shows the matching
    install command by itself under “Programme für Linux” (programs for Linux)
  * browser: `.zip` with an extension for Chromium (`manifest.json` directly or in a folder). The server signs it, installed versions update themselves (`docs/browser-sync.md`)
  * firefox: `.xpi`, signed by Mozilla
* Up to 1 GB. Every release needs a new version number.
* **Android:** upload an **unsigned** release APK (`app-release-unsigned.apk`). The server signs it with the
  key of the BCC app (container without a network). This only works if the package name is `de.bccfamilie.<id>`
  (photo app: `de.bccfamilie.fotos`). The id `app` is reserved for the BCC app.
  `versionCode` of the app = `code` of the release (first 1, then +1 each), so that comparing for updates is right.
* `--minor` instead of `--notes` for something small without an update notice.
* Update info (the app checks it): `https://192.168.178.89/updates/apps/<id>-<platform>.json`
  ```json
  {"app": "fotos", "name": "BCC Fotos", "platform": "windows", "version": "1.2.0", "code": 7,
   "sha256": "…", "size": 48123456, "url": "/apps/fotos/windows/fotos-1.2.0.exe",
   "notes": "Share albums with the family", "minor": false, "popupFrom": 7, "published": 1794870000}
  ```
* The file appears by itself on the start page under “Downloads”.
* The app checks `https://192.168.178.89/updates/apps/fotos-<platform>.json` for updates.
* It only offers an update if both `code` and `popupFrom` are higher than its own `code`. The app knows its own `code` from the update info that belonged to its installed version.
* It shows `notes` and checks the SHA-256 of the downloaded file.
* **Windows:** only a click on the notification opens a window to confirm. Never install automatically.
* **Android:** popup at the start.
* Delete downloaded installers again after the update.
