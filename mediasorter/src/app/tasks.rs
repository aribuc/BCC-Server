//! Hintergrund-Aufgaben: ein Worker-Thread mit eigener Katalog-Verbindung
//! lädt den Katalog, indiziert die überwachten Ordner, verarbeitet
//! Watcher-Ereignisse und schickt die Änderungen an den UI-Thread.

use std::{
    collections::{HashMap, HashSet},
    path::{Path, PathBuf},
    sync::{
        atomic::{AtomicBool, AtomicUsize, Ordering},
        mpsc, Arc, Mutex,
    },
    time::{Duration, Instant},
};

use anyhow::{Context, Result};
use media_sorter_lib::{
    catalog::{Catalog, MediaId, MediaItem, Root, Task},
    duplicates, edits, formats,
    indexer::{self, IndexPhase, IndexProgress, IndexReport},
    paths, thumbnails,
    watcher::{FsChange, Watcher},
    xmp,
};

use super::{display_path, folder_name, with_controller, Controller};

pub enum Command {
    /// Katalog laden, optional einen Ordner hinzufügen, dann alles abgleichen.
    Start { cli_root: Option<PathBuf> },
    AddRoot(PathBuf),
    RemoveRoot(i64),
    ReindexAll,
    Fs(Vec<FsChange>),
    /// Analysen (wieder) aufnehmen, z. B. nach einer Zustimmung.
    Analyze,
    /// Personen bearbeiten bzw. neu laden.
    People(super::discover::PeopleOp),
}

/// Fortschritt für die Seitenleiste.
#[derive(Clone)]
pub struct Status {
    pub label: String,
    pub detail: String,
    pub done: usize,
    /// 0 = unbestimmt.
    pub total: usize,
}

pub struct Tasks {
    sender: mpsc::Sender<Command>,
    cancel: Arc<AtomicBool>,
    /// Pfade, die gerade von der App selbst verschoben/kopiert werden.
    pub muted: Muted,
}

/// Pfade eigener Dateioperationen → ab wann Watcher-Meldungen wieder zählen.
/// Ohne diese Sperre würde der Watcher z. B. eine Verschiebung zwischen Laufwerken als
/// „gelöscht + neu“ sehen und dabei Alben/Bewertungen des Katalogeintrags verlieren.
pub type Muted = Arc<Mutex<HashMap<PathBuf, Instant>>>;

/// Hashes je Durchgang und Rechen-Thread, danach werden neue Befehle (Watcher, Dateioperationen) vorgezogen.
const HASH_BATCH: usize = 4;
/// Version des Inhalts-Hashes im Katalog (früher BLAKE3, jetzt SHA-256 für die NAS-API).
const HASH_SETTING: &str = "hash.algo";
const HASH_ALGO: &str = "sha256";

impl Tasks {
    pub fn start() -> Self {
        let (sender, receiver) = mpsc::channel();
        let cancel = Arc::new(AtomicBool::new(false));
        let worker_sender = sender.clone();
        let worker_cancel = cancel.clone();
        let muted = Muted::default();
        let worker_muted = muted.clone();
        let spawned = std::thread::Builder::new()
            .name("katalog".into())
            .spawn(move || run(receiver, worker_sender, worker_cancel, worker_muted));
        if let Err(error) = spawned {
            ui(move |c| c.set_error(&format!("Hintergrund-Aufgaben konnten nicht gestartet werden: {error}")));
        }
        Self { sender, cancel, muted }
    }

    pub fn send(&self, command: Command) {
        let _ = self.sender.send(command);
    }

    /// Bricht die laufende Indizierung ab (bereits Geschriebenes bleibt).
    pub fn cancel(&self) {
        self.cancel.store(true, Ordering::Relaxed);
    }
}

fn ui(f: impl FnOnce(&Controller) + Send + 'static) {
    let _ = slint::invoke_from_event_loop(move || with_controller(|c| f(c)));
}

pub(super) fn open_catalog() -> Result<Catalog> {
    let path = paths::catalog_path().context("Kein Speicherort für den Katalog gefunden")?;
    if let Some(dir) = path.parent() {
        std::fs::create_dir_all(dir).with_context(|| format!("Ordner {} konnte nicht angelegt werden", dir.display()))?;
    }
    Catalog::open(&path)
}

struct Worker {
    catalog: Catalog,
    watcher: Option<Watcher>,
    cancel: Arc<AtomicBool>,
    muted: Muted,
    thumb_dir: Option<PathBuf>,
    hashed: usize,
    /// Nach „Abbrechen“ ruhen Hashes und Analysen bis F5 oder neuer Zustimmung.
    paused: bool,
    analysis: super::discover::Analysis,
}

fn run(receiver: mpsc::Receiver<Command>, sender: mpsc::Sender<Command>, cancel: Arc<AtomicBool>, muted: Muted) {
    // Indizieren, Hashes und Analysen sind Hintergrundarbeit; Oberfläche und Bild-Loader gehen vor.
    media_sorter_lib::lower_thread_priority();
    let catalog = match open_catalog() {
        Ok(catalog) => catalog,
        Err(error) => {
            let message = format!("Katalog konnte nicht geöffnet werden: {error:#}");
            ui(move |c| c.set_error(&message));
            return;
        }
    };
    let watcher = match Watcher::new(move |changes| {
        let _ = sender.send(Command::Fs(changes));
    }) {
        Ok(watcher) => Some(watcher),
        Err(error) => {
            let message = format!("Ordnerüberwachung nicht verfügbar: {error:#}");
            ui(move |c| c.set_error(&message));
            None
        }
    };
    let thumb_dir = super::loader::thumb_cache_dir();
    let mut worker = Worker {
        catalog,
        watcher,
        cancel,
        muted,
        thumb_dir,
        hashed: 0,
        paused: false,
        analysis: Default::default(),
    };
    // Hashes laufen nur, wenn keine Befehle anstehen (niedrige Priorität), und erst nach dem Start.
    let mut hashing = false;
    loop {
        let command = if hashing {
            match receiver.try_recv() {
                Ok(command) => Some(command),
                Err(mpsc::TryRecvError::Empty) => None,
                Err(mpsc::TryRecvError::Disconnected) => break,
            }
        } else {
            match receiver.recv() {
                Ok(command) => Some(command),
                Err(_) => break,
            }
        };
        match command {
            Some(command) => {
                if let Err(error) = worker.handle(command) {
                    let message = format!("{error:#}");
                    ui(move |c| c.set_error(&message));
                }
                ui(|c| c.set_task(None));
                hashing = true;
            }
            None => hashing = worker.idle_batch(),
        }
    }
}

/// SHA-256 des Inhalts (exakte Duplikate, NAS-Abgleich) und dHash aus dem Raster-Vorschaubild.
/// Videos bekommen keinen Bild-Hash (kein ffmpeg-Aufruf nur dafür).
fn hash_file(path: &Path, thumb_dir: Option<&Path>) -> Result<(String, Option<u64>)> {
    let hash = duplicates::content_hash(path)?;
    if matches!(formats::format_of(path), Some(formats::Format::Video)) {
        return Ok((hash, None));
    }
    let phash = thumbnails::cached_thumbnail(path, thumb_dir, super::loader::GRID_EDGE).ok().and_then(|pixels| {
        let image = if pixels.has_alpha {
            image::DynamicImage::ImageRgba8(image::RgbaImage::from_raw(pixels.width, pixels.height, pixels.data)?)
        } else {
            image::DynamicImage::ImageRgb8(image::RgbImage::from_raw(pixels.width, pixels.height, pixels.data)?)
        };
        Some(duplicates::perceptual_hash(&image))
    });
    Ok((hash, phash))
}

impl Worker {
    /// Niedrige Priorität: Hashes → Orte → Gesichter → Inhalt; `false` = nichts mehr zu tun.
    fn idle_batch(&mut self) -> bool {
        if self.cancel.load(Ordering::Relaxed) && !self.paused {
            self.paused = true;
            ui(|c| c.set_task(None));
        }
        if self.paused {
            return false;
        }
        self.hash_batch() || self.analysis.batch(&self.catalog, &self.cancel, self.thumb_dir.as_deref())
    }

    fn handle(&mut self, command: Command) -> Result<()> {
        if matches!(command, Command::Start { .. } | Command::ReindexAll | Command::Analyze) {
            self.paused = false;
            self.cancel.store(false, Ordering::Relaxed);
        }
        match command {
            Command::Start { cli_root } => {
                if self.catalog.setting(HASH_SETTING)?.as_deref() != Some(HASH_ALGO) {
                    // Alte (BLAKE3-)Hashes passen nicht zu neuen → alle neu berechnen.
                    self.catalog.reset_task(Task::Hash)?;
                    self.catalog.set_setting(HASH_SETTING, HASH_ALGO)?;
                }
                if let Some(root) = cli_root {
                    let id = self.catalog.add_root(&root).context("Ordner konnte nicht hinzugefügt werden")?;
                    // Der Ordner aus der Kommandozeile wird gleich angezeigt.
                    ui(move |c| c.select_root(id));
                }
                self.send_roots()?;
                let items = self.catalog.load_all().context("Katalog konnte nicht gelesen werden")?;
                ui(move |c| c.apply_replace(items));
                self.index_all()
            }
            Command::AddRoot(path) => {
                self.catalog.add_root(&path).context("Ordner konnte nicht hinzugefügt werden")?;
                self.send_roots()?;
                self.watch(&path);
                self.index(&path);
                Ok(())
            }
            Command::RemoveRoot(id) => {
                let roots = self.catalog.roots()?;
                if let (Some(root), Some(watcher)) = (roots.iter().find(|root| root.id == id), self.watcher.as_mut()) {
                    let _ = watcher.unwatch(&root.path);
                }
                self.catalog.remove_root(id).context("Ordner konnte nicht entfernt werden")?;
                let items = self.catalog.load_all()?;
                ui(move |c| c.apply_replace(items));
                self.send_roots()
            }
            Command::ReindexAll => self.index_all(),
            Command::Fs(changes) => self.apply_fs(changes),
            Command::Analyze => Ok(()),
            Command::People(op) => super::discover::people_command(&self.catalog, op),
        }
    }

    fn send_roots(&self) -> Result<()> {
        let roots: Vec<Root> = self.catalog.roots()?;
        ui(move |c| c.set_roots(roots));
        Ok(())
    }

    fn watch(&mut self, root: &Path) {
        if let Some(watcher) = self.watcher.as_mut() {
            if let Err(error) = watcher.watch(root) {
                eprintln!("Überwachung von {} fehlgeschlagen: {error:#}", root.display());
            }
        }
    }

    fn index_all(&mut self) -> Result<()> {
        for root in self.catalog.roots()? {
            // Zuerst überwachen, damit Änderungen während des Abgleichs nicht verloren gehen.
            self.watch(&root.path);
            self.index(&root.path);
        }
        Ok(())
    }

    /// Indiziert einen Ordnerbaum; neue Medien erscheinen schon währenddessen
    /// im Raster (etwa jede Sekunde ein Schub).
    fn index(&self, root: &Path) {
        self.cancel.store(false, Ordering::Relaxed);
        let catalog = &self.catalog;
        let name = folder_name(root);
        let mut pending: Vec<PathBuf> = Vec::new();
        let mut sent: HashSet<MediaId> = HashSet::new();
        let mut last_status = Instant::now() - Duration::from_secs(1);
        let mut last_flush = Instant::now();

        let mut progress = |progress: IndexProgress| {
            if let Some(path) = progress.current.clone() {
                pending.push(path);
            }
            if last_status.elapsed() >= Duration::from_millis(100) || progress.phase == IndexPhase::Done {
                last_status = Instant::now();
                let label = match progress.phase {
                    IndexPhase::Scanning => "Ordner werden durchsucht",
                    IndexPhase::Extracting => "Medien werden gelesen",
                    IndexPhase::Removing => "Bibliothek wird aufgeräumt",
                    IndexPhase::Done => "Abgleich fertig",
                };
                let status = Status {
                    label: label.to_owned(),
                    detail: name.clone(),
                    done: progress.done,
                    total: progress.total,
                };
                ui(move |c| c.set_task(Some(status)));
            }
            if last_flush.elapsed() >= Duration::from_secs(1) && !pending.is_empty() {
                last_flush = Instant::now();
                // Noch nicht geschriebene Dateien bleiben für den nächsten Schub liegen.
                let mut ids = Vec::new();
                pending.retain(|path| match catalog.id_for_path(path) {
                    Ok(Some(id)) => {
                        ids.push(id);
                        false
                    }
                    _ => true,
                });
                ids.retain(|id| sent.insert(*id));
                if let Ok(items) = catalog.load_many(&ids) {
                    ui(move |c| c.apply_changes(items, Vec::new()));
                }
            }
        };

        match indexer::index_root(catalog, root, &self.cancel, &mut progress) {
            Ok(report) => {
                println!(
                    "Abgleich {}: {} Dateien, {} neu, {} geändert, {} unverändert, {} entfernt in {:.2?}",
                    root.display(),
                    report.scanned,
                    report.added,
                    report.updated,
                    report.unchanged,
                    report.removed,
                    report.elapsed
                );
                self.finish(report)
            }
            Err(error) => {
                let message = format!("„{}“ konnte nicht eingelesen werden: {error:#}", display_path(root));
                ui(move |c| c.set_error(&message));
            }
        }
    }

    /// Berechnet ein paar fehlende Hashes; `false` = nichts mehr zu tun.
    fn hash_batch(&mut self) -> bool {
        let workers = media_sorter_lib::background_workers();
        let pending = match self.catalog.pending(Task::Hash, HASH_BATCH * workers) {
            Ok(pending) => pending,
            Err(error) => {
                eprintln!("Hashes: {error:#}");
                return false;
            }
        };
        if pending.is_empty() {
            if self.hashed > 0 {
                self.hashed = 0;
                ui(|c| {
                    c.set_task(None);
                    c.hashes_finished();
                });
            }
            return false;
        }
        // Sichtbare Kacheln zuerst: kurz warten, solange der Bild-Loader zu tun hat (höchstens 1 s,
        // damit neue Befehle nicht lange liegen bleiben).
        for _ in 0..100 {
            if !super::loader::busy() || self.cancel.load(Ordering::Relaxed) {
                break;
            }
            std::thread::sleep(Duration::from_millis(10));
        }
        // Dekodieren dominiert: alle Hintergrund-Kerne, Dateien einzeln verteilt (ungleich große Bilder).
        let thumb_dir = self.thumb_dir.as_deref();
        let next = AtomicUsize::new(0);
        let (pending, next) = (&pending, &next);
        let hashed = std::thread::scope(|scope| {
            let jobs: Vec<_> = (0..workers.min(pending.len()))
                .map(|_| {
                    scope.spawn(move || {
                        media_sorter_lib::lower_thread_priority();
                        let mut done = Vec::new();
                        while let Some((id, path)) = pending.get(next.fetch_add(1, Ordering::Relaxed)) {
                            done.push((*id, hash_file(path, thumb_dir)));
                        }
                        done
                    })
                })
                .collect();
            jobs.into_iter().flat_map(|job| job.join().unwrap_or_default()).collect::<Vec<_>>()
        });
        let mut results = Vec::new();
        for (id, hashed) in hashed {
            match hashed {
                Ok((hash, phash)) => match self.catalog.set_hashes(id, &hash, phash) {
                    Ok(()) => results.push((id, hash, phash)),
                    Err(error) => eprintln!("Hash nicht gespeichert: {error:#}"),
                },
                Err(error) => {
                    eprintln!("Hash fehlgeschlagen: {error:#}");
                    // Nicht endlos wiederholen (wird beim nächsten Ändern der Datei erneut versucht).
                    let _ = self.catalog.mark_done(id, Task::Hash);
                }
            }
            self.hashed += 1;
        }
        let total = self.hashed + self.catalog.pending_count(Task::Hash).unwrap_or(0);
        let status = Status {
            label: "Ähnliche Fotos werden gesucht".into(),
            detail: "Duplikate".into(),
            done: self.hashed,
            total,
        };
        ui(move |c| {
            c.set_task(Some(status));
            c.set_hashes(results);
        });
        true
    }

    fn apply_fs(&self, changes: Vec<FsChange>) -> Result<()> {
        let changes = self.unmuted(changes);
        if changes.is_empty() {
            return Ok(());
        }
        let mut paths = Vec::new();
        let mut renamed_dir = false;
        for change in changes {
            match change {
                FsChange::Changed(path) | FsChange::Removed(path) | FsChange::Rescan(path) => paths.push(path),
                FsChange::Renamed { from, to } => {
                    renamed_dir |= to.is_dir();
                    if let Err(error) = self.catalog.rename_path(&from, &to) {
                        eprintln!("Umbenennung {} → {} nicht übernommen: {error:#}", from.display(), to.display());
                    }
                    paths.push(to);
                }
            }
        }
        let report = indexer::index_paths(&self.catalog, &paths)?;
        if renamed_dir {
            // Ein umbenannter Ordner ändert viele Pfade auf einmal → alles neu laden.
            import_xmp(&self.catalog, &report.upserted);
            let items = self.catalog.load_all()?;
            ui(move |c| c.apply_replace(items));
            Ok(())
        } else {
            self.finish(report);
            Ok(())
        }
    }

    /// Entfernt Meldungen zu Pfaden, die die App gerade selbst verschiebt/kopiert.
    fn unmuted(&self, changes: Vec<FsChange>) -> Vec<FsChange> {
        let Ok(mut muted) = self.muted.lock() else { return changes };
        let now = Instant::now();
        muted.retain(|_, until| *until > now);
        if muted.is_empty() {
            return changes;
        }
        changes
            .into_iter()
            .filter(|change| match change {
                FsChange::Changed(path) | FsChange::Removed(path) => !muted.contains_key(path),
                FsChange::Renamed { from, to } => !muted.contains_key(from) && !muted.contains_key(to),
                FsChange::Rescan(_) => true,
            })
            .collect()
    }

    /// Übernimmt XMP-Daten neuer Medien und schickt alle Änderungen ans Modell.
    fn finish(&self, report: IndexReport) {
        import_xmp(&self.catalog, &report.upserted);
        for (path, error) in &report.failed {
            eprintln!("Nicht lesbar: {}: {error}", path.display());
        }
        if !report.failed.is_empty() {
            let message = match report.failed.as_slice() {
                [(path, error)] => format!("{}: {error}", display_path(path)),
                failed => format!("{} Dateien konnten nicht gelesen werden.", failed.len()),
            };
            ui(move |c| c.set_error(&message));
        }
        match self.catalog.load_many(&report.upserted) {
            Ok(items) => {
                let removed = report.removed_paths;
                ui(move |c| c.apply_changes(items, removed));
            }
            Err(error) => {
                let message = format!("Katalog konnte nicht gelesen werden: {error:#}");
                ui(move |c| c.set_error(&message));
            }
        }
    }
}

/// Bearbeitung aus XMP prüfen (fremde Datei): ungültig oder wirkungslos → `None`.
fn edit_json(json: &str) -> Option<String> {
    let stack = edits::from_json(json).ok()?.sanitized();
    (!stack.is_identity()).then(|| edits::to_json(&stack))
}

/// Übernimmt Bewertung, Favorit, Beschriftung, Schlagwörter und Bearbeitung aus XMP
/// (Sidecar oder eingebettet) – nur für Medien ohne eigene Katalogdaten.
pub(super) fn import_xmp(catalog: &Catalog, ids: &[MediaId]) {
    let items: Vec<MediaItem> = match catalog.load_many(ids) {
        Ok(items) => items,
        Err(error) => {
            eprintln!("XMP-Import: {error:#}");
            return;
        }
    };
    let mut found = Vec::new();
    for item in items {
        if item.rating != 0 || item.favorite || !item.caption.is_empty() || !item.tags.is_empty() || item.edit_json.is_some() {
            continue;
        }
        match xmp::read(&item.path) {
            Ok(Some(data)) => found.push((item.id, data, xmp::sidecar_mtime(&item.path))),
            Ok(None) => {}
            Err(error) => eprintln!("XMP-Import: {error:#}"),
        }
    }
    if found.is_empty() {
        return;
    }
    let written = catalog.transaction(|catalog| {
        for (id, data, mtime) in &found {
            if let Some(rating) = data.rating {
                catalog.set_rating(&[*id], rating.min(5))?;
            }
            if data.favorite == Some(true) {
                catalog.set_favorite(&[*id], true)?;
            }
            if let Some(caption) = data.caption.as_deref().filter(|caption| !caption.is_empty()) {
                catalog.set_caption(*id, caption)?;
            }
            if !data.tags.is_empty() {
                catalog.set_tags(*id, &data.tags)?;
            }
            if let Some(json) = data.edits.as_deref().and_then(edit_json) {
                catalog.set_edit(*id, Some(&json))?;
            }
            catalog.set_xmp_mtime(*id, *mtime)?;
        }
        Ok(())
    });
    if let Err(error) = written {
        eprintln!("XMP-Import: {error:#}");
    }
}

#[cfg(test)]
mod tests {
    use super::edit_json;

    #[test]
    fn xmp_edits_are_validated() {
        assert!(edit_json(r#"{"rotate":90}"#).is_some_and(|json| json.contains("90")));
        assert_eq!(edit_json("{}"), None, "wirkungslos");
        assert_eq!(edit_json("kein json"), None);
    }
}
