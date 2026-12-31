//! Aufnahmezeit aus dem Dateinamen – Rückfall, wenn EXIF/Metadaten kein Datum liefern.
//!
//! Handgeschriebener Tokenizer statt Regex: Ziffernfolgen und die Trenner dazwischen werden
//! gegen bekannte Muster geprüft (Kamera/Handy, WhatsApp, Signal, Screenshots, deutsche
//! Schreibweise, Unix-Zeitstempel). Der genaueste plausible Treffer gewinnt.

use std::path::Path;

use chrono::{DateTime, Datelike, Local, NaiveDate, NaiveDateTime, NaiveTime};

/// Datum aus dem Dateinamen von `path` (ohne Endung).
pub fn from_path(path: &Path) -> Option<NaiveDateTime> {
    from_name(path.file_stem()?.to_str()?)
}

/// Lokale (naive) Aufnahmezeit aus einem Dateinamen ohne Endung; `None` ohne plausibles Datum.
/// Nur ein Datum → Mitternacht.
pub fn from_name(stem: &str) -> Option<NaiveDateTime> {
    let bytes = stem.as_bytes();
    let mut runs = Vec::new();
    let mut i = 0;
    while i < bytes.len() {
        let start = i;
        while i < bytes.len() && bytes[i].is_ascii_digit() {
            i += 1;
        }
        if i == start {
            i += 1;
        } else {
            runs.push((start, i));
        }
    }
    let name = Name { stem, runs, max_year: Local::now().year() + 1 };
    let mut best: Option<(u8, NaiveDateTime)> = None;
    for found in (0..name.runs.len()).filter_map(|k| name.at(k)) {
        if best.is_none_or(|(score, _)| found.0 > score) {
            best = Some(found);
        }
    }
    best.map(|(_, date)| date)
}

struct Name<'a> {
    stem: &'a str,
    /// Byte-Bereiche der Ziffernfolgen.
    runs: Vec<(usize, usize)>,
    max_year: i32,
}

impl Name<'_> {
    fn num(&self, k: usize) -> Option<&str> {
        self.runs.get(k).map(|&(a, b)| &self.stem[a..b])
    }

    /// Trenner zwischen Ziffernfolge `k` und `k + 1`.
    fn sep(&self, k: usize) -> Option<&str> {
        Some(&self.stem[self.runs.get(k)?.1..self.runs.get(k + 1)?.0])
    }

    fn date(&self, year: &str, month: &str, day: &str) -> Option<NaiveDate> {
        let year = year.parse().ok().filter(|year| (1990..=self.max_year).contains(year))?;
        NaiveDate::from_ymd_opt(year, month.parse().ok()?, day.parse().ok()?)
    }

    /// Folgen `k + 1`, `k + 2` bei gleichem Ein-Zeichen-Trenner (`2024-05-12`, `12.05.2024`).
    fn triple(&self, k: usize) -> Option<(&str, &str)> {
        let sep = self.sep(k)?;
        if sep.len() != 1 || !"-_. ".contains(sep) || self.sep(k + 1)? != sep || self.num(k + 1)?.len() > 2 {
            return None;
        }
        Some((self.num(k + 1)?, self.num(k + 2)?))
    }

    /// Treffer ab Ziffernfolge `k` mit Genauigkeit (3 = Tag, 5 = Minute, 6 = Sekunde).
    fn at(&self, k: usize) -> Option<(u8, NaiveDateTime)> {
        let n = self.num(k)?;
        let (date, last) = match n.len() {
            // Unix-Sekunden bzw. -Millisekunden (FB_IMG_…, mmexport…).
            10 | 13 => return unix(&n[..10], self.max_year).map(|date| (6, date)),
            8 => (self.date(&n[..4], &n[4..6], &n[6..])?, k),
            14 | 17 => return Some((6, self.date(&n[..4], &n[4..6], &n[6..8])?.and_time(hms(&n[8..])?))),
            4 => {
                let (month, day) = self.triple(k).filter(|(_, day)| day.len() <= 2)?;
                (self.date(n, month, day)?, k + 2)
            }
            1 | 2 => {
                let (month, year) = self.triple(k).filter(|(_, year)| year.len() == 4)?;
                (self.date(year, month, n)?, k + 2)
            }
            _ => return None,
        };
        let (score, time) = self.time(last).unwrap_or((3, NaiveTime::MIN));
        Some((score, date.and_time(time)))
    }

    /// Uhrzeit nach dem Datum, das mit Ziffernfolge `k` endet.
    fn time(&self, k: usize) -> Option<(u8, NaiveTime)> {
        let sep = self.sep(k)?.trim().to_ascii_lowercase();
        if !["", "_", "-", ".", "t", "at", "um"].contains(&sep.as_str()) {
            return None;
        }
        let hour = self.num(k + 1)?;
        if let Some(time) = hms(hour) {
            return Some((6, time));
        }
        let sep = self.sep(k + 1)?;
        let minute = self.num(k + 2)?;
        if hour.len() > 2 || minute.len() != 2 || sep.len() != 1 || !":.-_ ".contains(sep) {
            return None;
        }
        let second = self.num(k + 3).filter(|s| s.len() == 2 && self.sep(k + 2) == Some(sep));
        let time = NaiveTime::from_hms_opt(hour.parse().ok()?, minute.parse().ok()?, second.map_or(Some(0), |s| s.parse().ok())?)?;
        Some((if second.is_some() { 6 } else { 5 }, time))
    }
}

/// `HHMMSS` oder `HHMMSSmmm`.
fn hms(digits: &str) -> Option<NaiveTime> {
    if digits.len() != 6 && digits.len() != 9 {
        return None;
    }
    NaiveTime::from_hms_opt(digits[..2].parse().ok()?, digits[2..4].parse().ok()?, digits[4..6].parse().ok()?)
}

fn unix(seconds: &str, max_year: i32) -> Option<NaiveDateTime> {
    let seconds: i64 = seconds.parse().ok()?;
    // Ab 2000: kleinere Zahlen sind eher Zähler oder Telefonnummern.
    let local = DateTime::from_timestamp(seconds, 0)?.with_timezone(&Local).naive_local();
    (seconds >= 946_684_800 && local.year() <= max_year).then_some(local)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn at(text: &str) -> NaiveDateTime {
        let format = if text.len() == 10 { "%Y-%m-%d" } else { "%Y-%m-%d %H:%M:%S" };
        NaiveDateTime::parse_from_str(text, format)
            .or_else(|_| NaiveDate::parse_from_str(text, format).map(|date| date.and_time(NaiveTime::MIN)))
            .unwrap()
    }

    fn local(seconds: i64) -> NaiveDateTime {
        DateTime::from_timestamp(seconds, 0).unwrap().with_timezone(&Local).naive_local()
    }

    #[test]
    fn file_names() {
        let full = "2024-05-12 14:30:15";
        let minute = "2024-05-12 14:30:00";
        let day = "2024-05-12";
        let cases: &[(&str, Option<&str>)] = &[
            ("IMG_20240512_143015", Some(full)),
            ("IMG-20240512-WA0001", Some(day)),
            ("VID-20240512-WA0012", Some(day)),
            ("PXL_20240512_143015123", Some(full)),
            ("PXL_20240512_143015123.MP", Some(full)),
            ("VID_20240512_143015", Some(full)),
            ("20240512_143015", Some(full)),
            ("20240512-143015", Some(full)),
            ("20240512 143015", Some(full)),
            ("IMG_20240512_143015_1", Some(full)),
            ("IMG_20240512_143015~2", Some(full)),
            ("20240512143015", Some(full)),
            ("2024-05-12 14.30.15", Some(full)),
            ("2024-05-12_14-30-15", Some(full)),
            ("2024-05-12T14:30:15", Some(full)),
            ("Screenshot_2024-05-12-14-30-15", Some(full)),
            ("Screenshot_20240512-143015", Some(full)),
            ("Screenshot 2024-05-12 at 14.30.15", Some(full)),
            ("Bildschirmfoto vom 2024-05-12 14-30-15", Some(full)),
            ("Bildschirmfoto 2024-05-12 um 14.30.15", Some(full)),
            ("WhatsApp Image 2024-05-12 at 14.30.15", Some(full)),
            ("WhatsApp Video 2024-05-12 at 14.30.15 (1)", Some(full)),
            ("signal-2024-05-12-143015", Some(full)),
            ("signal-2024-05-12-14-30-15-123", Some(full)),
            ("Foto 12.05.2024", Some(day)),
            ("12.05.2024 14_30", Some(minute)),
            ("12.05.2024 14:30:15", Some(full)),
            ("2024_05_12", Some(day)),
            ("2024.05.12 Urlaub", Some(day)),
            ("20240512", Some(day)),
            ("Urlaub 2024-5-2", Some("2024-05-02")),
            ("Photo 12-05-2024", Some(day)),
            ("1.5.2024 Geburtstag", Some("2024-05-01")),
            ("20240512_256000", Some(day)),
            ("2024-05-12 14.30 Feier", Some(minute)),
            ("Ordner 3 vom 2024-05-12 14-30-15", Some(full)),
            // Negativ: Zähler, ungültige Werte, unplausible Jahre.
            ("DSC_0001", None),
            ("DSC01234", None),
            ("IMG_1234", None),
            ("123456", None),
            ("P1000123", None),
            ("IMG_99999999", None),
            ("IMG_20241332", None),
            ("IMG_20240230", None),
            ("19800512_120000", None),
            ("Urlaub", None),
            ("", None),
            ("v1.2.3", None),
            ("Scan 0001-0002-0003", None),
            ("12.13.2024", None),
            ("2024-13-01", None),
            ("Telefon 0171234567", None),
            ("4915112345678", None),
            ("Kopie (2)", None),
        ];
        for (name, expected) in cases {
            assert_eq!(from_name(name), expected.map(at), "{name}");
        }
    }

    #[test]
    fn unix_timestamps() {
        let expected = Some(local(1_715_524_215));
        for name in ["1715524215123", "FB_IMG_1715524215123", "mmexport1715524215123", "received_1715524215", "1715524215"] {
            assert_eq!(from_name(name), expected, "{name}");
        }
        // Vor 2000 bzw. weit in der Zukunft → kein Datum.
        assert_eq!(from_name("0946684799"), None);
        assert_eq!(from_name("9999999999"), None);
    }

    #[test]
    fn path_without_extension() {
        assert_eq!(from_path(Path::new("/x/Foto 12.05.2024.jpg")), Some(at("2024-05-12")));
        assert_eq!(from_path(Path::new("/x/IMG_1234.JPG")), None);
    }
}
