//! Bearbeiten in der Großansicht: Live-Vorschau im Worker-Thread, Verlauf
//! (Rückgängig/Wiederholen) und nicht-destruktives Speichern im Katalog.

use std::{
    path::PathBuf,
    sync::{Arc, Condvar, Mutex},
};

use image::DynamicImage;
use media_sorter_lib::{
    catalog::MediaId,
    edits::{self, CropRect, EditStack, Filter},
    export, thumbnails,
};
use slint::{ComponentHandle, ModelRc, VecModel};

use super::{
    crop,
    loader::{self, Buffer},
    organize::Write,
    with_controller, Controller,
};
use crate::{Editor, Library, Look};

/// Lange Kante der Bearbeitungs-Vorschau.
const EDIT_EDGE: u32 = 1600;
/// Lange Kante der kleinen Filter-Bilder.
const LOOK_EDGE: u32 = 240;

/// Reiter der Seite.
const TAB_LOOKS: i32 = 0;

/// Offene Bearbeitung eines Bildes.
pub(super) struct Session {
    id: MediaId,
    path: PathBuf,
    history: Vec<EditStack>,
    index: usize,
    generation: u64,
    /// Für diesen Stand sind die Filter-Bilder gerechnet.
    looks: Option<EditStack>,
}

#[derive(Default)]
struct Pending {
    open: Option<PathBuf>,
    /// Nur der neueste Auftrag zählt (Regler ziehen erzeugt viele).
    render: Option<(u64, EditStack)>,
    looks: Option<EditStack>,
}

/// Worker, der die Vorschau-Basis hält und Bearbeitungen darauf anwendet.
pub(super) struct Renderer {
    shared: Arc<(Mutex<Pending>, Condvar)>,
}

impl Renderer {
    pub fn start() -> Self {
        let shared = Arc::new((Mutex::new(Pending::default()), Condvar::new()));
        let worker = shared.clone();
        let spawned = std::thread::Builder::new().name("bearbeiten".into()).spawn(move || render_loop(worker));
        if let Err(error) = spawned {
            eprintln!("Bearbeitungs-Thread konnte nicht gestartet werden: {error}");
        }
        Self { shared }
    }

    fn send(&self, f: impl FnOnce(&mut Pending)) {
        let (lock, condvar) = &*self.shared;
        f(&mut lock.lock().unwrap_or_else(|poison| poison.into_inner()));
        condvar.notify_one();
    }
}

fn render_loop(shared: Arc<(Mutex<Pending>, Condvar)>) {
    let (lock, condvar) = &*shared;
    // Foto in Bearbeitungsgröße und klein für die Filter-Bilder
    let mut base: Option<(DynamicImage, DynamicImage)> = None;
    loop {
        let (open, render, looks) = {
            let mut pending = lock.lock().unwrap_or_else(|poison| poison.into_inner());
            while pending.open.is_none() && pending.render.is_none() && pending.looks.is_none() {
                pending = condvar.wait(pending).unwrap_or_else(|poison| poison.into_inner());
            }
            // Die Vorschau zuerst; für die Filter-Bilder kommt die Schleife noch einmal vorbei.
            let first = pending.open.is_some() || pending.render.is_some();
            (pending.open.take(), pending.render.take(), if first { None } else { pending.looks.take() })
        };
        if let Some(path) = open {
            base = thumbnails::preview(&path, EDIT_EDGE).ok().and_then(loader::to_image).map(|image| {
                let small = image.thumbnail(LOOK_EDGE, LOOK_EDGE);
                (image, small)
            });
            let original = base.as_ref().map(|(image, _)| Buffer::from_image(image.clone()));
            let sent = slint::invoke_from_event_loop(move || {
                with_controller(|c| match original {
                    Some(buffer) => c.edit_opened(&path, buffer),
                    None => c.set_error(&format!("Bild kann nicht bearbeitet werden: {}", path.display())),
                })
            });
            if sent.is_err() {
                return;
            }
        }
        let Some((image, small)) = &base else { continue };
        if let Some((generation, stack)) = render {
            let buffer = Buffer::from_image(edits::apply(image.clone(), &stack));
            if slint::invoke_from_event_loop(move || with_controller(|c| c.edit_rendered(generation, buffer))).is_err() {
                return;
            }
        }
        if let Some(stack) = looks {
            // Drehung und Zuschnitt nur einmal rechnen
            let framed = edits::apply(small.clone(), &stack.geometry());
            let buffers: Vec<Buffer> = Filter::ALL
                .iter()
                .map(|&filter| Buffer::from_image(edits::apply(framed.clone(), &look(&stack, filter))))
                .collect();
            if slint::invoke_from_event_loop(move || with_controller(|c| c.edit_looks(stack, buffers))).is_err() {
                return;
            }
        }
    }
}

/// Wie das Foto mit diesem Filter aussähe – für das kleine Bild, also ohne Zuschnitt, Details und Vignette.
fn look(stack: &EditStack, filter: Filter) -> EditStack {
    EditStack {
        rotate: 0,
        flip_h: false,
        crop: None,
        straighten: 0.0,
        filter,
        filter_amount: 1.0,
        clarity: 0.0,
        sharpen: 0.0,
        denoise: 0.0,
        vignette: 0.0,
        ..stack.clone()
    }
}

/// Der Teil, von dem die Filter-Bilder abhängen.
fn look_key(stack: &EditStack) -> EditStack {
    EditStack {
        rotate: stack.rotate,
        flip_h: stack.flip_h,
        crop: stack.crop,
        straighten: stack.straighten,
        ..look(stack, Filter::None)
    }
}

/// Werte der Oberfläche → EditStack. `base` ist der letzte Stand: Fotos aus älteren Versionen behalten ihre Kurven.
fn read_ui(ui: &Editor, base: &EditStack) -> EditStack {
    let crop = CropRect { x: ui.get_crop_x(), y: ui.get_crop_y(), width: ui.get_crop_w(), height: ui.get_crop_h() };
    let old_auto = base.auto || base.auto_contrast || base.auto_color;
    let (auto, auto_contrast, auto_color) = if ui.get_auto() == old_auto {
        (base.auto, base.auto_contrast, base.auto_color)
    } else {
        (ui.get_auto(), false, false)
    };
    let mut stack = EditStack {
        version: base.version,
        rotate: ui.get_rotate(),
        flip_h: ui.get_flip(),
        crop: (!crop.is_full()).then_some(crop),
        straighten: ui.get_straighten(),
        auto,
        auto_contrast,
        auto_color,
        exposure: ui.get_exposure(),
        contrast: ui.get_contrast(),
        highlights: ui.get_highlights(),
        shadows: ui.get_shadows(),
        white: ui.get_white(),
        black: ui.get_black(),
        saturation: ui.get_saturation(),
        warmth: ui.get_warmth(),
        tint: ui.get_tint(),
        clarity: ui.get_clarity(),
        sharpen: ui.get_sharpen(),
        denoise: ui.get_denoise(),
        filter: Filter::ALL[usize::try_from(ui.get_filter()).unwrap_or(0).min(Filter::ALL.len() - 1)],
        filter_amount: ui.get_filter_amount(),
        vignette: ui.get_vignette(),
    };
    if !stack.has_tone() {
        stack.version = edits::VERSION;
    }
    stack
}

fn write_ui(ui: &Editor, stack: &EditStack) {
    let crop = stack.crop.unwrap_or_default();
    ui.set_rotate(stack.rotate);
    ui.set_flip(stack.flip_h);
    ui.set_crop_x(crop.x);
    ui.set_crop_y(crop.y);
    ui.set_crop_w(crop.width);
    ui.set_crop_h(crop.height);
    ui.set_straighten(stack.straighten);
    ui.set_auto(stack.auto || stack.auto_contrast || stack.auto_color);
    ui.set_exposure(stack.exposure);
    ui.set_contrast(stack.contrast);
    ui.set_highlights(stack.highlights);
    ui.set_shadows(stack.shadows);
    ui.set_white(stack.white);
    ui.set_black(stack.black);
    ui.set_saturation(stack.saturation);
    ui.set_warmth(stack.warmth);
    ui.set_tint(stack.tint);
    ui.set_clarity(stack.clarity);
    ui.set_sharpen(stack.sharpen);
    ui.set_denoise(stack.denoise);
    ui.set_filter(Filter::ALL.iter().position(|&filter| filter == stack.filter).unwrap_or(0) as i32);
    ui.set_filter_amount(stack.filter_amount);
    ui.set_vignette(stack.vignette);
}

/// Beim Zuschneiden wird das ganze Bild gezeigt, der Rahmen liegt darüber.
fn display_stack(mut stack: EditStack, cropping: bool) -> EditStack {
    if cropping {
        stack.crop = None;
    }
    stack
}

fn aspect_of(image: &slint::Image) -> f32 {
    let size = image.size();
    size.width.max(1) as f32 / size.height.max(1) as f32
}

impl Controller {
    pub(super) fn edit_start(&self) {
        let Some(window) = self.window() else { return };
        let (id, path, stack) = {
            let state = self.state.borrow();
            let Some(item) = state.viewer.and_then(|id| state.model.index_of(id)).and_then(|i| state.model.item(i)) else {
                return;
            };
            if item.is_video() {
                return;
            }
            (item.media.id, item.media.path.clone(), loader::edits_of(item).unwrap_or_default())
        };
        let ui = window.global::<Editor>();
        write_ui(&ui, &stack);
        ui.set_tab(TAB_LOOKS);
        ui.set_ratio(0.0);
        ui.set_asking(false);
        ui.set_before(false);
        ui.set_ready(false);
        ui.set_busy(true);
        // Bis die kleinen Bilder fertig sind, stehen dort nur die Namen.
        let looks = Filter::ALL.iter().map(|filter| Look { label: filter.label().into(), image: Default::default() });
        ui.set_looks(ModelRc::new(VecModel::from_iter(looks)));
        self.renderer.send(|pending| *pending = Pending { open: Some(path.clone()), ..Pending::default() });
        self.state.borrow_mut().edit =
            Some(Session { id, path, history: vec![stack], index: 0, generation: 0, looks: None });
        self.update_history(&ui);
        ui.set_open(true);
        self.edit_changed();
        self.request_looks();
    }

    /// Das unbearbeitete Foto ist da (für den Vergleich).
    fn edit_opened(&self, path: &std::path::Path, buffer: Buffer) {
        if self.state.borrow().edit.as_ref().is_none_or(|session| session.path != path) {
            return;
        }
        let Some(window) = self.window() else { return };
        let ui = window.global::<Editor>();
        let image = buffer.into_image();
        ui.set_original_aspect(aspect_of(&image));
        ui.set_original(image);
    }

    /// Stand der Oberfläche; Grundlage ist der letzte Schritt im Verlauf.
    fn edit_stack(&self, ui: &Editor) -> Option<EditStack> {
        let state = self.state.borrow();
        let session = state.edit.as_ref()?;
        Some(read_ui(ui, &session.history[session.index]))
    }

    /// Kleine Bilder zu den Filtern rechnen lassen, wenn sie zu sehen sind und nicht mehr stimmen.
    pub(super) fn request_looks(&self) {
        let Some(window) = self.window() else { return };
        let ui = window.global::<Editor>();
        if ui.get_tab() != TAB_LOOKS {
            return;
        }
        let Some(stack) = self.edit_stack(&ui) else { return };
        let key = look_key(&stack);
        let mut state = self.state.borrow_mut();
        let Some(session) = state.edit.as_mut() else { return };
        if session.looks.as_ref() != Some(&key) {
            session.looks = Some(key.clone());
            self.renderer.send(|pending| pending.looks = Some(key));
        }
    }

    fn edit_looks(&self, key: EditStack, buffers: Vec<Buffer>) {
        if self.state.borrow().edit.as_ref().and_then(|session| session.looks.as_ref()) != Some(&key) {
            return;
        }
        let Some(window) = self.window() else { return };
        let looks = Filter::ALL
            .iter()
            .zip(buffers)
            .map(|(filter, buffer)| Look { label: filter.label().into(), image: buffer.into_image() });
        window.global::<Editor>().set_looks(ModelRc::new(VecModel::from_iter(looks)));
    }

    /// Anderer Reiter: Beim Zuschneiden ist das ganze Bild zu sehen, sonst nur der Ausschnitt.
    pub(super) fn edit_tab_changed(&self) {
        self.edit_changed();
        self.request_looks();
    }

    /// Größter Ausschnitt im gewählten Format.
    pub(super) fn edit_fit_crop(&self) {
        let Some(window) = self.window() else { return };
        let ui = window.global::<Editor>();
        self.set_crop(&ui, crop::fit(ui.get_ratio(), ui.get_aspect()));
    }

    pub(super) fn edit_drag_crop(&self, corner: (i32, i32), way: (f32, f32)) {
        let Some(window) = self.window() else { return };
        let ui = window.global::<Editor>();
        let now = CropRect { x: ui.get_crop_x(), y: ui.get_crop_y(), width: ui.get_crop_w(), height: ui.get_crop_h() };
        self.set_crop(&ui, crop::drag(now, corner, way, ui.get_ratio(), ui.get_aspect()));
    }

    fn set_crop(&self, ui: &Editor, crop: CropRect) {
        ui.set_crop_x(crop.x);
        ui.set_crop_y(crop.y);
        ui.set_crop_w(crop.width);
        ui.set_crop_h(crop.height);
    }

    /// Drehen oder Spiegeln, so wie es zu sehen ist.
    pub(super) fn edit_transform(&self, change: impl FnOnce(&mut EditStack)) {
        let Some(window) = self.window() else { return };
        let ui = window.global::<Editor>();
        let Some(mut stack) = self.edit_stack(&ui) else { return };
        let before = stack.rotate;
        change(&mut stack);
        write_ui(&ui, &stack);
        if (stack.rotate - before) % 180 != 0 && ui.get_ratio() > 0.0 {
            ui.set_ratio(1.0 / ui.get_ratio());
        }
        self.edit_commit();
        self.edit_changed();
    }

    /// Wert geändert: neue Vorschau rechnen lassen.
    pub(super) fn edit_changed(&self) {
        let Some(window) = self.window() else { return };
        let ui = window.global::<Editor>();
        let Some(stack) = self.edit_stack(&ui) else { return };
        let stack = display_stack(stack, ui.get_cropping());
        let generation = {
            let mut state = self.state.borrow_mut();
            let Some(session) = state.edit.as_mut() else { return };
            session.generation += 1;
            session.generation
        };
        ui.set_busy(true);
        self.renderer.send(|pending| pending.render = Some((generation, stack)));
    }

    pub(super) fn edit_rendered(&self, generation: u64, buffer: Buffer) {
        let current = self.state.borrow().edit.as_ref().is_some_and(|session| session.generation == generation);
        let Some(window) = self.window() else { return };
        if !current {
            return;
        }
        let image = buffer.into_image();
        let ui = window.global::<Editor>();
        ui.set_aspect(aspect_of(&image));
        ui.set_image(image);
        ui.set_ready(true);
        ui.set_busy(false);
    }

    /// Abgeschlossener Schritt (Regler losgelassen, Knopf) → Verlauf.
    pub(super) fn edit_commit(&self) {
        let Some(window) = self.window() else { return };
        let ui = window.global::<Editor>();
        let Some(stack) = self.edit_stack(&ui) else { return };
        {
            let mut state = self.state.borrow_mut();
            let Some(session) = state.edit.as_mut() else { return };
            if session.history[session.index] != stack {
                session.history.truncate(session.index + 1);
                session.history.push(stack);
                session.index += 1;
            }
        }
        self.update_history(&ui);
        self.request_looks();
        // Regler/Knöpfe nehmen den Fokus; Tastenkürzel (Strg+Z, Enter, Esc) gehören der Großansicht.
        window.invoke_refocus_viewer();
    }

    pub(super) fn edit_step(&self, delta: isize) {
        let Some(window) = self.window() else { return };
        let ui = window.global::<Editor>();
        let stack = {
            let mut state = self.state.borrow_mut();
            let Some(session) = state.edit.as_mut() else { return };
            let Some(index) = session.index.checked_add_signed(delta).filter(|&i| i < session.history.len()) else {
                return;
            };
            session.index = index;
            session.history[index].clone()
        };
        write_ui(&ui, &stack);
        // Der Ausschnitt aus dem Verlauf kann ein anderes Format haben.
        ui.set_ratio(0.0);
        self.update_history(&ui);
        self.edit_changed();
        self.request_looks();
    }

    pub(super) fn edit_reset(&self) {
        let Some(window) = self.window() else { return };
        let ui = window.global::<Editor>();
        write_ui(&ui, &EditStack::default());
        ui.set_ratio(0.0);
        self.edit_commit();
        self.edit_changed();
    }

    fn update_history(&self, ui: &Editor) {
        let state = self.state.borrow();
        let Some(session) = state.edit.as_ref() else { return };
        ui.set_can_undo(session.index > 0);
        ui.set_can_redo(session.index + 1 < session.history.len());
        let stack = &session.history[session.index];
        // Zurück auf dem gespeicherten Stand gibt es nichts zu speichern.
        ui.set_dirty(*stack != session.history[0]);
        ui.set_touched(!stack.is_identity());
        ui.set_asking(false);
    }

    pub(super) fn edit_cancel(&self) {
        self.state.borrow_mut().edit = None;
        if let Some(window) = self.window() {
            let ui = window.global::<Editor>();
            ui.set_open(false);
            ui.set_tab(TAB_LOOKS);
            ui.set_asking(false);
            ui.set_before(false);
            ui.set_busy(false);
            ui.set_copying(false);
            ui.set_image(slint::Image::default());
            ui.set_original(slint::Image::default());
            window.invoke_refocus_viewer();
        }
    }

    pub(super) fn edit_save(&self) {
        let Some(window) = self.window() else { return };
        let Some(stack) = self.edit_stack(&window.global::<Editor>()) else { return };
        let Some(id) = self.state.borrow().edit.as_ref().map(|session| session.id) else { return };
        self.edit_cancel();
        self.store_edits(id, &stack);
    }

    /// „Als Kopie speichern“: neue Datei neben dem Original (im Hintergrund). Der Editor schließt erst, wenn sie da ist:
    /// Geht es nicht (Ordner schreibgeschützt, Platte voll), ist die Bearbeitung nicht verloren.
    pub(super) fn edit_save_copy(&self) {
        let Some(window) = self.window() else { return };
        let ui = window.global::<Editor>();
        let Some(stack) = self.edit_stack(&ui) else { return };
        let Some((id, path)) = self.state.borrow().edit.as_ref().map(|session| (session.id, session.path.clone())) else {
            return;
        };
        if stack.is_identity() {
            self.set_error("Keine Bearbeitung – es gibt nichts als Kopie zu speichern.");
            return;
        }
        ui.set_copying(true);
        std::thread::spawn(move || {
            let result = export::save_edited_copy(&path, &stack);
            let _ = slint::invoke_from_event_loop(move || with_controller(|c| c.copy_saved(id, result)));
        });
    }

    fn copy_saved(&self, id: MediaId, result: anyhow::Result<PathBuf>) {
        let Some(window) = self.window() else { return };
        let ui = window.global::<Editor>();
        // Inzwischen verlassen oder schon beim nächsten Foto? Dann den Editor in Ruhe lassen.
        let waiting = ui.get_copying() && self.state.borrow().edit.as_ref().is_some_and(|session| session.id == id);
        match result {
            Ok(copy) => {
                if waiting {
                    self.edit_cancel();
                }
                let name = copy.file_name().map(|n| n.to_string_lossy().into_owned()).unwrap_or_default();
                window.global::<Library>().set_notice(format!("Kopie gespeichert: {name}").into());
            }
            Err(error) => {
                if waiting {
                    ui.set_copying(false);
                }
                self.set_error(&format!("Kopie konnte nicht gespeichert werden: {error:#}"));
            }
        }
    }

    /// Strg+R in der Großansicht: Drehung sofort speichern.
    pub(super) fn quick_rotate(&self, degrees: i32) {
        let target = {
            let state = self.state.borrow();
            state
                .viewer
                .and_then(|id| state.model.index_of(id))
                .and_then(|i| state.model.item(i))
                .filter(|item| !item.is_video())
                .map(|item| (item.media.id, loader::edits_of(item).unwrap_or_default()))
        };
        let Some((id, mut stack)) = target else { return };
        stack.turn(degrees);
        self.store_edits(id, &stack);
    }

    /// Speichert die Bearbeitung (Modell sofort, Katalog im Schreib-Thread) und lädt Vorschauen neu.
    fn store_edits(&self, id: MediaId, stack: &EditStack) {
        let json = (!stack.is_identity()).then(|| edits::to_json(stack));
        self.state.borrow_mut().forget_images(id);
        self.edit(&[id], Write::Edit(id, json.clone()), |media| media.edit_json = json.clone());
        let position = {
            let state = self.state.borrow();
            state.viewer.filter(|&viewer| viewer == id).and_then(|_| state.position_of(id))
        };
        if let Some(position) = position {
            self.show_preview(position);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn display_stack_hides_crop_only_while_cropping() {
        let stack = EditStack { crop: Some(CropRect { x: 0.1, y: 0.1, width: 0.5, height: 0.5 }), ..EditStack::default() };
        assert!(display_stack(stack.clone(), true).crop.is_none());
        assert_eq!(display_stack(stack.clone(), false), stack);
    }

    #[test]
    fn looks_depend_on_light_and_frame_only() {
        let stack = EditStack {
            rotate: 90,
            exposure: 0.3,
            sharpen: 0.5,
            vignette: 0.4,
            filter: Filter::Sepia,
            filter_amount: 0.2,
            ..EditStack::default()
        };
        let vivid = look(&stack, Filter::Vivid);
        assert_eq!((vivid.filter, vivid.filter_amount, vivid.exposure, vivid.rotate), (Filter::Vivid, 1.0, 0.3, 0));
        // Anderer Filter oder mehr Schärfe: Die kleinen Bilder stimmen weiter.
        let other = EditStack { filter: Filter::Warm, filter_amount: 0.9, sharpen: 0.0, ..stack.clone() };
        assert_eq!(look_key(&stack), look_key(&other));
        assert_ne!(look_key(&stack), look_key(&EditStack { exposure: 0.0, ..stack.clone() }));
        assert_ne!(look_key(&stack), look_key(&EditStack { rotate: 0, ..stack.clone() }));
    }
}
