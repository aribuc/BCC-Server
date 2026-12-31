# 🧪 Test-Server

Ein vollständiger BCC-Server zum Ausprobieren, nur auf dem eigenen PC (`127.0.0.1`). Er benutzt den echten Server-Code aus
`platform/server`, aber ausgedachte Konten und eigene Daten. Mit einem echten BCC-Server spricht er nie.

**Dabei:** Anmeldung, verschlüsselter Speicher, Fotos-Sicherung, KI-Radierer, KI-Modelle, App-Updates, Websites (Fotos/NAS, Verwaltung, Startseite).
**Nicht dabei:** echte Root-Befehle (Neustart, Festplatten, Samba; die Verwaltung bekommt dafür Platzhalter), VPN, Passwort-Manager.

## Was man braucht
- Linux mit Python (getestet mit 3.14)
- Node.js (nur für die Websites)
- Android SDK mit Emulator und dem Abbild `system-images;android-36;google_apis;x86_64` (nur für das Test-Handy).
  Der Pfad steht in `gallerie/local.properties`.
- Etwa 600 MB Platz. Der Radierer braucht beim Arbeiten ungefähr 1 GB Arbeitsspeicher.

## Einrichten (einmal)
```bash
testserver/einrichten.sh
```
Lädt die Python-Pakete, zwei KI-Modelle (234 MB, Prüfsumme wird kontrolliert) und baut die Websites. Alles landet in `testserver/venv`
und `testserver/daten`, nichts davon kommt ins Repo. Nach einer Änderung an den Websites: `testserver/einrichten.sh --webs`.

| Modell | Wofür | Quelle | Lizenz |
|---|---|---|---|
| LaMa (`lama_fp32.onnx`) | Radierer, läuft auf dem Server | huggingface.co/Carve/LaMa-ONNX | Apache-2.0 |
| MODNet (`onnx/model.onnx`) | Hintergrund unscharf, läuft auf dem Handy | huggingface.co/Xenova/modnet | Apache-2.0 |

## Starten
```bash
testserver/venv/bin/python testserver/run.py
```
Er zeigt Adressen, Konten und den **Server-Code** an. Beenden mit Strg+C. Mit `--neu` sind vorher alle Fotos und Anmeldungen weg.
Mit `--ohne-radierer` verhält er sich wie ein schwacher Server, der nicht radieren kann: Dann radiert das Handy selbst.
Die Konten `testa`, `testb` und `admin` samt Passwort stehen oben in `run.py`.

Im Browser kommt eine Warnung, weil er das Zertifikat des Test-Servers nicht kennt. Bei `127.0.0.1` darf man sie übergehen.

## Test-Handy
```bash
testserver/emulator.sh --fenster
```
Legt beim ersten Mal das Handy `Gallerie_Test` an. Es erreicht den Test-Server, aber **nichts im Heimnetz** (`192.168.x.x`, `172.16.x.x` bis `172.31.x.x`): Das sperrt das Skript,
bevor die App startet, damit beim Ausprobieren nichts bei einem echten Server landet.

App bauen und installieren:
```bash
cd gallerie && ./gradlew assembleDebug && adb -s emulator-5580 install -r app/build/outputs/apk/debug/app-debug.apk
```
In der App als Adresse `127.0.0.1` eintragen, mit einem Testkonto anmelden und den Server-Code eingeben.
Oder den QR-Code scannen: In der Verwaltung unter „Einstellungen“ → „Geräte verbinden“ ein Bildschirmfoto davon machen und das
Test-Handy damit als Kamerabild starten: `testserver/emulator.sh --fenster -camera-back imagefile:/pfad/qr.png`
Beenden: `adb -s emulator-5580 emu kill`

## Update ausprobieren
```bash
testserver/update.sh neue-app.apk "Was ist neu"
```
Die App bietet es beim nächsten Start an, wenn `versionCode` höher ist als bei der installierten.
