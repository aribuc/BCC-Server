# BCC Browser-Sync (extension for Firefox and Chromium)

Keeps bookmarks, history (90 days) and open tabs the same in all browsers of a person. Successor of the sync in
BCC Surf. Passwords are not part of it (Vaultwarden/Bitwarden), and no browser hands cookies and settings to extensions.

| | |
|---|---|
| Code | `web/apps/browser` (extension), `server/bcc/routes_browser.py` (server) |
| Building | `cd web && BCC_SERVER=https://<NAS>:8443 npm run build:browser` → `dist/browser/{chromium,firefox}` and one ZIP each (needs `rsvg-convert`, `python3`) |
| Tests | `npm test` (random test with three devices, imitated Firefox/Chromium), `server/tests/test_browser.py` |

**Encryption.** Both keys are derived with HKDF from the person's own storage key (`own:<person>`): `bcc-browser-v1` for the entries
(AES-GCM, additional data `browser:<id>`), `bcc-browser-id-v1` for the ids in the history (HMAC of the address). The server sees the kind of an entry
(`b:` bookmarks, `h:` history, `t:` tabs), an id, the rough size and the time. The master key is deleted again after the approval,
only these two keys stay in the browser, in IndexedDB and not readable.

**Sign-in.** SRP with `app: "browser"`. This session may only use `/api/browser/*`, `/api/keys/me`, register keys and pair. No files.

**Interface.** `GET /api/browser/changes?since=N` (changes since N), `POST /api/browser/push` (`base` = known number of the entry, otherwise a conflict),
`GET /api/browser/key`, `DELETE /api/browser` (delete everything, new `epoch`: other devices ask before they upload again), `POST /api/browser/logout`.

**Rules for syncing.** It never relies on browser events but compares with the state of the last time. Both changed something: the device
that is syncing right now wins. Changed beats deleted. If more than 30 % of the bookmarks (at least 16) are suddenly missing, the extension asks first.
Chromium cannot give visits a time: only visits of the last 24 hours go into the browser history there, all of them are on the page of the extension.

**Open tabs (since 1.1.0, `tabs.ts` = rules, `open.ts` = browser).** When the browser starts, the tabs of the other devices open in the background
(30 at most, can be switched off). No browser tells which start setting is used: the extension waits until the tabs are quiet and compares them with the
last session. If that one came back, it brings the page that was last looked at on another device to the front. Every tab carries the time at which somebody
went there (`o`); whoever closed it here after that does not get it again. Nothing is ever closed on other devices. If the browser is already running,
nothing pops up. The start is detected in two ways: `onStartup` and “none of the old tabs is there any more”.

**On the go.** The extension has no VPN of its own: that would need an open port on the FRITZ!Box or a helper program on every PC (both decided against
on 21 December 2026). It syncs as soon as the NAS can be reached, so at home or with the WireGuard VPN of the FRITZ!Box in the operating system.

**Distribution and updates (since 1.2.0).** `publish-app browser-sync browser <version> BCC-Browser-Sync-<version>-chromium.zip`, the version has to be the one in the
manifest and higher than the last one. The tool (`deploy/bcc-app-publish`) signs the extension and stores:

| File on the server | Purpose |
|---|---|
| `/apps/browser-sync/browser/browser-sync-<v>.crx` | signed package for the PC |
| `/apps/browser-sync/browser/browser-sync-<v>-android.zip` | the same package under an ordinary name, because the browser refuses a `.crx` from a web page |
| `/apps/browser-sync/browser/browser-sync-<v>.zip` | to load by hand (Chrome and Edge), same id because of `key` in the manifest |
| `/updates/browser/browser-sync.xml` | list that the browser asks for by itself (`update_url` in the manifest) |
| `/updates/apps/browser-sync-browser.json` | read by the extension for its version line, and by the start page |

The browser checks when it starts and about every five hours, the extension also once an hour while syncing (`update.ts`) and then nudges the browser.
The update is installed as soon as the extension is not doing anything and none of its pages is open (measured: after 30 to 50 seconds). Sign-in, keys and
settings stay. The browser refuses packages that are damaged, signed by someone else or older. If a new version needs **more rights** (`permissions`),
the browser switches it off until the person agrees: only extend them if it has to be.

**The key** is created with the first release in `/var/lib/bcc-deploy/keys/browser/browser-sync.pem` and is in the encrypted backup, like the key of the
app. The id of the extension follows from it, and everything that is stored depends on that id. It is never replaced: if it is missing, the tool stops,
and it has to come back from the backup. If the server gets a different address, installed versions keep asking the old one; after signing in again their
window shows the way to the new version, which is installed over the old one once.

**Installing it once on a PC.** Helium, Chromium, Brave, Vivaldi: save the `.crx` with “Save link as …”, `chrome://extensions` → developer mode →
drag the file in, easiest from the download list of the browser (guide: start page `#erweiterung`). After that developer mode may be switched off again. A
click on the link is not enough: from web pages Chromium only takes packages from the store (`CRX_REQUIRED_PROOF_MISSING`) and deletes the file again. It
decides that by the ending `.crx`, so a different file type or a download from JavaScript does not help either (all tried in Helium).
On Linux it also works with a small file, then the extension is there after the next start (if the file is removed again, the browser removes the extension):
```bash
D="$HOME/.config/net.imput.helium/External Extensions"      # Chromium: ~/.config/chromium/…
mkdir -p "$D" && echo '{"external_update_url": "https://192.168.178.89/updates/browser/browser-sync.xml"}' > "$D/<id>.json"
```
The id is `id` in `/updates/apps/browser-sync-browser.json`. On Windows and macOS, Chrome and Edge only keep extensions from their own
store. There it stays with loading by hand (developer mode has to stay on), and the window of the extension says when there is a new one.

**Changing from 1.1 and older.** Those versions have a different id, for the browser they are two extensions. Order: install the new one, sign in,
remove the old one. As long as both are there, the server answers the old one with 410 and it pauses (`_active` in `routes_browser.py`: same person, same device address,
used in the last quarter of an hour), otherwise every new bookmark would be there twice. The new one can be told by the fact that it names its version (`changes?v=`).
It then shows the note that the old one can be removed, and does not open all tabs of the other devices again at the next start.

**Android.** Chrome takes no extensions on phones, and Firefox gives them neither bookmarks nor history there. It works with Titanium
(`io.github.jqssun.helium`, Chromium): extensions → Titanium → options → “Install from file” with the `-android.zip`. Titanium recognises the
signed package by its content and leaves it as it is: same id, the sign-in stays. It signs an ordinary ZIP with a new key
every time, which is why up to 1.1 you had to sign in again after every new version. According to the source code Chromium's updater runs there too. If it does not,
the line with the version says “installieren” (install) after a day; from a page of the extension Titanium takes the `.crx` directly.

**Firefox (prepared).** Firefox only keeps extensions that Mozilla has signed. That needs a free account on addons.mozilla.org,
“unlisted” is enough. Then: build with `BCC_SERVER` (the address for updates goes into the manifest), have `dist/browser/BCC-Browser-Sync-<version>-firefox.zip` signed
there, publish the `.xpi` with `publish-app browser-sync firefox <version> <file>.xpi`. The start page then shows a button for it, Firefox gets later versions
by itself (`/updates/browser/browser-sync-firefox.json`). Firefox has to trust the BCC certificate; Nightly and Developer Edition require a
public one for updates (`extensions.update.requireBuiltInCerts`), the normal Firefox does not. Without a signature it only works until the next restart (`about:debugging`).
