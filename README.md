<div align="center">

# 🏠 BCC Server

**Der eigene Server für zu Hause: Fotos, Dateien und Kalender der Familie.**<br>
Ende-zu-Ende-verschlüsselt, kostenlos, ohne Abo und ohne fremde Cloud.

![Debian 13](https://img.shields.io/badge/Debian-13-A81D33?logo=debian&logoColor=white)
![Python](https://img.shields.io/badge/Server-Python%20·%20FastAPI-3776AB?logo=python&logoColor=white)
![React](https://img.shields.io/badge/Web-React%20·%20Vite-61DAFB?logo=react&logoColor=black)

</div>

## ✨ Was der Server macht

| | |
|---|---|
| 📷 **Fotos** | Bewahrt die Fotos und Videos vom Handy auf. Ansehen, sortieren, teilen und bearbeiten geht im Browser und in der App. |
| 📁 **Dateien** | Eigene Dateien und ein gemeinsamer Familienordner, im Browser und in der App. Gelöschtes liegt 30 Tage im Papierkorb. |
| 📅 **Kalender** | Eigene und gemeinsame Kalender für die ganze Familie |
| 🌐 **Browser-Abgleich** | Gleicht Lesezeichen, Verlauf und offene Tabs zwischen deinen Browsern ab |
| 👨‍👩‍👧 **Konten** | Ein Name und eine PIN pro Person, für alles. Verwaltet wird im Browser. |
| 💾 **Backup** | Sichert jede Nacht verschlüsselt auf eine zweite Platte. Daraus lässt sich der ganze Server wiederherstellen. |

Diese Teile lassen sich an- und ausschalten:

| | |
|---|---|
| 🗄️ **Netzlaufwerk** | Ein gemeinsamer Ordner, der am PC wie eine normale Festplatte erscheint |
| 🔑 **Passwörter** | Passwort-Manager ([Vaultwarden](https://github.com/dani-garcia/vaultwarden)) |
| 💡 **Smart Home** | [Home Assistant](https://www.home-assistant.io) |
| 🌙 **Nachtmodus** | Schaltet sich nachts aus und morgens von selbst wieder ein |
| 🚫 **Werbefilter** | Filtert Werbung und Tracker für Geräte, die ihn als DNS-Server benutzen |

## 🔒 Sicherheit

- **Ende-zu-Ende-verschlüsselt:** Fotos, Dateien und Kalender werden auf deinem Gerät verschlüsselt. Der Server kann sie nicht lesen.
  Wie das geht, steht in [`verschluesselung.md`](platform/docs/verschluesselung.md).
- **Nur zu Hause:** Der Server ist nur im Heimnetz erreichbar und öffnet keinen Port ins Internet.
- **Updates nur mit deinem Ja:** Der Server fragt jede Nacht bei GitHub nach einer neuen Version. Er nimmt nur unterschriebene, und installiert wird erst, wenn du in der Verwaltung zustimmst.

Ausnahme: Was auf dem Netzlaufwerk liegt, kann der Server lesen, sonst könnte es der PC nicht wie eine Festplatte benutzen.
Passwort-Manager und Smart Home sind eigene Programme mit eigenen Regeln.

## 🚀 Einrichten

**[Anleitung mit Bildern](INSTALLATION.md)**

1. Installations-Stick machen und den Computer damit starten
2. QR-Code auf seinem Bildschirm mit dem Handy scannen
3. Ein paar Fragen beantworten, den Rest macht der Server selbst

> [!NOTE]
> Den fertigen Stick gibt es noch nicht zum Herunterladen. Bis dahin geht es [auf einem eigenen Debian 13](INSTALLATION.md#auf-einem-eigenen-debian-13).
> Das Einrichten ist bisher nur auf virtuellen Computern geprüft, noch nicht auf echten.

## 🐞 Etwas geht nicht?

[Fehler melden oder Idee vorschlagen](https://github.com/aribuc/BCC-Server/issues/new/choose). Du brauchst dafür ein kostenloses GitHub-Konto.
Alles dort ist öffentlich, also bitte keine Passwörter, Codes oder privaten Fotos. Eine Sicherheitslücke meldest du bitte [nicht öffentlich](SECURITY.md).

## 🗂️ Was ist wo?

| Ordner | Inhalt |
|---|---|
| [`platform/`](platform/) | Server, Websites, Einrichtung, dazu BCC-App, Kalender, Store und BCC-Sync |
| [`gallerie/`](gallerie/) | BCC Gallerie, die Foto-App für Android |
| [`mediasorter/`](mediasorter/) | MediaSorter, sortiert Fotos am PC |
| [`testserver/`](testserver/) | Test-Server zum Ausprobieren am eigenen PC |

## 📄 Lizenz

[AGPL-3.0](LICENSE): Du darfst alles kostenlos nutzen, ändern und weitergeben. Gibst du eine geänderte Fassung weiter oder bietest sie
anderen als Dienst an, muss auch ihr Code offen sein. Ohne Garantie. Fremde Teile haben eigene Lizenzen: [Fremde Bestandteile](DRITTANBIETER.md)

Copyright © 2026 aribuc

[Weiterentwickeln](ENTWICKELN.md) · [Offene Punkte](TODO.md)
