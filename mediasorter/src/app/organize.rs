//! Ordnen: Auswahl, Ablage, Bewertung/Favorit/Tags/Beschriftung, Alben.
//! Das In-Memory-Modell wird sofort geändert; Katalog und XMP-Sidecars
//! schreibt ein eigener Thread (`Writer`).

use std::{cell::RefCell, collections::HashSet, sync::mpsc, thread::JoinHandle};

use anyhow::{Context, Result};
use media_sorter_lib::{
    catalog::{AlbumInfo, Catalog, MediaId, MediaItem},
    xmp::{self, XmpData},
};
use slint::{ComponentHandle, Model as _, ModelRc, SharedString, VecModel};

use super::{tasks, with_controller, Controller};
use crate::{AlbumItem, Nav, Organize, Selection as UiSelection};

/// Einstellung „XMP-Dateien schreiben“.
pub const XMP_SETTING: &str = "xmp.write";

pub enum Write {
    Rating(Vec<MediaId>, u8),
    Favorite(Vec<MediaId>, bool),
    AddTag(Vec<MediaId>, String),
    RemoveTag(Vec<MediaId>, String),
    Caption(MediaId, String),
    CreateAlbum(String, Vec<MediaId>),
    RenameAlbum(i64, String),
    DeleteAlbum(i64),
    AddToAlbum(i64, Vec<MediaId>),
    RemoveFromAlbum(i64, Vec<MediaId>),
    /// Bearbeitung (JSON, `None` = keine); landet auch in der XMP-Datei (`mediasorter:Edits`).
    Edit(MediaId, Option<String>),
}

/// Schreib-Thread mit eigener Katalog-Verbindung, damit die laufende
/// Indizierung Bewertungen nicht aufhält und die UI nie blockiert.
pub struct Writer {
    sender: RefCell<Option<mpsc::Sender<(Write, bool)>>>,
    thread: RefCell<Option<JoinHandle<()>>>,
}

impl Writer {
    pub fn start() -> Self {
        let (sender, receiver) = mpsc::channel::<(Write, bool)>();
        let spawned = std::thread::Builder::new().name("schreiben".into()).spawn(move || {
            let catalog = match tasks::open_catalog() {
                Ok(catalog) => catalog,
                Err(error) => {
                    let message = format!("Änderungen können nicht gespeichert werden: {error:#}");
                    ui(move |c| c.set_error(&message));
                    return;
                }
            };
            while let Ok((write, xmp)) = receiver.recv() {
                if let Err(error) = apply(&catalog, write, xmp) {
                    let message = format!("{error:#}");
                    ui(move |c| c.set_error(&message));
                }
            }
        });
        let thread = spawned.ok();
        Self { sender: RefCell::new(thread.is_some().then_some(sender)), thread: RefCell::new(thread) }
    }

    fn send(&self, write: Write, xmp: bool) {
        if let Some(sender) = &*self.sender.borrow() {
            let _ = sender.send((write, xmp));
        }
    }

    /// Beim Beenden: wartet, bis alles geschrieben ist (Bewertungen oder Tags für viele Fotos dauern etwas).
    pub fn finish(&self) {
        self.sender.take();
        if let Some(thread) = self.thread.take() {
            let _ = thread.join();
        }
    }
}

fn ui(f: impl FnOnce(&Controller) + Send + 'static) {
    let _ = slint::invoke_from_event_loop(move || with_controller(|c| f(c)));
}

fn apply(catalog: &Catalog, write: Write, xmp: bool) -> Result<()> {
    let (meta, reload): (Vec<MediaId>, Vec<MediaId>) = match write {
        Write::Rating(ids, rating) => {
            catalog.set_rating(&ids, rating).context("Bewertung nicht gespeichert")?;
            (ids, Vec::new())
        }
        Write::Favorite(ids, favorite) => {
            catalog.set_favorite(&ids, favorite).context("Favorit nicht gespeichert")?;
            (ids, Vec::new())
        }
        Write::AddTag(ids, tag) => {
            catalog.add_tag(&ids, &tag).context("Tag nicht gespeichert")?;
            (ids, Vec::new())
        }
        Write::RemoveTag(ids, tag) => {
            catalog.remove_tag(&ids, &tag).context("Tag nicht entfernt")?;
            (ids, Vec::new())
        }
        Write::Edit(id, json) => {
            catalog.set_edit(id, json.as_deref()).context("Bearbeitung nicht gespeichert")?;
            (vec![id], Vec::new())
        }
        Write::Caption(id, caption) => {
            catalog.set_caption(id, &caption).context("Beschriftung nicht gespeichert")?;
            (vec![id], Vec::new())
        }
        Write::CreateAlbum(name, ids) => {
            let album = catalog.create_album(&name).context("Album konnte nicht angelegt werden")?;
            if !ids.is_empty() {
                catalog.add_to_album(album, &ids)?;
            }
            (Vec::new(), ids)
        }
        Write::RenameAlbum(id, name) => {
            catalog.rename_album(id, &name).context("Album konnte nicht umbenannt werden")?;
            (Vec::new(), Vec::new())
        }
        Write::DeleteAlbum(id) => {
            let ids = catalog.album_media(id)?;
            catalog.delete_album(id).context("Album konnte nicht gelöscht werden")?;
            (Vec::new(), ids)
        }
        Write::AddToAlbum(id, ids) => {
            catalog.add_to_album(id, &ids).context("Zum Album hinzufügen fehlgeschlagen")?;
            (Vec::new(), ids)
        }
        Write::RemoveFromAlbum(id, ids) => {
            catalog.remove_from_album(id, &ids).context("Aus dem Album entfernen fehlgeschlagen")?;
            (Vec::new(), ids)
        }
    };

    if meta.is_empty() {
        // Album-Änderung: Albenliste und Album-Zugehörigkeit der Medien nachladen.
        let albums = catalog.albums()?;
        let items = catalog.load_many(&reload)?;
        ui(move |c| {
            c.set_albums(albums);
            c.apply_changes(items, Vec::new());
        });
    } else if xmp {
        write_sidecars(catalog, &meta)?;
    }
    Ok(())
}

/// Schreibt Bewertung, Favorit, Tags, Beschriftung und Bearbeitung in `<bild>.xmp`.
fn write_sidecars(catalog: &Catalog, ids: &[MediaId]) -> Result<()> {
    let mut failed = Vec::new();
    for item in catalog.load_many(ids)? {
        // Personen pflegt die App noch nicht – vorhandene Namen bleiben erhalten.
        let persons = xmp::read(&item.path).ok().flatten().map(|data| data.persons).unwrap_or_default();
        let data = XmpData {
            rating: Some(item.rating),
            tags: item.tags.clone(),
            caption: Some(item.caption.clone()),
            favorite: Some(item.favorite),
            persons,
            edits: Some(item.edit_json.clone().unwrap_or_default()),
        };
        match xmp::write(&item.path, &data) {
            Ok(()) => catalog.set_xmp_mtime(item.id, xmp::sidecar_mtime(&item.path))?,
            Err(error) => failed.push(format!("{}: {error:#}", item.path.display())),
        }
    }
    match failed.as_slice() {
        [] => Ok(()),
        [one] => anyhow::bail!("XMP nicht geschrieben – {one}"),
        many => anyhow::bail!("{} XMP-Dateien konnten nicht geschrieben werden (z. B. {}).", many.len(), many[0]),
    }
}

impl Controller {
    // ------------------------------------------------------------------
    // Auswahl
    // ------------------------------------------------------------------

    pub(super) fn select_click(&self, index: i32, ctrl: bool, shift: bool) {
        {
            let mut state = self.state.borrow_mut();
            let state = &mut *state;
            let Ok(position) = usize::try_from(index) else { return };
            state.selection.click(&state.view_ids, position, ctrl, shift);
        }
        self.selection_changed();
    }

    #[allow(clippy::too_many_arguments)]
    /// Aufziehen: `rect` in Inhaltskoordinaten des Rasters (ohne seinen linken Rand).
    pub(super) fn select_band(&self, rect: [f32; 4], additive: bool, done: bool) {
        let changed = {
            let mut state = self.state.borrow_mut();
            let state = &mut *state;
            let [x1, y1, x2, y2] = rect;
            let hits = state.layout.hits(x1.min(x2), y1.min(y2), x1.max(x2), y1.max(y2));
            let changed = state.selection.band(hits.into_iter().filter_map(|p| state.view_ids.get(p).copied()), additive);
            if done {
                state.selection.band_end();
            }
            changed
        };
        // Pro Mausbewegung nur neu zeichnen, wenn sich Treffer ändern; Ablage erst beim Loslassen.
        if changed {
            self.refresh_tiles();
        }
        if done {
            self.update_tray();
        }
    }

    pub(super) fn select_all(&self) {
        {
            let mut state = self.state.borrow_mut();
            let state = &mut *state;
            state.selection.select_all(&state.view_ids);
        }
        self.selection_changed();
    }

    pub(super) fn clear_selection(&self) {
        self.state.borrow_mut().selection.clear();
        self.selection_changed();
    }

    /// Rechtsklick auf eine Kachel: sie wird (falls nötig) die Auswahl.
    pub(super) fn select_context(&self, index: i32) {
        {
            let mut state = self.state.borrow_mut();
            let Some(&id) = usize::try_from(index).ok().and_then(|p| state.view_ids.get(p)) else { return };
            state.selection.focus(id);
        }
        self.selection_changed();
    }

    /// Enter: Anker bzw. erstes ausgewähltes Medium der Ansicht öffnen.
    pub(super) fn open_selection(&self) {
        let position = {
            let state = self.state.borrow();
            let anchor = state.selection.anchor().filter(|&id| state.selection.contains(id));
            anchor
                .and_then(|id| state.view_ids.iter().position(|&v| v == id))
                .or_else(|| state.view_ids.iter().position(|&id| state.selection.contains(id)))
        };
        if let Some(position) = position {
            self.activate(position as i32);
        }
    }

    pub(super) fn selection_changed(&self) {
        self.refresh_tiles();
        self.update_tray();
    }

    /// Ablage: Anzahl, Mini-Vorschaubilder, gemeinsamer Favorit/Bewertung.
    pub(super) fn update_tray(&self) {
        let (count, all_favorite, rating) = {
            let state = self.state.borrow();
            let ordered = state.selection.ordered(&state.view_ids);
            let mut all_favorite = !ordered.is_empty();
            let mut rating: Option<u8> = None;
            let mut mixed = false;
            for &id in &ordered {
                let Some(item) = state.model.index_of(id).and_then(|i| state.model.item(i)) else { continue };
                all_favorite &= item.media.favorite;
                match rating {
                    None => rating = Some(item.media.rating),
                    Some(r) if r != item.media.rating => mixed = true,
                    _ => {}
                }
            }
            let rating = if mixed { -1 } else { rating.map_or(0, i32::from) };
            (ordered.len(), all_favorite, rating)
        };
        let Some(window) = self.window() else { return };
        let ui = window.global::<UiSelection>();
        ui.set_count(count as i32);
        ui.set_all_favorite(all_favorite);
        ui.set_rating(rating);
    }

    // ------------------------------------------------------------------
    // Bewertung, Favorit, Tags, Beschriftung
    // ------------------------------------------------------------------

    /// Ziel einer Aktion: das Bild der Großansicht, sonst die Auswahl.
    pub(super) fn targets(&self) -> Vec<MediaId> {
        // Negative IDs = nur auf dem NAS: lokal weder bearbeit- noch verschiebbar.
        self.all_targets().into_iter().filter(|&id| id >= 0).collect()
    }

    /// Wie `targets`, aber inklusive NAS-only-Medien (negative IDs). Ein offener Dialog gilt für die Medien, die er
    /// beim Öffnen genannt hat, auch wenn dahinter inzwischen ein anderes Foto steht. Verschwundene fallen weg.
    pub(super) fn all_targets(&self) -> Vec<MediaId> {
        let dialog = self.window().map_or(0, |window| window.global::<Organize>().get_dialog());
        let state = self.state.borrow();
        let ids = match (&state.dialog_targets, state.viewer) {
            (Some((of, ids)), _) if *of == dialog => ids.clone(),
            (_, Some(id)) => vec![id],
            _ => state.selection.ordered(&state.view_ids),
        };
        ids.into_iter().filter(|&id| state.model.index_of(id).is_some()).collect()
    }

    fn xmp_write(&self) -> bool {
        self.window().is_none_or(|window| window.global::<Organize>().get_xmp_write())
    }

    /// Ändert das Modell sofort und schreibt im Hintergrund.
    pub(super) fn edit(&self, ids: &[MediaId], write: Write, f: impl FnMut(&mut MediaItem)) {
        if ids.is_empty() {
            return;
        }
        self.state.borrow_mut().model.edit(ids, f);
        self.writer.send(write, self.xmp_write());
        self.model_changed();
        self.update_tray();
    }

    pub(super) fn rate(&self, rating: i32) {
        let rating = rating.clamp(0, 5) as u8;
        let ids = self.targets();
        self.edit(&ids, Write::Rating(ids.clone(), rating), |media| media.rating = rating);
    }

    /// Picasa-Verhalten: Ist eines noch kein Favorit, werden alle Favoriten, sonst keines.
    /// Lokal in Katalog/XMP; ist das NAS angemeldet, zusätzlich dort (`/media/flags`).
    pub(super) fn toggle_favorite(&self) {
        let all = self.all_targets();
        let (favorite, nas_ids) = {
            let state = self.state.borrow();
            let favorite = !all
                .iter()
                .all(|&id| state.model.index_of(id).and_then(|i| state.model.item(i)).is_some_and(|item| item.media.favorite));
            let nas_ids = if super::nas::client().is_some() { state.model.nas_ids(&all) } else { Vec::new() };
            (favorite, nas_ids)
        };
        let ids: Vec<MediaId> = all.into_iter().filter(|&id| id >= 0).collect();
        self.edit(&ids, Write::Favorite(ids.clone(), favorite), |media| media.favorite = favorite);
        if !nas_ids.is_empty() {
            self.nas_set_favorite(nas_ids, favorite);
        }
    }

    pub(super) fn add_tag(&self, tag: &str) {
        let tag = tag.trim().to_owned();
        if tag.is_empty() {
            return;
        }
        let ids = self.targets();
        let lower = tag.to_lowercase();
        self.edit(&ids, Write::AddTag(ids.clone(), tag.clone()), |media| {
            if !media.tags.iter().any(|t| t.to_lowercase() == lower) {
                media.tags.push(tag.clone());
                media.tags.sort_by_key(|t| t.to_lowercase());
            }
        });
        self.update_tag_dialog("");
    }

    pub(super) fn remove_tag(&self, tag: &str) {
        let ids = self.targets();
        let lower = tag.to_lowercase();
        self.edit(&ids, Write::RemoveTag(ids.clone(), tag.to_owned()), |media| {
            media.tags.retain(|t| t.to_lowercase() != lower)
        });
        self.update_tag_dialog("");
    }

    /// Beim Tippen: nur merken, für welches Foto – gespeichert wird beim Verlassen (`save_caption`).
    pub(super) fn caption_edited(&self, text: &str) {
        let mut state = self.state.borrow_mut();
        state.caption = state.viewer.map(|id| (id, text.trim().to_owned()));
    }

    pub(super) fn save_caption(&self) {
        let Some((id, caption)) = self.state.borrow_mut().caption.take() else { return };
        let unchanged = {
            let state = self.state.borrow();
            state.model.index_of(id).and_then(|i| state.model.item(i)).is_none_or(|item| item.media.caption == caption)
        };
        if !unchanged {
            self.edit(&[id], Write::Caption(id, caption.clone()), |media| media.caption = caption.clone());
        }
    }

    /// Öffnet den Tag-Dialog für die aktuellen Ziele.
    pub(super) fn open_tags(&self) {
        if self.targets().is_empty() {
            return;
        }
        self.update_tag_dialog("");
        self.open_dialog(1);
    }

    /// Chips (Tags der Ziele) und Vorschläge zur Eingabe `query`.
    pub(super) fn update_tag_dialog(&self, query: &str) {
        let ids = self.targets();
        let (tags, suggestions) = {
            let state = self.state.borrow();
            let mut tags: Vec<String> = Vec::new();
            let mut seen = HashSet::new();
            for &id in &ids {
                let Some(item) = state.model.index_of(id).and_then(|i| state.model.item(i)) else { continue };
                for tag in &item.media.tags {
                    if seen.insert(tag.to_lowercase()) {
                        tags.push(tag.clone());
                    }
                }
            }
            tags.sort_by_key(|tag| tag.to_lowercase());
            let query = query.trim().to_lowercase();
            let suggestions: Vec<String> = state
                .model
                .all_tags()
                .into_iter()
                .filter(|tag| !seen.contains(&tag.to_lowercase()))
                .filter(|tag| query.is_empty() || tag.to_lowercase().contains(&query))
                .take(8)
                .collect();
            (tags, suggestions)
        };
        let Some(window) = self.window() else { return };
        let ui = window.global::<Organize>();
        ui.set_dialog_subject(subject(&ids, self).into());
        ui.set_tags(strings(tags));
        ui.set_suggestions(strings(suggestions));
    }

    pub(super) fn set_xmp_write(&self, on: bool) {
        if let Some(catalog) = &self.catalog {
            if let Err(error) = catalog.set_setting(XMP_SETTING, if on { "1" } else { "0" }) {
                eprintln!("Einstellung {XMP_SETTING} nicht gespeichert: {error:#}");
            }
        }
    }

    // ------------------------------------------------------------------
    // Alben
    // ------------------------------------------------------------------

    pub(super) fn set_albums(&self, albums: Vec<AlbumInfo>) {
        let items: Vec<AlbumItem> = albums
            .iter()
            .map(|album| AlbumItem { id: album.id as i32, name: album.name.as_str().into(), count: album.count as i32 })
            .collect();
        let gone = {
            let mut state = self.state.borrow_mut();
            state.albums = albums;
            matches!(state.source, super::model::Source::Album(id) if !state.albums.iter().any(|a| a.id == id))
        };
        if let Some(window) = self.window() {
            let ui = window.global::<Organize>();
            if ui.get_albums().iter().ne(items.iter().cloned()) {
                ui.set_albums(ModelRc::new(VecModel::from(items)));
            }
            if gone {
                // Angezeigtes Album wurde gelöscht → zurück zu „Alle Medien“.
                let nav = window.global::<Nav>();
                nav.set_source(0);
                nav.invoke_select(0, -1);
            }
        }
        self.update_title();
    }

    pub(super) fn open_albums(&self) {
        if self.targets().is_empty() {
            return;
        }
        let ids = self.targets();
        if let Some(window) = self.window() {
            let ui = window.global::<Organize>();
            ui.set_dialog_subject(subject(&ids, self).into());
            ui.set_name_text(SharedString::new());
        }
        self.open_dialog(2);
    }

    pub(super) fn add_to_album(&self, album: i64) {
        let ids = self.targets();
        if !ids.is_empty() {
            self.writer.send(Write::AddToAlbum(album, ids), false);
        }
    }

    pub(super) fn create_album(&self, name: &str, with_selection: bool) {
        let name = name.trim();
        if name.is_empty() {
            return;
        }
        let ids = if with_selection { self.targets() } else { Vec::new() };
        self.writer.send(Write::CreateAlbum(name.to_owned(), ids), false);
    }

    pub(super) fn rename_album(&self, id: i64, name: &str) {
        let name = name.trim();
        if !name.is_empty() {
            self.writer.send(Write::RenameAlbum(id, name.to_owned()), false);
        }
    }

    pub(super) fn delete_album(&self, id: i64) {
        self.writer.send(Write::DeleteAlbum(id), false);
    }

    /// Ausgewählte Medien aus dem angezeigten Album entfernen.
    pub(super) fn remove_from_album(&self) {
        let album = match self.state.borrow().source {
            super::model::Source::Album(id) => id,
            _ => return,
        };
        let ids = self.targets();
        if ids.is_empty() {
            return;
        }
        self.state.borrow_mut().selection.clear();
        self.update_tray();
        self.writer.send(Write::RemoveFromAlbum(album, ids), false);
    }

    // ------------------------------------------------------------------
    // Im Dateimanager zeigen
    // ------------------------------------------------------------------

    pub(super) fn show_in_folder(&self) {
        let Some(id) = self.targets().first().copied() else { return };
        let path = {
            let state = self.state.borrow();
            state.model.index_of(id).and_then(|i| state.model.item(i)).map(|item| item.media.path.clone())
        };
        let Some(path) = path else { return };
        if std::env::var_os("MS_HARNESS").is_some() {
            println!("Im Dateimanager zeigen: {}", path.display());
            return;
        }
        #[cfg(target_os = "windows")]
        let spawned = {
            let mut arg = std::ffi::OsString::from("/select,");
            arg.push(&path);
            std::process::Command::new("explorer").arg(arg).spawn()
        };
        #[cfg(target_os = "windows")]
        if let Err(error) = spawned {
            self.set_error(&format!("Dateimanager konnte nicht geöffnet werden: {error}"));
        }
        // Eigener Thread: Startet der Dateimanager erst, dauert die Antwort.
        #[cfg(not(target_os = "windows"))]
        std::thread::spawn(move || {
            if let Err(error) = media_sorter_lib::show_in_file_manager(&path) {
                let text = format!("Dateimanager konnte nicht geöffnet werden: {error}");
                let _ = slint::invoke_from_event_loop(move || super::with_controller(|c| c.set_error(&text)));
            }
        });
    }
}

/// „3 Elemente“ bzw. der Dateiname bei einem Medium.
pub(super) fn subject(ids: &[MediaId], controller: &Controller) -> String {
    match ids {
        [id] => {
            let state = controller.state.borrow();
            state.model.index_of(*id).and_then(|i| state.model.item(i)).map(|item| item.name.clone()).unwrap_or_default()
        }
        ids => format!("{} Elemente", ids.len()),
    }
}

fn strings(values: Vec<String>) -> ModelRc<SharedString> {
    ModelRc::new(VecModel::from(values.into_iter().map(SharedString::from).collect::<Vec<_>>()))
}
