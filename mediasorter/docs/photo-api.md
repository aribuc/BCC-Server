# BCC photo API (photo app: sorting + replacement for Google Photos)

The API belongs to the BCC home server. With it the photo app (Windows, Linux, later Android) brings
**all photos from the NAS and from the device together in one library**: one timeline, albums, favourites, search by date and place.
It can sort the photos and store them on the device or on the NAS.

**Two levels:**
* **Library** (`/library`, `/media/{id}`, `/albums`, …): Every photo and video on the NAS has a fixed **id** and a
  date taken (EXIF), dimensions, place (GPS), camera, video length and **SHA-256**. The app keeps a copy of it and only syncs the changes.
* **Files** (`/list`, `/tree`, `/upload`, `/move`, …): folders and files as on the NAS. Every change here ends up in the library automatically.

## Connection

| | |
|---|---|
| Base URL | `https://192.168.178.89:8443` |
| Reachable | only in the home network or through the FRITZ!Box VPN |
| TLS | Certificate of the server's own BCC CA. The app **only** trusts this CA (pinning). Download: `https://192.168.178.89/bcc-root-ca.crt` (PEM). The server certificate is valid for the IP `192.168.178.89`. |
| Format | JSON (UTF-8), except for uploads (raw bytes) and downloads |

**Required header for POST/PUT:** `X-BCC-Request: 1` (otherwise 403). The easiest way is to always send it.
**Sign-in:** `Authorization: Bearer <token>`. No cookies.
**Errors:** status ≠ 2xx, body `{"detail": "<German text>"}`. The text can be shown as it is.

| Status | Meaning |
|---|---|
| 400 | invalid input |
| 401 | not signed in (any more) → sign in again |
| 403 | no access (path outside, protected folder, phone backup as the target, missing header) |
| 404 | not found |
| 409 | conflict |
| 429 | too many requests/wrong PINs, wait a moment |
| 503 | NAS disk not connected |
| 507 | storage full |

**Limits:** about 40 requests/s per device (peaks up to 400), above that 429. `/move` takes up to 1000 paths. Uploads have no size limit.

## Paths

Relative, separated by `/`, without a leading `/`, upper and lower case matter.

| Path | Area | Rights |
|---|---|---|
| `""` | top folder of the person | read, write |
| `Urlaub/2024/bild.jpg` | own files | read, write |
| `Familie/...` | family folder | read, write |
| `Handy-Backup/<phone>/Fotos/YYYY/MM/DD/...` | phone backup | read, move out, delete. **Nothing goes in.** |

* `..`, absolute paths, symlinks leading outside → 403.
* Top folder, `Familie`, `Handy-Backup` and the phone folders below it: cannot be moved/renamed/deleted (403).
* File name: no `/`, `\`, null character; max. 255 characters.
* Own files + phone backup count towards the own share, `Familie/` towards the family share (507 when full).

## Endpoints

**Sign-in:** `POST /api/photos/login` `{"name": "mia", "password": "1234"}` → `{"user", "token"}`.
The token is only valid for `/api/photos/*`, 30 days, extended with use. Store it safely (Windows: DPAPI). Do **not** store the PIN.
10 wrong PINs in 10 min → blocked for 15 min (429). Family devices cannot sign in.
**Sign-out:** `POST /api/photos/logout` → `{"ok": true}`.

**Info:** `GET /api/photos/info` → `{"user","handy_backup","family","quota","used","family_quota","family_used","parts"}` (bytes).

**Folder:** `GET /api/photos/list?path=Urlaub` → `{"path","items":[{"name","type":"dir|file","size","mtime","mime","path","id"?}]}`.
Folders first, then alphabetical. Media in the library have an `id`. `mtime` in Unix seconds (for phone photos = time taken).
**Tree:** `GET /api/photos/tree?path=…` → `{"files":[{"path","size","mtime"}],"dirs":[…],"truncated":bool}` (truncated from 200,000 files on).

**File/preview/checksum:**
* `GET /api/photos/file?path=…` original, with Range.
* `GET /api/photos/thumb?path=…&size=256` JPEG (128/256/512/1024/2048, longest edge), also HEIC/AVIF/RAW/video. Can be cached for 7 days, key `path + mtime`. Otherwise a placeholder picture.
* `GET /api/photos/hash?path=…` → `{"path","size","sha256"}`.

**Upload:** `PUT /api/photos/upload?path=<folder>&name=<file>&mtime=<unix>&conflict=rename&sha256=<hex>`,
body = raw bytes, `Content-Type: application/octet-stream`, correct `Content-Length`.
Missing folders are created. `mtime` sets the time of the file. `conflict`: `rename` (default, “IMG_1 (2).jpg”) · `replace` · `skip` (same name + size → `skipped: true`, otherwise rename) · `fail` (409).
Target below `Handy-Backup/` → 403. Atomic (temporary file + rename). `sha256` (64 hex, lower case) → the server checks it, 400 if it differs. Recommended.
→ `{"name","type","size","mtime","mime","path","skipped","id","sha256"}`.

**Create a folder:** `POST /api/photos/mkdir` `{"path": "Sortiert/2024/Italien"}` (idempotent).

**Move:** `POST /api/photos/move` `{"paths":[…], "dest":"Sortiert/Mai", "conflict":"rename"}` → `{"moved", "items":[{"from","path","skipped"}]}`.
`dest` = folder (is created), files and folders, max. 1000. `conflict`: rename · replace (old one goes to the bin) · skip · fail.
Out of the phone backup is allowed (the phone does not upload again), into it → 403.

**Rename:** `POST /api/photos/rename` `{"path","name"}` (not in the phone backup).

**Delete:** `POST /api/photos/delete` `{"paths":[…]}` → `{"deleted"}`. NAS bin, 30 days. Missing paths are skipped silently.

## Library

Contains own files, `Handy-Backup/…`, `Familie/…`.
Pictures: jpg, jpeg, png, heic, heif, avif, webp, gif, tif, tiff, bmp, dng, cr2, cr3, nef, arw, orf, rw2, raf.
Videos: mp4, mov, m4v, 3gp, mkv, webm, avi, mts, m2ts, mpg, mpeg, wmv.
When something gets in: through the API at once, NAS website/BCC app/PC sync after seconds, network drive after 15 min at most.

**Entry:**
```json
{"id": 4711, "path": "Handy-Backup/Pixel 7/Fotos/2025/01/01/PXL_20250101_120000000.jpg", "space": "phone",
 "name": "PXL_20250101_120000000.jpg", "size": 3456789, "mtime": 1765831735, "sha256": "9f2c…",
 "kind": "image", "mime": "image/jpeg", "taken": 1765831735, "taken_src": "exif", "tz": "+01:00",
 "width": 3472, "height": 4624, "duration": null, "lat": 52.5200, "lon": 13.4050, "camera": "Pixel 7",
 "added": 1794776472, "favorite": false, "archived": false}
```
`id` stays the same when moving/renaming/restoring. `space`: own/phone/family. `taken` in UTC seconds (`taken_src` exif|file, `tz` if known) → for sorting the timeline.
`width/height` as shown (rotation included). `duration` in seconds. `favorite/archived` per person (`archived` = not in the timeline). `added` = when it came to the NAS.

**Sync:** `GET /api/photos/library?since=0&limit=2000` → `{"items":[…],"removed":[ids],"cursor","more"}`.
Page from `since=0` until `more=false`, store `cursor`, later use `since=<cursor>`. **First `removed`, then `items`** (replace by id). limit max. 5000.

**What the NAS already has:** `POST /api/photos/exists` `{"sha256":[…]}` (max. 5000) → `{"found":{"<sha>":[{"id","path"}]}}`. SHA-256 over the original file.

**By id:** `GET /api/photos/media/{id}` · `/media/{id}/file` (Range, video streaming) · `/media/{id}/thumb?size=512`.

**Favourites/archive:** `POST /api/photos/media/flags` `{"ids":[…],"favorite":true}` or `"archived"` → `{"changed"}`.

**Albums (virtual):**
* `GET /api/photos/albums` → `{"albums":[{"id","name","owner","mine","shared","cover","count","created","updated"}]}` (`updated` changes with every change).
* `POST /api/photos/albums` `{"name","shared"}` · `POST /api/photos/albums/{id}` `{"name","shared","cover"}` · `POST /api/photos/albums/{id}/delete` (only the creator).
* `GET /api/photos/albums/{id}/items` → `{"ids"}` · `POST …/add` `{"ids","copy_to_family"}` · `POST …/remove` `{"ids"}`.
* Shared albums: only photos from `Familie/` (otherwise 409); `copy_to_family: true` copies to `Familie/Alben/<album>/`.

**Bin:** `GET /api/photos/trash` → `{"items":[{"id","name","from","deleted_at","purge_at","type","size"}],"days":30}` · `POST /api/photos/trash/{id}/restore` → `{"path","id"}` (old id).

## Recommended structure

Local database: NAS library (from `/library`) + local photos with SHA-256 (new when size/time changed). Brought together by SHA-256: only NAS · only local · both.
1. Timeline: NAS + local (same SHA-256 once) by `taken`. Previews of local photos from the file, of NAS photos through `/media/{id}/thumb`.
2. Back up: `/exists` in packages, missing ones with `PUT /upload?…&sha256=…&mtime=<time taken>&conflict=skip` (e.g. `Fotos/2025/12`). The answer contains `id`. Phone photos (BCC app) are recognised by their checksum and not uploaded twice.
3. Save on the device: `/media/{id}/file`.
4. Free up space: only delete locally when `/exists` confirms the SHA-256.
5. Sort: `POST /move`; albums `/albums/{id}/add`; family: to `Familie/…` or a shared album.
6. Delete: `POST /delete` + locally; undo with `/trash/{id}/restore`.
7. Stay up to date: when opening and every few minutes `/library?since=<cursor>`, load `/albums` again when `updated` changed.

Not on the server: recognising faces/objects, place names, sharing by link → the app does that itself (offline).
On 401: sign in again (ask for the PIN), repeat the step. Encode paths in URLs (`%20`), normal in JSON.

## Distributing the app

Released through the BCC release service (host `bcc-git`, only in the home network):
```bash
ssh bcc-git 'publish-app fotos windows 1.2.0 BCC-Fotos-Setup-1.2.0.exe --name "BCC Fotos" --notes "What is new"' < dist/BCC-Fotos-Setup-1.2.0.exe
```
Platforms: android | windows | linux. Your own apps have to look for updates themselves; the format is in
[`platform/docs/own-apps.md`](../../platform/docs/own-apps.md), section “Distribution and updates”.
Notes: 1–3 short sentences, `--minor` for small things.

## Additions from the newer specification (2026-11-18)

**Gallery (`Galerie/…`, `space: "gallery"`):** the photo app's own photo area per person, only visible through this API
(not on the NAS website, in the BCC app or on the network drive). Read/write/move/rename/delete like own files;
`Galerie` itself cannot be deleted. Suggested order `Galerie/<YYYY>/<MM>/<original name>`. Recommended upload:
`PUT /upload?path=Galerie/<YYYY>/<MM>&name=…&mtime=<time taken>&sha256=…&conflict=skip`.
Photos of the phone backup can move to `Galerie/<YYYY>/<MM>` with `POST /move` (ids stay).

**Info:** `GET /api/photos/info` → `{user, handy_backup, family, gallery, quota, used, family_quota, family_used, parts}` (bytes).

**File level:** `GET /list?path=`, `GET /tree?path=` (`truncated` from 200,000 on), `GET /file?path=`, `GET /thumb?path=&size=` (cache key path+mtime, 7 days),
`GET /hash?path=`, `POST /mkdir {path}`, `POST /move {paths[≤1000], dest, conflict}`, `POST /rename {path, name}`.

**Delete:** `POST /api/photos/delete {"paths": […]}` → `{"deleted": n}`. Goes to the NAS bin (30 days).
Paths that do not exist are skipped silently.

**Bin:** `GET /api/photos/trash` → `{items:[{id, name, from, deleted_at, purge_at, type, size}], days: 30}`;
`POST /api/photos/trash/{id}/restore` → `{path, id}` (the old library id comes back).

**Albums (writing):** `POST /albums {name, shared}`, `POST /albums/{id} {name?, shared?, cover?}`, `POST /albums/{id}/delete`,
`POST /albums/{id}/add {ids, copy_to_family}`, `POST /albums/{id}/remove {ids}`. Shared albums only with photos from `Familie/` (otherwise 409).

**Archive:** `POST /media/flags {"ids": […], "archived": true}`; `archived` = don't show it in the timeline.

**More error codes:** 503 = NAS disk not connected, 507 = storage full. Limit ≈ 40 requests/s per device (429 above that).

**Not on the server yet (may come later):** recognising faces/objects, place names, sharing by link.

**Updates of the app:** update info `https://192.168.178.89/updates/apps/fotos-<platform>.json`
(`{app, name, platform, version, code, sha256, size, url, notes, minor, popupFrom, published}`); only offer an update
if `code` and `popupFrom` > own `code`; check the SHA-256; Windows: first a click on the notification, then confirm,
never install automatically; delete the installer afterwards. Release with
`ssh bcc-git 'publish-app fotos windows <ver> <file> --name "BCC Fotos" --notes "…"' < file`.
