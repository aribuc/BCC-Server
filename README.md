<div align="center">

# 🏠 BCC Server

**Your own server at home: photos, files and calendars for the whole family.**<br>
End-to-end encrypted, free, no subscription and no one else's cloud.

![Debian 13](https://img.shields.io/badge/Debian-13-A81D33?logo=debian&logoColor=white)
![Python](https://img.shields.io/badge/Server-Python%20·%20FastAPI-3776AB?logo=python&logoColor=white)
![React](https://img.shields.io/badge/Web-React%20·%20Vite-61DAFB?logo=react&logoColor=black)

</div>

## ✨ What the server does

| | |
|---|---|
| 📷 **Photos** | Keeps the photos and videos from your phone. View, sort, share and edit them in the browser and in the app. |
| 📁 **Files** | Your own files and a shared family folder, in the browser and in the app. Deleted files stay in the bin for 30 days. |
| 📅 **Calendar** | Private and shared calendars for the whole family |
| 🌐 **Browser sync** | Keeps bookmarks, history and open tabs the same in all your browsers |
| 👨‍👩‍👧 **Accounts** | One name and one PIN per person, for everything. Managed in the browser. |
| 💾 **Backup** | Saves everything to a second disk every night, encrypted. The whole server can be restored from it. |

These parts can be switched on and off:

| | |
|---|---|
| 🗄️ **Network drive** | A shared folder that shows up on a PC like a normal disk |
| 🔑 **Passwords** | Password manager ([Vaultwarden](https://github.com/dani-garcia/vaultwarden)) |
| 💡 **Smart home** | [Home Assistant](https://www.home-assistant.io) |
| 🌙 **Night mode** | Switches itself off at night and on again in the morning |
| 🚫 **Ad filter** | Filters ads and trackers for devices that use the server as their DNS server |

## 🔒 Security

- **End-to-end encrypted:** Photos, files and calendars are encrypted on your device. The server cannot read them.
  How it works: [`encryption.md`](platform/docs/encryption.md).
- **Only at home:** The server can only be reached in your home network and opens no port to the internet.
- **Updates only with your yes:** Every night the server asks GitHub for a new version. It only accepts signed ones, and nothing is installed until you agree in the administration.

One exception: the server can read what is on the network drive, otherwise a PC could not use it like a disk.
The password manager and the smart home are separate programs with their own rules.

## 🚀 Setting it up

**[Guide with pictures](INSTALLATION.md)**

1. Make the installation stick and start the computer with it
2. Scan the QR code on its screen with your phone
3. Answer a few questions, the server does the rest

> [!NOTE]
> The finished stick is not available for download yet. Until then, use [your own Debian 13](INSTALLATION.md#on-your-own-debian-13).
> So far the setup has only been tested on virtual computers, not on real ones.
>
> The setup pages and the apps are in German for now.

## 🐞 Something not working?

[Report a bug or suggest an idea](https://github.com/aribuc/BCC-Server/issues/new/choose). You need a free GitHub account for that.
Everything there is public, so please no passwords, codes or private photos. Please report a security hole [privately](SECURITY.md).

## 🗂️ What is where?

| Folder | Contents |
|---|---|
| [`platform/`](platform/) | Server, websites and setup, plus the BCC app, Calendar, Store and BCC-Sync |
| [`gallerie/`](gallerie/) | BCC Gallerie, the photo app for Android |
| [`mediasorter/`](mediasorter/) | MediaSorter, sorts photos on a PC |
| [`testserver/`](testserver/) | Test server to try things out on your own PC |

## 📄 License

[AGPL-3.0](LICENSE): You may use, change and share everything for free. If you pass on a changed version or offer it to others
as a service, its code has to be open too. No warranty. Third-party parts have their own licenses: [Third-party parts](THIRD_PARTY.md)

Copyright © 2026 aribuc

[Contributing](CONTRIBUTING.md) · [Open tasks](TODO.md)
