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
