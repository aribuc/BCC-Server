# Ende-zu-Ende-Verschlüsselung

Auf dem Server liegt nichts Lesbares: kein Bild, kein Text, kein Datei- oder Ordnername, kein Aufnahmeort. Ver- und entschlüsselt
wird nur auf den Geräten (BCC-App, BCC Gallerie, NAS-Website, BCC-Sync). Der Server bekommt auch die PIN nie zu sehen.

## Schlüssel

**Personenschlüssel = „BCC-Schlüssel“:** pro Person ein Hauptschlüssel MK (256 Bit) und ein P-256-Paar
(privater Teil mit MK verschlüsselt, öffentlicher lesbar auf dem Server) – dasselbe Format wie die Kalender-Schlüssel in `cal_keys`,
aber **ohne Passwort-Verpackung**:
* **Erstes Gerät:** die erste BCC-App (BCC-App, Gallerie, Kalender, Website, BCC-Sync), die eine Person öffnet, erzeugt MK und
  Schlüsselpaar selbst. MK liegt nur auf dem Gerät (Android-Keystore / nicht exportierbarer WebCrypto-Schlüssel in IndexedDB /
  Windows DPAPI). Hat die Person schon Kalender-Schlüssel, übernimmt das Gerät deren MK (der Kalender ist auf dem Handy entsperrt
  und reicht MK weiter, s. u.) – eine Person hat nie zwei BCC-Schlüssel.
* **Apps auf demselben Handy** (BCC-App, Gallerie, Kalender, BCC Surf): holen MK automatisch voneinander über einen
  signaturgeschützten Android-Zugang (wie `SurfAccount`/`Migration`: nur Apps mit dem BCC-Signaturschlüssel). Kein QR, kein Tippen.
* **Neues Gerät (Website, PC, zweites Handy):** zeigt einen QR-Code (Einmal-Schlüssel des neuen Geräts + Kurzcode). Die BCC-App auf
  einem gekoppelten Handy scannt ihn, zeigt „Browser Chrome auf Windows möchte auf deine Dateien zugreifen – Freigeben?“, verpackt
  MK per ECIES für das neue Gerät (`bcc-pair-v1`) und legt das Paket über den Server ab (der Server leitet nur weiter, Paket 10 min
  gültig, einmal abholbar). Hat die Person kein gekoppeltes Handy, kann ein anderes gekoppeltes Gerät freigeben oder der
  Wiederherstellungs-Code eingegeben werden.
* **Wiederherstellungs-Code:** beim ersten Einrichten einmal angezeigt („Für den Notfall: ausdrucken oder im Passwort-Manager
  speichern“) mit „Später“; MK zusätzlich damit verpackt auf dem Server (`mk_rc`, wie Kalender). Erinnerung höchstens einmal pro
  Monat, solange er nicht bestätigt ist und die Person nur **ein** gekoppeltes Gerät hat. Mit zwei Geräten ist ein Geräteverlust
  ohnehin abgedeckt.
* **Kalender:** bekommt kein neues Passwort mehr. Bestehende Kalender-Passwort-Verpackungen (`mk_pw`) bleiben gültig, bis die
  Kalender-App per Update ebenfalls die Geräte-Kopplung nutzt (eigener späterer Schritt), dann wird `mk_pw` gelöscht.

Neue allgemeine Endpunkte `/api/keys/*` lesen/schreiben `cal_keys` (Spalte `mk_pw` wird optional); `/api/calendar/me|keys` bleiben
für die heutige Kalender-App unverändert.

**Räume:** `own:<person>` (eigene Dateien inkl. „Handy-Backup“ und „Galerie“) und `family`.
* Jeder Raum hat ein **Raum-Schlüsselpaar** (P-256). Der öffentliche Teil liegt lesbar auf dem Server.
* Der **Raumschlüssel RK** (= privater Teil + daraus per HKDF abgeleitet: Namensschlüssel `bcc-rk-meta-v1`, Fingerabdruck-Schlüssel
  `bcc-rk-fp-v1`) ist für jedes Mitglied mit dessen Personenschlüssel verpackt (ECIES wie Kalender, Info `bcc-space-wrap-v1`).
  `own:<person>`: nur die Person. `family`: alle Personen + freigeschaltete Familiengeräte.
* Angelegt wird RK vom ersten Gerät, das den Raum braucht (eigener Raum: beim Einrichten des BCC-Schlüssels; Familienraum: von der
  ersten Person mit BCC-Schlüssel). Neue Personen bekommen den Familienraum von jedem Mitglied, dessen App sie „ohne Zugang“ sieht
  (automatisch beim nächsten Öffnen, wie Familienkalender).

**Dateischlüssel FK:** zufällig (AES-256) pro Datei/Ordner-Eintrag. Verpackt:
* normal mit RK: `AES-GCM(KW, FK)`, KW = HKDF(RK, `bcc-fk-wrap-v1`), gebunden an `node:<id>`.
* nur bei der Umstellung durch den Server: mit dem **öffentlichen** Raumschlüssel (ECIES, `bcc-fk-pub-v1`). Clients, die so einen
  Eintrag sehen, packen ihn auf RK um (`POST /store/rewrap`) – danach kann ihn nur noch ein Gerät lesen.

Verschieben innerhalb eines Raums ändert nur den Elternordner; zwischen Räumen (eigene ↔ Familie) packt das Gerät FK und
Metadaten für den Zielraum neu – der Dateiinhalt wird nicht neu verschlüsselt.

**Familiengeräte:** BCC-Sync auf einem Familiengerät erzeugt ein eigenes Schlüsselpaar (privat per DPAPI
geschützt) und meldet den öffentlichen Teil. Eine Person bestätigt es in der BCC-App oder auf der NAS-Website („Familien-Laptop
möchte auf den Familienordner zugreifen – freischalten?“); deren Gerät verpackt RK(family) für das Gerät. Ohne Freischaltung
synchronisiert das Gerät nichts.

**Gekoppelte Geräte** stehen in `devices(person, id, name, pub, paired_at, last_seen)`; die BCC-App zeigt sie unter Konto und kann
eines entfernen (der Server sperrt es sofort; sein Schlüssel ist dann nutzlos, weil er nichts mehr abrufen darf). Öffentliche
Schlüssel anderer werden gemerkt; ändert sich einer, wird gewarnt (wie Kalender).

**Verlust:** ein Gerät weg → mit einem anderen gekoppelten Gerät weiter, verlorenes Gerät entfernen. Alle Geräte und der Code weg →
eigene Dateien verloren (so funktioniert E2E). Familienordner bleibt erreichbar, weil andere Mitglieder ihn
neu freigeben (automatisch, sobald ein Mitglied die App öffnet).

**Ehrliche Grenze der Website:** Der Browser lädt das Programm vom selben Server. Ein übernommener Server könnte ein verändertes
Programm ausliefern und so beim nächsten Login Schlüssel abgreifen. Apps (signiert, über den Store) haben diese Schwäche nicht.
Wird in der App-Hilfe einmal erwähnt; keine weitere Maßnahme in v1.

## Datenmodell auf dem Server

Neue Tabellen:

* `spaces(id, pub, created_at)` – `own:<person>` / `family`.
* `space_members(space, member, kind person|device, wrap, granted_by, created_at)` – RK verpackt für das Mitglied.
* `nodes(id TEXT, space, parent, kind dir|file, meta BLOB, fkwrap BLOB, fkwrap_kind rk|pub, size INTEGER, chunks INTEGER,
  fp TEXT NULL, by TEXT, created_at, updated_at, deleted_at NULL, seq INTEGER)`
  * `id` zufällig vom Gerät (128 Bit, base64url) – auch für Ordner.
  * `meta` = AES-GCM(FK, JSON) gebunden an `meta:<id>`: Name, Größe, Änderungszeit, MIME, bei Fotos/Videos Aufnahmezeit, Ort,
    Kamera, Breite/Höhe/Drehung, Dauer, Klartext-SHA-256; bei Ordnern nur Name. Größe ≤ 16 KB.
  * `size` = Klartextgröße auf ganze 4 KiB aufgerundet (für Speicherplatz und Fortschritt; verrät grob die Größe – bewusst,
    sonst keine Quota).
  * `fp` = HMAC-SHA256(Fingerabdruck-Schlüssel des Raums, Klartext-SHA-256), nur für Dateien. Gleicher Inhalt im selben Raum ⇒
    gleicher `fp`. Über Raumgrenzen nicht vergleichbar (gewollt).
  * `by` = wer hochgeladen hat (für „Hochgeladen von“).
* `node_flags(person, node, favorite, archived)` – wie heute (verrät nur „ist Favorit“).
* `albums(id, owner, space, meta BLOB, shared, cover, seq)` – Albumname verschlüsselt mit dem Raum-Namensschlüssel;
  `album_items(album, node, added)`.
* `devices_pending(device, pub, requested_at)` – Familiengeräte, die auf Freischaltung warten.
* `store_meta(k, v)` – `seq`.

Inhalte auf der Platte: `/srv/nas/store/<space-hash>/<id[0:2]>/<id>/` mit `c<n>` (Stücke) und `t256`, `t1024` (Vorschaubilder).
Ordner existieren nur in der Datenbank. Klartext-Bäume `/srv/nas/users`, `/srv/nas/backups`, `/srv/nas/familie`,
`/srv/nas/galerie` verschwinden nach der Umstellung.

**Inhaltsformat:** Datei in Stücke zu 4 MiB (letztes kürzer). Stück n = AES-256-GCM(FK, Nonce = 8 B Zufall pro Datei ‖ 4 B n),
AAD = `chunk:<id>:<n>:<last 0|1>` (letztes Stück markiert ⇒ Abschneiden fällt auf). Vorschaubilder: JPEG 256 px und 1024 px
(lange Seite), AES-GCM(FK) mit AAD `thumb:<id>:<size>`; bei Videos ein Standbild. Vom Gerät beim Hochladen erzeugt.

## Server-API (`/api/store/*`, `/api/keys/*`)

Bearer-Token wie heute; zugelassen für die Sitzungsarten `nas`, `photos`, `sync`, `calendar` je nach App
(eine gemeinsame API statt je App einer eigenen). Der Server prüft nur Rechte (Raum-Mitgliedschaft), Grenzen und Quota.

* `POST /auth/opaque/{register,login}/{start,finish}` – Anmeldung ohne PIN-Übertragung (für alle Apps/Websites).
* `GET /keys/me`, `PUT /keys` (öffentlicher Schlüssel, verschlüsselter privater Teil, `mk_rc`), `GET /keys/people`.
* `POST /keys/pair` (neues Gerät legt Einmal-Schlüssel ab, bekommt Kurzcode), `POST /keys/pair/{code}/approve` (gekoppeltes Gerät
  legt das verpackte MK ab), `GET /keys/pair/{code}` (neues Gerät holt es einmal ab), `GET/DELETE /keys/devices`.
* `GET /store/spaces` – eigene Räume mit eigener RK-Verpackung, Mitglieder, Wartende ohne Zugang, wartende Familiengeräte.
* `POST /store/spaces/{space}/grant` – RK für Person/Gerät hinterlegen (nur Mitglieder).
* `GET /store/changes?since=seq` – Änderungsfeed (Knoten inkl. gelöschter, Alben, Flags) seitenweise. Geräte halten eine lokale
  Kopie (verschlüsselt gespeichert, im Speicher entschlüsselt) und arbeiten darauf: Liste, Suche, Zeitleiste, Duplikate.
* `PUT /store/nodes/{id}` – Ordner/Datei anlegen oder Metadaten/Elternordner/Raum ändern (Umbenennen = neues `meta`).
* `PUT /store/nodes/{id}/chunks/{n}` – Stück hochladen (fortsetzbar; abgeschlossen, wenn alle `chunks` da sind; erst dann im Feed).
* `PUT /store/nodes/{id}/thumbs/{size}`.
* `GET /store/nodes/{id}/chunks/{n}`, `GET …/thumbs/{size}` – Stücke für Download/Streaming.
* `POST /store/delete`, `/store/restore`, `/store/purge` – Papierkorb (30 Tage, danach löscht der Server Datenbankzeile + Dateien).
* `POST /store/exists` – welche `fp` gibt es im Raum schon (Foto-Sync/Gallerie laden nicht doppelt hoch).
* `GET /store/duplicates?space=` – Gruppen gleicher `fp` (Punkt 6, Inhaltsduplikate).
* `POST /store/rewrap` – vom Server verpackte FK auf RK umgepackt zurückschreiben.
* `POST /store/flags`, `/store/albums…` – wie heute, mit verschlüsselten Albumnamen.
* `GET /store/usage` – Speicherplatz pro Person (Quota-Regeln wie heute; `size` zählt).

Grenzen: Stück ≤ 4 MiB + 16 B, `meta` ≤ 16 KB, Vorschau ≤ 512 KB. Ein Upload ist erst nach dem letzten Stück sichtbar; halbe
Uploads räumt der Server nach 24 h weg.

## Formate

Testdaten für jede App: `server/tests/vectors/store.json`.

| Was | Format |
|---|---|
| Personen-Schlüssel | wie Kalender: `pub` raw P-256, `priv` = seal(MK, PKCS8, aad `priv`), `mk_rc` = seal(PBKDF2(code, salt, 100000), MK, aad `mk`), `kdf` = `{"v":1,"rc":{"salt","rounds"}}` |
| Raumschlüssel RK | P-256-Paar; `d` = privater Skalar, 32 B big-endian. Verpackt: ECIES(pub Person, `d`, info `bcc-space-wrap-v1`, aad `space:<id>`) |
| Ableitungen | `kw` = HKDF(d, `bcc-fk-wrap-v1`), `nk` = HKDF(d, `bcc-rk-meta-v1`), `fk_fp` = HKDF(d, `bcc-rk-fp-v1`) |
| FK-Verpackung | `rk`: seal(kw, FK, aad `node:<id>`); `pub`: ECIES(Raum-pub, FK, info `bcc-fk-pub-v1`, aad `node:<id>`) |
| meta | seal(FK, JSON, aad `meta:<id>`); JSON `{"n":name,"s":size,"m":mtime,"t":mime?,"h":sha256-hex?,"np":b64(prefix)?,"tk":taken?}` |
| fp | hex(HMAC-SHA256(fk_fp, SHA-256(Klartext))) |
| Vorschau | seal(FK, JPEG, aad `thumb:<id>:<256|1024>`) |
| Album-Name | seal(nk, UTF-8, aad `album:<id>`) |
| Koppeln | neues Gerät: Einmal-P-256; Paket = ECIES(Geräte-pub, MK, info `bcc-pair-v1`, aad `pair:<code>`) |
| QR | `bccpair:<code>` |
