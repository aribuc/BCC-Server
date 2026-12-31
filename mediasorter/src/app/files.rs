//! Dateien: Verschieben/Kopieren, Papierkorb, Umbenennen, Automatisch sortieren,
//! Exportieren, Duplikate und „Ähnliche Bilder finden“.
//!
//! Dateioperationen laufen im Thread „dateien“ mit eigener Katalog-Verbindung. Vorher werden
//! alle betroffenen Pfade für den Watcher gesperrt (`tasks::Muted`), damit er die eigenen
//! Änderungen nicht als „gelöscht + neu“ einliest (Datenverlust, Flackern, doppelte Einträge).

use std::{
    collections::{BTreeMap, HashMap, HashSet},
    path::{Path, PathBuf},
    rc::Rc,
    sync::{
        atomic::{AtomicBool, AtomicUsize, Ordering},
        mpsc, Arc, Mutex, PoisonError,
    },
    time::{Duration, Instant},
};

use anyhow::{Context, Result};
use media_sorter_lib::{
    catalog::{Catalog, MediaId, MediaItem, Root},
    duplicates,
    edits::{self, EditStack},
    export::{self, Corner, ExportOptions, Watermark},
    fileops::{self, Conflict, FileOpReport, SortItem, SortPlan, TransferMode},
    indexer, library,
};
use slint::{ComponentHandle, Image, ModelRc, SharedString, VecModel};

use super::{
    display_path, folder_name,
    loader::{Job as LoadJob, JobKind},
    model::Source,
    organize::subject,
    tasks::{self, Command, Muted, Status},
    with_controller, Controller, State,
};
use crate::{DupGroup, DupItem, Files, Library, Nav, Organize, PlanRow};

/// Hamming-Abstand für „Ähnliche Bilder finden“ (dHash, 64 Bit).
const SIMILAR_DISTANCE: u32 = 8;
/// So viele Gruppen zeigt die Duplikate-Ansicht.
const MAX_GROUPS: usize = 100;
/// So viele Zeilen zeigt die Vorschau „Automatisch sortieren“ je Liste.
const PREVIEW_LINES: usize = 3;
/// Sperre nach einer Operation: länger als die Watcher-Entprellung (1 s).
const MUTE_GRACE: Duration = Duration::from_secs(5);
/// Sperre während einer Operation (wird danach auf `MUTE_GRACE` verkürzt).
const MUTE_HOLD: Duration = Duration::from_secs(3600);

enum Job {
    Transfer { files: Vec<PathBuf>, target: PathBuf, copy: bool, conflict: Conflict, inside: bool },
    /// Lokale Dateien in den System-Papierkorb, NAS-Einträge (ids, Pfade) in den NAS-Papierkorb.
    /// `forever`: siehe `fileops::trash_files`.
    Trash { files: Vec<PathBuf>, nas_ids: Vec<i64>, forever: bool },
    /// Duplikate: (Kopie, was davon bleibt), `forever`.
    TrashCopies(Vec<(PathBuf, PathBuf)>, bool),
    Rename { path: PathBuf, name: String },
    Plan { items: Vec<SortItem>, root: PathBuf, template: String, generation: u64 },
    Sort { plan: SortPlan, root: PathBuf },
    Export { items: Vec<(PathBuf, Option<EditStack>)>, target: PathBuf, options: ExportOptions },
    /// Auf das NAS: (Datei, SHA-256 falls bekannt, Aufnahmezeit als naive Ortszeit-Sekunden).
    Upload(Vec<(PathBuf, Option<String>, i64)>),
    /// Vom NAS in die Bibliothek: (NAS-id, Name, Aufnahmezeit naiv, mtime Unix), Zielordner.
    SaveFromNas(Vec<(i64, String, i64, i64)>, PathBuf),
}

/// Änderungen fürs In-Memory-Modell.
#[derive(Default)]
pub struct Changes {
    items: Vec<MediaItem>,
    gone: Vec<MediaId>,
}

/// Eine Duplikat-Gruppe der Ansicht.
#[derive(Clone, Debug, PartialEq)]
pub struct Dup {
    exact: bool,
    ids: Vec<MediaId>,
    keep: MediaId,
}

impl Job {
    /// Hier hängt der Katalog dran: Reißt das Beenden mittendrin ab, verlieren schon verschobene Fotos
    /// Alben und Personen, und am Ziel bleibt eine halbe Datei liegen.
    fn must_finish(&self) -> bool {
        matches!(self, Job::Transfer { .. } | Job::Sort { .. } | Job::Trash { .. } | Job::TrashCopies(..) | Job::Rename { .. })
    }
}

pub struct FileOps {
    sender: Option<mpsc::Sender<Job>>,
    cancel: Arc<AtomicBool>,
    closing: Arc<AtomicBool>,
    /// Gesperrt, solange eine Aufgabe läuft, die nicht abreißen darf.
    busy: Arc<Mutex<()>>,
}

impl FileOps {
    pub fn start(muted: Muted) -> Self {
        let (sender, receiver) = mpsc::channel::<Job>();
        let cancel = Arc::new(AtomicBool::new(false));
        let closing = Arc::new(AtomicBool::new(false));
        let busy = Arc::new(Mutex::new(()));
        let worker_cancel = cancel.clone();
        let (worker_closing, worker_busy) = (closing.clone(), busy.clone());
        let spawned = std::thread::Builder::new().name("dateien".into()).spawn(move || {
            let catalog = match tasks::open_catalog() {
                Ok(catalog) => catalog,
                Err(error) => {
                    let message = format!("Dateioperationen nicht verfügbar: {error:#}");
                    ui(move |c| c.set_error(&message));
                    return;
                }
            };
            let worker = Worker { catalog, cancel: worker_cancel, muted };
            while let Ok(job) = receiver.recv() {
                let _busy = job.must_finish().then(|| worker_busy.lock().unwrap_or_else(PoisonError::into_inner));
                // Reihenfolge wichtig: `finish` setzt erst `closing`, dann `cancel`.
                worker.cancel.store(false, Ordering::SeqCst);
                if worker_closing.load(Ordering::SeqCst) {
                    break;
                }
                if let Err(error) = worker.run(job) {
                    let message = format!("{error:#}");
                    ui(move |c| c.set_error(&message));
                }
                ui(|c| c.set_op(None));
            }
        });
        Self { sender: spawned.ok().map(|_| sender), cancel, closing, busy }
    }

    /// Beim Beenden: fängt nichts Neues mehr an und wartet, bis die laufende Datei und der Katalog fertig sind.
    pub fn finish(&self) {
        self.closing.store(true, Ordering::SeqCst);
        self.cancel.store(true, Ordering::SeqCst);
        drop(self.busy.lock().unwrap_or_else(PoisonError::into_inner));
    }

    fn send(&self, job: Job) {
        if let Some(sender) = &self.sender {
            let _ = sender.send(job);
        }
    }

    pub fn cancel(&self) {
        self.cancel.store(true, Ordering::Relaxed);
    }

    pub fn upload(&self, items: Vec<(PathBuf, Option<String>, i64)>) {
        self.send(Job::Upload(items));
    }

    pub fn save_from_nas(&self, items: Vec<(i64, String, i64, i64)>, root: PathBuf) {
        self.send(Job::SaveFromNas(items, root));
    }
}

/// „noch ca. 3 Min.“ aus bisheriger Dauer und Bytes; leer, solange zu wenig bekannt ist.
fn eta_text(elapsed: std::time::Duration, done: u64, total: u64) -> String {
    if done == 0 || total <= done || elapsed.as_secs_f64() < 2.0 {
        return String::new();
    }
    let rest = elapsed.as_secs_f64() * (total - done) as f64 / done as f64;
    match rest.round() as u64 {
        0..=9 => "gleich fertig".to_owned(),
        s @ 10..=59 => format!("noch ca. {} Sek.", s.div_ceil(5) * 5),
        s @ 60..=3599 => format!("noch ca. {} Min.", (s + 30) / 60),
        s => format!("noch ca. {} Std. {} Min.", s / 3600, (s % 3600 + 30) / 60),
    }
}

fn ui(f: impl FnOnce(&Controller) + Send + 'static) {
    let _ = slint::invoke_from_event_loop(move || with_controller(|c| f(c)));
}

fn progress(label: &'static str, detail: &str, done: usize, total: usize) {
    let status = Status { label: label.to_owned(), detail: detail.to_owned(), done, total };
    ui(move |c| c.set_op(Some(status)));
}

struct Worker {
    catalog: Catalog,
    cancel: Arc<AtomicBool>,
    muted: Muted,
}

impl Worker {
    /// Hochladen nach `Fotos/JJJJ/MM/TT`: fehlende Prüfsummen berechnen, per `/exists`
    /// Vorhandenes überspringen, Rest einzeln (`conflict=skip`, abbrechbar).
    fn upload(&self, items: Vec<(PathBuf, Option<String>, i64)>) -> Result<()> {
        use media_sorter_lib::nas;
        let client = super::nas::client().context("Nicht am NAS angemeldet.")?;
        let total = items.len();
        let mut hashed = Vec::with_capacity(total);
        for (index, (path, hash, taken)) in items.into_iter().enumerate() {
            if self.cancel.load(Ordering::Relaxed) {
                return Ok(());
            }
            let hash = match hash {
                Some(hash) => hash,
                None => {
                    progress("Dateien werden verglichen", &file_name(&path), index, total);
                    duplicates::content_hash(&path)?
                }
            };
            hashed.push((path, hash, taken));
        }
        progress("NAS prüft", &count(total), 0, 0);
        let hashes: Vec<String> = hashed.iter().map(|(_, hash, _)| hash.clone()).collect();
        let known = client.exists(&hashes)?;
        // Sicher auf dem NAS (schon da oder gleich erfolgreich hochgeladen): darf danach vom PC weg.
        let mut safe: Vec<PathBuf> =
            hashed.iter().filter(|(_, hash, _)| known.contains(hash)).map(|(path, ..)| path.clone()).collect();
        let todo: Vec<_> = hashed.into_iter().filter(|(_, hash, _)| !known.contains(hash)).collect();
        let (mut sent, mut failed) = (0, Vec::new());
        let gallery = self.catalog.setting(nas::UPLOAD_TARGET_SETTING).ok().flatten().as_deref() != Some("files");
        // Restzeit nach Bytes (große Videos zählen mehr als kleine Fotos).
        let sizes: Vec<u64> = todo.iter().map(|(path, _, _)| std::fs::metadata(path).map_or(0, |m| m.len())).collect();
        let total_bytes: u64 = sizes.iter().sum();
        let (started, mut done_bytes) = (std::time::Instant::now(), 0u64);
        for (index, (path, hash, taken)) in todo.iter().enumerate() {
            if self.cancel.load(Ordering::Relaxed) {
                break;
            }
            let name = file_name(path);
            let eta = eta_text(started.elapsed(), done_bytes, total_bytes);
            let detail = if eta.is_empty() { name.clone() } else { format!("{name} · {eta}") };
            progress("Auf das NAS hochladen", &detail, index, todo.len());
            done_bytes += sizes[index];
            let mtime = super::nas::local_to_unix(*taken);
            match client.upload(path, &client.upload_dir_for(*taken, gallery), &name, mtime, hash) {
                Ok(_) => {
                    sent += 1;
                    safe.push(path.clone());
                }
                // Netz weg oder abgemeldet: nicht für jede Datei erneut scheitern.
                Err(error) if nas::is_offline(&error) || nas::is_auth_error(&error) => return Err(error),
                Err(error) => failed.push(format!("{name}: {error:#}")),
            }
        }
        let skipped = total - todo.len();
        let target = match client.device() {
            Some(d) => format!("nach {}/Fotos", d.folder),
            None if gallery => "in die Gallerie".to_owned(),
            None => "in deine Dateien unter Fotos".to_owned(),
        };
        let mut text = match (sent, skipped) {
            (0, 1..) => format!("{} schon auf dem NAS", count(skipped)),
            (_, 0) => format!("{} {target} hochgeladen", count(sent)),
            _ => format!("{} {target} hochgeladen, {} schon auf dem NAS", count(sent), count(skipped)),
        };
        let error = !failed.is_empty();
        if error {
            text = format!("{text}, {} fehlgeschlagen ({})", failed.len(), failed[0]);
        }
        // Auf dem NAS liegt das Original. Was nur MediaSorter weiß, wäre mit der Datei weg.
        let extras = safe.iter().filter(|path| self.has_own_work(path)).count();
        ui(move |c| {
            c.nas_sync.trigger();
            if error {
                c.set_error(&text);
            } else if let Some(window) = c.window() {
                window.global::<Library>().set_notice(text.into());
            }
            if !safe.is_empty() {
                let what = if safe.len() == 1 { "1 Datei ist".to_owned() } else { format!("{} Dateien sind", safe.len()) };
                let warning = match extras {
                    0 => "",
                    1 if safe.len() == 1 => " Deine Bearbeitung oder Beschreibung aus MediaSorter ist dort aber nicht dabei.",
                    _ => " Deine Bearbeitungen und Beschreibungen aus MediaSorter sind dort aber nicht dabei.",
                };
                let question = if safe.len() == 1 { "Soll sie" } else { "Sollen sie" };
                c.offer_delete(safe, "Vom PC löschen?", format!("{what} sicher auf dem NAS.{warning} {question} auf diesem PC gelöscht werden, um Platz zu sparen?"));
            }
        });
        Ok(())
    }

    /// Bearbeitet, beschrieben oder verschlagwortet: steht nur im Katalog und in der `.xmp` daneben.
    fn has_own_work(&self, path: &Path) -> bool {
        let item = self.catalog.id_for_path(path).ok().flatten().and_then(|id| self.catalog.load_one(id).ok().flatten());
        item.is_some_and(|item| item.edit_json.is_some() || !item.caption.is_empty() || !item.tags.is_empty())
    }

    /// Lädt Originale nach `root/JJJJ/MM/TT/Name`; vorhandene Namen werden übersprungen.
    /// Der Watcher liest sie danach ein (nicht stummgeschaltet).
    fn save_from_nas(&self, items: Vec<(i64, String, i64, i64)>, root: &Path) -> Result<()> {
        use media_sorter_lib::nas;
        let client = super::nas::client().context("Nicht am NAS angemeldet.")?;
        let (mut saved, mut skipped, mut failed) = (0, 0, Vec::new());
        for (index, (id, name, taken, mtime)) in items.iter().enumerate() {
            if self.cancel.load(Ordering::Relaxed) {
                break;
            }
            let name = nas::safe_name(name);
            progress("Auf dem Gerät speichern", &name, index, items.len());
            let dest = root.join(nas::day_dir(*taken)).join(&name);
            if dest.exists() {
                skipped += 1;
                continue;
            }
            match client.file(*id, &dest) {
                Ok(()) => {
                    saved += 1;
                    // Änderungszeit wie auf dem NAS (Fallback-Datum für Medien ohne EXIF).
                    if let (Ok(file), Some(time)) = (
                        std::fs::File::options().write(true).open(&dest),
                        std::time::UNIX_EPOCH.checked_add(Duration::from_secs((*mtime).max(0) as u64)),
                    ) {
                        let _ = file.set_modified(time);
                    }
                }
                Err(error) if nas::is_offline(&error) || nas::is_auth_error(&error) => return Err(error),
                Err(error) => failed.push(format!("{name}: {error:#}")),
            }
        }
        let mut text = format!("{} auf dem Gerät gespeichert", count(saved));
        if skipped > 0 {
            text += &format!(", {skipped} übersprungen (Name schon vorhanden)");
        }
        let error = !failed.is_empty();
        if error {
            text = format!("{text}, {} fehlgeschlagen ({})", failed.len(), failed[0]);
        }
        ui(move |c| {
            if error {
                c.set_error(&text);
            } else if let Some(window) = c.window() {
                window.global::<Library>().set_notice(text.into());
            }
        });
        Ok(())
    }

    /// System-Papierkorb. `text`: was vorher schon geschah, `kept`: Kopien, die bleiben, weil das andere Exemplar fehlt.
    fn trash_local(&self, paths: &[PathBuf], forever: bool, mut text: String, kept: usize) -> Result<()> {
        progress("Papierkorb", &count(paths.len()), 0, 0);
        self.mute(paths.iter(), MUTE_HOLD);
        let report = fileops::trash_files(paths, forever)?;
        let gone = report.trashed.iter().filter_map(|path| self.catalog.id_for_path(path).ok().flatten()).collect();
        self.catalog.remove_paths(&report.trashed).context("Katalog nicht aktualisiert")?;
        self.mute(paths.iter(), MUTE_GRACE);
        for (path, error) in &report.failed {
            eprintln!("Papierkorb: {}: {error}", path.display());
        }
        text += &match (report.trashed.len(), report.forever) {
            (all, 0) => format!("{} in den Papierkorb verschoben", count(all)),
            (all, gone) if gone == all => format!("{} endgültig gelöscht", count(all)),
            (all, gone) => format!("{} gelöscht, {gone} davon endgültig", count(all)),
        };
        if kept > 0 {
            text += &format!(" · {} behalten, weil das andere Exemplar fehlt", count(kept));
        }
        if let Some((path, error)) = report.failed.first() {
            text += &format!(" · {} fehlgeschlagen – {}: {error}", report.failed.len(), file_name(path));
        }
        let failed = !report.failed.is_empty();
        ui(move |c| c.files_changed(Changes { items: Vec::new(), gone }, text, failed));
        Ok(())
    }

    /// NAS-Papierkorb: erst die API, dann Katalog und Ansicht (Rückgängig über die NAS-ids).
    fn trash_on_nas(&self, nas_ids: Vec<i64>) -> Result<()> {
        use media_sorter_lib::nas;
        let client = super::nas::client().context("Nicht am NAS angemeldet.")?;
        progress("NAS-Papierkorb", &count(nas_ids.len()), 0, 0);
        if let Err(error) = client.delete(&nas_ids) {
            // Teilweise gelöscht (mehrere Pakete)? Abgleich holt den Serverstand.
            ui(|c| c.nas_sync.trigger());
            let detail = if nas::is_offline(&error) { super::nas::OFFLINE_TEXT.to_owned() } else { format!("{error:#}") };
            anyhow::bail!("Auf dem NAS nicht gelöscht: {detail}. Lokal wurde nichts gelöscht.");
        }
        self.catalog.nas_apply(&nas_ids, &[]).context("Katalog nicht aktualisiert")?;
        ui(move |c| c.nas_deleted(nas_ids));
        Ok(())
    }

    fn run(&self, job: Job) -> Result<()> {
        match job {
            Job::Upload(items) => self.upload(items)?,
            Job::SaveFromNas(items, root) => self.save_from_nas(items, &root)?,
            Job::Transfer { files, target, copy, conflict, inside } => {
                std::fs::create_dir_all(&target)
                    .with_context(|| format!("Zielordner „{}“ konnte nicht angelegt werden", display_path(&target)))?;
                let jobs: Vec<(PathBuf, PathBuf)> =
                    files.iter().filter_map(|file| Some((file.clone(), target.join(file.file_name()?)))).collect();
                let (mode, label, verb) = if copy {
                    (TransferMode::Copy, "Wird kopiert", "kopiert")
                } else {
                    (TransferMode::Move, "Wird verschoben", "verschoben")
                };
                let report = self.transfer(&jobs, mode, conflict, label, &folder_name(&target));
                let changes = match (copy, inside) {
                    (true, true) => self.index_copies(&report)?,
                    (true, false) => Changes::default(),
                    (false, true) => self.moved(&report),
                    (false, false) => self.left(&report)?,
                };
                self.release(&jobs);
                let failed = !report.failed.is_empty();
                let text = summary(verb, &report);
                // Nach dem Kopieren: nur erfolgreich kopierte Originale zum Löschen anbieten.
                let sources: Vec<PathBuf> = if copy { report.done.iter().map(|(from, _)| from.clone()).collect() } else { Vec::new() };
                ui(move |c| {
                    c.files_changed(changes, text, failed);
                    if !sources.is_empty() {
                        let (title, text) = match sources.len() {
                            1 => ("Original löschen?", "Die kopierte Datei liegt jetzt am Ziel. Soll das Original am alten Ort weg?".to_owned()),
                            n => ("Originale löschen?", format!("{n} kopierte Dateien liegen jetzt am Ziel. Sollen die Originale am alten Ort weg?")),
                        };
                        c.offer_delete(sources, title, text);
                    }
                });
            }
            Job::Trash { files: paths, nas_ids, forever } => {
                let mut text = String::new();
                if !nas_ids.is_empty() {
                    // Erst das NAS: scheitert es, wird auch lokal nichts gelöscht.
                    text = format!("{} auf dem NAS gelöscht (30 Tage im NAS-Papierkorb)", count(nas_ids.len()));
                    self.trash_on_nas(nas_ids)?;
                    if paths.is_empty() {
                        // Das sagt schon die Leiste mit „Rückgängig“.
                        return Ok(());
                    }
                    text += " · ";
                }
                self.trash_local(&paths, forever, text, 0)?;
            }
            Job::TrashCopies(pairs, forever) => {
                // Direkt vor dem Löschen: Das andere Exemplar muss noch da und wirklich eine eigene Datei sein.
                let copies: Vec<PathBuf> =
                    pairs.iter().filter(|(copy, kept)| fileops::is_spare_copy(copy, kept)).map(|(copy, _)| copy.clone()).collect();
                self.trash_local(&copies, forever, String::new(), pairs.len() - copies.len())?;
            }
            Job::Rename { path, name } => {
                self.mute([&path], MUTE_HOLD);
                let result = fileops::rename_file(&path, &name);
                if let Ok(new) = &result {
                    self.mute([new], MUTE_GRACE);
                }
                self.mute([&path], MUTE_GRACE);
                let new = result?;
                self.catalog.rename_path(&path, &new).context("Katalog nicht aktualisiert")?;
                let ids: Vec<MediaId> = self.catalog.id_for_path(&new)?.into_iter().collect();
                let items = self.catalog.load_many(&ids)?;
                let text = format!("Umbenannt in „{}“", file_name(&new));
                ui(move |c| c.files_changed(Changes { items, gone: Vec::new() }, text, false));
            }
            Job::Plan { items, root, template, generation } => {
                let plan = fileops::plan_auto_sort_items(&items, &root, &template);
                ui(move |c| c.plan_ready(generation, plan, root));
            }
            Job::Sort { plan, root } => {
                let added = self.ensure_root(&root)?;
                let report = self.transfer(&plan.moves, TransferMode::Move, Conflict::Rename, "Wird sortiert", &folder_name(&root));
                let changes = self.moved(&report);
                self.release(&plan.moves);
                let failed = !report.failed.is_empty();
                let mut text = summary("einsortiert", &report);
                if added.is_some() {
                    text += " · Ordner zur Bibliothek hinzugefügt";
                }
                ui(move |c| {
                    c.files_changed(changes, text, failed);
                    if let Some(id) = added {
                        // Neue Wurzel gleich anzeigen, sonst bleibt die alte Ansicht leer zurück.
                        c.select_root(id);
                        c.tasks.send(Command::AddRoot(root));
                    }
                });
            }
            Job::Export { items, target, options } => {
                let detail = folder_name(&target);
                let mut last = Instant::now() - Duration::from_secs(1);
                let report = export::export_detailed(&items, &target, &options, &self.cancel, &mut |done, total| {
                    if last.elapsed() >= Duration::from_millis(80) || done == total {
                        last = Instant::now();
                        progress("Wird exportiert", &detail, done, total);
                    }
                })?;
                for (path, error) in &report.failed {
                    eprintln!("Export: {}: {error}", path.display());
                }
                let mut text = format!("{} exportiert nach „{detail}“", count(report.written.len()));
                if report.cancelled {
                    text += " · abgebrochen";
                }
                if let Some((path, error)) = report.failed.first() {
                    text += &format!(" · {} fehlgeschlagen – {}: {error}", report.failed.len(), file_name(path));
                }
                let failed = !report.failed.is_empty();
                ui(move |c| c.files_changed(Changes::default(), text, failed));
            }
        }
        Ok(())
    }

    fn mute<'a>(&self, paths: impl IntoIterator<Item = &'a PathBuf>, duration: Duration) {
        if let Ok(mut muted) = self.muted.lock() {
            let until = Instant::now() + duration;
            for path in paths {
                muted.insert(path.clone(), until);
            }
        }
    }

    fn release(&self, jobs: &[(PathBuf, PathBuf)]) {
        self.mute(jobs.iter().flat_map(|(from, to)| [from, to]), MUTE_GRACE);
    }

    fn transfer(
        &self,
        jobs: &[(PathBuf, PathBuf)],
        mode: TransferMode,
        conflict: Conflict,
        label: &'static str,
        detail: &str,
    ) -> FileOpReport {
        self.mute(jobs.iter().flat_map(|(from, to)| [from, to]), MUTE_HOLD);
        let mut last = Instant::now() - Duration::from_secs(1);
        let report = fileops::transfer(jobs, mode, conflict, &self.cancel, &mut |done, total| {
            if last.elapsed() >= Duration::from_millis(80) || done == total {
                last = Instant::now();
                progress(label, detail, done, total);
            }
        });
        for (path, reason) in report.failed.iter().chain(&report.skipped) {
            eprintln!("{label}: {}: {reason}", path.display());
        }
        report
    }

    /// Verschobene Medien behalten ihre ID (und damit Alben, Bewertung …).
    fn moved(&self, report: &FileOpReport) -> Changes {
        let mut gone = Vec::new();
        let mut ids = Vec::new();
        for (from, to) in &report.done {
            // Am Ziel überschriebener Eintrag verschwindet.
            if let Ok(Some(old)) = self.catalog.id_for_path(to) {
                gone.push(old);
            }
            if let Err(error) = self.catalog.rename_path(from, to) {
                eprintln!("Katalog: {} → {}: {error:#}", from.display(), to.display());
            }
            if let Ok(Some(id)) = self.catalog.id_for_path(to) {
                ids.push(id);
            }
        }
        gone.retain(|id| !ids.contains(id));
        let items = self.catalog.load_many(&ids).unwrap_or_default();
        Changes { items, gone }
    }

    /// Aus der Bibliothek hinaus verschoben: Einträge entfernen (XMP-Sidecars wandern mit).
    fn left(&self, report: &FileOpReport) -> Result<Changes> {
        let sources: Vec<PathBuf> = report.done.iter().map(|(from, _)| from.clone()).collect();
        let gone = sources.iter().filter_map(|path| self.catalog.id_for_path(path).ok().flatten()).collect();
        self.catalog.remove_paths(&sources)?;
        Ok(Changes { items: Vec::new(), gone })
    }

    /// Kopien innerhalb der Bibliothek sofort aufnehmen (statt auf den Watcher zu warten).
    fn index_copies(&self, report: &FileOpReport) -> Result<Changes> {
        let copies: Vec<PathBuf> = report.done.iter().map(|(_, to)| to.clone()).collect();
        let indexed = indexer::index_paths(&self.catalog, &copies)?;
        tasks::import_xmp(&self.catalog, &indexed.upserted);
        Ok(Changes { items: self.catalog.load_many(&indexed.upserted)?, gone: Vec::new() })
    }

    /// Legt `root` als überwachten Ordner an, falls er nicht schon in der Bibliothek liegt.
    fn ensure_root(&self, root: &Path) -> Result<Option<i64>> {
        if inside_library(&self.catalog.roots()?, root) {
            return Ok(None);
        }
        std::fs::create_dir_all(root)
            .with_context(|| format!("Zielordner „{}“ konnte nicht angelegt werden", display_path(root)))?;
        let id = self.catalog.add_root(root).context("Ordner konnte nicht zur Bibliothek hinzugefügt werden")?;
        Ok(Some(id))
    }
}

fn inside_library(roots: &[Root], path: &Path) -> bool {
    roots.iter().any(|root| path.starts_with(&root.path))
}

fn file_name(path: &Path) -> String {
    path.file_name().map(|name| name.to_string_lossy().into_owned()).unwrap_or_else(|| display_path(path))
}

/// Was mit lokalen Dateien passiert, als Satzende: `gone` von `all` liegen auf Laufwerken ohne Papierkorb.
fn trash_fate(all: usize, gone: usize) -> String {
    let verb = if all == 1 { "wird" } else { "werden" };
    match gone {
        0 => format!("{verb} in den Papierkorb verschoben."),
        gone if gone == all => format!("{verb} endgültig gelöscht: Auf diesem Laufwerk gibt es keinen Papierkorb."),
        gone => format!("{verb} gelöscht, {gone} davon endgültig: Auf ihrem Laufwerk gibt es keinen Papierkorb."),
    }
}

fn count_without_trash<'a>(paths: impl IntoIterator<Item = &'a PathBuf>) -> usize {
    paths.into_iter().filter(|path| fileops::without_trash(path)).count()
}

/// Bestätigungstext, wenn NAS-Medien beteiligt sind. `gone` lokale Dateien haben keinen Papierkorb.
fn trash_text(local: usize, nas: usize, both: usize, gone: usize) -> String {
    let parts: Vec<String> = [(local, "nur auf diesem Gerät"), (nas, "nur auf dem NAS"), (both, "auf diesem Gerät und dem NAS")]
        .into_iter()
        .filter(|(n, _)| *n > 0)
        .map(|(n, place)| format!("{} {place}", count(n)))
        .collect();
    let here = match gone {
        0 => "gehen in den Papierkorb des Systems".to_owned(),
        gone if gone == local + both => "werden endgültig gelöscht (ihr Laufwerk hat keinen Papierkorb)".to_owned(),
        gone => format!("gehen in den Papierkorb des Systems ({gone} davon endgültig gelöscht, ihr Laufwerk hat keinen)"),
    };
    let mut text = format!(
        "{}. Dateien auf diesem Gerät {here}, Dateien auf dem NAS kommen 30 Tage in den NAS-Papierkorb.",
        parts.join(", ")
    );
    if both > 0 {
        text += " Wo soll gelöscht werden?";
    }
    text
}

fn count(n: usize) -> String {
    if n == 1 {
        "1 Datei".to_owned()
    } else {
        format!("{n} Dateien")
    }
}

/// „12 Dateien verschoben · 2 übersprungen · 1 fehlgeschlagen – IMG_1.jpg: …“
fn summary(verb: &str, report: &FileOpReport) -> String {
    let mut parts = vec![format!("{} {verb}", count(report.done.len()))];
    let skipped = report.skipped.iter().filter(|(_, reason)| reason != "Abgebrochen").count();
    if skipped > 0 {
        parts.push(format!("{skipped} übersprungen"));
    }
    if report.cancelled {
        parts.push("abgebrochen".to_owned());
    }
    if !report.failed.is_empty() {
        parts.push(format!("{} fehlgeschlagen", report.failed.len()));
    }
    let mut text = parts.join(" · ");
    if let Some((path, reason)) = report.failed.first() {
        text += &format!(" – {}: {reason}", file_name(path));
    }
    text
}

/// Vorschau eines Sortierplans: Zusammenfassung, Zielordner mit Anzahl, die ersten Dateien, die nicht gehen, mit Grund.
type PlanPreview = (String, Vec<(String, usize)>, Vec<String>);

fn plan_preview(plan: &SortPlan, root: &Path) -> PlanPreview {
    let relative = |path: &Path| {
        let path = path.strip_prefix(root).unwrap_or(path);
        path.to_string_lossy().replace('\\', "/")
    };
    let mut folders: BTreeMap<String, usize> = BTreeMap::new();
    for (_, to) in &plan.moves {
        *folders.entry(to.parent().map(relative).unwrap_or_default()).or_default() += 1;
    }
    let done = plan.skipped.iter().filter(|(_, reason)| reason == fileops::ALREADY_THERE).count();
    let skipped = plan
        .skipped
        .iter()
        .filter(|(_, reason)| reason != fileops::ALREADY_THERE)
        .take(PREVIEW_LINES)
        .map(|(path, reason)| format!("{}: {reason}", file_name(path)))
        .collect();
    let mut summary = if plan.moves.is_empty() {
        "Nichts zu tun – alle Dateien liegen schon am richtigen Ort.".to_owned()
    } else {
        let folder_word = if folders.len() == 1 { "Ordner" } else { "Ordnern" };
        let verb = if plan.moves.len() == 1 { "wird" } else { "werden" };
        format!("{} {verb} in {} {folder_word} einsortiert", count(plan.moves.len()), folders.len())
    };
    if done > 0 && !plan.moves.is_empty() {
        summary += &format!(" · {done} {} schon richtig", if done == 1 { "liegt" } else { "liegen" });
    }
    if plan.skipped.len() > done {
        summary += &format!(" · {} übersprungen", plan.skipped.len() - done);
    }
    (summary, folders.into_iter().collect(), skipped)
}

/// Duplikat-Gruppen wie in der BCC Gallerie: nur exakte Kopien (gleicher SHA-256).
/// Ähnliche Bilder zeigt „Ähnliche finden“ (Kontextmenü), nicht die Duplikate-Ansicht.
fn group_duplicates(items: &[(MediaId, Option<&str>, Option<u64>)]) -> Vec<(bool, Vec<MediaId>)> {
    duplicates::find_groups(items, 0)
        .into_iter()
        .filter(|group| group.exact)
        .map(|group| (true, group.ids))
        .collect()
}

/// Eine von mehreren gleichen Dateien.
struct Twin {
    id: MediaId,
    favorite: bool,
    /// Hat eigene Angaben: Sterne, Beschreibung, Schlagwörter, Album oder Bearbeitung.
    cared: bool,
    path: String,
}

impl Twin {
    fn new(media: &MediaItem) -> Self {
        Self {
            id: media.id,
            favorite: media.favorite,
            cared: media.rating > 0
                || !media.caption.is_empty()
                || !media.tags.is_empty()
                || !media.albums.is_empty()
                || media.edit_json.is_some(),
            path: media.path.to_string_lossy().into_owned(),
        }
    }
}

/// Standard „Behalten“ wie in der BCC Gallerie: Favorit vor zuerst Hinzugefügtem (kleinste ID)
/// vor kürzestem Pfad. Davor zählt, wer eigene Angaben hat (die gingen sonst mit verloren), und was
/// schon am Namen als Kopie zu erkennen ist, bleibt nur, wenn alle so heißen.
fn default_keep(twins: &[Twin]) -> Option<MediaId> {
    let stems: HashSet<String> = twins.iter().map(|twin| file_stem(&twin.path)).collect();
    twins
        .iter()
        .min_by_key(|twin| {
            (!twin.favorite, !twin.cared, named_as_copy(&twin.path, &stems), twin.id, twin.path.len(), &twin.path)
        })
        .map(|twin| twin.id)
}

/// Dateiname ohne Endung, klein geschrieben.
fn file_stem(path: &str) -> String {
    let name = path.rsplit(['/', '\\']).next().unwrap_or(path).to_lowercase();
    name.rsplit_once('.').map_or(name.as_str(), |(stem, _)| stem).trim_end().to_owned()
}

/// „Kopie von a.jpg“, „a - Kopie (2).jpg“, „a copy.jpg“ … und „a (1).jpg“, wenn es auch ein „a“ gibt (`stems`):
/// Windows nennt gemeinsam umbenannte Fotos selbst „Urlaub (1)“, „Urlaub (2)“.
fn named_as_copy(path: &str, stems: &HashSet<String>) -> bool {
    let stem = file_stem(path);
    // Zähler in Klammern am Ende
    let base = stem
        .strip_suffix(')')
        .and_then(|rest| rest.rsplit_once(" ("))
        .filter(|(_, number)| !number.is_empty() && number.len() < 3 && number.bytes().all(|b| b.is_ascii_digit()))
        .map(|(base, _)| base.trim_end());
    let name = base.unwrap_or(&stem);
    base.is_some_and(|base| stems.contains(base))
        || name.starts_with("kopie von ")
        || name.starts_with("copy of ")
        || [" kopie", "-kopie", "_kopie", " copy", "-copy", "_copy"].iter().any(|end| name.ends_with(end))
}

/// Systemdialog „Ordner wählen“ (blockiert – nur aus einem Hintergrund-Thread aufrufen).
/// Im Harness gibt es keinen Dialog: `MS_HARNESS_PICK_DIR` enthält die Antworten, mit „;“
/// getrennt, der Reihe nach (die letzte gilt für alle weiteren).
pub(super) fn pick_folder(title: &str, start: Option<PathBuf>) -> Option<PathBuf> {
    if std::env::var_os("MS_HARNESS").is_some() {
        static NEXT: AtomicUsize = AtomicUsize::new(0);
        let dirs = std::env::var("MS_HARNESS_PICK_DIR").ok()?;
        let dirs: Vec<&str> = dirs.split(';').filter(|dir| !dir.is_empty()).collect();
        let index = NEXT.fetch_add(1, Ordering::Relaxed).min(dirs.len().saturating_sub(1));
        return dirs.get(index).map(PathBuf::from);
    }
    let mut dialog = rfd::FileDialog::new().set_title(title);
    if let Some(start) = start {
        dialog = dialog.set_directory(start);
    }
    dialog.pick_folder()
}

impl Controller {
    /// Dialog öffnen und sein Eingabefeld sofort fokussieren. Merkt sich, für welche Medien er gilt.
    pub(super) fn open_dialog(&self, dialog: i32) {
        if let Some(window) = self.window() {
            let ids = self.all_targets();
            self.state.borrow_mut().dialog_targets = Some((dialog, ids));
            window.global::<Organize>().set_dialog(dialog);
            window.invoke_focus_dialog();
        }
    }

    fn item_path(state: &State, id: MediaId) -> Option<PathBuf> {
        state.model.index_of(id).and_then(|index| state.model.item(index)).map(|item| item.media.path.clone())
    }

    fn target_paths(&self) -> Vec<PathBuf> {
        let ids = self.targets();
        let state = self.state.borrow();
        ids.iter().filter_map(|&id| Self::item_path(&state, id)).collect()
    }

    fn set_subject(&self, ids: &[MediaId]) {
        let text = subject(ids, self);
        if let Some(window) = self.window() {
            window.global::<Organize>().set_dialog_subject(text.into());
        }
    }

    pub(super) fn set_op(&self, status: Option<Status>) {
        *self.op_status.borrow_mut() = status;
        self.show_status();
    }

    // ------------------------------------------------------------------
    // Zielordner
    // ------------------------------------------------------------------

    fn sorting(&self) -> bool {
        self.window().is_some_and(|window| window.global::<Organize>().get_dialog() == 6)
    }

    fn show_target(&self) {
        let Some(window) = self.window() else { return };
        let state = self.state.borrow();
        let target = if self.sorting() { &state.sort_root } else { &state.target };
        let ui = window.global::<Files>();
        ui.set_target(target.as_deref().map(display_path).unwrap_or_default().into());
        ui.set_outside(target.as_deref().is_some_and(|path| !inside_library(&state.roots, path)));
    }

    pub(super) fn pick_target(&self) {
        let start = {
            let state = self.state.borrow();
            if self.sorting() { state.sort_root.clone() } else { state.target.clone() }
                .or_else(|| state.roots.first().map(|root| root.path.clone()))
        };
        let Some(window) = self.window() else { return };
        let ui = window.global::<Files>();
        if ui.get_picking() {
            return;
        }
        ui.set_picking(true);
        std::thread::spawn(move || {
            let picked = pick_folder("Zielordner wählen", start);
            ui_picked(picked);
        });
    }

    fn target_picked(&self, picked: Option<PathBuf>) {
        if let Some(window) = self.window() {
            window.global::<Files>().set_picking(false);
        }
        let Some(picked) = picked else { return };
        let sorting = self.sorting();
        {
            let mut state = self.state.borrow_mut();
            if sorting {
                state.sort_root = Some(picked);
            } else {
                state.target = Some(picked);
            }
        }
        self.show_target();
        if sorting {
            self.plan();
        }
    }

    // ------------------------------------------------------------------
    // Verschieben / Kopieren / Papierkorb / Umbenennen
    // ------------------------------------------------------------------

    pub(super) fn open_transfer(&self, copy: bool) {
        let ids = self.targets();
        if ids.is_empty() {
            return;
        }
        self.set_subject(&ids);
        if let Some(window) = self.window() {
            let ui = window.global::<Files>();
            ui.set_copy(copy);
            ui.set_conflict(0);
        }
        self.open_dialog(4);
        self.show_target();
    }

    pub(super) fn run_transfer(&self) {
        let files = self.target_paths();
        let (target, inside) = {
            let state = self.state.borrow();
            let Some(target) = state.target.clone() else { return };
            let inside = inside_library(&state.roots, &target);
            (target, inside)
        };
        let Some(window) = self.window() else { return };
        let ui = window.global::<Files>();
        let conflict = match ui.get_conflict() {
            1 => Conflict::Skip,
            2 => Conflict::Overwrite,
            _ => Conflict::Rename,
        };
        let copy = ui.get_copy();
        window.global::<Organize>().set_dialog(0);
        if !files.is_empty() {
            self.files.send(Job::Transfer { files, target, copy, conflict, inside });
        }
    }

    /// Ziele des Papierkorbs zählen: (nur auf diesem Gerät, nur auf dem NAS, auf beiden).
    fn trash_counts(&self, ids: &[MediaId]) -> (usize, usize, usize) {
        let state = self.state.borrow();
        ids.iter().fold((0, 0, 0), |(local, nas, both), &id| {
            match state.model.index_of(id).and_then(|index| state.model.item(index)).map(|item| item.nas) {
                _ if id < 0 => (local, nas + 1, both),
                Some(3) => (local, nas, both + 1),
                _ => (local + 1, nas, both),
            }
        })
    }

    pub(super) fn open_trash(&self) {
        let ids = self.all_targets();
        let (local, nas, both) = self.trash_counts(&ids);
        if nas > 0 && super::nas::client().is_none() {
            self.set_error("Nicht am NAS angemeldet (Einstellungen → NAS) – NAS-Fotos können nicht gelöscht werden.");
            return;
        }
        let gone = {
            let state = self.state.borrow();
            let paths: Vec<PathBuf> = ids.iter().filter(|&&id| id >= 0).filter_map(|&id| Self::item_path(&state, id)).collect();
            count_without_trash(&paths)
        };
        let mut text = match ids.as_slice() {
            [] => return,
            _ if nas + both > 0 => trash_text(local, nas, both, gone),
            [_] => format!("„{}“ {}", subject(&ids, self), trash_fate(1, gone)),
            ids => format!("{} {}", count(ids.len()), trash_fate(ids.len(), gone)),
        };
        if nas + both + gone == 0 {
            text += " Von dort kannst du alles zurückholen.";
        }
        if let Some(window) = self.window() {
            let ui = window.global::<Files>();
            ui.set_trash_choice(both > 0);
            ui.set_trash_scope(-1);
            ui.set_forever(gone > 0);
            ui.set_confirm_text(text.into());
        }
        self.open_dialog(8);
    }

    pub(super) fn run_trash(&self) {
        let Some(window) = self.window() else { return };
        let ui = window.global::<Files>();
        // 0 = nur auf diesem Gerät, 1 = nur auf dem NAS, 2 = überall (ohne BEIDE: jedes dort, wo es liegt).
        let scope = if ui.get_trash_choice() { ui.get_trash_scope() } else { 2 };
        if scope < 0 {
            return;
        }
        let ids = self.all_targets();
        let files = if scope == 1 {
            Vec::new()
        } else {
            let state = self.state.borrow();
            ids.iter().filter(|&&id| id >= 0).filter_map(|&id| Self::item_path(&state, id)).collect()
        };
        let nas_ids = if scope == 0 { Vec::new() } else { self.state.borrow().model.nas_ids(&ids) };
        if !files.is_empty() || !nas_ids.is_empty() {
            self.files.send(Job::Trash { files, nas_ids, forever: ui.get_forever() });
            if scope == 2 {
                self.leave_photo(&ids);
            }
        }
    }

    /// Nach Kopieren/Hochladen fragen, ob die Originale in den Papierkorb sollen (wiederherstellbar).
    pub(super) fn offer_delete(&self, files: Vec<PathBuf>, title: &str, text: String) {
        let files: Vec<PathBuf> = files.into_iter().filter(|path| path.is_file()).collect();
        if files.is_empty() {
            return;
        }
        let gone = count_without_trash(&files);
        let fate = match gone {
            0 => "Das landet im Papierkorb des Systems und lässt sich dort wiederherstellen.".to_owned(),
            gone if gone == files.len() => "Dort gibt es keinen Papierkorb, gelöscht wird endgültig.".to_owned(),
            gone => format!("Endgültig gelöscht: {gone} davon, denn auf ihrem Laufwerk gibt es keinen Papierkorb."),
        };
        self.state.borrow_mut().offer_delete = files;
        if let Some(window) = self.window() {
            let ui = window.global::<Files>();
            ui.set_offer_title(title.into());
            ui.set_offer_text(format!("{text} {fate}").into());
            ui.set_forever(gone > 0);
        }
        self.open_dialog(15);
    }

    pub(super) fn run_offer(&self) {
        let files = std::mem::take(&mut self.state.borrow_mut().offer_delete);
        let Some(window) = self.window() else { return };
        if !files.is_empty() {
            let forever = window.global::<Files>().get_forever();
            self.files.send(Job::Trash { files, nas_ids: Vec::new(), forever });
        }
    }

    pub(super) fn open_rename(&self) {
        let ids = self.targets();
        let [id] = ids.as_slice() else { return };
        let name = {
            let state = self.state.borrow();
            Self::item_path(&state, *id).map(|path| file_name(&path)).unwrap_or_default()
        };
        self.set_subject(&ids);
        if let Some(window) = self.window() {
            let ui = window.global::<Files>();
            ui.set_rename_text(name.into());
            ui.set_rename_error(SharedString::new());
        }
        self.open_dialog(5);
    }

    pub(super) fn rename_edited(&self, text: &str) {
        let error = fileops::validate_file_name(text.trim()).err().map(|error| format!("{error:#}")).unwrap_or_default();
        if let Some(window) = self.window() {
            window.global::<Files>().set_rename_error(error.into());
        }
    }

    pub(super) fn run_rename(&self, text: &str) {
        let paths = self.target_paths();
        if let Some(window) = self.window() {
            window.global::<Organize>().set_dialog(0);
        }
        let Some(path) = paths.into_iter().next() else { return };
        if file_name(&path) != text.trim() {
            self.files.send(Job::Rename { path, name: text.trim().to_owned() });
        }
    }

    /// Ergebnis einer Dateioperation ins Modell übernehmen und melden.
    fn files_changed(&self, changes: Changes, text: String, failed: bool) {
        {
            let mut state = self.state.borrow_mut();
            let gone: HashSet<MediaId> = changes.gone.into_iter().collect();
            state.model.remove_ids(&gone);
            let stale = state.model.upsert(changes.items);
            for id in stale.into_iter().chain(gone) {
                state.forget_images(id);
            }
        }
        self.model_changed();
        if failed {
            self.set_error(&text);
        } else if let Some(window) = self.window() {
            window.global::<Library>().set_notice(text.into());
        }
    }

    // ------------------------------------------------------------------
    // Automatisch sortieren
    // ------------------------------------------------------------------

    pub(super) fn open_sort(&self) {
        let has_selection = {
            let mut state = self.state.borrow_mut();
            if state.sort_root.is_none() {
                state.sort_root = match &state.source {
                    Source::Root(_, path) => Some(path.clone()),
                    _ => state.roots.first().map(|root| root.path.clone()),
                };
            }
            !state.selection.is_empty()
        };
        if let Some(window) = self.window() {
            window.global::<Files>().set_scope(if has_selection { 0 } else { 1 });
        }
        self.open_dialog(6);
        self.show_target();
        self.plan();
    }

    pub(super) fn plan(&self) {
        let Some(window) = self.window() else { return };
        let ui = window.global::<Files>();
        let template = ui.get_template().to_string();
        let by_selection = ui.get_scope() == 0;
        let (items, root, generation) = {
            let mut state = self.state.borrow_mut();
            state.plan_generation += 1;
            state.plan = None;
            let ids =
                if by_selection { state.selection.ordered(&state.view_ids) } else { state.view_ids.clone() };
            let items: Vec<SortItem> = ids
                .iter()
                .filter_map(|&id| state.model.index_of(id).and_then(|index| state.model.item(index)))
                .map(|item| SortItem {
                    path: item.media.path.clone(),
                    // Ohne Aufnahmedatum → „Ohne Datum“ (das Dateidatum ist oft nur das Kopierdatum).
                    taken: item.dated.then(|| item.media.taken()).flatten(),
                    place: item.media.place.clone(),
                    camera: (!item.camera.is_empty()).then(|| item.camera.clone()),
                })
                .collect();
            (items, state.sort_root.clone(), state.plan_generation)
        };
        ui.set_plan_count(0);
        let Some(root) = root else {
            ui.set_planning(false);
            ui.set_plan_summary("Bitte einen Zielordner wählen.".into());
            return;
        };
        if template.trim().is_empty() {
            ui.set_planning(false);
            ui.set_plan_summary("Bitte eine Vorlage eingeben, z. B. {jahr}/{monat}/{tag}.".into());
            return;
        }
        ui.set_planning(true);
        self.files.send(Job::Plan { items, root, template, generation });
    }

    fn plan_ready(&self, generation: u64, plan: SortPlan, root: PathBuf) {
        if self.state.borrow().plan_generation != generation {
            return;
        }
        let (summary, folders, skipped) = plan_preview(&plan, &root);
        if let Some(window) = self.window() {
            let ui = window.global::<Files>();
            ui.set_planning(false);
            ui.set_plan_count(plan.moves.len() as i32);
            ui.set_plan_summary(summary.into());
            let folders: Vec<PlanRow> = folders
                .into_iter()
                .map(|(label, count)| PlanRow { label: label.into(), count: count as i32 })
                .collect();
            ui.set_plan_folders(ModelRc::new(VecModel::from(folders)));
            ui.set_plan_skipped(strings(skipped));
        }
        self.state.borrow_mut().plan = Some((plan, root));
    }

    pub(super) fn run_sort(&self) {
        let Some((plan, root)) = self.state.borrow_mut().plan.take() else { return };
        if let Some(window) = self.window() {
            window.global::<Organize>().set_dialog(0);
        }
        if !plan.moves.is_empty() {
            self.files.send(Job::Sort { plan, root });
        }
    }

    // ------------------------------------------------------------------
    // Exportieren
    // ------------------------------------------------------------------

    pub(super) fn open_export(&self) {
        let ids = self.targets();
        if ids.is_empty() {
            return;
        }
        self.set_subject(&ids);
        self.open_dialog(7);
        self.show_target();
    }

    pub(super) fn run_export(&self) {
        let Some(window) = self.window() else { return };
        let ui = window.global::<Files>();
        let Some(target) = self.state.borrow().target.clone() else { return };
        let apply_edits = ui.get_apply_edits();
        let text = ui.get_wm_text().trim().to_owned();
        let template = ui.get_name_template().trim().to_owned();
        let options = ExportOptions {
            max_edge: [None, Some(1024), Some(1600), Some(2048), Some(3840)][ui.get_size().clamp(0, 4) as usize],
            jpeg_quality: [70, 80, 90, 95, 100][ui.get_quality().clamp(0, 4) as usize],
            apply_edits,
            watermark: (!text.is_empty()).then(|| Watermark {
                text,
                position: [Corner::TopLeft, Corner::TopRight, Corner::BottomLeft, Corner::BottomRight, Corner::Center]
                    [ui.get_wm_pos().clamp(0, 4) as usize],
                opacity: [0.3, 0.6, 0.9][ui.get_wm_opacity().clamp(0, 2) as usize],
                ..Watermark::default()
            }),
            name_template: if template.is_empty() { "{name}".to_owned() } else { template },
            ..ExportOptions::default()
        };
        let ids = self.targets();
        let items: Vec<(PathBuf, Option<EditStack>)> = {
            let state = self.state.borrow();
            ids.iter()
                .filter_map(|&id| state.model.index_of(id).and_then(|index| state.model.item(index)))
                .filter(|item| !item.is_video())
                .map(|item| {
                    let edits = item.media.edit_json.as_deref().and_then(|json| edits::from_json(json).ok());
                    (item.media.path.clone(), edits)
                })
                .collect()
        };
        window.global::<Organize>().set_dialog(0);
        if items.is_empty() {
            self.set_error("Videos können nicht exportiert werden.");
            return;
        }
        self.files.send(Job::Export { items, target, options });
    }

    // ------------------------------------------------------------------
    // Ähnliche Bilder / Duplikate
    // ------------------------------------------------------------------

    pub(super) fn find_similar(&self) {
        let Some(id) = self.targets().first().copied() else { return };
        let found = {
            let state = self.state.borrow();
            let target = state.model.index_of(id).and_then(|index| state.model.item(index)).and_then(|item| item.media.phash);
            target.map(|target| {
                let items: Vec<(MediaId, u64)> =
                    state.model.snapshot().iter().filter_map(|item| Some((item.media.id, item.media.phash?))).collect();
                duplicates::similar_to(target, &items, SIMILAR_DISTANCE).into_iter().map(|(id, _)| id).collect::<HashSet<_>>()
            })
        };
        let Some(found) = found else {
            self.set_error("Für dieses Bild gibt es noch keinen Bildvergleich – bitte warten, bis er berechnet ist.");
            return;
        };
        if let Some(window) = self.window() {
            let nav = window.global::<Nav>();
            nav.set_source(9);
            nav.set_folder_id(-1);
            window.global::<Organize>().set_in_album(false);
        }
        self.state.borrow_mut().source = Source::Ids(Arc::new(found));
        self.update_title();
        self.refresh_view(false);
    }

    /// Duplikat-Gruppen neu berechnen (im Hintergrund), nur wenn die Ansicht offen ist.
    pub(super) fn update_duplicates(&self) {
        let items = {
            let state = self.state.borrow();
            if state.source != Source::Duplicates {
                return;
            }
            state.model.snapshot()
        };
        if let Some(window) = self.window() {
            window.global::<Files>().set_dup_busy(true);
        }
        std::thread::spawn(move || {
            let input: Vec<(i64, Option<&str>, Option<u64>)> =
                items.iter().map(|item| (item.media.id, item.media.content_hash.as_deref(), item.media.phash)).collect();
            let mut groups = group_duplicates(&input);
            // Ein Ordner kann doppelt eingebunden sein (Verknüpfung, Netzlaufwerk): Dieselbe Datei ist keine Kopie.
            let paths: HashMap<MediaId, &PathBuf> = items.iter().map(|item| (item.media.id, &item.media.path)).collect();
            for (_, ids) in &mut groups {
                let mut seen = HashSet::new();
                ids.retain(|id| {
                    let path = paths[id];
                    seen.insert(path.canonicalize().unwrap_or_else(|_| path.clone()))
                });
            }
            ui(move |c| c.duplicates_ready(groups));
        });
    }

    fn duplicates_ready(&self, groups: Vec<(bool, Vec<MediaId>)>) {
        {
            let mut state = self.state.borrow_mut();
            let kept: HashSet<MediaId> = state.dups.iter().map(|dup| dup.keep).collect();
            let model = &state.model;
            let dups: Vec<Dup> = groups
                .into_iter()
                .filter_map(|(exact, ids)| {
                    let ids: Vec<MediaId> = ids.into_iter().filter(|id| model.index_of(*id).is_some()).collect();
                    if ids.len() < 2 {
                        return None;
                    }
                    let keep = match ids.iter().find(|id| kept.contains(id)) {
                        Some(&id) => id,
                        None => {
                            let twins: Vec<Twin> = ids.iter().filter_map(|&id| model.get(id)).map(|item| Twin::new(&item.media)).collect();
                            default_keep(&twins)?
                        }
                    };
                    Some(Dup { exact, ids, keep })
                })
                .collect();
            state.dups = dups;
        }
        if let Some(window) = self.window() {
            window.global::<Files>().set_dup_busy(false);
        }
        self.render_duplicates(true);
    }

    pub(super) fn keep_duplicate(&self, group: usize, item: usize) {
        {
            let mut state = self.state.borrow_mut();
            let Some(dup) = state.dups.get_mut(group) else { return };
            let Some(&id) = dup.ids.get(item) else { return };
            dup.keep = id;
        }
        self.render_duplicates(false);
    }

    /// Medien, die beim Aufräumen in den Papierkorb gehen: angezeigte Gruppen ohne „Behalten“.
    /// Jeweils mit dem Bild, das bleibt. Was in irgendeiner Gruppe behalten wird, bleibt immer (ein Bild kann in einer
    /// exakten und einer ähnlichen Gruppe stehen).
    fn duplicate_losers(state: &State) -> Vec<(MediaId, MediaId)> {
        let shown = &state.dups[..state.dups.len().min(MAX_GROUPS)];
        let kept: HashSet<MediaId> = shown.iter().map(|dup| dup.keep).collect();
        let mut seen = HashSet::new();
        shown
            .iter()
            .flat_map(|dup| dup.ids.iter().map(|&id| (id, dup.keep)))
            .filter(|(id, _)| !kept.contains(id) && seen.insert(*id))
            .collect()
    }

    pub(super) fn trash_duplicates(&self) {
        let Some(window) = self.window() else { return };
        if window.global::<Organize>().get_dialog() == 9 {
            // Genau die, nach denen gefragt wurde, auch wenn inzwischen neue Kopien aufgetaucht sind.
            let copies = std::mem::take(&mut self.state.borrow_mut().dup_trash);
            self.files.send(Job::TrashCopies(copies, window.global::<Files>().get_forever()));
            return;
        }
        let (paths, bytes, similar) = {
            let state = self.state.borrow();
            let mut bytes = 0;
            let losers = Self::duplicate_losers(&state);
            let similar =
                losers.iter().filter(|(id, _)| !state.dups.iter().any(|dup| dup.exact && dup.ids.contains(id))).count();
            let paths: Vec<(PathBuf, PathBuf)> = losers
                .into_iter()
                .filter_map(|(copy, kept)| Some((state.model.get(copy)?, state.model.get(kept)?)))
                .map(|(copy, kept)| {
                    bytes += copy.media.record.size_bytes;
                    (copy.media.path.clone(), kept.media.path.clone())
                })
                .collect();
            (paths, bytes, similar)
        };
        if paths.is_empty() {
            return;
        }
        let gone = count_without_trash(paths.iter().map(|(copy, _)| copy));
        let mut text = format!(
            "{} ({}) {} Je Gruppe bleibt das Bild mit dem Haken.",
            count(paths.len()),
            library::file_size(bytes),
            trash_fate(paths.len(), gone)
        );
        if similar > 0 {
            text += &format!(" {similar} davon sind nur ähnlich, nicht identisch – bitte vorher prüfen.");
        }
        self.state.borrow_mut().dup_trash = paths;
        window.global::<Files>().set_confirm_text(text.into());
        window.global::<Files>().set_forever(gone > 0);
        self.open_dialog(9);
    }

    /// Duplikate-Ansicht füllen. `rebuild` = Gruppen haben sich geändert.
    fn render_duplicates(&self, rebuild: bool) {
        let Some(window) = self.window() else { return };
        let (rows, summary, status) = {
            let mut state = self.state.borrow_mut();
            let state = &mut *state;
            let mut rows: Vec<(String, Vec<DupItem>)> = Vec::new();
            for dup in state.dups.iter().take(MAX_GROUPS) {
                // Gleiche Dateien sehen gleich aus: Je Gruppe (und Bearbeitung) wird nur ein Bild geladen. Einzeln passten
                // sie bei vielen Kopien nicht in den Speicher, verdrängten sich gegenseitig und blieben alle grau.
                let mut pictures: Vec<(Option<EditStack>, Option<Image>)> = Vec::new();
                let mut items = Vec::new();
                let mut freed = 0;
                for &id in &dup.ids {
                    let Some(item) = state.model.index_of(id).and_then(|index| state.model.item(index)) else { continue };
                    let record = &item.media.record;
                    if id != dup.keep {
                        freed += record.size_bytes;
                    }
                    let path = item.media.path.clone();
                    let edits = super::loader::edits_of(item);
                    let thumb = match pictures.iter().find(|(known, _)| *known == edits) {
                        Some((_, picture)) => picture.clone(),
                        None => {
                            let job = (id, edits.clone());
                            let picture = request_thumb(&self.loader, &mut state.thumbs, &mut state.pending_thumbs, &state.failed, job, &path, item.is_video());
                            // Nicht lesbar? Dann soll die nächste gleiche Datei das Bild liefern.
                            if !state.failed.contains(&id) {
                                pictures.push((edits, picture.clone()));
                            }
                            picture
                        }
                    };
                    items.push(DupItem {
                        id: id as i32,
                        loaded: thumb.is_some(),
                        thumb: thumb.unwrap_or_default(),
                        name: item.name.as_str().into(),
                        folder: path.parent().map(folder_name).unwrap_or_default().into(),
                        keep: id == dup.keep,
                    });
                }
                let title = format!("{} gleiche Dateien · {} werden frei", items.len(), library::file_size(freed));
                rows.push((title, items));
            }
            let losers = Self::duplicate_losers(state).len();
            let mut summary = format!(
                "{} {} doppelt. Je Gruppe bleibt das Bild mit dem Haken – klicke ein anderes an, um es zu behalten.",
                count(losers),
                if losers == 1 { "ist" } else { "sind" }
            );
            if state.dups.len() > MAX_GROUPS {
                summary += &format!(" Zu sehen sind die ersten {MAX_GROUPS} Gruppen.");
            }
            let status = if state.hashing {
                "Der Bildvergleich läuft noch im Hintergrund – die Liste füllt sich danach.".to_owned()
            } else {
                "Alle Dateien sind einzigartig.".to_owned()
            };
            (rows, summary, status)
        };
        let ui = window.global::<Files>();
        ui.set_dup_summary(summary.into());
        ui.set_dup_status(status.into());
        let mut models = self.dup_rows.borrow_mut();
        if rebuild || models.len() != rows.len() {
            *models = rows.iter().map(|(_, items)| Rc::new(VecModel::from(items.clone()))).collect();
            let groups: Vec<DupGroup> = rows
                .into_iter()
                .zip(models.iter())
                .map(|((title, _), model)| DupGroup { title: title.into(), items: ModelRc::from(model.clone()) })
                .collect();
            ui.set_groups(ModelRc::new(VecModel::from(groups)));
        } else {
            for ((_, items), model) in rows.into_iter().zip(models.iter()) {
                super::sync_model(model, items);
            }
        }
    }

    /// Ein Vorschaubild ist fertig: Duplikate-Ansicht nachziehen, falls betroffen.
    pub(super) fn duplicate_thumb_loaded(&self, id: MediaId) {
        let shown = {
            let state = self.state.borrow();
            state.source == Source::Duplicates && state.dups.iter().take(MAX_GROUPS).any(|dup| dup.ids.contains(&id))
        };
        if shown {
            self.render_duplicates(false);
        }
    }

    /// Neue Hashes aus dem Hintergrund still ins Modell übernehmen (kein Neuaufbau der Ansicht).
    pub(super) fn set_hashes(&self, results: Vec<(MediaId, String, Option<u64>)>) {
        let mut state = self.state.borrow_mut();
        state.hashing = true;
        let ids: Vec<MediaId> = results.iter().map(|(id, _, _)| *id).collect();
        let mut by_id: HashMap<MediaId, (String, Option<u64>)> =
            results.into_iter().map(|(id, hash, phash)| (id, (hash, phash))).collect();
        state.model.edit(&ids, |media| {
            if let Some((hash, phash)) = by_id.remove(&media.id) {
                media.content_hash = Some(hash);
                media.phash = phash;
            }
        });
    }

    pub(super) fn hashes_finished(&self) {
        let nas = {
            let mut state = self.state.borrow_mut();
            state.hashing = false;
            // Neue Prüfsummen: LOKAL ↔ BEIDE neu zuordnen (z. B. nach „Auf Gerät speichern“).
            state.model.refresh_nas()
        };
        if nas {
            self.model_changed();
        }
        self.update_duplicates();
    }
}

fn ui_picked(picked: Option<PathBuf>) {
    ui(move |c| c.target_picked(picked));
}

/// Vorschaubild aus dem Cache oder Laden anstoßen (wie `Controller::tile`).
pub(super) fn request_thumb(
    loader: &super::loader::Loader,
    thumbs: &mut super::loader::Lru<Image>,
    pending: &mut HashSet<MediaId>,
    failed: &HashSet<MediaId>,
    (id, edits): (MediaId, Option<EditStack>),
    path: &Path,
    video: bool,
) -> Option<Image> {
    if let Some(image) = thumbs.get(id) {
        return Some(image);
    }
    if !video && !failed.contains(&id) && pending.insert(id) {
        for job in loader.push(LoadJob { kind: JobKind::Thumb, id, path: path.to_path_buf(), edits }, 0) {
            pending.remove(&job.id);
        }
    }
    None
}

fn strings(values: Vec<String>) -> ModelRc<SharedString> {
    ModelRc::new(VecModel::from(values.into_iter().map(SharedString::from).collect::<Vec<_>>()))
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Fenster zu, während eine große Datei auf ein anderes Laufwerk wandert. Manuell mit eigenem, leerem Datenordner auf
    /// der Festplatte: `MEDIASORTER_DATA_DIR=… cargo test closing_waits -- --ignored`
    #[test]
    #[ignore]
    fn closing_waits_for_the_running_file() {
        let data = media_sorter_lib::paths::data_dir().unwrap();
        let (from, to) = (std::env::temp_dir().join(format!("ms-zu-{}", std::process::id())), data.join("ziel"));
        std::fs::create_dir_all(&from).unwrap();
        std::fs::create_dir_all(&to).unwrap();
        let catalog = tasks::open_catalog().unwrap();
        for root in [&from, &to] {
            catalog.add_root(root).unwrap();
        }
        let files: Vec<PathBuf> = (0..4).map(|n| from.join(format!("{n}.mp4"))).collect();
        for file in &files {
            std::fs::File::create(file).unwrap().set_len(150 << 20).unwrap();
        }
        indexer::index_paths(&catalog, &files).unwrap();
        let ops = FileOps::start(Muted::default());
        ops.send(Job::Transfer { files: files.clone(), target: to.clone(), copy: false, conflict: Conflict::Rename, inside: true });
        while std::fs::read_dir(&to).unwrap().next().is_none() {
            std::thread::sleep(Duration::from_millis(1));
        }
        ops.finish();
        let mut moved = 0;
        for file in &files {
            let target = to.join(file.file_name().unwrap());
            assert!(file.exists() != target.exists(), "halb verschoben: {}", file.display());
            let now = if target.exists() { &target } else { file };
            assert_eq!(now.metadata().unwrap().len(), 150 << 20);
            assert!(catalog.id_for_path(now).unwrap().is_some(), "Katalog kennt {} nicht", now.display());
            moved += usize::from(target.exists());
        }
        assert!((1..4).contains(&moved), "{moved}");
        std::fs::remove_dir_all(from).unwrap();
    }

    fn report() -> FileOpReport {
        FileOpReport {
            done: vec![(PathBuf::from("/a/1.jpg"), PathBuf::from("/b/1.jpg")); 3],
            skipped: vec![(PathBuf::from("/a/2.jpg"), "Liegt bereits am Ziel".into())],
            failed: vec![(PathBuf::from("/a/3.jpg"), "Zugriff verweigert".into())],
            ..FileOpReport::default()
        }
    }

    #[test]
    fn trash_text_names_places_and_asks_only_for_both() {
        let text = trash_text(2, 1, 0, 0);
        assert!(text.starts_with("2 Dateien nur auf diesem Gerät, 1 Datei nur auf dem NAS."), "{text}");
        assert!(!text.contains("Wo soll"));
        assert!(trash_text(0, 0, 3, 0).starts_with("3 Dateien auf diesem Gerät und dem NAS."));
        assert!(trash_text(0, 0, 3, 0).ends_with("Wo soll gelöscht werden?"));
        // Netzlaufwerk oder Speicherkarte: kein Papierkorb
        assert!(trash_text(2, 1, 0, 2).contains("werden endgültig gelöscht"));
        assert!(trash_text(2, 1, 0, 1).contains("(1 davon endgültig gelöscht"));
        assert_eq!(trash_fate(1, 1), "wird endgültig gelöscht: Auf diesem Laufwerk gibt es keinen Papierkorb.");
        assert_eq!(trash_fate(3, 0), "werden in den Papierkorb verschoben.");
        assert!(trash_fate(3, 2).starts_with("werden gelöscht, 2 davon endgültig"));
    }

    #[test]
    fn summary_counts_and_first_error() {
        assert_eq!(
            summary("verschoben", &report()),
            "3 Dateien verschoben · 1 übersprungen · 1 fehlgeschlagen – 3.jpg: Zugriff verweigert"
        );
        let one = FileOpReport { done: vec![(PathBuf::from("/a"), PathBuf::from("/b"))], ..FileOpReport::default() };
        assert_eq!(summary("kopiert", &one), "1 Datei kopiert");
    }

    #[test]
    fn plan_preview_groups_by_folder() {
        let root = Path::new("/ziel");
        let plan = SortPlan {
            moves: vec![
                (PathBuf::from("/q/a.jpg"), PathBuf::from("/ziel/2019/07/14/a.jpg")),
                (PathBuf::from("/q/b.jpg"), PathBuf::from("/ziel/2019/07/14/b.jpg")),
                (PathBuf::from("/q/c.jpg"), PathBuf::from("/ziel/Ohne Datum/c.jpg")),
            ],
            skipped: vec![
                (PathBuf::from("/ziel/2019/07/14/d.jpg"), fileops::ALREADY_THERE.into()),
                (PathBuf::from("/"), "Ungültiger Pfad".into()),
            ],
        };
        let (summary, folders, skipped) = plan_preview(&plan, root);
        assert_eq!(summary, "3 Dateien werden in 2 Ordnern einsortiert · 1 liegt schon richtig · 1 übersprungen");
        assert_eq!(folders, vec![("2019/07/14".to_owned(), 2), ("Ohne Datum".to_owned(), 1)]);
        assert_eq!(skipped.len(), 1);
        assert!(skipped[0].ends_with("Ungültiger Pfad"));
        let single = SortPlan { moves: plan.moves[..1].to_vec(), skipped: Vec::new() };
        assert_eq!(plan_preview(&single, root).0, "1 Datei wird in 1 Ordner einsortiert");
        let (empty, ..) = plan_preview(&SortPlan::default(), root);
        assert!(empty.starts_with("Nichts zu tun"));
    }

    #[test]
    fn duplicate_groups_only_exact_copies() {
        const B: u64 = 0xaaaa_aaaa_aaaa_0000;
        let items = [
            (1, Some("h1"), Some(B)),
            (2, Some("h1"), Some(B)),
            // verkleinerte Fassung von 1/2: in der Gallerie kein Duplikat
            (3, Some("h3"), Some(B ^ 0b0001)),
            (4, Some("h4"), Some(B ^ 0b0011)),
        ];
        assert_eq!(group_duplicates(&items), vec![(true, vec![1, 2])]);
    }

    #[test]
    fn keep_favorite_then_first_added_then_short_path() {
        let k = |id, favorite, path: &str| Twin { id, favorite, cared: false, path: path.to_owned() };
        assert_eq!(default_keep(&[k(1, false, "/a/x.jpg"), k(2, true, "/b/x.jpg")]), Some(2));
        assert_eq!(default_keep(&[k(5, false, "/a.jpg"), k(3, false, "/very/long/x.jpg")]), Some(3));
        assert_eq!(default_keep(&[]), None);
        // Die Kopie wurde zuerst gefunden, trotzdem bleibt das Original.
        assert_eq!(default_keep(&[k(1, false, "/Alt/Kopie von a.jpg"), k(9, false, "/Urlaub/a.jpg")]), Some(9));
        assert_eq!(default_keep(&[k(1, false, "/a (1).jpg"), k(2, false, "/a (2).jpg")]), Some(1));
        assert_eq!(default_keep(&[k(1, false, "/a (1).jpg"), k(2, false, "/a.jpg")]), Some(2));
        // „Urlaub (1)“ ist ein eigener Name, solange es kein „Urlaub“ gibt.
        assert_eq!(default_keep(&[k(1, false, "/Urlaub (1).jpg"), k(2, false, "/DSC_0001.jpg")]), Some(1));
        // Eigene Angaben (Beschreibung, Album …) bleiben erhalten.
        let cared = Twin { cared: true, ..k(7, false, "/b/a - Kopie.jpg") };
        assert_eq!(default_keep(&[k(1, false, "/a.jpg"), cared]), Some(7));
        let stems = HashSet::from(["img_1".to_owned()]);
        for copy in ["C:\\Fotos\\a - Kopie.jpg", "/a - Kopie (2).jpg", "/IMG_1 (3).JPG", "/Copy of a.png", "/a_copy.jpg"] {
            assert!(named_as_copy(copy, &stems), "{copy}");
        }
        for original in ["/a.jpg", "/Kopie von uns/a.jpg", "/Paris (2019).jpg", "/kopierer.jpg", "/IMG_20260308_1.jpg", "/b (2).jpg"] {
            assert!(!named_as_copy(original, &stems), "{original}");
        }
    }

    #[test]
    fn library_membership() {
        let roots = vec![Root { id: 1, path: PathBuf::from("/fotos") }];
        assert!(inside_library(&roots, Path::new("/fotos/2019")));
        assert!(!inside_library(&roots, Path::new("/fotos2")));
    }
}

#[cfg(test)]
mod eta_tests {
    use super::eta_text;
    use std::time::Duration;

    #[test]
    fn eta_needs_progress_and_time() {
        assert_eq!(eta_text(Duration::from_secs(1), 50, 100), "");
        assert_eq!(eta_text(Duration::from_secs(10), 0, 100), "");
        assert_eq!(eta_text(Duration::from_secs(10), 100, 100), "");
    }

    #[test]
    fn eta_scales_with_remaining_bytes() {
        assert_eq!(eta_text(Duration::from_secs(60), 50, 100), "noch ca. 1 Min.");
        assert_eq!(eta_text(Duration::from_secs(20), 50, 100), "noch ca. 20 Sek.");
        assert_eq!(eta_text(Duration::from_secs(600), 10, 100), "noch ca. 1 Std. 30 Min.");
        assert_eq!(eta_text(Duration::from_secs(4), 90, 100), "gleich fertig");
    }
}
