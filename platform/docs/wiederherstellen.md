# Aus dem Backup wiederherstellen

Der einfache Weg: neuen Computer mit dem Installations-Stick starten, „Aus Backup wiederherstellen“ wählen, Backup-Schlüssel eingeben.
Dahinter steckt `deploy/setup/restore.py`. Der Assistent ruft es über `restore.sh` auf, der Schlüssel kommt immer über die Standardeingabe.

| Aufruf | Antwort |
|---|---|
| `find` | JSON-Liste der Backups an diesem Computer: `id`, Platte, `last` (letzte Sicherung), `nas` (alte Daten-Platte, falls sie noch da ist) |
| `check --source ID` | JSON: `ok`, sonst `error`; dazu `versions` mit `name`, `time`, `size` und `needed` (so groß muss die neue Platte mindestens sein) |
| `run --source ID --version NAME\|latest --nas new\|keep` | Zeilen `PROGRESS <Prozent> <Text>`, `INFO <Hinweis>`, `ERROR <Grund>` |

**Was zurückkommt:** Konten und PINs, Dateien und Fotos (weiter verschlüsselt), Familienordner, Kalender, Passwort-Manager, Smart Home, Passwörter
des Netzlaufwerks, Schlüssel und Zertifikate, die Einstellungen aus der Verwaltung. Die Apps vertrauen dem neuen Server deshalb sofort.

**Was neu ist:** Debian selbst, die Adresse im Heimnetz (gibt der Router), der Schlüssel der neuen Daten-Platte. Der Nachtmodus bleibt aus, bis jemand
das Aufwachen auf dem neuen Computer ausprobiert hat.

**Sicher bleibt es so:** Die Backup-Platte wird nur gelesen. Alles wird erst daneben gesammelt und am Ende an seinen Platz gelegt. Geht der Strom aus,
macht derselbe Aufruf weiter. Ein Server, der schon benutzt wird, wird nie überschrieben. Ist im Backup eine Datei beschädigt, kommt der Rest trotzdem
zurück, und am Ende steht da, was fehlt.
