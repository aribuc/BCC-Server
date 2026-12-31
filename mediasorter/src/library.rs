//! UI-independent library logic: filtering, sorting and German formatting.

use chrono::{DateTime, Datelike, FixedOffset, NaiveDateTime};

use crate::scanner::{MediaKind, MediaRecord};

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub enum Filter {
    #[default]
    All,
    Photos,
    Videos,
}

impl Filter {
    pub fn from_index(index: i32) -> Self {
        match index {
            1 => Self::Photos,
            2 => Self::Videos,
            _ => Self::All,
        }
    }
}

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub enum SortOrder {
    #[default]
    Newest,
    Oldest,
    Name,
}

impl SortOrder {
    pub fn from_index(index: i32) -> Self {
        match index {
            1 => Self::Oldest,
            2 => Self::Name,
            _ => Self::Newest,
        }
    }
}

/// A scanned record plus values that are expensive to recompute on every
/// filter or sort change.
pub struct Entry {
    pub record: MediaRecord,
    pub file_name: String,
    search_key: String,
    sort_name: String,
    timestamp: i64,
}

impl Entry {
    pub fn new(record: MediaRecord) -> Self {
        let file_name = record
            .path
            .file_name()
            .map(|name| name.to_string_lossy().into_owned())
            .unwrap_or_else(|| record.path.to_string_lossy().into_owned());
        Self {
            search_key: record.path.to_string_lossy().to_lowercase(),
            sort_name: file_name.to_lowercase(),
            timestamp: timestamp(&record),
            file_name,
            record,
        }
    }

    pub fn is_video(&self) -> bool {
        self.record.kind == MediaKind::Video
    }
}

/// Indices of `entries` that match `filter` and `query`, ordered by `sort`.
pub fn visible_indices(entries: &[Entry], filter: Filter, sort: SortOrder, query: &str) -> Vec<usize> {
    let query = query.trim().to_lowercase();
    let mut indices: Vec<usize> = entries
        .iter()
        .enumerate()
        .filter(|(_, entry)| match filter {
            Filter::All => true,
            Filter::Photos => entry.record.kind == MediaKind::Image,
            Filter::Videos => entry.record.kind == MediaKind::Video,
        })
        .filter(|(_, entry)| query.is_empty() || entry.search_key.contains(&query))
        .map(|(index, _)| index)
        .collect();

    match sort {
        SortOrder::Newest => indices.sort_by(|&a, &b| {
            entries[b].timestamp.cmp(&entries[a].timestamp).then_with(|| entries[a].sort_name.cmp(&entries[b].sort_name))
        }),
        SortOrder::Oldest => indices.sort_by(|&a, &b| {
            entries[a].timestamp.cmp(&entries[b].timestamp).then_with(|| entries[a].sort_name.cmp(&entries[b].sort_name))
        }),
        SortOrder::Name => indices.sort_by(|&a, &b| natural_cmp(&entries[a].sort_name, &entries[b].sort_name)),
    }
    indices
}

/// Unix timestamp used for date sorting: EXIF capture time if present,
/// otherwise the file modification time.
fn timestamp(record: &MediaRecord) -> i64 {
    record
        .captured_at
        .as_deref()
        .and_then(|captured| parse_capture_time(captured, record.capture_offset.as_deref()))
        .or_else(|| record.modified_at.map(|date| date.timestamp()))
        .unwrap_or(0)
}

fn parse_capture_time(captured: &str, offset: Option<&str>) -> Option<i64> {
    let naive = NaiveDateTime::parse_from_str(captured, "%Y-%m-%dT%H:%M:%S%.f").ok()?;
    let offset = offset
        .and_then(|offset| DateTime::parse_from_str(&format!("2000-01-01T00:00:00{offset}"), "%Y-%m-%dT%H:%M:%S%:z").ok())
        .map(|date| *date.offset())
        .unwrap_or_else(|| FixedOffset::east_opt(0).unwrap());
    naive.and_local_timezone(offset).single().map(|date| date.timestamp())
}

/// Compares names so that "img2" sorts before "img10".
pub fn natural_cmp(a: &str, b: &str) -> std::cmp::Ordering {
    let mut a = a.chars().peekable();
    let mut b = b.chars().peekable();
    loop {
        match (a.peek().copied(), b.peek().copied()) {
            (None, None) => return std::cmp::Ordering::Equal,
            (None, Some(_)) => return std::cmp::Ordering::Less,
            (Some(_), None) => return std::cmp::Ordering::Greater,
            (Some(x), Some(y)) if x.is_ascii_digit() && y.is_ascii_digit() => {
                let take_number = |chars: &mut std::iter::Peekable<std::str::Chars>| {
                    let mut digits = String::new();
                    while let Some(c) = chars.peek().copied().filter(char::is_ascii_digit) {
                        digits.push(c);
                        chars.next();
                    }
                    digits
                };
                let (x, y) = (take_number(&mut a), take_number(&mut b));
                let (xt, yt) = (x.trim_start_matches('0'), y.trim_start_matches('0'));
                let ordering = xt.len().cmp(&yt.len()).then_with(|| xt.cmp(yt));
                if ordering != std::cmp::Ordering::Equal {
                    return ordering;
                }
            }
            (Some(x), Some(y)) => {
                if x != y {
                    return x.cmp(&y);
                }
                a.next();
                b.next();
            }
        }
    }
}

const MONTHS: [&str; 12] = [
    "Januar", "Februar", "März", "April", "Mai", "Juni", "Juli", "August", "September", "Oktober", "November",
    "Dezember",
];

const WEEKDAYS: [&str; 7] = ["Montag", "Dienstag", "Mittwoch", "Donnerstag", "Freitag", "Samstag", "Sonntag"];

/// Capture time, or the modification time as fallback (`false`).
fn taken(record: &MediaRecord) -> Option<(NaiveDateTime, bool)> {
    record
        .captured_at
        .as_deref()
        .and_then(|captured| NaiveDateTime::parse_from_str(captured, "%Y-%m-%dT%H:%M:%S%.f").ok())
        .map(|date| (date, true))
        .or_else(|| record.modified_at.map(|date| (date.with_timezone(&chrono::Local).naive_local(), false)))
}

/// "12. März 2024, 14:31".
pub fn display_date(record: &MediaRecord) -> String {
    match taken(record) {
        Some((date, _)) => {
            format!("{}. {} {}, {}", date.day(), MONTHS[date.month0() as usize], date.year(), date.format("%H:%M"))
        }
        None => "Kein Datum".to_owned(),
    }
}

/// "12.03.2024", for the line under a tile.
pub fn short_date(record: &MediaRecord) -> String {
    taken(record).map_or_else(|| "Kein Datum".to_owned(), |(date, _)| date.format("%d.%m.%Y").to_string())
}

/// "Dienstag, 12. März 2024".
pub fn display_day(record: &MediaRecord) -> String {
    match taken(record) {
        Some((date, _)) => format!(
            "{}, {}. {} {}",
            WEEKDAYS[date.weekday().num_days_from_monday() as usize],
            date.day(),
            MONTHS[date.month0() as usize],
            date.year()
        ),
        None => "Kein Datum".to_owned(),
    }
}

/// "14:31 Uhr"; without a capture time in the file it says where the date comes from.
pub fn display_time(record: &MediaRecord) -> String {
    match taken(record) {
        Some((date, true)) => format!("{} Uhr", date.format("%H:%M")),
        Some((date, false)) => format!("{} Uhr (Datum der Datei)", date.format("%H:%M")),
        None => String::new(),
    }
}

/// "f/1,9 · 1/100 s · 5,4 mm · ISO 50" from the camera settings that say something to most people.
pub fn exposure(record: &MediaRecord) -> String {
    let value = |label: &str| {
        let item = record.camera_settings.iter().find(|item| item.label == label)?;
        let value = item.value.trim();
        (!value.is_empty()).then(|| value.to_owned())
    };
    // "5.43 mm" → "5,4 mm", "f/2.0" → "f/2"
    let round = |text: String| {
        let digits = |c: char| c.is_ascii_digit() || c == '.';
        let Some(start) = text.find(digits) else { return text };
        let end = text[start..].find(|c| !digits(c)).map_or(text.len(), |length| start + length);
        match text[start..end].parse::<f64>() {
            Ok(number) => {
                let number = format!("{number:.1}");
                let number = number.strip_suffix(".0").unwrap_or(&number).replace('.', ",");
                format!("{}{number}{}", &text[..start], &text[end..])
            }
            Err(_) => text,
        }
    };
    [
        value("Blende").map(round),
        value("Belichtungszeit").map(|time| time.replace('.', ",")),
        value("Brennweite").map(round),
        value("ISO").map(|iso| format!("ISO {iso}")),
    ]
    .into_iter()
    .flatten()
    .collect::<Vec<_>>()
    .join(" · ")
}

/// "12 MP · 4032 × 3024 · 3,2 MB"; `size` = shown size (after turning and cropping).
pub fn file_info(size: Option<(u32, u32)>, bytes: u64) -> String {
    let mut parts = Vec::new();
    if let Some((width, height)) = size {
        let megapixels = width as f64 * height as f64 / 1e6;
        if megapixels >= 0.95 {
            parts.push(format!("{megapixels:.0} MP"));
        }
        parts.push(format!("{width} × {height}"));
    }
    if bytes > 0 {
        parts.push(file_size(bytes));
    }
    parts.join(" · ")
}

/// "3,4 MB" with German decimal separator.
pub fn file_size(bytes: u64) -> String {
    const UNITS: [&str; 4] = ["B", "KB", "MB", "GB"];
    let mut value = bytes as f64;
    let mut unit = 0;
    while value >= 1024.0 && unit < UNITS.len() - 1 {
        value /= 1024.0;
        unit += 1;
    }
    if unit == 0 {
        format!("{bytes} B")
    } else {
        format!("{value:.1} {}", UNITS[unit]).replace('.', ",")
    }
}

pub fn camera_name(record: &MediaRecord) -> Option<String> {
    let make = record.camera_make.as_deref().map(brand).filter(|make| !make.is_empty());
    let model = record.camera_model.as_deref().map(str::trim).filter(|model| !model.is_empty());
    match (make, model) {
        (Some(make), Some(model)) => {
            let (first, rest) = model.split_once(' ').unwrap_or((model, ""));
            let same = |word: &str| word.eq_ignore_ascii_case(first);
            if record.camera_make.as_deref().is_some_and(|make| make.split_whitespace().any(same)) {
                // Many vendors repeat the make in the model ("Canon" + "Canon EOS R6").
                Some(format!("{} {rest}", brand(first)).trim_end().to_owned())
            } else if model.to_lowercase().starts_with(&make.to_lowercase()) {
                Some(model.to_owned())
            } else {
                Some(format!("{make} {model}"))
            }
        }
        (make, model) => make.or(model.map(str::to_owned)),
    }
}

/// "NIKON CORPORATION" → "Nikon", "OLYMPUS IMAGING CORP." → "Olympus", "samsung" → "Samsung"
fn brand(make: &str) -> String {
    const LEGAL: [&str; 11] =
        ["corporation", "corp", "company", "co", "ltd", "inc", "gmbh", "ag", "imaging", "optical", "electronics"];
    let legal = |word: &str| LEGAL.contains(&word.to_lowercase().split(['.', ',']).next().unwrap_or_default());
    let words = make.split_whitespace().enumerate().take_while(|(at, word)| *at == 0 || !legal(word)).map(|(_, word)| {
        let shouted = word.chars().count() > 3 && word.chars().all(|c| c.is_ascii_uppercase());
        if shouted || word.chars().all(|c| c.is_ascii_lowercase()) {
            word[..1].to_uppercase() + &word[1..].to_lowercase()
        } else {
            word.to_owned()
        }
    });
    words.collect::<Vec<_>>().join(" ")
}

pub fn location(record: &MediaRecord) -> Option<String> {
    let location = record.location.as_ref()?;
    let lat = if location.latitude >= 0.0 { "N" } else { "S" };
    let lon = if location.longitude >= 0.0 { "O" } else { "W" };
    Some(format!(
        "{:.5}° {lat}, {:.5}° {lon}",
        location.latitude.abs(),
        location.longitude.abs()
    ))
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::scanner::{GpsLocation, MediaRecord};
    use std::path::PathBuf;

    fn record(path: &str, kind: MediaKind, captured: Option<&str>) -> MediaRecord {
        MediaRecord {
            path: PathBuf::from(path),
            kind,
            size_bytes: 0,
            modified_at: None,
            captured_at: captured.map(str::to_owned),
            capture_offset: None,
            location: None,
            camera_make: None,
            camera_model: None,
            camera_settings: Vec::new(),
            width: None,
            height: None,
            duration_secs: None,
        }
    }

    fn entries() -> Vec<Entry> {
        vec![
            Entry::new(record("/a/img10.jpg", MediaKind::Image, Some("2021-05-01T10:00:00"))),
            Entry::new(record("/a/img2.jpg", MediaKind::Image, Some("2023-05-01T10:00:00"))),
            Entry::new(record("/a/Urlaub.mp4", MediaKind::Video, Some("2022-05-01T10:00:00"))),
        ]
    }

    #[test]
    fn sorts_by_date_and_name() {
        let entries = entries();
        assert_eq!(visible_indices(&entries, Filter::All, SortOrder::Newest, ""), [1, 2, 0]);
        assert_eq!(visible_indices(&entries, Filter::All, SortOrder::Oldest, ""), [0, 2, 1]);
        assert_eq!(visible_indices(&entries, Filter::All, SortOrder::Name, ""), [1, 0, 2]);
    }

    #[test]
    fn filters_by_kind_and_query() {
        let entries = entries();
        assert_eq!(visible_indices(&entries, Filter::Videos, SortOrder::Newest, ""), [2]);
        assert_eq!(visible_indices(&entries, Filter::Photos, SortOrder::Name, ""), [1, 0]);
        assert_eq!(visible_indices(&entries, Filter::All, SortOrder::Name, "  URLAUB "), [2]);
    }

    #[test]
    fn respects_capture_offset() {
        let utc = parse_capture_time("2024-01-01T12:00:00", None).unwrap();
        let berlin = parse_capture_time("2024-01-01T12:00:00", Some("+01:00")).unwrap();
        assert_eq!(utc - berlin, 3600);
    }

    #[test]
    fn formats_german_values() {
        let mut rec = record("/x.jpg", MediaKind::Image, Some("2024-03-12T14:31:07.25"));
        rec.capture_offset = Some("+01:00".into());
        rec.camera_make = Some("Canon".into());
        rec.camera_model = Some("Canon EOS R6".into());
        rec.location = Some(GpsLocation { latitude: 52.52, longitude: -13.4 });
        assert_eq!(display_date(&rec), "12. März 2024, 14:31");
        assert_eq!(short_date(&rec), "12.03.2024");
        assert_eq!(display_day(&rec), "Dienstag, 12. März 2024");
        assert_eq!(display_time(&rec), "14:31 Uhr");
        assert_eq!(camera_name(&rec).as_deref(), Some("Canon EOS R6"));
        for (make, model, name) in [
            ("NIKON CORPORATION", "NIKON D750", "Nikon D750"),
            ("NIKON", "COOLPIX P900", "Nikon COOLPIX P900"),
            ("OLYMPUS IMAGING CORP.", "E-M10", "Olympus E-M10"),
            ("samsung", "SM-G998B", "Samsung SM-G998B"),
            ("Apple", "iPhone 13", "Apple iPhone 13"),
            ("EASTMAN KODAK COMPANY", "KODAK EASYSHARE C743", "Kodak EASYSHARE C743"),
            ("LG Electronics", "LG-H870", "LG-H870"),
            ("LEICA CAMERA AG", "LEICA M10", "Leica M10"),
            ("SONY", "", "Sony"),
            ("", "DSC-W1", "DSC-W1"),
            ("Canon", "Canon", "Canon"),
        ] {
            rec.camera_make = Some(make.into());
            rec.camera_model = Some(model.into());
            assert_eq!(camera_name(&rec).as_deref(), Some(name));
        }
        rec.camera_make = Some(" ".into());
        rec.camera_model = None;
        assert_eq!(camera_name(&rec), None);
        assert_eq!(location(&rec).as_deref(), Some("52.52000° N, 13.40000° W"));
        assert_eq!(file_size(3_565_158), "3,4 MB");
        assert_eq!(file_size(512), "512 B");
        assert_eq!(file_info(Some((4032, 3024)), 3_565_158), "12 MP · 4032 × 3024 · 3,4 MB");
        assert_eq!(file_info(Some((640, 480)), 512), "640 × 480 · 512 B");
        assert_eq!(file_info(None, 0), "");
    }

    #[test]
    fn exposure_in_one_line() {
        let mut rec = record("/x.jpg", MediaKind::Image, None);
        assert_eq!(exposure(&rec), "");
        for (label, value) in [
            ("Belichtungszeit", "1/100 s"),
            ("Blende", "f/1.89"),
            ("ISO", "50"),
            ("Brennweite", "5.43 mm"),
            ("Blitz", "not fired, no flash function"),
        ] {
            rec.camera_settings.push(crate::scanner::MetadataItem { label: label.into(), value: value.into() });
        }
        assert_eq!(exposure(&rec), "f/1,9 · 1/100 s · 5,4 mm · ISO 50");
        rec.camera_settings = vec![
            crate::scanner::MetadataItem { label: "Blende".into(), value: "f/2.0".into() },
            crate::scanner::MetadataItem { label: "Belichtungszeit".into(), value: "0.5 s".into() },
        ];
        assert_eq!(exposure(&rec), "f/2 · 0,5 s");
        assert_eq!(display_time(&rec), "");
        assert_eq!(display_day(&rec), "Kein Datum");
    }
}
