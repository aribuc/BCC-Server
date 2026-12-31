# Beispiel-Dateien

| Datei | Gehört nach | Wofür |
|---|---|---|
| [`features`](features) | `/etc/bcc/features` | Welche Teile laufen (Netzlaufwerk, Passwort-Manager, Smart Home, Nachtmodus, DNS-Filter). Normal setzt das der Installer. |
| [`power-schedule.json`](power-schedule.json) | `/etc/bcc/power-schedule.json` | Nachtmodus: wann der Server schläft und aufwacht. `days` = Nächte, 0 = Montag … 6 = Sonntag. Normal stellt man das in der Verwaltung › Strom ein. |

**Keine Beispiele** gibt es für die Schlüssel-Dateien in `/etc/bcc/`
(`*-key`, `*.token`, `nas.key`, `borg-passphrase` …). Die erzeugt der Installer
auf jedem Server neu und zufällig. Sie dürfen nie ins Repo.
