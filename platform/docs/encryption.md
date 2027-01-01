# End-to-end encryption

Nothing on the server is readable: no picture, no text, no file or folder name, no place where a photo was taken. Encrypting and decrypting
only happens on the devices (BCC app, BCC Gallerie, NAS website, BCC-Sync). The server never sees the PIN either.

## Keys

**Personal key = “BCC key”:** one master key MK (256 bits) and one P-256 pair per person
(private part encrypted with MK, public part readable on the server) – the same format as the calendar keys in `cal_keys`,
but **without wrapping by a password**:
* **First device:** the first BCC app (BCC app, Gallerie, Calendar, website, BCC-Sync) that a person opens creates MK and the
  key pair itself. MK is only on the device (Android Keystore / non-exportable WebCrypto key in IndexedDB /
  Windows DPAPI). If the person already has calendar keys, the device takes over their MK (the calendar is unlocked on the phone
  and passes MK on, see below) – a person never has two BCC keys.
* **Apps on the same phone** (BCC app, Gallerie, Calendar, BCC Surf): get MK from each other automatically through an
  Android provider protected by signature (like `SurfAccount`/`Migration`: only apps signed with the BCC signing key). No QR code, no typing.
* **New device (website, PC, second phone):** shows a QR code (one-time key of the new device + short code). The BCC app on
  a paired phone scans it, asks whether this browser may access your files, wraps
  MK for the new device with ECIES (`bcc-pair-v1`) and hands the package over through the server (the server only passes it on, the package is valid
  for 10 min and can be fetched once). If the person has no paired phone, another paired device can approve it, or the
  recovery code can be entered.
* **Recovery code:** shown once during the first setup (“for emergencies: print it or keep it in the password manager”)
  with a “later” button; MK is also stored on the server wrapped with it (`mk_rc`, like the calendar). A reminder at most once a
  month, as long as it is not confirmed and the person has only **one** paired device. With two devices, losing one
  is covered anyway.
* **Calendar:** gets no new password any more. Existing wrappings with a calendar password (`mk_pw`) stay valid until the
  Calendar app also uses device pairing after an update (a separate later step), then `mk_pw` is deleted.

New general endpoints `/api/keys/*` read/write `cal_keys` (column `mk_pw` becomes optional); `/api/calendar/me|keys` stay
unchanged for today's Calendar app.

**Spaces:** `own:<person>` (own files including “Handy-Backup” (phone backup) and “Galerie” (gallery)) and `family`.
* Every space has a **space key pair** (P-256). The public part is readable on the server.
* The **space key RK** (= private part + what is derived from it with HKDF: name key `bcc-rk-meta-v1`, fingerprint key
  `bcc-rk-fp-v1`) is wrapped for every member with their personal key (ECIES like the calendar, info `bcc-space-wrap-v1`).
  `own:<person>`: only the person. `family`: all people + approved family devices.
* RK is created by the first device that needs the space (own space: when the BCC key is set up; family space: by the
  first person with a BCC key). New people get the family space from any member whose app sees them “without access”
  (automatically the next time it is opened, like the family calendar).

**File key FK:** random (AES-256) per file/folder entry. Wrapped:
* normally with RK: `AES-GCM(KW, FK)`, KW = HKDF(RK, `bcc-fk-wrap-v1`), bound to `node:<id>`.
* only when the server converts old files: with the **public** space key (ECIES, `bcc-fk-pub-v1`). Clients that see such an
  entry re-wrap it to RK (`POST /store/rewrap`) – after that only a device can read it.

Moving within a space only changes the parent folder; between spaces (own ↔ family) the device wraps FK and the
metadata again for the target space – the content of the file is not encrypted again.

**Family devices:** BCC-Sync on a family device creates its own key pair (private part protected by DPAPI)
and registers the public part. A person confirms it in the BCC app or on the NAS website (it asks whether the family laptop
may access the family folder); that person's device wraps RK(family) for it. Without approval
the device syncs nothing.

**Paired devices** are in `devices(person, id, name, pub, paired_at, last_seen)`; the BCC app shows them under the account and can
remove one (the server blocks it immediately; its key is then useless because it may not fetch anything any more). Other people's public
keys are remembered; if one changes, there is a warning (like the calendar).

**Loss:** one device gone → carry on with another paired device, remove the lost one. All devices and the code gone →
the person's own files are lost (that is how E2E works). The family folder stays reachable because other members
share it again (automatically, as soon as a member opens the app).

**An honest limit of the website:** The browser loads the program from the same server. A server that was taken over could deliver a changed
program and so grab keys at the next sign-in. Apps (signed, from the store) don't have this weakness.
The help in the app mentions it once; no further measure in v1.

## Data model on the server

New tables:

* `spaces(id, pub, created_at)` – `own:<person>` / `family`.
* `space_members(space, member, kind person|device, wrap, granted_by, created_at)` – RK wrapped for the member.
* `nodes(id TEXT, space, parent, kind dir|file, meta BLOB, fkwrap BLOB, fkwrap_kind rk|pub, size INTEGER, chunks INTEGER,
  fp TEXT NULL, by TEXT, created_at, updated_at, deleted_at NULL, seq INTEGER)`
  * `id` random, made by the device (128 bits, base64url) – for folders too.
  * `meta` = AES-GCM(FK, JSON) bound to `meta:<id>`: name, size, time of change, MIME, for photos/videos also time taken, place,
    camera, width/height/rotation, duration, SHA-256 of the plaintext; for folders only the name. Size ≤ 16 KB.
  * `size` = size of the plaintext rounded up to whole 4 KiB (for storage space and progress; gives away the rough size – on purpose,
    otherwise there would be no quota).
  * `fp` = HMAC-SHA256(fingerprint key of the space, SHA-256 of the plaintext), only for files. Same content in the same space ⇒
    same `fp`. Cannot be compared across spaces (intended).
  * `by` = who uploaded it (for “uploaded by”).
* `node_flags(person, node, favorite, archived)` – as today (only gives away “is a favourite”).
* `albums(id, owner, space, meta BLOB, shared, cover, seq)` – album name encrypted with the name key of the space;
  `album_items(album, node, added)`.
* `devices_pending(device, pub, requested_at)` – family devices waiting for approval.
* `store_meta(k, v)` – `seq`.

Contents on the disk: `/srv/nas/store/<space-hash>/<id[0:2]>/<id>/` with `c<n>` (chunks) and `t256`, `t1024` (previews).
Folders only exist in the database. The plaintext trees `/srv/nas/users`, `/srv/nas/backups`, `/srv/nas/familie`,
`/srv/nas/galerie` disappear after the conversion.

**Format of the contents:** file in chunks of 4 MiB (the last one shorter). Chunk n = AES-256-GCM(FK, nonce = 8 B random per file ‖ 4 B n),
AAD = `chunk:<id>:<n>:<last 0|1>` (last chunk is marked ⇒ cutting it off is noticed). Previews: JPEG 256 px and 1024 px
(long side), AES-GCM(FK) with AAD `thumb:<id>:<size>`; for videos a still. Made by the device when uploading.

## Server API (`/api/store/*`, `/api/keys/*`)

Bearer token as today; allowed for the session kinds `nas`, `photos`, `sync`, `calendar` depending on the app
(one shared API instead of one per app). The server only checks rights (membership in the space), limits and quota.

* `POST /auth/opaque/{register,login}/{start,finish}` – sign-in without transmitting the PIN (for all apps/websites).
* `GET /keys/me`, `PUT /keys` (public key, encrypted private part, `mk_rc`), `GET /keys/people`.
* `POST /keys/pair` (new device leaves a one-time key and gets a short code), `POST /keys/pair/{code}/approve` (paired device
  leaves the wrapped MK), `GET /keys/pair/{code}` (new device fetches it once), `GET/DELETE /keys/devices`.
* `GET /store/spaces` – own spaces with the own wrapping of RK, members, people waiting without access, waiting family devices.
* `POST /store/spaces/{space}/grant` – store RK for a person/device (members only).
* `GET /store/changes?since=seq` – feed of changes (nodes including deleted ones, albums, flags) in pages. Devices keep a local
  copy (stored encrypted, decrypted in memory) and work on it: list, search, timeline, duplicates.
* `PUT /store/nodes/{id}` – create a folder/file or change its metadata/parent folder/space (renaming = new `meta`).
* `PUT /store/nodes/{id}/chunks/{n}` – upload a chunk (can be resumed; finished when all `chunks` are there; only then in the feed).
* `PUT /store/nodes/{id}/thumbs/{size}`.
* `GET /store/nodes/{id}/chunks/{n}`, `GET …/thumbs/{size}` – chunks for download/streaming.
* `POST /store/delete`, `/store/restore`, `/store/purge` – bin (30 days, after that the server deletes the database row + files).
* `POST /store/exists` – which `fp` are already in the space (photo sync/Gallerie don't upload twice).
* `GET /store/duplicates?space=` – groups with the same `fp` (point 6, duplicates by content).
* `POST /store/rewrap` – write back an FK wrapped by the server, now wrapped with RK.
* `POST /store/flags`, `/store/albums…` – as today, with encrypted album names.
* `GET /store/usage` – storage space per person (quota rules as today; `size` counts).

Limits: chunk ≤ 4 MiB + 16 B, `meta` ≤ 16 KB, preview ≤ 512 KB. An upload is only visible after the last chunk; the server
removes unfinished uploads after 24 h.

## Formats

Test data for every app: `server/tests/vectors/store.json`.

| What | Format |
|---|---|
| Personal keys | like the calendar: `pub` raw P-256, `priv` = seal(MK, PKCS8, aad `priv`), `mk_rc` = seal(PBKDF2(code, salt, 100000), MK, aad `mk`), `kdf` = `{"v":1,"rc":{"salt","rounds"}}` |
| Space key RK | P-256 pair; `d` = private scalar, 32 B big-endian. Wrapped: ECIES(pub of the person, `d`, info `bcc-space-wrap-v1`, aad `space:<id>`) |
| Derived keys | `kw` = HKDF(d, `bcc-fk-wrap-v1`), `nk` = HKDF(d, `bcc-rk-meta-v1`), `fk_fp` = HKDF(d, `bcc-rk-fp-v1`) |
| Wrapping of FK | `rk`: seal(kw, FK, aad `node:<id>`); `pub`: ECIES(pub of the space, FK, info `bcc-fk-pub-v1`, aad `node:<id>`) |
| meta | seal(FK, JSON, aad `meta:<id>`); JSON `{"n":name,"s":size,"m":mtime,"t":mime?,"h":sha256-hex?,"np":b64(prefix)?,"tk":taken?}` |
| fp | hex(HMAC-SHA256(fk_fp, SHA-256(plaintext))) |
| Preview | seal(FK, JPEG, aad `thumb:<id>:<256|1024>`) |
| Album name | seal(nk, UTF-8, aad `album:<id>`) |
| Pairing | new device: one-time P-256; package = ECIES(pub of the device, MK, info `bcc-pair-v1`, aad `pair:<code>`) |
| QR | `bccpair:<code>` |
