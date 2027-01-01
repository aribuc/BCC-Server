//! In-memory library and view: source (sidebar), search, sorting
//! and the list of folders by year. Pure, without UI – so it can be tested.

use std::{
    collections::{BTreeSet, HashMap, HashSet},
    path::{Path, PathBuf},
    sync::Arc,
};

use chrono::{DateTime, Datelike, NaiveDate};
use media_sorter_lib::{
    catalog::{MediaId, MediaItem},
    library,
    nas::NasMedia,
    scanner::MediaKind,
    search::{self, Searchable},
};

/// "Zuletzt hinzugefügt": taken into the catalog in the last 30 days.
pub const RECENT_SECS: i64 = 30 * 24 * 3600;

/// What the sidebar has selected.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub enum Source {
    #[default]
    All,
    Photos,
    Videos,
    Favorites,
    Recent,
    Folder(i64),
    /// Watched folder with all subfolders (`Nav.source` 6, `folder-id` = root id).
    Root(i64, PathBuf),
    /// Album (`Nav.source` 7, `folder-id` = Album-ID).
    Album(i64),
    /// Duplicates view (`Nav.source` 8): a display of its own, the grid stays empty.
    Duplicates,
    /// Fixed selection, e.g. "Ähnliche Bilder" (`Nav.source` 9).
    Ids(Arc<HashSet<MediaId>>),
    /// Map (`Nav.source` 10) and overview of people (11): a display of their own, grid empty.
    Map,
    People,
    /// Place from the sidebar (`Nav.source` 12): country, optionally a city.
    Place(String, Option<String>),
    /// Person (`Nav.source` 13).
    Person(i64),
    /// Fixed selection with a title of its own: unnamed group of faces (14), map cluster (15).
    Pick(Arc<HashSet<MediaId>>, String),
    /// Everything that is on the NAS (`Nav.source` 16).
    Nas,
}

impl Source {
    /// Counterpart of `Nav.source` / `Nav.folder-id` in the interface.
    pub fn from_ui(source: i32, folder: i64) -> Self {
        match source {
            1 => Self::Photos,
            2 => Self::Videos,
            3 => Self::Favorites,
            4 => Self::Recent,
            5 => Self::Folder(folder),
            7 => Self::Album(folder),
            8 => Self::Duplicates,
            16 => Self::Nas,
            _ => Self::All,
        }
    }

    pub fn title(&self) -> &'static str {
        match self {
            Self::All => "All photos and videos",
            Self::Photos => "photos",
            Self::Videos => "videos",
            Self::Favorites => "Favourites",
            Self::Recent => "Recently added",
            Self::Folder(_) | Self::Root(..) => "folder",
            Self::Album(_) => "Album",
            Self::Duplicates => "Duplicates",
            Self::Ids(_) => "Similar pictures",
            Self::Map | Self::Place(..) | Self::Pick(..) => "Places",
            Self::People | Self::Person(_) => "People",
            Self::Nas => "Server",
        }
    }
}

/// Sorting (`Library.sort`).
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub enum Sort {
    #[default]
    Newest,
    Oldest,
    Name,
    Size,
    Rating,
    Added,
}

impl Sort {
    pub fn from_index(index: i32) -> Self {
        match index {
            1 => Self::Oldest,
            2 => Self::Name,
            3 => Self::Size,
            4 => Self::Rating,
            5 => Self::Added,
            _ => Self::Newest,
        }
    }

    /// Only views sorted by the time taken get a timeline.
    pub fn by_date(self) -> bool {
        matches!(self, Self::Newest | Self::Oldest)
    }
}

/// Filter bar (joined with the query with AND).
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Filters {
    pub favorites: bool,
    pub min_rating: u8,
    pub gps: bool,
    /// Exact name of the camera, empty = all.
    pub camera: String,
    /// (year, month 1–12 or 0 = whole year), year 0 = open.
    pub from: (i32, u32),
    pub to: (i32, u32),
    /// 0 all, 1 photos, 2 videos.
    pub kind: u8,
}

impl Filters {
    fn bounds(&self) -> (Option<NaiveDate>, Option<NaiveDate>) {
        let from = (self.from.0 > 0)
            .then(|| NaiveDate::from_ymd_opt(self.from.0, self.from.1.clamp(1, 12), 1))
            .flatten();
        let to = (self.to.0 > 0)
            .then(|| {
                let (year, month) = if self.to.1 == 0 { (self.to.0, 12) } else { (self.to.0, self.to.1.min(12)) };
                let next = if month == 12 { (year + 1, 1) } else { (year, month + 1) };
                NaiveDate::from_ymd_opt(next.0, next.1, 1).and_then(|d| d.pred_opt())
            })
            .flatten();
        (from, to)
    }

    fn accepts(&self, item: &Item, bounds: (Option<NaiveDate>, Option<NaiveDate>)) -> bool {
        let media = &item.media;
        if (self.favorites && !media.favorite)
            || media.rating < self.min_rating
            || (self.gps && !media.has_gps())
            || (!self.camera.is_empty() && item.camera != self.camera)
            || (self.kind == 1 && item.is_video())
            || (self.kind == 2 && !item.is_video())
        {
            return false;
        }
        if bounds.0.is_none() && bounds.1.is_none() {
            return true;
        }
        let Some(date) = media.taken().map(|t| t.date()) else { return false };
        bounds.0.is_none_or(|from| date >= from) && bounds.1.is_none_or(|to| date <= to)
    }

    /// Short description of the active filters (for "Filter aktiv").
    pub fn describe(&self) -> Vec<String> {
        let mut out = Vec::new();
        if self.favorites {
            out.push("Favourites".to_owned());
        }
        if self.min_rating > 0 {
            out.push(format!("from {} {}", self.min_rating, if self.min_rating == 1 { "star" } else { "stars" }));
        }
        if self.gps {
            out.push("with GPS".to_owned());
        }
        if !self.camera.is_empty() {
            out.push(format!("Camera: {}", self.camera));
        }
        let period = |(year, month): (i32, u32)| {
            if month == 0 { year.to_string() } else { format!("{month:02}/{year}") }
        };
        match (self.from.0 > 0, self.to.0 > 0) {
            (true, true) => out.push(format!("{} – {}", period(self.from), period(self.to))),
            (true, false) => out.push(format!("from {}", period(self.from))),
            (false, true) => out.push(format!("until {}", period(self.to))),
            (false, false) => {}
        }
        match self.kind {
            1 => out.push("only photos".to_owned()),
            2 => out.push("only videos".to_owned()),
            _ => {}
        }
        out
    }
}

/// Everything that determines the visible list – is copied into a background thread.
#[derive(Clone, Debug, Default)]
pub struct ViewSpec {
    pub source: Source,
    pub sort: Sort,
    pub query: String,
    pub filters: Filters,
    pub now: i64,
    pub today: NaiveDate,
    /// Names of people for `person:` (id → name).
    pub persons: Arc<HashMap<i64, String>>,
    /// Content search (`inhalt:`): similarity per medium; only these media, sorted by similarity.
    pub ranking: Option<HashMap<MediaId, f32>>,
}

#[derive(Clone)]
pub struct Item {
    pub media: MediaItem,
    pub name: String,
    sort_name: String,
    folder: String,
    pub camera: String,
    /// Time taken from EXIF/metadata (otherwise only the date of the file).
    pub dated: bool,
    /// Comparison with the NAS like `Tile.nas`: 0 without NAS, 1 only local, 2 only NAS, 3 both.
    pub nas: u8,
}

impl Item {
    fn new(media: MediaItem) -> Self {
        let name = media.file_name();
        Self {
            sort_name: name.to_lowercase(),
            folder: media.path.parent().map(|p| p.to_string_lossy().into_owned()).unwrap_or_default(),
            camera: library::camera_name(&media.record).unwrap_or_default(),
            // The time of change does not count as the time taken.
            dated: !matches!(media.taken_src.as_deref(), None | Some("file")),
            nas: 0,
            name,
            media,
        }
    }

    pub fn is_video(&self) -> bool {
        self.media.kind() == MediaKind::Video
    }

    fn timestamp(&self) -> i64 {
        self.media.taken_ts.unwrap_or(0)
    }
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct FolderRow {
    pub id: i64,
    pub name: String,
    pub path: PathBuf,
    pub count: usize,
    /// Newest time taken in the folder (naive seconds), `None` without a date.
    pub newest: Option<i64>,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct YearGroup {
    /// 0 = without a date.
    pub year: i32,
    pub count: usize,
    pub folders: Vec<FolderRow>,
}

/// `items` is shared (`Arc`), so that searching/grouping can run in the background on
/// a snapshot; changes only copy if needed.
#[derive(Default)]
pub struct Model {
    items: Arc<Vec<Item>>,
    by_id: HashMap<MediaId, usize>,
    /// NAS library; entries without a local copy appear with a negative id (−NAS id).
    nas: Arc<Vec<NasMedia>>,
    /// Synced with the NAS (even if it is still empty): then every local medium without a copy counts as missing.
    nas_on: bool,
}

impl Model {
    pub fn len(&self) -> usize {
        self.items.len()
    }

    pub fn item(&self, index: usize) -> Option<&Item> {
        self.items.get(index)
    }

    pub fn get(&self, id: MediaId) -> Option<&Item> {
        self.item(self.index_of(id)?)
    }

    pub fn index_of(&self, id: MediaId) -> Option<usize> {
        self.by_id.get(&id).copied()
    }

    pub fn snapshot(&self) -> Arc<Vec<Item>> {
        self.items.clone()
    }

    pub fn replace(&mut self, media: Vec<MediaItem>) {
        self.items = Arc::new(media.into_iter().map(Item::new).collect());
        self.merge_nas();
    }

    #[cfg(test)]
    pub fn set_nas(&mut self, nas: Arc<Vec<NasMedia>>) {
        let on = !nas.is_empty();
        self.set_nas_connected(nas, on);
    }

    /// State of the NAS after a sync; `connected` also with an empty NAS library (new account).
    pub fn set_nas_connected(&mut self, nas: Arc<Vec<NasMedia>>, connected: bool) {
        self.nas = nas;
        self.nas_on = connected || !self.nas.is_empty();
        self.merge_nas();
    }

    /// Local media that are not on the NAS yet (for "alle hochladen").
    pub fn not_uploaded(&self) -> Vec<MediaId> {
        self.items.iter().filter(|item| item.nas == 1).map(|item| item.media.id).collect()
    }

    pub fn count_not_uploaded(&self) -> usize {
        self.items.iter().filter(|item| item.nas == 1).count()
    }

    /// NAS ids of these media: NAS only (−id) and local copies by SHA-256.
    pub fn nas_ids(&self, ids: &[MediaId]) -> Vec<i64> {
        let mut by_hash: HashMap<&str, Vec<i64>> = HashMap::new();
        for media in self.nas.iter() {
            if let Some(hash) = media.sha256.as_deref() {
                by_hash.entry(hash).or_default().push(media.id);
            }
        }
        let mut out = Vec::new();
        for &id in ids {
            if id < 0 {
                out.push(-id);
            } else if let Some(hits) = self
                .index_of(id)
                .and_then(|index| self.items[index].media.content_hash.as_deref())
                .and_then(|hash| by_hash.get(hash))
            {
                out.extend(hits);
            }
        }
        out
    }

    /// Library ids for NAS ids (counterpart of `nas_ids`, e.g. for NAS albums).
    pub fn items_of_nas(&self, nas_ids: &[i64]) -> HashSet<MediaId> {
        let wanted: HashSet<i64> = nas_ids.iter().copied().collect();
        let local: HashMap<&str, MediaId> = self
            .items
            .iter()
            .filter(|item| item.media.id >= 0)
            .filter_map(|item| Some((item.media.content_hash.as_deref()?, item.media.id)))
            .collect();
        self.nas
            .iter()
            .filter(|media| wanted.contains(&media.id))
            .filter_map(|media| match media.sha256.as_deref().and_then(|hash| local.get(hash)) {
                Some(&id) => Some(id),
                None => self.by_id.contains_key(&-media.id).then_some(-media.id),
            })
            .collect()
    }

    /// Sets the NAS favourite in memory at once; returns the changed entries (for the catalog).
    pub fn set_nas_favorite(&mut self, nas_ids: &[i64], favorite: bool) -> Vec<NasMedia> {
        let wanted: HashSet<i64> = nas_ids.iter().copied().collect();
        let mut changed = Vec::new();
        for media in Arc::make_mut(&mut self.nas).iter_mut().filter(|media| wanted.contains(&media.id)) {
            media.favorite = favorite;
            changed.push(media.clone());
        }
        self.merge_nas();
        changed
    }

    /// Removes NAS entries from the view at once (e.g. after deleting on the NAS).
    pub fn drop_nas(&mut self, nas_ids: &[i64]) {
        let wanted: HashSet<i64> = nas_ids.iter().copied().collect();
        Arc::make_mut(&mut self.nas).retain(|media| !wanted.contains(&media.id));
        self.merge_nas();
    }

    /// Merge again after new checksums; `true` if there is NAS data.
    pub fn refresh_nas(&mut self) -> bool {
        let active = self.nas_on;
        if active {
            self.merge_nas();
        }
        active
    }

    /// Merges local + NAS by SHA-256: the same checksum appears once.
    fn merge_nas(&mut self) {
        let items = Arc::make_mut(&mut self.items);
        items.retain(|item| item.media.id >= 0);
        let on_nas: HashSet<&str> = self.nas.iter().filter_map(|m| m.sha256.as_deref()).collect();
        let active = self.nas_on;
        let mut seen: HashSet<&str> = HashSet::new();
        for item in items.iter_mut() {
            let hash = item.media.content_hash.as_deref();
            item.nas = match (active, hash.is_some_and(|hash| on_nas.contains(hash))) {
                (false, _) => 0,
                (true, false) => 1,
                (true, true) => 3,
            };
        }
        let local: HashSet<String> = items.iter().filter_map(|item| item.media.content_hash.clone()).collect();
        for media in self.nas.iter().filter(|m| !m.archived) {
            if let Some(hash) = media.sha256.as_deref() {
                if local.contains(hash) || !seen.insert(hash) {
                    continue;
                }
            }
            let mut item = Item::new(super::nas::media_item(media));
            item.nas = 2;
            items.push(item);
        }
        self.reindex();
    }

    /// Adds media or replaces them (same id). Returns the ids whose
    /// file has changed (previews have to be loaded again).
    pub fn upsert(&mut self, media: Vec<MediaItem>) -> Vec<MediaId> {
        let mut changed = Vec::new();
        let items = Arc::make_mut(&mut self.items);
        for media in media {
            let item = Item::new(media);
            let id = item.media.id;
            match self.by_id.get(&id) {
                Some(&index) => {
                    let old = &items[index].media;
                    if old.path != item.media.path
                        || old.record.size_bytes != item.media.record.size_bytes
                        || old.record.modified_at != item.media.record.modified_at
                        || old.edit_json != item.media.edit_json
                    {
                        changed.push(id);
                    }
                    items[index] = item;
                }
                None => {
                    self.by_id.insert(id, items.len());
                    items.push(item);
                }
            }
        }
        if !self.nas.is_empty() {
            self.merge_nas();
        }
        changed
    }

    /// Removes media with exactly these paths or below them (folders).
    pub fn remove_paths(&mut self, paths: &[PathBuf]) -> Vec<MediaId> {
        if paths.is_empty() {
            return Vec::new();
        }
        let mut removed = Vec::new();
        Arc::make_mut(&mut self.items).retain(|item| {
            let gone = paths.iter().any(|path| item.media.path.starts_with(path));
            if gone {
                removed.push(item.media.id);
            }
            !gone
        });
        if !removed.is_empty() {
            self.reindex();
        }
        removed
    }

    /// Removes media by id (e.g. entries overwritten at the target).
    pub fn remove_ids(&mut self, ids: &HashSet<MediaId>) {
        if ids.is_empty() {
            return;
        }
        Arc::make_mut(&mut self.items).retain(|item| !ids.contains(&item.media.id));
        self.reindex();
    }

    /// Changes user data (rating, tags …) of the media `ids` in memory.
    pub fn edit(&mut self, ids: &[MediaId], mut f: impl FnMut(&mut MediaItem)) {
        let items = Arc::make_mut(&mut self.items);
        for id in ids {
            if let Some(&index) = self.by_id.get(id) {
                f(&mut items[index].media);
            }
        }
    }

    /// All tags of the library, alphabetical (ignoring case).
    pub fn all_tags(&self) -> Vec<String> {
        let mut tags: Vec<String> = Vec::new();
        let mut seen = std::collections::HashSet::new();
        for item in self.items.iter() {
            for tag in &item.media.tags {
                if seen.insert(tag.to_lowercase()) {
                    tags.push(tag.clone());
                }
            }
        }
        tags.sort_by_key(|tag| tag.to_lowercase());
        tags
    }

    fn reindex(&mut self) {
        self.by_id = self.items.iter().enumerate().map(|(index, item)| (item.media.id, index)).collect();
    }

    /// Names of cameras and years of the library (choices of the filter bar).
    pub fn cameras_and_years(&self) -> (Vec<String>, Vec<i32>) {
        let mut cameras = BTreeSet::new();
        let mut years = BTreeSet::new();
        for item in self.items.iter() {
            if !item.camera.is_empty() {
                cameras.insert(item.camera.as_str());
            }
            if let Some(taken) = item.media.taken() {
                years.insert(taken.year());
            }
        }
        (cameras.into_iter().map(str::to_owned).collect(), years.into_iter().rev().collect())
    }

    /// Folders with their number, grouped by the year of the newest picture (Picasa style):
    /// newest years first, "ohne Datum" last; within a year newest folders first.
    pub fn folder_groups(&self) -> Vec<YearGroup> {
        let mut folders: HashMap<i64, FolderRow> = HashMap::new();
        for item in self.items.iter() {
            let media = &item.media;
            if media.id < 0 {
                continue;
            }
            let row = folders.entry(media.folder_id).or_insert_with(|| {
                let path = media.path.parent().map(Path::to_path_buf).unwrap_or_default();
                FolderRow {
                    id: media.folder_id,
                    name: folder_label(&path),
                    path,
                    count: 0,
                    newest: None,
                }
            });
            row.count += 1;
            row.newest = row.newest.max(media.taken_ts);
        }

        let mut groups: Vec<YearGroup> = Vec::new();
        let mut rows: Vec<FolderRow> = folders.into_values().collect();
        rows.sort_by(|a, b| {
            b.newest.cmp(&a.newest).then_with(|| library::natural_cmp(&a.name.to_lowercase(), &b.name.to_lowercase()))
        });
        for row in rows {
            let year = row.newest.and_then(|ts| DateTime::from_timestamp(ts, 0)).map_or(0, |date| date.year());
            match groups.iter_mut().find(|group| group.year == year) {
                Some(group) => {
                    group.count += row.count;
                    group.folders.push(row);
                }
                None => groups.push(YearGroup { year, count: row.count, folders: vec![row] }),
            }
        }
        // `None` sorts before everything else and so already ends up at the back; year 0 explicitly to the end.
        groups.sort_by_key(|group| if group.year == 0 { i32::MAX } else { -group.year });
        groups
    }

    /// Name and path of a folder.
    pub fn folder(&self, id: i64) -> Option<(String, &Path)> {
        let item = self.items.iter().find(|item| item.media.id >= 0 && item.media.folder_id == id)?;
        let path = item.media.path.parent()?;
        Some((folder_label(path), path))
    }
}

/// Indices of the media that match source, query and filter bar, sorted.
/// Pure and `Send` – runs in the background on a snapshot.
/// Name of a folder for the sidebar. Folders that are only numbers (year/month/day from
/// "Automatisch sortieren") show their number parents too: `2026/03/14` instead of `14`.
fn folder_label(path: &Path) -> String {
    let numeric = |name: &str| !name.is_empty() && name.chars().all(|c| c.is_ascii_digit());
    let mut parts: Vec<String> = Vec::new();
    for component in path.components().rev() {
        let name = component.as_os_str().to_string_lossy();
        if !parts.is_empty() && (parts.len() == 3 || !numeric(&name) || !numeric(&parts[0])) {
            break;
        }
        parts.insert(0, name.into_owned());
    }
    if parts.is_empty() {
        path.to_string_lossy().into_owned()
    } else {
        parts.join("/")
    }
}

pub fn compute_view(items: &[Item], spec: &ViewSpec) -> Vec<usize> {
    let query = search::parse(&spec.query, spec.today);
    let matcher = (!query.is_empty()).then(|| query.matcher());
    let bounds = spec.filters.bounds();
    let now = spec.now;
    let mut indices: Vec<usize> = items
        .iter()
        .enumerate()
        .filter(|(_, item)| match &spec.source {
            Source::All => true,
            Source::Photos => !item.is_video(),
            Source::Videos => item.is_video(),
            Source::Favorites => item.media.favorite,
            Source::Recent => item.media.added_at >= now - RECENT_SECS,
            Source::Folder(id) => item.media.folder_id == *id,
            Source::Root(_, path) => item.media.path.starts_with(path),
            Source::Album(id) => item.media.albums.contains(id),
            Source::Duplicates | Source::Map | Source::People => false,
            Source::Ids(ids) | Source::Pick(ids, _) => ids.contains(&item.media.id),
            Source::Place(country, city) => {
                item.media.country.as_ref() == Some(country)
                    && city.as_ref().is_none_or(|city| item.media.place.as_ref() == Some(city))
            }
            Source::Person(id) => item.media.persons.contains(id),
            Source::Nas => item.nas >= 2,
        })
        .filter(|(_, item)| spec.ranking.as_ref().is_none_or(|ranking| ranking.contains_key(&item.media.id)))
        .filter(|(_, item)| spec.filters.accepts(item, bounds))
        .filter(|(_, item)| {
            let Some(matcher) = &matcher else { return true };
            let media = &item.media;
            // `ort:` finds city and country.
            let place = format!("{} {}", media.place.as_deref().unwrap_or(""), media.country.as_deref().unwrap_or(""));
            let persons: Vec<String> = media.persons.iter().filter_map(|id| spec.persons.get(id).cloned()).collect();
            matcher.matches(&Searchable {
                name: &item.name,
                folder: &item.folder,
                camera: &item.camera,
                caption: &media.caption,
                place: place.trim(),
                tags: &media.tags,
                albums: &[],
                persons: &persons,
                taken: media.taken(),
                kind: media.kind(),
                rating: media.rating,
                favorite: media.favorite,
                has_gps: media.has_gps(),
                face_count: media.face_count,
            })
        })
        .map(|(index, _)| index)
        .collect();

    let name = |a: usize, b: usize| library::natural_cmp(&items[a].sort_name, &items[b].sort_name);
    let newest = |a: usize, b: usize| items[b].timestamp().cmp(&items[a].timestamp()).then_with(|| name(a, b));
    // In the timeline, media without a date taken are in a group of their own at the end.
    let undated_last = |a: usize, b: usize| items[b].dated.cmp(&items[a].dated);
    if let Some(ranking) = &spec.ranking {
        let score = |index: usize| ranking.get(&items[index].media.id).copied().unwrap_or(0.0);
        indices.sort_by(|&a, &b| score(b).total_cmp(&score(a)).then_with(|| name(a, b)));
        return indices;
    }
    match spec.sort {
        Sort::Newest => indices.sort_by(|&a, &b| undated_last(a, b).then_with(|| newest(a, b))),
        Sort::Oldest => indices.sort_by(|&a, &b| {
            undated_last(a, b).then_with(|| items[a].timestamp().cmp(&items[b].timestamp())).then_with(|| name(a, b))
        }),
        Sort::Name => indices.sort_by(|&a, &b| name(a, b)),
        Sort::Size => indices.sort_by(|&a, &b| {
            items[b].media.record.size_bytes.cmp(&items[a].media.record.size_bytes).then_with(|| name(a, b))
        }),
        Sort::Rating => {
            indices.sort_by(|&a, &b| items[b].media.rating.cmp(&items[a].media.rating).then_with(|| newest(a, b)))
        }
        Sort::Added => {
            indices.sort_by(|&a, &b| items[b].media.added_at.cmp(&items[a].media.added_at).then_with(|| newest(a, b)))
        }
    }
    indices
}

#[cfg(test)]
mod tests {
    use super::*;
    use media_sorter_lib::scanner::MediaRecord;

    fn media(id: MediaId, path: &str, folder_id: i64, taken: Option<&str>, video: bool) -> MediaItem {
        let taken_ts = taken
            .map(|t| chrono::NaiveDateTime::parse_from_str(t, "%Y-%m-%d %H:%M").unwrap().and_utc().timestamp());
        let record = MediaRecord {
            path: PathBuf::from(path),
            kind: if video { MediaKind::Video } else { MediaKind::Image },
            size_bytes: 0,
            modified_at: None,
            captured_at: taken.map(|t| format!("{}:00", t.replace(' ', "T"))),
            capture_offset: None,
            location: None,
            camera_make: None,
            camera_model: None,
            camera_settings: Vec::new(),
            width: None,
            height: None,
            duration_secs: None,
        };
        MediaItem {
            id,
            path: PathBuf::from(path),
            folder_id,
            record,
            taken_ts,
            taken_src: taken.map(|_| "exif".to_owned()),
            rating: 0,
            favorite: false,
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
            faces_done: false,
            semantic_done: false,
            geo_done: false,
            added_at: 1_000,
        }
    }

    fn sample() -> Model {
        let mut model = Model::default();
        let mut first = media(1, "/lib/2019/a10.jpg", 1, Some("2019-01-01 10:00"), false);
        first.record.size_bytes = 9_000;
        first.record.camera_make = Some("Canon".into());
        first.record.camera_model = Some("Canon EOS".into());
        let mut second = media(2, "/lib/2019/a2.jpg", 1, Some("2019-03-01 10:00"), false);
        second.rating = 4;
        let mut fav = media(3, "/lib/2020/rom/b.jpg", 2, Some("2020-07-14 10:00"), false);
        fav.favorite = true;
        fav.tags = vec!["urlaub".into()];
        model.replace(vec![
            first,
            second,
            fav,
            media(4, "/lib/2020/rom/clip.mp4", 2, Some("2020-07-15 10:00"), true),
            media(5, "/lib/scans/s.jpg", 3, None, false),
        ]);
        model
    }

    fn ids(model: &Model, indices: &[usize]) -> Vec<MediaId> {
        indices.iter().map(|&i| model.item(i).unwrap().media.id).collect()
    }

    fn today() -> NaiveDate {
        NaiveDate::from_ymd_opt(2024, 1, 1).unwrap()
    }

    fn view(model: &Model, source: Source, sort: Sort, query: &str, filters: Filters, now: i64) -> Vec<MediaId> {
        let spec = ViewSpec { source, sort, query: query.into(), filters, now, today: today(), ..ViewSpec::default() };
        ids(model, &compute_view(&model.snapshot(), &spec))
    }

    #[test]
    fn sources_filter_and_sort() {
        let model = sample();
        let v = |source, sort, query: &str| view(&model, source, sort, query, Filters::default(), 2_000);
        assert_eq!(v(Source::All, Sort::Newest, ""), vec![4, 3, 2, 1, 5]);
        assert_eq!(v(Source::Videos, Sort::Newest, ""), vec![4]);
        // Without a time taken always comes at the end.
        assert_eq!(v(Source::Photos, Sort::Oldest, ""), vec![1, 2, 3, 5]);
        assert_eq!(v(Source::Favorites, Sort::Newest, ""), vec![3]);
        assert_eq!(v(Source::Folder(1), Sort::Name, ""), vec![2, 1]);
        assert_eq!(v(Source::Root(9, PathBuf::from("/lib/2020")), Sort::Name, ""), vec![3, 4]);
        assert_eq!(v(Source::All, Sort::Newest, "#urlaub"), vec![3]);
        assert_eq!(v(Source::All, Sort::Newest, "2019"), vec![2, 1]);
        assert_eq!(v(Source::All, Sort::Newest, "-a10 2019"), vec![2]);
        assert_eq!(v(Source::All, Sort::Rating, "")[0], 2);
        assert_eq!(v(Source::All, Sort::Size, "")[0], 1);
        assert_eq!(v(Source::Recent, Sort::Newest, "").len(), 5);
        assert_eq!(v(Source::Recent, Sort::Newest, "").len(), 5);
        assert_eq!(view(&model, Source::Recent, Sort::Newest, "", Filters::default(), 10_000_000).len(), 0);
    }

    #[test]
    fn filter_bar_combines_with_query() {
        let model = sample();
        let f = |filters: Filters, query: &str| view(&model, Source::All, Sort::Newest, query, filters, 2_000);
        assert_eq!(f(Filters { favorites: true, ..Filters::default() }, ""), vec![3]);
        assert_eq!(f(Filters { min_rating: 4, ..Filters::default() }, ""), vec![2]);
        assert_eq!(f(Filters { kind: 2, ..Filters::default() }, ""), vec![4]);
        assert_eq!(f(Filters { kind: 1, ..Filters::default() }, "2020"), vec![3]);
        assert_eq!(f(Filters { camera: "Canon EOS".into(), ..Filters::default() }, ""), vec![1]);
        assert_eq!(f(Filters { from: (2019, 3), to: (2020, 7), ..Filters::default() }, ""), vec![4, 3, 2]);
        assert_eq!(f(Filters { from: (2020, 0), ..Filters::default() }, ""), vec![4, 3]);
        assert_eq!(f(Filters { to: (2019, 1), ..Filters::default() }, ""), vec![1]);
        assert_eq!(f(Filters { from: (2019, 0), to: (2019, 0), ..Filters::default() }, "-a2"), vec![1]);
        let described = Filters { favorites: true, min_rating: 3, from: (2019, 0), to: (2020, 7), ..Filters::default() };
        assert_eq!(described.describe(), vec!["Favourites", "from 3 stars", "2019 – 07/2020"]);
        let (cameras, years) = model.cameras_and_years();
        assert_eq!(cameras, vec!["Canon EOS"]);
        assert_eq!(years, vec![2020, 2019]);
    }

    #[test]
    fn numeric_folders_show_parents() {
        assert_eq!(folder_label(Path::new("/f/2026/03/14")), "2026/03/14");
        assert_eq!(folder_label(Path::new("/f/Urlaub/03")), "03");
        assert_eq!(folder_label(Path::new("/f/2019")), "2019");
        assert_eq!(folder_label(Path::new("/f/Without a date")), "Without a date");
    }

    #[test]
    fn nas_merge_by_hash() {
        let nas = |id: i64, sha: Option<&str>, archived: bool| NasMedia {
            id,
            name: format!("{id}.jpg"),
            sha256: sha.map(str::to_owned),
            archived,
            ..NasMedia::default()
        };
        let mut a = media(1, "/lib/a.jpg", 1, None, false);
        a.content_hash = Some("aa".into());
        let mut b = media(2, "/lib/b.jpg", 1, None, false);
        b.content_hash = Some("bb".into());
        let mut model = Model::default();
        model.replace(vec![a, b]);
        assert!(model.items.iter().all(|item| item.nas == 0), "no badges without a NAS");
        model.set_nas(Arc::new(vec![
            nas(10, Some("aa"), false),
            nas(11, Some("cc"), false),
            nas(12, Some("cc"), false),
            nas(13, None, false),
            nas(14, Some("dd"), true),
        ]));
        let state = |id| model.item(model.index_of(id).unwrap()).unwrap().nas;
        assert_eq!((state(1), state(2), state(-11), state(-13)), (3, 1, 2, 2));
        assert!(model.index_of(-10).is_none() && model.index_of(-12).is_none() && model.index_of(-14).is_none());
        assert_eq!(model.not_uploaded(), vec![2]);
        assert_eq!(model.folder_groups().iter().map(|g| g.count).sum::<usize>(), 2, "NAS entries without a folder");
        let mut nas_view = view(&model, Source::Nas, Sort::Name, "", Filters::default(), 0);
        nas_view.sort();
        assert_eq!(nas_view, vec![-13, -11, 1]);
        // A new local hash pushes out the NAS entry.
        let mut c = media(3, "/lib/c.jpg", 1, None, false);
        c.content_hash = Some("cc".into());
        model.upsert(vec![c]);
        assert!(model.index_of(-11).is_none());
        assert_eq!(model.item(model.index_of(3).unwrap()).unwrap().nas, 3);
        assert_eq!(model.nas_ids(&[1, -13, 2]), vec![10, 13]);
        assert_eq!(model.items_of_nas(&[10, 11, 12, 13, 14]), HashSet::from([1, 3, -13]));
        assert_eq!(model.set_nas_favorite(&[13], true).len(), 1);
        assert!(model.item(model.index_of(-13).unwrap()).unwrap().media.favorite);
        // Deleted on the NAS: NAS only disappears, BEIDE becomes LOKAL again.
        model.drop_nas(&[10, 13]);
        assert!(model.index_of(-13).is_none());
        assert_eq!(model.item(model.index_of(1).unwrap()).unwrap().nas, 1);
        model.set_nas(Arc::new(Vec::new()));
        assert_eq!(model.len(), 3);
    }

    #[test]
    fn empty_nas_means_everything_is_missing() {
        // new account (e.g. family laptop): NAS connected but still empty -> everything is missing
        let mut a = media(1, "/lib/a.jpg", 1, None, false);
        a.content_hash = Some("aa".into());
        let mut model = Model::default();
        model.replace(vec![a]);
        model.set_nas_connected(Arc::new(Vec::new()), true);
        assert_eq!(model.not_uploaded(), vec![1]);
        assert!(model.refresh_nas());
        // signed out: no badges
        model.set_nas_connected(Arc::new(Vec::new()), false);
        assert!(model.not_uploaded().is_empty());
    }

    #[test]
    fn upsert_and_remove() {
        let mut model = sample();
        let mut moved = media(2, "/lib/2019/neu.jpg", 1, None, false);
        moved.rating = 4;
        assert_eq!(model.upsert(vec![moved, media(9, "/lib/x/9.jpg", 7, None, false)]), vec![2]);
        assert_eq!(model.len(), 6);
        assert_eq!(model.item(model.index_of(2).unwrap()).unwrap().media.rating, 4);

        // The folder prefix removes everything below it, but not "/lib/2020/romx".
        model.upsert(vec![media(10, "/lib/2020/romx/z.jpg", 8, None, false)]);
        let mut removed = model.remove_paths(&[PathBuf::from("/lib/2020/rom")]);
        removed.sort();
        assert_eq!(removed, vec![3, 4]);
        assert!(model.index_of(10).is_some());
        assert_eq!(model.remove_paths(&[PathBuf::from("/lib/x/9.jpg")]), vec![9]);
        assert!(model.index_of(9).is_none());
        // Indices stay consistent after removing.
        for index in 0..model.len() {
            assert_eq!(model.index_of(model.item(index).unwrap().media.id), Some(index));
        }
    }

    #[test]
    fn folders_grouped_by_year() {
        let groups = sample().folder_groups();
        let summary: Vec<(i32, usize, Vec<&str>)> = groups
            .iter()
            .map(|g| (g.year, g.count, g.folders.iter().map(|f| f.name.as_str()).collect()))
            .collect();
        assert_eq!(summary, vec![(2020, 2, vec!["rom"]), (2019, 2, vec!["2019"]), (0, 1, vec!["scans"])]);
        assert_eq!(sample().folder(3), Some(("scans".to_owned(), Path::new("/lib/scans"))));
    }
}
