# Den BCC-Server einrichten

Stick einstecken, QR-Code scannen, ein paar Fragen am Handy beantworten. Danach richtet sich der Server von selbst ein. Linux-Wissen brauchst du nicht.

Du brauchst dafür ungefähr eine halbe Stunde. Davon arbeitet der Server die meiste Zeit allein.

## Was du brauchst

- **Einen Computer**, der dein Server werden soll: ein normaler PC, ein Mini-PC oder ein alter Laptop (kein Raspberry Pi), am besten mit 4 GB Arbeitsspeicher oder mehr.
  Ein Laptop ist eine gute Wahl: Er braucht wenig Strom, und Bildschirm und Tastatur sind schon dran. Du kannst ihn danach zuklappen, er läuft weiter. Lass das Netzteil dran.
- **Eine Platte ab 64 GB** darin. Besser sind zwei: Auf die zweite kommt jede Nacht eine verschlüsselte Sicherung.
- **Ein Netzwerkkabel** zum Router oder **WLAN**. Mit Kabel ist der Server schneller und fällt seltener aus. Am Router musst du nichts einstellen.
- **Einen Bildschirm** für den Anfang. Eine Tastatur brauchst du nur, wenn der Computer nicht von selbst vom Stick startet.
- **Einen USB-Stick** ab 2 GB. Er wird dabei gelöscht.
- **Ein Handy** im WLAN zu Hause.

> [!WARNING]
> Auf den Platten, die du im Assistenten auswählst, wird alles gelöscht. Er zeigt vorher genau, welche das sind und was darauf liegt.

## 1. Stick machen

> [!NOTE]
> Der fertige Stick steht noch nicht zum Herunterladen bereit. Bis dahin geht es [auf einem eigenen Debian 13](#auf-einem-eigenen-debian-13).

Lade an irgendeinem Computer `bcc-server.iso` aus den [Releases](https://github.com/aribuc/BCC-Server/releases) (Name „Installations-Stick“).
Steck den USB-Stick ein. Dann:

<details open>
<summary><b>Windows</b></summary>

1. Lade [Rufus](https://rufus.ie) und öffne es. Installieren musst du es nicht.
2. Oben den Stick auswählen. Bei „Startart“ auf **Auswahl** klicken und `bcc-server.iso` nehmen.
3. Auf **Start** klicken. Fragt Rufus nach dem Modus, nimm **DD-Image**.
4. Warte, bis „Fertig“ dasteht. Will Windows den Stick danach formatieren: **Abbrechen**.
</details>

<details>
<summary><b>Mac</b></summary>

1. Lade [balenaEtcher](https://etcher.balena.io) und öffne es.
2. **Flash from file** → `bcc-server.iso`. **Select target** → dein Stick. **Flash!**
3. Sagt der Mac danach, dass er den Stick nicht lesen kann: **Auswerfen**. Das ist richtig so.
</details>

<details>
<summary><b>Linux</b></summary>

Genauso mit [balenaEtcher](https://etcher.balena.io). Oder mit dem Programm „Laufwerke“ (GNOME): Stick auswählen → Menü → **Laufwerksabbild wiederherstellen** → `bcc-server.iso`.
</details>

## 2. Vom Stick starten

1. Stick, Netzwerkkabel (wenn du eins hast) und Bildschirm an den Computer, der dein Server wird. Dann einschalten.
2. Startet er nicht vom Stick: Tastatur anstecken, neu starten und dabei mehrmals **F12** drücken (bei manchen **F11**, **F8** oder **Esc**).
   In der Liste den Stick wählen. An den Einstellungen des Computers musst du nichts ändern.

<img src="docs/bilder-installation/1-startmenue.png" width="400" alt="Startmenü des Sticks"> <img src="docs/bilder-installation/2-qr-code.png" width="400" alt="Bildschirm mit QR-Code">

Das Menü startet von selbst. Nach etwa einer halben Minute steht ein QR-Code auf dem Bildschirm.

**Ohne Kabel** kommt vorher eine Liste der WLANs: mit den Pfeiltasten deins wählen, **Enter**, Passwort eintippen, **Enter**. Der Server merkt es sich.
Nimm dein normales WLAN, nicht das Gast-WLAN. Die Treiber der meisten WLAN-Karten sind schon auf dem Stick.

## 3. Fragen am Handy beantworten

Scanne den Code mit der Kamera. Die Seite öffnet sich im Browser. Zeigt er „Nicht sicher“ an, ist das hier in Ordnung: Was du eintippst, wird mit dem
Code vom Bildschirm verschlüsselt.

| | | |
|---|---|---|
| <img src="docs/bilder-installation/3-hallo.png" width="230" alt="Hallo, ich bin dein neuer Server"> | <img src="docs/bilder-installation/4-name.png" width="230" alt="Name und PIN"> | <img src="docs/bilder-installation/5-platten.png" width="230" alt="Welche Platte wofür"> |
| **Neu einrichten** oder **Aus Backup wiederherstellen** | Dein Name und deine PIN | Der Vorschlag passt fast immer |
| <img src="docs/bilder-installation/6-extras.png" width="230" alt="Was soll er alles können"> | <img src="docs/bilder-installation/7-pruefen.png" width="230" alt="Das passiert jetzt"> | <img src="docs/bilder-installation/8-laeuft.png" width="230" alt="Der Server richtet sich ein"> |
| Das kannst du später ändern | Lies kurz, was mit deinen Platten passiert | Jetzt darfst du das Handy weglegen |

Der Computer startet dabei einmal neu. Der Stick darf stecken bleiben. Geht zwischendurch der Strom aus, schalte ihn wieder ein: Er macht weiter.

## 4. Notfall-Zettel sichern

Am Ende zeigt die Seite den **Notfall-Zettel**: den Backup-Schlüssel, den Schlüssel der Daten-Platte, den Server-Code, das Passwort der Verwaltung und ein Passwort für Notfälle.
Drucke ihn aus oder speichere ihn, aber **nicht auf dem Server**. Ohne den Backup-Schlüssel kommt niemand mehr an die Sicherung, auch du nicht.

## 5. Handys und Computer verbinden

1. Scanne den QR-Code von der letzten Seite, oder öffne im WLAN zu Hause `http://` und dahinter die Adresse deines Servers. Sie steht auf dem Zettel.
2. Die Seite „Gerät verbinden“ führt dich Schritt für Schritt, passend zu deinem Gerät. Ein grüner Haken zeigt, dass es geklappt hat. Von dort geht es zur Startseite.
3. **Android:** Lade von der Startseite den BCC Store, er holt dir die anderen Apps. **Windows, Linux, Browser:** Die Programme stehen auch dort.
   **iPhone, iPad, Mac:** Öffne die Seiten im Browser. Auf dem iPad kannst du sie wie eine App auf den Home-Bildschirm legen.
4. **In den Android-Apps:** beim Anmelden auf „QR-Code vom Server scannen“ tippen. Der QR-Code steht auf der letzten Seite der Einrichtung, auf dem Notfall-Zettel und in der Verwaltung unter „Einstellungen“ → „Geräte verbinden“.
5. Fragt eine App beim ersten Anmelden nach dem **Server-Code**: Er steht auf dem Zettel und in der Verwaltung unter „Einstellungen“ → „Geräte verbinden“.

**KI im Foto-Editor:** Nach der Einrichtung lädt der Server im Hintergrund drei KI-Modelle (322 MB von huggingface.co), je nach Internet dauert das
ein paar Minuten. Solange fehlen „Wegradieren“, „Hintergrund unscharf“, „Porträtlicht“ und „Himmel“. Hat der Computer weniger als 4 GB Arbeitsspeicher, radiert nicht der
Server, sondern das Handy selbst. Im Browser gibt es „Wegradieren“ dann nicht.

Weitere Personen legst du in der Verwaltung an: `https://<Adresse>:8444`, Name `admin`. Das Passwort dafür steht auf dem Notfall-Zettel. Danach zeigt die Verwaltung eine Einladung mit QR-Codes,
die du ausdrucken oder am Bildschirm zeigen kannst.

**Von unterwegs:** Der Server ist aus dem Internet nicht erreichbar. Mit dem VPN deiner FRITZ!Box kommst du trotzdem hinein, die Schritte stehen auf der Startseite unter
„Von unterwegs auf den Server“.

## Aus dem Backup wiederherstellen

Ist der alte Server kaputt, steck die Backup-Platte in den neuen Computer und starte ihn mit dem Stick. Wähle **Aus Backup wiederherstellen** und gib den
Backup-Schlüssel ein. Konten, Fotos, Dateien, Kalender, Passwort-Manager und Einstellungen kommen zurück. Deine Geräte musst du nicht neu verbinden, solange der Server dieselbe
Adresse bekommt. Die Sicherungen auf der Backup-Platte bleiben erhalten, und der neue Server sichert dort weiter.

War nur die Systemplatte kaputt, lass die alte Platte mit deinen Fotos eingebaut: Der Server übernimmt sie, und du sparst dir das lange Kopieren.

Der Nachtmodus ist danach aus. Schalte ihn in der Verwaltung wieder an, wenn du ausprobiert hast, dass der neue Computer morgens von selbst angeht.

## Wenn etwas nicht klappt

| Problem | Lösung |
|---|---|
| Der Bildschirm bleibt schwarz | Neu starten und im Menü „Einrichten mit anderem Bild“ wählen |
| „Kein Netzwerkkabel“ | Kabel an Server und Router prüfen. Es geht von selbst weiter |
| Die WLAN-Liste kommt nicht | Dann kennt der Server die WLAN-Karte nicht. Nimm ein Kabel, am Laptop ohne Anschluss mit einem USB-Netzwerkadapter |
| Neuer Router oder neues WLAN-Passwort | Bildschirm und Tastatur an den Server, mit „Für Notfälle direkt am Server“ vom Notfall-Zettel anmelden, dann `sudo bcc-wlan` |
| Das Handy öffnet die Seite nicht | Ist es im WLAN zu Hause, nicht im Gast-WLAN? Mobile Daten kurz ausschalten |
| Eine Platte fehlt in der Liste | Kabel prüfen, dann „Noch einmal suchen“ |
| „Da hat etwas nicht geklappt“ | „Noch einmal versuchen“. Was fertig ist, bleibt fertig |
| Der Strom war weg | Einschalten, Code auf dem Bildschirm neu scannen. Es geht dort weiter, wo es aufgehört hat |
| Der Backup-Schlüssel ist weg | Läuft der alte Server noch, steht er in der Verwaltung unter „Einstellungen“. Sonst lässt sich die Sicherung nicht öffnen |
| Der Server hat plötzlich eine andere Adresse | In der Geräteliste des Routers nachsehen. Dort am besten „immer die gleiche Adresse“ einschalten |

## Updates

Gibt es eine neue Version, steht sie in der Verwaltung unter „Updates“, und du bekommst eine Nachricht aufs Handy. Tippe auf „Installieren“ und gib
das Verwaltungs-Passwort ein. Der Server ist dann ein paar Minuten nicht erreichbar. Startet die neue Version nicht, kommt die alte von selbst zurück.
Fällt der Strom aus, macht er beim nächsten Einschalten weiter.

## Auf einem eigenen Debian 13

Wer Debian schon selbst installiert hat, startet denselben Assistenten so:

```bash
git clone https://github.com/aribuc/BCC-Server.git bcc
su -c "bash bcc/platform/deploy/setup.sh"
```

Der QR-Code steht dann im Terminal. Die Systemplatte bleibt, wie sie ist. Die fertigen Apps sind in dieser Kopie nicht enthalten.

## Was ausprobiert ist

Stand 25.12.2026. Alles lief auf nachgebauten Computern mit einem echten Browser, samt Neustarts und Stromausfällen. Auf einem echten PC und mit einem echten USB-Stick hat es noch niemand probiert.

| Fall | Ergebnis |
|---|---|
| Stick startet: SATA-, USB- und NVMe-Platten, altes und neues Startverfahren | ✅ geht |
| Drei Platten, auf denen schon Windows, Linux und Dateien sind | ✅ geht |
| Zwei Platten: einrichten und verschlüsselt sichern | ✅ geht |
| Neuer Computer: alles aus dem Backup zurück, auch nach einem Stromausfall mittendrin | ✅ geht |
| Nur die Systemplatte ist kaputt: neue Platte, die Daten bleiben | ✅ geht |
| Das Backup ist beschädigt | ✅ der Server kommt zurück und sagt dazu, dass etwas kaputt war |
| Eine Platte, Strom weg mitten in der Einrichtung | ✅ geht, auch nach sechs Stromausfällen |
| Auf einem eigenen Debian 13 | ✅ geht |
