# BCC Foto-API (Foto-App: Sortieren + Ersatz für Google Fotos)

Die API gehört zum BCC-Heimserver. Die Foto-App (Windows, Linux, später Android) führt damit
**alle Fotos vom NAS und vom Gerät in einer Bibliothek zusammen**: eine Zeitleiste, Alben, Favoriten, Suche nach Datum und Ort.
Sie kann die Fotos sortieren und wahlweise auf dem Gerät oder auf dem NAS speichern.

**Zwei Ebenen:**
* **Bibliothek** (`/library`, `/media/{id}`, `/albums`, …): Jedes Foto und Video auf dem NAS hat eine feste **id** und ein
  Aufnahmedatum (EXIF), Maße, Ort (GPS), Kamera, Videolänge und **SHA-256**. Die App hält davon eine Kopie und gleicht nur die Änderungen ab.
* **Dateien** (`/list`, `/tree`, `/upload`, `/move`, …): Ordner und Dateien wie im NAS. Jede Änderung hier landet automatisch in der Bibliothek.

## Verbindung

| | |
|---|---|
| Basis-URL | `https://192.168.178.89:8443` |
| Erreichbar | nur im Heimnetz oder über das FRITZ!Box-VPN |
| TLS | Zertifikat der eigenen BCC-CA. Die App vertraut **nur** dieser CA (Pinning). Download: `https://192.168.178.89/bcc-root-ca.crt` (PEM). Das Server-Zertifikat gilt für die IP `192.168.178.89`. |
| Format | JSON (UTF-8), außer beim Upload (rohe Bytes) und bei Downloads |

**Pflicht-Header bei POST/PUT:** `X-BCC-Request: 1` (sonst 403). Am einfachsten immer mitschicken.
**Anmeldung:** `Authorization: Bearer <token>`. Keine Cookies.
**Fehler:** Status ≠ 2xx, Body `{"detail": "<deutscher Text>"}`. Der Text kann direkt angezeigt werden.

| Status | Bedeutung |
|---|---|
| 400 | ungültige Eingabe |
| 401 | nicht (mehr) angemeldet → neu einloggen |
| 403 | kein Zugriff (Pfad außerhalb, geschützter Ordner, Handy-Backup als Ziel, fehlender Header) |
| 404 | nicht gefunden |
| 409 | Konflikt |
| 429 | zu viele Anfragen/falsche PINs, kurz warten |
| 503 | NAS-Platte nicht verbunden |
| 507 | Speicher voll |

**Grenzen:** ca. 40 Anfragen/s je Gerät (Spitzen bis 400), darüber 429. `/move` nimmt bis zu 1000 Pfade. Uploads ohne Größengrenze.

## Pfade

Relativ, `/`-getrennt, ohne führenden `/`, Groß-/Kleinschreibung zählt.

| Pfad | Bereich | Rechte |
|---|---|---|
| `""` | oberster Ordner der Person | lesen, schreiben |
| `Urlaub/2024/bild.jpg` | eigene Dateien | lesen, schreiben |
| `Familie/...` | Familienordner | lesen, schreiben |
| `Handy-Backup/<Handy>/Fotos/JJJJ/MM/TT/...` | Handy-Sicherung | lesen, herausverschieben, löschen. **Nichts hinein.** |

* `..`, absolute Pfade, Symlinks nach draußen → 403.
* Oberster Ordner, `Familie`, `Handy-Backup` und die Handy-Ordner darunter: nicht verschieb-/umbenenn-/löschbar (403).
* Dateiname: kein `/`, `\`, Nullzeichen; max. 255 Zeichen.
* Eigene Dateien + Handy-Backup zählen zum eigenen Anteil, `Familie/` zum Familienanteil (507 wenn voll).

## Endpunkte

**Login:** `POST /api/photos/login` `{"name": "mia", "password": "1234"}` → `{"user", "token"}`.
Token gilt nur für `/api/photos/*`, 30 Tage, verlängert sich bei Nutzung. Sicher speichern (Windows: DPAPI). PIN **nicht** speichern.
10 falsche PINs in 10 min → 15 min gesperrt (429). Familien-Geräte können sich nicht anmelden.
**Logout:** `POST /api/photos/logout` → `{"ok": true}`.

**Info:** `GET /api/photos/info` → `{"user","handy_backup","family","quota","used","family_quota","family_used","parts"}` (Bytes).

**Ordner:** `GET /api/photos/list?path=Urlaub` → `{"path","items":[{"name","type":"dir|file","size","mtime","mime","path","id"?}]}`.
Ordner zuerst, dann alphabetisch. Medien in der Bibliothek haben `id`. `mtime` Unix-Sekunden (bei Handy-Fotos = Aufnahmezeit).

**Baum:** `GET /api/photos/tree?path=…` → `{"files":[{"path","size","mtime"}],"dirs":[…],"truncated":bool}` (truncated ab 200 000 Dateien).

**Datei/Vorschau/Prüfsumme:**
* `GET /api/photos/file?path=…` Original, mit Range.
* `GET /api/photos/thumb?path=…&size=256` JPEG (128/256/512/1024/2048, längste Kante), auch HEIC/AVIF/RAW/Video. 7 Tage cachebar, Schlüssel `path + mtime`. Sonst Platzhalterbild.
* `GET /api/photos/hash?path=…` → `{"path","size","sha256"}`.

**Upload:** `PUT /api/photos/upload?path=<Ordner>&name=<Datei>&mtime=<unix>&conflict=rename&sha256=<hex>`,
Body = rohe Bytes, `Content-Type: application/octet-stream`, korrekte `Content-Length`.
Fehlende Ordner werden angelegt. `mtime` setzt die Dateizeit. `conflict`: `rename` (Standard, „IMG_1 (2).jpg“) · `replace` · `skip` (gleicher Name + Größe → `skipped: true`, sonst umbenennen) · `fail` (409).
Ziel unter `Handy-Backup/` → 403. Atomar (temporäre Datei + Umbenennen). `sha256` (64 Hex, klein) → Server prüft, 400 bei Abweichung. Empfohlen.
→ `{"name","type","size","mtime","mime","path","skipped","id","sha256"}`.

**Ordner anlegen:** `POST /api/photos/mkdir` `{"path": "Sortiert/2024/Italien"}` (idempotent).

**Verschieben:** `POST /api/photos/move` `{"paths":[…], "dest":"Sortiert/Mai", "conflict":"rename"}` → `{"moved", "items":[{"from","path","skipped"}]}`.
`dest` = Ordner (wird angelegt), Dateien und Ordner, max. 1000. `conflict`: rename · replace (alte in Papierkorb) · skip · fail.
Aus Handy-Backup heraus erlaubt (Handy lädt nicht erneut hoch), hinein → 403.

**Umbenennen:** `POST /api/photos/rename` `{"path","name"}` (nicht in Handy-Backup).

**Löschen:** `POST /api/photos/delete` `{"paths":[…]}` → `{"deleted"}`. NAS-Papierkorb, 30 Tage. Fehlende Pfade still übersprungen.

## Bibliothek

Enthält eigene Dateien, `Handy-Backup/…`, `Familie/…`.
Bilder: jpg, jpeg, png, heic, heif, avif, webp, gif, tif, tiff, bmp, dng, cr2, cr3, nef, arw, orf, rw2, raf.
Videos: mp4, mov, m4v, 3gp, mkv, webm, avi, mts, m2ts, mpg, mpeg, wmv.
Aufnahme: über API sofort, NAS-Website/BCC-App/PC-Sync nach Sekunden, Netzlaufwerk nach max. 15 min.

**Eintrag:**
```json
{"id": 4711, "path": "Handy-Backup/Pixel 7/Fotos/2025/01/01/PXL_20250101_120000000.jpg", "space": "phone",
 "name": "PXL_20250101_120000000.jpg", "size": 3456789, "mtime": 1765831735, "sha256": "9f2c…",
 "kind": "image", "mime": "image/jpeg", "taken": 1765831735, "taken_src": "exif", "tz": "+01:00",
 "width": 3472, "height": 4624, "duration": null, "lat": 52.5200, "lon": 13.4050, "camera": "Pixel 7",
 "added": 1794776472, "favorite": false, "archived": false}
```
`id` bleibt gleich bei Verschieben/Umbenennen/Wiederherstellen. `space`: own/phone/family. `taken` UTC-Sekunden (`taken_src` exif|file, `tz` falls bekannt) → zum Sortieren der Zeitleiste.
`width/height` angezeigt (Drehung berücksichtigt). `duration` Sekunden. `favorite/archived` pro Person (`archived` = nicht in Zeitleiste). `added` = Aufnahme ins NAS.

**Abgleich:** `GET /api/photos/library?since=0&limit=2000` → `{"items":[…],"removed":[ids],"cursor","more"}`.
Ab `since=0` blättern bis `more=false`, `cursor` speichern, später mit `since=<cursor>`. **Erst `removed`, dann `items`** (nach id ersetzen). limit max. 5000.

**Was hat das NAS schon:** `POST /api/photos/exists` `{"sha256":[…]}` (max. 5000) → `{"found":{"<sha>":[{"id","path"}]}}`. SHA-256 über die Originaldatei.

**Per id:** `GET /api/photos/media/{id}` · `/media/{id}/file` (Range, Video-Streaming) · `/media/{id}/thumb?size=512`.

**Favoriten/Archiv:** `POST /api/photos/media/flags` `{"ids":[…],"favorite":true}` bzw. `"archived"` → `{"changed"}`.

**Alben (virtuell):**
* `GET /api/photos/albums` → `{"albums":[{"id","name","owner","mine","shared","cover","count","created","updated"}]}` (`updated` ändert sich bei jeder Änderung).
* `POST /api/photos/albums` `{"name","shared"}` · `POST /api/photos/albums/{id}` `{"name","shared","cover"}` · `POST /api/photos/albums/{id}/delete` (nur Ersteller).
* `GET /api/photos/albums/{id}/items` → `{"ids"}` · `POST …/add` `{"ids","copy_to_family"}` · `POST …/remove` `{"ids"}`.
* Geteilte Alben: nur Fotos aus `Familie/` (sonst 409); `copy_to_family: true` kopiert nach `Familie/Alben/<Album>/`.

**Papierkorb:** `GET /api/photos/trash` → `{"items":[{"id","name","from","deleted_at","purge_at","type","size"}],"days":30}` · `POST /api/photos/trash/{id}/restore` → `{"path","id"}` (alte id).

## Empfohlener Aufbau

Lokale DB: NAS-Bibliothek (aus `/library`) + lokale Fotos mit SHA-256 (neu bei geänderter Größe/Zeit). Zusammenführung per SHA-256: nur NAS · nur lokal · beides.
1. Zeitleiste: NAS + lokal (gleiche SHA-256 einmal) nach `taken`. Vorschau lokal aus Datei, NAS über `/media/{id}/thumb`.
2. Sichern: `/exists` in Paketen, fehlende per `PUT /upload?…&sha256=…&mtime=<Aufnahmezeit>&conflict=skip` (z. B. `Fotos/2025/12`). Antwort enthält `id`. Handy-Fotos (BCC-App) werden per Prüfsumme erkannt, nicht doppelt hochgeladen.
3. Auf Gerät speichern: `/media/{id}/file`.
4. Platz freigeben: lokal nur löschen, wenn `/exists` die SHA-256 bestätigt.
5. Sortieren: `POST /move`; Alben `/albums/{id}/add`; Familie: nach `Familie/…` oder geteiltes Album.
6. Löschen: `POST /delete` + lokal; rückgängig `/trash/{id}/restore`.
7. Aktuell bleiben: beim Öffnen und alle paar Minuten `/library?since=<cursor>`, `/albums` neu laden bei geändertem `updated`.

Nicht auf dem Server: Gesichts-/Objekterkennung, Ortsnamen, Teilen per Link → macht die App selbst (offline).
Bei 401: neu einloggen (PIN abfragen), Schritt wiederholen. Pfade in URLs kodieren (`%20`), im JSON normal.

## Verteilen der App (aus ANLEITUNG.md des BCC-Repos)

Veröffentlichen über den BCC-Release-Dienst (Host `bcc-git`, nur im Heimnetz):
```bash
ssh bcc-git 'publish-app fotos windows 1.2.0 BCC-Fotos-Setup-1.2.0.exe --name "BCC Fotos" --notes "Was ist neu"' < dist/BCC-Fotos-Setup-1.2.0.exe
```
Plattformen: android | windows | linux. Eigene Apps müssen selbst nach Updates schauen; das Format steht in `docs/photo-api.md`
des BCC-Repos, Abschnitt „Verteilen und Updates“ (in dieser Kopie **nicht enthalten** – bei Bedarf nachreichen lassen).
Notizen: 1–3 kurze deutsche Sätze, `--minor` für Kleinigkeiten. Vor dem Veröffentlichen den Nutzer fragen.

## Ergänzungen aus der neueren Spezifikation (2026-11-18)

**Galerie (`Galerie/…`, `space: "gallery"`):** eigener Foto-Bereich der Foto-App je Person, nur über diese API sichtbar
(nicht NAS-Website, BCC-App, Netzlaufwerk). Lesen/Schreiben/Verschieben/Umbenennen/Löschen wie eigene Dateien;
`Galerie` selbst nicht löschbar. Vorgeschlagene Ordnung `Galerie/<JJJJ>/<MM>/<Originalname>`. Upload-Empfehlung:
`PUT /upload?path=Galerie/<JJJJ>/<MM>&name=…&mtime=<Aufnahme>&sha256=…&conflict=skip`.
Handy-Backup-Fotos können per `POST /move` nach `Galerie/<JJJJ>/<MM>` umziehen (ids bleiben).

**Info:** `GET /api/photos/info` → `{user, handy_backup, family, gallery, quota, used, family_quota, family_used, parts}` (Bytes).

**Dateiebene:** `GET /list?path=`, `GET /tree?path=` (`truncated` ab 200 000), `GET /file?path=`, `GET /thumb?path=&size=` (Cache-Schlüssel path+mtime, 7 Tage),
`GET /hash?path=`, `POST /mkdir {path}`, `POST /move {paths[≤1000], dest, conflict}`, `POST /rename {path, name}`.

**Löschen:** `POST /api/photos/delete {"paths": […]}` → `{"deleted": n}`. Kommt in den NAS-Papierkorb (30 Tage).
Nicht vorhandene Pfade werden still übersprungen.

**Papierkorb:** `GET /api/photos/trash` → `{items:[{id, name, from, deleted_at, purge_at, type, size}], days: 30}`;
`POST /api/photos/trash/{id}/restore` → `{path, id}` (alte Bibliotheks-id kommt zurück).

**Alben (schreiben):** `POST /albums {name, shared}`, `POST /albums/{id} {name?, shared?, cover?}`, `POST /albums/{id}/delete`,
`POST /albums/{id}/add {ids, copy_to_family}`, `POST /albums/{id}/remove {ids}`. Geteilte Alben nur mit Fotos aus `Familie/` (sonst 409).

**Archiv:** `POST /media/flags {"ids": […], "archived": true}`; `archived` = nicht in der Zeitleiste zeigen.

**Fehlercodes zusätzlich:** 503 = NAS-Platte nicht verbunden, 507 = Speicher voll. Limit ≈ 40 Anfragen/s je Gerät (429 darüber).

**Noch nicht auf dem Server (kann später kommen):** Gesichts-/Objekterkennung, Ortsnamen, Teilen per Link.

**Updates der App:** Update-Info `https://192.168.178.89/updates/apps/fotos-<platform>.json`
(`{app, name, platform, version, code, sha256, size, url, notes, minor, popupFrom, published}`); Update nur anbieten,
wenn `code` und `popupFrom` > eigener `code`; SHA-256 prüfen; Windows: erst Klick auf Benachrichtigung, dann Bestätigen,
nie automatisch installieren; Installer danach löschen. Veröffentlichen per
`ssh bcc-git 'publish-app fotos windows <ver> <datei> --name "BCC Fotos" --notes "…"' < datei`.
