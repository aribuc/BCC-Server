# Third-party parts

## Included in this repository

| What | Where | License |
|---|---|---|
| Font Inter | `platform/deploy/setup/web/inter.woff2` | [OFL 1.1](platform/deploy/setup/web/inter-LICENSE.txt) |
| Font Google Sans Flex | `mediasorter/assets/fonts/` | [OFL 1.1](mediasorter/assets/fonts/GoogleSansFlex-OFL.txt) |
| Font Noto Sans | `mediasorter/assets/fonts/` | [OFL 1.1](mediasorter/assets/fonts/NotoSans-OFL.txt) |
| Place data from [GeoNames](https://www.geonames.org), converted | `places.bin` in `gallerie/` and `mediasorter/`, `geo.bin` in `platform/web/` | [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/) |
| Symbols from [Lucide](https://lucide.dev), partly from [Feather](https://feathericons.com) | websites, `platform/deploy/setup/web/app.js`, `mediasorter/ui/icons.slint` | [ISC](https://github.com/lucide-icons/lucide/blob/main/LICENSE), [MIT](https://github.com/feathericons/feather/blob/main/LICENSE) |
| Symbols from [Material Icons](https://github.com/google/material-design-icons) | Android apps: symbols of the notifications, of the VPN tile and of the BCC Store; `platform/web/apps/nas/icon/badge.svg` | Apache 2.0 |
| [FFmpeg](https://ffmpeg.org): order of the code tables and the inverse transform (`h263data.c`, `simple_idct`) | `mpeg4.c` in `gallerie/` and `platform/web/` | LGPL 2.1 or later |
| Gradle Wrapper | `gradlew`, `gradle/wrapper/` of the Android apps | Apache 2.0 |

All other pictures, logos, symbols and test films were made for this project.

## AI models

They are not in this repository. The server or MediaSorter downloads them from the page given here when needed.

| Model | What for | License |
|---|---|---|
| [LaMa](https://huggingface.co/Carve/LaMa-ONNX) | Erasing | Apache 2.0 |
| [MODNet](https://huggingface.co/Xenova/modnet) | Blurred background, portrait light | Apache 2.0 |
| [skyseg](https://huggingface.co/voyagerfromeast/skyseg) | Sky | MIT |
| [YuNet](https://huggingface.co/opencv/face_detection_yunet) | Finding faces | MIT |
| [SFace](https://huggingface.co/opencv/face_recognition_sface) | Comparing faces | Apache 2.0 |
| [CLIP](https://huggingface.co/Xenova/clip-vit-base-patch32) | Searching by what is in the picture | MIT |
| [CLIP, multilingual](https://huggingface.co/sentence-transformers/clip-ViT-B-32-multilingual-v1) | Searching by what is in the picture | Apache 2.0 |

## Libraries

They are downloaded while building and are listed in the project files (`package.json`, `build.gradle.kts`, `Cargo.toml`).
Almost all of them have an MIT, BSD, ISC or Apache 2.0 license. Exceptions:

| What | Where | License |
|---|---|---|
| [Slint](https://slint.dev) | MediaSorter | GPL 3.0 (or one of Slint's other licenses) |
| [Mediabunny](https://mediabunny.dev) | NAS website | MPL 2.0 |
| [FFmpeg](https://ffmpeg.org), inside `@mediabunny/ac3` | NAS website | LGPL 2.1 or later |
| [mpg123](https://mpg123.org), inside `mpg123-decoder` | NAS website | LGPL 2.1 |
| [Inter](https://rsms.me/inter/) | websites | OFL 1.1 |

Every finished program brings the license texts of its parts along:

| Program | Where |
|---|---|
| Websites | `/licenses.txt`, also in the menu with your name |
| Android apps | `assets/licenses.txt` in the APK |
| BCC Browser-Sync | `licenses.txt` |
| MediaSorter | folder `licenses` of the program, on Arch Linux `/usr/share/licenses/mediasorter` |

For a new library in an Android app, please add it to that app's `licenses.txt`. The others are put together while building.

## Downloaded by the server itself

| What | License |
|---|---|
| [Caddy](https://caddyserver.com), web server | Apache 2.0 |
| [Vaultwarden](https://github.com/dani-garcia/vaultwarden), password manager | AGPL 3.0 |
| [Home Assistant](https://www.home-assistant.io), smart home | Apache 2.0 |
| [HaGeZi's DNS blocklists](https://github.com/hagezi/dns-blocklists), ad filter | GPL 3.0 |
| [Debian](https://www.debian.org) packages | see `/usr/share/doc/*/copyright` on the server |

Maps: © [OpenStreetMap](https://www.openstreetmap.org/copyright) contributors.

WireGuard is a registered trademark of Jason A. Donenfeld. All trademarks mentioned here belong to their owners. BCC Server is not connected to them.
