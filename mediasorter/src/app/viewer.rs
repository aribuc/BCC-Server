//! Large view: opening, paging and preview data.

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
            // Skip videos – they do not open in the large view. Ones just deleted too.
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

    /// The photo shown is being deleted: on to the next one right away. It takes some time until the file is gone, and a
    /// quick "Delete" would otherwise hit the same photo once more.
    pub(super) fn leave_photo(&self, gone: &[MediaId]) {
        let next = {
            let state = self.state.borrow();
            let Some(id) = state.viewer.filter(|id| gone.contains(id)) else { return };
            let photo = |id: MediaId| !gone.contains(&id) && state.model.get(id).is_some_and(|item| !item.is_video());
            super::next_to(&state.view_ids, id, photo).and_then(|(id, way)| Some((state.position_of(id)?, id, way)))
        };
        // It was the last one: `view_ready` closes the large view as soon as it is gone.
        let Some((position, id, way)) = next else { return };
        self.state.borrow_mut().viewer = Some(id);
        if let Some(window) = self.window() {
            window.invoke_slide_viewer(way);
        }
        self.show_preview(position);
    }

    /// Strongly enlarged: the preview is no longer enough, load the photo in full resolution.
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
        // Afterwards the grid shows the place where one was last; the selection stays as it was.
        if let Some(position) = position {
            self.reveal(position);
        }
    }

    /// Sets the preview data for position `position` and then loads the large
    /// version (plus neighbours).
    pub(super) fn show_preview(&self, position: usize) {
        // Paged on while a caption was being typed: it belongs to the previous photo.
        let other = {
            let state = self.state.borrow();
            state.caption.as_ref().is_some_and(|(id, _)| Some(id) != state.view_ids.get(position))
        };
        if other {
            self.save_caption();
        }
        // Logical pixels: 100 % means one picture pixel per screen pixel.
        let scale = self.window().map_or(1.0, |window| window.window().scale_factor()).max(0.1);
        let (preview, has_previous, has_next) = {
            let mut state = self.state.borrow_mut();
            let Some(&id) = state.view_ids.get(position) else { return };
            // The full resolution needs a lot of memory: only keep it for the photo shown.
            state.full.take_if(|(full, _)| *full != id);

            // Large version of the current picture first, then the neighbours.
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
            // A saved edit (turning, cropping) changes the size shown.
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
                // without names of places the coordinates are in the main line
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
    // Slide show
    // ------------------------------------------------------------------

    /// Starts at the large view, otherwise at the selected or first picture.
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

    /// Next/previous photo, at the end from the start again.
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
        // The interval may have been changed during the slide show.
        self.save_settings();
        if !window.global::<Library>().get_viewer_open() {
            self.viewer_closed();
        }
    }
}
