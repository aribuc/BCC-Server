//! XMP-Metadatenaustausch mit anderen Programmen (Lightroom, digiKam, darktable, Windows-Fotos).
//!
//! * **Schreiben**: Sidecar `IMG_1.xmp` (Lightroom/digiKam-Konvention). Existiert zusätzlich eine
//!   darktable-Sidecar `IMG_1.JPG.xmp`, wird sie ebenfalls (zusammenführend) aktualisiert.
//!   Vorhandene Inhalte bleiben erhalten: Es werden nur die verwalteten Eigenschaften in der
//!   bestehenden `rdf:Description` ersetzt, alle anderen Namespaces/Felder/Kommentare bleiben.
//!   Gibt es noch keine Sidecar, wird ein im Bild eingebettetes XMP-Paket als Grundlage übernommen.
//!   Schreiben ist atomar (temporäre Datei + `rename`) und unterbleibt, wenn sich nichts ändert.
//! * **Lesen**: `IMG_1.xmp` und `IMG_1.JPG.xmp` (die jüngere gewinnt), sonst eingebettetes XMP aus
//!   JPEG (APP1), PNG (iTXt `XML:com.adobe.xmp`), TIFF/TIFF-basierten RAWs (Tag 700) und WebP (`XMP `).
//!
//! Felder:
//! * Bewertung: `xmp:Rating` (0..5; `-1` = „abgelehnt“ wird als `None` gelesen). Fallback beim Lesen:
//!   `MicrosoftPhoto:Rating` (Prozent). Existiert `MicrosoftPhoto:Rating`, wird es mitgepflegt.
//! * Stichwörter: `dc:subject` (Bag). Fallback beim Lesen: Blätter von `lr:hierarchicalSubject` bzw.
//!   `digiKam:TagsList`. Hierarchische Listen (`lr:hierarchicalSubject`, `digiKam:TagsList`,
//!   `MicrosoftPhoto:LastKeywordXMP`, `mediapro:CatalogSets`) werden nur gepflegt, wenn sie schon
//!   existieren: Einträge entfernter Stichwörter fliegen raus, neue Stichwörter kommen flach hinzu,
//!   programmeigene Einträge (z. B. `darktable|format|jpg`) bleiben unangetastet.
//! * Personen: `Iptc4xmpExt:PersonInImage` (Bag). Fehlt die Eigenschaft, werden beim Lesen die Namen
//!   aus Gesichtsregionen (`mwg-rs:Regions` mit Typ `Face`, `MP:RegionInfo`) verwendet. Wie Lightroom
//!   und digiKam schreiben wir Personennamen zusätzlich in `dc:subject`; beim Lesen werden sie aus
//!   den Stichwörtern wieder herausgefiltert (`XmpData::tags` enthält also keine Personennamen).
//! * Beschriftung: `dc:description` (Alt, `x-default`; andere Sprachen bleiben erhalten).
//! * Favorit: eigener Namespace [`NS_MEDIASORTER`], `mediasorter:Favorite="True"`. `xmp:Label` ist
//!   für Farbmarkierungen (Lightroom „Red“ …) belegt und wird daher nicht verwendet; beim Lesen wird
//!   `xmp:Label="Favorit"/"Favorite"` aber als Favorit akzeptiert (und beim Entfernen gelöscht).
//!
//! Semantik von [`write`]: `rating`/`caption`/`favorite` = `None` lässt den vorhandenen Wert
//! unverändert; `tags` und `persons` sind immer maßgeblich (leer = entfernen).
//! `favorite: Some(false)` entfernt die Markierung (gelesen wird dann `None`).
//! * Bearbeitung: `mediasorter:Edits` (JSON des Edit-Stacks), damit sie einen Katalog-Neuaufbau übersteht.
//!   `Bild.png` und `Bild.jpg` teilen sich `Bild.xmp`; `mediasorter:EditsFor` nennt die Endung der Datei, für die
//!   die Bearbeitung gilt (die Endung, nicht den Namen: so übersteht sie jedes Umbenennen). Beim Lesen für die
//!   andere Datei fehlt `edits`, sonst wäre z. B. ein gedreht exportiertes JPEG neben dem Original doppelt gedreht.

use std::{
    fs,
    io::{self, Read, Seek, SeekFrom},
    path::{Path, PathBuf},
    sync::atomic::{AtomicU64, Ordering},
    time::UNIX_EPOCH,
};

use anyhow::{anyhow, bail, Context, Result};
use quick_xml::{
    events::{BytesStart, Event},
    Reader,
};

pub const NS_X: &str = "adobe:ns:meta/";
pub const NS_RDF: &str = "http://www.w3.org/1999/02/22-rdf-syntax-ns#";
pub const NS_XML: &str = "http://www.w3.org/XML/1998/namespace";
const NS_XMLNS: &str = "http://www.w3.org/2000/xmlns/";
pub const NS_XMP: &str = "http://ns.adobe.com/xap/1.0/";
pub const NS_DC: &str = "http://purl.org/dc/elements/1.1/";
pub const NS_LR: &str = "http://ns.adobe.com/lightroom/1.0/";
pub const NS_DIGIKAM: &str = "http://www.digikam.org/ns/1.0/";
pub const NS_IPTC_EXT: &str = "http://iptc.org/std/Iptc4xmpExt/2008-02-29/";
pub const NS_MWG_RS: &str = "http://www.metadataworkinggroup.com/schemas/regions/";
pub const NS_MS_PHOTO: &str = "http://ns.microsoft.com/photo/1.0/";
pub const NS_MP: &str = "http://ns.microsoft.com/photo/1.2/";
pub const NS_MP_REG: &str = "http://ns.microsoft.com/photo/1.2/t/Region#";
pub const NS_MEDIAPRO: &str = "http://ns.iview-multimedia.com/mediapro/1.0/";
/// Eigener Namespace für die Favoriten-Markierung (Präfix `mediasorter`).
pub const NS_MEDIASORTER: &str = "http://ns.mediasorter.app/xmp/1.0/";

/// Signatur eines XMP-APP1-Segments in JPEG-Dateien.
const JPEG_XMP_SIGNATURE: &[u8] = b"http://ns.adobe.com/xap/1.0/\0";
/// Obergrenze für eingebettete XMP-Pakete (Schutz vor kaputten Längenangaben).
const MAX_PACKET: u64 = 16 * 1024 * 1024;
/// Maximale Verschachtelungstiefe (echte XMP-Dateien: < 20). Schützt vor Stapelüberlauf und
/// quadratischer Namespace-Auflösung bei kaputten/bösartigen Dateien.
const MAX_DEPTH: usize = 256;
/// Obergrenze für Sidecar-Dateien (Lightroom-Sidecars mit langer Historie haben wenige MB).
const MAX_SIDECAR: u64 = 64 * 1024 * 1024;

const SKELETON: &str = concat!(
    "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n",
    "<x:xmpmeta xmlns:x=\"adobe:ns:meta/\" x:xmptk=\"MediaSorter\">\n",
    " <rdf:RDF xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\">\n",
    "  <rdf:Description rdf:about=\"\"/>\n",
    " </rdf:RDF>\n",
    "</x:xmpmeta>\n"
);

/// Hierarchische Stichwortlisten: (Namespace, Eigenschaft, bevorzugtes Präfix, Trenner).
const HIERARCHICAL: &[(&str, &str, &str, char)] = &[
    (NS_LR, "hierarchicalSubject", "lr", '|'),
    (NS_DIGIKAM, "TagsList", "digiKam", '/'),
    (NS_MS_PHOTO, "LastKeywordXMP", "MicrosoftPhoto", '/'),
    (NS_MEDIAPRO, "CatalogSets", "mediapro", '|'),
];

#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct XmpData {
    pub rating: Option<u8>,
    pub tags: Vec<String>,
    pub caption: Option<String>,
    pub favorite: Option<bool>,
    pub persons: Vec<String>,
    /// Nicht-destruktive Bearbeitung als JSON (`mediasorter:Edits`); `None` = unverändert,
    /// `Some("")` = entfernen.
    pub edits: Option<String>,
}

// ---------------------------------------------------------------------------------------------
// Pfade
// ---------------------------------------------------------------------------------------------

/// Sidecar, die wir schreiben: `IMG_1.JPG` → `IMG_1.xmp` (Lightroom/digiKam).
pub fn sidecar_path(media: &Path) -> PathBuf {
    media.with_extension("xmp")
}

/// darktable-Konvention: `IMG_1.JPG` → `IMG_1.JPG.xmp`.
pub fn darktable_sidecar_path(media: &Path) -> PathBuf {
    let mut name = media.as_os_str().to_owned();
    name.push(".xmp");
    PathBuf::from(name)
}

/// Schreibvarianten (Kleinschreibung zuerst); auf Linux zusätzlich `.XMP`.
fn variants(lower: PathBuf) -> Vec<PathBuf> {
    let mut out = vec![lower.clone()];
    if cfg!(not(any(windows, target_os = "macos"))) {
        if let Some(stem) = lower.to_str().and_then(|t| t.strip_suffix(".xmp")) {
            out.push(PathBuf::from(format!("{stem}.XMP")));
        }
    }
    out
}

/// Alle vorhandenen Sidecar-Dateien eines Mediums (z. B. zum Mitverschieben/Löschen).
pub fn sidecar_paths(media: &Path) -> Vec<PathBuf> {
    let mut out: Vec<PathBuf> = Vec::new();
    for candidate in variants(sidecar_path(media))
        .into_iter()
        .chain(variants(darktable_sidecar_path(media)))
    {
        if candidate != media
            && candidate.is_file()
            && !out.contains(&candidate)
            && !out.iter().any(|known| same_file(known, &candidate))
            && !same_file(media, &candidate)
        {
            out.push(candidate);
        }
    }
    out
}

/// Gleiche Datei unter zwei Schreibweisen (case-insensitive Dateisysteme wie vfat/exFAT/NTFS unter Linux).
#[cfg(unix)]
fn same_file(a: &Path, b: &Path) -> bool {
    use std::os::unix::fs::MetadataExt;
    match (fs::metadata(a), fs::metadata(b)) {
        (Ok(a), Ok(b)) => a.dev() == b.dev() && a.ino() == b.ino(),
        _ => false,
    }
}

/// Unter Windows wird nur eine Schreibweise geprüft, Duplikate entstehen nicht.
#[cfg(not(unix))]
fn same_file(_a: &Path, _b: &Path) -> bool {
    false
}

/// Medien mit Endung `.xmp` sind selbst Sidecars – nie als Medium behandeln (sonst würde `write` sie überschreiben).
fn is_xmp_file(path: &Path) -> bool {
    path.extension()
        .and_then(|e| e.to_str())
        .is_some_and(|e| e.eq_ignore_ascii_case("xmp"))
}

fn mtime_secs(path: &Path) -> Option<i64> {
    let modified = fs::metadata(path).ok()?.modified().ok()?;
    match modified.duration_since(UNIX_EPOCH) {
        Ok(d) => i64::try_from(d.as_secs()).ok(),
        Err(e) => i64::try_from(e.duration().as_secs()).ok().map(|s| -s),
    }
}

/// Jüngste Änderungszeit (Unix-Sekunden) aller vorhandenen Sidecars, für `media.xmp_mtime`.
pub fn sidecar_mtime(media: &Path) -> Option<i64> {
    sidecar_paths(media)
        .iter()
        .filter_map(|p| mtime_secs(p))
        .max()
}

// ---------------------------------------------------------------------------------------------
// Öffentliche Lese-/Schreibfunktionen
// ---------------------------------------------------------------------------------------------

/// Liest XMP-Daten: jüngste Sidecar, sonst im Bild eingebettetes XMP. `Ok(None)`, wenn es keine gibt.
pub fn read(media: &Path) -> Result<Option<XmpData>> {
    let mut sidecars: Vec<(PathBuf, i64)> = sidecar_paths(media)
        .into_iter()
        .map(|p| {
            let t = mtime_secs(&p).unwrap_or(i64::MIN);
            (p, t)
        })
        .collect();
    // Stabil sortiert: bei gleicher Zeit gewinnt `IMG_1.xmp`.
    sidecars.sort_by_key(|entry| std::cmp::Reverse(entry.1));
    let mut first_error = None;
    for (path, _) in &sidecars {
        match read_sidecar_of(path, media) {
            Ok(data) => return Ok(Some(data)),
            Err(error) => {
                first_error.get_or_insert(error);
            }
        }
    }
    if let Some(error) = first_error {
        return Err(error);
    }
    read_embedded(media)
}

/// Liest eine einzelne XMP-Datei.
pub fn read_sidecar(path: &Path) -> Result<XmpData> {
    let text = read_text(path)?;
    parse(&text).with_context(|| format!("XMP-Datei „{}“ ist beschädigt", path.display()))
}

/// Wie [`read_sidecar`], aber ohne eine Bearbeitung, die zu einer anderen Datei gleichen Namens gehört.
fn read_sidecar_of(path: &Path, media: &Path) -> Result<XmpData> {
    let mut data = read_sidecar(path)?;
    if data.edits.is_some() {
        let nodes = parse_document(&read_text(path)?)?;
        if edits_owner(&nodes).is_some_and(|owner| owner != extension_key(media)) {
            data.edits = None;
        }
    }
    Ok(data)
}

/// Endung einer Mediendatei, klein geschrieben (Wert von `mediasorter:EditsFor`).
fn extension_key(media: &Path) -> String {
    media.extension().map(|ext| ext.to_string_lossy().to_lowercase()).unwrap_or_default()
}

/// Liest nur das im Bild eingebettete XMP (JPEG/PNG/TIFF/WebP).
pub fn read_embedded(media: &Path) -> Result<Option<XmpData>> {
    Ok(extract_embedded_packet(media)?.and_then(|packet| parse(&packet).ok()))
}

/// Schreibt die Sidecar `IMG_1.xmp` (und aktualisiert eine vorhandene `IMG_1.JPG.xmp`).
pub fn write(media: &Path, data: &XmpData) -> Result<()> {
    if is_xmp_file(media) {
        bail!(
            "„{}“ ist selbst eine XMP-Datei und kann keine Sidecar bekommen",
            media.display()
        );
    }
    let owner = extension_key(media);
    let lower = sidecar_path(media);
    let primary = variants(lower.clone())
        .into_iter()
        .find(|p| p.is_file())
        .unwrap_or(lower);
    if primary.is_file() {
        let text = read_text(&primary)?;
        update_file(&primary, Some(&text), true, data, &owner)?;
    } else {
        let seed = extract_embedded_packet(media)
            .ok()
            .flatten()
            .filter(|packet| merge_impl(Some(packet), data, None, Some(&owner)).is_ok());
        update_file(&primary, seed.as_deref(), false, data, &owner)?;
    }

    let mut updated = vec![primary];
    for dt in variants(darktable_sidecar_path(media)) {
        if dt == media || !dt.is_file() || updated.iter().any(|u| *u == dt || same_file(u, &dt)) {
            continue;
        }
        // Best effort: Eine kaputte, fremde oder schreibgeschützte darktable-Datei wird nicht
        // angefasst, verhindert aber nicht das Speichern (die eigene Sidecar ist maßgeblich und jünger).
        let Ok(text) = read_text(&dt) else { continue };
        let _ = update_file(&dt, Some(&text), true, data, &owner);
        updated.push(dt);
    }
    Ok(())
}

/// Parst ein XMP-Paket (Sidecar-Inhalt oder eingebettetes Paket).
pub fn parse(xml: &str) -> Result<XmpData> {
    let nodes = parse_document(xml)?;
    extract(&nodes)
}

/// Führt `data` in ein vorhandenes XMP-Dokument ein (oder erzeugt ein neues) und gibt das Ergebnis zurück.
pub fn merge(existing: Option<&str>, data: &XmpData) -> Result<String> {
    merge_impl(existing, data, None, None)
}

/// Liefert das eingebettete XMP-Paket einer Bilddatei als Text.
pub fn extract_embedded_packet(media: &Path) -> Result<Option<String>> {
    let file = match fs::File::open(media) {
        Ok(f) => f,
        Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(None),
        Err(e) => {
            return Err(e)
                .with_context(|| format!("„{}“ konnte nicht geöffnet werden", media.display()))
        }
    };
    let mut reader = io::BufReader::new(file);
    match embedded_packet(&mut reader) {
        Ok(Some(bytes)) => Ok(Some(decode_packet(&bytes))),
        Ok(None) => Ok(None),
        Err(e)
            if e.kind() == io::ErrorKind::UnexpectedEof
                || e.kind() == io::ErrorKind::InvalidData
                || e.kind() == io::ErrorKind::InvalidInput =>
        {
            Ok(None)
        }
        Err(e) => {
            Err(e).with_context(|| format!("„{}“ konnte nicht gelesen werden", media.display()))
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Dateizugriff
// ---------------------------------------------------------------------------------------------

fn read_text(path: &Path) -> Result<String> {
    let cannot_read = || format!("XMP-Datei „{}“ konnte nicht gelesen werden", path.display());
    let file = fs::File::open(path).with_context(cannot_read)?;
    let mut bytes = Vec::new();
    // `take` statt Größenprüfung vorab: schützt auch vor Dateien, die während des Lesens wachsen.
    file.take(MAX_SIDECAR + 1)
        .read_to_end(&mut bytes)
        .with_context(cannot_read)?;
    if bytes.len() as u64 > MAX_SIDECAR {
        bail!(
            "XMP-Datei „{}“ ist zu groß (über {} MB) und wird ignoriert",
            path.display(),
            MAX_SIDECAR / (1024 * 1024)
        );
    }
    decode_text(&bytes).with_context(|| {
        format!(
            "XMP-Datei „{}“ hat eine ungültige Zeichenkodierung",
            path.display()
        )
    })
}

fn decode_utf16(bytes: &[u8], little_endian: bool) -> Result<String> {
    let units: Vec<u16> = bytes
        .as_chunks::<2>()
        .0
        .iter()
        .map(|c| {
            if little_endian {
                u16::from_le_bytes([c[0], c[1]])
            } else {
                u16::from_be_bytes([c[0], c[1]])
            }
        })
        .collect();
    String::from_utf16(&units).map_err(|_| anyhow!("ungültiges UTF-16"))
}

fn decode_text(bytes: &[u8]) -> Result<String> {
    if let Some(rest) = bytes.strip_prefix(&[0xEF, 0xBB, 0xBF]) {
        return String::from_utf8(rest.to_vec()).map_err(|_| anyhow!("ungültiges UTF-8"));
    }
    if let Some(rest) = bytes.strip_prefix(&[0xFF, 0xFE]) {
        return decode_utf16(rest, true);
    }
    if let Some(rest) = bytes.strip_prefix(&[0xFE, 0xFF]) {
        return decode_utf16(rest, false);
    }
    String::from_utf8(bytes.to_vec()).map_err(|_| anyhow!("ungültiges UTF-8"))
}

fn decode_packet(bytes: &[u8]) -> String {
    decode_text(bytes).unwrap_or_else(|_| String::from_utf8_lossy(bytes).into_owned())
}

/// Führt `data` in `base` ein und schreibt nach `path`, falls sich etwas ändert.
fn update_file(path: &Path, base: Option<&str>, existed: bool, data: &XmpData, owner: &str) -> Result<bool> {
    let not_overwritten = || {
        format!(
            "XMP-Datei „{}“ ist beschädigt und wird nicht überschrieben",
            path.display()
        )
    };
    let merged = merge_impl(base, data, None, Some(owner)).with_context(not_overwritten)?;
    if existed {
        if let Some(text) = base {
            let canonical = merge_canonical(text)?;
            if canonical == merged {
                return Ok(false);
            }
        }
    }
    let now = chrono::Local::now()
        .format("%Y-%m-%dT%H:%M:%S%:z")
        .to_string();
    let stamped = merge_impl(base, data, Some(&now), Some(owner)).with_context(not_overwritten)?;
    // Schreibgeschützte Sidecars respektieren (unter Windows würde `rename` ohnehin scheitern,
    // unter Linux würde es den Schutz stillschweigend aushebeln).
    if fs::metadata(path).is_ok_and(|m| m.permissions().readonly()) {
        bail!(
            "XMP-Datei „{}“ ist schreibgeschützt und wird nicht geändert",
            path.display()
        );
    }
    write_atomic(path, stamped.as_bytes()).with_context(|| {
        format!(
            "XMP-Datei „{}“ konnte nicht geschrieben werden",
            path.display()
        )
    })?;
    Ok(true)
}

/// Serialisierung eines unveränderten Dokuments (zum Vergleich mit dem Merge-Ergebnis).
fn merge_canonical(text: &str) -> Result<String> {
    let mut out = serialize(&normalized(parse_document(text)?));
    if !out.ends_with('\n') {
        out.push('\n');
    }
    Ok(out)
}

/// Atomar schreiben: temporäre Datei im selben Ordner, `fsync`, dann `rename` über das Ziel.
/// Ist das Ziel ein Symlink, wird die verlinkte Datei ersetzt (der Link bleibt erhalten).
fn write_atomic(path: &Path, content: &[u8]) -> io::Result<()> {
    static COUNTER: AtomicU64 = AtomicU64::new(0);
    let resolved;
    let path = if fs::symlink_metadata(path).is_ok_and(|m| m.file_type().is_symlink()) {
        match fs::canonicalize(path) {
            Ok(target) => {
                resolved = target;
                resolved.as_path()
            }
            Err(_) => path,
        }
    } else {
        path
    };
    let dir = match path.parent() {
        Some(d) if !d.as_os_str().is_empty() => d.to_path_buf(),
        _ => PathBuf::from("."),
    };
    // Kurzer Präfix des Namens: Der Temp-Name darf die 255-Byte-Grenze nicht überschreiten.
    let name: String = path
        .file_name()
        .map(|n| n.to_string_lossy().chars().take(40).collect())
        .unwrap_or_else(|| "sidecar".to_owned());
    let tmp = dir.join(format!(
        ".{name}.{}-{}.tmp",
        std::process::id(),
        COUNTER.fetch_add(1, Ordering::Relaxed)
    ));
    let result = (|| {
        let mut file = fs::OpenOptions::new()
            .write(true)
            .create_new(true)
            .open(&tmp)?;
        io::Write::write_all(&mut file, content)?;
        file.sync_all()?;
        drop(file);
        if let Ok(meta) = fs::metadata(path) {
            let _ = fs::set_permissions(&tmp, meta.permissions());
        }
        rename_replacing(&tmp, path)
    })();
    if result.is_err() {
        let _ = fs::remove_file(&tmp);
    }
    result
}

/// `rename` über ein vorhandenes Ziel. Unter Windows scheitert das kurzzeitig, solange ein anderes
/// Programm (Virenscanner, Indexdienst, Lightroom) die Zieldatei ohne `FILE_SHARE_DELETE` offen hält –
/// dann einige Male kurz warten und erneut versuchen.
fn rename_replacing(from: &Path, to: &Path) -> io::Result<()> {
    let attempts = if cfg!(windows) { 10 } else { 1 };
    let mut attempt = 1;
    loop {
        match fs::rename(from, to) {
            Err(e) if attempt < attempts && e.kind() == io::ErrorKind::PermissionDenied => {
                std::thread::sleep(std::time::Duration::from_millis(50 * attempt));
                attempt += 1;
            }
            other => return other,
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Eingebettetes XMP
// ---------------------------------------------------------------------------------------------

fn read_u16_be<R: Read>(r: &mut R) -> io::Result<u16> {
    let mut b = [0; 2];
    r.read_exact(&mut b)?;
    Ok(u16::from_be_bytes(b))
}

fn read_u32_be<R: Read>(r: &mut R) -> io::Result<u32> {
    let mut b = [0; 4];
    r.read_exact(&mut b)?;
    Ok(u32::from_be_bytes(b))
}

fn read_vec<R: Read>(r: &mut R, len: u64) -> io::Result<Vec<u8>> {
    if len > MAX_PACKET {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "Segment zu groß",
        ));
    }
    let mut buf = vec![0; len as usize];
    r.read_exact(&mut buf)?;
    Ok(buf)
}

fn skip<S: Seek>(r: &mut S, len: u64) -> io::Result<()> {
    let len = i64::try_from(len).map_err(|_| io::Error::from(io::ErrorKind::InvalidData))?;
    r.seek(SeekFrom::Current(len)).map(|_| ())
}

fn embedded_packet<R: Read + Seek>(r: &mut R) -> io::Result<Option<Vec<u8>>> {
    let mut magic = [0u8; 12];
    let mut filled = 0;
    while filled < magic.len() {
        let n = r.read(&mut magic[filled..])?;
        if n == 0 {
            break;
        }
        filled += n;
    }
    let magic = &magic[..filled];
    r.seek(SeekFrom::Start(0))?;
    if magic.starts_with(&[0xFF, 0xD8]) {
        jpeg_packet(r)
    } else if magic.starts_with(b"\x89PNG\r\n\x1a\n") {
        png_packet(r)
    } else if magic.len() >= 12 && &magic[..4] == b"RIFF" && &magic[8..12] == b"WEBP" {
        webp_packet(r)
    } else if magic.starts_with(b"II") || magic.starts_with(b"MM") {
        tiff_packet(r)
    } else {
        Ok(None)
    }
}

fn jpeg_packet<R: Read + Seek>(r: &mut R) -> io::Result<Option<Vec<u8>>> {
    r.seek(SeekFrom::Start(2))?;
    loop {
        let mut byte = [0u8; 1];
        r.read_exact(&mut byte)?;
        if byte[0] != 0xFF {
            return Ok(None); // Kein gültiger Marker – Struktur unbekannt.
        }
        let mut marker = 0xFF;
        while marker == 0xFF {
            r.read_exact(&mut byte)?;
            marker = byte[0];
        }
        match marker {
            0x01 | 0xD0..=0xD8 => continue,
            0xD9 | 0xDA => return Ok(None), // EOI / Start of Scan: keine Metadaten mehr
            _ => {}
        }
        let len = read_u16_be(r)?;
        if len < 2 {
            return Ok(None);
        }
        let payload = u64::from(len - 2);
        if marker == 0xE1 && payload >= JPEG_XMP_SIGNATURE.len() as u64 {
            let mut sig = vec![0u8; JPEG_XMP_SIGNATURE.len()];
            r.read_exact(&mut sig)?;
            let rest = payload - sig.len() as u64;
            if sig == JPEG_XMP_SIGNATURE {
                return read_vec(r, rest).map(Some);
            }
            skip(r, rest)?;
        } else {
            skip(r, payload)?;
        }
    }
}

fn png_packet<R: Read + Seek>(r: &mut R) -> io::Result<Option<Vec<u8>>> {
    r.seek(SeekFrom::Start(8))?;
    loop {
        let len = u64::from(read_u32_be(r)?);
        let mut kind = [0u8; 4];
        r.read_exact(&mut kind)?;
        match &kind {
            b"IEND" => return Ok(None),
            b"iTXt" if len > MAX_PACKET => skip(r, len + 4)?, // fremder Riesen-Text, kein XMP
            b"iTXt" => {
                let chunk = read_vec(r, len)?;
                skip(r, 4)?; // CRC
                if let Some(text) = png_itxt_xmp(&chunk) {
                    return Ok(Some(text.to_vec()));
                }
            }
            _ => skip(r, len + 4)?,
        }
    }
}

/// iTXt: Schlüssel\0 Kompression Methode Sprache\0 Übersetzung\0 Text (nur unkomprimiert, wie von XMP vorgeschrieben).
fn png_itxt_xmp(chunk: &[u8]) -> Option<&[u8]> {
    let keyword_end = chunk.iter().position(|&b| b == 0)?;
    if &chunk[..keyword_end] != b"XML:com.adobe.xmp" {
        return None;
    }
    let rest = chunk.get(keyword_end + 1..)?;
    let (&compressed, rest) = rest.split_first()?;
    if compressed != 0 {
        return None;
    }
    let rest = rest.get(1..)?;
    let lang_end = rest.iter().position(|&b| b == 0)?;
    let rest = rest.get(lang_end + 1..)?;
    let translated_end = rest.iter().position(|&b| b == 0)?;
    rest.get(translated_end + 1..)
}

fn webp_packet<R: Read + Seek>(r: &mut R) -> io::Result<Option<Vec<u8>>> {
    r.seek(SeekFrom::Start(12))?;
    loop {
        let mut kind = [0u8; 4];
        r.read_exact(&mut kind)?;
        let mut size = [0u8; 4];
        r.read_exact(&mut size)?;
        let size = u64::from(u32::from_le_bytes(size));
        if &kind == b"XMP " {
            return read_vec(r, size).map(Some);
        }
        skip(r, size + (size & 1))?;
    }
}

fn tiff_packet<R: Read + Seek>(r: &mut R) -> io::Result<Option<Vec<u8>>> {
    let mut header = [0u8; 8];
    r.read_exact(&mut header)?;
    let little = &header[..2] == b"II";
    let u16_at = |b: &[u8]| {
        if little {
            u16::from_le_bytes([b[0], b[1]])
        } else {
            u16::from_be_bytes([b[0], b[1]])
        }
    };
    let u32_at = |b: &[u8]| {
        if little {
            u32::from_le_bytes([b[0], b[1], b[2], b[3]])
        } else {
            u32::from_be_bytes([b[0], b[1], b[2], b[3]])
        }
    };
    // 42 = TIFF, 0x4F52/0x5352 = Olympus ORF, 0x55 = Panasonic RW2. BigTIFF (43) wird nicht unterstützt.
    if !matches!(u16_at(&header[2..4]), 42 | 0x4F52 | 0x5352 | 0x55) {
        return Ok(None);
    }
    let ifd = u32_at(&header[4..8]);
    r.seek(SeekFrom::Start(u64::from(ifd)))?;
    let mut count = [0u8; 2];
    r.read_exact(&mut count)?;
    let count = u16_at(&count);
    let entries = read_vec(r, u64::from(count) * 12)?;
    for entry in entries.as_chunks::<12>().0 {
        if u16_at(&entry[0..2]) != 700 {
            continue;
        }
        let len = u64::from(u32_at(&entry[4..8]));
        if len <= 4 {
            return Ok(Some(entry[8..8 + len as usize].to_vec()));
        }
        r.seek(SeekFrom::Start(u64::from(u32_at(&entry[8..12]))))?;
        return read_vec(r, len).map(Some);
    }
    Ok(None)
}

// ---------------------------------------------------------------------------------------------
// Minimaler, verlustarmer XML-Baum (Rohtext bleibt escaped gespeichert)
// ---------------------------------------------------------------------------------------------

#[derive(Debug, Clone, PartialEq)]
enum Node {
    Element(Element),
    /// Escapeter Rohtext (inkl. Entity-Referenzen).
    Text(String),
    CData(String),
    Comment(String),
    /// Verarbeitungsanweisung oder XML-Deklaration (Inhalt zwischen `<?` und `?>`).
    Pi(String),
    DocType(String),
}

#[derive(Debug, Clone, PartialEq, Default)]
struct Element {
    qname: String,
    ns: String,
    local: String,
    attrs: Vec<Attr>,
    children: Vec<Node>,
}

#[derive(Debug, Clone, PartialEq)]
struct Attr {
    qname: String,
    ns: String,
    local: String,
    /// Escapeter Rohwert.
    raw: String,
    /// Leerraum vor dem Attribut (Originalformatierung, z. B. ein Attribut pro Zeile).
    sep: String,
}

impl Attr {
    fn is_xmlns(&self) -> bool {
        self.ns == NS_XMLNS
    }
    fn value(&self) -> String {
        unescape(&self.raw)
    }
}

impl Element {
    fn new(qname: String, ns: &str) -> Self {
        let local = qname.rsplit(':').next().unwrap_or_default().to_owned();
        Element {
            qname,
            ns: ns.to_owned(),
            local,
            attrs: Vec::new(),
            children: Vec::new(),
        }
    }

    fn is(&self, ns: &str, local: &str) -> bool {
        self.ns == ns && self.local == local
    }

    fn attr(&self, ns: &str, local: &str) -> Option<&Attr> {
        self.attrs
            .iter()
            .find(|a| a.ns == ns && a.local == local && !a.is_xmlns())
    }

    fn elements(&self) -> impl Iterator<Item = &Element> {
        self.children.iter().filter_map(|n| match n {
            Node::Element(e) => Some(e),
            _ => None,
        })
    }

    fn child(&self, ns: &str, local: &str) -> Option<&Element> {
        self.elements().find(|e| e.is(ns, local))
    }

    /// Unescapeter Textinhalt (Text + CDATA, ohne Kindelemente), Zeilenenden normalisiert.
    fn text(&self) -> String {
        let mut out = String::new();
        for node in &self.children {
            match node {
                Node::Text(t) => out.push_str(&unescape(t)),
                Node::CData(c) => out.push_str(c),
                _ => {}
            }
        }
        out.replace("\r\n", "\n")
    }

    /// Trenner für neue Attribute: wie das letzte vorhandene, sonst ein Leerzeichen.
    fn attr_sep(&self) -> String {
        self.attrs
            .last()
            .map(|a| a.sep.clone())
            .unwrap_or_else(|| " ".to_owned())
    }

    fn push_attr(&mut self, qname: String, ns: &str, raw: String) {
        let local = qname.rsplit(':').next().unwrap_or_default().to_owned();
        let sep = self.attr_sep();
        self.attrs.push(Attr {
            qname,
            ns: ns.to_owned(),
            local,
            raw,
            sep,
        });
    }
}

fn is_whitespace_text(node: &Node) -> bool {
    matches!(node, Node::Text(t) if t.chars().all(char::is_whitespace))
}

fn lookup_ns(prefix: &str, own: &[(String, String)], scopes: &[Vec<(String, String)>]) -> String {
    if prefix == "xml" {
        return NS_XML.to_owned();
    }
    if prefix == "xmlns" {
        return NS_XMLNS.to_owned();
    }
    own.iter()
        .rev()
        .chain(scopes.iter().rev().flat_map(|s| s.iter().rev()))
        .find(|(p, _)| p == prefix)
        .map(|(_, uri)| uri.clone())
        .unwrap_or_default()
}

type Scope = Vec<(String, String)>;

/// Leerraum vor jedem Attribut aus dem (bereits validierten) Rohtext der Attributliste.
fn attribute_separators(raw: &str) -> Vec<String> {
    let mut out = Vec::new();
    let mut rest = raw;
    loop {
        let trimmed = rest.trim_start();
        let sep = &rest[..rest.len() - trimmed.len()];
        if trimmed.is_empty() || trimmed.starts_with('/') {
            break;
        }
        out.push(if sep.is_empty() {
            " ".to_owned()
        } else {
            sep.to_owned()
        });
        // Schlüssel, '=', Leerraum, Anführungszeichen, Wert, Anführungszeichen
        let Some(eq) = trimmed.find('=') else { break };
        let after = trimmed[eq + 1..].trim_start();
        let Some(quote) = after.chars().next().filter(|c| *c == '"' || *c == '\'') else {
            break;
        };
        let Some(end) = after[1..].find(quote) else {
            break;
        };
        rest = &after[end + 2..];
    }
    out
}

fn make_element(start: &BytesStart, scopes: &[Scope]) -> Result<(Element, Scope)> {
    let qname = start.name().into_inner().to_owned();
    let separators = attribute_separators(start.attributes_raw());
    let mut raw_attrs = Vec::new();
    for attr in start.attributes() {
        let attr = attr.map_err(|e| anyhow!("ungültiges Attribut in <{qname}>: {e}"))?;
        raw_attrs.push((
            attr.key.into_inner().to_owned(),
            sanitize_attr_raw(&attr.value),
        ));
    }
    let mut scope = Vec::new();
    for (key, value) in &raw_attrs {
        if key == "xmlns" {
            scope.push((String::new(), unescape(value)));
        } else if let Some(prefix) = key.strip_prefix("xmlns:") {
            scope.push((prefix.to_owned(), unescape(value)));
        }
    }
    let (prefix, local) = qname.split_once(':').unwrap_or(("", &qname));
    let mut element = Element {
        ns: lookup_ns(prefix, &scope, scopes),
        local: local.to_owned(),
        qname: qname.clone(),
        attrs: Vec::with_capacity(raw_attrs.len()),
        children: Vec::new(),
    };
    for (index, (key, raw)) in raw_attrs.into_iter().enumerate() {
        let sep = separators
            .get(index)
            .cloned()
            .unwrap_or_else(|| " ".to_owned());
        let (ns, local) = if key == "xmlns" {
            (NS_XMLNS.to_owned(), String::new())
        } else if let Some((prefix, local)) = key.split_once(':') {
            (lookup_ns(prefix, &scope, scopes), local.to_owned())
        } else {
            (String::new(), key.clone())
        };
        element.attrs.push(Attr {
            qname: key,
            ns,
            local,
            raw,
            sep,
        });
    }
    Ok((element, scope))
}

fn push_node(stack: &mut [Element], top: &mut Vec<Node>, node: Node) {
    let list = match stack.last_mut() {
        Some(parent) => &mut parent.children,
        None => top,
    };
    if let (Node::Text(new), Some(Node::Text(last))) = (&node, list.last_mut()) {
        last.push_str(new);
        return;
    }
    list.push(node);
}

fn parse_document(xml: &str) -> Result<Vec<Node>> {
    let xml = xml.trim_start_matches('\u{feff}');
    let mut reader = Reader::from_str(xml);
    reader.config_mut().allow_dangling_amp = true;
    let mut top = Vec::new();
    let mut stack: Vec<Element> = Vec::new();
    let mut scopes: Vec<Scope> = Vec::new();
    loop {
        let event = reader
            .read_event()
            .map_err(|e| anyhow!("XML-Fehler an Position {}: {e}", reader.error_position()))?;
        match event {
            Event::Start(e) => {
                if stack.len() >= MAX_DEPTH {
                    bail!("XML-Dokument ist zu tief verschachtelt (mehr als {MAX_DEPTH} Ebenen)");
                }
                let (element, scope) = make_element(&e, &scopes)?;
                scopes.push(scope);
                stack.push(element);
            }
            Event::Empty(e) => {
                let (element, _) = make_element(&e, &scopes)?;
                push_node(&mut stack, &mut top, Node::Element(element));
            }
            Event::End(_) => {
                let element = stack
                    .pop()
                    .ok_or_else(|| anyhow!("unerwartetes schließendes Tag"))?;
                scopes.pop();
                push_node(&mut stack, &mut top, Node::Element(element));
            }
            // Text-Ereignisse enthalten nie Referenzen (die kommen als `GeneralRef`); ein `&` ist hier
            // also immer ein loses `&` (allow_dangling_amp) und wird für wohlgeformte Ausgabe escaped.
            Event::Text(t) => push_node(&mut stack, &mut top, Node::Text(t.replace('&', "&amp;"))),
            Event::GeneralRef(r) => {
                push_node(&mut stack, &mut top, Node::Text(format!("&{};", &*r)))
            }
            Event::CData(c) => push_node(&mut stack, &mut top, Node::CData(c.to_string())),
            Event::Comment(c) => push_node(&mut stack, &mut top, Node::Comment(c.to_string())),
            Event::Decl(d) => push_node(&mut stack, &mut top, Node::Pi(d.to_string())),
            Event::PI(p) => push_node(&mut stack, &mut top, Node::Pi(p.to_string())),
            Event::DocType(d) => push_node(&mut stack, &mut top, Node::DocType(d.to_string())),
            Event::Eof => break,
        }
    }
    if let Some(open) = stack.last() {
        bail!(
            "XML-Dokument ist unvollständig (<{}> nicht geschlossen)",
            open.qname
        );
    }
    Ok(top)
}

fn serialize(nodes: &[Node]) -> String {
    let mut out = String::new();
    for node in nodes {
        write_node(node, &mut out);
    }
    out
}

fn write_node(node: &Node, out: &mut String) {
    match node {
        Node::Element(e) => {
            out.push('<');
            out.push_str(&e.qname);
            for a in &e.attrs {
                out.push_str(&a.sep);
                out.push_str(&a.qname);
                out.push_str("=\"");
                out.push_str(&a.raw.replace('"', "&quot;"));
                out.push('"');
            }
            if e.children.is_empty() {
                out.push_str("/>");
            } else {
                out.push('>');
                for child in &e.children {
                    write_node(child, out);
                }
                out.push_str("</");
                out.push_str(&e.qname);
                out.push('>');
            }
        }
        Node::Text(t) => out.push_str(t),
        Node::CData(c) => {
            out.push_str("<![CDATA[");
            out.push_str(c);
            out.push_str("]]>");
        }
        Node::Comment(c) => {
            out.push_str("<!--");
            out.push_str(c);
            out.push_str("-->");
        }
        Node::Pi(p) => {
            out.push_str("<?");
            out.push_str(p);
            out.push_str("?>");
        }
        Node::DocType(d) => {
            out.push_str("<!DOCTYPE ");
            out.push_str(d);
            out.push('>');
        }
    }
}

/// Länge einer gültigen Referenz (`&name;`, `&#123;`, `&#x1F;`) am Anfang von `s` (beginnt mit `&`).
fn reference_len(s: &str) -> Option<usize> {
    let end = s.bytes().take(MAX_REF_LEN + 2).position(|b| b == b';')?;
    let name = &s[1..end];
    let valid = if let Some(hex) = name.strip_prefix("#x") {
        !hex.is_empty() && hex.bytes().all(|b| b.is_ascii_hexdigit())
    } else if let Some(dec) = name.strip_prefix('#') {
        !dec.is_empty() && dec.bytes().all(|b| b.is_ascii_digit())
    } else {
        name.chars()
            .next()
            .is_some_and(|c| c.is_alphabetic() || c == '_' || c == ':')
            && name
                .chars()
                .all(|c| c.is_alphanumeric() || matches!(c, '_' | ':' | '-' | '.'))
    };
    valid.then_some(end + 1)
}

/// Längster Referenzname, der beachtet wird (`&#x10FFFF;` hat 8 Zeichen zwischen `&` und `;`).
const MAX_REF_LEN: usize = 32;

/// Roher Attributwert für die Ausgabe: lose `&` und `<` (von nachsichtigen Parsern akzeptiert) escapen.
fn sanitize_attr_raw(raw: &str) -> String {
    if !raw.contains(['&', '<']) {
        return raw.to_owned();
    }
    let mut out = String::with_capacity(raw.len() + 8);
    let mut rest = raw;
    while let Some(pos) = rest.find(['&', '<']) {
        out.push_str(&rest[..pos]);
        rest = &rest[pos..];
        if rest.starts_with('<') {
            out.push_str("&lt;");
            rest = &rest[1..];
        } else if let Some(len) = reference_len(rest) {
            out.push_str(&rest[..len]);
            rest = &rest[len..];
        } else {
            out.push_str("&amp;");
            rest = &rest[1..];
        }
    }
    out.push_str(rest);
    out
}

fn is_xml_char(c: char) -> bool {
    matches!(c, '\t' | '\n' | '\r' | '\u{20}'..='\u{D7FF}' | '\u{E000}'..='\u{FFFD}' | '\u{10000}'..='\u{10FFFF}')
}

fn escape_text(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    for c in s.chars().filter(|&c| is_xml_char(c)) {
        match c {
            '&' => out.push_str("&amp;"),
            '<' => out.push_str("&lt;"),
            '>' => out.push_str("&gt;"),
            '\r' => out.push_str("&#xD;"),
            _ => out.push(c),
        }
    }
    out
}

fn escape_attr(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    for c in s.chars().filter(|&c| is_xml_char(c)) {
        match c {
            '&' => out.push_str("&amp;"),
            '<' => out.push_str("&lt;"),
            '>' => out.push_str("&gt;"),
            '"' => out.push_str("&quot;"),
            '\t' => out.push_str("&#x9;"),
            '\n' => out.push_str("&#xA;"),
            '\r' => out.push_str("&#xD;"),
            _ => out.push(c),
        }
    }
    out
}

fn unescape(raw: &str) -> String {
    if !raw.contains('&') {
        return raw.to_owned();
    }
    let mut out = String::with_capacity(raw.len());
    let mut rest = raw;
    while let Some(pos) = rest.find('&') {
        out.push_str(&rest[..pos]);
        rest = &rest[pos..];
        // Nur ein kurzes Fenster nach `;` durchsuchen (sonst quadratisch bei vielen losen `&`).
        let decoded = rest[1..]
            .bytes()
            .take(MAX_REF_LEN + 1)
            .position(|b| b == b';')
            .and_then(|end| {
                let name = &rest[1..=end];
                let c = match name {
                    "lt" => Some('<'),
                    "gt" => Some('>'),
                    "amp" => Some('&'),
                    "apos" => Some('\''),
                    "quot" => Some('"'),
                    _ => {
                        if let Some(hex) =
                            name.strip_prefix("#x").or_else(|| name.strip_prefix("#X"))
                        {
                            u32::from_str_radix(hex, 16).ok().and_then(char::from_u32)
                        } else if let Some(dec) = name.strip_prefix('#') {
                            dec.parse::<u32>().ok().and_then(char::from_u32)
                        } else {
                            None
                        }
                    }
                };
                c.map(|c| (c, end + 2))
            });
        match decoded {
            Some((c, consumed)) => {
                out.push(c);
                rest = &rest[consumed..];
            }
            None => {
                out.push('&');
                rest = &rest[1..];
            }
        }
    }
    out.push_str(rest);
    out
}

// ---------------------------------------------------------------------------------------------
// Navigation
// ---------------------------------------------------------------------------------------------

fn find_path(nodes: &[Node], ns: &str, local: &str) -> Option<Vec<usize>> {
    for (i, node) in nodes.iter().enumerate() {
        if let Node::Element(e) = node {
            if e.is(ns, local) {
                return Some(vec![i]);
            }
            if let Some(mut sub) = find_path(&e.children, ns, local) {
                sub.insert(0, i);
                return Some(sub);
            }
        }
    }
    None
}

fn element_at<'a>(nodes: &'a [Node], path: &[usize]) -> Option<&'a Element> {
    let (first, rest) = path.split_first()?;
    match nodes.get(*first)? {
        Node::Element(e) if rest.is_empty() => Some(e),
        Node::Element(e) => element_at(&e.children, rest),
        _ => None,
    }
}

fn element_at_mut<'a>(nodes: &'a mut [Node], path: &[usize]) -> Option<&'a mut Element> {
    let (first, rest) = path.split_first()?;
    match nodes.get_mut(*first)? {
        Node::Element(e) => {
            if rest.is_empty() {
                Some(e)
            } else {
                element_at_mut(&mut e.children, rest)
            }
        }
        _ => None,
    }
}

/// Pfade aller `rdf:Description`-Kinder von `rdf:RDF`.
fn description_paths(nodes: &[Node], rdf: &[usize]) -> Vec<Vec<usize>> {
    let Some(rdf_el) = element_at(nodes, rdf) else {
        return Vec::new();
    };
    rdf_el
        .children
        .iter()
        .enumerate()
        .filter(|(_, n)| matches!(n, Node::Element(e) if e.is(NS_RDF, "Description")))
        .map(|(i, _)| {
            let mut p = rdf.to_vec();
            p.push(i);
            p
        })
        .collect()
}

/// Einrückung eines Elements (Leerraum nach dem letzten Zeilenumbruch des vorherigen Textknotens).
fn indent_of(nodes: &[Node], path: &[usize]) -> String {
    let Some((&last, parent)) = path.split_last() else {
        return String::new();
    };
    let siblings = if parent.is_empty() {
        nodes
    } else {
        match element_at(nodes, parent) {
            Some(e) => &e.children,
            None => return String::new(),
        }
    };
    match last.checked_sub(1).and_then(|i| siblings.get(i)) {
        Some(Node::Text(t)) if t.chars().all(char::is_whitespace) => {
            t.rsplit('\n').next().unwrap_or_default().to_owned()
        }
        _ => String::new(),
    }
}

/// (Einrückung der Kinder, Einrückungsschritt)
fn child_indent(element: &Element, own_indent: &str) -> (String, String) {
    if let Some(Node::Text(t)) = element.children.first() {
        if t.contains('\n') && t.chars().all(char::is_whitespace) {
            let child = t.rsplit('\n').next().unwrap_or_default().to_owned();
            let unit = child
                .strip_prefix(own_indent)
                .filter(|u| !u.is_empty())
                .unwrap_or(" ")
                .to_owned();
            return (child, unit);
        }
    }
    (format!("{own_indent} "), " ".to_owned())
}

fn append_child(parent: &mut Element, child: Element, own_indent: &str, child_indent: &str) {
    let trailing_ws = matches!(parent.children.last(),
        Some(Node::Text(t)) if t.contains('\n') && t.chars().all(char::is_whitespace));
    if trailing_ws {
        let at = parent.children.len() - 1;
        parent.children.insert(at, Node::Element(child));
        parent
            .children
            .insert(at, Node::Text(format!("\n{child_indent}")));
    } else {
        parent
            .children
            .push(Node::Text(format!("\n{child_indent}")));
        parent.children.push(Node::Element(child));
        parent.children.push(Node::Text(format!("\n{own_indent}")));
    }
}

fn remove_child(parent: &mut Element, index: usize) {
    parent.children.remove(index);
    if index > 0 && is_whitespace_text(&parent.children[index - 1]) {
        parent.children.remove(index - 1);
    }
    if parent.children.iter().all(is_whitespace_text) {
        parent.children.clear();
    }
}

// ---------------------------------------------------------------------------------------------
// Eigenschaften lesen
// ---------------------------------------------------------------------------------------------

enum Prop<'a> {
    Attr(&'a Attr),
    Elem(&'a Element),
}

fn find_prop<'a>(descs: &[&'a Element], ns: &str, local: &str) -> Option<Prop<'a>> {
    for desc in descs {
        if let Some(a) = desc.attr(ns, local) {
            return Some(Prop::Attr(a));
        }
        if let Some(e) = desc.child(ns, local) {
            return Some(Prop::Elem(e));
        }
    }
    None
}

fn container(element: &Element) -> Option<&Element> {
    element
        .elements()
        .find(|e| e.ns == NS_RDF && matches!(e.local.as_str(), "Bag" | "Seq" | "Alt"))
}

/// Wert eines Elements mit einfachem Inhalt (auch `rdf:resource`/`rdf:value`-Formen).
fn element_value(element: &Element) -> String {
    if let Some(a) = element
        .attr(NS_RDF, "resource")
        .or_else(|| element.attr(NS_RDF, "value"))
    {
        return a.value().trim().to_owned();
    }
    if let Some(v) = element.child(NS_RDF, "value") {
        return v.text().trim().to_owned();
    }
    if let Some(v) = element
        .child(NS_RDF, "Description")
        .and_then(|d| d.child(NS_RDF, "value"))
    {
        return v.text().trim().to_owned();
    }
    element.text().trim().to_owned()
}

fn prop_text(prop: &Prop) -> Option<String> {
    let value = match prop {
        Prop::Attr(a) => a.value().trim().to_owned(),
        Prop::Elem(e) => element_value(e),
    };
    (!value.is_empty()).then_some(value)
}

type Entry = (Option<String>, String);

/// Einträge einer Bag/Seq/Alt (mit Sprachangabe).
fn prop_entries(prop: &Prop) -> Vec<Entry> {
    match prop {
        Prop::Attr(_) => prop_text(prop).map(|v| vec![(None, v)]).unwrap_or_default(),
        Prop::Elem(e) => match container(e) {
            Some(c) => c
                .elements()
                .filter(|li| li.is(NS_RDF, "li"))
                .map(|li| (li.attr(NS_XML, "lang").map(Attr::value), element_value(li)))
                .filter(|(_, v)| !v.is_empty())
                .collect(),
            None => prop_text(prop).map(|v| vec![(None, v)]).unwrap_or_default(),
        },
    }
}

fn prop_items(prop: &Prop) -> Vec<String> {
    prop_entries(prop).into_iter().map(|(_, v)| v).collect()
}

fn is_x_default(lang: &Option<String>) -> bool {
    lang.as_deref()
        .is_some_and(|l| l.eq_ignore_ascii_case("x-default"))
}

fn alt_default(entries: &[Entry]) -> Option<String> {
    entries
        .iter()
        .find(|(lang, _)| is_x_default(lang))
        .or_else(|| entries.first())
        .map(|(_, v)| v.clone())
}

/// Feld einer XMP-Struktur: Attribut oder Kindelement.
fn struct_field(element: &Element, ns: &str, local: &str) -> Option<String> {
    if let Some(a) = element.attr(ns, local) {
        return Some(a.value().trim().to_owned());
    }
    element.child(ns, local).map(element_value)
}

fn collect_region_names(element: &Element, out: &mut Vec<String>) {
    if let Some(name) = struct_field(element, NS_MWG_RS, "Name") {
        let kind = struct_field(element, NS_MWG_RS, "Type");
        if kind
            .as_deref()
            .is_none_or(|k| k.eq_ignore_ascii_case("face"))
            && !name.is_empty()
        {
            out.push(name);
        }
    }
    if let Some(name) = struct_field(element, NS_MP_REG, "PersonDisplayName") {
        if !name.is_empty() {
            out.push(name);
        }
    }
    for child in element.elements() {
        collect_region_names(child, out);
    }
}

fn region_names(descs: &[&Element]) -> Vec<String> {
    let mut names = Vec::new();
    for desc in descs {
        for prop in desc.elements() {
            if prop.is(NS_MWG_RS, "Regions") || prop.is(NS_MP, "RegionInfo") {
                collect_region_names(prop, &mut names);
            }
        }
    }
    dedupe(names)
}

fn dedupe<I: IntoIterator<Item = String>>(items: I) -> Vec<String> {
    let mut seen = std::collections::HashSet::new();
    let mut out = Vec::new();
    for item in items {
        let item = item.trim().to_owned();
        if !item.is_empty() && seen.insert(item.to_lowercase()) {
            out.push(item);
        }
    }
    out
}

fn leaf(entry: &str, separator: char) -> String {
    entry
        .rsplit(separator)
        .next()
        .unwrap_or(entry)
        .trim()
        .to_owned()
}

fn is_favorite_label(label: &str) -> bool {
    ["favorit", "favorite", "favourite"]
        .iter()
        .any(|l| label.trim().eq_ignore_ascii_case(l))
}

fn parse_number(value: &str) -> Option<f64> {
    value.trim().parse::<f64>().ok().filter(|v| v.is_finite())
}

/// `mediasorter:EditsFor`: zu welcher Datei (Endung) die Bearbeitung gehört. Ältere Fassungen schrieben das nicht.
fn edits_owner(nodes: &[Node]) -> Option<String> {
    let rdf = find_path(nodes, NS_RDF, "RDF")?;
    let descs: Vec<&Element> = description_paths(nodes, &rdf).iter().filter_map(|p| element_at(nodes, p)).collect();
    find_prop(&descs, NS_MEDIASORTER, "EditsFor").and_then(|p| prop_text(&p)).filter(|ext| !ext.is_empty())
}

fn extract(nodes: &[Node]) -> Result<XmpData> {
    let rdf = find_path(nodes, NS_RDF, "RDF")
        .ok_or_else(|| anyhow!("kein rdf:RDF-Element gefunden – keine gültigen XMP-Daten"))?;
    let descs: Vec<&Element> = description_paths(nodes, &rdf)
        .iter()
        .filter_map(|p| element_at(nodes, p))
        .collect();

    let rating = if let Some(p) = find_prop(&descs, NS_XMP, "Rating") {
        prop_text(&p)
            .and_then(|v| parse_number(&v))
            .and_then(|v| (v >= 0.0).then(|| v.round().min(5.0) as u8))
    } else {
        find_prop(&descs, NS_MS_PHOTO, "Rating")
            .and_then(|p| prop_text(&p))
            .and_then(|v| parse_number(&v))
            .and_then(|percent| {
                (percent >= 0.0).then_some(match percent {
                    p if p < 1.0 => 0,
                    p if p < 13.0 => 1,
                    p if p < 38.0 => 2,
                    p if p < 63.0 => 3,
                    p if p < 88.0 => 4,
                    _ => 5,
                })
            })
    };

    let persons = match find_prop(&descs, NS_IPTC_EXT, "PersonInImage") {
        Some(p) => dedupe(prop_items(&p)),
        None => region_names(&descs),
    };

    let raw_tags = match find_prop(&descs, NS_DC, "subject") {
        Some(p) => prop_items(&p),
        None => HIERARCHICAL
            .iter()
            .find_map(|(ns, local, _, sep)| {
                find_prop(&descs, ns, local).map(|p| {
                    prop_items(&p)
                        .into_iter()
                        .filter(|e| !e.starts_with("darktable|"))
                        .map(|e| leaf(&e, *sep))
                        .collect::<Vec<_>>()
                })
            })
            .unwrap_or_default(),
    };
    let person_keys: Vec<String> = persons.iter().map(|p| p.to_lowercase()).collect();
    let tags = dedupe(raw_tags)
        .into_iter()
        .filter(|t| !person_keys.contains(&t.to_lowercase()))
        .collect();

    let caption =
        find_prop(&descs, NS_DC, "description").and_then(|p| alt_default(&prop_entries(&p)));

    let favorite = match find_prop(&descs, NS_MEDIASORTER, "Favorite").and_then(|p| prop_text(&p)) {
        Some(v) => Some(matches!(
            v.to_ascii_lowercase().as_str(),
            "true" | "1" | "yes" | "ja"
        )),
        None => find_prop(&descs, NS_XMP, "Label")
            .and_then(|p| prop_text(&p))
            .filter(|l| is_favorite_label(l))
            .map(|_| true),
    };

    let edits = find_prop(&descs, NS_MEDIASORTER, "Edits").and_then(|p| prop_text(&p));

    Ok(XmpData {
        rating,
        tags,
        caption,
        favorite,
        persons,
        edits,
    })
}

// ---------------------------------------------------------------------------------------------
// Zusammenführen / Schreiben
// ---------------------------------------------------------------------------------------------

enum Value {
    Simple(String),
    /// Containerart (`Bag`/`Seq`/`Alt`) und Einträge (Sprache, Klartext).
    Array(&'static str, Vec<Entry>),
}

/// Kontext einer `rdf:Description`: sichtbare Namespaces der Vorfahren und Einrückung.
struct DescCtx {
    path: Vec<usize>,
    outer: Scope,
    indent: String,
    child_indent: String,
    unit: String,
}

impl DescCtx {
    fn new(nodes: &[Node], path: &[usize]) -> Option<Self> {
        let mut outer = Vec::new();
        for depth in 1..path.len() {
            let ancestor = element_at(nodes, &path[..depth])?;
            for a in ancestor.attrs.iter().filter(|a| a.is_xmlns()) {
                outer.push((a.local.clone(), a.value()));
            }
        }
        let desc = element_at(nodes, path)?;
        let indent = indent_of(nodes, path);
        let (child_indent, unit) = child_indent(desc, &indent);
        Some(DescCtx {
            path: path.to_vec(),
            outer,
            indent,
            child_indent,
            unit,
        })
    }

    /// Präfix für `ns` – vorhandene Bindung wiederverwenden, sonst `xmlns:` an der Description ergänzen.
    fn prefix(&self, desc: &mut Element, ns: &str, preferred: &str) -> String {
        let mut visible = self.outer.clone();
        visible.extend(
            desc.attrs
                .iter()
                .filter(|a| a.is_xmlns())
                .map(|a| (a.local.clone(), a.value())),
        );
        let resolve = |prefix: &str| {
            visible
                .iter()
                .rev()
                .find(|(p, _)| p == prefix)
                .map(|(_, u)| u.clone())
        };
        if let Some((prefix, _)) = visible
            .iter()
            .rev()
            .find(|(p, u)| u == ns && !p.is_empty() && resolve(p).as_deref() == Some(ns))
        {
            return prefix.clone();
        }
        let mut candidate = preferred.to_owned();
        let mut n = 1;
        while resolve(&candidate).is_some() || candidate == "xml" {
            candidate = format!("{preferred}{n}");
            n += 1;
        }
        let at = desc
            .attrs
            .iter()
            .rposition(|a| a.is_xmlns() || a.ns == NS_RDF)
            .map(|i| i + 1)
            .unwrap_or(0);
        let sep = match at.checked_sub(1).and_then(|i| desc.attrs.get(i)) {
            Some(previous) => previous.sep.clone(),
            None => desc.attr_sep(),
        };
        desc.attrs.insert(
            at,
            Attr {
                qname: format!("xmlns:{candidate}"),
                ns: NS_XMLNS.to_owned(),
                local: candidate.clone(),
                raw: escape_attr(ns),
                sep,
            },
        );
        candidate
    }
}

fn simple_element(qname: String, ns: &str, value: &str) -> Element {
    let mut element = Element::new(qname, ns);
    if !value.is_empty() {
        element.children.push(Node::Text(escape_text(value)));
    }
    element
}

struct Layout<'a> {
    rdf: &'a str,
    base: &'a str,
    unit: &'a str,
}

fn array_element(qname: String, ns: &str, kind: &str, items: &[Entry], layout: &Layout) -> Element {
    let Layout { rdf, base, unit } = *layout;
    let mut list = Element::new(format!("{rdf}:{kind}"), NS_RDF);
    for (lang, value) in items {
        let mut li = Element::new(format!("{rdf}:li"), NS_RDF);
        if let Some(lang) = lang {
            li.push_attr("xml:lang".to_owned(), NS_XML, escape_attr(lang));
        }
        if !value.is_empty() {
            li.children.push(Node::Text(escape_text(value)));
        }
        list.children
            .push(Node::Text(format!("\n{base}{unit}{unit}")));
        list.children.push(Node::Element(li));
    }
    if !list.children.is_empty() {
        list.children.push(Node::Text(format!("\n{base}{unit}")));
    }
    let mut element = Element::new(qname, ns);
    element.children.push(Node::Text(format!("\n{base}{unit}")));
    element.children.push(Node::Element(list));
    element.children.push(Node::Text(format!("\n{base}")));
    element
}

/// Ein ersetztes Eigenschaftselement behält seine eigenen `xmlns`-Deklarationen – sonst wäre sein
/// Präfix (z. B. `<dc:subject xmlns:dc="…">`) danach ungebunden.
fn keep_namespace_declarations(old: &Element, replacement: &mut Element) {
    replacement.attrs = old.attrs.iter().filter(|a| a.is_xmlns()).cloned().collect();
}

/// Setzt (oder löscht bei `None`) eine Eigenschaft in genau einer Description.
fn set_prop(
    nodes: &mut [Node],
    ctx: &DescCtx,
    ns: &str,
    local: &str,
    preferred: &str,
    value: Option<&Value>,
) {
    let Some(desc) = element_at_mut(nodes, &ctx.path) else {
        return;
    };
    let find_elem = |d: &Element| {
        d.children
            .iter()
            .position(|n| matches!(n, Node::Element(e) if e.is(ns, local)))
    };

    // Doppelte Vorkommen (fehlerhafte Dateien) zuerst bereinigen.
    if let Some(first) = find_elem(desc) {
        while let Some(dup) = desc.children[first + 1..]
            .iter()
            .position(|n| matches!(n, Node::Element(e) if e.is(ns, local)))
        {
            remove_child(desc, first + 1 + dup);
        }
    }

    let attr_idx = desc
        .attrs
        .iter()
        .position(|a| a.ns == ns && a.local == local && !a.is_xmlns());
    let elem_idx = find_elem(desc);
    match value {
        None => {
            if let Some(i) = attr_idx {
                desc.attrs.remove(i);
            }
            if let Some(j) = elem_idx {
                remove_child(desc, j);
            }
        }
        Some(Value::Simple(v)) => {
            if let Some(i) = attr_idx {
                desc.attrs[i].raw = escape_attr(v);
                if let Some(j) = elem_idx {
                    remove_child(desc, j);
                }
            } else if let Some(j) = elem_idx {
                if let Node::Element(old) = &desc.children[j] {
                    let mut replacement = simple_element(old.qname.clone(), ns, v);
                    keep_namespace_declarations(old, &mut replacement);
                    desc.children[j] = Node::Element(replacement);
                }
            } else {
                let prefix = ctx.prefix(desc, ns, preferred);
                desc.push_attr(format!("{prefix}:{local}"), ns, escape_attr(v));
            }
        }
        Some(Value::Array(kind, items)) => {
            if let Some(i) = attr_idx {
                desc.attrs.remove(i);
            }
            let rdf = ctx.prefix(desc, NS_RDF, "rdf");
            let layout = Layout {
                rdf: &rdf,
                base: &ctx.child_indent,
                unit: &ctx.unit,
            };
            match elem_idx {
                Some(j) => {
                    if let Node::Element(old) = &desc.children[j] {
                        let mut replacement =
                            array_element(old.qname.clone(), ns, kind, items, &layout);
                        keep_namespace_declarations(old, &mut replacement);
                        desc.children[j] = Node::Element(replacement);
                    }
                }
                None => {
                    let prefix = ctx.prefix(desc, ns, preferred);
                    let element =
                        array_element(format!("{prefix}:{local}"), ns, kind, items, &layout);
                    append_child(desc, element, &ctx.indent, &ctx.child_indent);
                }
            }
        }
    }
}

/// Setzt eine Eigenschaft in der ersten Description und entfernt sie aus allen weiteren.
fn set_managed(
    nodes: &mut [Node],
    ctxs: &[DescCtx],
    ns: &str,
    local: &str,
    preferred: &str,
    value: Option<&Value>,
) {
    for (i, ctx) in ctxs.iter().enumerate() {
        set_prop(
            nodes,
            ctx,
            ns,
            local,
            preferred,
            if i == 0 { value } else { None },
        );
    }
}

fn has_prop(nodes: &[Node], ctx: &DescCtx, ns: &str, local: &str) -> bool {
    element_at(nodes, &ctx.path).is_some_and(|d| find_prop(&[d], ns, local).is_some())
}

/// Top-Level-Leerraum (z. B. XMP-Padding eingebetteter Pakete) normalisieren, Kodierung auf UTF-8 setzen.
fn normalized(nodes: Vec<Node>) -> Vec<Node> {
    nodes
        .into_iter()
        .map(|node| match node {
            Node::Text(t) if t.chars().all(char::is_whitespace) => Node::Text("\n".to_owned()),
            Node::Pi(p)
                if p.starts_with("xml ")
                    && p.contains("encoding")
                    && !p.to_ascii_lowercase().contains("utf-8") =>
            {
                Node::Pi("xml version=\"1.0\" encoding=\"UTF-8\"".to_owned())
            }
            other => other,
        })
        .collect()
}

/// `owner`: Endung der Datei, für die geschrieben wird (siehe `mediasorter:EditsFor`).
fn merge_impl(
    existing: Option<&str>,
    data: &XmpData,
    metadata_date: Option<&str>,
    owner: Option<&str>,
) -> Result<String> {
    let mut nodes = match existing {
        Some(text) if !text.trim_start_matches('\u{feff}').trim().is_empty() => {
            normalized(parse_document(text)?)
        }
        _ => parse_document(SKELETON)?,
    };
    if !nodes.iter().any(|n| matches!(n, Node::Element(_))) {
        nodes = parse_document(SKELETON)?;
    }
    let rdf =
        find_path(&nodes, NS_RDF, "RDF").ok_or_else(|| anyhow!("kein rdf:RDF-Element gefunden"))?;

    if description_paths(&nodes, &rdf).is_empty() {
        let rdf_indent = indent_of(&nodes, &rdf);
        let rdf_el =
            element_at_mut(&mut nodes, &rdf).ok_or_else(|| anyhow!("rdf:RDF nicht gefunden"))?;
        let prefix = rdf_el
            .qname
            .split_once(':')
            .map(|(p, _)| format!("{p}:"))
            .unwrap_or_default();
        let mut desc = Element::new(format!("{prefix}Description"), NS_RDF);
        desc.push_attr(format!("{prefix}about"), NS_RDF, String::new());
        let (inner, _) = child_indent(rdf_el, &rdf_indent);
        append_child(rdf_el, desc, &rdf_indent, &inner);
    }
    let paths = description_paths(&nodes, &rdf);
    let ctxs: Vec<DescCtx> = paths
        .iter()
        .filter_map(|p| DescCtx::new(&nodes, p))
        .collect();
    if ctxs.is_empty() {
        bail!("keine rdf:Description gefunden");
    }

    // Alter Zustand
    let (old_subject, old_caption, regions_named, label_is_favorite) = {
        let descs: Vec<&Element> = paths.iter().filter_map(|p| element_at(&nodes, p)).collect();
        let subject: Vec<String> = find_prop(&descs, NS_DC, "subject")
            .map(|p| prop_items(&p))
            .unwrap_or_default();
        let caption = find_prop(&descs, NS_DC, "description")
            .map(|p| prop_entries(&p))
            .unwrap_or_default();
        let label = find_prop(&descs, NS_XMP, "Label")
            .and_then(|p| prop_text(&p))
            .is_some_and(|l| is_favorite_label(&l));
        (subject, caption, !region_names(&descs).is_empty(), label)
    };

    if let Some(rating) = data.rating {
        let rating = rating.min(5);
        let value = Value::Simple(rating.to_string());
        set_managed(&mut nodes, &ctxs, NS_XMP, "Rating", "xmp", Some(&value));
        let percent = [0, 1, 25, 50, 75, 99][usize::from(rating)];
        let value = Value::Simple(percent.to_string());
        for ctx in &ctxs {
            if has_prop(&nodes, ctx, NS_MS_PHOTO, "Rating") {
                set_prop(
                    &mut nodes,
                    ctx,
                    NS_MS_PHOTO,
                    "Rating",
                    "MicrosoftPhoto",
                    Some(&value),
                );
            }
        }
    }

    match data.favorite {
        Some(true) => {
            let value = Value::Simple("True".to_owned());
            set_managed(
                &mut nodes,
                &ctxs,
                NS_MEDIASORTER,
                "Favorite",
                "mediasorter",
                Some(&value),
            );
        }
        Some(false) => {
            set_managed(
                &mut nodes,
                &ctxs,
                NS_MEDIASORTER,
                "Favorite",
                "mediasorter",
                None,
            );
            if label_is_favorite {
                set_managed(&mut nodes, &ctxs, NS_XMP, "Label", "xmp", None);
            }
        }
        None => {}
    }

    if let Some(edits) = &data.edits {
        // Ohne eigene Bearbeitung bleibt die der anderen Datei gleichen Namens stehen.
        let foreign = edits.is_empty() && owner.is_some() && edits_owner(&nodes).is_some_and(|other| Some(other.as_str()) != owner);
        if !foreign {
            let simple = |text: &str| (!edits.is_empty() && !text.is_empty()).then(|| Value::Simple(text.to_owned()));
            set_managed(&mut nodes, &ctxs, NS_MEDIASORTER, "Edits", "mediasorter", simple(edits).as_ref());
            set_managed(&mut nodes, &ctxs, NS_MEDIASORTER, "EditsFor", "mediasorter", owner.and_then(simple).as_ref());
        }
    }

    let tags = dedupe(data.tags.iter().cloned());
    let persons = dedupe(data.persons.iter().cloned());
    let subject = dedupe(tags.iter().chain(persons.iter()).cloned());
    let subject_value = (!subject.is_empty())
        .then(|| Value::Array("Bag", subject.iter().map(|s| (None, s.clone())).collect()));
    set_managed(
        &mut nodes,
        &ctxs,
        NS_DC,
        "subject",
        "dc",
        subject_value.as_ref(),
    );

    if let Some(caption) = &data.caption {
        let mut entries: Vec<Entry> = old_caption
            .into_iter()
            .filter(|(lang, _)| lang.is_some() && !is_x_default(lang))
            .collect();
        if !caption.trim().is_empty() {
            entries.insert(0, (Some("x-default".to_owned()), caption.clone()));
        }
        let value = (!entries.is_empty()).then_some(Value::Array("Alt", entries));
        set_managed(
            &mut nodes,
            &ctxs,
            NS_DC,
            "description",
            "dc",
            value.as_ref(),
        );
    }

    let persons_value = if persons.is_empty() && !regions_named {
        None
    } else {
        Some(Value::Array(
            "Bag",
            persons.iter().map(|p| (None, p.clone())).collect(),
        ))
    };
    set_managed(
        &mut nodes,
        &ctxs,
        NS_IPTC_EXT,
        "PersonInImage",
        "Iptc4xmpExt",
        persons_value.as_ref(),
    );

    // Hierarchische Listen nur pflegen, wenn vorhanden.
    let old_keys: Vec<String> = old_subject.iter().map(|s| s.to_lowercase()).collect();
    let new_keys: Vec<String> = subject.iter().map(|s| s.to_lowercase()).collect();
    let removed: Vec<&String> = old_keys.iter().filter(|k| !new_keys.contains(k)).collect();
    for (ns, local, preferred, sep) in HIERARCHICAL {
        for ctx in &ctxs {
            let Some(entries) = element_at(&nodes, &ctx.path)
                .and_then(|d| find_prop(&[d], ns, local))
                .map(|p| prop_items(&p))
            else {
                continue;
            };
            let mut kept: Vec<String> = entries
                .iter()
                .filter(|e| !removed.contains(&&leaf(e, *sep).to_lowercase()))
                .cloned()
                .collect();
            for tag in &tags {
                let key = tag.to_lowercase();
                let covered = kept.iter().any(|e| leaf(e, *sep).to_lowercase() == key);
                if !covered && !old_keys.contains(&key) {
                    kept.push(tag.clone());
                }
            }
            if kept == entries {
                continue;
            }
            let value = (!kept.is_empty())
                .then(|| Value::Array("Bag", kept.into_iter().map(|e| (None, e)).collect()));
            set_prop(&mut nodes, ctx, ns, local, preferred, value.as_ref());
        }
    }

    if let Some(date) = metadata_date {
        let value = Value::Simple(date.to_owned());
        set_managed(
            &mut nodes,
            &ctxs,
            NS_XMP,
            "MetadataDate",
            "xmp",
            Some(&value),
        );
    }

    let mut out = serialize(&nodes);
    if !out.ends_with('\n') {
        out.push('\n');
    }
    Ok(out)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Cursor;

    struct TempDir(PathBuf);

    impl TempDir {
        fn new(name: &str) -> Self {
            static N: AtomicU64 = AtomicU64::new(0);
            let path = std::env::temp_dir().join(format!(
                "mediasorter-xmp-{name}-{}-{}",
                std::process::id(),
                N.fetch_add(1, Ordering::Relaxed)
            ));
            let _ = fs::remove_dir_all(&path);
            fs::create_dir_all(&path).unwrap();
            TempDir(path)
        }
        fn join(&self, name: &str) -> PathBuf {
            self.0.join(name)
        }
    }

    impl Drop for TempDir {
        fn drop(&mut self) {
            let _ = fs::remove_dir_all(&self.0);
        }
    }

    fn strings(items: &[&str]) -> Vec<String> {
        items.iter().map(|s| s.to_string()).collect()
    }

    const DIGIKAM: &str = r#"<?xml version="1.0" encoding="UTF-8"?>
<?xpacket begin="﻿" id="W5M0MpCehiHzreSzNTczkc9d"?>
<x:xmpmeta xmlns:x="adobe:ns:meta/" x:xmptk="XMP Core 4.4.0-Exiv2">
 <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
  <rdf:Description rdf:about=""
    xmlns:xmp="http://ns.adobe.com/xap/1.0/"
    xmlns:xmpMM="http://ns.adobe.com/xap/1.0/mm/"
    xmlns:digiKam="http://www.digikam.org/ns/1.0/"
    xmlns:MicrosoftPhoto="http://ns.microsoft.com/photo/1.0/"
    xmlns:lr="http://ns.adobe.com/lightroom/1.0/"
    xmlns:mediapro="http://ns.iview-multimedia.com/mediapro/1.0/"
    xmlns:dc="http://purl.org/dc/elements/1.1/"
    xmlns:tiff="http://ns.adobe.com/tiff/1.0/"
    xmlns:exif="http://ns.adobe.com/exif/1.0/"
    xmlns:mwg-rs="http://www.metadataworkinggroup.com/schemas/regions/"
    xmlns:stDim="http://ns.adobe.com/xap/1.0/sType/Dimensions#"
    xmlns:stArea="http://ns.adobe.com/xmp/sType/Area#"
    xmlns:MP="http://ns.microsoft.com/photo/1.2/"
    xmlns:MPRI="http://ns.microsoft.com/photo/1.2/t/RegionInfo#"
    xmlns:MPReg="http://ns.microsoft.com/photo/1.2/t/Region#"
   xmp:Rating="4"
   xmp:CreateDate="2023-07-14T12:30:00"
   xmpMM:InstanceID="uuid:0d2f8d1c-5d1d-4b5a-a1f2-3c1f6f3e8c11"
   digiKam:ColorLabel="2"
   digiKam:PickLabel="3"
   MicrosoftPhoto:Rating="75"
   tiff:Make="Canon"
   tiff:Model="Canon EOS 80D"
   exif:FNumber="28/10">
   <digiKam:TagsList>
    <rdf:Seq>
     <rdf:li>People/Anna Müller</rdf:li>
     <rdf:li>Urlaub/Italien</rdf:li>
     <rdf:li>Strand</rdf:li>
    </rdf:Seq>
   </digiKam:TagsList>
   <MicrosoftPhoto:LastKeywordXMP>
    <rdf:Bag>
     <rdf:li>People/Anna Müller</rdf:li>
     <rdf:li>Urlaub/Italien</rdf:li>
     <rdf:li>Strand</rdf:li>
    </rdf:Bag>
   </MicrosoftPhoto:LastKeywordXMP>
   <lr:hierarchicalSubject>
    <rdf:Bag>
     <rdf:li>People|Anna Müller</rdf:li>
     <rdf:li>Urlaub|Italien</rdf:li>
     <rdf:li>Strand</rdf:li>
    </rdf:Bag>
   </lr:hierarchicalSubject>
   <mediapro:CatalogSets>
    <rdf:Bag>
     <rdf:li>People|Anna Müller</rdf:li>
     <rdf:li>Urlaub|Italien</rdf:li>
     <rdf:li>Strand</rdf:li>
    </rdf:Bag>
   </mediapro:CatalogSets>
   <dc:subject>
    <rdf:Bag>
     <rdf:li>Anna Müller</rdf:li>
     <rdf:li>Italien</rdf:li>
     <rdf:li>Strand</rdf:li>
    </rdf:Bag>
   </dc:subject>
   <dc:description>
    <rdf:Alt>
     <rdf:li xml:lang="x-default">Am Strand von Rimini</rdf:li>
     <rdf:li xml:lang="de-DE">Am Strand von Rimini (de)</rdf:li>
    </rdf:Alt>
   </dc:description>
   <mwg-rs:Regions rdf:parseType="Resource">
    <mwg-rs:AppliedToDimensions stDim:w="6000" stDim:h="4000" stDim:unit="pixel"/>
    <mwg-rs:RegionList>
     <rdf:Bag>
      <rdf:li>
       <rdf:Description mwg-rs:Name="Anna Müller" mwg-rs:Type="Face">
        <mwg-rs:Area stArea:x="0.512" stArea:y="0.401" stArea:w="0.08" stArea:h="0.12" stArea:unit="normalized"/>
       </rdf:Description>
      </rdf:li>
     </rdf:Bag>
    </mwg-rs:RegionList>
   </mwg-rs:Regions>
   <MP:RegionInfo rdf:parseType="Resource">
    <MPRI:Regions>
     <rdf:Bag>
      <rdf:li MPReg:PersonDisplayName="Anna Müller" MPReg:Rectangle="0.472, 0.341, 0.08, 0.12"/>
     </rdf:Bag>
    </MPRI:Regions>
   </MP:RegionInfo>
  </rdf:Description>
 </rdf:RDF>
</x:xmpmeta>
<?xpacket end="w"?>
"#;

    const LIGHTROOM: &str = r#"<x:xmpmeta xmlns:x="adobe:ns:meta/" x:xmptk="Adobe XMP Core 7.0-c000 1.000000, 0000/00/00-00:00:00        ">
 <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
  <rdf:Description rdf:about=""
    xmlns:xmp="http://ns.adobe.com/xap/1.0/"
    xmlns:tiff="http://ns.adobe.com/tiff/1.0/"
    xmlns:exif="http://ns.adobe.com/exif/1.0/"
    xmlns:aux="http://ns.adobe.com/exif/1.0/aux/"
    xmlns:photoshop="http://ns.adobe.com/photoshop/1.0/"
    xmlns:xmpMM="http://ns.adobe.com/xap/1.0/mm/"
    xmlns:stEvt="http://ns.adobe.com/xap/1.0/sType/ResourceEvent#"
    xmlns:dc="http://purl.org/dc/elements/1.1/"
    xmlns:crs="http://ns.adobe.com/camera-raw-settings/1.0/"
    xmlns:lr="http://ns.adobe.com/lightroom/1.0/"
    xmlns:mwg-rs="http://www.metadataworkinggroup.com/schemas/regions/"
    xmlns:stDim="http://ns.adobe.com/xap/1.0/sType/Dimensions#"
    xmlns:stArea="http://ns.adobe.com/xmp/sType/Area#"
   tiff:Make="Canon"
   tiff:Model="Canon EOS R6"
   xmp:ModifyDate="2023-07-14T18:22:31.00+02:00"
   xmp:CreateDate="2023-07-14T18:22:31.00+02:00"
   xmp:CreatorTool="Adobe Photoshop Lightroom Classic 12.4 (Windows)"
   xmp:Rating="5"
   xmp:Label="Red"
   xmp:MetadataDate="2023-08-01T10:00:00+02:00"
   photoshop:DateCreated="2023-07-14T18:22:31.00"
   crs:Version="15.4"
   crs:ProcessVersion="11.0"
   crs:Exposure2012="+0.35"
   crs:HasSettings="True">
   <dc:subject>
    <rdf:Bag>
     <rdf:li>Berlin</rdf:li>
     <rdf:li>Deutschland</rdf:li>
     <rdf:li>Orte</rdf:li>
     <rdf:li>Max Mustermann</rdf:li>
    </rdf:Bag>
   </dc:subject>
   <dc:description>
    <rdf:Alt>
     <rdf:li xml:lang="x-default">Brandenburger Tor bei Nacht</rdf:li>
    </rdf:Alt>
   </dc:description>
   <dc:title>
    <rdf:Alt>
     <rdf:li xml:lang="x-default">Tor</rdf:li>
    </rdf:Alt>
   </dc:title>
   <lr:hierarchicalSubject>
    <rdf:Bag>
     <rdf:li>Orte|Deutschland|Berlin</rdf:li>
     <rdf:li>Max Mustermann</rdf:li>
    </rdf:Bag>
   </lr:hierarchicalSubject>
   <xmpMM:History>
    <rdf:Seq>
     <rdf:li
      stEvt:action="saved"
      stEvt:instanceID="xmp.iid:a1b2c3"
      stEvt:when="2023-07-14T18:22:31+02:00"
      stEvt:softwareAgent="Adobe Photoshop Lightroom Classic 12.4 (Windows)"
      stEvt:changed="/metadata"/>
    </rdf:Seq>
   </xmpMM:History>
   <crs:ToneCurvePV2012>
    <rdf:Seq>
     <rdf:li>0, 0</rdf:li>
     <rdf:li>255, 255</rdf:li>
    </rdf:Seq>
   </crs:ToneCurvePV2012>
   <mwg-rs:Regions rdf:parseType="Resource">
    <mwg-rs:AppliedToDimensions stDim:w="6000" stDim:h="4000" stDim:unit="pixel"/>
    <mwg-rs:RegionList>
     <rdf:Bag>
      <rdf:li rdf:parseType="Resource">
       <mwg-rs:Area stArea:x="0.3" stArea:y="0.3" stArea:w="0.1" stArea:h="0.1" stArea:unit="normalized"/>
       <mwg-rs:Name>Max Mustermann</mwg-rs:Name>
       <mwg-rs:Type>Face</mwg-rs:Type>
      </rdf:li>
      <rdf:li rdf:parseType="Resource">
       <mwg-rs:Name>Fokus</mwg-rs:Name>
       <mwg-rs:Type>Focus</mwg-rs:Type>
      </rdf:li>
     </rdf:Bag>
    </mwg-rs:RegionList>
   </mwg-rs:Regions>
  </rdf:Description>
 </rdf:RDF>
</x:xmpmeta>
"#;

    const DARKTABLE: &str = r#"<?xml version="1.0" encoding="UTF-8"?>
<x:xmpmeta xmlns:x="adobe:ns:meta/" x:xmptk="XMP Core 4.4.0-Exiv2">
 <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
  <rdf:Description rdf:about=""
    xmlns:exif="http://ns.adobe.com/exif/1.0/"
    xmlns:xmp="http://ns.adobe.com/xap/1.0/"
    xmlns:xmpMM="http://ns.adobe.com/xap/1.0/mm/"
    xmlns:dc="http://purl.org/dc/elements/1.1/"
    xmlns:lr="http://ns.adobe.com/lightroom/1.0/"
    xmlns:darktable="http://darktable.sf.net/"
   exif:DateTimeOriginal="2023:07:14 20:01:12"
   xmp:Rating="2"
   xmpMM:DerivedFrom="IMG_1.JPG"
   darktable:import_timestamp="63826819200000000"
   darktable:change_timestamp="63826819300000000"
   darktable:export_timestamp="-1"
   darktable:print_timestamp="-1"
   darktable:xmp_version="5"
   darktable:raw_params="0"
   darktable:auto_presets_applied="1"
   darktable:history_end="1"
   darktable:iop_order_version="4">
   <darktable:masks_history>
    <rdf:Seq/>
   </darktable:masks_history>
   <darktable:history>
    <rdf:Seq>
     <rdf:li
      darktable:num="0"
      darktable:operation="exposure"
      darktable:enabled="1"
      darktable:modversion="6"
      darktable:params="0000000000000000"
      darktable:multi_name=""
      darktable:multi_priority="0"
      darktable:blendop_version="13"
      darktable:blendop_params="gz11eJxjYGBgkGAAgRNODFgBAA=="/>
    </rdf:Seq>
   </darktable:history>
   <dc:description>
    <rdf:Alt>
     <rdf:li xml:lang="x-default">Sonnenuntergang</rdf:li>
    </rdf:Alt>
   </dc:description>
   <dc:subject>
    <rdf:Seq>
     <rdf:li>Meer</rdf:li>
     <rdf:li>Sonne</rdf:li>
    </rdf:Seq>
   </dc:subject>
   <lr:hierarchicalSubject>
    <rdf:Seq>
     <rdf:li>darktable|format|jpg</rdf:li>
     <rdf:li>Meer</rdf:li>
     <rdf:li>Natur|Sonne</rdf:li>
    </rdf:Seq>
   </lr:hierarchicalSubject>
  </rdf:Description>
 </rdf:RDF>
</x:xmpmeta>
"#;

    #[test]
    fn parses_digikam_sample() {
        let data = parse(DIGIKAM).unwrap();
        assert_eq!(data.rating, Some(4));
        assert_eq!(data.tags, strings(&["Italien", "Strand"]));
        assert_eq!(data.persons, strings(&["Anna Müller"]));
        assert_eq!(data.caption.as_deref(), Some("Am Strand von Rimini"));
        assert_eq!(data.favorite, None);
    }

    #[test]
    fn parses_lightroom_sample() {
        let data = parse(LIGHTROOM).unwrap();
        assert_eq!(data.rating, Some(5));
        assert_eq!(data.tags, strings(&["Berlin", "Deutschland", "Orte"]));
        assert_eq!(data.persons, strings(&["Max Mustermann"]));
        assert_eq!(data.caption.as_deref(), Some("Brandenburger Tor bei Nacht"));
        assert_eq!(data.favorite, None, "xmp:Label=Red ist kein Favorit");
    }

    #[test]
    fn parses_darktable_sample() {
        let data = parse(DARKTABLE).unwrap();
        assert_eq!(data.rating, Some(2));
        assert_eq!(data.tags, strings(&["Meer", "Sonne"]));
        assert_eq!(data.caption.as_deref(), Some("Sonnenuntergang"));
        assert!(data.persons.is_empty());
    }

    #[test]
    fn attribute_and_element_forms() {
        let element_form = r#"<x:xmpmeta xmlns:x="adobe:ns:meta/"><rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
<rdf:Description rdf:about="" xmlns:xap="http://ns.adobe.com/xap/1.0/" xmlns:dc="http://purl.org/dc/elements/1.1/"
  xmlns:Iptc4xmpExt="http://iptc.org/std/Iptc4xmpExt/2008-02-29/" xmlns:ms="http://ns.mediasorter.app/xmp/1.0/">
 <xap:Rating>3</xap:Rating>
 <dc:description>Nur Text &amp; mehr</dc:description>
 <dc:subject>Einzeln</dc:subject>
 <ms:Favorite>True</ms:Favorite>
 <Iptc4xmpExt:PersonInImage><rdf:Bag><rdf:li>Bob</rdf:li></rdf:Bag></Iptc4xmpExt:PersonInImage>
</rdf:Description></rdf:RDF></x:xmpmeta>"#;
        let data = parse(element_form).unwrap();
        assert_eq!(data.rating, Some(3));
        assert_eq!(data.caption.as_deref(), Some("Nur Text & mehr"));
        assert_eq!(data.tags, strings(&["Einzeln"]));
        assert_eq!(data.favorite, Some(true));
        assert_eq!(data.persons, strings(&["Bob"]));

        // Element-Form wird beim Schreiben in Element-Form aktualisiert.
        let merged = merge(
            Some(element_form),
            &XmpData {
                rating: Some(1),
                ..data.clone()
            },
        )
        .unwrap();
        assert!(merged.contains("<xap:Rating>1</xap:Rating>"), "{merged}");
        assert_eq!(parse(&merged).unwrap().rating, Some(1));

        let attribute_form = r#"<rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
<rdf:Description rdf:about="" xmlns:xmp="http://ns.adobe.com/xap/1.0/" xmlns:dc="http://purl.org/dc/elements/1.1/"
  xmp:Rating='3' xmp:Label="Favorit" dc:description="Attribut &quot;Form&quot;"/></rdf:RDF>"#;
        let data = parse(attribute_form).unwrap();
        assert_eq!(data.rating, Some(3));
        assert_eq!(data.favorite, Some(true));
        assert_eq!(data.caption.as_deref(), Some("Attribut \"Form\""));

        // Abgelehnt (-1) und Windows-Prozentbewertung
        let rejected = r#"<rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#"><rdf:Description xmlns:xmp="http://ns.adobe.com/xap/1.0/" xmp:Rating="-1"/></rdf:RDF>"#;
        assert_eq!(parse(rejected).unwrap().rating, None);
        let windows = r#"<rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#"><rdf:Description xmlns:MicrosoftPhoto="http://ns.microsoft.com/photo/1.0/" MicrosoftPhoto:Rating="50"/></rdf:RDF>"#;
        assert_eq!(parse(windows).unwrap().rating, Some(3));
    }

    #[test]
    fn multiple_descriptions_are_combined_and_cleaned() {
        let old_style = r#"<x:xmpmeta xmlns:x="adobe:ns:meta/">
 <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
  <rdf:Description rdf:about="" xmlns:tiff="http://ns.adobe.com/tiff/1.0/" tiff:Make="Nikon"/>
  <rdf:Description rdf:about="" xmlns:xmp="http://ns.adobe.com/xap/1.0/" xmp:Rating="1"/>
  <rdf:Description rdf:about="" xmlns:dc="http://purl.org/dc/elements/1.1/">
   <dc:subject><rdf:Bag><rdf:li>Alt</rdf:li></rdf:Bag></dc:subject>
  </rdf:Description>
 </rdf:RDF>
</x:xmpmeta>"#;
        let data = parse(old_style).unwrap();
        assert_eq!(data.rating, Some(1));
        assert_eq!(data.tags, strings(&["Alt"]));

        let new = XmpData {
            rating: Some(4),
            tags: strings(&["Neu"]),
            ..Default::default()
        };
        let merged = merge(Some(old_style), &new).unwrap();
        let reread = parse(&merged).unwrap();
        assert_eq!(reread.rating, Some(4));
        assert_eq!(reread.tags, strings(&["Neu"]));
        assert_eq!(merged.matches(":Rating=").count(), 1, "{merged}");
        assert_eq!(merged.matches("<dc:subject>").count(), 1, "{merged}");
        assert!(merged.contains("tiff:Make=\"Nikon\""));
    }

    #[test]
    fn merge_preserves_unknown_content() {
        let data = XmpData {
            rating: Some(1),
            tags: strings(&["Strand", "Sommer"]),
            caption: Some("Neue Beschriftung".into()),
            favorite: Some(true),
            persons: strings(&["Anna Müller", "Ben"]),
            edits: None,
        };
        let merged = merge(Some(DIGIKAM), &data).unwrap();
        // Unbekannte Felder und Namespaces bleiben erhalten.
        for kept in [
            "digiKam:ColorLabel=\"2\"",
            "digiKam:PickLabel=\"3\"",
            "tiff:Model=\"Canon EOS 80D\"",
            "exif:FNumber=\"28/10\"",
            "xmpMM:InstanceID=",
            "<mwg-rs:Area stArea:x=\"0.512\"",
            "MPReg:PersonDisplayName=\"Anna Müller\"",
            "<?xpacket end=\"w\"?>",
            "xml:lang=\"de-DE\">Am Strand von Rimini (de)</rdf:li>",
        ] {
            assert!(merged.contains(kept), "fehlt: {kept}\n{merged}");
        }
        assert!(merged.contains("xmp:Rating=\"1\""));
        assert!(merged.contains("MicrosoftPhoto:Rating=\"1\""));
        // Originalformatierung (ein Attribut pro Zeile) bleibt erhalten, neue Attribute passen sich an.
        assert!(merged.contains("\n   digiKam:ColorLabel=\"2\""), "{merged}");
        assert!(merged.contains("\n    xmlns:mediasorter="), "{merged}");
        assert!(
            merged.contains("\n   mediasorter:Favorite=\"True\">"),
            "{merged}"
        );
        assert_eq!(
            attribute_separators(" a=\"1\"\n  b = 'x\"y' /"),
            vec![" ", "\n  "]
        );
        assert!(merged.contains("xmlns:mediasorter=\"http://ns.mediasorter.app/xmp/1.0/\""));
        assert!(
            merged.contains("xmlns:Iptc4xmpExt=\"http://iptc.org/std/Iptc4xmpExt/2008-02-29/\"")
        );
        // Hierarchische Listen: Italien entfernt, People|Anna bleibt, Sommer neu.
        assert!(!merged.contains("Italien"), "{merged}");
        assert!(merged.contains("<rdf:li>People|Anna Müller</rdf:li>"));
        assert!(merged.contains("<rdf:li>People/Anna Müller</rdf:li>"));
        assert_eq!(
            merged.matches("<rdf:li>Sommer</rdf:li>").count(),
            5,
            "{merged}"
        );

        let reread = parse(&merged).unwrap();
        assert_eq!(reread.rating, Some(1));
        assert_eq!(reread.tags, strings(&["Strand", "Sommer"]));
        assert_eq!(reread.caption.as_deref(), Some("Neue Beschriftung"));
        assert_eq!(reread.favorite, Some(true));
        assert_eq!(reread.persons, strings(&["Anna Müller", "Ben"]));
        // Ergebnis ist stabil (erneutes Mergen ändert nichts).
        assert_eq!(merge(Some(&merged), &data).unwrap(), merged);
    }

    #[test]
    fn merge_darktable_keeps_internal_tags() {
        let data = XmpData {
            rating: Some(3),
            tags: strings(&["Sonne", "Abend"]),
            ..Default::default()
        };
        let merged = merge(Some(DARKTABLE), &data).unwrap();
        assert!(merged.contains("darktable|format|jpg"));
        assert!(merged.contains("Natur|Sonne"));
        assert!(!merged.contains("Meer"), "{merged}");
        assert!(merged.contains("darktable:operation=\"exposure\""));
        assert!(merged.contains("<rdf:li>Abend</rdf:li>"));
        assert!(
            merged.contains("Sonnenuntergang"),
            "caption None bleibt unverändert"
        );
        let reread = parse(&merged).unwrap();
        assert_eq!(reread.tags, strings(&["Sonne", "Abend"]));
        assert_eq!(reread.rating, Some(3));
    }

    #[test]
    fn edits_roundtrip_and_removal() {
        let json = r#"{"rotate":90,"exposure":0.5}"#;
        let data = XmpData { edits: Some(json.to_owned()), ..Default::default() };
        let merged = merge(Some(LIGHTROOM), &data).unwrap();
        let reread = parse(&merged).unwrap();
        assert_eq!(reread.edits.as_deref(), Some(json));
        assert_eq!(reread.rating, Some(5), "Rest bleibt erhalten");
        // None = unverändert, "" = entfernen
        let kept = merge(Some(&merged), &XmpData::default()).unwrap();
        assert_eq!(parse(&kept).unwrap().edits.as_deref(), Some(json));
        let removed = merge(Some(&merged), &XmpData { edits: Some(String::new()), ..Default::default() }).unwrap();
        assert_eq!(parse(&removed).unwrap().edits, None);
        assert!(!removed.contains("Edits"));
    }

    #[test]
    fn edits_belong_to_one_of_two_files_with_the_same_name() {
        let dir = TempDir::new("editsfor");
        let (png, jpg) = (dir.join("Bild.png"), dir.join("Bild.jpg"));
        fs::write(&png, b"x").unwrap();
        fs::write(&jpg, b"x").unwrap();
        let edits = r#"{"rotate":90}"#;
        write(&png, &XmpData { rating: Some(4), edits: Some(edits.into()), ..Default::default() }).unwrap();
        assert_eq!(read(&png).unwrap().unwrap().edits.as_deref(), Some(edits));
        // Der Export daneben ist schon gedreht.
        let other = read(&jpg).unwrap().unwrap();
        assert_eq!((other.edits, other.rating), (None, Some(4)));
        // Bewertet man ihn, bleibt die Bearbeitung des Originals stehen.
        write(&jpg, &XmpData { rating: Some(5), edits: Some(String::new()), ..Default::default() }).unwrap();
        assert_eq!(read(&png).unwrap().unwrap().edits.as_deref(), Some(edits));
        // Umbenennen ändert die Endung nicht.
        fs::rename(&png, dir.join("Strand.png")).unwrap();
        fs::rename(dir.join("Bild.xmp"), dir.join("Strand.xmp")).unwrap();
        let png = dir.join("Strand.png");
        assert_eq!(read(&png).unwrap().unwrap().edits.as_deref(), Some(edits));
        write(&png, &XmpData { edits: Some(String::new()), ..Default::default() }).unwrap();
        assert!(!fs::read_to_string(dir.join("Strand.xmp")).unwrap().contains("Edits"));
        // Von älteren Fassungen: ohne Angabe gilt sie wie bisher.
        let old = merge(None, &XmpData { edits: Some(edits.into()), ..Default::default() }).unwrap();
        fs::write(dir.join("Strand.xmp"), old).unwrap();
        assert_eq!(read(&png).unwrap().unwrap().edits.as_deref(), Some(edits));
    }

    #[test]
    fn removing_values_and_region_persons() {
        // Personen entfernen, obwohl Regionen Namen tragen → leere Bag als explizite Angabe.
        let data = XmpData {
            tags: vec![],
            caption: Some(String::new()),
            favorite: Some(false),
            persons: vec![],
            rating: None,
            edits: None,
        };
        let merged = merge(Some(LIGHTROOM), &data).unwrap();
        let reread = parse(&merged).unwrap();
        assert!(reread.persons.is_empty(), "{merged}");
        assert!(reread.tags.is_empty());
        assert_eq!(reread.caption, None);
        assert_eq!(reread.rating, Some(5));
        assert!(merged.contains("<mwg-rs:Name>Max Mustermann</mwg-rs:Name>"));
        assert!(!merged.contains("dc:description"));
        assert!(merged.contains("<dc:title>"));
        assert!(merged.contains("xmp:Label=\"Red\""));

        let fav = r#"<rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#"><rdf:Description rdf:about="" xmlns:xmp="http://ns.adobe.com/xap/1.0/" xmp:Label="Favorit"/></rdf:RDF>"#;
        let unfav = XmpData {
            favorite: Some(false),
            ..Default::default()
        };
        let merged = merge(Some(fav), &unfav).unwrap();
        assert_eq!(parse(&merged).unwrap().favorite, None);
        assert!(!merged.contains("Favorit"));
    }

    #[test]
    fn escaping_and_umlauts() {
        let data = XmpData {
            rating: Some(2),
            tags: strings(&["Tom & Jerry", "<script>", "Grüße"]),
            caption: Some(
                "a < b && c > \"d\" – Grüße aus München, Straße ÄÖÜ äöü ß 😀\u{1}".into(),
            ),
            favorite: Some(true),
            persons: strings(&["Jürgen \"Jo\" Groß"]),
            edits: None,
        };
        let xml = merge(None, &data).unwrap();
        assert!(xml.contains("Tom &amp; Jerry"));
        assert!(xml.contains("&lt;script&gt;"));
        assert!(xml.contains("a &lt; b &amp;&amp; c &gt; \"d\""));
        assert!(
            xml.contains("Grüße aus München"),
            "Umlaute direkt als UTF-8"
        );
        assert!(
            !xml.contains('\u{1}'),
            "ungültige XML-Zeichen werden entfernt"
        );
        let reread = parse(&xml).unwrap();
        assert_eq!(
            reread.caption.as_deref(),
            Some("a < b && c > \"d\" – Grüße aus München, Straße ÄÖÜ äöü ß 😀")
        );
        assert_eq!(reread.tags, data.tags);
        assert_eq!(reread.persons, data.persons);
        // Unbekannte Entities und Zeichenreferenzen
        assert_eq!(unescape("&#xE4;&#246;&amp;&foo;&"), "äö&&foo;&");
        assert_eq!(escape_attr("a\"b\n"), "a&quot;b&#xA;");
    }

    #[test]
    fn write_read_roundtrip_and_atomic_file() {
        let dir = TempDir::new("roundtrip");
        let media = dir.join("IMG_1.JPG");
        fs::write(&media, b"kein echtes jpeg").unwrap();
        assert_eq!(read(&media).unwrap(), None);

        let data = XmpData {
            rating: Some(4),
            tags: strings(&["Urlaub", "Strand"]),
            caption: Some("Sonne & Meer – schön".into()),
            favorite: Some(true),
            persons: strings(&["Anna", "Bernd"]),
            edits: None,
        };
        write(&media, &data).unwrap();
        let sidecar = dir.join("IMG_1.xmp");
        assert_eq!(sidecar_path(&media), sidecar);
        assert!(sidecar.is_file());
        assert_eq!(read(&media).unwrap(), Some(data.clone()));
        let text = fs::read_to_string(&sidecar).unwrap();
        assert!(text.starts_with("<?xml"));
        assert!(text.contains("xmp:MetadataDate="));
        // Keine temporären Dateien übrig.
        let names: Vec<String> = fs::read_dir(&dir.0)
            .unwrap()
            .map(|e| e.unwrap().file_name().to_string_lossy().into_owned())
            .collect();
        assert_eq!(names.len(), 2, "{names:?}");

        // Unveränderte Daten → keine Änderung (auch nicht an MetadataDate).
        write(&media, &data).unwrap();
        assert_eq!(fs::read_to_string(&sidecar).unwrap(), text);

        // Änderung wird übernommen.
        let changed = XmpData {
            rating: Some(1),
            tags: strings(&["Urlaub"]),
            ..data.clone()
        };
        write(&media, &changed).unwrap();
        assert_eq!(read(&media).unwrap(), Some(changed));
        assert_eq!(sidecar_paths(&media), vec![sidecar.clone()]);
        assert!(sidecar_mtime(&media).is_some());
    }

    #[test]
    fn corrupt_sidecar_is_not_overwritten() {
        let dir = TempDir::new("corrupt");
        let media = dir.join("a.jpg");
        let sidecar = dir.join("a.xmp");
        fs::write(&sidecar, "<x:xmpmeta><rdf:RDF>kaputt").unwrap();
        assert!(read(&media).is_err());
        let data = XmpData {
            rating: Some(3),
            ..Default::default()
        };
        let err = write(&media, &data).unwrap_err();
        assert!(format!("{err:#}").contains("beschädigt"), "{err:#}");
        assert_eq!(
            fs::read_to_string(&sidecar).unwrap(),
            "<x:xmpmeta><rdf:RDF>kaputt"
        );
    }

    #[test]
    fn darktable_sidecar_is_read_and_updated() {
        let dir = TempDir::new("darktable");
        let media = dir.join("IMG_1.JPG");
        let dt = dir.join("IMG_1.JPG.xmp");
        assert_eq!(darktable_sidecar_path(&media), dt);
        fs::write(&dt, DARKTABLE).unwrap();
        assert_eq!(read(&media).unwrap().unwrap().rating, Some(2));

        let data = XmpData {
            rating: Some(5),
            tags: strings(&["Meer"]),
            ..Default::default()
        };
        write(&media, &data).unwrap();
        let ours = dir.join("IMG_1.xmp");
        assert!(ours.is_file());
        assert_eq!(read_sidecar(&ours).unwrap().rating, Some(5));
        let dt_text = fs::read_to_string(&dt).unwrap();
        assert!(dt_text.contains("darktable:history_end=\"1\""));
        assert_eq!(read_sidecar(&dt).unwrap().rating, Some(5));
        assert_eq!(read_sidecar(&dt).unwrap().tags, strings(&["Meer"]));
        assert_eq!(read(&media).unwrap().unwrap().rating, Some(5));
        assert_eq!(sidecar_paths(&media).len(), 2);
    }

    fn packet(rating: u8, caption: &str) -> String {
        format!(
            "<?xpacket begin=\"\u{feff}\" id=\"W5M0MpCehiHzreSzNTczkc9d\"?>\n<x:xmpmeta xmlns:x=\"adobe:ns:meta/\"><rdf:RDF xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\"><rdf:Description rdf:about=\"\" xmlns:xmp=\"http://ns.adobe.com/xap/1.0/\" xmlns:dc=\"http://purl.org/dc/elements/1.1/\" xmlns:photoshop=\"http://ns.adobe.com/photoshop/1.0/\" xmp:Rating=\"{rating}\" photoshop:City=\"Köln\"><dc:description><rdf:Alt><rdf:li xml:lang=\"x-default\">{caption}</rdf:li></rdf:Alt></dc:description></rdf:Description></rdf:RDF></x:xmpmeta>\n{}\n<?xpacket end=\"w\"?>",
            " ".repeat(2048)
        )
    }

    fn jpeg_with_xmp(xmp: &str) -> Vec<u8> {
        let image = image::DynamicImage::ImageRgb8(image::RgbImage::from_pixel(
            8,
            8,
            image::Rgb([200, 100, 50]),
        ));
        let mut plain = Cursor::new(Vec::new());
        image
            .write_to(&mut plain, image::ImageFormat::Jpeg)
            .unwrap();
        let plain = plain.into_inner();
        let mut out = plain[..2].to_vec();
        // Ein EXIF-artiges APP1 vor dem XMP-Segment, damit das Überspringen getestet wird.
        let exif_payload = b"Exif\0\0II*\0\x08\0\0\0\0\0";
        out.extend_from_slice(&[0xFF, 0xE1]);
        out.extend_from_slice(&((exif_payload.len() + 2) as u16).to_be_bytes());
        out.extend_from_slice(exif_payload);
        let mut payload = JPEG_XMP_SIGNATURE.to_vec();
        payload.extend_from_slice(xmp.as_bytes());
        out.extend_from_slice(&[0xFF, 0xE1]);
        out.extend_from_slice(&((payload.len() + 2) as u16).to_be_bytes());
        out.extend_from_slice(&payload);
        out.extend_from_slice(&plain[2..]);
        out
    }

    #[test]
    fn embedded_jpeg_xmp() {
        let dir = TempDir::new("jpeg");
        let media = dir.join("foto.jpg");
        let bytes = jpeg_with_xmp(&packet(3, "Dom &amp; Rhein"));
        assert!(
            image::load_from_memory(&bytes).is_ok(),
            "Test-JPEG muss gültig sein"
        );
        fs::write(&media, &bytes).unwrap();

        let data = read(&media).unwrap().unwrap();
        assert_eq!(data.rating, Some(3));
        assert_eq!(data.caption.as_deref(), Some("Dom & Rhein"));

        // Erste Sidecar übernimmt das eingebettete Paket als Grundlage.
        let new = XmpData {
            rating: Some(5),
            tags: strings(&["Köln"]),
            ..Default::default()
        };
        write(&media, &new).unwrap();
        let text = fs::read_to_string(dir.join("foto.xmp")).unwrap();
        assert!(text.contains("photoshop:City=\"Köln\""));
        assert!(!text.contains("    \n"), "Padding wird nicht übernommen");
        let data = read(&media).unwrap().unwrap();
        assert_eq!(data.rating, Some(5));
        assert_eq!(data.caption.as_deref(), Some("Dom & Rhein"));
        assert_eq!(data.tags, strings(&["Köln"]));
        // Bilddatei bleibt unverändert.
        assert_eq!(fs::read(&media).unwrap(), bytes);

        // JPEG ohne XMP
        let plain = dir.join("ohne.jpg");
        let mut buf = Cursor::new(Vec::new());
        image::DynamicImage::new_rgb8(4, 4)
            .write_to(&mut buf, image::ImageFormat::Jpeg)
            .unwrap();
        fs::write(&plain, buf.into_inner()).unwrap();
        assert_eq!(read(&plain).unwrap(), None);
        assert_eq!(read(&dir.join("fehlt.jpg")).unwrap(), None);
    }

    fn crc32(data: &[u8]) -> u32 {
        let mut crc = 0xFFFF_FFFFu32;
        for &b in data {
            crc ^= u32::from(b);
            for _ in 0..8 {
                crc = if crc & 1 != 0 {
                    (crc >> 1) ^ 0xEDB8_8320
                } else {
                    crc >> 1
                };
            }
        }
        !crc
    }

    #[test]
    fn embedded_png_tiff_webp_xmp() {
        let xmp = packet(2, "Eingebettet");

        // PNG mit iTXt hinter IHDR
        let mut buf = Cursor::new(Vec::new());
        image::DynamicImage::new_rgb8(4, 4)
            .write_to(&mut buf, image::ImageFormat::Png)
            .unwrap();
        let plain = buf.into_inner();
        let mut chunk = b"iTXt".to_vec();
        chunk.extend_from_slice(b"XML:com.adobe.xmp\0\0\0\0\0");
        chunk.extend_from_slice(xmp.as_bytes());
        let mut png = plain[..33].to_vec();
        png.extend_from_slice(&((chunk.len() - 4) as u32).to_be_bytes());
        png.extend_from_slice(&chunk);
        png.extend_from_slice(&crc32(&chunk).to_be_bytes());
        png.extend_from_slice(&plain[33..]);
        assert!(image::load_from_memory(&png).is_ok());
        let parsed = embedded_packet(&mut Cursor::new(&png)).unwrap().unwrap();
        assert_eq!(parse(&decode_packet(&parsed)).unwrap().rating, Some(2));

        // Minimales TIFF mit Tag 700 (XMLPacket)
        for big_endian in [false, true] {
            let mut tiff = Vec::new();
            let w16 = |v: u16| {
                if big_endian {
                    v.to_be_bytes()
                } else {
                    v.to_le_bytes()
                }
            };
            let w32 = |v: u32| {
                if big_endian {
                    v.to_be_bytes()
                } else {
                    v.to_le_bytes()
                }
            };
            tiff.extend_from_slice(if big_endian { b"MM" } else { b"II" });
            tiff.extend_from_slice(&w16(42));
            tiff.extend_from_slice(&w32(8));
            tiff.extend_from_slice(&w16(1));
            tiff.extend_from_slice(&w16(700));
            tiff.extend_from_slice(&w16(1));
            tiff.extend_from_slice(&w32(xmp.len() as u32));
            tiff.extend_from_slice(&w32(26));
            tiff.extend_from_slice(&w32(0));
            tiff.extend_from_slice(xmp.as_bytes());
            let parsed = embedded_packet(&mut Cursor::new(&tiff)).unwrap().unwrap();
            assert_eq!(
                parse(&decode_packet(&parsed)).unwrap().caption.as_deref(),
                Some("Eingebettet")
            );
        }

        // WebP (RIFF) mit VP8X- und XMP-Chunk
        let mut webp = b"RIFF\0\0\0\0WEBPVP8X".to_vec();
        webp.extend_from_slice(&10u32.to_le_bytes());
        webp.extend_from_slice(&[0x04, 0, 0, 0, 3, 0, 0, 3, 0, 0]);
        webp.extend_from_slice(b"XMP ");
        webp.extend_from_slice(&(xmp.len() as u32).to_le_bytes());
        webp.extend_from_slice(xmp.as_bytes());
        let parsed = embedded_packet(&mut Cursor::new(&webp)).unwrap().unwrap();
        assert_eq!(parse(&decode_packet(&parsed)).unwrap().rating, Some(2));

        // Unbekanntes Format / abgeschnittene Datei
        assert_eq!(
            embedded_packet(&mut Cursor::new(b"GIF89a....")).unwrap(),
            None
        );
        assert!(embedded_packet(&mut Cursor::new(&[0xFF, 0xD8, 0xFF, 0xE1, 0x10])).is_err());
    }

    #[test]
    fn fresh_document_layout() {
        let data = XmpData {
            rating: Some(3),
            tags: strings(&["A"]),
            ..Default::default()
        };
        let xml = merge(None, &data).unwrap();
        let expected = concat!(
            "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n",
            "<x:xmpmeta xmlns:x=\"adobe:ns:meta/\" x:xmptk=\"MediaSorter\">\n",
            " <rdf:RDF xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\">\n",
            "  <rdf:Description rdf:about=\"\" xmlns:xmp=\"http://ns.adobe.com/xap/1.0/\" xmlns:dc=\"http://purl.org/dc/elements/1.1/\" xmp:Rating=\"3\">\n",
            "   <dc:subject>\n",
            "    <rdf:Bag>\n",
            "     <rdf:li>A</rdf:li>\n",
            "    </rdf:Bag>\n",
            "   </dc:subject>\n",
            "  </rdf:Description>\n",
            " </rdf:RDF>\n",
            "</x:xmpmeta>\n"
        );
        assert_eq!(xml, expected);
        // Nur Leerraum → neues Dokument; Dokument ohne rdf:RDF → Fehler.
        assert!(merge(Some("  \n"), &XmpData::default()).is_ok());
        assert!(merge(Some("<foo/>"), &XmpData::default()).is_err());
        // rdf:RDF ohne Description bekommt eine.
        let no_desc = "<x:xmpmeta xmlns:x=\"adobe:ns:meta/\">\n <rdf:RDF xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\"/>\n</x:xmpmeta>";
        let rating = XmpData {
            rating: Some(2),
            ..Default::default()
        };
        let merged = merge(Some(no_desc), &rating).unwrap();
        assert_eq!(parse(&merged).unwrap().rating, Some(2));
    }

    #[test]
    fn prefix_conflicts_are_resolved() {
        // Präfix "dc" ist hier an einen fremden Namespace gebunden.
        let odd = r#"<rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#" xmlns:dc="urn:anders"><rdf:Description rdf:about="" dc:foo="bar"/></rdf:RDF>"#;
        let data = XmpData {
            tags: strings(&["x"]),
            ..Default::default()
        };
        let merged = merge(Some(odd), &data).unwrap();
        assert!(
            merged.contains("xmlns:dc1=\"http://purl.org/dc/elements/1.1/\""),
            "{merged}"
        );
        assert!(merged.contains("dc:foo=\"bar\""));
        assert_eq!(parse(&merged).unwrap().tags, strings(&["x"]));
    }

    /// Strenge Prüfung: wohlgeformt (ohne `allow_dangling_amp`), alle Präfixe gebunden, kein `<` in Attributen.
    fn assert_well_formed(xml: &str) {
        use quick_xml::name::ResolveResult;
        let mut reader = quick_xml::NsReader::from_str(xml);
        loop {
            let (unknown, event) = match reader.read_resolved_event() {
                Ok((res, ev)) => (matches!(res, ResolveResult::Unknown(_)), ev),
                Err(e) => panic!("nicht wohlgeformt: {e}\n{xml}"),
            };
            match event {
                Event::Eof => break,
                Event::Start(e) | Event::Empty(e) => {
                    assert!(!unknown, "ungebundenes Präfix in <{}>\n{xml}", &*e);
                    for attr in e.attributes() {
                        let attr = attr.unwrap();
                        let (res, _) = reader.resolver().resolve_attribute(attr.key);
                        assert!(
                            !matches!(res, ResolveResult::Unknown(_)),
                            "ungebundenes Attribut-Präfix in <{}>\n{xml}",
                            &*e
                        );
                        assert!(!attr.value.contains('<'), "'<' im Attribut\n{xml}");
                        attr.normalized_value(quick_xml::XmlVersion::Implicit1_0)
                            .unwrap();
                    }
                }
                _ => {}
            }
        }
    }

    #[test]
    fn replaced_element_keeps_local_namespace_declaration() {
        // Präfix nur am Eigenschaftselement selbst deklariert (z. B. von XMP-Toolkits so geschrieben).
        let local = r#"<x:xmpmeta xmlns:x="adobe:ns:meta/"><rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
 <rdf:Description rdf:about="">
  <dc:subject xmlns:dc="http://purl.org/dc/elements/1.1/"><rdf:Bag><rdf:li>alt</rdf:li></rdf:Bag></dc:subject>
  <xmp:Rating xmlns:xmp="http://ns.adobe.com/xap/1.0/">2</xmp:Rating>
 </rdf:Description>
</rdf:RDF></x:xmpmeta>"#;
        let data = XmpData {
            rating: Some(4),
            tags: strings(&["neu"]),
            ..Default::default()
        };
        let merged = merge(Some(local), &data).unwrap();
        assert_well_formed(&merged);
        let reread = parse(&merged).unwrap();
        assert_eq!(reread.tags, strings(&["neu"]), "{merged}");
        assert_eq!(reread.rating, Some(4), "{merged}");
    }

    #[test]
    fn output_is_well_formed_even_for_sloppy_input() {
        // Lose `&` (von manchen Tools geschrieben) und `<` im Attributwert.
        let sloppy = r#"<rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#"><rdf:Description rdf:about="" xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:photoshop="http://ns.adobe.com/photoshop/1.0/" photoshop:Credit="A & B <C>"><photoshop:Headline>Tom & Jerry</photoshop:Headline><dc:subject><rdf:Bag><rdf:li>R&D</rdf:li></rdf:Bag></dc:subject></rdf:Description></rdf:RDF>"#;
        let data = parse(sloppy).unwrap();
        assert_eq!(data.tags, strings(&["R&D"]));
        let merged = merge(
            Some(sloppy),
            &XmpData {
                rating: Some(1),
                ..data
            },
        )
        .unwrap();
        assert_well_formed(&merged);
        let reread = parse(&merged).unwrap();
        assert_eq!(reread.tags, strings(&["R&D"]));
        assert!(merged.contains("Tom &amp; Jerry"), "{merged}");
    }

    #[test]
    fn unescape_is_linear() {
        let many = "&".repeat(400_000) + "x";
        let start = std::time::Instant::now();
        assert_eq!(unescape(&many), many);
        assert!(start.elapsed() < std::time::Duration::from_secs(2));
    }

    #[test]
    fn deeply_nested_document_is_rejected_without_stack_overflow() {
        let depth = 200_000;
        let xml = format!(
            "<rdf:RDF xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\"><rdf:Description>{}{}</rdf:Description></rdf:RDF>",
            "<a>".repeat(depth),
            "</a>".repeat(depth)
        );
        assert!(parse(&xml).is_err());
        assert!(merge(Some(&xml), &XmpData::default()).is_err());
    }

    #[test]
    fn media_with_xmp_extension_is_never_overwritten() {
        let dir = TempDir::new("xmpmedia");
        for name in ["foto.xmp", "foto2.XMP"] {
            let media = dir.join(name);
            fs::write(&media, DARKTABLE).unwrap();
            assert!(write(
                &media,
                &XmpData {
                    rating: Some(1),
                    ..Default::default()
                }
            )
            .is_err());
            assert_eq!(fs::read_to_string(&media).unwrap(), DARKTABLE);
        }
    }

    #[test]
    fn huge_sidecar_is_rejected() {
        let dir = TempDir::new("huge");
        let media = dir.join("a.jpg");
        let sidecar = dir.join("a.xmp");
        fs::File::create(&sidecar)
            .unwrap()
            .set_len(MAX_SIDECAR + 1)
            .unwrap();
        let err = read(&media).unwrap_err();
        assert!(format!("{err:#}").contains("zu groß"), "{err:#}");
        assert!(write(&media, &XmpData::default()).is_err());
        assert_eq!(fs::metadata(&sidecar).unwrap().len(), MAX_SIDECAR + 1);
    }

    #[test]
    fn long_file_names_can_be_written() {
        let dir = TempDir::new("long");
        // 250 Bytes (ä = 2 Bytes) – Sidecar-Name passt, ein naiver Temp-Name nicht.
        let stem = format!("{}{}", "ä".repeat(100), "x".repeat(46));
        let media = dir.join(&format!("{stem}.jpg"));
        let data = XmpData {
            rating: Some(2),
            ..Default::default()
        };
        write(&media, &data).unwrap();
        assert_eq!(read(&media).unwrap().unwrap().rating, Some(2));
        assert_eq!(fs::read_dir(&dir.0).unwrap().count(), 1);
    }

    #[test]
    fn png_with_large_foreign_itxt_before_xmp() {
        let xmp = packet(4, "nach großem iTXt");
        let mut buf = Cursor::new(Vec::new());
        image::DynamicImage::new_rgb8(4, 4)
            .write_to(&mut buf, image::ImageFormat::Png)
            .unwrap();
        let plain = buf.into_inner();
        let mut png = plain[..33].to_vec();
        for (keyword, text) in [
            (&b"Comment"[..], vec![b'x'; MAX_PACKET as usize + 10]),
            (&b"XML:com.adobe.xmp"[..], xmp.as_bytes().to_vec()),
        ] {
            let mut chunk = b"iTXt".to_vec();
            chunk.extend_from_slice(keyword);
            chunk.extend_from_slice(b"\0\0\0\0\0");
            chunk.extend_from_slice(&text);
            png.extend_from_slice(&((chunk.len() - 4) as u32).to_be_bytes());
            png.extend_from_slice(&chunk);
            png.extend_from_slice(&crc32(&chunk).to_be_bytes());
        }
        png.extend_from_slice(&plain[33..]);
        let parsed = embedded_packet(&mut Cursor::new(&png)).unwrap().unwrap();
        assert_eq!(parse(&decode_packet(&parsed)).unwrap().rating, Some(4));
    }

    #[test]
    fn broken_darktable_sidecar_does_not_fail_the_write() {
        let dir = TempDir::new("dtbroken");
        let media = dir.join("b.JPG");
        let dt = dir.join("b.JPG.xmp");
        // Wohlgeformt, aber kein XMP (kein rdf:RDF).
        fs::write(&dt, "<foo/>").unwrap();
        let data = XmpData {
            rating: Some(3),
            ..Default::default()
        };
        write(&media, &data).unwrap();
        assert_eq!(read_sidecar(&dir.join("b.xmp")).unwrap().rating, Some(3));
        assert_eq!(fs::read_to_string(&dt).unwrap(), "<foo/>");
    }

    #[cfg(unix)]
    #[test]
    fn symlinked_sidecar_is_updated_through_the_link() {
        let dir = TempDir::new("symlink");
        let media = dir.join("c.jpg");
        let target = dir.join("echte.xmp");
        fs::write(
            &target,
            merge(
                None,
                &XmpData {
                    rating: Some(1),
                    ..Default::default()
                },
            )
            .unwrap(),
        )
        .unwrap();
        std::os::unix::fs::symlink(&target, dir.join("c.xmp")).unwrap();
        write(
            &media,
            &XmpData {
                rating: Some(5),
                ..Default::default()
            },
        )
        .unwrap();
        assert!(fs::symlink_metadata(dir.join("c.xmp"))
            .unwrap()
            .file_type()
            .is_symlink());
        assert_eq!(read_sidecar(&target).unwrap().rating, Some(5));
    }

    #[cfg(unix)]
    #[test]
    fn read_only_sidecar_is_respected() {
        use std::os::unix::fs::PermissionsExt;
        let dir = TempDir::new("readonly");
        let media = dir.join("d.jpg");
        let sidecar = dir.join("d.xmp");
        let original = merge(
            None,
            &XmpData {
                rating: Some(1),
                ..Default::default()
            },
        )
        .unwrap();
        fs::write(&sidecar, &original).unwrap();
        fs::set_permissions(&sidecar, fs::Permissions::from_mode(0o444)).unwrap();
        let err = write(
            &media,
            &XmpData {
                rating: Some(5),
                ..Default::default()
            },
        )
        .unwrap_err();
        assert!(format!("{err:#}").contains("schreibgeschützt"), "{err:#}");
        assert_eq!(fs::read_to_string(&sidecar).unwrap(), original);
        // Unveränderte Daten sind kein Fehler.
        write(
            &media,
            &XmpData {
                rating: Some(1),
                ..Default::default()
            },
        )
        .unwrap();
        fs::set_permissions(&sidecar, fs::Permissions::from_mode(0o644)).unwrap();
    }

    #[cfg(unix)]
    #[test]
    fn same_file_under_two_spellings_is_listed_once() {
        // Hardlink als Stellvertreter für ein case-insensitives Dateisystem (vfat/exFAT-SD-Karte unter Linux),
        // auf dem `IMG.xmp` und `IMG.XMP` dieselbe Datei sind.
        let dir = TempDir::new("samefile");
        let media = dir.join("IMG.JPG");
        fs::write(
            dir.join("IMG.xmp"),
            merge(None, &XmpData::default()).unwrap(),
        )
        .unwrap();
        fs::hard_link(dir.join("IMG.xmp"), dir.join("IMG.XMP")).unwrap();
        assert_eq!(sidecar_paths(&media), vec![dir.join("IMG.xmp")]);
    }

    #[test]
    fn concurrent_writes_do_not_corrupt() {
        let dir = TempDir::new("concurrent");
        let media = dir.join("e.jpg");
        std::thread::scope(|s| {
            for i in 0..8u8 {
                let media = &media;
                s.spawn(move || {
                    for j in 0..10u8 {
                        let data = XmpData {
                            rating: Some((i + j) % 6),
                            tags: vec![format!("t{i}")],
                            ..Default::default()
                        };
                        write(media, &data).unwrap();
                    }
                });
            }
        });
        let data = read(&media).unwrap().unwrap();
        assert!(data.rating.is_some());
        assert_eq!(data.tags.len(), 1);
        assert_eq!(fs::read_dir(&dir.0).unwrap().count(), 1, "keine Temp-Reste");
    }

    /// Echte Dateien (exiv2-Testdaten, GPL-2) aus `MEDIASORTER_XMP_SAMPLES` bzw. dem Scratch-Ordner.
    #[test]
    #[ignore = "braucht heruntergeladene Beispieldateien"]
    fn real_world_samples() {
        let dir = std::env::var_os("MEDIASORTER_XMP_SAMPLES")
            .map(PathBuf::from)
            .unwrap_or_else(|| {
                PathBuf::from("../_persist/dl/xmp/exiv2")
            });
        let mut checked = 0;
        for entry in fs::read_dir(&dir).unwrap() {
            let path = entry.unwrap().path();
            if path.extension().and_then(|e| e.to_str()) != Some("xmp") {
                continue;
            }
            let text = match read_text(&path) {
                Ok(text) => text,
                Err(e) => {
                    eprintln!("nicht lesbar {}: {e:#}", path.display());
                    assert!(read(&path.with_extension("jpg")).is_err());
                    continue;
                }
            };
            let parsed = parse(&text);
            let data = XmpData {
                rating: Some(3),
                tags: strings(&["Test & <Probe>", "Grüße"]),
                caption: Some("Beschriftung \"neu\"".into()),
                favorite: Some(true),
                persons: strings(&["Jürgen"]),
                edits: None,
            };
            match merge(Some(&text), &data) {
                Ok(merged) => {
                    assert_well_formed(&merged);
                    let reread = parse(&merged).unwrap();
                    assert_eq!(reread, data, "{}", path.display());
                    assert_eq!(merge(Some(&merged), &data).unwrap(), merged);
                    eprintln!(
                        "ok    {} (parse vorher: {})",
                        path.display(),
                        parsed.is_ok()
                    );
                }
                Err(e) => eprintln!("abgelehnt {}: {e:#}", path.display()),
            }
            checked += 1;
        }
        assert!(checked > 0);
    }

    /// Release-Messung: `cargo test --release --lib xmp::tests::perf -- --ignored --nocapture`
    #[test]
    #[ignore = "Performance-Messung (Release-Build)"]
    fn perf_bench() {
        use std::time::Instant;
        let data = XmpData {
            rating: Some(2),
            tags: strings(&["Strand", "Sommer", "Familie"]),
            caption: Some("Neue Beschriftung".into()),
            favorite: Some(true),
            persons: strings(&["Anna Müller"]),
            edits: None,
        };
        let n = 5_000;
        let t = Instant::now();
        for _ in 0..n {
            std::hint::black_box(parse(LIGHTROOM).unwrap());
        }
        let parse_us = t.elapsed().as_secs_f64() * 1e6 / n as f64;
        let t = Instant::now();
        for _ in 0..n {
            std::hint::black_box(merge(Some(DIGIKAM), &data).unwrap());
        }
        let merge_us = t.elapsed().as_secs_f64() * 1e6 / n as f64;

        let dir = TempDir::new("perf");
        let jpeg = jpeg_with_xmp(&packet(3, "x"));
        let files = 1_000;
        for i in 0..files {
            fs::write(dir.join(&format!("f{i}.jpg")), &jpeg).unwrap();
        }
        let t = Instant::now();
        for i in 0..files {
            assert!(read(&dir.join(&format!("f{i}.jpg"))).unwrap().is_some());
        }
        let read_embedded_us = t.elapsed().as_secs_f64() * 1e6 / files as f64;
        let t = Instant::now();
        for i in 0..files {
            write(&dir.join(&format!("f{i}.jpg")), &data).unwrap();
        }
        let write_us = t.elapsed().as_secs_f64() * 1e6 / files as f64;
        let t = Instant::now();
        for i in 0..files {
            assert!(read(&dir.join(&format!("f{i}.jpg"))).unwrap().is_some());
        }
        let read_sidecar_us = t.elapsed().as_secs_f64() * 1e6 / files as f64;
        let t = Instant::now();
        for i in 0..files {
            assert!(sidecar_mtime(&dir.join(&format!("f{i}.jpg"))).is_some());
        }
        let mtime_us = t.elapsed().as_secs_f64() * 1e6 / files as f64;
        let t = Instant::now();
        for i in 0..files {
            write(&dir.join(&format!("f{i}.jpg")), &data).unwrap(); // unverändert → kein Schreiben
        }
        let noop_us = t.elapsed().as_secs_f64() * 1e6 / files as f64;
        eprintln!(
            "parse(Lightroom) {parse_us:.1} µs, merge(digiKam) {merge_us:.1} µs, read(eingebettet) {read_embedded_us:.1} µs, \
             write(neu, fsync) {write_us:.1} µs, read(Sidecar) {read_sidecar_us:.1} µs, sidecar_mtime {mtime_us:.1} µs, \
             write(unverändert) {noop_us:.1} µs"
        );
        assert!(parse_us < 1_000.0 && merge_us < 2_000.0 && read_embedded_us < 2_000.0);
    }

    #[test]
    fn sidecar_path_conventions() {
        assert_eq!(
            sidecar_path(Path::new("/a/IMG_1.JPG")),
            PathBuf::from("/a/IMG_1.xmp")
        );
        assert_eq!(
            darktable_sidecar_path(Path::new("/a/IMG_1.JPG")),
            PathBuf::from("/a/IMG_1.JPG.xmp")
        );
        assert_eq!(
            sidecar_path(Path::new("/a/ohne")),
            PathBuf::from("/a/ohne.xmp")
        );
    }
}
