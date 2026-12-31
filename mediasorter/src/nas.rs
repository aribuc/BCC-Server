//! Client für die BCC Foto-API des Heim-NAS (siehe docs/photo-api.md).
//!
//! Sicherheit: HTTPS vertraut ausschließlich der vom Nutzer gewählten BCC-Root-CA
//! (keine System- oder Mozilla-Wurzeln). Unverschlüsseltes HTTP ist nur für
//! 127.0.0.1/localhost erlaubt (Test-Attrappen). Token und PIN werden nie ausgegeben;
//! die PIN wird nicht gespeichert, das Token nur über [`save_token`].

use std::{
    collections::HashSet,
    fmt,
    path::{Path, PathBuf},
    sync::Arc,
    time::Duration,
};

use anyhow::{bail, Context, Result};
use serde::Deserialize;
use serde_json::{json, Value};
use ureq::{
    http::Response,
    tls::{Certificate, PemItem, RootCerts, TlsConfig},
    Agent, Body,
};

use crate::{catalog::Catalog, paths};

/// Basis-URL laut Spezifikation.
pub const DEFAULT_URL: &str = "https://192.168.178.89:8443";
/// Zielordner für Uploads: `Fotos/JJJJ/MM/TT`.
pub const UPLOAD_ROOT: &str = "Fotos";
/// Zielordner in der Galerie (nur über die Foto-API sichtbar): `Galerie/JJJJ/MM`.
pub const GALLERY_ROOT: &str = "Galerie";
/// Einstellungs-Schlüssel des Upload-Ziels: `"files"` = NAS-Ordner, sonst Galerie (Standard).
pub const UPLOAD_TARGET_SETTING: &str = "nas.upload_target";
/// Einstellungs-Schlüssel des Abgleich-Cursors.
pub const CURSOR_SETTING: &str = "nas.cursor";
/// Zuletzt geladene Alben (JSON), damit sie auch offline in der Seitenleiste stehen.
pub const ALBUMS_SETTING: &str = "nas.albums";
const CONNECT_TIMEOUT: Duration = Duration::from_secs(4);
const IO_TIMEOUT: Duration = Duration::from_secs(120);
const JSON_LIMIT: u64 = 64 * 1024 * 1024;

/// Fehlerantwort des Servers (`{"detail": "..."}`); `detail` ist deutsch und anzeigbar.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ApiError {
    pub status: u16,
    pub detail: String,
}

impl fmt::Display for ApiError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "{}", self.detail)
    }
}

impl std::error::Error for ApiError {}

/// 401: Token ungültig → neu anmelden.
pub fn is_auth_error(error: &anyhow::Error) -> bool {
    error.downcast_ref::<ApiError>().is_some_and(|e| e.status == 401)
}

/// Keine Antwort vom Server (Netz, Zeitüberschreitung, TLS) – also „NAS offline“.
pub fn is_offline(error: &anyhow::Error) -> bool {
    error.downcast_ref::<ApiError>().is_none() && error.downcast_ref::<ureq::Error>().is_some()
}

/// Server erreichbar, aber TLS scheitert (falsche/abgelaufene CA, kein HTTPS am Port).
pub fn is_tls_error(error: &anyhow::Error) -> bool {
    match error.downcast_ref::<ureq::Error>() {
        Some(ureq::Error::Tls(_) | ureq::Error::Pem(_) | ureq::Error::TlsRequired) => true,
        // rustls meldet Handshake-Fehler als io::Error(InvalidData).
        Some(ureq::Error::Io(io)) => io.kind() == std::io::ErrorKind::InvalidData,
        Some(other) => other.to_string().starts_with("rustls"),
        None => false,
    }
}

/// `null` vom NAS wie ein fehlendes Feld behandeln (Standardwert).
fn null_default<'de, D: serde::Deserializer<'de>, T: Deserialize<'de> + Default>(d: D) -> Result<T, D::Error> {
    Ok(Option::<T>::deserialize(d)?.unwrap_or_default())
}

/// Eintrag der NAS-Bibliothek (`/library`).
#[derive(Clone, Debug, Default, PartialEq, Deserialize, serde::Serialize)]
#[serde(default)]
pub struct NasMedia {
    #[serde(deserialize_with = "null_default")]
    pub id: i64,
    #[serde(deserialize_with = "null_default")]
    pub path: String,
    #[serde(deserialize_with = "null_default")]
    pub space: String,
    #[serde(deserialize_with = "null_default")]
    pub name: String,
    #[serde(deserialize_with = "null_default")]
    pub size: u64,
    #[serde(deserialize_with = "null_default")]
    pub mtime: i64,
    pub sha256: Option<String>,
    #[serde(deserialize_with = "null_default")]
    pub kind: String,
    #[serde(deserialize_with = "null_default")]
    pub mime: String,
    /// UTC-Sekunden der Aufnahme.
    pub taken: Option<i64>,
    /// z. B. „+01:00“, falls bekannt.
    pub tz: Option<String>,
    pub width: Option<u32>,
    pub height: Option<u32>,
    pub duration: Option<f64>,
    pub lat: Option<f64>,
    pub lon: Option<f64>,
    pub camera: Option<String>,
    #[serde(deserialize_with = "null_default")]
    pub added: i64,
    #[serde(deserialize_with = "null_default")]
    pub favorite: bool,
    #[serde(deserialize_with = "null_default")]
    pub archived: bool,
}

#[derive(Debug, Default, Deserialize)]
#[serde(default)]
pub struct LibraryPage {
    #[serde(deserialize_with = "null_default")]
    pub items: Vec<NasMedia>,
    #[serde(deserialize_with = "null_default")]
    pub removed: Vec<i64>,
    pub cursor: Value,
    #[serde(deserialize_with = "null_default")]
    pub more: bool,
}

#[derive(Debug, Default, Deserialize)]
#[serde(default)]
pub struct Uploaded {
    #[serde(deserialize_with = "null_default")]
    pub path: String,
    #[serde(deserialize_with = "null_default")]
    pub skipped: bool,
    pub id: Option<i64>,
    pub sha256: Option<String>,
}

#[derive(Debug, Default, Deserialize)]
#[serde(default)]
pub struct Album {
    #[serde(deserialize_with = "null_default")]
    pub id: i64,
    #[serde(deserialize_with = "null_default")]
    pub name: String,
    #[serde(deserialize_with = "null_default")]
    pub mine: bool,
    #[serde(deserialize_with = "null_default")]
    pub shared: bool,
    #[serde(deserialize_with = "null_default")]
    pub count: i64,
    pub updated: Value,
}

/// Familiengerät (z. B. der Familien-Laptop): meldet sich wie BCC-Sync an und sieht nur den Familienordner.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct FamilyDevice {
    pub name: String,
    /// Ordner des Geräts, z. B. „Familie/Familien-Laptop“
    pub folder: String,
}

const FAMILY_DEVICE_FILE: &str = "bcc-family-device";

pub fn load_family_device() -> Option<FamilyDevice> {
    let v: Value = serde_json::from_slice(&load_secret(FAMILY_DEVICE_FILE)?).ok()?;
    Some(FamilyDevice { name: v["name"].as_str()?.to_owned(), folder: v["folder"].as_str()?.to_owned() })
}

fn save_family_device(device: Option<&FamilyDevice>) -> Result<()> {
    match device {
        Some(d) => save_secret(FAMILY_DEVICE_FILE, json!({"name": d.name, "folder": d.folder}).to_string().as_bytes()),
        None => {
            delete_secret(FAMILY_DEVICE_FILE);
            Ok(())
        }
    }
}

/// Das Konto ist noch nicht auf die sichere Anmeldung umgestellt (kein SRP-Verifier auf dem Server).
#[derive(Debug)]
struct NotMigrated;

impl fmt::Display for NotMigrated {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("Dieses Konto ist noch nicht umgestellt.")
    }
}

impl std::error::Error for NotMigrated {}

#[derive(Clone)]
pub struct Client {
    agent: Agent,
    base: String,
    token: Option<String>,
    device: Option<FamilyDevice>,
    store: Arc<std::sync::Mutex<Option<crate::store::Store>>>,
}

impl fmt::Debug for Client {
    // Token nie ausgeben.
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("Client").field("base", &self.base).field("token", &self.token.as_ref().map(|_| "***")).finish()
    }
}

/// Liest die Zertifikate einer PEM-Datei (die BCC-Root-CA).
pub fn parse_ca(pem: &[u8]) -> Result<Vec<Certificate<'static>>> {
    let certs: Vec<_> = ureq::tls::parse_pem(pem)
        .filter_map(|item| match item {
            Ok(PemItem::Certificate(cert)) => Some(cert),
            _ => None,
        })
        .collect();
    if certs.is_empty() {
        bail!("Die Datei enthält kein Zertifikat im PEM-Format.");
    }
    Ok(certs)
}

fn loopback_http(base: &str) -> bool {
    let Some(rest) = base.strip_prefix("http://") else { return false };
    let host = rest.split(['/', ':']).next().unwrap_or("");
    host == "127.0.0.1" || host == "localhost"
}

impl Client {
    /// `ca_pem`: Inhalt von `bcc-root-ca.crt`; für `https://` Pflicht und einzige vertraute CA.
    pub fn new(base: &str, ca_pem: Option<&[u8]>) -> Result<Self> {
        let base = base.trim().trim_end_matches('/').to_owned();
        let mut config = Agent::config_builder()
            .user_agent("MediaSorter")
            .timeout_connect(Some(CONNECT_TIMEOUT))
            .timeout_per_read(Some(IO_TIMEOUT))
            .timeout_per_write(Some(IO_TIMEOUT))
            .http_status_as_error(false)
            .max_redirects(0);
        if base.starts_with("https://") {
            let pem = ca_pem.context("Für die NAS-Verbindung fehlt das BCC-Root-Zertifikat (bcc-root-ca.crt).")?;
            let roots = RootCerts::Specific(Arc::new(parse_ca(pem)?));
            config = config.tls_config(TlsConfig::builder().root_certs(roots).build());
        } else if !loopback_http(&base) {
            bail!("Die NAS-Adresse muss mit https:// beginnen.");
        }
        Ok(Self { agent: config.build().into(), base, token: None, device: None, store: Arc::default() })
    }

    pub fn with_token(mut self, token: Option<String>) -> Self {
        self.token = token;
        self
    }

    pub fn with_device(mut self, device: Option<FamilyDevice>) -> Self {
        self.device = device;
        self
    }

    /// Angemeldet als Familiengerät?
    pub fn device(&self) -> Option<&FamilyDevice> {
        self.device.as_ref()
    }

    /// Ordner, dessen Bereich der Abgleich „schon da?“ fragt: Galerie (eigene Fotos) bzw. Familie (Gerät).
    pub fn nas_root(&self) -> &'static str {
        if self.device.is_some() { crate::store::FAMILY } else { GALLERY_ROOT }
    }

    /// Upload-Ordner einer Aufnahme; Familiengeräte laden in ihren Ordner, z. B. Familie/Familien-Laptop/Fotos/JJJJ/MM/TT.
    pub fn upload_dir_for(&self, taken_local: i64, gallery: bool) -> String {
        match &self.device {
            Some(d) => format!("{}/{UPLOAD_ROOT}/{}", d.folder, day_dir(taken_local)),
            None => upload_dir(taken_local, gallery),
        }
    }

    pub fn token(&self) -> Option<&str> {
        self.token.as_deref()
    }

    fn auth(&self) -> String {
        format!("Bearer {}", self.token.as_deref().unwrap_or(""))
    }

    /// Meldet sich per SRP an (PIN verlässt den PC nie) und merkt sich das Token. Liefert den Nutzernamen.
    /// Personen wie die Gallerie, Familiengeräte (z. B. der Familien-Laptop) wie BCC-Sync.
    pub fn login(&mut self, name: &str, pin: &str) -> Result<String> {
        let user = self.login_as(name, pin, &crate::store::device_id())?;
        save_family_device(self.device.as_ref())?;
        Ok(user)
    }

    fn login_as(&mut self, name: &str, pin: &str, device: &str) -> Result<String> {
        self.token = None;
        self.device = None;
        *self.lock_store() = None;
        let r = match self.login_srp(name, pin, device, "photos") {
            Ok(r) => r,
            // Familiengeräte dürfen nur „sync“ (wie BCC-Sync); falsche PIN bleibt die erste Meldung.
            Err(error) if is_auth_error(&error) => self.login_srp(name, pin, device, "sync").map_err(|_| error)?,
            Err(error) if error.is::<NotMigrated>() => self.login_old(name, pin, device)?,
            Err(error) => return Err(error),
        };
        if r["kind"].as_str() == Some("device") {
            let folder = r["folder"].as_str().context("Unerwartete Antwort vom NAS")?.to_owned();
            self.device = Some(FamilyDevice { name: r["user"].as_str().unwrap_or(name).to_owned(), folder });
        }
        Ok(r["user"].as_str().unwrap_or(name).to_owned())
    }

    /// Konto ohne sichere Anmeldung: einmal mit PIN (wie BCC-Sync und die Website), dann sofort umstellen –
    /// ab dann verlässt die PIN den PC nie mehr.
    fn login_old(&mut self, name: &str, pin: &str, device: &str) -> Result<Value> {
        let r = self.call("POST", "/api/sync/login", Some(&json!({"name": name, "password": pin})))?;
        self.token = Some(r["token"].as_str().context("Unerwartete Antwort vom NAS")?.to_owned());
        let user = r["user"].as_str().unwrap_or(name).to_owned();
        // klappt es nicht, beim nächsten Mal wieder
        let _ = self.call("POST", "/api/auth/srp/register", Some(&crate::srp::registration(&user, pin)));
        if r["kind"].as_str() == Some("device") {
            return Ok(r);
        }
        // Person: jetzt sicher anmelden wie die Gallerie
        self.login_srp(name, pin, device, "photos")
    }

    pub fn logout(&mut self) -> Result<()> {
        // Familiengeräte: Sitzung wie bei BCC-Sync (kein Abmelden auf dem Server)
        let result = if self.device.is_some() { Ok(()) } else { self.call("POST", "/api/photos/logout", None).map(|_| ()) };
        self.token = None;
        self.device = None;
        let _ = save_family_device(None);
        *self.lock_store() = None;
        if let Some(file) = feed_path() {
            let _ = std::fs::remove_file(file);
        }
        result
    }

    /// Vergisst den geöffneten Speicher (z. B. nach der Freigabe dieses PCs), nächster Zugriff öffnet neu.
    pub fn reset_store(&self) {
        *self.lock_store() = None;
    }

    fn lock_store(&self) -> std::sync::MutexGuard<'_, Option<crate::store::Store>> {
        self.store.lock().unwrap_or_else(std::sync::PoisonError::into_inner)
    }

    /// Öffnet den verschlüsselten Speicher (Schlüssel dieses PCs), gleicht ihn ab und gibt ihn zur Arbeit.
    /// Fehler [`crate::store::Locked`]: dieser PC muss erst freigegeben werden.
    fn with_store<T>(&self, fresh: bool, f: impl FnOnce(&mut crate::store::Store) -> Result<T>) -> Result<T> {
        let mut guard = self.lock_store();
        if guard.is_none() {
            let spaces = match &self.device {
                Some(d) => crate::store::load_device_spaces(self, &crate::store::device_key(&d.name)?)?,
                None => crate::store::load_spaces(self, crate::store::load_mk().as_deref())?,
            };
            let me = spaces.keys().find_map(|k| k.strip_prefix("own:")).unwrap_or_default().to_string();
            let mut st = crate::store::Store::new(&me, spaces);
            if let Some(file) = feed_path() {
                st.load_feed(&file);
            }
            st.sync(self)?;
            *guard = Some(st);
        } else if fresh {
            guard.as_mut().map(|st| st.sync(self)).transpose()?;
        }
        let st = guard.as_mut().context("Speicher nicht geöffnet")?;
        let out = f(st)?;
        if fresh {
            if let Some(file) = feed_path() {
                let _ = st.save_feed(&file);
            }
        }
        Ok(out)
    }

    /// Gleicht die Fotos des verschlüsselten NAS in den Katalog ab. Liefert die Anzahl geänderter Einträge.
    pub fn sync(&self, catalog: &Catalog) -> Result<usize> {
        let items = self.with_store(true, |st| Ok(st.photos().into_iter().map(|n| to_media(st, n)).collect::<Vec<_>>()))?;
        let now: HashSet<i64> = items.iter().map(|m| m.id).collect();
        let old = catalog.nas_media()?;
        let removed: Vec<i64> = old.iter().map(|m| m.id).filter(|id| !now.contains(id)).collect();
        let before: std::collections::HashMap<i64, &NasMedia> = old.iter().map(|m| (m.id, m)).collect();
        let changed: Vec<NasMedia> = items.into_iter().filter(|m| before.get(&m.id) != Some(&m)).collect();
        let count = removed.len() + changed.len();
        if count > 0 {
            catalog.transaction(|catalog| catalog.nas_apply(&removed, &changed))?;
        }
        Ok(count)
    }

    fn node_id(st: &crate::store::Store, id: i64) -> Result<String> {
        st.nodes.keys().find(|k| num_id(k) == id).cloned().context("Nicht mehr auf dem NAS.")
    }

    /// Welche dieser SHA-256 (hex) hat die Galerie schon?
    pub fn exists(&self, hashes: &[String]) -> Result<HashSet<String>> {
        self.with_store(false, |st| {
            let mut by_fp = std::collections::HashMap::new();
            for h in hashes {
                if let Ok(sha) = crate::e2e::unhex(h) {
                    by_fp.insert(st.fingerprint(self.nas_root(), &sha)?, h.clone());
                }
            }
            let fps: Vec<String> = by_fp.keys().cloned().collect();
            let have = st.exists(self, self.nas_root(), &fps)?;
            Ok(have.into_iter().filter_map(|fp| by_fp.get(&fp).cloned()).collect())
        })
    }

    /// Lädt verschlüsselt hoch (mit Vorschaubildern und Fotodaten); schon vorhandener Inhalt wird übersprungen.
    pub fn upload(&self, file: &Path, dir: &str, name: &str, mtime: i64, sha256: &str) -> Result<Uploaded> {
        self.with_store(false, |st| {
            let sha = crate::e2e::unhex(sha256)?;
            let fp = st.fingerprint(dir, &sha)?;
            if st.exists(self, dir, std::slice::from_ref(&fp))?.contains(&fp) {
                return Ok(Uploaded { path: format!("{dir}/{name}"), skipped: true, id: None, sha256: Some(sha256.into()) });
            }
            let mime = mime_of(name);
            let x = photo_data(file);
            let thumbs = if mime.starts_with("image/") { make_thumbs(file) } else { Vec::new() };
            let id = st.upload(self, file, dir, name, mtime, mime, x, &thumbs)?;
            Ok(Uploaded { path: format!("{dir}/{name}"), skipped: false, id: Some(num_id(&id)), sha256: Some(sha256.into()) })
        })
    }

    /// Vorschaubild (entschlüsselt) nach `dest`; `size` ≤ 256 → kleines, sonst großes.
    pub fn thumb(&self, id: i64, size: u32, dest: &Path) -> Result<()> {
        let jpeg = self.with_store(false, |st| {
            let nid = Self::node_id(st, id)?;
            st.thumb(self, &nid, if size <= 256 { 256 } else { 1024 })
                .or_else(|_| st.thumb(self, &nid, if size <= 256 { 1024 } else { 256 }))
        })?;
        write_atomic(dest, &jpeg)
    }

    pub fn file(&self, id: i64, dest: &Path) -> Result<()> {
        self.with_store(false, |st| {
            let nid = Self::node_id(st, id)?;
            st.download(self, &nid, dest)
        })
    }

    pub fn albums(&self) -> Result<Vec<Album>> {
        self.with_store(false, |st| {
            let mut v: Vec<Album> = st
                .albums
                .iter()
                .map(|(id, (name, items))| Album {
                    id: num_id(id),
                    name: name.clone(),
                    mine: true,
                    shared: false,
                    count: items.len() as i64,
                    updated: Value::Null,
                })
                .collect();
            v.sort_by_key(|a| a.name.to_lowercase());
            Ok(v)
        })
    }

    pub fn album_items(&self, album: i64) -> Result<Vec<i64>> {
        self.with_store(false, |st| {
            Ok(st.albums.iter().find(|(id, _)| num_id(id) == album).map(|(_, (_, items))| items.iter().map(|i| num_id(i)).collect()).unwrap_or_default())
        })
    }

    pub fn set_favorite(&self, ids: &[i64], favorite: bool) -> Result<()> {
        self.with_store(false, |st| {
            let nids = ids.iter().map(|&i| Self::node_id(st, i)).collect::<Result<Vec<_>>>()?;
            st.set_favorite(self, &nids, favorite)
        })
    }

    /// Knoten zu diesen Einträgen. Nie über den Pfad suchen: Er ist auf dem NAS nicht eindeutig
    /// (zwei Kameras liefern im selben Monat je eine `IMG_0001.JPG`).
    fn node_ids(st: &crate::store::Store, ids: &[i64], deleted: bool) -> Vec<String> {
        let want: HashSet<i64> = ids.iter().copied().collect();
        st.nodes.values().filter(|n| n.deleted == deleted && want.contains(&num_id(&n.id))).map(|n| n.id.clone()).collect()
    }

    /// In den NAS-Papierkorb (30 Tage). Liefert die Anzahl.
    pub fn delete(&self, ids: &[i64]) -> Result<u64> {
        self.with_store(true, |st| {
            let ids = Self::node_ids(st, ids, false);
            st.delete(self, &ids)?;
            Ok(ids.len() as u64)
        })
    }

    pub fn restore(&self, ids: &[i64]) -> Result<usize> {
        self.with_store(true, |st| {
            let ids = Self::node_ids(st, ids, true);
            st.restore(self, &ids)?;
            Ok(ids.len())
        })
    }
}

/// Feste Zahl für eine Knoten-Id (Katalog und Oberfläche rechnen mit Zahlen).
pub fn num_id(node_id: &str) -> i64 {
    let h = crate::e2e::sha256(node_id.as_bytes());
    (i64::from_be_bytes([h[0], h[1], h[2], h[3], h[4], h[5], h[6], h[7]]) & 0x000F_FFFF_FFFF_FFFF) + 1
}

fn to_media(st: &crate::store::Store, n: &crate::store::Node) -> NasMedia {
    let x = &n.x;
    NasMedia {
        id: num_id(&n.id),
        path: st.path(n),
        space: if n.space == "family" { "family".into() } else { "own".into() },
        name: n.name.clone(),
        size: n.size,
        mtime: n.mtime,
        sha256: (!n.sha.is_empty()).then(|| n.sha.clone()),
        kind: if n.mime.starts_with("video/") { "video".into() } else { "image".into() },
        mime: n.mime.clone(),
        taken: x["taken"].as_i64(),
        tz: x["tz"].as_str().map(str::to_owned),
        width: x["w"].as_u64().map(|v| v as u32),
        height: x["h"].as_u64().map(|v| v as u32),
        duration: x["dur"].as_f64(),
        lat: x["lat"].as_f64(),
        lon: x["lon"].as_f64(),
        camera: x["cam"].as_str().map(str::to_owned),
        added: n.updated.min(i64::from(u32::MAX)),
        favorite: st.favorites.contains(&n.id),
        archived: false,
    }
}

fn feed_path() -> Option<PathBuf> {
    paths::data_dir().map(|d| d.join("nas-feed.json"))
}

fn write_atomic(dest: &Path, data: &[u8]) -> Result<()> {
    if let Some(parent) = dest.parent() {
        std::fs::create_dir_all(parent)?;
    }
    let part = dest.with_extension("part");
    std::fs::write(&part, data)?;
    std::fs::rename(&part, dest)?;
    Ok(())
}

pub fn mime_of(name: &str) -> &'static str {
    let ext = name.rsplit_once('.').map(|(_, e)| e.to_ascii_lowercase()).unwrap_or_default();
    match ext.as_str() {
        "jpg" | "jpeg" => "image/jpeg",
        "png" => "image/png",
        "gif" => "image/gif",
        "bmp" => "image/bmp",
        "webp" => "image/webp",
        "heic" => "image/heic",
        "tif" | "tiff" => "image/tiff",
        "mp4" => "video/mp4",
        "mov" => "video/quicktime",
        "mkv" => "video/x-matroska",
        "webm" => "video/webm",
        "avi" => "video/x-msvideo",
        _ => "",
    }
}

/// Fotodaten wie die Apps sie ins Feld "x" schreiben (w, h, lat, lon, cam, dur, tz, taken).
fn photo_data(file: &Path) -> Value {
    let Ok(r) = crate::scanner::extract_media(file.to_path_buf()) else { return Value::Null };
    let mut x = serde_json::Map::new();
    if let (Some(w), Some(h)) = (r.width, r.height) {
        x.insert("w".into(), json!(w));
        x.insert("h".into(), json!(h));
    }
    if let Some(g) = &r.location {
        x.insert("lat".into(), json!(g.latitude));
        x.insert("lon".into(), json!(g.longitude));
    }
    let make = r.camera_make.clone().unwrap_or_default();
    let model = r.camera_model.clone().unwrap_or_default();
    let cam = if model.to_lowercase().starts_with(&make.to_lowercase()) { model } else { format!("{make} {model}") };
    if !cam.trim().is_empty() {
        x.insert("cam".into(), json!(cam.trim()));
    }
    if let Some(d) = r.duration_secs {
        x.insert("dur".into(), json!(d));
    }
    if let Some(tz) = r.capture_offset.as_deref().filter(|t| t.len() == 6) {
        x.insert("tz".into(), json!(tz));
    }
    if let Some(taken) = r.captured_at.as_deref().and_then(|t| taken_utc(t, r.capture_offset.as_deref())) {
        x.insert("taken".into(), json!(taken));
    }
    Value::Object(x)
}

/// "2024:05:12 10:10:15" / "2024-05-12T10:10:15" (Ortszeit) + "+02:00" → UTC-Sekunden.
fn taken_utc(text: &str, offset: Option<&str>) -> Option<i64> {
    let t = text.trim().replacen(':', "-", 2).replace('T', " ");
    let local = chrono::NaiveDateTime::parse_from_str(t.get(..19)?, "%Y-%m-%d %H:%M:%S").ok()?;
    let secs = offset
        .and_then(|o| <chrono::FixedOffset as std::str::FromStr>::from_str(o).ok())
        .map_or(0, |o| o.local_minus_utc());
    Some(local.and_utc().timestamp() - i64::from(secs))
}

/// JPEG-Vorschaubilder 256 / 1024 (lange Seite), gedreht wie das Foto.
fn make_thumbs(file: &Path) -> Vec<(u32, Vec<u8>)> {
    let mut out = Vec::new();
    for size in [256u32, 1024] {
        let Ok(p) = crate::thumbnails::preview(file, size) else { continue };
        let img = if p.has_alpha {
            image::RgbaImage::from_raw(p.width, p.height, p.data).map(|i| image::DynamicImage::ImageRgba8(i).to_rgb8())
        } else {
            image::RgbImage::from_raw(p.width, p.height, p.data)
        };
        let Some(img) = img else { continue };
        let mut buf = Vec::new();
        let enc = image::codecs::jpeg::JpegEncoder::new_with_quality(&mut buf, 82);
        if img.write_with_encoder(enc).is_ok() {
            out.push((size, buf));
        }
    }
    out
}

/// Allgemeine Aufrufe für `/api/store/*`, `/api/keys/*`, `/api/auth/*` (verschlüsselter Speicher).
impl Client {
    fn full(&self, path: &str) -> String {
        format!("{}{path}", self.base)
    }

    /// JSON-Aufruf; `method` = GET/POST/PUT/DELETE. Leere Antwort = `null`.
    pub fn call(&self, method: &str, path: &str, body: Option<&Value>) -> Result<Value> {
        let url = self.full(path);
        let auth = self.auth();
        let response = match method {
            "GET" => self.agent.get(&url).header("Authorization", &auth).call()?,
            "DELETE" => self.agent.delete(&url).header("Authorization", &auth).header("X-BCC-Request", "1").call()?,
            _ => {
                let data = serde_json::to_vec(body.unwrap_or(&json!({})))?;
                let builder = if method == "PUT" { self.agent.put(&url) } else { self.agent.post(&url) };
                builder
                    .header("Authorization", &auth)
                    .header("X-BCC-Request", "1")
                    .content_type("application/json")
                    .send(data)?
            }
        };
        let mut response = check(response)?;
        let bytes = response.body_mut().with_config().limit(JSON_LIMIT).read_to_vec()?;
        if bytes.is_empty() {
            return Ok(Value::Null);
        }
        serde_json::from_slice(&bytes).context("Unerwartete Antwort vom NAS")
    }

    pub fn put_bytes(&self, path: &str, data: &[u8]) -> Result<()> {
        let response = self
            .agent
            .put(self.full(path))
            .header("Authorization", self.auth())
            .header("X-BCC-Request", "1")
            .content_type("application/octet-stream")
            .send(data)?;
        check(response).map(|_| ())
    }

    pub fn get_bytes(&self, path: &str, limit: u64) -> Result<Vec<u8>> {
        let mut response = check(self.agent.get(self.full(path)).header("Authorization", self.auth()).call()?)?;
        Ok(response.body_mut().with_config().limit(limit).read_to_vec()?)
    }

    /// Anmeldung per SRP-6a: die PIN verlässt den PC nie. Liefert die Antwort des Servers (user, token, kind …).
    fn login_srp(&mut self, name: &str, pin: &str, device: &str, app: &str) -> Result<Value> {
        let st = self.call("POST", "/api/auth/srp/start", Some(&json!({"name": name, "app": app})))?;
        if st["mode"].as_str() != Some("srp") {
            return Err(NotMigrated.into());
        }
        let text = |k: &str| st[k].as_str().map(str::to_owned).context("Unerwartete Antwort vom NAS");
        let salt = crate::e2e::unb64(&text("salt")?)?;
        let iter = st["iter"].as_u64().context("Unerwartete Antwort vom NAS")? as u32;
        let b = num_bigint::BigUint::from_bytes_be(&crate::e2e::unb64(&text("B")?)?);
        let proof = crate::srp::make(name, pin, &salt, iter, &b, None)?;
        let r = self.call(
            "POST",
            "/api/auth/srp/finish",
            Some(&json!({
                "sid": st["sid"], "A": crate::e2e::b64(&crate::srp::pad(&proof.a_pub)),
                "M1": crate::e2e::b64(&proof.m1), "device": device,
            })),
        )?;
        let m2 = crate::e2e::unb64(r["M2"].as_str().unwrap_or(""))?;
        if !crate::srp::check_m2(&proof, &m2) {
            bail!("Der Server konnte sich nicht ausweisen – Anmeldung abgebrochen.");
        }
        self.token = Some(r["token"].as_str().context("Unerwartete Antwort vom NAS")?.to_owned());
        Ok(r)
    }
}

/// Speichert ein Geheimnis (z. B. den BCC-Schlüssel) wie das Token: Windows DPAPI, sonst 0600-Datei.
pub fn save_secret(file: &str, data: &[u8]) -> Result<()> {
    let dir = paths::data_dir().context("Kein Datenordner")?;
    std::fs::create_dir_all(&dir)?;
    write_private(&dir.join(file), &protect(data)?)
}

pub fn load_secret(file: &str) -> Option<Vec<u8>> {
    unprotect(&std::fs::read(paths::data_dir()?.join(file)).ok()?)
}

/// Entschlüsselt Daten, die ein anderes Programm dieses Windows-Benutzers geschützt hat (z. B. BCC-Sync).
pub fn unprotect_user_data(data: &[u8]) -> Option<Vec<u8>> {
    unprotect(data)
}

pub fn delete_secret(file: &str) {
    if let Some(dir) = paths::data_dir() {
        let _ = std::fs::remove_file(dir.join(file));
    }
}

fn check(mut response: Response<Body>) -> Result<Response<Body>> {
    let status = response.status().as_u16();
    if (200..300).contains(&status) {
        return Ok(response);
    }
    let detail = response
        .body_mut()
        .with_config()
        .limit(64 * 1024)
        .read_to_vec()
        .ok()
        .and_then(|bytes| serde_json::from_slice::<Value>(&bytes).ok())
        .and_then(|body| body.get("detail").and_then(Value::as_str).map(str::to_owned))
        .unwrap_or_else(|| format!("Das NAS antwortet mit Fehler {status}."));
    Err(ApiError { status, detail }.into())
}

/// NAS-Cache (Vorschaubilder/Dateien): `cache_dir/nas`.
pub fn cache_dir() -> Option<PathBuf> {
    paths::cache_dir().map(|dir| dir.join("nas"))
}

/// Obergrenze des NAS-Caches (Vorschaubilder + Originale).
pub const CACHE_LIMIT: u64 = 2 << 30;

/// Löscht die ältesten Dateien (nach mtime) unter `dir`, bis höchstens `limit` Bytes übrig sind.
/// `.part`-Dateien (laufende Downloads) bleiben. Liefert die freigegebenen Bytes.
pub fn prune_cache(dir: &Path, limit: u64) -> u64 {
    let mut files = Vec::new();
    let mut stack = vec![dir.to_path_buf()];
    while let Some(dir) = stack.pop() {
        let Ok(entries) = std::fs::read_dir(&dir) else { continue };
        for entry in entries.flatten() {
            let (Ok(meta), path) = (entry.metadata(), entry.path()) else { continue };
            if meta.is_dir() {
                stack.push(path);
            } else if path.extension().is_none_or(|ext| ext != "part") {
                files.push((meta.modified().unwrap_or(std::time::UNIX_EPOCH), meta.len(), path));
            }
        }
    }
    let mut total: u64 = files.iter().map(|file| file.1).sum();
    files.sort();
    let mut freed = 0;
    for (_, len, path) in files {
        if total <= limit {
            break;
        }
        if std::fs::remove_file(&path).is_ok() {
            total -= len;
            freed += len;
        }
    }
    freed
}

/// Ort der kopierten BCC-Root-CA.
pub fn ca_path() -> Option<PathBuf> {
    paths::data_dir().map(|dir| dir.join("bcc-root-ca.crt"))
}

/// Die BCC-Root-CA aus dem Linux-Paket. Sie gilt, solange niemand selbst eine gewählt hat ([`ca_path`]).
pub fn shipped_ca() -> Option<PathBuf> {
    let file = PathBuf::from("/usr/share/mediasorter/bcc-root-ca.crt");
    (cfg!(target_os = "linux") && file.is_file()).then_some(file)
}

// ----------------------------------------------------------------------
// Token-Speicher
// ----------------------------------------------------------------------

fn token_path() -> Option<PathBuf> {
    paths::data_dir().map(|dir| dir.join("nas-token"))
}

/// Speichert das Token: Windows verschlüsselt per DPAPI (an das Benutzerkonto gebunden),
/// sonst als Datei mit Rechten 0600.
// shortcut: Linux nutzt keinen Schlüsselbund (Secret Service), nur eine 0600-Datei im Datenordner;
// bei Bedarf auf libsecret umstellen.
pub fn save_token(token: &str) -> Result<()> {
    let path = token_path().context("Kein Datenordner")?;
    if let Some(parent) = path.parent() {
        std::fs::create_dir_all(parent)?;
    }
    write_private(&path, &protect(token.as_bytes())?)
}

pub fn load_token() -> Option<String> {
    let data = std::fs::read(token_path()?).ok()?;
    String::from_utf8(unprotect(&data)?).ok().filter(|token| !token.is_empty())
}

pub fn delete_token() {
    if let Some(path) = token_path() {
        let _ = std::fs::remove_file(path);
    }
}

#[cfg(unix)]
fn write_private(path: &Path, data: &[u8]) -> Result<()> {
    use std::io::Write;
    use std::os::unix::fs::{OpenOptionsExt, PermissionsExt};
    let mut file = std::fs::OpenOptions::new().write(true).create(true).truncate(true).mode(0o600).open(path)?;
    // Falls die Datei schon mit anderen Rechten existierte.
    file.set_permissions(std::fs::Permissions::from_mode(0o600))?;
    file.write_all(data)?;
    Ok(())
}

#[cfg(not(unix))]
fn write_private(path: &Path, data: &[u8]) -> Result<()> {
    std::fs::write(path, data)?;
    Ok(())
}

#[cfg(windows)]
fn protect(data: &[u8]) -> Result<Vec<u8>> {
    dpapi::run(data, true).context("Token konnte nicht verschlüsselt werden (DPAPI)")
}

#[cfg(windows)]
fn unprotect(data: &[u8]) -> Option<Vec<u8>> {
    dpapi::run(data, false)
}

#[cfg(not(windows))]
fn protect(data: &[u8]) -> Result<Vec<u8>> {
    Ok(data.to_vec())
}

#[cfg(not(windows))]
fn unprotect(data: &[u8]) -> Option<Vec<u8>> {
    Some(data.to_vec())
}

#[cfg(windows)]
mod dpapi {
    use std::{
        ffi::c_void,
        ptr::{null, null_mut},
    };

    #[repr(C)]
    struct Blob {
        len: u32,
        data: *mut u8,
    }

    #[link(name = "crypt32")]
    extern "system" {
        fn CryptProtectData(
            input: *const Blob,
            description: *const u16,
            entropy: *const Blob,
            reserved: *mut c_void,
            prompt: *const c_void,
            flags: u32,
            output: *mut Blob,
        ) -> i32;
        fn CryptUnprotectData(
            input: *const Blob,
            description: *mut *mut u16,
            entropy: *const Blob,
            reserved: *mut c_void,
            prompt: *const c_void,
            flags: u32,
            output: *mut Blob,
        ) -> i32;
    }

    #[link(name = "kernel32")]
    extern "system" {
        fn LocalFree(memory: *mut c_void) -> *mut c_void;
    }

    const CRYPTPROTECT_UI_FORBIDDEN: u32 = 1;

    pub fn run(data: &[u8], protect: bool) -> Option<Vec<u8>> {
        let input = Blob { len: u32::try_from(data.len()).ok()?, data: data.as_ptr().cast_mut() };
        let mut output = Blob { len: 0, data: null_mut() };
        // SAFETY: Eingabe-Blob zeigt auf `data` (nur gelesen); Ausgabe wird von Windows
        // per LocalAlloc angelegt und unten mit LocalFree freigegeben.
        let ok = unsafe {
            if protect {
                CryptProtectData(&input, null(), null(), null_mut(), null(), CRYPTPROTECT_UI_FORBIDDEN, &mut output)
            } else {
                CryptUnprotectData(&input, null_mut(), null(), null_mut(), null(), CRYPTPROTECT_UI_FORBIDDEN, &mut output)
            }
        };
        if ok == 0 || output.data.is_null() {
            return None;
        }
        // SAFETY: Windows liefert `len` gültige Bytes ab `data`.
        let result = unsafe { std::slice::from_raw_parts(output.data, output.len as usize).to_vec() };
        unsafe { LocalFree(output.data.cast()) };
        Some(result)
    }
}

/// Upload-Ordner für eine Aufnahme (naive Ortszeit-Sekunden): Galerie `Galerie/JJJJ/MM`
/// (nur über die Foto-API sichtbar) oder NAS-Ordner `Fotos/JJJJ/MM/TT`.
pub fn upload_dir(taken_local: i64, gallery: bool) -> String {
    if gallery {
        let day = day_dir(taken_local);
        format!("{GALLERY_ROOT}/{}", day.rsplit_once('/').map_or(day.as_str(), |(month, _)| month))
    } else {
        format!("{UPLOAD_ROOT}/{}", day_dir(taken_local))
    }
}

/// `JJJJ/MM/TT` des Aufnahmetags (naive Ortszeit-Sekunden).
pub fn day_dir(taken_local: i64) -> String {
    let date = chrono::DateTime::from_timestamp(taken_local, 0).map(|d| d.date_naive()).unwrap_or_default();
    date.format("%Y/%m/%d").to_string()
}

/// Dateiname vom Server ohne Pfadanteile (kein `../` in lokale Pfade).
pub fn safe_name(name: &str) -> String {
    let base = name.rsplit(['/', '\\']).next().unwrap_or("");
    if base.is_empty() || base == "." || base == ".." {
        "datei".to_owned()
    } else {
        base.to_owned()
    }
}

#[cfg(test)]
mod tests {
    #[test]
    fn null_fields_from_nas_are_accepted() {
        let m: super::NasMedia =
            serde_json::from_str(r#"{"id":1,"path":"a.jpg","mime":null,"kind":null,"space":null,"camera":null,"added":null}"#).unwrap();
        assert_eq!((m.id, m.path.as_str(), m.mime.as_str()), (1, "a.jpg", ""));
    }

    #[test]
    fn null_fields_in_all_responses_are_accepted() {
        let page: super::LibraryPage =
            serde_json::from_str(r#"{"items":null,"removed":null,"cursor":null,"more":null}"#).unwrap();
        assert!(page.items.is_empty() && page.removed.is_empty() && !page.more);
        let up: super::Uploaded = serde_json::from_str(r#"{"path":null,"skipped":null,"id":null,"sha256":null}"#).unwrap();
        assert_eq!((up.path.as_str(), up.skipped, up.id), ("", false, None));
        let album: super::Album =
            serde_json::from_str(r#"{"id":3,"name":null,"mine":null,"shared":null,"count":null,"updated":null}"#).unwrap();
        assert_eq!((album.id, album.name.as_str(), album.count, album.mine), (3, "", 0, false));

    }

    use std::{
        net::TcpListener,
    };

    use super::*;

    #[test]
    fn rejects_plain_http_and_requires_ca() {
        assert!(Client::new("http://192.168.178.89:8443", None).is_err());
        assert!(Client::new(DEFAULT_URL, None).is_err());
        assert!(Client::new(DEFAULT_URL, Some(b"kein zertifikat")).is_err());
        assert!(Client::new("http://127.0.0.1:1", None).is_ok());
        assert!(!format!("{:?}", Client::new("http://127.0.0.1:1", None).unwrap().with_token(Some("geheim".into())))
            .contains("geheim"));
    }

    /// Echter NAS: lädt ein selbst erzeugtes Testbild hoch, prüft es und löscht es endgültig.
    /// Braucht MEDIASORTER_DATA_DIR mit Token + freigegebenem Schlüssel. `cargo test --lib -- --ignored live_nas`
    #[test]
    #[ignore]
    fn live_nas_upload_roundtrip() {
        let ca = std::fs::read(ca_path().unwrap()).unwrap();
        let client = Client::new(DEFAULT_URL, Some(&ca)).unwrap().with_token(load_token());
        let dir = std::env::temp_dir().join(format!("ms-live-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let name = format!("MediaSorter-Test-{}.jpg", std::process::id());
        let file = dir.join(&name);
        let img = image::RgbImage::from_fn(640, 480, |x, y| image::Rgb([(x % 256) as u8, (y % 256) as u8, 128]));
        img.save(&file).unwrap();
        let sha = crate::e2e::hex(&crate::store::sha256_file(&file).unwrap());
        assert!(client.exists(std::slice::from_ref(&sha)).unwrap().is_empty(), "Testbild darf noch nicht da sein");
        let up = client.upload(&file, "Galerie/2026/12", &name, 1_765_000_000, &sha).unwrap();
        assert!(!up.skipped);
        let id = up.id.unwrap();
        assert!(client.exists(std::slice::from_ref(&sha)).unwrap().contains(&sha));
        assert!(client.upload(&file, "Galerie/2026/12", &name, 1_765_000_000, &sha).unwrap().skipped, "gleicher Inhalt wird übersprungen");
        // neu öffnen wie ein anderer PC, dann lesen
        client.reset_store();
        let thumb = dir.join("t.jpg");
        client.thumb(id, 256, &thumb).unwrap();
        assert!(std::fs::read(&thumb).unwrap().starts_with(&[0xff, 0xd8]));
        let back = dir.join("back.jpg");
        client.file(id, &back).unwrap();
        assert_eq!(std::fs::read(&back).unwrap(), std::fs::read(&file).unwrap());
        // aufräumen: Papierkorb, dann endgültig
        assert_eq!(client.delete(&[id]).unwrap(), 1);
        let nid = client.with_store(false, |st| Client::node_id(st, id)).unwrap();
        client.call("POST", "/api/store/purge", Some(&json!({"ids": [nid]}))).unwrap();
        client.reset_store();
        assert!(client.exists(std::slice::from_ref(&sha)).unwrap().is_empty(), "Testbild ist weg");
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn same_name_in_the_same_folder_stays_two_photos() {
        use crate::store::{Node, Store};
        let mut st = Store::new("anna", Default::default());
        for (id, deleted) in [("kamera-a", false), ("kamera-b", false), ("alt", true)] {
            let node = Node { id: id.into(), space: "own:anna".into(), name: "IMG_0001.JPG".into(), deleted, ..Node::default() };
            st.nodes.insert(id.into(), node);
        }
        // Löschen trifft nur das gewählte Foto, Rückgängig nur das eben gelöschte.
        assert_eq!(Client::node_ids(&st, &[num_id("kamera-a")], false), vec!["kamera-a"]);
        assert_eq!(Client::node_ids(&st, &[num_id("alt")], true), vec!["alt"]);
        assert!(Client::node_ids(&st, &[num_id("kamera-b")], true).is_empty());
    }

    #[test]
    fn unreachable_is_offline() {
        // Port 1 auf 127.0.0.1: Verbindung wird sofort abgelehnt.
        let client = Client::new("http://127.0.0.1:1", None).unwrap();
        let error = client.call("GET", "/api/store/changes?since=0", None).unwrap_err();
        assert!(is_offline(&error), "{error:#}");
        assert!(!is_tls_error(&error), "{error:#}");
    }

    /// Selbstsignierte Test-CA (nur Schlüssel weggeworfen, vertraut nichts Echtem).
    const TEST_CA: &str = "-----BEGIN CERTIFICATE-----
MIIBWzCCAQCgAwIBAgIULPMuCIo6Xg2iCe3Hj1LJL8jBEHwwCgYIKoZIzj0EAwIw
EjEQMA4GA1UEAwwHdGVzdC1jYTAgFw0yNjExMTgwNzQ2MzNaGA8yMTI2MTAyNTA3
NDYzM1owEjEQMA4GA1UEAwwHdGVzdC1jYTBZMBMGByqGSM49AgEGCCqGSM49AwEH
A0IABDvWiQsLW80TtPVEVRVjlMeDp4ZuKla/EerOuYEy1kOVzw5qj2s0LiRWlQQJ
18JiBllrKgKZe9u9dO35urrmASejMjAwMB0GA1UdDgQWBBRoHG9uK63dn3bVy9Q3
/vzp7pZ5eTAPBgNVHRMBAf8EBTADAQH/MAoGCCqGSM49BAMCA0kAMEYCIQC7IZpW
rRt36oas3ss71tRuSqf5nKw1uw8DmiWM/DqqKAIhAOIQNG7pqdDNDc8ir8m3zeUm
Fw6rt0kUiOUjEuwxWUdA
-----END CERTIFICATE-----
";

    #[test]
    fn tls_failure_is_not_offline_kind() {
        // Port spricht kein TLS → Handshake scheitert: Zertifikat/TLS statt „offline“ melden.
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        std::thread::spawn(move || {
            if let Ok((mut stream, _)) = listener.accept() {
                // erst den TLS-Gruß lesen, sonst bricht Windows die Verbindung ab (10053), statt TLS scheitern zu lassen
                let mut hello = [0u8; 512];
                let _ = std::io::Read::read(&mut stream, &mut hello);
                let _ = std::io::Write::write_all(&mut stream, b"HTTP/1.1 400 Bad Request\r\n\r\n");
                std::thread::sleep(Duration::from_millis(200));
            }
        });
        let client = Client::new(&format!("https://127.0.0.1:{port}"), Some(TEST_CA.as_bytes())).unwrap();
        let error = client.call("GET", "/api/store/changes?since=0", None).unwrap_err();
        assert!(is_tls_error(&error), "{error:#}");
    }

    #[cfg(unix)]
    #[test]
    fn token_file_is_private() {
        use std::os::unix::fs::PermissionsExt;
        let path = std::env::temp_dir().join(format!("ms-nas-token-{}", std::process::id()));
        std::fs::write(&path, b"alt").unwrap();
        std::fs::set_permissions(&path, std::fs::Permissions::from_mode(0o644)).unwrap();
        write_private(&path, b"tok").unwrap();
        assert_eq!(std::fs::metadata(&path).unwrap().permissions().mode() & 0o777, 0o600);
        assert_eq!(std::fs::read(&path).unwrap(), b"tok");
        std::fs::remove_file(&path).unwrap();
    }

    #[test]
    fn prune_cache_drops_oldest_first() {
        let dir = std::env::temp_dir().join(format!("ms-nas-cache-{}", std::process::id()));
        std::fs::create_dir_all(dir.join("files/7")).unwrap();
        let old = dir.join("thumbs-old.jpg");
        let new = dir.join("files/7/neu.jpg");
        std::fs::write(&old, [0; 100]).unwrap();
        std::fs::write(&new, [0; 100]).unwrap();
        std::fs::write(dir.join("x.part"), [0; 100]).unwrap();
        let past = std::time::SystemTime::now() - Duration::from_secs(3600);
        std::fs::File::options().write(true).open(&old).unwrap().set_modified(past).unwrap();
        assert_eq!(prune_cache(&dir, 150), 100);
        assert!(!old.exists() && new.exists() && dir.join("x.part").exists());
        assert_eq!(prune_cache(&dir, 0), 100, "Cache leeren lässt nur laufende Downloads");
        std::fs::remove_dir_all(&dir).unwrap();
    }

    /// Mini-NAS auf 127.0.0.1: beantwortet jede Anfrage aus `answer` (Pfad, Body) und schließt die Verbindung.
    fn fake_nas(answer: impl Fn(&str, &Value) -> (u16, Value) + Send + 'static) -> (String, std::sync::mpsc::Receiver<(String, Value)>) {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let base = format!("http://127.0.0.1:{}", listener.local_addr().unwrap().port());
        let (tx, rx) = std::sync::mpsc::channel();
        std::thread::spawn(move || {
            for stream in listener.incoming() {
                let mut stream = stream.unwrap();
                let mut reader = std::io::BufReader::new(stream.try_clone().unwrap());
                let mut line = String::new();
                std::io::BufRead::read_line(&mut reader, &mut line).unwrap();
                let path = line.split(' ').nth(1).unwrap_or("").to_owned();
                let mut len = 0;
                loop {
                    let mut h = String::new();
                    std::io::BufRead::read_line(&mut reader, &mut h).unwrap();
                    if h.trim().is_empty() {
                        break;
                    }
                    if let Some(v) = h.to_ascii_lowercase().strip_prefix("content-length:") {
                        len = v.trim().parse().unwrap();
                    }
                }
                let mut body = vec![0; len];
                std::io::Read::read_exact(&mut reader, &mut body).unwrap();
                let body: Value = serde_json::from_slice(&body).unwrap_or(Value::Null);
                let (status, out) = answer(&path, &body);
                tx.send((path, body)).unwrap();
                let out = out.to_string();
                let head = format!("HTTP/1.1 {status} X\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n", out.len());
                std::io::Write::write_all(&mut stream, (head + &out).as_bytes()).unwrap();
            }
        });
        (base, rx)
    }

    #[test]
    fn family_device_without_verifier_logs_in_like_bcc_sync() {
        let (base, rx) = fake_nas(|path, _| match path {
            "/api/auth/srp/start" => (200, json!({"mode": "legacy"})),
            "/api/sync/login" => (200, json!({"user": "familien-laptop", "token": "t1", "kind": "device", "folder": "Familie/Familien-Laptop"})),
            "/api/auth/srp/register" => (200, json!({"ok": true})),
            _ => (404, json!({"detail": "?"})),
        });
        let mut client = Client::new(&base, None).unwrap();
        let user = client.login_as("Familien-Laptop", "1234", "dev1").unwrap();
        assert_eq!(user, "familien-laptop");
        assert_eq!(client.token(), Some("t1"));
        assert_eq!(client.device().map(|d| d.folder.as_str()), Some("Familie/Familien-Laptop"));
        let calls: Vec<(String, Value)> = rx.try_iter().collect();
        assert_eq!(calls[1].0, "/api/sync/login");
        assert_eq!(calls[1].1["name"], json!("Familien-Laptop"));
        // gleich danach die sichere Anmeldung einrichten: die PIN geht nur dieses eine Mal übers Netz
        assert_eq!(calls[2].0, "/api/auth/srp/register");
        assert!(calls[2].1["v"].is_string());
        // Fotos landen einmal im Ordner des Geräts in „Familie“ (die Gallerie zeigt sie dort auch)
        let ts = chrono::NaiveDate::from_ymd_opt(2025, 12, 5).unwrap().and_hms_opt(12, 0, 0).unwrap().and_utc().timestamp();
        assert_eq!(client.upload_dir_for(ts, true), "Familie/Familien-Laptop/Fotos/2025/12/05");
        assert_eq!(client.nas_root(), "Familie");
    }

    #[test]
    fn wrong_pin_stays_an_auth_error() {
        let (base, _rx) = fake_nas(|path, _| match path {
            "/api/auth/srp/start" => (200, json!({"mode": "legacy"})),
            _ => (401, json!({"detail": "Benutzername oder PIN falsch."})),
        });
        let mut client = Client::new(&base, None).unwrap();
        let error = client.login_as("anna", "0000", "dev1").unwrap_err();
        assert!(is_auth_error(&error), "{error:#}");
        assert!(client.token().is_none() && client.device().is_none());
    }

    #[test]
    fn upload_dir_is_day_folder() {
        let ts = chrono::NaiveDate::from_ymd_opt(2025, 12, 5).unwrap().and_hms_opt(23, 0, 0).unwrap().and_utc().timestamp();
        assert_eq!(upload_dir(ts, false), "Fotos/2025/12/05");
        assert_eq!(upload_dir(ts, true), "Galerie/2025/12");
        assert_eq!(safe_name("../../etc/x.jpg"), "x.jpg");
        assert_eq!(safe_name("a\\..\\b.mp4"), "b.mp4");
        assert_eq!(safe_name(".."), "datei");
    }
}
