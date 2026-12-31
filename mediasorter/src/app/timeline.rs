//! Zeitstrahl: Gruppierung der sichtbaren Medien nach Tag/Monat und das
//! Layout des virtualisierten Rasters: Reihen im echten Seitenverhältnis der Fotos,
//! Tage mit wenigen Fotos nebeneinander in einer Zeile (wie auf der Fotos-Website, layout.ts).
//! Rein, ohne UI – deshalb testbar.

use std::{collections::HashMap, ops::Range};

use chrono::{Datelike, NaiveDate};

use super::model::Item;

const WEEKDAYS: [&str; 7] = ["Mo.", "Di.", "Mi.", "Do.", "Fr.", "Sa.", "So."];
const MONTHS: [&str; 12] = [
    "Januar", "Februar", "März", "April", "Mai", "Juni", "Juli", "August", "September", "Oktober", "November",
    "Dezember",
];
const SHORT_MONTHS: [&str; 12] =
    ["Jan.", "Feb.", "März", "Apr.", "Mai", "Juni", "Juli", "Aug.", "Sept.", "Okt.", "Nov.", "Dez."];

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Grouping {
    /// Flaches Raster ohne Überschriften.
    Flat,
    Day,
    Month,
}

/// Abschnitt im Raster: `len` Medien ab Position `start` der sichtbaren Liste.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Section {
    /// Leer = keine Überschrift (flaches Raster).
    pub title: String,
    /// Häufigster Ort des Abschnitts, sonst leer.
    pub subtitle: String,
    /// 0 = ohne Aufnahmedatum.
    pub year: i32,
    /// 1–12, 0 = ohne Aufnahmedatum.
    pub month: u32,
    pub start: usize,
    pub len: usize,
}

pub(super) fn place_of(item: &Item) -> Option<String> {
    let media = &item.media;
    let place = media.place.as_deref().map(str::trim).filter(|p| !p.is_empty());
    let country = media.country.as_deref().map(str::trim).filter(|c| !c.is_empty());
    match (place, country) {
        (Some(place), Some(country)) if !place.contains(country) => Some(format!("{place}, {country}")),
        (Some(place), _) => Some(place.to_owned()),
        (None, country) => country.map(str::to_owned),
    }
}

/// „So., 14. Juli“, in anderen Jahren als diesem mit Jahr.
pub fn day_title(date: NaiveDate, this_year: i32) -> String {
    let day = format!(
        "{}, {}. {}",
        WEEKDAYS[date.weekday().num_days_from_monday() as usize],
        date.day(),
        SHORT_MONTHS[date.month0() as usize]
    );
    if date.year() == this_year { day } else { format!("{day} {}", date.year()) }
}

/// „Juli 2019“ für die Jahresleiste.
pub fn month_label(section: &Section) -> String {
    match section.month {
        0 => String::new(),
        month => format!("{} {}", MONTHS[(month as usize - 1).min(11)], section.year),
    }
}

/// Gruppiert die (nach Datum sortierte) sichtbare Liste in aufeinanderfolgende Abschnitte.
pub fn sections(items: &[Item], visible: &[usize], grouping: Grouping, this_year: i32) -> Vec<Section> {
    if visible.is_empty() {
        return Vec::new();
    }
    if grouping == Grouping::Flat {
        let len = visible.len();
        return vec![Section { title: String::new(), subtitle: String::new(), year: 0, month: 0, start: 0, len }];
    }
    let key = |index: usize| -> Option<NaiveDate> {
        let item = items.get(index)?;
        let date = item.media.taken().filter(|_| item.dated)?.date();
        match grouping {
            Grouping::Month => date.with_day(1),
            _ => Some(date),
        }
    };

    let mut out = Vec::new();
    let mut start = 0;
    while start < visible.len() {
        let current = key(visible[start]);
        let len = visible[start..].iter().take_while(|&&index| key(index) == current).count();
        // Häufigster Ort des Abschnitts.
        let mut places: HashMap<String, usize> = HashMap::new();
        for &index in &visible[start..start + len] {
            if let Some(place) = items.get(index).and_then(place_of) {
                *places.entry(place).or_default() += 1;
            }
        }
        let place = places.into_iter().max_by(|a, b| a.1.cmp(&b.1).then_with(|| b.0.cmp(&a.0))).map(|(p, _)| p);
        let title = match current {
            None => "Ohne Aufnahmedatum".to_owned(),
            Some(date) if grouping == Grouping::Month => format!("{} {}", MONTHS[date.month0() as usize], date.year()),
            Some(date) => day_title(date, this_year),
        };
        out.push(Section {
            title,
            subtitle: place.unwrap_or_default(),
            year: current.map_or(0, |d| d.year()),
            month: current.map_or(0, |d| d.month()),
            start,
            len,
        });
        start += len;
    }
    out
}

/// Maße des Rasters (px).
#[derive(Clone, Copy, Debug, Default, PartialEq)]
pub struct Shape {
    /// Nutzbare Breite und gewünschte Höhe einer Reihe.
    pub width: f32,
    pub row: f32,
    /// Abstand zwischen Fotos.
    pub gap: f32,
    /// Höhe einer Überschrift.
    pub head: f32,
    /// Platz für die Beschriftung unter jedem Foto (0 = keine).
    pub caption: f32,
    /// Luft unter einem Abschnitt.
    pub below: f32,
    /// Kurze Abschnitte in einer Zeile: Abstand dazwischen und Mindestbreite (Platz für die Überschrift).
    pub between: f32,
    pub least: f32,
}

/// Eine Reihe Fotos. Sie gehört zu genau einem Abschnitt; nebeneinander liegende Abschnitte haben
/// Reihen auf derselben Höhe.
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct Row {
    pub y: f32,
    /// Höhe der Fotos (ohne Beschriftung).
    pub height: f32,
    pub section: usize,
    /// Erste Position in der sichtbaren Liste.
    pub start: usize,
    pub count: usize,
}

/// Lage einer Überschrift.
#[derive(Clone, Copy, Debug, Default, PartialEq)]
pub struct Place {
    pub x: f32,
    pub y: f32,
    pub width: f32,
    /// Erste Reihe des Abschnitts.
    pub row: usize,
}

#[derive(Clone, Debug, Default, PartialEq)]
pub struct Layout {
    pub shape: Shape,
    /// Mit Überschriften (sonst flaches Raster).
    pub headings: bool,
    pub rows: Vec<Row>,
    /// Je Abschnitt.
    pub places: Vec<Place>,
    /// Je Foto: linker Rand und Breite.
    pub x: Vec<f32>,
    pub width: Vec<f32>,
    pub height: f32,
}

/// Sehr breite oder hohe Bilder werden etwas beschnitten gezeigt, sonst wäre ein Panorama nur ein Faden.
const MIN_RATIO: f32 = 0.42;
const MAX_RATIO: f32 = 4.0;
/// So weit darf eine Zeile schrumpfen/wachsen, um rechts bündig zu enden.
const SHRINK: f32 = 0.86;
const GROW: f32 = 1.24;
const GROW_LAST: f32 = 1.3;
/// Abstand über der ersten Zeile.
pub const TOP: f32 = 6.0;

pub fn clamp_ratio(ratio: f32) -> f32 {
    if ratio.is_finite() { ratio.clamp(MIN_RATIO, MAX_RATIO) } else { 1.0 }
}

struct Builder<'a> {
    ratio: &'a [f32],
    sections: &'a [Section],
    out: Layout,
}

impl Builder<'_> {
    /// Fotos `from..to` als eine Reihe; mit `right` endet das letzte genau dort.
    fn row(&mut self, section: usize, from: usize, to: usize, left: f32, top: f32, height: f32, right: Option<f32>) {
        let mut position = left;
        for index in from..to {
            let end = right.filter(|_| index + 1 == to).unwrap_or(position + self.ratio[index] * height);
            let x = position.round();
            self.out.x[index] = x;
            self.out.width[index] = (end.round() - x).max(1.0);
            position = end + self.out.shape.gap;
        }
        self.out.rows.push(Row { y: top, height: height.round(), section, start: from, count: to - from });
    }

    fn sum(&self, section: usize) -> f32 {
        let Section { start, len, .. } = self.sections[section];
        self.ratio[start..start + len].iter().sum()
    }

    /// Breite eines Abschnitts, der als eine Reihe der Höhe `height` gezeigt wird.
    fn natural(&self, (section, sum): (usize, f32), height: f32) -> f32 {
        sum * height + (self.sections[section].len - 1) as f32 * self.out.shape.gap
    }

    fn line_width(&self, line: &[(usize, f32)], height: f32) -> f32 {
        let shape = &self.out.shape;
        let gaps = line.len().saturating_sub(1) as f32 * shape.between;
        line.iter().map(|&entry| self.natural(entry, height).max(shape.least)).sum::<f32>() + gaps
    }

    /// Höhe, bei der die Zeile genau so breit ist wie das Raster.
    fn solve(&self, line: &[(usize, f32)], mut low: f32, mut high: f32) -> f32 {
        for _ in 0..14 {
            let middle = (low + high) / 2.0;
            if self.line_width(line, middle) > self.out.shape.width { high = middle } else { low = middle }
        }
        low
    }

    /// Kurze Abschnitte nebeneinander setzen.
    fn flush(&mut self, line: &mut Vec<(usize, f32)>, y: &mut f32, head: f32) {
        if line.is_empty() {
            return;
        }
        let shape = self.out.shape;
        let too_wide = self.line_width(line, shape.row) > shape.width;
        let full = too_wide || self.line_width(line, shape.row * GROW) >= shape.width;
        let height = if too_wide {
            self.solve(line, shape.row * SHRINK, shape.row)
        } else if full {
            self.solve(line, shape.row, shape.row * GROW)
        } else {
            shape.row
        };
        let mut left = 0.0;
        for (number, &entry) in line.iter().enumerate() {
            let (section, _) = entry;
            let natural = self.natural(entry, height);
            let own = natural.max(shape.least);
            let Section { start, len, .. } = self.sections[section];
            let width = own.min(shape.width - left).max(1.0);
            self.out.places[section] = Place { x: left.round(), y: *y, width: width.round(), row: self.out.rows.len() };
            let flush_right = full && own <= natural + 1.0 && number + 1 == line.len();
            self.row(section, start, start + len, left, *y + head, height, flush_right.then_some(shape.width));
            left += own + shape.between;
        }
        *y += head + height.round() + shape.caption + shape.below;
        line.clear();
    }

    /// Großer Abschnitt: so viele Reihen wie nötig, jede so breit wie das Raster.
    fn rows(&mut self, section: usize, y: &mut f32, head: f32) {
        let shape = self.out.shape;
        let Section { start, len, .. } = self.sections[section];
        let end = start + len;
        self.out.places[section] = Place { x: 0.0, y: *y, width: shape.width, row: self.out.rows.len() };
        let mut top = *y + head;
        let mut from = start;
        let mut before = shape.row;
        while from < end {
            let (mut to, mut sum) = (from, 0.0);
            let (mut height, mut without) = (f32::INFINITY, f32::INFINITY);
            while to < end && height > shape.row {
                sum += self.ratio[to];
                to += 1;
                without = height;
                height = (shape.width - shape.gap * (to - from - 1) as f32) / sum;
            }
            if height > shape.row {
                // Letzte Reihe: nur strecken, wenn sie fast voll ist.
                if height <= shape.row * GROW_LAST {
                    self.row(section, from, end, 0.0, top, height, Some(shape.width));
                } else {
                    height = before.clamp(shape.row * 0.85, shape.row * 1.15);
                    self.row(section, from, end, 0.0, top, height, None);
                }
            } else {
                // Ein Foto weniger macht die Reihe höher: nehmen, was näher an der Wunschhöhe liegt.
                if to - from > 1 && without * height < shape.row * shape.row && without < shape.row * 1.6 {
                    to -= 1;
                    height = without;
                }
                self.row(section, from, to, 0.0, top, height, Some(shape.width));
            }
            before = height;
            top += height.round() + shape.caption + shape.gap;
            from = to;
        }
        *y = top - shape.gap + shape.below;
    }
}

/// `ratios[i]` = Breite/Höhe des Fotos an Position `i` der sichtbaren Liste.
pub fn layout(sections: &[Section], ratios: &[f32], shape: Shape) -> Layout {
    let count = sections.last().map_or(0, |s| s.start + s.len);
    let mut ratio: Vec<f32> = ratios.iter().take(count).map(|&r| clamp_ratio(r)).collect();
    ratio.resize(count, 1.0);
    let headings = sections.iter().any(|section| !section.title.is_empty());
    let shape = Shape { width: shape.width.max(1.0), row: shape.row.max(1.0), ..shape };
    let out = Layout {
        shape,
        headings,
        rows: Vec::new(),
        places: vec![Place::default(); sections.len()],
        x: vec![0.0; count],
        width: vec![0.0; count],
        height: 0.0,
    };
    let mut build = Builder { ratio: &ratio, sections, out };
    let head = if headings { shape.head } else { 0.0 };
    let mut y = TOP;
    // Abschnitte, die in eine Reihe passen, warten hier, bis ihre Zeile voll ist.
    let mut line: Vec<(usize, f32)> = Vec::new();
    for section in 0..sections.len() {
        let entry = (section, build.sum(section));
        if headings && build.natural(entry, shape.row * SHRINK).max(shape.least) <= shape.width {
            line.push(entry);
            if line.len() > 1 && build.line_width(&line, shape.row * SHRINK) > shape.width {
                line.pop();
                build.flush(&mut line, &mut y, head);
                line.push(entry);
            }
            continue;
        }
        build.flush(&mut line, &mut y, head);
        build.rows(section, &mut y, head);
    }
    build.flush(&mut line, &mut y, head);
    let mut out = build.out;
    out.height = if count == 0 { 2.0 * TOP } else { y - shape.below + TOP };
    out
}

impl Layout {
    /// Höhe einer Reihe mit Beschriftung.
    fn full(&self, row: &Row) -> f32 {
        row.height + self.shape.caption
    }

    /// Oberkante einer Reihe samt Überschrift, falls sie die erste ihres Abschnitts ist.
    fn outer_top(&self, row: usize) -> f32 {
        let place = self.places.get(self.rows[row].section);
        place.filter(|place| place.row == row).map_or(self.rows[row].y, |place| place.y)
    }

    /// Reihe an der Höhe `y` (die letzte, falls darunter); die Überschrift gehört zur ersten Reihe.
    pub fn row_at(&self, y: f32) -> usize {
        self.rows.partition_point(|row| row.y + self.full(row) <= y).min(self.rows.len().saturating_sub(1))
    }

    /// Reihen, die den Bereich `y..y+height` (plus `overscan` darüber/darunter) berühren; Überschriften zählen mit.
    pub fn range(&self, y: f32, height: f32, overscan: f32) -> Range<usize> {
        let bottom = y + height + overscan;
        let start = self.rows.partition_point(|row| row.y + self.full(row) <= y - overscan);
        let end = self.rows.partition_point(|row| {
            row.y - if self.headings { self.shape.head } else { 0.0 } < bottom
        });
        start..end.max(start)
    }

    /// Fotos in den Reihen `rows` (Positionen der sichtbaren Liste).
    pub fn tiles(&self, rows: &Range<usize>) -> Range<usize> {
        match (self.rows.get(rows.start), rows.end.checked_sub(1).and_then(|last| self.rows.get(last))) {
            (Some(first), Some(last)) if !rows.is_empty() => first.start..last.start + last.count,
            _ => 0..0,
        }
    }

    /// Abschnitte in den Reihen `rows`.
    pub fn sections(&self, rows: &Range<usize>) -> Range<usize> {
        match (self.rows.get(rows.start), rows.end.checked_sub(1).and_then(|last| self.rows.get(last))) {
            (Some(first), Some(last)) if self.headings && !rows.is_empty() => first.section..last.section + 1,
            _ => 0..0,
        }
    }

    /// Abschnitte, deren Überschrift am oberen Rand klebt, wenn bis `y` gescrollt ist (nebeneinander liegende zusammen).
    pub fn sticky(&self, y: f32) -> Range<usize> {
        if !self.headings || self.rows.is_empty() {
            return 0..0;
        }
        let first = self.rows[self.row_at(y)].section;
        let top = self.places[first].y;
        let start = self.places[..first].iter().rposition(|place| place.y != top).map_or(0, |before| before + 1);
        let end = self.places[first..].iter().position(|place| place.y != top).map_or(self.places.len(), |n| first + n);
        start..end
    }

    /// Scrollposition, um Reihe `row` oben zu zeigen; `offset`: Versatz innerhalb der bisher obersten Reihe
    /// (ab der Oberkante mit Überschrift). Weitere Reihen eines Abschnitts landen unter der klebenden Überschrift.
    pub fn scroll_target(&self, row: usize, offset: f32) -> f32 {
        let top = self.outer_top(row);
        let head = if self.headings { self.shape.head } else { 0.0 };
        let reach = self.rows[row].y + self.full(&self.rows[row]) - top;
        let sticky = if top < self.rows[row].y { 0.0 } else { head };
        // Auch das letzte Stück zählt, in dem nur noch die Überschrift über der Reihe klebt: sonst springt es zurück.
        (top - sticky + offset.clamp(0.0, reach + sticky)).max(0.0)
    }

    /// Versatz von Scrollposition `y` innerhalb ihrer obersten Reihe (Gegenstück zu `scroll_target`).
    pub fn offset_in_row(&self, y: f32) -> f32 {
        if self.rows.is_empty() {
            return 0.0;
        }
        let row = self.row_at(y);
        let top = self.outer_top(row);
        let head = if self.headings { self.shape.head } else { 0.0 };
        let sticky = if top < self.rows[row].y { 0.0 } else { head };
        (y - (top - sticky)).max(0.0)
    }

    /// Reihe, die Position `index` der sichtbaren Liste enthält.
    pub fn row_of(&self, index: usize) -> Option<usize> {
        let row = self.rows.partition_point(|row| row.start + row.count <= index);
        (row < self.rows.len()).then_some(row)
    }

    /// Fotos, die ein aufgezogenes Rechteck berührt.
    pub fn hits(&self, left: f32, top: f32, right: f32, bottom: f32) -> Vec<usize> {
        let mut out = Vec::new();
        let first = self.rows.partition_point(|row| row.y + self.full(row) < top);
        for row in self.rows[first..].iter().take_while(|row| row.y <= bottom) {
            out.extend((row.start..row.start + row.count).filter(|&i| self.x[i] <= right && self.x[i] + self.width[i] >= left));
        }
        out
    }
}

/// Jahr der Jahresleiste mit der Scrollposition seines ersten Abschnitts.
pub fn years(sections: &[Section], layout: &Layout) -> Vec<(i32, f32)> {
    let mut out: Vec<(i32, f32)> = Vec::new();
    for (section, place) in sections.iter().zip(&layout.places) {
        if section.year != 0 && out.last().is_none_or(|&(year, _)| year != section.year) {
            out.push((section.year, place.y));
        }
    }
    out
}

/// Jahre, deren Beschriftung auf einer Leiste der Höhe `height` Platz hat, mit ihrer Lage (0–1).
/// `reach` = so weit lässt sich das Raster scrollen.
pub fn year_marks(years: &[(i32, f32)], reach: f32, height: f32, spacing: f32) -> Vec<(i32, f32)> {
    let mut out: Vec<(i32, f32)> = Vec::new();
    for &(year, y) in years {
        let at = if reach > 0.0 { (y / reach).clamp(0.0, 1.0) } else { 0.0 };
        if out.last().is_none_or(|&(_, before)| (at - before) * height >= spacing) {
            out.push((year, at));
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::app::model::{compute_view, Model, Sort, ViewSpec};
    use media_sorter_lib::{catalog::MediaItem, scanner::MediaRecord};
    use std::path::PathBuf;

    fn media(id: i64, taken: Option<&str>, place: Option<&str>) -> MediaItem {
        let ts = taken.map(|t| chrono::NaiveDateTime::parse_from_str(t, "%Y-%m-%d %H:%M").unwrap().and_utc().timestamp());
        MediaItem {
            id,
            path: PathBuf::from(format!("/lib/{id}.jpg")),
            folder_id: 1,
            record: MediaRecord {
                path: PathBuf::from(format!("/lib/{id}.jpg")),
                kind: media_sorter_lib::scanner::MediaKind::Image,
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
            },
            // Ohne EXIF trägt der Katalog das Dateidatum ein.
            taken_ts: ts.or(Some(1_600_000_000)),
            taken_src: Some(if taken.is_some() { "exif" } else { "file" }.to_owned()),
            rating: 0,
            favorite: false,
            caption: String::new(),
            place: place.map(str::to_owned),
            country: place.map(|_| "Italien".to_owned()),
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
            added_at: 0,
        }
    }

    fn sample() -> (Model, Vec<usize>) {
        let mut model = Model::default();
        model.replace(vec![
            media(1, Some("2019-07-14 10:00"), Some("Rom")),
            media(2, Some("2019-07-14 12:00"), Some("Rom")),
            media(3, Some("2019-07-14 18:00"), None),
            media(4, Some("2019-07-02 09:00"), None),
            media(5, None, None),
            media(6, Some("2018-12-24 20:00"), None),
        ]);
        let spec = ViewSpec { sort: Sort::Newest, ..ViewSpec::default() };
        let visible = compute_view(&model.snapshot(), &spec);
        (model, visible)
    }

    const SHAPE: Shape =
        Shape { width: 1000.0, row: 100.0, gap: 2.0, head: 40.0, caption: 0.0, below: 14.0, between: 22.0, least: 150.0 };

    fn section(start: usize, len: usize, year: i32, month: u32) -> Section {
        Section { title: format!("{month}.{year}"), subtitle: String::new(), year, month, start, len }
    }

    /// Abschnitte mit diesen Längen, alle im selben Jahr.
    fn chain(lens: &[usize]) -> Vec<Section> {
        let mut start = 0;
        lens.iter()
            .map(|&len| {
                start += len;
                section(start - len, len, 2020, 1)
            })
            .collect()
    }

    #[test]
    fn groups_by_day_and_month() {
        let (model, visible) = sample();
        let items = model.snapshot();
        let days = sections(&items, &visible, Grouping::Day, 2019);
        let titles: Vec<_> = days.iter().map(|s| (s.title.as_str(), s.subtitle.as_str(), s.len)).collect();
        assert_eq!(
            titles,
            vec![
                ("So., 14. Juli", "Rom, Italien", 3),
                ("Di., 2. Juli", "", 1),
                ("Mo., 24. Dez. 2018", "", 1),
                ("Ohne Aufnahmedatum", "", 1),
            ]
        );
        assert_eq!((days[0].year, days[0].month, days[3].year, days[3].month), (2019, 7, 0, 0));
        assert_eq!((month_label(&days[2]), month_label(&days[3])), ("Dezember 2018".to_owned(), String::new()));
        let months = sections(&items, &visible, Grouping::Month, 2019);
        assert_eq!(months.iter().map(|s| s.title.as_str()).collect::<Vec<_>>(), vec![
            "Juli 2019",
            "Dezember 2018",
            "Ohne Aufnahmedatum"
        ]);
        assert_eq!(months[0].len, 4);
        let flat = sections(&items, &visible, Grouping::Flat, 2019);
        assert_eq!(flat.len(), 1);
        assert!(flat[0].title.is_empty());
        assert!(sections(&items, &[], Grouping::Day, 2019).is_empty());
    }

    #[test]
    fn every_photo_has_a_place_inside_the_page() {
        // Alle Reihenlängen und Seitenverhältnisse durcheinander: nichts ragt heraus, nichts überlappt.
        let ratios: Vec<f32> = (0..400).map(|i| [1.5, 0.67, 1.33, 0.75, 1.78, 9.0, 0.1, 1.0][i * 7 % 8]).collect();
        for lens in [vec![400], vec![1; 400], vec![3, 1, 90, 2, 2, 7, 1, 200, 5, 89]] {
            let sections = chain(&lens);
            for (width, caption) in [(1000.0, 0.0), (717.0, 44.0), (180.0, 0.0)] {
                let shape = Shape { width, caption, ..SHAPE };
                let l = layout(&sections, &ratios, shape);
                assert_eq!(l.rows.iter().map(|r| r.count).sum::<usize>(), 400);
                for row in &l.rows {
                    // Ein Panorama auf einer sehr schmalen Seite (so schmal wird das Fenster nie) bleibt flach.
                    let least = if width > 500.0 { 60.0 } else { 30.0 };
                    assert!(row.height >= least && row.height <= 260.0, "Reihe {row:?}");
                    for i in row.start..row.start + row.count {
                        assert!(l.x[i] >= 0.0 && l.x[i] + l.width[i] <= width + 1.0, "Foto {i} bei {} + {}", l.x[i], l.width[i]);
                        assert!(i == row.start || l.x[i] >= l.x[i - 1] + l.width[i - 1], "Foto {i} überlappt");
                    }
                }
                assert!(l.rows.windows(2).all(|w| w[0].y <= w[1].y && w[0].start + w[0].count == w[1].start));
                let last = l.rows.last().unwrap();
                assert_eq!(l.height, last.y + last.height + caption + TOP);
            }
        }
    }

    #[test]
    fn short_days_share_a_line() {
        // 1 + 2 + 1 Fotos passen nebeneinander, 30 Fotos bekommen eigene Reihen.
        let sections = chain(&[1, 2, 1, 30, 1]);
        let l = layout(&sections, &[1.5; 35], SHAPE);
        assert_eq!((l.places[0].y, l.places[1].y, l.places[2].y), (TOP, TOP, TOP));
        assert!(l.places[1].x >= 150.0 + 22.0 && l.places[2].x > l.places[1].x);
        assert_eq!(l.rows[0].y, TOP + 40.0);
        assert!(l.places[3].y > TOP && l.places[3].x == 0.0 && l.places[4].y > l.places[3].y);
        // Volle Reihen enden rechts bündig, die letzte nur, wenn sie fast voll ist.
        let big: Vec<&Row> = l.rows.iter().filter(|r| r.section == 3).collect();
        for row in &big[..big.len() - 1] {
            let end = row.start + row.count - 1;
            assert_eq!(l.x[end] + l.width[end], 1000.0);
        }
        // Flaches Raster: keine Überschriften, nichts nebeneinander.
        let flat = [Section { title: String::new(), subtitle: String::new(), year: 0, month: 0, start: 0, len: 3 }];
        let l = layout(&flat, &[1.0; 3], SHAPE);
        assert!(!l.headings && l.rows.len() == 1 && l.rows[0].y == TOP);
        assert_eq!(l.sections(&(0..1)), 0..0);
        assert_eq!(layout(&[], &[], SHAPE).height, 2.0 * TOP);
    }

    #[test]
    fn lookup_by_height_and_position() {
        let sections = chain(&[1, 2, 30, 1]);
        let l = layout(&sections, &[1.5; 34], SHAPE);
        assert_eq!(l.row_at(0.0), 0);
        assert_eq!(l.row_at(1e9), l.rows.len() - 1);
        assert_eq!((l.row_of(0), l.row_of(1), l.row_of(2), l.row_of(33), l.row_of(34)), (Some(0), Some(1), Some(1), Some(l.rows.len() - 1), None));
        // Zeile 1 enthält zwei Abschnitte auf derselben Höhe, danach kommt der große.
        let first = l.range(0.0, 50.0, 0.0);
        assert_eq!((first.clone(), l.tiles(&first), l.sections(&first)), (0..2, 0..3, 0..2));
        assert_eq!(l.sticky(20.0), 0..2);
        let third = l.places[2].y;
        assert_eq!(l.sticky(third + 60.0), 2..3);
        assert_eq!(l.tiles(&(0..0)), 0..0);
        // Aufziehen: nur berührte Fotos, im Abstand darunter keins.
        assert_eq!(l.hits(0.0, 0.0, 10.0, 30.0), Vec::<usize>::new());
        assert_eq!(l.hits(0.0, 50.0, 10.0, 60.0), [0]);
        assert_eq!(l.hits(0.0, 50.0, 1000.0, 60.0), [0, 1, 2]);
        assert_eq!(l.hits(0.0, 0.0, 1000.0, 1e6).len(), 34);
    }

    #[test]
    fn scrolling_back_to_a_row_keeps_the_offset() {
        let sections = chain(&[1, 2, 30, 1]);
        let l = layout(&sections, &[1.5; 34], SHAPE);
        for y in [0.0, 8.0, 30.0, l.places[2].y + 3.0, l.places[2].y + 180.0, l.places[2].y + 300.0] {
            let row = l.row_at(y + 1.0);
            let back = l.scroll_target(row, l.offset_in_row(y));
            assert!((back - y).abs() <= TOP + 1.0, "{y} -> {back}");
        }
        // Erste Reihe eines Abschnitts: mit Überschrift; weitere: unter der klebenden Überschrift.
        let row = l.places[2].row;
        assert_eq!(l.scroll_target(row, 0.0), l.places[2].y);
        assert_eq!(l.scroll_target(row + 1, 0.0), l.rows[row + 1].y - 40.0);
    }

    #[test]
    fn years_for_the_time_bar() {
        let sections = vec![section(0, 40, 2022, 3), section(40, 1, 2021, 12), section(41, 1, 2021, 2), section(42, 60, 2019, 1), section(102, 1, 0, 0)];
        let l = layout(&sections, &[1.5; 103], SHAPE);
        let years = years(&sections, &l);
        assert_eq!(years.iter().map(|y| y.0).collect::<Vec<_>>(), [2022, 2021, 2019]);
        assert_eq!(years[1].1, l.places[1].y);
        let marks = year_marks(&years, 1000.0, 600.0, 22.0);
        assert_eq!(marks[0], (2022, 0.006));
        assert!(marks.windows(2).all(|m| (m[1].1 - m[0].1) * 600.0 >= 22.0));
        // Zu eng: das zweite Jahr fällt weg; nichts zu scrollen: alles oben.
        assert_eq!(year_marks(&[(2022, 0.0), (2021, 10.0), (2020, 500.0)], 1000.0, 600.0, 22.0), [(2022, 0.0), (2020, 0.5)]);
        assert_eq!(year_marks(&[(2022, 0.0), (2021, 10.0)], 0.0, 600.0, 22.0), [(2022, 0.0)]);
    }
}
