# Third-party parts

## Included in this repository

| What | Where | License |
|---|---|---|
| Font Inter | `platform/deploy/setup/web/inter.woff2` | [OFL 1.1](platform/deploy/setup/web/inter-LICENSE.txt) |
| Font Google Sans Flex | `mediasorter/assets/fonts/` | [OFL 1.1](mediasorter/assets/fonts/GoogleSansFlex-OFL.txt) |
| Font Noto Sans | `mediasorter/assets/fonts/` | [OFL 1.1](mediasorter/assets/fonts/NotoSans-OFL.txt) |
| Place data from [GeoNames](https://www.geonames.org), converted | `places.bin` in `gallerie/` and `mediasorter/`, `geo.bin` in `platform/web/` | [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/) |
| Gradle Wrapper | `gradlew`, `gradle/wrapper/` of the Android apps | Apache 2.0 |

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

They are downloaded while building and are listed in the project files (`requirements.txt`, `package.json`, `build.gradle.kts`, `Cargo.toml`).
Almost all of them have an MIT, BSD, ISC or Apache 2.0 license. Exceptions:

| What | Where | License |
|---|---|---|
| [Slint](https://slint.dev) | MediaSorter | GPL 3.0 (or one of Slint's other licenses) |
| [Mediabunny](https://mediabunny.dev) | NAS website | MPL 2.0 |

Maps: © [OpenStreetMap](https://www.openstreetmap.org/copyright) contributors.

Trademarks mentioned here belong to their owners. BCC Server is not connected to them.
