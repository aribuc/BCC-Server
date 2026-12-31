//! The encrypted BCC store (`/api/store/*`, `/api/keys/*`) for MediaSorter, ported from BCC-Sync (windows/Store.cs).
//! Names, contents, photo data and previews are encrypted here before anything goes to the server.
//! Paths: "Galerie/…" = own space, "Familie/…" = family space (same as the apps).

use std::collections::{HashMap, HashSet};
use std::io::Read;
use std::path::Path;

use anyhow::{anyhow, bail, Context, Result};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};

use crate::e2e::{self, SpaceKey, CHUNK};

pub const FAMILY: &str = "Familie";
pub const GALLERY: &str = "Galerie";
const MK_FILE: &str = "bcc-key";
const DEVICE_FILE: &str = "bcc-device";
const THUMB_LIMIT: u64 = 600 * 1024;

/// Text for the person: what has to happen before the store can be used.
#[derive(Debug)]
pub struct Locked(pub String);

impl std::fmt::Display for Locked {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(&self.0)
    }
}

impl std::error::Error for Locked {}

pub fn is_locked(e: &anyhow::Error) -> bool {
    e.downcast_ref::<Locked>().is_some()
}

fn locked(text: &str) -> anyhow::Error {
    Locked(text.to_string()).into()
}

/// What the store needs from the network (nas::Client; a fake in tests).
pub trait Api {
    fn call(&self, method: &str, path: &str, body: Option<&Value>) -> Result<Value>;
    fn put_bytes(&self, path: &str, data: &[u8]) -> Result<()>;
    fn get_bytes(&self, path: &str, limit: u64) -> Result<Vec<u8>>;
}

impl Api for crate::nas::Client {
    fn call(&self, method: &str, path: &str, body: Option<&Value>) -> Result<Value> {
        crate::nas::Client::call(self, method, path, body)
    }
    fn put_bytes(&self, path: &str, data: &[u8]) -> Result<()> {
        crate::nas::Client::put_bytes(self, path, data)
    }
    fn get_bytes(&self, path: &str, limit: u64) -> Result<Vec<u8>> {
        crate::nas::Client::get_bytes(self, path, limit)
    }
}

// ------------------------------------------------------------------ keys of this PC

/// Device id of this PC (made once, kept like the token).
pub fn device_id() -> String {
    if let Some(id) = crate::nas::load_secret(DEVICE_FILE).and_then(|b| String::from_utf8(b).ok()) {
        if !id.is_empty() {
            return id;
        }
    }
    let id = e2e::new_id();
    let _ = crate::nas::save_secret(DEVICE_FILE, id.as_bytes());
    id
}

pub fn device_name() -> String {
    let host = std::env::var("COMPUTERNAME").or_else(|_| std::env::var("HOSTNAME")).unwrap_or_else(|_| "PC".into());
    format!("MediaSorter auf {host}")
}

fn device(pubkey: Option<String>) -> Value {
    let mut d = json!({"id": device_id(), "name": device_name()});
    if let Some(p) = pubkey {
        d["pub"] = json!(p);
    }
    d
}

pub fn forget_key() {
    crate::nas::delete_secret(MK_FILE);
}

fn my_keys(api: &dyn Api) -> Result<Value> {
    let me = api.call("GET", "/api/keys/me", None)?;
    let keys = me["keys"].clone();
    if !keys.is_object() {
        return Err(locked("Noch kein BCC-Schlüssel – bitte zuerst in der BCC-App einrichten."));
    }
    Ok(json!({"keys": keys, "devices": me["devices"]}))
}

fn person_scalar(mk: &[u8], keys: &Value) -> Result<[u8; 32]> {
    let priv_ = keys["priv"].as_str().unwrap_or("");
    e2e::scalar_from_pkcs8(&e2e::open(mk, priv_, "priv")?)
}

/// The space keys this PC can open. Fails with [`Locked`] when the PC has to be unlocked first.
pub fn load_spaces(api: &dyn Api, mk: Option<&[u8]>) -> Result<HashMap<String, SpaceKey>> {
    let me = my_keys(api)?;
    let keys = &me["keys"];
    let unlock = "Gesperrt – diesen PC einmal freigeben (Code in der BCC-App eintippen oder Wiederherstellungscode).";
    let mk = mk.ok_or_else(|| locked(unlock))?;
    let d = person_scalar(mk, keys).map_err(|_| locked(unlock))?;
    let id = device_id();
    let known = me["devices"].as_array().is_some_and(|l| l.iter().any(|x| x["id"].as_str() == Some(id.as_str())));
    if !known {
        api.call("PUT", "/api/keys", Some(&json!({"pub": keys["pub"], "priv": keys["priv"], "device": device(None)})))?;
    }
    let sp = api.call("GET", "/api/store/spaces", None)?;
    Ok(unwrap_spaces(&sp, &d))
}

/// The space keys in a /api/store/spaces answer that `d` can open.
fn unwrap_spaces(sp: &Value, d: &[u8]) -> HashMap<String, SpaceKey> {
    let mut out = HashMap::new();
    for s in sp["spaces"].as_array().into_iter().flatten() {
        let (Some(id), Some(wrap), Some(pubk)) = (s["id"].as_str(), s["wrap"].as_str(), s["pub"].as_str()) else { continue };
        let Ok(sk) = SpaceKey::unwrap(id, wrap, d) else { continue };
        if e2e::public_from_scalar(&sk.d).map(|p| e2e::b64(&p)).ok().as_deref() != Some(pubk) {
            continue; // does not belong to this space
        }
        out.insert(id.to_string(), sk);
    }
    out
}

// ------------------------------------------------------------------ family devices (e.g. the family laptop)

/// Key of a family device account on this PC (made once, kept like the token). Like BCC-Sync: no personal
/// BCC key; a person lets the device into the family space in the BCC-App.
pub fn device_key(account: &str) -> Result<[u8; 32]> {
    let safe: String = account.chars().filter(|c| c.is_ascii_alphanumeric() || *c == '-').collect();
    let file = format!("bcc-dev-key-{safe}");
    if let Some(k) = crate::nas::load_secret(&file).filter(|k| k.len() == 32) {
        let mut d = [0u8; 32];
        d.copy_from_slice(&k);
        return Ok(d);
    }
    // Läuft BCC-Sync mit demselben Konto auf diesem PC, ist das Gerät damit schon freigeschaltet: gleichen Schlüssel nehmen.
    let from_sync = std::env::var_os("APPDATA")
        .and_then(|dir| std::fs::read_to_string(Path::new(&dir).join("BCC-Sync").join("config.json")).ok())
        .and_then(|cfg| key_from_bcc_sync(&cfg, account, crate::nas::unprotect_user_data));
    let d = from_sync.unwrap_or_else(e2e::new_scalar);
    crate::nas::save_secret(&file, &d)?;
    Ok(d)
}

/// Geräteschlüssel des Kontos aus der BCC-Sync-Einstellung (DevKey = DPAPI(UTF-8(Base64(Schlüssel)))).
fn key_from_bcc_sync(config: &str, account: &str, unprotect: impl Fn(&[u8]) -> Option<Vec<u8>>) -> Option<[u8; 32]> {
    let cfg: Value = serde_json::from_str(config).ok()?;
    let acc = cfg["Accounts"].as_array()?.iter().find(|a| a["Name"].as_str().is_some_and(|n| n.eq_ignore_ascii_case(account)))?;
    let inner = unprotect(&e2e::unb64(acc["DevKey"].as_str()?).ok()?)?;
    let key = e2e::unb64(std::str::from_utf8(&inner).ok()?).ok()?;
    key.try_into().ok()
}

/// The family space for a family device. Not let in yet: asks to be (the BCC-App then shows
/// „Familiengerät freischalten?“) and fails with [`Locked`].
pub fn load_device_spaces(api: &dyn Api, d: &[u8]) -> Result<HashMap<String, SpaceKey>> {
    let out = unwrap_spaces(&api.call("GET", "/api/store/spaces", None)?, d);
    if !out.contains_key("family") {
        let pubk = e2e::b64(&e2e::public_from_scalar(d)?);
        let r = api.call("POST", "/api/store/devices/request", Some(&json!({"pub": pubk})))?;
        if r["member"].as_bool() == Some(true) {
            return Err(locked(
                "Dieses Familiengerät ist schon mit einem anderen Schlüssel freigeschaltet (BCC-Sync auf einem anderen PC oder Windows-Benutzer). MediaSorter bitte im selben Windows-Benutzer wie BCC-Sync nutzen.",
            ));
        }
        return Err(locked(
            "Wartet auf Freischaltung – in der BCC-App erscheint „Familiengerät freischalten?“. Danach hier „Abgleichen“.",
        ));
    }
    Ok(out)
}

pub fn load_mk() -> Option<Vec<u8>> {
    crate::nas::load_secret(MK_FILE).filter(|k| k.len() == 32)
}

fn keep(api: &dyn Api, mk: &[u8]) -> Result<()> {
    let me = my_keys(api)?;
    person_scalar(mk, &me["keys"]).map_err(|_| locked("Der Schlüssel passt nicht."))?;
    crate::nas::save_secret(MK_FILE, mk)
}

pub struct Pairing {
    pub code: String,
    d: [u8; 32],
}

/// Shows a code that a paired phone types in (BCC-App › Konto › BCC-Schlüssel › Gerät koppeln).
pub fn start_pairing(api: &dyn Api) -> Result<Pairing> {
    let d = e2e::new_scalar();
    let pubk = e2e::b64(&e2e::public_from_scalar(&d)?);
    let r = api.call("POST", "/api/keys/pair", Some(&json!({"device": device(Some(pubk))})))?;
    Ok(Pairing { code: r["code"].as_str().context("Unerwartete Antwort vom NAS")?.to_string(), d })
}

/// true once a paired device approved; the key is then kept on this PC.
pub fn poll_pairing(api: &dyn Api, p: &Pairing) -> Result<bool> {
    let r = api.call("GET", &format!("/api/keys/pair/{}/result", p.code), None)?;
    let Some(wrap) = r["wrap"].as_str() else { return Ok(false) };
    let mk = e2e::ecies_unwrap(&p.d, wrap, e2e::INFO_PAIR, &format!("pair:{}", p.code))?;
    keep(api, &mk)?;
    Ok(true)
}

pub fn unlock_with_code(api: &dyn Api, input: &str) -> Result<()> {
    let code = e2e::normalize_code(input);
    let me = my_keys(api)?;
    let keys = &me["keys"];
    let (Some(rc_wrap), Some(kdf)) = (keys["mk_rc"].as_str(), keys["kdf"].as_str()) else { return Err(locked("Code ungültig.")) };
    if !e2e::valid_code(&code) {
        return Err(locked("Code ungültig."));
    }
    let kdf: Value = serde_json::from_str(kdf).map_err(|_| locked("Code ungültig."))?;
    let salt = e2e::unb64(kdf["rc"]["salt"].as_str().unwrap_or(""))?;
    let rounds = kdf["rc"]["rounds"].as_u64().unwrap_or(0) as u32;
    if rounds == 0 {
        return Err(locked("Code ungültig."));
    }
    let mut key = [0u8; 32];
    pbkdf2::pbkdf2_hmac::<Sha256>(code.as_bytes(), &salt, rounds, &mut key);
    let mk = e2e::open(&key, rc_wrap, "mk").map_err(|_| locked("Code falsch."))?;
    keep(api, &mk)?;
    api.call("PUT", "/api/keys", Some(&json!({"pub": keys["pub"], "priv": keys["priv"], "device": device(None)})))?;
    Ok(())
}

// ------------------------------------------------------------------ the store

#[derive(Clone, Debug, Default)]
pub struct Node {
    pub id: String,
    pub space: String,
    pub parent: Option<String>,
    pub dir: bool,
    pub name: String,
    pub size: u64,
    pub mtime: i64,
    pub mime: String,
    pub sha: String,
    pub prefix: String,
    /// photo data: w, h, lat, lon, cam, dur, tz, taken, place, desc
    pub x: Value,
    pub deleted: bool,
    pub updated: i64,
    pub by: String,
    pub fk: Vec<u8>,
}

impl Node {
    pub fn is_media(&self) -> bool {
        !self.dir && (self.mime.starts_with("image/") || self.mime.starts_with("video/"))
    }
    pub fn taken(&self) -> i64 {
        self.x["taken"].as_i64().unwrap_or(self.mtime)
    }
}

#[derive(Default)]
pub struct Store {
    pub me: String,
    pub spaces: HashMap<String, SpaceKey>,
    seq: i64,
    purged: i64,
    raw: HashMap<String, Value>,
    pub nodes: HashMap<String, Node>,
    pub favorites: HashSet<String>,
    /// album id -> (name, node ids); only albums of known spaces
    pub albums: HashMap<String, (String, Vec<String>)>,
    /// entries of the feed copy that the running full walk has not confirmed yet
    unseen: HashSet<String>,
}

fn s(v: &Value) -> String {
    v.as_str().unwrap_or("").to_string()
}

impl Store {
    pub fn new(me: &str, spaces: HashMap<String, SpaceKey>) -> Self {
        Self { me: me.to_string(), spaces, ..Default::default() }
    }

    fn own(&self) -> String {
        format!("own:{}", self.me)
    }

    fn decrypt(&self, r: &Value) -> Option<Node> {
        let sk = self.spaces.get(r["space"].as_str()?)?;
        let id = r["id"].as_str()?;
        let fk = sk.unwrap_fk(id, r["fkwrap"].as_str()?, r["fkwrap_kind"].as_str().unwrap_or("rk")).ok()?;
        let m: Value = serde_json::from_slice(&e2e::open(&fk, r["meta"].as_str()?, &format!("meta:{id}")).ok()?).ok()?;
        Some(Node {
            id: id.to_string(),
            space: s(&r["space"]),
            parent: r["parent"].as_str().map(str::to_string),
            dir: r["kind"].as_str() == Some("dir"),
            name: s(&m["n"]),
            size: m["s"].as_u64().unwrap_or(0),
            mtime: m["m"].as_i64().unwrap_or_else(|| r["updated_at"].as_i64().unwrap_or(0)),
            mime: s(&m["t"]),
            sha: s(&m["h"]),
            prefix: s(&m["np"]),
            x: m.get("x").cloned().unwrap_or(Value::Null),
            deleted: !r["deleted_at"].is_null(),
            updated: r["updated_at"].as_i64().unwrap_or(0),
            by: s(&r["by"]),
            fk,
        })
    }

    fn apply(&mut self, r: Value) {
        let Some(id) = r["id"].as_str().map(str::to_string) else { return };
        match self.decrypt(&r) {
            Some(n) => {
                self.nodes.insert(id.clone(), n);
            }
            None => {
                self.nodes.remove(&id);
            }
        }
        self.raw.insert(id, r);
    }

    /// Pulls all changes since the last call. Returns how many entries changed.
    pub fn sync(&mut self, api: &dyn Api) -> Result<usize> {
        let mut changed = 0;
        loop {
            let from = self.seq;
            let r = api.call("GET", &format!("/api/store/changes?since={from}&v=2"), None)?;
            let purged = r["purged"].as_i64().unwrap_or(0);
            if from > 0 && purged > self.purged {
                // removed for good since my copy: build it again
                self.raw.clear();
                self.nodes.clear();
                self.favorites.clear();
                self.albums.clear();
                self.unseen.clear();
                self.seq = 0;
                self.purged = purged;
                continue;
            }
            if from == 0 {
                self.purged = purged;
            }
            for n in r["nodes"].as_array().cloned().unwrap_or_default() {
                self.unseen.remove(n["id"].as_str().unwrap_or(""));
                self.apply(n);
                changed += 1;
            }
            for f in r["flags"].as_array().into_iter().flatten() {
                let id = s(&f["node"]);
                if f["favorite"].as_bool() == Some(true) {
                    self.favorites.insert(id);
                } else {
                    self.favorites.remove(&id);
                }
                changed += 1;
            }
            for a in r["albums"].as_array().into_iter().flatten() {
                let id = s(&a["id"]);
                let name = self
                    .spaces
                    .get(a["space"].as_str().unwrap_or(""))
                    .and_then(|sk| e2e::open(&sk.nk, a["meta"].as_str()?, &format!("album:{id}")).ok())
                    .and_then(|b| String::from_utf8(b).ok());
                match name {
                    Some(name) if a["deleted"].as_bool() != Some(true) => {
                        let items = a["items"].as_array().into_iter().flatten().map(s).collect();
                        self.albums.insert(id, (name, items));
                    }
                    _ => {
                        self.albums.remove(&id);
                    }
                }
                changed += 1;
            }
            self.seq = r["seq"].as_i64().unwrap_or(from).max(from);
            if r["more"].as_bool() != Some(true) {
                break;
            }
        }
        // removed for good while the program was closed: the walk from 0 does not bring them any more
        for id in std::mem::take(&mut self.unseen) {
            self.raw.remove(&id);
            self.nodes.remove(&id);
            changed += 1;
        }
        Ok(changed)
    }

    /// "Galerie/2026/05/x.jpg" or "Familie/Galerie/…" of a node.
    pub fn path(&self, n: &Node) -> String {
        let mut parts = vec![n.name.clone()];
        let mut cur = n.parent.clone();
        let mut guard = 0;
        while let Some(p) = cur {
            let Some(pn) = self.nodes.get(&p) else { break };
            parts.push(pn.name.clone());
            cur = pn.parent.clone();
            guard += 1;
            if guard > 64 {
                break;
            }
        }
        if n.space == "family" {
            parts.push(FAMILY.into());
        }
        parts.reverse();
        parts.join("/")
    }

    /// Photos and videos of the gallery (own "Galerie/…" and "Familie/Galerie/…"), not in the trash.
    pub fn photos(&self) -> Vec<&Node> {
        let mut v: Vec<&Node> = self
            .nodes
            .values()
            .filter(|n| n.is_media() && !n.deleted && !self.in_deleted_dir(n))
            .filter(|n| {
                let p = self.path(n);
                // family: every photo counts, like in the BCC Gallerie (also Familie/Familien-Laptop/…)
                p.starts_with(&format!("{GALLERY}/")) || n.space == "family"
            })
            .collect();
        v.sort_by_key(|n| std::cmp::Reverse(n.taken()));
        v
    }

    fn in_deleted_dir(&self, n: &Node) -> bool {
        let mut cur = n.parent.clone();
        while let Some(p) = cur {
            match self.nodes.get(&p) {
                Some(pn) if pn.deleted => return true,
                Some(pn) => cur = pn.parent.clone(),
                None => return false,
            }
        }
        false
    }

    /// Deleted photos (trash), newest first.
    pub fn trash(&self) -> Vec<&Node> {
        let mut v: Vec<&Node> = self.nodes.values().filter(|n| n.is_media() && n.deleted).collect();
        v.sort_by_key(|n| std::cmp::Reverse(n.updated));
        v
    }

    fn space_of(&self, dir: &str) -> Result<(String, Vec<String>)> {
        let mut parts: Vec<String> = dir.split('/').filter(|p| !p.is_empty()).map(str::to_string).collect();
        let mut space = self.own();
        if parts.first().map(String::as_str) == Some(FAMILY) {
            space = "family".into();
            parts.remove(0);
        }
        if !self.spaces.contains_key(&space) {
            return Err(locked(if space == "family" { "Kein Zugang zum Familienordner." } else { "Kein Schlüssel für die eigenen Dateien." }));
        }
        Ok((space, parts))
    }

    fn child_dir(&self, space: &str, parent: &Option<String>, name: &str) -> Option<String> {
        self.nodes
            .values()
            .filter(|n| n.dir && !n.deleted && n.space == space && &n.parent == parent && n.name == name)
            .max_by_key(|n| n.updated)
            .map(|n| n.id.clone())
    }
    #[allow(clippy::too_many_arguments)]
    fn body(&self, id: &str, space: &str, parent: &Option<String>, dir: bool, fk: &[u8], meta: &Value, size: u64, fp: Option<String>) -> Result<Value> {
        let sk = self.spaces.get(space).ok_or_else(|| anyhow!("Kein Schlüssel"))?;
        let mut b = json!({
            "space": space, "parent": parent, "kind": if dir { "dir" } else { "file" },
            "meta": e2e::seal(fk, &serde_json::to_vec(meta)?, &format!("meta:{id}"))?,
            "fkwrap": sk.wrap_fk(id, fk)?, "fkwrap_kind": "rk",
            "size": if dir { 0 } else { e2e::round_size(size) }, "chunks": if dir { 0 } else { e2e::chunks_for(size) },
        });
        if let Some(fp) = fp {
            b["fp"] = json!(fp);
        }
        Ok(b)
    }

    /// Folder id for a path like "Galerie/2026/05" (made on the way); (space, id).
    pub fn mkdirs(&mut self, api: &dyn Api, dir: &str) -> Result<(String, Option<String>)> {
        let (space, parts) = self.space_of(dir)?;
        let mut cur: Option<String> = None;
        for p in parts {
            cur = Some(match self.child_dir(&space, &cur, &p) {
                Some(id) => id,
                None => {
                    let id = e2e::new_id();
                    let fk = e2e::new_key();
                    let now = chrono::Utc::now().timestamp();
                    let meta = json!({"n": p, "s": 0, "m": now});
                    api.call("PUT", &format!("/api/store/nodes/{id}"), Some(&self.body(&id, &space, &cur, true, &fk, &meta, 0, None)?))?;
                    self.nodes.insert(
                        id.clone(),
                        Node { id: id.clone(), space: space.clone(), parent: cur.clone(), dir: true, name: p, updated: i64::MAX, fk: fk.to_vec(), ..Default::default() },
                    );
                    id
                }
            });
        }
        Ok((space, cur))
    }

    /// SHA-256 of a file (hex) and its fingerprint in the space of `dir`.
    pub fn fingerprint(&self, dir: &str, sha: &[u8]) -> Result<String> {
        let (space, _) = self.space_of(dir)?;
        Ok(e2e::fp(&self.spaces[&space].fp_key, sha))
    }

    /// Which of these fingerprints the space of `dir` already has.
    pub fn exists(&self, api: &dyn Api, dir: &str, fps: &[String]) -> Result<HashSet<String>> {
        let (space, _) = self.space_of(dir)?;
        let mut have = HashSet::new();
        for part in fps.chunks(5000) {
            let r = api.call("POST", "/api/store/exists", Some(&json!({"space": space, "fps": part})))?;
            have.extend(r["have"].as_array().into_iter().flatten().map(s));
        }
        Ok(have)
    }

    /// Uploads `file` as `dir/name`. `x` = photo data, `thumbs` = JPEG previews (256 / 1024). Returns the node id.
    #[allow(clippy::too_many_arguments)]
    pub fn upload(
        &mut self,
        api: &dyn Api,
        file: &Path,
        dir: &str,
        name: &str,
        mtime: i64,
        mime: &str,
        x: Value,
        thumbs: &[(u32, Vec<u8>)],
    ) -> Result<String> {
        let sha = sha256_file(file)?;
        let size = std::fs::metadata(file)?.len();
        let (space, parent) = self.mkdirs(api, dir)?;
        let fp = e2e::fp(&self.spaces[&space].fp_key, &sha);
        let id = e2e::new_id();
        let fk = e2e::new_key();
        let prefix = e2e::random::<8>();
        let mut meta = json!({"n": name, "s": size, "m": mtime, "h": e2e::hex(&sha), "np": e2e::b64(&prefix)});
        if !mime.is_empty() {
            meta["t"] = json!(mime);
        }
        if x.is_object() {
            meta["x"] = x.clone();
        }
        api.call("PUT", &format!("/api/store/nodes/{id}"), Some(&self.body(&id, &space, &parent, false, &fk, &meta, size, Some(fp))?))?;
        for (sz, jpeg) in thumbs {
            if jpeg.len() as u64 <= 500 * 1024 {
                let sealed = e2e::seal_raw(&fk, jpeg, &format!("thumb:{id}:{sz}"), None)?;
                api.put_bytes(&format!("/api/store/nodes/{id}/thumbs/{sz}"), &sealed)?;
            }
        }
        let chunks = e2e::chunks_for(size);
        let mut f = std::fs::File::open(file)?;
        let mut h = Sha256::new();
        let mut buf = vec![0u8; CHUNK];
        for c in 0..chunks {
            let want = (size - c * CHUNK as u64).min(CHUNK as u64) as usize;
            f.read_exact(&mut buf[..want]).context("Die Datei hat sich beim Hochladen geändert.")?;
            h.update(&buf[..want]);
            let last = c + 1 == chunks;
            if last && h.clone().finalize().as_slice() != sha {
                bail!("Die Datei hat sich beim Hochladen geändert.");
            }
            let sealed = e2e::chunk_seal(&fk, &prefix, &id, c as u32, last, &buf[..want])?;
            api.put_bytes(&format!("/api/store/nodes/{id}/chunks/{c}"), &sealed)?;
        }
        self.nodes.insert(
            id.clone(),
            Node {
                id: id.clone(),
                space,
                parent,
                name: name.into(),
                size,
                mtime,
                mime: mime.into(),
                sha: e2e::hex(&sha),
                prefix: e2e::b64(&prefix),
                x,
                updated: i64::MAX,
                by: self.me.clone(),
                fk: fk.to_vec(),
                ..Default::default()
            },
        );
        Ok(id)
    }

    fn node(&self, id: &str) -> Result<&Node> {
        self.nodes.get(id).ok_or_else(|| anyhow!("Nicht mehr auf dem NAS."))
    }

    /// Decrypted JPEG preview (256 or 1024).
    pub fn thumb(&self, api: &dyn Api, id: &str, size: u32) -> Result<Vec<u8>> {
        let n = self.node(id)?;
        let raw = api.get_bytes(&format!("/api/store/nodes/{id}/thumbs/{size}"), THUMB_LIMIT)?;
        e2e::open_raw(&n.fk, &raw, &format!("thumb:{id}:{size}"))
    }

    /// Downloads and decrypts the whole file to `dest` (via a .part file).
    pub fn download(&self, api: &dyn Api, id: &str, dest: &Path) -> Result<()> {
        use std::io::Write;
        let n = self.node(id)?;
        let prefix = e2e::unb64(&n.prefix)?;
        let chunks = e2e::chunks_for(n.size).max(1);
        if let Some(parent) = dest.parent() {
            std::fs::create_dir_all(parent)?;
        }
        let part = dest.with_extension("part");
        let result = (|| -> Result<()> {
            let mut f = std::fs::File::create(&part)?;
            let mut h = Sha256::new();
            for c in 0..chunks {
                let raw = api.get_bytes(&format!("/api/store/nodes/{id}/chunks/{c}"), CHUNK as u64 + 64)?;
                let plain = e2e::chunk_open(&n.fk, &prefix, id, c as u32, c + 1 == chunks, &raw)?;
                h.update(&plain);
                f.write_all(&plain)?;
            }
            f.flush()?;
            if !n.sha.is_empty() && e2e::hex(&h.finalize()) != n.sha {
                bail!("Die Datei auf dem NAS ist beschädigt.");
            }
            Ok(())
        })();
        if result.is_err() {
            let _ = std::fs::remove_file(&part);
            return result;
        }
        std::fs::rename(&part, dest)?;
        Ok(())
    }

    fn mark(&mut self, ids: &[String], deleted: bool) {
        for id in ids {
            if let Some(n) = self.nodes.get_mut(id) {
                n.deleted = deleted;
            }
        }
    }

    /// Into the NAS trash (30 days).
    pub fn delete(&mut self, api: &dyn Api, ids: &[String]) -> Result<()> {
        for part in ids.chunks(1000) {
            api.call("POST", "/api/store/delete", Some(&json!({"ids": part})))?;
            self.mark(part, true);
        }
        Ok(())
    }

    pub fn restore(&mut self, api: &dyn Api, ids: &[String]) -> Result<()> {
        for part in ids.chunks(1000) {
            api.call("POST", "/api/store/restore", Some(&json!({"ids": part})))?;
            self.mark(part, false);
        }
        Ok(())
    }

    pub fn set_favorite(&mut self, api: &dyn Api, ids: &[String], favorite: bool) -> Result<()> {
        for id in ids {
            api.call("POST", "/api/store/flags", Some(&json!({"id": id, "favorite": favorite})))?;
            if favorite {
                self.favorites.insert(id.clone());
            } else {
                self.favorites.remove(id);
            }
        }
        Ok(())
    }

    /// Feed copy for the next start (only encrypted rows, the server's own format).
    pub fn save_feed(&self, file: &Path) -> Result<()> {
        let rows: Vec<&Value> = self.raw.values().collect();
        let data = serde_json::to_vec(&json!({"seq": self.seq, "purged": self.purged, "rows": rows}))?;
        let tmp = file.with_extension("tmp");
        std::fs::write(&tmp, data)?;
        std::fs::rename(tmp, file)?;
        Ok(())
    }

    /// Loads the feed copy; flags and albums come again with the next full sync, so they start at 0.
    pub fn load_feed(&mut self, file: &Path) {
        let Ok(data) = std::fs::read(file) else { return };
        let Ok(v) = serde_json::from_slice::<Value>(&data) else { return };
        for r in v["rows"].as_array().cloned().unwrap_or_default() {
            self.apply(r);
        }
        // flags/albums are not in the copy: fetch everything again, but keep the decrypted nodes for an instant view
        self.unseen = self.raw.keys().cloned().collect();
        self.seq = 0;
        self.purged = v["purged"].as_i64().unwrap_or(0);
    }
}

pub fn sha256_file(file: &Path) -> Result<[u8; 32]> {
    let mut f = std::fs::File::open(file)?;
    let mut h = Sha256::new();
    let mut buf = vec![0u8; 1024 * 1024];
    loop {
        let n = f.read(&mut buf)?;
        if n == 0 {
            break;
        }
        h.update(&buf[..n]);
    }
    Ok(h.finalize().into())
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::Mutex;

    /// In-memory server: keeps what the client sends, answers the feed like routes_store.py.
    #[derive(Default)]
    struct Fake {
        nodes: Mutex<Vec<Value>>,
        blobs: Mutex<HashMap<String, Vec<u8>>>,
        flags: Mutex<Vec<Value>>,
        seq: Mutex<i64>,
    }

    impl Api for Fake {
        fn call(&self, method: &str, path: &str, body: Option<&Value>) -> Result<Value> {
            let mut seq = self.seq.lock().unwrap();
            if let Some(id) = path.strip_prefix("/api/store/nodes/") {
                *seq += 1;
                let mut b = body.unwrap().clone();
                b["id"] = json!(id);
                b["seq"] = json!(*seq);
                b["updated_at"] = json!(*seq);
                b["deleted_at"] = Value::Null;
                b["by"] = json!("anna");
                let mut n = self.nodes.lock().unwrap();
                n.retain(|x| x["id"] != json!(id));
                n.push(b);
                return Ok(json!({"ok": true}));
            }
            match (method, path) {
                ("GET", p) if p.starts_with("/api/store/changes") => {
                    let since: i64 = p.split("since=").nth(1).unwrap().split('&').next().unwrap().parse().unwrap();
                    let nodes: Vec<Value> = self.nodes.lock().unwrap().iter().filter(|n| n["seq"].as_i64().unwrap() > since).cloned().collect();
                    let flags: Vec<Value> = if since == 0 { self.flags.lock().unwrap().clone() } else { vec![] };
                    Ok(json!({"nodes": nodes, "flags": flags, "albums": [], "seq": *seq, "more": false, "purged": 0}))
                }
                ("POST", "/api/store/delete") | ("POST", "/api/store/restore") => {
                    let del = path.ends_with("delete");
                    for id in body.unwrap()["ids"].as_array().unwrap() {
                        *seq += 1;
                        for n in self.nodes.lock().unwrap().iter_mut().filter(|n| &n["id"] == id) {
                            n["deleted_at"] = if del { json!(1) } else { Value::Null };
                            n["seq"] = json!(*seq);
                        }
                    }
                    Ok(json!({"ok": true}))
                }
                ("POST", "/api/store/flags") => {
                    self.flags.lock().unwrap().push(json!({"node": body.unwrap()["id"], "favorite": body.unwrap()["favorite"]}));
                    Ok(json!({"ok": true}))
                }
                ("POST", "/api/store/exists") => {
                    let have: Vec<Value> = self
                        .nodes
                        .lock()
                        .unwrap()
                        .iter()
                        .filter(|n| body.unwrap()["fps"].as_array().unwrap().contains(&n["fp"]))
                        .map(|n| n["fp"].clone())
                        .collect();
                    Ok(json!({"have": have}))
                }
                _ => bail!("unerwartet: {method} {path}"),
            }
        }
        fn put_bytes(&self, path: &str, data: &[u8]) -> Result<()> {
            self.blobs.lock().unwrap().insert(path.to_string(), data.to_vec());
            Ok(())
        }
        fn get_bytes(&self, path: &str, _limit: u64) -> Result<Vec<u8>> {
            self.blobs.lock().unwrap().get(path).cloned().ok_or_else(|| anyhow!("404"))
        }
    }

    fn spaces() -> HashMap<String, SpaceKey> {
        let mut m = HashMap::new();
        m.insert("own:anna".into(), SpaceKey::new("own:anna", &[7u8; 32]).unwrap());
        m.insert("family".into(), SpaceKey::new("family", &[9u8; 32]).unwrap());
        m
    }

    fn temp(name: &str) -> std::path::PathBuf {
        let d = std::env::temp_dir().join(format!("ms-store-test-{}-{name}", std::process::id()));
        std::fs::create_dir_all(&d).unwrap();
        d
    }

    #[test]
    fn upload_then_other_client_sees_and_downloads() {
        let api = Fake::default();
        let dir = temp("roundtrip");
        let file = dir.join("a.jpg");
        let content: Vec<u8> = (0..(CHUNK + 1234)).map(|i| (i % 251) as u8).collect();
        std::fs::write(&file, &content).unwrap();

        let mut up = Store::new("anna", spaces());
        let id = up
            .upload(&api, &file, "Galerie/2026/05", "a.jpg", 100, "image/jpeg", json!({"taken": 1_700_000_000, "w": 4, "h": 3}), &[(256, b"thumbjpeg".to_vec())])
            .unwrap();

        // a second client (other PC) only knows the keys
        let mut other = Store::new("anna", spaces());
        other.sync(&api).unwrap();
        let photos = other.photos();
        assert_eq!(photos.len(), 1);
        assert_eq!(photos[0].id, id);
        assert_eq!(other.path(photos[0]), "Galerie/2026/05/a.jpg");
        assert_eq!(photos[0].taken(), 1_700_000_000);
        assert_eq!(other.thumb(&api, &id, 256).unwrap(), b"thumbjpeg");
        let back = dir.join("back.jpg");
        other.download(&api, &id, &back).unwrap();
        assert_eq!(std::fs::read(&back).unwrap(), content);

        // nothing readable on the server
        let server = serde_json::to_string(&*api.nodes.lock().unwrap()).unwrap();
        assert!(!server.contains("a.jpg") && !server.contains("Galerie") && !server.contains("1700000000"));

        // same content again: the server knows the fingerprint
        let fp = other.fingerprint("Galerie/2026/05", &sha256_file(&file).unwrap()).unwrap();
        assert!(other.exists(&api, "Galerie", std::slice::from_ref(&fp)).unwrap().contains(&fp));
        // other space: different fingerprint
        assert_ne!(other.fingerprint("Familie/Galerie", &sha256_file(&file).unwrap()).unwrap(), fp);

        // trash + restore + favorite
        other.delete(&api, std::slice::from_ref(&id)).unwrap();
        let mut third = Store::new("anna", spaces());
        third.sync(&api).unwrap();
        assert!(third.photos().is_empty());
        assert_eq!(third.trash().len(), 1);
        third.restore(&api, std::slice::from_ref(&id)).unwrap();
        third.set_favorite(&api, std::slice::from_ref(&id), true).unwrap();
        let mut fourth = Store::new("anna", spaces());
        fourth.sync(&api).unwrap();
        assert_eq!(fourth.photos().len(), 1);
        assert!(fourth.favorites.contains(&id));
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn photo_removed_for_good_while_closed_does_not_stay() {
        let api = Fake::default();
        let dir = temp("ghost");
        let mut st = Store::new("anna", spaces());
        for name in ["a.jpg", "b.jpg"] {
            std::fs::write(dir.join(name), name).unwrap();
            st.upload(&api, &dir.join(name), "Galerie/2026/05", name, 1, "image/jpeg", Value::Null, &[]).unwrap();
        }
        let mut st = Store::new("anna", spaces());
        st.sync(&api).unwrap();
        let gone = st.photos().iter().find(|n| n.name == "a.jpg").unwrap().id.clone();
        st.save_feed(&dir.join("feed.json")).unwrap();

        // the program is closed; the photo is deleted and the trash emptied on another device
        api.nodes.lock().unwrap().retain(|n| n["id"] != json!(gone));

        let mut st = Store::new("anna", spaces());
        st.load_feed(&dir.join("feed.json"));
        assert_eq!(st.photos().len(), 2, "the copy is there at once");
        st.sync(&api).unwrap();
        assert_eq!(st.photos().iter().map(|n| n.name.as_str()).collect::<Vec<_>>(), vec!["b.jpg"]);
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn family_path_and_missing_space() {
        let api = Fake::default();
        let dir = temp("family");
        let file = dir.join("f.png");
        std::fs::write(&file, b"png").unwrap();
        let mut st = Store::new("anna", spaces());
        st.upload(&api, &file, "Familie/Galerie/2025/01", "f.png", 1, "image/png", Value::Null, &[]).unwrap();
        let mut other = Store::new("anna", spaces());
        other.sync(&api).unwrap();
        assert_eq!(other.path(other.photos()[0]), "Familie/Galerie/2025/01/f.png");
        // without the family key the family photo is invisible and uploads there are refused
        let mut own_only = spaces();
        own_only.remove("family");
        let mut no_family = Store::new("anna", own_only);
        no_family.sync(&api).unwrap();
        assert!(no_family.photos().is_empty());
        let err = no_family.upload(&api, &file, "Familie/Galerie", "g.png", 1, "image/png", Value::Null, &[]).unwrap_err();
        assert!(is_locked(&err));
        std::fs::remove_dir_all(dir).unwrap();
    }

    /// Answers /api/store/spaces like the server for a family device and records join requests.
    struct DeviceServer {
        spaces: Value,
        requests: Mutex<Vec<Value>>,
    }

    impl Api for DeviceServer {
        fn call(&self, method: &str, path: &str, body: Option<&Value>) -> Result<Value> {
            match (method, path) {
                ("GET", "/api/store/spaces") => Ok(self.spaces.clone()),
                ("POST", "/api/store/devices/request") => {
                    self.requests.lock().unwrap().push(body.unwrap().clone());
                    Ok(json!({"ok": true, "member": false}))
                }
                _ => bail!("unerwartet: {method} {path}"),
            }
        }
        fn put_bytes(&self, _: &str, _: &[u8]) -> Result<()> {
            unreachable!()
        }
        fn get_bytes(&self, _: &str, _: u64) -> Result<Vec<u8>> {
            unreachable!()
        }
    }

    #[test]
    fn device_waits_for_approval_and_asks_once_per_try() {
        let d = e2e::new_scalar();
        let api = DeviceServer { spaces: json!({"spaces": [], "creatable": []}), requests: Mutex::default() };
        let Err(err) = load_device_spaces(&api, &d) else { panic!("not locked") };
        assert!(is_locked(&err));
        assert!(err.to_string().contains("Familiengerät freischalten"));
        let req = api.requests.lock().unwrap();
        assert_eq!(req.len(), 1);
        assert_eq!(req[0]["pub"], json!(e2e::b64(&e2e::public_from_scalar(&d).unwrap())));
    }

    #[test]
    fn approved_device_opens_family_space() {
        let d = e2e::new_scalar();
        let family = [9u8; 32];
        let pubk = e2e::b64(&e2e::public_from_scalar(&family).unwrap());
        let wrap = e2e::ecies_wrap(&e2e::public_from_scalar(&d).unwrap(), &family, e2e::INFO_SPACE, "space:family").unwrap();
        let api = DeviceServer {
            spaces: json!({"spaces": [{"id": "family", "pub": pubk, "wrap": wrap}], "creatable": []}),
            requests: Mutex::default(),
        };
        let spaces = load_device_spaces(&api, &d).unwrap();
        assert_eq!(spaces.keys().collect::<Vec<_>>(), vec!["family"]);
        assert!(api.requests.lock().unwrap().is_empty());
    }

    #[test]
    fn device_already_member_with_other_key_says_so() {
        // BCC-Sync (anderer Schlüssel) ist schon freigeschaltet: der Server nimmt keine neue Anfrage an
        struct Member;
        impl Api for Member {
            fn call(&self, _: &str, path: &str, _: Option<&Value>) -> Result<Value> {
                Ok(if path == "/api/store/spaces" { json!({"spaces": []}) } else { json!({"ok": true, "member": true}) })
            }
            fn put_bytes(&self, _: &str, _: &[u8]) -> Result<()> {
                unreachable!()
            }
            fn get_bytes(&self, _: &str, _: u64) -> Result<Vec<u8>> {
                unreachable!()
            }
        }
        let Err(err) = load_device_spaces(&Member, &e2e::new_scalar()) else { panic!("not locked") };
        assert!(is_locked(&err));
        assert!(err.to_string().contains("BCC-Sync"), "{err}");
    }

    #[test]
    fn takes_device_key_from_bcc_sync_config() {
        let d = [5u8; 32];
        // BCC-Sync: DevKey = DPAPI(UTF-8(Base64(Schlüssel))); hier ohne DPAPI
        let cfg = json!({"Accounts": [
            {"Name": "anna", "DevKey": null},
            {"Name": "familien-laptop", "DevKey": e2e::b64(e2e::b64(&d).as_bytes())}
        ]})
        .to_string();
        let plain = |b: &[u8]| Some(b.to_vec());
        assert_eq!(key_from_bcc_sync(&cfg, "Familien-Laptop", plain), Some(d));
        assert_eq!(key_from_bcc_sync(&cfg, "anna", plain), None);
        assert_eq!(key_from_bcc_sync("kaputt", "familien-laptop", plain), None);
    }

    #[test]
    fn family_photos_outside_gallery_folder_are_listed() {
        // like the BCC Gallerie: every photo in the family space counts, e.g. Familie/Familien-Laptop/Fotos/…
        let api = Fake::default();
        let dir = temp("devicefolder");
        let file = dir.join("d.jpg");
        std::fs::write(&file, b"jpg").unwrap();
        let mut family_only = spaces();
        family_only.remove("own:anna");
        let mut st = Store::new("", family_only.clone());
        st.upload(&api, &file, "Familie/Familien-Laptop/Fotos/2026/12/12", "d.jpg", 1, "image/jpeg", Value::Null, &[]).unwrap();
        let mut person = Store::new("anna", spaces());
        person.sync(&api).unwrap();
        assert_eq!(person.path(person.photos()[0]), "Familie/Familien-Laptop/Fotos/2026/12/12/d.jpg");
        // the same picture is known for the family space, wherever it lies
        let fp = st.fingerprint("Familie", &sha256_file(&file).unwrap()).unwrap();
        assert!(st.exists(&api, "Familie", &[fp]).unwrap().len() == 1);
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn tampered_chunk_fails() {
        let api = Fake::default();
        let dir = temp("tamper");
        let file = dir.join("t.jpg");
        std::fs::write(&file, b"hello photo").unwrap();
        let mut st = Store::new("anna", spaces());
        let id = st.upload(&api, &file, "Galerie", "t.jpg", 1, "image/jpeg", Value::Null, &[]).unwrap();
        let key = format!("/api/store/nodes/{id}/chunks/0");
        api.blobs.lock().unwrap().get_mut(&key).unwrap()[0] ^= 1;
        assert!(st.download(&api, &id, &dir.join("out.jpg")).is_err());
        assert!(!dir.join("out.jpg").exists());
        std::fs::remove_dir_all(dir).unwrap();
    }
}
