//! NAS (BCC Foto-API) in der Oberfläche: Anmeldung, Abgleich im Hintergrund,
//! Vorschaubilder für Medien, die nur auf dem NAS liegen, und Hochladen.
//!
//! Die App funktioniert ohne NAS normal weiter; ist es nicht erreichbar, zeigt die
//! Seitenleiste „OFFLINE“ und die zuletzt abgeglichene Bibliothek bleibt sichtbar.

use std::{
    collections::{HashMap, HashSet},
    path::{Path, PathBuf},
    sync::{
        atomic::{AtomicBool, Ordering},
        mpsc, Arc, Mutex, RwLock,
    },
    time::{Duration, SystemTime},
};

use anyhow::{Context, Result};
use chrono::{DateTime, FixedOffset, Local, TimeZone};
use media_sorter_lib::{
    catalog::{self, Catalog, MediaId, MediaItem},
    nas::{self, Client, NasMedia},
    scanner::{GpsLocation, MediaKind, MediaRecord},
};
use slint::{ComponentHandle, Model as _, ModelRc, VecModel};

use super::{
    loader::{Job, JobKind},
    organize::Write,
    tasks, with_controller, Controller,
};
use crate::{AlbumItem, Library, Nas, Organize};

/// Angemeldeter Client (für Abgleich, Vorschaubilder, Upload in anderen Threads).
static CLIENT: RwLock<Option<Client>> = RwLock::new(None);
/// Letzter Versuch scheiterte am Netz: Vorschaubilder nicht erst laden (Zeitüberschreitung je Bild).
static OFFLINE: AtomicBool = AtomicBool::new(false);
/// NAS-ids, deren Original gerade geladen wird.
static LOADING: Mutex<Option<HashSet<i64>>> = Mutex::new(None);
/// NAS-Favoriten beim letzten Abgleich (um Änderungen auf lokale Kopien zu übertragen).
static FAVORITES: Mutex<Option<HashMap<i64, bool>>> = Mutex::new(None);
/// Zuletzt auf dem NAS gelöschte Pfade (für „Rückgängig“).
static UNDO: Mutex<Vec<i64>> = Mutex::new(Vec::new());
const SYNC_INTERVAL: Duration = Duration::from_secs(300);
const URL_SETTING: &str = "nas.url";
const USER_SETTING: &str = "nas.user";
const THUMB_SIZE: u32 = 512;
const PREVIEW_SIZE: u32 = 2048;
/// Erster Buchstabe des Namens (groß) für das Profilbild.
fn initial(name: &str) -> String {
    name.trim().chars().next().map(|c| c.to_uppercase().collect()).unwrap_or_default()
}

/// Text bei fehlender Verbindung zum NAS (Vorgabe docs/design.md).
pub(super) const OFFLINE_TEXT: &str = "Server nicht erreichbar – zuhause im WLAN oder mit eingeschaltetem VPN in der BCC-App versuchen.";

pub(super) fn client() -> Option<Client> {
    CLIENT.read().ok()?.clone()
}

fn set_client(client: Option<Client>) {
    if let Ok(mut slot) = CLIENT.write() {
        *slot = client;
    }
}

fn new_client(url: &str) -> Result<Client> {
    let ca = nas::ca_path().into_iter().chain(nas::shipped_ca()).find_map(|path| std::fs::read(path).ok());
    Client::new(url, ca.as_deref())
}

fn ui(f: impl FnOnce(&Controller) + Send + 'static) {
    let _ = slint::invoke_from_event_loop(move || with_controller(|c| f(c)));
}

/// Verbindungszustand nach einem Abgleich.
#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub(super) enum Link {
    LoggedOut,
    Connecting,
    Online,
    Offline,
    /// Erreichbar, aber TLS/Zertifikat passt nicht.
    Certificate,
    Expired,
    /// Angemeldet, aber dieser PC hat den BCC-Schlüssel noch nicht.
    Locked,
    Failed,
}

/// Hintergrund-Thread „nas“: gleicht beim Start, nach `trigger` und alle 5 min ab.
pub(super) struct NasSync {
    sender: Option<mpsc::Sender<()>>,
}

impl NasSync {
    pub fn start() -> Self {
        let (sender, receiver) = mpsc::channel::<()>();
        let spawned = std::thread::Builder::new().name("nas".into()).spawn(move || {
            let catalog = match tasks::open_catalog() {
                Ok(catalog) => catalog,
                Err(error) => {
                    eprintln!("NAS-Abgleich nicht verfügbar: {error:#}");
                    return;
                }
            };
            // Startsignal kommt aus `nas_init`, wenn Token und Zertifikat geladen sind.
            if receiver.recv().is_err() {
                return;
            }
            // Erst die zuletzt abgeglichene Bibliothek zeigen, dann übers Netz abgleichen.
            if client().is_some() {
                deliver(&catalog, Link::Connecting, String::new());
            }
            loop {
                round(&catalog);
                match receiver.recv_timeout(SYNC_INTERVAL) {
                    Ok(()) | Err(mpsc::RecvTimeoutError::Timeout) => while receiver.try_recv().is_ok() {},
                    Err(mpsc::RecvTimeoutError::Disconnected) => return,
                }
            }
        });
        Self { sender: spawned.ok().map(|_| sender) }
    }

    pub fn trigger(&self) {
        if let Some(sender) = &self.sender {
            let _ = sender.send(());
        }
    }
}

/// NAS-Album: (id, Name, NAS-ids der Medien).
pub(super) type NasAlbum = (i64, String, Vec<i64>);

fn deliver(catalog: &Catalog, link: Link, detail: String) {
    let items = Arc::new(catalog.nas_media().unwrap_or_default());
    let albums: Vec<NasAlbum> = catalog
        .setting(nas::ALBUMS_SETTING)
        .ok()
        .flatten()
        .and_then(|json| serde_json::from_str(&json).ok())
        .unwrap_or_default();
    ui(move |c| c.nas_synced(items, albums, link, &detail));
}

/// Lädt Alben samt Inhalt und speichert sie im Katalog.
// shortcut: lädt bei jedem Abgleich alle Alben neu statt nur bei geändertem `updated`; reicht für wenige Alben.
fn sync_albums(client: &Client, catalog: &Catalog) -> Result<()> {
    let mut albums: Vec<NasAlbum> = Vec::new();
    for album in client.albums()? {
        albums.push((album.id, album.name, client.album_items(album.id)?));
    }
    catalog.set_setting(nas::ALBUMS_SETTING, &serde_json::to_string(&albums)?)
}

fn round(catalog: &Catalog) {
    let Some(client) = client() else {
        ui(|c| c.nas_status(Link::LoggedOut, ""));
        return;
    };
    ui(|c| c.nas_busy(true));
    let (link, detail) = match client.sync(catalog) {
        Ok(_) => {
            if let Err(error) = sync_albums(&client, catalog) {
                eprintln!("NAS-Alben: {error:#}");
            }
            (Link::Online, String::new())
        }
        Err(error) if nas::is_auth_error(&error) => {
            nas::delete_token();
            set_client(None);
            (Link::Expired, String::new())
        }
        Err(error) if media_sorter_lib::store::is_locked(&error) => (Link::Locked, format!("{error}")),
        Err(error) if nas::is_tls_error(&error) => (Link::Certificate, format!("{error:#}")),
        Err(error) if nas::is_offline(&error) => (Link::Offline, String::new()),
        Err(error) => (Link::Failed, format!("{error:#}")),
    };
    // Auch bei TLS-Fehlern keine Vorschaubilder einzeln anfragen.
    OFFLINE.store(matches!(link, Link::Offline | Link::Certificate), Ordering::Relaxed);
    deliver(catalog, link, detail);
    prune_cache();
}

fn unlock_info(text: String, code: Option<String>) {
    ui(move |c| {
        if let Some(window) = c.window() {
            let g = window.global::<Nas>();
            g.set_unlock_info(text.into());
            if let Some(code) = code {
                g.set_pair_code(code.into());
            }
        }
    });
}

static PAIRING_RUN: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(0);

/// Zeigt einen Kopplungscode und wartet (höchstens 10 min) auf die Freigabe in der BCC-App.
fn start_pairing() {
    let Some(client) = client() else { return };
    let run = PAIRING_RUN.fetch_add(1, Ordering::SeqCst) + 1;
    unlock_info("Code wird erstellt …".into(), Some(String::new()));
    std::thread::spawn(move || {
        let pairing = match media_sorter_lib::store::start_pairing(&client) {
            Ok(p) => p,
            Err(error) => return unlock_info(format!("{error:#}"), None),
        };
        let shown = format!("{} {}", &pairing.code[..pairing.code.len().min(4)], &pairing.code[pairing.code.len().min(4)..]);
        unlock_info("Wartet auf die Freigabe in der BCC-App … (der Code gilt 10 Minuten)".into(), Some(shown));
        let until = std::time::Instant::now() + Duration::from_secs(600);
        while std::time::Instant::now() < until && PAIRING_RUN.load(Ordering::SeqCst) == run {
            std::thread::sleep(Duration::from_millis(2500));
            match media_sorter_lib::store::poll_pairing(&client, &pairing) {
                Ok(true) => return unlocked(&client),
                Ok(false) => {}
                Err(error) if media_sorter_lib::store::is_locked(&error) => return unlock_info(format!("{error}"), None),
                Err(_) => {} // kurz kein Netz: weiter warten
            }
        }
        if PAIRING_RUN.load(Ordering::SeqCst) == run {
            unlock_info("Der Code ist abgelaufen – bitte einen neuen anzeigen.".into(), Some(String::new()));
        }
    });
}

fn unlock_with_code(code: String) {
    let Some(client) = client() else { return };
    PAIRING_RUN.fetch_add(1, Ordering::SeqCst);
    unlock_info("Prüfe den Code …".into(), None);
    std::thread::spawn(move || match media_sorter_lib::store::unlock_with_code(&client, &code) {
        Ok(()) => unlocked(&client),
        Err(error) if media_sorter_lib::store::is_locked(&error) => unlock_info(format!("{error}"), None),
        Err(error) => unlock_info(format!("{error:#}"), None),
    });
}

fn unlocked(client: &Client) {
    client.reset_store();
    unlock_info(String::new(), Some(String::new()));
    ui(|c| {
        if let Some(window) = c.window() {
            window.global::<Nas>().set_recovery("".into());
        }
        c.nas_sync.trigger();
    });
}

fn prune_cache() {
    if let Some(dir) = nas::cache_dir() {
        nas::prune_cache(&dir, nas::CACHE_LIMIT);
    }
}

/// Bild eines Mediums, das nur auf dem NAS liegt (ID < 0). Großansicht: liegt das Original
/// (`original`) im Cache, dieses; sonst sofort die 2048-px-Vorschau und das Original im Hintergrund.
pub(super) fn fetch_thumb(id: MediaId, preview: bool, original: &Path) -> Result<PathBuf, String> {
    if !preview {
        return fetch_server_thumb(id, false);
    }
    if original.is_file() {
        // Für die Cache-Grenze (älteste mtime zuerst raus) als „zuletzt benutzt“ markieren.
        let _ = std::fs::File::options().write(true).open(original).and_then(|file| file.set_modified(SystemTime::now()));
        return Ok(original.to_path_buf());
    }
    let thumb = fetch_server_thumb(id, true)?;
    load_original(id, original.to_path_buf());
    Ok(thumb)
}

/// Lädt das Original im Hintergrund; danach wird die Großansicht neu berechnet.
fn load_original(id: MediaId, path: PathBuf) {
    if OFFLINE.load(Ordering::Relaxed) {
        return;
    }
    let Some(client) = client() else { return };
    let started = LOADING.lock().is_ok_and(|mut loading| loading.get_or_insert_with(HashSet::new).insert(id));
    if !started {
        return;
    }
    std::thread::spawn(move || {
        let result = client.file(-id, &path);
        if let Ok(mut loading) = LOADING.lock() {
            loading.get_or_insert_with(HashSet::new).remove(&id);
        }
        match result {
            Ok(()) => {
                prune_cache();
                ui(move |c| c.nas_original_loaded(id));
            }
            Err(error) => eprintln!("NAS-Original {}: {error:#}", -id),
        }
    });
}

fn fetch_server_thumb(id: MediaId, preview: bool) -> Result<PathBuf, String> {
    let nas_id = -id;
    let size = if preview { PREVIEW_SIZE } else { THUMB_SIZE };
    let path = nas::cache_dir().ok_or("Kein Cache-Ordner")?.join("thumbs").join(format!("{nas_id}-{size}.jpg"));
    if path.is_file() {
        return Ok(path);
    }
    if OFFLINE.load(Ordering::Relaxed) {
        return Err("NAS offline".to_owned());
    }
    let client = client().ok_or("Nicht am NAS angemeldet")?;
    client.thumb(nas_id, size, &path).map_err(|error| {
        if nas::is_offline(&error) {
            OFFLINE.store(true, Ordering::Relaxed);
        }
        format!("NAS-Vorschau {nas_id}: {error:#}")
    })?;
    Ok(path)
}

/// NAS-Eintrag als Medium der Bibliothek (ID = −NAS-id, kein Ordner, nicht bearbeitbar).
pub(super) fn media_item(media: &NasMedia) -> MediaItem {
    let path = nas::cache_dir().unwrap_or_default().join("files").join(media.id.to_string()).join(nas::safe_name(&media.name));
    let offset = media.tz.as_deref().and_then(|tz| tz.parse::<FixedOffset>().ok());
    let local = media.taken.and_then(|ts| DateTime::from_timestamp(ts, 0)).map(|utc| match offset {
        Some(offset) => utc.with_timezone(&offset).naive_local(),
        None => utc.with_timezone(&Local).naive_local(),
    });
    let record = MediaRecord {
        path: path.clone(),
        kind: if media.kind == "video" { MediaKind::Video } else { MediaKind::Image },
        size_bytes: media.size,
        modified_at: DateTime::from_timestamp(media.mtime, 0),
        captured_at: local.map(|date| date.format("%Y-%m-%dT%H:%M:%S").to_string()),
        capture_offset: media.tz.clone(),
        location: media.lat.zip(media.lon).map(|(latitude, longitude)| GpsLocation { latitude, longitude }),
        camera_make: None,
        camera_model: media.camera.clone(),
        camera_settings: Vec::new(),
        width: media.width,
        height: media.height,
        duration_secs: media.duration,
    };
    let taken = catalog::taken(&record);
    MediaItem {
        id: -media.id,
        path,
        folder_id: -1,
        taken_ts: taken.map(|(ts, _)| ts),
        taken_src: taken.map(|(_, src)| src.to_owned()),
        record,
        rating: 0,
        favorite: media.favorite,
        caption: String::new(),
        place: None,
        country: None,
        tags: Vec::new(),
        albums: Vec::new(),
        persons: Vec::new(),
        face_count: 0,
        content_hash: None,
        phash: None,
        edit_json: None,
        xmp_mtime: None,
        faces_done: true,
        semantic_done: true,
        geo_done: true,
        added_at: media.added,
    }
}

/// Naive Ortszeit-Sekunden (wie `MediaItem::taken_ts`) → Unix-Sekunden.
pub(super) fn local_to_unix(naive_secs: i64) -> i64 {
    DateTime::from_timestamp(naive_secs, 0)
        .and_then(|date| Local.from_local_datetime(&date.naive_utc()).earliest())
        .map_or(naive_secs, |date| date.timestamp())
}

pub(super) fn connect(window: &crate::MainWindow) {
    let ui = window.global::<Nas>();
    ui.on_url_edited(|url| with_controller(|c| c.nas_url_edited(&url)));
    ui.on_pick_ca(|| with_controller(|c| c.nas_pick_ca()));
    ui.on_open_login(|| {
        with_controller(|c| {
            if let Some(window) = c.window() {
                window.global::<Nas>().set_login_error("".into());
                window.global::<Organize>().set_dialog(14);
                window.invoke_focus_dialog();
            }
        })
    });
    ui.on_login(|| with_controller(|c| c.nas_login()));
    ui.on_logout(|| with_controller(|c| c.nas_logout()));
    ui.on_sync_now(|| with_controller(|c| c.nas_sync.trigger()));
    ui.on_start_pairing(start_pairing);
    ui.on_unlock_with_code(|code| unlock_with_code(code.to_string()));
    ui.on_clear_cache(|| {
        std::thread::spawn(|| {
            let freed = nas::cache_dir().map_or(0, |dir| nas::prune_cache(&dir, 0));
            self::ui(move |c| {
                if let Some(window) = c.window() {
                    let text = format!("Zwischenspeicher geleert ({} MB frei).", freed / 1_000_000);
                    window.global::<Nas>().set_status(text.into());
                }
            });
        });
    });
    ui.on_undo_delete(|| with_controller(|c| c.nas_undo_delete()));
    ui.on_gallery_changed(|gallery| {
        with_controller(|c| {
            if let Some(catalog) = &c.catalog {
                let _ = catalog.set_setting(nas::UPLOAD_TARGET_SETTING, if gallery { "gallery" } else { "files" });
            }
        })
    });
    ui.on_upload_selection(|| with_controller(|c| c.nas_upload(c.targets())));
    ui.on_save_selection(|| with_controller(|c| c.nas_save(c.all_targets())));
    ui.on_upload_pending(|| {
        with_controller(|c| {
            let ids = c.state.borrow().model.not_uploaded();
            c.nas_upload(ids)
        })
    });
}

impl Controller {
    /// Beim Start: Adresse, Zertifikat und gespeichertes Token laden (ohne Netz).
    pub(super) fn nas_init(&self) {
        let setting = |key: &str| self.catalog.as_ref().and_then(|c| c.setting(key).ok().flatten());
        let url = setting(URL_SETTING).unwrap_or_else(|| nas::DEFAULT_URL.to_owned());
        let user = setting(USER_SETTING).unwrap_or_default();
        if let Some(token) = nas::load_token() {
            match new_client(&url) {
                Ok(client) => set_client(Some(client.with_token(Some(token)).with_device(nas::load_family_device()))),
                Err(error) => eprintln!("NAS: {error:#}"),
            }
        }
        if let Some(window) = self.window() {
            let ui = window.global::<Nas>();
            ui.set_url(url.into());
            ui.set_login_name(user.clone().into());
            ui.set_initial(initial(&user).into());
            ui.set_user(user.into());
            ui.set_ca_label(ca_label().into());
            ui.set_gallery(setting(nas::UPLOAD_TARGET_SETTING).as_deref() != Some("files"));
            ui.set_device(client().is_some_and(|c| c.device().is_some()));
        }
        self.nas_status(if client().is_some() { Link::Connecting } else { Link::LoggedOut }, "");
        self.nas_sync.trigger();
    }

    pub(super) fn nas_busy(&self, busy: bool) {
        if let Some(window) = self.window() {
            window.global::<Nas>().set_busy(busy);
        }
    }

    pub(super) fn nas_status(&self, link: Link, detail: &str) {
        let Some(window) = self.window() else { return };
        let ui = window.global::<Nas>();
        let user = ui.get_user();
        ui.set_busy(false);
        ui.set_logged_in(!matches!(link, Link::LoggedOut | Link::Expired));
        ui.set_online(matches!(link, Link::Online | Link::Connecting));
        ui.set_locked(link == Link::Locked);
        let text = match link {
            Link::LoggedOut => "Nicht angemeldet. Die App funktioniert auch ohne NAS.".to_owned(),
            Link::Connecting => format!("Verbinde als {user} …"),
            Link::Online => format!("Angemeldet als {user} · {} Medien auf dem NAS", ui.get_count()),
            Link::Offline => OFFLINE_TEXT.to_owned(),
            Link::Certificate => format!(
                "Zertifikat passt nicht (sichere Verbindung abgelehnt) – „Zertifikat …“ und Adresse prüfen. {detail}"
            ),
            Link::Expired => "Anmeldung abgelaufen – bitte neu anmelden.".to_owned(),
            Link::Locked => format!("Angemeldet als {user}. {detail}"),
            Link::Failed => detail.to_owned(),
        };
        ui.set_status(text.into());
    }

    pub(super) fn nas_synced(&self, items: Arc<Vec<NasMedia>>, albums: Vec<NasAlbum>, link: Link, detail: &str) {
        let count = items.len();
        let rows: Vec<AlbumItem> = albums
            .iter()
            .map(|(id, name, ids)| AlbumItem { id: *id as i32, name: name.into(), count: ids.len() as i32 })
            .collect();
        let changes = FAVORITES.lock().map_or_else(
            |_| Vec::new(),
            |mut previous| {
                let changes = favorite_changes(previous.get_or_insert_with(HashMap::new), &items);
                *previous = Some(items.iter().map(|media| (media.id, media.favorite)).collect());
                changes
            },
        );
        {
            let mut state = self.state.borrow_mut();
            // auch ein leeres NAS ist „verbunden“: dann fehlt alles (z. B. neues Familiengerät)
            state.model.set_nas_connected(items, link == Link::Online);
            state.nas_albums = albums;
        }
        self.nas_favorites_to_local(&changes);
        if let Some(window) = self.window() {
            let ui = window.global::<Nas>();
            ui.set_count(count as i32);
            if ui.get_albums().iter().ne(rows.iter().cloned()) {
                ui.set_albums(ModelRc::new(VecModel::from(rows)));
            }
        }
        self.nas_status(link, detail);
        self.model_changed();
    }

    /// Auf dem NAS geänderte Favoriten auch an lokalen Kopien (BEIDE) setzen.
    fn nas_favorites_to_local(&self, changes: &[(i64, bool)]) {
        for favorite in [true, false] {
            let nas_ids: Vec<i64> = changes.iter().filter(|change| change.1 == favorite).map(|change| change.0).collect();
            if nas_ids.is_empty() {
                continue;
            }
            let ids: Vec<MediaId> = {
                let state = self.state.borrow();
                state
                    .model
                    .items_of_nas(&nas_ids)
                    .into_iter()
                    .filter(|&id| id >= 0)
                    .filter(|&id| {
                        state.model.index_of(id).and_then(|i| state.model.item(i)).is_some_and(|item| item.media.favorite != favorite)
                    })
                    .collect()
            };
            self.edit(&ids, Write::Favorite(ids.clone(), favorite), |media| media.favorite = favorite);
        }
    }

    /// Original eines NAS-Bildes ist im Cache: Großansicht daraus neu berechnen (Vorschau bleibt bis dahin).
    fn nas_original_loaded(&self, id: MediaId) {
        let mut state = self.state.borrow_mut();
        // Nicht (mehr) in der Großansicht gebraucht: wird beim nächsten Öffnen direkt aus dem Original geladen.
        if !state.pending_previews.contains(&id) && !state.previews.contains(id) {
            return;
        }
        let Some(item) = state.model.index_of(id).and_then(|index| state.model.item(index)) else { return };
        let job = Job { kind: JobKind::Preview, id, path: item.media.path.clone(), edits: super::loader::edits_of(item) };
        state.pending_previews.insert(id);
        self.loader.push(job, 0);
    }

    fn nas_save_url(&self, url: &str) {
        if let Some(catalog) = &self.catalog {
            let _ = catalog.set_setting(URL_SETTING, url.trim());
        }
    }

    /// Neue Adresse sofort übernehmen; das Token bleibt (ist es dort ungültig → „Anmeldung abgelaufen“).
    fn nas_url_edited(&self, url: &str) {
        self.nas_save_url(url);
        let Some(old) = client() else { return };
        let text = match new_client(url) {
            Ok(fresh) => {
                set_client(Some(fresh.with_token(old.token().map(str::to_owned)).with_device(old.device().cloned())));
                OFFLINE.store(false, Ordering::Relaxed);
                "Adresse geändert – „Abgleichen“ verbindet neu (Anmeldung bleibt, solange sie gültig ist)."
                    .to_owned()
            }
            // Ungültige Eingabe (z. B. mitten im Tippen): alter Client bleibt aktiv.
            Err(error) => format!("Adresse noch nicht gültig: {error:#}"),
        };
        if let Some(window) = self.window() {
            window.global::<Nas>().set_status(text.into());
        }
    }

    fn nas_pick_ca(&self) {
        // Der Harness öffnet keine echten Fenster.
        if std::env::var_os("MS_HARNESS").is_some() {
            return;
        }
        std::thread::spawn(|| {
            let picked = rfd::FileDialog::new()
                .set_title("BCC-Root-Zertifikat wählen (bcc-root-ca.crt)")
                .add_filter("Zertifikat", &["crt", "pem", "cer"])
                .pick_file();
            let Some(file) = picked else { return };
            let result = install_ca(&file);
            ui(move |c| match result {
                Ok(()) => {
                    let Some(window) = c.window() else { return };
                    let ui = window.global::<Nas>();
                    ui.set_ca_label(ca_label().into());
                    // Angemeldeter Client übernimmt die neue CA.
                    if let Some(old) = client() {
                        if let Ok(fresh) = new_client(ui.get_url().trim()) {
                            set_client(Some(fresh.with_token(old.token().map(str::to_owned)).with_device(old.device().cloned())));
                            OFFLINE.store(false, Ordering::Relaxed);
                            c.nas_sync.trigger();
                        }
                    }
                }
                Err(error) => c.set_error(&format!("{error:#}")),
            });
        });
    }

    fn nas_login(&self) {
        let Some(window) = self.window() else { return };
        let ui = window.global::<Nas>();
        if ui.get_busy() {
            return;
        }
        let name = ui.get_login_name().trim().to_owned();
        let pin = ui.get_pin().to_string();
        // PIN sofort aus der Oberfläche entfernen; sie lebt nur noch im Login-Thread.
        ui.set_pin("".into());
        let url = ui.get_url().trim().to_owned();
        self.nas_save_url(&url);
        ui.set_busy(true);
        ui.set_login_error("".into());
        std::thread::spawn(move || {
            let result = new_client(&url).and_then(|mut client| {
                let user = client.login(&name, &pin)?;
                nas::save_token(client.token().unwrap_or_default())?;
                Ok((client, user))
            });
            drop(pin);
            ui_login(name, result);
        });
    }

    fn nas_logout(&self) {
        let client = client();
        set_client(None);
        nas::delete_token();
        // Der Schlüssel öffnet alle Dateien der Person: Er bleibt nicht auf einem PC, von dem sie sich abgemeldet hat.
        media_sorter_lib::store::forget_key();
        if let Some(catalog) = &self.catalog {
            let _ = catalog.nas_reset();
        }
        if let Some(mut client) = client {
            // Server-Token entwerten; offline egal.
            std::thread::spawn(move || {
                let _ = client.logout();
            });
        }
        self.nas_synced(Arc::new(Vec::new()), Vec::new(), Link::LoggedOut, "");
    }

    /// Favorit auf dem NAS: sofort im Speicher, dann per API; bei Erfolg in den Katalog,
    /// sonst Fehler zeigen und per Abgleich auf den Serverstand zurück.
    pub(super) fn nas_set_favorite(&self, ids: Vec<i64>, favorite: bool) {
        let Some(client) = client() else { return };
        let changed = self.state.borrow_mut().model.set_nas_favorite(&ids, favorite);
        self.model_changed();
        std::thread::spawn(move || {
            let result = client.set_favorite(&ids, favorite);
            ui(move |c| match result {
                Ok(()) => {
                    if let Some(catalog) = &c.catalog {
                        let _ = catalog.nas_apply(&[], &changed);
                    }
                }
                Err(error) => {
                    c.set_error(&format!("NAS-Favorit nicht gespeichert: {error:#}"));
                    c.nas_sync.trigger();
                }
            });
        });
    }

    /// Auf dem NAS gelöscht (Katalog schon aktualisiert): sofort aus der Ansicht, „Rückgängig“ anbieten.
    pub(super) fn nas_deleted(&self, nas_ids: Vec<i64>) {
        self.state.borrow_mut().model.drop_nas(&nas_ids);
        self.model_changed();
        let gone = nas_ids.len() as i32;
        let text = format!("{} auf dem NAS gelöscht", if nas_ids.len() == 1 { "1 Datei".to_owned() } else { format!("{} Dateien", nas_ids.len()) });
        if let Ok(mut undo) = UNDO.lock() {
            *undo = nas_ids;
        }
        if let Some(window) = self.window() {
            let ui = window.global::<Nas>();
            ui.set_undo_text(text.into());
            ui.set_count((ui.get_count() - gone).max(0));
        }
    }

    /// „Rückgängig“: zuletzt gelöschte Einträge aus dem NAS-Papierkorb zurückholen, dann abgleichen.
    fn nas_undo_delete(&self) {
        let nas_ids = UNDO.lock().map(|mut undo| std::mem::take(&mut *undo)).unwrap_or_default();
        if let Some(window) = self.window() {
            window.global::<Nas>().set_undo_text("".into());
        }
        if nas_ids.is_empty() {
            return;
        }
        let Some(client) = client() else {
            self.set_error("Nicht am NAS angemeldet (Einstellungen → NAS).");
            return;
        };
        std::thread::spawn(move || {
            let result = client.restore(&nas_ids);
            ui(move |c| {
                match result {
                    Ok(restored) => {
                        // Wiederhergestellte Einträge sicher zurückholen: nächster Abgleich ab Anfang.
                        if let Some(catalog) = &c.catalog {
                            let _ = catalog.set_setting(nas::CURSOR_SETTING, "0");
                        }
                        if let Some(window) = c.window() {
                            let text = format!("{restored} von {} aus dem NAS-Papierkorb wiederhergestellt", nas_ids.len());
                            window.global::<Library>().set_notice(text.into());
                        }
                    }
                    Err(error) => c.set_error(&format!("Wiederherstellen auf dem NAS fehlgeschlagen: {error:#}")),
                }
                c.nas_sync.trigger();
            });
        });
    }

    /// Video, das nur auf dem NAS liegt: Original in den Cache laden, dann öffnen.
    pub(super) fn nas_open_video(&self, id: MediaId, path: PathBuf) {
        if !path.is_file() {
            let Some(client) = client() else {
                self.set_error("Nicht am NAS angemeldet (Einstellungen → NAS).");
                return;
            };
            if let Some(window) = self.window() {
                window.global::<Library>().set_notice("Lade Original vom NAS …".into());
            }
            std::thread::spawn(move || {
                let result = client
                    .file(-id, &path)
                    .map_err(|error| format!("Original vom NAS nicht geladen: {error:#}"))
                    .and_then(|()| media_sorter_lib::open_video(&path));
                if let Err(error) = result {
                    ui(move |c| c.set_error(&error));
                }
            });
            return;
        }
        if let Err(error) = media_sorter_lib::open_video(&path) {
            self.set_error(&error);
        }
    }

    /// „Auf Gerät speichern“: NAS-only-Medien in die Bibliothek (`JJJJ/MM/TT` im ersten Ordner).
    /// Nach Einlesen und Prüfsumme werden sie zu BEIDE.
    pub(super) fn nas_save(&self, ids: Vec<MediaId>) {
        let (items, root) = {
            let state = self.state.borrow();
            let items: Vec<(i64, String, i64, i64)> = ids
                .iter()
                .filter(|&&id| id < 0)
                .filter_map(|&id| state.model.index_of(id).and_then(|index| state.model.item(index)))
                .map(|item| {
                    let mtime = item.media.record.modified_at.map_or(0, |date| date.timestamp());
                    (-item.media.id, item.media.file_name(), item.media.taken_ts.unwrap_or(mtime), mtime)
                })
                .collect();
            // shortcut: immer der erste überwachte Ordner; bei mehreren evtl. Zielwahl anbieten.
            (items, state.roots.first().map(|root| root.path.clone()))
        };
        if items.is_empty() {
            if let Some(window) = self.window() {
                window.global::<Library>().set_notice("Die Auswahl liegt schon auf diesem Gerät.".into());
            }
            return;
        }
        let Some(root) = root else {
            self.set_error("Erst einen Ordner zur Bibliothek hinzufügen (Strg+O).");
            return;
        };
        if client().is_none() {
            self.set_error("Nicht am NAS angemeldet (Einstellungen → NAS).");
            return;
        }
        self.files.save_from_nas(items, root);
    }

    /// Lädt lokale Medien hoch (NAS-Einträge werden übersprungen, vorhandene per `/exists`).
    pub(super) fn nas_upload(&self, ids: Vec<MediaId>) {
        let items: Vec<(PathBuf, Option<String>, i64)> = {
            let state = self.state.borrow();
            ids.iter()
                .filter(|&&id| id >= 0)
                .filter_map(|&id| state.model.index_of(id).and_then(|index| state.model.item(index)))
                .map(|item| {
                    // Ohne Aufnahmedatum: Änderungszeit der Datei (als naive Ortszeit wie `taken_ts`).
                    let mtime = item.media.record.modified_at.map_or(0, |date| date.with_timezone(&Local).naive_local().and_utc().timestamp());
                    (item.media.path.clone(), item.media.content_hash.clone(), item.media.taken_ts.unwrap_or(mtime))
                })
                .collect()
        };
        if items.is_empty() {
            return;
        }
        if client().is_none() {
            self.set_error("Nicht am NAS angemeldet (Einstellungen → NAS).");
            return;
        }
        self.files.upload(items);
    }
}

fn ui_login(name: String, result: Result<(Client, String)>) {
    ui(move |c| {
        let Some(window) = c.window() else { return };
        let ui = window.global::<Nas>();
        ui.set_busy(false);
        match result {
            Ok((client, user)) => {
                if let Some(catalog) = &c.catalog {
                    // Anderes Konto: Bibliothek neu abgleichen.
                    if catalog.setting(USER_SETTING).ok().flatten().as_deref() != Some(name.as_str()) {
                        let _ = catalog.nas_reset();
                    }
                    let _ = catalog.set_setting(USER_SETTING, &name);
                }
                ui.set_device(client.device().is_some());
                set_client(Some(client));
                OFFLINE.store(false, Ordering::Relaxed);
                ui.set_initial(initial(&user).into());
                ui.set_user(user.into());
                window.global::<Organize>().set_dialog(13);
                c.nas_status(Link::Connecting, "");
                c.nas_sync.trigger();
            }
            Err(error) => {
                let text = if nas::is_tls_error(&error) {
                    format!("Zertifikat passt nicht (sichere Verbindung abgelehnt): {error:#}")
                } else if nas::is_offline(&error) {
                    OFFLINE_TEXT.to_owned()
                } else {
                    format!("{error:#}")
                };
                ui.set_login_error(text.into());
            }
        }
    });
}

/// NAS-Favoriten, die sich seit `previous` geändert haben; unbekannte Einträge nur, wenn Favorit.
fn favorite_changes(previous: &HashMap<i64, bool>, items: &[NasMedia]) -> Vec<(i64, bool)> {
    items
        .iter()
        .filter(|media| previous.get(&media.id).map_or(media.favorite, |&was| was != media.favorite))
        .map(|media| (media.id, media.favorite))
        .collect()
}

fn ca_label() -> String {
    match nas::ca_path() {
        Some(path) if path.is_file() => "bcc-root-ca.crt (gespeichert)".to_owned(),
        _ if nas::shipped_ca().is_some() => "bcc-root-ca.crt (mitgeliefert)".to_owned(),
        _ => String::new(),
    }
}

/// Prüft und kopiert die gewählte CA in den Datenordner.
fn install_ca(file: &std::path::Path) -> Result<()> {
    let pem = std::fs::read(file).with_context(|| format!("{} konnte nicht gelesen werden", file.display()))?;
    nas::parse_ca(&pem)?;
    let target = nas::ca_path().context("Kein Datenordner")?;
    if let Some(parent) = target.parent() {
        std::fs::create_dir_all(parent)?;
    }
    std::fs::write(&target, &pem)?;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn nas_media_becomes_negative_dated_item() {
        let media = NasMedia {
            id: 4711,
            name: "PXL.jpg".into(),
            kind: "image".into(),
            taken: Some(1_765_831_735),
            tz: Some("+01:00".into()),
            lat: Some(50.9),
            lon: Some(7.1),
            ..NasMedia::default()
        };
        let item = media_item(&media);
        assert_eq!(item.id, -4711);
        assert_eq!(item.record.captured_at.as_deref(), Some("2025-12-15T21:48:55"));
        assert!(item.has_gps() && item.content_hash.is_none());
        assert_eq!(item.file_name(), "PXL.jpg");
    }

    #[test]
    fn favorite_changes_only_reports_flips_and_new_favorites() {
        let media = |id, favorite| NasMedia { id, favorite, ..NasMedia::default() };
        let previous = HashMap::from([(1, false), (2, true), (3, true)]);
        let items = [media(1, true), media(2, false), media(3, true), media(4, true), media(5, false)];
        assert_eq!(favorite_changes(&previous, &items), vec![(1, true), (2, false), (4, true)]);
    }
}
