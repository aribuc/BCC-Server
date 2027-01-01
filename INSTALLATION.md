# Setting up the BCC server

Plug in the stick, scan the QR code, answer a few questions on your phone. The server then sets itself up. You don't need to know anything about Linux.

It takes about half an hour, and the server works on its own for most of that time.

> [!NOTE]
> The setup pages and the apps are in German for now. This guide names the buttons as they appear on the screen, with the English meaning in brackets.

## What you need

- **A computer** that becomes your server: a normal PC, a mini PC or an old laptop (not a Raspberry Pi), ideally with 4 GB of memory or more.
  A laptop is a good choice: it uses little power and already has a screen and a keyboard. You can close the lid afterwards, it keeps running. Leave the charger plugged in.
- **A disk of at least 64 GB** in it. Two are better: an encrypted backup goes to the second one every night.
  With several disks of the same size you can choose a RAID instead: the server goes on running when one of them breaks.
- **A network cable** to the router or **Wi-Fi**. With a cable the server is faster and drops out less often. You don't have to change anything on the router.
- **A screen** for the beginning. You only need a keyboard if the computer does not start from the stick by itself, or for Wi-Fi.
- **A USB stick** of at least 2 GB. It will be erased.
- **A phone** in your home Wi-Fi.

> [!WARNING]
> Everything on the disks you choose in the wizard is erased. It shows you exactly which ones those are and what is on them first.

## 1. Make the stick

> [!NOTE]
> The finished stick is not available for download yet. Until then, use [your own Debian 13](#on-your-own-debian-13).

On any computer, download `bcc-server.iso` from the [releases](https://github.com/aribuc/BCC-Server/releases) (named “Installation stick”).
Plug in the USB stick. Then:

<details open>
<summary><b>Windows</b></summary>

1. Download [Rufus](https://rufus.ie) and open it. You don't have to install it.
2. Choose the stick at the top. Under “Boot selection”, click **Select** and take `bcc-server.iso`.
3. Click **Start**. If Rufus asks for the mode, choose **DD Image**.
4. Wait until it says “Ready”. If Windows then wants to format the stick: **Cancel**.
</details>

<details>
<summary><b>Mac</b></summary>

1. Download [balenaEtcher](https://etcher.balena.io) and open it.
2. **Flash from file** → `bcc-server.iso`. **Select target** → your stick. **Flash!**
3. If the Mac then says it cannot read the stick: **Eject**. That is how it should be.
</details>

<details>
<summary><b>Linux</b></summary>

The same with [balenaEtcher](https://etcher.balena.io). Or with the program “Disks” (GNOME): choose the stick → menu → **Restore Disk Image** → `bcc-server.iso`.
</details>

## 2. Start from the stick

1. Connect the stick, the network cable (if you have one) and the screen to the computer that becomes your server. Then switch it on.
2. If it does not start from the stick: plug in a keyboard, restart and press **F12** several times while it starts (on some computers **F11**, **F8** or **Esc**).
   Choose the stick in the list. You don't have to change any settings of the computer.

<img src="docs/installation-images/1-boot-menu.png" width="400" alt="Boot menu of the stick"> <img src="docs/installation-images/2-qr-code.png" width="400" alt="Screen with the QR code">

The menu starts by itself. After about half a minute there is a QR code on the screen.

**Without a cable**, a list of Wi-Fi networks comes first: choose yours with the arrow keys, **Enter**, type the password, **Enter**. The server remembers it.
Use your normal Wi-Fi, not the guest Wi-Fi. The drivers for most Wi-Fi cards are already on the stick.

## 3. Answer the questions on your phone

Scan the code with the camera. The page opens in the browser. If it says “Not secure”, that is fine here: what you type is encrypted with the
code from the screen.

| | | |
|---|---|---|
| <img src="docs/installation-images/3-hello.png" width="230" alt="Hello, I am your new server"> | <img src="docs/installation-images/4-name.png" width="230" alt="Name and PIN"> | <img src="docs/installation-images/5-disks.png" width="230" alt="Which disk for what"> |
| **Set up as new** or **Restore from a backup** | Your name and your PIN | The suggestion is almost always right |
| <img src="docs/installation-images/6-extras.png" width="230" alt="What should it be able to do"> | <img src="docs/installation-images/7-check.png" width="230" alt="This is what happens now"> | <img src="docs/installation-images/8-running.png" width="230" alt="The server is setting itself up"> |
| You can change this later | Take a moment to read what happens to your disks | Now you can put the phone away |

The computer restarts once along the way. The stick can stay plugged in. If the power goes out, switch it on again: it carries on. The same goes for the network: when it is
back, the setup goes on by itself. You only type your PIN once.

## 4. Keep the emergency sheet safe

At the end the page shows the **emergency sheet**: the backup key, the key of the data disk, the Server-Code, the password of the administration and a password for emergencies.
Print it or save it, but **not on the server**. Without the backup key nobody can open the backup, not even you.

## 5. Connect phones and computers

1. Scan the QR code from the last page, or open `http://` followed by the address of your server in your home Wi-Fi. The address is on the sheet.
2. The page “Connect this device” guides you step by step, matching your device. A green tick shows that it worked. From there you get to the start page.
3. **Android:** Download the BCC Store from the start page, it gets you the other apps. **Windows, Linux, browser:** The programs are there too.
   **iPhone, iPad, Mac:** Open the pages in the browser. On an iPad you can put them on the home screen like an app.
4. **In the Android apps:** tap “QR-Code vom Server scannen” (scan the server's QR code) when you sign in. The QR code is on the last page of the setup, on the emergency sheet and in the administration under “Settings” → “Connect devices”.
5. If an app asks for the **Server-Code** the first time you sign in: it is on the sheet and in the administration under “Settings” → “Connect devices”.

**AI in the photo editor:** After the setup the server loads three AI models in the background (322 MB from huggingface.co). Depending on your internet this takes
a few minutes. Until then “Wegradieren” (erase), “Hintergrund unscharf” (blur background), “Porträtlicht” (portrait light) and “Himmel” (sky) are missing. If the computer has less than 4 GB of memory,
the phone erases by itself instead of the server. In the browser “Wegradieren” is then not available.

You add more people in the administration: `https://<address>:8444`, name `admin`. Its password is on the emergency sheet. The administration then shows an invitation with QR codes
that you can print or show on the screen.

**When you are out:** The server cannot be reached from the internet. With the VPN of your FRITZ!Box you can still get in. The steps are on the start page under
“Reach the server when you are away”.

## Restoring from the backup

If the old server is broken, put the backup disk into the new computer and start it with the stick. Choose **Restore from a backup** and enter the
backup key. Accounts, photos, files, calendars, the password manager and the settings come back. You don't have to connect your devices again as long as the server gets the same
address. The backups on the backup disk are kept, and the new server continues them.

If only the system disk was broken, leave the old disk with your photos in the computer: the server takes it over, and you skip the long copying.

Night mode is off afterwards. Switch it on again in the administration once you have checked that the new computer switches itself on in the morning.

## If something does not work

| Problem | Solution |
|---|---|
| The screen stays black | Restart and choose “Set up with another picture mode” in the menu |
| “No network cable” | Check the cable at the server and the router. It carries on by itself |
| The Wi-Fi list does not come up | Then the server does not know the Wi-Fi card. Use a cable, on a laptop without a socket with a USB network adapter |
| New router or new Wi-Fi password | Connect a screen and a keyboard to the server, sign in with “For emergencies at the server itself” from the emergency sheet, then `sudo bcc-wlan` |
| The phone does not open the page | Is it in your home Wi-Fi, not in the guest Wi-Fi? Switch off mobile data for a moment |
| A disk is missing from the list | Check the cable, then “Search again” |
| “Something did not work” | “Try again”. What is done stays done |
| The power was out | Switch it on and scan the code on the screen again. It carries on where it stopped |
| A disk of the RAID is broken | The administration says so. Put in a new one of at least the same size and run `sudo bash /opt/bcc/src/deploy/setup.sh` at the server, then choose “Replace the broken disk” |
| The backup key is lost | If the old server still runs, the key is in the administration under “Settings”. Otherwise the backup cannot be opened |
| The server suddenly has a different address | Look at the device list of your router. It is best to switch on “always the same address” there |

## Updates

When there is a new version, it is listed in the administration under “Updates”, and you get a message on your phone. Tap “Installieren” (install) and enter
the administration password. The server is then unavailable for a few minutes. If the new version does not start, the old one comes back by itself.
If the power goes out, it carries on the next time it is switched on.

## On your own Debian 13

If you have already installed Debian yourself, start the same wizard like this:

```bash
git clone https://github.com/aribuc/BCC-Server.git bcc
su -c "bash bcc/platform/deploy/setup.sh"
```

The QR code then appears in the terminal. The system disk stays as it is. The finished apps are not included in this copy.

## What has been tested

As of 1 January 2027. Everything ran on virtual computers with a real browser, including restarts and power cuts. Nobody has tried it on a real PC with a real USB stick yet.

| Case | Result |
|---|---|
| The stick starts: SATA, USB and NVMe disks, old and new ways of starting | ✅ works |
| Three disks that already hold Windows, Linux and files | ✅ works |
| Two disks: set up and back up encrypted | ✅ works |
| Without a cable, in a simulated Wi-Fi, including restarts | ✅ works |
| New computer: everything back from the backup, even after a power cut in the middle | ✅ works |
| Only the system disk is broken: new disk, the data stays | ✅ works |
| RAID: a disk breaks, a new one takes its place | 🔄 being tested |
| The backup is damaged | ✅ the server comes back and says that something was broken |
| One disk, power cuts in the middle of the setup | ✅ works, even after six power cuts |
| On your own Debian 13 | ✅ works |
