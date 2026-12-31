//! Entdecken: Orte (Geocoding, Seitenleiste, Karte), Personen (Gesichter) und
//! Inhaltssuche (CLIP). Analysen laufen im Katalog-Worker (`Analysis`), die Karte
//! in einem eigenen Thread; der UI-Thread setzt nur Ergebnisse ein.

use std::{
    collections::{HashMap, HashSet},
    path::Path,
    sync::{
        atomic::{AtomicBool, AtomicUsize, Ordering},
        Arc, Condvar, Mutex,
    },
};

use anyhow::{Context, Result};
use media_sorter_lib::{
    catalog::{Catalog, MediaId, NewFace, Task},
    faces::{self, FaceModels},
    geo::Geocoder,
    maptiles::{self, Cluster, MapView, TileFetcher},

    semantic::{self, ClipModel},
    thumbnails,
};
use slint::{ComponentHandle, Image, ModelRc, SharedString, VecModel};

use super::{
    loader::{self, Buffer},
    model::Source,
    tasks::{self, Command, Status},
    with_controller, Controller,
};
use crate::{Discover, Library, MainWindow, MapMarker, Nav, Organize, PersonCard, PlaceRow};

pub const MAP_SETTING: &str = "map.online";
pub const FACES_SETTING: &str = "faces.enabled";
/// Gesichtserkennung abgeschaltet (Nutzer 2026-12-10): läuft nie, egal was gespeichert ist.
/// shortcut: Code (faces.rs, Personen-Ansicht) bleibt vorerst drin; bei Bedarf ganz entfernen.
const FACES_ENABLED: bool = false;
pub const SEMANTIC_SETTING: &str = "semantic.enabled";
/// Orte bestimmen (offline); Standard an, deshalb nur "0" = aus.
pub const GEO_SETTING: &str = "geo.enabled";

const GEO_BATCH: usize = 200;
/// Clusterradius der Karten-Markierungen (logische Pixel).
const MARKER_RADIUS: f64 = 34.0;
/// shortcut: Clustern ist quadratisch – höchstens so viele unbenannte Gesichter (beste zuerst);
/// bei sehr großen Bibliotheken auf inkrementelles Zuordnen (`faces::PersonIndex`) umstellen.
const MAX_UNNAMED_FACES: usize = 4000;
const MAX_GROUPS: usize = 120;
/// Kantenlänge der runden Ausschnitte (Pixel): Gesichter, Karten-Markierungen.
const FACE_EDGE: u32 = 232;
const MARKER_EDGE: u32 = 112;

fn ui(f: impl FnOnce(&Controller) + Send + 'static) {
    let _ = slint::invoke_from_event_loop(move || with_controller(|c| f(c)));
}

fn status(label: &str, detail: String, done: usize, total: usize) {
    let status = Status { label: label.to_owned(), detail, done, total };
    ui(move |c| c.set_task(Some(status)));
}

fn enabled(catalog: &Catalog, key: &str) -> bool {
    catalog.setting(key).ok().flatten().is_some_and(|v| v == "1")
}

// ---------------------------------------------------------------------------------------------
// Hintergrund-Analysen (Katalog-Worker)
// ---------------------------------------------------------------------------------------------

#[derive(Default)]
pub struct Analysis {
    geocoder: Option<Geocoder>,
    faces: Option<FaceModels>,
    /// Modell nicht ladbar → in dieser Sitzung nicht erneut versuchen.
    faces_failed: bool,
    semantic_failed: bool,
    /// Fortschritt der laufenden Phase (Label, erledigt).
    phase: &'static str,
    done: usize,
    /// Neue Gesichter → Personen-Übersicht neu senden, sobald die Erkennung ruht.
    people_dirty: bool,
}

impl Analysis {
    /// Eine Portion Arbeit; `false` = alles erledigt (oder nicht erlaubt).
    pub fn batch(&mut self, catalog: &Catalog, cancel: &AtomicBool, thumb_dir: Option<&Path>) -> bool {
        let geo_on = catalog.setting(GEO_SETTING).ok().flatten().is_none_or(|v| v != "0");
        let worked = (geo_on && self.geo(catalog).unwrap_or_else(|error| self.failed("Orte", error)))
            || (FACES_ENABLED && enabled(catalog, FACES_SETTING)
                && self.faces(catalog, cancel).unwrap_or_else(|error| self.failed("Gesichter", error)));
        if worked {
            return true;
        }
        if self.people_dirty {
            self.people_dirty = false;
            send_people(catalog);
        }
        if enabled(catalog, SEMANTIC_SETTING)
            && self.semantic(catalog, cancel, thumb_dir).unwrap_or_else(|error| self.failed("Inhalt", error))
        {
            return true;
        }
        if self.done > 0 {
            self.done = 0;
            self.phase = "";
            ui(|c| c.set_task(None));
        }
        false
    }

    fn failed(&mut self, what: &str, error: anyhow::Error) -> bool {
        let message = format!("{what}: {error:#}");
        eprintln!("{message}");
        ui(move |c| c.set_error(&message));
        false
    }

    fn progress(&mut self, label: &'static str, detail: &str, count: usize, pending: usize) {
        if self.phase != label {
            self.phase = label;
            self.done = 0;
        }
        self.done += count;
        status(label, detail.to_owned(), self.done, self.done + pending);
    }

    fn geo(&mut self, catalog: &Catalog) -> Result<bool> {
        let pending = catalog.pending(Task::Geo, GEO_BATCH)?;
        if pending.is_empty() {
            return Ok(false);
        }
        let geocoder = match self.geocoder {
            Some(geocoder) => geocoder,
            None => *self.geocoder.insert(Geocoder::new()?),
        };
        let ids: Vec<MediaId> = pending.iter().map(|(id, _)| *id).collect();
        let items = catalog.load_many(&ids)?;
        catalog.transaction(|catalog| {
            for item in &items {
                let place = item.record.location.as_ref().and_then(|gps| geocoder.lookup(gps.latitude, gps.longitude));
                match place {
                    Some(place) => {
                        let city = Some(place.city.as_str()).filter(|city| !city.is_empty());
                        catalog.set_place(item.id, city, Some(&place.country))?;
                    }
                    None => catalog.mark_done(item.id, Task::Geo)?,
                }
            }
            Ok(())
        })?;
        let items = catalog.load_many(&ids)?;
        ui(move |c| c.apply_changes(items, Vec::new()));
        let left = catalog.pending_count(Task::Geo)?;
        self.progress("Orte werden erkannt", "Orte", ids.len(), left);
        Ok(true)
    }

    fn faces(&mut self, catalog: &Catalog, cancel: &AtomicBool) -> Result<bool> {
        if self.faces_failed {
            return Ok(false);
        }
        let workers = media_sorter_lib::background_workers();
        let pending = catalog.pending(Task::Faces, workers)?;
        if pending.is_empty() {
            return Ok(false);
        }
        if self.faces.is_none() {
            let dir = faces::default_models_dir()?;
            if !faces::models_present(&dir) {
                // Zustimmung liegt vor (Einstellung) – Modelle einmalig laden.
                let mut progress = |done: u64, total: u64| download_status("Gesichtserkennung wird geladen", done, total);
                if let Err(error) = faces::download_to(&dir, cancel, &mut progress) {
                    if cancel.load(Ordering::Relaxed) {
                        return Ok(false);
                    }
                    self.faces_failed = true;
                    return Err(error.context("Modelle konnten nicht geladen werden"));
                }
            }
            match FaceModels::load_from(&dir, workers) {
                Ok(models) => self.faces = Some(models),
                Err(error) => {
                    self.faces_failed = true;
                    return Err(error);
                }
            }
        }
        let Some(models) = self.faces.as_mut() else { return Ok(false) };
        // Dekodieren dominiert → parallel; Erkennung danach seriell (ONNX nutzt selbst alle Kerne).
        let images: Vec<Result<_>> = std::thread::scope(|scope| {
            let jobs: Vec<_> = pending
                .iter()
                .map(|(_, path)| {
                    scope.spawn(move || {
                        media_sorter_lib::lower_thread_priority();
                        faces::decode_oriented(path)
                    })
                })
                .collect();
            jobs.into_iter().map(|job| job.join().unwrap_or_else(|_| Err(anyhow::anyhow!("Dekodieren abgebrochen")))).collect()
        });
        let mut ids = Vec::new();
        for ((id, path), image) in pending.into_iter().zip(images) {
            if cancel.load(Ordering::Relaxed) {
                break;
            }
            match image.and_then(|image| models.analyze(&image)) {
                Ok(found) => {
                    let found: Vec<NewFace> = found
                        .into_iter()
                        .map(|f| NewFace { x: f.x, y: f.y, w: f.w, h: f.h, score: f.score, embedding: f.embedding })
                        .collect();
                    catalog.replace_faces(id, &found)?;
                }
                Err(error) => {
                    eprintln!("Gesichter in {}: {error:#}", path.display());
                    catalog.mark_done(id, Task::Faces)?;
                }
            }
            ids.push(id);
        }
        let items = catalog.load_many(&ids)?;
        ui(move |c| c.apply_changes(items, Vec::new()));
        self.people_dirty = true;
        let left = catalog.pending_count(Task::Faces)?;
        self.progress("Gesichter werden erkannt", "Personen", ids.len(), left);
        Ok(true)
    }

    fn semantic(&mut self, catalog: &Catalog, cancel: &AtomicBool, thumb_dir: Option<&Path>) -> Result<bool> {
        if self.semantic_failed {
            return Ok(false);
        }
        let workers = media_sorter_lib::background_workers();
        let pending = catalog.pending(Task::Semantic, 2 * workers)?;
        if pending.is_empty() {
            return Ok(false);
        }
        let dir = semantic::default_model_dir().context("Kein Datenordner gefunden")?;
        if !semantic::is_downloaded(&dir) {
            let mut progress = |done: u64, total: u64| download_status("Inhaltssuche wird geladen", done, total);
            if let Err(error) = semantic::download_with_cancel(&dir, cancel, &mut progress) {
                if cancel.load(Ordering::Relaxed) {
                    return Ok(false);
                }
                self.semantic_failed = true;
                return Err(error.context("Modell konnte nicht geladen werden"));
            }
        }
        let model = clip_model().inspect_err(|_| self.semantic_failed = true)?;
        // Vorschau laden/skalieren parallel; die Sitzung selbst ist gesperrt (ClipModel).
        let next = AtomicUsize::new(0);
        let (pending, next, model) = (&pending, &next, &*model);
        let vectors: Vec<_> = std::thread::scope(|scope| {
            let jobs: Vec<_> = (0..workers.min(pending.len()))
                .map(|_| {
                    scope.spawn(move || {
                        media_sorter_lib::lower_thread_priority();
                        let mut done = Vec::new();
                        while let Some((id, path)) = pending.get(next.fetch_add(1, Ordering::Relaxed)) {
                            if cancel.load(Ordering::Relaxed) {
                                break;
                            }
                            // Raster-Vorschau (480 px, gecacht, auch RAW/HEIC) reicht für 224 px Modell-Eingabe.
                            let vector = thumbnails::cached_thumbnail(path, thumb_dir, loader::GRID_EDGE)
                                .ok()
                                .filter(|pixels| !pixels.has_alpha)
                                .map(|pixels| model.embed_rgb(pixels.width, pixels.height, pixels.data))
                                .unwrap_or_else(|| model.embed_file(path));
                            done.push((*id, path, vector));
                        }
                        done
                    })
                })
                .collect();
            jobs.into_iter().flat_map(|job| job.join().unwrap_or_default()).collect()
        });
        let mut count = 0;
        for (id, path, vector) in vectors {
            match vector {
                Ok(vector) => catalog.set_embedding(id, semantic::MODEL_ID, &vector)?,
                Err(error) => {
                    eprintln!("Inhalt von {}: {error:#}", path.display());
                    catalog.mark_done(id, Task::Semantic)?;
                }
            }
            count += 1;
        }
        embeddings_changed();
        ui(|c| c.embeddings_ready());
        let left = catalog.pending_count(Task::Semantic)?;
        self.progress("Fotos werden durchsucht", "Inhaltssuche", count, left);
        Ok(true)
    }
}

fn download_status(label: &'static str, done: u64, total: u64) {
    const MB: u64 = 1_000_000;
    status(label, format!("{} / {} MB", done / MB, total / MB), (done / MB) as usize, (total / MB).max(1) as usize);
}

// ---------------------------------------------------------------------------------------------
// Inhaltssuche
// ---------------------------------------------------------------------------------------------

static CLIP: Mutex<Option<Arc<ClipModel>>> = Mutex::new(None);
type Embeddings = Arc<Vec<(MediaId, Vec<f32>)>>;
static EMBEDDINGS: Mutex<Option<Embeddings>> = Mutex::new(None);

/// Ein Modell für Worker (Bild) und Suche (Text); ort-Umgebung über `faces::ort_environment`.
fn clip_model() -> Result<Arc<ClipModel>> {
    let mut clip = CLIP.lock().unwrap_or_else(|e| e.into_inner());
    if let Some(model) = clip.as_ref() {
        return Ok(model.clone());
    }
    let dir = semantic::default_model_dir().context("Kein Datenordner gefunden")?;
    let model = Arc::new(ClipModel::open_with_threads(&dir, media_sorter_lib::background_workers())?);
    *clip = Some(model.clone());
    Ok(model)
}

fn embeddings_changed() {
    *EMBEDDINGS.lock().unwrap_or_else(|e| e.into_inner()) = None;
}

/// Ähnlichkeit je Medium für `inhalt:<text>` (läuft im Ansichts-Thread). Ohne Zustimmung
/// oder Modell: keine Treffer.
pub(super) fn rank(text: &str, enabled: bool) -> HashMap<MediaId, f32> {
    if !enabled || !ClipModel::available() {
        return HashMap::new();
    }
    let ranked = || -> Result<HashMap<MediaId, f32>> {
        let model = clip_model()?;
        let query = model.embed_text(text)?;
        let items = {
            let mut cache = EMBEDDINGS.lock().unwrap_or_else(|e| e.into_inner());
            match cache.as_ref() {
                Some(items) => items.clone(),
                None => cache.insert(Arc::new(tasks::open_catalog()?.embeddings(semantic::MODEL_ID)?)).clone(),
            }
        };
        let hits = semantic::rank(&query, &items, -1.0);
        Ok(semantic::relevant(hits).into_iter().collect())
    };
    ranked().unwrap_or_else(|error| {
        eprintln!("Inhaltssuche: {error:#}");
        HashMap::new()
    })
}

// ---------------------------------------------------------------------------------------------
// Personen (Worker)
// ---------------------------------------------------------------------------------------------

pub enum PeopleOp {
    Load,
    /// Person umbenennen (`person`) bzw. unbenannte Gesichter `faces` benennen.
    /// Gibt es den Namen schon, wird zusammengeführt.
    Name { person: Option<i64>, faces: Vec<i64>, name: String },
    /// Gesichter der Person (bzw. der Gruppe `faces`) auf diesen Medien entfernen.
    Remove { person: Option<i64>, faces: Vec<i64>, media: Vec<MediaId> },
}

/// Person oder unbenannte Gruppe für die Übersicht.
#[derive(Clone, Debug, Default)]
pub struct PersonData {
    pub id: i64,
    pub name: String,
    pub faces: Vec<i64>,
    pub media: Vec<MediaId>,
    /// Medium und Gesichtsrahmen (x, y, w, h relativ) des Titelbilds.
    pub cover: Option<(MediaId, [f32; 4])>,
}

pub(super) fn people_command(catalog: &Catalog, op: PeopleOp) -> Result<()> {
    let faces = catalog.all_faces()?;
    let media_of = |pick: &dyn Fn(&media_sorter_lib::catalog::FaceRow) -> bool| -> Vec<MediaId> {
        let set: HashSet<MediaId> = faces.iter().filter(|f| pick(f)).map(|f| f.media_id).collect();
        set.into_iter().collect()
    };
    let affected = match op {
        PeopleOp::Load => Vec::new(),
        PeopleOp::Name { person, faces: ids, name } => {
            let name = name.trim().to_owned();
            let existing = catalog
                .persons()?
                .into_iter()
                .find(|p| p.name.to_lowercase() == name.to_lowercase() && Some(p.id) != person)
                .map(|p| p.id);
            match person {
                Some(person) => {
                    let affected = media_of(&|f| f.person_id == Some(person));
                    match existing {
                        Some(target) => catalog.merge_persons(target, &[person])?,
                        None => catalog.rename_person(person, &name)?,
                    }
                    affected
                }
                None => {
                    let target = match existing {
                        Some(target) => target,
                        None => catalog.create_person(&name)?,
                    };
                    catalog.assign_faces(&ids, Some(target), true)?;
                    media_of(&|f| ids.contains(&f.id))
                }
            }
        }
        PeopleOp::Remove { person, faces: group, media } => {
            let wrong: Vec<i64> = faces
                .iter()
                .filter(|f| media.contains(&f.media_id))
                .filter(|f| match person {
                    Some(person) => f.person_id == Some(person),
                    None => group.contains(&f.id),
                })
                .map(|f| f.id)
                .collect();
            if person.is_some() {
                catalog.assign_faces(&wrong, None, false)?;
            }
            // Falsches Gesicht nicht wieder als unbenannte Gruppe vorschlagen.
            catalog.set_faces_ignored(&wrong, true)?;
            media
        }
    };
    if !affected.is_empty() {
        let items = catalog.load_many(&affected)?;
        ui(move |c| c.apply_changes(items, Vec::new()));
    }
    send_people(catalog);
    Ok(())
}

fn send_people(catalog: &Catalog) {
    match people_data(catalog) {
        Ok((people, unnamed, summary)) => ui(move |c| c.set_people(people, unnamed, summary)),
        Err(error) => eprintln!("Personen: {error:#}"),
    }
}

fn people_data(catalog: &Catalog) -> Result<(Vec<PersonData>, Vec<PersonData>, String)> {
    let faces: Vec<_> = catalog.all_faces()?.into_iter().filter(|f| !f.ignored).collect();
    let by_id: HashMap<i64, &media_sorter_lib::catalog::FaceRow> = faces.iter().map(|f| (f.id, f)).collect();
    let cover = |ids: &[i64], preferred: Option<i64>| {
        preferred
            .and_then(|id| by_id.get(&id))
            .or_else(|| ids.iter().filter_map(|id| by_id.get(id)).max_by(|a, b| a.score.total_cmp(&b.score)))
            .map(|f| (f.media_id, [f.x, f.y, f.w, f.h]))
    };
    let distinct = |ids: &[i64]| {
        let set: HashSet<MediaId> = ids.iter().filter_map(|id| by_id.get(id)).map(|f| f.media_id).collect();
        let mut media: Vec<MediaId> = set.into_iter().collect();
        media.sort_unstable();
        media
    };

    let mut people = Vec::new();
    for person in catalog.persons()?.into_iter().filter(|p| !p.hidden) {
        let ids: Vec<i64> = faces.iter().filter(|f| f.person_id == Some(person.id)).map(|f| f.id).collect();
        people.push(PersonData {
            id: person.id,
            name: person.name,
            media: distinct(&ids),
            cover: cover(&ids, person.cover_face),
            faces: ids,
        });
    }

    let mut loose: Vec<_> = faces.iter().filter(|f| f.person_id.is_none()).collect();
    loose.sort_by(|a, b| b.score.total_cmp(&a.score));
    loose.truncate(MAX_UNNAMED_FACES);
    let embeddings: Vec<(i64, Vec<f32>)> = loose.iter().map(|f| (f.id, f.embedding.clone())).collect();
    let mut groups = faces::cluster(&embeddings, faces::MATCH_THRESHOLD);
    groups.sort_by_key(|group| std::cmp::Reverse(group.len()));
    let unnamed: Vec<PersonData> = groups
        .into_iter()
        .take(MAX_GROUPS)
        .enumerate()
        .map(|(index, ids)| PersonData {
            id: -(index as i64) - 1,
            name: String::new(),
            media: distinct(&ids),
            cover: cover(&ids, None),
            faces: ids,
        })
        .collect();

    let photos: HashSet<MediaId> = faces.iter().map(|f| f.media_id).collect();
    let summary = format!(
        "{} auf {} · {} · {} – zum Benennen auf den Stift klicken, gleicher Name führt zusammen.",
        count(faces.len(), "Gesicht", "Gesichter"),
        count(photos.len(), "Foto", "Fotos"),
        count(people.len(), "Person", "Personen"),
        count(unnamed.len(), "unbenannte Gruppe", "unbenannte Gruppen"),
    );
    Ok((people, unnamed, summary))
}

fn count(n: usize, one: &str, many: &str) -> String {
    format!("{n} {}", if n == 1 { one } else { many })
}

// ---------------------------------------------------------------------------------------------
// Karte (eigener Thread, nur der neueste Auftrag zählt)
// ---------------------------------------------------------------------------------------------

struct MapJob {
    generation: u64,
    view: MapView,
    shift: (f32, f32),
    points: Vec<(i64, f64, f64)>,
    online: bool,
}

type MapSlot = Arc<(Mutex<Option<MapJob>>, Condvar)>;

fn start_map_thread() -> MapSlot {
    let slot: MapSlot = Arc::default();
    let worker = slot.clone();
    let spawned = std::thread::Builder::new().name("karte".into()).spawn(move || {
        let fetcher = TileFetcher::new();
        loop {
            let job = {
                let (lock, ready) = &*worker;
                let mut guard = lock.lock().unwrap_or_else(|e| e.into_inner());
                loop {
                    if let Some(job) = guard.take() {
                        break job;
                    }
                    guard = ready.wait(guard).unwrap_or_else(|e| e.into_inner());
                }
            };
            // Erst sofort aus dem Cache, dann (mit Zustimmung) mit nachgeladenen Kacheln.
            let passes: &[bool] = if job.online { &[false, true] } else { &[false] };
            for &network in passes {
                if network && worker.0.lock().is_ok_and(|next| next.is_some()) {
                    break; // schon ein neuerer Auftrag da
                }
                fetcher.set_network_enabled(network);
                let v = job.view;
                let image = maptiles::render_map(&fetcher, v.center_lat, v.center_lon, v.zoom, v.width, v.height);
                let clusters =
                    maptiles::cluster_markers(&job.points, v.zoom, v.center_lat, v.center_lon, v.width, v.height, MARKER_RADIUS);
                let offline = network && fetcher.is_offline();
                let buffer = image.ok().map(Buffer::from_pixels);
                let (generation, view, shift, last) = (job.generation, job.view, job.shift, network || !job.online);
                ui(move |c| c.map_ready(generation, view, shift, buffer, clusters, offline, last));
            }
        }
    });
    if let Err(error) = spawned {
        eprintln!("Karte nicht verfügbar: {error}");
    }
    slot
}

// ---------------------------------------------------------------------------------------------
// UI-Zustand und Controller
// ---------------------------------------------------------------------------------------------

#[derive(Default)]
pub struct DiscoverState {
    /// Seitenleiste „Orte“: Schlüssel (Index) → (Land, Stadt).
    place_keys: Vec<(String, Option<String>)>,
    expanded: HashSet<String>,
    people: Vec<PersonData>,
    unnamed: Vec<PersonData>,
    /// Gesichter der gerade angezeigten unbenannten Gruppe.
    open_group: Vec<i64>,
    map_size: (u32, u32),
    /// Ansicht des angezeigten Kartenbilds.
    shown: Option<MapView>,
    generation: u64,
    applied: u64,
    clusters: Vec<Cluster>,
    map_slot: Option<MapSlot>,
    asked_semantic: bool,
}

impl DiscoverState {
    pub fn place_source(&self, key: i32) -> Option<Source> {
        let (country, city) = self.place_keys.get(usize::try_from(key).ok()?)?;
        Some(Source::Place(country.clone(), city.clone()))
    }
}

pub(super) fn connect(window: &MainWindow) {
    let d = window.global::<Discover>();
    d.on_toggle_country(|key| with_controller(|c| c.toggle_country(key)));
    d.on_map_resize(|w, h| with_controller(|c| c.map_resize(w, h)));
    d.on_map_pan(|| with_controller(|c| c.map_move(None)));
    d.on_map_zoom(|delta, x, y| with_controller(|c| c.map_move(Some((delta as f64, x as f64, y as f64)))));
    d.on_map_fit(|| with_controller(|c| c.map_fit()));
    d.on_map_open(|key| with_controller(|c| c.map_open(key)));
    d.on_open_person(|id| with_controller(|c| c.open_person(id)));
    d.on_name_person(|id, name| with_controller(|c| c.name_person(id, &name)));
    d.on_remove_from_person(|| with_controller(|c| c.remove_from_person()));
    d.on_ask_consent(|kind| with_controller(|c| c.ask_consent(kind)));
    d.on_consent_given(|kind| with_controller(|c| c.consent_given(kind)));
    d.on_set_feature(|kind, on| with_controller(|c| c.set_feature(kind, on)));
}

/// Runder Ausschnitt (RGBA, außen transparent) – der Software-Renderer schneidet Bilder
/// nicht rund zu. `face` = Gesichtsrahmen (relativ) → Quadrat um das Gesicht, sonst die Mitte.
fn round_crop(image: &Image, face: Option<[f32; 4]>, edge: u32) -> Option<Image> {
    let buffer = image.to_rgba8()?;
    let (w, h) = (buffer.width() as f32, buffer.height() as f32);
    let source = image::RgbaImage::from_raw(buffer.width(), buffer.height(), buffer.as_bytes().to_vec())?;
    let (cx, cy, side) = match face {
        Some([x, y, fw, fh]) => ((x + fw / 2.0) * w, (y + fh / 2.0) * h, (fw * w).max(fh * h) * 1.8),
        None => (w / 2.0, h / 2.0, w.min(h)),
    };
    // Sehr schmale Panoramen haben Vorschaubilder unter 8 px Höhe.
    let side = side.max(8.0).min(w.min(h)).max(1.0);
    let left = (cx - side / 2.0).min(w - side).max(0.0) as u32;
    let top = (cy - side / 2.0).min(h - side).max(0.0) as u32;
    let crop = image::imageops::crop_imm(&source, left, top, side as u32, side as u32).to_image();
    let mut round = image::imageops::resize(&crop, edge, edge, image::imageops::FilterType::Triangle);
    let r = edge as f32 / 2.0;
    for (x, y, pixel) in round.enumerate_pixels_mut() {
        let d = ((x as f32 + 0.5 - r).powi(2) + (y as f32 + 0.5 - r).powi(2)).sqrt();
        // 1 px weicher Rand gegen Treppenstufen
        pixel.0[3] = (pixel.0[3] as f32 * (r - d).clamp(0.0, 1.0)) as u8;
    }
    let buffer = slint::SharedPixelBuffer::<slint::Rgba8Pixel>::clone_from_slice(round.as_raw(), edge, edge);
    Some(Image::from_rgba8(buffer))
}

fn feature_key(kind: i32) -> &'static str {
    match kind {
        1 => MAP_SETTING,
        2 => FACES_SETTING,
        4 => GEO_SETTING,
        _ => SEMANTIC_SETTING,
    }
}

fn size_text(bytes: u64) -> String {
    format!("{} MB", (bytes + 500_000) / 1_000_000)
}

impl Controller {
    fn setting_on(&self, key: &str) -> bool {
        self.catalog.as_ref().is_some_and(|catalog| enabled(catalog, key))
    }

    pub(super) fn discover_init(&self) {
        let faces_on = FACES_ENABLED && self.setting_on(FACES_SETTING);
        let semantic_on = self.setting_on(SEMANTIC_SETTING);
        self.state.borrow_mut().semantic_on = semantic_on;
        if let Some(window) = self.window() {
            let d = window.global::<Discover>();
            d.set_map_online(self.setting_on(MAP_SETTING));
            d.set_geo_on(self.catalog.as_ref().and_then(|c| c.setting(GEO_SETTING).ok().flatten()).is_none_or(|v| v != "0"));
            d.set_faces_on(faces_on);
            d.set_semantic_on(semantic_on);
            d.set_faces_status("Gesichter werden geladen …".into());
        }
        if faces_on {
            self.tasks.send(Command::People(PeopleOp::Load));
        }
    }

    // ---- Orte ----

    pub(super) fn update_places(&self) {
        let (rows, gps, active) = {
            let mut state = self.state.borrow_mut();
            let mut gps = 0;
            let mut countries: HashMap<&str, (usize, HashMap<&str, usize>)> = HashMap::new();
            let items = state.model.snapshot();
            for item in items.iter() {
                gps += item.media.has_gps() as usize;
                if let Some(country) = item.media.country.as_deref() {
                    let entry = countries.entry(country).or_default();
                    entry.0 += 1;
                    if let Some(city) = item.media.place.as_deref() {
                        *entry.1.entry(city).or_default() += 1;
                    }
                }
            }
            let mut countries: Vec<_> = countries.into_iter().collect();
            countries.sort_by(|a, b| b.1 .0.cmp(&a.1 .0).then_with(|| a.0.cmp(b.0)));
            let mut keys = Vec::new();
            let mut rows = Vec::new();
            for (country, (count, cities)) in countries {
                let expanded = state.discover.expanded.contains(country);
                rows.push(PlaceRow { header: true, label: country.into(), count: count as i32, key: keys.len() as i32, expanded });
                keys.push((country.to_owned(), None));
                if expanded {
                    let mut cities: Vec<_> = cities.into_iter().collect();
                    cities.sort_by(|a, b| b.1.cmp(&a.1).then_with(|| a.0.cmp(b.0)));
                    for (city, count) in cities {
                        rows.push(PlaceRow { header: false, label: city.into(), count: count as i32, key: keys.len() as i32, expanded: false });
                        keys.push((country.to_owned(), Some(city.to_owned())));
                    }
                }
            }
            // Markierung folgt dem gewählten Ort, auch wenn sich die Reihenfolge ändert.
            let active = match &state.source {
                Source::Place(country, city) => keys.iter().position(|(k, c)| k == country && c == city),
                _ => None,
            };
            state.discover.place_keys = keys;
            (rows, gps, active)
        };
        let Some(window) = self.window() else { return };
        let d = window.global::<Discover>();
        d.set_place_count(gps as i32);
        d.set_places(ModelRc::new(VecModel::from(rows)));
        if let Some(index) = active {
            window.global::<Nav>().set_folder_id(index as i32);
        }
    }

    fn toggle_country(&self, key: i32) {
        {
            let mut state = self.state.borrow_mut();
            let Some((country, _)) = state.discover.place_keys.get(key as usize).cloned() else { return };
            if !state.discover.expanded.remove(&country) {
                state.discover.expanded.insert(country);
            }
        }
        self.update_places();
    }

    /// Nach einem Wechsel in der Seitenleiste.
    pub(super) fn discover_selected(&self) {
        let source = self.state.borrow().source.clone();
        if let Some(window) = self.window() {
            let in_person = matches!(source, Source::Person(_))
                || (matches!(source, Source::Pick(..)) && window.global::<Nav>().get_source() == 14);
            window.global::<Discover>().set_in_person(in_person);
        }
        match source {
            Source::Map => self.map_render(None),
            Source::People => self.render_people(),
            _ => {}
        }
    }

    fn show_source(&self, nav: i32, folder: i32, source: Source) {
        self.state.borrow_mut().source = source;
        if let Some(window) = self.window() {
            let n = window.global::<Nav>();
            n.set_source(nav);
            n.set_folder_id(folder);
            window.global::<Organize>().set_in_album(false);
        }
        self.clear_selection();
        self.update_title();
        self.refresh_view(false);
        self.discover_selected();
    }

    pub(super) fn discover_thumb_loaded(&self, id: MediaId) {
        let (people, map) = {
            let state = self.state.borrow();
            let d = &state.discover;
            let covered = |list: &[PersonData]| list.iter().any(|p| p.cover.is_some_and(|(m, _)| m == id));
            (
                state.source == Source::People && (covered(&d.people) || covered(&d.unnamed)),
                state.source == Source::Map && d.clusters.iter().any(|c| c.ids.first() == Some(&id)),
            )
        };
        if people {
            self.render_people();
        }
        if map {
            self.render_markers();
        }
    }

    /// Vorschaubild aus dem Cache (oder Laden anstoßen).
    fn thumb(&self, id: MediaId) -> Option<Image> {
        let mut state = self.state.borrow_mut();
        let state = &mut *state;
        let item = state.model.item(state.model.index_of(id)?)?;
        super::files::request_thumb(
            &self.loader,
            &mut state.thumbs,
            &mut state.pending_thumbs,
            &state.failed,
            (id, loader::edits_of(item)),
            &item.media.path,
            item.is_video(),
        )
    }

    // ---- Karte ----

    fn map_points(&self) -> Vec<(i64, f64, f64)> {
        let state = self.state.borrow();
        state
            .model
            .snapshot()
            .iter()
            .filter_map(|item| item.media.record.location.as_ref().map(|gps| (item.media.id, gps.latitude, gps.longitude)))
            .collect()
    }

    fn map_resize(&self, width: f32, height: f32) {
        let size = (width.max(1.0) as u32, height.max(1.0) as u32);
        {
            let mut state = self.state.borrow_mut();
            if state.discover.map_size == size {
                return;
            }
            state.discover.map_size = size;
            if let Some(view) = state.discover.shown.as_mut() {
                // Mitte bleibt, nur die Größe ändert sich.
                *view = MapView::new(view.center_lat, view.center_lon, view.zoom, size.0, size.1);
            }
        }
        self.map_move(None);
    }

    fn map_fit(&self) {
        self.state.borrow_mut().discover.shown = None;
        self.map_render(None);
    }

    /// Ziehen beendet (`None`) oder Zoom um `delta` an (x, y): neue Ansicht relativ zum angezeigten Bild.
    fn map_move(&self, zoom: Option<(f64, f64, f64)>) {
        let Some(window) = self.window() else { return };
        let d = window.global::<Discover>();
        let shift = (d.get_shift_x(), d.get_shift_y());
        let Some(shown) = self.state.borrow().discover.shown else { return self.map_render(None) };
        let mut view = shown.panned(-shift.0 as f64, -shift.1 as f64);
        if let Some((delta, x, y)) = zoom {
            view = view.zoomed_at(delta, x, y);
        }
        self.map_render(Some((view, shift)));
    }

    fn map_render(&self, target: Option<(MapView, (f32, f32))>) {
        let Some(window) = self.window() else { return };
        {
            let state = self.state.borrow();
            if state.source != Source::Map {
                return;
            }
            if target.is_none() && state.discover.shown.is_some() {
                // Erneut geöffnet: letzte Ansicht behalten.
                drop(state);
                return self.map_move(None);
            }
        }
        let points = self.map_points();
        let online = window.global::<Discover>().get_map_online();
        let mut state = self.state.borrow_mut();
        let d = &mut state.discover;
        let (width, height) = d.map_size;
        if width <= 1 || height <= 1 {
            return;
        }
        let (view, shift) = match target {
            Some(target) => target,
            None => {
                let latlon: Vec<(f64, f64)> = points.iter().map(|&(_, lat, lon)| (lat, lon)).collect();
                let (lat, lon, zoom) = maptiles::fit_bounds(&latlon, width, height);
                window.global::<Discover>().set_shift_x(0.0);
                window.global::<Discover>().set_shift_y(0.0);
                (MapView::new(lat, lon, zoom, width, height), (0.0, 0.0))
            }
        };
        d.generation += 1;
        let job = MapJob { generation: d.generation, view, shift, points, online };
        let slot = d.map_slot.get_or_insert_with(start_map_thread).clone();
        drop(state);
        window.global::<Discover>().set_map_busy(true);
        let (lock, ready) = &*slot;
        *lock.lock().unwrap_or_else(|e| e.into_inner()) = Some(job);
        ready.notify_one();
    }

    #[allow(clippy::too_many_arguments)]
    fn map_ready(
        &self,
        generation: u64,
        view: MapView,
        shift: (f32, f32),
        buffer: Option<Buffer>,
        clusters: Vec<Cluster>,
        offline: bool,
        last: bool,
    ) {
        let Some(window) = self.window() else { return };
        let d = window.global::<Discover>();
        {
            let mut state = self.state.borrow_mut();
            let s = &mut state.discover;
            if generation != s.generation {
                return;
            }
            if s.applied != generation {
                s.applied = generation;
                s.shown = Some(view);
                d.set_shift_x(d.get_shift_x() - shift.0);
                d.set_shift_y(d.get_shift_y() - shift.1);
            }
            s.clusters = clusters;
        }
        if let Some(buffer) = buffer {
            d.set_map(buffer.into_image());
        }
        d.set_map_offline(offline);
        if last {
            d.set_map_busy(false);
        }
        self.render_markers();
    }

    fn render_markers(&self) {
        let clusters = self.state.borrow().discover.clusters.clone();
        let markers: Vec<MapMarker> = clusters
            .iter()
            .enumerate()
            .map(|(key, cluster)| MapMarker {
                x: cluster.x_px as f32,
                y: cluster.y_px as f32,
                count: cluster.ids.len() as i32,
                key: key as i32,
                thumb: cluster
                    .ids
                    .first()
                    .and_then(|&id| self.thumb(id))
                    .and_then(|image| round_crop(&image, None, MARKER_EDGE))
                    .unwrap_or_default(),
            })
            .collect();
        if let Some(window) = self.window() {
            window.global::<Discover>().set_markers(ModelRc::new(VecModel::from(markers)));
        }
    }

    fn map_open(&self, key: i32) {
        let (ids, title) = {
            let state = self.state.borrow();
            let Some(cluster) = state.discover.clusters.get(key as usize) else { return };
            let mut places: HashMap<String, usize> = HashMap::new();
            for id in &cluster.ids {
                if let Some(place) = state.model.index_of(*id).and_then(|i| state.model.item(i)).and_then(super::timeline::place_of) {
                    *places.entry(place).or_default() += 1;
                }
            }
            let others = places.len().saturating_sub(1);
            let mut place = places.into_iter().max_by_key(|(_, n)| *n).map_or_else(|| "Kartenausschnitt".to_owned(), |(p, _)| p);
            if others > 0 {
                place += &format!(" + {others} {}", if others == 1 { "weiterer Ort" } else { "weitere Orte" });
            }
            let ids: HashSet<MediaId> = cluster.ids.iter().copied().collect();
            (ids, place)
        };
        self.show_source(15, -1, Source::Pick(Arc::new(ids), title));
    }

    // ---- Personen ----

    pub(super) fn set_people(&self, people: Vec<PersonData>, unnamed: Vec<PersonData>, summary: String) {
        let names: HashMap<i64, String> = people.iter().map(|p| (p.id, p.name.clone())).collect();
        let changed = {
            let mut state = self.state.borrow_mut();
            let changed = *state.person_names != names;
            state.person_names = Arc::new(names);
            state.discover.people = people;
            state.discover.unnamed = unnamed;
            changed
        };
        if let Some(window) = self.window() {
            window.global::<Discover>().set_faces_status(summary.into());
        }
        self.render_people();
        if changed {
            self.update_title();
            self.refresh_view(true);
        }
    }

    fn render_people(&self) {
        let (people, unnamed) = {
            let state = self.state.borrow();
            (state.discover.people.clone(), state.discover.unnamed.clone())
        };
        let cards = |list: &[PersonData]| -> Vec<PersonCard> {
            list.iter()
                .map(|p| {
                    let face = p.cover.and_then(|(media, rect)| {
                        self.thumb(media).and_then(|image| round_crop(&image, Some(rect), FACE_EDGE))
                    });
                    PersonCard {
                        id: p.id as i32,
                        name: p.name.as_str().into(),
                        count: p.media.len() as i32,
                        loaded: face.is_some(),
                        face: face.unwrap_or_default(),
                    }
                })
                .collect()
        };
        let (people, unnamed) = (cards(&people), cards(&unnamed));
        if let Some(window) = self.window() {
            let d = window.global::<Discover>();
            d.set_people(ModelRc::new(VecModel::from(people)));
            d.set_unnamed(ModelRc::new(VecModel::from(unnamed)));
        }
    }

    fn open_person(&self, id: i32) {
        if id >= 0 {
            return self.show_source(13, id, Source::Person(id as i64));
        }
        let group = {
            let mut state = self.state.borrow_mut();
            let Some(group) = state.discover.unnamed.iter().find(|p| p.id == id as i64).cloned() else { return };
            state.discover.open_group = group.faces.clone();
            group
        };
        let title = format!("Unbenannt · {}", count(group.media.len(), "Foto", "Fotos"));
        self.show_source(14, id, Source::Pick(Arc::new(group.media.into_iter().collect()), title));
    }

    fn name_person(&self, id: i32, name: &str) {
        let name = name.trim();
        if name.is_empty() {
            return;
        }
        let op = if id >= 0 {
            PeopleOp::Name { person: Some(id as i64), faces: Vec::new(), name: name.to_owned() }
        } else {
            let state = self.state.borrow();
            let Some(group) = state.discover.unnamed.iter().find(|p| p.id == id as i64) else { return };
            PeopleOp::Name { person: None, faces: group.faces.clone(), name: name.to_owned() }
        };
        self.tasks.send(Command::People(op));
        self.notice(&format!("„{name}“ gespeichert"));
    }

    fn remove_from_person(&self) {
        let media = self.targets();
        if media.is_empty() {
            return;
        }
        let op = {
            let mut state = self.state.borrow_mut();
            match &mut state.source {
                Source::Person(id) => PeopleOp::Remove { person: Some(*id), faces: Vec::new(), media: media.clone() },
                Source::Pick(ids, _) => {
                    // Sofort aus der Gruppe nehmen (die Gruppe selbst ist ein fester Schnappschuss).
                    let mut rest = (**ids).clone();
                    rest.retain(|id| !media.contains(id));
                    *ids = Arc::new(rest);
                    PeopleOp::Remove { person: None, faces: state.discover.open_group.clone(), media: media.clone() }
                }
                _ => return,
            }
        };
        self.clear_selection();
        self.tasks.send(Command::People(op));
        self.refresh_view(true);
    }

    fn notice(&self, text: &str) {
        if let Some(window) = self.window() {
            window.global::<Library>().set_notice(text.into());
        }
    }

    // ---- Zustimmung ----

    /// Neue Vektoren: eine offene `inhalt:`-Suche neu ranken.
    fn embeddings_ready(&self) {
        let open = media_sorter_lib::search::parse(&self.state.borrow().query, chrono::Local::now().date_naive()).semantic.is_some();
        if open {
            self.refresh_view(true);
        }
    }

    /// Sucht die Anfrage mit `inhalt:` ohne Zustimmung: einmal pro Sitzung nachfragen.
    pub(super) fn check_semantic_consent(&self) {
        let ask = {
            let mut state = self.state.borrow_mut();
            let wants = media_sorter_lib::search::parse(&state.query, chrono::Local::now().date_naive()).semantic.is_some();
            let ask = wants && !state.semantic_on && !state.discover.asked_semantic;
            state.discover.asked_semantic |= ask;
            ask
        };
        if ask {
            self.ask_consent(3);
        }
    }

    fn ask_consent(&self, kind: i32) {
        let models = |present: bool, bytes: u64, from: &str| {
            if present {
                "Die Modelle liegen bereits auf diesem Gerät – es wird nichts heruntergeladen.".to_owned()
            } else {
                format!("Dafür wird einmalig ein Modell ({}) von {from} heruntergeladen.", size_text(bytes))
            }
        };
        let (title, text) = match kind {
            1 => (
                "Online-Karte erlauben?",
                "Für den Kartenhintergrund lädt MediaSorter Kartenkacheln von tile.openstreetmap.org. Der Server sieht \
                 dabei deine IP-Adresse und die angezeigten Kartenausschnitte. Kacheln werden auf diesem Gerät \
                 zwischengespeichert; Fotos und Orte verlassen den Rechner nicht."
                    .to_owned(),
            ),
            2 => {
                let present = faces::default_models_dir().is_ok_and(|dir| faces::models_present(&dir));
                let bytes = faces::MODELS.iter().map(|m| m.size).sum();
                (
                    "Gesichtserkennung aktivieren?",
                    format!(
                        "Gesichter werden offline auf diesem Gerät erkannt und zu Gruppen zusammengefasst. {}",
                        models(present, bytes, "GitHub/Hugging Face")
                    ),
                )
            }
            _ => {
                let present = ClipModel::available();
                (
                    "Inhaltssuche aktivieren?",
                    format!(
                        "Mit „inhalt:hund am strand“ findest du Fotos nach ihrem Inhalt. Die Analyse läuft offline auf \
                         diesem Gerät. {}",
                        models(present, semantic::download_size(), "Hugging Face")
                    ),
                )
            }
        };
        if let Some(window) = self.window() {
            let d = window.global::<Discover>();
            let organize = window.global::<Organize>();
            d.set_consent_return(if organize.get_dialog() == 13 { 13 } else { 0 });
            d.set_consent(kind);
            d.set_consent_title(title.into());
            d.set_consent_text(SharedString::from(text));
            // Die Tasten bleiben, wo sie sind: Die Frage kommt schon beim Tippen von „inhalt:h“.
            organize.set_dialog(12);
        }
    }

    /// Schalter in den Einstellungen. Einschalten braucht (außer bei Orten) erst die Zustimmung.
    fn set_feature(&self, kind: i32, on: bool) {
        if on {
            if kind == 4 {
                self.consent_given(4);
            } else {
                self.ask_consent(kind);
            }
            return;
        }
        if let Some(catalog) = &self.catalog {
            if let Err(error) = catalog.set_setting(feature_key(kind), "0") {
                self.set_error(&format!("Einstellung nicht gespeichert: {error:#}"));
            }
        }
        let Some(window) = self.window() else { return };
        let d = window.global::<Discover>();
        // Laufende Analysen prüfen die Einstellung vor jeder Portion und hören dann auf.
        match kind {
            1 => d.set_map_online(false),
            2 => {
                d.set_faces_on(false);
                d.set_faces_status("Gesichtserkennung ist ausgeschaltet.".into());
            }
            3 => {
                d.set_semantic_on(false);
                self.state.borrow_mut().semantic_on = false;
                self.refresh_view(false);
            }
            _ => d.set_geo_on(false),
        }
    }

    fn consent_given(&self, kind: i32) {
        let key = feature_key(kind);
        if let Some(catalog) = &self.catalog {
            if let Err(error) = catalog.set_setting(key, "1") {
                self.set_error(&format!("Einstellung nicht gespeichert: {error:#}"));
            }
        }
        let Some(window) = self.window() else { return };
        let d = window.global::<Discover>();
        match kind {
            1 => {
                d.set_map_online(true);
                self.map_move(None);
            }
            4 => {
                d.set_geo_on(true);
                self.tasks.send(Command::Analyze);
            }
            2 => {
                d.set_faces_on(true);
                d.set_faces_status("Gesichter werden im Hintergrund erkannt …".into());
                self.tasks.send(Command::Analyze);
            }
            _ => {
                d.set_semantic_on(true);
                self.state.borrow_mut().semantic_on = true;
                self.tasks.send(Command::Analyze);
                self.refresh_view(false);
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn round_crop_is_transparent_outside_the_circle() {
        let buffer = slint::SharedPixelBuffer::<slint::Rgb8Pixel>::new(40, 20);
        let round = round_crop(&Image::from_rgb8(buffer), Some([0.4, 0.2, 0.2, 0.4]), 16).unwrap();
        let pixels = round.to_rgba8().unwrap();
        let alpha = |x: usize, y: usize| pixels.as_slice()[y * 16 + x].a;
        assert_eq!((pixels.width(), pixels.height()), (16, 16));
        assert_eq!(alpha(0, 0), 0);
        assert_eq!(alpha(8, 8), 255);
    }

    #[test]
    fn count_uses_singular_and_plural() {
        assert_eq!(count(1, "Foto", "Fotos"), "1 Foto");
        assert_eq!(count(3, "Foto", "Fotos"), "3 Fotos");
    }
}
