//! Background loader for grid previews and the large view.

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

/// Edge length of the grid previews (physical pixels).
pub(super) const GRID_EDGE: u32 = 480;
/// Edge length of the large view.
const PREVIEW_EDGE: u32 = 2400;
/// Largest edge length of the full resolution (some graphics cards cannot do more).
const FULL_EDGE: u32 = 8192;
/// This many grid jobs may always wait (more with many visible tiles); older ones
/// are thrown out, because with fast scrolling only what is visible now counts.
const MAX_QUEUED_THUMBS: usize = 96;

// ----------------------------------------------------------------------
// Small LRU cache for pictures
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
// Jobs
// ----------------------------------------------------------------------

#[derive(Clone, Copy, PartialEq, Eq)]
pub enum JobKind {
    Thumb,
    Preview,
    /// Full resolution for the enlarged photo view.
    Full,
}

pub struct Job {
    pub kind: JobKind,
    pub id: MediaId,
    pub path: PathBuf,
    /// Saved edit that is applied to the preview.
    pub edits: Option<EditStack>,
}

/// Saved, non-neutral edit of a medium.
pub(super) fn edits_of(item: &super::model::Item) -> Option<EditStack> {
    let json = item.media.edit_json.as_deref()?;
    edits::from_json(json).ok().filter(|stack| !stack.is_identity())
}

/// Raw pixels → `DynamicImage` (for the editing pipeline).
pub(super) fn to_image(pixels: thumbnails::Pixels) -> Option<DynamicImage> {
    let (width, height) = (pixels.width, pixels.height);
    if pixels.has_alpha {
        RgbaImage::from_raw(width, height, pixels.data).map(DynamicImage::ImageRgba8)
    } else {
        RgbImage::from_raw(width, height, pixels.data).map(DynamicImage::ImageRgb8)
    }
}

/// Pixel buffer that can be sent between threads.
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

    /// Applies `edits` (if there are any).
    fn edited(pixels: thumbnails::Pixels, edits: Option<&EditStack>) -> Result<Self, String> {
        match edits {
            None => Ok(Self::from_pixels(pixels)),
            Some(stack) => to_image(pixels)
                .map(|image| Self::from_image(edits::apply(image, stack)))
                .ok_or_else(|| "The pixel buffer is not valid".to_owned()),
        }
    }

    pub fn into_image(self) -> Image {
        match self {
            Self::Rgb(buffer) => Image::from_rgb8(buffer),
            Self::Rgba(buffer) => Image::from_rgba8(buffer),
        }
    }
}

/// Edge of the grid preview: larger for strongly cropped photos, otherwise the crop would be blurred.
/// Fixed steps, so that the cache does not get a file of its own for every crop.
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
    /// Large view: FIFO, has priority.
    previews: VecDeque<Job>,
    /// Grid: LIFO – the tiles requested last are the visible ones.
    thumbs: Vec<Job>,
}

/// Waiting + running jobs: background hashing lets the picture loader go first.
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
        // Normal priority: visible tiles come before the throttled background threads.
        let workers = media_sorter_lib::background_workers().max(2);
        for number in 0..workers {
            let shared = shared.clone();
            let cache_dir = cache_dir.clone();
            let spawned =
                std::thread::Builder::new().name(format!("thumbnail-{number}")).spawn(move || worker(shared, cache_dir));
            if let Err(error) = spawned {
                eprintln!("The thread for previews could not be started: {error}");
            }
        }
        Self { shared }
    }

    /// Queues a job and returns grid jobs that were pushed out. `shown`: tiles visible at the moment.
    /// While a tile is visible, at most twice as many others can pass by – if twice as many
    /// wait, a visible one is never thrown out (it would stay empty otherwise).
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

    /// Drops all waiting grid jobs (e.g. when the view changes).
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

        // Only on the NAS (id < 0): preview JPEG of the server from the cache, or load it.
        let source = if job.id < 0 { super::nas::fetch_thumb(job.id, job.kind != JobKind::Thumb, &job.path) } else { Ok(job.path.clone()) };
        // Deliver finished pixels: otherwise unpacking costs time in the interface while scrolling.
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
            // Event loop ended → the app is being closed.
            return;
        }
    }
}

/// Folder of the preview cache (also used for the picture hashes).
pub(super) fn thumb_cache_dir() -> Option<PathBuf> {
    paths::cache_dir().map(|dir| dir.join("thumbnails")).or_else(thumbnails::default_cache_dir)
}
