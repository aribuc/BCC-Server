//! Verbindet die Slint-Oberfläche mit Katalog, Hintergrund-Aufgaben und den
//! Thumbnail-Workern.
//!
//! Threading: Der gesamte Zustand lebt auf dem UI-Thread (`Controller` in
//! einem thread_local). Hintergrund-Threads schicken ihre Ergebnisse per
//! `slint::invoke_from_event_loop` zurück.

mod crop;
mod discover;
mod editor;
mod files;
mod loader;
mod model;
mod nas;
mod organize;
mod selection;
mod tasks;
mod timeline;
mod viewer;

use std::{
    cell::RefCell,
    collections::HashSet,
    ops::Range,
    path::{Path, PathBuf},
    rc::Rc,
    time::Duration,
};

use chrono::Datelike;
use media_sorter_lib::{
    catalog::{AlbumInfo, Catalog, MediaId, MediaItem, Root},
    library, search,
};
use slint::{ComponentHandle, Image, Model as _, ModelRc, SharedString, VecModel};

use crate::{
    DupItem, Editor, Files, Filters as UiFilters, Heading, Library, MainWindow, Nav, Organize, RootItem, Selection as UiSelection, Show, SideFolder,
    Theme, Tile, YearMark,
};
use loader::{Buffer, Job, JobKind, Loader, Lru};
use model::{compute_view, Filters, Model, Sort, Source, ViewSpec};
use organize::Writer;
use selection::Selection;
use tasks::{Command, Status, Tasks};
use timeline::{Grouping, Layout, Row, Section, Shape};

/// So viele Raster-Vorschauen bleiben mindestens im Speicher (~150 MB bei 480 px).
const THUMB_CACHE_SIZE: usize = 300;
const PREVIEW_CACHE_SIZE: usize = 5;
/// So viel wird über/unter dem sichtbaren Bereich schon erzeugt (px).
const OVERSCAN: f32 = 500.0;
/// Unter dieser Kachelgröße gruppiert der Zeitstrahl nach Monat statt nach Tag.
const MONTH_TILE_SIZE: i32 = 150;
/// Höhe einer Fotoreihe im Verhältnis zur Kachelgröße (Breite eines Fotos im Querformat).
const ROW_PER_TILE: f32 = 0.75;
/// Oben und unten freier Rand der Jahresleiste und Mindestabstand ihrer Jahre (px).
const YEAR_BAR_PADDING: f32 = 18.0;
const YEAR_SPACING: f32 = 24.0;

thread_local! {
    static CONTROLLER: RefCell<Option<Rc<Controller>>> = const { RefCell::new(None) };
}

fn with_controller(f: impl FnOnce(&Rc<Controller>)) {
    let controller = CONTROLLER.with(|cell| cell.borrow().clone());
    if let Some(controller) = controller {
        f(&controller);
    }
}

pub fn run() -> Result<(), slint::PlatformError> {
    let window = MainWindow::new()?;
    // Linux: Darüber findet die Taskleiste Namen und Symbol (linux/mediasorter.desktop).
    let _ = slint::set_xdg_app_id("mediasorter");

    let tiles = Rc::new(VecModel::<Tile>::default());
    let headings = Rc::new(VecModel::<Heading>::default());
    let sticky = Rc::new(VecModel::<Heading>::default());
    let folders = Rc::new(VecModel::<SideFolder>::default());
    let roots = Rc::new(VecModel::<RootItem>::default());
    let library = window.global::<Library>();
    library.set_tiles(ModelRc::from(tiles.clone()));
    library.set_headings(ModelRc::from(headings.clone()));
    library.set_sticky(ModelRc::from(sticky.clone()));

    // Eigene Katalog-Verbindung für Einstellungen; vor dem Worker öffnen, damit
    // das Anlegen/Migrieren der Datenbank nicht parallel läuft.
    let damaged = media_sorter_lib::paths::catalog_path().and_then(|path| media_sorter_lib::catalog::set_aside_if_damaged(&path));
    let catalog = match tasks::open_catalog() {
        Ok(catalog) => Some(catalog),
        Err(error) => {
            eprintln!("Einstellungen nicht verfügbar: {error:#}");
            None
        }
    };
    let setting = |key: &str| catalog.as_ref().and_then(|c| c.setting(key).ok().flatten());
    let sort = setting("ui.sort").and_then(|v| v.parse().ok()).unwrap_or(0).clamp(0, 5);
    library.set_sort(sort);
    library.set_timeline(setting("ui.timeline").is_none_or(|v| v != "0"));
    library.set_names(setting("ui.names").is_some_and(|v| v == "1"));
    library.set_tile_size(setting("ui.tile_size").and_then(|v| v.parse().ok()).unwrap_or(220).clamp(100, 400));
    window.global::<Organize>().set_xmp_write(setting(organize::XMP_SETTING).is_none_or(|v| v != "0"));
    // Hell/Dunkel folgt dem System; nur der Harness kann es festlegen.
    if std::env::var_os("MS_HARNESS").is_some() {
        if let Ok(theme) = std::env::var("MS_HARNESS_THEME") {
            window.global::<Theme>().set_force(if theme == "dark" { 2 } else { 1 });
        }
    }
    if let Some(interval) = setting("show.interval").and_then(|v| v.parse::<i32>().ok()) {
        window.global::<Show>().set_interval(interval.clamp(2, 30));
    }
    if let Some(template) = setting("sort.template").filter(|v| !v.trim().is_empty()) {
        window.global::<Files>().set_template(template.into());
    }
    let albums = catalog.as_ref().and_then(|c| c.albums().ok()).unwrap_or_default();
    let nav = window.global::<Nav>();
    nav.set_folders(ModelRc::from(folders.clone()));
    nav.set_roots(ModelRc::from(roots.clone()));

    let tasks = Tasks::start();
    let controller = Rc::new(Controller {
        window: window.as_weak(),
        tiles,
        headings,
        sticky,
        folders,
        roots,
        loader: Loader::start(),
        files: files::FileOps::start(tasks.muted.clone()),
        nas_sync: nas::NasSync::start(),
        tasks,
        writer: Writer::start(),
        renderer: editor::Renderer::start(),
        bg_status: RefCell::new(None),
        op_status: RefCell::new(None),
        dup_rows: RefCell::new(Vec::new()),
        catalog,
        save_timer: slint::Timer::default(),
        changes_timer: slint::Timer::default(),
        state: RefCell::new(State {
            sort: Sort::from_index(sort),
            ..State::default()
        }),
    });
    CONTROLLER.with(|cell| *cell.borrow_mut() = Some(controller.clone()));
    connect_callbacks(&window);
    controller.set_albums(albums);
    controller.discover_init();
    controller.nas_init();
    if damaged.is_some() {
        controller.set_error(
            "Die Bibliothek war beschädigt und wird neu angelegt. Deine Fotos sind alle noch da. Füge deine Ordner in den Einstellungen wieder hinzu.",
        );
    }
    controller.set_task(Some(Status {
        label: "Bibliothek wird geladen".into(),
        detail: String::new(),
        done: 0,
        total: 0,
    }));

    // Ordner aus der Kommandozeile wird (falls neu) zur Bibliothek hinzugefügt: `media-sorter ~/Bilder`
    let cli_root = std::env::args_os().nth(1).map(PathBuf::from).filter(|path| path.is_dir());
    controller.tasks.send(Command::Start { cli_root });

    // Auf kleinen Bildschirmen maximiert starten: In der Größe aus ui/main.slint ragte das Fenster über den Rand.
    #[cfg(windows)]
    if let Some((width, height)) =
        media_sorter_lib::work_area().and_then(|area| media_sorter_lib::shrunk_window((1440.0, 920.0), area))
    {
        window.window().set_size(slint::LogicalSize::new(width, height));
        window.window().set_maximized(true);
    }
    window.run()?;
    // Eine gerade getippte Beschreibung und alles, was noch in der Warteschlange steht
    controller.save_caption();
    controller.files.finish();
    controller.writer.finish();
    Ok(())
}

fn connect_callbacks(window: &MainWindow) {
    let library = window.global::<Library>();

    library.on_width_changed(|width| with_controller(|c| c.set_grid_width(width)));
    library.on_viewport_changed(|y, height| with_controller(|c| c.viewport_changed(y, height)));
    library.on_view_changed(|| with_controller(|c| c.view_changed()));
    library.on_choose_folder(|| with_controller(|c| c.choose_folder()));
    library.on_rescan(|| with_controller(|c| c.tasks.send(Command::ReindexAll)));
    library.on_sort_changed(|sort| {
        with_controller(|c| {
            c.state.borrow_mut().sort = Sort::from_index(sort);
            c.save_settings();
            c.refresh_view(false);
        })
    });
    library.on_query_changed(|query| {
        with_controller(|c| {
            c.state.borrow_mut().query = query.to_string();
            c.refresh_view(false);
            c.check_semantic_consent();
        })
    });
    library.on_activate(|index| with_controller(|c| c.activate(index)));
    library.on_navigate(|delta| with_controller(|c| c.navigate(delta)));
    library.on_load_full(|| with_controller(|c| c.load_full()));
    library.on_viewer_closed(|| with_controller(|c| c.viewer_closed()));
    library.on_dismiss_error(|| with_controller(|c| c.set_error("")));
    library.on_cancel_task(|| {
        with_controller(|c| {
            // Dateioperation hat Vorrang, sonst Indizieren/Analyse im Hintergrund anhalten.
            if c.op_status.borrow().is_some() {
                c.files.cancel();
            } else {
                c.tasks.cancel();
            }
        })
    });
    discover::connect(window);
    nas::connect(window);

    let editor = window.global::<Editor>();
    editor.on_start(|| with_controller(|c| c.edit_start()));
    editor.on_changed(|| with_controller(|c| c.edit_changed()));
    editor.on_commit(|| with_controller(|c| c.edit_commit()));
    editor.on_undo(|| with_controller(|c| c.edit_step(-1)));
    editor.on_redo(|| with_controller(|c| c.edit_step(1)));
    editor.on_reset(|| with_controller(|c| c.edit_reset()));
    editor.on_save(|| with_controller(|c| c.edit_save()));
    editor.on_save_copy(|| with_controller(|c| c.edit_save_copy()));
    editor.on_cancel(|| with_controller(|c| c.edit_cancel()));
    editor.on_quick_rotate(|degrees| with_controller(|c| c.quick_rotate(degrees)));
    editor.on_tab_changed(|| with_controller(|c| c.edit_tab_changed()));
    editor.on_fit_crop(|| with_controller(|c| c.edit_fit_crop()));
    editor.on_drag_crop(|hx, hy, dx, dy| with_controller(|c| c.edit_drag_crop((hx, hy), (dx, dy))));
    editor.on_turn(|degrees| with_controller(|c| c.edit_transform(|stack| stack.turn(degrees))));
    editor.on_mirror(|| with_controller(|c| c.edit_transform(|stack| stack.mirror())));

    let show = window.global::<Show>();
    show.on_start(|| with_controller(|c| c.slideshow_start()));
    show.on_step(|delta| with_controller(|c| c.slideshow_step(delta)));
    show.on_stop(|| with_controller(|c| c.slideshow_stop()));

    let files = window.global::<Files>();
    files.on_open_transfer(|copy| with_controller(|c| c.open_transfer(copy)));
    files.on_pick_target(|| with_controller(|c| c.pick_target()));
    files.on_run_transfer(|| with_controller(|c| c.run_transfer()));
    files.on_open_rename(|| with_controller(|c| c.open_rename()));
    files.on_rename_edited(|text| with_controller(|c| c.rename_edited(&text)));
    files.on_run_rename(|text| with_controller(|c| c.run_rename(&text)));
    files.on_open_trash(|| with_controller(|c| c.open_trash()));
    files.on_run_trash(|| with_controller(|c| c.run_trash()));
    files.on_run_offer(|| with_controller(|c| c.run_offer()));
    files.on_open_sort(|| with_controller(|c| c.open_sort()));
    files.on_plan(|| with_controller(|c| c.plan()));
    files.on_run_sort(|| with_controller(|c| c.run_sort()));
    files.on_open_export(|| with_controller(|c| c.open_export()));
    files.on_run_export(|| with_controller(|c| c.run_export()));
    files.on_find_similar(|| with_controller(|c| c.find_similar()));
    files.on_keep(|group, item| with_controller(|c| c.keep_duplicate(group as usize, item as usize)));
    files.on_trash_duplicates(|| with_controller(|c| c.trash_duplicates()));

    let nav = window.global::<Nav>();
    nav.on_select(|source, folder| {
        with_controller(|c| {
            {
                let mut state = c.state.borrow_mut();
                state.source = match source {
                    6 => match state.roots.iter().find(|root| root.id == folder as i64) {
                        Some(root) => Source::Root(root.id, root.path.clone()),
                        None => Source::All,
                    },
                    10 => Source::Map,
                    11 => Source::People,
                    12 => state.discover.place_source(folder).unwrap_or_default(),
                    13 => Source::Person(folder as i64),
                    // NAS-Album: fester Schnappschuss der zugehörigen Medien (lokal + NAS-only).
                    17 => match state.nas_albums.iter().find(|album| album.0 == folder as i64) {
                        Some((_, name, ids)) => Source::Pick(std::sync::Arc::new(state.model.items_of_nas(ids)), name.clone()),
                        None => Source::All,
                    },
                    _ => Source::from_ui(source, folder as i64),
                };
            }
            if let Some(window) = c.window() {
                window.global::<Organize>().set_in_album(source == 7);
            }
            c.discover_selected();
            if source == 8 || source == 10 || source == 11 {
                // Die Ablage gehört zum Raster; in der Duplikate-Ansicht würde sie nur verdecken.
                c.clear_selection();
            }
            c.update_title();
            c.refresh_view(false);
            c.update_duplicates();
        })
    });
    nav.on_toggle_folder(|root, year| {
        with_controller(|c| {
            {
                let mut state = c.state.borrow_mut();
                let root = root as i64;
                if year < 0 {
                    if !state.open_roots.remove(&root) {
                        state.open_roots.insert(root);
                    }
                } else if !state.open_years.remove(&(root, year)) {
                    state.open_years.insert((root, year));
                }
            }
            c.update_folders();
        })
    });
    nav.on_remove_root(|id| {
        with_controller(|c| {
            c.tasks.cancel();
            c.tasks.send(Command::RemoveRoot(id as i64));
        })
    });

    let selection = window.global::<UiSelection>();
    selection.on_click(|index, ctrl, shift| with_controller(|c| c.select_click(index, ctrl, shift)));
    selection.on_band(|x1, y1, x2, y2, additive, done| {
        with_controller(|c| c.select_band([x1, y1, x2, y2], additive, done))
    });
    selection.on_select_all(|| with_controller(|c| c.select_all()));
    selection.on_clear(|| with_controller(|c| c.clear_selection()));
    selection.on_context(|index| with_controller(|c| c.select_context(index)));
    selection.on_open(|| with_controller(|c| c.open_selection()));

    let organize = window.global::<Organize>();
    organize.on_rate(|rating| with_controller(|c| c.rate(rating)));
    organize.on_toggle_favorite(|| with_controller(|c| c.toggle_favorite()));
    organize.on_open_tags(|| with_controller(|c| c.open_tags()));
    organize.on_tag_query(|query| with_controller(|c| c.update_tag_dialog(&query)));
    organize.on_add_tag(|tag| with_controller(|c| c.add_tag(&tag)));
    organize.on_remove_tag(|tag| with_controller(|c| c.remove_tag(&tag)));
    organize.on_caption_edited(|caption| with_controller(|c| c.caption_edited(&caption)));
    organize.on_save_caption(|| with_controller(|c| c.save_caption()));
    organize.on_open_albums(|| with_controller(|c| c.open_albums()));
    organize.on_add_to_album(|id| with_controller(|c| c.add_to_album(id as i64)));
    organize.on_create_album(|name, with_selection| with_controller(|c| c.create_album(&name, with_selection)));
    organize.on_rename_album(|id, name| with_controller(|c| c.rename_album(id as i64, &name)));
    organize.on_delete_album(|id| with_controller(|c| c.delete_album(id as i64)));
    organize.on_remove_from_album(|| with_controller(|c| c.remove_from_album()));
    organize.on_show_in_folder(|| with_controller(|c| c.show_in_folder()));
    organize.on_xmp_changed(|on| with_controller(|c| c.set_xmp_write(on)));
    organize.on_focus_dialog(|| {
        with_controller(|c| {
            if let Some(window) = c.window() {
                window.invoke_focus_dialog();
            }
        })
    });

    let filters = window.global::<UiFilters>();
    filters.on_changed(|| with_controller(|c| c.filters_changed()));
    filters.on_reset(|| {
        with_controller(|c| {
            if let Some(window) = c.window() {
                let ui = window.global::<UiFilters>();
                ui.set_favorites(false);
                ui.set_min_rating(0);
                ui.set_gps(false);
                ui.set_camera(SharedString::new());
                ui.set_from_year(0);
                ui.set_from_month(0);
                ui.set_to_year(0);
                ui.set_to_month(0);
                ui.set_kind(0);
            }
            c.filters_changed();
        })
    });
}

#[derive(Default)]
struct State {
    /// Angebot „Originale löschen?“ (nach Kopieren bzw. Hochladen): diese Dateien.
    offer_delete: Vec<PathBuf>,
    model: Model,
    /// NAS-Alben (id, Name, NAS-ids der Medien).
    nas_albums: Vec<nas::NasAlbum>,
    /// Die gezeigten Medien, gefiltert und sortiert. Gerade gelöschte stehen bis zur nächsten Berechnung noch darin,
    /// im Modell fehlen sie dann schon.
    view_ids: Vec<MediaId>,
    selection: Selection,
    albums: Vec<AlbumInfo>,
    source: Source,
    sort: Sort,
    query: String,
    filters: Filters,
    /// Zählt Ansichts-Berechnungen; veraltete Ergebnisse werden verworfen.
    generation: u64,
    /// Die nächste fertige Berechnung setzt die Ansicht zurück (nach oben, neu einblenden).
    pending_reset: bool,
    /// Modell geändert, Ansicht noch nicht nachgezogen (`flush_changes`).
    changes_pending: bool,
    /// Ordner aus der Kommandozeile – wird gewählt, sobald die Wurzeln bekannt sind.
    pending_root: Option<i64>,

    // Zeitstrahl / virtualisiertes Raster
    sections: Vec<Section>,
    grouping: Option<Grouping>,
    /// Breite/Höhe der sichtbaren Medien (Reihenfolge wie `view_ids`).
    ratios: Vec<f32>,
    layout: Layout,
    years: Vec<(i32, f32)>,
    /// Breite des Rasters ohne seine Ränder.
    grid_width: f32,
    /// Scrollposition und Höhe des sichtbaren Bereichs.
    viewport: (f32, f32),
    /// Medien, Überschriften und klebende Überschriften, die gerade in den Slint-Modellen stehen.
    shown_tiles: Range<usize>,
    shown_headings: Range<usize>,
    shown_sticky: Range<usize>,
    picking: bool,
    roots: Vec<Root>,
    /// Aufgeklappte Teile des Ordnerbaums: überwachte Ordner und deren Jahre.
    open_roots: HashSet<i64>,
    open_years: HashSet<(i64, i32)>,

    thumbs: Lru<Image>,
    pending_thumbs: HashSet<MediaId>,
    failed: HashSet<MediaId>,
    previews: Lru<Image>,
    pending_previews: HashSet<MediaId>,
    /// Das angezeigte Foto in voller Auflösung (nur solange es stark vergrößert ist).
    full: Option<(MediaId, Image)>,
    pending_full: Option<MediaId>,

    /// Medium in der Großansicht.
    viewer: Option<MediaId>,
    /// Beschreibung, die gerade getippt wird, und ihr Foto.
    caption: Option<(MediaId, String)>,
    /// Zuletzt geöffneter Dialog und die Medien, für die er gilt (siehe `Controller::all_targets`).
    dialog_targets: Option<(i32, Vec<MediaId>)>,

    // Dateien
    /// Zielordner für Verschieben/Kopieren/Exportieren (bleibt für die Sitzung).
    target: Option<PathBuf>,
    /// Wurzel für „Automatisch sortieren“.
    sort_root: Option<PathBuf>,
    plan: Option<(media_sorter_lib::fileops::SortPlan, PathBuf)>,
    plan_generation: u64,
    dups: Vec<files::Dup>,
    /// Wonach „Duplikate aufräumen“ gerade fragt: (Kopie, was davon bleibt).
    dup_trash: Vec<(PathBuf, PathBuf)>,
    /// Bildvergleich (Hashes) läuft gerade.
    hashing: bool,
    /// Offene Bearbeitung in der Großansicht.
    edit: Option<editor::Session>,

    // Entdecken (Etappe 6)
    /// Personennamen für die Suche `person:`.
    person_names: std::sync::Arc<std::collections::HashMap<i64, String>>,
    /// Inhaltssuche erlaubt (Einstellung).
    semantic_on: bool,
    discover: discover::DiscoverState,
}

/// „0:07“, „12:34“, „1:02:03“
fn format_duration(seconds: f64) -> String {
    let total = seconds.round() as u64;
    let (h, m, s) = (total / 3600, total / 60 % 60, total % 60);
    if h > 0 { format!("{h}:{m:02}:{s:02}") } else { format!("{m}:{s:02}") }
}

/// Wie `update_window` die Slint-Modelle nachzieht.
#[derive(Clone, Copy, PartialEq)]
enum Change {
    /// Gescrollt: nur an den Rändern ergänzen/entfernen, damit die übrigen Kacheln stehen bleiben.
    Scroll,
    /// Inhalt oder Lage geändert: auch vorhandene Einträge vergleichen und nur geänderte ersetzen.
    Update,
    /// Neue Ansicht: alles neu (mit Einblenden).
    Reset,
}

struct Controller {
    window: slint::Weak<MainWindow>,
    /// Nur die Medien und Überschriften im sichtbaren Bereich (plus Rand).
    tiles: Rc<VecModel<Tile>>,
    headings: Rc<VecModel<Heading>>,
    sticky: Rc<VecModel<Heading>>,
    folders: Rc<VecModel<SideFolder>>,
    roots: Rc<VecModel<RootItem>>,
    loader: Loader,
    tasks: Tasks,
    files: files::FileOps,
    nas_sync: nas::NasSync,
    writer: Writer,
    renderer: editor::Renderer,
    /// Fortschritt der Hintergrund-Aufgaben bzw. einer Dateioperation (hat Vorrang).
    bg_status: RefCell<Option<Status>>,
    op_status: RefCell<Option<Status>>,
    /// Zeilen-Modelle der Duplikat-Gruppen (bleiben erhalten, wenn nur Bilder nachladen).
    dup_rows: RefCell<Vec<Rc<VecModel<DupItem>>>>,
    /// Nur für Einstellungen (UI-Thread).
    catalog: Option<Catalog>,
    save_timer: slint::Timer,
    /// Modelländerungen aus Hintergrund-Aufgaben gesammelt übernehmen (siehe `apply_changes`).
    changes_timer: slint::Timer,
    state: RefCell<State>,
}

impl Controller {
    fn window(&self) -> Option<MainWindow> {
        self.window.upgrade()
    }

    fn set_error(&self, message: &str) {
        if let Some(window) = self.window() {
            window.global::<Library>().set_error(message.into());
        }
    }

    // ------------------------------------------------------------------
    // Ordner hinzufügen
    // ------------------------------------------------------------------

    fn choose_folder(&self) {
        let start = {
            let mut state = self.state.borrow_mut();
            if state.picking {
                return;
            }
            state.picking = true;
            state.roots.last().map(|root| root.path.clone())
        };
        if let Some(window) = self.window() {
            window.global::<Library>().set_picking(true);
        }

        // Der Dialog blockiert – deshalb in einem eigenen Thread.
        std::thread::spawn(move || {
            let picked = files::pick_folder("Ordner zur Bibliothek hinzufügen", start);
            let _ = slint::invoke_from_event_loop(move || {
                with_controller(|c| {
                    c.state.borrow_mut().picking = false;
                    if let Some(window) = c.window() {
                        window.global::<Library>().set_picking(false);
                    }
                    if let Some(folder) = picked {
                        c.tasks.send(Command::AddRoot(folder));
                    }
                })
            });
        });
    }

    // ------------------------------------------------------------------
    // Ergebnisse der Hintergrund-Aufgaben
    // ------------------------------------------------------------------

    fn apply_replace(&self, items: Vec<MediaItem>) {
        self.state.borrow_mut().model.replace(items);
        self.model_changed();
    }

    fn apply_changes(&self, items: Vec<MediaItem>, removed: Vec<PathBuf>) {
        if items.is_empty() && removed.is_empty() {
            return;
        }
        {
            let mut state = self.state.borrow_mut();
            let mut stale = state.model.upsert(items);
            stale.extend(state.model.remove_paths(&removed));
            for id in stale {
                state.forget_images(id);
            }
            state.changes_pending = true;
        }
        // Abgleich/Analyse melden laufend kleine Schübe: höchstens alle 400 ms neu aufbauen
        // (der erste sofort). Entfernen verschiebt Indizes der Ansicht → immer sofort.
        if !removed.is_empty() {
            self.model_changed();
        } else if !self.changes_timer.running() {
            self.flush_changes();
            self.changes_timer
                .start(slint::TimerMode::Repeated, Duration::from_millis(400), || with_controller(|c| c.flush_changes()));
        }
    }

    fn flush_changes(&self) {
        if self.state.borrow().changes_pending {
            self.model_changed();
        } else {
            self.changes_timer.stop();
        }
    }

    fn set_roots(&self, roots: Vec<Root>) {
        let items: Vec<RootItem> = roots
            .iter()
            .map(|root| RootItem {
                id: root.id as i32,
                name: folder_name(&root.path).into(),
                path: display_path(&root.path).into(),
            })
            .collect();
        sync_model(&self.roots, items);
        if let Some(window) = self.window() {
            window.global::<Library>().set_has_roots(!roots.is_empty());
        }
        let pending = {
            let mut state = self.state.borrow_mut();
            state.roots = roots;
            state.pending_root.take().and_then(|id| state.roots.iter().find(|root| root.id == id).cloned())
        };
        if let Some(root) = pending {
            if let Some(window) = self.window() {
                let nav = window.global::<Nav>();
                nav.set_source(6);
                nav.set_folder_id(root.id as i32);
            }
            self.state.borrow_mut().source = Source::Root(root.id, root.path);
            self.update_title();
            self.refresh_view(false);
        }
    }

    fn select_root(&self, id: i64) {
        self.state.borrow_mut().pending_root = Some(id);
    }

    fn set_task(&self, status: Option<Status>) {
        *self.bg_status.borrow_mut() = status;
        self.show_status();
    }

    fn show_status(&self) {
        let Some(window) = self.window() else { return };
        let library = window.global::<Library>();
        let op = self.op_status.borrow();
        let status = op.as_ref().or(self.bg_status.borrow().as_ref()).cloned();
        library.set_scanning(status.is_some());
        library.set_task_cancellable(status.is_some());
        if let Some(status) = status {
            library.set_task_label(status.label.into());
            library.set_task_detail(status.detail.into());
            library.set_scan_progress(status.done as i32);
            library.set_task_total(status.total as i32);
        }
    }

    /// Modell hat sich geändert: Zähler, Ordnerliste und Raster nachziehen,
    /// ohne Scrollposition oder Großansicht zu verlieren.
    fn model_changed(&self) {
        let pruned = {
            let mut state = self.state.borrow_mut();
            let state = &mut *state;
            state.changes_pending = false;
            let model = &state.model;
            state.selection.retain(|id| model.index_of(id).is_some())
        };
        if pruned {
            self.update_tray();
        }
        if let Some(window) = self.window() {
            let state = self.state.borrow();
            window.global::<crate::Nas>().set_pending(state.model.count_not_uploaded() as i32);
            window.global::<Library>().set_total_count(state.model.len() as i32);
        }
        self.update_folders();
        self.update_places();
        self.update_title();
        self.update_filter_choices();
        self.refresh_view(true);
        self.update_duplicates();
    }

    /// Ordnerbaum der Seitenleiste: überwachte Ordner → Jahre → Ordner, nur aufgeklappte Teile.
    fn update_folders(&self) {
        let rows = {
            let state = self.state.borrow();
            // Zählen kostet einen Gang durch die ganze Bibliothek: nur, wenn etwas aufgeklappt ist.
            let groups = if state.open_roots.is_empty() { Vec::new() } else { state.model.folder_groups() };
            let mut rows = Vec::new();
            for root in &state.roots {
                let id = root.id as i32;
                let expanded = state.open_roots.contains(&root.id);
                let label = folder_name(&root.path).into();
                rows.push(SideFolder { level: 0, id, root: id, year: -1, label, count: -1, expanded });
                if !expanded {
                    continue;
                }
                for group in &groups {
                    let folders: Vec<_> = group.folders.iter().filter(|f| f.path.starts_with(&root.path)).collect();
                    if folders.is_empty() {
                        continue;
                    }
                    let expanded = state.open_years.contains(&(root.id, group.year));
                    let year = SideFolder {
                        level: 1,
                        id: -1,
                        root: id,
                        year: group.year,
                        label: if group.year == 0 { "Ohne Datum".into() } else { group.year.to_string().into() },
                        count: folders.iter().map(|folder| folder.count as i32).sum(),
                        expanded,
                    };
                    let folder = |folder: &&model::FolderRow| SideFolder {
                        level: 2,
                        id: folder.id as i32,
                        label: folder.name.as_str().into(),
                        count: folder.count as i32,
                        expanded: false,
                        ..year.clone()
                    };
                    let inside: Vec<_> = if expanded { folders.iter().map(folder).collect() } else { Vec::new() };
                    rows.push(year);
                    rows.extend(inside);
                }
            }
            rows
        };
        sync_model(&self.folders, rows);
    }

    fn update_title(&self) {
        let (title, path) = {
            let state = self.state.borrow();
            match &state.source {
                Source::Folder(id) => match state.model.folder(*id) {
                    Some((name, path)) => (name, display_path(path)),
                    None => ("Ordner".to_owned(), String::new()),
                },
                Source::Root(_, path) => (folder_name(path), display_path(path)),
                Source::Album(id) => (
                    state.albums.iter().find(|a| a.id == *id).map_or_else(|| "Album".to_owned(), |a| a.name.clone()),
                    String::new(),
                ),
                Source::Place(country, city) => match city {
                    Some(city) => (city.clone(), country.clone()),
                    None => (country.clone(), String::new()),
                },
                Source::Person(id) => {
                    (state.person_names.get(id).cloned().unwrap_or_else(|| "Person".to_owned()), String::new())
                }
                Source::Pick(_, title) => (title.clone(), String::new()),
                source => (source.title().to_owned(), String::new()),
            }
        };
        if let Some(window) = self.window() {
            let library = window.global::<Library>();
            library.set_view_title(title.into());
            library.set_view_path(path.into());
        }
    }

    // ------------------------------------------------------------------
    // Raster
    // ------------------------------------------------------------------

    /// Quelle/Suche/Filter/Sortierung neu anwenden – im Hintergrund auf einem
    /// Schnappschuss des Modells. `live` = Hintergrund-Aktualisierung:
    /// Scrollposition und Großansicht bleiben. Veraltete Ergebnisse (neuere
    /// Anfrage oder Modelländerung dazwischen) werden über `generation` verworfen.
    fn refresh_view(&self, live: bool) {
        let (generation, items, spec, grouping, semantic) = {
            let mut state = self.state.borrow_mut();
            state.generation += 1;
            if !live {
                state.pending_reset = true;
            }
            let spec = ViewSpec {
                source: state.source.clone(),
                sort: state.sort,
                query: state.query.clone(),
                filters: state.filters.clone(),
                now: now(),
                today: chrono::Local::now().date_naive(),
                persons: state.person_names.clone(),
                ranking: None,
            };
            let semantic = search::parse(&state.query, spec.today).semantic.map(|text| (text, state.semantic_on));
            // Nach Ähnlichkeit sortierte Treffer haben keinen Zeitstrahl.
            let grouping = if semantic.is_some() { Grouping::Flat } else { self.grouping(&state) };
            state.grouping = Some(grouping);
            (state.generation, state.model.snapshot(), spec, grouping, semantic)
        };
        self.update_summary();

        let spawned = std::thread::Builder::new().name("ansicht".into()).spawn(move || {
            let mut spec = spec;
            if let Some((text, enabled)) = semantic {
                spec.ranking = Some(discover::rank(&text, enabled));
            }
            let visible = compute_view(&items, &spec);
            let sections = timeline::sections(&items, &visible, grouping, spec.today.year());
            let ids: Vec<MediaId> = visible.iter().map(|&index| items[index].media.id).collect();
            let ratios: Vec<f32> = visible.iter().map(|&index| ratio(&items[index])).collect();
            let videos = visible.iter().filter(|&&index| items[index].is_video()).count();
            let count = count_label(visible.len() - videos, videos);
            drop(items);
            let _ = slint::invoke_from_event_loop(move || {
                with_controller(|c| c.view_ready(generation, View { ids, sections, ratios, count }))
            });
        });
        if let Err(error) = spawned {
            eprintln!("Ansicht konnte nicht berechnet werden: {error}");
        }
    }

    fn grouping(&self, state: &State) -> Grouping {
        let Some(window) = self.window() else { return Grouping::Flat };
        let library = window.global::<Library>();
        if !library.get_timeline() || !state.sort.by_date() {
            Grouping::Flat
        } else if library.get_tile_size() < MONTH_TILE_SIZE {
            Grouping::Month
        } else {
            Grouping::Day
        }
    }

    fn view_ready(&self, generation: u64, view: View) {
        let count = view.count;
        let (reset, visible_count, viewer, anchor) = {
            let mut state = self.state.borrow_mut();
            if generation != state.generation {
                return;
            }
            let reset = std::mem::take(&mut state.pending_reset);
            let top = (!reset && !state.layout.rows.is_empty()).then(|| state.top_index());
            let before = std::mem::replace(&mut state.view_ids, view.ids);
            // Live: am obersten sichtbaren Medium verankern, damit nichts springt. Ist es selbst weg, am nächsten danach.
            let anchor = top.and_then(|top| {
                let old = before.get(top..)?;
                state.position_of(*old.first()?).or_else(|| {
                    let left: HashSet<MediaId> = state.view_ids.iter().copied().collect();
                    state.position_of(*old.iter().find(|id| left.contains(id))?)
                })
            });
            state.sections = view.sections;
            state.ratios = view.ratios;
            if reset {
                state.viewer = None;
                state.viewport.0 = 0.0;
            }
            let shown = state.viewer.and_then(|id| state.still_shown(&before, id));
            state.viewer = shown.map(|(id, _)| id);
            let viewer = shown.and_then(|(id, way)| Some((state.position_of(id)?, way)));
            (reset, state.view_ids.len(), viewer, anchor)
        };

        if reset {
            for job in self.loader.clear_thumbs() {
                self.state.borrow_mut().pending_thumbs.remove(&job.id);
            }
            if let Some(window) = self.window() {
                window.invoke_scroll_to_top();
                let library = window.global::<Library>();
                library.set_stagger(true);
                let weak = self.window.clone();
                slint::Timer::single_shot(Duration::from_millis(700), move || {
                    if let Some(window) = weak.upgrade() {
                        window.global::<Library>().set_stagger(false);
                    }
                });
            }
        }
        self.relayout(anchor, if reset { Change::Reset } else { Change::Update });
        if let Some(window) = self.window() {
            let library = window.global::<Library>();
            library.set_visible_count(visible_count as i32);
            library.set_count_label(count.into());
            match viewer {
                Some((position, way)) => {
                    if way != 0 {
                        window.invoke_slide_viewer(way);
                    }
                    self.show_preview(position);
                }
                None => library.set_viewer_open(false),
            }
        }
    }

    /// „Filter aktiv: …“ aus Suchanfrage und Filterleiste.
    fn update_summary(&self) {
        let (summary, active) = {
            let state = self.state.borrow();
            let query = search::parse(&state.query, chrono::Local::now().date_naive());
            let bar = state.filters.describe();
            let mut parts = query.describe();
            parts.extend(bar.iter().cloned());
            (parts.join(" · "), bar.len())
        };
        if let Some(window) = self.window() {
            window.global::<Library>().set_filter_summary(summary.into());
            window.global::<UiFilters>().set_active(active as i32);
        }
    }

    fn filters_changed(&self) {
        let Some(window) = self.window() else { return };
        let ui = window.global::<UiFilters>();
        let filters = Filters {
            favorites: ui.get_favorites(),
            min_rating: ui.get_min_rating().clamp(0, 5) as u8,
            gps: ui.get_gps(),
            camera: ui.get_camera().to_string(),
            from: (ui.get_from_year().max(0), ui.get_from_month().clamp(0, 12) as u32),
            to: (ui.get_to_year().max(0), ui.get_to_month().clamp(0, 12) as u32),
            kind: ui.get_kind().clamp(0, 2) as u8,
        };
        {
            let mut state = self.state.borrow_mut();
            if state.filters == filters {
                return;
            }
            state.filters = filters;
        }
        self.refresh_view(false);
    }

    /// Auswahllisten der Filterleiste (Kameras, Jahre) nachziehen.
    fn update_filter_choices(&self) {
        let (cameras, years) = self.state.borrow().model.cameras_and_years();
        let Some(window) = self.window() else { return };
        let ui = window.global::<UiFilters>();
        let cameras: Vec<SharedString> =
            std::iter::once("Alle Kameras".into()).chain(cameras.into_iter().map(SharedString::from)).collect();
        let years: Vec<SharedString> =
            std::iter::once("offen".into()).chain(years.into_iter().map(|y| y.to_string().into())).collect();
        if ui.get_cameras().iter().ne(cameras.iter().cloned()) {
            ui.set_cameras(ModelRc::new(VecModel::from(cameras)));
        }
        if ui.get_years().iter().ne(years.iter().cloned()) {
            ui.set_years(ModelRc::new(VecModel::from(years)));
        }
    }

    /// Zeitstrahl/Kachelgröße/Dateinamen geändert: speichern, neu anordnen, ggf. neu gruppieren.
    fn view_changed(&self) {
        self.save_settings();
        let (regroup, moved) = {
            let state = self.state.borrow();
            (
                state.grouping.is_some_and(|grouping| grouping != self.grouping(&state)),
                !state.layout.rows.is_empty() && self.shape(&state) != state.layout.shape,
            )
        };
        if regroup {
            self.refresh_view(true);
        } else if moved {
            let anchor = self.state.borrow().top_index();
            self.relayout(Some(anchor), Change::Update);
        }
    }

    /// Einstellungen gesammelt und verzögert speichern (Regler feuert oft).
    fn save_settings(&self) {
        self.save_timer.start(slint::TimerMode::SingleShot, Duration::from_millis(400), || {
            with_controller(|c| {
                let (Some(catalog), Some(window)) = (c.catalog.as_ref(), c.window()) else { return };
                let library = window.global::<Library>();
                let template = window.global::<Files>().get_template();
                let values = [
                    ("show.interval", window.global::<Show>().get_interval().to_string()),
                    ("sort.template", if template.trim().is_empty() { "{jahr}/{monat}/{tag}".into() } else { template.to_string() }),
                    ("ui.sort", library.get_sort().to_string()),
                    ("ui.timeline", (library.get_timeline() as u8).to_string()),
                    ("ui.names", (library.get_names() as u8).to_string()),
                    ("ui.tile_size", library.get_tile_size().to_string()),
                ];
                for (key, value) in values {
                    if let Err(error) = catalog.set_setting(key, &value) {
                        eprintln!("Einstellung {key} nicht gespeichert: {error:#}");
                    }
                }
            })
        });
    }

    /// Slint meldet eine neue Breite des Rasters.
    fn set_grid_width(&self, width: f32) {
        let anchor = {
            let mut state = self.state.borrow_mut();
            if state.grid_width == width {
                return;
            }
            state.grid_width = width;
            (!state.layout.rows.is_empty()).then(|| state.top_index())
        };
        if anchor.is_some() {
            self.relayout(anchor, Change::Update);
        }
    }

    fn viewport_changed(&self, y: f32, height: f32) {
        let resized = {
            let mut state = self.state.borrow_mut();
            let resized = state.viewport.1 != height;
            state.viewport = (y, height);
            resized
        };
        if resized {
            self.update_years();
        }
        self.update_window(Change::Scroll);
    }

    /// Maße des Rasters aus Breite, Kachelgröße und Beschriftung.
    fn shape(&self, state: &State) -> Shape {
        let (tile, names) = self.window().map_or((220, false), |window| {
            let library = window.global::<Library>();
            (library.get_tile_size(), library.get_names())
        });
        let month = state.grouping == Some(Grouping::Month);
        Shape {
            width: state.grid_width.max(1.0),
            row: (tile as f32 * ROW_PER_TILE).round(),
            gap: if names { 8.0 } else { 3.0 },
            head: if month { 54.0 } else { 46.0 },
            caption: if names { 46.0 } else { 0.0 },
            below: if month { 18.0 } else { 14.0 },
            between: 24.0,
            least: if month { 120.0 } else { 150.0 },
        }
    }

    /// Layout neu berechnen; optional so scrollen, dass Position `anchor` der sichtbaren Liste oben steht.
    fn relayout(&self, anchor: Option<usize>, change: Change) {
        let (height, target) = {
            let mut state = self.state.borrow_mut();
            if let Some(window) = self.window() {
                state.grid_width = window.get_grid_width();
                state.viewport.1 = window.get_grid_height();
            }
            let shape = self.shape(&state);
            // Versatz innerhalb der obersten Reihe behalten, damit Live-Aktualisierungen nicht springen.
            let offset = state.layout.offset_in_row(state.viewport.0);
            state.layout = timeline::layout(&state.sections, &state.ratios, shape);
            state.years = timeline::years(&state.sections, &state.layout);
            let row = anchor.and_then(|anchor| state.layout.row_of(anchor));
            let target = row.map(|row| {
                // Ganz oben bleiben, wenn die Ansicht ganz oben steht.
                let y = if state.viewport.0 <= 0.0 { 0.0 } else { state.layout.scroll_target(row, offset) };
                y.min((state.layout.height - state.viewport.1).max(0.0))
            });
            if let Some(y) = target {
                state.viewport.0 = y;
            }
            (state.layout.height, target)
        };
        self.update_years();
        if let Some(window) = self.window() {
            window.global::<Library>().set_content_height(height);
            if let Some(y) = target {
                window.invoke_scroll_to(y);
            }
        }
        self.update_window(change);
    }

    /// Jahre der Jahresleiste, soweit ihre Beschriftung Platz hat.
    fn update_years(&self) {
        let years: Vec<YearMark> = {
            let state = self.state.borrow();
            let (reach, height) = (state.layout.height - state.viewport.1, state.viewport.1 - 2.0 * YEAR_BAR_PADDING);
            // Die Leiste lohnt sich erst, wenn es etwas zu überspringen gibt.
            if reach < state.viewport.1 * 0.5 {
                Vec::new()
            } else {
                timeline::year_marks(&state.years, reach, height, YEAR_SPACING)
                    .into_iter()
                    .map(|(year, at)| YearMark { year, at })
                    .collect()
            }
        };
        if let Some(window) = self.window() {
            let library = window.global::<Library>();
            if library.get_years().iter().ne(years.iter().cloned()) {
                library.set_years(ModelRc::new(VecModel::from(years)));
            }
        }
    }

    fn heading(state: &State, section: usize) -> Heading {
        let (text, place) = (&state.sections[section], state.layout.places[section]);
        Heading {
            title: text.title.as_str().into(),
            subtitle: text.subtitle.as_str().into(),
            x: place.x,
            y: place.y,
            width: place.width,
            height: state.layout.shape.head,
        }
    }

    /// Bringt die Slint-Modelle auf den sichtbaren Bereich (plus Rand).
    fn update_window(&self, change: Change) {
        let mut guard = self.state.borrow_mut();
        let state = &mut *guard;
        let (y, height) = state.viewport;
        let rows = state.layout.range(y, height.max(1.0), OVERSCAN);
        let tiles = state.layout.tiles(&rows);
        let old = std::mem::replace(&mut state.shown_tiles, tiles.clone());
        slide(&self.tiles, old, tiles, change, |index| self.tile(state, index));
        let headings = state.layout.sections(&rows);
        let old = std::mem::replace(&mut state.shown_headings, headings.clone());
        slide(&self.headings, old, headings, change, |section| Self::heading(state, section));

        // Klebende Überschrift: sobald die erste wegscrollt; die nächste schiebt sie nach oben hinaus.
        let sticky = if y > timeline::TOP { state.layout.sticky(y + 1.0) } else { 0..0 };
        let next = state.layout.places.get(sticky.end).filter(|_| !sticky.is_empty());
        let shift = next.map_or(0.0, |next| (next.y - y - state.layout.shape.head).min(0.0));
        let old = std::mem::replace(&mut state.shown_sticky, sticky.clone());
        slide(&self.sticky, old, sticky, change, |section| Self::heading(state, section));
        let label = match state.layout.rows.get(state.layout.row_at(y + 1.0)) {
            Some(row) if state.layout.headings => timeline::month_label(&state.sections[row.section]),
            _ => String::new(),
        };
        drop(guard);
        if let Some(window) = self.window() {
            let library = window.global::<Library>();
            library.set_sticky_shift(shift);
            if library.get_scrub_label().as_str() != label {
                library.set_scrub_label(label.into());
            }
        }
    }

    /// Auswahl, Bewertung, Bilder … geändert: die sichtbaren Kacheln neu füllen (nur geänderte zeichnen neu).
    fn refresh_tiles(&self) {
        let mut guard = self.state.borrow_mut();
        let state = &mut *guard;
        let shown = state.shown_tiles.clone();
        slide(&self.tiles, shown.clone(), shown, Change::Update, |index| self.tile(state, index));
    }

    /// Eine einzelne Kachel neu füllen (ihr Vorschaubild ist fertig).
    fn refresh_tile(&self, id: MediaId) {
        let mut guard = self.state.borrow_mut();
        let state = &mut *guard;
        let shown = state.shown_tiles.clone();
        let ids = state.view_ids.get(shown.clone()).unwrap_or_default();
        if let Some(offset) = ids.iter().position(|&other| other == id) {
            let tile = self.tile(state, shown.start + offset);
            if offset < self.tiles.row_count() {
                self.tiles.set_row_data(offset, tile);
            }
        }
    }

    /// So scrollen, dass Position `index` der sichtbaren Liste zu sehen ist (falls sie es nicht ist).
    fn reveal(&self, index: usize) {
        let target = {
            let state = self.state.borrow();
            let (y, height) = state.viewport;
            let Some(row) = state.layout.row_of(index) else { return };
            let Row { y: top, height: tall, .. } = state.layout.rows[row];
            let head = if state.layout.headings { state.layout.shape.head } else { 0.0 };
            if top >= y + head && top + tall <= y + height {
                return;
            }
            (top - (height - tall) / 2.0).clamp(0.0, (state.layout.height - height).max(0.0))
        };
        if let Some(window) = self.window() {
            window.invoke_scroll_to(target);
        }
    }

    /// Füllt die Kachel an Position `index` der sichtbaren Liste und fordert ihre Vorschau an.
    fn tile(&self, state: &mut State, index: usize) -> Tile {
        let Some(item) = state.view_ids.get(index).and_then(|&id| state.model.get(id)) else {
            return Tile::default();
        };
        let (layout, record) = (&state.layout, &item.media.record);
        let Some(row) = layout.row_of(index).map(|row| layout.rows[row]) else { return Tile::default() };
        let id = item.media.id;
        let video = item.is_video();
        // Beschriftung nur füllen, wenn sie zu sehen ist.
        let names = layout.shape.caption > 0.0;
        let mut tile = Tile {
            index: index as i32,
            x: layout.x[index],
            y: row.y,
            width: layout.width[index],
            height: row.height,
            name: item.name.as_str().into(),
            detail: if names {
                format!("{} · {}", library::short_date(record), library::file_size(record.size_bytes)).into()
            } else {
                SharedString::new()
            },
            video,
            duration: record.duration_secs.map(format_duration).unwrap_or_default().into(),
            selected: state.selection.contains(id),
            favorite: item.media.favorite,
            rating: item.media.rating as i32,
            nas: item.nas as i32,
            ..Tile::default()
        };

        if let Some(image) = state.thumbs.get(id) {
            tile.thumbnail = image;
            tile.loaded = true;
        } else if state.failed.contains(&id) {
            tile.failed = true;
        } else if !state.pending_thumbs.contains(&id) {
            let job = Job { kind: JobKind::Thumb, id, path: item.media.path.clone(), edits: loader::edits_of(item) };
            state.pending_thumbs.insert(id);
            for job in self.loader.push(job, state.shown_tiles.len()) {
                state.pending_thumbs.remove(&job.id);
            }
        }
        tile
    }

    fn job_finished(&self, job: Job, result: Result<Buffer, String>) {
        let viewer_update = {
            let mut state = self.state.borrow_mut();
            let state = &mut *state;
            let Some(item) = state.model.get(job.id) else { return };
            // Inzwischen bearbeitet oder verschoben: Das Bild passt nicht mehr. Fehlt es noch, fordert die Anzeige unten
            // ein neues an.
            let outdated = item.media.path != job.path || loader::edits_of(item) != job.edits;
            match job.kind {
                _ if outdated => {
                    match job.kind {
                        JobKind::Thumb => state.pending_thumbs.remove(&job.id),
                        JobKind::Preview => state.pending_previews.remove(&job.id),
                        JobKind::Full => state.pending_full.take_if(|pending| *pending == job.id).is_some(),
                    };
                }
                JobKind::Thumb => {
                    state.pending_thumbs.remove(&job.id);
                    match result {
                        Ok(buffer) => {
                            // Bei sehr kleinen Kacheln sind mehr Bilder gleichzeitig zu sehen.
                            let capacity = THUMB_CACHE_SIZE.max(state.shown_tiles.len() * 3 / 2);
                            state.thumbs.insert(job.id, buffer.into_image(), capacity);
                        }
                        Err(error) => {
                            eprintln!("Vorschau fehlgeschlagen: {error}");
                            state.failed.insert(job.id);
                        }
                    }
                }
                JobKind::Preview => {
                    state.pending_previews.remove(&job.id);
                    match result {
                        Ok(buffer) => state.previews.insert(job.id, buffer.into_image(), PREVIEW_CACHE_SIZE),
                        Err(error) => {
                            eprintln!("Großansicht fehlgeschlagen: {error}");
                            state.failed.insert(job.id);
                        }
                    }
                }
                JobKind::Full => {
                    state.pending_full.take_if(|pending| *pending == job.id);
                    match result {
                        // Inzwischen weitergeblättert oder geschlossen: gleich wieder freigeben.
                        Ok(buffer) if state.viewer == Some(job.id) => state.full = Some((job.id, buffer.into_image())),
                        Ok(_) => {}
                        Err(error) => eprintln!("Volle Auflösung fehlgeschlagen: {error}"),
                    }
                }
            }
            (state.viewer == Some(job.id)).then(|| state.position_of(job.id)).flatten()
        };

        if job.kind == JobKind::Thumb {
            self.refresh_tile(job.id);
            self.duplicate_thumb_loaded(job.id);
            self.discover_thumb_loaded(job.id);
        }
        if let Some(position) = viewer_update {
            self.show_preview(position);
        }
    }
}

/// Fertig berechnete Ansicht (im Hintergrund, siehe `refresh_view`).
struct View {
    ids: Vec<MediaId>,
    sections: Vec<Section>,
    ratios: Vec<f32>,
    /// „916 Fotos, 3 Videos“
    count: String,
}

/// „1.204 Fotos, 3 Videos“
fn count_label(photos: usize, videos: usize) -> String {
    let number = |n: usize| {
        let digits = n.to_string();
        let mut out = String::new();
        for (i, digit) in digits.chars().enumerate() {
            if i > 0 && (digits.len() - i) % 3 == 0 {
                out.push('.');
            }
            out.push(digit);
        }
        out
    };
    let photos_text = format!("{} {}", number(photos), if photos == 1 { "Foto" } else { "Fotos" });
    let videos_text = format!("{} {}", number(videos), if videos == 1 { "Video" } else { "Videos" });
    match (photos, videos) {
        (_, 0) => photos_text,
        (0, _) => videos_text,
        _ => format!("{photos_text}, {videos_text}"),
    }
}

/// Breite/Höhe eines Mediums, wie es im Raster erscheint (gespeicherte Drehung und Zuschnitt eingerechnet).
fn ratio(item: &model::Item) -> f32 {
    let record = &item.media.record;
    let (Some(width), Some(height)) = (record.width, record.height) else {
        return if item.is_video() { 16.0 / 9.0 } else { 1.0 };
    };
    let (width, height) = match loader::edits_of(item) {
        Some(edits) => edits.output_size(width, height),
        None => (width, height),
    };
    width.max(1) as f32 / height.max(1) as f32
}

/// Bringt ein Modell vom Ausschnitt `old` auf den Ausschnitt `new`. Einträge, die in beiden liegen, bleiben
/// stehen (mit ihren Animationen); bei `Change::Update` werden sie verglichen und nur bei Bedarf ersetzt.
fn slide<T: Clone + PartialEq + 'static>(
    model: &VecModel<T>,
    old: Range<usize>,
    new: Range<usize>,
    change: Change,
    mut make: impl FnMut(usize) -> T,
) {
    let overlap = old.start < new.end && new.start < old.end;
    if change == Change::Reset || !overlap || model.row_count() != old.len() {
        if !(old.is_empty() && new.is_empty() && model.row_count() == 0) {
            model.set_vec(new.map(make).collect::<Vec<T>>());
        }
        return;
    }
    // Hinten entfernen, vorne entfernen, dann vorne und hinten ergänzen.
    for _ in new.end..old.end {
        model.remove(model.row_count() - 1);
    }
    for _ in old.start..new.start {
        model.remove(0);
    }
    let common = old.start.max(new.start)..old.end.min(new.end);
    if change == Change::Update {
        for (offset, index) in common.clone().enumerate() {
            let entry = make(index);
            if model.row_data(offset).as_ref() != Some(&entry) {
                model.set_row_data(offset, entry);
            }
        }
    }
    for (offset, index) in (new.start..common.start).enumerate() {
        model.insert(offset, make(index));
    }
    for index in common.end..new.end {
        model.push(make(index));
    }
}

impl State {
    /// Bilder dieses Mediums sind überholt (Datei oder Bearbeitung geändert, gelöscht): alle Fassungen neu laden.
    /// Was gerade noch lädt, verwirft `job_finished`.
    fn forget_images(&mut self, id: MediaId) {
        self.thumbs.remove(id);
        self.previews.remove(id);
        self.failed.remove(&id);
        self.pending_thumbs.remove(&id);
        self.pending_previews.remove(&id);
        self.full.take_if(|(full, _)| *full == id);
        self.pending_full.take_if(|pending| *pending == id);
    }

    /// Position (in `view_ids`) des obersten sichtbaren Mediums.
    fn top_index(&self) -> usize {
        self.layout.rows.get(self.layout.row_at(self.viewport.0)).map_or(0, |row| row.start)
    }

    /// Was die Großansicht nach einer Änderung zeigt: dasselbe Foto. Ist es weg (gelöscht, verschoben), geht es mit dem
    /// nächsten weiter, am Ende mit dem davor. `before` ist die Reihenfolge vor der Änderung, die Zahl dabei die Richtung.
    fn still_shown(&self, before: &[MediaId], id: MediaId) -> Option<(MediaId, i32)> {
        if self.position_of(id).is_some() {
            return Some((id, 0));
        }
        let photo = |id: &MediaId| self.model.get(*id).is_some_and(|item| !item.is_video());
        let photos: HashSet<MediaId> = self.view_ids.iter().copied().filter(photo).collect();
        next_to(before, id, |id| photos.contains(&id))
    }

    /// Position eines Mediums in der aktuellen Ansicht.
    fn position_of(&self, id: MediaId) -> Option<usize> {
        self.model.index_of(id)?;
        self.view_ids.iter().position(|&shown| shown == id)
    }
}

/// Der nächste noch vorhandene Nachbar von `gone`, erst dahinter (1), dann davor (-1).
fn next_to(before: &[MediaId], gone: MediaId, left: impl Fn(MediaId) -> bool) -> Option<(MediaId, i32)> {
    let at = before.iter().position(|&id| id == gone)?;
    let after = before[at + 1..].iter().find(|&&id| left(id)).map(|&id| (id, 1));
    after.or_else(|| before[..at].iter().rev().find(|&&id| left(id)).map(|&id| (id, -1)))
}

/// Ersetzt den Inhalt eines VecModel; bei gleicher Länge nur geänderte Zeilen,
/// damit Slint vorhandene Elemente (und ihre Animationen) behält.
fn sync_model<T: Clone + PartialEq + 'static>(model: &VecModel<T>, rows: Vec<T>) {
    if model.row_count() != rows.len() {
        model.set_vec(rows);
        return;
    }
    for (index, row) in rows.into_iter().enumerate() {
        if model.row_data(index).as_ref() != Some(&row) {
            model.set_row_data(index, row);
        }
    }
}

fn now() -> i64 {
    chrono::Utc::now().timestamp()
}

fn folder_name(path: &Path) -> String {
    path.file_name()
        .map(|name| name.to_string_lossy().into_owned())
        .unwrap_or_else(|| display_path(path))
}

/// Pfad für die Anzeige, ohne das `\\?\`-Präfix von Windows.
fn display_path(path: &Path) -> String {
    let text = path.to_string_lossy();
    text.strip_prefix(r"\\?\").unwrap_or(&text).to_owned()
}

#[cfg(test)]
mod tests {
    use super::{slide, Change};
    use slint::{Model as _, VecModel};

    #[test]
    fn slide_moves_the_window_and_keeps_common_rows() {
        let model = VecModel::<usize>::default();
        let mut old = 0..0;
        // Alle Übergänge zwischen Ausschnitten: Inhalt stimmt, gemeinsame Einträge werden beim Scrollen nicht neu gebaut.
        for new in [0..5, 2..8, 0..6, 6..9, 1..9, 3..5, 0..12, 12..12, 4..7] {
            let mut made = Vec::new();
            slide(&model, old.clone(), new.clone(), Change::Scroll, |index| {
                made.push(index);
                index
            });
            assert_eq!(model.iter().collect::<Vec<_>>(), new.clone().collect::<Vec<_>>(), "{old:?} -> {new:?}");
            if old.start < new.end && new.start < old.end {
                assert!(made.iter().all(|index| !old.contains(index)), "{old:?} -> {new:?}: {made:?}");
            }
            old = new;
        }
        slide(&model, old.clone(), old.clone(), Change::Update, |index| index * 10);
        assert_eq!(model.iter().collect::<Vec<_>>(), [40, 50, 60]);
        slide(&model, old, 4..6, Change::Reset, |index| index);
        assert_eq!(model.iter().collect::<Vec<_>>(), [4, 5]);
    }

    #[test]
    fn after_a_deleted_photo_comes_the_next_one() {
        let next = |gone: i64, left: &[i64]| super::next_to(&[1, 2, 3, 4], gone, |id| left.contains(&id));
        assert_eq!(next(2, &[1, 3, 4]), Some((3, 1)));
        // Videos und ebenfalls gelöschte Fotos überspringen
        assert_eq!(next(2, &[1, 4]), Some((4, 1)));
        // Am Ende zurück zum vorigen
        assert_eq!(next(4, &[1, 2, 3]), Some((3, -1)));
        assert_eq!(next(3, &[1]), Some((1, -1)));
        assert_eq!(next(3, &[]), None);
        assert_eq!(next(9, &[1, 2]), None);
    }

    #[test]
    fn count_label_names_photos_and_videos() {
        assert_eq!(super::count_label(0, 0), "0 Fotos");
        assert_eq!(super::count_label(1, 0), "1 Foto");
        assert_eq!(super::count_label(0, 1), "1 Video");
        assert_eq!(super::count_label(64_073, 1_204), "64.073 Fotos, 1.204 Videos");
        assert_eq!(super::count_label(1_000_000, 12), "1.000.000 Fotos, 12 Videos");
    }

    #[test]
    fn format_duration_uses_minutes_and_hours() {
        assert_eq!(super::format_duration(2.6), "0:03");
        assert_eq!(super::format_duration(754.0), "12:34");
        assert_eq!(super::format_duration(3723.0), "1:02:03");
    }
}
