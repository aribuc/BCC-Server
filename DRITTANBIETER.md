# Fremde Bestandteile

## Im Repo enthalten

| Was | Wo | Lizenz |
|---|---|---|
| Schrift Inter | `platform/deploy/setup/web/inter.woff2` | [OFL 1.1](platform/deploy/setup/web/inter-LICENSE.txt) |
| Schrift Google Sans Flex | `mediasorter/assets/fonts/` | [OFL 1.1](mediasorter/assets/fonts/GoogleSansFlex-OFL.txt) |
| Schrift Noto Sans | `mediasorter/assets/fonts/` | [OFL 1.1](mediasorter/assets/fonts/NotoSans-OFL.txt) |
| Ortsdaten von [GeoNames](https://www.geonames.org), aufbereitet | `places.bin` in `gallerie/` und `mediasorter/`, `geo.bin` in `platform/web/` | [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/) |
| Gradle Wrapper | `gradlew`, `gradle/wrapper/` der Android-Apps | Apache 2.0 |

## KI-Modelle

Sie liegen nicht im Repo. Der Server oder MediaSorter lädt sie bei Bedarf von der angegebenen Seite.

| Modell | Wofür | Lizenz |
|---|---|---|
| [LaMa](https://huggingface.co/Carve/LaMa-ONNX) | Wegradieren | Apache 2.0 |
| [MODNet](https://huggingface.co/Xenova/modnet) | Hintergrund unscharf, Porträtlicht | Apache 2.0 |
| [skyseg](https://huggingface.co/voyagerfromeast/skyseg) | Himmel | MIT |
| [YuNet](https://huggingface.co/opencv/face_detection_yunet) | Gesichter finden | MIT |
| [SFace](https://huggingface.co/opencv/face_recognition_sface) | Gesichter vergleichen | Apache 2.0 |
| [CLIP](https://huggingface.co/Xenova/clip-vit-base-patch32) | Suche nach Bildinhalt | MIT |
| [CLIP, mehrsprachig](https://huggingface.co/sentence-transformers/clip-ViT-B-32-multilingual-v1) | Suche nach Bildinhalt | Apache 2.0 |

## Bibliotheken

Sie werden beim Bauen geladen und stehen in den Projektdateien (`requirements.txt`, `package.json`, `build.gradle.kts`, `Cargo.toml`).
Fast alle haben eine MIT-, BSD-, ISC- oder Apache-2.0-Lizenz. Ausnahmen:

| Was | Wo | Lizenz |
|---|---|---|
| [Slint](https://slint.dev) | MediaSorter | GPL 3.0 (oder eine der anderen Lizenzen von Slint) |
| [Mediabunny](https://mediabunny.dev) | NAS-Website | MPL 2.0 |

Karten: © [OpenStreetMap](https://www.openstreetmap.org/copyright)-Mitwirkende.

Genannte Marken gehören ihren Inhabern. BCC Server hat mit ihnen nichts zu tun.
