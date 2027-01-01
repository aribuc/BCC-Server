//! Offline face detection and recognition.
//!
//! * Detection: **YuNet** (`face_detection_yunet_2023mar.onnx`, MIT license) returns face boxes and
//!   five landmarks (right eye, left eye, tip of the nose, right and left corner of the mouth – each
//!   from the point of view of the person shown, so in the picture the *left* eye comes first).
//! * Features: **SFace** (`face_recognition_sface_2021dec.onnx`, Apache-2.0) computes a
//!   128-dimensional vector from a face aligned to 112×112. Two faces count as
//!   the same person when the cosine similarity is ≥ [`MATCH_THRESHOLD`] (0.363, the published
//!   SFace threshold).
//!
//! Both models come from the OpenCV Zoo and are downloaded once by [`download`] to
//! `paths::models_dir()` (checksum SHA-256). After that everything works offline.
//!
//! Steps for the indexer: [`FaceModels::load`] once per worker thread, then per picture
//! [`FaceModels::analyze_file`] or [`FaceModels::analyze`] (if the picture is already decoded).
//! The results ([`Face`]) have normalised boxes (0..1, relative to the picture turned by EXIF)
//! and L2-normalised feature vectors – matching `catalog::NewFace`.
//! Grouping of unknown faces: [`cluster`]; suggestions for people: [`PersonIndex`] /
//! [`suggest_person`].
//!
//! ONNX Runtime allows only **one** `Environment` per process; [`ort_environment`] provides it
//! and should be used by other modules (content search) too.

use std::{
    collections::HashMap,
    fs,
    io::{Read, Write},
    path::{Path, PathBuf},
    sync::{
        atomic::{AtomicBool, Ordering},
        OnceLock,
    },
    time::Duration,
};

use anyhow::{anyhow, bail, Context, Result};
use image::{imageops, DynamicImage, ImageDecoder, ImageReader, RgbImage};
use ort::{
    environment::Environment,
    session::{builder::GraphOptimizationLevel, Session},
    value::Tensor,
};
use sha2::{Digest, Sha256};

use crate::paths;

// ---------------------------------------------------------------------------------------------
// Constants and models
// ---------------------------------------------------------------------------------------------

/// File name of the YuNet detection model.
pub const DETECTOR_FILE: &str = "face_detection_yunet_2023mar.onnx";
/// File name of the SFace feature model.
pub const RECOGNIZER_FILE: &str = "face_recognition_sface_2021dec.onnx";
/// Length of a feature vector.
pub const EMBEDDING_DIM: usize = 128;
/// Cosine threshold of SFace: from here on a pair counts as the same person.
pub const MATCH_THRESHOLD: f32 = 0.363;
/// Side length of the (fixed) YuNet input.
pub const DETECTOR_INPUT: u32 = 640;
/// Side length of the aligned SFace input.
pub const ALIGNED_SIZE: u32 = 112;

/// Text for "About"/licenses in the UI.
pub const ATTRIBUTION: &str = "Gesichtserkennung: YuNet (face_detection_yunet_2023mar, MIT-Lizenz, \
     © Shiqi Yu et al.) und SFace (face_recognition_sface_2021dec, Apache-2.0, © Yaoyao Zhong et al.), \
     bereitgestellt über OpenCV Zoo (github.com/opencv/opencv_zoo).";

/// Description of a model file that can be downloaded.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct ModelFile {
    pub file_name: &'static str,
    /// Download sources in order of preference (all deliver the same file).
    pub urls: &'static [&'static str],
    /// SHA-256 in Kleinbuchstaben-Hex.
    pub sha256: &'static str,
    /// Size in bytes.
    pub size: u64,
    pub license: &'static str,
}

/// The two models that are needed (about 39 MB together).
pub const MODELS: [ModelFile; 2] = [
    ModelFile {
        file_name: DETECTOR_FILE,
        urls: &[
            "https://media.githubusercontent.com/media/opencv/opencv_zoo/main/models/face_detection_yunet/face_detection_yunet_2023mar.onnx",
            "https://huggingface.co/opencv/face_detection_yunet/resolve/main/face_detection_yunet_2023mar.onnx",
        ],
        sha256: "8f2383e4dd3cfbb4553ea8718107fc0423210dc964f9f4280604804ed2552fa4",
        size: 232_589,
        license: "MIT",
    },
    ModelFile {
        file_name: RECOGNIZER_FILE,
        urls: &[
            "https://media.githubusercontent.com/media/opencv/opencv_zoo/main/models/face_recognition_sface/face_recognition_sface_2021dec.onnx",
            "https://huggingface.co/opencv/face_recognition_sface/resolve/main/face_recognition_sface_2021dec.onnx",
        ],
        sha256: "0ba9fbfa01b5270c96627c4ef784da859931e02f04419c829e83484087c34e79",
        size: 38_696_353,
        license: "Apache-2.0",
    },
];

/// Default folder of the models (`paths::models_dir()`).
pub fn default_models_dir() -> Result<PathBuf> {
    paths::models_dir().context("Kein Datenverzeichnis für Modelle gefunden")
}

/// Are both models in the folder (with the right size)? Does not check the checksum –
/// that is checked while downloading.
pub fn models_present(dir: &Path) -> bool {
    MODELS.iter().all(|model| {
        fs::metadata(dir.join(model.file_name)).is_ok_and(|meta| meta.is_file() && meta.len() == model.size)
    })
}

/// [`models_present`] for the default model folder.
pub fn models_available() -> bool {
    default_models_dir().is_ok_and(|dir| models_present(&dir))
}

// ---------------------------------------------------------------------------------------------
// Download
// ---------------------------------------------------------------------------------------------

/// Downloads missing models to `paths::models_dir()` and returns the folder.
/// `progress(loaded, total)` in bytes over both files. Blocks – call it in the background.
pub fn download(progress: &mut dyn FnMut(u64, u64)) -> Result<PathBuf> {
    let dir = default_models_dir()?;
    download_to(&dir, &AtomicBool::new(false), progress)?;
    Ok(dir)
}

/// Like [`download`], but with a target folder and a flag to cancel. Files that are already there with
/// the right checksum are skipped; every file is written to a temporary file,
/// checked and only then renamed.
pub fn download_to(dir: &Path, cancel: &AtomicBool, progress: &mut dyn FnMut(u64, u64)) -> Result<()> {
    fs::create_dir_all(dir)
        .with_context(|| format!("Modellverzeichnis „{}“ kann nicht angelegt werden", dir.display()))?;
    let total: u64 = MODELS.iter().map(|model| model.size).sum();
    let mut done = 0u64;
    progress(done, total);

    let agent: ureq::Agent = ureq::Agent::config_builder()
        .timeout_connect(Some(Duration::from_secs(20)))
        .timeout_per_read(Some(Duration::from_secs(60)))
        .user_agent("mediasorter-model-download/1")
        .build()
        .into();

    for model in &MODELS {
        let target = dir.join(model.file_name);
        if file_matches(&target, model) {
            done += model.size;
            progress(done, total);
            continue;
        }

        let mut errors = Vec::new();
        let mut ok = false;
        for url in model.urls {
            if cancel.load(Ordering::Relaxed) {
                bail!("Download abgebrochen");
            }
            let result = agent.get(*url).call().map_err(|error| anyhow!("{error}")).and_then(|response| {
                let reader = response.into_body().into_reader();
                let base = done;
                write_verified(reader, &target, model, cancel, &mut |bytes| progress(base + bytes, total))
            });
            match result {
                Ok(()) => {
                    ok = true;
                    break;
                }
                Err(error) if cancel.load(Ordering::Relaxed) => return Err(error),
                Err(error) => errors.push(format!("{url}: {error:#}")),
            }
        }
        if !ok {
            bail!("Modell „{}“ konnte nicht geladen werden:\n{}", model.file_name, errors.join("\n"));
        }
        done += model.size;
        progress(done, total);
    }
    Ok(())
}

fn file_matches(path: &Path, model: &ModelFile) -> bool {
    let Ok(meta) = fs::metadata(path) else { return false };
    if !meta.is_file() || meta.len() != model.size {
        return false;
    }
    let Ok(mut file) = fs::File::open(path) else { return false };
    let mut hasher = Sha256::new();
    let mut buffer = vec![0u8; 64 * 1024];
    loop {
        match file.read(&mut buffer) {
            Ok(0) => break,
            Ok(n) => hasher.update(&buffer[..n]),
            Err(_) => return false,
        }
    }
    hex(&hasher.finalize()) == model.sha256
}

fn hex(bytes: &[u8]) -> String {
    bytes.iter().map(|byte| format!("{byte:02x}")).collect()
}

/// Writes `reader` to `target` through a temporary file, checks size and SHA-256 and only then
/// renames it. On an error or when cancelled no partial file is left behind.
fn write_verified(
    mut reader: impl Read,
    target: &Path,
    model: &ModelFile,
    cancel: &AtomicBool,
    progress: &mut dyn FnMut(u64),
) -> Result<()> {
    let dir = target.parent().context("Zielpfad ohne Verzeichnis")?;
    let temp = dir.join(format!(".{}.{}.part", model.file_name, std::process::id()));
    let result = (|| -> Result<()> {
        let mut file = fs::File::create(&temp)
            .with_context(|| format!("Temporäre Datei „{}“ kann nicht angelegt werden", temp.display()))?;
        let mut hasher = Sha256::new();
        let mut buffer = vec![0u8; 64 * 1024];
        let mut written = 0u64;
        loop {
            if cancel.load(Ordering::Relaxed) {
                bail!("Download abgebrochen");
            }
            let n = match reader.read(&mut buffer) {
                Ok(0) => break,
                Ok(n) => n,
                Err(error) if error.kind() == std::io::ErrorKind::Interrupted => continue,
                Err(error) => return Err(error).context("Verbindung unterbrochen"),
            };
            written += n as u64;
            if written > model.size {
                bail!("Datei ist größer als erwartet ({} Bytes)", model.size);
            }
            hasher.update(&buffer[..n]);
            file.write_all(&buffer[..n]).context("Schreiben fehlgeschlagen (Speicherplatz?)")?;
            progress(written);
        }
        if written != model.size {
            bail!("Unvollständiger Download: {written} von {} Bytes", model.size);
        }
        let digest = hex(&hasher.finalize());
        if digest != model.sha256 {
            bail!("Prüfsumme stimmt nicht (erwartet {}, erhalten {digest})", model.sha256);
        }
        file.sync_all().context("Schreiben fehlgeschlagen")?;
        drop(file);
        if let Err(error) = fs::rename(&temp, target) {
            // Windows: target may be write-protected/present – delete it once and try again.
            let _ = fs::remove_file(target);
            fs::rename(&temp, target).with_context(|| {
                format!("„{}“ kann nicht ersetzt werden ({error}) – wird die Datei gerade benutzt?", target.display())
            })?;
        }
        Ok(())
    })();
    if result.is_err() {
        let _ = fs::remove_file(&temp);
    }
    result
}

// ---------------------------------------------------------------------------------------------
// ONNX Runtime
// ---------------------------------------------------------------------------------------------

static ENVIRONMENT: OnceLock<std::result::Result<Environment, String>> = OnceLock::new();

/// The process-wide ONNX Runtime environment (ort allows only one per process).
/// Other modules that use ort should use exactly this one.
#[cfg(not(any(windows, target_os = "linux")))]
fn builder() -> std::result::Result<ort::environment::EnvironmentBuilder, String> {
    Ok(ort::init())
}

/// Linux: load the library from the distribution's package; if it is missing, an error instead of a panic.
#[cfg(target_os = "linux")]
fn builder() -> std::result::Result<ort::environment::EnvironmentBuilder, String> {
    const PLACES: [&str; 4] = [
        "/usr/lib/libonnxruntime.so",
        "/usr/lib64/libonnxruntime.so.1",
        "/usr/lib/x86_64-linux-gnu/libonnxruntime.so.1",
        "/usr/local/lib/libonnxruntime.so",
    ];
    let library = std::env::var_os("ORT_DYLIB_PATH")
        .map(PathBuf::from)
        .into_iter()
        .chain(PLACES.map(PathBuf::from))
        .find(|path| path.is_file())
        .ok_or("Das Paket „onnxruntime“ ist nicht installiert (Arch: sudo pacman -S onnxruntime-cpu)")?;
    ort::init_from(library).map_err(|e| e.to_string())
}

/// Windows: load `onnxruntime.dll` next to the .exe; if it is missing, an error instead of a panic.
#[cfg(windows)]
fn builder() -> std::result::Result<ort::environment::EnvironmentBuilder, String> {
    let exe = std::env::current_exe().map_err(|e| e.to_string())?;
    let mut dll = exe.with_file_name("onnxruntime.dll");
    // Development (cargo test/run): path from .cargo/config.toml, because test exes are not in target\debug.
    if !dll.is_file() {
        if let Some(path) = std::env::var_os("ORT_DYLIB_PATH") {
            dll = path.into();
        }
    }
    if !dll.is_file() {
        return Err(format!("{} fehlt", dll.display()));
    }
    ort::init_from(dll).map_err(|e| e.to_string())
}

pub fn ort_environment() -> Result<&'static Environment> {
    ENVIRONMENT
        .get_or_init(|| builder()?.with_name("mediasorter").with_telemetry(false).build().map_err(|e| e.to_string()))
        .as_ref()
        .map_err(|error| anyhow!("ONNX Runtime konnte nicht gestartet werden: {error}"))
}

fn load_session(env: &Environment, path: &Path, threads: usize) -> Result<Session> {
    if !path.is_file() {
        bail!("Modell „{}“ fehlt – bitte die Gesichtserkennungs-Modelle herunterladen", path.display());
    }
    let wrap = |error: ort::Error<ort::session::builder::SessionBuilder>| anyhow!("{error}");
    Session::builder(env)
        .map_err(|error| anyhow!("{error}"))?
        .with_optimization_level(GraphOptimizationLevel::Level3)
        .map_err(wrap)?
        .with_intra_threads(threads.max(1))
        .map_err(wrap)?
        .with_inter_threads(1)
        .map_err(wrap)?
        .with_intra_op_spinning(false)
        .map_err(wrap)?
        .commit_from_file(path)
        .map_err(|error| anyhow!("Modell „{}“ kann nicht geladen werden: {error}", path.display()))
}

// ---------------------------------------------------------------------------------------------
// Datentypen
// ---------------------------------------------------------------------------------------------

/// Settings of the face detection.
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct DetectOptions {
    /// Minimum confidence (0..1). OpenCV uses 0.9; 0.8 finds a few more profiles.
    pub score_threshold: f32,
    /// IoU limit of the non-maximum suppression.
    pub nms_threshold: f32,
    /// Smaller faces (shorter side of the box in pixels of the original picture) are dropped
    /// because their features are useless.
    pub min_face_size: f32,
    /// At most this many faces per picture (the most certain ones).
    pub max_faces: usize,
    /// Also search large pictures in 2×2 overlapping tiles (finds small faces in
    /// group photos, costs about five times the detection time).
    pub tiled: bool,
}

impl Default for DetectOptions {
    fn default() -> Self {
        Self { score_threshold: 0.8, nms_threshold: 0.3, min_face_size: 20.0, max_faces: 64, tiled: false }
    }
}

/// A detected face in pixel coordinates of the given picture (internal).
#[derive(Clone, Debug, PartialEq)]
struct Detection {
    x: f32,
    y: f32,
    w: f32,
    h: f32,
    score: f32,
    landmarks: [[f32; 2]; 5],
}

/// A detected face: box and landmarks normalised (0..1), relative to the given
/// picture (turned by EXIF).
#[derive(Clone, Debug, PartialEq)]
pub struct DetectedFace {
    pub x: f32,
    pub y: f32,
    pub w: f32,
    pub h: f32,
    pub score: f32,
    /// Right eye, left eye, nose, right corner of the mouth, left corner of the mouth (from the person's view).
    pub landmarks: [[f32; 2]; 5],
}

/// Face with feature vector (L2-normalised, [`EMBEDDING_DIM`] values) – fields like `catalog::NewFace`.
#[derive(Clone, Debug, PartialEq)]
pub struct Face {
    pub x: f32,
    pub y: f32,
    pub w: f32,
    pub h: f32,
    pub score: f32,
    pub landmarks: [[f32; 2]; 5],
    pub embedding: Vec<f32>,
}

fn as_rgb(image: &DynamicImage) -> std::borrow::Cow<'_, RgbImage> {
    match image.as_rgb8() {
        Some(rgb) => std::borrow::Cow::Borrowed(rgb),
        None => std::borrow::Cow::Owned(image.to_rgb8()),
    }
}

fn normalized(detection: &Detection, width: f32, height: f32) -> DetectedFace {
    let x0 = detection.x.clamp(0.0, width);
    let y0 = detection.y.clamp(0.0, height);
    let x1 = (detection.x + detection.w).clamp(0.0, width);
    let y1 = (detection.y + detection.h).clamp(0.0, height);
    DetectedFace {
        x: x0 / width,
        y: y0 / height,
        w: (x1 - x0) / width,
        h: (y1 - y0) / height,
        score: detection.score,
        landmarks: detection.landmarks.map(|[x, y]| [x / width, y / height]),
    }
}

// ---------------------------------------------------------------------------------------------
// Engine
// ---------------------------------------------------------------------------------------------

/// Loaded models. Cannot be used at the same time (`&mut self`), but `Send`:
/// create one instance per worker thread. Loading takes about 0.1–0.3 s.
pub struct FaceModels {
    detector: Session,
    recognizer: Session,
    options: DetectOptions,
}

impl FaceModels {
    /// Are the models in `paths::models_dir()`?
    pub fn available() -> bool {
        models_available()
    }

    /// Downloads missing models to `paths::models_dir()`; `progress(bytes loaded, bytes in total)`.
    pub fn download(progress: &mut dyn FnMut(u64, u64)) -> Result<()> {
        download(progress).map(|_| ())
    }

    /// Loads both models from `paths::models_dir()` with 2 compute threads.
    pub fn load() -> Result<Self> {
        Self::load_from(&default_models_dir()?, 2)
    }

    /// Loads both models from `dir`; `threads` = intra-op threads of ONNX Runtime.
    pub fn load_from(dir: &Path, threads: usize) -> Result<Self> {
        let env = ort_environment()?;
        let detector = load_session(env, &dir.join(DETECTOR_FILE), threads)?;
        let recognizer = load_session(env, &dir.join(RECOGNIZER_FILE), threads)?;
        Ok(Self { detector, recognizer, options: DetectOptions::default() })
    }

    pub fn options(&self) -> DetectOptions {
        self.options
    }

    pub fn set_options(&mut self, options: DetectOptions) {
        self.options = options;
    }

    /// Decodes the file (with EXIF rotation), detects faces and computes their features.
    pub fn analyze_file(&mut self, path: &Path) -> Result<Vec<Face>> {
        let image = decode_oriented(path)?;
        self.analyze(&image).with_context(|| format!("Gesichtserkennung für „{}“ fehlgeschlagen", path.display()))
    }

    /// Detection + features in one step (converts the picture only once).
    pub fn analyze(&mut self, image: &DynamicImage) -> Result<Vec<Face>> {
        let rgb = as_rgb(image);
        let (width, height) = (rgb.width() as f32, rgb.height() as f32);
        let mut faces = Vec::new();
        for detection in self.detect_px(&rgb)? {
            let embedding = self.embed_px(&rgb, &detection.landmarks)?;
            let d = normalized(&detection, width, height);
            faces.push(Face { x: d.x, y: d.y, w: d.w, h: d.h, score: d.score, landmarks: d.landmarks, embedding });
        }
        Ok(faces)
    }

    /// Only detection, by falling confidence, filtered by [`DetectOptions`].
    pub fn detect(&mut self, image: &DynamicImage) -> Result<Vec<DetectedFace>> {
        let rgb = as_rgb(image);
        let (width, height) = (rgb.width() as f32, rgb.height() as f32);
        Ok(self.detect_px(&rgb)?.iter().map(|d| normalized(d, width, height)).collect())
    }

    /// Feature vector (L2-normalised) for a face from [`detect`](Self::detect) on the same picture.
    pub fn embed(&mut self, image: &DynamicImage, face: &DetectedFace) -> Result<Vec<f32>> {
        let rgb = as_rgb(image);
        let (width, height) = (rgb.width() as f32, rgb.height() as f32);
        self.embed_px(&rgb, &face.landmarks.map(|[x, y]| [x * width, y * height]))
    }

    fn detect_px(&mut self, image: &RgbImage) -> Result<Vec<Detection>> {
        let (width, height) = image.dimensions();
        if width == 0 || height == 0 {
            return Ok(Vec::new());
        }
        let options = self.options;
        let mut candidates = Vec::new();
        for rect in detection_tiles(width, height, options.tiled) {
            let (input, scale) = letterbox(image, rect, DETECTOR_INPUT);
            let found = self.run_detector(input, options.score_threshold)?;
            candidates.extend(found.into_iter().map(|d| map_back(d, scale, rect)));
        }
        let mut detections = nms(candidates, options.nms_threshold, options.tiled);
        detections.retain(|d| d.w.min(d.h) >= options.min_face_size);
        detections.truncate(options.max_faces);
        Ok(detections)
    }

    fn embed_px(&mut self, image: &RgbImage, landmarks: &[[f32; 2]; 5]) -> Result<Vec<f32>> {
        let aligned =
            align_face(image, landmarks).context("Gesicht kann nicht ausgerichtet werden (Landmarken entartet)")?;
        self.embed_aligned(&aligned)
    }

    /// Feature vector for a 112×112 face that is already aligned.
    pub fn embed_aligned(&mut self, aligned: &RgbImage) -> Result<Vec<f32>> {
        if aligned.dimensions() != (ALIGNED_SIZE, ALIGNED_SIZE) {
            bail!("Ausgerichtetes Gesicht muss {ALIGNED_SIZE}×{ALIGNED_SIZE} Pixel groß sein");
        }
        let plane = (ALIGNED_SIZE * ALIGNED_SIZE) as usize;
        let mut data = vec![0f32; 3 * plane];
        for (i, pixel) in aligned.pixels().enumerate() {
            // SFace expects RGB (OpenCV: blobFromImage(..., swapRB = true) on BGR).
            data[i] = pixel[0] as f32;
            data[plane + i] = pixel[1] as f32;
            data[2 * plane + i] = pixel[2] as f32;
        }
        let size = ALIGNED_SIZE as usize;
        let tensor = Tensor::from_array(([1usize, 3, size, size], data)).map_err(|e| anyhow!("{e}"))?;
        let outputs =
            self.recognizer.run(ort::inputs![tensor]).map_err(|e| anyhow!("SFace-Inferenz fehlgeschlagen: {e}"))?;
        let (_, values) = outputs[0].try_extract_tensor::<f32>().map_err(|e| anyhow!("{e}"))?;
        if values.len() != EMBEDDING_DIM {
            bail!("SFace lieferte {} statt {EMBEDDING_DIM} Werte", values.len());
        }
        let mut embedding = values.to_vec();
        normalize(&mut embedding);
        Ok(embedding)
    }

    fn run_detector(&mut self, input: Vec<f32>, threshold: f32) -> Result<Vec<Detection>> {
        let size = DETECTOR_INPUT as usize;
        let tensor = Tensor::from_array(([1usize, 3, size, size], input)).map_err(|e| anyhow!("{e}"))?;
        let outputs = self
            .detector
            .run(ort::inputs!["input" => tensor])
            .map_err(|e| anyhow!("YuNet-Inferenz fehlgeschlagen: {e}"))?;
        let mut levels = Vec::with_capacity(STRIDES.len());
        for stride in STRIDES {
            let get = |name: &str| -> Result<Vec<f32>> {
                let key = format!("{name}_{stride}");
                let value = outputs.get(key.as_str()).with_context(|| format!("YuNet-Ausgabe {key} fehlt"))?;
                let (_, data) = value.try_extract_tensor::<f32>().map_err(|e| anyhow!("{e}"))?;
                Ok(data.to_vec())
            };
            levels.push(Level { stride, cls: get("cls")?, obj: get("obj")?, bbox: get("bbox")?, kps: get("kps")? });
        }
        decode_yunet(&levels, size, threshold)
    }
}

/// Decodes a picture and applies the EXIF orientation.
pub fn decode_oriented(path: &Path) -> Result<DynamicImage> {
    let mut decoder = ImageReader::open(path)
        .with_context(|| format!("Bild „{}“ kann nicht geöffnet werden", path.display()))?
        .with_guessed_format()
        .with_context(|| format!("Bild „{}“ kann nicht gelesen werden", path.display()))?
        .into_decoder()
        .with_context(|| format!("Bildformat von „{}“ wird nicht unterstützt", path.display()))?;
    let orientation = decoder.orientation().ok();
    let mut image = DynamicImage::from_decoder(decoder)
        .with_context(|| format!("Bild „{}“ konnte nicht dekodiert werden", path.display()))?;
    if let Some(orientation) = orientation {
        image.apply_orientation(orientation);
    }
    Ok(image)
}

// ---------------------------------------------------------------------------------------------
// YuNet: preparation and evaluation
// ---------------------------------------------------------------------------------------------

const STRIDES: [usize; 3] = [8, 16, 32];
/// At most this many candidates go into the NMS (like OpenCV `top_k`).
const NMS_TOP_K: usize = 5000;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
struct Rect {
    x: u32,
    y: u32,
    w: u32,
    h: u32,
}

/// Crops for the detector: always the whole picture, with `tiled` and large pictures also
/// 2×2 overlapping tiles.
fn detection_tiles(width: u32, height: u32, tiled: bool) -> Vec<Rect> {
    let mut rects = vec![Rect { x: 0, y: 0, w: width, h: height }];
    if tiled && width.max(height) > 2 * DETECTOR_INPUT {
        let tw = (width as f32 * 0.6).ceil() as u32;
        let th = (height as f32 * 0.6).ceil() as u32;
        for y in [0, height - th] {
            for x in [0, width - tw] {
                rects.push(Rect { x, y, w: tw, h: th });
            }
        }
    }
    rects
}

/// Scales the crop so that the longer side has `size` pixels, puts it at the top left of a
/// black `size`×`size` field and returns the NCHW tensor in **BGR**, range 0..255
/// (like OpenCV's FaceDetectorYN), and the scale factor.
fn letterbox(image: &RgbImage, rect: Rect, size: u32) -> (Vec<f32>, f32) {
    let scale = size as f32 / rect.w.max(rect.h) as f32;
    let nw = ((rect.w as f32 * scale).round() as u32).clamp(1, size);
    let nh = ((rect.h as f32 * scale).round() as u32).clamp(1, size);
    let view = imageops::crop_imm(image, rect.x, rect.y, rect.w, rect.h);
    let resized = if (nw, nh) == (rect.w, rect.h) {
        view.to_image()
    } else if scale < 1.0 {
        imageops::thumbnail(&*view, nw, nh)
    } else {
        imageops::resize(&*view, nw, nh, imageops::FilterType::Triangle)
    };
    let side = size as usize;
    let plane = side * side;
    let mut data = vec![0f32; 3 * plane];
    for (x, y, pixel) in resized.enumerate_pixels() {
        let i = y as usize * side + x as usize;
        data[i] = pixel[2] as f32;
        data[plane + i] = pixel[1] as f32;
        data[2 * plane + i] = pixel[0] as f32;
    }
    (data, scale)
}

fn map_back(mut detection: Detection, scale: f32, rect: Rect) -> Detection {
    let (ox, oy) = (rect.x as f32, rect.y as f32);
    detection.x = detection.x / scale + ox;
    detection.y = detection.y / scale + oy;
    detection.w /= scale;
    detection.h /= scale;
    for point in &mut detection.landmarks {
        point[0] = point[0] / scale + ox;
        point[1] = point[1] / scale + oy;
    }
    detection
}

struct Level {
    stride: usize,
    cls: Vec<f32>,
    obj: Vec<f32>,
    bbox: Vec<f32>,
    kps: Vec<f32>,
}

/// Anchor-free decoding as in OpenCV's `FaceDetectorYN` (face_detect.cpp).
fn decode_yunet(levels: &[Level], input_size: usize, threshold: f32) -> Result<Vec<Detection>> {
    let mut detections = Vec::new();
    for level in levels {
        let cols = input_size / level.stride;
        let n = cols * cols;
        if level.cls.len() < n || level.obj.len() < n || level.bbox.len() < 4 * n || level.kps.len() < 10 * n {
            bail!("YuNet-Ausgabe für Schrittweite {} hat eine unerwartete Größe", level.stride);
        }
        let stride = level.stride as f32;
        for idx in 0..n {
            let score = (level.cls[idx].clamp(0.0, 1.0) * level.obj[idx].clamp(0.0, 1.0)).sqrt();
            if !(score >= threshold) {
                continue;
            }
            let (r, c) = ((idx / cols) as f32, (idx % cols) as f32);
            let b = &level.bbox[4 * idx..4 * idx + 4];
            let cx = (c + b[0]) * stride;
            let cy = (r + b[1]) * stride;
            let w = b[2].exp() * stride;
            let h = b[3].exp() * stride;
            if !(w.is_finite() && h.is_finite() && cx.is_finite() && cy.is_finite()) {
                continue;
            }
            let k = &level.kps[10 * idx..10 * idx + 10];
            let landmarks = std::array::from_fn(|i| [(k[2 * i] + c) * stride, (k[2 * i + 1] + r) * stride]);
            detections.push(Detection { x: cx - w / 2.0, y: cy - h / 2.0, w, h, score, landmarks });
        }
    }
    Ok(detections)
}

fn overlap(a: &Detection, b: &Detection) -> (f32, f32) {
    let ix = ((a.x + a.w).min(b.x + b.w) - a.x.max(b.x)).max(0.0);
    let iy = ((a.y + a.h).min(b.y + b.h) - a.y.max(b.y)).max(0.0);
    let inter = ix * iy;
    let (area_a, area_b) = (a.w * a.h, b.w * b.h);
    let union = area_a + area_b - inter;
    let iou = if union > 0.0 { inter / union } else { 0.0 };
    let smaller = area_a.min(area_b);
    (iou, if smaller > 0.0 { inter / smaller } else { 0.0 })
}

/// Greedy NMS by falling confidence. `containment`: also drop boxes that lie more than
/// 60 % inside a more certain one (tile edges).
fn nms(mut candidates: Vec<Detection>, threshold: f32, containment: bool) -> Vec<Detection> {
    candidates.sort_by(|a, b| b.score.total_cmp(&a.score));
    candidates.truncate(NMS_TOP_K);
    let mut kept: Vec<Detection> = Vec::new();
    for candidate in candidates {
        let suppressed = kept.iter().any(|k| {
            let (iou, contained) = overlap(k, &candidate);
            iou > threshold || (containment && contained > 0.6)
        });
        if !suppressed {
            kept.push(candidate);
        }
    }
    kept
}

// ---------------------------------------------------------------------------------------------
// SFace: alignment
// ---------------------------------------------------------------------------------------------

/// Reference points (ArcFace template) in the 112×112 picture, in the order of the YuNet landmarks.
const TEMPLATE: [[f32; 2]; 5] =
    [[38.2946, 51.6963], [73.5318, 51.5014], [56.0252, 71.7366], [41.5493, 92.3655], [70.7299, 92.2041]];

/// Similarity transform (rotation, uniform scaling, shift) by least
/// squares (Umeyama without mirroring): `dst ≈ [[a, -b], [b, a]]·src + t`.
/// Returns `[a, b, tx, ty]`, `None` for degenerate points.
fn similarity_transform(src: &[[f32; 2]; 5], dst: &[[f32; 2]; 5]) -> Option<[f32; 4]> {
    let n = src.len() as f64;
    let mean = |points: &[[f32; 2]; 5]| {
        let (sx, sy) = points.iter().fold((0f64, 0f64), |(x, y), p| (x + p[0] as f64, y + p[1] as f64));
        (sx / n, sy / n)
    };
    let (msx, msy) = mean(src);
    let (mdx, mdy) = mean(dst);
    let (mut var, mut dot, mut cross) = (0f64, 0f64, 0f64);
    for (s, d) in src.iter().zip(dst) {
        let (sx, sy) = (s[0] as f64 - msx, s[1] as f64 - msy);
        let (dx, dy) = (d[0] as f64 - mdx, d[1] as f64 - mdy);
        var += sx * sx + sy * sy;
        dot += sx * dx + sy * dy;
        cross += sx * dy - sy * dx;
    }
    if !(var > 1e-9 && var.is_finite()) {
        return None;
    }
    let (a, b) = (dot / var, cross / var);
    if !(a * a + b * b > 1e-18) {
        return None;
    }
    let tx = mdx - (a * msx - b * msy);
    let ty = mdy - (b * msx + a * msy);
    Some([a as f32, b as f32, tx as f32, ty as f32])
}

/// Aligns a face to the 112×112 template with the five landmarks (pixels in `image`)
/// (bilinear, black outside the picture; oversampled against aliasing when it gets much
/// smaller). `None` for degenerate landmarks.
pub fn align_face(image: &RgbImage, landmarks: &[[f32; 2]; 5]) -> Option<RgbImage> {
    let [a, b, tx, ty] = similarity_transform(landmarks, &TEMPLATE)?;
    let k2 = a * a + b * b;
    let scale = k2.sqrt();
    let samples = if scale < 1.0 { (1.0 / scale).ceil().min(6.0) as u32 } else { 1 };
    let (width, height) = image.dimensions();
    let raw = image.as_raw();
    let fetch = |x: i64, y: i64| -> [f32; 3] {
        if x < 0 || y < 0 || x >= width as i64 || y >= height as i64 {
            return [0.0; 3];
        }
        let i = (y as usize * width as usize + x as usize) * 3;
        [raw[i] as f32, raw[i + 1] as f32, raw[i + 2] as f32]
    };
    let mut out = RgbImage::new(ALIGNED_SIZE, ALIGNED_SIZE);
    let weight = 1.0 / (samples * samples) as f32;
    for (u, v, pixel) in out.enumerate_pixels_mut() {
        let mut acc = [0f32; 3];
        for j in 0..samples {
            for i in 0..samples {
                // Target → source: src = R⁻¹ (dst − t), R⁻¹ = [[a, b], [−b, a]] / k².
                let du = u as f32 + (i as f32 + 0.5) / samples as f32 - 0.5 - tx;
                let dv = v as f32 + (j as f32 + 0.5) / samples as f32 - 0.5 - ty;
                let sx = (a * du + b * dv) / k2;
                let sy = (-b * du + a * dv) / k2;
                if !(sx.is_finite() && sy.is_finite()) {
                    continue;
                }
                let (x0, y0) = (sx.floor(), sy.floor());
                let (fx, fy) = (sx - x0, sy - y0);
                let (x0, y0) = (x0 as i64, y0 as i64);
                let (p00, p10, p01, p11) = (fetch(x0, y0), fetch(x0 + 1, y0), fetch(x0, y0 + 1), fetch(x0 + 1, y0 + 1));
                for c in 0..3 {
                    let top = p00[c] + (p10[c] - p00[c]) * fx;
                    let bottom = p01[c] + (p11[c] - p01[c]) * fx;
                    acc[c] += (top + (bottom - top) * fy) * weight;
                }
            }
        }
        *pixel = image::Rgb(acc.map(|value| value.round().clamp(0.0, 255.0) as u8));
    }
    Some(out)
}

// ---------------------------------------------------------------------------------------------
// Comparison, grouping, suggestions
// ---------------------------------------------------------------------------------------------

/// Normalises `v` to length 1 (zero vectors stay unchanged).
pub fn normalize(v: &mut [f32]) {
    let norm = v.iter().map(|x| x * x).sum::<f32>().sqrt();
    if norm > 0.0 && norm.is_finite() {
        v.iter_mut().for_each(|x| *x /= norm);
    }
}

/// Cosine similarity (−1..1). 0 for different lengths, empty or zero vectors.
pub fn cosine_similarity(a: &[f32], b: &[f32]) -> f32 {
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
    if denom > 0.0 && denom.is_finite() {
        (dot / denom).clamp(-1.0, 1.0)
    } else {
        0.0
    }
}

fn dot(a: &[f32], b: &[f32]) -> f32 {
    a.iter().zip(b).map(|(x, y)| x * y).sum()
}

/// Neighbours per face in the similarity graph (limits memory with many photos of one person).
const CLUSTER_NEIGHBOURS: usize = 32;
const CLUSTER_ITERATIONS: usize = 30;

/// Groups feature vectors by person (Chinese whispers on the k-nearest-neighbour graph;
/// edges only with a cosine similarity ≥ `threshold`, weighted with the similarity).
///
/// Returns: groups as indices into `embeddings` (ascending), largest group first; every
/// element appears exactly once (loners as a group of size 1). Empty/zero vectors or
/// vectors of a different length stay loners. Deterministic. Running time O(n²·d), spread
/// over up to 8 threads.
pub fn cluster_indices<E: AsRef<[f32]>>(embeddings: &[E], threshold: f32) -> Vec<Vec<usize>> {
    let n = embeddings.len();
    if n == 0 {
        return Vec::new();
    }
    let dim = embeddings.iter().map(|e| e.as_ref().len()).find(|&len| len > 0).unwrap_or(0);
    let mut flat = vec![0f32; n * dim];
    let mut valid = vec![false; n];
    for (i, embedding) in embeddings.iter().enumerate() {
        let e = embedding.as_ref();
        if dim > 0 && e.len() == dim && e.iter().all(|x| x.is_finite()) {
            let row = &mut flat[i * dim..(i + 1) * dim];
            row.copy_from_slice(e);
            normalize(row);
            valid[i] = row.iter().any(|&x| x != 0.0);
        }
    }

    let mut adjacency: Vec<Vec<(usize, f32)>> = vec![Vec::new(); n];
    for (i, list) in knn_graph(&flat, &valid, dim, threshold).into_iter().enumerate() {
        for (j, w) in list {
            adjacency[i].push((j, w));
            adjacency[j].push((i, w));
        }
    }
    for list in &mut adjacency {
        list.sort_by_key(|&(j, _)| j);
        list.dedup_by_key(|&mut (j, _)| j);
    }

    // Chinese whispers with a fixed pseudo-random order (xorshift).
    let mut labels: Vec<usize> = (0..n).collect();
    let mut order: Vec<usize> = (0..n).collect();
    let mut rng = 0x9E37_79B9_7F4A_7C15u64;
    let mut weights: HashMap<usize, f32> = HashMap::new();
    for _ in 0..CLUSTER_ITERATIONS {
        for i in (1..n).rev() {
            rng ^= rng << 13;
            rng ^= rng >> 7;
            rng ^= rng << 17;
            order.swap(i, (rng % (i as u64 + 1)) as usize);
        }
        let mut changed = false;
        for &node in &order {
            if adjacency[node].is_empty() {
                continue;
            }
            weights.clear();
            for &(j, w) in &adjacency[node] {
                *weights.entry(labels[j]).or_default() += w;
            }
            let best = weights
                .iter()
                .max_by(|(la, wa), (lb, wb)| wa.total_cmp(wb).then(lb.cmp(la)))
                .map_or(labels[node], |(&label, _)| label);
            if best != labels[node] {
                labels[node] = best;
                changed = true;
            }
        }
        if !changed {
            break;
        }
    }

    let mut groups: HashMap<usize, Vec<usize>> = HashMap::new();
    for (i, label) in labels.into_iter().enumerate() {
        groups.entry(label).or_default().push(i);
    }
    let mut clusters: Vec<Vec<usize>> = groups.into_values().collect();
    clusters.sort_by(|a, b| b.len().cmp(&a.len()).then(a[0].cmp(&b[0])));
    clusters
}

/// For every valid vector the up to [`CLUSTER_NEIGHBOURS`] most similar neighbours with a
/// similarity ≥ `threshold` (the caller makes it symmetric).
fn knn_graph(flat: &[f32], valid: &[bool], dim: usize, threshold: f32) -> Vec<Vec<(usize, f32)>> {
    let n = valid.len();
    let threads = std::thread::available_parallelism().map_or(1, |p| p.get()).clamp(1, 8).min(n.div_ceil(256));
    let chunk = n.div_ceil(threads.max(1));
    let mut result: Vec<Vec<(usize, f32)>> = vec![Vec::new(); n];
    std::thread::scope(|scope| {
        for (t, slot) in result.chunks_mut(chunk).enumerate() {
            scope.spawn(move || {
                for (offset, out) in slot.iter_mut().enumerate() {
                    let i = t * chunk + offset;
                    if !valid[i] {
                        continue;
                    }
                    let row = &flat[i * dim..(i + 1) * dim];
                    let mut candidates: Vec<(usize, f32)> = (0..n)
                        .filter(|&j| j != i && valid[j])
                        .map(|j| (j, dot(row, &flat[j * dim..(j + 1) * dim])))
                        .filter(|&(_, s)| s >= threshold)
                        .collect();
                    if candidates.len() > CLUSTER_NEIGHBOURS {
                        candidates.select_nth_unstable_by(CLUSTER_NEIGHBOURS - 1, |a, b| b.1.total_cmp(&a.1));
                        candidates.truncate(CLUSTER_NEIGHBOURS);
                    }
                    *out = candidates;
                }
            });
        }
    });
    result
}

/// Suggestion "this face is probably person X".
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct PersonMatch {
    pub person_id: i64,
    /// Mean of the best single similarity and the similarity to the centroid of all confirmed
    /// faces of the person.
    pub similarity: f32,
}

/// Confirmed faces per person, prepared for fast suggestions.
#[derive(Clone, Debug, Default)]
pub struct PersonIndex {
    persons: Vec<PersonEntry>,
    positions: HashMap<i64, usize>,
}

#[derive(Clone, Debug)]
struct PersonEntry {
    id: i64,
    sum: Vec<f32>,
    centroid: Vec<f32>,
    samples: Vec<Vec<f32>>,
    count: usize,
}

/// Largest number of single vectors kept per person (for the max similarity); the centroid
/// always uses all of them.
const MAX_SAMPLES_PER_PERSON: usize = 256;

impl PersonIndex {
    pub fn new() -> Self {
        Self::default()
    }

    /// Builds the index from `(person_id, embedding)` pairs (e.g. all confirmed faces).
    pub fn from_faces<'a>(faces: impl IntoIterator<Item = (i64, &'a [f32])>) -> Self {
        let mut index = Self::new();
        for (person, embedding) in faces {
            index.add(person, embedding);
        }
        index
    }

    /// Adds a confirmed face. Vectors of the wrong length and zero vectors are ignored.
    pub fn add(&mut self, person_id: i64, embedding: &[f32]) {
        if embedding.len() != EMBEDDING_DIM || !embedding.iter().all(|x| x.is_finite()) {
            return;
        }
        let mut e = embedding.to_vec();
        normalize(&mut e);
        if e.iter().all(|&x| x == 0.0) {
            return;
        }
        let persons = &mut self.persons;
        let position = *self.positions.entry(person_id).or_insert_with(|| {
            persons.push(PersonEntry {
                id: person_id,
                sum: vec![0.0; EMBEDDING_DIM],
                centroid: vec![0.0; EMBEDDING_DIM],
                samples: Vec::new(),
                count: 0,
            });
            persons.len() - 1
        });
        let entry = &mut self.persons[position];
        entry.sum.iter_mut().zip(&e).for_each(|(s, x)| *s += x);
        entry.centroid.copy_from_slice(&entry.sum);
        normalize(&mut entry.centroid);
        if entry.samples.len() < MAX_SAMPLES_PER_PERSON {
            entry.samples.push(e);
        } else {
            entry.samples[entry.count % MAX_SAMPLES_PER_PERSON] = e;
        }
        entry.count += 1;
    }

    /// Number of people in the index.
    pub fn len(&self) -> usize {
        self.persons.len()
    }

    pub fn is_empty(&self) -> bool {
        self.persons.is_empty()
    }

    /// All people by falling similarity (empty for a wrong vector length).
    pub fn rank(&self, embedding: &[f32]) -> Vec<PersonMatch> {
        if embedding.len() != EMBEDDING_DIM {
            return Vec::new();
        }
        let mut query = embedding.to_vec();
        normalize(&mut query);
        let mut matches: Vec<PersonMatch> = self
            .persons
            .iter()
            .map(|person| {
                let best = person.samples.iter().map(|s| dot(&query, s)).fold(-1.0, f32::max);
                let centroid = dot(&query, &person.centroid);
                PersonMatch { person_id: person.id, similarity: ((best + centroid) / 2.0).clamp(-1.0, 1.0) }
            })
            .collect();
        matches.sort_by(|a, b| b.similarity.total_cmp(&a.similarity).then(a.person_id.cmp(&b.person_id)));
        matches
    }

    /// Best person, if their similarity is ≥ `threshold` (typically [`MATCH_THRESHOLD`]).
    pub fn suggest(&self, embedding: &[f32], threshold: f32) -> Option<PersonMatch> {
        self.rank(embedding).into_iter().next().filter(|m| m.similarity >= threshold)
    }
}

/// Groups faces `(face_id, embedding)` by person (see [`cluster_indices`]); returns the
/// face ids per group, largest first, loners as groups of 1. Incremental: only pass the faces
/// that are not assigned yet; afterwards suggest known people for new groups with
/// [`PersonIndex`].
pub fn cluster(embeddings: &[(i64, Vec<f32>)], threshold: f32) -> Vec<Vec<i64>> {
    let vectors: Vec<&[f32]> = embeddings.iter().map(|(_, e)| e.as_slice()).collect();
    cluster_indices(&vectors, threshold)
        .into_iter()
        .map(|group| group.into_iter().map(|i| embeddings[i].0).collect())
        .collect()
}

/// Single suggestion without a prepared index: `persons` = (person, confirmed features).
/// Returns (person, similarity) if ≥ `threshold`. For many faces use [`PersonIndex`].
pub fn suggest_person(embedding: &[f32], persons: &[(i64, Vec<Vec<f32>>)], threshold: f32) -> Option<(i64, f32)> {
    PersonIndex::from_faces(persons.iter().flat_map(|(id, list)| list.iter().map(move |e| (*id, e.as_slice()))))
        .suggest(embedding, threshold)
        .map(|m| (m.person_id, m.similarity))
}

/// Square crop around a normalised box `(x, y, w, h)` (e.g. from the database) with
/// some margin, scaled to `size`×`size` – for the person tiles in the UI.
pub fn face_crop(image: &DynamicImage, face_box: (f32, f32, f32, f32), size: u32) -> DynamicImage {
    let (iw, ih) = (image.width() as f32, image.height() as f32);
    let (x, y, w, h) = face_box;
    let (cx, cy) = ((x + w / 2.0) * iw, (y + h / 2.0) * ih);
    let side = ((w * iw).max(h * ih) * 1.4).clamp(1.0, iw.min(ih).max(1.0));
    let left = (cx - side / 2.0).clamp(0.0, (iw - side).max(0.0));
    let top = (cy - side / 2.0).clamp(0.0, (ih - side).max(0.0));
    let s = side.round().max(1.0) as u32;
    image
        .crop_imm(left.round() as u32, top.round() as u32, s, s)
        .resize_to_fill(size.max(1), size.max(1), imageops::FilterType::Triangle)
}

// ---------------------------------------------------------------------------------------------
// Tests
// ---------------------------------------------------------------------------------------------

#[cfg(test)]
mod tests {
    use super::*;

    fn scratch_dir(name: &str) -> PathBuf {
        let dir = std::env::temp_dir().join(format!("mediasorter-faces-{name}-{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        dir
    }

    fn unit(seed: u64, dim: usize) -> Vec<f32> {
        let mut state = seed.wrapping_mul(6364136223846793005).wrapping_add(1442695040888963407);
        let mut v: Vec<f32> = (0..dim)
            .map(|_| {
                state = state.wrapping_mul(6364136223846793005).wrapping_add(1442695040888963407);
                ((state >> 33) as f32 / (1u64 << 31) as f32) - 0.5
            })
            .collect();
        normalize(&mut v);
        v
    }

    fn noisy(center: &[f32], seed: u64, amount: f32) -> Vec<f32> {
        let noise = unit(seed, center.len());
        let mut v: Vec<f32> = center.iter().zip(&noise).map(|(c, n)| c + amount * n).collect();
        normalize(&mut v);
        v
    }

    #[test]
    fn engine_is_send() {
        fn assert_send<T: Send>() {}
        assert_send::<FaceModels>();
        assert_send::<Face>();
        assert_send::<PersonIndex>();
    }

    #[test]
    fn similarity_transform_recovers_known_transform() {
        let (angle, scale, tx, ty) = (0.3f32, 0.4f32, 12.0f32, -7.5f32);
        let (a, b) = (scale * angle.cos(), scale * angle.sin());
        let src = [[100.0, 120.0], [180.0, 118.0], [140.0, 170.0], [110.0, 220.0], [175.0, 215.0]];
        let dst = src.map(|[x, y]| [a * x - b * y + tx, b * x + a * y + ty]);
        let [ra, rb, rtx, rty] = similarity_transform(&src, &dst).unwrap();
        assert!((ra - a).abs() < 1e-4 && (rb - b).abs() < 1e-4);
        assert!((rtx - tx).abs() < 1e-2 && (rty - ty).abs() < 1e-2);
        assert!(similarity_transform(&[[5.0, 5.0]; 5], &TEMPLATE).is_none());
        assert!(similarity_transform(&[[f32::NAN, 1.0]; 5], &TEMPLATE).is_none());
    }

    #[test]
    fn align_identity_keeps_pixels_and_scales_down() {
        let mut image = RgbImage::new(112, 112);
        for (x, y, p) in image.enumerate_pixels_mut() {
            *p = image::Rgb([x as u8 * 2, y as u8 * 2, 77]);
        }
        let aligned = align_face(&image, &TEMPLATE).unwrap();
        for (x, y, p) in aligned.enumerate_pixels() {
            assert_eq!(p.0, image.get_pixel(x, y).0, "at {x},{y}");
        }
        // Same pattern at 4 times the size: about the same result (oversampling).
        let big = imageops::resize(&image, 448, 448, imageops::FilterType::Nearest);
        let landmarks = TEMPLATE.map(|[x, y]| [x * 4.0 + 1.5, y * 4.0 + 1.5]);
        let p = align_face(&big, &landmarks).unwrap().get_pixel(56, 56).0;
        assert!((p[0] as i32 - 112).abs() <= 3 && (p[1] as i32 - 112).abs() <= 3 && p[2] == 77, "{p:?}");
        // Landmarks outside the picture: black instead of a panic.
        let outside = TEMPLATE.map(|[x, y]| [x + 10_000.0, y - 10_000.0]);
        assert!(align_face(&image, &outside).unwrap().pixels().all(|p| p.0 == [0, 0, 0]));
        assert!(align_face(&image, &[[1.0, 1.0]; 5]).is_none());
    }

    fn empty_levels(size: usize) -> Vec<Level> {
        STRIDES
            .iter()
            .map(|&stride| {
                let n = (size / stride) * (size / stride);
                Level { stride, cls: vec![0.0; n], obj: vec![0.0; n], bbox: vec![0.0; 4 * n], kps: vec![0.0; 10 * n] }
            })
            .collect()
    }

    #[test]
    fn yunet_decoding_matches_opencv_formula() {
        let size = 64;
        let mut levels = empty_levels(size);
        // Stride 16: 4 columns; cell r=1, c=2 → idx 6.
        let level = &mut levels[1];
        let idx = 6;
        level.cls[idx] = 0.9;
        level.obj[idx] = 1.2; // is limited to 1
        level.bbox[4 * idx..4 * idx + 4].copy_from_slice(&[0.5, 0.25, 0.0, 2.0f32.ln()]);
        for i in 0..5 {
            level.kps[10 * idx + 2 * i] = i as f32 * 0.1;
            level.kps[10 * idx + 2 * i + 1] = 0.5;
        }
        levels[0].cls[3] = 0.5; // below the threshold
        levels[0].obj[3] = 0.5;
        let found = decode_yunet(&levels, size, 0.8).unwrap();
        assert_eq!(found.len(), 1);
        let d = &found[0];
        assert!((d.score - 0.9f32.sqrt()).abs() < 1e-6);
        let (cx, cy) = (2.5 * 16.0, 1.25 * 16.0);
        assert!((d.w - 16.0).abs() < 1e-4 && (d.h - 32.0).abs() < 1e-4);
        assert!((d.x - (cx - 8.0)).abs() < 1e-4 && (d.y - (cy - 16.0)).abs() < 1e-4);
        assert!((d.landmarks[3][0] - 2.3 * 16.0).abs() < 1e-4);
        assert!((d.landmarks[3][1] - 1.5 * 16.0).abs() < 1e-4);

        let mut short = empty_levels(size);
        short[2].kps.pop();
        assert!(decode_yunet(&short, size, 0.5).is_err());
        let mut nan = empty_levels(size);
        nan[0].cls[0] = f32::NAN;
        nan[0].obj[0] = 1.0;
        assert!(decode_yunet(&nan, size, 0.5).unwrap().is_empty());
    }

    fn det(x: f32, y: f32, w: f32, score: f32) -> Detection {
        Detection { x, y, w, h: w, score, landmarks: [[0.0; 2]; 5] }
    }

    #[test]
    fn nms_keeps_best_and_separate_faces() {
        let kept = nms(vec![det(0.0, 0.0, 10.0, 0.8), det(1.0, 1.0, 10.0, 0.95), det(50.0, 50.0, 10.0, 0.85)], 0.3, false);
        assert_eq!(kept.iter().map(|d| d.score).collect::<Vec<_>>(), vec![0.95, 0.85]);
        let inner = vec![det(0.0, 0.0, 40.0, 0.9), det(5.0, 5.0, 12.0, 0.85)];
        assert_eq!(nms(inner.clone(), 0.3, false).len(), 2);
        assert_eq!(nms(inner, 0.3, true).len(), 1);
        assert!(nms(Vec::new(), 0.3, true).is_empty());
    }

    #[test]
    fn letterbox_pads_and_uses_bgr() {
        let image = RgbImage::from_pixel(64, 32, image::Rgb([10, 20, 30]));
        let (data, scale) = letterbox(&image, Rect { x: 0, y: 0, w: 64, h: 32 }, 128);
        assert_eq!(scale, 2.0);
        let plane = 128 * 128;
        assert_eq!(data.len(), 3 * plane);
        assert_eq!((data[0], data[plane], data[2 * plane]), (30.0, 20.0, 10.0));
        assert_eq!(data[70 * 128 + 5], 0.0); // Polsterung
        assert_eq!(data[63 * 128 + 127], 30.0);
        let tiles = detection_tiles(4000, 3000, true);
        assert_eq!(tiles.len(), 5);
        assert!(tiles.iter().all(|r| r.x + r.w <= 4000 && r.y + r.h <= 3000));
        assert_eq!(detection_tiles(4000, 3000, false).len(), 1);
        assert_eq!(detection_tiles(1000, 800, true).len(), 1);
        let d = map_back(det(10.0, 20.0, 30.0, 1.0), 0.5, Rect { x: 100, y: 200, w: 1, h: 1 });
        assert_eq!((d.x, d.y, d.w), (120.0, 240.0, 60.0));
    }

    #[test]
    fn face_crop_is_square_and_clamped() {
        let image = DynamicImage::ImageRgb8(RgbImage::from_pixel(400, 200, image::Rgb([9, 9, 9])));
        for face_box in [(0.4, 0.4, 0.1, 0.2), (0.95, 0.9, 0.1, 0.2), (0.0, 0.0, 1.0, 1.0), (0.5, 0.5, 0.0, 0.0)] {
            let crop = face_crop(&image, face_box, 96);
            assert_eq!((crop.width(), crop.height()), (96, 96));
        }
    }

    #[test]
    fn cosine_and_normalize_edge_cases() {
        assert_eq!(cosine_similarity(&[], &[]), 0.0);
        assert_eq!(cosine_similarity(&[1.0, 0.0], &[1.0]), 0.0);
        assert_eq!(cosine_similarity(&[0.0, 0.0], &[1.0, 0.0]), 0.0);
        assert!((cosine_similarity(&[2.0, 0.0], &[3.0, 0.0]) - 1.0).abs() < 1e-6);
        assert!((cosine_similarity(&[1.0, 0.0], &[-1.0, 0.0]) + 1.0).abs() < 1e-6);
        let mut zero = vec![0.0; 3];
        normalize(&mut zero);
        assert_eq!(zero, vec![0.0; 3]);
    }

    #[test]
    fn cluster_groups_synthetic_identities() {
        assert!(cluster(&[], MATCH_THRESHOLD).is_empty());
        let centers: Vec<Vec<f32>> = (0..3).map(|i| unit(100 + i, EMBEDDING_DIM)).collect();
        let mut embeddings = Vec::new();
        let mut truth = Vec::new();
        for k in 0..60u64 {
            let person = (k % 3) as usize;
            embeddings.push(noisy(&centers[person], 1000 + k, 0.8));
            truth.push(person);
        }
        embeddings.push(unit(9999, EMBEDDING_DIM)); // outlier
        embeddings.push(vec![0.0; EMBEDDING_DIM]); // Zero vector
        embeddings.push(vec![1.0; 5]); // wrong length
        let clusters = cluster_indices(&embeddings, MATCH_THRESHOLD);
        assert_eq!(clusters.iter().map(Vec::len).sum::<usize>(), embeddings.len());
        assert_eq!(clusters.iter().filter(|c| c.len() == 20).count(), 3, "{clusters:?}");
        for c in clusters.iter().filter(|c| c.len() > 1) {
            assert!(c.iter().all(|&i| truth[i] == truth[c[0]]));
        }
        for outlier in 60..63 {
            assert!(clusters.contains(&vec![outlier]));
        }
        assert_eq!(cluster_indices(&embeddings, MATCH_THRESHOLD), clusters); // deterministic
        assert_eq!(cluster(&[(42, unit(1, 8))], 0.5), vec![vec![42]]);
    }

    #[test]
    fn cluster_handles_many_faces_of_one_person() {
        let center = unit(7, EMBEDDING_DIM);
        let embeddings: Vec<Vec<f32>> = (0..600).map(|k| noisy(&center, k, 0.6)).collect();
        let clusters = cluster_indices(&embeddings, MATCH_THRESHOLD);
        assert_eq!(clusters.len(), 1);
        assert_eq!(clusters[0].len(), 600);
    }

    #[test]
    fn person_index_suggests_closest_person() {
        let alice = unit(1, EMBEDDING_DIM);
        let bob = unit(2, EMBEDDING_DIM);
        let mut index = PersonIndex::new();
        assert!(index.suggest(&alice, MATCH_THRESHOLD).is_none());
        for k in 0..5 {
            index.add(10, &noisy(&alice, k, 0.5));
            index.add(20, &noisy(&bob, 100 + k, 0.5));
        }
        index.add(30, &[1.0; 3]); // wrong length → ignored
        index.add(30, &[0.0; EMBEDDING_DIM]); // Zero vector → ignored
        assert_eq!(index.len(), 2);
        let m = index.suggest(&noisy(&alice, 77, 0.5), MATCH_THRESHOLD).unwrap();
        assert_eq!(m.person_id, 10);
        assert!(m.similarity > MATCH_THRESHOLD);
        assert!(index.suggest(&unit(555, EMBEDDING_DIM), MATCH_THRESHOLD).is_none());
        assert_eq!(index.rank(&bob)[0].person_id, 20);
        assert!(index.rank(&[1.0]).is_empty());
        let persons = vec![(10, vec![alice.clone()]), (20, vec![bob.clone()])];
        assert_eq!(suggest_person(&bob, &persons, MATCH_THRESHOLD).unwrap().0, 20);
        for k in 0..600 {
            index.add(10, &noisy(&alice, 5000 + k, 0.5));
        }
        assert!(index.persons[0].samples.len() <= MAX_SAMPLES_PER_PERSON);
        assert_eq!(index.persons[0].count, 605);
    }

    fn fake_model(data: &[u8]) -> ModelFile {
        let sha: &'static str = Box::leak(hex(&Sha256::digest(data)).into_boxed_str());
        ModelFile { file_name: "test.onnx", urls: &[], sha256: sha, size: data.len() as u64, license: "MIT" }
    }

    #[test]
    fn write_verified_checks_hash_and_cleans_up() {
        let dir = scratch_dir("dl ä");
        let target = dir.join("test.onnx");
        let data = vec![42u8; 200_000];
        let model = fake_model(&data);
        let cancel = AtomicBool::new(false);
        let mut last = 0;
        write_verified(std::io::Cursor::new(&data), &target, &model, &cancel, &mut |n| last = n).unwrap();
        assert_eq!(last, 200_000);
        assert_eq!(fs::read(&target).unwrap(), data);
        assert!(file_matches(&target, &model));

        let mut bad = data.clone();
        bad[5] = 0;
        let error = write_verified(std::io::Cursor::new(&bad), &target, &model, &cancel, &mut |_| {}).unwrap_err();
        assert!(error.to_string().contains("Prüfsumme"), "{error}");
        assert_eq!(fs::read(&target).unwrap(), data); // target unchanged
        assert!(write_verified(std::io::Cursor::new(&data[..10]), &target, &model, &cancel, &mut |_| {}).is_err());
        let mut long = data.clone();
        long.push(1);
        assert!(write_verified(std::io::Cursor::new(&long), &target, &model, &cancel, &mut |_| {}).is_err());
        cancel.store(true, Ordering::Relaxed);
        let error = write_verified(std::io::Cursor::new(&data), &dir.join("x.onnx"), &model, &cancel, &mut |_| {});
        assert!(error.unwrap_err().to_string().contains("abgebrochen"));
        let leftovers: Vec<_> = fs::read_dir(&dir).unwrap().filter_map(|e| e.ok()).map(|e| e.file_name()).collect();
        assert_eq!(leftovers.len(), 1, "{leftovers:?}");
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn missing_models_give_german_error() {
        let dir = scratch_dir("missing models ä");
        assert!(!models_present(&dir));
        let error = FaceModels::load_from(&dir, 1).err().expect("must fail");
        assert!(error.to_string().contains("fehlt"), "{error}");
        fs::write(dir.join(DETECTOR_FILE), b"short").unwrap();
        assert!(!models_present(&dir));
        assert!(!file_matches(&dir.join(DETECTOR_FILE), &MODELS[0]));
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn hashes_are_well_formed() {
        for model in &MODELS {
            assert_eq!(model.sha256.len(), 64);
            assert!(model.sha256.chars().all(|c| c.is_ascii_digit() || ('a'..='f').contains(&c)));
            assert!(!model.urls.is_empty());
        }
    }

    // -----------------------------------------------------------------------------------------
    // Validation with real models and photos:
    //   FACES_TESTDATA=<dir> cargo test --release --lib faces -- --ignored --nocapture
    // <dir> (default <tmp>/mediasorter-face-testdata) gets `models/` and `images/`; missing
    // files are downloaded.
    // -----------------------------------------------------------------------------------------

    const WIKI: &str = "https://commons.wikimedia.org/wiki/Special:FilePath/";

    /// (local name, URL) – OpenCV examples and public domain portraits (US government/NASA).
    fn sample_images() -> Vec<(&'static str, String)> {
        vec![
            ("lena.jpg", "https://raw.githubusercontent.com/opencv/opencv/4.x/samples/data/lena.jpg".into()),
            ("messi5.jpg", "https://raw.githubusercontent.com/opencv/opencv/4.x/samples/data/messi5.jpg".into()),
            ("obama_2012.jpg", format!("{WIKI}President_Barack_Obama.jpg?width=1200")),
            ("obama_2009.jpg", format!("{WIKI}Official_portrait_of_Barack_Obama.jpg?width=1200")),
            ("biden_2021.jpg", format!("{WIKI}Joe_Biden_presidential_portrait.jpg?width=1200")),
            ("biden_2013.jpg", format!("{WIKI}Joe_Biden_official_portrait_2013_cropped.jpg?width=1200")),
            ("bush.jpg", format!("{WIKI}George-W-Bush.jpeg?width=1200")),
            ("apollo11_crew.jpg", format!("{WIKI}Apollo_11_Crew.jpg?width=1600")),
            ("obama_family_2011.jpg", format!("{WIKI}Barack_Obama_family_portrait_2011.jpg?width=1600")),
        ]
    }

    fn prepare_testdata() -> (PathBuf, PathBuf) {
        let root = std::env::var_os("FACES_TESTDATA")
            .map(PathBuf::from)
            .unwrap_or_else(|| std::env::temp_dir().join("mediasorter-face-testdata"));
        let models = root.join("models");
        let images = root.join("images");
        fs::create_dir_all(&images).unwrap();
        if !models_present(&models) {
            download_to(&models, &AtomicBool::new(false), &mut |_, _| {}).unwrap();
        }
        let agent: ureq::Agent = ureq::Agent::config_builder().user_agent("mediasorter-tests/1").build().into();
        for (name, url) in sample_images() {
            let path = images.join(name);
            if !path.exists() {
                let mut bytes = Vec::new();
                agent.get(&url).call().unwrap().into_body().into_reader().read_to_end(&mut bytes).unwrap();
                fs::write(&path, bytes).unwrap();
                std::thread::sleep(Duration::from_millis(500));
            }
        }
        (models, images)
    }

    #[test]
    #[ignore = "lädt ca. 39 MB von GitHub/Hugging Face"]
    fn download_models_from_network() {
        let dir = scratch_dir("download");
        let mut calls = Vec::new();
        download_to(&dir, &AtomicBool::new(false), &mut |done, total| calls.push((done, total))).unwrap();
        assert!(models_present(&dir));
        for model in &MODELS {
            assert!(file_matches(&dir.join(model.file_name), model));
        }
        let total: u64 = MODELS.iter().map(|m| m.size).sum();
        assert_eq!(calls.last(), Some(&(total, total)));
        assert!(calls.windows(2).all(|w| w[0].0 <= w[1].0));
        let mut count = 0;
        download_to(&dir, &AtomicBool::new(false), &mut |_, _| count += 1).unwrap();
        assert_eq!(count, 1 + MODELS.len()); // nothing loaded again
        let cancelled = scratch_dir("download-cancel");
        let error = download_to(&cancelled, &AtomicBool::new(true), &mut |_, _| {}).unwrap_err();
        assert!(error.to_string().contains("abgebrochen"));
        let _ = fs::remove_dir_all(&dir);
        let _ = fs::remove_dir_all(&cancelled);
    }

    #[test]
    #[ignore = "benötigt Modelle und Beispielfotos (Netz beim ersten Lauf)"]
    fn real_photos_detection_and_recognition() {
        let (models, images) = prepare_testdata();
        let mut engine = FaceModels::load_from(&models, 2).unwrap();
        let mut results: HashMap<&str, Vec<Face>> = HashMap::new();
        let mut timings = Vec::new();
        engine.analyze_file(&images.join("lena.jpg")).unwrap(); // Warm-up
        for (name, _) in sample_images() {
            let image = decode_oriented(&images.join(name)).unwrap();
            let start = std::time::Instant::now();
            let faces = engine.analyze(&image).unwrap();
            let elapsed = start.elapsed();
            timings.push(elapsed);
            println!(
                "{name:24} {}x{} faces={} time={:.1} ms scores={:?}",
                image.width(),
                image.height(),
                faces.len(),
                elapsed.as_secs_f64() * 1000.0,
                faces.iter().map(|f| (f.score * 100.0).round() / 100.0).collect::<Vec<_>>()
            );
            for f in &faces {
                assert_eq!(f.embedding.len(), EMBEDDING_DIM);
                assert!((f.embedding.iter().map(|x| x * x).sum::<f32>() - 1.0).abs() < 1e-3);
                assert!(f.x >= 0.0 && f.y >= 0.0 && f.x + f.w <= 1.0001 && f.y + f.h <= 1.0001);
            }
            results.insert(name, faces);
        }
        let mean = timings.iter().map(Duration::as_secs_f64).sum::<f64>() / timings.len() as f64;
        println!("detect+embed mean {:.1} ms/image (ohne Dekodieren)", mean * 1000.0);

        for single in ["lena.jpg", "obama_2012.jpg", "obama_2009.jpg", "biden_2021.jpg", "biden_2013.jpg", "bush.jpg"] {
            assert_eq!(results[single].len(), 1, "{single}");
        }
        assert_eq!(results["apollo11_crew.jpg"].len(), 3);
        assert_eq!(results["obama_family_2011.jpg"].len(), 4);
        // Messi: centre of the face about at x 0.36..0.5, y 0.15..0.35.
        assert!(results["messi5.jpg"].iter().any(|f| {
            let (cx, cy) = (f.x + f.w / 2.0, f.y + f.h / 2.0);
            (0.36..0.5).contains(&cx) && (0.15..0.35).contains(&cy)
        }));

        let one = |name: &str| results[name][0].embedding.clone();
        let mut min_same = f32::MAX;
        for (a, b) in [("obama_2012.jpg", "obama_2009.jpg"), ("biden_2021.jpg", "biden_2013.jpg")] {
            let s = cosine_similarity(&one(a), &one(b));
            println!("same      {a:16} {b:16} {s:.3}");
            min_same = min_same.min(s);
        }
        let mut max_diff = f32::MIN;
        for (a, b) in [
            ("obama_2012.jpg", "biden_2021.jpg"),
            ("obama_2009.jpg", "bush.jpg"),
            ("biden_2013.jpg", "bush.jpg"),
            ("lena.jpg", "obama_2012.jpg"),
            ("lena.jpg", "biden_2013.jpg"),
        ] {
            let s = cosine_similarity(&one(a), &one(b));
            println!("different {a:16} {b:16} {s:.3}");
            max_diff = max_diff.max(s);
        }
        assert!(min_same > MATCH_THRESHOLD, "same-person similarity {min_same}");
        assert!(max_diff < MATCH_THRESHOLD, "different-person similarity {max_diff}");

        // Obama in the family photo is suggested through the person index.
        let (o1, o2, b1, b2, bush) =
            (one("obama_2012.jpg"), one("obama_2009.jpg"), one("biden_2021.jpg"), one("biden_2013.jpg"), one("bush.jpg"));
        let index =
            PersonIndex::from_faces([(1, &o1[..]), (1, &o2[..]), (2, &b1[..]), (2, &b2[..]), (3, &bush[..])]);
        let suggestions: Vec<Option<i64>> = results["obama_family_2011.jpg"]
            .iter()
            .map(|f| index.suggest(&f.embedding, MATCH_THRESHOLD).map(|m| m.person_id))
            .collect();
        println!("family suggestions {suggestions:?}");
        assert_eq!(suggestions.iter().filter(|s| **s == Some(1)).count(), 1);
        assert!(suggestions.iter().all(|s| s.is_none() || *s == Some(1)));

        // Grouping of all faces.
        let mut all = Vec::new();
        let mut labels = Vec::new();
        for (name, faces) in &results {
            for (i, f) in faces.iter().enumerate() {
                all.push(f.embedding.clone());
                labels.push(format!("{name}#{i}"));
            }
        }
        let clusters = cluster_indices(&all, MATCH_THRESHOLD);
        for c in &clusters {
            println!("cluster {:?}", c.iter().map(|&i| labels[i].as_str()).collect::<Vec<_>>());
        }
        let find = |l: &str| clusters.iter().position(|c| c.iter().any(|&i| labels[i].starts_with(l))).unwrap();
        assert_eq!(find("obama_2012"), find("obama_2009"));
        assert_eq!(find("biden_2021"), find("biden_2013"));
        assert_ne!(find("obama_2012"), find("biden_2021"));
        assert_ne!(find("obama_2012"), find("bush"));
        assert_ne!(find("lena"), find("obama_2012"));
    }

    #[test]
    #[ignore = "benötigt Modelle und Beispielfotos"]
    fn tiled_detection_finds_same_faces() {
        let (models, images) = prepare_testdata();
        let mut engine = FaceModels::load_from(&models, 2).unwrap();
        engine.set_options(DetectOptions { tiled: true, ..DetectOptions::default() });
        let image = decode_oriented(&images.join("obama_family_2011.jpg")).unwrap();
        let start = std::time::Instant::now();
        let found = engine.detect(&image).unwrap();
        println!("tiled detect {:.1} ms, {} faces", start.elapsed().as_secs_f64() * 1000.0, found.len());
        assert_eq!(found.len(), 4);
    }
}
