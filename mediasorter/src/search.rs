//! Suchsprache & Abgleich (rein, keine Datenbank).
//!
//! Deutsch zuerst, englische Aliase. Überblick über die Syntax:
//!
//! - freie Wörter (UND-verknüpft), `"exakte phrase"` (auch „…“), `-ausschluss`, `-"phrase"`
//! - `tag:`/`#urlaub`, `kamera:`/`camera:`, `ort:`/`place:`, `person:`/`@anna`, `album:`,
//!   `ordner:`/`folder:`, `text:`/`name:` (freier Text)
//! - `datum:`/`date:` mit `2023`, `2023-07`, `2023-07-14`, `14.07.2023`, `2021..2023`,
//!   `>=2020`, `märz 2021`, `heute`, `letzte woche` …; zusätzlich `vor:`, `nach:`, `seit:`, `bis:`
//!   und `monat:7`
//! - nackte Jahreszahl (1900–2100), `märz 2021`, `14. märz 2021`, nackter Monatsname (`juli`
//!   = Juli in jedem Jahr), relative Angaben (`heute`, `gestern`, `letzte woche`, `letzter monat`,
//!   `dieses jahr`, `letztes jahr`, `letzte 7 tage`)
//! - `sterne:3`/`rating:>=3`/`★★★`/`★3`/`3 sterne`, `favorit`/`fav`, `typ:foto|video`,
//!   `gps:ja|nein`, `gesichter:ja|nein`
//! - `inhalt:hund am strand` / `zeigt:…` (Rest der Eingabe oder in Anführungszeichen)
//!
//! Unbekannte `schlüssel:wert` werden als freier Text behandelt. `parse` darf nie panicken.

use std::cell::OnceCell;

use chrono::{Datelike, Days, Months, NaiveDate, NaiveDateTime};

use crate::scanner::MediaKind;

/// Ergebnis von [`parse`]. Alle Textfelder sind normalisiert (siehe [`normalize`]),
/// außer `semantic`, das den Originaltext (Whitespace zusammengefasst) enthält.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct SearchQuery {
    /// Freie Wörter/Phrasen (UND), kleingeschrieben, ohne Akzente.
    pub terms: Vec<String>,
    /// `-wort`: Medien, deren Text eines davon enthält, werden ausgeschlossen.
    pub excluded: Vec<String>,
    pub tags: Vec<String>,
    pub cameras: Vec<String>,
    pub places: Vec<String>,
    pub persons: Vec<String>,
    pub albums: Vec<String>,
    pub folders: Vec<String>,
    /// Inklusiv.
    pub date_from: Option<NaiveDate>,
    /// Inklusiv.
    pub date_to: Option<NaiveDate>,
    pub min_rating: Option<u8>,
    pub favorite: Option<bool>,
    pub kind: Option<MediaKind>,
    pub has_gps: Option<bool>,
    pub has_faces: Option<bool>,
    /// `inhalt:...` / `zeigt:...` → Inhaltssuche (CLIP), wird separat ausgewertet.
    pub semantic: Option<String>,
    /// Monatsname ohne Jahr (`juli`): dieser Monat in allen Jahren (1–12).
    pub month: Option<u32>,
}

/// Sicht auf ein Medium für [`matches`].
#[derive(Clone, Copy, Debug)]
pub struct Searchable<'a> {
    pub name: &'a str,
    pub folder: &'a str,
    pub camera: &'a str,
    pub caption: &'a str,
    pub place: &'a str,
    pub tags: &'a [String],
    pub albums: &'a [String],
    pub persons: &'a [String],
    pub taken: Option<NaiveDateTime>,
    pub kind: MediaKind,
    pub rating: u8,
    pub favorite: bool,
    pub has_gps: bool,
    pub face_count: usize,
}

impl SearchQuery {
    /// `true`, wenn die Anfrage nichts filtert.
    pub fn is_empty(&self) -> bool {
        self.terms.is_empty()
            && self.excluded.is_empty()
            && self.tags.is_empty()
            && self.cameras.is_empty()
            && self.places.is_empty()
            && self.persons.is_empty()
            && self.albums.is_empty()
            && self.folders.is_empty()
            && self.date_from.is_none()
            && self.date_to.is_none()
            && self.min_rating.is_none()
            && self.favorite.is_none()
            && self.kind.is_none()
            && self.has_gps.is_none()
            && self.has_faces.is_none()
            && self.semantic.is_none()
            && self.month.is_none()
    }

    /// Vorbereiteter Abgleicher für viele Medien (normalisiert die Suchbegriffe nur einmal).
    pub fn matcher(&self) -> Matcher {
        Matcher::new(self)
    }

    /// Kurze deutsche Beschreibungen der aktiven Filter (z. B. für „Chips“ im UI).
    pub fn describe(&self) -> Vec<String> {
        let mut out = Vec::new();
        out.extend(self.terms.iter().map(|t| format!("„{t}“")));
        out.extend(self.excluded.iter().map(|t| format!("ohne „{t}“")));
        out.extend(self.tags.iter().map(|t| format!("Tag: {t}")));
        out.extend(self.cameras.iter().map(|t| format!("Kamera: {t}")));
        out.extend(self.places.iter().map(|t| format!("Ort: {t}")));
        out.extend(self.persons.iter().map(|t| format!("Person: {t}")));
        out.extend(self.albums.iter().map(|t| format!("Album: {t}")));
        out.extend(self.folders.iter().map(|t| format!("Ordner: {t}")));
        let fmt = |d: NaiveDate| d.format("%d.%m.%Y").to_string();
        match (self.date_from, self.date_to) {
            (Some(a), Some(b)) if a == b => out.push(format!("Datum: {}", fmt(a))),
            (Some(a), Some(b)) => out.push(format!("Datum: {} – {}", fmt(a), fmt(b))),
            (Some(a), None) => out.push(format!("Datum: ab {}", fmt(a))),
            (None, Some(b)) => out.push(format!("Datum: bis {}", fmt(b))),
            (None, None) => {}
        }
        if let Some(m) = self.month {
            let name = usize::try_from(m)
                .ok()
                .and_then(|m| m.checked_sub(1))
                .and_then(|i| MONTH_NAMES_DE.get(i))
                .copied()
                .unwrap_or("?");
            out.push(format!("Monat: {name}"));
        }
        if let Some(n) = self.min_rating {
            out.push(if n == 1 {
                "ab 1 Stern".to_owned()
            } else {
                format!("ab {n} Sternen")
            });
        }
        if let Some(f) = self.favorite {
            out.push(
                if f {
                    "Nur Favoriten"
                } else {
                    "Keine Favoriten"
                }
                .to_owned(),
            );
        }
        if let Some(k) = self.kind {
            out.push(match k {
                MediaKind::Image => "Nur Fotos".to_owned(),
                MediaKind::Video => "Nur Videos".to_owned(),
            });
        }
        if let Some(g) = self.has_gps {
            out.push(if g { "Mit GPS" } else { "Ohne GPS" }.to_owned());
        }
        if let Some(f) = self.has_faces {
            out.push(
                if f {
                    "Mit Gesichtern"
                } else {
                    "Ohne Gesichter"
                }
                .to_owned(),
            );
        }
        if let Some(s) = &self.semantic {
            out.push(format!("Inhalt: {s}"));
        }
        out
    }
}

const MONTH_NAMES_DE: [&str; 12] = [
    "Januar",
    "Februar",
    "März",
    "April",
    "Mai",
    "Juni",
    "Juli",
    "August",
    "September",
    "Oktober",
    "November",
    "Dezember",
];

// ---------------------------------------------------------------------------
// Normalisierung
// ---------------------------------------------------------------------------

/// Kleinschreibung, Umlaute/Akzente gefaltet (ä→a, ß→ss, æ→ae, ł→l …), kombinierende
/// Zeichen entfernt (NFD-Dateinamen), Whitespace/Steuerzeichen zu einem Leerzeichen
/// zusammengefasst und getrimmt.
pub fn normalize(text: &str) -> String {
    let mut out = String::with_capacity(text.len());
    normalize_into(&mut out, text);
    out
}

fn normalize_into(out: &mut String, text: &str) {
    let base = out.len();
    let mut pending_space = false;
    for c in text.chars() {
        if c.is_whitespace() || c.is_control() {
            pending_space = out.len() > base;
            continue;
        }
        if c.is_ascii() {
            if pending_space {
                out.push(' ');
                pending_space = false;
            }
            out.push(c.to_ascii_lowercase());
            continue;
        }
        for lc in c.to_lowercase() {
            if is_combining(lc) {
                continue;
            }
            if pending_space {
                out.push(' ');
                pending_space = false;
            }
            match fold_char(lc) {
                Some(s) => out.push_str(s),
                None => out.push(lc),
            }
        }
    }
}

fn is_combining(c: char) -> bool {
    matches!(c as u32,
        0x0300..=0x036F | 0x1AB0..=0x1AFF | 0x1DC0..=0x1DFF | 0x20D0..=0x20FF | 0xFE20..=0xFE2F)
}

fn fold_char(c: char) -> Option<&'static str> {
    Some(match c {
        'à' | 'á' | 'â' | 'ã' | 'ä' | 'å' | 'ā' | 'ă' | 'ą' => "a",
        'æ' => "ae",
        'ç' | 'ć' | 'ĉ' | 'ċ' | 'č' => "c",
        'ď' | 'đ' | 'ð' => "d",
        'è' | 'é' | 'ê' | 'ë' | 'ē' | 'ĕ' | 'ė' | 'ę' | 'ě' => "e",
        'ĝ' | 'ğ' | 'ġ' | 'ģ' => "g",
        'ĥ' | 'ħ' => "h",
        'ì' | 'í' | 'î' | 'ï' | 'ĩ' | 'ī' | 'ĭ' | 'į' | 'ı' => "i",
        'ĳ' => "ij",
        'ĵ' => "j",
        'ķ' => "k",
        'ĺ' | 'ļ' | 'ľ' | 'ŀ' | 'ł' => "l",
        'ñ' | 'ń' | 'ņ' | 'ň' => "n",
        'ò' | 'ó' | 'ô' | 'õ' | 'ö' | 'ø' | 'ō' | 'ŏ' | 'ő' => "o",
        'œ' => "oe",
        'ŕ' | 'ŗ' | 'ř' => "r",
        'ś' | 'ŝ' | 'ş' | 'š' | 'ș' => "s",
        'ß' => "ss",
        'ţ' | 'ť' | 'ŧ' | 'ț' => "t",
        'ù' | 'ú' | 'û' | 'ü' | 'ũ' | 'ū' | 'ŭ' | 'ů' | 'ű' | 'ų' => "u",
        'ŵ' => "w",
        'ý' | 'ÿ' | 'ŷ' => "y",
        'ź' | 'ż' | 'ž' => "z",
        'þ' => "th",
        _ => return None,
    })
}

/// Faltet die deutschen Ersatzschreibungen ae/oe/ue → a/o/u, damit „Muenchen“ und
/// „München“ (→ „munchen“) zueinander passen. Wird beim Abgleich zusätzlich zur
/// normalen Form verwendet.
fn fold_digraphs(text: &str) -> String {
    if !(text.contains("ae") || text.contains("oe") || text.contains("ue")) {
        return text.to_owned();
    }
    let mut out = String::with_capacity(text.len());
    let mut chars = text.chars().peekable();
    while let Some(c) = chars.next() {
        out.push(c);
        if matches!(c, 'a' | 'o' | 'u') && chars.peek() == Some(&'e') {
            chars.next();
        }
    }
    out
}

// ---------------------------------------------------------------------------
// Lexer
// ---------------------------------------------------------------------------

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Sigil {
    Hash,
    At,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Key {
    Tag,
    Camera,
    Place,
    Person,
    Album,
    Folder,
    Text,
    Date,
    Month,
    Before,
    After,
    Since,
    Until,
    Rating,
    Favorite,
    Kind,
    Gps,
    Faces,
    Semantic,
}

fn key_kind(key: &str) -> Option<Key> {
    Some(match key {
        "tag" | "tags" | "schlagwort" | "schlagworte" | "stichwort" | "label" | "labels"
        | "keyword" | "keywords" => Key::Tag,
        "kamera" | "camera" | "cam" | "kam" | "gerat" | "geraet" | "modell" | "model" => {
            Key::Camera
        }
        "ort" | "orte" | "place" | "location" | "loc" | "stadt" | "city" | "land" | "country"
        | "region" => Key::Place,
        "person" | "personen" | "people" | "wer" | "who" => Key::Person,
        "album" | "alben" | "albums" => Key::Album,
        "ordner" | "folder" | "verzeichnis" | "dir" | "directory" | "pfad" | "path" => Key::Folder,
        "text" | "beschriftung" | "caption" | "titel" | "title" | "name" | "datei"
        | "dateiname" | "file" | "filename" | "beschreibung" | "description" => Key::Text,
        "datum" | "date" | "wann" | "when" | "zeit" | "time" | "jahr" | "year" | "aufgenommen"
        | "taken" => Key::Date,
        "monat" | "month" => Key::Month,
        "vor" | "before" | "bevor" => Key::Before,
        "nach" | "after" => Key::After,
        "seit" | "since" | "ab" | "von" | "from" => Key::Since,
        "bis" | "until" | "till" | "to" => Key::Until,
        "sterne" | "stern" | "stars" | "star" | "rating" | "bewertung" | "wertung" | "rate" => {
            Key::Rating
        }
        "favorit" | "favoriten" | "fav" | "favs" | "favorite" | "favorites" | "favourite"
        | "favourites" => Key::Favorite,
        "typ" | "type" | "art" | "kind" | "medium" | "medientyp" => Key::Kind,
        "gps" | "geo" | "koordinaten" | "coordinates" => Key::Gps,
        "gesichter" | "gesicht" | "faces" | "face" => Key::Faces,
        "inhalt" | "zeigt" | "content" | "shows" | "motiv" | "semantic" => Key::Semantic,
        _ => return None,
    })
}

#[derive(Clone, Debug)]
struct Token {
    neg: bool,
    sigil: Option<Sigil>,
    key: Option<Key>,
    /// Roher Wert (ohne Schlüssel/Sigil/Anführungszeichen).
    value: String,
    quoted: bool,
    /// Roher Text des Tokens ohne führendes `-` (für die Rückfalllösung „freier Text“).
    raw: String,
}

impl Token {
    fn plain(neg: bool, raw: String) -> Self {
        Self {
            neg,
            sigil: None,
            key: None,
            value: raw.clone(),
            quoted: false,
            raw,
        }
    }

    fn is_plain(&self) -> bool {
        self.sigil.is_none() && self.key.is_none() && !self.quoted
    }
}

fn is_open_quote(c: char) -> bool {
    matches!(c, '"' | '„' | '“' | '”' | '«' | '»')
}

fn is_close_quote(c: char) -> bool {
    matches!(c, '"' | '“' | '”' | '«' | '»')
}

fn collect(chars: &[char]) -> String {
    chars.iter().collect()
}

/// `start` zeigt auf ein öffnendes Anführungszeichen. Liefert (Inhalt, Index danach).
fn read_quoted(chars: &[char], start: usize) -> (String, usize) {
    let n = chars.len();
    let mut j = start + 1;
    while j < n && !is_close_quote(chars[j]) {
        j += 1;
    }
    let text = collect(chars.get(start + 1..j).unwrap_or(&[]));
    (text, (j + 1).min(n))
}

/// Liest einen Wert ab `start`: in Anführungszeichen oder bis zum nächsten Whitespace.
fn read_value(chars: &[char], start: usize) -> (String, bool, usize) {
    let n = chars.len();
    if start < n && is_open_quote(chars[start]) {
        let (text, next) = read_quoted(chars, start);
        return (text, true, next);
    }
    let mut j = start.min(n);
    while j < n && !chars[j].is_whitespace() {
        j += 1;
    }
    (collect(chars.get(start..j).unwrap_or(&[])), false, j)
}

fn lex(input: &str) -> Vec<Token> {
    let chars: Vec<char> = input.chars().collect();
    let n = chars.len();
    let mut tokens = Vec::new();
    let mut i = 0;
    while i < n {
        if chars[i].is_whitespace() {
            i += 1;
            continue;
        }
        let dash_start = i;
        while i < n && chars[i] == '-' {
            i += 1;
        }
        if i > dash_start && (i >= n || chars[i].is_whitespace()) {
            // Alleinstehender Strich („2019 - 2021“), kein Ausschluss.
            tokens.push(Token::plain(false, collect(&chars[dash_start..i])));
            continue;
        }
        let neg = i > dash_start;
        let body = i;
        let c = chars[i];

        if is_open_quote(c) {
            let (text, next) = read_quoted(&chars, i);
            tokens.push(Token {
                neg,
                sigil: None,
                key: None,
                value: text.clone(),
                quoted: true,
                raw: text,
            });
            i = next;
            continue;
        }

        if c == '#' || c == '@' {
            let sigil = if c == '#' { Sigil::Hash } else { Sigil::At };
            while i < n && chars[i] == c {
                i += 1;
            }
            let (value, quoted, next) = read_value(&chars, i);
            tokens.push(Token {
                neg,
                sigil: Some(sigil),
                key: None,
                value,
                quoted,
                raw: collect(&chars[body..next]),
            });
            i = next;
            continue;
        }

        let mut j = i;
        while j < n && !chars[j].is_whitespace() && chars[j] != ':' {
            j += 1;
        }
        if j < n && chars[j] == ':' && j > i && chars[i..j].iter().all(|c| c.is_alphabetic()) {
            let key_text = collect(&chars[i..j]);
            let mut k = j + 1;
            if let Some(key) = key_kind(&normalize(&key_text)) {
                // „ort: berlin“ – Wert nach Leerzeichen erlauben.
                while k < n && chars[k].is_whitespace() {
                    k += 1;
                }
                let (value, quoted, next) =
                    // Auch negiert den Rest verbrauchen (wird dann ignoriert), damit
                    // „-inhalt:hund am strand“ nicht „am“/„strand“ als Textfilter hinterlässt.
                    if key == Key::Semantic && k < n && !is_open_quote(chars[k]) {
                        (collect(&chars[k..]), false, n)
                    } else {
                        read_value(&chars, k)
                    };
                tokens.push(Token {
                    neg,
                    sigil: None,
                    key: Some(key),
                    value,
                    quoted,
                    raw: collect(&chars[body..next]),
                });
                i = next;
                continue;
            }
            // Unbekannter Schlüssel → freier Text (Anführungszeichen-Wert bleibt zusammen).
            let (value, quoted, next) = read_value(&chars, k);
            if quoted {
                let raw = format!("{key_text}:{value}");
                tokens.push(Token {
                    neg,
                    sigil: None,
                    key: None,
                    value: raw.clone(),
                    quoted: true,
                    raw,
                });
            } else {
                tokens.push(Token::plain(neg, collect(&chars[body..next])));
            }
            i = next;
            continue;
        }

        let mut j = i;
        while j < n && !chars[j].is_whitespace() {
            j += 1;
        }
        tokens.push(Token::plain(neg, collect(&chars[body..j])));
        i = j;
    }
    tokens
}

// ---------------------------------------------------------------------------
// Parser
// ---------------------------------------------------------------------------

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum DateFilter {
    Range(Option<NaiveDate>, Option<NaiveDate>),
    Month(u32),
}

/// Zerlegt eine Sucheingabe. `today` ist der Bezugspunkt für relative Datumsangaben.
pub fn parse(input: &str, today: NaiveDate) -> SearchQuery {
    let tokens = lex(input);
    let mut q = SearchQuery::default();
    let mut i = 0;
    while i < tokens.len() {
        let token = &tokens[i];
        if token.is_plain() && !token.neg {
            let words: Vec<String> = tokens[i..]
                .iter()
                .take_while(|t| t.is_plain() && !t.neg)
                .take(4)
                .map(|t| {
                    let w = normalize(&t.raw);
                    w.trim_matches(|c| matches!(c, ',' | ';' | '!' | '?' | '(' | ')'))
                        .to_owned()
                })
                .collect();
            i += parse_plain(&mut q, &words, today).max(1);
            continue;
        }
        if let Some((extended, used)) = extend_date_token(&tokens[i..], today) {
            apply_token(&mut q, &extended, today);
            i += 1 + used;
            continue;
        }
        apply_token(&mut q, token, today);
        i += 1;
    }
    for list in [
        &mut q.terms,
        &mut q.excluded,
        &mut q.tags,
        &mut q.cameras,
        &mut q.places,
        &mut q.persons,
        &mut q.albums,
        &mut q.folders,
    ] {
        dedup_keep_order(list);
    }
    q
}

/// `datum:letzte woche`, `datum:14. märz 2021`, `ab:märz 2020`: ein Datumsschlüssel ohne
/// Anführungszeichen übernimmt bis zu drei folgende freie Wörter, wenn erst der
/// zusammengesetzte Wert ein gültiges Datum ergibt (längste Übereinstimmung gewinnt).
/// Liefert das zusammengesetzte Token und die Zahl der zusätzlich verbrauchten Tokens.
fn extend_date_token(tokens: &[Token], today: NaiveDate) -> Option<(Token, usize)> {
    let (first, rest) = tokens.split_first()?;
    let key = first.key?;
    if first.quoted
        || !matches!(
            key,
            Key::Date | Key::Month | Key::Before | Key::After | Key::Since | Key::Until
        )
    {
        return None;
    }
    let extra = rest
        .iter()
        .take(3)
        .take_while(|t| t.is_plain() && !t.neg)
        .count();
    for used in (1..=extra).rev() {
        let mut value = first.value.clone();
        for t in &rest[..used] {
            value.push(' ');
            value.push_str(&t.raw);
        }
        let ok = match parse_date_value(&normalize(&value), today) {
            Some(DateFilter::Range(Some(_), Some(_))) => true,
            Some(_) => matches!(key, Key::Date | Key::Month),
            None => false,
        };
        if ok {
            let mut raw = first.raw.clone();
            for t in &rest[..used] {
                raw.push(' ');
                raw.push_str(&t.raw);
            }
            return Some((
                Token {
                    value,
                    raw,
                    ..first.clone()
                },
                used,
            ));
        }
    }
    None
}

fn dedup_keep_order(list: &mut Vec<String>) {
    let mut seen = std::collections::HashSet::new();
    list.retain(|s| seen.insert(s.clone()));
}

/// Satzzeichen, die freie Wörter umgeben können („Urlaub,“ „(Berlin)“).
fn trim_punct(word: &str) -> &str {
    word.trim_matches(|c: char| {
        matches!(
            c,
            ',' | ';'
                | ':'
                | '!'
                | '?'
                | '.'
                | '('
                | ')'
                | '['
                | ']'
                | '{'
                | '}'
                | '"'
                | '\''
                | '„'
                | '“'
                | '”'
                | '«'
                | '»'
        )
    })
}

fn push_text(list: &mut Vec<String>, text: &str) {
    let t = normalize(text);
    let t = trim_punct(&t).trim();
    if !t.is_empty() {
        list.push(t.to_owned());
    }
}

fn push_phrase(list: &mut Vec<String>, text: &str) {
    let t = normalize(text);
    if !t.is_empty() {
        list.push(t);
    }
}

fn is_favorite_word(w: &str) -> bool {
    matches!(
        w,
        "favorit"
            | "favoriten"
            | "fav"
            | "favs"
            | "favorite"
            | "favorites"
            | "favourite"
            | "favourites"
    )
}

fn set_rating(q: &mut SearchQuery, n: u8) {
    if n > 0 {
        q.min_rating = Some(q.min_rating.map_or(n, |e| e.max(n)));
    }
}

fn apply_range(q: &mut SearchQuery, from: Option<NaiveDate>, to: Option<NaiveDate>) {
    if let Some(f) = from {
        q.date_from = Some(q.date_from.map_or(f, |e| e.max(f)));
    }
    if let Some(t) = to {
        q.date_to = Some(q.date_to.map_or(t, |e| e.min(t)));
    }
}

fn apply_date(q: &mut SearchQuery, filter: DateFilter) {
    match filter {
        DateFilter::Range(from, to) => apply_range(q, from, to),
        DateFilter::Month(m) => q.month = Some(m),
    }
}

/// `ab 2020`, `seit märz 2021`, `bis 2021`, `vor 2020`, `nach 2020` ohne Doppelpunkt.
/// Nur wenn danach ein vollständiger Zeitraum folgt; liefert die verbrauchten Wörter.
fn preposition_date(q: &mut SearchQuery, words: &[String], today: NaiveDate) -> Option<usize> {
    let (w0, rest) = words.split_first()?;
    let key = match w0.as_str() {
        "ab" | "seit" | "since" | "from" => Key::Since,
        "bis" | "until" => Key::Until,
        "vor" | "before" => Key::Before,
        "nach" | "after" => Key::After,
        _ => return None,
    };
    let (n, filter) = parse_date_words(rest, today, false)?;
    let DateFilter::Range(Some(a), Some(b)) = filter else {
        return None;
    };
    match key {
        Key::Since => apply_range(q, Some(a), None),
        Key::Until => apply_range(q, None, Some(b)),
        Key::Before => apply_range(q, None, Some(a.pred_opt()?)),
        _ => apply_range(q, Some(b.succ_opt()?), None),
    }
    Some(n + 1)
}

/// Verarbeitet eine Folge unmarkierter Wörter (normalisiert) und liefert die Anzahl
/// verbrauchter Wörter (mindestens 1).
fn parse_plain(q: &mut SearchQuery, words: &[String], today: NaiveDate) -> usize {
    let Some(w0) = words.first().map(String::as_str) else {
        return 1;
    };
    if w0.is_empty() {
        return 1;
    }
    if let Some(n) = preposition_date(q, words, today) {
        return n;
    }
    if let Some((n, filter)) = parse_date_words(words, today, false) {
        apply_date(q, filter);
        return n;
    }
    if w0.chars().all(|c| c == '-' || c == '–') {
        return 1;
    }
    if is_favorite_word(w0) {
        q.favorite = Some(true);
        return 1;
    }
    if is_star_token(w0) {
        if let Some(n) = parse_rating(w0) {
            set_rating(q, n);
        }
        return 1;
    }
    if let Some((n, rating)) = rating_phrase(words) {
        set_rating(q, rating);
        return n;
    }
    push_text(&mut q.terms, w0);
    1
}

fn apply_token(q: &mut SearchQuery, t: &Token, today: NaiveDate) {
    if let Some(sigil) = t.sigil {
        let mut value = t.value.clone();
        if sigil == Sigil::At && !t.quoted {
            value = value.replace('_', " ");
        }
        let list = if t.neg {
            &mut q.excluded
        } else if sigil == Sigil::Hash {
            &mut q.tags
        } else {
            &mut q.persons
        };
        if t.quoted {
            push_phrase(list, &value);
        } else {
            push_text(list, &value);
        }
        return;
    }
    let Some(key) = t.key else {
        // Negiertes Wort oder Phrase.
        if t.quoted {
            push_phrase(if t.neg { &mut q.excluded } else { &mut q.terms }, &t.value);
        } else if t.neg {
            let w = normalize(&t.raw);
            if is_favorite_word(trim_punct(&w)) {
                q.favorite = Some(false);
            } else {
                push_text(&mut q.excluded, &t.raw);
            }
        } else {
            push_text(&mut q.terms, &t.raw);
        }
        return;
    };
    apply_keyed(q, key, t, today);
}

fn apply_keyed(q: &mut SearchQuery, key: Key, t: &Token, today: NaiveDate) {
    let v = normalize(&t.value);
    if v.is_empty() {
        return;
    }
    let neg = t.neg;
    let fallback = |q: &mut SearchQuery| {
        push_phrase(if neg { &mut q.excluded } else { &mut q.terms }, &t.raw);
    };
    let list_value = |q: &mut SearchQuery, list: fn(&mut SearchQuery) -> &mut Vec<String>| {
        let target = if neg { &mut q.excluded } else { list(q) };
        if t.quoted {
            push_phrase(target, &t.value);
        } else {
            push_text(target, &t.value);
        }
    };
    match key {
        Key::Tag => list_value(q, |q| &mut q.tags),
        Key::Camera => list_value(q, |q| &mut q.cameras),
        Key::Place => list_value(q, |q| &mut q.places),
        Key::Person => list_value(q, |q| &mut q.persons),
        Key::Album => list_value(q, |q| &mut q.albums),
        Key::Folder => list_value(q, |q| &mut q.folders),
        Key::Text => list_value(q, |q| &mut q.terms),
        Key::Semantic => {
            if neg {
                return;
            }
            let text = t.value.split_whitespace().collect::<Vec<_>>().join(" ");
            if text.is_empty() {
                return;
            }
            match &mut q.semantic {
                Some(existing) => {
                    existing.push(' ');
                    existing.push_str(&text);
                }
                None => q.semantic = Some(text),
            }
        }
        Key::Favorite => match parse_bool(&v) {
            Some(b) => q.favorite = Some(b != neg),
            None => fallback(q),
        },
        Key::Gps => match parse_bool(&v) {
            Some(b) => q.has_gps = Some(b != neg),
            None => fallback(q),
        },
        Key::Faces => {
            let b = parse_bool(&v).or_else(|| v.parse::<u64>().ok().map(|n| n > 0));
            match b {
                Some(b) => q.has_faces = Some(b != neg),
                None => fallback(q),
            }
        }
        Key::Kind => match parse_kind(&v) {
            Some(kind) => {
                q.kind = Some(match (kind, neg) {
                    (k, false) => k,
                    (MediaKind::Image, true) => MediaKind::Video,
                    (MediaKind::Video, true) => MediaKind::Image,
                })
            }
            // Unbekannter Typ (z. B. „jpg“) → als Text, findet so die Dateiendung.
            None => push_text(if neg { &mut q.excluded } else { &mut q.terms }, &v),
        },
        Key::Rating => {
            if neg {
                return;
            }
            match parse_rating(&v) {
                Some(n) => set_rating(q, n),
                None => fallback(q),
            }
        }
        Key::Date | Key::Month => {
            if neg {
                return;
            }
            if key == Key::Month {
                if let Some(m) = v.parse::<u32>().ok().filter(|m| (1..=12).contains(m)) {
                    q.month = Some(m);
                    return;
                }
            }
            match parse_date_value(&v, today) {
                Some(f) => apply_date(q, f),
                None => fallback(q),
            }
        }
        Key::Before | Key::After | Key::Since | Key::Until => {
            if neg {
                return;
            }
            let span = match parse_date_value(&v, today) {
                Some(DateFilter::Range(Some(a), Some(b))) => Some((a, b)),
                _ => None,
            };
            let Some((a, b)) = span else {
                fallback(q);
                return;
            };
            match key {
                Key::Before => apply_range(q, None, a.pred_opt()),
                Key::After => apply_range(q, b.succ_opt(), None),
                Key::Since => apply_range(q, Some(a), None),
                _ => apply_range(q, None, Some(b)),
            }
        }
    }
}

fn parse_bool(v: &str) -> Option<bool> {
    match v {
        "ja" | "j" | "yes" | "y" | "true" | "wahr" | "1" | "an" | "on" | "mit" | "vorhanden"
        | "with" | "x" => Some(true),
        "nein" | "n" | "no" | "false" | "falsch" | "0" | "aus" | "off" | "ohne" | "kein"
        | "keine" | "none" | "without" => Some(false),
        _ => None,
    }
}

fn parse_kind(v: &str) -> Option<MediaKind> {
    match v {
        "foto" | "fotos" | "photo" | "photos" | "bild" | "bilder" | "image" | "images" | "img"
        | "picture" | "pictures" | "pic" | "pics" => Some(MediaKind::Image),
        "video" | "videos" | "film" | "filme" | "movie" | "movies" | "clip" | "clips" | "vid"
        | "vids" => Some(MediaKind::Video),
        _ => None,
    }
}

// ---------------------------------------------------------------------------
// Bewertungen
// ---------------------------------------------------------------------------

fn is_star_char(c: char) -> bool {
    matches!(c, '★' | '⭐')
}

fn is_star_token(w: &str) -> bool {
    w.chars().any(is_star_char)
        && w.chars().all(|c| {
            is_star_char(c)
                || c.is_ascii_digit()
                || matches!(c, '☆' | '\u{fe0f}' | '+' | '>' | '=' | '≥')
        })
}

/// `3`, `>=3`, `≥3`, `>3` (→ 4), `=3`, `3+`, `3..5`, `★★★`, `★3`, `3★`. `<…` wird nicht
/// unterstützt (`None`). Liefert die Mindestbewertung.
fn parse_rating(value: &str) -> Option<u8> {
    let stars = value.chars().filter(|c| is_star_char(*c)).count();
    let rest: String = value
        .chars()
        .filter(|c| !is_star_char(*c) && !matches!(c, '☆' | '\u{fe0f}'))
        .collect();
    let rest = rest.trim();
    if rest.is_empty() {
        return (stars > 0).then(|| stars.min(255) as u8);
    }
    let rest = rest.trim_end_matches('+');
    let rest = rest.split("..").next().unwrap_or(rest);
    let (bump, num) = if let Some(r) = rest
        .strip_prefix(">=")
        .or_else(|| rest.strip_prefix('≥'))
        .or_else(|| rest.strip_prefix("=>"))
    {
        (0, r)
    } else if let Some(r) = rest.strip_prefix('>') {
        (1, r)
    } else if let Some(r) = rest.strip_prefix("==").or_else(|| rest.strip_prefix('=')) {
        (0, r)
    } else {
        (0, rest)
    };
    let num = num.trim();
    let num = num.split('-').next().unwrap_or(num);
    if !is_digits(num) {
        return None;
    }
    let n: u64 = num.parse().unwrap_or(u64::MAX);
    Some(n.saturating_add(bump).min(255) as u8)
}

/// `[ab|mindestens] 3 sterne`
fn rating_phrase(words: &[String]) -> Option<(usize, u8)> {
    let mut idx = 0;
    if matches!(
        words.first().map(String::as_str),
        Some("ab" | "mindestens" | "min" | "min." | "minimum" | ">=" | "≥")
    ) {
        idx = 1;
    }
    let num = words.get(idx)?.trim_end_matches('+');
    if !is_digits(num) {
        return None;
    }
    let unit = words.get(idx + 1)?.as_str();
    if !matches!(
        unit,
        "sterne" | "stern" | "sternen" | "stars" | "star" | "★"
    ) {
        return None;
    }
    let n: u64 = num.parse().unwrap_or(u64::MAX);
    Some((idx + 2, n.min(255) as u8))
}

// ---------------------------------------------------------------------------
// Datumsangaben
// ---------------------------------------------------------------------------

fn month_from_name(word: &str, allow_abbrev: bool) -> Option<u32> {
    let w = word.strip_suffix('.').unwrap_or(word);
    let full = match w {
        "januar" | "janner" | "jaenner" | "january" => Some(1),
        "februar" | "feber" | "february" => Some(2),
        "marz" | "maerz" | "march" => Some(3),
        "april" => Some(4),
        "mai" | "may" => Some(5),
        "juni" | "june" => Some(6),
        "juli" | "july" => Some(7),
        "august" => Some(8),
        "september" => Some(9),
        "oktober" | "october" => Some(10),
        "november" => Some(11),
        "dezember" | "december" => Some(12),
        _ => None,
    };
    if full.is_some() || !allow_abbrev {
        return full;
    }
    Some(match w {
        "jan" => 1,
        "feb" => 2,
        "mar" | "maer" | "mrz" => 3,
        "apr" => 4,
        "jun" => 6,
        "jul" => 7,
        "aug" => 8,
        "sep" | "sept" => 9,
        "okt" | "oct" => 10,
        "nov" => 11,
        "dez" | "dec" => 12,
        _ => return None,
    })
}

fn ymd(y: i32, m: u32, d: u32) -> Option<NaiveDate> {
    NaiveDate::from_ymd_opt(y, m, d)
}

fn month_span(y: i32, m: u32) -> Option<(NaiveDate, NaiveDate)> {
    let first = ymd(y, m, 1)?;
    let next = if m == 12 {
        ymd(y.checked_add(1)?, 1, 1)?
    } else {
        ymd(y, m + 1, 1)?
    };
    Some((first, next.pred_opt()?))
}

fn year_span(y: i32) -> Option<(NaiveDate, NaiveDate)> {
    Some((ymd(y, 1, 1)?, ymd(y, 12, 31)?))
}

fn day_span(y: i32, m: u32, d: u32) -> Option<(NaiveDate, NaiveDate)> {
    let date = ymd(y, m, d)?;
    Some((date, date))
}

fn is_digits(s: &str) -> bool {
    !s.is_empty() && s.bytes().all(|b| b.is_ascii_digit())
}

fn parse_year4(s: &str) -> Option<i32> {
    if s.len() == 4 && is_digits(s) {
        s.parse().ok()
    } else {
        None
    }
}

fn parse_day(s: &str) -> Option<u32> {
    let s = s.strip_suffix('.').unwrap_or(s);
    if s.len() > 2 || !is_digits(s) {
        return None;
    }
    s.parse().ok().filter(|d| (1..=31).contains(d))
}

#[derive(Clone, Copy)]
enum Unit {
    Day,
    Week,
    Month,
    Year,
}

fn unit_word(w: &str) -> Option<Unit> {
    Some(match w {
        "tag" | "tage" | "tagen" | "day" | "days" => Unit::Day,
        "woche" | "wochen" | "week" | "weeks" => Unit::Week,
        "monat" | "monate" | "monaten" | "month" | "months" => Unit::Month,
        "jahr" | "jahre" | "jahren" | "year" | "years" => Unit::Year,
        _ => return None,
    })
}

const LAST_WORDS: &[&str] = &[
    "letzte",
    "letzter",
    "letztes",
    "letzten",
    "letztem",
    "vorige",
    "voriger",
    "voriges",
    "vorigen",
    "vorigem",
    "vergangene",
    "vergangener",
    "vergangenes",
    "vergangenen",
    "vergangenem",
    "last",
    "past",
    "previous",
];

const THIS_WORDS: &[&str] = &[
    "diese",
    "dieser",
    "dieses",
    "diesen",
    "diesem",
    "this",
    "current",
    "aktuelle",
    "aktueller",
    "aktuelles",
    "aktuellen",
];

/// Kalenderzeitraum, `back` Perioden vor der aktuellen (0 = aktuelle). Wochen beginnen montags.
fn period(unit: Unit, today: NaiveDate, back: u32) -> Option<(NaiveDate, NaiveDate)> {
    match unit {
        Unit::Day => {
            let d = today.checked_sub_days(Days::new(u64::from(back)))?;
            Some((d, d))
        }
        Unit::Week => {
            let monday = today
                .checked_sub_days(Days::new(u64::from(today.weekday().num_days_from_monday())))?
                .checked_sub_days(Days::new(7 * u64::from(back)))?;
            Some((monday, monday.checked_add_days(Days::new(6))?))
        }
        Unit::Month => {
            let first = today.with_day(1)?;
            let target = first.checked_sub_months(Months::new(back))?;
            month_span(target.year(), target.month())
        }
        Unit::Year => year_span(today.year().checked_sub(i32::try_from(back).ok()?)?),
    }
}

/// Beginn der letzten `n` Einheiten bis einschließlich heute.
fn rolling(n: u32, unit: Unit, today: NaiveDate) -> Option<NaiveDate> {
    let n64 = u64::from(n);
    match unit {
        Unit::Day => today.checked_sub_days(Days::new(n64.checked_sub(1)?)),
        Unit::Week => today.checked_sub_days(Days::new((7 * n64).checked_sub(1)?)),
        Unit::Month => today.checked_sub_months(Months::new(n))?.succ_opt(),
        Unit::Year => today
            .checked_sub_months(Months::new(n.checked_mul(12)?))?
            .succ_opt(),
    }
}

fn relative(words: &[String], today: NaiveDate) -> Option<(usize, DateFilter)> {
    let w0 = words.first()?.as_str();
    let range = |(a, b): (NaiveDate, NaiveDate)| DateFilter::Range(Some(a), Some(b));
    if words.len() >= 3 && LAST_WORDS.contains(&w0) {
        if let (Ok(n), Some(unit)) = (words[1].parse::<u32>(), unit_word(&words[2])) {
            if (1..=100_000).contains(&n) {
                if let Some(from) = rolling(n, unit, today) {
                    return Some((3, DateFilter::Range(Some(from), Some(today))));
                }
            }
        }
    }
    if words.len() >= 2 {
        if let Some(unit) = unit_word(&words[1]) {
            let back = if LAST_WORDS.contains(&w0) {
                Some(1)
            } else if THIS_WORDS.contains(&w0) {
                Some(0)
            } else {
                None
            };
            if let Some(span) = back.and_then(|b| period(unit, today, b)) {
                return Some((2, range(span)));
            }
        }
    }
    let span = match w0 {
        "heute" | "today" => period(Unit::Day, today, 0),
        "gestern" | "yesterday" => period(Unit::Day, today, 1),
        "vorgestern" => period(Unit::Day, today, 2),
        "diesewoche" => period(Unit::Week, today, 0),
        "letztewoche" | "vorwoche" => period(Unit::Week, today, 1),
        "diesermonat" => period(Unit::Month, today, 0),
        "letztermonat" | "vormonat" => period(Unit::Month, today, 1),
        "diesesjahr" => period(Unit::Year, today, 0),
        "letztesjahr" | "vorjahr" => period(Unit::Year, today, 1),
        _ => None,
    }?;
    Some((1, range(span)))
}

/// Einzelner Zeitpunkt/-raum: Jahr, Jahr-Monat, Tag (ISO, deutsch, mit `/`), heute/gestern.
/// Ohne `keyed` werden nur Jahre 1900–2100 als nackte Jahreszahl akzeptiert.
fn parse_atom(s: &str, today: NaiveDate, keyed: bool) -> Option<(NaiveDate, NaiveDate)> {
    match s {
        "heute" | "today" => return period(Unit::Day, today, 0),
        "gestern" | "yesterday" => return period(Unit::Day, today, 1),
        "vorgestern" => return period(Unit::Day, today, 2),
        _ => {}
    }
    if s.is_empty()
        || !s
            .bytes()
            .all(|b| b.is_ascii_digit() || matches!(b, b'-' | b'/' | b'.'))
    {
        return None;
    }
    // Ab hier reines ASCII → Byte-Slicing ist sicher.
    let s = s.strip_suffix('.').unwrap_or(s);
    if let Some(y) = parse_year4(s) {
        if !keyed && !(1900..=2100).contains(&y) {
            return None;
        }
        return year_span(y);
    }
    if keyed && s.len() == 8 && is_digits(s) {
        let y = s[0..4].parse().ok()?;
        let m = s[4..6].parse().ok()?;
        let d = s[6..8].parse().ok()?;
        return day_span(y, m, d);
    }
    let sep = ['-', '/', '.'].into_iter().find(|c| s.contains(*c))?;
    let parts: Vec<&str> = s.split(sep).collect();
    if parts.iter().any(|p| !is_digits(p) || p.len() > 4) {
        return None;
    }
    let num = |p: &str| p.parse::<u32>().ok();
    match parts.as_slice() {
        [y, m] if y.len() == 4 && m.len() <= 2 => month_span(parse_year4(y)?, num(m)?),
        [y, m, d] if y.len() == 4 && m.len() <= 2 && d.len() <= 2 => {
            day_span(parse_year4(y)?, num(m)?, num(d)?)
        }
        [m, y] if y.len() == 4 && m.len() <= 2 => month_span(parse_year4(y)?, num(m)?),
        [a, b, y] if y.len() == 4 && a.len() <= 2 && b.len() <= 2 => {
            let (a, b) = (num(a)?, num(b)?);
            // Europäisch T.M.J; bei „/“ und eindeutigem US-Format M/T/J umdrehen.
            let (d, m) = if sep == '/' && a <= 12 && b > 12 {
                (b, a)
            } else {
                (a, b)
            };
            day_span(parse_year4(y)?, m, d)
        }
        _ => None,
    }
}

/// Bereich von Zeitraum `a` bis Zeitraum `b`; vertauschte Angaben werden umgedreht.
fn span_between(
    a: Option<(NaiveDate, NaiveDate)>,
    b: Option<(NaiveDate, NaiveDate)>,
) -> DateFilter {
    match (a, b) {
        (Some(a), Some(b)) if a.0 > b.1 => DateFilter::Range(Some(b.0), Some(a.1)),
        _ => DateFilter::Range(a.map(|a| a.0), b.map(|b| b.1)),
    }
}

/// Bereiche (`a..b`, `a..`, `..b`, `a–b`, `2019-2021`), Vergleiche (`>=a`, `<a` …) oder ein Atom.
/// Ohne `keyed` müssen alle Grenzen in den Jahren 1900–2100 liegen (sonst eher Dateiname/Nummer
/// wie „1234-5678“).
fn parse_range_expr(s: &str, today: NaiveDate, keyed: bool) -> Option<DateFilter> {
    let filter = parse_range_expr_inner(s, today, keyed)?;
    (keyed || within_bare_years(filter)).then_some(filter)
}

fn within_bare_years(filter: DateFilter) -> bool {
    let ok = |d: Option<NaiveDate>| d.is_none_or(|d| (1900..=2100).contains(&d.year()));
    match filter {
        DateFilter::Range(a, b) => ok(a) && ok(b),
        DateFilter::Month(_) => true,
    }
}

fn parse_range_expr_inner(s: &str, today: NaiveDate, keyed: bool) -> Option<DateFilter> {
    #[derive(Clone, Copy)]
    enum Cmp {
        Ge,
        Gt,
        Le,
        Lt,
    }
    for (prefix, cmp) in [
        (">=", Cmp::Ge),
        ("≥", Cmp::Ge),
        ("=>", Cmp::Ge),
        ("<=", Cmp::Le),
        ("≤", Cmp::Le),
        ("=<", Cmp::Le),
        (">", Cmp::Gt),
        ("<", Cmp::Lt),
    ] {
        if let Some(rest) = s.strip_prefix(prefix) {
            let (a, b) = parse_atom(rest.trim(), today, true)?;
            return Some(match cmp {
                Cmp::Ge => DateFilter::Range(Some(a), None),
                Cmp::Gt => DateFilter::Range(Some(b.succ_opt()?), None),
                Cmp::Le => DateFilter::Range(None, Some(b)),
                Cmp::Lt => DateFilter::Range(None, Some(a.pred_opt()?)),
            });
        }
    }
    if let Some((a, b)) = s.split_once("..") {
        let b = b.trim_start_matches('.');
        if a.is_empty() && b.is_empty() {
            return None;
        }
        let from = if a.is_empty() {
            None
        } else {
            Some(parse_atom(a, today, true)?)
        };
        let to = if b.is_empty() {
            None
        } else {
            Some(parse_atom(b, today, true)?)
        };
        return Some(span_between(from, to));
    }
    if let Some((a, b)) = s.split_once('–') {
        let a = parse_atom(a, today, true)?;
        let b = parse_atom(b, today, true)?;
        return Some(span_between(Some(a), Some(b)));
    }
    if s.len() == 9 && s.is_ascii() && s.as_bytes()[4] == b'-' {
        if let (Some(a), Some(b)) = (parse_year4(&s[..4]), parse_year4(&s[5..])) {
            return Some(span_between(Some(year_span(a)?), Some(year_span(b)?)));
        }
    }
    let (a, b) = parse_atom(s, today, keyed)?;
    Some(DateFilter::Range(Some(a), Some(b)))
}

/// Versucht, am Anfang von `words` (normalisiert) eine Datumsangabe zu erkennen.
/// Liefert (verbrauchte Wörter, Filter). Längste Übereinstimmung gewinnt.
fn parse_date_words(
    words: &[String],
    today: NaiveDate,
    keyed: bool,
) -> Option<(usize, DateFilter)> {
    let w0 = words.first()?.as_str();
    if let Some(found) = relative(words, today) {
        return Some(found);
    }
    // „14. märz 2021“
    if words.len() >= 3 {
        if let (Some(d), Some(m), Some(y)) = (
            parse_day(w0),
            month_from_name(&words[1], true),
            parse_year4(&words[2]),
        ) {
            if let Some((a, b)) = day_span(y, m, d) {
                return Some((3, DateFilter::Range(Some(a), Some(b))));
            }
        }
    }
    // „märz 2021“, „mär 2021“, „Maerz 2021“
    if words.len() >= 2 {
        if let (Some(m), Some(y)) = (month_from_name(w0, true), parse_year4(&words[1])) {
            if let Some((a, b)) = month_span(y, m) {
                return Some((2, DateFilter::Range(Some(a), Some(b))));
            }
        }
    }
    // „2019 bis 2021“, „2019 - 2021“
    if words.len() >= 3 && matches!(words[1].as_str(), "bis" | "to" | "until" | "-" | "–" | "..")
    {
        if let (Some(a), Some(b)) = (
            parse_atom(w0, today, keyed),
            parse_atom(&words[2], today, true),
        ) {
            let filter = span_between(Some(a), Some(b));
            if keyed || within_bare_years(filter) {
                return Some((3, filter));
            }
        }
    }
    if let Some(filter) = parse_range_expr(w0, today, keyed) {
        return Some((1, filter));
    }
    month_from_name(w0, keyed).map(|m| (1, DateFilter::Month(m)))
}

/// Wert hinter `datum:` usw. – muss vollständig als Datum lesbar sein.
fn parse_date_value(v: &str, today: NaiveDate) -> Option<DateFilter> {
    let alphabetic_start = v.chars().next().is_some_and(char::is_alphabetic);
    let words: Vec<String> = v
        .split(|c: char| c.is_whitespace() || (alphabetic_start && (c == '_' || c == '-')))
        .filter(|w| !w.is_empty())
        .map(str::to_owned)
        .collect();
    let (n, filter) = parse_date_words(&words, today, true)?;
    (n == words.len()).then_some(filter)
}

// ---------------------------------------------------------------------------
// Abgleich
// ---------------------------------------------------------------------------

#[derive(Clone, Debug)]
struct Needle {
    plain: String,
    folded: String,
}

impl Needle {
    fn new(text: &str, folder: bool) -> Option<Self> {
        let mut plain = normalize(text);
        if folder {
            plain = plain.replace('\\', "/");
        }
        if plain.is_empty() {
            return None;
        }
        let folded = fold_digraphs(&plain);
        Some(Self { plain, folded })
    }

    fn list(values: &[String], folder: bool) -> Vec<Self> {
        values.iter().filter_map(|v| Self::new(v, folder)).collect()
    }
}

/// Vorbereiteter Abgleicher – für viele Medien schneller als wiederholtes [`matches`].
#[derive(Clone, Debug)]
pub struct Matcher {
    terms: Vec<Needle>,
    excluded: Vec<Needle>,
    tags: Vec<Needle>,
    cameras: Vec<Needle>,
    places: Vec<Needle>,
    persons: Vec<Needle>,
    albums: Vec<Needle>,
    folders: Vec<Needle>,
    date_from: Option<NaiveDate>,
    date_to: Option<NaiveDate>,
    month: Option<u32>,
    min_rating: Option<u8>,
    favorite: Option<bool>,
    kind: Option<MediaKind>,
    has_gps: Option<bool>,
    has_faces: Option<bool>,
}

/// Findet `needle` am Wortanfang in `hay` (Präfix eines Wortes, auch mehrere Wörter).
fn word_prefix(hay: &str, needle: &str) -> bool {
    if needle.is_empty() {
        return true;
    }
    let needle_starts_alnum = needle.chars().next().is_some_and(char::is_alphanumeric);
    hay.match_indices(needle).any(|(idx, _)| {
        !needle_starts_alnum
            || hay
                .get(..idx)
                .and_then(|p| p.chars().next_back())
                .is_none_or(|c| !c.is_alphanumeric())
    })
}

fn field_matches(value_norm: &str, needle: &Needle) -> bool {
    word_prefix(value_norm, &needle.plain)
        || word_prefix(&fold_digraphs(value_norm), &needle.folded)
}

fn all_needles_in<'v>(
    needles: &[Needle],
    values: impl Iterator<Item = &'v str>,
    folder: bool,
) -> bool {
    if needles.is_empty() {
        return true;
    }
    let normalized: Vec<String> = values
        .map(|v| {
            let n = normalize(v);
            if folder {
                n.replace('\\', "/")
            } else {
                n
            }
        })
        .collect();
    needles
        .iter()
        .all(|needle| normalized.iter().any(|v| field_matches(v, needle)))
}

fn haystack(item: &Searchable) -> String {
    let mut hay = String::with_capacity(
        item.name.len() + item.folder.len() + item.camera.len() + item.caption.len() + 64,
    );
    let fixed = [
        item.name,
        item.folder,
        item.camera,
        item.caption,
        item.place,
    ];
    let lists = item
        .tags
        .iter()
        .chain(item.albums)
        .chain(item.persons)
        .map(String::as_str);
    for field in fixed.into_iter().chain(lists) {
        // Trenner, damit Phrasen nicht über Feldgrenzen hinweg passen.
        hay.push('\u{1}');
        normalize_into(&mut hay, field);
    }
    // Windows- und Unix-Pfadtrenner gleich behandeln (Needles ebenso, siehe `Matcher::new`).
    if hay.contains('\\') {
        hay = hay.replace('\\', "/");
    }
    hay
}

impl Matcher {
    pub fn new(q: &SearchQuery) -> Self {
        Self {
            // Freitext wird (wie der Heuhaufen) mit „/“ statt „\“ verglichen.
            terms: Needle::list(&q.terms, true),
            excluded: Needle::list(&q.excluded, true),
            tags: Needle::list(&q.tags, false),
            cameras: Needle::list(&q.cameras, false),
            places: Needle::list(&q.places, false),
            persons: Needle::list(&q.persons, false),
            albums: Needle::list(&q.albums, false),
            folders: Needle::list(&q.folders, true),
            date_from: q.date_from,
            date_to: q.date_to,
            month: q.month,
            min_rating: q.min_rating,
            favorite: q.favorite,
            kind: q.kind,
            has_gps: q.has_gps,
            has_faces: q.has_faces,
        }
    }

    /// Prüft alle Filter außer `semantic`.
    pub fn matches(&self, item: &Searchable) -> bool {
        if self.kind.is_some_and(|k| k != item.kind)
            || self.favorite.is_some_and(|f| f != item.favorite)
            || self.min_rating.is_some_and(|r| item.rating < r)
            || self.has_gps.is_some_and(|g| g != item.has_gps)
            || self
                .has_faces
                .is_some_and(|f| f != (item.face_count > 0 || !item.persons.is_empty()))
        {
            return false;
        }
        if self.date_from.is_some() || self.date_to.is_some() || self.month.is_some() {
            let Some(taken) = item.taken else {
                return false;
            };
            let date = taken.date();
            if self.date_from.is_some_and(|f| date < f)
                || self.date_to.is_some_and(|t| date > t)
                || self.month.is_some_and(|m| date.month() != m)
            {
                return false;
            }
        }
        if !all_needles_in(&self.cameras, std::iter::once(item.camera), false)
            || !all_needles_in(&self.places, std::iter::once(item.place), false)
            || !all_needles_in(&self.folders, std::iter::once(item.folder), true)
            || !all_needles_in(&self.tags, item.tags.iter().map(String::as_str), false)
            || !all_needles_in(&self.albums, item.albums.iter().map(String::as_str), false)
            || !all_needles_in(
                &self.persons,
                item.persons.iter().map(String::as_str),
                false,
            )
        {
            return false;
        }
        if !self.terms.is_empty() || !self.excluded.is_empty() {
            let hay = haystack(item);
            let folded = OnceCell::new();
            let contains = |n: &Needle| {
                hay.contains(&n.plain)
                    || folded
                        .get_or_init(|| fold_digraphs(&hay))
                        .contains(&n.folded)
            };
            if !self.terms.iter().all(contains) || self.excluded.iter().any(contains) {
                return false;
            }
        }
        true
    }
}

/// Prüft, ob `item` zur Anfrage passt (ohne `semantic`). Für viele Medien besser
/// einmal [`SearchQuery::matcher`] erzeugen.
pub fn matches(query: &SearchQuery, item: &Searchable) -> bool {
    Matcher::new(query).matches(item)
}

#[cfg(test)]
mod tests {
    use super::*;
    use chrono::NaiveTime;

    type Span = (Option<NaiveDate>, Option<NaiveDate>);
    type Field = fn(&SearchQuery) -> &Vec<String>;

    /// Freitag, 15. März 2024 (Schaltjahr).
    fn today() -> NaiveDate {
        d(2024, 3, 15)
    }

    fn d(y: i32, m: u32, day: u32) -> NaiveDate {
        NaiveDate::from_ymd_opt(y, m, day).unwrap()
    }

    fn p(input: &str) -> SearchQuery {
        parse(input, today())
    }

    fn range(q: &SearchQuery) -> Span {
        (q.date_from, q.date_to)
    }

    fn span(a: NaiveDate, b: NaiveDate) -> Span {
        (Some(a), Some(b))
    }

    fn s(v: &[&str]) -> Vec<String> {
        v.iter().map(|x| x.to_string()).collect()
    }

    #[derive(Clone)]
    struct Item {
        name: String,
        folder: String,
        camera: String,
        caption: String,
        place: String,
        tags: Vec<String>,
        albums: Vec<String>,
        persons: Vec<String>,
        taken: Option<NaiveDateTime>,
        kind: MediaKind,
        rating: u8,
        favorite: bool,
        has_gps: bool,
        face_count: usize,
    }

    impl Item {
        fn new() -> Self {
            Self {
                name: "IMG_1234.JPG".into(),
                folder: "/home/nutzer/Bilder/Urlaub Italien 2021".into(),
                camera: "Canon EOS 5D Mark IV".into(),
                caption: "Sonnenuntergang am Strand".into(),
                place: "München, Deutschland".into(),
                tags: s(&["Urlaub", "Meer"]),
                albums: s(&["Sommer 2021"]),
                persons: s(&["Anna Müller"]),
                taken: Some(d(2021, 7, 14).and_time(NaiveTime::from_hms_opt(18, 30, 0).unwrap())),
                kind: MediaKind::Image,
                rating: 3,
                favorite: false,
                has_gps: true,
                face_count: 1,
            }
        }

        fn view(&self) -> Searchable<'_> {
            Searchable {
                name: &self.name,
                folder: &self.folder,
                camera: &self.camera,
                caption: &self.caption,
                place: &self.place,
                tags: &self.tags,
                albums: &self.albums,
                persons: &self.persons,
                taken: self.taken,
                kind: self.kind,
                rating: self.rating,
                favorite: self.favorite,
                has_gps: self.has_gps,
                face_count: self.face_count,
            }
        }
    }

    fn hit(input: &str, item: &Item) -> bool {
        matches(&p(input), &item.view())
    }

    // ---------------------------------------------------------------- normalize

    #[test]
    fn normalize_folds_umlauts_accents_and_case() {
        assert_eq!(normalize("München"), "munchen");
        assert_eq!(normalize("MÜNCHEN"), "munchen");
        assert_eq!(normalize("Straße"), "strasse");
        assert_eq!(normalize("GROẞ"), "gross");
        assert_eq!(normalize("Ærø Ål"), "aero al");
        assert_eq!(normalize("Café Crème"), "cafe creme");
        assert_eq!(normalize("Łódź Kraków"), "lodz krakow");
        assert_eq!(normalize("Œuvre"), "oeuvre");
        assert_eq!(normalize("İstanbul"), "istanbul");
        assert_eq!(normalize("Þórr"), "thorr");
        // NFD (z. B. macOS-Dateinamen)
        assert_eq!(normalize("Mu\u{308}nchen"), "munchen");
    }

    #[test]
    fn normalize_collapses_whitespace_and_controls() {
        assert_eq!(normalize("  Hallo \t\n  Welt  "), "hallo welt");
        assert_eq!(normalize("a\u{1}b"), "a b");
        assert_eq!(normalize(""), "");
        assert_eq!(normalize("   "), "");
        assert_eq!(normalize("日本 東京"), "日本 東京");
    }

    #[test]
    fn normalize_is_idempotent() {
        for text in [
            "München Straße",
            "ÆØÅ  x",
            "Mu\u{308}nchen",
            "★★★ ☆",
            "C:\\Bilder",
        ] {
            let once = normalize(text);
            assert_eq!(normalize(&once), once);
        }
    }

    #[test]
    fn fold_digraphs_works() {
        assert_eq!(fold_digraphs("muenchen"), "munchen");
        assert_eq!(fold_digraphs("goethe"), "gothe");
        assert_eq!(fold_digraphs("maerz"), "marz");
        assert_eq!(fold_digraphs("neue"), "neu");
        assert_eq!(fold_digraphs("berlin"), "berlin");
    }

    // ---------------------------------------------------------------- basics

    #[test]
    fn empty_input_is_empty_query() {
        for input in [
            "", "   ", "\t\n", "-", " - -- ", "\"\"", "tag:", "#", "@", "inhalt:",
        ] {
            let q = p(input);
            assert!(q.is_empty(), "{input:?} → {q:?}");
        }
    }

    #[test]
    fn free_words_are_normalized_and_anded() {
        let q = p("Strand  MÜNCHEN Urlaub,");
        assert_eq!(q.terms, s(&["strand", "munchen", "urlaub"]));
        let item = Item::new();
        assert!(hit("strand munchen", &item));
        assert!(!hit("strand paris", &item));
    }

    #[test]
    fn free_words_are_deduplicated() {
        assert_eq!(p("hund Hund HUND").terms, s(&["hund"]));
    }

    #[test]
    fn free_words_trim_punctuation() {
        assert_eq!(
            p("(Berlin) Urlaub! Strand.").terms,
            s(&["berlin", "urlaub", "strand"])
        );
        assert_eq!(p("Notiz: Italien").terms, s(&["notiz", "italien"]));
    }

    // ---------------------------------------------------------------- phrases

    #[test]
    fn quoted_phrases() {
        let q = p("\"Sommer  Urlaub\" berlin");
        assert_eq!(q.terms, s(&["sommer urlaub", "berlin"]));
        assert_eq!(p("„Am Strand“").terms, s(&["am strand"]));
        assert_eq!(p("“am strand”").terms, s(&["am strand"]));
        assert_eq!(p("«am strand»").terms, s(&["am strand"]));
        // nicht geschlossen → bis zum Ende
        assert_eq!(p("\"am strand").terms, s(&["am strand"]));
        // direkt angehängtes Wort
        assert_eq!(p("\"am strand\"x").terms, s(&["am strand", "x"]));
    }

    #[test]
    fn quoted_phrases_are_literal() {
        let q = p("\"2021\" \"favorit\" \"märz 2021\" \"tag:x\"");
        assert_eq!(q.terms, s(&["2021", "favorit", "marz 2021", "tag:x"]));
        assert!(q.date_from.is_none() && q.favorite.is_none() && q.tags.is_empty());
    }

    #[test]
    fn phrase_matching_within_field_only() {
        let item = Item::new();
        assert!(hit("\"untergang am strand\"", &item));
        assert!(hit("\"anna müller\"", &item));
        assert!(!hit("\"strand am\"", &item));
        // keine Treffer über Feldgrenzen hinweg (caption → place)
        assert!(!hit("\"strand munchen\"", &item));
    }

    // ---------------------------------------------------------------- exclusions

    #[test]
    fn exclusions() {
        let q = p("strand -regen -\"schlechtes wetter\" -#Arbeit -@Bob -tag:Büro -ort:Paris");
        assert_eq!(q.terms, s(&["strand"]));
        assert_eq!(
            q.excluded,
            s(&[
                "regen",
                "schlechtes wetter",
                "arbeit",
                "bob",
                "buro",
                "paris"
            ])
        );
        assert!(q.tags.is_empty() && q.persons.is_empty() && q.places.is_empty());
    }

    #[test]
    fn exclusion_matching() {
        let item = Item::new();
        assert!(hit("strand -regen", &item));
        assert!(!hit("strand -meer", &item)); // Tag „Meer“
        assert!(!hit("-muenchen", &item)); // Umlaut-Ersatz auch beim Ausschluss
        assert!(!hit("-\"am strand\"", &item));
        assert!(hit("-\"strand am\"", &item));
    }

    #[test]
    fn negated_special_filters() {
        assert_eq!(p("-fav").favorite, Some(false));
        assert_eq!(p("-favorit").favorite, Some(false));
        assert_eq!(p("-favorit:ja").favorite, Some(false));
        assert_eq!(p("favorit:nein").favorite, Some(false));
        assert_eq!(p("-typ:video").kind, Some(MediaKind::Image));
        assert_eq!(p("-typ:foto").kind, Some(MediaKind::Video));
        assert_eq!(p("-gps:ja").has_gps, Some(false));
        assert_eq!(p("-gps:nein").has_gps, Some(true));
        assert_eq!(p("-gesichter:ja").has_faces, Some(false));
        // nicht negierbar → ignoriert
        assert!(p("-sterne:3").is_empty());
        assert!(p("-datum:2021").is_empty());
        assert!(p("-inhalt:hund").is_empty());
        assert!(p("-inhalt:hund am strand").is_empty());
        assert_eq!(p("-inhalt:\"hund\" strand").terms, s(&["strand"]));
    }

    #[test]
    fn lone_and_double_dashes() {
        assert_eq!(p("a - b").terms, s(&["a", "b"]));
        assert_eq!(p("--foo").excluded, s(&["foo"]));
        assert_eq!(p("foo-bar").terms, s(&["foo-bar"]));
    }

    // ---------------------------------------------------------------- key:value

    #[test]
    fn every_list_key_and_alias() {
        let cases: &[(&str, Field)] = &[
            ("tag", |q| &q.tags),
            ("tags", |q| &q.tags),
            ("schlagwort", |q| &q.tags),
            ("keyword", |q| &q.tags),
            ("kamera", |q| &q.cameras),
            ("camera", |q| &q.cameras),
            ("cam", |q| &q.cameras),
            ("ort", |q| &q.places),
            ("place", |q| &q.places),
            ("location", |q| &q.places),
            ("stadt", |q| &q.places),
            ("land", |q| &q.places),
            ("person", |q| &q.persons),
            ("personen", |q| &q.persons),
            ("people", |q| &q.persons),
            ("wer", |q| &q.persons),
            ("album", |q| &q.albums),
            ("alben", |q| &q.albums),
            ("ordner", |q| &q.folders),
            ("folder", |q| &q.folders),
            ("verzeichnis", |q| &q.folders),
            ("pfad", |q| &q.folders),
            ("text", |q| &q.terms),
            ("name", |q| &q.terms),
            ("datei", |q| &q.terms),
            ("beschriftung", |q| &q.terms),
            ("caption", |q| &q.terms),
        ];
        for (key, field) in cases {
            for input in [
                format!("{key}:Wert"),
                format!("{}:WERT", key.to_uppercase()),
                format!("{key}: wert"),
            ] {
                let q = p(&input);
                assert_eq!(field(&q), &s(&["wert"]), "{input}");
            }
            let q = p(&format!("{key}:\"Zwei Wörter\" rest"));
            assert_eq!(
                field(&q).first().map(String::as_str),
                Some("zwei worter"),
                "{key}"
            );
            assert!(q.terms.contains(&"rest".to_owned()), "{key}");
        }
    }

    #[test]
    fn keyed_values_with_umlauts_in_key() {
        assert_eq!(p("Gerät:Nikon").cameras, s(&["nikon"]));
        assert_eq!(p("ORT:München").places, s(&["munchen"]));
    }

    #[test]
    fn keyed_empty_values_are_ignored() {
        assert!(p("tag:").is_empty());
        assert!(p("tag:\"\"").is_empty());
        assert!(p("ort:   ").is_empty());
    }

    #[test]
    fn folder_with_windows_path() {
        let q = p("ordner:C:\\Bilder\\Urlaub");
        assert_eq!(q.folders, s(&["c:\\bilder\\urlaub"]));
        let mut item = Item::new();
        item.folder = "C:\\Bilder\\Urlaub 2021".into();
        assert!(matches(&q, &item.view()));
        assert!(hit("ordner:bilder/urlaub", &item));
        assert!(hit("ordner:\"urlaub 2021\"", &item));
        assert!(!hit("ordner:laub", &item));
        // REVIEW: freier Text vergleicht Pfadtrenner ebenfalls unabhängig von / und \
        assert!(hit("bilder/urlaub", &item));
        assert!(hit("\"bilder\\urlaub 2021\"", &item));
        assert!(!hit("-bilder/urlaub", &item));
        item.folder = "/home/nutzer/Bilder/Urlaub".into();
        assert!(hit("bilder\\urlaub", &item));
        assert!(hit("bilder/urlaub", &item));
    }

    #[test]
    fn unknown_keys_fall_back_to_free_text() {
        assert_eq!(p("foo:bar").terms, s(&["foo:bar"]));
        assert_eq!(p("Foo:\"Bar Baz\"").terms, s(&["foo:bar baz"]));
        assert_eq!(p("12:30").terms, s(&["12:30"]));
        assert_eq!(p("c:\\bilder").terms, s(&["c:\\bilder"]));
        assert_eq!(p("-foo:bar").excluded, s(&["foo:bar"]));
        let mut item = Item::new();
        item.caption = "Notiz foo:bar".into();
        assert!(hit("foo:bar", &item));
    }

    #[test]
    fn invalid_values_for_known_keys_fall_back_to_free_text() {
        assert_eq!(p("gps:vielleicht").terms, s(&["gps:vielleicht"]));
        assert_eq!(p("datum:irgendwann").terms, s(&["datum:irgendwann"]));
        assert_eq!(p("sterne:viele").terms, s(&["sterne:viele"]));
        assert!(p("gps:vielleicht").has_gps.is_none());
    }

    // ---------------------------------------------------------------- # and @

    #[test]
    fn hash_and_at_shorthands() {
        let q = p("#Urlaub #\"Sommer am See\" @Anna @anna_müller @\"Max Mustermann\" ##doppelt");
        assert_eq!(q.tags, s(&["urlaub", "sommer am see", "doppelt"]));
        assert_eq!(q.persons, s(&["anna", "anna muller", "max mustermann"]));
        assert!(q.terms.is_empty());
        // @ und # mitten im Wort sind normaler Text
        assert_eq!(p("a@b.de C#").terms, s(&["a@b.de", "c#"]));
    }

    #[test]
    fn tag_and_person_matching_is_word_prefix() {
        let mut item = Item::new();
        item.tags = s(&["Lastauto", "Altes Auto"]);
        assert!(hit("#auto", &item));
        item.tags = s(&["Lastauto"]);
        assert!(!hit("#auto", &item));
        assert!(hit("#last", &item));
        let item = Item::new();
        assert!(hit("@anna", &item));
        assert!(hit("@müller", &item));
        assert!(hit("@mueller", &item));
        assert!(hit("@anna_müller", &item));
        assert!(!hit("@nna", &item));
        assert!(!hit("@bob", &item));
        assert!(hit("#urlaub #meer", &item));
        assert!(!hit("#urlaub #berge", &item));
        assert!(hit("album:sommer", &item));
        assert!(hit("album:2021", &item));
        assert!(!hit("album:winter", &item));
        assert!(hit("kamera:canon", &item));
        assert!(hit("kamera:\"eos 5d\"", &item));
        assert!(!hit("kamera:nikon", &item));
    }

    // ---------------------------------------------------------------- ratings

    #[test]
    fn ratings() {
        let cases = [
            ("sterne:3", Some(3)),
            ("stern:1", Some(1)),
            ("rating:>=4", Some(4)),
            ("rating:≥4", Some(4)),
            ("rating:>3", Some(4)),
            ("rating:=2", Some(2)),
            ("rating:3+", Some(3)),
            ("rating:3..5", Some(3)),
            ("bewertung:★★", Some(2)),
            ("stars:5", Some(5)),
            ("★★★", Some(3)),
            ("★★★☆☆", Some(3)),
            ("★3", Some(3)),
            ("3★", Some(3)),
            ("⭐⭐", Some(2)),
            ("⭐\u{fe0f}⭐\u{fe0f}⭐\u{fe0f}⭐\u{fe0f}", Some(4)),
            ("3 sterne", Some(3)),
            ("ab 4 sternen", Some(4)),
            ("mindestens 2 stars", Some(2)),
            ("sterne:0", None),
            ("sterne:3 sterne:5", Some(5)),
            ("★★ sterne:4", Some(4)),
        ];
        for (input, expected) in cases {
            assert_eq!(p(input).min_rating, expected, "{input}");
        }
        assert!(p("3 sterne").terms.is_empty());
        // nicht unterstützt → freier Text, keine Bewertung
        let q = p("rating:<3");
        assert_eq!(q.min_rating, None);
        assert_eq!(q.terms, s(&["rating:<3"]));
        // riesige Zahlen panicken nicht
        assert_eq!(p("sterne:99999999999999999999999").min_rating, Some(255));
        // „sterne“ allein ist ein freies Wort
        assert_eq!(p("sterne").terms, s(&["sterne"]));
    }

    #[test]
    fn rating_matching() {
        let item = Item::new(); // 3 Sterne
        assert!(hit("sterne:3", &item));
        assert!(hit("★★", &item));
        assert!(!hit("rating:>3", &item));
        assert!(!hit("★★★★", &item));
    }

    // ---------------------------------------------------------------- flags

    #[test]
    fn favorites() {
        for input in [
            "favorit",
            "Fav",
            "favoriten",
            "favorite",
            "favorites",
            "favorit:ja",
            "fav:yes",
        ] {
            assert_eq!(p(input).favorite, Some(true), "{input}");
            assert!(p(input).terms.is_empty(), "{input}");
        }
        let mut item = Item::new();
        assert!(!hit("fav", &item));
        assert!(hit("-fav", &item));
        item.favorite = true;
        assert!(hit("favorit", &item));
        assert!(!hit("favorit:nein", &item));
    }

    #[test]
    fn kinds() {
        for v in [
            "foto", "Fotos", "bild", "bilder", "photo", "image", "img", "pic",
        ] {
            assert_eq!(p(&format!("typ:{v}")).kind, Some(MediaKind::Image), "{v}");
        }
        for v in ["video", "Videos", "film", "movie", "clip"] {
            assert_eq!(p(&format!("typ:{v}")).kind, Some(MediaKind::Video), "{v}");
        }
        assert_eq!(p("type:video").kind, Some(MediaKind::Video));
        assert_eq!(p("art:foto").kind, Some(MediaKind::Image));
        // unbekannter Typ → Wert als Text (findet Dateiendung)
        let q = p("typ:JPG");
        assert_eq!(q.kind, None);
        assert_eq!(q.terms, s(&["jpg"]));
        let mut item = Item::new();
        assert!(hit("typ:jpg", &item));
        assert!(hit("typ:foto", &item));
        assert!(!hit("typ:video", &item));
        item.kind = MediaKind::Video;
        assert!(hit("typ:video", &item));
    }

    #[test]
    fn gps_and_faces() {
        for (v, b) in [
            ("ja", true),
            ("JA", true),
            ("yes", true),
            ("true", true),
            ("1", true),
            ("nein", false),
            ("no", false),
            ("aus", false),
            ("0", false),
            ("ohne", false),
        ] {
            assert_eq!(p(&format!("gps:{v}")).has_gps, Some(b), "gps:{v}");
            assert_eq!(
                p(&format!("gesichter:{v}")).has_faces,
                Some(b),
                "gesichter:{v}"
            );
        }
        assert_eq!(p("faces:yes").has_faces, Some(true));
        assert_eq!(p("gesichter:3").has_faces, Some(true));
        assert_eq!(p("geo:nein").has_gps, Some(false));
        let mut item = Item::new();
        assert!(hit("gps:ja gesichter:ja", &item));
        assert!(!hit("gps:nein", &item));
        assert!(!hit("gesichter:nein", &item));
        item.has_gps = false;
        item.face_count = 0;
        item.persons.clear();
        assert!(hit("gps:nein gesichter:nein", &item));
        assert!(!hit("gesichter:ja", &item));
        // Person ohne erkannte Gesichtsregion zählt als „mit Gesichtern“
        item.persons = s(&["Bob"]);
        assert!(hit("gesichter:ja", &item));
    }

    // ---------------------------------------------------------------- semantic

    #[test]
    fn semantic_rest_of_input() {
        let q = p("2021 inhalt:Hund am  Strand 2022 #x");
        assert_eq!(q.semantic.as_deref(), Some("Hund am Strand 2022 #x"));
        assert_eq!(range(&q), span(d(2021, 1, 1), d(2021, 12, 31)));
        assert!(q.tags.is_empty());
        assert_eq!(p("zeigt:katze").semantic.as_deref(), Some("katze"));
        assert_eq!(
            p("content: dog on beach").semantic.as_deref(),
            Some("dog on beach")
        );
        assert_eq!(p("shows:dog").semantic.as_deref(), Some("dog"));
        assert_eq!(p("Inhalt:  ").semantic, None);
    }

    #[test]
    fn semantic_quoted() {
        let q = p("inhalt:\"hund am strand\" 2021 #urlaub");
        assert_eq!(q.semantic.as_deref(), Some("hund am strand"));
        assert_eq!(q.date_from, Some(d(2021, 1, 1)));
        assert_eq!(q.tags, s(&["urlaub"]));
        let q = p("inhalt: „Kinder im Schnee“ fav");
        assert_eq!(q.semantic.as_deref(), Some("Kinder im Schnee"));
        assert_eq!(q.favorite, Some(true));
        let q = p("inhalt:\"hund\" zeigt:\"katze\"");
        assert_eq!(q.semantic.as_deref(), Some("hund katze"));
    }

    #[test]
    fn semantic_is_ignored_by_matches() {
        assert!(hit("inhalt:etwas völlig anderes", &Item::new()));
    }

    // ---------------------------------------------------------------- relative dates

    #[test]
    fn relative_dates() {
        let t = today(); // Fr 15.03.2024
        let cases: Vec<(&str, Span)> = vec![
            ("heute", span(t, t)),
            ("today", span(t, t)),
            ("gestern", span(d(2024, 3, 14), d(2024, 3, 14))),
            ("yesterday", span(d(2024, 3, 14), d(2024, 3, 14))),
            ("vorgestern", span(d(2024, 3, 13), d(2024, 3, 13))),
            ("letzte woche", span(d(2024, 3, 4), d(2024, 3, 10))),
            ("Letzte Woche", span(d(2024, 3, 4), d(2024, 3, 10))),
            ("vergangene woche", span(d(2024, 3, 4), d(2024, 3, 10))),
            ("last week", span(d(2024, 3, 4), d(2024, 3, 10))),
            ("diese woche", span(d(2024, 3, 11), d(2024, 3, 17))),
            ("this week", span(d(2024, 3, 11), d(2024, 3, 17))),
            ("letzter monat", span(d(2024, 2, 1), d(2024, 2, 29))),
            ("letzten monat", span(d(2024, 2, 1), d(2024, 2, 29))),
            ("last month", span(d(2024, 2, 1), d(2024, 2, 29))),
            ("dieser monat", span(d(2024, 3, 1), d(2024, 3, 31))),
            ("diesen monat", span(d(2024, 3, 1), d(2024, 3, 31))),
            ("dieses jahr", span(d(2024, 1, 1), d(2024, 12, 31))),
            ("this year", span(d(2024, 1, 1), d(2024, 12, 31))),
            ("letztes jahr", span(d(2023, 1, 1), d(2023, 12, 31))),
            ("last year", span(d(2023, 1, 1), d(2023, 12, 31))),
            ("vorjahr", span(d(2023, 1, 1), d(2023, 12, 31))),
            ("letzte 7 tage", span(d(2024, 3, 9), t)),
            ("letzten 7 tagen", span(d(2024, 3, 9), t)),
            ("last 30 days", span(d(2024, 2, 15), t)),
            ("letzte 2 wochen", span(d(2024, 3, 2), t)),
            ("letzte 3 monate", span(d(2023, 12, 16), t)),
            ("letzte 2 jahre", span(d(2022, 3, 16), t)),
            ("datum:heute", span(t, t)),
            ("datum:gestern", span(d(2024, 3, 14), d(2024, 3, 14))),
            (
                "datum:\"letzte woche\"",
                span(d(2024, 3, 4), d(2024, 3, 10)),
            ),
            ("datum:letzte_woche", span(d(2024, 3, 4), d(2024, 3, 10))),
            ("datum:letzte-woche", span(d(2024, 3, 4), d(2024, 3, 10))),
            ("datum:letztewoche", span(d(2024, 3, 4), d(2024, 3, 10))),
            ("date:\"last month\"", span(d(2024, 2, 1), d(2024, 2, 29))),
            ("datum:diesesjahr", span(d(2024, 1, 1), d(2024, 12, 31))),
        ];
        for (input, expected) in cases {
            let q = p(input);
            assert_eq!(range(&q), expected, "{input}");
            assert!(q.terms.is_empty(), "{input} → {:?}", q.terms);
        }
    }

    #[test]
    fn relative_dates_month_and_week_edges() {
        // Januar → letzter Monat im Vorjahr
        let q = parse("letzter monat", d(2024, 1, 10));
        assert_eq!(range(&q), span(d(2023, 12, 1), d(2023, 12, 31)));
        // Montag: diese Woche beginnt heute
        let q = parse("diese woche", d(2024, 3, 11));
        assert_eq!(range(&q), span(d(2024, 3, 11), d(2024, 3, 17)));
        // Sonntag
        let q = parse("letzte woche", d(2024, 3, 17));
        assert_eq!(range(&q), span(d(2024, 3, 4), d(2024, 3, 10)));
        // Jahreswechsel
        let q = parse("letzte woche", d(2024, 1, 3));
        assert_eq!(range(&q), span(d(2023, 12, 25), d(2023, 12, 31)));
        // 31. März → letzter Monat Februar
        let q = parse("letzter monat", d(2023, 3, 31));
        assert_eq!(range(&q), span(d(2023, 2, 1), d(2023, 2, 28)));
    }

    #[test]
    fn relative_words_followed_by_other_words_stay_text() {
        let q = p("letzte reise");
        assert_eq!(q.terms, s(&["letzte", "reise"]));
        assert!(q.date_from.is_none());
    }

    // ---------------------------------------------------------------- absolute dates

    #[test]
    fn years_and_ranges() {
        let cases: Vec<(&str, Span)> = vec![
            ("2023", span(d(2023, 1, 1), d(2023, 12, 31))),
            ("datum:2023", span(d(2023, 1, 1), d(2023, 12, 31))),
            ("jahr:2023", span(d(2023, 1, 1), d(2023, 12, 31))),
            ("year:2023", span(d(2023, 1, 1), d(2023, 12, 31))),
            ("datum:1850", span(d(1850, 1, 1), d(1850, 12, 31))),
            ("2019..2021", span(d(2019, 1, 1), d(2021, 12, 31))),
            ("datum:2019..2021", span(d(2019, 1, 1), d(2021, 12, 31))),
            ("2019...2021", span(d(2019, 1, 1), d(2021, 12, 31))),
            ("2021..2019", span(d(2019, 1, 1), d(2021, 12, 31))),
            ("2021 bis 2019", span(d(2019, 1, 1), d(2021, 12, 31))),
            ("2021-07..2021-03", span(d(2021, 3, 1), d(2021, 7, 31))),
            ("2019-2021", span(d(2019, 1, 1), d(2021, 12, 31))),
            ("2019–2021", span(d(2019, 1, 1), d(2021, 12, 31))),
            ("2019 bis 2021", span(d(2019, 1, 1), d(2021, 12, 31))),
            ("2019 - 2021", span(d(2019, 1, 1), d(2021, 12, 31))),
            ("2019..", (Some(d(2019, 1, 1)), None)),
            ("..2021", (None, Some(d(2021, 12, 31)))),
            ("2021-07..2022-03", span(d(2021, 7, 1), d(2022, 3, 31))),
            (
                "2021-07-14..2021-08-01",
                span(d(2021, 7, 14), d(2021, 8, 1)),
            ),
            ("2023..heute", span(d(2023, 1, 1), today())),
            ("datum:>=2020", (Some(d(2020, 1, 1)), None)),
            ("datum:>2020", (Some(d(2021, 1, 1)), None)),
            ("datum:<=2020", (None, Some(d(2020, 12, 31)))),
            ("datum:<2020", (None, Some(d(2019, 12, 31)))),
            ("vor:2020", (None, Some(d(2019, 12, 31)))),
            ("before:2020-06-15", (None, Some(d(2020, 6, 14)))),
            ("nach:2020", (Some(d(2021, 1, 1)), None)),
            ("seit:2020-06", (Some(d(2020, 6, 1)), None)),
            ("ab:\"märz 2020\"", (Some(d(2020, 3, 1)), None)),
            ("bis:2020-06", (None, Some(d(2020, 6, 30)))),
            ("seit:2019 bis:2020", span(d(2019, 1, 1), d(2020, 12, 31))),
        ];
        for (input, expected) in cases {
            let q = p(input);
            assert_eq!(range(&q), expected, "{input}");
            assert!(q.terms.is_empty(), "{input} → {:?}", q.terms);
        }
    }

    /// REVIEW: unquoted multi-word values after date keys (`datum:letzte woche`).
    #[test]
    fn keyed_dates_consume_following_words() {
        let march = span(d(2021, 3, 1), d(2021, 3, 31));
        let cases: Vec<(&str, Span)> = vec![
            ("datum:letzte woche", span(d(2024, 3, 4), d(2024, 3, 10))),
            ("Datum: letzte Woche", span(d(2024, 3, 4), d(2024, 3, 10))),
            ("date:last month", span(d(2024, 2, 1), d(2024, 2, 29))),
            ("datum:dieses jahr", span(d(2024, 1, 1), d(2024, 12, 31))),
            ("datum:letzte 7 tage", span(d(2024, 3, 9), today())),
            ("datum:märz 2021", march),
            ("datum:Maerz 2021", march),
            ("datum:14. märz 2021", span(d(2021, 3, 14), d(2021, 3, 14))),
            ("datum:2019 bis 2021", span(d(2019, 1, 1), d(2021, 12, 31))),
            ("datum:2019 - 2021", span(d(2019, 1, 1), d(2021, 12, 31))),
            ("ab:märz 2020", (Some(d(2020, 3, 1)), None)),
            ("seit:letzte woche", (Some(d(2024, 3, 4)), None)),
            ("vor:letztes jahr", (None, Some(d(2022, 12, 31)))),
            ("bis:dezember 2020", (None, Some(d(2020, 12, 31)))),
        ];
        for (input, expected) in cases {
            let q = p(input);
            assert_eq!(range(&q), expected, "{input}");
            assert!(q.terms.is_empty(), "{input} → {:?}", q.terms);
            assert!(q.month.is_none(), "{input}");
        }
        // Nur so viele Wörter, wie zum Datum gehören.
        let q = p("datum:2021 strand");
        assert_eq!(range(&q), span(d(2021, 1, 1), d(2021, 12, 31)));
        assert_eq!(q.terms, s(&["strand"]));
        let q = p("datum:letzte reise");
        assert_eq!(q.terms, s(&["datum:letzte", "reise"]));
        // negiert: ganze Datumsangabe ignorieren, nichts bleibt als Text übrig
        assert!(p("-datum:letzte woche").is_empty());
        // Ausschlüsse/Tags dahinter werden nicht verschluckt
        let q = p("datum:2021 -regen #x");
        assert_eq!(q.excluded, s(&["regen"]));
        assert_eq!(q.tags, s(&["x"]));
    }

    /// REVIEW: `ab 2020` left „ab“ behind as a substring filter.
    #[test]
    fn bare_prepositions_before_dates() {
        let cases: Vec<(&str, Span)> = vec![
            ("ab 2020", (Some(d(2020, 1, 1)), None)),
            ("seit märz 2021", (Some(d(2021, 3, 1)), None)),
            ("since 2020", (Some(d(2020, 1, 1)), None)),
            ("bis 2021", (None, Some(d(2021, 12, 31)))),
            ("vor 2020", (None, Some(d(2019, 12, 31)))),
            ("nach 2020", (Some(d(2021, 1, 1)), None)),
            ("seit letzter woche", (Some(d(2024, 3, 4)), None)),
            ("seit 14. märz 2021", (Some(d(2021, 3, 14)), None)),
            ("vor 14.07.2023", (None, Some(d(2023, 7, 13)))),
        ];
        for (input, expected) in cases {
            let q = p(input);
            assert_eq!(range(&q), expected, "{input}");
            assert!(q.terms.is_empty(), "{input} → {:?}", q.terms);
        }
        let q = p("hund vor haus");
        assert_eq!(q.terms, s(&["hund", "vor", "haus"]));
        assert!(q.date_from.is_none() && q.date_to.is_none());
        // Monatsname ohne Jahr ist kein Zeitpunkt → Text bleibt
        let q = p("ab juli");
        assert_eq!(q.terms, s(&["ab"]));
        assert_eq!(q.month, Some(7));
        // Jahresgrenzen ohne Schlüssel gelten weiter
        assert_eq!(p("ab 1234").terms, s(&["ab", "1234"]));
        // „ab 4 sternen“ bleibt eine Bewertung
        assert_eq!(p("ab 4 sternen").min_rating, Some(4));
    }

    /// REVIEW: bare `1234-5678` (e.g. part of a file name) must not become a date range.
    #[test]
    fn bare_year_ranges_respect_year_limits() {
        assert_eq!(p("1234-5678").terms, s(&["1234-5678"]));
        assert!(p("1234-5678").date_from.is_none());
        assert_eq!(p("1234–5678").terms, s(&["1234–5678"]));
        assert_eq!(p("1234..5678").terms, s(&["1234..5678"]));
        assert_eq!(p("1234 bis 5678").terms, s(&["1234", "bis", "5678"]));
        // mit Schlüssel weiterhin erlaubt
        assert_eq!(
            range(&p("datum:1850-1860")),
            span(d(1850, 1, 1), d(1860, 12, 31))
        );
        assert_eq!(
            range(&p("datum:1850..1860")),
            span(d(1850, 1, 1), d(1860, 12, 31))
        );
        // Normalfall bleibt
        assert_eq!(range(&p("1999-2001")), span(d(1999, 1, 1), d(2001, 12, 31)));
    }

    /// REVIEW: many `inhalt:"…"` tokens must not be quadratic.
    #[test]
    fn many_semantic_tokens_stay_fast() {
        let input = "inhalt:\"hund katze\" ".repeat(50_000);
        let start = std::time::Instant::now();
        let q = p(&input);
        assert!(start.elapsed().as_secs() < 5, "{:?}", start.elapsed());
        assert_eq!(q.semantic.as_ref().map(String::len), Some(50_000 * 11 - 1));
    }

    #[test]
    fn bare_year_limits() {
        let q = p("1850");
        assert!(q.date_from.is_none());
        assert_eq!(q.terms, s(&["1850"]));
        assert_eq!(p("1900").date_from, Some(d(1900, 1, 1)));
        assert_eq!(p("2100").date_to, Some(d(2100, 12, 31)));
        assert!(p("2101").date_from.is_none());
        assert_eq!(p("12345").terms, s(&["12345"]));
        assert_eq!(p("IMG_2021").terms, s(&["img_2021"]));
    }

    #[test]
    fn iso_and_german_dates() {
        let cases: Vec<(&str, Span)> = vec![
            ("2023-07-14", span(d(2023, 7, 14), d(2023, 7, 14))),
            ("2023-7-4", span(d(2023, 7, 4), d(2023, 7, 4))),
            ("2023-07", span(d(2023, 7, 1), d(2023, 7, 31))),
            ("2024-02", span(d(2024, 2, 1), d(2024, 2, 29))),
            ("2023-12", span(d(2023, 12, 1), d(2023, 12, 31))),
            ("2023/07/14", span(d(2023, 7, 14), d(2023, 7, 14))),
            ("14.07.2023", span(d(2023, 7, 14), d(2023, 7, 14))),
            ("4.7.2023", span(d(2023, 7, 4), d(2023, 7, 4))),
            ("07.2023", span(d(2023, 7, 1), d(2023, 7, 31))),
            ("7/2023", span(d(2023, 7, 1), d(2023, 7, 31))),
            ("14/07/2023", span(d(2023, 7, 14), d(2023, 7, 14))),
            ("07/14/2023", span(d(2023, 7, 14), d(2023, 7, 14))),
            ("datum:2023-07-14", span(d(2023, 7, 14), d(2023, 7, 14))),
            ("date:14.07.2023", span(d(2023, 7, 14), d(2023, 7, 14))),
            ("datum:20230714", span(d(2023, 7, 14), d(2023, 7, 14))),
        ];
        for (input, expected) in cases {
            let q = p(input);
            assert_eq!(range(&q), expected, "{input}");
            assert!(q.terms.is_empty(), "{input} → {:?}", q.terms);
        }
        // ungültige Daten → freier Text
        for input in ["2023-02-30", "2023-13", "32.01.2023", "1.2", "20230714"] {
            let q = p(input);
            assert!(q.date_from.is_none(), "{input}");
            assert_eq!(q.terms.len(), 1, "{input}");
        }
    }

    #[test]
    fn month_names_with_year() {
        let march = span(d(2021, 3, 1), d(2021, 3, 31));
        for input in [
            "märz 2021",
            "März 2021",
            "MÄRZ 2021",
            "Maerz 2021",
            "maerz 2021",
            "marz 2021",
            "mär 2021",
            "Mär. 2021",
            "mrz 2021",
            "march 2021",
            "Mar 2021",
            "datum:\"märz 2021\"",
            "datum:märz_2021",
            "datum:mär-2021",
        ] {
            let q = p(input);
            assert_eq!(range(&q), march, "{input}");
            assert!(q.terms.is_empty() && q.month.is_none(), "{input} → {q:?}");
        }
        assert_eq!(range(&p("juli 2022")), span(d(2022, 7, 1), d(2022, 7, 31)));
        assert_eq!(
            range(&p("Dezember 2020")),
            span(d(2020, 12, 1), d(2020, 12, 31))
        );
        assert_eq!(range(&p("feb 2024")), span(d(2024, 2, 1), d(2024, 2, 29)));
        assert_eq!(
            range(&p("jänner 2020")),
            span(d(2020, 1, 1), d(2020, 1, 31))
        );
        assert_eq!(range(&p("okt 2020")), span(d(2020, 10, 1), d(2020, 10, 31)));
        assert_eq!(
            range(&p("14. märz 2021")),
            span(d(2021, 3, 14), d(2021, 3, 14))
        );
        assert_eq!(
            range(&p("14 mär 2021")),
            span(d(2021, 3, 14), d(2021, 3, 14))
        );
        let q = p("juli 2022 urlaub");
        assert_eq!(range(&q), span(d(2022, 7, 1), d(2022, 7, 31)));
        assert_eq!(q.terms, s(&["urlaub"]));
    }

    #[test]
    fn bare_month_name() {
        for (input, m) in [
            ("märz", 3),
            ("Maerz", 3),
            ("januar", 1),
            ("Juli", 7),
            ("may", 5),
            ("mai", 5),
            ("oktober", 10),
            ("DEZEMBER", 12),
            ("monat:7", 7),
            ("monat:juli", 7),
            ("month:mär", 3),
            ("datum:mär", 3),
            ("datum:juli", 7),
        ] {
            let q = p(input);
            assert_eq!(q.month, Some(m), "{input}");
            assert!(q.date_from.is_none() && q.terms.is_empty(), "{input}");
        }
        // Abkürzungen allein sind kein Datum („Jan“ ist auch ein Vorname)
        for input in ["jan", "mär", "aug", "dez"] {
            let q = p(input);
            assert_eq!(q.month, None, "{input}");
            assert_eq!(q.terms.len(), 1, "{input}");
        }
        assert_eq!(p("monat:13").month, None);
    }

    #[test]
    fn year_and_month_separately_combine() {
        let q = p("2021 juli");
        assert_eq!(range(&q), span(d(2021, 1, 1), d(2021, 12, 31)));
        assert_eq!(q.month, Some(7));
        let item = Item::new(); // 14.07.2021
        assert!(matches(&q, &item.view()));
        assert!(!hit("2021 august", &item));
    }

    #[test]
    fn multiple_ranges_intersect() {
        let q = p("2019..2022 2021");
        assert_eq!(range(&q), span(d(2021, 1, 1), d(2021, 12, 31)));
        let q = p("2019 2021");
        assert!(q.date_from > q.date_to);
        assert!(!matches(&q, &Item::new().view()));
    }

    #[test]
    fn date_matching() {
        let item = Item::new(); // 14.07.2021 18:30
        for yes in [
            "2021",
            "2021-07",
            "2021-07-14",
            "14.07.2021",
            "juli",
            "juli 2021",
            "2020..2022",
            "datum:>=2021-07-14",
            "datum:<=2021-07-14",
            "seit:2021",
            "bis:2021-07",
        ] {
            assert!(hit(yes, &item), "{yes}");
        }
        for no in [
            "2022",
            "2021-08",
            "2021-07-15",
            "juni",
            "vor:2021-07-14",
            "nach:2021-07-14",
            "heute",
            "letzte woche",
        ] {
            assert!(!hit(no, &item), "{no}");
        }
        let mut undated = Item::new();
        undated.taken = None;
        assert!(!hit("2021", &undated));
        assert!(!hit("juli", &undated));
        assert!(hit("strand", &undated));
    }

    // ---------------------------------------------------------------- umlauts in matching

    #[test]
    fn case_and_umlaut_insensitive_matching() {
        let item = Item::new(); // Ort „München, Deutschland“
        for input in [
            "München",
            "münchen",
            "MÜNCHEN",
            "Muenchen",
            "MUENCHEN",
            "munchen",
            "ort:muenchen",
            "ort:münchen",
            "ort:munchen",
            "place:Munich".replace("Munich", "MÜN").as_str(),
        ] {
            assert!(hit(input, &item), "{input}");
        }
        let mut item = Item::new();
        item.place = "Muenchen".into();
        for input in ["München", "munchen", "Muenchen", "ort:münchen"] {
            assert!(hit(input, &item), "{input}");
        }
        let mut item = Item::new();
        item.caption = "Spaziergang an der Straße".into();
        assert!(hit("strasse", &item));
        assert!(hit("STRAßE", &item));
        item.caption = "Café Zürich".into();
        assert!(hit("cafe zurich", &item));
        assert!(hit("zuerich", &item));
    }

    #[test]
    fn free_text_matches_every_field() {
        let item = Item::new();
        for input in [
            "img_1234",
            ".jpg",
            "bilder",
            "canon",
            "sonnenuntergang",
            "deutschland",
            "meer",
            "sommer",
            "anna",
            "1234",
        ] {
            assert!(hit(input, &item), "{input}");
        }
        assert!(!hit("berge", &item));
    }

    #[test]
    fn matcher_normalizes_hand_built_queries() {
        let q = SearchQuery {
            tags: s(&["URLAUB"]),
            places: s(&["München"]),
            terms: s(&["  Sonnenuntergang  "]),
            ..Default::default()
        };
        assert!(matches(&q, &Item::new().view()));
        assert!(q.matcher().matches(&Item::new().view()));
        assert!(matches(&SearchQuery::default(), &Item::new().view()));
    }

    // ---------------------------------------------------------------- combos

    #[test]
    fn complex_query() {
        let q = p(
            "strand #urlaub @anna kamera:canon ort:münchen juli 2021 sterne:3 typ:foto \
                   gps:ja -regen inhalt:sonnenuntergang",
        );
        assert_eq!(q.terms, s(&["strand"]));
        assert_eq!(q.tags, s(&["urlaub"]));
        assert_eq!(q.persons, s(&["anna"]));
        assert_eq!(q.cameras, s(&["canon"]));
        assert_eq!(q.places, s(&["munchen"]));
        assert_eq!(range(&q), span(d(2021, 7, 1), d(2021, 7, 31)));
        assert_eq!(q.min_rating, Some(3));
        assert_eq!(q.kind, Some(MediaKind::Image));
        assert_eq!(q.has_gps, Some(true));
        assert_eq!(q.excluded, s(&["regen"]));
        assert_eq!(q.semantic.as_deref(), Some("sonnenuntergang"));
        assert!(matches(&q, &Item::new().view()));
    }

    #[test]
    fn is_empty_false_for_each_filter() {
        for input in [
            "x",
            "-x",
            "#x",
            "@x",
            "kamera:x",
            "ort:x",
            "album:x",
            "ordner:x",
            "2021",
            "..2021",
            "2021..",
            "juli",
            "sterne:1",
            "fav",
            "typ:video",
            "gps:ja",
            "gesichter:nein",
            "inhalt:x",
        ] {
            assert!(!p(input).is_empty(), "{input}");
        }
    }

    #[test]
    fn describe_lists_filters_in_german() {
        let q = p("strand -regen #urlaub juli sterne:4 fav typ:video gps:nein 2021");
        let chips = q.describe();
        assert!(chips.contains(&"„strand“".to_owned()), "{chips:?}");
        assert!(chips.contains(&"ohne „regen“".to_owned()));
        assert!(chips.contains(&"Tag: urlaub".to_owned()));
        assert!(chips.contains(&"Monat: Juli".to_owned()));
        assert!(chips.contains(&"ab 4 Sternen".to_owned()));
        assert!(chips.contains(&"Nur Favoriten".to_owned()));
        assert!(chips.contains(&"Nur Videos".to_owned()));
        assert!(chips.contains(&"Ohne GPS".to_owned()));
        assert!(chips.contains(&"Datum: 01.01.2021 – 31.12.2021".to_owned()));
        assert_eq!(p("heute").describe(), vec!["Datum: 15.03.2024".to_owned()]);
        let weird = SearchQuery {
            month: Some(99),
            ..Default::default()
        };
        assert_eq!(weird.describe(), vec!["Monat: ?".to_owned()]);
        assert!(SearchQuery::default().describe().is_empty());
    }

    // ---------------------------------------------------------------- robustness

    #[test]
    fn never_panics_on_odd_input() {
        let fixed = [
            "\"",
            "\"\"\"",
            "„",
            "“",
            "-",
            "--",
            "---\"",
            "-\"",
            "#",
            "@",
            "##",
            "@@\"",
            ":",
            "::",
            "tag:",
            "tag::",
            "tag:\"",
            "-tag:\"",
            "inhalt:",
            "inhalt:\"",
            "-inhalt:",
            "datum:",
            "datum:..",
            "datum:...",
            "..",
            "...",
            "....",
            "2021..",
            "..2021",
            "-2021",
            ">",
            ">=",
            "<",
            "datum:>",
            "datum:>=",
            "datum:<0000",
            "datum:>9999",
            "datum:0000",
            "datum:9999-12",
            "datum:9999-12-31..",
            "0000-00-00",
            "9999-99-99",
            "00.00.0000",
            "31.02.2021",
            "datum:99999999",
            "letzte 0 tage",
            "letzte 4294967295 tage",
            "letzte 100000 jahre",
            "letzte 99999999999999999999 tage",
            "sterne:",
            "sterne:>",
            "sterne:>>>",
            "sterne:-1",
            "sterne:★",
            "★",
            "☆",
            "⭐",
            "\u{fe0f}",
            "★★★★★★★★★★★★★★★★★★★★",
            "3 sterne sterne",
            "ab",
            "ab ab 3",
            "14.",
            "14. märz",
            "14. märz 0000",
            "märz 99999",
            "\u{0}",
            "\u{1}\u{2}\u{3}",
            "\u{feff}",
            "\u{200b}",
            "\u{308}",
            "e\u{301}\u{301}\u{301}",
            "🙂🙂",
            "👨‍👩‍👧",
            "日本語:テスト",
            "ключ:значение",
            "ä:ö",
            "–",
            "—",
            "2019 – 2021",
            "2019 bis",
            "bis 2021",
            "2019 bis bis",
            "a\tb\nc\r\nd",
            "  -  -  - ",
            "-@",
            "-#",
            "-fav:",
            "monat:0",
            "monat:-1",
            "monat:4294967296",
            "gesichter:99999999999999999999",
            "vor:heute",
            "nach:heute",
            "vor:..",
            "c:\\",
            "\\\\server\\share",
            "/",
            "//",
            "%",
            "%%",
            "\"tag:x\" -\"\" \"\"",
            "inhalt:„hund",
            "@\"",
            "#\"\"",
        ];
        let item = Item::new();
        let extremes = [
            today(),
            NaiveDate::MIN,
            NaiveDate::MAX,
            d(1, 1, 1),
            d(-1, 12, 31),
        ];
        for input in fixed {
            for t in extremes {
                let q = parse(input, t);
                let _ = matches(&q, &item.view());
                let _ = q.describe();
                let _ = q.is_empty();
            }
        }

        // Pseudo-Zufallseingaben aus problematischen Bausteinen (deterministisch).
        let pieces = [
            "\"", "„", "“", "”", "«", "»", "-", "#", "@", ":", "..", ".", "/", "\\", "–", ">", "<",
            "=", ">=", "★", "☆", "⭐", " ", "  ", "\t", "\n", "tag:", "datum:", "inhalt:",
            "zeigt:", "sterne:", "monat:", "vor:", "bis:", "typ:", "gps:", "fav", "letzte",
            "woche", "monat", "jahr", "7", "tage", "2021", "1899", "9999", "0000", "07", "14",
            "31", "13", "märz", "mär", "maerz", "juli", "heute", "gestern", "ä", "ß", "ẞ",
            "e\u{301}", "\u{308}", "x", "Muenchen", "ü", "日", "🙂", "\u{0}", "ab", "3", "sterne",
            "ja", "nein", "video",
        ];
        let mut state: u64 = 0x9E37_79B9_7F4A_7C15;
        let mut next = || {
            state ^= state << 13;
            state ^= state >> 7;
            state ^= state << 17;
            state
        };
        for _ in 0..20_000 {
            let len = (next() % 12) as usize;
            let mut input = String::new();
            for _ in 0..len {
                input.push_str(pieces[(next() % pieces.len() as u64) as usize]);
            }
            let t = extremes[(next() % extremes.len() as u64) as usize];
            let q = parse(&input, t);
            let _ = matches(&q, &item.view());
            let _ = q.describe();
        }

        // Rein zufällige Zeichen inkl. Surrogat-naher Bereiche.
        for _ in 0..5_000 {
            let len = (next() % 24) as usize;
            let input: String = (0..len)
                .filter_map(|_| char::from_u32((next() % 0x3_0000) as u32))
                .collect();
            let q = parse(&input, today());
            let _ = matches(&q, &item.view());
        }
    }

    #[test]
    fn types_are_send_and_sync() {
        fn check<T: Send + Sync>() {}
        check::<SearchQuery>();
        check::<Matcher>();
        check::<Searchable<'static>>();
    }

    /// REVIEW: sehr lange Eingaben (z. B. eingefügter Text) bleiben linear und panicken nicht.
    #[test]
    fn huge_input_is_linear() {
        let chunk = "Urlaub München 2021 #tag @anna -regen \"am strand\" datum:letzte woche \
                     ★★★ ab 2020 ordner:C:\\Bilder 日本 🙂 ";
        let input = chunk.repeat(5_000); // ~500 KB
        let start = std::time::Instant::now();
        let q = p(&input);
        let matcher = q.matcher();
        let _ = matcher.matches(&Item::new().view());
        assert!(start.elapsed().as_secs() < 10, "{:?}", start.elapsed());
        assert_eq!(
            q.terms,
            s(&["urlaub", "munchen", "am strand", "日本", "🙂"])
        );
        assert_eq!(q.tags, s(&["tag"]));
        assert_eq!(q.min_rating, Some(3));
    }

    #[test]
    #[ignore = "Performance-Test, manuell mit --release ausführen"]
    fn perf_50k_items() {
        let base = Item::new();
        let items: Vec<Item> = (0..50_000)
            .map(|i| {
                let mut it = base.clone();
                it.name = format!("IMG_{i:05}.JPG");
                it.caption = if i % 7 == 0 {
                    "Hund am Strand".into()
                } else {
                    "Haus".into()
                };
                it.rating = (i % 6) as u8;
                it
            })
            .collect();
        for input in [
            "strand",
            "hund strand -regen muenchen",
            "#urlaub @anna 2021 sterne:3",
            "ordner:urlaub kamera:canon",
        ] {
            let q = p(input);
            let start = std::time::Instant::now();
            let matcher = q.matcher();
            let count = items
                .iter()
                .filter(|it| matcher.matches(&it.view()))
                .count();
            let elapsed = start.elapsed();
            eprintln!("{input:?}: {count} Treffer in {elapsed:?}");
            assert!(elapsed.as_millis() < 500, "{input}: {elapsed:?}");
        }
        let start = std::time::Instant::now();
        for _ in 0..10_000 {
            let _ = p("strand #urlaub @anna kamera:canon juli 2021 sterne:3 -regen inhalt:hund");
        }
        eprintln!("10k parse: {:?}", start.elapsed());
    }
}
