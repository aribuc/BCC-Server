# Server-Code

Jeder BCC-Server hat eine eigene Zertifizierungsstelle. Damit eine App weiß, dass sie mit dem richtigen Server spricht, fragt sie beim ersten
Anmelden an einem neuen Server nach seinem **Server-Code**, zum Beispiel `Y0HF-PZ1V-WJ9V-XVYB`.

- Berechnung: die ersten 80 Bit von SHA-256 über das Root-Zertifikat (DER), als 16 Zeichen aus `0123456789ABCDEFGHJKMNPQRSTVWXYZ`, in Vierergruppen.
  Es zählen nur die Zeichen: Bindestriche, Leerzeichen und Kleinschreibung sind egal.
- Er ist kein Geheimnis. Er verrät nichts über die Daten, sondern beweist nur, welcher Server antwortet.
- **QR-Code:** Die Verwaltung zeigt Adresse und Code zusammen als QR-Code mit dem Text `bccserver:<Adresse>/<Server-Code>`, zum Beispiel
  `bccserver:192.168.1.20/Y0HF-PZ1V-WJ9V-XVYB`. Wer ihn beim Anmelden scannt, muss beides nicht eintippen. Die App vergleicht den Code
  genauso mit dem Zertifikat. Das können die Gallerie (ab 1.0.43, `data/ServerCode.kt`), der Kalender
  (ab 1.0.13), der Store (ab 1.0.6) und die BCC-App (`NewServer.kt`, in allen dreien dieselbe Datei).
- Er steht auf dem Notfall-Zettel und in der Verwaltung unter „Einstellungen“ → „Geräte verbinden“.
- Er bleibt gleich, auch nach „Aus Backup wiederherstellen“, weil das Zertifikat mit gesichert wird.

Im Code: `server_code()` in `deploy/setup/machine.py` und `server/bcc/routes_admin.py` (beide müssen dasselbe liefern, siehe `server/tests/test_server_code.py`).
