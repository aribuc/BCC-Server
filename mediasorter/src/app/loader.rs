//! Hintergrund-Lader für Raster-Vorschauen und die Großansicht.

use std::{
    collections::{HashMap, VecDeque},
    path::PathBuf,
    sync::{
        atomic::{AtomicUsize, Ordering},
        Arc, Condvar, Mutex,
    },
};

use image::{DynamicImage, RgbImage, RgbaImage};
use media_sorter_lib::{
    catalog::MediaId,
    edits::{self, EditStack},
    paths, thumbnails,
};
use slint::{Image, Rgb8Pixel, Rgba8Pixel, SharedPixelBuffer};

use super::with_controller;

/// Kantenlänge der Raster-Vorschauen (physische Pixel).
pub(super) const GRID_EDGE: u32 = 480;
/// Kantenlänge der großen Ansicht.
const PREVIEW_EDGE: u32 = 2400;
/// Größte Kantenlänge der vollen Auflösung (mehr können manche Grafikkarten nicht).
const FULL_EDGE: u32 = 8192;
/// So viele Raster-Aufträge dürfen immer warten (bei vielen sichtbaren Kacheln mehr); ältere
/// fliegen raus, weil beim schnellen Scrollen nur das aktuell Sichtbare zählt.
const MAX_QUEUED_THUMBS: usize = 96;

// ----------------------------------------------------------------------
// Kleiner LRU-Cache für Bilder
// ----------------------------------------------------------------------

pub struct Lru<T: Clone> {
    items: HashMap<MediaId, (T, u64)>,
    tick: u64,
}

impl<T: Clone> Default for Lru<T> {
    fn default() -> Self {
        Self { items: HashMap::new(), tick: 0 }
    }
}

impl<T: Clone> Lru<T> {
    pub fn get(&mut self, key: MediaId) -> Option<T> {
        self.tick += 1;
        let tick = self.tick;
        self.items.get_mut(&key).map(|(value, used)| {
            *used = tick;
            value.clone()
        })
    }

    pub fn contains(&self, key: MediaId) -> bool {
        self.items.contains_key(&key)
    }

    pub fn insert(&mut self, key: MediaId, value: T, capacity: usize) {
        self.tick += 1;
        self.items.insert(key, (value, self.tick));
        while self.items.len() > capacity {
            let Some(oldest) = self.items.iter().min_by_key(|(_, (_, used))| *used).map(|(key, _)| *key) else {
                break;
            };
            self.items.remove(&oldest);
        }
    }

    pub fn remove(&mut self, key: MediaId) {
        self.items.remove(&key);
    }
}

// ----------------------------------------------------------------------
// Aufträge
// ----------------------------------------------------------------------

#[derive(Clone, Copy, PartialEq, Eq)]
pub enum JobKind {
    Thumb,
    Preview,
    /// Volle Auflösung für die vergrößerte Fotoansicht.
    Full,
}

pub struct Job {
    pub kind: JobKind,
    pub id: MediaId,
    pub path: PathBuf,
    /// Gespeicherte Bearbeitung, die auf das Vorschaubild angewendet wird.
    pub edits: Option<EditStack>,
}

/// Gespeicherte, nicht-neutrale Bearbeitung eines Mediums.
pub(super) fn edits_of(item: &super::model::Item) -> Option<EditStack> {
    let json = item.media.edit_json.as_deref()?;
    edits::from_json(json).ok().filter(|stack| !stack.is_identity())
}

/// Rohpixel → `DynamicImage` (für die Bearbeitungs-Pipeline).
pub(super) fn to_image(pixels: thumbnails::Pixels) -> Option<DynamicImage> {
    let (width, height) = (pixels.width, pixels.height);
    if pixels.has_alpha {
        RgbaImage::from_raw(width, height, pixels.data).map(DynamicImage::ImageRgba8)
    } else {
        RgbImage::from_raw(width, height, pixels.data).map(DynamicImage::ImageRgb8)
    }
}

/// Pixelpuffer, der zwischen Threads verschickt werden kann.
pub enum Buffer {
    Rgb(SharedPixelBuffer<Rgb8Pixel>),
    Rgba(SharedPixelBuffer<Rgba8Pixel>),
}

impl Buffer {
    pub(super) fn from_pixels(pixels: thumbnails::Pixels) -> Self {
        if pixels.has_alpha {
            Self::Rgba(SharedPixelBuffer::clone_from_slice(&pixels.data, pixels.width, pixels.height))
        } else {
            Self::Rgb(SharedPixelBuffer::clone_from_slice(&pixels.data, pixels.width, pixels.height))
        }
    }

    pub fn from_image(image: DynamicImage) -> Self {
        let (width, height) = (image.width(), image.height());
        if image.color().has_alpha() {
            Self::Rgba(SharedPixelBuffer::clone_from_slice(image.into_rgba8().as_raw(), width, height))
        } else {
            Self::Rgb(SharedPixelBuffer::clone_from_slice(image.into_rgb8().as_raw(), width, height))
        }
    }

    /// Wendet `edits` an (falls vorhanden).
    fn edited(pixels: thumbnails::Pixels, edits: Option<&EditStack>) -> Result<Self, String> {
        match edits {
            None => Ok(Self::from_pixels(pixels)),
            Some(stack) => to_image(pixels)
                .map(|image| Self::from_image(edits::apply(image, stack)))
                .ok_or_else(|| "Pixelpuffer ungültig".to_owned()),
        }
    }

    pub fn into_image(self) -> Image {
        match self {
            Self::Rgb(buffer) => Image::from_rgb8(buffer),
            Self::Rgba(buffer) => Image::from_rgba8(buffer),
        }
    }
}

/// Kante der Raster-Vorschau: Bei stark zugeschnittenen Fotos größer, sonst wäre der Ausschnitt unscharf.
/// Feste Stufen, damit der Cache nicht für jeden Zuschnitt eine eigene Datei bekommt.
fn grid_edge(edits: Option<&EditStack>) -> u32 {
    let share = edits.and_then(|stack| stack.crop).map_or(1.0, |crop| crop.width.max(crop.height));
    match share {
        share if share > 0.7 => GRID_EDGE,
        share if share > 0.35 => 2 * GRID_EDGE,
        _ => 4 * GRID_EDGE,
    }
}

#[derive(Default)]
struct Queue {
    /// Großansicht: FIFO, hat Vorrang.
    previews: VecDeque<Job>,
    /// Raster: LIFO – die zuletzt angeforderten Kacheln sind die sichtbaren.
    thumbs: Vec<Job>,
}

/// Wartende + laufende Aufträge: Hintergrund-Hashing lässt dem Bild-Loader den Vortritt.
static PENDING: AtomicUsize = AtomicUsize::new(0);

pub(super) fn busy() -> bool {
    PENDING.load(Ordering::Relaxed) > 0
}

pub struct Loader {
    shared: Arc<(Mutex<Queue>, Condvar)>,
}

impl Loader {
    pub fn start() -> Self {
        let shared = Arc::new((Mutex::new(Queue::default()), Condvar::new()));
        let cache_dir = thumb_cache_dir();
        // Normale Priorität: sichtbare Kacheln gehen den gedrosselten Hintergrund-Threads vor.
        let workers = media_sorter_lib::background_workers().max(2);
        for number in 0..workers {
            let shared = shared.clone();
            let cache_dir = cache_dir.clone();
            let spawned =
                std::thread::Builder::new().name(format!("thumbnail-{number}")).spawn(move || worker(shared, cache_dir));
            if let Err(error) = spawned {
                eprintln!("Thumbnail-Thread konnte nicht gestartet werden: {error}");
            }
        }
        Self { shared }
    }

    /// Reiht einen Auftrag ein und gibt verdrängte Raster-Aufträge zurück. `shown`: gerade sichtbare Kacheln.
    /// Während eine Kachel zu sehen ist, können höchstens zweimal so viele andere vorbeiziehen – wartet doppelt so
    /// viel, fliegt nie eine sichtbare hinaus (sie bliebe sonst leer).
    pub fn push(&self, job: Job, shown: usize) -> Vec<Job> {
        let (lock, condvar) = &*self.shared;
        let mut queue = lock.lock().unwrap_or_else(|poison| poison.into_inner());
        let mut dropped = Vec::new();
        PENDING.fetch_add(1, Ordering::Relaxed);
        match job.kind {
            JobKind::Preview => queue.previews.push_back(job),
            JobKind::Full => queue.previews.push_front(job),
            JobKind::Thumb => {
                queue.thumbs.push(job);
                let room = MAX_QUEUED_THUMBS.max(2 * shown);
                if queue.thumbs.len() > room {
                    let excess = queue.thumbs.len() - room;
                    dropped.extend(queue.thumbs.drain(..excess));
                    PENDING.fetch_sub(excess, Ordering::Relaxed);
                }
            }
        }
        condvar.notify_one();
        dropped
    }

    /// Verwirft alle wartenden Raster-Aufträge (z. B. bei Ansichtswechsel).
    pub fn clear_thumbs(&self) -> Vec<Job> {
        let mut queue = self.shared.0.lock().unwrap_or_else(|poison| poison.into_inner());
        let jobs = std::mem::take(&mut queue.thumbs);
        PENDING.fetch_sub(jobs.len(), Ordering::Relaxed);
        jobs
    }

    pub fn clear_previews(&self) -> Vec<Job> {
        let mut queue = self.shared.0.lock().unwrap_or_else(|poison| poison.into_inner());
        let jobs: Vec<Job> = queue.previews.drain(..).collect();
        PENDING.fetch_sub(jobs.len(), Ordering::Relaxed);
        jobs
    }
}

fn worker(shared: Arc<(Mutex<Queue>, Condvar)>, cache_dir: Option<PathBuf>) {
    let (lock, condvar) = &*shared;
    loop {
        let job = {
            let mut queue = lock.lock().unwrap_or_else(|poison| poison.into_inner());
            loop {
                if let Some(job) = queue.previews.pop_front().or_else(|| queue.thumbs.pop()) {
                    break job;
                }
                queue = condvar.wait(queue).unwrap_or_else(|poison| poison.into_inner());
            }
        };

        // Nur auf dem NAS (ID < 0): Vorschau-JPEG des Servers aus dem Cache bzw. laden.
        let source = if job.id < 0 { super::nas::fetch_thumb(job.id, job.kind != JobKind::Thumb, &job.path) } else { Ok(job.path.clone()) };
        // Fertige Bildpunkte liefern: Das Entpacken kostet sonst beim Scrollen Zeit in der Oberfläche.
        let result = source
            .and_then(|path| {
                match job.kind {
                    JobKind::Thumb => thumbnails::cached_thumbnail(&path, cache_dir.as_deref(), grid_edge(job.edits.as_ref())),
                    JobKind::Preview => thumbnails::preview(&path, PREVIEW_EDGE),
                    JobKind::Full => thumbnails::preview(&path, FULL_EDGE),
                }
                .map_err(|error| format!("{}: {error:#}", path.display()))
            })
            .and_then(|pixels| Buffer::edited(pixels, job.edits.as_ref()));

        PENDING.fetch_sub(1, Ordering::Relaxed);
        let delivered = slint::invoke_from_event_loop(move || with_controller(|c| c.job_finished(job, result)));
        if delivered.is_err() {
            // Event-Loop beendet → App wird geschlossen.
            return;
        }
    }
}

/// Ordner des Vorschaubild-Caches (auch für die Bild-Hashes genutzt).
pub(super) fn thumb_cache_dir() -> Option<PathBuf> {
    paths::cache_dir().map(|dir| dir.join("thumbnails")).or_else(thumbnails::default_cache_dir)
}
