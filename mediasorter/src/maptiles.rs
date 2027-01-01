//! OpenStreetMap tiles: web Mercator maths, tile download with a disk cache,
//! putting together a map picture, clustering of markers and the "show everything" zoom.
//!
//! Usage policy of the OSM tile servers (https://operations.osmfoundation.org/policies/tiles/):
//! unique user agent, at most [`MAX_CONCURRENT_REQUESTS`] parallel requests (per process),
//! cache for at least 7 days (here [`CACHE_MAX_AGE`], then revalidation with `If-Modified-Since`),
//! no loading of large areas in advance – only what [`render_map`] is showing is loaded.
//! [`ATTRIBUTION`] must be visible in the UI.

use std::{
    collections::HashMap,
    fs,
    io::Write,
    path::{Path, PathBuf},
    sync::{
        atomic::{AtomicBool, AtomicU64, Ordering},
        Arc, Condvar, Mutex, MutexGuard,
    },
    time::{Duration, Instant, SystemTime},
};

use anyhow::{anyhow, bail, Context, Result};

use crate::thumbnails::Pixels;

/// Mandatory attribution, show it visibly on or below the map.
pub const ATTRIBUTION: &str = "© OpenStreetMap-Mitwirkende";
pub const USER_AGENT: &str = "MediaSorter/0.1 (desktop photo organizer)";
pub const DEFAULT_TILE_URL: &str = "https://tile.openstreetmap.org/{z}/{x}/{y}.png";
pub const TILE_SIZE: u32 = 256;
/// Highest zoom level of the OSM standard tiles.
pub const MAX_ZOOM: u32 = 19;
/// Highest zoom level that [`fit_bounds`] picks (e.g. for a single photo).
pub const MAX_FIT_ZOOM: f64 = 16.0;
pub const MAX_CONCURRENT_REQUESTS: usize = 2;
/// From this age on a tile is requested again (on errors the old one is used on).
pub const CACHE_MAX_AGE: Duration = Duration::from_secs(30 * 24 * 60 * 60);
/// Largest edge length of a map picture in [`render_map`].
pub const MAX_RENDER_EDGE: u32 = 4096;
/// Latitude limit of the web Mercator projection.
pub const MAX_LATITUDE: f64 = 85.051_128_779_806_59;

const OFFLINE_BACKOFF: Duration = Duration::from_secs(60);
const BLOCKED_BACKOFF: Duration = Duration::from_secs(15 * 60);
const REQUEST_TIMEOUT: Duration = Duration::from_secs(20);
const CONNECT_TIMEOUT: Duration = Duration::from_secs(6);
const MAX_TILE_BYTES: u64 = 4 * 1024 * 1024;
const MEMORY_TILES: usize = 160;
const RENDER_WORKERS: usize = 4;
const BACKGROUND: [u8; 3] = [0xd4, 0xda, 0xdc];
// passend zu ui/theme.slint (surface-container-high)
const PLACEHOLDER: [u8; 3] = [0xe6, 0xe3, 0xef];
const PLACEHOLDER_LINE: [u8; 3] = [0xd0, 0xcb, 0xdf];

// ---------------------------------------------------------------------------------------------
// Web-Mercator
// ---------------------------------------------------------------------------------------------

/// Latitude/longitude → tile coordinate (fractional) at `zoom` (may be fractional too). `x` is not
/// wrapped (lon 180 → 2^zoom), `lat` is limited to ±[`MAX_LATITUDE`].
pub fn lat_lon_to_tile(lat: f64, lon: f64, zoom: f64) -> (f64, f64) {
    let n = zoom.exp2();
    let lat = lat.clamp(-MAX_LATITUDE, MAX_LATITUDE).to_radians();
    let x = (lon + 180.0) / 360.0 * n;
    let y = (1.0 - lat.tan().asinh() / std::f64::consts::PI) / 2.0 * n;
    (x, y)
}

/// Tile coordinate (fractional) → latitude/longitude. Inverse of [`lat_lon_to_tile`].
pub fn tile_to_lat_lon(x: f64, y: f64, zoom: f64) -> (f64, f64) {
    let n = zoom.exp2();
    let lon = x / n * 360.0 - 180.0;
    let lat = (std::f64::consts::PI * (1.0 - 2.0 * y / n)).sinh().atan().to_degrees();
    (lat, lon)
}

/// Visible part of the map: centre, (fractional) zoom and size in pixels.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct MapView {
    pub center_lat: f64,
    pub center_lon: f64,
    pub zoom: f64,
    pub width: u32,
    pub height: u32,
}

impl MapView {
    pub fn new(center_lat: f64, center_lon: f64, zoom: f64, width: u32, height: u32) -> Self {
        Self { center_lat, center_lon, zoom: clamp_zoom(zoom), width, height }
    }

    fn world_size(&self) -> f64 {
        self.zoom.exp2() * TILE_SIZE as f64
    }

    fn center_world(&self) -> (f64, f64) {
        let (x, y) = lat_lon_to_tile(self.center_lat, self.center_lon, self.zoom);
        (x * TILE_SIZE as f64, y * TILE_SIZE as f64)
    }

    /// Coordinate → screen pixel (can be outside the window). The longitude is wrapped so
    /// that the point is as close to the centre as possible.
    pub fn project(&self, lat: f64, lon: f64) -> (f64, f64) {
        let world = self.world_size();
        let (cx, cy) = self.center_world();
        let (x, y) = lat_lon_to_tile(lat, lon, self.zoom);
        let dx = (x * TILE_SIZE as f64 - cx + world / 2.0).rem_euclid(world) - world / 2.0;
        (dx + self.width as f64 / 2.0, y * TILE_SIZE as f64 - cy + self.height as f64 / 2.0)
    }

    /// Screen pixel → coordinate (longitude normalised to -180..180).
    pub fn unproject(&self, x_px: f64, y_px: f64) -> (f64, f64) {
        let (cx, cy) = self.center_world();
        let wx = cx + x_px - self.width as f64 / 2.0;
        let wy = cy + y_px - self.height as f64 / 2.0;
        let (lat, lon) = tile_to_lat_lon(wx / TILE_SIZE as f64, wy / TILE_SIZE as f64, self.zoom);
        (lat, normalize_lon(lon))
    }

    /// New centre after moving by `dx`/`dy` pixels (dragging with the mouse: negative delta).
    pub fn panned(&self, dx_px: f64, dy_px: f64) -> Self {
        let (lat, lon) = self.unproject(self.width as f64 / 2.0 + dx_px, self.height as f64 / 2.0 + dy_px);
        Self { center_lat: lat, center_lon: lon, ..*self }
    }

    /// Zoom by `delta` steps, with the coordinate below (`x_px`, `y_px`) staying where it is (mouse wheel).
    pub fn zoomed_at(&self, delta: f64, x_px: f64, y_px: f64) -> Self {
        let (lat, lon) = self.unproject(x_px, y_px);
        let mut next = Self { zoom: clamp_zoom(self.zoom + delta), ..*self };
        let (nx, ny) = next.project(lat, lon);
        next = next.panned(nx - x_px, ny - y_px);
        next
    }
}

/// Coordinate → screen pixel, see [`MapView::project`].
pub fn lat_lon_to_screen(
    lat: f64,
    lon: f64,
    center_lat: f64,
    center_lon: f64,
    zoom: f64,
    width: u32,
    height: u32,
) -> (f64, f64) {
    MapView::new(center_lat, center_lon, zoom, width, height).project(lat, lon)
}

/// Screen pixel → coordinate, see [`MapView::unproject`].
pub fn screen_to_lat_lon(
    x_px: f64,
    y_px: f64,
    center_lat: f64,
    center_lon: f64,
    zoom: f64,
    width: u32,
    height: u32,
) -> (f64, f64) {
    MapView::new(center_lat, center_lon, zoom, width, height).unproject(x_px, y_px)
}

fn clamp_zoom(zoom: f64) -> f64 {
    if zoom.is_finite() {
        zoom.clamp(0.0, MAX_ZOOM as f64)
    } else {
        0.0
    }
}

fn normalize_lon(lon: f64) -> f64 {
    let lon = (lon + 180.0).rem_euclid(360.0) - 180.0;
    if lon.is_finite() {
        lon
    } else {
        0.0
    }
}

fn valid_point(lat: f64, lon: f64) -> bool {
    lat.is_finite() && lon.is_finite() && lat.abs() <= 90.0
}

// ---------------------------------------------------------------------------------------------
// Tile download with a cache
// ---------------------------------------------------------------------------------------------

/// Process-wide limit for parallel tile requests (goes for all `TileFetcher`s).
static NETWORK_SLOTS: (Mutex<usize>, Condvar) = (Mutex::new(0), Condvar::new());

struct NetworkSlot;

impl NetworkSlot {
    fn acquire() -> Self {
        let (lock, signal) = &NETWORK_SLOTS;
        let mut busy = lock.lock().unwrap_or_else(|poison| poison.into_inner());
        while *busy >= MAX_CONCURRENT_REQUESTS {
            busy = signal.wait(busy).unwrap_or_else(|poison| poison.into_inner());
        }
        *busy += 1;
        NetworkSlot
    }
}

impl Drop for NetworkSlot {
    fn drop(&mut self) {
        let (lock, signal) = &NETWORK_SLOTS;
        let mut busy = lock.lock().unwrap_or_else(|poison| poison.into_inner());
        *busy = busy.saturating_sub(1);
        signal.notify_one();
    }
}

type TileKey = (u32, u32, u32);

#[derive(Default)]
struct MemoryCache {
    tiles: HashMap<TileKey, (Arc<Pixels>, u64)>,
    clock: u64,
}

impl MemoryCache {
    fn get(&mut self, key: TileKey) -> Option<Arc<Pixels>> {
        self.clock += 1;
        let clock = self.clock;
        self.tiles.get_mut(&key).map(|(tile, used)| {
            *used = clock;
            Arc::clone(tile)
        })
    }

    fn insert(&mut self, key: TileKey, tile: Arc<Pixels>) {
        self.clock += 1;
        if self.tiles.len() >= MEMORY_TILES && !self.tiles.contains_key(&key) {
            if let Some(oldest) = self.tiles.iter().min_by_key(|(_, (_, used))| *used).map(|(k, _)| *k) {
                self.tiles.remove(&oldest);
            }
        }
        self.tiles.insert(key, (tile, self.clock));
    }
}

/// Loads OSM tiles (256×256, RGB) with a disk cache (`<cache>/<z>/<x>/<y>.png`) and a small
/// memory cache. `Send + Sync`: one instance can be used by several threads (e.g. in an
/// `Arc`); all methods block and do not belong in the UI thread.
pub struct TileFetcher {
    cache_dir: Option<PathBuf>,
    url_template: String,
    agent: ureq::Agent,
    memory: Mutex<MemoryCache>,
    /// After a network error nothing is requested again until this time.
    offline_until: Mutex<Option<Instant>>,
    network_enabled: AtomicBool,
    requests: AtomicU64,
}

impl Default for TileFetcher {
    fn default() -> Self {
        Self::new()
    }
}

impl TileFetcher {
    /// Default: OSM tile server, cache in [`crate::paths::tiles_dir`] (without a cache if no
    /// cache folder can be found).
    pub fn new() -> Self {
        Self::with_options(crate::paths::tiles_dir(), DEFAULT_TILE_URL)
    }

    /// OSM tile server with its own cache folder (e.g. for tests).
    pub fn with_cache_dir(cache_dir: impl Into<PathBuf>) -> Self {
        Self::with_options(Some(cache_dir.into()), DEFAULT_TILE_URL)
    }

    /// Full control: `url_template` with the placeholders `{z}`, `{x}`, `{y}`.
    pub fn with_options(cache_dir: Option<PathBuf>, url_template: &str) -> Self {
        let config = ureq::Agent::config_builder()
            .user_agent(USER_AGENT)
            .timeout_global(Some(REQUEST_TIMEOUT))
            .timeout_connect(Some(CONNECT_TIMEOUT))
            .http_status_as_error(false)
            .build();
        Self {
            cache_dir,
            url_template: url_template.to_owned(),
            agent: ureq::Agent::new_with_config(config),
            memory: Mutex::new(MemoryCache::default()),
            offline_until: Mutex::new(None),
            network_enabled: AtomicBool::new(true),
            requests: AtomicU64::new(0),
        }
    }

    pub fn cache_dir(&self) -> Option<&Path> {
        self.cache_dir.as_deref()
    }

    /// Allow/forbid network access (e.g. setting "Karte offline"). Without a network only
    /// cached tiles or placeholders are returned.
    pub fn set_network_enabled(&self, enabled: bool) {
        self.network_enabled.store(enabled, Ordering::Relaxed);
        if enabled {
            *lock(&self.offline_until) = None;
        }
    }

    /// `true` if the network is switched off or the last request failed
    /// (then nothing is requested again for a while). For a hint in the UI.
    pub fn is_offline(&self) -> bool {
        !self.network_enabled.load(Ordering::Relaxed) || self.in_backoff()
    }

    /// Number of HTTP requests really made (diagnosis/tests).
    pub fn request_count(&self) -> u64 {
        self.requests.load(Ordering::Relaxed)
    }

    /// Tile `z/x/y` (memory cache → disk cache → network). If it is available nowhere (offline),
    /// a pale placeholder tile comes. An error only for invalid tile coordinates.
    pub fn get(&self, z: u32, x: u32, y: u32) -> Result<Pixels> {
        validate_tile(z, x, y)?;
        Ok(match self.load(z, x, y, true) {
            Ok(tile) => copy_pixels(&tile),
            Err(_) => placeholder_tile(),
        })
    }

    /// Like [`get`](Self::get), but with an error instead of a placeholder if the tile cannot
    /// be loaded.
    pub fn fetch(&self, z: u32, x: u32, y: u32) -> Result<Pixels> {
        validate_tile(z, x, y)?;
        self.load(z, x, y, true).map(|tile| copy_pixels(&tile))
    }

    /// Only from the memory/disk cache (also expired tiles), never from the network.
    pub fn cached(&self, z: u32, x: u32, y: u32) -> Option<Pixels> {
        validate_tile(z, x, y).ok()?;
        self.load(z, x, y, false).ok().map(|tile| copy_pixels(&tile))
    }

    fn in_backoff(&self) -> bool {
        lock(&self.offline_until).is_some_and(|until| Instant::now() < until)
    }

    fn set_backoff(&self, duration: Duration) {
        *lock(&self.offline_until) = Some(Instant::now() + duration);
    }

    fn tile_path(&self, z: u32, x: u32, y: u32) -> Option<PathBuf> {
        self.cache_dir.as_ref().map(|dir| dir.join(z.to_string()).join(x.to_string()).join(format!("{y}.png")))
    }

    fn load(&self, z: u32, x: u32, y: u32, allow_network: bool) -> Result<Arc<Pixels>> {
        let key = (z, x, y);
        if let Some(tile) = lock(&self.memory).get(key) {
            return Ok(tile);
        }

        let path = self.tile_path(z, x, y);
        let mut stale: Option<(Arc<Pixels>, SystemTime)> = None;
        if let Some(path) = &path {
            if let Ok(modified) = fs::metadata(path).and_then(|meta| meta.modified()) {
                if let Ok(tile) = fs::read(path).map_err(anyhow::Error::from).and_then(|bytes| decode_tile(&bytes)) {
                    let tile = Arc::new(tile);
                    let age = SystemTime::now().duration_since(modified).unwrap_or_default();
                    if age < CACHE_MAX_AGE || !allow_network {
                        lock(&self.memory).insert(key, Arc::clone(&tile));
                        return Ok(tile);
                    }
                    stale = Some((tile, modified));
                }
            }
        }

        let network_error = if !allow_network || !self.network_enabled.load(Ordering::Relaxed) {
            anyhow!("Kartenkachel nicht im Cache und Netzwerkzugriff deaktiviert.")
        } else if self.in_backoff() {
            anyhow!("Kartenkacheln derzeit nicht erreichbar (offline?).")
        } else {
            match self.download(z, x, y, path.as_deref(), stale.as_ref().map(|(_, modified)| *modified)) {
                Ok(Some(tile)) => {
                    let tile = Arc::new(tile);
                    lock(&self.memory).insert(key, Arc::clone(&tile));
                    return Ok(tile);
                }
                Ok(None) => {
                    // 304 Not Modified: the cache file was refreshed.
                    if let Some((tile, _)) = stale.take() {
                        lock(&self.memory).insert(key, Arc::clone(&tile));
                        return Ok(tile);
                    }
                    anyhow!("Kartenkachel: unerwartete Antwort 304 ohne Cache-Datei.")
                }
                Err(error) => error,
            }
        };

        if let Some((tile, _)) = stale {
            lock(&self.memory).insert(key, Arc::clone(&tile));
            return Ok(tile);
        }
        Err(network_error)
    }

    /// `Ok(None)` for "304 Not Modified" (the cache file was touched).
    fn download(
        &self,
        z: u32,
        x: u32,
        y: u32,
        path: Option<&Path>,
        cached_modified: Option<SystemTime>,
    ) -> Result<Option<Pixels>> {
        let url = self
            .url_template
            .replace("{z}", &z.to_string())
            .replace("{x}", &x.to_string())
            .replace("{y}", &y.to_string());
        let _slot = NetworkSlot::acquire();
        // After waiting for a free slot: found out to be offline in the meantime?
        if self.in_backoff() {
            bail!("Kartenkacheln derzeit nicht erreichbar (offline?).");
        }
        let mut request = self.agent.get(&url);
        if let Some(modified) = cached_modified {
            let date = chrono::DateTime::<chrono::Utc>::from(modified);
            request = request.header("If-Modified-Since", date.format("%a, %d %b %Y %H:%M:%S GMT").to_string());
        }
        self.requests.fetch_add(1, Ordering::Relaxed);
        let mut response = match request.call() {
            Ok(response) => response,
            Err(error) => {
                self.set_backoff(OFFLINE_BACKOFF);
                return Err(anyhow!(error).context("Kartenkachel konnte nicht geladen werden (offline?)."));
            }
        };
        let status = response.status().as_u16();
        match status {
            200 => {}
            304 if cached_modified.is_some() => {
                if let Some(path) = path {
                    let _ = fs::File::options().write(true).open(path).and_then(|file| file.set_modified(SystemTime::now()));
                }
                return Ok(None);
            }
            403 | 418 | 429 => {
                self.set_backoff(BLOCKED_BACKOFF);
                bail!("Kartenserver lehnt Anfragen ab (HTTP {status}). Bitte später erneut versuchen.");
            }
            _ => bail!("Kartenkachel konnte nicht geladen werden (HTTP {status})."),
        }
        let bytes = response
            .body_mut()
            .with_config()
            .limit(MAX_TILE_BYTES)
            .read_to_vec()
            .map_err(|error| anyhow!(error).context("Kartenkachel unvollständig empfangen."))?;
        let tile = decode_tile(&bytes)?;
        if let Some(path) = path {
            // Cache errors (e.g. write-protected) are not fatal.
            let _ = write_atomically(path, &bytes);
        }
        Ok(Some(tile))
    }
}

fn lock<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(|poison| poison.into_inner())
}

fn validate_tile(z: u32, x: u32, y: u32) -> Result<()> {
    if z > MAX_ZOOM {
        bail!("Ungültige Kartenkachel: Zoomstufe {z} > {MAX_ZOOM}.");
    }
    let n = 1u32 << z;
    if x >= n || y >= n {
        bail!("Ungültige Kartenkachel {z}/{x}/{y}.");
    }
    Ok(())
}

fn decode_tile(bytes: &[u8]) -> Result<Pixels> {
    let image = image::load_from_memory(bytes).context("Kartenkachel ist kein gültiges Bild.")?;
    let image = if image.width() != TILE_SIZE || image.height() != TILE_SIZE {
        image.resize_exact(TILE_SIZE, TILE_SIZE, image::imageops::FilterType::Triangle)
    } else {
        image
    };
    let rgb = image.into_rgb8();
    Ok(Pixels { width: rgb.width(), height: rgb.height(), has_alpha: false, data: rgb.into_raw() })
}

fn write_atomically(path: &Path, bytes: &[u8]) -> Result<()> {
    let dir = path.parent().context("Kachelpfad ohne Verzeichnis")?;
    fs::create_dir_all(dir)?;
    static COUNTER: AtomicU64 = AtomicU64::new(0);
    let unique = COUNTER.fetch_add(1, Ordering::Relaxed);
    let tmp = dir.join(format!(".{}.{}-{unique}.tmp", path.file_name().and_then(|n| n.to_str()).unwrap_or("tile"), std::process::id()));
    let result = (|| -> Result<()> {
        let mut file = fs::File::create(&tmp)?;
        file.write_all(bytes)?;
        drop(file);
        fs::rename(&tmp, path)?;
        Ok(())
    })();
    if result.is_err() {
        let _ = fs::remove_file(&tmp);
    }
    result
}

fn copy_pixels(pixels: &Pixels) -> Pixels {
    Pixels { width: pixels.width, height: pixels.height, has_alpha: pixels.has_alpha, data: pixels.data.clone() }
}

/// Pale 256×256 tile with a darker edge – stand-in for tiles that cannot be loaded (offline).
pub fn placeholder_tile() -> Pixels {
    let size = TILE_SIZE as usize;
    let mut data = Vec::with_capacity(size * size * 3);
    for y in 0..size {
        for x in 0..size {
            let edge = x == 0 || y == 0 || x == size - 1 || y == size - 1;
            data.extend_from_slice(if edge { &PLACEHOLDER_LINE } else { &PLACEHOLDER });
        }
    }
    Pixels { width: TILE_SIZE, height: TILE_SIZE, has_alpha: false, data }
}

// ---------------------------------------------------------------------------------------------
// Map picture
// ---------------------------------------------------------------------------------------------

/// Puts together the map picture (RGB, `width`×`height`) for a centre and a fractional zoom.
/// Fractional zoom levels are scaled from the nearest whole level (bilinear).
/// Loads only the visible tiles (missing → placeholder); blocks until all are there.
pub fn render_map(
    fetcher: &TileFetcher,
    center_lat: f64,
    center_lon: f64,
    zoom: f64,
    width: u32,
    height: u32,
) -> Result<Pixels> {
    if width == 0 || height == 0 || width > MAX_RENDER_EDGE || height > MAX_RENDER_EDGE {
        bail!("Ungültige Kartengröße {width}×{height}.");
    }
    if !center_lat.is_finite() || !center_lon.is_finite() {
        bail!("Ungültiger Kartenmittelpunkt.");
    }
    let zoom = clamp_zoom(zoom);
    let tile_zoom = (zoom.round() as u32).min(MAX_ZOOM);
    let scale = (zoom - tile_zoom as f64).exp2();
    let tiles_per_axis = 1i64 << tile_zoom;
    let tile = TILE_SIZE as f64;

    let (cx, cy) = lat_lon_to_tile(center_lat, normalize_lon(center_lon), tile_zoom as f64);
    let (cx, cy) = (cx * tile, cy * tile);
    // Source pixel (world pixels at tile_zoom) of the top left corner and step size.
    let step = 1.0 / scale;
    let origin_x = cx - width as f64 / 2.0 * step;
    let origin_y = cy - height as f64 / 2.0 * step;
    let tx_min = (origin_x / tile).floor() as i64 - 1;
    let ty_min = (origin_y / tile).floor() as i64 - 1;
    let tx_max = ((origin_x + width as f64 * step) / tile).floor() as i64 + 1;
    let ty_max = ((origin_y + height as f64 * step) / tile).floor() as i64 + 1;
    let cols = (tx_max - tx_min + 1) as usize;
    let rows = (ty_max - ty_min + 1) as usize;

    // Only real tiles (y in range), x wrapped; load every tile exactly once.
    let mut wanted: Vec<(u32, u32)> = Vec::new();
    for ty in ty_min.max(0)..=ty_max.min(tiles_per_axis - 1) {
        for tx in tx_min..=tx_max {
            let key = (tx.rem_euclid(tiles_per_axis) as u32, ty as u32);
            if !wanted.contains(&key) {
                wanted.push(key);
            }
        }
    }
    let loaded = load_tiles(fetcher, tile_zoom, &wanted);
    let placeholder = Arc::new(placeholder_tile());
    let mut grid: Vec<Option<Arc<Pixels>>> = vec![None; cols * rows];
    for row in 0..rows {
        let ty = ty_min + row as i64;
        if ty < 0 || ty >= tiles_per_axis {
            continue;
        }
        for col in 0..cols {
            let tx = (tx_min + col as i64).rem_euclid(tiles_per_axis) as u32;
            let tile = loaded.get(&(tx, ty as u32)).cloned().unwrap_or_else(|| Arc::clone(&placeholder));
            grid[row * cols + col] = Some(tile);
        }
    }

    let sampler = Sampler { grid: &grid, cols, rows, tx_min, ty_min };
    let mut data = vec![0u8; width as usize * height as usize * 3];
    let integer = (scale - 1.0).abs() < 1e-9;
    for (py, out_row) in data.chunks_exact_mut(width as usize * 3).enumerate() {
        let sy = origin_y + (py as f64 + 0.5) * step - 0.5;
        for (px, out) in out_row.chunks_exact_mut(3).enumerate() {
            let sx = origin_x + (px as f64 + 0.5) * step - 0.5;
            let color = if integer { sampler.pixel(sx.round() as i64, sy.round() as i64) } else { sampler.bilinear(sx, sy) };
            out.copy_from_slice(&color);
        }
    }
    Ok(Pixels { width, height, has_alpha: false, data })
}

/// Loads tiles with a few threads (network access stays limited to 2 globally).
fn load_tiles(fetcher: &TileFetcher, z: u32, wanted: &[(u32, u32)]) -> HashMap<(u32, u32), Arc<Pixels>> {
    let next = std::sync::atomic::AtomicUsize::new(0);
    let results = Mutex::new(HashMap::with_capacity(wanted.len()));
    let workers = RENDER_WORKERS.min(wanted.len());
    std::thread::scope(|scope| {
        for _ in 0..workers {
            scope.spawn(|| loop {
                let index = next.fetch_add(1, Ordering::Relaxed);
                let Some(&(x, y)) = wanted.get(index) else { break };
                if let Ok(tile) = fetcher.load(z, x, y, true) {
                    lock(&results).insert((x, y), tile);
                }
            });
        }
    });
    results.into_inner().unwrap_or_else(|poison| poison.into_inner())
}

struct Sampler<'a> {
    grid: &'a [Option<Arc<Pixels>>],
    cols: usize,
    rows: usize,
    tx_min: i64,
    ty_min: i64,
}

impl Sampler<'_> {
    fn pixel(&self, x: i64, y: i64) -> [u8; 3] {
        let size = TILE_SIZE as i64;
        let col = x.div_euclid(size) - self.tx_min;
        let row = y.div_euclid(size) - self.ty_min;
        if col < 0 || row < 0 || col as usize >= self.cols || row as usize >= self.rows {
            return BACKGROUND;
        }
        let Some(tile) = &self.grid[row as usize * self.cols + col as usize] else { return BACKGROUND };
        let offset = ((y.rem_euclid(size) * size + x.rem_euclid(size)) * 3) as usize;
        match tile.data.get(offset..offset + 3) {
            Some(rgb) => [rgb[0], rgb[1], rgb[2]],
            None => BACKGROUND,
        }
    }

    fn bilinear(&self, x: f64, y: f64) -> [u8; 3] {
        let (x0, y0) = (x.floor(), y.floor());
        let (fx, fy) = (x - x0, y - y0);
        let (x0, y0) = (x0 as i64, y0 as i64);
        let p00 = self.pixel(x0, y0);
        let p10 = self.pixel(x0 + 1, y0);
        let p01 = self.pixel(x0, y0 + 1);
        let p11 = self.pixel(x0 + 1, y0 + 1);
        let mut out = [0u8; 3];
        for c in 0..3 {
            let top = p00[c] as f64 * (1.0 - fx) + p10[c] as f64 * fx;
            let bottom = p01[c] as f64 * (1.0 - fx) + p11[c] as f64 * fx;
            out[c] = (top * (1.0 - fy) + bottom * fy).round().clamp(0.0, 255.0) as u8;
        }
        out
    }
}

// ---------------------------------------------------------------------------------------------
// Marker clustering & section
// ---------------------------------------------------------------------------------------------

/// Group of markers that coincide on the screen.
#[derive(Debug, Clone, PartialEq)]
pub struct Cluster {
    /// Position on the screen (mean of the members) in pixels.
    pub x_px: f64,
    pub y_px: f64,
    /// Media ids, sorted ascending.
    pub ids: Vec<i64>,
    /// Centre of the members.
    pub lat: f64,
    pub lon: f64,
}

/// Merges points `(id, lat, lon)` in the current view into clusters: grid with the
/// cell size 2·`radius_px`, anchored in world coordinates (stable when moving), then
/// clusters whose centres are closer than `radius_px` are joined. Points outside
/// the window (+ `radius_px` margin) and invalid coordinates are ignored.
/// Result: largest clusters first.
pub fn cluster_markers(
    points: &[(i64, f64, f64)],
    zoom: f64,
    center_lat: f64,
    center_lon: f64,
    width: u32,
    height: u32,
    radius_px: f64,
) -> Vec<Cluster> {
    let view = MapView::new(center_lat, center_lon, zoom, width, height);
    let radius = if radius_px.is_finite() { radius_px.max(0.5) } else { 20.0 };
    let cell = radius * 2.0;
    let (cx, cy) = view.center_world();
    let (origin_x, origin_y) = (cx - width as f64 / 2.0, cy - height as f64 / 2.0);

    struct Acc {
        sx: f64,
        sy: f64,
        lat: f64,
        dlon: f64,
        ids: Vec<i64>,
    }
    let mut cells: HashMap<(i64, i64), Acc> = HashMap::new();
    for &(id, lat, lon) in points {
        if !valid_point(lat, lon) {
            continue;
        }
        let (x, y) = view.project(lat, lon);
        if x < -radius || y < -radius || x > width as f64 + radius || y > height as f64 + radius {
            continue;
        }
        let key = (((x + origin_x) / cell).floor() as i64, ((y + origin_y) / cell).floor() as i64);
        let acc = cells.entry(key).or_insert(Acc { sx: 0.0, sy: 0.0, lat: 0.0, dlon: 0.0, ids: Vec::new() });
        acc.sx += x;
        acc.sy += y;
        acc.lat += lat;
        // Longitude relative to the centre (date line), so that the mean is right.
        acc.dlon += (lon - center_lon + 180.0).rem_euclid(360.0) - 180.0;
        acc.ids.push(id);
    }

    let mut groups: Vec<Acc> = cells.into_values().collect();
    groups.sort_by(|a, b| b.ids.len().cmp(&a.ids.len()).then(a.sy.total_cmp(&b.sy)).then(a.sx.total_cmp(&b.sx)));

    // Neighbouring cells whose centroids are too close merge (larger ones swallow smaller ones).
    let mut merged: Vec<Acc> = Vec::with_capacity(groups.len());
    'outer: for group in groups {
        let n = group.ids.len() as f64;
        let (gx, gy) = (group.sx / n, group.sy / n);
        for target in merged.iter_mut() {
            let m = target.ids.len() as f64;
            let (tx, ty) = (target.sx / m, target.sy / m);
            if (tx - gx).hypot(ty - gy) < radius {
                target.sx += group.sx;
                target.sy += group.sy;
                target.lat += group.lat;
                target.dlon += group.dlon;
                target.ids.extend(group.ids);
                continue 'outer;
            }
        }
        merged.push(group);
    }

    let mut clusters: Vec<Cluster> = merged
        .into_iter()
        .map(|mut acc| {
            let n = acc.ids.len() as f64;
            acc.ids.sort_unstable();
            Cluster {
                x_px: acc.sx / n,
                y_px: acc.sy / n,
                lat: acc.lat / n,
                lon: normalize_lon(center_lon + acc.dlon / n),
                ids: acc.ids,
            }
        })
        .collect();
    clusters.sort_by(|a, b| {
        b.ids.len().cmp(&a.ids.len()).then(a.y_px.total_cmp(&b.y_px)).then(a.x_px.total_cmp(&b.x_px))
    });
    clusters
}

/// View `(center_lat, center_lon, zoom)` that shows all points `(lat, lon)` with some
/// margin. Takes the date line into account (smallest range of longitudes). A single point →
/// [`MAX_FIT_ZOOM`]; no valid points → view of the world. The zoom is fractional; for
/// perfectly sharp tiles the caller can round it down.
pub fn fit_bounds(points: &[(f64, f64)], width: u32, height: u32) -> (f64, f64, f64) {
    let (w, h) = (width.max(1) as f64, height.max(1) as f64);
    let valid: Vec<(f64, f64)> = points.iter().copied().filter(|&(lat, lon)| valid_point(lat, lon)).collect();
    if valid.is_empty() {
        let zoom = (w.min(h) / TILE_SIZE as f64).log2().clamp(0.0, MAX_FIT_ZOOM);
        return (20.0, 0.0, zoom);
    }

    // Smallest range of longitudes: leave out the largest gap between sorted longitudes (incl. across ±180).
    let mut lons: Vec<f64> = valid.iter().map(|&(_, lon)| normalize_lon(lon)).collect();
    lons.sort_by(f64::total_cmp);
    let mut west = lons[0];
    let mut span = lons[lons.len() - 1] - lons[0];
    let wrap_gap = 360.0 - span;
    let mut best_gap = wrap_gap;
    for pair in lons.windows(2) {
        let gap = pair[1] - pair[0];
        if gap > best_gap {
            best_gap = gap;
            west = pair[1];
            span = 360.0 - gap;
        }
    }

    let ys: Vec<f64> = valid.iter().map(|&(lat, _)| lat_lon_to_tile(lat, 0.0, 0.0).1).collect();
    let y_min = ys.iter().copied().fold(f64::INFINITY, f64::min);
    let y_max = ys.iter().copied().fold(f64::NEG_INFINITY, f64::max);

    let padding = (w.min(h) * 0.08).clamp(8.0, 48.0);
    let avail_w = (w - 2.0 * padding).max(1.0);
    let avail_h = (h - 2.0 * padding).max(1.0);
    let tile = TILE_SIZE as f64;
    let zoom_x = if span > 1e-9 { (avail_w / (span / 360.0 * tile)).log2() } else { MAX_FIT_ZOOM };
    let zoom_y = if y_max - y_min > 1e-12 { (avail_h / ((y_max - y_min) * tile)).log2() } else { MAX_FIT_ZOOM };
    let zoom = zoom_x.min(zoom_y).clamp(0.0, MAX_FIT_ZOOM);

    let center_lon = normalize_lon(west + span / 2.0);
    let center_lat = tile_to_lat_lon(0.0, (y_min + y_max) / 2.0, 0.0).0;
    (center_lat, center_lon, zoom)
}

#[cfg(test)]
mod tests {
    use super::*;

    struct TempDir(PathBuf);

    impl TempDir {
        fn new(name: &str) -> Self {
            let dir = std::env::temp_dir().join(format!("mediasorter-tiles-{name}-{}", std::process::id()));
            let _ = fs::remove_dir_all(&dir);
            fs::create_dir_all(&dir).unwrap();
            Self(dir)
        }
    }

    impl Drop for TempDir {
        fn drop(&mut self) {
            let _ = fs::remove_dir_all(&self.0);
        }
    }

    /// Fetcher without a reachable server (port 9 "discard" on localhost → connection refused).
    fn offline_fetcher(dir: &Path) -> TileFetcher {
        TileFetcher::with_options(Some(dir.to_path_buf()), "http://127.0.0.1:9/{z}/{x}/{y}.png")
    }

    fn write_tile(dir: &Path, z: u32, x: u32, y: u32, color: [u8; 3]) -> PathBuf {
        let path = dir.join(z.to_string()).join(x.to_string()).join(format!("{y}.png"));
        fs::create_dir_all(path.parent().unwrap()).unwrap();
        image::RgbImage::from_pixel(TILE_SIZE, TILE_SIZE, image::Rgb(color)).save(&path).unwrap();
        path
    }

    fn pixel(p: &Pixels, x: u32, y: u32) -> [u8; 3] {
        let i = ((y * p.width + x) * 3) as usize;
        [p.data[i], p.data[i + 1], p.data[i + 2]]
    }

    #[test]
    fn tile_math_known_values_and_roundtrip() {
        assert_eq!(lat_lon_to_tile(0.0, 0.0, 1.0), (1.0, 1.0));
        let (x, y) = lat_lon_to_tile(52.52, 13.405, 10.0);
        assert_eq!((x.floor(), y.floor()), (550.0, 335.0));
        let (x, y) = lat_lon_to_tile(MAX_LATITUDE, -180.0, 3.0);
        assert!(x.abs() < 1e-9 && y.abs() < 1e-6);
        // Poles are limited instead of becoming infinite.
        assert!(lat_lon_to_tile(90.0, 0.0, 5.0).1.is_finite());

        for &(lat, lon) in &[(52.52, 13.405), (-33.87, 151.21), (0.0, 0.0), (85.0, -179.9), (-85.0, 179.9)] {
            for zoom in [0.0, 1.0, 5.5, 12.0, 19.0] {
                let (x, y) = lat_lon_to_tile(lat, lon, zoom);
                let (lat2, lon2) = tile_to_lat_lon(x, y, zoom);
                assert!((lat - lat2).abs() < 1e-9 && (lon - lon2).abs() < 1e-9, "{lat},{lon}@{zoom}");
            }
        }
    }

    #[test]
    fn screen_projection_roundtrip_and_wrap() {
        let view = MapView::new(48.0, 11.0, 7.3, 800, 600);
        assert_eq!(view.project(48.0, 11.0), (400.0, 300.0));
        for &(x, y) in &[(0.0, 0.0), (799.0, 599.0), (123.4, 456.7)] {
            let (lat, lon) = view.unproject(x, y);
            let (x2, y2) = view.project(lat, lon);
            assert!((x - x2).abs() < 1e-6 && (y - y2).abs() < 1e-6);
        }
        // A point beyond the date line appears next to the centre, not one world further.
        let view = MapView::new(0.0, 179.0, 4.0, 512, 512);
        let (x, _) = view.project(0.0, -179.0);
        assert!(x > 256.0 && x < 512.0, "{x}");
        let (_, lon) = view.unproject(x, 256.0);
        assert!((lon + 179.0).abs() < 1e-9);
        // Free functions correspond to MapView.
        assert_eq!(lat_lon_to_screen(48.0, 11.0, 48.0, 11.0, 3.0, 100, 50), (50.0, 25.0));
        let (lat, lon) = screen_to_lat_lon(50.0, 25.0, 48.0, 11.0, 3.0, 100, 50);
        assert!((lat - 48.0).abs() < 1e-9 && (lon - 11.0).abs() < 1e-9);
    }

    #[test]
    fn zoom_at_cursor_keeps_point_fixed() {
        let view = MapView::new(50.0, 8.0, 6.0, 1000, 800);
        let before = view.unproject(200.0, 150.0);
        let zoomed = view.zoomed_at(1.5, 200.0, 150.0);
        assert!((zoomed.zoom - 7.5).abs() < 1e-12);
        let after = zoomed.unproject(200.0, 150.0);
        assert!((before.0 - after.0).abs() < 1e-6 && (before.1 - after.1).abs() < 1e-6);
        assert_eq!(MapView::new(0.0, 0.0, 99.0, 1, 1).zoom, MAX_ZOOM as f64);
        assert_eq!(MapView::new(0.0, 0.0, f64::NAN, 1, 1).zoom, 0.0);
    }

    #[test]
    fn invalid_tiles_are_rejected() {
        let dir = TempDir::new("invalid");
        let fetcher = offline_fetcher(&dir.0);
        assert!(fetcher.get(20, 0, 0).is_err());
        assert!(fetcher.get(1, 2, 0).is_err());
        assert!(fetcher.get(0, 0, 1).is_err());
        assert!(fetcher.cached(3, 8, 0).is_none());
        assert_eq!(fetcher.request_count(), 0);
    }

    #[test]
    fn offline_gives_placeholder_and_backs_off() {
        let dir = TempDir::new("offline");
        let fetcher = offline_fetcher(&dir.0);
        assert!(!fetcher.is_offline());
        let tile = fetcher.get(3, 4, 2).unwrap();
        assert_eq!((tile.width, tile.height, tile.has_alpha), (TILE_SIZE, TILE_SIZE, false));
        assert_eq!(pixel(&tile, 100, 100), PLACEHOLDER);
        assert!(fetcher.is_offline());
        assert_eq!(fetcher.request_count(), 1);
        // No further requests during the pause.
        assert!(fetcher.fetch(3, 4, 3).is_err());
        assert!(fetcher.get(3, 5, 3).is_ok());
        assert_eq!(fetcher.request_count(), 1);
        // Nothing written to the cache.
        assert!(!dir.0.join("3").exists());

        fetcher.set_network_enabled(false);
        assert!(fetcher.is_offline());
        fetcher.set_network_enabled(true);
        assert!(!fetcher.is_offline());
    }

    #[test]
    fn disk_cache_is_used_and_stale_tiles_survive_offline() {
        let dir = TempDir::new("cache");
        let fetcher = offline_fetcher(&dir.0);
        write_tile(&dir.0, 2, 1, 1, [200, 10, 10]);
        let tile = fetcher.get(2, 1, 1).unwrap();
        assert_eq!(pixel(&tile, 5, 5), [200, 10, 10]);
        assert_eq!(fetcher.request_count(), 0);

        // Expired tile: revalidation fails (offline) → the old tile is used on.
        let old = write_tile(&dir.0, 2, 2, 1, [10, 200, 10]);
        let file = fs::File::options().write(true).open(&old).unwrap();
        file.set_modified(SystemTime::now() - CACHE_MAX_AGE - Duration::from_secs(3600)).unwrap();
        drop(file);
        let tile = fetcher.fetch(2, 2, 1).unwrap();
        assert_eq!(pixel(&tile, 5, 5), [10, 200, 10]);
        assert_eq!(fetcher.request_count(), 1);
        assert!(fetcher.cached(2, 2, 1).is_some());

        // Broken cache file → placeholder instead of an error.
        let broken = dir.0.join("2").join("0").join("0.png");
        fs::create_dir_all(broken.parent().unwrap()).unwrap();
        fs::write(&broken, b"not a png").unwrap();
        assert_eq!(pixel(&fetcher.get(2, 0, 0).unwrap(), 9, 9), PLACEHOLDER);
    }

    #[test]
    fn cache_dir_with_spaces_and_umlauts() {
        let dir = TempDir::new("ümläut dir");
        let fetcher = offline_fetcher(&dir.0);
        write_tile(&dir.0, 0, 0, 0, [1, 2, 3]);
        assert_eq!(pixel(&fetcher.get(0, 0, 0).unwrap(), 0, 0), [1, 2, 3]);
        assert_eq!(fetcher.cache_dir(), Some(dir.0.as_path()));
    }

    #[test]
    fn atomic_write_replaces_existing_file() {
        let dir = TempDir::new("atomic");
        let path = dir.0.join("1").join("0").join("0.png");
        write_atomically(&path, b"one").unwrap();
        write_atomically(&path, b"two").unwrap();
        assert_eq!(fs::read(&path).unwrap(), b"two");
        assert_eq!(fs::read_dir(path.parent().unwrap()).unwrap().count(), 1);
    }

    fn colored_world(dir: &Path) -> [[u8; 3]; 4] {
        let colors = [[255, 0, 0], [0, 255, 0], [0, 0, 255], [255, 255, 0]];
        for (i, color) in colors.iter().enumerate() {
            write_tile(dir, 1, (i % 2) as u32, (i / 2) as u32, *color);
        }
        colors
    }

    #[test]
    fn render_map_composites_tiles() {
        let dir = TempDir::new("render");
        let fetcher = offline_fetcher(&dir.0);
        let colors = colored_world(&dir.0);
        let map = render_map(&fetcher, 0.0, 0.0, 1.0, 512, 512).unwrap();
        assert_eq!((map.width, map.height, map.data.len()), (512, 512, 512 * 512 * 3));
        assert_eq!(pixel(&map, 10, 10), colors[0]);
        assert_eq!(pixel(&map, 500, 10), colors[1]);
        assert_eq!(pixel(&map, 10, 500), colors[2]);
        assert_eq!(pixel(&map, 500, 500), colors[3]);
        assert_eq!(fetcher.request_count(), 0);

        // Wider than the world: x is wrapped, background above/below the world.
        let wide = render_map(&fetcher, 0.0, 0.0, 1.0, 1024, 700).unwrap();
        assert_eq!(pixel(&wide, 10, 350 - 200), colors[1]);
        assert_eq!(pixel(&wide, 1000, 350 + 200), colors[2]);
        assert_eq!(pixel(&wide, 500, 5), BACKGROUND);
        assert_eq!(pixel(&wide, 500, 695), BACKGROUND);
    }

    #[test]
    fn render_map_fractional_zoom_scales_nearest_level() {
        let dir = TempDir::new("render-frac");
        let fetcher = offline_fetcher(&dir.0);
        let colors = colored_world(&dir.0);
        // Zoom 1.4 → level 1, enlarged by 2^0.4; the quadrants are kept.
        let map = render_map(&fetcher, 0.0, 0.0, 1.4, 400, 300).unwrap();
        assert_eq!((map.width, map.height), (400, 300));
        assert_eq!(pixel(&map, 50, 50), colors[0]);
        assert_eq!(pixel(&map, 350, 250), colors[3]);
        // Zoom 0.6 → level 1 scaled down (world 2^0.6·256 ≈ 388 px wide).
        let map = render_map(&fetcher, 0.0, 0.0, 0.6, 400, 400).unwrap();
        assert_eq!(pixel(&map, 150, 150), colors[0]);
        assert_eq!(pixel(&map, 250, 250), colors[3]);
        assert_eq!(pixel(&map, 200, 2), BACKGROUND);
    }

    #[test]
    fn render_map_offline_and_invalid_sizes() {
        let dir = TempDir::new("render-offline");
        let fetcher = offline_fetcher(&dir.0);
        let map = render_map(&fetcher, 52.52, 13.405, 12.3, 300, 200).unwrap();
        assert_eq!(pixel(&map, 150, 100), PLACEHOLDER);
        assert!(fetcher.request_count() <= 2, "the pause after an error was not kept");
        assert!(render_map(&fetcher, 0.0, 0.0, 3.0, 0, 10).is_err());
        assert!(render_map(&fetcher, 0.0, 0.0, 3.0, MAX_RENDER_EDGE + 1, 10).is_err());
        assert!(render_map(&fetcher, f64::NAN, 0.0, 3.0, 10, 10).is_err());
        // Extreme zoom is limited.
        assert!(render_map(&fetcher, 0.0, 0.0, 40.0, 16, 16).is_ok());
    }

    #[test]
    fn clustering_groups_close_points() {
        let points = [
            (1, 52.5200, 13.4050),
            (2, 52.5201, 13.4052),
            (3, 52.5199, 13.4049),
            (4, 48.8566, 2.3522),
            (5, 40.7128, -74.0060), // outside the view
            (6, f64::NAN, 1.0),
        ];
        let clusters = cluster_markers(&points, 5.0, 50.0, 8.0, 800, 600, 30.0);
        assert_eq!(clusters.len(), 2);
        assert_eq!(clusters[0].ids, vec![1, 2, 3]);
        assert_eq!(clusters[1].ids, vec![4]);
        assert!((clusters[0].lat - 52.52).abs() < 1e-3 && (clusters[0].lon - 13.405).abs() < 1e-3);
        let (x, y) = lat_lon_to_screen(52.52, 13.405, 50.0, 8.0, 5.0, 800, 600);
        assert!((clusters[0].x_px - x).abs() < 1.0 && (clusters[0].y_px - y).abs() < 1.0);

        // Zoomed in far, points in Berlin fall apart.
        let clusters = cluster_markers(&points[..3], 19.0, 52.52, 13.405, 800, 600, 10.0);
        assert_eq!(clusters.len(), 3);
        // World view: everything visible in a few clusters, no id gets lost or comes twice.
        let clusters = cluster_markers(&points, 1.0, 20.0, 0.0, 512, 512, 40.0);
        let mut ids: Vec<i64> = clusters.iter().flat_map(|c| c.ids.clone()).collect();
        ids.sort();
        assert_eq!(ids, vec![1, 2, 3, 4, 5]);
        assert!(cluster_markers(&[], 3.0, 0.0, 0.0, 100, 100, 20.0).is_empty());
    }

    #[test]
    fn clustering_is_stable_when_panning_and_merges_across_cells() {
        // Two points 4 px apart that can end up in neighbouring grid cells.
        let view = MapView::new(10.0, 10.0, 10.0, 600, 400);
        let a = view.unproject(300.0, 200.0);
        let b = view.unproject(304.0, 200.0);
        let points = [(1, a.0, a.1), (2, b.0, b.1)];
        for shift in 0..40 {
            let center = view.unproject(300.0 + shift as f64 * 0.37, 200.0);
            let clusters = cluster_markers(&points, 10.0, center.0, center.1, 600, 400, 20.0);
            assert_eq!(clusters.len(), 1, "shift {shift}");
        }
    }

    #[test]
    fn clustering_across_date_line() {
        let points = [(1, -17.0, 179.99), (2, -17.0, -179.99)];
        let clusters = cluster_markers(&points, 6.0, -17.0, 180.0, 400, 400, 20.0);
        assert_eq!(clusters.len(), 1);
        assert!(clusters[0].lon.abs() > 179.9, "{}", clusters[0].lon);
    }

    #[test]
    fn fit_bounds_shows_all_points() {
        let points = [(52.52, 13.405), (48.8566, 2.3522), (41.9028, 12.4964)];
        let (lat, lon, zoom) = fit_bounds(&points, 800, 600);
        assert!(zoom > 3.0 && zoom < 7.0, "{zoom}");
        for &(plat, plon) in &points {
            let (x, y) = lat_lon_to_screen(plat, plon, lat, lon, zoom, 800, 600);
            assert!((0.0..=800.0).contains(&x) && (0.0..=600.0).contains(&y), "{x},{y}");
        }
        // At least one point is close to the edge (the zoom is not needlessly small).
        let near_edge = points.iter().any(|&(plat, plon)| {
            let (x, y) = lat_lon_to_screen(plat, plon, lat, lon, zoom, 800, 600);
            x < 60.0 || x > 740.0 || y < 60.0 || y > 540.0
        });
        assert!(near_edge);
    }

    #[test]
    fn fit_bounds_edge_cases() {
        let (lat, lon, zoom) = fit_bounds(&[(47.0, 11.0)], 800, 600);
        assert!((lat - 47.0).abs() < 1e-9 && (lon - 11.0).abs() < 1e-9 && zoom == MAX_FIT_ZOOM);
        let (lat, lon, zoom) = fit_bounds(&[(47.0, 11.0), (47.0, 11.0)], 800, 600);
        assert!((lat - 47.0).abs() < 1e-9 && (lon - 11.0).abs() < 1e-9 && zoom == MAX_FIT_ZOOM);

        let (_, _, zoom) = fit_bounds(&[], 1024, 512);
        assert_eq!(zoom, 1.0);
        let (_, _, zoom) = fit_bounds(&[(f64::NAN, 0.0)], 0, 0);
        assert_eq!(zoom, 0.0);

        // Across the date line: small view around ±180 instead of the whole world.
        let (_, lon, zoom) = fit_bounds(&[(-17.0, 178.5), (-16.5, -179.5)], 800, 600);
        assert!(lon.abs() > 179.0, "{lon}");
        assert!(zoom > 6.0, "{zoom}");

        // Points spread over the world → low zoom.
        let (_, _, zoom) = fit_bounds(&[(60.0, -150.0), (-40.0, 0.0), (50.0, 140.0)], 800, 600);
        assert!(zoom < 3.0, "{zoom}");
    }

    #[test]
    fn fetcher_is_shareable() {
        fn assert_send_sync<T: Send + Sync>() {}
        assert_send_sync::<TileFetcher>();
        assert_send_sync::<Cluster>();
    }

    #[test]
    fn placeholder_has_border() {
        let tile = placeholder_tile();
        assert_eq!(tile.data.len(), (TILE_SIZE * TILE_SIZE * 3) as usize);
        assert_eq!(pixel(&tile, 0, 0), PLACEHOLDER_LINE);
        assert_eq!(pixel(&tile, 128, 128), PLACEHOLDER);
    }

    /// Loads a real tile from the OSM server (run once by hand:
    /// `cargo test --lib maptiles -- --ignored`).
    #[test]
    #[ignore]
    fn network_fetches_real_tile() {
        let dir = TempDir::new("network");
        let fetcher = TileFetcher::with_cache_dir(&dir.0);
        let tile = fetcher.fetch(0, 0, 0).expect("Kachel 0/0/0 von tile.openstreetmap.org");
        assert_eq!((tile.width, tile.height), (TILE_SIZE, TILE_SIZE));
        assert!(dir.0.join("0").join("0").join("0.png").is_file());
        assert_eq!(fetcher.request_count(), 1);
        // Second request from the cache, without a network.
        let fresh = TileFetcher::with_options(Some(dir.0.clone()), "http://127.0.0.1:9/{z}/{x}/{y}.png");
        assert_eq!(fresh.fetch(0, 0, 0).unwrap().data, tile.data);
        assert_eq!(fresh.request_count(), 0);
        // An ocean pixel of the world tile is bluish.
        let i = (200 * 256 + 20) * 3;
        assert!(tile.data[i + 2] > tile.data[i], "{:?}", &tile.data[i..i + 3]);
    }
}
