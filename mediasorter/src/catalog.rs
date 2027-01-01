//! SQLite catalog: stores all media, folders and user data.
//!
//! One `Catalog` instance per thread (the connection is not `Sync`). Several
//! instances on the same file are possible thanks to WAL mode and `busy_timeout`.
//!
//! Paths are stored as UTF-8 text; folder prefixes are found with
//! range queries (`path > 'a/' AND path < 'a0'`), so that the
//! unique index on `path` is used.

use std::{
    collections::{HashMap, HashSet},
    path::{Path, PathBuf},
    time::{Duration, Instant},
};

use anyhow::{bail, Context, Result};
use chrono::{DateTime, Local, NaiveDateTime, Utc};
use rusqlite::{params, Connection, OptionalExtension, Row};

use crate::scanner::{GpsLocation, MediaKind, MediaRecord, MetadataItem};

pub type MediaId = i64;

/// Current version of the schema (`PRAGMA user_version`).
pub const SCHEMA_VERSION: i64 = MIGRATIONS.len() as i64;

/// Migrations; entry `i` lifts the schema from version `i` to `i + 1`.
const MIGRATIONS: &[&str] = &[r#"
CREATE TABLE roots (
    id        INTEGER PRIMARY KEY,
    path      TEXT NOT NULL UNIQUE,
    added_at  INTEGER NOT NULL
);
CREATE TABLE folders (
    id       INTEGER PRIMARY KEY,
    path     TEXT NOT NULL UNIQUE,
    root_id  INTEGER NULL REFERENCES roots(id) ON DELETE SET NULL
);
CREATE INDEX folders_root ON folders(root_id);
CREATE TABLE media (
    id              INTEGER PRIMARY KEY,
    path            TEXT NOT NULL UNIQUE,
    folder_id       INTEGER NOT NULL REFERENCES folders(id),
    kind            TEXT NOT NULL,
    size            INTEGER NOT NULL,
    mtime           INTEGER NOT NULL,
    captured_at     TEXT NULL,
    capture_offset  TEXT NULL,
    taken_ts        INTEGER NULL,
    width           INTEGER NULL,
    height          INTEGER NULL,
    duration        REAL NULL,
    camera_make     TEXT NULL,
    camera_model    TEXT NULL,
    lat             REAL NULL,
    lon             REAL NULL,
    settings_json   TEXT NULL,
    rating          INTEGER NOT NULL DEFAULT 0 CHECK (rating BETWEEN 0 AND 5),
    favorite        INTEGER NOT NULL DEFAULT 0,
    caption         TEXT NOT NULL DEFAULT '',
    place           TEXT NULL,
    country         TEXT NULL,
    content_hash    TEXT NULL,
    phash           INTEGER NULL,
    edit_json       TEXT NULL,
    faces_done      INTEGER NOT NULL DEFAULT 0,
    semantic_done   INTEGER NOT NULL DEFAULT 0,
    geo_done        INTEGER NOT NULL DEFAULT 0,
    xmp_mtime       INTEGER NULL,
    added_at        INTEGER NOT NULL
);
CREATE INDEX media_folder ON media(folder_id);
CREATE INDEX media_taken ON media(taken_ts);
CREATE INDEX media_hash ON media(content_hash);
CREATE TABLE tags (
    id    INTEGER PRIMARY KEY,
    name  TEXT NOT NULL UNIQUE COLLATE NOCASE
);
CREATE TABLE media_tags (
    media_id  INTEGER NOT NULL REFERENCES media(id) ON DELETE CASCADE,
    tag_id    INTEGER NOT NULL REFERENCES tags(id) ON DELETE CASCADE,
    PRIMARY KEY (media_id, tag_id)
) WITHOUT ROWID;
CREATE INDEX media_tags_tag ON media_tags(tag_id);
CREATE TABLE albums (
    id           INTEGER PRIMARY KEY,
    name         TEXT NOT NULL,
    created_at   INTEGER NOT NULL,
    cover_media  INTEGER NULL REFERENCES media(id) ON DELETE SET NULL
);
CREATE TABLE album_items (
    album_id  INTEGER NOT NULL REFERENCES albums(id) ON DELETE CASCADE,
    media_id  INTEGER NOT NULL REFERENCES media(id) ON DELETE CASCADE,
    position  INTEGER NOT NULL,
    PRIMARY KEY (album_id, media_id)
) WITHOUT ROWID;
CREATE INDEX album_items_media ON album_items(media_id);
CREATE TABLE persons (
    id          INTEGER PRIMARY KEY,
    name        TEXT NOT NULL,
    cover_face  INTEGER NULL REFERENCES faces(id) ON DELETE SET NULL,
    hidden      INTEGER NOT NULL DEFAULT 0
);
CREATE TABLE faces (
    id         INTEGER PRIMARY KEY,
    media_id   INTEGER NOT NULL REFERENCES media(id) ON DELETE CASCADE,
    x REAL NOT NULL, y REAL NOT NULL, w REAL NOT NULL, h REAL NOT NULL,
    score      REAL NOT NULL,
    embedding  BLOB NULL,
    person_id  INTEGER NULL REFERENCES persons(id) ON DELETE SET NULL,
    confirmed  INTEGER NOT NULL DEFAULT 0,
    ignored    INTEGER NOT NULL DEFAULT 0
);
-- Covering index for summing up the faces in load_all.
CREATE INDEX faces_media ON faces(media_id, ignored, person_id);
CREATE INDEX faces_person ON faces(person_id);
CREATE TABLE embeddings (
    media_id  INTEGER NOT NULL REFERENCES media(id) ON DELETE CASCADE,
    model     TEXT NOT NULL,
    vector    BLOB NOT NULL,
    PRIMARY KEY (media_id, model)
) WITHOUT ROWID;
CREATE TABLE settings (
    key    TEXT PRIMARY KEY,
    value  TEXT NOT NULL
) WITHOUT ROWID;
"#, r#"
CREATE TABLE nas_media (
    id        INTEGER PRIMARY KEY,
    sha256    TEXT NULL,
    archived  INTEGER NOT NULL DEFAULT 0,
    json      TEXT NOT NULL
);
CREATE INDEX nas_media_sha ON nas_media(sha256);
"#, r#"
-- Where taken_ts comes from, as in the NAS API: exif | filename | file (time of change).
ALTER TABLE media ADD COLUMN taken_src TEXT NULL;
UPDATE media SET taken_src = 'exif' WHERE captured_at IS NOT NULL;
"#, r#"
-- The app speaks English now: work out the names of the countries again and rename the camera details.
UPDATE media SET geo_done = 0 WHERE country IS NOT NULL;
UPDATE media SET settings_json = replace(replace(replace(replace(replace(replace(replace(replace(replace(replace(settings_json, '["Kleinbild-Brennweite",', '["Focal length (35 mm)",'),
    '["Belichtungszeit",', '["Shutter speed",'),
    '["Blende",', '["Aperture",'),
    '["Brennweite",', '["Focal length",'),
    '["Belichtungskorrektur",', '["Exposure correction",'),
    '["Belichtungsprogramm",', '["Exposure program",'),
    '["Messmodus",', '["Metering",'),
    '["Blitz",', '["Flash",'),
    '["Weißabgleich",', '["White balance",'),
    '["Objektiv",', '["Lens",')
WHERE settings_json IS NOT NULL;
"#];

/// List of columns for `MediaItem`, matching [`media_from_row`].
const MEDIA_COLUMNS: &str = "id, path, folder_id, kind, size, mtime, captured_at, capture_offset, taken_ts, \
     width, height, duration, camera_make, camera_model, lat, lon, settings_json, rating, favorite, caption, \
     place, country, content_hash, phash, edit_json, xmp_mtime, faces_done, semantic_done, geo_done, added_at, taken_src";

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Root {
    pub id: i64,
    pub path: PathBuf,
}

/// A medium with all its user data, the way the app keeps it in memory.
#[derive(Clone, Debug)]
pub struct MediaItem {
    pub id: MediaId,
    pub path: PathBuf,
    pub folder_id: i64,
    /// File/EXIF data in the format of the scanner (for the formatters in `library.rs`).
    pub record: MediaRecord,
    /// Local time taken as naive seconds (EXIF, otherwise file name, otherwise time of change in local time).
    pub taken_ts: Option<i64>,
    /// Where `taken_ts` comes from: `exif`, `filename` or `file` (time of change).
    pub taken_src: Option<String>,
    pub rating: u8,
    pub favorite: bool,
    pub caption: String,
    pub place: Option<String>,
    pub country: Option<String>,
    /// Tags, alphabetical (ignoring case).
    pub tags: Vec<String>,
    /// Ids of the albums that contain the medium.
    pub albums: Vec<i64>,
    /// Ids of the people on faces that are not ignored.
    pub persons: Vec<i64>,
    /// Number of faces that are not ignored.
    pub face_count: usize,
    pub content_hash: Option<String>,
    pub phash: Option<u64>,
    pub edit_json: Option<String>,
    pub xmp_mtime: Option<i64>,
    pub faces_done: bool,
    pub semantic_done: bool,
    pub geo_done: bool,
    /// Unix seconds of the time taken into the catalog.
    pub added_at: i64,
}

impl MediaItem {
    pub fn kind(&self) -> MediaKind {
        self.record.kind
    }

    pub fn file_name(&self) -> String {
        self.path
            .file_name()
            .map(|name| name.to_string_lossy().into_owned())
            .unwrap_or_else(|| self.path.to_string_lossy().into_owned())
    }

    /// Time taken as naive local time.
    pub fn taken(&self) -> Option<NaiveDateTime> {
        self.taken_ts
            .and_then(|ts| DateTime::from_timestamp(ts, 0))
            .map(|date| date.naive_utc())
    }

    pub fn has_gps(&self) -> bool {
        self.record.location.is_some()
    }
}

#[derive(Clone, Debug, PartialEq)]
pub struct FolderInfo {
    pub id: i64,
    pub path: PathBuf,
    /// Last component of the path (or the whole path for drive roots).
    pub name: String,
    pub root_id: Option<i64>,
    pub count: usize,
    /// Newest time taken (`taken_ts`, otherwise `mtime`).
    pub newest_ts: Option<i64>,
    /// Newest medium in the folder.
    pub cover: Option<MediaId>,
}

#[derive(Clone, Debug, PartialEq)]
pub struct AlbumInfo {
    pub id: i64,
    pub name: String,
    pub created_at: i64,
    pub count: usize,
    /// Cover that was set explicitly, otherwise the first element.
    pub cover: Option<MediaId>,
}

/// A newly found face (box normalised to 0..1, relative to the oriented picture).
#[derive(Clone, Debug, PartialEq)]
pub struct NewFace {
    pub x: f32,
    pub y: f32,
    pub w: f32,
    pub h: f32,
    pub score: f32,
    pub embedding: Vec<f32>,
}

#[derive(Clone, Debug, PartialEq)]
pub struct FaceRow {
    pub id: i64,
    pub media_id: MediaId,
    pub x: f32,
    pub y: f32,
    pub w: f32,
    pub h: f32,
    pub score: f32,
    pub embedding: Vec<f32>,
    pub person_id: Option<i64>,
    pub confirmed: bool,
    pub ignored: bool,
}

#[derive(Clone, Debug, PartialEq)]
pub struct PersonInfo {
    pub id: i64,
    pub name: String,
    pub cover_face: Option<i64>,
    pub hidden: bool,
    /// Number of assigned faces that are not ignored.
    pub face_count: usize,
    /// Medium of the cover face (or of the person's best face).
    pub cover_media: Option<MediaId>,
}

/// Background analyses whose open work [`Catalog::pending`] returns.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub enum Task {
    /// Content and perceptual hash (`content_hash IS NULL`), all media.
    Hash,
    /// Face detection (`faces_done = 0`), only pictures.
    Faces,
    /// Content search/CLIP (`semantic_done = 0`), only pictures.
    Semantic,
    /// Reverse geocoding (`geo_done = 0`), only media with GPS.
    Geo,
}

impl Task {
    fn pending_condition(self) -> &'static str {
        match self {
            Task::Hash => "content_hash IS NULL",
            Task::Faces => "faces_done = 0 AND kind = 'image'",
            Task::Semantic => "semantic_done = 0 AND kind = 'image'",
            Task::Geo => "geo_done = 0 AND lat IS NOT NULL AND lon IS NOT NULL",
        }
    }
}

pub struct Catalog {
    conn: Connection,
}

/// Puts a catalog aside that SQLite can no longer read (power cut, broken disk). Otherwise the program
/// would never get past "Bibliothek wird eingelesen" again. The file is kept; returns its new name.
pub fn set_aside_if_damaged(path: &Path) -> Option<PathBuf> {
    use rusqlite::ErrorCode::{DatabaseCorrupt, NotADatabase};
    if !path.is_file() {
        return None;
    }
    let error = Catalog::open(path).err()?;
    let damaged = error
        .chain()
        .filter_map(|cause| cause.downcast_ref::<rusqlite::Error>())
        .any(|cause| matches!(cause.sqlite_error_code(), Some(DatabaseCorrupt | NotADatabase)));
    if !damaged {
        return None;
    }
    let aside = path.with_extension(format!("beschaedigt-{}", chrono::Utc::now().timestamp()));
    std::fs::rename(path, &aside).ok()?;
    for part in ["-wal", "-shm"] {
        let with = |path: &Path| PathBuf::from(format!("{}{part}", path.display()));
        let _ = std::fs::rename(with(path), with(&aside));
    }
    Some(aside)
}

impl Catalog {
    /// Opens (or creates) the catalog file and migrates the schema.
    pub fn open(path: &Path) -> Result<Self> {
        if let Some(parent) = path
            .parent()
            .filter(|parent| !parent.as_os_str().is_empty())
        {
            std::fs::create_dir_all(parent).with_context(|| {
                format!(
                    "The catalog folder {} could not be created",
                    parent.display()
                )
            })?;
        }
        let conn = Connection::open(path)
            .with_context(|| format!("The catalog {} could not be opened", path.display()))?;
        conn.busy_timeout(BUSY_TIMEOUT)?;
        enable_wal(&conn)?;
        conn.pragma_update(None, "synchronous", "NORMAL")?;
        // Reads large catalogs faster (load_all).
        conn.pragma_update(None, "mmap_size", 256i64 * 1024 * 1024)?;
        conn.pragma_update(None, "cache_size", -32_000i64)?;
        Self::init(conn)
    }

    pub fn open_in_memory() -> Result<Self> {
        Self::init(
            Connection::open_in_memory()
                .context("The catalog in memory could not be created")?,
        )
    }

    fn init(conn: Connection) -> Result<Self> {
        conn.busy_timeout(BUSY_TIMEOUT)?;
        conn.pragma_update(None, "foreign_keys", "ON")?;
        conn.pragma_update(None, "temp_store", "MEMORY")?;
        conn.set_prepared_statement_cache_capacity(64);
        let catalog = Self { conn };
        catalog.migrate()?;
        Ok(catalog)
    }

    fn migrate(&self) -> Result<()> {
        if self.schema_version()? == SCHEMA_VERSION {
            return Ok(());
        }
        // Only read the version under the write lock: if several threads open
        // a new catalog at the same time, only the first one migrates.
        self.with_tx(|conn| {
            let version: i64 = conn.pragma_query_value(None, "user_version", |row| row.get(0))?;
            if version > SCHEMA_VERSION {
                bail!(
                    "The catalog comes from a newer version of MediaSorter \
                     (schema {version}, supported up to {SCHEMA_VERSION})."
                );
            }
            for (index, migration) in MIGRATIONS.iter().enumerate().skip(version.max(0) as usize) {
                let target = index as i64 + 1;
                conn.execute_batch(migration).with_context(|| {
                    format!("Moving the catalog to version {target} did not work")
                })?;
                conn.pragma_update(None, "user_version", target)?;
            }
            if version < 3 {
                backfill_taken_src(conn)?;
            }
            Ok(())
        })
    }

    /// Direct access to the connection (for special queries).
    pub fn connection(&self) -> &Connection {
        &self.conn
    }

    pub fn schema_version(&self) -> Result<i64> {
        Ok(self
            .conn
            .pragma_query_value(None, "user_version", |row| row.get(0))?)
    }

    /// Runs `f` in a transaction. Nested calls use savepoints,
    /// so that catalog methods work inside [`Catalog::transaction`].
    fn with_tx<T>(&self, f: impl FnOnce(&Connection) -> Result<T>) -> Result<T> {
        /// Rolls back on errors *and* on panic, so that the write lock
        /// never blocks other connections for good.
        struct RollbackGuard<'a> {
            catalog: &'a Catalog,
            outer: bool,
            armed: bool,
        }
        impl Drop for RollbackGuard<'_> {
            fn drop(&mut self) {
                if self.armed {
                    let _ = self.catalog.rollback(self.outer);
                }
            }
        }

        let outer = self.conn.is_autocommit();
        self.conn.execute_batch(if outer {
            "BEGIN IMMEDIATE"
        } else {
            "SAVEPOINT catalog_sp"
        })?;
        let mut guard = RollbackGuard {
            catalog: self,
            outer,
            armed: true,
        };
        let value = f(&self.conn)?;
        self.conn.execute_batch(if outer {
            "COMMIT"
        } else {
            "RELEASE catalog_sp"
        })?;
        guard.armed = false;
        Ok(value)
    }

    fn rollback(&self, outer: bool) -> rusqlite::Result<()> {
        if outer {
            self.conn.execute_batch("ROLLBACK")
        } else {
            self.conn
                .execute_batch("ROLLBACK TO catalog_sp; RELEASE catalog_sp")
        }
    }

    /// Bundles several catalog operations in one transaction (much faster
    /// with many writes). On `Err` everything is rolled back.
    pub fn transaction<T>(&self, f: impl FnOnce(&Catalog) -> Result<T>) -> Result<T> {
        self.with_tx(|_| f(self))
    }

    // ------------------------------------------------------------------ roots

    /// Adds a watched folder (idempotent) and assigns existing
    /// folders below it.
    pub fn add_root(&self, path: &Path) -> Result<i64> {
        let path = absolute(path);
        let text = normalized_text(&path)?;
        self.with_tx(|conn| {
            conn.execute(
                "INSERT INTO roots(path, added_at) VALUES (?1, ?2) ON CONFLICT(path) DO NOTHING",
                params![text, now()],
            )?;
            let id: i64 =
                conn.query_row("SELECT id FROM roots WHERE path = ?1", [text], |row| {
                    row.get(0)
                })?;
            reassign_folder_roots(conn)?;
            Ok(id)
        })
    }

    /// Removes a watched folder with all catalog entries below it
    /// (unless they are below another root). Files are left alone.
    pub fn remove_root(&self, id: i64) -> Result<()> {
        self.with_tx(|conn| {
            let path: Option<String> = conn
                .query_row("SELECT path FROM roots WHERE id = ?1", [id], |row| {
                    row.get(0)
                })
                .optional()?;
            let Some(path) = path else {
                return Ok(());
            };
            conn.execute("DELETE FROM roots WHERE id = ?1", [id])?;
            let others: Vec<String> = root_texts(conn)?
                .into_iter()
                .map(|(_, root)| root)
                .collect();
            let covered = |candidate: &str| {
                others
                    .iter()
                    .any(|other| is_same_or_inside(candidate, other))
            };
            if !covered(&path) {
                let (lower, upper) = prefix_range(&path);
                let ids: Vec<i64> = {
                    let mut statement = conn.prepare(
                        "SELECT id, path FROM media WHERE path = ?1 OR (path > ?2 AND path < ?3)",
                    )?;
                    let rows = statement.query_map(params![path, lower, upper], |row| {
                        Ok((row.get::<_, i64>(0)?, row.get::<_, String>(1)?))
                    })?;
                    let mut ids = Vec::new();
                    for row in rows {
                        let (media_id, media_path) = row?;
                        if !covered(&media_path) {
                            ids.push(media_id);
                        }
                    }
                    ids
                };
                let mut delete = conn.prepare_cached("DELETE FROM media WHERE id = ?1")?;
                for media_id in ids {
                    delete.execute([media_id])?;
                }
                drop(delete);
                delete_empty_folders(conn)?;
                delete_unused_tags(conn)?;
            }
            reassign_folder_roots(conn)?;
            Ok(())
        })
    }

    pub fn roots(&self) -> Result<Vec<Root>> {
        let mut statement = self
            .conn
            .prepare_cached("SELECT id, path FROM roots ORDER BY path")?;
        let rows = statement.query_map([], |row| {
            Ok(Root {
                id: row.get(0)?,
                path: PathBuf::from(row.get::<_, String>(1)?),
            })
        })?;
        Ok(rows.collect::<rusqlite::Result<_>>()?)
    }

    // ------------------------------------------------------------- indexing

    /// Creates a medium or updates its file/EXIF data.
    /// User data (rating, tags, albums, faces, embeddings, …)
    /// is kept. If the size or the time of change differs, the
    /// content hash is dropped and the face/content analysis is due again
    /// (existing faces and their people stay until then and are
    /// carried over by [`Catalog::replace_faces`]); if the GPS
    /// position changes, the place is looked up again.
    pub fn upsert_media(&self, record: &MediaRecord) -> Result<MediaId> {
        let path = path_text(&record.path)?;
        let folder = match record.path.parent() {
            Some(parent) => path_text(parent)?,
            None => path,
        };
        let settings = settings_to_json(&record.camera_settings);
        let mtime = record.modified_at.map(|date| date.timestamp()).unwrap_or(0);
        let taken = taken(record);
        self.with_tx(|conn| {
            let folder_id = ensure_folder(conn, folder)?;
            let id = conn
                .prepare_cached(
                    "INSERT INTO media (path, folder_id, kind, size, mtime, captured_at, capture_offset, taken_ts,
                        width, height, duration, camera_make, camera_model, lat, lon, settings_json, added_at, taken_src)
                     VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12, ?13, ?14, ?15, ?16, ?17, ?18)
                     ON CONFLICT(path) DO UPDATE SET
                        content_hash = CASE WHEN media.size = excluded.size AND media.mtime = excluded.mtime
                                       THEN media.content_hash ELSE NULL END,
                        phash = CASE WHEN media.size = excluded.size AND media.mtime = excluded.mtime
                                THEN media.phash ELSE NULL END,
                        faces_done = CASE WHEN media.size = excluded.size AND media.mtime = excluded.mtime
                                     THEN media.faces_done ELSE 0 END,
                        semantic_done = CASE WHEN media.size = excluded.size AND media.mtime = excluded.mtime
                                        THEN media.semantic_done ELSE 0 END,
                        geo_done = CASE WHEN media.lat IS excluded.lat AND media.lon IS excluded.lon
                                   THEN media.geo_done ELSE 0 END,
                        folder_id = excluded.folder_id, kind = excluded.kind, size = excluded.size,
                        mtime = excluded.mtime, captured_at = excluded.captured_at,
                        capture_offset = excluded.capture_offset, taken_ts = excluded.taken_ts,
                        taken_src = excluded.taken_src,
                        width = excluded.width, height = excluded.height, duration = excluded.duration,
                        camera_make = excluded.camera_make, camera_model = excluded.camera_model,
                        lat = excluded.lat, lon = excluded.lon, settings_json = excluded.settings_json
                     RETURNING id",
                )?
                .query_row(
                    params![
                        path,
                        folder_id,
                        kind_text(record.kind),
                        record.size_bytes as i64,
                        mtime,
                        record.captured_at,
                        record.capture_offset,
                        taken.map(|(ts, _)| ts),
                        record.width,
                        record.height,
                        record.duration_secs,
                        record.camera_make,
                        record.camera_model,
                        record.location.as_ref().map(|location| location.latitude),
                        record.location.as_ref().map(|location| location.longitude),
                        settings,
                        now(),
                        taken.map(|(_, src)| src),
                    ],
                    |row| row.get(0),
                )?;
            Ok(id)
        })
    }

    /// `(size, time of change)` of all media below `root` (including subfolders).
    pub fn file_states(&self, root: &Path) -> Result<HashMap<PathBuf, (u64, i64)>> {
        let root = normalized_text(root)?;
        let (lower, upper) = prefix_range(root);
        let mut statement = self.conn.prepare_cached(
            "SELECT path, size, mtime FROM media WHERE path = ?1 OR (path > ?2 AND path < ?3)",
        )?;
        let rows = statement.query_map(params![root, lower, upper], |row| {
            Ok((
                PathBuf::from(row.get::<_, String>(0)?),
                (row.get::<_, i64>(1)? as u64, row.get::<_, i64>(2)?),
            ))
        })?;
        Ok(rows.collect::<rusqlite::Result<_>>()?)
    }

    /// Removes media with exactly these paths and all media below these
    /// paths (if they are folders). Dependent rows are deleted too.
    /// Returns the number of deleted media.
    pub fn remove_paths(&self, paths: &[PathBuf]) -> Result<usize> {
        if paths.is_empty() {
            return Ok(0);
        }
        self.with_tx(|conn| {
            let mut removed = 0;
            {
                let mut exact = conn.prepare_cached("DELETE FROM media WHERE path = ?1")?;
                let mut nested =
                    conn.prepare_cached("DELETE FROM media WHERE path > ?1 AND path < ?2")?;
                for path in paths {
                    let Ok(text) = normalized_text(path) else {
                        continue;
                    };
                    removed += exact.execute([text])?;
                    let (lower, upper) = prefix_range(text);
                    removed += nested.execute(params![lower, upper])?;
                }
            }
            if removed > 0 {
                delete_empty_folders(conn)?;
                delete_unused_tags(conn)?;
            }
            Ok(removed)
        })
    }

    /// Carries a rename/move over into the catalog. If `from` is a
    /// known medium, only that one is renamed; otherwise `from` is treated as a folder
    /// and all paths below it (media, folders, roots) are adjusted.
    /// User data is kept because the media ids stay the same. If there already is
    /// a medium at the target, that (overwritten) entry is removed.
    pub fn rename_path(&self, from: &Path, to: &Path) -> Result<()> {
        let from_text = normalized_text(from)?;
        let to_text = normalized_text(to)?;
        if from_text == to_text {
            return Ok(());
        }
        self.with_tx(|conn| {
            let media_id: Option<i64> = conn
                .query_row("SELECT id FROM media WHERE path = ?1", [from_text], |row| {
                    row.get(0)
                })
                .optional()?;
            if let Some(media_id) = media_id {
                conn.execute(
                    "DELETE FROM media WHERE path = ?1 AND id != ?2",
                    params![to_text, media_id],
                )?;
                let folder = match Path::new(to_text).parent() {
                    Some(parent) => path_text(parent)?,
                    None => to_text,
                };
                let folder_id = ensure_folder(conn, folder)?;
                conn.execute(
                    "UPDATE media SET path = ?2, folder_id = ?3 WHERE id = ?1",
                    params![media_id, to_text, folder_id],
                )?;
                delete_empty_folders(conn)?;
                delete_unused_tags(conn)?;
                return Ok(());
            }

            let (lower, upper) = prefix_range(from_text);
            // substr() counts characters, not bytes.
            let from_chars = from_text.chars().count() as i64;
            // Media that already exist at the target are overwritten.
            conn.execute(
                "DELETE FROM media WHERE path IN (
                    SELECT ?3 || substr(path, ?4 + 1) FROM media WHERE path > ?1 AND path < ?2)",
                params![lower, upper, to_text, from_chars],
            )?;

            // Rename folder rows or merge them with existing target folders.
            for (folder_id, folder_path) in rows_under(conn, "folders", from_text)? {
                let new_path = format!("{to_text}{}", &folder_path[from_text.len()..]);
                let existing: Option<i64> = conn
                    .query_row(
                        "SELECT id FROM folders WHERE path = ?1",
                        [&new_path],
                        |row| row.get(0),
                    )
                    .optional()?;
                match existing {
                    Some(target) => {
                        conn.execute(
                            "UPDATE media SET folder_id = ?2 WHERE folder_id = ?1",
                            params![folder_id, target],
                        )?;
                        conn.execute("DELETE FROM folders WHERE id = ?1", [folder_id])?;
                    }
                    None => {
                        conn.execute(
                            "UPDATE folders SET path = ?2 WHERE id = ?1",
                            params![folder_id, new_path],
                        )?;
                    }
                }
            }

            conn.execute(
                "UPDATE media SET path = ?3 || substr(path, ?4 + 1) WHERE path > ?1 AND path < ?2",
                params![lower, upper, to_text, from_chars],
            )?;

            // Take roots along that lie in the moved tree.
            for (root_id, root_path) in rows_under(conn, "roots", from_text)? {
                let new_path = format!("{to_text}{}", &root_path[from_text.len()..]);
                conn.execute(
                    "DELETE FROM roots WHERE path = ?1 AND id != ?2",
                    params![new_path, root_id],
                )?;
                conn.execute(
                    "UPDATE roots SET path = ?2 WHERE id = ?1",
                    params![root_id, new_path],
                )?;
            }
            delete_empty_folders(conn)?;
            delete_unused_tags(conn)?;
            reassign_folder_roots(conn)?;
            Ok(())
        })
    }

    /// Id of the medium with exactly this path.
    pub fn id_for_path(&self, path: &Path) -> Result<Option<MediaId>> {
        let Some(text) = path.to_str() else {
            return Ok(None);
        };
        Ok(self
            .conn
            .prepare_cached("SELECT id FROM media WHERE path = ?1")?
            .query_row([text], |row| row.get(0))
            .optional()?)
    }

    pub fn media_count(&self) -> Result<usize> {
        let count: i64 = self
            .conn
            .query_row("SELECT COUNT(*) FROM media", [], |row| row.get(0))?;
        Ok(count as usize)
    }

    // ------------------------------------------------------------------ loading

    /// All media including tags, albums, people and number of faces,
    /// sorted by id.
    pub fn load_all(&self) -> Result<Vec<MediaItem>> {
        self.load(None)
    }

    pub fn load_one(&self, id: MediaId) -> Result<Option<MediaItem>> {
        Ok(self.load(Some(id))?.pop())
    }

    /// Several media in the order of `ids`; missing ones are skipped.
    pub fn load_many(&self, ids: &[MediaId]) -> Result<Vec<MediaItem>> {
        if ids.len() > 256 {
            let mut by_id: HashMap<MediaId, MediaItem> = self
                .load(None)?
                .into_iter()
                .map(|item| (item.id, item))
                .collect();
            return Ok(ids.iter().filter_map(|id| by_id.remove(id)).collect());
        }
        let mut items = Vec::with_capacity(ids.len());
        for &id in ids {
            items.extend(self.load_one(id)?);
        }
        Ok(items)
    }

    fn load(&self, only: Option<MediaId>) -> Result<Vec<MediaItem>> {
        let (filter, join_filter) = match only {
            Some(_) => ("WHERE id = ?1", "WHERE media_id = ?1"),
            None => ("WHERE ?1 IS NULL", "WHERE ?1 IS NULL"),
        };
        let mut items = Vec::new();
        {
            let mut statement = self.conn.prepare_cached(&format!(
                "SELECT {MEDIA_COLUMNS} FROM media {filter} ORDER BY id"
            ))?;
            let rows = statement.query_map([only], media_from_row)?;
            for row in rows {
                items.push(row?);
            }
        }
        if items.is_empty() {
            return Ok(items);
        }
        // Ids are sorted in ascending order → binary search instead of a HashMap.
        let position =
            |items: &[MediaItem], id: MediaId| items.binary_search_by_key(&id, |item| item.id).ok();

        {
            let mut statement = self.conn.prepare_cached(&format!(
                "SELECT media_id, name FROM media_tags JOIN tags ON tags.id = media_tags.tag_id {join_filter}
                 ORDER BY name COLLATE NOCASE"
            ))?;
            let mut rows = statement.query([only])?;
            while let Some(row) = rows.next()? {
                if let Some(i) = position(&items, row.get(0)?) {
                    items[i].tags.push(row.get(1)?);
                }
            }
        }
        {
            let mut statement = self.conn.prepare_cached(&format!(
                "SELECT media_id, album_id FROM album_items {join_filter} ORDER BY album_id"
            ))?;
            let mut rows = statement.query([only])?;
            while let Some(row) = rows.next()? {
                if let Some(i) = position(&items, row.get(0)?) {
                    items[i].albums.push(row.get(1)?);
                }
            }
        }
        {
            let mut statement = self.conn.prepare_cached(&format!(
                "SELECT media_id, person_id, COUNT(*) FROM faces {join_filter} AND ignored = 0
                 GROUP BY media_id, person_id ORDER BY media_id, person_id"
            ))?;
            let mut rows = statement.query([only])?;
            while let Some(row) = rows.next()? {
                if let Some(i) = position(&items, row.get(0)?) {
                    let item = &mut items[i];
                    item.face_count += row.get::<_, i64>(2)? as usize;
                    if let Some(person) = row.get::<_, Option<i64>>(1)? {
                        item.persons.push(person);
                    }
                }
            }
        }
        Ok(items)
    }

    /// All folders with media, sorted by path.
    pub fn folders(&self) -> Result<Vec<FolderInfo>> {
        // With a single MAX() SQLite returns the other columns from the row of the maximum.
        let mut statement = self.conn.prepare_cached(
            "SELECT f.id, f.path, f.root_id, COUNT(m.id), m.id, MAX(COALESCE(m.taken_ts, m.mtime))
             FROM folders f JOIN media m ON m.folder_id = f.id
             GROUP BY f.id ORDER BY f.path",
        )?;
        let rows = statement.query_map([], |row| {
            let path = PathBuf::from(row.get::<_, String>(1)?);
            let name = path
                .file_name()
                .map(|name| name.to_string_lossy().into_owned())
                .unwrap_or_else(|| path.to_string_lossy().into_owned());
            Ok(FolderInfo {
                id: row.get(0)?,
                name,
                path,
                root_id: row.get(2)?,
                count: row.get::<_, i64>(3)? as usize,
                cover: row.get(4)?,
                newest_ts: row.get(5)?,
            })
        })?;
        Ok(rows.collect::<rusqlite::Result<_>>()?)
    }

    // ------------------------------------------------------------ user data

    /// Rating 0..5 (larger values are limited to 5).
    pub fn set_rating(&self, ids: &[MediaId], rating: u8) -> Result<()> {
        self.update_each(
            ids,
            "UPDATE media SET rating = ?2 WHERE id = ?1",
            rating.min(5),
        )
    }

    pub fn set_favorite(&self, ids: &[MediaId], favorite: bool) -> Result<()> {
        self.update_each(
            ids,
            "UPDATE media SET favorite = ?2 WHERE id = ?1",
            favorite,
        )
    }

    fn update_each(&self, ids: &[MediaId], sql: &str, value: impl rusqlite::ToSql) -> Result<()> {
        self.with_tx(|conn| {
            let mut statement = conn.prepare_cached(sql)?;
            for id in ids {
                statement.execute(params![id, value])?;
            }
            Ok(())
        })
    }

    pub fn set_caption(&self, id: MediaId, caption: &str) -> Result<()> {
        self.conn.execute(
            "UPDATE media SET caption = ?2 WHERE id = ?1",
            params![id, caption.trim()],
        )?;
        Ok(())
    }

    pub fn add_tag(&self, ids: &[MediaId], tag: &str) -> Result<()> {
        let tag = tag.trim();
        if tag.is_empty() {
            bail!("A tag must not be empty.");
        }
        self.with_tx(|conn| {
            let tag_id = ensure_tag(conn, tag)?;
            let mut statement = conn.prepare_cached(
                "INSERT INTO media_tags(media_id, tag_id) SELECT id, ?2 FROM media WHERE id = ?1
                 ON CONFLICT DO NOTHING",
            )?;
            for id in ids {
                statement.execute(params![id, tag_id])?;
            }
            drop(statement);
            delete_unused_tags(conn)?;
            Ok(())
        })
    }

    pub fn remove_tag(&self, ids: &[MediaId], tag: &str) -> Result<()> {
        self.with_tx(|conn| {
            let Some(tag_id) = tag_id(conn, tag.trim())? else {
                return Ok(());
            };
            let mut statement =
                conn.prepare_cached("DELETE FROM media_tags WHERE media_id = ?1 AND tag_id = ?2")?;
            for id in ids {
                statement.execute(params![id, tag_id])?;
            }
            drop(statement);
            delete_unused_tags(conn)?;
            Ok(())
        })
    }

    /// Replaces all tags of a medium (e.g. when importing XMP).
    pub fn set_tags(&self, id: MediaId, tags: &[String]) -> Result<()> {
        self.with_tx(|conn| {
            conn.execute("DELETE FROM media_tags WHERE media_id = ?1", [id])?;
            let mut statement = conn.prepare_cached(
                "INSERT INTO media_tags(media_id, tag_id) SELECT id, ?2 FROM media WHERE id = ?1
                 ON CONFLICT DO NOTHING",
            )?;
            for tag in tags
                .iter()
                .map(|tag| tag.trim())
                .filter(|tag| !tag.is_empty())
            {
                let tag_id = ensure_tag(conn, tag)?;
                statement.execute(params![id, tag_id])?;
            }
            drop(statement);
            delete_unused_tags(conn)?;
            Ok(())
        })
    }

    /// Renames a tag everywhere; if the new name already exists,
    /// the two are merged.
    pub fn rename_tag(&self, old: &str, new: &str) -> Result<()> {
        let new = new.trim();
        if new.is_empty() {
            bail!("A tag must not be empty.");
        }
        self.with_tx(|conn| {
            let Some(old_id) = tag_id(conn, old.trim())? else { return Ok(()) };
            match tag_id(conn, new)? {
                Some(new_id) if new_id != old_id => {
                    conn.execute(
                        "INSERT INTO media_tags(media_id, tag_id) SELECT media_id, ?2 FROM media_tags
                         WHERE tag_id = ?1 ON CONFLICT DO NOTHING",
                        params![old_id, new_id],
                    )?;
                    conn.execute("DELETE FROM tags WHERE id = ?1", [old_id])?;
                }
                _ => {
                    conn.execute("UPDATE tags SET name = ?2 WHERE id = ?1", params![old_id, new])?;
                }
            }
            Ok(())
        })
    }

    /// All tags in use with their number, alphabetical.
    pub fn all_tags(&self) -> Result<Vec<(String, usize)>> {
        let mut statement = self.conn.prepare_cached(
            "SELECT name, COUNT(*) FROM tags JOIN media_tags ON media_tags.tag_id = tags.id
             GROUP BY tags.id ORDER BY name COLLATE NOCASE",
        )?;
        let rows =
            statement.query_map([], |row| Ok((row.get(0)?, row.get::<_, i64>(1)? as usize)))?;
        Ok(rows.collect::<rusqlite::Result<_>>()?)
    }

    pub fn create_album(&self, name: &str) -> Result<i64> {
        let name = non_empty(name, "An album needs a name.")?;
        self.conn.execute(
            "INSERT INTO albums(name, created_at) VALUES (?1, ?2)",
            params![name, now()],
        )?;
        Ok(self.conn.last_insert_rowid())
    }

    pub fn rename_album(&self, id: i64, name: &str) -> Result<()> {
        let name = non_empty(name, "An album needs a name.")?;
        self.conn.execute(
            "UPDATE albums SET name = ?2 WHERE id = ?1",
            params![id, name],
        )?;
        Ok(())
    }

    /// Deletes the album (not the media).
    pub fn delete_album(&self, id: i64) -> Result<()> {
        self.conn
            .execute("DELETE FROM albums WHERE id = ?1", [id])?;
        Ok(())
    }

    /// Appends media to the album (those already in it keep their position).
    pub fn add_to_album(&self, album: i64, ids: &[MediaId]) -> Result<()> {
        self.with_tx(|conn| {
            let exists: bool =
                conn.query_row("SELECT EXISTS(SELECT 1 FROM albums WHERE id = ?1)", [album], |row| row.get(0))?;
            if !exists {
                bail!("The album no longer exists.");
            }
            let mut position: i64 = conn.query_row(
                "SELECT COALESCE(MAX(position), -1) FROM album_items WHERE album_id = ?1",
                [album],
                |row| row.get(0),
            )?;
            let mut statement = conn.prepare_cached(
                "INSERT INTO album_items(album_id, media_id, position) SELECT ?1, id, ?3 FROM media WHERE id = ?2
                 ON CONFLICT DO NOTHING",
            )?;
            for id in ids {
                position += 1;
                statement.execute(params![album, id, position])?;
            }
            Ok(())
        })
    }

    pub fn remove_from_album(&self, album: i64, ids: &[MediaId]) -> Result<()> {
        self.with_tx(|conn| {
            let mut statement = conn
                .prepare_cached("DELETE FROM album_items WHERE album_id = ?1 AND media_id = ?2")?;
            for id in ids {
                statement.execute(params![album, id])?;
            }
            Ok(())
        })
    }

    /// Media of an album in the album's order.
    pub fn album_media(&self, album: i64) -> Result<Vec<MediaId>> {
        let mut statement = self.conn.prepare_cached(
            "SELECT media_id FROM album_items WHERE album_id = ?1 ORDER BY position, media_id",
        )?;
        let rows = statement.query_map([album], |row| row.get(0))?;
        Ok(rows.collect::<rusqlite::Result<_>>()?)
    }

    /// Sets the order of an album; media that are not named follow behind.
    pub fn reorder_album(&self, album: i64, ordered: &[MediaId]) -> Result<()> {
        self.with_tx(|conn| {
            let seen: HashSet<MediaId> = ordered.iter().copied().collect();
            let mut order: Vec<MediaId> = ordered.to_vec();
            order.extend(
                self.album_media(album)?
                    .into_iter()
                    .filter(|id| !seen.contains(id)),
            );
            let mut statement = conn.prepare_cached(
                "UPDATE album_items SET position = ?3 WHERE album_id = ?1 AND media_id = ?2",
            )?;
            for (position, id) in order.iter().enumerate() {
                statement.execute(params![album, id, position as i64])?;
            }
            Ok(())
        })
    }

    pub fn set_album_cover(&self, album: i64, cover: Option<MediaId>) -> Result<()> {
        self.conn.execute(
            "UPDATE albums SET cover_media = ?2 WHERE id = ?1",
            params![album, cover],
        )?;
        Ok(())
    }

    /// All albums, sorted by name.
    pub fn albums(&self) -> Result<Vec<AlbumInfo>> {
        let mut statement = self.conn.prepare_cached(
            "SELECT a.id, a.name, a.created_at,
                    (SELECT COUNT(*) FROM album_items i WHERE i.album_id = a.id),
                    COALESCE(a.cover_media, (SELECT media_id FROM album_items i WHERE i.album_id = a.id
                                             ORDER BY position, media_id LIMIT 1))
             FROM albums a ORDER BY a.name COLLATE NOCASE, a.id",
        )?;
        let rows = statement.query_map([], |row| {
            Ok(AlbumInfo {
                id: row.get(0)?,
                name: row.get(1)?,
                created_at: row.get(2)?,
                count: row.get::<_, i64>(3)? as usize,
                cover: row.get(4)?,
            })
        })?;
        Ok(rows.collect::<rusqlite::Result<_>>()?)
    }

    /// Stores the non-destructive stack of edits (`None` = original).
    pub fn set_edit(&self, id: MediaId, edit_json: Option<&str>) -> Result<()> {
        self.conn.execute(
            "UPDATE media SET edit_json = ?2 WHERE id = ?1",
            params![id, edit_json],
        )?;
        Ok(())
    }

    /// Time of change of the XMP sidecar that was last read/written.
    pub fn set_xmp_mtime(&self, id: MediaId, mtime: Option<i64>) -> Result<()> {
        self.conn.execute(
            "UPDATE media SET xmp_mtime = ?2 WHERE id = ?1",
            params![id, mtime],
        )?;
        Ok(())
    }

    // --------------------------------------------------- background analyses

    pub fn set_hashes(&self, id: MediaId, content_hash: &str, phash: Option<u64>) -> Result<()> {
        self.conn.execute(
            "UPDATE media SET content_hash = ?2, phash = ?3 WHERE id = ?1",
            params![id, content_hash, phash.map(|hash| hash as i64)],
        )?;
        Ok(())
    }

    /// Sets the place and marks the geocoding as done.
    pub fn set_place(&self, id: MediaId, place: Option<&str>, country: Option<&str>) -> Result<()> {
        self.conn.execute(
            "UPDATE media SET place = ?2, country = ?3, geo_done = 1 WHERE id = ?1",
            params![id, place, country],
        )?;
        Ok(())
    }

    /// Marks an analysis without a result as done (e.g. because the file could
    /// not be decoded). For `Task::Hash` an empty hash is stored,
    /// which shows up as `None` when loading.
    pub fn mark_done(&self, id: MediaId, task: Task) -> Result<()> {
        let sql = match task {
            Task::Hash => "UPDATE media SET content_hash = '', phash = NULL WHERE id = ?1",
            Task::Faces => "UPDATE media SET faces_done = 1 WHERE id = ?1",
            Task::Semantic => "UPDATE media SET semantic_done = 1 WHERE id = ?1",
            Task::Geo => "UPDATE media SET geo_done = 1 WHERE id = ?1",
        };
        self.conn.execute(sql, [id])?;
        Ok(())
    }

    /// Resets an analysis for all media (e.g. after changing the model).
    /// Existing faces/embeddings are kept until they are computed again.
    pub fn reset_task(&self, task: Task) -> Result<()> {
        let sql = match task {
            Task::Hash => "UPDATE media SET content_hash = NULL, phash = NULL",
            Task::Faces => "UPDATE media SET faces_done = 0",
            Task::Semantic => "UPDATE media SET semantic_done = 0",
            Task::Geo => "UPDATE media SET geo_done = 0",
        };
        self.conn.execute(sql, [])?;
        Ok(())
    }

    /// Replaces the detected faces of a picture and sets `faces_done`.
    /// Assigned person, confirmation, ignoring and cover face of old faces
    /// are carried over to new faces with a similar box (IoU ≥ 0.5).
    pub fn replace_faces(&self, id: MediaId, faces: &[NewFace]) -> Result<()> {
        self.with_tx(|conn| {
            let old = self.faces_for(id)?;
            // People whose cover face is about to be deleted.
            let mut covers: Vec<(i64, i64)> = Vec::new(); // (person, old face id)
            {
                let mut statement = conn.prepare_cached(
                    "SELECT p.id, p.cover_face FROM persons p JOIN faces f ON f.id = p.cover_face
                     WHERE f.media_id = ?1",
                )?;
                let rows = statement.query_map([id], |row| Ok((row.get(0)?, row.get(1)?)))?;
                for row in rows {
                    covers.push(row?);
                }
            }
            conn.execute("DELETE FROM faces WHERE media_id = ?1", [id])?;
            let mut used = vec![false; old.len()];
            let mut mapping: HashMap<i64, i64> = HashMap::new(); // old → new
            {
                let mut insert = conn.prepare_cached(
                    "INSERT INTO faces(media_id, x, y, w, h, score, embedding, person_id, confirmed, ignored)
                     VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10)",
                )?;
                for face in faces {
                    let best = old
                        .iter()
                        .enumerate()
                        .filter(|(i, _)| !used[*i])
                        .map(|(i, row)| (i, iou((face.x, face.y, face.w, face.h), (row.x, row.y, row.w, row.h))))
                        .filter(|(_, overlap)| *overlap >= 0.5)
                        .max_by(|a, b| a.1.total_cmp(&b.1));
                    let previous = best.map(|(i, _)| {
                        used[i] = true;
                        &old[i]
                    });
                    insert.execute(params![
                        id,
                        face.x,
                        face.y,
                        face.w,
                        face.h,
                        face.score,
                        f32_blob(&face.embedding),
                        previous.and_then(|row| row.person_id),
                        previous.is_some_and(|row| row.confirmed),
                        previous.is_some_and(|row| row.ignored),
                    ])?;
                    if let Some(previous) = previous {
                        mapping.insert(previous.id, conn.last_insert_rowid());
                    }
                }
            }
            for (person, old_face) in covers {
                if let Some(new_face) = mapping.get(&old_face) {
                    conn.execute("UPDATE persons SET cover_face = ?2 WHERE id = ?1", params![person, new_face])?;
                }
            }
            conn.execute("UPDATE media SET faces_done = 1 WHERE id = ?1", [id])?;
            Ok(())
        })
    }

    pub fn faces_for(&self, id: MediaId) -> Result<Vec<FaceRow>> {
        let mut statement = self.conn.prepare_cached(
            "SELECT id, media_id, x, y, w, h, score, embedding, person_id, confirmed, ignored
             FROM faces WHERE media_id = ?1 ORDER BY x, id",
        )?;
        let rows = statement.query_map([id], face_from_row)?;
        Ok(rows.collect::<rusqlite::Result<_>>()?)
    }

    pub fn all_faces(&self) -> Result<Vec<FaceRow>> {
        let mut statement = self.conn.prepare_cached(
            "SELECT id, media_id, x, y, w, h, score, embedding, person_id, confirmed, ignored
             FROM faces ORDER BY id",
        )?;
        let rows = statement.query_map([], face_from_row)?;
        Ok(rows.collect::<rusqlite::Result<_>>()?)
    }

    /// All people, sorted by name.
    pub fn persons(&self) -> Result<Vec<PersonInfo>> {
        let mut statement = self.conn.prepare_cached(
            "SELECT p.id, p.name, p.cover_face, p.hidden,
                    (SELECT COUNT(*) FROM faces f WHERE f.person_id = p.id AND f.ignored = 0),
                    COALESCE((SELECT media_id FROM faces f WHERE f.id = p.cover_face),
                             (SELECT media_id FROM faces f WHERE f.person_id = p.id AND f.ignored = 0
                              ORDER BY f.confirmed DESC, f.score DESC LIMIT 1))
             FROM persons p ORDER BY p.name COLLATE NOCASE, p.id",
        )?;
        let rows = statement.query_map([], |row| {
            Ok(PersonInfo {
                id: row.get(0)?,
                name: row.get(1)?,
                cover_face: row.get(2)?,
                hidden: row.get(3)?,
                face_count: row.get::<_, i64>(4)? as usize,
                cover_media: row.get(5)?,
            })
        })?;
        Ok(rows.collect::<rusqlite::Result<_>>()?)
    }

    pub fn create_person(&self, name: &str) -> Result<i64> {
        let name = non_empty(name, "A person needs a name.")?;
        self.conn
            .execute("INSERT INTO persons(name) VALUES (?1)", [name])?;
        Ok(self.conn.last_insert_rowid())
    }

    pub fn rename_person(&self, id: i64, name: &str) -> Result<()> {
        let name = non_empty(name, "A person needs a name.")?;
        self.conn.execute(
            "UPDATE persons SET name = ?2 WHERE id = ?1",
            params![id, name],
        )?;
        Ok(())
    }

    /// Deletes a person; their faces become "unknown" again.
    pub fn delete_person(&self, id: i64) -> Result<()> {
        self.with_tx(|conn| {
            conn.execute("UPDATE faces SET confirmed = 0 WHERE person_id = ?1", [id])?;
            conn.execute("DELETE FROM persons WHERE id = ?1", [id])?;
            Ok(())
        })
    }

    /// Merges `sources` into `target` (faces move, sources are deleted).
    pub fn merge_persons(&self, target: i64, sources: &[i64]) -> Result<()> {
        self.with_tx(|conn| {
            let exists: bool = conn.query_row(
                "SELECT EXISTS(SELECT 1 FROM persons WHERE id = ?1)",
                [target],
                |row| row.get(0),
            )?;
            if !exists {
                bail!("The target person no longer exists.");
            }
            let mut move_faces =
                conn.prepare_cached("UPDATE faces SET person_id = ?2 WHERE person_id = ?1")?;
            let mut delete = conn.prepare_cached("DELETE FROM persons WHERE id = ?1")?;
            for &source in sources.iter().filter(|&&source| source != target) {
                move_faces.execute(params![source, target])?;
                delete.execute([source])?;
            }
            Ok(())
        })
    }

    pub fn set_person_hidden(&self, id: i64, hidden: bool) -> Result<()> {
        self.conn.execute(
            "UPDATE persons SET hidden = ?2 WHERE id = ?1",
            params![id, hidden],
        )?;
        Ok(())
    }

    pub fn set_person_cover(&self, id: i64, face: Option<i64>) -> Result<()> {
        self.conn.execute(
            "UPDATE persons SET cover_face = ?2 WHERE id = ?1",
            params![id, face],
        )?;
        Ok(())
    }

    /// Assigns faces to a person (`None` = remove the assignment) and
    /// clears "ignored" if it was set.
    pub fn assign_faces(&self, faces: &[i64], person: Option<i64>, confirmed: bool) -> Result<()> {
        self.with_tx(|conn| {
            let mut statement = conn.prepare_cached(
                "UPDATE faces SET person_id = ?2, confirmed = ?3, ignored = 0 WHERE id = ?1",
            )?;
            for face in faces {
                statement.execute(params![face, person, confirmed && person.is_some()])?;
            }
            Ok(())
        })
    }

    /// Marks faces as ignored ("not a face" / "don't show").
    pub fn set_faces_ignored(&self, faces: &[i64], ignored: bool) -> Result<()> {
        self.with_tx(|conn| {
            let mut statement =
                conn.prepare_cached("UPDATE faces SET ignored = ?2 WHERE id = ?1")?;
            for face in faces {
                statement.execute(params![face, ignored])?;
            }
            Ok(())
        })
    }

    /// Stores a content embedding and sets `semantic_done`.
    pub fn set_embedding(&self, id: MediaId, model: &str, vector: &[f32]) -> Result<()> {
        self.with_tx(|conn| {
            conn.prepare_cached(
                "INSERT INTO embeddings(media_id, model, vector) VALUES (?1, ?2, ?3)
                 ON CONFLICT(media_id, model) DO UPDATE SET vector = excluded.vector",
            )?
            .execute(params![id, model, f32_blob(vector)])?;
            conn.prepare_cached("UPDATE media SET semantic_done = 1 WHERE id = ?1")?
                .execute([id])?;
            Ok(())
        })
    }

    pub fn embeddings(&self, model: &str) -> Result<Vec<(MediaId, Vec<f32>)>> {
        let mut statement = self.conn.prepare_cached(
            "SELECT media_id, vector FROM embeddings WHERE model = ?1 ORDER BY media_id",
        )?;
        let rows = statement.query_map([model], |row| {
            let blob = row.get_ref(1)?.as_blob()?;
            Ok((row.get(0)?, blob_f32(blob)))
        })?;
        Ok(rows.collect::<rusqlite::Result<_>>()?)
    }

    /// Open work for a background analysis, newest pictures first.
    pub fn pending(&self, task: Task, limit: usize) -> Result<Vec<(MediaId, PathBuf)>> {
        let mut statement = self.conn.prepare_cached(&format!(
            "SELECT id, path FROM media WHERE {} ORDER BY taken_ts DESC, id DESC LIMIT ?1",
            task.pending_condition()
        ))?;
        let limit = i64::try_from(limit).unwrap_or(i64::MAX);
        let rows = statement.query_map([limit], |row| {
            Ok((row.get(0)?, PathBuf::from(row.get::<_, String>(1)?)))
        })?;
        Ok(rows.collect::<rusqlite::Result<_>>()?)
    }

    /// Number of open elements of an analysis (for progress displays).
    pub fn pending_count(&self, task: Task) -> Result<usize> {
        let count: i64 = self.conn.query_row(
            &format!(
                "SELECT COUNT(*) FROM media WHERE {}",
                task.pending_condition()
            ),
            [],
            |row| row.get(0),
        )?;
        Ok(count as usize)
    }

    // ------------------------------------------------------------ Einstellungen

    pub fn setting(&self, key: &str) -> Result<Option<String>> {
        Ok(self
            .conn
            .prepare_cached("SELECT value FROM settings WHERE key = ?1")?
            .query_row([key], |row| row.get(0))
            .optional()?)
    }

    pub fn set_setting(&self, key: &str, value: &str) -> Result<()> {
        self.conn
            .prepare_cached(
                "INSERT INTO settings(key, value) VALUES (?1, ?2)
                 ON CONFLICT(key) DO UPDATE SET value = excluded.value",
            )?
            .execute(params![key, value])?;
        Ok(())
    }

    // ------------------------------------------------------------ NAS library

    /// Take over a page of the sync: first `removed`, then `items` (replace by id).
    pub fn nas_apply(&self, removed: &[i64], items: &[crate::nas::NasMedia]) -> Result<()> {
        self.with_tx(|conn| {
            let mut delete = conn.prepare_cached("DELETE FROM nas_media WHERE id = ?1")?;
            for id in removed {
                delete.execute([id])?;
            }
            let mut insert = conn.prepare_cached(
                "INSERT OR REPLACE INTO nas_media(id, sha256, archived, json) VALUES (?1, ?2, ?3, ?4)",
            )?;
            for item in items {
                insert.execute(params![item.id, item.sha256, item.archived, serde_json::to_string(item)?])?;
            }
            Ok(())
        })
    }

    pub fn nas_media(&self) -> Result<Vec<crate::nas::NasMedia>> {
        let mut statement = self.conn.prepare_cached("SELECT json FROM nas_media")?;
        let rows = statement.query_map([], |row| row.get::<_, String>(0))?;
        let mut items = Vec::new();
        for json in rows {
            items.push(serde_json::from_str(&json?)?);
        }
        Ok(items)
    }

    /// Forgets the NAS library and its cursor (signing out, another account).
    pub fn nas_reset(&self) -> Result<()> {
        self.with_tx(|conn| {
            conn.execute("DELETE FROM nas_media", [])?;
            conn.execute(
                "DELETE FROM settings WHERE key IN (?1, ?2)",
                [crate::nas::CURSOR_SETTING, crate::nas::ALBUMS_SETTING],
            )?;
            Ok(())
        })
    }

    pub fn remove_setting(&self, key: &str) -> Result<()> {
        self.conn
            .execute("DELETE FROM settings WHERE key = ?1", [key])?;
        Ok(())
    }
}

// ------------------------------------------------------------------ helpers

/// How long to wait for the write lock of another connection.
const BUSY_TIMEOUT: Duration = Duration::from_secs(10);

/// Switches to WAL. The switch does not always call the busy handler
/// (opening a new file at the same time), hence our own retry.
fn enable_wal(conn: &Connection) -> Result<()> {
    let deadline = Instant::now() + BUSY_TIMEOUT;
    loop {
        match conn.query_row("PRAGMA journal_mode = WAL", [], |row| row.get::<_, String>(0)) {
            Ok(mode) if mode.eq_ignore_ascii_case("wal") => return Ok(()),
            Ok(mode) => bail!("The WAL mode could not be switched on (mode: {mode})."),
            Err(rusqlite::Error::SqliteFailure(error, _))
                if matches!(
                    error.code,
                    rusqlite::ErrorCode::DatabaseBusy | rusqlite::ErrorCode::DatabaseLocked
                ) && Instant::now() < deadline =>
            {
                std::thread::sleep(Duration::from_millis(10));
            }
            Err(error) => {
                return Err(error).context("The WAL mode could not be switched on");
            }
        }
    }
}

fn media_from_row(row: &Row) -> rusqlite::Result<MediaItem> {
    let path = PathBuf::from(row.get_ref(1)?.as_str()?);
    let kind = match row.get_ref(3)?.as_str()? {
        "video" => MediaKind::Video,
        _ => MediaKind::Image,
    };
    let mtime: i64 = row.get(5)?;
    let lat: Option<f64> = row.get(14)?;
    let lon: Option<f64> = row.get(15)?;
    let settings = row.get_ref(16)?.as_str_or_null()?.map(settings_from_json);
    let content_hash: Option<String> = row.get(22)?;
    let record = MediaRecord {
        path: path.clone(),
        kind,
        size_bytes: row.get::<_, i64>(4)? as u64,
        modified_at: (mtime != 0)
            .then(|| DateTime::<Utc>::from_timestamp(mtime, 0))
            .flatten(),
        captured_at: row.get(6)?,
        capture_offset: row.get(7)?,
        location: lat.zip(lon).map(|(latitude, longitude)| GpsLocation {
            latitude,
            longitude,
        }),
        camera_make: row.get(12)?,
        camera_model: row.get(13)?,
        camera_settings: settings.unwrap_or_default(),
        width: row.get(9)?,
        height: row.get(10)?,
        duration_secs: row.get(11)?,
    };
    Ok(MediaItem {
        id: row.get(0)?,
        path,
        folder_id: row.get(2)?,
        record,
        taken_ts: row.get(8)?,
        rating: row.get::<_, i64>(17)?.clamp(0, 5) as u8,
        favorite: row.get(18)?,
        caption: row.get(19)?,
        place: row.get(20)?,
        country: row.get(21)?,
        tags: Vec::new(),
        albums: Vec::new(),
        persons: Vec::new(),
        face_count: 0,
        content_hash: content_hash.filter(|hash| !hash.is_empty()),
        phash: row.get::<_, Option<i64>>(23)?.map(|hash| hash as u64),
        edit_json: row.get(24)?,
        xmp_mtime: row.get(25)?,
        faces_done: row.get(26)?,
        semantic_done: row.get(27)?,
        geo_done: row.get(28)?,
        added_at: row.get(29)?,
        taken_src: row.get(30)?,
    })
}

fn face_from_row(row: &Row) -> rusqlite::Result<FaceRow> {
    Ok(FaceRow {
        id: row.get(0)?,
        media_id: row.get(1)?,
        x: row.get::<_, f64>(2)? as f32,
        y: row.get::<_, f64>(3)? as f32,
        w: row.get::<_, f64>(4)? as f32,
        h: row.get::<_, f64>(5)? as f32,
        score: row.get::<_, f64>(6)? as f32,
        embedding: row
            .get_ref(7)?
            .as_blob_or_null()?
            .map(blob_f32)
            .unwrap_or_default(),
        person_id: row.get(8)?,
        confirmed: row.get(9)?,
        ignored: row.get(10)?,
    })
}

/// Id of the folder `path`; creates it if needed.
fn ensure_folder(conn: &Connection, path: &str) -> Result<i64> {
    if let Some(id) = conn
        .prepare_cached("SELECT id FROM folders WHERE path = ?1")?
        .query_row([path], |row| row.get(0))
        .optional()?
    {
        return Ok(id);
    }
    let root = best_root(&root_texts(conn)?, path);
    conn.prepare_cached("INSERT INTO folders(path, root_id) VALUES (?1, ?2)")?
        .execute(params![path, root])?;
    Ok(conn.last_insert_rowid())
}

fn root_texts(conn: &Connection) -> Result<Vec<(i64, String)>> {
    let mut statement = conn.prepare_cached("SELECT id, path FROM roots")?;
    let rows = statement.query_map([], |row| Ok((row.get(0)?, row.get(1)?)))?;
    Ok(rows.collect::<rusqlite::Result<_>>()?)
}

/// Sets `folders.root_id` to the longest matching root.
fn reassign_folder_roots(conn: &Connection) -> Result<()> {
    let roots = root_texts(conn)?;
    let folders: Vec<(i64, String, Option<i64>)> = {
        let mut statement = conn.prepare("SELECT id, path, root_id FROM folders")?;
        let rows = statement.query_map([], |row| Ok((row.get(0)?, row.get(1)?, row.get(2)?)))?;
        rows.collect::<rusqlite::Result<_>>()?
    };
    let mut update = conn.prepare_cached("UPDATE folders SET root_id = ?2 WHERE id = ?1")?;
    for (id, path, current) in folders {
        let root = best_root(&roots, &path);
        if root != current {
            update.execute(params![id, root])?;
        }
    }
    Ok(())
}

/// `(id, path)` of all rows of `table` whose path is `dir` or lies below it.
fn rows_under(conn: &Connection, table: &str, dir: &str) -> Result<Vec<(i64, String)>> {
    let (lower, upper) = prefix_range(dir);
    let mut statement = conn.prepare(&format!(
        "SELECT id, path FROM {table} WHERE path = ?1 OR (path > ?2 AND path < ?3)"
    ))?;
    let rows = statement.query_map(params![dir, lower, upper], |row| {
        Ok((row.get(0)?, row.get(1)?))
    })?;
    Ok(rows.collect::<rusqlite::Result<_>>()?)
}

fn ensure_tag(conn: &Connection, name: &str) -> Result<i64> {
    if let Some(id) = tag_id(conn, name)? {
        return Ok(id);
    }
    conn.prepare_cached("INSERT INTO tags(name) VALUES (?1)")?
        .execute([name])?;
    Ok(conn.last_insert_rowid())
}

fn tag_id(conn: &Connection, name: &str) -> Result<Option<i64>> {
    Ok(conn
        .prepare_cached("SELECT id FROM tags WHERE name = ?1")?
        .query_row([name], |row| row.get(0))
        .optional()?)
}

fn delete_unused_tags(conn: &Connection) -> Result<()> {
    conn.prepare_cached(
        "DELETE FROM tags WHERE NOT EXISTS (SELECT 1 FROM media_tags WHERE tag_id = tags.id)",
    )?
    .execute([])?;
    Ok(())
}

fn delete_empty_folders(conn: &Connection) -> Result<()> {
    conn.prepare_cached(
        "DELETE FROM folders WHERE NOT EXISTS (SELECT 1 FROM media WHERE folder_id = folders.id)",
    )?
    .execute([])?;
    Ok(())
}

fn non_empty<'a>(name: &'a str, message: &str) -> Result<&'a str> {
    let name = name.trim();
    if name.is_empty() {
        bail!("{message}");
    }
    Ok(name)
}

fn now() -> i64 {
    Utc::now().timestamp()
}

fn kind_text(kind: MediaKind) -> &'static str {
    match kind {
        MediaKind::Image => "image",
        MediaKind::Video => "video",
    }
}

/// Path as UTF-8; paths that cannot be represented are refused.
pub(crate) fn path_text(path: &Path) -> Result<&str> {
    path.to_str().with_context(|| {
        format!(
            "The path is not valid UTF-8 and is not supported: {}",
            path.display()
        )
    })
}

/// Like [`path_text`], but without trailing separators (except for roots like `/` or `C:\`).
fn normalized_text(path: &Path) -> Result<&str> {
    let text = path_text(path)?;
    let trimmed = text.trim_end_matches(std::path::is_separator);
    if trimmed.is_empty() || trimmed.ends_with(':') {
        Ok(text)
    } else {
        Ok(trimmed)
    }
}

fn absolute(path: &Path) -> PathBuf {
    std::path::absolute(path).unwrap_or_else(|_| path.to_path_buf())
}

/// `(lower, upper)` bound for `path > lower AND path < upper`: exactly the
/// paths below the folder `dir` (binary comparison of UTF-8).
pub(crate) fn prefix_range(dir: &str) -> (String, String) {
    let mut lower = dir.to_owned();
    if !lower.ends_with(std::path::is_separator) {
        lower.push(std::path::MAIN_SEPARATOR);
    }
    let mut upper = lower.clone();
    let last = upper.pop().unwrap_or(std::path::MAIN_SEPARATOR);
    // Separators are ASCII ('/' or '\\'), +1 is still a valid character.
    upper.push(char::from_u32(last as u32 + 1).unwrap_or(char::MAX));
    (lower, upper)
}

fn is_same_or_inside(path: &str, dir: &str) -> bool {
    if path == dir {
        return true;
    }
    let (lower, upper) = prefix_range(dir);
    path > lower.as_str() && path < upper.as_str()
}

fn best_root(roots: &[(i64, String)], path: &str) -> Option<i64> {
    roots
        .iter()
        .filter(|(_, root)| is_same_or_inside(path, root))
        .max_by_key(|(_, root)| root.len())
        .map(|(id, _)| *id)
}

/// Local time taken as naive seconds: EXIF time as recorded, otherwise the date
/// from the file name, otherwise the time of change converted to the local time zone.
pub fn taken_ts(record: &MediaRecord) -> Option<i64> {
    taken(record).map(|(ts, _)| ts)
}

/// [`taken_ts`] with its origin (`exif` | `filename` | `file`, column `taken_src`).
pub fn taken(record: &MediaRecord) -> Option<(i64, &'static str)> {
    record
        .captured_at
        .as_deref()
        // Fractions of a second (any number of digits) are ignored.
        .and_then(|captured| captured.get(..19))
        .and_then(|captured| NaiveDateTime::parse_from_str(captured, "%Y-%m-%dT%H:%M:%S").ok())
        .map(|naive| (naive.and_utc().timestamp(), "exif"))
        .or_else(|| crate::filedate::from_path(&record.path).map(|naive| (naive.and_utc().timestamp(), "filename")))
        .or_else(|| {
            record
                .modified_at
                .map(|modified| (modified.with_timezone(&Local).naive_local().and_utc().timestamp(), "file"))
        })
}

/// Once when changing to schema 3: media without an EXIF time get the date from the
/// file name, otherwise the time of change stays (`file`).
fn backfill_taken_src(conn: &Connection) -> Result<()> {
    let rows: Vec<(i64, String)> = conn
        .prepare("SELECT id, path FROM media WHERE taken_src IS NULL")?
        .query_map([], |row| Ok((row.get(0)?, row.get(1)?)))?
        .collect::<rusqlite::Result<_>>()?;
    let mut update = conn.prepare(
        "UPDATE media SET taken_ts = COALESCE(?2, taken_ts),
            taken_src = CASE WHEN ?2 IS NULL THEN 'file' ELSE 'filename' END WHERE id = ?1",
    )?;
    for (id, path) in rows {
        let ts = crate::filedate::from_path(Path::new(&path)).map(|naive| naive.and_utc().timestamp());
        update.execute(params![id, ts])?;
    }
    Ok(())
}

fn settings_to_json(settings: &[MetadataItem]) -> Option<String> {
    if settings.is_empty() {
        return None;
    }
    let pairs: Vec<[&str; 2]> = settings
        .iter()
        .map(|item| [item.label.as_str(), item.value.as_str()])
        .collect();
    serde_json::to_string(&pairs).ok()
}

fn settings_from_json(json: &str) -> Vec<MetadataItem> {
    serde_json::from_str::<Vec<(String, String)>>(json)
        .map(|pairs| {
            pairs
                .into_iter()
                .map(|(label, value)| MetadataItem { label, value })
                .collect()
        })
        .unwrap_or_default()
}

/// f32 vector as a little-endian BLOB.
pub fn f32_blob(vector: &[f32]) -> Vec<u8> {
    vector
        .iter()
        .flat_map(|value| value.to_le_bytes())
        .collect()
}

/// Little-endian BLOB as an f32 vector (surplus bytes are ignored).
pub fn blob_f32(blob: &[u8]) -> Vec<f32> {
    blob.as_chunks::<4>()
        .0
        .iter()
        .map(|chunk| f32::from_le_bytes(*chunk))
        .collect()
}

/// Intersection over union of two boxes `(x, y, w, h)`.
fn iou(a: (f32, f32, f32, f32), b: (f32, f32, f32, f32)) -> f32 {
    let x1 = a.0.max(b.0);
    let y1 = a.1.max(b.1);
    let x2 = (a.0 + a.2).min(b.0 + b.2);
    let y2 = (a.1 + a.3).min(b.1 + b.3);
    let intersection = (x2 - x1).max(0.0) * (y2 - y1).max(0.0);
    let union = a.2 * a.3 + b.2 * b.3 - intersection;
    if union <= 0.0 {
        0.0
    } else {
        intersection / union
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::scanner::MediaKind;

    fn test_dir(name: &str) -> PathBuf {
        let dir = std::env::temp_dir().join(format!(
            "mediasorter-catalog-{name}-{}-{}",
            std::process::id(),
            Utc::now().timestamp_nanos_opt().unwrap_or_default()
        ));
        std::fs::create_dir_all(&dir).unwrap();
        dir
    }

    fn sep() -> String {
        std::path::MAIN_SEPARATOR.to_string()
    }

    /// Platform-independent absolute test path from parts separated by `/`.
    fn p(relative: &str) -> PathBuf {
        let base = if cfg!(windows) {
            PathBuf::from("C:\\fotos")
        } else {
            PathBuf::from("/fotos")
        };
        relative
            .split('/')
            .filter(|part| !part.is_empty())
            .fold(base, |path, part| path.join(part))
    }

    fn record(path: &Path) -> MediaRecord {
        MediaRecord {
            path: path.to_path_buf(),
            kind: crate::scanner::media_kind(path).unwrap_or(MediaKind::Image),
            size_bytes: 1000,
            modified_at: DateTime::from_timestamp(1_700_000_000, 0),
            captured_at: Some("2023-07-14T15:30:00".to_owned()),
            capture_offset: Some("+02:00".to_owned()),
            location: None,
            camera_make: Some("Canon".to_owned()),
            camera_model: Some("EOS R6".to_owned()),
            camera_settings: vec![MetadataItem {
                label: "Blende".to_owned(),
                value: "f/2.8".to_owned(),
            }],
            width: Some(6000),
            height: Some(4000),
            duration_secs: None,
        }
    }

    fn add(catalog: &Catalog, relative: &str) -> MediaId {
        catalog.upsert_media(&record(&p(relative))).unwrap()
    }

    #[test]
    fn damaged_catalog_is_set_aside() {
        let dir = std::env::temp_dir().join(format!("ms-katalog-kaputt-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let path = dir.join("catalog.sqlite3");
        assert_eq!(set_aside_if_damaged(&path), None, "none there yet");
        drop(Catalog::open(&path).unwrap());
        assert_eq!(set_aside_if_damaged(&path), None, "in Ordnung");
        std::fs::write(&path, vec![7u8; 40_000]).unwrap();
        assert!(Catalog::open(&path).is_err());
        let aside = set_aside_if_damaged(&path).unwrap();
        assert_eq!(std::fs::read(aside).unwrap().len(), 40_000);
        assert!(Catalog::open(&path).unwrap().roots().unwrap().is_empty());
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn open_creates_schema_with_wal_and_reopens() {
        let dir = test_dir("open");
        let path = dir.join("sub").join("catalog.sqlite3");
        {
            let catalog = Catalog::open(&path).unwrap();
            assert_eq!(catalog.schema_version().unwrap(), SCHEMA_VERSION);
            let mode: String = catalog
                .connection()
                .query_row("PRAGMA journal_mode", [], |row| row.get(0))
                .unwrap();
            assert_eq!(mode.to_lowercase(), "wal");
            let fk: i64 = catalog
                .connection()
                .query_row("PRAGMA foreign_keys", [], |row| row.get(0))
                .unwrap();
            assert_eq!(fk, 1);
            let id = add(&catalog, "a/1.jpg");
            catalog.set_rating(&[id], 4).unwrap();
            catalog.set_setting("theme", "dunkel").unwrap();
        }
        let catalog = Catalog::open(&path).unwrap();
        let items = catalog.load_all().unwrap();
        assert_eq!(items.len(), 1);
        assert_eq!(items[0].rating, 4);
        assert_eq!(catalog.setting("theme").unwrap().as_deref(), Some("dunkel"));
        drop(catalog);
        let _ = std::fs::remove_dir_all(dir);
    }

    #[test]
    fn newer_schema_is_rejected() {
        let dir = test_dir("newer");
        let path = dir.join("catalog.sqlite3");
        {
            let conn = Connection::open(&path).unwrap();
            conn.pragma_update(None, "user_version", SCHEMA_VERSION + 1)
                .unwrap();
        }
        let error = Catalog::open(&path).err().unwrap();
        assert!(error.to_string().contains("newer"));
        let _ = std::fs::remove_dir_all(dir);
    }

    #[test]
    fn upsert_roundtrips_record_and_computes_taken_ts() {
        let catalog = Catalog::open_in_memory().unwrap();
        let mut rec = record(&p("urlaub/IMG_1.JPG"));
        rec.location = Some(GpsLocation {
            latitude: 48.1,
            longitude: 11.5,
        });
        rec.captured_at = Some("2023-07-14T15:30:00.25".to_owned());
        let id = catalog.upsert_media(&rec).unwrap();
        let item = catalog.load_one(id).unwrap().unwrap();
        assert_eq!(item.path, p("urlaub/IMG_1.JPG"));
        assert_eq!(item.record.camera_model.as_deref(), Some("EOS R6"));
        assert_eq!(item.record.camera_settings.len(), 1);
        assert_eq!(item.record.camera_settings[0].value, "f/2.8");
        assert_eq!(item.record.modified_at, rec.modified_at);
        assert_eq!(item.record.width, Some(6000));
        let location = item.record.location.as_ref().unwrap();
        assert!((location.latitude - 48.1).abs() < 1e-9);
        let expected =
            NaiveDateTime::parse_from_str("2023-07-14 15:30:00", "%Y-%m-%d %H:%M:%S").unwrap();
        assert_eq!(item.taken(), Some(expected));
        assert_eq!(item.taken_ts, Some(expected.and_utc().timestamp()));

        // Without an EXIF time: time of change in local time.
        let mut rec = record(&p("urlaub/clip.mp4"));
        rec.captured_at = None;
        let id = catalog.upsert_media(&rec).unwrap();
        let item = catalog.load_one(id).unwrap().unwrap();
        assert_eq!(item.kind(), MediaKind::Video);
        let local = rec.modified_at.unwrap().with_timezone(&Local).naive_local();
        assert_eq!(item.taken(), Some(local));
        assert!(catalog.load_one(9999).unwrap().is_none());
    }

    #[test]
    fn user_data_survives_reindex() {
        let catalog = Catalog::open_in_memory().unwrap();
        let id = add(&catalog, "a/1.jpg");
        catalog.set_rating(&[id], 5).unwrap();
        catalog.set_favorite(&[id], true).unwrap();
        catalog.set_caption(id, "  Sonnenuntergang ").unwrap();
        catalog.add_tag(&[id], "Urlaub").unwrap();
        let album = catalog.create_album("Italien").unwrap();
        catalog.add_to_album(album, &[id]).unwrap();
        let person = catalog.create_person("Anna").unwrap();
        catalog
            .replace_faces(
                id,
                &[NewFace {
                    x: 0.1,
                    y: 0.1,
                    w: 0.2,
                    h: 0.2,
                    score: 0.9,
                    embedding: vec![1.0, 0.0],
                }],
            )
            .unwrap();
        let face = catalog.faces_for(id).unwrap()[0].id;
        catalog.assign_faces(&[face], Some(person), true).unwrap();
        catalog.set_edit(id, Some("{\"rotate\":90}")).unwrap();
        catalog.set_embedding(id, "clip", &[0.5, -0.5]).unwrap();
        catalog.set_hashes(id, "abc", Some(u64::MAX - 1)).unwrap();
        catalog
            .set_place(id, Some("München"), Some("Deutschland"))
            .unwrap();

        // Indexed again, unchanged.
        assert_eq!(add(&catalog, "a/1.jpg"), id);
        let item = catalog.load_one(id).unwrap().unwrap();
        assert_eq!(item.content_hash.as_deref(), Some("abc"));
        assert_eq!(item.phash, Some(u64::MAX - 1));
        assert!(item.faces_done && item.semantic_done && item.geo_done);

        // File changed: hash gone, user data stays.
        let mut changed = record(&p("a/1.jpg"));
        changed.size_bytes = 2000;
        assert_eq!(catalog.upsert_media(&changed).unwrap(), id);
        let item = catalog.load_one(id).unwrap().unwrap();
        assert_eq!(item.rating, 5);
        assert!(item.favorite);
        assert_eq!(item.caption, "Sonnenuntergang");
        assert_eq!(item.tags, vec!["Urlaub".to_owned()]);
        assert_eq!(item.albums, vec![album]);
        assert_eq!(item.persons, vec![person]);
        assert_eq!(item.face_count, 1);
        assert_eq!(item.edit_json.as_deref(), Some("{\"rotate\":90}"));
        assert_eq!(item.place.as_deref(), Some("München"));
        assert!(item.geo_done, "the place stays, as the GPS is unchanged");
        assert!(
            !item.faces_done && !item.semantic_done,
            "content changed → analyses due again"
        );
        assert_eq!(catalog.faces_for(id).unwrap()[0].person_id, Some(person));
        assert_eq!(item.content_hash, None);
        assert_eq!(item.phash, None);
        assert_eq!(item.record.size_bytes, 2000);
        assert_eq!(
            catalog.embeddings("clip").unwrap(),
            vec![(id, vec![0.5, -0.5])]
        );

        // GPS changed → geocoding needed again.
        changed.location = Some(GpsLocation {
            latitude: 1.0,
            longitude: 2.0,
        });
        catalog.upsert_media(&changed).unwrap();
        assert_eq!(
            catalog.pending(Task::Geo, 10).unwrap(),
            vec![(id, p("a/1.jpg"))]
        );
    }

    #[test]
    fn rename_file_keeps_data_and_moves_folder() {
        let catalog = Catalog::open_in_memory().unwrap();
        let id = add(&catalog, "a/1.jpg");
        let other = add(&catalog, "b/2.jpg");
        catalog.set_rating(&[id], 3).unwrap();
        catalog.rename_path(&p("a/1.jpg"), &p("b/neu.jpg")).unwrap();
        let item = catalog.load_one(id).unwrap().unwrap();
        assert_eq!(item.path, p("b/neu.jpg"));
        assert_eq!(item.rating, 3);
        assert_eq!(
            item.folder_id,
            catalog.load_one(other).unwrap().unwrap().folder_id
        );
        let folders = catalog.folders().unwrap();
        assert_eq!(folders.len(), 1, "the empty folder a is removed");
        assert_eq!(folders[0].count, 2);

        // Overwriting an existing target.
        catalog.rename_path(&p("b/neu.jpg"), &p("b/2.jpg")).unwrap();
        assert!(catalog.load_one(other).unwrap().is_none());
        assert_eq!(catalog.load_one(id).unwrap().unwrap().path, p("b/2.jpg"));
        assert_eq!(catalog.media_count().unwrap(), 1);
    }

    #[test]
    fn rename_folder_updates_prefix_folders_and_roots() {
        let catalog = Catalog::open_in_memory().unwrap();
        let root = catalog.add_root(&p("")).unwrap();
        let inner_root = catalog.add_root(&p("urlaub/2023")).unwrap();
        let a = add(&catalog, "urlaub/1.jpg");
        let b = add(&catalog, "urlaub/2023/2.jpg");
        let c = add(&catalog, "urlaub2/3.jpg"); // same prefix without a separator – must not go along
        catalog.add_tag(&[a, b], "Meer").unwrap();

        catalog
            .rename_path(&p("urlaub"), &p("reisen/urlaub"))
            .unwrap();
        assert_eq!(
            catalog.load_one(a).unwrap().unwrap().path,
            p("reisen/urlaub/1.jpg")
        );
        let moved = catalog.load_one(b).unwrap().unwrap();
        assert_eq!(moved.path, p("reisen/urlaub/2023/2.jpg"));
        assert_eq!(moved.tags, vec!["Meer".to_owned()]);
        assert_eq!(
            catalog.load_one(c).unwrap().unwrap().path,
            p("urlaub2/3.jpg")
        );

        let folders = catalog.folders().unwrap();
        let paths: Vec<PathBuf> = folders.iter().map(|folder| folder.path.clone()).collect();
        assert_eq!(
            paths,
            vec![p("reisen/urlaub"), p("reisen/urlaub/2023"), p("urlaub2")]
        );
        assert_eq!(folders[1].id, moved.folder_id);
        assert_eq!(folders[1].root_id, Some(inner_root));
        assert_eq!(folders[0].root_id, Some(root));
        let roots = catalog.roots().unwrap();
        assert!(roots
            .iter()
            .any(|r| r.id == inner_root && r.path == p("reisen/urlaub/2023")));

        let states = catalog.file_states(&p("reisen")).unwrap();
        assert_eq!(states.len(), 2);
        assert!(states.contains_key(&p("reisen/urlaub/2023/2.jpg")));

        // Merging with an existing target folder.
        let d = add(&catalog, "ziel/4.jpg");
        catalog.rename_path(&p("urlaub2"), &p("ziel")).unwrap();
        let moved_c = catalog.load_one(c).unwrap().unwrap();
        assert_eq!(moved_c.path, p("ziel/3.jpg"));
        assert_eq!(
            moved_c.folder_id,
            catalog.load_one(d).unwrap().unwrap().folder_id
        );
        assert_eq!(catalog.folders().unwrap().len(), 3);
        // Unknown path: nothing to do.
        catalog.rename_path(&p("gibtsnicht"), &p("x")).unwrap();
    }

    #[test]
    fn rename_folder_with_umlauts_and_spaces() {
        let catalog = Catalog::open_in_memory().unwrap();
        let a = add(&catalog, "Ürlaub München/Straße 1.jpg");
        let b = add(&catalog, "Ürlaub München/Tag 2/ß é.jpg");
        let c = add(&catalog, "Ürlaub Münchenß/x.jpg");
        catalog.set_rating(&[a, b], 2).unwrap();
        catalog
            .rename_path(&p("Ürlaub München"), &p("Reisen/Bayern ÄÖÜ"))
            .unwrap();
        let moved = catalog.load_one(b).unwrap().unwrap();
        assert_eq!(moved.path, p("Reisen/Bayern ÄÖÜ/Tag 2/ß é.jpg"));
        assert_eq!(moved.rating, 2);
        assert_eq!(
            catalog.load_one(a).unwrap().unwrap().path,
            p("Reisen/Bayern ÄÖÜ/Straße 1.jpg")
        );
        assert_eq!(
            catalog.load_one(c).unwrap().unwrap().path,
            p("Ürlaub Münchenß/x.jpg")
        );
        let paths: Vec<PathBuf> = catalog
            .folders()
            .unwrap()
            .into_iter()
            .map(|folder| folder.path)
            .collect();
        assert_eq!(
            paths,
            vec![
                p("Reisen/Bayern ÄÖÜ"),
                p("Reisen/Bayern ÄÖÜ/Tag 2"),
                p("Ürlaub Münchenß")
            ]
        );
        // Shorter target name (bytes ≠ characters).
        catalog
            .rename_path(&p("Reisen/Bayern ÄÖÜ"), &p("ü"))
            .unwrap();
        assert_eq!(
            catalog.load_one(b).unwrap().unwrap().path,
            p("ü/Tag 2/ß é.jpg")
        );
        assert_eq!(catalog.file_states(&p("ü")).unwrap().len(), 2);
    }

    #[test]
    fn taken_ts_ignores_long_subseconds_and_catalog_is_send() {
        fn assert_send<T: Send>() {}
        assert_send::<Catalog>();
        assert_send::<MediaItem>();
        let mut rec = record(&p("s/1.jpg"));
        rec.captured_at = Some("2023-07-14T15:30:00.1234567890123".to_owned());
        let expected =
            NaiveDateTime::parse_from_str("2023-07-14 15:30:00", "%Y-%m-%d %H:%M:%S").unwrap();
        assert_eq!(taken_ts(&rec), Some(expected.and_utc().timestamp()));
        rec.captured_at = Some("kaputt".to_owned());
        rec.modified_at = None;
        assert_eq!(taken_ts(&rec), None);
    }

    #[test]
    fn taken_src_exif_filename_file_and_migration_backfill() {
        let dir = test_dir("taken-src");
        let path = dir.join("catalog.sqlite3");
        let named = NaiveDateTime::parse_from_str("2024-05-12 14:30:15", "%Y-%m-%d %H:%M:%S").unwrap();
        let (exif, by_name, by_file) = {
            let catalog = Catalog::open(&path).unwrap();
            let exif = add(&catalog, "t/IMG_20240512_143015.jpg");
            let mut rec = record(&p("t/IMG_20240512_143015b.jpg"));
            rec.captured_at = None;
            let by_name = catalog.upsert_media(&rec).unwrap();
            rec.path = p("t/DSC_0001.jpg");
            let by_file = catalog.upsert_media(&rec).unwrap();
            let src = |id| catalog.load_many(&[id]).unwrap().remove(0).taken_src;
            assert_eq!(src(exif).as_deref(), Some("exif"));
            assert_eq!(src(by_name).as_deref(), Some("filename"));
            assert_eq!(src(by_file).as_deref(), Some("file"));
            assert_eq!(catalog.load_many(&[by_name]).unwrap()[0].taken_ts, Some(named.and_utc().timestamp()));
            // Recreate the state of a schema 2 catalog.
            catalog.connection().execute_batch("ALTER TABLE media DROP COLUMN taken_src; UPDATE media SET taken_ts = 1; PRAGMA user_version = 2;").unwrap();
            (exif, by_name, by_file)
        };
        let catalog = Catalog::open(&path).unwrap();
        let mut rows = catalog.load_many(&[exif, by_name, by_file]).unwrap();
        rows.sort_by_key(|m| m.id);
        let got: Vec<_> = rows.iter().map(|m| (m.taken_src.as_deref(), m.taken_ts)).collect();
        assert_eq!(got, [(Some("exif"), Some(1)), (Some("filename"), Some(named.and_utc().timestamp())), (Some("file"), Some(1))]);
        drop(catalog);
        let _ = std::fs::remove_dir_all(dir);
    }

    #[test]
    fn remove_paths_cascades_and_handles_folders() {
        let catalog = Catalog::open_in_memory().unwrap();
        let a = add(&catalog, "x/1.jpg");
        let b = add(&catalog, "x/sub/2.jpg");
        let c = add(&catalog, "xy/3.jpg");
        catalog.add_tag(&[a, b], "weg").unwrap();
        catalog.add_tag(&[c], "bleibt").unwrap();
        let album = catalog.create_album("A").unwrap();
        catalog.add_to_album(album, &[a, b, c]).unwrap();
        catalog.set_album_cover(album, Some(a)).unwrap();
        catalog
            .replace_faces(
                a,
                &[NewFace {
                    x: 0.0,
                    y: 0.0,
                    w: 0.5,
                    h: 0.5,
                    score: 1.0,
                    embedding: vec![],
                }],
            )
            .unwrap();
        let person = catalog.create_person("Bob").unwrap();
        let face = catalog.faces_for(a).unwrap()[0].id;
        catalog.assign_faces(&[face], Some(person), true).unwrap();
        catalog.set_person_cover(person, Some(face)).unwrap();
        catalog.set_embedding(a, "clip", &[1.0]).unwrap();

        assert_eq!(catalog.remove_paths(&[p("x")]).unwrap(), 2);
        assert_eq!(catalog.media_count().unwrap(), 1);
        assert!(catalog.all_faces().unwrap().is_empty());
        assert!(catalog.embeddings("clip").unwrap().is_empty());
        assert_eq!(catalog.all_tags().unwrap(), vec![("bleibt".to_owned(), 1)]);
        let tag_rows: i64 = catalog
            .connection()
            .query_row("SELECT COUNT(*) FROM tags", [], |r| r.get(0))
            .unwrap();
        assert_eq!(tag_rows, 1);
        let albums = catalog.albums().unwrap();
        assert_eq!(albums[0].count, 1);
        assert_eq!(albums[0].cover, Some(c));
        let persons = catalog.persons().unwrap();
        assert_eq!(persons[0].cover_face, None);
        assert_eq!(persons[0].face_count, 0);
        assert_eq!(catalog.folders().unwrap().len(), 1);
        assert_eq!(catalog.remove_paths(&[p("xy/3.jpg")]).unwrap(), 1);
        assert!(catalog.folders().unwrap().is_empty());
    }

    #[test]
    fn roots_add_remove() {
        let catalog = Catalog::open_in_memory().unwrap();
        let a = catalog.add_root(&p("a")).unwrap();
        assert_eq!(catalog.add_root(&p("a")).unwrap(), a, "idempotent");
        let b = catalog.add_root(&p("b")).unwrap();
        add(&catalog, "a/1.jpg");
        add(&catalog, "b/2.jpg");
        let folders = catalog.folders().unwrap();
        assert_eq!(folders[0].root_id, Some(a));
        catalog.remove_root(a).unwrap();
        assert_eq!(
            catalog.roots().unwrap(),
            vec![Root {
                id: b,
                path: p("b")
            }]
        );
        let items = catalog.load_all().unwrap();
        assert_eq!(items.len(), 1);
        assert_eq!(items[0].path, p("b/2.jpg"));

        // Nested root: removing the inner one keeps the media.
        let inner = catalog.add_root(&p("b/inner")).unwrap();
        add(&catalog, "b/inner/3.jpg");
        catalog.remove_root(inner).unwrap();
        assert_eq!(catalog.media_count().unwrap(), 2);
        assert!(catalog
            .folders()
            .unwrap()
            .iter()
            .all(|folder| folder.root_id == Some(b)));
    }

    #[test]
    fn tags_albums_and_folders() {
        let catalog = Catalog::open_in_memory().unwrap();
        let a = add(&catalog, "f/1.jpg");
        let mut newer = record(&p("f/2.jpg"));
        newer.captured_at = Some("2024-01-01T10:00:00".to_owned());
        let b = catalog.upsert_media(&newer).unwrap();
        catalog.add_tag(&[a, b], "Strand").unwrap();
        catalog.add_tag(&[b], "strand").unwrap(); // same tag (NOCASE)
        catalog.add_tag(&[a], "Familie").unwrap();
        assert!(catalog.add_tag(&[a], "  ").is_err());
        assert_eq!(
            catalog.all_tags().unwrap(),
            vec![("Familie".to_owned(), 1), ("Strand".to_owned(), 2)]
        );
        assert_eq!(
            catalog.load_one(a).unwrap().unwrap().tags,
            vec!["Familie".to_owned(), "Strand".to_owned()]
        );
        catalog.rename_tag("familie", "Strand").unwrap();
        assert_eq!(catalog.all_tags().unwrap(), vec![("Strand".to_owned(), 2)]);
        catalog.remove_tag(&[a, b], "STRAND").unwrap();
        assert!(catalog.all_tags().unwrap().is_empty());
        catalog
            .set_tags(a, &["x".to_owned(), "y".to_owned(), " ".to_owned()])
            .unwrap();
        assert_eq!(
            catalog.load_one(a).unwrap().unwrap().tags,
            vec!["x".to_owned(), "y".to_owned()]
        );

        let album = catalog.create_album("Sommer").unwrap();
        catalog.add_to_album(album, &[b, a, b]).unwrap();
        assert_eq!(catalog.album_media(album).unwrap(), vec![b, a]);
        catalog.reorder_album(album, &[a]).unwrap();
        assert_eq!(catalog.album_media(album).unwrap(), vec![a, b]);
        catalog.rename_album(album, "Sommer 2024").unwrap();
        let info = &catalog.albums().unwrap()[0];
        assert_eq!(
            (info.name.as_str(), info.count, info.cover),
            ("Sommer 2024", 2, Some(a))
        );
        catalog.remove_from_album(album, &[a]).unwrap();
        assert_eq!(
            catalog.load_one(a).unwrap().unwrap().albums,
            Vec::<i64>::new()
        );
        assert!(catalog.add_to_album(album + 100, &[a]).is_err());
        catalog.delete_album(album).unwrap();
        assert!(catalog.albums().unwrap().is_empty());
        assert_eq!(catalog.media_count().unwrap(), 2);

        let folder = &catalog.folders().unwrap()[0];
        assert_eq!(folder.name, "f");
        assert_eq!(folder.count, 2);
        assert_eq!(folder.cover, Some(b));
        assert_eq!(
            folder.newest_ts,
            catalog.load_one(b).unwrap().unwrap().taken_ts
        );

        catalog.set_rating(&[a], 9).unwrap();
        assert_eq!(catalog.load_one(a).unwrap().unwrap().rating, 5);
    }

    #[test]
    fn faces_and_persons() {
        let catalog = Catalog::open_in_memory().unwrap();
        let a = add(&catalog, "p/1.jpg");
        let b = add(&catalog, "p/2.jpg");
        let face = |x: f32| NewFace {
            x,
            y: 0.1,
            w: 0.2,
            h: 0.2,
            score: 0.8,
            embedding: vec![x, 1.0],
        };
        catalog.replace_faces(a, &[face(0.1), face(0.6)]).unwrap();
        catalog.replace_faces(b, &[face(0.3)]).unwrap();
        let faces_a = catalog.faces_for(a).unwrap();
        assert_eq!(faces_a.len(), 2);
        assert_eq!(faces_a[0].embedding, vec![0.1, 1.0]);
        let anna = catalog.create_person("Anna").unwrap();
        let anne = catalog.create_person("Anne").unwrap();
        catalog
            .assign_faces(&[faces_a[0].id], Some(anna), true)
            .unwrap();
        catalog.set_person_cover(anna, Some(faces_a[0].id)).unwrap();
        catalog
            .assign_faces(&[catalog.faces_for(b).unwrap()[0].id], Some(anne), false)
            .unwrap();
        catalog.set_faces_ignored(&[faces_a[1].id], true).unwrap();
        let item = catalog.load_one(a).unwrap().unwrap();
        assert_eq!((item.face_count, item.persons.clone()), (1, vec![anna]));

        // Detecting again with a slightly moved box keeps the assignment and the cover.
        catalog
            .replace_faces(a, &[face(0.11), face(0.6), face(0.85)])
            .unwrap();
        let faces_a = catalog.faces_for(a).unwrap();
        assert_eq!(faces_a.len(), 3);
        assert_eq!(faces_a[0].person_id, Some(anna));
        assert!(faces_a[0].confirmed);
        assert!(faces_a[1].ignored);
        assert_eq!(faces_a[2].person_id, None);
        let persons = catalog.persons().unwrap();
        assert_eq!(persons[0].cover_face, Some(faces_a[0].id));
        assert_eq!(persons[0].cover_media, Some(a));

        catalog.merge_persons(anna, &[anne]).unwrap();
        let persons = catalog.persons().unwrap();
        assert_eq!(persons.len(), 1);
        assert_eq!(persons[0].face_count, 2);
        catalog.rename_person(anna, "Anna M.").unwrap();
        catalog.set_person_hidden(anna, true).unwrap();
        let person = &catalog.persons().unwrap()[0];
        assert_eq!((person.name.as_str(), person.hidden), ("Anna M.", true));
        assert_eq!(catalog.all_faces().unwrap().len(), 4);
        catalog.delete_person(anna).unwrap();
        assert!(catalog
            .all_faces()
            .unwrap()
            .iter()
            .all(|f| f.person_id.is_none() && !f.confirmed));
        assert!(catalog.load_one(b).unwrap().unwrap().persons.is_empty());
    }

    #[test]
    fn pending_tasks() {
        let catalog = Catalog::open_in_memory().unwrap();
        let image = add(&catalog, "t/1.jpg");
        let video = add(&catalog, "t/2.mp4");
        let mut gps = record(&p("t/3.jpg"));
        gps.location = Some(GpsLocation {
            latitude: 52.5,
            longitude: 13.4,
        });
        gps.captured_at = Some("2020-01-01T00:00:00".to_owned());
        let gps = catalog.upsert_media(&gps).unwrap();

        let ids = |task| {
            catalog
                .pending(task, 100)
                .unwrap()
                .into_iter()
                .map(|(id, _)| id)
                .collect::<Vec<_>>()
        };
        assert_eq!(ids(Task::Hash).len(), 3);
        let mut faces = ids(Task::Faces);
        faces.sort();
        assert_eq!(faces, vec![image, gps]);
        assert!(!ids(Task::Semantic).contains(&video));
        assert_eq!(ids(Task::Geo), vec![gps]);
        assert_eq!(catalog.pending(Task::Hash, 1).unwrap().len(), 1);
        assert_eq!(catalog.pending_count(Task::Hash).unwrap(), 3);

        catalog.set_hashes(image, "h", None).unwrap();
        catalog.mark_done(video, Task::Hash).unwrap();
        assert_eq!(ids(Task::Hash), vec![gps]);
        assert_eq!(catalog.load_one(video).unwrap().unwrap().content_hash, None);
        catalog.replace_faces(image, &[]).unwrap();
        catalog.mark_done(gps, Task::Faces).unwrap();
        assert!(ids(Task::Faces).is_empty());
        catalog.set_embedding(image, "clip", &[0.0]).unwrap();
        assert_eq!(ids(Task::Semantic), vec![gps]);
        catalog.set_place(gps, None, None).unwrap();
        assert!(ids(Task::Geo).is_empty());
        catalog.reset_task(Task::Semantic).unwrap();
        assert_eq!(ids(Task::Semantic).len(), 2);
        assert_eq!(catalog.embeddings("clip").unwrap().len(), 1);
    }

    #[test]
    fn transaction_rolls_back_on_error() {
        let catalog = Catalog::open_in_memory().unwrap();
        let result: Result<()> = catalog.transaction(|catalog| {
            add(catalog, "r/1.jpg");
            catalog.add_tag(&[1], "x")?;
            bail!("Cancelled")
        });
        assert!(result.is_err());
        assert_eq!(catalog.media_count().unwrap(), 0);
        catalog
            .transaction(|catalog| {
                add(catalog, "r/1.jpg");
                Ok(())
            })
            .unwrap();
        assert_eq!(catalog.media_count().unwrap(), 1);
    }

    /// Several threads, each with its own connection, open a new
    /// catalog file at the same time (migration race) and write in parallel.
    #[test]
    fn concurrent_open_and_writes_from_several_threads() {
        let dir = test_dir("concurrent");
        let path = dir.join("catalog.sqlite3");
        let threads = 6;
        let barrier = std::sync::Barrier::new(threads);
        std::thread::scope(|scope| {
            for t in 0..threads {
                let (path, barrier) = (&path, &barrier);
                scope.spawn(move || {
                    barrier.wait();
                    let catalog = Catalog::open(path).unwrap();
                    for i in 0..40 {
                        let id = add(&catalog, &format!("t{t}/{i}.jpg"));
                        catalog.set_rating(&[id], (i % 6) as u8).unwrap();
                        catalog.add_tag(&[id], "gemeinsam").unwrap();
                        if i % 10 == 0 {
                            catalog.load_all().unwrap();
                            // Short write transaction that makes others wait.
                            catalog
                                .transaction(|catalog| {
                                    catalog.set_setting(&format!("k{t}"), &i.to_string())?;
                                    std::thread::sleep(std::time::Duration::from_millis(20));
                                    Ok(())
                                })
                                .unwrap();
                        }
                    }
                });
            }
        });
        let catalog = Catalog::open(&path).unwrap();
        assert_eq!(catalog.schema_version().unwrap(), SCHEMA_VERSION);
        assert_eq!(catalog.media_count().unwrap(), threads * 40);
        assert_eq!(
            catalog.all_tags().unwrap(),
            vec![("gemeinsam".to_owned(), threads * 40)]
        );
        drop(catalog);
        let _ = std::fs::remove_dir_all(dir);
    }

    /// A panic in a transaction must not leave the write lock open.
    #[test]
    fn panic_inside_transaction_releases_write_lock() {
        let dir = test_dir("panic");
        let path = dir.join("catalog.sqlite3");
        let catalog = Catalog::open(&path).unwrap();
        let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
            let _ = catalog.transaction(|catalog| -> Result<()> {
                add(catalog, "x/1.jpg");
                panic!("absichtlich");
            });
        }));
        assert!(result.is_err());
        assert!(catalog.connection().is_autocommit());
        assert_eq!(catalog.media_count().unwrap(), 0);
        let other = Catalog::open(&path).unwrap();
        other
            .connection()
            .busy_timeout(std::time::Duration::from_millis(200))
            .unwrap();
        other.set_setting("x", "1").unwrap();
        add(&catalog, "x/2.jpg");
        drop((catalog, other));
        let _ = std::fs::remove_dir_all(dir);
    }

    #[test]
    fn settings_roundtrip() {
        let catalog = Catalog::open_in_memory().unwrap();
        assert_eq!(catalog.setting("x").unwrap(), None);
        catalog.set_setting("x", "1").unwrap();
        catalog.set_setting("x", "2").unwrap();
        assert_eq!(catalog.setting("x").unwrap().as_deref(), Some("2"));
        catalog.remove_setting("x").unwrap();
        assert_eq!(catalog.setting("x").unwrap(), None);
    }

    #[test]
    fn prefix_range_bounds() {
        let (lower, upper) = prefix_range(&format!("{}a", sep()));
        assert!(is_same_or_inside(
            &format!("{}a{}b", sep(), sep()),
            &format!("{}a", sep())
        ));
        assert!(!is_same_or_inside(
            &format!("{}ab", sep()),
            &format!("{}a", sep())
        ));
        assert!(lower < upper);
        assert!((0.0..=1.0).contains(&iou((0.0, 0.0, 1.0, 1.0), (0.5, 0.5, 1.0, 1.0))));
        assert_eq!(blob_f32(&f32_blob(&[1.5, -2.0])), vec![1.5, -2.0]);
    }

    /// Load 50,000 synthetic media. `cargo test --release --lib catalog -- --ignored --nocapture`
    #[test]
    #[ignore]
    fn bench_load_all_50k() {
        let dir = test_dir("bench");
        let catalog = Catalog::open(&dir.join("catalog.sqlite3")).unwrap();
        let started = std::time::Instant::now();
        let album = catalog.create_album("Alle").unwrap();
        let person = catalog.create_person("P").unwrap();
        catalog
            .transaction(|catalog| {
                let mut ids = Vec::new();
                // Realistic: 10 camera settings and GPS per picture.
                let mut template = record(&p("x.jpg"));
                template.camera_settings = (0..10)
                    .map(|n| MetadataItem {
                        label: format!("Einstellung {n}"),
                        value: format!("Wert {n} mm"),
                    })
                    .collect();
                template.location = Some(GpsLocation {
                    latitude: 48.0,
                    longitude: 11.0,
                });
                for i in 0..50_000 {
                    let mut rec = template.clone();
                    rec.path = p(&format!("ordner{}/IMG_{i:05}.jpg", i / 500));
                    let id = catalog.upsert_media(&rec)?;
                    ids.push(id);
                }
                for chunk in ids.chunks(10) {
                    catalog.add_tag(&chunk[..3], "tag")?;
                    catalog.add_tag(&chunk[..1], "selten")?;
                }
                catalog.add_to_album(album, &ids[..10_000])?;
                for &id in ids.iter().step_by(5) {
                    catalog.replace_faces(
                        id,
                        &[NewFace {
                            x: 0.1,
                            y: 0.1,
                            w: 0.1,
                            h: 0.1,
                            score: 0.9,
                            embedding: vec![0.0; 128],
                        }],
                    )?;
                }
                Ok(())
            })
            .unwrap();
        let faces: Vec<i64> = catalog
            .all_faces()
            .unwrap()
            .iter()
            .step_by(2)
            .map(|face| face.id)
            .collect();
        catalog.assign_faces(&faces, Some(person), true).unwrap();
        println!("Aufbau 50k: {:?}", started.elapsed());

        let mut elapsed = std::time::Duration::MAX;
        let mut items = Vec::new();
        for _ in 0..3 {
            let started = std::time::Instant::now();
            items = catalog.load_all().unwrap();
            println!("load_all 50k: {:?}", started.elapsed());
            elapsed = elapsed.min(started.elapsed());
        }
        // Freshly opened connection (cold page cache, OS cache warm).
        let fresh = Catalog::open(&dir.join("catalog.sqlite3")).unwrap();
        let started = std::time::Instant::now();
        assert_eq!(fresh.load_all().unwrap().len(), 50_000);
        println!("load_all 50k (neue Verbindung): {:?}", started.elapsed());
        assert_eq!(items.len(), 50_000);
        assert_eq!(items[0].tags.len(), 2);
        assert_eq!(items[0].face_count, 1);
        let started = std::time::Instant::now();
        let folders = catalog.folders().unwrap();
        println!(
            "folders(): {:?} ({} Ordner)",
            started.elapsed(),
            folders.len()
        );
        let started = std::time::Instant::now();
        let states = catalog.file_states(&p("")).unwrap();
        println!("file_states 50k: {:?}", started.elapsed());
        assert_eq!(states.len(), 50_000);
        assert!(
            elapsed < std::time::Duration::from_secs(1),
            "load_all too slow: {elapsed:?}"
        );
        drop(catalog);
        let _ = std::fs::remove_dir_all(dir);
    }
}
