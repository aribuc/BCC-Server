# BCC Browser-Sync (Erweiterung für Firefox und Chromium)

Gleicht Lesezeichen, Verlauf (90 Tage) und offene Tabs zwischen den Browsern einer Person ab. Nachfolger des Abgleichs von
BCC Surf. Passwörter gehören nicht dazu (Vaultwarden/Bitwarden), Cookies und Einstellungen gibt kein Browser an Erweiterungen heraus.

| | |
|---|---|
| Code | `web/apps/browser` (Erweiterung), `server/bcc/routes_browser.py` (Server) |
| Bauen | `cd web && BCC_SERVER=https://<NAS>:8443 npm run build:browser` → `dist/browser/{chromium,firefox}` und je ein ZIP (braucht `rsvg-convert`, `python3`) |
| Tests | `npm test` (Zufallstest mit drei Geräten, nachgebautes Firefox/Chromium), `server/tests/test_browser.py` |

**Verschlüsselung.** Beide Schlüssel kommen per HKDF aus dem eigenen Speicher-Schlüssel (`own:<person>`): `bcc-browser-v1` für die Einträge
(AES-GCM, Zusatzdaten `browser:<id>`), `bcc-browser-id-v1` für die Kennungen im Verlauf (HMAC der Adresse). Der Server sieht die Art eines Eintrags
(`b:` Lesezeichen, `h:` Verlauf, `t:` Tabs), eine Kennung, die ungefähre Größe und die Zeit. Der Hauptschlüssel wird nach dem Freigeben
wieder gelöscht, im Browser bleiben nur diese beiden Schlüssel, nicht auslesbar in IndexedDB.

**Anmeldung.** SRP mit `app: "browser"`. Diese Sitzung darf nur `/api/browser/*`, `/api/keys/me`, Schlüssel eintragen und koppeln. Keine Dateien.

**Schnittstelle.** `GET /api/browser/changes?since=N` (Änderungen seit N), `POST /api/browser/push` (`base` = bekannte Nummer des Eintrags, sonst Konflikt),
`GET /api/browser/key`, `DELETE /api/browser` (alles löschen, neue `epoch`: andere Geräte fragen, bevor sie neu hochladen), `POST /api/browser/logout`.

**Regeln beim Abgleich.** Es wird nie auf Browser-Ereignisse vertraut, sondern mit dem Stand vom letzten Mal verglichen. Beide haben geändert: das Gerät,
das gerade abgleicht, gewinnt. Geändert schlägt gelöscht. Fehlen auf einmal über 30 % (mindestens 16) der Lesezeichen, fragt die Erweiterung erst.
Chromium kann Besuchen keine Uhrzeit geben: Dort kommen nur Besuche der letzten 24 Stunden in den Browser-Verlauf, alle stehen auf der Seite der Erweiterung.

**Offene Tabs (seit 1.1.0, `tabs.ts` = Regeln, `open.ts` = Browser).** Beim Start des Browsers öffnen sich die Tabs der anderen Geräte im Hintergrund
(höchstens 30, abschaltbar). Welche Start-Einstellung gilt, verrät kein Browser: Die Erweiterung wartet, bis die Tabs ruhig sind, und vergleicht sie mit der
letzten Sitzung. Kam die zurück, holt sie die zuletzt auf einem anderen Gerät angesehene Seite nach vorn. Jeder Tab trägt den Zeitpunkt, zu dem jemand
dorthin ging (`o`); wer ihn danach hier geschlossen hat, bekommt ihn nicht wieder. Geschlossen wird auf anderen Geräten nie etwas. Läuft der Browser schon,
springt nichts auf. Der Start wird doppelt erkannt: `onStartup` und „keiner der alten Tabs ist mehr da“.

**Unterwegs.** Die Erweiterung hat kein eigenes VPN: Dafür müsste ein Port der FRITZ!Box offen sein oder ein Hilfsprogramm auf jeden PC (beides vom Nutzer
am 21.12.2026 abgelehnt). Sie gleicht ab, sobald das NAS erreichbar ist, also zu Hause oder mit dem WireGuard-VPN der FRITZ!Box im Betriebssystem.

**Verteilen und Updates (seit 1.2.0).** `publish-app browser-sync browser <version> BCC-Browser-Sync-<version>-chromium.zip`, die Version muss die aus dem
Manifest sein und höher als die letzte. Das Werkzeug (`deploy/bcc-app-publish`) unterschreibt die Erweiterung und legt ab:

| Datei auf dem Server | Zweck |
|---|---|
| `/apps/browser-sync/browser/browser-sync-<v>.crx` | unterschriebenes Paket für den PC |
| `/apps/browser-sync/browser/browser-sync-<v>-android.zip` | dasselbe Paket unter einem gewöhnlichen Namen, denn ein `.crx` von einer Webseite weist der Browser ab |
| `/apps/browser-sync/browser/browser-sync-<v>.zip` | zum Laden von Hand (Chrome und Edge), gleiche Kennung durch `key` im Manifest |
| `/updates/browser/browser-sync.xml` | Liste, die der Browser selbst abfragt (`update_url` im Manifest) |
| `/updates/apps/browser-sync-browser.json` | liest die Erweiterung für ihre Zeile „Version …“ und die Startseite |

Der Browser schaut beim Start und etwa alle fünf Stunden nach, die Erweiterung zusätzlich einmal pro Stunde beim Abgleich (`update.ts`) und stößt ihn dann an.
Eingebaut wird, sobald die Erweiterung gerade nichts tut und keine ihrer Seiten offen ist (gemessen: nach 30 bis 50 Sekunden). Anmeldung, Schlüssel und
Einstellungen bleiben. Beschädigte, fremd unterschriebene und ältere Pakete lehnt der Browser ab. Braucht eine neue Fassung **mehr Rechte** (`permissions`),
schaltet der Browser sie ab, bis die Person zustimmt: nur erweitern, wenn es sein muss.

**Der Schlüssel** entsteht beim ersten Veröffentlichen in `/var/lib/bcc-deploy/keys/browser/browser-sync.pem` und liegt wie der Schlüssel der App im
verschlüsselten Backup. Aus ihm folgt die Kennung der Erweiterung, und an der hängt alles Gespeicherte. Er wird nie ersetzt: Fehlt er, bricht das Werkzeug ab,
dann muss er aus der Sicherung zurück. Bekommt der Server eine andere Adresse, fragen installierte Fassungen weiter bei der alten; nach dem neuen Anmelden zeigt ihr
Fenster den Weg zur neuen, die man einmal darüber installiert.

**Einmal installieren am PC.** Helium, Chromium, Brave, Vivaldi: `.crx` mit „Link speichern unter …“ speichern, `chrome://extensions` → Entwicklermodus →
Datei hineinziehen, am einfachsten aus der Download-Liste des Browsers (Anleitung: Startseite `#erweiterung`). Danach darf der Entwicklermodus wieder aus. Ein
Klick auf den Link reicht nicht: Von Webseiten nimmt Chromium nur Pakete aus dem Store (`CRX_REQUIRED_PROOF_MISSING`) und löscht die Datei wieder. Das
entscheidet es nach der Endung `.crx`, deshalb hilft auch kein anderer Dateityp und kein Download aus JavaScript (alles in Helium ausprobiert).
Unter Linux geht es auch mit einer kleinen Datei, dann ist sie nach dem nächsten Start da (nimmt man die Datei wieder weg, entfernt der Browser die Erweiterung):
```bash
D="$HOME/.config/net.imput.helium/External Extensions"      # Chromium: ~/.config/chromium/…
mkdir -p "$D" && echo '{"external_update_url": "https://192.168.178.89/updates/browser/browser-sync.xml"}' > "$D/<Kennung>.json"
```
Die Kennung steht als `id` in `/updates/apps/browser-sync-browser.json`. Chrome und Edge behalten unter Windows und macOS nur Erweiterungen aus ihrem eigenen
Store. Dort bleibt es beim Laden von Hand (der Entwicklermodus muss an bleiben), und das Fenster der Erweiterung sagt, wenn es eine neue gibt.

**Wechsel von 1.1 und älter.** Diese Fassungen haben eine andere Kennung, für den Browser sind es zwei Erweiterungen. Reihenfolge: neue installieren, anmelden,
alte entfernen. Solange beide da sind, bekommt die alte vom Server 410 und macht Pause (`_active` in `routes_browser.py`: gleiche Person, gleiche Geräteadresse,
in der letzten Viertelstunde benutzt), sonst stünde jedes neue Lesezeichen doppelt da. Zu erkennen ist die neue daran, dass sie ihre Version nennt (`changes?v=`).
Sie zeigt dann den Hinweis, dass man die alte entfernen kann, und öffnet beim nächsten Start nicht noch einmal alle Tabs der anderen Geräte.

**Android.** Chrome nimmt auf dem Handy keine Erweiterungen, Firefox gibt ihnen dort weder Lesezeichen noch Verlauf. Es geht mit Titanium
(`io.github.jqssun.helium`, Chromium): Erweiterungen → Titanium → Optionen → „Install from file“ mit der `-android.zip`. Titanium erkennt am Inhalt das
unterschriebene Paket und lässt es, wie es ist: gleiche Kennung, die Anmeldung bleibt. Ein gewöhnliches ZIP unterschreibt es jedes Mal mit einem neuen
Schlüssel, deshalb musste man sich bis 1.1 nach jeder neuen Version neu anmelden. Der Updater von Chromium läuft laut Quellcode auch dort. Tut er es nicht,
steht nach einem Tag in der Zeile mit der Version „installieren“; aus einer Seite der Erweiterung heraus nimmt Titanium das `.crx` direkt.

**Firefox (vorbereitet).** Firefox nimmt dauerhaft nur Erweiterungen, die Mozilla signiert hat. Dafür braucht es ein kostenloses Konto auf addons.mozilla.org,
„nicht gelistet“ reicht. Dann: mit `BCC_SERVER` bauen (die Adresse für Updates kommt ins Manifest), `dist/browser/BCC-Browser-Sync-<version>-firefox.zip` dort signieren
lassen, die `.xpi` mit `publish-app browser-sync firefox <version> <datei>.xpi` veröffentlichen. Die Startseite zeigt dann einen Knopf dafür, spätere Versionen
holt Firefox selbst (`/updates/browser/browser-sync-firefox.json`). Firefox muss dem BCC-Zertifikat vertrauen; Nightly und Developer Edition verlangen für Updates ein
öffentliches (`extensions.update.requireBuiltInCerts`), das normale Firefox nicht. Ohne Signatur geht es nur bis zum nächsten Neustart (`about:debugging`).
