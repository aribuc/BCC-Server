//! Ordnerüberwachung (rekursiv) auf Basis von `notify-debouncer-full`.
//!
//! Rohereignisse des Betriebssystems (inotify unter Linux, ReadDirectoryChangesW unter Windows)
//! werden entprellt (Standard 1 s) und auf wenige, für den Katalog relevante Änderungen
//! abgebildet ([`FsChange`]). Gemeldet werden nur Medien-Dateien (`scanner::media_kind`) und
//! Ordner.
//!
//! Semantik der Varianten (für den Aufrufer):
//! - `Changed(datei)`: Mediendatei neu oder verändert → neu indizieren (`indexer::index_paths`).
//!   Die Datei kann inzwischen schon wieder fehlen (dann entfernen).
//! - `Removed(pfad)`: Mediendatei oder **Ordner** verschwunden (gelöscht, in den Papierkorb oder
//!   aus der Überwachung hinaus verschoben). Bei Ordnern alle Medien unterhalb entfernen.
//! - `Renamed { from, to }`: Datei oder Ordner umbenannt/verschoben (innerhalb der Überwachung).
//!   Bei Ordnern gilt die Umbenennung für alle Pfade mit Präfix `from`.
//! - `Rescan(ordner)`: Inhalt unterhalb von `ordner` ist in unbekannter Weise verändert
//!   (Ereignis-Überlauf, Backend-Fehler → Wurzel; oder ein neu angelegter / hineinverschobener
//!   Ordner) → Teilbaum vollständig abgleichen (wie `indexer::index_root`).
//!
//! Innerhalb eines Takts bleibt die Reihenfolge erhalten; `Rescan`s stehen immer am Ende.
//!
//! Plattform-Besonderheiten:
//! - Linux/inotify liefert Umbenennungen mit Cookie; der Debouncer verbindet sie zu einem
//!   `Name(Both)`-Ereignis. Gelöschte Ordner sind am `ISDIR`-Flag erkennbar. inotify meldet auch
//!   Öffnen/Lesen – das wird ignoriert, damit die eigene Vorschau-Erzeugung keine Schleife auslöst.
//! - Windows/ReadDirectoryChangesW liefert Umbenennungen als `OLD_NAME`/`NEW_NAME`-Paar ohne
//!   Cookie (der Debouncer verbindet sie per File-ID; gelingt das nicht, verbinden wir
//!   aufeinanderfolgende `From`/`To` im selben Ordner selbst). Verschieben in einen *anderen*
//!   Ordner meldet Windows dagegen als `REMOVED` + `ADDED`; solche Paare werden per eindeutigem
//!   Dateinamen wieder zu `Renamed` zusammengesetzt, damit Bewertungen/Tags erhalten bleiben.
//!   `REMOVED` sagt nicht, ob es ein Ordner war – dafür führen wir eine Menge bekannter Ordner.
//!   Ordner melden außerdem `MODIFIED`, wenn sich ihr Inhalt ändert; das wird ignoriert.
//! - Verschwindet eine Wurzel selbst (gelöscht, Laufwerk getrennt), wird bewusst nichts gemeldet,
//!   damit Nutzerdaten im Katalog nicht verloren gehen.

use std::{
    collections::{BTreeMap, BTreeSet, HashMap, HashSet},
    ffi::OsString,
    path::{Path, PathBuf},
    sync::{
        atomic::{AtomicBool, Ordering},
        Arc, Mutex, MutexGuard,
    },
    time::{Duration, Instant},
};

use anyhow::{bail, Context, Result};
use notify_debouncer_full::{
    new_debouncer_opt,
    notify::{
        self,
        event::{AccessKind, AccessMode, MetadataKind, ModifyKind, RemoveKind, RenameMode},
        Config, EventKind, RecommendedWatcher, RecursiveMode,
    },
    DebounceEventResult, DebouncedEvent, Debouncer, RecommendedCache,
};

use crate::scanner::media_kind;

/// Standard-Entprellzeit.
pub const DEFAULT_DEBOUNCE: Duration = Duration::from_secs(1);

/// Eine für den Katalog relevante Dateisystem-Änderung (siehe Moduldoku für die Semantik).
#[derive(Clone, Debug, PartialEq, Eq, Hash)]
pub enum FsChange {
    Changed(PathBuf),
    Removed(PathBuf),
    Renamed { from: PathBuf, to: PathBuf },
    Rescan(PathBuf),
}

/// Rekursive Überwachung beliebig vieler Wurzelordner.
///
/// Der Callback läuft auf einem Hintergrund-Thread des Debouncers und bekommt pro Entprell-Takt
/// eine deduplizierte, geordnete, nie leere Liste. Nach dem Drop des `Watcher` wird er nicht mehr
/// aufgerufen (ein gerade laufender Aufruf darf noch zu Ende laufen).
pub struct Watcher {
    /// Geteilt mit dem Ereignis-Thread, damit dieser neue Ordner in nicht-rekursiv überwachten
    /// Bereichen nachmelden kann. Sperr-Reihenfolge: erst `debouncer`, dann `state`.
    debouncer: Arc<Mutex<Option<Debounced>>>,
    state: Arc<Mutex<State>>,
    active: Arc<AtomicBool>,
}

type Debounced = Debouncer<RecommendedWatcher, RecommendedCache>;

/// Beim Backend angemeldete Pfade einer Wurzel. Normalfall: nur `(wurzel, Recursive)`. Enthält
/// der Baum unlesbare Ordner (z. B. `lost+found` auf einem Laufwerk), scheitert die rekursive
/// Anmeldung unter Linux komplett; dann werden deren Vorfahren nicht-rekursiv und alle lesbaren
/// Geschwister-Teilbäume rekursiv angemeldet.
type Segments = Vec<(PathBuf, RecursiveMode)>;

impl Watcher {
    /// Erstellt einen Watcher mit [`DEFAULT_DEBOUNCE`].
    pub fn new(on_changes: impl Fn(Vec<FsChange>) + Send + 'static) -> Result<Self> {
        Self::with_debounce(DEFAULT_DEBOUNCE, on_changes)
    }

    /// Wie [`Watcher::new`], aber mit frei wählbarer Entprellzeit (mindestens 10 ms).
    pub fn with_debounce(
        debounce: Duration,
        on_changes: impl Fn(Vec<FsChange>) + Send + 'static,
    ) -> Result<Self> {
        // 0 ergäbe im Debouncer eine Tick-Rate von 0 → Dauerschleife.
        let debounce = debounce.max(Duration::from_millis(10));
        let state = Arc::new(Mutex::new(State::new(cfg!(windows))));
        let active = Arc::new(AtomicBool::new(true));
        let shared: Arc<Mutex<Option<Debounced>>> = Arc::new(Mutex::new(None));
        let handler_state = Arc::clone(&state);
        let handler_active = Arc::clone(&active);
        let handler_debouncer = Arc::clone(&shared);
        let emit = Arc::new(Mutex::new(Emitter { parking: MoveParking::default(), on_changes: Box::new(on_changes) }));
        let handler_emit = Arc::clone(&emit);
        let handler = move |result: DebounceEventResult| {
            if !handler_active.load(Ordering::Acquire) {
                return;
            }
            let (changes, attach) = {
                let mut state = lock(&handler_state);
                let changes = match result {
                    Ok(events) => state.translate(&events, &probe_fs),
                    Err(errors) => {
                        // Backend-Fehler (z. B. inotify-Limit, Lesefehler): Ereignisse können
                        // verloren sein → betroffene Wurzeln neu abgleichen.
                        let paths: Vec<PathBuf> = errors
                            .iter()
                            .flat_map(|e| e.paths.iter().cloned())
                            .collect();
                        state.rescan_for(&paths)
                    }
                };
                let attach = state.dirs_to_attach(&changes);
                (changes, attach)
            };
            if !attach.is_empty() {
                attach_dirs(&handler_debouncer, &handler_state, attach);
            }
            if !changes.is_empty() && handler_active.load(Ordering::Acquire) {
                let mut out = lock(&handler_emit);
                let changes = if cfg!(windows) { out.parking.step(changes, &probe_fs, Instant::now()) } else { changes };
                out.emit(changes);
            }
        };
        // Symlinks nicht folgen – wie der Scanner. Sonst würde z. B. ein Link auf das
        // Home-Verzeichnis das inotify-Limit sprengen und Pfade melden, die der Index nicht kennt.
        let config = Config::default().with_follow_symlinks(false);
        let debouncer = new_debouncer_opt::<_, RecommendedWatcher, RecommendedCache>(
            debounce,
            None,
            handler,
            RecommendedCache::new(),
            config,
        )
        .context("Die Ordnerüberwachung konnte nicht gestartet werden")?;
        *lock(&shared) = Some(debouncer);
        if cfg!(windows) {
            // Zurückgehaltene Entfernungen melden, wenn kein Gegenstück mehr kam.
            let (emit, active) = (Arc::clone(&emit), Arc::clone(&active));
            let wait = (debounce * 3 / 2).max(Duration::from_millis(30));
            std::thread::Builder::new()
                .name("watcher-parking".into())
                .spawn(move || loop {
                    std::thread::sleep(debounce / 2);
                    if !active.load(Ordering::Acquire) {
                        break;
                    }
                    let mut out = lock(&emit);
                    let due = out.parking.expire(Instant::now(), wait);
                    out.emit(due);
                })
                .context("Die Ordnerüberwachung konnte nicht gestartet werden")?;
        }
        Ok(Self {
            debouncer: shared,
            state,
            active,
        })
    }

    /// Überwacht `root` rekursiv. Mehrfaches Überwachen desselben Ordners ist ein No-op;
    /// verschachtelte Wurzeln sind erlaubt. Liest einmal den Ordnerbaum ein (blockierend,
    /// bei großen Bibliotheken ggf. im Hintergrund-Thread aufrufen). Unlesbare Unterordner
    /// werden übersprungen; Fehler nur, wenn `root` selbst nicht überwacht werden kann.
    pub fn watch(&mut self, root: &Path) -> Result<()> {
        let root = std::path::absolute(root)
            .with_context(|| format!("Ungültiger Ordnerpfad: {}", root.display()))?;
        if !root.is_dir() {
            bail!(
                "Der Ordner „{}“ existiert nicht oder ist kein Ordner.",
                root.display()
            );
        }
        let mut guard = lock(&self.debouncer);
        let debouncer = guard
            .as_mut()
            .context("Die Ordnerüberwachung ist bereits beendet")?;
        let (covered, inner) = {
            let state = lock(&self.state);
            if state.roots.iter().any(|r| r.path == root) {
                return Ok(());
            }
            let covered = state
                .roots
                .iter()
                .any(|r| r.is_registered() && root.starts_with(&r.path));
            let inner: Vec<(PathBuf, Segments)> = state
                .roots
                .iter()
                .filter(|r| r.is_registered() && r.path.starts_with(&root))
                .map(|r| (r.path.clone(), r.watches.clone()))
                .collect();
            (covered, inner)
        };
        let mut watches = Segments::new();
        if !covered {
            // Innere Wurzeln vorher abmelden: inotify entfernt beim Abmelden alle Watches
            // unterhalb, das würde sonst die neue äußere Überwachung beschädigen.
            for (_, segments) in &inner {
                unregister(debouncer, segments);
            }
            if let Err(error) = register(debouncer, &backend_path(&root), &mut watches) {
                let mut state = lock(&self.state);
                for (path, _) in &inner {
                    let mut segments = Segments::new();
                    let _ = register(debouncer, &backend_path(path), &mut segments);
                    if let Some(entry) = state.roots.iter_mut().find(|r| r.path == *path) {
                        entry.watches = segments;
                    }
                }
                return Err(error).with_context(|| {
                    format!(
                        "Der Ordner „{}“ kann nicht überwacht werden",
                        root.display()
                    )
                });
            }
        }
        // Bei einer verschachtelten Wurzel kennt die Ordnermenge den Teilbaum bereits.
        let dirs = if covered { Vec::new() } else { walk_dirs(&root) };
        let mut state = lock(&self.state);
        for entry in state.roots.iter_mut() {
            if inner.iter().any(|(path, _)| *path == entry.path) {
                entry.watches.clear();
            }
        }
        state.roots.push(RootEntry {
            path: root,
            watches,
        });
        state.dirs.extend(dirs);
        Ok(())
    }

    /// Beendet die Überwachung von `root`. Unbekannte Wurzeln werden ignoriert. Innere Wurzeln
    /// werden danach selbst angemeldet; gelingt das nicht, werden sie aus [`Watcher::roots`]
    /// entfernt und ein Fehler zurückgegeben (erneut `watch` aufrufen).
    pub fn unwatch(&mut self, root: &Path) -> Result<()> {
        let root = std::path::absolute(root)
            .with_context(|| format!("Ungültiger Ordnerpfad: {}", root.display()))?;
        let mut guard = lock(&self.debouncer);
        let debouncer = guard
            .as_mut()
            .context("Die Ordnerüberwachung ist bereits beendet")?;
        let (segments, inner) = {
            let state = lock(&self.state);
            let Some(entry) = state.roots.iter().find(|r| r.path == root) else {
                return Ok(());
            };
            let inner: Vec<PathBuf> = state
                .roots
                .iter()
                .filter(|r| r.path != root && r.path.starts_with(&root))
                .map(|r| r.path.clone())
                .collect();
            (entry.watches.clone(), inner)
        };

        // Innere Wurzeln, die danach keinen überwachten Vorfahren mehr haben, selbst anmelden.
        let mut reregistered: Vec<(PathBuf, Segments)> = Vec::new();
        let mut failed: Vec<PathBuf> = Vec::new();
        if !segments.is_empty() {
            // Fehler (z. B. Ordner schon gelöscht → Backend hat die Watches bereits entfernt)
            // sind hier bedeutungslos.
            unregister(debouncer, &segments);
            for path in &inner {
                let has_ancestor = inner.iter().any(|o| o != path && path.starts_with(o));
                if has_ancestor {
                    continue;
                }
                let mut watches = Segments::new();
                match register(debouncer, &backend_path(path), &mut watches) {
                    Ok(()) => reregistered.push((path.clone(), watches)),
                    Err(_) => failed.push(path.clone()),
                }
            }
        }

        let keep: Vec<PathBuf> = inner
            .iter()
            .filter(|p| !failed.contains(p))
            .flat_map(|p| walk_dirs(p))
            .collect();
        let mut state = lock(&self.state);
        state
            .roots
            .retain(|r| r.path != root && !failed.contains(&r.path));
        for (path, watches) in reregistered {
            if let Some(entry) = state.roots.iter_mut().find(|r| r.path == path) {
                entry.watches = watches;
            }
        }
        let still_covered = state.roots.iter().any(|r| root.starts_with(&r.path));
        if !still_covered {
            remove_prefix(&mut state.dirs, &root);
            state.dirs.extend(keep);
        }
        drop(state);
        if !failed.is_empty() {
            let list: Vec<String> = failed.iter().map(|p| p.display().to_string()).collect();
            bail!(
                "Die Überwachung von „{}“ konnte nicht fortgesetzt werden.",
                list.join("“, „")
            );
        }
        Ok(())
    }

    /// Aktuell überwachte Wurzeln (absolut, in Reihenfolge des Hinzufügens).
    pub fn roots(&self) -> Vec<PathBuf> {
        lock(&self.state)
            .roots
            .iter()
            .map(|r| r.path.clone())
            .collect()
    }
}

impl Drop for Watcher {
    fn drop(&mut self) {
        self.active.store(false, Ordering::Release);
        if let Some(debouncer) = lock(&self.debouncer).take() {
            debouncer.stop_nonblocking();
        }
    }
}

/// Pfad, unter dem das Backend `root` anmeldet. Ist `root` selbst ein Symlink, würde notify ihn
/// wegen `follow_symlinks(false)` stillschweigend auslassen; ein abschließender Trenner lässt den
/// Kernel ihn auflösen, die gemeldeten Pfade beginnen trotzdem mit `root`.
fn backend_path(root: &Path) -> PathBuf {
    match std::fs::symlink_metadata(root) {
        Ok(meta) if meta.file_type().is_symlink() => root.join(""),
        _ => root.to_path_buf(),
    }
}

fn is_limit(error: &notify::Error) -> bool {
    matches!(error.kind, notify::ErrorKind::MaxFilesWatch)
}

/// Meldet `root` rekursiv an. Schlägt das fehl (unter Linux genügt ein einziger unlesbarer
/// Unterordner), wird `root` nicht-rekursiv angemeldet und jeder Unterordner einzeln versucht;
/// unlesbare werden übersprungen. Bei Fehler sind alle Teil-Anmeldungen zurückgenommen.
fn register(
    debouncer: &mut Debounced,
    root: &Path,
    out: &mut Segments,
) -> notify::Result<()> {
    let start = out.len();
    let result = register_tree(debouncer, root, out);
    if result.is_err() {
        let partial = out.split_off(start);
        unregister(debouncer, &partial);
    }
    result
}

fn register_tree(
    debouncer: &mut Debounced,
    dir: &Path,
    out: &mut Segments,
) -> notify::Result<()> {
    match debouncer.watch(dir, RecursiveMode::Recursive) {
        Ok(()) => {
            out.push((dir.to_path_buf(), RecursiveMode::Recursive));
            return Ok(());
        }
        Err(error) => {
            // notify lässt bei Abbruch mitten im Baum Teil-Watches zurück.
            let _ = debouncer.unwatch(dir);
            if is_limit(&error) {
                return Err(error);
            }
        }
    }
    debouncer.watch(dir, RecursiveMode::NonRecursive)?;
    out.push((dir.to_path_buf(), RecursiveMode::NonRecursive));
    let children: Vec<PathBuf> = match std::fs::read_dir(dir) {
        Ok(entries) => entries
            .filter_map(|entry| entry.ok())
            .filter(|entry| entry.file_type().is_ok_and(|t| t.is_dir()))
            .map(|entry| entry.path())
            .collect(),
        Err(_) => Vec::new(),
    };
    for child in children {
        match register_tree(debouncer, &child, out) {
            Err(error) if is_limit(&error) => return Err(error),
            // unlesbar oder inzwischen verschwunden → überspringen
            _ => {}
        }
    }
    Ok(())
}

fn unregister(debouncer: &mut Debounced, segments: &Segments) {
    for (path, _) in segments.iter().rev() {
        let _ = debouncer.unwatch(path);
    }
}

/// Neue Ordner direkt in einem nur nicht-rekursiv überwachten Ordner meldet das Backend nicht
/// selbst an – das übernimmt hier der Ereignis-Thread.
fn attach_dirs(debouncer: &Mutex<Option<Debounced>>, state: &Mutex<State>, dirs: Vec<PathBuf>) {
    let mut guard = lock(debouncer);
    let Some(debouncer) = guard.as_mut() else {
        return;
    };
    for dir in dirs {
        // Symlinks werden (wie vom Scanner) nicht verfolgt.
        if std::fs::symlink_metadata(&dir).map_or(true, |m| m.file_type().is_symlink()) {
            continue;
        }
        let mut segments = Segments::new();
        if register(debouncer, &dir, &mut segments).is_err() {
            continue; // Rescan(dir) wurde bereits gemeldet
        }
        let mut state = lock(state);
        let owner = state.roots.iter_mut().find(|r| {
            r.watches
                .iter()
                .any(|(p, mode)| *mode == RecursiveMode::NonRecursive && dir.parent() == Some(p))
        });
        match owner {
            Some(entry) => {
                entry.watches.retain(|(p, _)| *p != dir);
                entry.watches.extend(segments);
            }
            // Wurzel inzwischen abgemeldet
            None => unregister(debouncer, &segments),
        }
    }
}

fn lock<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
}

/// Dateisystem-Abfrage: `None` = existiert nicht, `Some(true)` = Ordner, `Some(false)` = Datei.
type Probe<'a> = &'a dyn Fn(&Path) -> Option<bool>;

fn probe_fs(path: &Path) -> Option<bool> {
    std::fs::metadata(path).ok().map(|m| m.is_dir())
}

fn is_media(path: &Path) -> bool {
    media_kind(path).is_some()
}

/// Alle Ordner unterhalb von `root` (inklusive `root`).
fn walk_dirs(root: &Path) -> Vec<PathBuf> {
    walkdir::WalkDir::new(root)
        .into_iter()
        .filter_map(|entry| entry.ok())
        .filter(|entry| entry.file_type().is_dir())
        .map(|entry| entry.into_path())
        .collect()
}

/// Entfernt `prefix` und alle Nachfahren und gibt sie zurück. `PathBuf` vergleicht
/// komponentenweise, daher liegen Nachfahren in der sortierten Menge direkt hinter dem Präfix.
fn remove_prefix(dirs: &mut BTreeSet<PathBuf>, prefix: &Path) -> Vec<PathBuf> {
    let doomed: Vec<PathBuf> = dirs
        .range(prefix.to_path_buf()..)
        .take_while(|p| p.starts_with(prefix))
        .cloned()
        .collect();
    for path in &doomed {
        dirs.remove(path);
    }
    doomed
}

struct RootEntry {
    path: PathBuf,
    /// Beim Backend angemeldete Pfade (leer bei Wurzeln innerhalb einer anderen Wurzel).
    watches: Segments,
}

impl RootEntry {
    fn is_registered(&self) -> bool {
        !self.watches.is_empty()
    }
}

/// Zustand für die Übersetzung von Rohereignissen.
struct State {
    roots: Vec<RootEntry>,
    /// Bekannte Ordner unterhalb der Wurzeln (für Windows, das bei `REMOVED` den Typ nicht nennt,
    /// und für Umbenennungen, deren Gegenstück fehlt).
    dirs: BTreeSet<PathBuf>,
    /// `REMOVED`+`ADDED` mit gleichem Namen zu `Renamed` verbinden (Windows-Verhalten).
    pair_moves: bool,
}

/// Zwischenschritt: vereinfachte Rohereignisse.
#[derive(Debug)]
enum Raw {
    Rescan(Option<PathBuf>),
    Created(PathBuf),
    Modified(PathBuf),
    /// `Some(true)`, wenn das Backend sicher einen Ordner meldet.
    Removed(PathBuf, Option<bool>),
    Renamed(PathBuf, PathBuf),
}

/// Herkunft einer übersetzten Änderung (für Verschiebe-Paarung und Bereinigung).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Origin {
    Appeared { dir: bool },
    Vanished { dir: bool },
    Other,
}

impl State {
    fn new(pair_moves: bool) -> Self {
        Self {
            roots: Vec::new(),
            dirs: BTreeSet::new(),
            pair_moves,
        }
    }

    fn is_root(&self, path: &Path) -> bool {
        self.roots.iter().any(|r| r.path == path)
    }

    /// Liegt `path` in (oder auf) einer aktuell überwachten Wurzel?
    fn inside(&self, path: &Path) -> bool {
        self.roots.iter().any(|r| path.starts_with(&r.path))
    }

    /// Ereignisse außerhalb der Wurzeln verwerfen (z. B. noch gepufferte Ereignisse einer gerade
    /// abgemeldeten Wurzel – die App hat deren Medien schon entfernt). Umbenennungen über die
    /// Grenze werden zu Verschwinden bzw. Auftauchen.
    fn scope(&self, raw: Raw) -> Option<Raw> {
        match raw {
            Raw::Rescan(_) => Some(raw),
            Raw::Created(ref p) | Raw::Modified(ref p) | Raw::Removed(ref p, _) => {
                self.inside(p).then_some(raw)
            }
            Raw::Renamed(from, to) => match (self.inside(&from), self.inside(&to)) {
                (true, true) => Some(Raw::Renamed(from, to)),
                (true, false) => Some(Raw::Removed(from, None)),
                (false, true) => Some(Raw::Created(to)),
                (false, false) => None,
            },
        }
    }

    /// Neue (oder hineinbenannte) Ordner, deren Elternordner nur nicht-rekursiv überwacht wird.
    fn dirs_to_attach(&self, changes: &[FsChange]) -> Vec<PathBuf> {
        let flat: Vec<&Path> = self
            .roots
            .iter()
            .flat_map(|r| r.watches.iter())
            .filter(|(_, mode)| *mode == RecursiveMode::NonRecursive)
            .map(|(p, _)| p.as_path())
            .collect();
        if flat.is_empty() {
            return Vec::new();
        }
        changes
            .iter()
            .filter_map(|change| match change {
                FsChange::Rescan(p) if !self.is_root(p) => Some(p),
                FsChange::Renamed { to, .. } if self.dirs.contains(to) => Some(to),
                _ => None,
            })
            .filter(|p| p.parent().is_some_and(|parent| flat.contains(&parent)))
            .cloned()
            .collect()
    }

    /// `Rescan` für die Wurzeln, die `paths` enthalten (ohne Pfade bzw. ohne Treffer: alle).
    fn rescan_for(&self, paths: &[PathBuf]) -> Vec<FsChange> {
        let matching: Vec<PathBuf> = self
            .roots
            .iter()
            .filter(|r| paths.iter().any(|p| p.starts_with(&r.path)))
            .map(|r| r.path.clone())
            .collect();
        let targets = if matching.is_empty() {
            self.roots.iter().map(|r| r.path.clone()).collect()
        } else {
            matching
        };
        let changes = targets
            .into_iter()
            .map(|p| (FsChange::Rescan(p), Origin::Other))
            .collect();
        normalize(changes, &|_: &Path| None)
    }

    fn translate(&mut self, events: &[DebouncedEvent], probe: Probe) -> Vec<FsChange> {
        let mut out: Vec<(FsChange, Origin)> = Vec::new();
        for item in simplify(events) {
            let Some(item) = self.scope(item) else {
                continue;
            };
            match item {
                Raw::Rescan(path) => {
                    let paths: Vec<PathBuf> = path.into_iter().collect();
                    for change in self.rescan_for(&paths) {
                        if let FsChange::Rescan(root) = &change {
                            // Ordnermenge des Teilbaums neu aufbauen.
                            remove_prefix(&mut self.dirs, root);
                            self.dirs.extend(walk_dirs(root));
                        }
                        out.push((change, Origin::Other));
                    }
                }
                Raw::Created(path) => match probe(&path) {
                    Some(true) => {
                        // Schon bekannt (z. B. vom Elternordner im selben Takt mit erfasst)?
                        // Dann nicht jede Ebene eines hineinkopierten Baums erneut durchlaufen.
                        if self.dirs.insert(path.clone()) {
                            self.dirs.extend(walk_dirs(&path));
                        }
                        out.push((FsChange::Rescan(path), Origin::Appeared { dir: true }));
                    }
                    _ if is_media(&path) => {
                        out.push((FsChange::Changed(path), Origin::Appeared { dir: false }));
                    }
                    _ => {}
                },
                Raw::Modified(path) => {
                    // Ordner melden Änderungen ihres Inhalts (Windows) bzw. Attribute – ignorieren.
                    if probe(&path) != Some(true) && !self.dirs.contains(&path) && is_media(&path) {
                        out.push((FsChange::Changed(path), Origin::Other));
                    }
                }
                Raw::Removed(path, folder) => {
                    if self.is_root(&path) {
                        continue;
                    }
                    if folder == Some(true) || self.dirs.contains(&path) {
                        remove_prefix(&mut self.dirs, &path);
                        out.push((FsChange::Removed(path), Origin::Vanished { dir: true }));
                    } else if is_media(&path) {
                        out.push((FsChange::Removed(path), Origin::Vanished { dir: false }));
                    }
                }
                Raw::Renamed(from, to) => {
                    if self.dirs.contains(&from) || probe(&to) == Some(true) {
                        for dir in remove_prefix(&mut self.dirs, &from) {
                            if let Ok(rest) = dir.strip_prefix(&from) {
                                self.dirs.insert(to.join(rest));
                            }
                        }
                        self.dirs.insert(to.clone());
                        out.push((FsChange::Renamed { from, to }, Origin::Other));
                        continue;
                    }
                    match (is_media(&from), is_media(&to)) {
                        (true, true) => out.push((FsChange::Renamed { from, to }, Origin::Other)),
                        (true, false) => {
                            out.push((FsChange::Removed(from), Origin::Vanished { dir: false }))
                        }
                        // z. B. "bild.jpg.part" → "bild.jpg" (Download/Speichern über Temp-Datei)
                        (false, true) => {
                            out.push((FsChange::Changed(to), Origin::Appeared { dir: false }))
                        }
                        (false, false) => {}
                    }
                }
            }
        }
        if self.pair_moves {
            out = pair_moves(out, probe);
        }
        normalize(follow_renames(out), probe)
    }
}

/// Wandelt Debouncer-Ereignisse in [`Raw`] um und verbindet unverbundene `From`/`To`-Paare im
/// selben Ordner (Windows `OLD_NAME`/`NEW_NAME`, falls der Debouncer sie nicht per File-ID
/// zuordnen konnte). Zwischen den beiden dürfen wenige andere Ereignisse liegen (z. B.
/// `MODIFIED` des Elternordners), aber kein weiteres `From`.
fn simplify(events: &[DebouncedEvent]) -> Vec<Raw> {
    const LOOKAHEAD: usize = 4;
    let is_from = |e: &DebouncedEvent| {
        matches!(
            e.kind,
            EventKind::Modify(ModifyKind::Name(RenameMode::From))
        )
    };
    let is_to =
        |e: &DebouncedEvent| matches!(e.kind, EventKind::Modify(ModifyKind::Name(RenameMode::To)));

    let mut out = Vec::new();
    let mut consumed: HashSet<usize> = HashSet::new();
    for (index, event) in events.iter().enumerate() {
        if consumed.contains(&index) {
            continue;
        }
        if event.need_rescan() {
            out.push(Raw::Rescan(event.paths.first().cloned()));
            continue;
        }
        let Some(path) = event.paths.first().cloned() else {
            continue;
        };
        match event.kind {
            EventKind::Create(_) => out.push(Raw::Created(path)),
            EventKind::Remove(kind) => {
                let folder = match kind {
                    RemoveKind::Folder => Some(true),
                    RemoveKind::File => Some(false),
                    _ => None,
                };
                out.push(Raw::Removed(path, folder));
            }
            EventKind::Modify(ModifyKind::Name(mode)) => match mode {
                RenameMode::Both => {
                    if let Some(to) = event.paths.get(1).cloned() {
                        out.push(Raw::Renamed(path, to));
                    }
                }
                RenameMode::From => {
                    let partner = events
                        .iter()
                        .enumerate()
                        .skip(index + 1)
                        .take(LOOKAHEAD)
                        .take_while(|(i, e)| !is_from(e) && !consumed.contains(i))
                        .find(|(_, e)| {
                            // Verschiedene Cookies (inotify) = zwei verschiedene Vorgänge
                            // (hinaus- und hineinverschoben), keine Umbenennung.
                            is_to(e)
                                && e.attrs.tracker() == event.attrs.tracker()
                                && e.paths
                                    .first()
                                    .is_some_and(|to| to.parent() == path.parent())
                        })
                        .map(|(i, e)| (i, e.paths[0].clone()));
                    match partner {
                        Some((partner_index, to)) => {
                            consumed.insert(partner_index);
                            out.push(Raw::Renamed(path, to));
                        }
                        None => out.push(Raw::Removed(path, None)),
                    }
                }
                RenameMode::To => out.push(Raw::Created(path)),
                RenameMode::Any => {
                    if path.exists() {
                        out.push(Raw::Created(path));
                    } else {
                        out.push(Raw::Removed(path, None));
                    }
                }
                RenameMode::Other => {}
            },
            EventKind::Modify(ModifyKind::Metadata(MetadataKind::AccessTime)) => {}
            EventKind::Modify(_) => out.push(Raw::Modified(path)),
            // Nur abgeschlossenes Schreiben ist interessant; Öffnen/Lesen (z. B. durch die eigene
            // Vorschau-Erzeugung) darf keine Rückkopplung auslösen.
            EventKind::Access(AccessKind::Close(AccessMode::Write)) => {
                out.push(Raw::Modified(path))
            }
            EventKind::Access(_) | EventKind::Any | EventKind::Other => {}
        }
    }
    out
}

/// Änderungen, die *vor* einer Umbenennung ihres Pfads (oder eines Elternordners) im selben Takt
/// liegen, tragen noch den alten Pfad (der Debouncer schreibt nur die Warteschlange des
/// umbenannten Elements um, nicht die seiner Kinder). Beispiel: Datei in Ordner kopiert, Ordner
/// sofort umbenannt. Solche `Changed` werden auf den neuen Pfad umgeschrieben und hinter das
/// `Renamed` gestellt – sonst würde die App den alten (fehlenden) Pfad indizieren bzw. entfernen
/// und die Datei unter dem neuen Pfad nie aufnehmen.
fn follow_renames(changes: Vec<(FsChange, Origin)>) -> Vec<(FsChange, Origin)> {
    if !changes
        .iter()
        .any(|(c, _)| matches!(c, FsChange::Renamed { .. }))
    {
        return changes;
    }
    let mut out: Vec<Option<(FsChange, Origin)>> = Vec::with_capacity(changes.len());
    // Pfad eines noch offenen `Changed` → Position in `out`
    let mut pending: BTreeMap<PathBuf, usize> = BTreeMap::new();
    for (change, origin) in changes {
        match change {
            FsChange::Changed(path) => {
                if let Some(earlier) = pending.insert(path.clone(), out.len()) {
                    out[earlier] = None; // nur das letzte Vorkommen zählt
                }
                out.push(Some((FsChange::Changed(path), origin)));
            }
            FsChange::Renamed { from, to } => {
                let moved: Vec<(PathBuf, usize)> = pending
                    .range(from.clone()..)
                    .take_while(|(p, _)| p.starts_with(&from))
                    .map(|(p, i)| (p.clone(), *i))
                    .collect();
                out.push(Some((
                    FsChange::Renamed {
                        from: from.clone(),
                        to: to.clone(),
                    },
                    origin,
                )));
                for (path, index) in moved {
                    pending.remove(&path);
                    let Some((_, changed_origin)) = out[index].take() else {
                        continue;
                    };
                    let Ok(rest) = path.strip_prefix(&from) else {
                        continue;
                    };
                    let new_path = if rest.as_os_str().is_empty() {
                        to.clone()
                    } else {
                        to.join(rest)
                    };
                    if let Some(earlier) = pending.insert(new_path.clone(), out.len()) {
                        out[earlier] = None;
                    }
                    out.push(Some((FsChange::Changed(new_path), changed_origin)));
                }
            }
            other => out.push(Some((other, origin))),
        }
    }
    out.into_iter().flatten().collect()
}

/// Meldet an den Aufrufer; geteilt von Ereignis-Thread und Park-Zeitgeber, damit die Reihenfolge stimmt.
struct Emitter {
    parking: MoveParking,
    on_changes: Box<dyn Fn(Vec<FsChange>) + Send>,
}

impl Emitter {
    fn emit(&mut self, changes: Vec<FsChange>) {
        if changes.is_empty() {
            return;
        }
        // Ein Panic im Aufrufer-Callback darf den Überwachungs-Thread nicht beenden.
        let _ = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| (self.on_changes)(changes)));
    }
}

/// Hält Entfernt-Meldungen ohne Gegenstück einen Takt zurück: Fällt ein Verschieben genau auf die
/// Taktgrenze, landen `REMOVED` und `ADDED` in zwei Takten. Ohne Zurückhalten würde der Katalog das
/// Medium samt Bewertung, Schlagwörtern, Alben und Gesichtern löschen und neu (leer) aufnehmen.
#[derive(Default)]
struct MoveParking {
    parked: Vec<(PathBuf, Instant)>,
}

impl MoveParking {
    /// Verbindet geparkte Entfernungen mit diesem Takt, parkt dessen einzelne Entfernungen und
    /// gibt zurück, was jetzt gemeldet wird (unverbundene alte Entfernungen zuerst).
    fn step(&mut self, changes: Vec<FsChange>, probe: Probe, now: Instant) -> Vec<FsChange> {
        let name = |p: &Path| p.file_name().map(|n| n.to_owned());
        let mut changes = changes;
        let mut front = Vec::new();
        let old = std::mem::take(&mut self.parked);
        for (index, (from, _)) in old.iter().enumerate() {
            let key = name(from);
            let twins = old.iter().filter(|(o, _)| name(o) == key).count();
            let candidates: Vec<usize> = changes
                .iter()
                .enumerate()
                .filter(|(_, c)| matches!(c, FsChange::Changed(p) | FsChange::Rescan(p) if name(p) == key && p != from))
                .map(|(i, _)| i)
                .collect();
            let paired = match (twins, candidates.as_slice()) {
                (1, [i]) => {
                    let (FsChange::Changed(to) | FsChange::Rescan(to)) = &changes[*i] else { unreachable!() };
                    if probe(from).is_none() && probe(to).is_some() {
                        changes[*i] = FsChange::Renamed { from: from.clone(), to: to.clone() };
                        true
                    } else {
                        false
                    }
                }
                _ => false,
            };
            if !paired {
                front.push(FsChange::Removed(old[index].0.clone()));
            }
        }
        // Einzelne Entfernungen dieses Takts (kein gleichnamiges Element im Takt) parken.
        let names: Vec<Option<OsString>> = changes
            .iter()
            .map(|c| match c {
                FsChange::Changed(p) | FsChange::Removed(p) | FsChange::Rescan(p) => name(p),
                FsChange::Renamed { to, .. } => name(to),
            })
            .collect();
        let mut rest = Vec::with_capacity(changes.len());
        for (i, change) in changes.into_iter().enumerate() {
            match change {
                FsChange::Removed(path) if names.iter().filter(|n| **n == names[i]).count() == 1 => {
                    self.parked.push((path, now))
                }
                other => rest.push(other),
            }
        }
        front.extend(rest);
        front
    }

    /// Entfernungen, die länger als `age` gewartet haben (ruft der Zeitgeber auf).
    fn expire(&mut self, now: Instant, age: Duration) -> Vec<FsChange> {
        let (due, keep): (Vec<_>, Vec<_>) = std::mem::take(&mut self.parked)
            .into_iter()
            .partition(|(_, at)| now.duration_since(*at) >= age);
        self.parked = keep;
        due.into_iter().map(|(path, _)| FsChange::Removed(path)).collect()
    }
}

/// Windows meldet Verschieben in einen anderen Ordner als `REMOVED` + `ADDED`. Gibt es in einem
/// Takt genau ein verschwundenes und genau ein aufgetauchtes Element mit gleichem Namen und Typ
/// (alter Pfad fehlt, neuer existiert), wird daraus `Renamed`.
fn pair_moves(changes: Vec<(FsChange, Origin)>, probe: Probe) -> Vec<(FsChange, Origin)> {
    type Key = (OsString, bool);
    let mut vanished: HashMap<Key, Vec<usize>> = HashMap::new();
    let mut appeared: HashMap<Key, Vec<usize>> = HashMap::new();
    for (index, (change, origin)) in changes.iter().enumerate() {
        match (change, origin) {
            (FsChange::Removed(p), Origin::Vanished { dir }) => {
                if let Some(name) = p.file_name() {
                    vanished
                        .entry((name.to_owned(), *dir))
                        .or_default()
                        .push(index);
                }
            }
            (FsChange::Changed(p) | FsChange::Rescan(p), Origin::Appeared { dir }) => {
                if let Some(name) = p.file_name() {
                    appeared
                        .entry((name.to_owned(), *dir))
                        .or_default()
                        .push(index);
                }
            }
            _ => {}
        }
    }
    let mut replaced: HashMap<usize, FsChange> = HashMap::new();
    let mut dropped: HashSet<usize> = HashSet::new();
    for (key, from_indices) in &vanished {
        let Some(to_indices) = appeared.get(key) else {
            continue;
        };
        let ([from_index], [to_index]) = (from_indices.as_slice(), to_indices.as_slice()) else {
            continue; // mehrdeutig → lieber nicht raten
        };
        let (FsChange::Removed(from), FsChange::Changed(to) | FsChange::Rescan(to)) =
            (&changes[*from_index].0, &changes[*to_index].0)
        else {
            continue;
        };
        if from == to || probe(from).is_some() || probe(to) != Some(key.1) {
            continue;
        }
        let renamed = FsChange::Renamed {
            from: from.clone(),
            to: to.clone(),
        };
        replaced.insert(*from_index.min(to_index), renamed);
        dropped.insert(*from_index.max(to_index));
    }
    changes
        .into_iter()
        .enumerate()
        .filter(|(index, _)| !dropped.contains(index))
        .map(|(index, (change, origin))| match replaced.remove(&index) {
            Some(renamed) => (renamed, Origin::Other),
            None => (change, origin),
        })
        .collect()
}

/// Dedupliziert und bereinigt einen Takt:
/// - Änderungen unterhalb eines `Rescan` entfallen (der Abgleich deckt sie ab), ebenso
///   verschachtelte `Rescan`s.
/// - Einträge unterhalb eines entfernten Ordners entfallen (sofern sie nicht wieder existieren).
/// - Gleiche `Changed`/`Removed`/`Rescan` werden auf das letzte Vorkommen reduziert, damit z. B.
///   „gelöscht, neu angelegt“ im richtigen Endzustand landet.
/// - `Renamed` bleibt immer erhalten (trägt Nutzerdaten) und steht vor den `Rescan`s, die ans
///   Ende wandern.
fn normalize(changes: Vec<(FsChange, Origin)>, probe: Probe) -> Vec<FsChange> {
    let rescans: Vec<PathBuf> = changes
        .iter()
        .filter_map(|(c, _)| match c {
            FsChange::Rescan(p) => Some(p.clone()),
            _ => None,
        })
        .collect();
    let removed_dirs: Vec<PathBuf> = changes
        .iter()
        .filter_map(|(c, o)| match (c, o) {
            (FsChange::Removed(p), Origin::Vanished { dir: true }) => Some(p.clone()),
            _ => None,
        })
        .collect();
    // Vorfahren-Suche statt Vergleich mit jedem Eintrag: O(Tiefe) statt O(Anzahl) pro Änderung.
    let rescans: HashSet<PathBuf> = rescans.into_iter().collect();
    let removed_dirs: HashSet<PathBuf> = removed_dirs.into_iter().collect();
    let under = |path: &Path, set: &HashSet<PathBuf>, strict: bool| {
        !set.is_empty()
            && path
                .ancestors()
                .skip(usize::from(strict))
                .any(|a| set.contains(a))
    };

    let kept = changes
        .into_iter()
        .map(|(c, _)| c)
        .filter(|change| match change {
            FsChange::Rescan(p) => !under(p, &rescans, true),
            FsChange::Changed(p) => {
                !under(p, &rescans, false) && !(under(p, &removed_dirs, true) && probe(p).is_none())
            }
            FsChange::Removed(p) => !under(p, &rescans, false) && !under(p, &removed_dirs, true),
            FsChange::Renamed { .. } => true,
        });
    let kept: Vec<FsChange> = kept.collect();

    let mut seen: HashSet<FsChange> = HashSet::new();
    let mut deduped: Vec<FsChange> = Vec::with_capacity(kept.len());
    for change in kept.into_iter().rev() {
        if matches!(change, FsChange::Renamed { .. }) || seen.insert(change.clone()) {
            deduped.push(change);
        }
    }
    deduped.reverse();

    let (mut result, rescans): (Vec<FsChange>, Vec<FsChange>) = deduped
        .into_iter()
        .partition(|c| !matches!(c, FsChange::Rescan(_)));
    result.extend(rescans);
    result
}

#[cfg(test)]
mod tests {
    use super::*;
    use notify_debouncer_full::notify::{
        event::{CreateKind, DataChange, Flag},
        Event,
    };
    use std::{
        sync::atomic::AtomicUsize,
        time::{Instant, SystemTime, UNIX_EPOCH},
    };

    // ---------- synthetische Ereignisse (Plattformverhalten nachgestellt) ----------

    fn ev(kind: EventKind, paths: &[&str]) -> DebouncedEvent {
        let mut event = Event::new(kind);
        for p in paths {
            event = event.add_path(PathBuf::from(p));
        }
        DebouncedEvent::new(event, Instant::now())
    }

    fn state(dirs: &[&str], pair_moves: bool) -> State {
        let mut state = State::new(pair_moves);
        state.roots.push(RootEntry {
            path: PathBuf::from("/r"),
            watches: vec![(PathBuf::from("/r"), RecursiveMode::Recursive)],
        });
        state.dirs.extend(dirs.iter().map(PathBuf::from));
        state.dirs.insert(PathBuf::from("/r"));
        state
    }

    /// Fake-Dateisystem: Pfad → ist Ordner.
    fn fs(entries: &[(&str, bool)]) -> impl Fn(&Path) -> Option<bool> {
        let map: HashMap<PathBuf, bool> = entries
            .iter()
            .map(|(p, d)| (PathBuf::from(p), *d))
            .collect();
        move |p: &Path| map.get(p).copied()
    }

    fn p(s: &str) -> PathBuf {
        PathBuf::from(s)
    }

    const FROM: EventKind = EventKind::Modify(ModifyKind::Name(RenameMode::From));
    const TO: EventKind = EventKind::Modify(ModifyKind::Name(RenameMode::To));
    const BOTH: EventKind = EventKind::Modify(ModifyKind::Name(RenameMode::Both));

    #[test]
    fn windows_rename_pair_without_tracker_becomes_renamed() {
        let mut st = state(&[], false);
        let probe = fs(&[("/r/b.jpg", false), ("/r", true)]);
        let events = [
            ev(FROM, &["/r/a.jpg"]),
            ev(EventKind::Modify(ModifyKind::Any), &["/r"]),
            ev(TO, &["/r/b.jpg"]),
        ];
        assert_eq!(
            st.translate(&events, &probe),
            vec![FsChange::Renamed {
                from: p("/r/a.jpg"),
                to: p("/r/b.jpg")
            }]
        );
    }

    #[test]
    fn windows_directory_rename_pair_updates_known_dirs() {
        let mut st = state(&["/r/alt", "/r/alt/sub"], false);
        let probe = fs(&[("/r/neu", true), ("/r/neu/sub", true)]);
        let events = [ev(FROM, &["/r/alt"]), ev(TO, &["/r/neu"])];
        assert_eq!(
            st.translate(&events, &probe),
            vec![FsChange::Renamed {
                from: p("/r/alt"),
                to: p("/r/neu")
            }]
        );
        assert!(st.dirs.contains(&p("/r/neu/sub")));
        assert!(!st.dirs.contains(&p("/r/alt/sub")));
        // Späteres Löschen (Windows: RemoveKind::Any) wird als Ordner erkannt.
        let events = [ev(EventKind::Remove(RemoveKind::Any), &["/r/neu"])];
        assert_eq!(
            st.translate(&events, &fs(&[])),
            vec![FsChange::Removed(p("/r/neu"))]
        );
        assert!(!st.dirs.contains(&p("/r/neu/sub")));
    }

    #[test]
    fn unmatched_from_and_to_in_different_folders_are_not_paired() {
        let mut st = state(&["/r/x", "/r/y"], false);
        let probe = fs(&[("/r/y/b.jpg", false)]);
        let events = [ev(FROM, &["/r/x/a.jpg"]), ev(TO, &["/r/y/b.jpg"])];
        assert_eq!(
            st.translate(&events, &probe),
            vec![
                FsChange::Removed(p("/r/x/a.jpg")),
                FsChange::Changed(p("/r/y/b.jpg"))
            ]
        );
    }

    #[test]
    fn windows_remove_of_unknown_paths() {
        let mut st = state(&["/r/ordner"], false);
        let events = [
            ev(EventKind::Remove(RemoveKind::Any), &["/r/ordner"]),
            ev(EventKind::Remove(RemoveKind::Any), &["/r/notiz.txt"]),
            ev(EventKind::Remove(RemoveKind::Any), &["/r/bild.JPG"]),
        ];
        assert_eq!(
            st.translate(&events, &fs(&[])),
            vec![
                FsChange::Removed(p("/r/ordner")),
                FsChange::Removed(p("/r/bild.JPG"))
            ]
        );
    }

    #[test]
    fn directory_modifications_and_reads_are_ignored() {
        let mut st = state(&["/r/ordner.jpg"], false);
        let probe = fs(&[("/r/ordner.jpg", true), ("/r/a.png", false)]);
        let events = [
            ev(EventKind::Modify(ModifyKind::Any), &["/r/ordner.jpg"]),
            ev(
                EventKind::Access(AccessKind::Open(AccessMode::Any)),
                &["/r/a.png"],
            ),
            ev(
                EventKind::Access(AccessKind::Close(AccessMode::Read)),
                &["/r/a.png"],
            ),
            ev(
                EventKind::Modify(ModifyKind::Metadata(MetadataKind::AccessTime)),
                &["/r/a.png"],
            ),
        ];
        assert!(st.translate(&events, &probe).is_empty());
        let events = [ev(
            EventKind::Access(AccessKind::Close(AccessMode::Write)),
            &["/r/a.png"],
        )];
        assert_eq!(
            st.translate(&events, &probe),
            vec![FsChange::Changed(p("/r/a.png"))]
        );
    }

    #[test]
    fn renames_across_media_boundary() {
        let mut st = state(&[], false);
        let probe = fs(&[("/r/a.jpg", false), ("/r/b.bak", false)]);
        let events = [
            ev(BOTH, &["/r/a.jpg.part", "/r/a.jpg"]),
            ev(BOTH, &["/r/b.jpg", "/r/b.bak"]),
            ev(BOTH, &["/r/x.txt", "/r/y.txt"]),
        ];
        assert_eq!(
            st.translate(&events, &probe),
            vec![
                FsChange::Changed(p("/r/a.jpg")),
                FsChange::Removed(p("/r/b.jpg"))
            ]
        );
    }

    #[test]
    fn windows_move_between_folders_is_paired() {
        let mut st = state(&["/r/a", "/r/b", "/r/a/urlaub"], true);
        let probe = fs(&[
            ("/r/b/x.jpg", false),
            ("/r/b/urlaub", true),
            ("/r/b/dup.jpg", false),
            ("/r/c/dup.jpg", false),
        ]);
        let events = [
            ev(EventKind::Remove(RemoveKind::Any), &["/r/a/x.jpg"]),
            ev(EventKind::Create(CreateKind::Any), &["/r/b/x.jpg"]),
            ev(EventKind::Remove(RemoveKind::Any), &["/r/a/urlaub"]),
            ev(EventKind::Create(CreateKind::Any), &["/r/b/urlaub"]),
            // mehrdeutig: zwei neue Dateien gleichen Namens → keine Paarung
            ev(EventKind::Remove(RemoveKind::Any), &["/r/a/dup.jpg"]),
            ev(EventKind::Create(CreateKind::Any), &["/r/b/dup.jpg"]),
            ev(EventKind::Create(CreateKind::Any), &["/r/c/dup.jpg"]),
        ];
        assert_eq!(
            st.translate(&events, &probe),
            vec![
                FsChange::Renamed {
                    from: p("/r/a/x.jpg"),
                    to: p("/r/b/x.jpg")
                },
                FsChange::Renamed {
                    from: p("/r/a/urlaub"),
                    to: p("/r/b/urlaub")
                },
                FsChange::Removed(p("/r/a/dup.jpg")),
                FsChange::Changed(p("/r/b/dup.jpg")),
                FsChange::Changed(p("/r/c/dup.jpg")),
            ]
        );
    }

    // ---------- Verschieben über zwei Takte (Windows: REMOVED und ADDED in verschiedenen Takten) ----------

    #[test]
    fn parked_removal_pairs_with_next_tick() {
        let mut parking = MoveParking::default();
        let t0 = Instant::now();
        let probe = fs(&[("/r/archiv/urlaub", true)]);
        assert_eq!(parking.step(vec![FsChange::Removed(p("/r/urlaub"))], &probe, t0), vec![]);
        assert_eq!(
            parking.step(vec![FsChange::Rescan(p("/r/archiv/urlaub"))], &probe, t0 + Duration::from_secs(1)),
            vec![FsChange::Renamed { from: p("/r/urlaub"), to: p("/r/archiv/urlaub") }]
        );
        assert_eq!(parking.expire(t0 + Duration::from_secs(9), Duration::from_secs(1)), vec![]);
    }

    #[test]
    fn lone_removal_is_reported_after_waiting() {
        let mut parking = MoveParking::default();
        let t0 = Instant::now();
        let probe = fs(&[]);
        assert_eq!(parking.step(vec![FsChange::Removed(p("/r/a.jpg"))], &probe, t0), vec![]);
        assert_eq!(parking.expire(t0 + Duration::from_millis(500), Duration::from_secs(1)), vec![]);
        assert_eq!(
            parking.expire(t0 + Duration::from_millis(1600), Duration::from_secs(1)),
            vec![FsChange::Removed(p("/r/a.jpg"))]
        );
    }

    #[test]
    fn unpaired_parked_removal_goes_first_in_next_tick() {
        let mut parking = MoveParking::default();
        let t0 = Instant::now();
        let probe = fs(&[("/r/b.jpg", false), ("/r/a.jpg", false)]);
        parking.step(vec![FsChange::Removed(p("/r/a.jpg"))], &probe, t0);
        // a.jpg is back at the same place (saved again): first gone, then changed
        assert_eq!(
            parking.step(vec![FsChange::Changed(p("/r/a.jpg")), FsChange::Changed(p("/r/b.jpg"))], &probe, t0),
            vec![FsChange::Removed(p("/r/a.jpg")), FsChange::Changed(p("/r/a.jpg")), FsChange::Changed(p("/r/b.jpg"))]
        );
    }

    #[test]
    fn removal_with_a_same_name_partner_in_its_tick_is_not_parked() {
        let mut parking = MoveParking::default();
        let probe = fs(&[("/r/b/dup.jpg", false), ("/r/c/dup.jpg", false)]);
        let tick = vec![
            FsChange::Removed(p("/r/a/dup.jpg")),
            FsChange::Changed(p("/r/b/dup.jpg")),
            FsChange::Changed(p("/r/c/dup.jpg")),
        ];
        assert_eq!(parking.step(tick.clone(), &probe, Instant::now()), tick);
    }

    #[test]
    fn move_pairing_is_off_without_flag() {
        let mut st = state(&[], false);
        let probe = fs(&[("/r/b/x.jpg", false)]);
        let events = [
            ev(EventKind::Remove(RemoveKind::File), &["/r/a/x.jpg"]),
            ev(EventKind::Create(CreateKind::File), &["/r/b/x.jpg"]),
        ];
        assert_eq!(
            st.translate(&events, &probe),
            vec![
                FsChange::Removed(p("/r/a/x.jpg")),
                FsChange::Changed(p("/r/b/x.jpg"))
            ]
        );
    }

    #[test]
    fn overflow_and_errors_request_rescan_of_roots() {
        let mut st = state(&[], false);
        st.roots.push(RootEntry {
            path: p("/s"),
            watches: vec![(PathBuf::from("/s"), RecursiveMode::Recursive)],
        });
        let overflow = Event::new(EventKind::Other).set_flag(Flag::Rescan);
        let events = [
            ev(BOTH, &["/r/a.jpg", "/r/b.jpg"]),
            DebouncedEvent::new(overflow, Instant::now()),
            ev(EventKind::Create(CreateKind::File), &["/r/c.jpg"]),
        ];
        // Renamed bleibt (Nutzerdaten), Changed ist durch den Rescan abgedeckt, Rescans am Ende.
        assert_eq!(
            st.translate(&events, &fs(&[])),
            vec![
                FsChange::Renamed {
                    from: p("/r/a.jpg"),
                    to: p("/r/b.jpg")
                },
                FsChange::Rescan(p("/r")),
                FsChange::Rescan(p("/s")),
            ]
        );
        assert_eq!(
            st.rescan_for(&[p("/s/x/y.jpg")]),
            vec![FsChange::Rescan(p("/s"))]
        );
    }

    #[test]
    fn removed_directory_swallows_children_and_root_removal_is_silent() {
        let mut st = state(&["/r/d", "/r/d/e"], false);
        let events = [
            ev(EventKind::Remove(RemoveKind::File), &["/r/d/e/1.jpg"]),
            ev(EventKind::Remove(RemoveKind::Folder), &["/r/d/e"]),
            ev(
                EventKind::Modify(ModifyKind::Data(DataChange::Any)),
                &["/r/d/2.jpg"],
            ),
            ev(EventKind::Remove(RemoveKind::Folder), &["/r/d"]),
            ev(EventKind::Remove(RemoveKind::Folder), &["/r"]),
            ev(FROM, &["/r"]),
        ];
        assert_eq!(
            st.translate(&events, &fs(&[])),
            vec![FsChange::Removed(p("/r/d"))]
        );
    }

    #[test]
    fn dedupe_keeps_last_occurrence() {
        let mut st = state(&[], false);
        let probe = fs(&[("/r/a.jpg", false), ("/r/b.jpg", false)]);
        let events = [
            ev(EventKind::Create(CreateKind::File), &["/r/a.jpg"]),
            ev(EventKind::Remove(RemoveKind::File), &["/r/a.jpg"]),
            ev(EventKind::Create(CreateKind::File), &["/r/a.jpg"]),
            ev(
                EventKind::Modify(ModifyKind::Data(DataChange::Any)),
                &["/r/b.jpg"],
            ),
            ev(
                EventKind::Access(AccessKind::Close(AccessMode::Write)),
                &["/r/b.jpg"],
            ),
        ];
        assert_eq!(
            st.translate(&events, &probe),
            vec![
                FsChange::Removed(p("/r/a.jpg")),
                FsChange::Changed(p("/r/a.jpg")),
                FsChange::Changed(p("/r/b.jpg")),
            ]
        );
    }

    #[test]
    fn created_directory_becomes_rescan_and_covers_children() {
        let dir = TempDir::new();
        let sub = dir.path().join("neu");
        std::fs::create_dir_all(sub.join("tief")).unwrap();
        let mut st = State::new(false);
        st.roots.push(RootEntry {
            path: dir.path().to_path_buf(),
            watches: vec![(dir.path().to_path_buf(), RecursiveMode::Recursive)],
        });
        let sub_s = sub.to_string_lossy().into_owned();
        let child = sub.join("a.jpg").to_string_lossy().into_owned();
        let events = [
            ev(EventKind::Create(CreateKind::Folder), &[&sub_s]),
            ev(EventKind::Create(CreateKind::File), &[&child]),
        ];
        assert_eq!(
            st.translate(&events, &probe_fs),
            vec![FsChange::Rescan(sub.clone())]
        );
        assert!(st.dirs.contains(&sub.join("tief")));
    }

    #[test]
    fn remove_prefix_only_hits_descendants() {
        let mut dirs: BTreeSet<PathBuf> = ["/a/b", "/a/b/c", "/a/b-x", "/a/bc", "/a/b/c/d"]
            .iter()
            .map(PathBuf::from)
            .collect();
        let removed = remove_prefix(&mut dirs, Path::new("/a/b"));
        assert_eq!(removed.len(), 3);
        assert_eq!(dirs.len(), 2);
    }

    // ---------- echte Ordner ----------

    struct TempDir(PathBuf);

    impl TempDir {
        fn new() -> Self {
            static COUNTER: AtomicUsize = AtomicUsize::new(0);
            let nanos = SystemTime::now()
                .duration_since(UNIX_EPOCH)
                .map(|d| d.as_nanos())
                .unwrap_or(0);
            let path = std::env::temp_dir().join(format!(
                "mediasorter-watcher-{}-{}-{nanos}",
                std::process::id(),
                COUNTER.fetch_add(1, Ordering::Relaxed)
            ));
            std::fs::create_dir_all(&path).unwrap();
            Self(path)
        }

        fn path(&self) -> &Path {
            &self.0
        }
    }

    impl Drop for TempDir {
        fn drop(&mut self) {
            let _ = std::fs::remove_dir_all(&self.0);
        }
    }

    const TIMEOUT: Duration = Duration::from_secs(5);

    struct Harness {
        watcher: Watcher,
        seen: Arc<Mutex<Vec<FsChange>>>,
    }

    impl Harness {
        fn new(root: &Path) -> Self {
            let seen = Arc::new(Mutex::new(Vec::new()));
            let sink = Arc::clone(&seen);
            let mut watcher = Watcher::with_debounce(Duration::from_millis(200), move |changes| {
                assert!(!changes.is_empty());
                sink.lock().unwrap().extend(changes);
            })
            .unwrap();
            watcher.watch(root).unwrap();
            Self { watcher, seen }
        }

        /// Wartet (max. 5 s), bis `pred` auf allen bisher gemeldeten Änderungen erfüllt ist.
        fn wait_for(&self, pred: impl Fn(&[FsChange]) -> bool) -> Vec<FsChange> {
            let start = Instant::now();
            loop {
                let seen = self.seen.lock().unwrap().clone();
                if pred(&seen) {
                    return seen;
                }
                assert!(
                    start.elapsed() < TIMEOUT,
                    "Zeitüberschreitung, bisher: {seen:?}"
                );
                std::thread::sleep(Duration::from_millis(25));
            }
        }

        fn wait_contains(&self, change: &FsChange) -> Vec<FsChange> {
            self.wait_for(|seen| seen.contains(change))
        }

        /// Wartet, bis eine Weile nichts mehr kommt, und leert die Liste.
        fn settle(&self) {
            let mut last = usize::MAX;
            let start = Instant::now();
            while start.elapsed() < TIMEOUT {
                std::thread::sleep(Duration::from_millis(400));
                let len = self.seen.lock().unwrap().len();
                if len == last {
                    break;
                }
                last = len;
            }
            self.seen.lock().unwrap().clear();
        }

        fn take(&self) -> Vec<FsChange> {
            std::mem::take(&mut *self.seen.lock().unwrap())
        }
    }

    fn write(path: &Path, bytes: &[u8]) {
        std::fs::write(path, bytes).unwrap();
    }

    #[test]
    fn real_create_and_modify_file() {
        let dir = TempDir::new();
        let h = Harness::new(dir.path());
        let file = dir.path().join("bild.jpg");
        write(&file, b"eins");
        write(&dir.path().join("notiz.txt"), b"x");
        h.wait_contains(&FsChange::Changed(file.clone()));
        h.settle();

        let mut f = std::fs::OpenOptions::new()
            .append(true)
            .open(&file)
            .unwrap();
        std::io::Write::write_all(&mut f, b"zwei").unwrap();
        drop(f);
        let seen = h.wait_contains(&FsChange::Changed(file.clone()));
        assert!(
            seen.iter().all(|c| *c == FsChange::Changed(file.clone())),
            "{seen:?}"
        );
        h.settle();

        // Nur lesen erzeugt keine Ereignisse (keine Rückkopplung durch Vorschau-Erzeugung).
        let _ = std::fs::read(&file).unwrap();
        std::thread::sleep(Duration::from_millis(800));
        assert_eq!(h.take(), vec![]);
    }

    #[test]
    fn real_rename_file() {
        let dir = TempDir::new();
        let from = dir.path().join("a.png");
        write(&from, b"x");
        let h = Harness::new(dir.path());
        let to = dir.path().join("b.png");
        std::fs::rename(&from, &to).unwrap();
        let seen = h.wait_contains(&FsChange::Renamed {
            from: from.clone(),
            to: to.clone(),
        });
        assert!(!seen.contains(&FsChange::Removed(from)), "{seen:?}");
    }

    #[test]
    fn real_rename_and_move_directory() {
        let dir = TempDir::new();
        let old = dir.path().join("Urlaub");
        std::fs::create_dir_all(old.join("Tag 1")).unwrap();
        write(&old.join("Tag 1").join("x.jpg"), b"x");
        std::fs::create_dir(dir.path().join("Archiv")).unwrap();
        let h = Harness::new(dir.path());

        let new = dir.path().join("Urlaub 2024");
        std::fs::rename(&old, &new).unwrap();
        let seen = h.wait_contains(&FsChange::Renamed {
            from: old.clone(),
            to: new.clone(),
        });
        assert!(
            !seen.iter().any(|c| matches!(c, FsChange::Removed(_))),
            "{seen:?}"
        );
        h.settle();

        // Pfade im umbenannten Ordner stimmen danach.
        let inner = new.join("Tag 1").join("neu.jpg");
        write(&inner, b"y");
        h.wait_contains(&FsChange::Changed(inner));
        h.settle();

        // Verschieben in einen anderen Unterordner.
        let moved = dir.path().join("Archiv").join("Urlaub 2024");
        std::fs::rename(&new, &moved).unwrap();
        h.wait_contains(&FsChange::Renamed {
            from: new.clone(),
            to: moved.clone(),
        });
        h.settle();

        // Löschen des verschobenen Ordners wird als Ordner erkannt.
        std::fs::remove_dir_all(&moved).unwrap();
        h.wait_contains(&FsChange::Removed(moved));
    }

    #[test]
    fn real_delete_file_and_directory() {
        let dir = TempDir::new();
        let file = dir.path().join("weg.mp4");
        write(&file, b"x");
        let sub = dir.path().join("Ordner");
        std::fs::create_dir_all(sub.join("innen")).unwrap();
        for i in 0..5 {
            write(&sub.join("innen").join(format!("{i}.jpg")), b"x");
        }
        let h = Harness::new(dir.path());

        std::fs::remove_file(&file).unwrap();
        h.wait_contains(&FsChange::Removed(file));
        h.settle();

        std::fs::remove_dir_all(&sub).unwrap();
        h.wait_contains(&FsChange::Removed(sub.clone()));
        h.settle();
        assert!(!lock(&h.watcher.state).dirs.contains(&sub.join("innen")));
    }

    #[test]
    fn real_new_directory_with_files_requests_rescan() {
        let dir = TempDir::new();
        let h = Harness::new(dir.path());
        let sub = dir.path().join("Import");
        std::fs::create_dir_all(sub.join("a").join("b")).unwrap();
        write(&sub.join("a").join("b").join("1.jpg"), b"x");
        let seen = h.wait_contains(&FsChange::Rescan(sub.clone()));
        assert!(
            !seen.contains(&FsChange::Rescan(dir.path().to_path_buf())),
            "{seen:?}"
        );
    }

    #[test]
    fn real_nested_roots_and_unwatch() {
        let dir = TempDir::new();
        let mut h = Harness::new(dir.path());
        // Doppelt überwachen ist ein No-op, verschachtelte Wurzel ebenfalls erlaubt.
        h.watcher.watch(dir.path()).unwrap();
        let nested = dir.path().join("innen");
        std::fs::create_dir(&nested).unwrap();
        h.watcher.watch(&nested).unwrap();
        assert_eq!(h.watcher.roots().len(), 2);
        h.settle();

        // Äußere Wurzel abmelden → innere wird weiter überwacht, äußere nicht mehr.
        h.watcher.unwatch(dir.path()).unwrap();
        assert_eq!(h.watcher.roots(), vec![nested.clone()]);
        let inner_file = nested.join("i.jpg");
        let outer_file = dir.path().join("aussen.jpg");
        write(&outer_file, b"x");
        write(&inner_file, b"x");
        h.wait_contains(&FsChange::Changed(inner_file.clone()));
        std::thread::sleep(Duration::from_millis(500));
        let seen = h.take();
        assert!(
            !seen.contains(&FsChange::Changed(outer_file.clone())),
            "{seen:?}"
        );

        // Äußere Wurzel nach der inneren hinzufügen → beide Bereiche werden gemeldet, ohne
        // Duplikate.
        h.watcher.watch(dir.path()).unwrap();
        write(&inner_file, b"yy");
        write(&outer_file, b"yy");
        let seen = h.wait_for(|s| {
            s.contains(&FsChange::Changed(inner_file.clone()))
                && s.contains(&FsChange::Changed(outer_file.clone()))
        });
        assert!(
            seen.iter()
                .all(|c| matches!(c, FsChange::Changed(p) if *p == inner_file || *p == outer_file)),
            "{seen:?}"
        );
        h.settle();

        h.watcher.unwatch(&nested).unwrap();
        h.watcher.unwatch(&nested).unwrap(); // unbekannt → Ok
        write(&inner_file, b"zzz");
        h.wait_contains(&FsChange::Changed(inner_file));

        assert!(h.watcher.watch(&dir.path().join("gibt-es-nicht")).is_err());
    }

    #[test]
    fn real_drop_stops_callbacks() {
        let dir = TempDir::new();
        let h = Harness::new(dir.path());
        let seen = Arc::clone(&h.seen);
        drop(h.watcher);
        write(&dir.path().join("spaet.jpg"), b"x");
        std::thread::sleep(Duration::from_millis(700));
        assert!(seen.lock().unwrap().is_empty());
    }

    // ---------- Review-Tests ----------

    #[test]
    fn review_new_file_then_quick_directory_rename_reaches_new_path() {
        let dir = TempDir::new();
        let old = dir.path().join("Import");
        std::fs::create_dir(&old).unwrap();
        let h = Harness::new(dir.path());
        h.settle();
        write(&old.join("neu.jpg"), b"x");
        let new = dir.path().join("Urlaub");
        std::fs::rename(&old, &new).unwrap();
        let moved = new.join("neu.jpg");
        let seen = h.wait_for(|s| {
            s.contains(&FsChange::Changed(moved.clone())) || s.contains(&FsChange::Rescan(new.clone()))
        });
        assert!(
            !seen.contains(&FsChange::Changed(old.join("neu.jpg"))),
            "{seen:?}"
        );
    }

    #[cfg(unix)]
    #[test]
    fn review_unreadable_subdirectory_does_not_break_watch() {
        use std::os::unix::fs::PermissionsExt;
        let dir = TempDir::new();
        let locked = dir.path().join("lost+found");
        std::fs::create_dir(&locked).unwrap();
        std::fs::set_permissions(&locked, std::fs::Permissions::from_mode(0o000)).unwrap();
        let ok = dir.path().join("Fotos");
        std::fs::create_dir(&ok).unwrap();
        let result = std::panic::catch_unwind(|| {
            let mut h = Harness::new(dir.path());
            let file = ok.join("a.jpg");
            write(&file, b"x");
            h.wait_contains(&FsChange::Changed(file));
            h.settle();
            // Wurzel selbst ist nur nicht-rekursiv angemeldet: Dateien direkt darin ...
            let top = dir.path().join("oben.jpg");
            write(&top, b"x");
            h.wait_contains(&FsChange::Changed(top));
            h.settle();
            // ... und neue Ordner darin werden nachträglich angemeldet.
            let fresh = dir.path().join("2025");
            std::fs::create_dir(&fresh).unwrap();
            h.wait_contains(&FsChange::Rescan(fresh.clone()));
            h.settle();
            let inner = fresh.join("tief");
            std::fs::create_dir(&inner).unwrap();
            h.wait_contains(&FsChange::Rescan(inner.clone()));
            h.settle();
            let deep = inner.join("b.jpg");
            write(&deep, b"x");
            h.wait_contains(&FsChange::Changed(deep));
            h.settle();
            // Umbenannter Teilbaum bleibt überwacht.
            let renamed = dir.path().join("Fotos alt");
            std::fs::rename(&ok, &renamed).unwrap();
            h.wait_contains(&FsChange::Renamed {
                from: ok.clone(),
                to: renamed.clone(),
            });
            h.settle();
            let later = renamed.join("c.jpg");
            write(&later, b"x");
            h.wait_contains(&FsChange::Changed(later));
            h.settle();
            // Abmelden entfernt alle Teil-Anmeldungen.
            h.watcher.unwatch(dir.path()).unwrap();
            write(&renamed.join("d.jpg"), b"x");
            write(&dir.path().join("e.jpg"), b"x");
            write(&fresh.join("f.jpg"), b"x");
            std::thread::sleep(Duration::from_millis(700));
            assert_eq!(h.take(), vec![]);
        });
        std::fs::set_permissions(&locked, std::fs::Permissions::from_mode(0o755)).unwrap();
        result.unwrap();
    }

    #[cfg(unix)]
    #[test]
    fn review_symlinked_directories_are_not_followed() {
        let dir = TempDir::new();
        let outside = TempDir::new();
        std::os::unix::fs::symlink(outside.path(), dir.path().join("link")).unwrap();
        let h = Harness::new(dir.path());
        write(&outside.path().join("x.jpg"), b"x");
        let marker = dir.path().join("marker.jpg");
        write(&marker, b"x");
        h.wait_contains(&FsChange::Changed(marker));
        std::thread::sleep(Duration::from_millis(500));
        let seen = h.take();
        assert!(
            !seen.iter().any(|c| matches!(c, FsChange::Changed(p) if p.ends_with("x.jpg"))),
            "{seen:?}"
        );
    }

    #[cfg(unix)]
    #[test]
    fn review_symlinked_root_works() {
        let real = TempDir::new();
        let links = TempDir::new();
        let root = links.path().join("Bilder");
        std::os::unix::fs::symlink(real.path(), &root).unwrap();
        let h = Harness::new(&root);
        let file = root.join("a.jpg");
        write(&file, b"x");
        h.wait_contains(&FsChange::Changed(file));
        h.settle();
        let sub = root.join("neu");
        std::fs::create_dir(&sub).unwrap();
        h.wait_contains(&FsChange::Rescan(sub.clone()));
        h.settle();
        let inner = sub.join("b.jpg");
        write(&inner, b"x");
        h.wait_contains(&FsChange::Changed(inner));
    }

    #[test]
    fn review_unicode_and_spaces_in_paths() {
        let dir = TempDir::new();
        let sub = dir.path().join("Ärger über Übermut ß 😀");
        std::fs::create_dir(&sub).unwrap();
        let h = Harness::new(dir.path());
        let file = sub.join("Föhn Straße 1.JPEG");
        write(&file, b"x");
        h.wait_contains(&FsChange::Changed(file.clone()));
        h.settle();
        let to = sub.join("Grüße.jpeg");
        std::fs::rename(&file, &to).unwrap();
        h.wait_contains(&FsChange::Renamed { from: file, to });
    }

    #[test]
    fn review_unpaired_from_to_with_different_trackers_stay_unpaired() {
        let mut st = state(&[], false);
        let probe = fs(&[("/r/b.jpg", false)]);
        let from = Event::new(FROM).add_path(p("/r/a.jpg")).set_tracker(1);
        let to = Event::new(TO).add_path(p("/r/b.jpg")).set_tracker(2);
        let events = [
            DebouncedEvent::new(from, Instant::now()),
            DebouncedEvent::new(to, Instant::now()),
        ];
        assert_eq!(
            st.translate(&events, &probe),
            vec![
                FsChange::Removed(p("/r/a.jpg")),
                FsChange::Changed(p("/r/b.jpg"))
            ]
        );
    }

    #[test]
    fn review_changes_before_directory_rename_follow_the_rename() {
        // Linux: Datei in bestehendem Ordner geschrieben, Ordner innerhalb des Takts umbenannt.
        // Der Debouncer liefert das Create noch mit dem alten Pfad.
        let mut st = state(&["/r/alt"], false);
        let probe = fs(&[("/r/neu", true), ("/r/neu/x.jpg", false), ("/r/neu/y.jpg", false)]);
        let events = [
            ev(EventKind::Create(CreateKind::File), &["/r/alt/x.jpg"]),
            ev(
                EventKind::Modify(ModifyKind::Data(DataChange::Any)),
                &["/r/alt/y.jpg"],
            ),
            ev(BOTH, &["/r/alt", "/r/neu"]),
        ];
        assert_eq!(
            st.translate(&events, &probe),
            vec![
                FsChange::Renamed {
                    from: p("/r/alt"),
                    to: p("/r/neu")
                },
                FsChange::Changed(p("/r/neu/x.jpg")),
                FsChange::Changed(p("/r/neu/y.jpg")),
            ]
        );
        // Windows-Variante ohne File-ID-Zuordnung: Datei geändert, dann umbenannt.
        let mut st = state(&[], false);
        let probe = fs(&[("/r/b.jpg", false)]);
        let events = [
            ev(EventKind::Modify(ModifyKind::Any), &["/r/a.jpg"]),
            ev(FROM, &["/r/a.jpg"]),
            ev(TO, &["/r/b.jpg"]),
        ];
        assert_eq!(
            st.translate(&events, &probe),
            vec![
                FsChange::Renamed {
                    from: p("/r/a.jpg"),
                    to: p("/r/b.jpg")
                },
                FsChange::Changed(p("/r/b.jpg")),
            ]
        );
    }

    #[test]
    fn review_events_outside_roots_are_dropped() {
        let mut st = state(&[], false);
        let probe = fs(&[("/x/b.jpg", false), ("/r/c.jpg", false)]);
        let events = [
            ev(EventKind::Create(CreateKind::File), &["/x/a.jpg"]),
            ev(BOTH, &["/r/a.jpg", "/x/b.jpg"]),
            ev(BOTH, &["/x/c.jpg", "/r/c.jpg"]),
            ev(BOTH, &["/x/d.jpg", "/x/e.jpg"]),
            ev(EventKind::Remove(RemoveKind::File), &["/rr/f.jpg"]),
        ];
        assert_eq!(
            st.translate(&events, &probe),
            vec![
                FsChange::Removed(p("/r/a.jpg")),
                FsChange::Changed(p("/r/c.jpg"))
            ]
        );
        st.roots.clear();
        let events = [ev(EventKind::Create(CreateKind::File), &["/r/c.jpg"])];
        assert!(st.translate(&events, &probe).is_empty());
    }

    #[test]
    fn review_zero_debounce_is_clamped_and_works() {
        let dir = TempDir::new();
        let seen = Arc::new(Mutex::new(Vec::new()));
        let sink = Arc::clone(&seen);
        let mut watcher = Watcher::with_debounce(Duration::ZERO, move |changes| {
            sink.lock().unwrap().extend(changes);
        })
        .unwrap();
        watcher.watch(dir.path()).unwrap();
        let file = dir.path().join("a.jpg");
        write(&file, b"x");
        let start = Instant::now();
        while !seen.lock().unwrap().contains(&FsChange::Changed(file.clone())) {
            assert!(start.elapsed() < TIMEOUT);
            std::thread::sleep(Duration::from_millis(20));
        }
    }

    /// Großer Takt (z. B. Archiv mit 2000 Ordnern × 50 Bildern hineinkopiert, dazu 5000
    /// Umbenennungen und 2000 gelöschte Ordner). `cargo test --release --lib -- --ignored perf_`
    #[test]
    #[ignore]
    fn perf_large_batch() {
        let mut events = Vec::new();
        let mut entries: Vec<(String, bool)> = Vec::new();
        let mut known = Vec::new();
        for d in 0..2000 {
            let dir = format!("/r/import/d{d:04}");
            events.push(ev(EventKind::Create(CreateKind::Folder), &[&dir]));
            entries.push((dir.clone(), true));
            for f in 0..50 {
                let file = format!("{dir}/IMG_{f:04}.JPG");
                events.push(ev(EventKind::Create(CreateKind::File), &[&file]));
                entries.push((file, false));
            }
            known.push(format!("/r/alt/o{d:04}"));
            events.push(ev(
                EventKind::Remove(RemoveKind::Folder),
                &[&format!("/r/alt/o{d:04}")],
            ));
        }
        for i in 0..5000 {
            let to = format!("/r/b/{i}.jpg");
            events.push(ev(BOTH, &[&format!("/r/a/{i}.jpg"), &to]));
            entries.push((to, false));
        }
        let map: HashMap<PathBuf, bool> = entries
            .iter()
            .map(|(p, d)| (PathBuf::from(p), *d))
            .collect();
        let probe = move |p: &Path| map.get(p).copied();
        let known: Vec<&str> = known.iter().map(String::as_str).collect();
        let mut st = state(&known, true);
        let start = Instant::now();
        let out = st.translate(&events, &probe);
        let elapsed = start.elapsed();
        println!("{} Ereignisse → {} Änderungen in {elapsed:?}", events.len(), out.len());
        assert_eq!(out.len(), 2000 + 5000 + 2000);
        assert!(elapsed < Duration::from_secs(1), "{elapsed:?}");
    }

    #[test]
    fn review_watcher_is_send() {
        fn assert_send<T: Send>() {}
        assert_send::<Watcher>();
        assert_send::<FsChange>();
    }
}
