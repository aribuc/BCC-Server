//! Offline-Inhaltssuche ("zeigt:Hund", "inhalt:beach") mit CLIP.
//!
//! Modell: OpenAI CLIP ViT-B/32 als Bild-Encoder (ONNX-Export von
//! `Xenova/clip-vit-base-patch32`, int8-quantisiert, MIT) und der
//! mehrsprachige Text-Encoder `sentence-transformers/clip-ViT-B-32-multilingual-v1`
//! (DistilBERT-multilingual, auf den CLIP-Bildraum destilliert, Apache-2.0,
//! int8-quantisiert). Damit funktionieren deutsche und englische (und ~50
//! weitere Sprachen) Suchbegriffe ohne Übersetzungstabelle. Gesamtdownload
//! ca. 227 MB.
//!
//! Ablauf in der App:
//! 1. [`is_downloaded`] prüfen, sonst [`download`] (Hintergrund-Thread).
//! 2. [`ClipModel::open`] (billig; die ONNX-Sitzungen werden erst beim ersten
//!    Gebrauch geladen).
//! 3. Indexierung: [`ClipModel::embed_file`] / [`ClipModel::embed_image`] pro Bild → `Catalog::set_embedding(id, MODEL_ID, &v)`.
//! 4. Suche: [`ClipModel::embed_text`] → [`rank`] über `Catalog::embeddings(MODEL_ID)`.
//!
//! Alle Funktionen blockieren und gehören auf Worker-Threads.

use std::{
    collections::HashMap,
    fs::{self, File, OpenOptions},
    io::{BufRead, BufReader, Read, Write},
    path::{Path, PathBuf},
    sync::{
        atomic::{AtomicBool, Ordering},
        Mutex, MutexGuard,
    },
    time::Duration,
};

use sha2::Digest;
use anyhow::{anyhow, bail, Context, Result};
use image::{imageops::FilterType, DynamicImage, ImageDecoder, ImageReader, RgbImage};
use ort::{
    environment::Environment,
    session::{builder::GraphOptimizationLevel, Session},
    value::Tensor,
};

/// Kennung des Embedding-Raums; als `model` in `Catalog::set_embedding`/`embeddings`
/// verwenden. Ändert sich, falls Modell oder Vorverarbeitung inkompatibel geändert werden.
pub const MODEL_ID: &str = "clip-vit-b32-multilingual-v1";

/// Länge der Embedding-Vektoren.
pub const EMBEDDING_DIM: usize = 512;

/// Empfohlene Mindest-Kosinus-Ähnlichkeit für Treffer in [`rank`].
/// Passende Bilder liegen bei diesem Modell typischerweise bei 0,25–0,35,
/// unpassende bei 0,05–0,20.
pub const DEFAULT_THRESHOLD: f32 = 0.22;

/// Treffer, die mehr als diesen Abstand hinter dem besten liegen, gelten nicht mehr als
/// relevant – siehe [`relevant`].
pub const TOP_MARGIN: f32 = 0.05;

/// Standardanzahl der ONNX-Runtime-Threads pro Sitzung (intra-op).
pub const DEFAULT_THREADS: usize = 2;

/// Unterordner von `paths::models_dir()`.
pub const MODEL_SUBDIR: &str = "clip-multilingual-v1";

/// Kantenlänge des Modell-Eingabebildes.
pub const IMAGE_SIZE: u32 = 224;

/// Maximale Tokenanzahl des Text-Encoders (inkl. [CLS]/[SEP]).
const MAX_TOKENS: usize = 128;

const IMAGE_MEAN: [f32; 3] = [0.481_454_66, 0.457_827_5, 0.408_210_73];
#[allow(clippy::excessive_precision)] // Werte exakt wie im CLIP-Preprocessing.
const IMAGE_STD: [f32; 3] = [0.268_629_54, 0.261_302_58, 0.275_777_1];

/// Eine herunterzuladende Modelldatei.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct ModelFile {
    /// Dateiname im Modellordner.
    pub name: &'static str,
    pub url: &'static str,
    /// Erwartete Größe in Bytes.
    pub size: u64,
    /// Erwartete SHA-256-Prüfsumme (hex, klein).
    pub sha256: &'static str,
}

const VISION_FILE: &str = "vision_model_quantized.onnx";
const TEXT_FILE: &str = "text_model_quint8_avx2.onnx";
const DENSE_FILE: &str = "text_dense.safetensors";
const VOCAB_FILE: &str = "vocab.txt";

/// Alle Dateien, die [`download`] in den Modellordner legt.
pub const MODEL_FILES: [ModelFile; 4] = [
    ModelFile {
        name: VISION_FILE,
        url: "https://huggingface.co/Xenova/clip-vit-base-patch32/resolve/6b7c523703ae26e39be4b03774966f8571c7f523/onnx/vision_model_quantized.onnx",
        size: 89_117_001,
        sha256: "583fd1110a514667812fee7d684952aaf82a99b959760c8d7dca7e0ab9839299",
    },
    ModelFile {
        name: TEXT_FILE,
        url: "https://huggingface.co/sentence-transformers/clip-ViT-B-32-multilingual-v1/resolve/58edf8cada9e398793dca955574a48cbb7f18be2/onnx/model_quint8_avx2.onnx",
        size: 135_377_779,
        sha256: "fbc8fbeaa5237d96bd1bf430057c70d34de8334a463e933a5faa305f6caeed9c",
    },
    ModelFile {
        name: DENSE_FILE,
        url: "https://huggingface.co/sentence-transformers/clip-ViT-B-32-multilingual-v1/resolve/58edf8cada9e398793dca955574a48cbb7f18be2/2_Dense/model.safetensors",
        size: 1_572_984,
        sha256: "d12568dc7300970a4d3dbb49068ad16cd89b99840b74b026f8e48071e9414f74",
    },
    ModelFile {
        name: VOCAB_FILE,
        url: "https://huggingface.co/sentence-transformers/clip-ViT-B-32-multilingual-v1/resolve/58edf8cada9e398793dca955574a48cbb7f18be2/vocab.txt",
        size: 995_526,
        sha256: "fe0fda7c425b48c516fc8f160d594c8022a0808447475c1a7c6d6479763f310c",
    },
];

/// Hinweistext für die Über-/Lizenzseite der App.
pub const ATTRIBUTION: &str = "Inhaltssuche: OpenAI CLIP ViT-B/32 (MIT-Lizenz, ONNX-Export von Xenova/clip-vit-base-patch32) \
und sentence-transformers/clip-ViT-B-32-multilingual-v1 (Apache-2.0, N. Reimers & I. Gurevych).";

// ------------------------------------------------------------------ download

/// Standard-Modellordner: `paths::models_dir()/clip-multilingual-v1`.
pub fn default_model_dir() -> Option<PathBuf> {
    crate::paths::models_dir().map(|dir| dir.join(MODEL_SUBDIR))
}

/// Gesamtgröße aller Modelldateien in Bytes.
pub fn download_size() -> u64 {
    MODEL_FILES.iter().map(|file| file.size).sum()
}

/// Schnelle Prüfung (nur Existenz und Größe, keine Prüfsumme), ob alle
/// Modelldateien in `dir` liegen.
pub fn is_downloaded(dir: &Path) -> bool {
    MODEL_FILES
        .iter()
        .all(|file| fs::metadata(dir.join(file.name)).map(|meta| meta.is_file() && meta.len() == file.size).unwrap_or(false))
}

/// Lädt alle Modelldateien nach `dir` (wird angelegt). Bereits vorhandene,
/// gültige Dateien werden übersprungen, abgebrochene Downloads (`*.part`)
/// fortgesetzt. Jede Datei wird per SHA-256 geprüft und erst danach unter
/// ihrem endgültigen Namen abgelegt.
///
/// `progress(bytes_fertig, bytes_gesamt)` wird zu Beginn mit `(0, gesamt)`
/// und danach etwa alle 256 KiB aufgerufen.
pub fn download(dir: &Path, progress: &mut dyn FnMut(u64, u64)) -> Result<()> {
    download_with_cancel(dir, &AtomicBool::new(false), progress)
}

/// Wie [`download`], kann aber über `cancel` abgebrochen werden (Rückgabe ist
/// dann ein Fehler "Download abgebrochen"; die Teildatei bleibt für eine
/// spätere Fortsetzung liegen).
pub fn download_with_cancel(dir: &Path, cancel: &AtomicBool, progress: &mut dyn FnMut(u64, u64)) -> Result<()> {
    download_files(&MODEL_FILES, dir, cancel, progress)
}

fn download_files(files: &[ModelFile], dir: &Path, cancel: &AtomicBool, progress: &mut dyn FnMut(u64, u64)) -> Result<()> {
    fs::create_dir_all(dir).with_context(|| format!("Modellordner kann nicht angelegt werden: {}", dir.display()))?;
    let total: u64 = files.iter().map(|file| file.size).sum();
    let agent: ureq::Agent = ureq::Agent::config_builder()
        .timeout_connect(Some(Duration::from_secs(30)))
        .timeout_recv_response(Some(Duration::from_secs(60)))
        .user_agent("MediaSorter")
        .build()
        .into();

    let mut finished = 0u64;
    progress(0, total);
    for file in files {
        if cancel.load(Ordering::Relaxed) {
            bail!("Download abgebrochen");
        }
        let target = dir.join(file.name);
        if fs::metadata(&target).map(|meta| meta.len() == file.size).unwrap_or(false) {
            if sha256_file(&target)? == file.sha256 {
                finished += file.size;
                progress(finished, total);
                continue;
            }
            // Beschädigt: neu laden.
            fs::remove_file(&target).with_context(|| format!("Beschädigte Modelldatei kann nicht gelöscht werden: {}", target.display()))?;
        }
        download_one(&agent, file, &target, cancel, &mut |done| progress(finished + done, total))?;
        finished += file.size;
        progress(finished, total);
    }
    Ok(())
}

fn download_one(
    agent: &ureq::Agent,
    file: &ModelFile,
    target: &Path,
    cancel: &AtomicBool,
    progress: &mut dyn FnMut(u64),
) -> Result<()> {
    let part = part_path(target);
    let mut hasher = sha2::Sha256::new();
    let mut offset = 0u64;

    // Fortsetzen: vorhandene Teildatei einlesen und hashen.
    if let Ok(meta) = fs::metadata(&part) {
        if meta.len() > 0 && meta.len() < file.size {
            let mut reader = File::open(&part).with_context(|| format!("Teildatei nicht lesbar: {}", part.display()))?;
            offset = hash_reader(&mut reader, &mut hasher)?;
        } else {
            fs::remove_file(&part).with_context(|| format!("Teildatei kann nicht gelöscht werden: {}", part.display()))?;
        }
    }

    let mut request = agent.get(file.url).header("Accept-Encoding", "identity");
    if offset > 0 {
        request = request.header("Range", format!("bytes={offset}-"));
    }
    let response = request.call().with_context(|| format!("Download von {} fehlgeschlagen", file.name))?;
    let mut out = if offset > 0 && response.status().as_u16() == 206 {
        OpenOptions::new().append(true).open(&part)
    } else {
        // Server ignoriert Range: von vorn beginnen.
        offset = 0;
        hasher = sha2::Sha256::new();
        File::create(&part)
    }
    .with_context(|| format!("Datei kann nicht geschrieben werden: {}", part.display()))?;

    let mut reader = response.into_body().into_reader();
    let mut buffer = vec![0u8; 256 * 1024];
    let mut done = offset;
    progress(done);
    loop {
        if cancel.load(Ordering::Relaxed) {
            out.flush().ok();
            bail!("Download abgebrochen");
        }
        let n = match reader.read(&mut buffer) {
            Ok(0) => break,
            Ok(n) => n,
            Err(error) if error.kind() == std::io::ErrorKind::Interrupted => continue,
            Err(error) => return Err(error).with_context(|| format!("Download von {} unterbrochen", file.name)),
        };
        done += n as u64;
        if done > file.size {
            drop(out);
            fs::remove_file(&part).ok();
            bail!("Download von {} ist größer als erwartet – Datei auf dem Server geändert?", file.name);
        }
        out.write_all(&buffer[..n]).with_context(|| format!("Schreiben nach {} fehlgeschlagen (Speicher voll?)", part.display()))?;
        hasher.update(&buffer[..n]);
        progress(done);
    }
    out.sync_all().ok();
    drop(out);

    if done != file.size {
        bail!("Download von {} unvollständig ({done} von {} Bytes)", file.name, file.size);
    }
    let digest = hex(&hasher.finalize());
    if digest != file.sha256 {
        fs::remove_file(&part).ok();
        bail!("Prüfsumme von {} stimmt nicht (erwartet {}, erhalten {digest})", file.name, file.sha256);
    }
    if target.exists() {
        fs::remove_file(target).ok();
    }
    fs::rename(&part, target).with_context(|| format!("Modelldatei kann nicht abgelegt werden: {}", target.display()))?;
    Ok(())
}

fn part_path(target: &Path) -> PathBuf {
    let mut name = target.file_name().map(|name| name.to_os_string()).unwrap_or_default();
    name.push(".part");
    target.with_file_name(name)
}

fn hash_reader(reader: &mut dyn Read, hasher: &mut sha2::Sha256) -> Result<u64> {
    let mut buffer = vec![0u8; 256 * 1024];
    let mut total = 0u64;
    loop {
        let n = match reader.read(&mut buffer) {
            Ok(0) => return Ok(total),
            Ok(n) => n,
            Err(error) if error.kind() == std::io::ErrorKind::Interrupted => continue,
            Err(error) => return Err(error.into()),
        };
        hasher.update(&buffer[..n]);
        total += n as u64;
    }
}

fn sha256_file(path: &Path) -> Result<String> {
    let mut file = File::open(path).with_context(|| format!("Datei nicht lesbar: {}", path.display()))?;
    let mut hasher = sha2::Sha256::new();
    hash_reader(&mut file, &mut hasher)?;
    Ok(hex(&hasher.finalize()))
}

fn hex(bytes: &[u8]) -> String {
    bytes.iter().map(|byte| format!("{byte:02x}")).collect()
}

// --------------------------------------------------------------------- model

/// CLIP-Modell (Bild- und Text-Encoder). `Send + Sync`; kann zwischen Threads
/// geteilt werden (`Arc<ClipModel>`). Die Inferenz pro Encoder ist serialisiert
/// (Mutex), Dekodieren/Skalieren der Bilder läuft parallel.
pub struct ClipModel {
    dir: PathBuf,
    threads: usize,
    tokenizer: WordPiece,
    /// Projektion 768 → 512, zeilenweise `[out][in]`.
    dense: Vec<f32>,
    dense_in: usize,
    env: Environment,
    vision: Mutex<Option<Session>>,
    text: Mutex<Option<Session>>,
}

/// Prozessweite ONNX-Runtime-Umgebung (ort erlaubt nur eine pro Prozess, geteilt mit `faces`).
pub fn ort_environment() -> Result<Environment> {
    crate::faces::ort_environment().cloned()
}

impl std::fmt::Debug for ClipModel {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("ClipModel").field("dir", &self.dir).field("threads", &self.threads).finish_non_exhaustive()
    }
}

impl ClipModel {
    /// Wie die freie Konstante [`MODEL_ID`] (DESIGN-Schnittstelle).
    pub const MODEL_ID: &'static str = MODEL_ID;

    /// Liegen alle Modelldateien im Standardordner? (nur Größenprüfung)
    pub fn available() -> bool {
        default_model_dir().is_some_and(|dir| is_downloaded(&dir))
    }

    /// Lädt die Modelle in den Standardordner [`default_model_dir`].
    pub fn download(progress: &mut dyn FnMut(u64, u64)) -> Result<()> {
        download(&default_model_dir().ok_or_else(|| anyhow!("Kein Datenordner gefunden"))?, progress)
    }

    /// Öffnet das Modell aus dem Standardordner.
    pub fn load() -> Result<Self> {
        Self::open(&default_model_dir().ok_or_else(|| anyhow!("Kein Datenordner gefunden"))?)
    }

    /// Öffnet das Modell aus `dir` mit [`DEFAULT_THREADS`] Threads.
    /// Lädt nur Vokabular und Projektion (schnell); die ONNX-Sitzungen werden
    /// beim ersten [`embed_image`](Self::embed_image)/[`embed_text`](Self::embed_text) erzeugt.
    pub fn open(dir: &Path) -> Result<Self> {
        Self::open_with_threads(dir, DEFAULT_THREADS)
    }

    /// Wie [`open`](Self::open) mit eigener Thread-Anzahl (mind. 1).
    pub fn open_with_threads(dir: &Path, threads: usize) -> Result<Self> {
        Self::open_with_env(dir, threads, &ort_environment()?)
    }

    /// Wie [`open_with_threads`](Self::open_with_threads) mit einer von der App
    /// bereitgestellten ONNX-Runtime-Umgebung.
    pub fn open_with_env(dir: &Path, threads: usize, env: &Environment) -> Result<Self> {
        for file in &MODEL_FILES {
            if !dir.join(file.name).is_file() {
                bail!("Modell für die Inhaltssuche fehlt ({}). Bitte zuerst herunterladen.", file.name);
            }
        }
        let tokenizer = WordPiece::from_file(&dir.join(VOCAB_FILE))?;
        let (dense, out_dim, in_dim) = load_dense(&dir.join(DENSE_FILE))?;
        if out_dim != EMBEDDING_DIM {
            bail!("Unerwartete Projektionsgröße {out_dim}×{in_dim} im Text-Modell");
        }
        Ok(Self {
            dir: dir.to_path_buf(),
            threads: threads.max(1),
            tokenizer,
            dense,
            dense_in: in_dim,
            env: env.clone(),
            vision: Mutex::new(None),
            text: Mutex::new(None),
        })
    }

    /// Lädt beide ONNX-Sitzungen sofort (z. B. vorab im Hintergrund, damit die
    /// erste Suche nicht ~1 s wartet).
    pub fn warm_up(&self) -> Result<()> {
        drop(self.session(&self.vision, VISION_FILE)?);
        drop(self.session(&self.text, TEXT_FILE)?);
        Ok(())
    }

    /// Embedding (L2-normiert, 512 Werte) einer Bilddatei (dekodiert sie selbst). EXIF-Orientierung
    /// wird angewendet. Unterstützt die Formate des `image`-Crates; andere
    /// Formate (RAW, HEIC) vorher dekodieren und [`embed_image`](Self::embed_image) nutzen.
    pub fn embed_file(&self, path: &Path) -> Result<Vec<f32>> {
        let image = decode_oriented(path)?;
        self.embed_image(&image)
    }

    /// Embedding eines bereits dekodierten Bildes (z. B. Vorschaubild mit
    /// kürzerer Kante ≥ 224 px).
    pub fn embed_image(&self, image: &DynamicImage) -> Result<Vec<f32>> {
        let pixels = preprocess(image)?;
        self.embed_preprocessed(pixels)
    }

    /// Embedding aus einem RGB-Puffer (`data.len() == width*height*3`).
    pub fn embed_rgb(&self, width: u32, height: u32, data: Vec<u8>) -> Result<Vec<f32>> {
        let image = RgbImage::from_raw(width, height, data).ok_or_else(|| anyhow!("Ungültiger Bildpuffer ({width}×{height})"))?;
        self.embed_image(&DynamicImage::ImageRgb8(image))
    }

    fn embed_preprocessed(&self, pixels: Vec<f32>) -> Result<Vec<f32>> {
        let size = IMAGE_SIZE as usize;
        let input = Tensor::from_array(([1usize, 3, size, size], pixels)).map_err(ort_error)?;
        let mut guard = self.session(&self.vision, VISION_FILE)?;
        let session = guard.as_mut().expect("Sitzung wurde eben geladen");
        let input_name = session.inputs().first().map(|input| input.name().to_owned()).unwrap_or_else(|| "pixel_values".into());
        let output_name = session
            .outputs()
            .iter()
            .map(|output| output.name())
            .find(|name| *name == "image_embeds")
            .unwrap_or_else(|| session.outputs()[0].name())
            .to_owned();
        let outputs = session.run(ort::inputs![input_name => input]).map_err(ort_error)?;
        let (_, values) = outputs[output_name.as_str()].try_extract_tensor::<f32>().map_err(ort_error)?;
        if values.len() != EMBEDDING_DIM {
            bail!("Bild-Encoder lieferte {} statt {EMBEDDING_DIM} Werte", values.len());
        }
        let mut embedding = values.to_vec();
        normalize(&mut embedding);
        Ok(embedding)
    }

    /// Embedding (L2-normiert, 512 Werte) eines Suchtextes in beliebiger
    /// Sprache, z. B. "Hund am Strand" oder "dog on the beach".
    pub fn embed_text(&self, text: &str) -> Result<Vec<f32>> {
        let text = text.trim();
        if text.is_empty() {
            bail!("Leerer Suchbegriff");
        }
        let ids = self.tokenizer.encode(text, MAX_TOKENS);
        let len = ids.len();
        let input_ids = Tensor::from_array(([1usize, len], ids)).map_err(ort_error)?;
        let mask = Tensor::from_array(([1usize, len], vec![1i64; len])).map_err(ort_error)?;

        let mut guard = self.session(&self.text, TEXT_FILE)?;
        let session = guard.as_mut().expect("Sitzung wurde eben geladen");
        let names: Vec<String> = session.inputs().iter().map(|input| input.name().to_owned()).collect();
        let mut inputs = ort::inputs!["input_ids" => input_ids, "attention_mask" => mask];
        if names.iter().any(|name| name == "token_type_ids") {
            let types = Tensor::from_array(([1usize, len], vec![0i64; len])).map_err(ort_error)?;
            inputs.push(("token_type_ids".into(), types.into()));
        }
        let outputs = session.run(inputs).map_err(ort_error)?;
        let (shape, hidden) = outputs[0].try_extract_tensor::<f32>().map_err(ort_error)?;
        let dim = shape.last().copied().unwrap_or(0) as usize;
        if dim != self.dense_in || hidden.len() != len * dim {
            bail!("Text-Encoder lieferte unerwartete Form {shape:?}");
        }

        // Mean-Pooling (alle Tokens sind maskiert = 1) und Projektion 768 → 512.
        let mut pooled = vec![0f32; dim];
        for token in hidden.chunks_exact(dim) {
            for (sum, value) in pooled.iter_mut().zip(token) {
                *sum += value;
            }
        }
        let count = len as f32;
        pooled.iter_mut().for_each(|value| *value /= count);
        let mut embedding: Vec<f32> =
            self.dense.chunks_exact(dim).map(|row| row.iter().zip(&pooled).map(|(w, x)| w * x).sum()).collect();
        normalize(&mut embedding);
        Ok(embedding)
    }

    fn session<'a>(&'a self, slot: &'a Mutex<Option<Session>>, file: &str) -> Result<MutexGuard<'a, Option<Session>>> {
        let mut guard = slot.lock().unwrap_or_else(|poisoned| poisoned.into_inner());
        if guard.is_none() {
            let path = self.dir.join(file);
            let session = Session::builder(&self.env)
                .map_err(ort_error)?
                .with_optimization_level(GraphOptimizationLevel::Level3)
                .map_err(ort_error)?
                .with_intra_threads(self.threads)
                .map_err(ort_error)?
                .with_inter_threads(1)
                .map_err(ort_error)?
                .commit_from_file(&path)
                .map_err(|error| anyhow!("Modell {} kann nicht geladen werden: {error}", path.display()))?;
            *guard = Some(session);
        }
        Ok(guard)
    }
}

fn ort_error<E: std::fmt::Display>(error: E) -> anyhow::Error {
    anyhow!("ONNX Runtime: {error}")
}

/// Dekodiert eine Bilddatei und wendet die EXIF-Orientierung an.
fn decode_oriented(path: &Path) -> Result<DynamicImage> {
    let mut decoder = ImageReader::open(path)
        .with_context(|| format!("Bild kann nicht geöffnet werden: {}", path.display()))?
        .with_guessed_format()
        .with_context(|| format!("Bild kann nicht gelesen werden: {}", path.display()))?
        .into_decoder()
        .with_context(|| format!("Bildformat wird nicht unterstützt: {}", path.display()))?;
    let orientation = decoder.orientation().ok();
    let mut image = DynamicImage::from_decoder(decoder).with_context(|| format!("Bild konnte nicht dekodiert werden: {}", path.display()))?;
    if let Some(orientation) = orientation {
        image.apply_orientation(orientation);
    }
    Ok(image)
}

/// CLIP-Vorverarbeitung wie `CLIPImageProcessor`: kürzere Kante auf 224 px
/// (bikubisch, Catmull-Rom wie PIL `BICUBIC`), mittiger 224×224-Ausschnitt,
/// Skalierung auf 0..1 und Normalisierung mit CLIP-Mittelwert/-Streuung.
/// Ergebnis im Layout `[3][224][224]` (CHW).
pub fn preprocess(image: &DynamicImage) -> Result<Vec<f32>> {
    let (width, height) = (image.width(), image.height());
    if width == 0 || height == 0 {
        bail!("Bild hat keine Pixel");
    }
    let target = IMAGE_SIZE;
    // Extrem schmale Panoramen vorab mittig beschneiden, damit das skalierte
    // Zwischenbild nicht riesig wird (der Mittelausschnitt bleibt gleich).
    const MAX_ASPECT: u32 = 4;
    let short = width.min(height);
    let rgb = if width.max(height) / short > MAX_ASPECT {
        let long = short * MAX_ASPECT;
        if width > height {
            image.crop_imm((width - long) / 2, 0, long, height).to_rgb8()
        } else {
            image.crop_imm(0, (height - long) / 2, width, long).to_rgb8()
        }
    } else {
        image.to_rgb8()
    };
    let (width, height) = rgb.dimensions();
    let short = u64::from(width.min(height));
    // Wie transformers: lange Kante = int(224 * lang / kurz).
    let (new_w, new_h) = if width <= height {
        (target, ((u64::from(target) * u64::from(height)) / short) as u32)
    } else {
        (((u64::from(target) * u64::from(width)) / short) as u32, target)
    };
    let resized = if (new_w, new_h) == (width, height) {
        rgb
    } else {
        image::imageops::resize(&rgb, new_w, new_h, FilterType::CatmullRom)
    };
    let left = (new_w - target) / 2;
    let top = (new_h - target) / 2;

    let plane = (target * target) as usize;
    let mut out = vec![0f32; 3 * plane];
    for y in 0..target {
        for x in 0..target {
            let pixel = resized.get_pixel(left + x, top + y).0;
            let index = (y * target + x) as usize;
            for channel in 0..3 {
                out[channel * plane + index] = (f32::from(pixel[channel]) / 255.0 - IMAGE_MEAN[channel]) / IMAGE_STD[channel];
            }
        }
    }
    Ok(out)
}

/// Liest die Dense-Projektion (safetensors, ein F32-Tensor `[out, in]`).
fn load_dense(path: &Path) -> Result<(Vec<f32>, usize, usize)> {
    let bytes = fs::read(path).with_context(|| format!("Datei nicht lesbar: {}", path.display()))?;
    parse_dense(&bytes).with_context(|| format!("Ungültige Projektionsdatei: {}", path.display()))
}

fn parse_dense(bytes: &[u8]) -> Result<(Vec<f32>, usize, usize)> {
    let header_len = bytes.get(..8).ok_or_else(|| anyhow!("zu kurz"))?;
    let header_len = usize::try_from(u64::from_le_bytes(header_len.try_into().expect("8 Bytes")))?;
    let header_end = header_len.checked_add(8).ok_or_else(|| anyhow!("Header zu groß"))?;
    let header = bytes.get(8..header_end).ok_or_else(|| anyhow!("Header abgeschnitten"))?;
    let header: serde_json::Value = serde_json::from_slice(header)?;
    let data = &bytes[header_end..];
    let (_, tensor) = header
        .as_object()
        .and_then(|map| map.iter().find(|(key, _)| key.as_str() != "__metadata__"))
        .ok_or_else(|| anyhow!("kein Tensor"))?;
    if tensor["dtype"] != "F32" {
        bail!("Datentyp {} statt F32", tensor["dtype"]);
    }
    let numbers = |key: &str| -> Vec<usize> {
        tensor[key].as_array().into_iter().flatten().filter_map(|v| v.as_u64()).map(|v| v as usize).collect()
    };
    let (shape, offsets) = (numbers("shape"), numbers("data_offsets"));
    let (&[out_dim, in_dim], &[start, end]) = (shape.as_slice(), offsets.as_slice()) else {
        bail!("unerwartete Tensorform {shape:?}");
    };
    let raw = data.get(start..end).ok_or_else(|| anyhow!("Daten abgeschnitten"))?;
    if out_dim.checked_mul(in_dim).and_then(|n| n.checked_mul(4)) != Some(raw.len()) {
        bail!("Datengröße passt nicht zur Form");
    }
    let values = raw.chunks_exact(4).map(|chunk| f32::from_le_bytes(chunk.try_into().expect("4 Bytes"))).collect();
    Ok((values, out_dim, in_dim))
}

// ----------------------------------------------------------------- tokenizer

/// BERT-WordPiece-Tokenizer (cased, wie `distilbert-base-multilingual-cased`):
/// Steuerzeichen entfernen, CJK-Zeichen trennen, an Leerraum und Satzzeichen
/// splitten, dann gierige Längste-Präfix-Zerlegung mit `##`-Fortsetzungen.
struct WordPiece {
    vocab: HashMap<String, i64>,
    unk: i64,
    cls: i64,
    sep: i64,
}

impl WordPiece {
    fn from_file(path: &Path) -> Result<Self> {
        let file = File::open(path).with_context(|| format!("Vokabular nicht lesbar: {}", path.display()))?;
        let mut tokens = Vec::new();
        for line in BufReader::new(file).lines() {
            tokens.push(line.with_context(|| format!("Vokabular beschädigt: {}", path.display()))?);
        }
        Self::from_tokens(tokens)
    }

    fn from_tokens(tokens: impl IntoIterator<Item = String>) -> Result<Self> {
        let mut vocab = HashMap::new();
        for (id, token) in tokens.into_iter().enumerate() {
            vocab.entry(token).or_insert(id as i64);
        }
        let get = |token: &str| vocab.get(token).copied().ok_or_else(|| anyhow!("Vokabular ohne {token}"));
        let (unk, cls, sep) = (get("[UNK]")?, get("[CLS]")?, get("[SEP]")?);
        Ok(Self { vocab, unk, cls, sep })
    }

    /// Token-IDs inkl. `[CLS]`/`[SEP]`, höchstens `max_len` (≥ 2) lang.
    fn encode(&self, text: &str, max_len: usize) -> Vec<i64> {
        let mut ids = vec![self.cls];
        let limit = max_len.max(2) - 1;
        'words: for word in pre_tokenize(&normalize_text(text)) {
            for id in self.word_piece(&word) {
                if ids.len() >= limit {
                    break 'words;
                }
                ids.push(id);
            }
        }
        ids.push(self.sep);
        ids
    }

    fn word_piece(&self, word: &str) -> Vec<i64> {
        let chars: Vec<char> = word.chars().collect();
        if chars.len() > 100 {
            return vec![self.unk];
        }
        let mut ids = Vec::new();
        let mut start = 0;
        let mut piece = String::new();
        while start < chars.len() {
            let mut end = chars.len();
            let mut found = None;
            while start < end {
                piece.clear();
                if start > 0 {
                    piece.push_str("##");
                }
                piece.extend(&chars[start..end]);
                if let Some(&id) = self.vocab.get(&piece) {
                    found = Some(id);
                    break;
                }
                end -= 1;
            }
            match found {
                Some(id) => ids.push(id),
                None => return vec![self.unk],
            }
            start = end;
        }
        ids
    }
}

/// BertNormalizer (clean_text, handle_chinese_chars; kein Lowercasing, keine
/// Akzententfernung) plus Komposition zerlegter Umlaute (NFD → NFC für ä/ö/ü).
fn normalize_text(text: &str) -> String {
    let mut out = String::with_capacity(text.len() + 8);
    for c in text.chars() {
        if c == '\u{308}' {
            if let Some(composed) = out.chars().last().and_then(compose_umlaut) {
                out.pop();
                out.push(composed);
                continue;
            }
        }
        if c == '\0' || c == '\u{fffd}' || is_control(c) {
            continue;
        }
        if c.is_whitespace() {
            out.push(' ');
        } else if is_cjk(c) {
            out.push(' ');
            out.push(c);
            out.push(' ');
        } else {
            out.push(c);
        }
    }
    out
}

fn compose_umlaut(base: char) -> Option<char> {
    Some(match base {
        'a' => 'ä',
        'o' => 'ö',
        'u' => 'ü',
        'A' => 'Ä',
        'O' => 'Ö',
        'U' => 'Ü',
        _ => return None,
    })
}

/// BertPreTokenizer: an Leerraum trennen, jedes Satzzeichen ist ein eigenes Wort.
fn pre_tokenize(text: &str) -> Vec<String> {
    let mut words = Vec::new();
    for chunk in text.split_whitespace() {
        let mut current = String::new();
        for c in chunk.chars() {
            if is_punctuation(c) {
                if !current.is_empty() {
                    words.push(std::mem::take(&mut current));
                }
                words.push(c.to_string());
            } else {
                current.push(c);
            }
        }
        if !current.is_empty() {
            words.push(current);
        }
    }
    words
}

fn is_control(c: char) -> bool {
    if matches!(c, '\t' | '\n' | '\r') {
        return false;
    }
    c.is_control()
        || matches!(c, '\u{ad}' | '\u{600}'..='\u{605}' | '\u{61c}' | '\u{6dd}' | '\u{70f}' | '\u{180e}' | '\u{200b}'..='\u{200f}'
            | '\u{202a}'..='\u{202e}' | '\u{2060}'..='\u{2064}' | '\u{2066}'..='\u{206f}' | '\u{feff}' | '\u{fff9}'..='\u{fffb}')
}

fn is_punctuation(c: char) -> bool {
    c.is_ascii_punctuation()
        || matches!(c, '\u{a1}' | '\u{a7}' | '\u{ab}' | '\u{b6}' | '\u{b7}' | '\u{bb}' | '\u{bf}' | '\u{37e}' | '\u{387}'
            | '\u{55a}'..='\u{55f}' | '\u{589}' | '\u{58a}' | '\u{5be}' | '\u{5c0}' | '\u{5c3}' | '\u{5c6}' | '\u{5f3}' | '\u{5f4}'
            | '\u{609}' | '\u{60a}' | '\u{60c}' | '\u{60d}' | '\u{61b}' | '\u{61e}' | '\u{61f}' | '\u{66a}'..='\u{66d}' | '\u{6d4}'
            | '\u{964}' | '\u{965}' | '\u{970}' | '\u{e4f}' | '\u{e5a}' | '\u{e5b}'
            | '\u{2010}'..='\u{2027}' | '\u{2030}'..='\u{2043}' | '\u{2045}'..='\u{2051}' | '\u{2053}'..='\u{205e}'
            | '\u{207d}' | '\u{207e}' | '\u{208d}' | '\u{208e}' | '\u{2308}'..='\u{230b}' | '\u{2329}' | '\u{232a}'
            | '\u{2768}'..='\u{2775}' | '\u{27c5}' | '\u{27c6}' | '\u{27e6}'..='\u{27ef}' | '\u{2983}'..='\u{2998}'
            | '\u{29d8}'..='\u{29db}' | '\u{29fc}' | '\u{29fd}' | '\u{2cf9}'..='\u{2cfc}' | '\u{2cfe}' | '\u{2cff}'
            | '\u{2e00}'..='\u{2e2e}' | '\u{2e30}'..='\u{2e4f}' | '\u{3001}'..='\u{3003}' | '\u{3008}'..='\u{3011}'
            | '\u{3014}'..='\u{301f}' | '\u{3030}' | '\u{303d}' | '\u{30a0}' | '\u{30fb}' | '\u{fe10}'..='\u{fe19}'
            | '\u{fe30}'..='\u{fe52}' | '\u{fe54}'..='\u{fe61}' | '\u{fe63}' | '\u{fe68}' | '\u{fe6a}' | '\u{fe6b}'
            | '\u{ff01}'..='\u{ff03}' | '\u{ff05}'..='\u{ff0a}' | '\u{ff0c}'..='\u{ff0f}' | '\u{ff1a}' | '\u{ff1b}'
            | '\u{ff1f}' | '\u{ff20}' | '\u{ff3b}'..='\u{ff3d}' | '\u{ff3f}' | '\u{ff5b}' | '\u{ff5d}' | '\u{ff5f}'..='\u{ff65}')
}

fn is_cjk(c: char) -> bool {
    matches!(c, '\u{4e00}'..='\u{9fff}' | '\u{3400}'..='\u{4dbf}' | '\u{20000}'..='\u{2a6df}' | '\u{2a700}'..='\u{2b73f}'
        | '\u{2b740}'..='\u{2b81f}' | '\u{2b820}'..='\u{2ceaf}' | '\u{f900}'..='\u{faff}' | '\u{2f800}'..='\u{2fa1f}')
}

// ------------------------------------------------------------------- ranking

/// Normiert `v` in-place auf Länge 1 (Nullvektor bleibt unverändert).
pub fn normalize(v: &mut [f32]) {
    let norm = v.iter().map(|x| x * x).sum::<f32>().sqrt();
    if norm > 0.0 && norm.is_finite() {
        v.iter_mut().for_each(|x| *x /= norm);
    }
}

/// Kosinus-Ähnlichkeit in `[-1, 1]`; 0 bei unterschiedlicher Länge,
/// Nullvektoren oder nicht-endlichen Werten.
pub fn cosine(a: &[f32], b: &[f32]) -> f32 {
    if a.len() != b.len() || a.is_empty() {
        return 0.0;
    }
    let (mut dot, mut na, mut nb) = (0f32, 0f32, 0f32);
    for (x, y) in a.iter().zip(b) {
        dot += x * y;
        na += x * x;
        nb += y * y;
    }
    let denom = (na * nb).sqrt();
    let similarity = dot / denom;
    if denom > 0.0 && similarity.is_finite() {
        similarity.clamp(-1.0, 1.0)
    } else {
        0.0
    }
}

/// Sortiert `items` absteigend nach Kosinus-Ähnlichkeit zu `query` und
/// behält nur Treffer mit Ähnlichkeit ≥ `threshold` (siehe [`DEFAULT_THRESHOLD`]).
/// Vektoren mit anderer Länge als `query` werden ignoriert. Bei Gleichstand
/// bleibt die Eingabereihenfolge erhalten.
pub fn rank<K: Clone>(query: &[f32], items: &[(K, Vec<f32>)], threshold: f32) -> Vec<(K, f32)> {
    if query.is_empty() {
        return Vec::new();
    }
    let mut hits: Vec<(K, f32)> = items
        .iter()
        .filter(|(_, vector)| vector.len() == query.len())
        .map(|(key, vector)| (key, cosine(query, vector)))
        .filter(|(_, similarity)| *similarity >= threshold)
        .map(|(key, similarity)| (key.clone(), similarity))
        .collect();
    hits.sort_by(|a, b| b.1.total_cmp(&a.1));
    hits
}

/// Schnitt für die absteigend sortierte Rangliste *aller* Bilder (aus [`rank`] mit
/// Schwellwert `-1`). Die Ähnlichkeiten dieses Modells liegen eng beieinander (bei einer
/// gleichförmigen Bibliothek fast alle über [`DEFAULT_THRESHOLD`]), deshalb zählt ein Bild nur,
/// wenn es zusätzlich
/// * mindestens eine Standardabweichung über dem Mittel dieser Anfrage liegt (hebt sich ab) und
/// * höchstens [`TOP_MARGIN`] hinter dem besten Treffer (nicht nur „irgendwie ähnlich“).
pub fn relevant<K>(mut ranked: Vec<(K, f32)>) -> Vec<(K, f32)> {
    let Some(&(_, best)) = ranked.first() else { return ranked };
    let n = ranked.len() as f32;
    let mean = ranked.iter().map(|h| h.1).sum::<f32>() / n;
    let std = (ranked.iter().map(|h| (h.1 - mean).powi(2)).sum::<f32>() / n).sqrt();
    let cut = (mean + std).max(best - TOP_MARGIN).min(best).max(DEFAULT_THRESHOLD);
    ranked.retain(|&(_, similarity)| similarity >= cut);
    ranked
}

// --------------------------------------------------------------------- tests

#[cfg(test)]
mod tests {
    use super::*;
    use std::{
        net::TcpListener,
        sync::{atomic::AtomicUsize, Arc},
        thread,
    };

    fn temp_dir(name: &str) -> PathBuf {
        let dir = std::env::temp_dir().join(format!("mediasorter-semantic-{name}-{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        dir
    }

    fn tokenizer(tokens: &[&str]) -> WordPiece {
        let mut all = vec!["[PAD]", "[UNK]", "[CLS]", "[SEP]"];
        all.extend_from_slice(tokens);
        WordPiece::from_tokens(all.into_iter().map(String::from)).unwrap()
    }

    // ------------------------------------------------------------ tokenizer

    #[test]
    fn wordpiece_greedy_longest_match() {
        let t = tokenizer(&["Hund", "Hun", "##d", "##e", "am", "Strand", "!", "un", "##aff", "##able"]);
        assert_eq!(t.encode("Hunde am Strand!", 128), vec![2, 4, 7, 8, 9, 10, 3]);
        assert_eq!(t.encode("unaffable", 128), vec![2, 11, 12, 13, 3]);
        // Unbekanntes Teilstück → ganzes Wort [UNK].
        assert_eq!(t.encode("Hundx", 128), vec![2, 1, 3]);
        // Groß/klein bleibt erhalten (cased).
        assert_eq!(t.encode("hund", 128), vec![2, 1, 3]);
    }

    #[test]
    fn wordpiece_handles_empty_long_and_truncation() {
        let t = tokenizer(&["a", "##a"]);
        assert_eq!(t.encode("", 128), vec![2, 3]);
        assert_eq!(t.encode("   \t\n", 128), vec![2, 3]);
        assert_eq!(t.encode(&"a".repeat(101), 128), vec![2, 1, 3]);
        let long = vec!["a"; 500].join(" ");
        let ids = t.encode(&long, 128);
        assert_eq!(ids.len(), 128);
        assert_eq!((ids[0], ids[127]), (2, 3));
        assert_eq!(t.encode("a a a", 2), vec![2, 3]);
        assert_eq!(t.encode("a a a", 0), vec![2, 3]);
    }

    #[test]
    fn normalizer_and_pre_tokenizer() {
        assert_eq!(pre_tokenize(&normalize_text("Kinder,\tim  Schnee…")), vec!["Kinder", ",", "im", "Schnee", "…"]);
        assert_eq!(pre_tokenize(&normalize_text("„Grüße“ (Oma)")), vec!["„", "Grüße", "“", "(", "Oma", ")"]);
        // Zerlegter Umlaut (NFD) wird zusammengesetzt, Steuerzeichen entfernt.
        assert_eq!(normalize_text("Gru\u{308}n\u{200b}e\u{0}"), "Grüne");
        assert_eq!(pre_tokenize(&normalize_text("猫和狗")), vec!["猫", "和", "狗"]);
        assert_eq!(pre_tokenize(&normalize_text("\u{308}x")), vec!["\u{308}x"]);
    }

    // -------------------------------------------------------- preprocessing

    #[test]
    fn preprocess_shape_and_normalisation() {
        let white = DynamicImage::ImageRgb8(RgbImage::from_pixel(640, 480, image::Rgb([255, 255, 255])));
        let out = preprocess(&white).unwrap();
        assert_eq!(out.len(), 3 * 224 * 224);
        for channel in 0..3 {
            let expected = (1.0 - IMAGE_MEAN[channel]) / IMAGE_STD[channel];
            let plane = &out[channel * 224 * 224..(channel + 1) * 224 * 224];
            assert!(plane.iter().all(|v| (v - expected).abs() < 1e-4), "Kanal {channel}");
        }
    }

    #[test]
    fn preprocess_center_crop_and_channel_order() {
        // Links rot, Mitte grün, rechts blau (je 100 px bei 300×100) → nach
        // Skalierung auf 672×224 und Mittelausschnitt bleibt nur Grün übrig.
        let mut img = RgbImage::new(300, 100);
        for (x, _, pixel) in img.enumerate_pixels_mut() {
            *pixel = match x {
                0..=99 => image::Rgb([255, 0, 0]),
                100..=199 => image::Rgb([0, 255, 0]),
                _ => image::Rgb([0, 0, 255]),
            };
        }
        let out = preprocess(&DynamicImage::ImageRgb8(img)).unwrap();
        let plane = 224 * 224;
        let at = |c: usize, x: usize, y: usize| out[c * plane + y * 224 + x];
        let green = (1.0 - IMAGE_MEAN[1]) / IMAGE_STD[1];
        let zero_r = (0.0 - IMAGE_MEAN[0]) / IMAGE_STD[0];
        assert!((at(1, 112, 112) - green).abs() < 1e-3);
        assert!((at(0, 112, 112) - zero_r).abs() < 1e-3);
        // Hochformat wird ebenfalls korrekt beschnitten.
        let tall = DynamicImage::ImageRgb8(RgbImage::new(100, 333));
        assert_eq!(preprocess(&tall).unwrap().len(), 3 * plane);
    }

    #[test]
    fn preprocess_extreme_and_tiny_images() {
        for (w, h) in [(1, 1), (1, 5000), (5000, 1), (10, 3), (224, 224), (225, 224)] {
            let img = DynamicImage::ImageRgba8(image::RgbaImage::new(w, h));
            assert_eq!(preprocess(&img).unwrap().len(), 3 * 224 * 224, "{w}×{h}");
        }
        assert!(preprocess(&DynamicImage::ImageRgb8(RgbImage::new(0, 0))).is_err());
    }

    // -------------------------------------------------------------- ranking

    #[test]
    fn cosine_edge_cases() {
        assert!((cosine(&[1.0, 0.0], &[2.0, 0.0]) - 1.0).abs() < 1e-6);
        assert!((cosine(&[1.0, 0.0], &[0.0, 3.0])).abs() < 1e-6);
        assert!((cosine(&[1.0, 1.0], &[-1.0, -1.0]) + 1.0).abs() < 1e-6);
        assert_eq!(cosine(&[1.0], &[1.0, 2.0]), 0.0);
        assert_eq!(cosine(&[], &[]), 0.0);
        assert_eq!(cosine(&[0.0, 0.0], &[1.0, 0.0]), 0.0);
        assert_eq!(cosine(&[f32::NAN, 0.0], &[1.0, 0.0]), 0.0);
        let mut v = vec![3.0, 4.0];
        normalize(&mut v);
        assert_eq!(v, vec![0.6, 0.8]);
        let mut zero = vec![0.0; 3];
        normalize(&mut zero);
        assert_eq!(zero, vec![0.0; 3]);
    }

    #[test]
    fn rank_sorts_filters_and_skips_mismatched_vectors() {
        let query = [1.0, 0.0];
        let items = vec![
            (1, vec![0.0, 1.0]),  // 0
            (2, vec![1.0, 1.0]),  // 0.707
            (3, vec![1.0, 0.0]),  // 1
            (4, vec![1.0]),       // falsche Länge
            (5, vec![]),          // leer
            (6, vec![-1.0, 0.0]), // -1
            (7, vec![2.0, 2.0]),  // 0.707, Gleichstand mit 2
            (8, vec![f32::NAN, 1.0]),
        ];
        let hits = rank(&query, &items, 0.5);
        let ids: Vec<i32> = hits.iter().map(|(id, _)| *id).collect();
        assert_eq!(ids, vec![3, 2, 7]);
        assert!((hits[0].1 - 1.0).abs() < 1e-6);
        assert_eq!(rank(&query, &items, -2.0).len(), 6);
        assert!(rank(&[], &items, -2.0).is_empty());
        assert!(rank::<i32>(&query, &[], 0.0).is_empty());
        assert!(relevant::<i32>(Vec::new()).is_empty());
    }

    #[test]
    fn relevant_keeps_standouts_only() {
        // Rauschen um 0,24 (alles über DEFAULT_THRESHOLD) plus drei echte Treffer.
        let mut ranked: Vec<(usize, f32)> = (0..100).map(|i| (i, 0.23 + (i % 10) as f32 * 0.002)).collect();
        ranked.extend([(100, 0.31), (101, 0.30), (102, 0.29)]);
        ranked.sort_by(|a, b| b.1.total_cmp(&a.1));
        let ids: Vec<usize> = relevant(ranked).into_iter().map(|h| h.0).collect();
        assert_eq!(ids, vec![100, 101, 102]);
        // Nur Rauschen: der obere Teil bleibt, nicht alles.
        let noise: Vec<(usize, f32)> = (0..100).rev().map(|i| (i, 0.23 + i as f32 * 0.0003)).collect();
        let kept = relevant(noise).len();
        assert!((1..40).contains(&kept), "{kept}");
        // Bester Treffer bleibt immer, auch allein.
        assert_eq!(relevant(vec![(1, 0.5)]).len(), 1);
        assert!(relevant(vec![(1, 0.1)]).is_empty(), "unter DEFAULT_THRESHOLD");
    }

    // ----------------------------------------------------------- safetensors

    fn safetensors(dtype: &str, shape: &[usize], values: &[f32]) -> Vec<u8> {
        let header = serde_json::json!({
            "__metadata__": {"format": "pt"},
            "linear.weight": {"dtype": dtype, "shape": shape, "data_offsets": [0, values.len() * 4]},
        })
        .to_string();
        let mut bytes = (header.len() as u64).to_le_bytes().to_vec();
        bytes.extend_from_slice(header.as_bytes());
        values.iter().for_each(|v| bytes.extend_from_slice(&v.to_le_bytes()));
        bytes
    }

    #[test]
    fn parses_dense_safetensors() {
        let (values, out_dim, in_dim) = parse_dense(&safetensors("F32", &[2, 3], &[1.0, 2.0, 3.0, 4.0, 5.0, 6.0])).unwrap();
        assert_eq!((out_dim, in_dim), (2, 3));
        assert_eq!(values, vec![1.0, 2.0, 3.0, 4.0, 5.0, 6.0]);
        assert!(parse_dense(&safetensors("F16", &[2, 3], &[0.0; 6])).is_err());
        assert!(parse_dense(&safetensors("F32", &[2, 4], &[0.0; 6])).is_err());
        let mut truncated = safetensors("F32", &[2, 3], &[0.0; 6]);
        truncated.truncate(truncated.len() - 1);
        assert!(parse_dense(&truncated).is_err());
        assert!(parse_dense(&[1, 2, 3]).is_err());
        assert!(parse_dense(&u64::MAX.to_le_bytes()).is_err());
    }

    // -------------------------------------------------------------- download

    /// Minimaler HTTP-Server: liefert `body` (mit Range-Unterstützung, falls
    /// `ranges`) für jede Anfrage; zählt Anfragen.
    fn serve(body: Vec<u8>, ranges: bool) -> (String, Arc<AtomicUsize>) {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let url = format!("http://{}/file", listener.local_addr().unwrap());
        let count = Arc::new(AtomicUsize::new(0));
        let counter = count.clone();
        thread::spawn(move || {
            for stream in listener.incoming() {
                let Ok(mut stream) = stream else { continue };
                counter.fetch_add(1, Ordering::SeqCst);
                let mut reader = BufReader::new(stream.try_clone().unwrap());
                let mut start = 0usize;
                loop {
                    let mut line = String::new();
                    if reader.read_line(&mut line).unwrap_or(0) == 0 || line == "\r\n" {
                        break;
                    }
                    if let Some(value) = line.to_ascii_lowercase().strip_prefix("range: bytes=") {
                        start = value.trim().trim_end_matches('-').parse().unwrap_or(0);
                    }
                }
                let (status, slice) =
                    if ranges && start > 0 { ("206 Partial Content", &body[start..]) } else { ("200 OK", &body[..]) };
                let head = format!("HTTP/1.1 {status}\r\nContent-Length: {}\r\nConnection: close\r\n\r\n", slice.len());
                let _ = stream.write_all(head.as_bytes());
                let _ = stream.write_all(slice);
            }
        });
        (url, count)
    }

    fn spec(name: &'static str, url: String, body: &[u8]) -> ModelFile {
        ModelFile {
            name,
            url: Box::leak(url.into_boxed_str()),
            size: body.len() as u64,
            sha256: Box::leak(hex(&sha2::Sha256::digest(body)).into_boxed_str()),
        }
    }

    #[test]
    fn download_verifies_reports_progress_and_skips_existing() {
        let body: Vec<u8> = (0..700_000u32).map(|i| (i % 251) as u8).collect();
        let (url, count) = serve(body.clone(), true);
        let dir = temp_dir("dl-ok");
        let files = [spec("a.bin", url, &body)];
        let mut calls = Vec::new();
        download_files(&files, &dir, &AtomicBool::new(false), &mut |done, total| calls.push((done, total))).unwrap();
        assert_eq!(fs::read(dir.join("a.bin")).unwrap(), body);
        assert!(!dir.join("a.bin.part").exists());
        assert_eq!(calls.first(), Some(&(0, body.len() as u64)));
        assert_eq!(calls.last(), Some(&(body.len() as u64, body.len() as u64)));
        assert!(calls.windows(2).all(|w| w[0].0 <= w[1].0));

        // Zweiter Aufruf: Datei ist gültig → kein Netzzugriff.
        download_files(&files, &dir, &AtomicBool::new(false), &mut |_, _| {}).unwrap();
        assert_eq!(count.load(Ordering::SeqCst), 1);

        // Beschädigte Datei gleicher Größe wird neu geladen.
        let mut broken = body.clone();
        broken[10] ^= 0xff;
        fs::write(dir.join("a.bin"), &broken).unwrap();
        download_files(&files, &dir, &AtomicBool::new(false), &mut |_, _| {}).unwrap();
        assert_eq!(fs::read(dir.join("a.bin")).unwrap(), body);
        assert_eq!(count.load(Ordering::SeqCst), 2);
    }

    #[test]
    fn download_resumes_partial_file() {
        let body: Vec<u8> = (0..500_000u32).map(|i| (i * 7 % 256) as u8).collect();
        for ranges in [true, false] {
            let (url, _) = serve(body.clone(), ranges);
            let dir = temp_dir(&format!("dl-resume-{ranges}"));
            fs::write(dir.join("b.bin.part"), &body[..123_456]).unwrap();
            let files = [spec("b.bin", url, &body)];
            let mut first = None;
            download_files(&files, &dir, &AtomicBool::new(false), &mut |done, _| {
                if done > 0 && first.is_none() {
                    first = Some(done);
                }
            })
            .unwrap();
            assert_eq!(fs::read(dir.join("b.bin")).unwrap(), body, "ranges={ranges}");
            if ranges {
                assert_eq!(first, Some(123_456));
            }
        }
    }

    #[test]
    fn download_rejects_wrong_checksum_and_cancel() {
        let body = vec![42u8; 300_000];
        let (url, _) = serve(body.clone(), true);
        let dir = temp_dir("dl-bad");
        let mut file = spec("c.bin", url.clone(), &body);
        file.sha256 = "0000000000000000000000000000000000000000000000000000000000000000";
        let error = download_files(&[file], &dir, &AtomicBool::new(false), &mut |_, _| {}).unwrap_err();
        assert!(error.to_string().contains("Prüfsumme"), "{error}");
        assert!(!dir.join("c.bin").exists() && !dir.join("c.bin.part").exists());

        // Falsche Größe (Server liefert mehr als erwartet).
        let mut small = spec("d.bin", url.clone(), &body);
        small.size = 1000;
        assert!(download_files(&[small], &dir, &AtomicBool::new(false), &mut |_, _| {}).is_err());
        assert!(!dir.join("d.bin").exists());

        let cancel = AtomicBool::new(true);
        let error = download_files(&[spec("e.bin", url, &body)], &dir, &cancel, &mut |_, _| {}).unwrap_err();
        assert!(error.to_string().contains("abgebrochen"));
        assert!(!dir.join("e.bin").exists());
    }

    #[test]
    fn model_file_table_is_consistent() {
        let names: std::collections::HashSet<_> = MODEL_FILES.iter().map(|file| file.name).collect();
        assert_eq!(names.len(), MODEL_FILES.len());
        for file in &MODEL_FILES {
            assert_eq!(file.sha256.len(), 64);
            assert!(file.sha256.chars().all(|c| c.is_ascii_hexdigit() && !c.is_ascii_uppercase()));
            assert!(file.url.starts_with("https://huggingface.co/"));
        }
        assert!(download_size() < 400_000_000);
        let dir = temp_dir("missing");
        assert!(!is_downloaded(&dir));
        let error = ClipModel::open(&dir).unwrap_err().to_string();
        assert!(error.contains("herunterladen"), "{error}");
    }

    #[test]
    fn clip_model_is_send_and_sync() {
        fn check<T: Send + Sync>() {}
        check::<ClipModel>();
    }

    // ---------------------------------------------- validation (#[ignore])

    const SCRATCH: &str = "../_persist/dl/semantic";

    fn validation_dirs() -> (PathBuf, PathBuf) {
        let base = std::env::var_os("SEMANTIC_TEST_DIR").map(PathBuf::from).unwrap_or_else(|| PathBuf::from(SCRATCH));
        (base.join("models"), base.join("photos"))
    }

    fn validation_model() -> ClipModel {
        let (models, _) = validation_dirs();
        if !is_downloaded(&models) {
            download(&models, &mut |_, _| {}).unwrap();
        }
        ClipModel::open(&models).unwrap()
    }

    /// Lädt die echten Modelle (~227 MB) nach `$SEMANTIC_TEST_DIR/models`.
    #[test]
    #[ignore]
    fn real_download() {
        let (models, _) = validation_dirs();
        let mut last = (0, 0);
        let start = std::time::Instant::now();
        download(&models, &mut |done, total| last = (done, total)).unwrap();
        println!("download: {:?} in {:.1?}", last, start.elapsed());
        assert_eq!(last.0, download_size());
        assert!(is_downloaded(&models));
    }

    /// Erwartet Fotos `dog.jpg`, `cat.jpg`, … in `$SEMANTIC_TEST_DIR/photos`.
    #[test]
    #[ignore]
    fn real_accuracy() {
        let model = validation_model();
        let (_, photos) = validation_dirs();
        let names = ["dog", "cat", "beach", "mountain", "car", "food", "city", "flower", "sunset", "bicycle"];
        let mut items = Vec::new();
        for name in names {
            items.push((name, model.embed_file(&photos.join(format!("{name}.jpg"))).unwrap()));
        }
        let queries: &[(&str, &str)] = &[
            ("Hund", "dog"),
            ("dog", "dog"),
            ("ein Hund", "dog"),
            ("hund", "dog"),
            ("Katze", "cat"),
            ("cat", "cat"),
            ("katze", "cat"),
            ("Strand", "beach"),
            ("beach", "beach"),
            ("Strand mit Palmen", "beach"),
            ("Berge", "mountain"),
            ("Berg mit Schnee", "mountain"),
            ("mountain", "mountain"),
            ("Auto", "car"),
            ("car", "car"),
            ("Essen", "food"),
            ("Pizza", "food"),
            ("food", "food"),
            ("Stadt", "city"),
            ("Skyline", "city"),
            ("city", "city"),
            ("Blume", "flower"),
            ("Sonnenblume", "flower"),
            ("flower", "flower"),
            ("Sonnenuntergang", "sunset"),
            ("sunset", "sunset"),
            ("Fahrrad", "bicycle"),
            ("bicycle", "bicycle"),
        ];
        let mut correct = 0;
        println!("| Anfrage | erwartet | Platz 1 (Score) | Platz 2 (Score) | Score erwartet |");
        println!("|---|---|---|---|---|");
        for (query, expected) in queries {
            let q = model.embed_text(query).unwrap();
            let hits = rank(&q, &items, -1.0);
            let expected_score = hits.iter().find(|(name, _)| name == expected).map(|h| h.1).unwrap();
            let ok = hits[0].0 == *expected;
            correct += usize::from(ok);
            println!(
                "| {query} | {expected} | {}{} ({:.3}) | {} ({:.3}) | {:.3} |",
                if ok { "" } else { "✗ " },
                hits[0].0,
                hits[0].1,
                hits[1].0,
                hits[1].1,
                expected_score
            );
        }
        println!("Top-1: {correct}/{}", queries.len());
        let threshold_hits = rank(&model.embed_text("Hund").unwrap(), &items, DEFAULT_THRESHOLD);
        println!("Treffer über DEFAULT_THRESHOLD für 'Hund': {threshold_hits:?}");
        assert!(correct * 10 >= queries.len() * 9, "Top-1 {correct}/{}", queries.len());
    }

    /// Zeitmessung (mit `--release` ausführen).
    #[test]
    #[ignore]
    fn real_timing() {
        let model = validation_model();
        let (_, photos) = validation_dirs();
        let path = photos.join("cat.jpg");
        let start = std::time::Instant::now();
        model.warm_up().unwrap();
        println!("Sitzungen laden: {:.1?}", start.elapsed());
        let image = decode_oriented(&path).unwrap();
        let big = image.resize_exact(6000, 4000, FilterType::Triangle);
        let runs = 10;
        let start = std::time::Instant::now();
        for _ in 0..runs {
            model.embed_file(&path).unwrap();
        }
        println!("embed_image (960px-JPEG, inkl. Dekodieren): {:.1?}/Bild", start.elapsed() / runs);
        let start = std::time::Instant::now();
        for _ in 0..runs {
            model.embed_image(&image).unwrap();
        }
        println!("embed_dynamic_image (960px, ohne Dekodieren): {:.1?}/Bild", start.elapsed() / runs);
        let start = std::time::Instant::now();
        for _ in 0..runs {
            preprocess(&big).unwrap();
        }
        println!("preprocess 24 MP: {:.1?}/Bild", start.elapsed() / runs);
        let start = std::time::Instant::now();
        for _ in 0..runs {
            model.embed_text("Hund am Strand").unwrap();
        }
        println!("embed_text: {:.1?}", start.elapsed() / runs);
        let items: Vec<(usize, Vec<f32>)> = (0..100_000)
            .map(|i| (i, (0..EMBEDDING_DIM).map(|j| ((i * 31 + j * 17) % 97) as f32 - 48.0).collect()))
            .collect();
        let query = model.embed_text("Hund").unwrap();
        let start = std::time::Instant::now();
        let hits = rank(&query, &items, DEFAULT_THRESHOLD);
        println!("rank 100 000 Vektoren: {:.1?} ({} Treffer)", start.elapsed(), hits.len());
    }
}
