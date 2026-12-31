# 🛠️ Weiterentwickeln

## Bauen

| Teil | Was man braucht | Befehl |
|---|---|---|
| Server (`platform/server`) | Python 3.13 | Tests: `python -m pytest` |
| Websites (`platform/web`) | Node.js 22 | `npm install && npm run build`, Tests: `npm test` |
| Android-Apps (`gallerie`, `platform/android`, `platform/calendar-android`, `platform/store-android`) | JDK 21, Android SDK 36 | `./gradlew assembleRelease testDebugUnitTest` |
| MediaSorter (`mediasorter`) | Rust, unter Windows dazu die Visual Studio Build Tools (C++) | `cargo build --release` |
| BCC-Sync (`platform/windows`) | .NET SDK, NSIS | siehe `.github/workflows/bcc-sync.yml` |

Android braucht den Pfad zum SDK in `local.properties` (Vorlage: `local.properties.example`).

MediaSorter unter Linux:
- Tests: `cargo test --features ort/load-dynamic --lib --test farben`. Zwei Tests brauchen die `onnxruntime.dll` und scheitern hier.
- Ansehen ohne Fenster: `MS_HARNESS=skript.txt MS_HARNESS_THEME=dark target/debug/media-sorter <Ordner>` macht Bildschirmfotos
  (Befehle in `src/harness.rs`).

## Ausprobieren

In `testserver/` gibt es einen vollständigen Test-Server für den eigenen PC, mit Websites, KI-Radierer und einem Test-Handy, das nicht
ins Heimnetz kommt: [`testserver/LIESMICH.md`](testserver/LIESMICH.md).

Der Lauf „Server-Stick“ auf GitHub baut den Installations-Stick und richtet damit virtuelle Computer komplett ein.

## Regeln

- Alles Persönliche ist Ende-zu-Ende-verschlüsselt, ohne Hintertür ([Verschlüsselung](platform/docs/verschluesselung.md)).
- Nichts ins Internet öffnen.
- Keine festen Adressen: Der Server findet seine Adresse selbst (`platform/deploy/net.sh`), die Apps fragen beim Anmelden danach.
  `192.168.178.89` in den Dateien ist ein Platzhalter, den die Einrichtung ersetzt.
- `platform/deploy/install.sh` muss man jederzeit noch einmal starten können.
- Texte für Nutzer auf Deutsch, Code-Kommentare auf Englisch, Shell-Skripte mit LF.

Eigene Apps anbinden: [`platform/docs/eigene-apps.md`](platform/docs/eigene-apps.md)

## Ein Server-Update herausgeben

Die Server nehmen nur Updates an, die mit dem Schlüssel des Besitzers unterschrieben sind. Er liegt nur auf seinem Computer, nie auf GitHub.

1. **Einmal:** `bash platform/deploy/update-release.sh schluessel`, danach `platform/deploy/update-signers` committen. Den Schlüssel auf einen USB-Stick
   kopieren: Ohne ihn bekommen eingerichtete Server keine Updates mehr.
2. Alles hochladen und den Lauf „Server-Stick“ auf GitHub abwarten.
3. `bash platform/deploy/update-release.sh test "Was ist neu"` bietet es nur Test-Servern an. Ein Test-Server ist jeder, auf dem es die Datei
   `/etc/bcc/update-test` gibt (`sudo touch /etc/bcc/update-test`).
4. Läuft es dort: `bash platform/deploy/update-release.sh alle` gibt genau dieses Paket für alle frei.

Damit der Weg zurück immer klappt, darf ein Update die Datenbank nur ergänzen (neue Tabellen und Spalten), nichts umbenennen oder löschen. Der Ablauf steht in
`platform/deploy/bcc-dev` (`cmd_update_check`, `job_update`), die Tests in `platform/server/tests/test_updates.py`.
