//! Großansicht: Öffnen, Blättern und Vorschau-Daten.

use media_sorter_lib::{catalog::MediaId, library};
use slint::{ComponentHandle, ModelRc, VecModel};

use super::{
    display_path,
    loader::{Job, JobKind},
    Controller,
};
use crate::{Library, Preview, Show};

impl Controller {
    pub(super) fn activate(&self, index: i32) {
        let Ok(position) = usize::try_from(index) else { return };
        let target = {
            let state = self.state.borrow();
            let item = state.view_ids.get(position).and_then(|&id| state.model.get(id));
            item.map(|item| (item.media.id, item.is_video(), item.media.path.clone()))
        };
        let Some((id, video, path)) = target else { return };

        if video && id < 0 {
            self.nas_open_video(id, path);
            return;
        }
        if video {
            if let Err(error) = media_sorter_lib::open_video(&path) {
                self.set_error(&error);
            }
            return;
        }

        self.state.borrow_mut().viewer = Some(id);
        self.show_preview(position);
        if let Some(window) = self.window() {
            window.global::<Library>().set_viewer_open(true);
        }
    }

    pub(super) fn navigate(&self, delta: i32) {
        let target = {
            let state = self.state.borrow();
            let Some(current) = state.viewer.and_then(|id| state.position_of(id)) else { return };
            // Videos überspringen – die öffnen sich nicht in der Großansicht. Gerade gelöschte auch.
            let photo = |id: MediaId| state.model.get(id).is_some_and(|item| !item.is_video());
            let mut target = current as i64 + delta as i64;
            loop {
                let Some(&id) = usize::try_from(target).ok().and_then(|position| state.view_ids.get(position)) else { break None };
                if photo(id) {
                    break Some((target as usize, id));
                }
                target += delta.signum() as i64;
            }
        };
        if let Some((position, id)) = target {
            self.state.borrow_mut().viewer = Some(id);
            self.show_preview(position);
        }
    }

    /// Das gezeigte Foto wird gerade gelöscht: gleich zum nächsten. Bis die Datei weg ist, vergeht etwas Zeit, und ein
    /// schnelles „Entf“ träfe sonst noch einmal dasselbe Foto.
    pub(super) fn leave_photo(&self, gone: &[MediaId]) {
        let next = {
            let state = self.state.borrow();
            let Some(id) = state.viewer.filter(|id| gone.contains(id)) else { return };
            let photo = |id: MediaId| !gone.contains(&id) && state.model.get(id).is_some_and(|item| !item.is_video());
            super::next_to(&state.view_ids, id, photo).and_then(|(id, way)| Some((state.position_of(id)?, id, way)))
        };
        // Es war das letzte: `view_ready` schließt die Großansicht, sobald es weg ist.
        let Some((position, id, way)) = next else { return };
        self.state.borrow_mut().viewer = Some(id);
        if let Some(window) = self.window() {
            window.invoke_slide_viewer(way);
        }
        self.show_preview(position);
    }

    /// Stark vergrößert: Die Vorschau reicht nicht mehr, das Foto in voller Auflösung laden.
    pub(super) fn load_full(&self) {
        let mut state = self.state.borrow_mut();
        let Some(id) = state.viewer.filter(|&id| id >= 0) else { return };
        if state.full.as_ref().is_some_and(|(full, _)| *full == id) || state.pending_full == Some(id) {
            return;
        }
        let Some(item) = state.model.index_of(id).and_then(|index| state.model.item(index)) else { return };
        let job = Job { kind: JobKind::Full, id, path: item.media.path.clone(), edits: super::loader::edits_of(item) };
        state.pending_full = Some(id);
        self.loader.push(job, 0);
    }

    pub(super) fn viewer_closed(&self) {
        self.save_caption();
        let position = {
            let mut state = self.state.borrow_mut();
            state.full = None;
            for job in self.loader.clear_previews() {
                match job.kind {
                    JobKind::Full => state.pending_full = None,
                    _ => _ = state.pending_previews.remove(&job.id),
                }
            }
            state.viewer.take().and_then(|id| state.position_of(id))
        };
        // Das Raster zeigt danach die Stelle, an der man zuletzt war; die Auswahl bleibt, wie sie war.
        if let Some(position) = position {
            self.reveal(position);
        }
    }

    /// Setzt die Vorschau-Daten für Position `position` und lädt die große
    /// Version (plus Nachbarn) nach.
    pub(super) fn show_preview(&self, position: usize) {
        // Weitergeblättert, während eine Beschreibung getippt wurde: Sie gehört zum bisherigen Foto.
        let other = {
            let state = self.state.borrow();
            state.caption.as_ref().is_some_and(|(id, _)| Some(id) != state.view_ids.get(position))
        };
        if other {
            self.save_caption();
        }
        // Logische Pixel: 100 % heißt ein Bildpixel pro Bildschirmpixel.
        let scale = self.window().map_or(1.0, |window| window.window().scale_factor()).max(0.1);
        let (preview, has_previous, has_next) = {
            let mut state = self.state.borrow_mut();
            let Some(&id) = state.view_ids.get(position) else { return };
            // Die volle Auflösung braucht viel Speicher: nur für das angezeigte Foto behalten.
            state.full.take_if(|(full, _)| *full != id);

            // Große Version des aktuellen Bildes zuerst, dann die Nachbarn.
            let neighbours = [Some(position), position.checked_add(1), position.checked_sub(1)];
            for neighbour in neighbours.into_iter().flatten() {
                let Some(item) = state.view_ids.get(neighbour).and_then(|&id| state.model.get(id)) else {
                    continue;
                };
                let id = item.media.id;
                if item.is_video()
                    || state.previews.contains(id)
                    || state.pending_previews.contains(&id)
                    || state.failed.contains(&id)
                {
                    continue;
                }
                let job = Job { kind: JobKind::Preview, id, path: item.media.path.clone(), edits: super::loader::edits_of(item) };
                state.pending_previews.insert(id);
                self.loader.push(job, 0);
            }

            let full = state.full.as_ref().map(|(_, image)| image.clone());
            let sharp = full.or_else(|| state.previews.get(id));
            let thumb = state.thumbs.get(id);
            let failed = state.failed.contains(&id);
            let Some(item) = state.model.get(id) else { return };
            let record = &item.media.record;

            let image = sharp.clone().or(thumb);
            // Gespeicherte Bearbeitung (Drehen, Zuschneiden) ändert die angezeigte Größe.
            let size = match (record.width, record.height) {
                (Some(width), Some(height)) => Some(
                    super::loader::edits_of(item).map_or((width, height), |stack| stack.output_size(width, height)),
                ),
                _ => None,
            };
            let aspect = match size {
                Some((width, height)) if height > 0 => width as f32 / height as f32,
                _ => image
                    .as_ref()
                    .map(|image| image.size())
                    .filter(|size| size.height > 0)
                    .map(|size| size.width as f32 / size.height as f32)
                    .unwrap_or(1.5),
            };
            let coordinates = library::location(record).unwrap_or_default();
            let place = [&item.media.place, &item.media.country]
                .into_iter()
                .flatten()
                .filter(|part| !part.is_empty())
                .map(String::as_str)
                .collect::<Vec<_>>()
                .join(", ");

            let preview = Preview {
                index: position as i32,
                name: item.name.as_str().into(),
                folder: item.media.path.parent().map(display_path).unwrap_or_default().into(),
                loaded: image.is_some(),
                sharp: sharp.is_some(),
                failed: failed && image.is_none(),
                image_width: image.as_ref().map_or(0.0, |image| image.size().width as f32 / scale),
                image: image.unwrap_or_default(),
                aspect,
                natural_width: size.map_or(0.0, |(width, _)| width as f32 / scale),
                date: library::display_date(record).into(),
                day: library::display_day(record).into(),
                time: library::display_time(record).into(),
                // ohne Ortsnamen stehen die Koordinaten in der Hauptzeile
                place: if place.is_empty() { coordinates.as_str().into() } else { place.as_str().into() },
                coordinates: if place.is_empty() { "".into() } else { coordinates.as_str().into() },
                camera: library::camera_name(record).unwrap_or_default().into(),
                exposure: library::exposure(record).into(),
                file_info: library::file_info(size, record.size_bytes).into(),
                rating: item.media.rating as i32,
                favorite: item.media.favorite,
                caption: item.media.caption.as_str().into(),
                tags: ModelRc::new(VecModel::from(
                    item.media.tags.iter().map(|tag| tag.as_str().into()).collect::<Vec<slint::SharedString>>(),
                )),
            };
            let photo_at = |p: usize| state.model.get(state.view_ids[p]).is_some_and(|item| !item.is_video());
            let has_previous = (0..position).rev().any(photo_at);
            let has_next = (position + 1..state.view_ids.len()).any(photo_at);
            (preview, has_previous, has_next)
        };

        if let Some(window) = self.window() {
            let library = window.global::<Library>();
            library.set_preview(preview);
            library.set_has_previous(has_previous);
            library.set_has_next(has_next);
        }
    }

    // ------------------------------------------------------------------
    // Diashow
    // ------------------------------------------------------------------

    /// Startet bei der Großansicht, sonst beim ausgewählten bzw. ersten Bild.
    pub(super) fn slideshow_start(&self) {
        let Some(window) = self.window() else { return };
        let viewer_open = window.global::<Library>().get_viewer_open();
        let start = {
            let state = self.state.borrow();
            let has_photo = state.view_ids.iter().any(|&id| state.model.get(id).is_some_and(|item| !item.is_video()));
            let position = state
                .viewer
                .filter(|_| viewer_open)
                .or_else(|| state.selection.anchor())
                .and_then(|id| state.position_of(id))
                .unwrap_or(0);
            let item = state.view_ids.get(position).and_then(|&id| state.model.get(id));
            item.filter(|_| has_photo).map(|item| (position, item.media.id, item.is_video()))
        };
        let Some((position, id, video)) = start else { return };
        self.state.borrow_mut().viewer = Some(id);
        if video {
            self.slideshow_step(1);
        } else {
            self.show_preview(position);
        }
        let show = window.global::<Show>();
        show.set_paused(false);
        show.set_open(true);
        window.window().set_fullscreen(true);
    }

    /// Nächstes/vorheriges Foto, am Ende wieder von vorn.
    pub(super) fn slideshow_step(&self, delta: i32) {
        let target = {
            let state = self.state.borrow();
            let count = state.view_ids.len() as i64;
            let current = state.viewer.and_then(|id| state.position_of(id)).unwrap_or(0) as i64;
            let direction = if delta < 0 { -1 } else { 1 };
            (1..=count)
                .map(|step| (current + direction * step).rem_euclid(count) as usize)
                .find_map(|position| {
                    let item = state.model.get(state.view_ids[position])?;
                    (!item.is_video()).then_some((position, item.media.id))
                })
        };
        if let Some((position, id)) = target {
            self.state.borrow_mut().viewer = Some(id);
            self.show_preview(position);
        }
    }

    pub(super) fn slideshow_stop(&self) {
        let Some(window) = self.window() else { return };
        window.global::<Show>().set_open(false);
        window.window().set_fullscreen(false);
        // Intervall kann in der Diashow geändert worden sein.
        self.save_settings();
        if !window.global::<Library>().get_viewer_open() {
            self.viewer_closed();
        }
    }
}
