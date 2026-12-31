//! Inkrementelle Indizierung: gleicht Ordnerbäume mit dem Katalog ab.
//!
//! Unveränderte Dateien (gleiche Größe und Änderungszeit) werden übersprungen,
//! geänderte/neue parallel mit `scanner::extract_media` gelesen und in
//! Transaktionsblöcken geschrieben; verschwundene Dateien werden entfernt.

use std::{
    collections::HashSet,
    fs::Metadata,
    path::{Path, PathBuf},
    sync::{
        atomic::{AtomicBool, AtomicUsize, Ordering},
        mpsc,
    },
    time::{Duration, Instant, UNIX_EPOCH},
};

use anyhow::{bail, Result};
use walkdir::WalkDir;

use crate::{
    catalog::{Catalog, MediaId},
    scanner::{extract_media, media_kind, MediaRecord},
};

/// Maximale Zahl von Datensätzen pro Schreibtransaktion.
const BATCH_SIZE: usize = 256;
/// Spätestens nach dieser Zeit wird ein angefangener Block geschrieben.
const BATCH_INTERVAL: Duration = Duration::from_millis(500);
const NON_UTF8: &str = "Pfad ist kein gültiges UTF-8 und wird nicht unterstützt.";

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum IndexPhase {
    /// Ordner werden durchlaufen; `total` ist noch unbekannt (0).
    Scanning,
    /// Geänderte Dateien werden gelesen; `done`/`total` beziehen sich darauf.
    Extracting,
    /// Verschwundene Dateien werden aus dem Katalog entfernt.
    Removing,
    Done,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct IndexProgress {
    pub phase: IndexPhase,
    pub done: usize,
    pub total: usize,
    /// Zuletzt bearbeitete Datei (falls bekannt).
    pub current: Option<PathBuf>,
}

#[derive(Clone, Debug, Default)]
pub struct IndexReport {
    /// Gefundene Mediendateien.
    pub scanned: usize,
    pub added: usize,
    pub updated: usize,
    pub unchanged: usize,
    pub removed: usize,
    /// Dateien/Ordner, die nicht gelesen werden konnten, mit Fehlermeldung.
    pub failed: Vec<(PathBuf, String)>,
    /// IDs neuer oder geänderter Medien (für die Aktualisierung des App-Modells).
    pub upserted: Vec<MediaId>,
    /// Aus dem Katalog entfernte Pfade (Dateien oder Ordner).
    pub removed_paths: Vec<PathBuf>,
    /// Abgebrochen über das Abbruch-Flag; es wurde nichts entfernt.
    pub cancelled: bool,
    pub elapsed: Duration,
}

impl IndexReport {
    fn merge(&mut self, other: IndexReport) {
        self.scanned += other.scanned;
        self.added += other.added;
        self.updated += other.updated;
        self.unchanged += other.unchanged;
        self.removed += other.removed;
        self.failed.extend(other.failed);
        self.upserted.extend(other.upserted);
        self.removed_paths.extend(other.removed_paths);
        self.cancelled |= other.cancelled;
    }
}

/// Indiziert den Ordnerbaum `root` inkrementell. Fehlt `root` (z. B. externes
/// Laufwerk nicht eingesteckt), wird ein Fehler geliefert und nichts entfernt.
/// Ist `root` komplett leer, obwohl der Katalog Medien darunter kennt (typisch
/// für einen nicht eingehängten Mountpoint), wird ebenfalls nichts entfernt;
/// das steht dann in `IndexReport::failed`.
pub fn index_root(
    catalog: &Catalog,
    root: &Path,
    cancel: &AtomicBool,
    progress: &mut dyn FnMut(IndexProgress),
) -> Result<IndexReport> {
    let started = Instant::now();
    let root = absolute(root);
    if !root.is_dir() {
        bail!("Der Ordner {} ist nicht erreichbar.", root.display());
    }
    let mut report = index_tree(catalog, &root, true, cancel, progress)?;
    report.elapsed = started.elapsed();
    progress(IndexProgress {
        phase: IndexPhase::Done,
        done: report.scanned,
        total: report.scanned,
        current: None,
    });
    Ok(report)
}

/// Verarbeitet einzelne Pfade aus Watcher-Ereignissen: existierende Mediendateien
/// werden (falls geändert) neu gelesen, existierende Ordner inkrementell indiziert,
/// nicht mehr vorhandene Pfade (Dateien oder ganze Ordner) aus dem Katalog entfernt.
pub fn index_paths(catalog: &Catalog, paths: &[PathBuf]) -> Result<IndexReport> {
    let started = Instant::now();
    let cancel = AtomicBool::new(false);
    let mut report = IndexReport::default();
    let mut files = Vec::new();
    let mut missing = Vec::new();
    let mut seen = HashSet::new();
    let roots: Vec<PathBuf> = catalog.roots()?.into_iter().map(|root| root.path).collect();

    for path in paths {
        let path = &absolute(path);
        if !seen.insert(path.clone()) {
            continue;
        }
        let is_root = roots.contains(path);
        // Wie walkdir (follow_links(false)): Symlinks nur als Wurzel folgen.
        let metadata = if is_root {
            std::fs::metadata(path)
        } else {
            std::fs::symlink_metadata(path)
        };
        match metadata {
            Ok(metadata) if metadata.is_dir() => {
                if !is_hidden_path(path, &roots) && !below_symlink(path, &roots) {
                    report.merge(index_tree(catalog, path, is_root, &cancel, &mut |_| {})?);
                } else if !catalog.file_states(path)?.is_empty() {
                    missing.push(path.clone());
                }
            }
            Ok(metadata) if metadata.is_file() => {
                if path.to_str().is_none() {
                    report.failed.push((path.clone(), NON_UTF8.to_owned()));
                } else if media_kind(path).is_some()
                    && !is_hidden_path(path, &roots)
                    && !below_symlink(path, &roots)
                {
                    report.scanned += 1;
                    files.push(FileEntry {
                        path: path.clone(),
                        size: metadata.len(),
                        mtime: mtime_secs(&metadata),
                    });
                } else if catalog.id_for_path(path)?.is_some() {
                    // Z. B. in eine Nicht-Mediendatei umbenannt.
                    missing.push(path.clone());
                }
            }
            // Symlink o. Ä.: wie beim Vollscan nicht im Katalog führen.
            Ok(_) => {
                if !catalog.file_states(path)?.is_empty() {
                    missing.push(path.clone());
                }
            }
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => {
                // Wurzel weg (Laufwerk ausgehängt): nichts entfernen.
                match roots.iter().find(|root| {
                    (path.starts_with(root) || root.starts_with(path)) && !root.is_dir()
                }) {
                    Some(root) => report.failed.push((
                        path.clone(),
                        format!(
                            "Der Ordner {} ist nicht erreichbar – vermutlich ist das Laufwerk \
                             nicht eingebunden. Es wurde nichts aus dem Katalog entfernt.",
                            root.display()
                        ),
                    )),
                    None => missing.push(path.clone()),
                }
            }
            Err(error) => report
                .failed
                .push((path.clone(), format!("Nicht lesbar: {error}"))),
        }
    }

    if !files.is_empty() {
        let mut changed = Vec::new();
        for file in files {
            let known = catalog.file_states(&file.path)?.remove(&file.path);
            if known == Some((file.size, file.mtime)) {
                report.unchanged += 1;
            } else {
                changed.push((file, known.is_some()));
            }
        }
        extract_and_store(catalog, changed, &cancel, &mut |_| {}, &mut report)?;
    }

    if !missing.is_empty() {
        report.removed += catalog.remove_paths(&missing)?;
        report.removed_paths.extend(missing);
    }
    report.elapsed = started.elapsed();
    Ok(report)
}

struct FileEntry {
    path: PathBuf,
    size: u64,
    mtime: i64,
}

/// `guard_empty`: bei komplett leerem `dir` nichts entfernen (Mountpoint-Schutz).
fn index_tree(
    catalog: &Catalog,
    dir: &Path,
    guard_empty: bool,
    cancel: &AtomicBool,
    progress: &mut dyn FnMut(IndexProgress),
) -> Result<IndexReport> {
    let mut report = IndexReport::default();
    let mut known = catalog.file_states(dir)?;
    let mut changed = Vec::new();
    // Ordner, die nicht vollständig gelesen werden konnten: darunter nichts entfernen.
    let mut unreadable: Vec<PathBuf> = Vec::new();

    let walker = WalkDir::new(dir)
        .follow_links(false)
        .into_iter()
        .filter_entry(|entry| {
            entry.depth() == 0 || !entry.file_type().is_dir() || !is_ignored_dir(entry.file_name())
        });
    for entry in walker {
        if cancel.load(Ordering::Relaxed) {
            report.cancelled = true;
            return Ok(report);
        }
        let entry = match entry {
            Ok(entry) => entry,
            Err(error) => {
                let path = error
                    .path()
                    .map(Path::to_path_buf)
                    .unwrap_or_else(|| dir.to_path_buf());
                if error.depth() == 0 {
                    bail!(
                        "Der Ordner {} konnte nicht gelesen werden: {error}",
                        dir.display()
                    );
                }
                report
                    .failed
                    .push((path.clone(), format!("Ordner nicht lesbar: {error}")));
                unreadable.push(path);
                continue;
            }
        };
        if !entry.file_type().is_file()
            || media_kind(entry.path()).is_none()
            || is_hidden_name(entry.file_name())
        {
            continue;
        }
        if entry.path().to_str().is_none() {
            report
                .failed
                .push((entry.path().to_path_buf(), NON_UTF8.to_owned()));
            continue;
        }
        let metadata = match entry.metadata() {
            Ok(metadata) => metadata,
            Err(error) => {
                report
                    .failed
                    .push((entry.path().to_path_buf(), format!("Nicht lesbar: {error}")));
                // Datei nicht entfernen, nur weil sie gerade nicht lesbar ist.
                known.remove(entry.path());
                continue;
            }
        };
        report.scanned += 1;
        let file = FileEntry {
            path: entry.into_path(),
            size: metadata.len(),
            mtime: mtime_secs(&metadata),
        };
        match known.remove(&file.path) {
            Some(state) if state == (file.size, file.mtime) => report.unchanged += 1,
            Some(_) => changed.push((file, true)),
            None => changed.push((file, false)),
        }
        if report.scanned % 256 == 0 {
            progress(IndexProgress {
                phase: IndexPhase::Scanning,
                done: report.scanned,
                total: 0,
                current: None,
            });
        }
    }

    apply_case_renames(catalog, &mut known, &mut changed, &mut report)?;
    extract_and_store(catalog, changed, cancel, progress, &mut report)?;
    if report.cancelled {
        return Ok(report);
    }

    // Was jetzt noch in `known` steht, existiert nicht mehr.
    let vanished: Vec<PathBuf> = known
        .into_keys()
        .filter(|path| !unreadable.iter().any(|dir| path.starts_with(dir)))
        .collect();
    if guard_empty && !vanished.is_empty() && report.scanned == 0 && is_empty_dir(dir) {
        report.failed.push((
            dir.to_path_buf(),
            "Der Ordner ist leer – vermutlich ist das Laufwerk nicht eingebunden. \
             Es wurde nichts aus dem Katalog entfernt."
                .to_owned(),
        ));
        return Ok(report);
    }
    if !vanished.is_empty() {
        progress(IndexProgress {
            phase: IndexPhase::Removing,
            done: 0,
            total: vanished.len(),
            current: None,
        });
        report.removed += catalog.remove_paths(&vanished)?;
        report.removed_paths.extend(vanished);
    }
    Ok(report)
}

/// Neue Dateien, die sich von einer verschwundenen nur in Groß-/Kleinschreibung
/// unterscheiden und gleiche Größe/Änderungszeit haben, sind Umbenennungen
/// (z. B. unter Windows bei geschlossener App): per `rename_path` übernehmen,
/// damit ID und Nutzerdaten erhalten bleiben. Zählt als `updated`.
fn apply_case_renames(
    catalog: &Catalog,
    known: &mut std::collections::HashMap<PathBuf, (u64, i64)>,
    changed: &mut Vec<(FileEntry, bool)>,
    report: &mut IndexReport,
) -> Result<()> {
    if known.is_empty() || changed.iter().all(|(_, existed)| *existed) {
        return Ok(());
    }
    let lower = |path: &Path| path.to_str().map(str::to_lowercase);
    let mut by_lower: std::collections::HashMap<String, PathBuf> = known
        .keys()
        .filter_map(|path| Some((lower(path)?, path.clone())))
        .collect();
    let mut remaining = Vec::with_capacity(changed.len());
    for (file, existed) in changed.drain(..) {
        let old = (!existed)
            .then(|| lower(&file.path))
            .flatten()
            .and_then(|key| by_lower.remove(&key))
            .filter(|old| known.get(old) == Some(&(file.size, file.mtime)));
        match old {
            Some(old) => {
                catalog.rename_path(&old, &file.path)?;
                known.remove(&old);
                report.updated += 1;
                report.upserted.extend(catalog.id_for_path(&file.path)?);
            }
            None => remaining.push((file, existed)),
        }
    }
    *changed = remaining;
    Ok(())
}

/// Liest `files` parallel und schreibt die Ergebnisse blockweise in den Katalog.
/// `bool` = Datei war bereits im Katalog.
fn extract_and_store(
    catalog: &Catalog,
    files: Vec<(FileEntry, bool)>,
    cancel: &AtomicBool,
    progress: &mut dyn FnMut(IndexProgress),
    report: &mut IndexReport,
) -> Result<()> {
    let total = files.len();
    if total == 0 {
        return Ok(());
    }
    let workers = crate::background_workers().min(total);
    let next = AtomicUsize::new(0);
    let abort = AtomicBool::new(false);
    let files = &files;

    std::thread::scope(|scope| -> Result<()> {
        let (sender, receiver) = mpsc::sync_channel::<(usize, Result<MediaRecord>)>(BATCH_SIZE * 2);
        for _ in 0..workers {
            let sender = sender.clone();
            let (next, abort) = (&next, &abort);
            scope.spawn(move || {
                crate::lower_thread_priority();
                loop {
                    if cancel.load(Ordering::Relaxed) || abort.load(Ordering::Relaxed) {
                        break;
                    }
                    let index = next.fetch_add(1, Ordering::Relaxed);
                    let Some((file, _)) = files.get(index) else {
                        break;
                    };
                    // Kaputte Dateien dürfen den Indexer nicht per Panik abbrechen.
                    let result = std::panic::catch_unwind(|| extract_media(file.path.clone()))
                        .unwrap_or_else(|_| bail_internal());
                    if sender.send((index, result)).is_err() {
                        break;
                    }
                }
            });
        }
        drop(sender);

        let mut batch: Vec<(usize, MediaRecord)> = Vec::with_capacity(BATCH_SIZE);
        let mut last_flush = Instant::now();
        let mut done = 0;
        let mut outcome = Ok(());
        for (index, result) in receiver.iter() {
            if outcome.is_err() {
                // Schreibfehler: Arbeiter auslaufen lassen, Ergebnisse verwerfen.
                continue;
            }
            done += 1;
            let path = &files[index].0.path;
            match result {
                Ok(record) => batch.push((index, record)),
                Err(error) => report
                    .failed
                    .push((path.clone(), format!("Nicht lesbar: {error:#}"))),
            }
            if batch.len() >= BATCH_SIZE || last_flush.elapsed() >= BATCH_INTERVAL {
                outcome = write_batch(catalog, files, &mut batch, report);
                if outcome.is_err() {
                    abort.store(true, Ordering::Relaxed);
                }
                last_flush = Instant::now();
            }
            progress(IndexProgress {
                phase: IndexPhase::Extracting,
                done,
                total,
                current: Some(path.clone()),
            });
        }
        outcome?;
        write_batch(catalog, files, &mut batch, report)
    })?;

    if cancel.load(Ordering::Relaxed) {
        report.cancelled = true;
    }
    Ok(())
}

fn write_batch(
    catalog: &Catalog,
    files: &[(FileEntry, bool)],
    batch: &mut Vec<(usize, MediaRecord)>,
    report: &mut IndexReport,
) -> Result<()> {
    if batch.is_empty() {
        return Ok(());
    }
    let ids = catalog.transaction(|catalog| {
        batch
            .iter()
            .map(|(index, record)| Ok((*index, catalog.upsert_media(record)?)))
            .collect::<Result<Vec<_>>>()
    })?;
    for (index, id) in ids {
        report.upserted.push(id);
        if files[index].1 {
            report.updated += 1;
        } else {
            report.added += 1;
        }
    }
    batch.clear();
    Ok(())
}

fn bail_internal() -> Result<MediaRecord> {
    bail!("Interner Fehler beim Lesen der Metadaten.")
}

/// Liegt zwischen Wurzel und `path` ein Symlink-Ordner? (walkdir folgt diesen nicht.)
fn below_symlink(path: &Path, roots: &[PathBuf]) -> bool {
    let Some(root) = roots
        .iter()
        .filter(|root| path.starts_with(root))
        .max_by_key(|root| root.components().count())
    else {
        return false;
    };
    path.ancestors()
        .skip(1)
        .take_while(|ancestor| *ancestor != root.as_path())
        .any(|ancestor| {
            std::fs::symlink_metadata(ancestor).is_ok_and(|meta| meta.file_type().is_symlink())
        })
}

fn is_empty_dir(dir: &Path) -> bool {
    std::fs::read_dir(dir).is_ok_and(|mut entries| entries.next().is_none())
}

fn absolute(path: &Path) -> PathBuf {
    std::path::absolute(path).unwrap_or_else(|_| path.to_path_buf())
}

/// Änderungszeit in Unix-Sekunden, identisch zu `MediaRecord::modified_at`.
pub fn mtime_secs(metadata: &Metadata) -> i64 {
    metadata
        .modified()
        .ok()
        .and_then(|time| time.duration_since(UNIX_EPOCH).ok())
        .map(|duration| duration.as_secs() as i64)
        .unwrap_or(0)
}

/// Ordner, die nie indiziert werden (versteckt, Thumbnails, NAS-/Papierkorb-Ordner).
pub fn is_ignored_dir(name: &std::ffi::OsStr) -> bool {
    let Some(name) = name.to_str() else {
        return false;
    };
    name.starts_with('.')
        || matches!(
            name.to_ascii_lowercase().as_str(),
            "@eadir"
                | "$recycle.bin"
                | "system volume information"
                | "#recycle"
                | "#snapshot"
                | "lost+found"
        )
}

fn is_hidden_name(name: &std::ffi::OsStr) -> bool {
    name.to_str().is_some_and(|name| name.starts_with('.'))
}

/// Ist die Datei versteckt oder liegt sie (unterhalb ihrer Wurzel) in einem
/// ignorierten Ordner? Ohne passende Wurzel wird der ganze Pfad geprüft.
fn is_hidden_path(path: &Path, roots: &[PathBuf]) -> bool {
    let relative = roots
        .iter()
        .filter_map(|root| path.strip_prefix(root).ok())
        .min_by_key(|relative| relative.components().count())
        .unwrap_or(path);
    let ignored_dir = relative
        .parent()
        .into_iter()
        .flat_map(Path::components)
        .any(|component| matches!(component, std::path::Component::Normal(name) if is_ignored_dir(name)));
    ignored_dir || (path.is_file() && path.file_name().is_some_and(is_hidden_name)) || {
        // Ein Ordner selbst: ignoriert, wenn sein Name ignoriert wird.
        path.is_dir() && relative.file_name().is_some_and(is_ignored_dir)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::atomic::AtomicBool;

    fn test_dir(name: &str) -> PathBuf {
        let dir = std::env::temp_dir().join(format!(
            "mediasorter-indexer-{name}-{}-{}",
            std::process::id(),
            chrono::Utc::now().timestamp_nanos_opt().unwrap_or_default()
        ));
        std::fs::create_dir_all(&dir).unwrap();
        dir
    }

    fn jpeg_bytes(shade: u8) -> Vec<u8> {
        let image = image::RgbImage::from_pixel(16, 12, image::Rgb([shade, 100, 200]));
        let mut bytes = std::io::Cursor::new(Vec::new());
        image::DynamicImage::ImageRgb8(image)
            .write_to(&mut bytes, image::ImageFormat::Jpeg)
            .unwrap();
        bytes.into_inner()
    }

    fn write(path: &Path, bytes: &[u8]) {
        std::fs::create_dir_all(path.parent().unwrap()).unwrap();
        std::fs::write(path, bytes).unwrap();
    }

    fn index(catalog: &Catalog, root: &Path) -> IndexReport {
        let cancel = AtomicBool::new(false);
        index_root(catalog, root, &cancel, &mut |_| {}).unwrap()
    }

    #[test]
    fn incremental_index_detects_changes_and_keeps_user_data() {
        let root = test_dir("incremental");
        let jpeg = jpeg_bytes(10);
        write(&root.join("a.jpg"), &jpeg);
        write(&root.join("sub").join("b.JPG"), &jpeg);
        write(&root.join("sub").join("deep").join("c.png"), &{
            let mut bytes = std::io::Cursor::new(Vec::new());
            image::DynamicImage::new_rgb8(4, 4)
                .write_to(&mut bytes, image::ImageFormat::Png)
                .unwrap();
            bytes.into_inner()
        });
        write(&root.join("notes.txt"), b"kein Bild");
        write(&root.join(".hidden.jpg"), &jpeg);
        for skipped in [".git", ".thumbnails", "@eaDir", "$RECYCLE.BIN"] {
            write(&root.join(skipped).join("x.jpg"), &jpeg);
        }

        let catalog = Catalog::open_in_memory().unwrap();
        let root_id = catalog.add_root(&root).unwrap();
        let mut events = Vec::new();
        let cancel = AtomicBool::new(false);
        let report = index_root(&catalog, &root, &cancel, &mut |progress| {
            events.push(progress)
        })
        .unwrap();
        assert_eq!(
            (
                report.scanned,
                report.added,
                report.updated,
                report.unchanged
            ),
            (3, 3, 0, 0)
        );
        assert!(report.failed.is_empty(), "{:?}", report.failed);
        assert_eq!(report.upserted.len(), 3);
        assert!(!report.cancelled);
        assert!(events
            .iter()
            .any(|e| e.phase == IndexPhase::Extracting && e.done == 3 && e.total == 3));
        assert_eq!(events.last().map(|e| e.phase), Some(IndexPhase::Done));

        let items = catalog.load_all().unwrap();
        assert_eq!(items.len(), 3);
        let a = items
            .iter()
            .find(|item| item.path == root.join("a.jpg"))
            .unwrap();
        assert_eq!((a.record.width, a.record.height), (Some(16), Some(12)));
        assert!(a.taken_ts.is_some(), "Fallback auf Änderungszeit");
        let folders = catalog.folders().unwrap();
        assert_eq!(folders.len(), 3);
        assert!(folders.iter().all(|folder| folder.root_id == Some(root_id)));

        catalog.set_rating(&[a.id], 4).unwrap();
        catalog.add_tag(&[a.id], "Test").unwrap();

        // Zweiter Lauf: alles unverändert.
        let report = index(&catalog, &root);
        assert_eq!(
            (
                report.added,
                report.updated,
                report.unchanged,
                report.removed
            ),
            (0, 0, 3, 0)
        );

        // Änderung (andere Größe), neue Datei, gelöschte Datei.
        write(&root.join("a.jpg"), &jpeg_bytes(250)[..]);
        let mut longer = jpeg.clone();
        longer.extend_from_slice(&[0; 100]);
        write(&root.join("a.jpg"), &longer);
        write(&root.join("neu.jpeg"), &jpeg);
        std::fs::remove_file(root.join("sub").join("deep").join("c.png")).unwrap();
        let report = index(&catalog, &root);
        assert_eq!(
            (
                report.added,
                report.updated,
                report.unchanged,
                report.removed
            ),
            (1, 1, 1, 1)
        );
        assert_eq!(
            report.removed_paths,
            vec![root.join("sub").join("deep").join("c.png")]
        );
        let a = catalog.load_one(a.id).unwrap().unwrap();
        assert_eq!(a.rating, 4);
        assert_eq!(a.tags, vec!["Test".to_owned()]);
        assert_eq!(a.record.size_bytes, longer.len() as u64);
        assert_eq!(
            catalog.folders().unwrap().len(),
            2,
            "leerer Ordner deep entfernt"
        );

        let _ = std::fs::remove_dir_all(root);
    }

    #[test]
    fn missing_root_is_an_error_and_removes_nothing() {
        let root = test_dir("missing");
        write(&root.join("a.jpg"), &jpeg_bytes(1));
        let catalog = Catalog::open_in_memory().unwrap();
        index(&catalog, &root);
        std::fs::remove_dir_all(&root).unwrap();
        let cancel = AtomicBool::new(false);
        assert!(index_root(&catalog, &root, &cancel, &mut |_| {}).is_err());
        assert_eq!(catalog.media_count().unwrap(), 1);
    }

    #[test]
    fn cancel_stops_without_removing() {
        let root = test_dir("cancel");
        let jpeg = jpeg_bytes(5);
        for i in 0..20 {
            write(&root.join(format!("{i}.jpg")), &jpeg);
        }
        let catalog = Catalog::open_in_memory().unwrap();
        index(&catalog, &root);
        std::fs::remove_file(root.join("0.jpg")).unwrap();

        let cancel = AtomicBool::new(true);
        let report = index_root(&catalog, &root, &cancel, &mut |_| {}).unwrap();
        assert!(report.cancelled);
        assert_eq!(report.removed, 0);
        assert_eq!(catalog.media_count().unwrap(), 20);

        // Abbruch während der Extraktion: bereits Gelesenes wird geschrieben.
        let fresh = Catalog::open_in_memory().unwrap();
        let cancel = AtomicBool::new(false);
        let report = index_root(&fresh, &root, &cancel, &mut |progress| {
            if progress.phase == IndexPhase::Extracting && progress.done >= 3 {
                cancel.store(true, Ordering::Relaxed);
            }
        })
        .unwrap();
        assert!(report.cancelled);
        assert!((3..=20).contains(&report.added), "{}", report.added);
        assert_eq!(fresh.media_count().unwrap(), report.added);
        let _ = std::fs::remove_dir_all(root);
    }

    #[test]
    fn index_paths_handles_watcher_events() {
        let root = test_dir("paths");
        let jpeg = jpeg_bytes(7);
        write(&root.join("a.jpg"), &jpeg);
        let catalog = Catalog::open_in_memory().unwrap();
        catalog.add_root(&root).unwrap();
        index(&catalog, &root);

        // Neue Datei, neuer Ordner mit Inhalt, Datei in ignoriertem Ordner.
        write(&root.join("b.jpg"), &jpeg);
        write(&root.join("neu").join("c.jpg"), &jpeg);
        write(&root.join(".thumbnails").join("t.jpg"), &jpeg);
        let report = index_paths(
            &catalog,
            &[
                root.join("b.jpg"),
                root.join("b.jpg"),
                root.join("neu"),
                root.join(".thumbnails").join("t.jpg"),
                root.join("a.jpg"),
            ],
        )
        .unwrap();
        assert_eq!((report.added, report.unchanged), (2, 1));
        assert_eq!(catalog.media_count().unwrap(), 3);

        // Gelöschter Ordner und gelöschte Datei.
        std::fs::remove_dir_all(root.join("neu")).unwrap();
        std::fs::remove_file(root.join("b.jpg")).unwrap();
        let report = index_paths(&catalog, &[root.join("neu"), root.join("b.jpg")]).unwrap();
        assert_eq!(report.removed, 2);
        assert_eq!(catalog.media_count().unwrap(), 1);

        // Umbenennung über rename_path behält die ID; danach ist nichts zu tun.
        let id = catalog.id_for_path(&root.join("a.jpg")).unwrap().unwrap();
        std::fs::rename(root.join("a.jpg"), root.join("z.jpg")).unwrap();
        catalog
            .rename_path(&root.join("a.jpg"), &root.join("z.jpg"))
            .unwrap();
        let report = index_paths(&catalog, &[root.join("z.jpg")]).unwrap();
        assert_eq!(report.unchanged, 1);
        assert_eq!(catalog.id_for_path(&root.join("z.jpg")).unwrap(), Some(id));
        let _ = std::fs::remove_dir_all(root);
    }

    #[test]
    fn empty_root_is_treated_as_unmounted() {
        let root = test_dir("unmounted");
        write(&root.join("a.jpg"), &jpeg_bytes(3));
        let catalog = Catalog::open_in_memory().unwrap();
        index(&catalog, &root);
        let id = catalog.id_for_path(&root.join("a.jpg")).unwrap().unwrap();
        catalog.set_rating(&[id], 5).unwrap();
        std::fs::remove_file(root.join("a.jpg")).unwrap();
        let report = index(&catalog, &root);
        assert_eq!(report.removed, 0);
        assert_eq!(report.failed.len(), 1);
        assert_eq!(catalog.media_count().unwrap(), 1);
        // Liegt etwas anderes im Ordner, ist er wirklich leer an Medien → entfernen.
        write(&root.join("liesmich.txt"), b"x");
        let report = index(&catalog, &root);
        assert_eq!(report.removed, 1);
        assert_eq!(catalog.media_count().unwrap(), 0);
        let _ = std::fs::remove_dir_all(root);
    }

    /// Watcher meldet die Wurzel als gelöscht/neu zu scannen, weil das Laufwerk
    /// ausgehängt wurde: nichts darf aus dem Katalog verschwinden.
    #[test]
    fn index_paths_keeps_data_of_unmounted_root() {
        let root = test_dir("paths-unmounted");
        write(&root.join("sub").join("a.jpg"), &jpeg_bytes(4));
        let catalog = Catalog::open_in_memory().unwrap();
        catalog.add_root(&root).unwrap();
        index(&catalog, &root);
        std::fs::remove_dir_all(&root).unwrap();
        let report = index_paths(&catalog, &[root.clone(), root.join("sub")]).unwrap();
        assert_eq!(report.removed, 0);
        assert_eq!(report.failed.len(), 2, "{:?}", report.failed);
        assert_eq!(catalog.media_count().unwrap(), 1);

        // Leere, aber vorhandene Wurzel (Mountpoint ohne Laufwerk).
        std::fs::create_dir_all(&root).unwrap();
        let report = index_paths(&catalog, std::slice::from_ref(&root)).unwrap();
        assert_eq!(report.removed, 0);
        assert_eq!(catalog.media_count().unwrap(), 1);
        let _ = std::fs::remove_dir_all(root);
    }

    /// Nur Groß-/Kleinschreibung geändert (typisch Windows): ID und Nutzerdaten bleiben.
    #[test]
    fn case_only_rename_keeps_user_data() {
        let root = test_dir("case");
        write(&root.join("bild.jpg"), &jpeg_bytes(8));
        let catalog = Catalog::open_in_memory().unwrap();
        index(&catalog, &root);
        let id = catalog.id_for_path(&root.join("bild.jpg")).unwrap().unwrap();
        catalog.set_rating(&[id], 5).unwrap();
        std::fs::rename(root.join("bild.jpg"), root.join("Bild.JPG")).unwrap();
        let report = index(&catalog, &root);
        assert_eq!((report.added, report.removed, report.updated), (0, 0, 1));
        assert_eq!(report.upserted, vec![id]);
        let item = catalog.load_one(id).unwrap().unwrap();
        assert_eq!((item.path, item.rating), (root.join("Bild.JPG"), 5));
        let _ = std::fs::remove_dir_all(root);
    }

    /// Symlinks werden weder von `index_root` noch von `index_paths` aufgenommen
    /// (sonst würde jeder Vollscan sie samt Nutzerdaten wieder entfernen).
    #[cfg(unix)]
    #[test]
    fn symlinks_are_skipped_consistently() {
        let root = test_dir("symlink");
        let outside = test_dir("symlink-target");
        write(&outside.join("x.jpg"), &jpeg_bytes(2));
        std::os::unix::fs::symlink(outside.join("x.jpg"), root.join("link.jpg")).unwrap();
        std::os::unix::fs::symlink(&outside, root.join("linkdir")).unwrap();
        let catalog = Catalog::open_in_memory().unwrap();
        catalog.add_root(&root).unwrap();
        assert_eq!(index(&catalog, &root).added, 0);
        let report = index_paths(
            &catalog,
            &[root.join("link.jpg"), root.join("linkdir"), root.join("linkdir").join("x.jpg")],
        )
        .unwrap();
        assert_eq!(report.added, 0);
        assert_eq!(catalog.media_count().unwrap(), 0);
        let _ = std::fs::remove_dir_all(root);
        let _ = std::fs::remove_dir_all(outside);
    }

    #[test]
    fn umlaut_paths_and_folder_rename() {
        let root = test_dir("umlaut");
        let jpeg = jpeg_bytes(9);
        write(&root.join("Ürlaub Straße").join("Bild ä 1.JPG"), &jpeg);
        let catalog = Catalog::open_in_memory().unwrap();
        let report = index(&catalog, &root);
        assert_eq!(report.added, 1);
        let item = &catalog.load_all().unwrap()[0];
        assert_eq!(item.path, root.join("Ürlaub Straße").join("Bild ä 1.JPG"));
        assert!(item.path.is_absolute());

        // Ordner umbenennen (Watcher-Pfad): Nutzerdaten bleiben, nichts neu zu lesen.
        catalog.set_favorite(&[item.id], true).unwrap();
        std::fs::rename(root.join("Ürlaub Straße"), root.join("Reise ö")).unwrap();
        catalog
            .rename_path(&root.join("Ürlaub Straße"), &root.join("Reise ö"))
            .unwrap();
        let report = index(&catalog, &root);
        assert_eq!((report.added, report.removed, report.unchanged), (0, 0, 1));
        assert!(catalog.load_one(item.id).unwrap().unwrap().favorite);

        let _ = std::fs::remove_dir_all(root);
    }

    /// Echte Beispielfotos mit EXIF/GPS (Ordner aus `MEDIASORTER_SAMPLE_PHOTOS`).
    /// `MEDIASORTER_SAMPLE_PHOTOS=<dir> cargo test --lib indexer -- --ignored real_sample_photos`
    #[test]
    #[ignore]
    fn real_sample_photos() {
        let Some(dir) = std::env::var_os("MEDIASORTER_SAMPLE_PHOTOS").map(PathBuf::from) else {
            panic!("MEDIASORTER_SAMPLE_PHOTOS nicht gesetzt");
        };
        let catalog = Catalog::open_in_memory().unwrap();
        catalog.add_root(&dir).unwrap();
        let report = index(&catalog, &dir);
        assert!(report.failed.is_empty(), "{:?}", report.failed);
        assert!(report.added > 0);
        for item in catalog.load_all().unwrap() {
            println!(
                "{} {:?} taken={:?} gps={:?} {:?} {:?}x{:?}",
                item.path.display(),
                item.kind(),
                item.taken(),
                item.record
                    .location
                    .as_ref()
                    .map(|l| (l.latitude, l.longitude)),
                item.record.camera_model,
                item.record.width,
                item.record.height
            );
            assert!(item.taken_ts.is_some());
        }
        let gps = catalog.pending(crate::catalog::Task::Geo, 100).unwrap();
        println!("Geo ausstehend: {}", gps.len());
        let faces = catalog.pending(crate::catalog::Task::Faces, 100).unwrap();
        assert!(faces
            .iter()
            .all(|(_, path)| !crate::scanner::is_video(path)));
        assert_eq!(index(&catalog, &dir).unchanged, report.added);
    }

    #[test]
    fn ignored_dir_names() {
        for name in [
            ".git",
            ".thumbnails",
            "@eaDir",
            "$RECYCLE.BIN",
            "System Volume Information",
        ] {
            assert!(is_ignored_dir(std::ffi::OsStr::new(name)), "{name}");
        }
        assert!(!is_ignored_dir(std::ffi::OsStr::new("Urlaub 2023")));
    }

    /// 5 000 unveränderte Dateien erneut indizieren.
    /// `cargo test --release --lib indexer -- --ignored --nocapture`
    #[test]
    #[ignore]
    fn bench_reindex_5k_unchanged() {
        let root = test_dir("bench");
        let jpeg = jpeg_bytes(42);
        for i in 0..5_000 {
            write(
                &root
                    .join(format!("ordner{:02}", i / 100))
                    .join(format!("IMG_{i:04}.jpg")),
                &jpeg,
            );
        }
        let dir = test_dir("bench-db");
        let catalog = Catalog::open(&dir.join("catalog.sqlite3")).unwrap();
        catalog.add_root(&root).unwrap();
        let started = Instant::now();
        let report = index(&catalog, &root);
        println!(
            "Erstindizierung 5k: {:?} ({} neu)",
            started.elapsed(),
            report.added
        );
        assert_eq!(report.added, 5_000);

        let started = Instant::now();
        let report = index(&catalog, &root);
        let elapsed = started.elapsed();
        println!("Re-Index 5k unverändert: {elapsed:?}");
        assert_eq!(report.unchanged, 5_000);
        assert!(elapsed < Duration::from_secs(2), "zu langsam: {elapsed:?}");
        drop(catalog);
        let _ = std::fs::remove_dir_all(root);
        let _ = std::fs::remove_dir_all(dir);
    }
}
