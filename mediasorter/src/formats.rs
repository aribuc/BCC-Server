//! Erweiterte Formatunterstützung.
//!
//! * Zentrale Dekodierung mit angewendeter EXIF-Orientierung ([`decode`], [`decode_for_edge`]).
//! * RAW-Dateien: schnellster Weg über die größte eingebettete JPEG-Vorschau
//!   (TIFF-basierte RAWs über IFD-Analyse, CR3 über ISO-BMFF, RAF über den festen Header,
//!   X3F/MRW über ihre Container, notfalls Byte-Suche nach JPEG-Daten).
//! * HEIC/HEIF/AVIF und Video-Vorschaubilder über `ffmpeg`/`ffprobe`, falls installiert.
//!   Ohne ffmpeg funktioniert alles andere weiter; diese Dateien liefern dann einen klaren Fehler.
//!
//! Alles hier ist synchron und blockierend und für Worker-Threads gedacht.

use std::{
    collections::HashSet,
    ffi::{OsStr, OsString},
    fs::File,
    io::{Cursor, Read, Seek, SeekFrom},
    path::{Path, PathBuf},
    process::{Command, Stdio},
    sync::OnceLock,
    time::{Duration, Instant},
};

use anyhow::{anyhow, bail, Context, Result};
use chrono::{DateTime, FixedOffset, NaiveDateTime};
use image::{metadata::Orientation, DynamicImage, ImageDecoder, ImageFormat, ImageReader};

// ---------------------------------------------------------------------------------------------
// Formaterkennung
// ---------------------------------------------------------------------------------------------

/// Grobe Formatklasse einer Mediendatei; entscheidet über den Dekodierweg.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Format {
    /// Von der `image`-Crate direkt lesbar (JPEG, PNG, GIF, BMP, TIFF, WebP).
    Raster,
    /// Kamera-RAW; angezeigt wird die eingebettete JPEG-Vorschau.
    Raw,
    /// HEIC/HEIF/AVIF; Dekodierung über ffmpeg.
    Heif,
    /// Video; Vorschaubild und Metadaten über ffmpeg/ffprobe.
    Video,
}

pub const RASTER_EXTENSIONS: &[&str] =
    &["jpg", "jpeg", "jpe", "jfif", "png", "gif", "bmp", "tif", "tiff", "webp"];
pub const RAW_EXTENSIONS: &[&str] = &[
    "cr2", "cr3", "nef", "nrw", "arw", "srf", "sr2", "dng", "orf", "rw2", "raf", "pef", "srw", "x3f",
    "3fr", "erf", "kdc", "mrw", "iiq",
];
pub const HEIF_EXTENSIONS: &[&str] = &["heic", "heif", "hif", "avif"];
pub const VIDEO_EXTENSIONS: &[&str] = &[
    "mp4", "m4v", "mov", "mkv", "avi", "webm", "3gp", "3g2", "mts", "m2ts", "mpg", "mpeg", "wmv",
    "ogv", "flv",
];

/// Ordnet eine Datei anhand der Endung (Groß-/Kleinschreibung egal) einer Formatklasse zu.
pub fn format_of(path: &Path) -> Option<Format> {
    let extension = path.extension()?.to_str()?.to_ascii_lowercase();
    let extension = extension.as_str();
    if RASTER_EXTENSIONS.contains(&extension) {
        Some(Format::Raster)
    } else if RAW_EXTENSIONS.contains(&extension) {
        Some(Format::Raw)
    } else if HEIF_EXTENSIONS.contains(&extension) {
        Some(Format::Heif)
    } else if VIDEO_EXTENSIONS.contains(&extension) {
        Some(Format::Video)
    } else {
        None
    }
}

pub fn is_raw(path: &Path) -> bool {
    format_of(path) == Some(Format::Raw)
}

/// Erkennt HEIF/AVIF am Dateiinhalt (z. B. HEIC-Dateien mit falscher `.jpg`-Endung).
pub(crate) fn sniff_heif(path: &Path) -> bool {
    let mut head = [0u8; 64];
    let Ok(mut file) = File::open(path) else {
        return false;
    };
    let Ok(read) = file.read(&mut head) else {
        return false;
    };
    is_heif_ftyp(&head[..read])
}

fn is_heif_ftyp(head: &[u8]) -> bool {
    if head.len() < 16 || &head[4..8] != b"ftyp" {
        return false;
    }
    let size = (be32(&head[0..4]) as usize).clamp(16, head.len());
    const BRANDS: [&[u8; 4]; 8] =
        [b"heic", b"heix", b"heim", b"heis", b"mif1", b"msf1", b"avif", b"avis"];
    let mut brands = vec![&head[8..12]];
    brands.extend(head[16..size].chunks_exact(4));
    brands.iter().any(|brand| BRANDS.iter().any(|known| &known[..] == *brand))
}

// ---------------------------------------------------------------------------------------------
// Dekodierung
// ---------------------------------------------------------------------------------------------

const NO_FFMPEG_HEIF: &str =
    "HEIC/HEIF/AVIF-Bilder benötigen ffmpeg (Version 7.1 oder neuer), das nicht gefunden wurde.";
const NO_FFMPEG_VIDEO: &str =
    "Für Video-Vorschaubilder wird ffmpeg benötigt, das nicht gefunden wurde.";
const NO_FFPROBE: &str =
    "Für Video-Metadaten wird ffprobe (Teil von ffmpeg) benötigt, das nicht gefunden wurde.";

/// Dekodiert eine Mediendatei in voller verfügbarer Auflösung, richtig herum gedreht
/// (EXIF-Orientierung bzw. HEIF-`irot`/Video-Rotation angewendet).
///
/// RAW: größte eingebettete Vorschau. Video: ein Einzelbild bei min(1 s, 10 % der Dauer).
pub fn decode(path: &Path) -> Result<DynamicImage> {
    decode_for_edge(path, u32::MAX)
}

/// Wie [`decode`], darf aber für eine Anzeige mit langer Kante `edge` billigere Wege nehmen:
/// RAW wählt die kleinste ausreichende Vorschau, ffmpeg skaliert HEIF/Video direkt herunter.
/// Das Ergebnis kann größer als `edge` sein; der Aufrufer verkleinert selbst.
pub fn decode_for_edge(path: &Path, edge: u32) -> Result<DynamicImage> {
    let edge = edge.max(1);
    match format_of(path) {
        Some(Format::Raw) => decode_raw(path, edge),
        Some(Format::Heif) => decode_heif(path, edge),
        Some(Format::Video) => video_frame(path, edge),
        Some(Format::Raster) | None => decode_raster(path, edge).or_else(|error| {
            if sniff_heif(path) {
                decode_heif(path, edge)
            } else {
                Err(error)
            }
        }),
    }
}

/// Höchstens so viele Bytes entpackter Bildpunkte (357 Megapixel in Farbe; das größte Handyfoto hat 200).
const MAX_PIXEL_BYTES: u64 = 1 << 30;

/// Ein beschädigter Dateikopf kann Terabytes „groß“ sein; der Versuch, sie zu belegen, beendete das ganze Programm.
pub(crate) fn check_size(decoder: &impl ImageDecoder, path: &Path) -> Result<()> {
    if decoder.total_bytes() > MAX_PIXEL_BYTES {
        let (width, height) = decoder.dimensions();
        bail!("Bild ist zu groß oder beschädigt ({width} × {height}): {}", path.display());
    }
    Ok(())
}

/// Dekodiert ein Bild über die `image`-Crate und wendet die EXIF-Orientierung an,
/// damit Handyfotos nicht seitlich angezeigt werden.
fn decode_raster(path: &Path, edge: u32) -> Result<DynamicImage> {
    let mut decoder = ImageReader::open(path)
        .with_context(|| format!("Bild kann nicht geöffnet werden: {}", path.display()))?
        .with_guessed_format()?
        .into_decoder()
        .context("Bildformat wird nicht unterstützt")?;
    check_size(&decoder, path)?;
    let orientation = decoder.orientation().ok();
    let image = DynamicImage::from_decoder(decoder).context("Bild konnte nicht dekodiert werden")?;
    // Erst verkleinern, dann drehen: Das bewegt viel weniger Bildpunkte.
    let mut image = crate::thumbnails::shrink(image, edge);
    if let Some(orientation) = orientation {
        image.apply_orientation(orientation);
    }
    Ok(image)
}

/// Verkleinert (w, h) so, dass die lange Kante höchstens `edge` ist. `None`, wenn nichts zu tun ist.
pub(crate) fn fit_within(width: u32, height: u32, edge: u32) -> Option<(u32, u32)> {
    if width == 0 || height == 0 || width.max(height) <= edge {
        return None;
    }
    let scale = edge as f64 / width.max(height) as f64;
    let w = ((width as f64 * scale).round() as u32).max(1);
    let h = ((height as f64 * scale).round() as u32).max(1);
    Some((w, h))
}

// ---------------------------------------------------------------------------------------------
// Metadaten für den Scanner
// ---------------------------------------------------------------------------------------------

/// EXIF und Anzeigegröße (bereits gedreht, d. h. Hochformat hat height > width) eines Bildes.
#[derive(Default)]
pub struct ImageMetadata {
    pub exif: Option<exif::Exif>,
    pub width: Option<u32>,
    pub height: Option<u32>,
}

/// Liest EXIF und Abmessungen für Raster-, RAW- und HEIF-Bilder (ohne Pixel zu dekodieren).
pub fn image_metadata(path: &Path) -> ImageMetadata {
    match format_of(path) {
        Some(Format::Raw) => raw_metadata(path),
        Some(Format::Video) => ImageMetadata::default(),
        Some(Format::Heif) | Some(Format::Raster) | None => {
            let exif = read_container_exif(path);
            let heif = (format_of(path) == Some(Format::Heif) || sniff_heif(path))
                .then(|| heif_info(path).ok())
                .flatten();
            let dims = match heif {
                Some(info) => Some((info.width, info.height)),
                None => oriented_size(imagesize_dims(path), exif.as_ref()),
            };
            ImageMetadata { exif, width: dims.map(|d| d.0), height: dims.map(|d| d.1) }
        }
    }
}

fn imagesize_dims(path: &Path) -> Option<(u32, u32)> {
    imagesize::size(path).ok().map(|size| (size.width as u32, size.height as u32))
}

fn oriented_size(dims: Option<(u32, u32)>, exif: Option<&exif::Exif>) -> Option<(u32, u32)> {
    let (width, height) = dims?;
    let rotated = exif.and_then(exif_orientation).is_some_and(|o| (5..=8).contains(&o));
    Some(if rotated { (height, width) } else { (width, height) })
}

/// EXIF-Orientierung (1–8) aus IFD0.
pub fn exif_orientation(exif: &exif::Exif) -> Option<u32> {
    exif.get_field(exif::Tag::Orientation, exif::In::PRIMARY)
        .and_then(|field| field.value.get_uint(0))
        .filter(|value| (1..=8).contains(value))
}

fn exif_reader() -> exif::Reader {
    let mut reader = exif::Reader::new();
    reader.continue_on_error(true);
    reader
}

fn distill(result: std::result::Result<exif::Exif, exif::Error>) -> Option<exif::Exif> {
    match result {
        Ok(exif) => Some(exif),
        Err(error) => error.distill_partial_result(|_| {}).ok(),
    }
}

/// EXIF aus JPEG/PNG/WebP/TIFF/HEIF über den Container-Leser von kamadak-exif.
fn read_container_exif(path: &Path) -> Option<exif::Exif> {
    let file = File::open(path).ok()?;
    distill(exif_reader().read_from_container(&mut std::io::BufReader::new(file)))
}

fn exif_from_jpeg_bytes(jpeg: &[u8]) -> Option<exif::Exif> {
    distill(exif_reader().read_from_container(&mut Cursor::new(jpeg)))
}

// ---------------------------------------------------------------------------------------------
// Byte-Hilfen und Datenquelle (Datei oder Speicher) mit wahlfreiem Zugriff
// ---------------------------------------------------------------------------------------------

fn be16(bytes: &[u8]) -> u16 {
    u16::from_be_bytes([bytes[0], bytes[1]])
}

fn be32(bytes: &[u8]) -> u32 {
    u32::from_be_bytes([bytes[0], bytes[1], bytes[2], bytes[3]])
}

fn be64(bytes: &[u8]) -> u64 {
    let mut array = [0u8; 8];
    array.copy_from_slice(&bytes[..8]);
    u64::from_be_bytes(array)
}

fn le32(bytes: &[u8]) -> u32 {
    u32::from_le_bytes([bytes[0], bytes[1], bytes[2], bytes[3]])
}

/// Obergrenze für einzelne Lesezugriffe (schützt vor kaputten Längenangaben).
const MAX_READ: u64 = 256 * 1024 * 1024;

#[derive(Clone, Copy)]
enum Src<'a> {
    File(&'a File, u64),
    Mem(&'a [u8]),
}

impl Src<'_> {
    fn len(&self) -> u64 {
        match self {
            Src::File(_, len) => *len,
            Src::Mem(data) => data.len() as u64,
        }
    }

    /// Liest genau `len` Bytes ab `offset`, sonst `None`.
    fn read_at(&self, offset: u64, len: usize) -> Option<Vec<u8>> {
        let end = offset.checked_add(len as u64)?;
        if end > self.len() || len as u64 > MAX_READ {
            return None;
        }
        match self {
            Src::File(file, _) => {
                let mut file: &File = file;
                file.seek(SeekFrom::Start(offset)).ok()?;
                let mut buffer = vec![0; len];
                file.read_exact(&mut buffer).ok()?;
                Some(buffer)
            }
            Src::Mem(data) => Some(data[offset as usize..end as usize].to_vec()),
        }
    }

    /// Liest bis zu `len` Bytes ab `offset` (am Dateiende gekürzt).
    fn read_up_to(&self, offset: u64, len: usize) -> Option<Vec<u8>> {
        let available = self.len().checked_sub(offset)?;
        self.read_at(offset, (len as u64).min(available) as usize)
    }
}

// ---------------------------------------------------------------------------------------------
// TIFF-Leser (für TIFF-basierte RAWs, CR3-CMT-Blöcke und MRW)
// ---------------------------------------------------------------------------------------------

#[derive(Clone, Copy, Debug)]
struct Entry {
    tag: u16,
    typ: u16,
    count: u32,
    raw: [u8; 4],
}

#[derive(Clone, Copy)]
struct Tiff<'a> {
    src: Src<'a>,
    /// Position des TIFF-Headers in der Quelle; alle Offsets sind relativ dazu.
    base: u64,
    le: bool,
}

fn type_size(typ: u16) -> Option<usize> {
    match typ {
        1 | 2 | 6 | 7 => Some(1),
        3 | 8 => Some(2),
        4 | 9 | 11 | 13 => Some(4),
        5 | 10 | 12 => Some(8),
        _ => None,
    }
}

fn find(entries: &[Entry], tag: u16) -> Option<&Entry> {
    entries.iter().find(|entry| entry.tag == tag)
}

impl<'a> Tiff<'a> {
    /// Öffnet einen TIFF-Header an `base`. Akzeptiert neben 42 auch die Varianten von
    /// Olympus (ORF: „RO“/„RS“) und Panasonic (RW2: 0x55). Liefert den Offset von IFD0.
    fn open(src: Src<'a>, base: u64) -> Option<(Self, u32)> {
        let header = src.read_at(base, 8)?;
        let le = match &header[0..2] {
            b"II" => true,
            b"MM" => false,
            _ => return None,
        };
        let tiff = Tiff { src, base, le };
        let magic = tiff.u16(&header[2..4]);
        if !matches!(magic, 42 | 0x4F52 | 0x5352 | 0x55) {
            return None;
        }
        Some((tiff, tiff.u32(&header[4..8])))
    }

    fn with_base(&self, base: u64, le: bool) -> Tiff<'a> {
        Tiff { src: self.src, base, le }
    }

    fn u16(&self, bytes: &[u8]) -> u16 {
        if self.le {
            u16::from_le_bytes([bytes[0], bytes[1]])
        } else {
            be16(bytes)
        }
    }

    fn u32(&self, bytes: &[u8]) -> u32 {
        if self.le {
            le32(bytes)
        } else {
            be32(bytes)
        }
    }

    /// Liest ein IFD: Einträge und Offset des nächsten IFD (0 = keins).
    fn ifd(&self, offset: u32) -> Option<(Vec<Entry>, u32)> {
        let start = self.base + offset as u64;
        let count = self.u16(&self.src.read_at(start, 2)?) as usize;
        if count == 0 || count > 1000 {
            return None;
        }
        let body = self.src.read_up_to(start + 2, count * 12 + 4)?;
        if body.len() < count * 12 {
            return None;
        }
        let entries = body[..count * 12]
            .chunks_exact(12)
            .map(|chunk| Entry {
                tag: self.u16(&chunk[0..2]),
                typ: self.u16(&chunk[2..4]),
                count: self.u32(&chunk[4..8]),
                raw: [chunk[8], chunk[9], chunk[10], chunk[11]],
            })
            .collect();
        let next = if body.len() >= count * 12 + 4 { self.u32(&body[count * 12..]) } else { 0 };
        Some((entries, next))
    }

    fn value_size(&self, entry: &Entry) -> Option<usize> {
        type_size(entry.typ)?.checked_mul(entry.count as usize)
    }

    /// Absoluter Offset eines ausgelagerten Werts (nur sinnvoll für Werte > 4 Bytes).
    fn value_offset(&self, entry: &Entry) -> u64 {
        self.base + self.u32(&entry.raw) as u64
    }

    fn value(&self, entry: &Entry) -> Option<Vec<u8>> {
        let size = self.value_size(entry)?;
        if size <= 4 {
            Some(entry.raw[..size].to_vec())
        } else {
            self.src.read_at(self.value_offset(entry), size)
        }
    }

    fn uints(&self, entry: &Entry) -> Vec<u32> {
        if entry.count > 4096 {
            return Vec::new();
        }
        let Some(data) = self.value(entry) else {
            return Vec::new();
        };
        match entry.typ {
            1 | 7 => data.iter().map(|&b| b as u32).collect(),
            3 | 8 => data.chunks_exact(2).map(|c| self.u16(c) as u32).collect(),
            4 | 9 | 13 => data.chunks_exact(4).map(|c| self.u32(c)).collect(),
            5 => data
                .chunks_exact(8)
                .map(|c| {
                    let (num, den) = (self.u32(&c[0..4]), self.u32(&c[4..8]));
                    if den == 0 {
                        0
                    } else {
                        (num as f64 / den as f64).round() as u32
                    }
                })
                .collect(),
            _ => Vec::new(),
        }
    }

    fn uint(&self, entries: &[Entry], tag: u16) -> Option<u32> {
        find(entries, tag).and_then(|entry| self.uints(entry).first().copied())
    }
}

/// Ergebnis der Analyse eines TIFF-basierten RAWs.
#[derive(Default)]
struct TiffScan {
    ifd0: Vec<Entry>,
    exif_ifd: Vec<Entry>,
    gps_ifd: Vec<Entry>,
    /// Mögliche eingebettete JPEGs: (absoluter Offset, Länge).
    regions: Vec<(u64, u64)>,
    /// Größte Hauptbild-Abmessung (NewSubfileType = 0).
    main_dims: Option<(u32, u32)>,
    /// DNG DefaultCropSize bzw. RW2-Sensorausschnitt.
    crop_dims: Option<(u32, u32)>,
    /// EXIF PixelXDimension/PixelYDimension.
    pixel_dims: Option<(u32, u32)>,
    /// Unkomprimierte RGB-Vorschauen.
    rgb: Vec<Preview>,
}

fn scan_tiff(tiff: &Tiff, first: u32) -> TiffScan {
    let mut scan = TiffScan::default();
    let mut queue = vec![(first, true)];
    let mut visited = HashSet::new();
    let mut first_ifd = true;
    while let Some((offset, chained)) = queue.pop() {
        if offset == 0 || visited.len() >= 64 || !visited.insert(offset) {
            continue;
        }
        let Some((entries, next)) = tiff.ifd(offset) else {
            continue;
        };
        if chained && next != 0 {
            queue.push((next, true));
        }
        if first_ifd {
            first_ifd = false;
            scan.ifd0 = entries.clone();
            // RW2: Sensorausschnitt in IFD0 (Tags 4–7: oben, links, unten, rechts).
            let is_rw2 = find(&entries, 0x2E).is_some() || find(&entries, 0x02).is_some();
            if let (true, Some(top), Some(left), Some(bottom), Some(right)) = (
                is_rw2,
                tiff.uint(&entries, 0x04),
                tiff.uint(&entries, 0x05),
                tiff.uint(&entries, 0x06),
                tiff.uint(&entries, 0x07),
            ) {
                if right > left && bottom > top {
                    scan.crop_dims = Some((right - left, bottom - top));
                }
            }
        }
        for entry in &entries {
            match entry.tag {
                0x14A => {
                    for sub in tiff.uints(entry) {
                        queue.push((sub, false));
                    }
                }
                0x8769 if scan.exif_ifd.is_empty() => {
                    if let Some((exif_entries, _)) =
                        tiff.uints(entry).first().and_then(|&o| tiff.ifd(o))
                    {
                        if let (Some(w), Some(h)) =
                            (tiff.uint(&exif_entries, 0xA002), tiff.uint(&exif_entries, 0xA003))
                        {
                            if w > 0 && h > 0 {
                                scan.pixel_dims = Some((w, h));
                            }
                        }
                        if let Some(makernote) = find(&exif_entries, 0x927C) {
                            makernote_regions(tiff, makernote, &scan.ifd0, &mut scan.regions);
                        }
                        scan.exif_ifd = exif_entries;
                    }
                }
                0x8825 if scan.gps_ifd.is_empty() => {
                    if let Some((gps, _)) = tiff.uints(entry).first().and_then(|&o| tiff.ifd(o)) {
                        scan.gps_ifd = gps;
                    }
                }
                _ => {}
            }
        }
        collect_regions(tiff, &entries, &mut scan.regions);
        scan.rgb.extend(rgb_strip_preview(tiff, &entries));

        // Hauptbild: NewSubfileType 0; ältere RAWs (z. B. frühe ORF) haben kein NewSubfileType,
        // dort erkennt man die Rohdaten an mehr als 8 Bit je Abtastwert.
        let main_image = match tiff.uint(&entries, 0xFE) {
            Some(subfile) => subfile == 0,
            None => tiff.uint(&entries, 0x102).is_some_and(|bits| bits >= 10),
        };
        if main_image {
            if let (Some(w), Some(h)) = (tiff.uint(&entries, 0x100), tiff.uint(&entries, 0x101)) {
                let area = w as u64 * h as u64;
                if scan.main_dims.is_none_or(|(mw, mh)| mw as u64 * mh as u64 <= area) {
                    scan.main_dims = Some((w, h));
                }
            }
            if let Some(crop) = find(&entries, 0xC620).map(|e| tiff.uints(e)) {
                if crop.len() == 2 && crop[0] > 0 && crop[1] > 0 {
                    scan.crop_dims = Some((crop[0], crop[1]));
                }
            }
        }
    }
    scan
}

/// Sammelt JPEG-Kandidaten eines IFD.
fn collect_regions(tiff: &Tiff, entries: &[Entry], regions: &mut Vec<(u64, u64)>) {
    if let (Some(offset), Some(length)) = (tiff.uint(entries, 0x201), tiff.uint(entries, 0x202)) {
        if length > 0 {
            regions.push((tiff.base + offset as u64, length as u64));
        }
    }
    // Panasonic JpgFromRaw.
    if let Some(entry) = find(entries, 0x2E) {
        if entry.typ == 7 && entry.count > 4 {
            regions.push((tiff.value_offset(entry), entry.count as u64));
        }
    }
    // JPEG-komprimierte Streifen (z. B. DNG-Vorschau, ARW/SR2, CR2 IFD0).
    if matches!(tiff.uint(entries, 0x103), Some(6 | 7 | 99)) {
        if let (Some(offsets), Some(counts)) = (find(entries, 0x111), find(entries, 0x117)) {
            let offsets = tiff.uints(offsets);
            let counts = tiff.uints(counts);
            if !offsets.is_empty() && offsets.len() == counts.len() {
                let contiguous = offsets
                    .windows(2)
                    .zip(&counts)
                    .all(|(pair, &count)| pair[0] as u64 + count as u64 == pair[1] as u64);
                if contiguous {
                    let total: u64 = counts.iter().map(|&c| c as u64).sum();
                    regions.push((tiff.base + offsets[0] as u64, total));
                }
            }
        }
    }
}

/// Herstellerspezifische Vorschauen in der MakerNote (Olympus, Nikon, Pentax, Minolta).
fn makernote_regions(tiff: &Tiff, makernote: &Entry, ifd0: &[Entry], regions: &mut Vec<(u64, u64)>) {
    if tiff.value_size(makernote).unwrap_or(0) <= 4 {
        return;
    }
    let start = tiff.value_offset(makernote);
    let Some(head) = tiff.src.read_up_to(start, 32) else {
        return;
    };
    let byte_order = |at: usize| match head.get(at..at + 2) {
        Some(b"II") => Some(true),
        Some(b"MM") => Some(false),
        _ => None,
    };

    if head.starts_with(b"OLYMPUS\0") || head.starts_with(b"OM SYSTEM\0") {
        // Neue Olympus-MakerNote: Offsets relativ zum MakerNote-Anfang.
        let header = if head.starts_with(b"OLYMPUS\0") { 8 } else { 12 };
        let Some(le) = byte_order(header) else { return };
        let note = tiff.with_base(start, le);
        let Some((entries, _)) = note.ifd(header as u32 + 4) else { return };
        if let Some((settings, _)) = note.uint(&entries, 0x2020).and_then(|o| note.ifd(o)) {
            if let (Some(offset), Some(length)) =
                (note.uint(&settings, 0x101), note.uint(&settings, 0x102))
            {
                if length > 0 {
                    regions.push((start + offset as u64, length as u64));
                }
            }
        }
    } else if head.starts_with(b"OLYMP\0") || head.starts_with(b"EPSON\0") {
        // Alte Olympus-MakerNote (auch Epson): IFD bei +8, Offsets relativ zum TIFF-Header.
        let ifd_offset = (start + 8).saturating_sub(tiff.base) as u32;
        if let Some((entries, _)) = tiff.ifd(ifd_offset) {
            olympus_minolta_previews(tiff, &entries, regions);
        }
    } else if head.starts_with(b"Nikon\0\x02") {
        // Nikon: eigener TIFF-Header bei +10, PreviewIFD (0x11).
        if let Some((note, first)) = Tiff::open(tiff.src, start + 10) {
            if let Some((entries, _)) = note.ifd(first) {
                if let Some((preview, _)) = note.uint(&entries, 0x11).and_then(|o| note.ifd(o)) {
                    collect_regions(&note, &preview, regions);
                }
            }
        }
    } else if head.starts_with(b"AOC\0") || head.starts_with(b"PENTAX \0") {
        // Pentax: PreviewImageLength (3), PreviewImageStart (4).
        let (header, base) = if head.starts_with(b"AOC\0") { (4, tiff.base) } else { (8, start) };
        let le = byte_order(header).unwrap_or(tiff.le);
        let note = tiff.with_base(base, le);
        let ifd_offset = (start + header as u64 + 2).saturating_sub(base) as u32;
        if let Some((entries, _)) = note.ifd(ifd_offset) {
            if let (Some(length), Some(offset)) = (note.uint(&entries, 3), note.uint(&entries, 4)) {
                if length > 0 {
                    regions.push((base + offset as u64, length as u64));
                }
            }
        }
    } else if ascii_tag(tiff, ifd0, 0x10F).is_some_and(|make| {
        let make = make.to_ascii_uppercase();
        make.contains("MINOLTA") || make.contains("KONICA")
    }) {
        // Minolta: IFD direkt am MakerNote-Anfang, Offsets relativ zum TIFF-Header.
        let ifd_offset = start.saturating_sub(tiff.base) as u32;
        if let Some((entries, _)) = tiff.ifd(ifd_offset) {
            olympus_minolta_previews(tiff, &entries, regions);
        }
    }
}

fn olympus_minolta_previews(tiff: &Tiff, entries: &[Entry], regions: &mut Vec<(u64, u64)>) {
    if let (Some(offset), Some(length)) = (tiff.uint(entries, 0x88), tiff.uint(entries, 0x89)) {
        if length > 0 {
            regions.push((tiff.base + offset as u64, length as u64));
        }
    }
    // 0x81: Minolta-Miniatur, 0x100: Olympus-Miniatur, 0x280: Epson-Vorschau (jeweils eingebettet).
    for tag in [0x81, 0x100, 0x280] {
        if let Some(entry) = find(entries, tag) {
            if matches!(entry.typ, 1 | 7) && tiff.value_size(entry).unwrap_or(0) > 4 {
                regions.push((tiff.value_offset(entry), entry.count as u64));
            }
        }
    }
}

fn ascii_tag(tiff: &Tiff, entries: &[Entry], tag: u16) -> Option<String> {
    let entry = find(entries, tag)?;
    if entry.typ != 2 || entry.count > 1024 {
        return None;
    }
    let value = tiff.value(entry)?;
    Some(String::from_utf8_lossy(&value).trim_end_matches('\0').trim().to_owned())
}

// --- EXIF-Neuaufbau ---------------------------------------------------------------------------

/// Ein TIFF-Eintrag samt Wertbytes (in der Bytereihenfolge der Quelle).
struct OwnedEntry {
    tag: u16,
    typ: u16,
    count: u32,
    data: Vec<u8>,
}

/// Tags, die beim Neuaufbau nicht übernommen werden (Zeiger, Bilddaten, große Blöcke).
const SKIPPED_TAGS: &[u16] = &[
    0x2E, 0x111, 0x117, 0x144, 0x145, 0x14A, 0x201, 0x202, 0x2BC, 0x83BB, 0x8649, 0x8769, 0x8773,
    0x8825, 0x927C, 0xA005, 0xC634,
];

fn owned_entries(tiff: &Tiff, entries: &[Entry]) -> Vec<OwnedEntry> {
    entries
        .iter()
        .filter(|entry| !SKIPPED_TAGS.contains(&entry.tag) && entry.typ != 13)
        .filter(|entry| tiff.value_size(entry).is_some_and(|size| size <= 64 * 1024))
        .filter_map(|entry| {
            Some(OwnedEntry { tag: entry.tag, typ: entry.typ, count: entry.count, data: tiff.value(entry)? })
        })
        .collect()
}

/// Baut aus IFD0-, Exif- und GPS-Einträgen einen kompakten TIFF-Block, den kamadak-exif lesen
/// kann. So wird nur gelesen, was gebraucht wird, egal wo die IFDs in der RAW-Datei liegen.
fn build_tiff(le: bool, ifd0: Vec<OwnedEntry>, exif: Vec<OwnedEntry>, gps: Vec<OwnedEntry>) -> Vec<u8> {
    let bytes16 = |value: u16| if le { value.to_le_bytes() } else { value.to_be_bytes() };
    let bytes32 = |value: u32| if le { value.to_le_bytes() } else { value.to_be_bytes() };
    // Schreibt ein IFD und liefert die Positionen der Wertfelder je Tag.
    let write_ifd = |out: &mut Vec<u8>, mut entries: Vec<OwnedEntry>| -> Vec<(u16, usize)> {
        entries.sort_by_key(|entry| entry.tag);
        entries.dedup_by_key(|entry| entry.tag);
        let data_start = out.len() + 2 + entries.len() * 12 + 4;
        let mut extra = Vec::new();
        let mut slots = Vec::new();
        out.extend_from_slice(&bytes16(entries.len() as u16));
        for entry in &entries {
            out.extend_from_slice(&bytes16(entry.tag));
            out.extend_from_slice(&bytes16(entry.typ));
            out.extend_from_slice(&bytes32(entry.count));
            slots.push((entry.tag, out.len()));
            if entry.data.len() <= 4 {
                let mut inline = entry.data.clone();
                inline.resize(4, 0);
                out.extend_from_slice(&inline);
            } else {
                out.extend_from_slice(&bytes32((data_start + extra.len()) as u32));
                extra.extend_from_slice(&entry.data);
                if extra.len() % 2 == 1 {
                    extra.push(0);
                }
            }
        }
        out.extend_from_slice(&bytes32(0));
        out.extend_from_slice(&extra);
        slots
    };
    let pointer = |tag: u16| OwnedEntry { tag, typ: 4, count: 1, data: vec![0; 4] };

    let mut out = Vec::new();
    out.extend_from_slice(if le { b"II" } else { b"MM" });
    out.extend_from_slice(&bytes16(42));
    out.extend_from_slice(&bytes32(8));
    let mut ifd0 = ifd0;
    if !exif.is_empty() {
        ifd0.push(pointer(0x8769));
    }
    if !gps.is_empty() {
        ifd0.push(pointer(0x8825));
    }
    let slots = write_ifd(&mut out, ifd0);
    for (tag, entries) in [(0x8769u16, exif), (0x8825u16, gps)] {
        if entries.is_empty() {
            continue;
        }
        let offset = out.len() as u32;
        if let Some(&(_, at)) = slots.iter().find(|(t, _)| *t == tag) {
            out[at..at + 4].copy_from_slice(&bytes32(offset));
        }
        write_ifd(&mut out, entries);
    }
    out
}

fn exif_from_parts(
    le: bool,
    ifd0: Vec<OwnedEntry>,
    exif: Vec<OwnedEntry>,
    gps: Vec<OwnedEntry>,
) -> Option<exif::Exif> {
    if ifd0.is_empty() && exif.is_empty() && gps.is_empty() {
        return None;
    }
    distill(exif_reader().read_raw(build_tiff(le, ifd0, exif, gps)))
}

// ---------------------------------------------------------------------------------------------
// JPEG-Kandidaten
// ---------------------------------------------------------------------------------------------

/// Liefert (Breite, Höhe), wenn `data` mit einem Baseline-/Progressive-JPEG beginnt.
/// Verlustfreie JPEGs (SOF3, Rohdaten in CR2/DNG) werden abgelehnt.
fn jpeg_header(data: &[u8]) -> Option<(u32, u32)> {
    if data.len() < 4 || data[0] != 0xFF || data[1] != 0xD8 {
        return None;
    }
    let mut i = 2;
    loop {
        if i + 4 > data.len() || data[i] != 0xFF {
            return None;
        }
        let marker = data[i + 1];
        match marker {
            0xFF => {
                i += 1;
                continue;
            }
            0x01 | 0xD0..=0xD7 => {
                i += 2;
                continue;
            }
            0xD8 | 0xD9 | 0xDA | 0x00 => return None,
            _ => {}
        }
        let length = be16(&data[i + 2..]) as usize;
        if length < 2 {
            return None;
        }
        match marker {
            0xC0..=0xC2 => {
                let segment = data.get(i + 4..i + 9)?;
                let height = be16(&segment[1..3]) as u32;
                let width = be16(&segment[3..5]) as u32;
                return (width > 0 && height > 0).then_some((width, height));
            }
            0xC3 | 0xC5..=0xC7 | 0xC9..=0xCB | 0xCD..=0xCF => return None,
            _ => i += 2 + length,
        }
    }
}

/// Art der eingebetteten Vorschau.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum PreviewKind {
    Jpeg,
    /// Unkomprimiertes RGB mit 8 Bit je Kanal; `stride` = Bytes je Zeile.
    Rgb { stride: u32 },
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
struct Preview {
    offset: u64,
    len: u64,
    width: u32,
    height: u32,
    kind: PreviewKind,
}

impl Preview {
    fn jpeg(offset: u64, len: u64, width: u32, height: u32) -> Self {
        Preview { offset, len, width, height, kind: PreviewKind::Jpeg }
    }

    /// Unkomprimierte RGB-Vorschau, falls Größe und Datenlänge zusammenpassen.
    fn rgb(offset: u64, available: u64, width: u32, height: u32, stride: u32) -> Option<Self> {
        let stride = if stride == 0 { width.checked_mul(3)? } else { stride };
        let len = stride as u64 * height as u64;
        let plausible = width > 0
            && height > 0
            && width <= 4096
            && height <= 4096
            && stride as u64 >= width as u64 * 3
            && len <= available;
        plausible.then_some(Preview { offset, len, width, height, kind: PreviewKind::Rgb { stride } })
    }

    fn area(&self) -> u64 {
        self.width as u64 * self.height as u64
    }

    fn long_edge(&self) -> u32 {
        self.width.max(self.height)
    }
}

/// Prüft Kandidatenbereiche und liefert die echten JPEG-Vorschauen (ohne Duplikate).
fn validate_regions(src: Src, regions: &[(u64, u64)]) -> Vec<Preview> {
    let mut previews: Vec<Preview> = Vec::new();
    for &(offset, len) in regions {
        if len < 128 || offset.checked_add(len).is_none_or(|end| end > src.len()) {
            continue;
        }
        if previews.iter().any(|p| p.offset == offset) {
            continue;
        }
        let Some(mut head) = src.read_up_to(offset, (len as usize).min(256 * 1024)) else {
            continue;
        };
        fix_soi(&mut head);
        if let Some((width, height)) = jpeg_header(&head) {
            previews.push(Preview::jpeg(offset, len, width, height));
        }
    }
    previews
}

/// Manche Minolta/Konica-Minolta-Kameras (z. B. Dynax/Maxxum 7D) speichern die Vorschau mit
/// verfälschtem erstem Byte (`02 D8 FF` statt `FF D8 FF`). Repariert das in-place.
fn fix_soi(data: &mut [u8]) {
    if data.len() > 3 && data[0] != 0xFF && data[1] == 0xD8 && data[2] == 0xFF {
        data[0] = 0xFF;
    }
}

/// Unkomprimierte RGB-Vorschau (8 Bit, 3 Kanäle, zusammenhängende Streifen) eines IFD,
/// wie sie Hasselblad, Phase One, Kodak und Epson als einzige Vorschau mitliefern.
fn rgb_strip_preview(tiff: &Tiff, entries: &[Entry]) -> Option<Preview> {
    let compression = tiff.uint(entries, 0x103)?;
    let photometric = tiff.uint(entries, 0x106)?;
    let planar = tiff.uint(entries, 0x11C).unwrap_or(1);
    let bits = find(entries, 0x102).map(|e| tiff.uints(e)).unwrap_or_default();
    // Manche Kameras lassen SamplesPerPixel weg; die Anzahl der BitsPerSample-Werte verrät sie.
    let samples = tiff.uint(entries, 0x115).unwrap_or(bits.len().max(1) as u32);
    if compression != 1 || photometric != 2 || samples != 3 || planar != 1 || bits.iter().any(|&b| b != 8) {
        return None;
    }
    let (width, height) = (tiff.uint(entries, 0x100)?, tiff.uint(entries, 0x101)?);
    let offsets = tiff.uints(find(entries, 0x111)?);
    let counts = tiff.uints(find(entries, 0x117)?);
    if offsets.is_empty() || offsets.len() != counts.len() {
        return None;
    }
    let contiguous =
        offsets.windows(2).zip(&counts).all(|(pair, &count)| pair[0] as u64 + count as u64 == pair[1] as u64);
    if !contiguous {
        return None;
    }
    let total: u64 = counts.iter().map(|&c| c as u64).sum();
    let start = tiff.base + offsets[0] as u64;
    if start.checked_add(total).is_none_or(|end| end > tiff.src.len()) {
        return None;
    }
    Preview::rgb(start, total, width, height, 0)
}

/// Notlösung: durchsucht die ganze Datei nach eingebetteten JPEGs.
fn brute_force_previews(data: &[u8]) -> Vec<Preview> {
    let mut previews = Vec::new();
    let mut i = 0;
    while i + 3 < data.len() {
        let Some(found) = data[i..].iter().position(|&b| b == 0xFF) else {
            break;
        };
        i += found;
        if i + 3 < data.len() && data[i + 1] == 0xD8 && data[i + 2] == 0xFF {
            let window = &data[i..data.len().min(i + 256 * 1024)];
            if let Some((width, height)) = jpeg_header(window) {
                previews.push(Preview::jpeg(i as u64, (data.len() - i) as u64, width, height));
            }
        }
        i += 1;
    }
    previews
}

/// Reihenfolge, in der Vorschauen für eine Anzeige mit langer Kante `edge` versucht werden:
/// zuerst die kleinste ausreichend große (mit dem Seitenverhältnis der größten, damit keine
/// Miniaturen mit schwarzen Balken gewählt werden), danach alle übrigen absteigend.
fn preview_order(previews: &[Preview], edge: u32) -> Vec<Preview> {
    let mut by_size = previews.to_vec();
    by_size.sort_by_key(|p| std::cmp::Reverse(p.area()));
    let Some(largest) = by_size.first().copied() else {
        return by_size;
    };
    let aspect = |p: &Preview| p.width as f64 / p.height as f64;
    let reference = aspect(&largest);
    let preferred = by_size
        .iter()
        .rev()
        .filter(|p| (aspect(p) - reference).abs() / reference < 0.03)
        .find(|p| p.long_edge() >= edge)
        .copied()
        .unwrap_or(largest);
    let mut order = vec![preferred];
    order.extend(by_size.into_iter().filter(|p| *p != preferred));
    order
}

// ---------------------------------------------------------------------------------------------
// RAW
// ---------------------------------------------------------------------------------------------

/// Analyseergebnis einer RAW-Datei.
#[derive(Default)]
struct RawInfo {
    previews: Vec<Preview>,
    exif: Option<exif::Exif>,
    /// EXIF-Orientierung laut RAW-Metadaten (die Vorschau-Pixel sind ungedreht gespeichert).
    orientation: Option<u32>,
    /// Bildgröße (ungedreht).
    dims: Option<(u32, u32)>,
}

const CANON_UUID: [u8; 16] = [
    0x85, 0xc0, 0xb6, 0x87, 0x82, 0x0f, 0x11, 0xe0, 0x81, 0x11, 0xf4, 0xce, 0x46, 0x2b, 0x6a, 0x48,
];
const CANON_PREVIEW_UUID: [u8; 16] = [
    0xea, 0xf4, 0x2b, 0x5e, 0x1c, 0x98, 0x4b, 0x88, 0xb9, 0xfb, 0xb7, 0xdc, 0x40, 0x6e, 0x4d, 0x16,
];

fn inspect_raw(path: &Path) -> Result<RawInfo> {
    let file = File::open(path)
        .with_context(|| format!("RAW-Datei kann nicht geöffnet werden: {}", path.display()))?;
    let len = file.metadata()?.len();
    let src = Src::File(&file, len);
    let head = src.read_up_to(0, 128).unwrap_or_default();

    let mut info = if head.starts_with(b"FUJIFILMCCD-RAW") {
        inspect_raf(src, &head)
    } else if head.starts_with(b"FOVb") {
        inspect_x3f(src, &head)
    } else if head.starts_with(b"\0MRM") {
        inspect_mrw(src)
    } else if head.len() >= 12 && &head[4..8] == b"ftyp" && &head[8..12] == b"crx " {
        inspect_cr3(src)
    } else if let Some((tiff, first)) = Tiff::open(src, 0) {
        inspect_tiff(&tiff, first)
    } else {
        RawInfo::default()
    };
    if info.orientation.is_none() {
        info.orientation = info.exif.as_ref().and_then(exif_orientation);
    }
    Ok(info)
}

fn inspect_tiff(tiff: &Tiff, first: u32) -> RawInfo {
    let scan = scan_tiff(tiff, first);
    let mut previews = validate_regions(tiff.src, &scan.regions);
    for rgb in &scan.rgb {
        if !previews.iter().any(|p| p.offset == rgb.offset) {
            previews.push(*rgb);
        }
    }
    let exif = exif_from_parts(
        tiff.le,
        owned_entries(tiff, &scan.ifd0),
        owned_entries(tiff, &scan.exif_ifd),
        owned_entries(tiff, &scan.gps_ifd),
    );
    let orientation = tiff.uint(&scan.ifd0, 0x112).filter(|o| (1..=8).contains(o));
    let dims = raw_dimensions(&scan, &previews);
    RawInfo { previews, exif, orientation, dims }
}

/// Gleiches Seitenverhältnis (Toleranz 5 %, Hoch-/Querformat egal ist es nicht).
fn same_aspect(a: (u32, u32), b: (u32, u32)) -> bool {
    if a.0 == 0 || a.1 == 0 || b.0 == 0 || b.1 == 0 {
        return false;
    }
    let (ra, rb) = (a.0 as f64 / a.1 as f64, b.0 as f64 / b.1 as f64);
    (ra - rb).abs() / rb < 0.05
}

fn area(dims: (u32, u32)) -> u64 {
    dims.0 as u64 * dims.1 as u64
}

/// Wählt die plausibelste Bildgröße eines TIFF-basierten RAWs: Zuschnitt (DNG/RW2), sonst die
/// EXIF-Pixelmaße, sonst die Rohbildgröße (enthält oft Randpixel), sonst die größte Vorschau.
/// Angaben, deren Seitenverhältnis nicht zur größten Vorschau passt, werden verworfen.
fn raw_dimensions(scan: &TiffScan, previews: &[Preview]) -> Option<(u32, u32)> {
    if let Some(crop) = scan.crop_dims {
        return Some(crop);
    }
    let Some(reference) = previews.iter().max_by_key(|p| p.area()).map(|p| (p.width, p.height)) else {
        return scan.pixel_dims.or(scan.main_dims);
    };
    let valid = |dims: &(u32, u32)| same_aspect(*dims, reference) && area(*dims) >= area(reference);
    let pixel = scan.pixel_dims.filter(valid);
    let main = scan.main_dims.filter(valid);
    match (pixel, main) {
        // Manche Kameras (Sony SR2) tragen in EXIF nur die Vorschaugröße ein.
        (Some(pixel), Some(main)) if pixel == reference && area(main) >= 2 * area(pixel) => Some(main),
        (Some(pixel), _) => Some(pixel),
        (None, main) => main.or(Some(reference)),
    }
}

fn inspect_raf(src: Src, head: &[u8]) -> RawInfo {
    let mut info = RawInfo::default();
    if head.len() < 100 {
        return info;
    }
    let (jpeg_offset, jpeg_len) = (be32(&head[84..88]) as u64, be32(&head[88..92]) as u64);
    info.previews = validate_regions(src, &[(jpeg_offset, jpeg_len)]);
    if let Some(prefix) = src.read_up_to(jpeg_offset, (jpeg_len as usize).min(256 * 1024)) {
        info.exif = exif_from_jpeg_bytes(&prefix);
    }
    // RAF-Verzeichnis: Tag 0x111 = beschnittene Rohbildgröße (Höhe, Breite).
    let (dir_offset, dir_len) = (be32(&head[92..96]) as u64, be32(&head[96..100]) as usize);
    if let Some(dir) = src.read_up_to(dir_offset, dir_len.min(64 * 1024)) {
        let count = if dir.len() >= 4 { be32(&dir[0..4]) as usize } else { 0 };
        let mut i = 4;
        for _ in 0..count.min(512) {
            let Some(header) = dir.get(i..i + 4) else { break };
            let (tag, size) = (be16(&header[0..2]), be16(&header[2..4]) as usize);
            if let (0x111, Some(data)) = (tag, dir.get(i + 4..i + 4 + size)) {
                if size >= 4 {
                    let (h, w) = (be16(&data[0..2]) as u32, be16(&data[2..4]) as u32);
                    if w > 0 && h > 0 {
                        info.dims = Some((w, h));
                    }
                }
            }
            i += 4 + size;
        }
    }
    // SuperCCD-Modelle (z. B. FinePix S5000) melden die schräg ausgelesene Sensorgröße;
    // dann die EXIF-Pixelmaße bzw. die Vorschaugröße nehmen.
    if let Some(preview) = info.previews.first().map(|p| (p.width, p.height)) {
        if !info.dims.is_some_and(|dims| same_aspect(dims, preview)) {
            let exif_dims = info.exif.as_ref().and_then(|exif| {
                let get = |tag| exif.get_field(tag, exif::In::PRIMARY).and_then(|f| f.value.get_uint(0));
                get(exif::Tag::PixelXDimension).zip(get(exif::Tag::PixelYDimension))
            });
            info.dims = exif_dims
                .filter(|&dims| same_aspect(dims, preview) && area(dims) >= area(preview))
                .or(Some(preview));
        }
    }
    info
}

fn inspect_x3f(src: Src, head: &[u8]) -> RawInfo {
    let mut info = RawInfo::default();
    if head.len() >= 40 {
        let (columns, rows, rotation) = (le32(&head[28..32]), le32(&head[32..36]), le32(&head[36..40]));
        if columns > 0 && rows > 0 && columns < 100_000 && rows < 100_000 {
            info.dims = Some((columns, rows));
            info.orientation = match rotation {
                90 => Some(6),
                180 => Some(3),
                270 => Some(8),
                _ => None,
            };
        }
    }
    // Verzeichnis am Dateiende: Abschnitte vom Typ IMAG/IMA2 mit Format 18 sind JPEGs.
    let Some(pointer) = src.len().checked_sub(4).and_then(|at| src.read_at(at, 4)) else {
        return info;
    };
    let dir_offset = le32(&pointer) as u64;
    let Some(dir_head) = src.read_at(dir_offset, 12) else {
        return info;
    };
    if &dir_head[0..4] != b"SECd" {
        return info;
    }
    let count = (le32(&dir_head[8..12]) as usize).min(1024);
    let Some(entries) = src.read_at(dir_offset + 12, count * 12) else {
        return info;
    };
    let mut regions = Vec::new();
    let mut rgb = Vec::new();
    for entry in entries.chunks_exact(12) {
        let (offset, length, kind) = (le32(&entry[0..4]) as u64, le32(&entry[4..8]) as u64, &entry[8..12]);
        if kind != b"IMAG" && kind != b"IMA2" {
            continue;
        }
        let Some(section) = src.read_at(offset, 28) else { continue };
        if &section[0..4] != b"SECi" || length <= 28 {
            continue;
        }
        match le32(&section[12..16]) {
            18 => regions.push((offset + 28, length - 28)),
            3 => {
                let (columns, rows, stride) = (le32(&section[16..20]), le32(&section[20..24]), le32(&section[24..28]));
                rgb.extend(Preview::rgb(offset + 28, length - 28, columns, rows, stride));
            }
            _ => {}
        }
    }
    info.previews = validate_regions(src, &regions);
    info.previews.extend(rgb);
    if let Some(preview) =
        info.previews.iter().filter(|p| p.kind == PreviewKind::Jpeg).max_by_key(|p| p.area())
    {
        if let Some(prefix) = src.read_up_to(preview.offset, 256 * 1024) {
            info.exif = exif_from_jpeg_bytes(&prefix);
        }
    }
    info
}

fn inspect_mrw(src: Src) -> RawInfo {
    let mut info = RawInfo::default();
    let Some(head) = src.read_at(0, 8) else {
        return info;
    };
    let data_end = (8 + be32(&head[4..8]) as u64).min(src.len());
    let mut position = 8;
    while position + 8 <= data_end {
        let Some(block) = src.read_at(position, 8) else { break };
        let (kind, size) = (&block[0..4], be32(&block[4..8]) as u64);
        let payload = position + 8;
        if kind == b"\0PRD" {
            if let Some(prd) = src.read_at(payload, 16) {
                let (h, w) = (be16(&prd[12..14]) as u32, be16(&prd[14..16]) as u32);
                if w > 0 && h > 0 {
                    info.dims = Some((w, h));
                }
            }
        } else if kind == b"\0TTW" {
            if let Some((tiff, first)) = Tiff::open(src, payload) {
                let tiff_info = inspect_tiff(&tiff, first);
                info.previews = tiff_info.previews;
                info.exif = tiff_info.exif;
                info.orientation = tiff_info.orientation;
                if info.dims.is_none() {
                    info.dims = tiff_info.dims;
                }
            }
        }
        position = payload + size;
    }
    info
}

/// ISO-BMFF-Boxen in `[start, end)` der Quelle: (Typ, Nutzdaten-Anfang, Ende).
fn bmff_boxes(src: Src, start: u64, end: u64) -> Vec<([u8; 4], u64, u64)> {
    let mut boxes = Vec::new();
    let mut position = start;
    while position + 8 <= end && boxes.len() < 4096 {
        let Some(header) = src.read_at(position, 8) else { break };
        let mut size = be32(&header[0..4]) as u64;
        let kind = [header[4], header[5], header[6], header[7]];
        let mut payload = position + 8;
        if size == 1 {
            let Some(large) = src.read_at(position + 8, 8) else { break };
            size = be64(&large);
            payload += 8;
        } else if size == 0 {
            size = end - position;
        }
        let box_end = position.saturating_add(size);
        if size < payload - position || box_end > end {
            break;
        }
        boxes.push((kind, payload, box_end));
        position = box_end;
    }
    boxes
}

fn child_box(src: Src, start: u64, end: u64, kind: &[u8; 4]) -> Option<(u64, u64)> {
    bmff_boxes(src, start, end).into_iter().find(|(k, _, _)| k == kind).map(|(_, s, e)| (s, e))
}

fn inspect_cr3(src: Src) -> RawInfo {
    let mut info = RawInfo::default();
    let mut regions = Vec::new();
    let mut cmt: [Option<Vec<u8>>; 4] = [None, None, None, None];
    for (kind, start, end) in bmff_boxes(src, 0, src.len()) {
        match &kind {
            b"moov" => {
                let mut first_track = true;
                for (child, cstart, cend) in bmff_boxes(src, start, end) {
                    if &child == b"uuid" && src.read_at(cstart, 16).is_some_and(|id| id == CANON_UUID) {
                        for (inner, istart, iend) in bmff_boxes(src, cstart + 16, cend) {
                            let index = match &inner {
                                b"CMT1" => 0,
                                b"CMT2" => 1,
                                b"CMT3" => 2,
                                b"CMT4" => 3,
                                b"THMB" => {
                                    if let Some(at) = find_soi(src, istart, iend) {
                                        regions.push((at, iend - at));
                                    }
                                    continue;
                                }
                                _ => continue,
                            };
                            cmt[index] = src.read_at(istart, (iend - istart) as usize);
                        }
                    } else if &child == b"trak" && first_track {
                        first_track = false;
                        if let Some(region) = first_sample(src, cstart, cend) {
                            regions.push(region);
                        }
                    }
                }
            }
            b"uuid" if src.read_at(start, 16).is_some_and(|id| id == CANON_PREVIEW_UUID) => {
                if let Some(at) = find_soi(src, start + 16, end) {
                    regions.push((at, end - at));
                }
            }
            _ => {}
        }
    }
    info.previews = validate_regions(src, &regions);
    info.dims = info.previews.iter().max_by_key(|p| p.area()).map(|p| (p.width, p.height));

    // CMT1 = IFD0, CMT2 = Exif-IFD, CMT4 = GPS-IFD, jeweils als eigener TIFF-Block.
    let parse = |data: &Option<Vec<u8>>| -> Option<(bool, Vec<Entry>, Vec<u8>)> {
        let data = data.as_ref()?;
        let (tiff, first) = Tiff::open(Src::Mem(data), 0)?;
        let (entries, _) = tiff.ifd(first)?;
        Some((tiff.le, entries, data.clone()))
    };
    let owned = |part: &Option<(bool, Vec<Entry>, Vec<u8>)>, le: bool| -> Vec<OwnedEntry> {
        match part {
            Some((part_le, entries, data)) if *part_le == le => {
                owned_entries(&Tiff { src: Src::Mem(data), base: 0, le }, entries)
            }
            _ => Vec::new(),
        }
    };
    let (ifd0, exif_ifd, gps) = (parse(&cmt[0]), parse(&cmt[1]), parse(&cmt[3]));
    let le = ifd0.as_ref().or(exif_ifd.as_ref()).map(|p| p.0).unwrap_or(true);
    if let Some((_, entries, data)) = &ifd0 {
        let tiff = Tiff { src: Src::Mem(data), base: 0, le };
        info.orientation = tiff.uint(entries, 0x112).filter(|o| (1..=8).contains(o));
    }
    info.exif = exif_from_parts(le, owned(&ifd0, le), owned(&exif_ifd, le), owned(&gps, le));
    info
}

fn find_soi(src: Src, start: u64, end: u64) -> Option<u64> {
    let window = src.read_up_to(start, end.saturating_sub(start).min(256) as usize)?;
    window.windows(3).position(|w| w == [0xFF, 0xD8, 0xFF]).map(|i| start + i as u64)
}

/// Erste Probe eines `trak` (bei CR3: JPEG in voller Auflösung).
fn first_sample(src: Src, start: u64, end: u64) -> Option<(u64, u64)> {
    let (ms, me) = child_box(src, start, end, b"mdia")?;
    let (is, ie) = child_box(src, ms, me, b"minf")?;
    let (ss, se) = child_box(src, is, ie, b"stbl")?;
    let (zs, _) = child_box(src, ss, se, b"stsz")?;
    let stsz = src.read_at(zs, 16)?;
    let size = match be32(&stsz[4..8]) {
        0 => be32(&stsz[12..16]),
        size => size,
    } as u64;
    let offset = if let Some((cs, _)) = child_box(src, ss, se, b"co64") {
        be64(&src.read_at(cs + 8, 8)?)
    } else {
        let (cs, _) = child_box(src, ss, se, b"stco")?;
        be32(&src.read_at(cs + 8, 4)?) as u64
    };
    Some((offset, size))
}

fn raw_metadata(path: &Path) -> ImageMetadata {
    let Ok(info) = inspect_raw(path) else {
        return ImageMetadata::default();
    };
    let rotated = info.orientation.is_some_and(|o| (5..=8).contains(&o));
    let dims = info.dims.map(|(w, h)| if rotated { (h, w) } else { (w, h) });
    ImageMetadata { exif: info.exif, width: dims.map(|d| d.0), height: dims.map(|d| d.1) }
}

fn decode_raw(path: &Path, edge: u32) -> Result<DynamicImage> {
    let info = inspect_raw(path)?;
    let file = File::open(path)?;
    let src = Src::File(&file, file.metadata()?.len());
    let mut previews = info.previews.clone();

    // Struktur unbekannt oder ohne Vorschau: ganze Datei nach JPEGs durchsuchen.
    let mut whole_file = None;
    if previews.is_empty() && src.len() <= MAX_READ {
        if let Some(data) = src.read_at(0, src.len() as usize) {
            previews = brute_force_previews(&data);
            whole_file = Some(data);
        }
    }
    if previews.is_empty() {
        bail!("Keine eingebettete Vorschau in der RAW-Datei gefunden: {}", path.display());
    }

    let mut last_error = None;
    for preview in preview_order(&previews, edge) {
        let bytes = match &whole_file {
            Some(data) => {
                let end = preview.offset.saturating_add(preview.len).min(data.len() as u64);
                data.get(preview.offset as usize..end as usize).map(<[u8]>::to_vec)
            }
            None => src.read_at(preview.offset, preview.len as usize),
        };
        let Some(mut bytes) = bytes else { continue };
        let (decoded, embedded_orientation) = match preview.kind {
            PreviewKind::Jpeg => {
                fix_soi(&mut bytes);
                let orientation = || exif_from_jpeg_bytes(&bytes).as_ref().and_then(exif_orientation);
                (image::load_from_memory_with_format(&bytes, ImageFormat::Jpeg).map_err(anyhow::Error::from), orientation())
            }
            PreviewKind::Rgb { stride } => (rgb_image(&bytes, preview.width, preview.height, stride), None),
        };
        match decoded {
            Ok(image) => {
                let mut image = crate::thumbnails::shrink(image, edge);
                let orientation = info.orientation.or(embedded_orientation);
                if let Some(orientation) = orientation.and_then(|o| Orientation::from_exif(o as u8)) {
                    image.apply_orientation(orientation);
                }
                return Ok(image);
            }
            Err(error) => last_error = Some(error),
        }
    }
    Err(anyhow!(
        "RAW-Vorschau konnte nicht dekodiert werden: {}{}",
        path.display(),
        last_error.map(|e| format!(" ({e})")).unwrap_or_default()
    ))
}

/// Baut ein RGB-Bild aus zeilenweise gespeicherten 8-Bit-Pixeln (`stride` Bytes je Zeile).
fn rgb_image(bytes: &[u8], width: u32, height: u32, stride: u32) -> Result<DynamicImage> {
    let row = width as usize * 3;
    let mut pixels = Vec::with_capacity(row * height as usize);
    for y in 0..height as usize {
        let start = y * stride as usize;
        pixels.extend_from_slice(bytes.get(start..start + row).context("RGB-Vorschau unvollständig")?);
    }
    let image = image::RgbImage::from_raw(width, height, pixels).context("RGB-Vorschau ungültig")?;
    Ok(DynamicImage::ImageRgb8(image))
}

// ---------------------------------------------------------------------------------------------
// HEIF/AVIF
// ---------------------------------------------------------------------------------------------

/// Anzeigegröße eines HEIF/AVIF-Bildes (nach `clap` und `irot`).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct HeifInfo {
    pub width: u32,
    pub height: u32,
    /// Drehung gegen den Uhrzeigersinn in Vierteldrehungen (0–3).
    pub rotation: u8,
    /// Primärbild ist ein Kachelraster (`grid`, typisch für iPhone-HEIC).
    pub grid: bool,
}

/// Liest Größe und Drehung des Primärbildes aus dem HEIF-`meta`-Block (ohne Dekodierung).
pub fn heif_info(path: &Path) -> Result<HeifInfo> {
    let file = File::open(path)
        .with_context(|| format!("Datei kann nicht geöffnet werden: {}", path.display()))?;
    let src = Src::File(&file, file.metadata()?.len());
    let (start, end) = bmff_boxes(src, 0, src.len())
        .into_iter()
        .take(64)
        .find(|(kind, _, _)| kind == b"meta")
        .map(|(_, s, e)| (s, e))
        .context("Kein HEIF-meta-Block gefunden")?;
    let meta = src
        .read_at(start, (end - start).min(16 * 1024 * 1024) as usize)
        .context("HEIF-meta-Block nicht lesbar")?;
    parse_heif_meta(&meta).context("HEIF-Metadaten unvollständig")
}

fn parse_heif_meta(meta: &[u8]) -> Option<HeifInfo> {
    let src = Src::Mem(meta);
    // meta ist eine FullBox: 4 Bytes Version/Flags.
    let boxes = bmff_boxes(src, 4, meta.len() as u64);
    let get = |kind: &[u8; 4]| {
        boxes.iter().find(|(k, _, _)| k == kind).map(|(_, s, e)| (*s as usize, *e as usize))
    };

    let (ps, pe) = get(b"pitm")?;
    let pitm = &meta[ps..pe];
    let primary = if pitm.first() == Some(&0) { be16(pitm.get(4..6)?) as u32 } else { be32(pitm.get(4..8)?) };

    let mut grid = false;
    if let Some((is, ie)) = get(b"iinf") {
        let header = if meta.get(is) == Some(&0) { 6 } else { 8 };
        for (kind, s, e) in bmff_boxes(src, (is + header) as u64, ie as u64) {
            if &kind != b"infe" {
                continue;
            }
            let infe = &meta[s as usize..e as usize];
            let (id, item_type) = match infe.first() {
                Some(2) => (be16(infe.get(4..6)?) as u32, infe.get(8..12)?),
                Some(3) => (be32(infe.get(4..8)?), infe.get(10..14)?),
                _ => continue,
            };
            if id == primary {
                grid = item_type == b"grid";
            }
        }
    }

    let (rs, re) = get(b"iprp")?;
    let iprp = bmff_boxes(src, rs as u64, re as u64);
    let (cs, ce) = iprp.iter().find(|(k, _, _)| k == b"ipco").map(|(_, s, e)| (*s, *e))?;
    let properties = bmff_boxes(src, cs, ce);
    let mut size = None;
    let mut rotation = 0u8;
    let mut clap = None;
    for (_, ms, me) in iprp.iter().filter(|(k, _, _)| k == b"ipma") {
        let ipma = &meta[*ms as usize..*me as usize];
        let (version, flags) = (*ipma.first()?, *ipma.get(3)?);
        let count = be32(ipma.get(4..8)?) as usize;
        let mut i = 8;
        for _ in 0..count {
            let id = if version < 1 {
                i += 2;
                be16(ipma.get(i - 2..i)?) as u32
            } else {
                i += 4;
                be32(ipma.get(i - 4..i)?)
            };
            let associations = *ipma.get(i)? as usize;
            i += 1;
            for _ in 0..associations {
                let index = if flags & 1 == 1 {
                    i += 2;
                    (be16(ipma.get(i - 2..i)?) & 0x7FFF) as usize
                } else {
                    i += 1;
                    (ipma.get(i - 1)? & 0x7F) as usize
                };
                if id != primary || index == 0 {
                    continue;
                }
                let Some((kind, ps, pe)) = properties.get(index - 1) else { continue };
                let property = &meta[*ps as usize..*pe as usize];
                match kind {
                    b"ispe" if property.len() >= 12 => {
                        size = Some((be32(&property[4..8]), be32(&property[8..12])));
                    }
                    b"irot" if !property.is_empty() => rotation = property[0] & 3,
                    b"clap" if property.len() >= 16 => {
                        let ratio = |at: usize| {
                            let (n, d) = (be32(&property[at..at + 4]), be32(&property[at + 4..at + 8]));
                            (d != 0).then(|| (n as f64 / d as f64).round() as u32)
                        };
                        clap = ratio(0).zip(ratio(8));
                    }
                    _ => {}
                }
            }
        }
    }
    let (mut width, mut height) = size?;
    if let Some((w, h)) = clap.filter(|(w, h)| *w > 0 && *h > 0 && *w <= width && *h <= height) {
        (width, height) = (w, h);
    }
    if rotation % 2 == 1 {
        (width, height) = (height, width);
    }
    (width > 0 && height > 0).then_some(HeifInfo { width, height, rotation, grid })
}

fn decode_heif(path: &Path, edge: u32) -> Result<DynamicImage> {
    let ffmpeg = ffmpeg_path().ok_or_else(|| anyhow!(NO_FFMPEG_HEIF))?;
    decode_heif_with(&ffmpeg, path, edge)
}

fn decode_heif_with(ffmpeg: &Path, path: &Path, edge: u32) -> Result<DynamicImage> {
    // Kachelraster setzt die ffmpeg-CLI über einen automatischen Filtergraphen zusammen;
    // dort ist `-vf` nicht erlaubt, `-s` (Zielgröße) aber schon.
    let target = heif_info(path).ok().and_then(|info| fit_within(info.width, info.height, edge));
    let mut args = ffmpeg_base_args();
    args.extend(["-i".into(), path.as_os_str().to_owned()]);
    args.extend(["-frames:v", "1", "-an", "-sn", "-dn"].map(OsString::from));
    if let Some((width, height)) = target {
        args.extend(["-s".into(), format!("{width}x{height}").into()]);
    }
    args.extend(["-f", "image2pipe", "-c:v", "ppm", "-pix_fmt", "rgb24", "-"].map(OsString::from));
    run_tool(ffmpeg, &args, Duration::from_secs(120))
        .and_then(decode_ppm)
        .with_context(|| format!("HEIF/AVIF konnte nicht dekodiert werden: {}", path.display()))
}

/// Liest die PPM-Ausgabe (P6, 8 Bit) von ffmpeg. PPM statt BMP, weil der BMP-Dekoder der
/// `image`-Crate große Bilder sehr langsam liest.
fn decode_ppm(mut data: Vec<u8>) -> Result<DynamicImage> {
    if data.is_empty() {
        bail!("ffmpeg hat kein Bild geliefert");
    }
    // Kopf: "P6" Leerraum Breite Leerraum Höhe Leerraum Maximalwert genau ein Leerzeichen.
    let mut fields = Vec::with_capacity(4);
    let mut position = 0;
    while fields.len() < 4 {
        while data.get(position).is_some_and(u8::is_ascii_whitespace) {
            position += 1;
        }
        if data.get(position) == Some(&b'#') {
            while data.get(position).is_some_and(|&b| b != b'\n') {
                position += 1;
            }
            continue;
        }
        let start = position;
        while data.get(position).is_some_and(|b| !b.is_ascii_whitespace()) {
            position += 1;
        }
        if start == position {
            bail!("ffmpeg-Ausgabe ist kein PPM-Bild");
        }
        fields.push(std::str::from_utf8(&data[start..position]).unwrap_or(""));
    }
    let number = |text: &str| text.parse::<u32>().ok().filter(|&n| n > 0);
    let (Some(width), Some(height), Some(255)) = (number(fields[1]), number(fields[2]), number(fields[3])) else {
        bail!("ffmpeg-Ausgabe ist kein 8-Bit-PPM-Bild");
    };
    if fields[0] != "P6" {
        bail!("ffmpeg-Ausgabe ist kein PPM-Bild");
    }
    let size = width as usize * height as usize * 3;
    let start = position + 1;
    if data.len() < start + size {
        bail!("ffmpeg-Ausgabe unvollständig");
    }
    data.truncate(start + size);
    data.drain(..start);
    let image = image::RgbImage::from_raw(width, height, data).context("PPM-Bild ungültig")?;
    Ok(DynamicImage::ImageRgb8(image))
}

// ---------------------------------------------------------------------------------------------
// ffmpeg / ffprobe
// ---------------------------------------------------------------------------------------------

fn ffmpeg_base_args() -> Vec<OsString> {
    ["-hide_banner", "-nostdin", "-loglevel", "error"].map(OsString::from).to_vec()
}

/// Pfad zu `ffmpeg`, falls installiert (Ergebnis wird für die Laufzeit zwischengespeichert).
///
/// Gesucht wird in `MEDIASORTER_FFMPEG_DIR`, im `PATH` und an typischen Orten
/// (Windows: `%ProgramFiles%\ffmpeg\bin`, `C:\ffmpeg\bin`, winget, Chocolatey, Scoop).
pub fn ffmpeg_path() -> Option<PathBuf> {
    static PATH: OnceLock<Option<PathBuf>> = OnceLock::new();
    PATH.get_or_init(|| find_tool("ffmpeg")).clone()
}

/// Pfad zu `ffprobe`, falls installiert (gleiche Suchorte wie [`ffmpeg_path`]).
pub fn ffprobe_path() -> Option<PathBuf> {
    static PATH: OnceLock<Option<PathBuf>> = OnceLock::new();
    PATH.get_or_init(|| find_tool("ffprobe")).clone()
}

fn find_tool(tool: &str) -> Option<PathBuf> {
    let name = if cfg!(windows) { format!("{tool}.exe") } else { tool.to_owned() };
    let mut directories = Vec::new();
    if let Some(dir) = std::env::var_os("MEDIASORTER_FFMPEG_DIR") {
        directories.push(PathBuf::from(dir));
    }
    if let Some(path) = std::env::var_os("PATH") {
        directories.extend(std::env::split_paths(&path));
    }
    #[cfg(windows)]
    directories.extend(windows_tool_dirs(&|key| std::env::var_os(key)));
    #[cfg(not(windows))]
    directories.extend(
        ["/usr/bin", "/usr/local/bin", "/usr/sbin", "/opt/homebrew/bin", "/snap/bin"].map(PathBuf::from),
    );
    directories.into_iter().map(|dir| dir.join(&name)).find(|candidate| candidate.is_file())
}

/// Typische Installationsorte von ffmpeg unter Windows. `env` liefert Umgebungsvariablen
/// (als Parameter, damit die Logik auch unter Linux testbar ist).
#[cfg_attr(not(windows), allow(dead_code))]
fn windows_tool_dirs(env: &dyn Fn(&str) -> Option<OsString>) -> Vec<PathBuf> {
    let mut dirs = Vec::new();
    for key in ["ProgramFiles", "ProgramW6432", "ProgramFiles(x86)"] {
        if let Some(base) = env(key) {
            dirs.push(PathBuf::from(base).join("ffmpeg").join("bin"));
        }
    }
    dirs.push(PathBuf::from(r"C:\ffmpeg\bin"));
    if let Some(local) = env("LOCALAPPDATA") {
        let winget = PathBuf::from(local).join("Microsoft").join("WinGet");
        dirs.push(winget.join("Links"));
        // winget-Pakete: Packages\Gyan.FFmpeg_…\ffmpeg-7.1-full_build\bin
        if let Ok(packages) = std::fs::read_dir(winget.join("Packages")) {
            for package in packages.flatten() {
                if !package.file_name().to_string_lossy().to_ascii_lowercase().contains("ffmpeg") {
                    continue;
                }
                dirs.push(package.path().join("bin"));
                if let Ok(builds) = std::fs::read_dir(package.path()) {
                    dirs.extend(builds.flatten().map(|build| build.path().join("bin")));
                }
            }
        }
    }
    let chocolatey = env("ChocolateyInstall")
        .map(PathBuf::from)
        .unwrap_or_else(|| PathBuf::from(r"C:\ProgramData\chocolatey"));
    dirs.push(chocolatey.join("bin"));
    let scoop = env("SCOOP")
        .map(PathBuf::from)
        .or_else(|| env("USERPROFILE").map(|home| PathBuf::from(home).join("scoop")));
    if let Some(scoop) = scoop {
        dirs.push(scoop.join("shims"));
        dirs.push(scoop.join("apps").join("ffmpeg").join("current").join("bin"));
    }
    dirs
}

/// Startet ein Hilfsprogramm, sammelt stdout und bricht nach `timeout` ab.
/// Unter Windows ohne aufblitzendes Konsolenfenster.
fn run_tool(program: &Path, args: &[OsString], timeout: Duration) -> Result<Vec<u8>> {
    let name = program.file_stem().unwrap_or(OsStr::new("ffmpeg")).to_string_lossy().into_owned();
    let mut command = Command::new(program);
    command.args(args).stdin(Stdio::null()).stdout(Stdio::piped()).stderr(Stdio::piped());
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        const CREATE_NO_WINDOW: u32 = 0x0800_0000;
        command.creation_flags(CREATE_NO_WINDOW);
    }
    let mut child = command.spawn().with_context(|| format!("{name} konnte nicht gestartet werden"))?;
    fn read_all(pipe: Option<impl Read + Send + 'static>) -> std::thread::JoinHandle<Vec<u8>> {
        std::thread::spawn(move || {
            let mut buffer = Vec::new();
            if let Some(mut pipe) = pipe {
                let _ = pipe.read_to_end(&mut buffer);
            }
            buffer
        })
    }
    let stdout = read_all(child.stdout.take());
    let stderr = read_all(child.stderr.take());

    let deadline = Instant::now() + timeout;
    let status = loop {
        if let Some(status) = child.try_wait()? {
            break status;
        }
        if Instant::now() >= deadline {
            let _ = child.kill();
            let _ = child.wait();
            bail!("{name} hat zu lange gebraucht und wurde abgebrochen");
        }
        std::thread::sleep(Duration::from_millis(5));
    };
    let output = stdout.join().unwrap_or_default();
    let errors = stderr.join().unwrap_or_default();
    if !status.success() {
        let message = String::from_utf8_lossy(&errors);
        let message = message.lines().rev().find(|line| !line.trim().is_empty()).unwrap_or("").trim();
        bail!("{name} ist fehlgeschlagen ({status}): {message}");
    }
    Ok(output)
}

// ---------------------------------------------------------------------------------------------
// Video
// ---------------------------------------------------------------------------------------------

/// Metadaten eines Videos laut ffprobe.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct VideoInfo {
    /// Anzeigegröße (Rotation und Pixel-Seitenverhältnis berücksichtigt).
    pub width: Option<u32>,
    pub height: Option<u32>,
    pub duration_secs: Option<f64>,
    /// Drehung laut Display-Matrix in Grad (z. B. -90, 90, 180).
    pub rotation: i32,
    /// Aufnahmezeit. Apple-Videos liefern die lokale Zeit samt Zeitzone; sonst wird die
    /// UTC-Angabe `creation_time` in die Zeitzone des Rechners umgerechnet.
    pub creation_time: Option<DateTime<FixedOffset>>,
    /// (Breitengrad, Längengrad) aus ISO-6709-Tags (iPhone, Android).
    pub location: Option<(f64, f64)>,
    pub make: Option<String>,
    pub model: Option<String>,
    pub codec: Option<String>,
    pub frame_rate: Option<f64>,
}

/// Liest Videometadaten über `ffprobe`.
pub fn probe_video(path: &Path) -> Result<VideoInfo> {
    let ffprobe = ffprobe_path().ok_or_else(|| anyhow!(NO_FFPROBE))?;
    probe_video_with(&ffprobe, path)
}

fn probe_video_with(ffprobe: &Path, path: &Path) -> Result<VideoInfo> {
    let mut args: Vec<OsString> = ["-v", "error", "-print_format", "json", "-show_format", "-show_streams"]
        .map(OsString::from)
        .to_vec();
    args.push(path.as_os_str().to_owned());
    let output = run_tool(ffprobe, &args, Duration::from_secs(30))
        .with_context(|| format!("Video kann nicht gelesen werden: {}", path.display()))?;
    let json: serde_json::Value = serde_json::from_slice(&output).context("ffprobe-Ausgabe ungültig")?;
    Ok(parse_probe(&json))
}

fn parse_probe(json: &serde_json::Value) -> VideoInfo {
    use serde_json::Value;
    let video = json["streams"].as_array().and_then(|streams| {
        streams.iter().find(|stream| {
            stream["codec_type"] == "video" && stream["disposition"]["attached_pic"].as_i64() != Some(1)
        })
    });
    let number = |value: &Value| -> Option<f64> {
        value.as_f64().or_else(|| value.as_str().and_then(|s| s.trim().parse().ok()))
    };
    let ratio = |value: &Value| -> Option<f64> {
        let (n, d) = value.as_str()?.split_once(['/', ':'])?;
        let (n, d): (f64, f64) = (n.parse().ok()?, d.parse().ok()?);
        (n > 0.0 && d > 0.0).then_some(n / d)
    };
    let tag = |key: &str| -> Option<String> {
        let lookup = |tags: &Value| {
            tags.as_object().and_then(|map| {
                map.iter()
                    .find(|(k, _)| k.eq_ignore_ascii_case(key))
                    .and_then(|(_, v)| v.as_str())
                    .map(|s| s.trim().to_owned())
                    .filter(|s| !s.is_empty())
            })
        };
        lookup(&json["format"]["tags"]).or_else(|| video.and_then(|v| lookup(&v["tags"])))
    };

    let mut info = VideoInfo::default();
    if let Some(stream) = video {
        let rotation = stream["side_data_list"]
            .as_array()
            .and_then(|list| list.iter().find_map(|item| number(&item["rotation"])))
            .or_else(|| number(&stream["tags"]["rotate"]))
            .unwrap_or(0.0);
        info.rotation = rotation.round() as i32;
        let width = stream["width"].as_u64().filter(|&w| w > 0);
        let height = stream["height"].as_u64().filter(|&h| h > 0);
        if let (Some(width), Some(height)) = (width, height) {
            let sar = ratio(&stream["sample_aspect_ratio"]).unwrap_or(1.0);
            let mut width = ((width as f64 * sar).round() as u32).max(1);
            let mut height = height as u32;
            if info.rotation.rem_euclid(180) == 90 {
                std::mem::swap(&mut width, &mut height);
            }
            info.width = Some(width);
            info.height = Some(height);
        }
        info.codec = stream["codec_name"].as_str().map(str::to_owned);
        info.frame_rate = ratio(&stream["avg_frame_rate"]).or_else(|| ratio(&stream["r_frame_rate"]));
        info.duration_secs = number(&stream["duration"]);
    }
    if let Some(duration) = number(&json["format"]["duration"]) {
        info.duration_secs = Some(duration);
    }
    info.duration_secs = info.duration_secs.filter(|d| d.is_finite() && *d > 0.0);

    // Platzhalterdaten (1904/1970) ignorieren.
    let plausible = |date: &DateTime<FixedOffset>| date.timestamp() > 86_400 * 366;
    let local_creation = tag("com.apple.quicktime.creationdate")
        .and_then(|text| parse_video_date(&text))
        .filter(plausible);
    let utc_creation = tag("creation_time")
        .and_then(|text| parse_video_date(&text))
        .filter(plausible)
        .map(|date| date.with_timezone(&chrono::Local).fixed_offset());
    info.creation_time = local_creation.or(utc_creation);

    info.location = ["com.apple.quicktime.location.ISO6709", "location", "location-eng"]
        .iter()
        .find_map(|key| tag(key).and_then(|text| parse_iso6709(&text)));
    info.make = tag("com.apple.quicktime.make").or_else(|| tag("com.android.manufacturer")).or_else(|| tag("make"));
    info.model = tag("com.apple.quicktime.model").or_else(|| tag("com.android.model")).or_else(|| tag("model"));
    info
}

fn parse_video_date(text: &str) -> Option<DateTime<FixedOffset>> {
    let text = text.trim();
    DateTime::parse_from_rfc3339(text)
        .ok()
        .or_else(|| DateTime::parse_from_str(text, "%Y-%m-%dT%H:%M:%S%z").ok())
        .or_else(|| DateTime::parse_from_str(text, "%Y-%m-%dT%H:%M:%S%.f%z").ok())
        .or_else(|| {
            NaiveDateTime::parse_from_str(text, "%Y-%m-%d %H:%M:%S")
                .ok()
                .map(|naive| naive.and_utc().fixed_offset())
        })
}

/// Parst ISO-6709-Koordinaten wie `+48.8577+002.2950+035.000/`.
fn parse_iso6709(text: &str) -> Option<(f64, f64)> {
    let mut numbers = Vec::new();
    let mut current = String::new();
    for c in text.trim().chars() {
        if c == '/' {
            break;
        }
        if (c == '+' || c == '-') && !current.is_empty() {
            numbers.push(std::mem::take(&mut current));
        }
        current.push(c);
    }
    if !current.is_empty() {
        numbers.push(current);
    }
    let latitude: f64 = numbers.first()?.parse().ok()?;
    let longitude: f64 = numbers.get(1)?.parse().ok()?;
    let valid = (-90.0..=90.0).contains(&latitude)
        && (-180.0..=180.0).contains(&longitude)
        && (latitude, longitude) != (0.0, 0.0);
    valid.then_some((latitude, longitude))
}

/// Zeitpunkt für das Vorschaubild: min(1 s, 10 % der Dauer).
fn thumbnail_time(duration: Option<f64>) -> f64 {
    match duration {
        Some(duration) if duration > 0.0 => (duration * 0.1).min(1.0),
        _ => 1.0,
    }
}

/// Einzelbild eines Videos bei min(1 s, 10 % der Dauer), so skaliert, dass die lange Kante
/// höchstens `max_edge` ist (nie vergrößert). Die Rotation wendet ffmpeg an.
pub fn video_frame(path: &Path, max_edge: u32) -> Result<DynamicImage> {
    let ffmpeg = ffmpeg_path().ok_or_else(|| anyhow!(NO_FFMPEG_VIDEO))?;
    video_frame_with(&ffmpeg, ffprobe_path().as_deref(), path, max_edge)
}

fn video_frame_with(ffmpeg: &Path, ffprobe: Option<&Path>, path: &Path, max_edge: u32) -> Result<DynamicImage> {
    let duration = ffprobe
        .and_then(|ffprobe| probe_video_with(ffprobe, path).ok())
        .and_then(|info| info.duration_secs);
    extract_frame(ffmpeg, path, Some(thumbnail_time(duration)), max_edge)
        // Kürzer als gedacht oder Suche fehlgeschlagen: erstes Bild nehmen.
        .or_else(|_| extract_frame(ffmpeg, path, None, max_edge))
        .with_context(|| format!("Video-Vorschaubild konnte nicht erzeugt werden: {}", path.display()))
}

fn extract_frame(ffmpeg: &Path, path: &Path, time: Option<f64>, max_edge: u32) -> Result<DynamicImage> {
    let mut args = ffmpeg_base_args();
    if let Some(time) = time.filter(|t| *t > 0.0) {
        // Vor `-i`: schnelles Springen über den Index statt Dekodieren ab Dateianfang.
        args.extend(["-ss".into(), format!("{time:.3}").into()]);
    }
    args.extend(["-i".into(), path.as_os_str().to_owned()]);
    // Nicht-quadratische Pixel ausgleichen, dann auf max_edge begrenzen (nie vergrößern).
    let mut filter = String::from("scale=trunc(iw*sar/2)*2:ih,setsar=1");
    if max_edge < 16_384 {
        filter.push_str(&format!(
            ",scale=w='min(iw,{max_edge})':h='min(ih,{max_edge})':force_original_aspect_ratio=decrease"
        ));
    }
    args.extend(["-map", "0:v:0", "-frames:v", "1", "-an", "-sn", "-dn", "-vf"].map(OsString::from));
    args.push(filter.into());
    args.extend(["-f", "image2pipe", "-c:v", "ppm", "-pix_fmt", "rgb24", "-"].map(OsString::from));
    decode_ppm(run_tool(ffmpeg, &args, Duration::from_secs(60))?)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn temp_dir(name: &str) -> PathBuf {
        let unique = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap().as_nanos();
        let dir = std::env::temp_dir().join(format!("mediasorter-formats-{name}-{}-{unique}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        dir
    }

    fn jpeg_bytes(width: u32, height: u32) -> Vec<u8> {
        let image = image::RgbImage::from_fn(width, height, |x, _| image::Rgb([(x % 256) as u8, 80, 160]));
        let mut out = Cursor::new(Vec::new());
        image.write_to(&mut out, ImageFormat::Jpeg).unwrap();
        out.into_inner()
    }

    /// Kleines TIFF-RAW (II): IFD0 mit Make, Orientation 6, Exif-IFD (DateTimeOriginal),
    /// JPEG-Vorschau über JPEGInterchangeFormat sowie ein SubIFD mit 12-Bit-Rohdaten.
    fn synthetic_tiff_raw(jpeg: &[u8], raw_dims: (u32, u32)) -> Vec<u8> {
        let mut out = b"II*\0".to_vec();
        out.extend_from_slice(&8u32.to_le_bytes());
        let entry = |out: &mut Vec<u8>, tag: u16, typ: u16, count: u32, value: u32| {
            out.extend_from_slice(&tag.to_le_bytes());
            out.extend_from_slice(&typ.to_le_bytes());
            out.extend_from_slice(&count.to_le_bytes());
            out.extend_from_slice(&value.to_le_bytes());
        };
        // Layout: IFD0 @8 (7 Einträge = 90 B) -> Exif-IFD @98 (1 Eintrag = 18 B) ->
        // SubIFD @116 (4 Einträge = 54 B) -> Strings @170 -> JPEG.
        let (exif_at, sub_at, make_at, date_at) = (98u32, 116u32, 170u32, 176u32);
        let jpeg_at = 196u32;
        out.extend_from_slice(&7u16.to_le_bytes());
        entry(&mut out, 0x10F, 2, 6, make_at);
        entry(&mut out, 0x112, 3, 1, 6);
        entry(&mut out, 0x14A, 4, 1, sub_at);
        entry(&mut out, 0x201, 4, 1, jpeg_at);
        entry(&mut out, 0x202, 4, 1, jpeg.len() as u32);
        entry(&mut out, 0x8769, 4, 1, exif_at);
        entry(&mut out, 0xFE, 4, 1, 1);
        out.extend_from_slice(&0u32.to_le_bytes());
        assert_eq!(out.len() as u32, exif_at);
        out.extend_from_slice(&1u16.to_le_bytes());
        entry(&mut out, 0x9003, 2, 20, date_at);
        out.extend_from_slice(&0u32.to_le_bytes());
        assert_eq!(out.len() as u32, sub_at);
        out.extend_from_slice(&4u16.to_le_bytes());
        entry(&mut out, 0xFE, 4, 1, 0);
        entry(&mut out, 0x100, 4, 1, raw_dims.0);
        entry(&mut out, 0x101, 4, 1, raw_dims.1);
        entry(&mut out, 0x102, 3, 1, 12);
        out.extend_from_slice(&0u32.to_le_bytes());
        assert_eq!(out.len() as u32, make_at);
        out.extend_from_slice(b"Canon\0");
        out.extend_from_slice(b"2021:05:10 16:02:58\0");
        assert_eq!(out.len() as u32, jpeg_at);
        out.extend_from_slice(jpeg);
        out
    }

    #[test]
    fn damaged_header_does_not_ask_for_terabytes() {
        let path = std::env::temp_dir().join(format!("ms-riesig-{}.bmp", std::process::id()));
        image::RgbImage::new(8, 8).save(&path).unwrap();
        let mut data = std::fs::read(&path).unwrap();
        // Breite und Höhe im BMP-Kopf
        data[18..22].copy_from_slice(&60_000i32.to_le_bytes());
        data[22..26].copy_from_slice(&60_000i32.to_le_bytes());
        std::fs::write(&path, data).unwrap();
        let error = decode(&path).unwrap_err().to_string();
        std::fs::remove_file(&path).unwrap();
        assert!(error.contains("60000 × 60000"), "{error}");
    }

    #[test]
    fn extensions_are_classified_case_insensitively() {
        for ext in RAW_EXTENSIONS {
            assert_eq!(format_of(Path::new(&format!("a.{}", ext.to_uppercase()))), Some(Format::Raw), "{ext}");
        }
        assert_eq!(format_of(Path::new("IMG.HEIC")), Some(Format::Heif));
        assert_eq!(format_of(Path::new("x.Avif")), Some(Format::Heif));
        assert_eq!(format_of(Path::new("clip.MTS")), Some(Format::Video));
        assert_eq!(format_of(Path::new("photo.JPG")), Some(Format::Raster));
        assert_eq!(format_of(Path::new("notes.txt")), None);
        assert_eq!(format_of(Path::new("noext")), None);
    }

    #[test]
    fn tiff_raw_preview_metadata_and_orientation() {
        let dir = temp_dir("raw");
        let path = dir.join("Bild ä.CR2");
        std::fs::write(&path, synthetic_tiff_raw(&jpeg_bytes(300, 200), (6000, 4000))).unwrap();

        let meta = image_metadata(&path);
        // Orientation 6: Hochformat, Rohbildgröße statt Vorschaugröße.
        assert_eq!((meta.width, meta.height), (Some(4000), Some(6000)));
        let exif = meta.exif.expect("EXIF");
        let make = exif.get_field(exif::Tag::Make, exif::In::PRIMARY).unwrap().display_value().to_string();
        assert!(make.contains("Canon"), "{make}");
        assert!(exif.get_field(exif::Tag::DateTimeOriginal, exif::In::PRIMARY).is_some());

        let image = decode(&path).unwrap();
        assert_eq!((image.width(), image.height()), (200, 300));
        // Export und „Als Kopie speichern“ nehmen dasselbe Bild.
        let image = crate::edits::decode_oriented(&path).unwrap();
        assert_eq!((image.width(), image.height()), (200, 300));
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn rgb_strip_thumbnail_is_used_when_no_jpeg_exists() {
        let (w, h) = (6u32, 4u32);
        let mut out = b"MM\0*".to_vec();
        out.extend_from_slice(&8u32.to_be_bytes());
        let pixel_at = 8 + 2 + 8 * 12 + 4 + 6;
        out.extend_from_slice(&8u16.to_be_bytes());
        for (tag, typ, count, value) in [
            (0xFEu16, 4u16, 1u32, 1u32),
            (0x100, 4, 1, w),
            (0x101, 4, 1, h),
            (0x102, 3, 3, (8 + 2 + 8 * 12 + 4) as u32),
            (0x103, 3, 1, 1 << 16),
            (0x106, 3, 1, 2 << 16),
            (0x111, 4, 1, pixel_at as u32),
            (0x117, 4, 1, w * h * 3),
        ] {
            out.extend_from_slice(&tag.to_be_bytes());
            out.extend_from_slice(&typ.to_be_bytes());
            out.extend_from_slice(&count.to_be_bytes());
            out.extend_from_slice(&value.to_be_bytes());
        }
        out.extend_from_slice(&0u32.to_be_bytes());
        for _ in 0..3 {
            out.extend_from_slice(&8u16.to_be_bytes());
        }
        out.extend((0..w * h).flat_map(|i| [i as u8, 1, 2]));
        let dir = temp_dir("rgb");
        let path = dir.join("x.3fr");
        std::fs::write(&path, out).unwrap();
        let image = decode(&path).unwrap().into_rgb8();
        assert_eq!(image.dimensions(), (w, h));
        assert_eq!(image.get_pixel(5, 0).0, [5, 1, 2]);
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn raf_preview_at_fixed_header_offset() {
        let jpeg = jpeg_bytes(160, 120);
        let mut out = vec![0u8; 100];
        out[..15].copy_from_slice(b"FUJIFILMCCD-RAW");
        out[84..88].copy_from_slice(&100u32.to_be_bytes());
        out[88..92].copy_from_slice(&(jpeg.len() as u32).to_be_bytes());
        out.extend_from_slice(&jpeg);
        let dir = temp_dir("raf");
        let path = dir.join("a.RAF");
        std::fs::write(&path, out).unwrap();
        let image = decode_for_edge(&path, 64).unwrap();
        assert_eq!((image.width(), image.height()), (64, 48));
        let meta = image_metadata(&path);
        assert_eq!((meta.width, meta.height), (Some(160), Some(120)));
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn broken_or_empty_raw_fails_cleanly() {
        let dir = temp_dir("broken");
        for (name, data) in [("e.nef", Vec::new()), ("g.arw", vec![0x49; 5000]), ("t.dng", b"II*\0\xff\xff\xff\xff".to_vec())] {
            let path = dir.join(name);
            std::fs::write(&path, data).unwrap();
            assert!(decode(&path).is_err());
            let meta = image_metadata(&path);
            assert!(meta.width.is_none());
        }
        assert!(decode(&dir.join("missing.cr3")).is_err());
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn minolta_preview_with_damaged_soi_is_repaired() {
        let mut jpeg = jpeg_bytes(64, 48);
        jpeg[0] = 0x02;
        assert!(jpeg_header(&jpeg).is_none());
        fix_soi(&mut jpeg);
        assert_eq!(jpeg_header(&jpeg), Some((64, 48)));
    }

    #[test]
    fn ppm_output_is_parsed() {
        let mut data = b"P6\n# c\n2 1\n255\n".to_vec();
        data.extend_from_slice(&[1, 2, 3, 4, 5, 6]);
        let image = decode_ppm(data).unwrap().into_rgb8();
        assert_eq!(image.dimensions(), (2, 1));
        assert_eq!(image.get_pixel(1, 0).0, [4, 5, 6]);
        assert!(decode_ppm(b"P6\n2 2\n255\n\x01".to_vec()).is_err());
        assert!(decode_ppm(Vec::new()).is_err());
    }

    #[test]
    fn heif_meta_with_rotation_and_grid() {
        fn boxed(kind: &[u8; 4], body: &[u8]) -> Vec<u8> {
            let mut out = ((body.len() + 8) as u32).to_be_bytes().to_vec();
            out.extend_from_slice(kind);
            out.extend_from_slice(body);
            out
        }
        let pitm = boxed(b"pitm", &[0, 0, 0, 0, 0, 1]);
        let infe = boxed(b"infe", &[2, 0, 0, 0, 0, 1, 0, 0, b'g', b'r', b'i', b'd', 0]);
        let iinf = boxed(b"iinf", &[[0u8, 0, 0, 0, 0, 1].as_slice(), &infe].concat());
        let ispe = boxed(b"ispe", &[0, 0, 0, 0, 0, 0, 0x0F, 0xA0, 0, 0, 0x0B, 0xB8]);
        let irot = boxed(b"irot", &[1]);
        let ipco = boxed(b"ipco", &[ispe, irot].concat());
        let ipma = boxed(b"ipma", &[0, 0, 0, 0, 0, 0, 0, 1, 0, 1, 2, 0x01, 0x82]);
        let iprp = boxed(b"iprp", &[ipco, ipma].concat());
        let meta = [vec![0u8; 4], pitm, iinf, iprp].concat();
        let info = parse_heif_meta(&meta).unwrap();
        assert_eq!(info, HeifInfo { width: 3000, height: 4000, rotation: 1, grid: true });
        assert!(parse_heif_meta(&[0, 0, 0, 0]).is_none());
    }

    #[test]
    fn probe_json_is_interpreted() {
        let json: serde_json::Value = serde_json::from_str(
            r#"{"streams":[{"codec_type":"video","codec_name":"hevc","width":1920,"height":1080,
                "avg_frame_rate":"30000/1001","side_data_list":[{"rotation":-90}]}],
               "format":{"duration":"12.5","tags":{"creation_time":"2023-07-01T10:00:00.000000Z",
                "com.apple.quicktime.creationdate":"2023-07-01T12:00:00+0200",
                "com.apple.quicktime.location.ISO6709":"+48.8577+002.2950+035.000/",
                "com.apple.quicktime.make":"Apple"}}}"#,
        )
        .unwrap();
        let info = parse_probe(&json);
        assert_eq!((info.width, info.height), (Some(1080), Some(1920)));
        assert_eq!(info.duration_secs, Some(12.5));
        assert_eq!(info.creation_time.unwrap().to_rfc3339(), "2023-07-01T12:00:00+02:00");
        assert_eq!(info.location, Some((48.8577, 2.295)));
        assert_eq!(info.make.as_deref(), Some("Apple"));
        assert!((info.frame_rate.unwrap() - 29.97).abs() < 0.01);
        assert_eq!(parse_probe(&serde_json::json!({})), VideoInfo::default());
    }

    #[test]
    fn thumbnail_time_is_min_of_one_second_and_ten_percent() {
        assert_eq!(thumbnail_time(Some(60.0)), 1.0);
        assert!((thumbnail_time(Some(4.0)) - 0.4).abs() < 1e-9);
        assert_eq!(thumbnail_time(None), 1.0);
    }

    #[test]
    fn windows_ffmpeg_locations() {
        let env = |key: &str| match key {
            "ProgramFiles" => Some(OsString::from(r"C:\Program Files")),
            "USERPROFILE" => Some(OsString::from(r"C:\Users\a")),
            _ => None,
        };
        let dirs = windows_tool_dirs(&env);
        assert!(dirs.contains(&PathBuf::from(r"C:\Program Files").join("ffmpeg").join("bin")));
        assert!(dirs.contains(&PathBuf::from(r"C:\Users\a").join("scoop").join("shims")));
        assert!(dirs.contains(&PathBuf::from(r"C:\ProgramData\chocolatey").join("bin")));
    }

    /// Erzeugt Testmedien mit ffmpeg; `None` (Test wird übersprungen), wenn ffmpeg fehlt.
    fn ffmpeg_make(dir: &Path, name: &str, args: &[&str]) -> Option<PathBuf> {
        let Some(ffmpeg) = ffmpeg_path() else {
            eprintln!("ffmpeg fehlt – Test übersprungen");
            return None;
        };
        let out = dir.join(name);
        let status = Command::new(ffmpeg)
            .args(["-hide_banner", "-loglevel", "error", "-y"])
            .args(args)
            .arg(&out)
            .status()
            .ok()?;
        if !status.success() {
            eprintln!("ffmpeg konnte {name} nicht erzeugen – Test übersprungen");
            return None;
        }
        Some(out)
    }

    #[test]
    fn video_probe_and_frame() {
        let dir = temp_dir("video");
        let Some(path) = ffmpeg_make(
            &dir,
            "Clip mit Leerzeichen.MP4",
            &["-f", "lavfi", "-i", "testsrc2=size=320x240:rate=25:duration=3", "-c:v", "libx264", "-pix_fmt", "yuv420p",
              "-metadata", "creation_time=2022-03-04T05:06:07Z", "-metadata:s:v", "rotate=90"],
        ) else {
            return;
        };
        let info = probe_video(&path).unwrap();
        assert!((info.duration_secs.unwrap() - 3.0).abs() < 0.2);
        assert_eq!(info.creation_time.unwrap().timestamp(), 1_646_370_367);
        let frame = video_frame(&path, 100).unwrap();
        assert!(frame.width().max(frame.height()) <= 100);
        assert_eq!(info.width.unwrap() > info.height.unwrap(), frame.width() > frame.height());
        let full = decode(&path).unwrap();
        assert_eq!((Some(full.width()), Some(full.height())), (info.width, info.height));
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn avif_is_decoded_through_ffmpeg() {
        let dir = temp_dir("avif");
        let Some(path) = ffmpeg_make(
            &dir,
            "still.avif",
            &["-f", "lavfi", "-i", "testsrc2=size=320x240:rate=1", "-frames:v", "1", "-c:v", "libaom-av1",
              "-still-picture", "1", "-cpu-used", "8", "-pix_fmt", "yuv420p"],
        ) else {
            return;
        };
        assert_eq!(heif_info(&path).unwrap().width, 320);
        let meta = image_metadata(&path);
        assert_eq!((meta.width, meta.height), (Some(320), Some(240)));
        let thumb = decode_for_edge(&path, 160).unwrap();
        assert_eq!((thumb.width(), thumb.height()), (160, 120));
        // Auch mit falscher Endung wird HEIF/AVIF am Inhalt erkannt.
        let renamed = dir.join("still.jpg");
        std::fs::copy(&path, &renamed).unwrap();
        assert_eq!(decode(&renamed).unwrap().width(), 320);
        std::fs::remove_dir_all(dir).unwrap();
    }

    /// Manuell: `MEDIASORTER_SAMPLES=/pfad cargo test --lib formats -- --ignored real_samples --nocapture`
    #[test]
    #[ignore]
    fn real_samples() {
        let Some(dir) = std::env::var_os("MEDIASORTER_SAMPLES") else {
            eprintln!("MEDIASORTER_SAMPLES nicht gesetzt");
            return;
        };
        let mut files: Vec<_> = std::fs::read_dir(dir).unwrap().flatten().map(|e| e.path()).collect();
        files.sort();
        let mut failures = Vec::new();
        for path in files.iter().filter(|p| format_of(p).is_some()) {
            let start = Instant::now();
            let meta = image_metadata(path);
            let meta_time = start.elapsed();
            let exif = meta.exif.as_ref();
            let field = |tag| {
                exif.and_then(|e| e.get_field(tag, exif::In::PRIMARY))
                    .map(|f| f.display_value().to_string())
                    .unwrap_or_default()
            };
            let start = Instant::now();
            let thumb = decode_for_edge(path, 400);
            let thumb_time = start.elapsed();
            let start = Instant::now();
            let full = decode(path);
            let full_time = start.elapsed();
            let describe = |r: &Result<DynamicImage>| match r {
                Ok(i) => format!("{}x{}", i.width(), i.height()),
                Err(e) => format!("FEHLER {e:#}"),
            };
            println!(
                "{:<55} dims={:?}x{:?} make={} model={} date={} orient={} | meta {:?} thumb {} {:?} full {} {:?}",
                path.file_name().unwrap().to_string_lossy(),
                meta.width, meta.height,
                field(exif::Tag::Make), field(exif::Tag::Model), field(exif::Tag::DateTimeOriginal),
                field(exif::Tag::Orientation),
                meta_time, describe(&thumb), thumb_time, describe(&full), full_time
            );
            if let (Ok(image), Some(w), Some(h)) = (&full, meta.width, meta.height) {
                let (ra, rb) = (image.width() as f64 / image.height() as f64, w as f64 / h as f64);
                if (ra - rb).abs() / rb > 0.05 {
                    failures.push(format!("{}: Seitenverhältnis {}x{} vs {}x{}", path.display(), image.width(), image.height(), w, h));
                }
            }
            if full.is_err() || meta.width.is_none() {
                failures.push(format!("{}: {}", path.display(), describe(&full)));
            }
        }
        for failure in &failures {
            println!("PROBLEM {failure}");
        }
    }
}
