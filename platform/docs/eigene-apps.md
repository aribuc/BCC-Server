# Eigene Apps am BCC-Server (Anmeldung, Dateien, Verteilen)

Alles, was eine eigene App (z. B. BCC Gallerie, BCC Kalender) über den Server wissen muss.

**Dateien und Fotos** liegen Ende-zu-Ende verschlüsselt im Speicher (`/api/store/*`). Der Server sieht nur verschlüsselte
Blöcke; Vorschaubilder macht das Gerät vor dem Verschlüsseln. Format und Ablauf:
[`verschluesselung.md`](verschluesselung.md), Testdaten für jede App: `server/tests/vectors/store.json`.
Die alten Datei-Schnittstellen (`/api/nas/list`, `/api/photos/library`, `/api/sync/photo`, …) gibt es seit der Umstellung
(29.11.2026) nicht mehr.

## Verbindung

| | |
|---|---|
| Basis-URL | `https://192.168.178.89:8443` (NAS-Website; derselbe Server) |
| Erreichbar | nur im Heimnetz oder über das FRITZ!Box-VPN (nicht aus dem Internet) |
| TLS | Zertifikat der eigenen BCC-CA. Die App muss dieser CA vertrauen: am besten **nur** dieser CA (Pinning). Download: `https://192.168.178.89/bcc-root-ca.crt` (PEM). Das Server-Zertifikat gilt für die IP `192.168.178.89`. Ein Name wird nicht gebraucht. |
| Format | JSON (UTF-8), außer beim Datei-Upload (rohe Bytes) und bei Downloads |

**Pflicht-Header bei jeder Anfrage, die etwas ändert (POST/PUT):** `X-BCC-Request: 1`.
Ohne ihn antwortet der Server mit 403 (Schutz vor Cross-Site-Anfragen). Bei GET-Anfragen ist er erlaubt. Am einfachsten wird er immer mitgeschickt.

**Anmeldung:** `Authorization: Bearer <token>` (siehe Login). Es gibt keine Cookies.

**Fehler:** HTTP-Status ≠ 2xx, Body `{"detail": "<deutscher Text für den Nutzer>"}`. Den Text kann die App direkt anzeigen.

| Status | Bedeutung |
|---|---|
| 400 | ungültige Eingabe (Name, Pfad, Parameter) |
| 401 | nicht (mehr) angemeldet → neu einloggen |
| 403 | kein Zugriff (fremder Speicher, fehlender Header) |
| 404 | Datei/Ordner nicht gefunden |
| 409 | Konflikt (gibt es schon, oder ein anderes Gerät hat es gerade geändert) |
| 429 | zu viele falsche PINs/Anfragen. Kurz warten (Text nennt die Minuten). |
| 503 | NAS-Platte gerade nicht verbunden |
| 507 | Speicher voll (eigener Anteil oder Familienordner) |

**Grenzen:** etwa 40 Anfragen pro Sekunde je Gerät (kurze Spitzen bis 400 gehen). Darüber kommt 429.
Viele Änderungen deshalb gebündelt schicken.
Uploads haben keine Größengrenze, außer dem freien Speicher.

## Anmeldung (Beispiel BCC Gallerie)

`POST /api/photos/login`
```json
{"name": "mia", "password": "1234"}
```
→ `200 {"user": "mia", "token": "…"}`

* Gleicher Benutzername und dieselbe PIN wie für das NAS. Familien-Geräte (z. B. `familien-laptop`) können sich nicht anmelden.
* Das Token gilt **nur** für `/api/photos/*`. Für NAS-Website, Verwaltung und andere Apps gilt es nicht. Ein gestohlenes Token hilft also wenig.
* Es bleibt 30 Tage gültig und verlängert sich mit jeder Nutzung. Die App speichert es sicher (Android: EncryptedSharedPreferences/Keystore, Windows: DPAPI). Die PIN speichert sie **nicht**.
* Nach 10 falschen PINs in 10 Minuten ist das Gerät 15 Minuten gesperrt (429).
* Das Gerät erscheint in der Verwaltung unter „Geräte“ als „Foto-App“ und kann dort abgemeldet werden. Danach kommt 401.

`POST /api/photos/logout` → `{"ok": true}` (Token wird ungültig)

### Info / Speicher

`GET /api/photos/info`
```json
{"user": "mia", "handy_backup": "Handy-Backup", "family": "Familie", "gallery": "Galerie",
 "quota": 400000000000, "used": 21000000000, "family_quota": 400000000000, "family_used": 5000000000, "parts": 5}
```
Bytes. `quota` und `used` gelten für den eigenen Anteil (eigene Dateien + Handy-Backup + Galerie).

Andere Apps melden sich genauso an: NAS-Website und BCC-App über `POST /api/nas/login`, BCC-Sync über `POST /api/sync/login`,
der Kalender über `POST /api/calendar/login`. Ohne PIN-Übertragung geht es über SRP (`/api/auth/srp/*`, siehe `server/bcc/routes_keys.py`).

## Verteilen und Updates

Neue Versionen der Foto-App (Windows, Linux, später Android) kommen über den BCC-Server zu den Geräten.
Veröffentlichen geht über den Git-Zugang des Servers (Schlüssel eintragen: Verwaltung › SSH):
```bash
ssh bcc-git 'publish-app fotos windows 1.2.0 BCC-Fotos-Setup-1.2.0.exe --name "BCC Fotos" --notes "Was ist neu"' < dist/BCC-Fotos-Setup-1.2.0.exe
```
* Den ganzen Befehl in einfache Anführungszeichen setzen, Texte mit Leerzeichen darin in doppelte.
* Erlaubt sind:
  * android: `.apk`
  * windows: `.exe` oder `.msi`
  * linux: `.AppImage`, `.deb`, `.pkg.tar.zst` (fertiges Arch-Paket) oder `.tar.gz`. Die Startseite zeigt unter
    „Programme für Linux“ von selbst den passenden Befehl zum Installieren
  * browser: `.zip` mit einer Erweiterung für Chromium (`manifest.json` direkt oder in einem Ordner). Der Server unterschreibt sie, installierte Fassungen aktualisieren sich selbst (`docs/browser-sync.md`)
  * firefox: `.xpi`, von Mozilla signiert
* Bis 1 GB. Jede Veröffentlichung braucht eine neue Versionsnummer.
* **Android:** eine **unsignierte** Release-APK hochladen (`app-release-unsigned.apk`). Der Server signiert sie mit dem
  Schlüssel der BCC-App (Container ohne Netz). Das geht nur, wenn der Paketname `de.bccfamilie.<id>` ist
  (Foto-App: `de.bccfamilie.fotos`). Die id `app` ist der BCC-App vorbehalten.
  `versionCode` der App = `code` der Veröffentlichung (erste 1, dann jeweils +1), damit der Update-Vergleich stimmt.
* `--minor` statt `--notes` für eine Kleinigkeit ohne Update-Hinweis.
* Update-Info (die App prüft sie): `https://192.168.178.89/updates/apps/<id>-<platform>.json`
  ```json
  {"app": "fotos", "name": "BCC Fotos", "platform": "windows", "version": "1.2.0", "code": 7,
   "sha256": "…", "size": 48123456, "url": "/apps/fotos/windows/fotos-1.2.0.exe",
   "notes": "Alben teilen mit der Familie", "minor": false, "popupFrom": 7, "published": 1794870000}
  ```
* Die Datei erscheint automatisch auf der Startseite unter „Downloads“.
* Die App prüft `https://192.168.178.89/updates/apps/fotos-<platform>.json` auf Updates.
* Ein Update bietet sie nur an, wenn sowohl `code` als auch `popupFrom` größer sind als ihr eigener `code`. Den eigenen `code` kennt die App aus der Update-Info, die zu ihrer installierten Version gehörte.
* Sie zeigt dabei `notes` an und prüft die SHA-256 der heruntergeladenen Datei.
* **Windows:** Erst ein Klick auf die Benachrichtigung öffnet ein Fenster zum Bestätigen. Nie automatisch installieren.
* **Android:** Popup beim Start.
* Heruntergeladene Installer nach dem Update wieder löschen.

