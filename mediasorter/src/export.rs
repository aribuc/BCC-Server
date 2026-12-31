//! Export of (edited) images as fresh JPEG files and "save edited copy".
//!
//! Every output is newly encoded from the decoded, EXIF-oriented and edited
//! pixels, so the pixel data is already upright and **no orientation tag is
//! written**. Metadata handling:
//!
//! - `strip_metadata == true`: no EXIF, XMP or IPTC is written at all.
//! - `strip_metadata == false`: the EXIF of the source is copied (camera,
//!   exposure settings, capture date, GPS, copyright, …) **except** the
//!   orientation tag, the embedded thumbnail, the maker note (its internal
//!   offsets would break) and the old pixel dimensions (replaced with the
//!   new ones). XMP/IPTC blocks of the source are not copied.
//! - The ICC colour profile of the source is always kept (if it is an RGB
//!   profile), because the pixel values only have their correct colours
//!   together with it.

use std::{
    collections::HashSet,
    fs,
    io::{BufReader, Cursor},
    path::{Path, PathBuf},
    sync::{
        atomic::{AtomicBool, AtomicUsize, Ordering},
        mpsc,
    },
};

use ab_glyph::{Font, FontRef, PxScale, ScaleFont};
use anyhow::{anyhow, Context, Result};
use chrono::{DateTime, Local, NaiveDate, NaiveDateTime};
use image::{
    codecs::jpeg::JpegEncoder, imageops::FilterType, DynamicImage, ExtendedColorType, ImageEncoder,
    RgbImage,
};
use serde::{Deserialize, Serialize};

use crate::edits::{self, EditStack};

/// Embedded watermark font: Noto Sans Bold (SIL Open Font License 1.1).
pub const WATERMARK_FONT: &[u8] = include_bytes!("../assets/fonts/NotoSans-Bold.ttf");
/// Licence text of [`WATERMARK_FONT`], to be shown in the "about" dialog.
pub const WATERMARK_FONT_LICENSE: &str = include_str!("../assets/fonts/NotoSans-OFL.txt");

/// JPEG quality of [`save_edited_copy`].
pub const EDITED_COPY_QUALITY: u8 = 92;

#[derive(Serialize, Deserialize, Clone, Copy, PartialEq, Eq, Debug, Default)]
pub enum Corner {
    TopLeft,
    TopRight,
    BottomLeft,
    #[default]
    BottomRight,
    Center,
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Debug)]
#[serde(default)]
pub struct Watermark {
    pub text: String,
    pub position: Corner,
    /// 0..1.
    pub opacity: f32,
    /// Font size relative to the image width (e.g. 0.04 = 4 %).
    pub size: f32,
}

impl Default for Watermark {
    fn default() -> Self {
        Self {
            text: String::new(),
            position: Corner::BottomRight,
            opacity: 0.6,
            size: 0.04,
        }
    }
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Debug)]
#[serde(default)]
pub struct ExportOptions {
    /// Longest edge in pixels; `None` keeps the full size. Never upscales.
    pub max_edge: Option<u32>,
    /// 1..100.
    pub jpeg_quality: u8,
    pub apply_edits: bool,
    pub watermark: Option<Watermark>,
    /// Do not copy EXIF data (see module docs).
    pub strip_metadata: bool,
    /// File name without extension. Placeholders: `{name}` (original file
    /// name without extension), `{datum}`/`{date}` (capture date YYYY-MM-DD,
    /// falls back to the file date), `{n}` (running number, 001, 002, …).
    pub name_template: String,
}

impl Default for ExportOptions {
    fn default() -> Self {
        Self {
            max_edge: Some(1600),
            jpeg_quality: 90,
            apply_edits: true,
            watermark: None,
            strip_metadata: false,
            name_template: "{name}".to_owned(),
        }
    }
}

/// Result of [`export_detailed`].
#[derive(Debug, Default)]
pub struct ExportReport {
    /// Written files in the order of the input items.
    pub written: Vec<PathBuf>,
    /// Source file and German error message.
    pub failed: Vec<(PathBuf, String)>,
    pub cancelled: bool,
}

/// Exports all items as JPEG into `target` (created if missing). Stops at the
/// first error. When cancelled, the files written so far are returned.
/// `progress(done, total)` is called on the calling thread.
pub fn export(
    items: &[(PathBuf, Option<EditStack>)],
    target: &Path,
    options: &ExportOptions,
    cancel: &AtomicBool,
    progress: &mut dyn FnMut(usize, usize),
) -> Result<Vec<PathBuf>> {
    let report = run_export(items, target, options, cancel, progress, true)?;
    if let Some((source, error)) = report.failed.into_iter().next() {
        let name = source
            .file_name()
            .map(|name| name.to_string_lossy().into_owned())
            .unwrap_or_default();
        return Err(anyhow!("Export von „{name}“ fehlgeschlagen: {error}"));
    }
    Ok(report.written)
}

/// Like [`export`], but continues after errors and reports them per file.
pub fn export_detailed(
    items: &[(PathBuf, Option<EditStack>)],
    target: &Path,
    options: &ExportOptions,
    cancel: &AtomicBool,
    progress: &mut dyn FnMut(usize, usize),
) -> Result<ExportReport> {
    run_export(items, target, options, cancel, progress, false)
}

fn run_export(
    items: &[(PathBuf, Option<EditStack>)],
    target: &Path,
    options: &ExportOptions,
    cancel: &AtomicBool,
    progress: &mut dyn FnMut(usize, usize),
    fail_fast: bool,
) -> Result<ExportReport> {
    let total = items.len();
    progress(0, total);
    if total == 0 {
        return Ok(ExportReport::default());
    }
    fs::create_dir_all(target).with_context(|| {
        format!(
            "Zielordner kann nicht angelegt werden: {}",
            target.display()
        )
    })?;

    // Plan all names first so numbering and conflict handling are deterministic.
    let template = if options.name_template.trim().is_empty() {
        "{name}"
    } else {
        &options.name_template
    };
    let needs_date = template.contains("{datum}") || template.contains("{date}");
    let mut used = HashSet::new();
    let destinations: Vec<PathBuf> = items
        .iter()
        .enumerate()
        .map(|(index, (source, _))| {
            let date = if needs_date {
                capture_date(source)
            } else {
                None
            };
            let base = sanitize_file_name(&expand_template(
                template,
                source,
                date,
                index + 1,
                total,
            ));
            unique_path(target, &base, &mut used)
        })
        .collect();

    // A few images in parallel; `edits::apply` is multi-threaded itself and
    // big images need a lot of memory.
    let workers = (std::thread::available_parallelism()
        .map(|n| n.get())
        .unwrap_or(2)
        / 4)
    .clamp(1, 3)
    .min(total);
    let next = AtomicUsize::new(0);
    let stop = AtomicBool::new(false);
    let mut results: Vec<Option<Result<PathBuf, String>>> = (0..total).map(|_| None).collect();

    std::thread::scope(|scope| {
        let (sender, receiver) = mpsc::channel();
        for _ in 0..workers {
            let sender = sender.clone();
            let (next, stop, destinations) = (&next, &stop, &destinations);
            scope.spawn(move || loop {
                if cancel.load(Ordering::Relaxed) || stop.load(Ordering::Relaxed) {
                    break;
                }
                let index = next.fetch_add(1, Ordering::Relaxed);
                let Some((source, edits)) = items.get(index) else {
                    break;
                };
                let edits = edits.as_ref().filter(|_| options.apply_edits);
                // A panicking decoder must not take the whole export (and the app) down.
                let destination = &destinations[index];
                let alternative = |n| numbered_alternative(destination, n);
                let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
                    export_one(source, edits, destination, &alternative, options)
                }))
                .unwrap_or_else(|_| Err(anyhow!("Interner Fehler beim Verarbeiten des Bildes")))
                .map_err(|error| format!("{error:#}"));
                if result.is_err() && fail_fast {
                    stop.store(true, Ordering::Relaxed);
                }
                if sender.send((index, result)).is_err() {
                    break;
                }
            });
        }
        drop(sender);
        let mut done = 0;
        for (index, result) in receiver {
            results[index] = Some(result);
            done += 1;
            progress(done, total);
        }
    });

    let mut report = ExportReport {
        cancelled: cancel.load(Ordering::Relaxed),
        ..ExportReport::default()
    };
    for ((source, _), result) in items.iter().zip(results) {
        match result {
            Some(Ok(path)) => report.written.push(path),
            Some(Err(error)) => report.failed.push((source.clone(), error)),
            None => {}
        }
    }
    Ok(report)
}

/// Renders and writes one file to `destination`, or - if that has been taken
/// in the meantime - to the first free `alternative(n)` (n = 2, 3, …).
fn export_one(
    source: &Path,
    edits: Option<&EditStack>,
    destination: &Path,
    alternative: &dyn Fn(u32) -> PathBuf,
    options: &ExportOptions,
) -> Result<PathBuf> {
    let (image, icc) = render_with_icc(source, edits, options)?;
    let exif = if options.strip_metadata {
        None
    } else {
        exif_for_copy(source, image.width(), image.height())
    };
    let bytes = encode_jpeg(&image, options.jpeg_quality, icc, exif)?;
    write_new_file(&bytes, destination, alternative).with_context(|| {
        format!(
            "Datei kann nicht geschrieben werden: {}",
            destination.display()
        )
    })
}

/// `dir/<stem of destination> (n).jpg`.
fn numbered_alternative(destination: &Path, n: u32) -> PathBuf {
    let stem = destination
        .file_stem()
        .map(|stem| stem.to_string_lossy().into_owned())
        .unwrap_or_default();
    destination.with_file_name(format!("{stem} ({n}).jpg"))
}

/// Produces the final export pixels (edits, resize, watermark) without writing
/// anything, e.g. for a preview.
pub fn render(
    source: &Path,
    edits: Option<&EditStack>,
    options: &ExportOptions,
) -> Result<RgbImage> {
    render_with_icc(source, edits, options).map(|(image, _)| image)
}

fn render_with_icc(
    source: &Path,
    edits: Option<&EditStack>,
    options: &ExportOptions,
) -> Result<(RgbImage, Option<Vec<u8>>)> {
    let (mut image, icc) = edits::decode_oriented_with_icc(source)?;
    // The output is always RGB; a CMYK or grey profile would falsify the colours.
    let icc = icc.filter(|icc| icc.get(16..20) == Some(b"RGB ".as_slice()));
    if let Some(edits) = edits.filter(|_| options.apply_edits) {
        image = edits::apply(image, edits);
    }
    if let Some(max_edge) = options.max_edge.filter(|&edge| edge > 0) {
        if image.width().max(image.height()) > max_edge {
            // Fast area-average pre-shrink to 2x the target; Lanczos3 on the full
            // camera image would take seconds (it is single-threaded).
            let pre = max_edge.saturating_mul(2);
            if image.width().max(image.height()) > pre.saturating_mul(2) {
                image = image.thumbnail(pre, pre);
            }
            image = image.resize(max_edge, max_edge, FilterType::Lanczos3);
        }
    }
    let mut rgb = flatten(image);
    if let Some(watermark) = &options.watermark {
        draw_watermark(&mut rgb, watermark);
    }
    Ok((rgb, icc))
}

/// Converts to RGB8, compositing transparent areas onto white.
fn flatten(image: DynamicImage) -> RgbImage {
    if !image.color().has_alpha() {
        return image.into_rgb8();
    }
    let rgba = image.into_rgba8();
    let (w, h) = rgba.dimensions();
    let mut data = Vec::with_capacity(w as usize * h as usize * 3);
    for px in rgba.pixels() {
        let alpha = px.0[3] as u32;
        for &value in &px.0[..3] {
            data.push(((value as u32 * alpha + 255 * (255 - alpha) + 127) / 255) as u8);
        }
    }
    RgbImage::from_raw(w, h, data).unwrap_or_else(|| RgbImage::new(w, h))
}

/// Writes `<stem> (bearbeitet).jpg` next to `source` (or `… (bearbeitet 2).jpg`
/// etc. if that exists) in full resolution. The original is never touched.
pub fn save_edited_copy(source: &Path, edits: &EditStack) -> Result<PathBuf> {
    let destination = edited_copy_path(source);
    let options = ExportOptions {
        max_edge: None,
        jpeg_quality: EDITED_COPY_QUALITY,
        apply_edits: true,
        watermark: None,
        strip_metadata: false,
        name_template: String::new(),
    };
    let alternative = |n| edited_copy_name(source, n);
    export_one(source, Some(edits), &destination, &alternative, &options)
}

/// First free `<stem> (bearbeitet[ n]).jpg` next to `source`.
pub fn edited_copy_path(source: &Path) -> PathBuf {
    (1..)
        .map(|n| edited_copy_name(source, n))
        .find(|path| path != source && !path.exists())
        .unwrap_or_else(|| edited_copy_name(source, 1))
}

fn edited_copy_name(source: &Path, n: u32) -> PathBuf {
    let dir = source.parent().map(Path::to_path_buf).unwrap_or_default();
    let stem = source
        .file_stem()
        .map(|stem| stem.to_string_lossy().into_owned())
        .unwrap_or_else(|| "Bild".to_owned());
    let suffix = if n <= 1 {
        String::new()
    } else {
        format!(" {n}")
    };
    dir.join(format!("{stem} (bearbeitet{suffix}).jpg"))
}

fn encode_jpeg(
    image: &RgbImage,
    quality: u8,
    icc: Option<Vec<u8>>,
    exif: Option<Vec<u8>>,
) -> Result<Vec<u8>> {
    let mut bytes = Cursor::new(Vec::new());
    let mut encoder = JpegEncoder::new_with_quality(&mut bytes, quality.clamp(1, 100));
    if let Some(icc) = icc {
        // Only fails for formats without ICC support; JPEG has it.
        let _ = encoder.set_icc_profile(icc);
    }
    if let Some(exif) = exif {
        let _ = encoder.set_exif_metadata(exif);
    }
    encoder
        .write_image(
            image.as_raw(),
            image.width(),
            image.height(),
            ExtendedColorType::Rgb8,
        )
        .context("JPEG konnte nicht erzeugt werden")?;
    Ok(bytes.into_inner())
}

/// Writes `bytes` to a new file without ever replacing an existing one.
///
/// The data goes to a hidden temporary file first (so an aborted export
/// leaves no broken JPEG), then the destination name is reserved with
/// `create_new` and the temporary file is renamed over that placeholder.
/// If `destination` exists by now, `alternative(2)`, `alternative(3)`, … are
/// tried. Returns the path actually written.
fn write_new_file(
    bytes: &[u8],
    destination: &Path,
    alternative: &dyn Fn(u32) -> PathBuf,
) -> std::io::Result<PathBuf> {
    static COUNTER: AtomicUsize = AtomicUsize::new(0);
    let file_name = destination
        .file_name()
        .map(|name| name.to_string_lossy().into_owned())
        .unwrap_or_default();
    let temp = destination.with_file_name(format!(
        ".{file_name}.{}-{}.part",
        std::process::id(),
        COUNTER.fetch_add(1, Ordering::Relaxed)
    ));
    fs::write(&temp, bytes).inspect_err(|_| {
        let _ = fs::remove_file(&temp);
    })?;
    let mut candidate = destination.to_path_buf();
    let mut n = 1;
    let result = loop {
        match fs::OpenOptions::new()
            .write(true)
            .create_new(true)
            .open(&candidate)
        {
            Ok(placeholder) => {
                drop(placeholder);
                match rename_retrying(&temp, &candidate) {
                    Ok(()) => break Ok(candidate),
                    Err(error) => {
                        let _ = fs::remove_file(&candidate);
                        break Err(error);
                    }
                }
            }
            Err(error) if error.kind() == std::io::ErrorKind::AlreadyExists && n < 10_000 => {
                n += 1;
                candidate = alternative(n);
            }
            Err(error) => break Err(error),
        }
    };
    if result.is_err() {
        let _ = fs::remove_file(&temp);
    }
    result
}

/// `fs::rename`, retried briefly on Windows where virus scanners and the
/// search indexer may hold freshly written files open for a moment.
fn rename_retrying(from: &Path, to: &Path) -> std::io::Result<()> {
    let attempts = if cfg!(windows) { 10 } else { 1 };
    let mut attempt = 1;
    loop {
        match fs::rename(from, to) {
            Err(error)
                if attempt < attempts && error.kind() == std::io::ErrorKind::PermissionDenied =>
            {
                attempt += 1;
                std::thread::sleep(std::time::Duration::from_millis(50));
            }
            result => return result,
        }
    }
}

// ---------------------------------------------------------------------------
// Metadata

fn read_exif(source: &Path) -> Option<exif::Exif> {
    let file = fs::File::open(source).ok()?;
    exif::Reader::new()
        .read_from_container(&mut BufReader::new(file))
        .ok()
}

/// Capture date from EXIF, otherwise the file's modification date.
pub fn capture_date(source: &Path) -> Option<NaiveDate> {
    let from_exif = read_exif(source).and_then(|exif| {
        [
            exif::Tag::DateTimeOriginal,
            exif::Tag::DateTimeDigitized,
            exif::Tag::DateTime,
        ]
        .into_iter()
        .find_map(|tag| {
            let field = exif.get_field(tag, exif::In::PRIMARY)?;
            let exif::Value::Ascii(values) = &field.value else {
                return None;
            };
            let text = String::from_utf8_lossy(values.first()?).into_owned();
            NaiveDateTime::parse_from_str(text.trim(), "%Y:%m:%d %H:%M:%S")
                .ok()
                .map(|dt| dt.date())
        })
    });
    from_exif.or_else(|| {
        let modified = fs::metadata(source).and_then(|meta| meta.modified()).ok()?;
        Some(DateTime::<Local>::from(modified).date_naive())
    })
}

/// EXIF block (TIFF data without the "Exif\0\0" header) for an exported copy.
fn exif_for_copy(source: &Path, width: u32, height: u32) -> Option<Vec<u8>> {
    use exif::{Field, In, Tag, Value};
    let exif = read_exif(source)?;
    let dropped = [
        Tag::Orientation,
        Tag::MakerNote,
        Tag::PixelXDimension,
        Tag::PixelYDimension,
        Tag::ImageWidth,
        Tag::ImageLength,
        Tag::BitsPerSample,
        Tag::Compression,
        Tag::PhotometricInterpretation,
        Tag::SamplesPerPixel,
        Tag::PlanarConfiguration,
        Tag::RowsPerStrip,
        Tag::YCbCrSubSampling,
    ];
    // Blobs that TIFF sources carry in IFD0: XMP, IPTC, Photoshop resources,
    // ICC profile (written separately), tile layout, PrintIM, DNG private data.
    const DROPPED_TIFF_TAGS: [u16; 9] = [700, 322, 323, 33723, 34377, 34675, 37724, 50341, 50740];
    let mut fields: Vec<Field> = exif
        .fields()
        .filter(|field| field.ifd_num == In::PRIMARY)
        .filter(|field| !dropped.contains(&field.tag))
        .filter(|field| {
            !(field.tag.context() == exif::Context::Tiff
                && DROPPED_TIFF_TAGS.contains(&field.tag.number()))
        })
        .filter(|field| !matches!(field.value, Value::Unknown(..)))
        .cloned()
        .collect();
    if fields.is_empty() {
        return None;
    }
    for (tag, value) in [
        (Tag::PixelXDimension, width),
        (Tag::PixelYDimension, height),
    ] {
        fields.push(Field {
            tag,
            ifd_num: In::PRIMARY,
            value: Value::Long(vec![value]),
        });
    }
    // The EXIF block must fit into one APP1 segment ("Exif\0\0" + TIFF data);
    // the JPEG encoder would otherwise write a wrong segment length and a
    // broken file. Drop the largest fields until it fits.
    for _ in 0..16 {
        let mut writer = exif::experimental::Writer::new();
        for field in &fields {
            writer.push_field(field);
        }
        let mut out = Cursor::new(Vec::new());
        writer.write(&mut out, exif.little_endian()).ok()?;
        let out = out.into_inner();
        if out.len() + 6 <= MAX_EXIF_SEGMENT {
            return Some(out);
        }
        let largest = fields
            .iter()
            .enumerate()
            .max_by_key(|(_, field)| value_size(&field.value))
            .map(|(index, _)| index)?;
        fields.swap_remove(largest);
    }
    None
}

/// Largest payload of a JPEG marker segment (65535 minus the length field).
const MAX_EXIF_SEGMENT: usize = 65_533;

/// Approximate encoded size of an EXIF value in bytes.
fn value_size(value: &exif::Value) -> usize {
    use exif::Value;
    match value {
        Value::Byte(v) | Value::Undefined(v, _) => v.len(),
        Value::SByte(v) => v.len(),
        Value::Ascii(v) => v.iter().map(|s| s.len() + 1).sum(),
        Value::Short(v) => v.len() * 2,
        Value::SShort(v) => v.len() * 2,
        Value::Long(v) => v.len() * 4,
        Value::SLong(v) => v.len() * 4,
        Value::Float(v) => v.len() * 4,
        Value::Rational(v) => v.len() * 8,
        Value::SRational(v) => v.len() * 8,
        Value::Double(v) => v.len() * 8,
        _ => 0,
    }
}

// ---------------------------------------------------------------------------
// File names

/// Replaces the placeholders of an export name template.
pub fn expand_template(
    template: &str,
    source: &Path,
    date: Option<NaiveDate>,
    n: usize,
    total: usize,
) -> String {
    let name = source
        .file_stem()
        .map(|stem| stem.to_string_lossy().into_owned())
        .unwrap_or_default();
    let date = date
        .map(|date| date.format("%Y-%m-%d").to_string())
        .unwrap_or_else(|| "ohne-Datum".to_owned());
    let width = total.to_string().len().max(3);
    template
        .replace("{name}", &name)
        .replace("{datum}", &date)
        .replace("{date}", &date)
        .replace("{n}", &format!("{n:0width$}"))
}

/// Makes `name` usable as a file name on Linux and Windows.
pub fn sanitize_file_name(name: &str) -> String {
    let mut cleaned: String = name
        .chars()
        .map(|c| {
            if c.is_control() || r#"<>:"/\|?*"#.contains(c) {
                '_'
            } else {
                c
            }
        })
        .collect();
    cleaned = cleaned.trim().trim_end_matches(['.', ' ']).to_owned();
    if cleaned.chars().count() > 180 {
        cleaned = cleaned
            .chars()
            .take(180)
            .collect::<String>()
            .trim_end_matches(['.', ' '])
            .to_owned();
    }
    if cleaned.is_empty() {
        return "Bild".to_owned();
    }
    // Windows reserves device names even with an extension ("NUL.txt"), so
    // the marker goes right behind the device name.
    let stem_len = cleaned.find('.').unwrap_or(cleaned.len());
    let stem = cleaned[..stem_len].trim_end().to_ascii_uppercase();
    let reserved = matches!(stem.as_str(), "CON" | "PRN" | "AUX" | "NUL")
        || ((stem.starts_with("COM") || stem.starts_with("LPT"))
            && stem.len() == 4
            && stem.as_bytes()[3].is_ascii_digit());
    if reserved {
        cleaned.insert(stem_len, '_');
    }
    cleaned
}

/// `dir/base.jpg`, or `dir/base (2).jpg` etc. if taken on disk or in `used`.
fn unique_path(dir: &Path, base: &str, used: &mut HashSet<String>) -> PathBuf {
    for n in 1.. {
        let file = if n == 1 {
            format!("{base}.jpg")
        } else {
            format!("{base} ({n}).jpg")
        };
        let path = dir.join(&file);
        // Case-insensitive, as on Windows.
        if !path.exists() && used.insert(file.to_lowercase()) {
            return path;
        }
    }
    unreachable!("unbounded range")
}

// ---------------------------------------------------------------------------
// Watermark

struct Coverage {
    width: usize,
    height: usize,
    alpha: Vec<f32>,
}

/// Positioned glyph outlines of a text and their pixel bounding box.
struct TextLayout {
    outlines: Vec<ab_glyph::OutlinedGlyph>,
    min_x: f32,
    min_y: f32,
    width: usize,
    height: usize,
}

/// Lays out (multi-line) text; lines are aligned according to `corner`.
/// Nothing is rasterised yet, so this is cheap even for absurd sizes.
fn layout(font: &FontRef<'_>, text: &str, px: f32, corner: Corner) -> Option<TextLayout> {
    let scale = PxScale::from(px);
    let scaled = font.as_scaled(scale);
    let line_height = scaled.height() + scaled.line_gap();

    let mut lines = Vec::new();
    for (index, line) in text.lines().enumerate() {
        let mut caret = 0.0;
        let mut previous = None;
        let mut glyphs = Vec::new();
        for c in line.chars().filter(|c| !c.is_control()) {
            let id = scaled.glyph_id(c);
            if let Some(previous) = previous {
                caret += scaled.kern(previous, id);
            }
            glyphs.push(id.with_scale_and_position(
                scale,
                ab_glyph::point(caret, scaled.ascent() + index as f32 * line_height),
            ));
            caret += scaled.h_advance(id);
            previous = Some(id);
        }
        lines.push((caret, glyphs));
    }
    let max_width = lines.iter().map(|(width, _)| *width).fold(0.0, f32::max);

    let mut outlines = Vec::new();
    for (width, glyphs) in lines {
        let shift = match corner {
            Corner::TopLeft | Corner::BottomLeft => 0.0,
            Corner::TopRight | Corner::BottomRight => max_width - width,
            Corner::Center => (max_width - width) / 2.0,
        };
        for mut glyph in glyphs {
            glyph.position.x += shift;
            if let Some(outline) = font.outline_glyph(glyph) {
                outlines.push(outline);
            }
        }
    }
    let first = outlines.first()?.px_bounds();
    let (mut min_x, mut min_y, mut max_x, mut max_y) =
        (first.min.x, first.min.y, first.max.x, first.max.y);
    for bounds in outlines.iter().map(|outline| outline.px_bounds()) {
        min_x = min_x.min(bounds.min.x);
        min_y = min_y.min(bounds.min.y);
        max_x = max_x.max(bounds.max.x);
        max_y = max_y.max(bounds.max.y);
    }
    Some(TextLayout {
        outlines,
        min_x,
        min_y,
        width: (max_x - min_x).ceil() as usize + 1,
        height: (max_y - min_y).ceil() as usize + 1,
    })
}

fn rasterize(layout: &TextLayout) -> Coverage {
    let (width, height) = (layout.width, layout.height);
    let mut alpha = vec![0.0f32; width * height];
    for outline in &layout.outlines {
        let bounds = outline.px_bounds();
        let (ox, oy) = (
            (bounds.min.x - layout.min_x) as usize,
            (bounds.min.y - layout.min_y) as usize,
        );
        outline.draw(|x, y, coverage| {
            let (x, y) = (ox + x as usize, oy + y as usize);
            if x < width && y < height {
                let cell = &mut alpha[y * width + x];
                *cell = (*cell + coverage).min(1.0);
            }
        });
    }
    Coverage {
        width,
        height,
        alpha,
    }
}

/// Draws white text with a soft dark shadow into a corner of the image.
pub fn draw_watermark(image: &mut RgbImage, watermark: &Watermark) {
    let text = watermark.text.trim();
    let opacity = if watermark.opacity.is_finite() {
        watermark.opacity.clamp(0.0, 1.0)
    } else {
        0.6
    };
    if text.is_empty() || opacity <= 0.0 || image.width() < 8 || image.height() < 8 {
        return;
    }
    let Ok(font) = FontRef::try_from_slice(WATERMARK_FONT) else {
        return;
    };
    let (w, h) = (image.width() as f32, image.height() as f32);
    let margin = (w.min(h) * 0.025).max(2.0);
    let size = if watermark.size.is_finite() {
        watermark.size.clamp(0.005, 0.5)
    } else {
        0.04
    };
    let mut px = (size * w).max(6.0);
    let Some(mut text_layout) = layout(&font, text, px, watermark.position) else {
        return;
    };
    // Shrink text that does not fit into the image (before rasterising, so a
    // long text never allocates a huge coverage buffer).
    let (available_w, available_h) = (w - 2.0 * margin, h - 2.0 * margin);
    let fit = (available_w / text_layout.width as f32).min(available_h / text_layout.height as f32);
    if fit < 1.0 {
        px = (px * fit * 0.98).max(3.0);
        match layout(&font, text, px, watermark.position) {
            Some(smaller) => text_layout = smaller,
            None => return,
        }
    }
    let coverage = rasterize(&text_layout);

    let (cw, ch) = (coverage.width as f32, coverage.height as f32);
    let (x, y) = match watermark.position {
        Corner::TopLeft => (margin, margin),
        Corner::TopRight => (w - margin - cw, margin),
        Corner::BottomLeft => (margin, h - margin - ch),
        Corner::BottomRight => (w - margin - cw, h - margin - ch),
        Corner::Center => ((w - cw) / 2.0, (h - ch) / 2.0),
    };
    let (x, y) = (x.max(0.0).round() as i64, y.max(0.0).round() as i64);
    let shadow = (px / 18.0).round().max(1.0) as i64;
    blend(image, &coverage, x + shadow, y + shadow, 0, opacity * 0.55);
    blend(image, &coverage, x, y, 255, opacity);
}

fn blend(image: &mut RgbImage, coverage: &Coverage, x0: i64, y0: i64, color: u8, opacity: f32) {
    let (w, h) = (image.width() as i64, image.height() as i64);
    for my in 0..coverage.height {
        let y = y0 + my as i64;
        if !(0..h).contains(&y) {
            continue;
        }
        for mx in 0..coverage.width {
            let x = x0 + mx as i64;
            let alpha = coverage.alpha[my * coverage.width + mx] * opacity;
            if alpha <= 0.0 || !(0..w).contains(&x) {
                continue;
            }
            let pixel = image.get_pixel_mut(x as u32, y as u32);
            for value in &mut pixel.0 {
                *value = (*value as f32 * (1.0 - alpha) + color as f32 * alpha).round() as u8;
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::edits::Filter;
    use image::Rgb;
    use std::time::{SystemTime, UNIX_EPOCH};

    fn test_dir(name: &str) -> PathBuf {
        let unique = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap()
            .as_nanos();
        let dir = std::env::temp_dir().join(format!(
            "media-sorter-export-{name}-{}-{unique}",
            std::process::id()
        ));
        fs::create_dir_all(&dir).unwrap();
        dir
    }

    fn no_progress() -> impl FnMut(usize, usize) {
        |_, _| {}
    }

    /// JPEG whose stored pixels are 40x20 (left half red) with EXIF orientation 6
    /// (displayed rotated 90° clockwise, i.e. 20x40) and a capture date.
    fn rotated_jpeg(path: &Path) {
        use exif::{Field, In, Tag, Value};
        let image = RgbImage::from_fn(40, 20, |x, _| {
            if x < 20 {
                Rgb([255, 0, 0])
            } else {
                Rgb([0, 0, 255])
            }
        });
        let fields = [
            Field {
                tag: Tag::Orientation,
                ifd_num: In::PRIMARY,
                value: Value::Short(vec![6]),
            },
            Field {
                tag: Tag::Model,
                ifd_num: In::PRIMARY,
                value: Value::Ascii(vec![b"Testkamera".to_vec()]),
            },
            Field {
                tag: Tag::DateTimeOriginal,
                ifd_num: In::PRIMARY,
                value: Value::Ascii(vec![b"2021:07:14 10:20:30".to_vec()]),
            },
        ];
        let mut writer = exif::experimental::Writer::new();
        for field in &fields {
            writer.push_field(field);
        }
        let mut exif = Cursor::new(Vec::new());
        writer.write(&mut exif, false).unwrap();
        let mut bytes = Vec::new();
        let mut encoder = JpegEncoder::new_with_quality(&mut bytes, 95);
        encoder.set_exif_metadata(exif.into_inner()).unwrap();
        encoder
            .write_image(image.as_raw(), 40, 20, ExtendedColorType::Rgb8)
            .unwrap();
        fs::write(path, bytes).unwrap();
    }

    fn exif_of(path: &Path) -> Option<exif::Exif> {
        read_exif(path)
    }

    #[test]
    fn export_resizes_and_names_files() {
        let dir = test_dir("resize");
        let a = dir.join("Strand.png");
        let b = dir.join("Berg.png");
        RgbImage::from_pixel(300, 200, Rgb([10, 200, 30]))
            .save(&a)
            .unwrap();
        RgbImage::from_pixel(100, 400, Rgb([10, 20, 30]))
            .save(&b)
            .unwrap();
        let target = dir.join("out");
        let options = ExportOptions {
            max_edge: Some(150),
            ..ExportOptions::default()
        };
        let mut calls = Vec::new();
        let written = export(
            &[(a.clone(), None), (b.clone(), None)],
            &target,
            &options,
            &AtomicBool::new(false),
            &mut |done, total| calls.push((done, total)),
        )
        .unwrap();
        assert_eq!(
            written,
            vec![target.join("Strand.jpg"), target.join("Berg.jpg")]
        );
        assert_eq!(image::image_dimensions(&written[0]).unwrap(), (150, 100));
        assert_eq!(image::image_dimensions(&written[1]).unwrap(), (38, 150));
        assert_eq!(calls.first(), Some(&(0, 2)));
        assert_eq!(calls.last(), Some(&(2, 2)));

        // Second export into the same folder does not overwrite.
        let again = export(
            &[(a.clone(), None)],
            &target,
            &options,
            &AtomicBool::new(false),
            &mut no_progress(),
        )
        .unwrap();
        assert_eq!(again, vec![target.join("Strand (2).jpg")]);

        // Templates with number and date; small images are not upscaled.
        let options = ExportOptions {
            max_edge: Some(5000),
            name_template: "Urlaub {datum}_{n}".to_owned(),
            ..ExportOptions::default()
        };
        let written = export(
            &[(a.clone(), None), (b, None)],
            &target,
            &options,
            &AtomicBool::new(false),
            &mut no_progress(),
        )
        .unwrap();
        let today = capture_date(&a).unwrap().format("%Y-%m-%d").to_string();
        assert_eq!(written[0], target.join(format!("Urlaub {today}_001.jpg")));
        assert_eq!(written[1], target.join(format!("Urlaub {today}_002.jpg")));
        assert_eq!(image::image_dimensions(&written[0]).unwrap(), (300, 200));
        assert!(!fs::read_dir(&target).unwrap().any(|e| e
            .unwrap()
            .file_name()
            .to_string_lossy()
            .ends_with(".part")));
        fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn export_applies_edits_only_when_enabled() {
        let dir = test_dir("edits");
        let source = dir.join("bild.png");
        RgbImage::from_pixel(60, 40, Rgb([200, 100, 50]))
            .save(&source)
            .unwrap();
        let edits = EditStack {
            rotate: 90,
            filter: Filter::BlackWhite,
            ..EditStack::default()
        };
        let items = [(source.clone(), Some(edits))];
        let options = ExportOptions {
            max_edge: None,
            jpeg_quality: 95,
            ..ExportOptions::default()
        };
        let out = export(
            &items,
            &dir.join("a"),
            &options,
            &AtomicBool::new(false),
            &mut no_progress(),
        )
        .unwrap();
        let image = image::open(&out[0]).unwrap().into_rgb8();
        assert_eq!(image.dimensions(), (40, 60));
        let p = image.get_pixel(20, 30).0;
        assert!(p[0].abs_diff(p[2]) <= 3, "{p:?}");

        let options = ExportOptions {
            apply_edits: false,
            ..options
        };
        let out = export(
            &items,
            &dir.join("b"),
            &options,
            &AtomicBool::new(false),
            &mut no_progress(),
        )
        .unwrap();
        let image = image::open(&out[0]).unwrap().into_rgb8();
        assert_eq!(image.dimensions(), (60, 40));
        assert!(image.get_pixel(30, 20).0[0] > 180);
        fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn export_keeps_orientation_semantics_and_metadata() {
        let dir = test_dir("exif");
        let source = dir.join("IMG_1.jpg");
        rotated_jpeg(&source);
        assert_eq!(capture_date(&source), NaiveDate::from_ymd_opt(2021, 7, 14));

        let options = ExportOptions {
            max_edge: None,
            name_template: "{datum}".to_owned(),
            ..ExportOptions::default()
        };
        let out = export(
            &[(source.clone(), None)],
            &dir.join("keep"),
            &options,
            &AtomicBool::new(false),
            &mut no_progress(),
        )
        .unwrap();
        assert_eq!(out[0].file_name().unwrap(), "2021-07-14.jpg");
        // Pixels are upright (rotated clockwise: red now on top) and no orientation tag is written.
        let image = edits::decode_oriented(&out[0]).unwrap().into_rgb8();
        assert_eq!(image.dimensions(), (20, 40));
        assert!(image.get_pixel(10, 5).0[0] > 200 && image.get_pixel(10, 35).0[2] > 200);
        let exif = exif_of(&out[0]).expect("EXIF kept");
        assert!(exif
            .get_field(exif::Tag::Orientation, exif::In::PRIMARY)
            .is_none());
        assert!(exif
            .get_field(exif::Tag::DateTimeOriginal, exif::In::PRIMARY)
            .is_some());
        assert!(exif
            .get_field(exif::Tag::Model, exif::In::PRIMARY)
            .is_some());
        let px = exif
            .get_field(exif::Tag::PixelXDimension, exif::In::PRIMARY)
            .unwrap();
        assert_eq!(px.value.get_uint(0), Some(20));

        let strip = ExportOptions {
            strip_metadata: true,
            ..options
        };
        let out = export(
            &[(source.clone(), None)],
            &dir.join("strip"),
            &strip,
            &AtomicBool::new(false),
            &mut no_progress(),
        )
        .unwrap();
        assert!(exif_of(&out[0]).is_none());
        assert_eq!(image::image_dimensions(&out[0]).unwrap(), (20, 40));
        fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn watermark_draws_umlauts_in_corner() {
        let font = FontRef::try_from_slice(WATERMARK_FONT).unwrap();
        for c in ['ä', 'ö', 'ü', 'Ä', 'Ö', 'Ü', 'ß', '©', '€'] {
            assert_ne!(font.glyph_id(c).0, 0, "missing glyph {c}");
        }
        assert!(WATERMARK_FONT_LICENSE.contains("SIL OPEN FONT LICENSE"));

        let grey = Rgb([100, 100, 100]);
        let mut image = RgbImage::from_pixel(400, 200, grey);
        let watermark = Watermark {
            text: "© Grüße Äöü".to_owned(),
            position: Corner::BottomRight,
            opacity: 1.0,
            size: 0.05,
        };
        draw_watermark(&mut image, &watermark);
        let changed = |x0: u32, y0: u32, x1: u32, y1: u32| {
            (y0..y1)
                .flat_map(|y| (x0..x1).map(move |x| (x, y)))
                .filter(|&(x, y)| *image.get_pixel(x, y) != grey)
                .count()
        };
        assert!(changed(200, 150, 400, 200) > 100);
        assert_eq!(changed(0, 0, 200, 100), 0);
        let brightest = image.pixels().map(|p| p.0[0]).max().unwrap();
        let darkest = image.pixels().map(|p| p.0[0]).min().unwrap();
        assert!(brightest > 240 && darkest < 70, "{brightest} {darkest}");

        // Top left, half opacity: never fully white.
        let mut image = RgbImage::from_pixel(400, 200, grey);
        draw_watermark(
            &mut image,
            &Watermark {
                position: Corner::TopLeft,
                opacity: 0.5,
                ..watermark.clone()
            },
        );
        assert!(changed_any(&image, grey, 0, 0, 200, 100));
        assert!(image.pixels().all(|p| p.0[0] < 200));

        // Huge text is shrunk to fit; tiny images are skipped without panicking.
        let mut image = RgbImage::from_pixel(100, 50, grey);
        draw_watermark(
            &mut image,
            &Watermark {
                size: 0.5,
                text: "Sehr langer Text".to_owned(),
                ..watermark.clone()
            },
        );
        // A pasted paragraph at the maximum size stays within the image and
        // does not allocate a coverage buffer of the unshrunk size.
        let mut wide = RgbImage::from_pixel(3000, 2000, grey);
        let started = std::time::Instant::now();
        draw_watermark(
            &mut wide,
            &Watermark {
                size: 0.5,
                text: "Ein sehr langer Absatz über Größe ".repeat(300),
                ..watermark.clone()
            },
        );
        assert!(started.elapsed().as_secs() < 5);
        assert!(changed_any(&wide, grey, 0, 1000, 3000, 2000));
        let mut tiny = RgbImage::from_pixel(4, 4, grey);
        draw_watermark(&mut tiny, &watermark);
        assert!(tiny.pixels().all(|p| *p == grey));
    }

    fn changed_any(image: &RgbImage, color: Rgb<u8>, x0: u32, y0: u32, x1: u32, y1: u32) -> bool {
        (y0..y1).any(|y| (x0..x1).any(|x| *image.get_pixel(x, y) != color))
    }

    #[test]
    fn export_with_watermark_changes_output() {
        let dir = test_dir("wm");
        let source = dir.join("a.png");
        RgbImage::from_pixel(400, 300, Rgb([30, 30, 30]))
            .save(&source)
            .unwrap();
        let options = ExportOptions {
            watermark: Some(Watermark {
                text: "MediaSorter".to_owned(),
                opacity: 1.0,
                ..Watermark::default()
            }),
            jpeg_quality: 95,
            ..ExportOptions::default()
        };
        let out = export(
            &[(source, None)],
            &dir,
            &options,
            &AtomicBool::new(false),
            &mut no_progress(),
        )
        .unwrap();
        let image = image::open(&out[0]).unwrap().into_rgb8();
        assert!(image.pixels().any(|p| p.0[0] > 200));
        assert!(image.get_pixel(10, 10).0[0] < 50);
        fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn save_edited_copy_keeps_original() {
        let dir = test_dir("copy");
        let source = dir.join("Foto.jpg");
        rotated_jpeg(&source);
        let before = fs::read(&source).unwrap();
        let edits = EditStack {
            exposure: 0.5,
            ..EditStack::default()
        };

        let copy = save_edited_copy(&source, &edits).unwrap();
        assert_eq!(copy, dir.join("Foto (bearbeitet).jpg"));
        assert_eq!(fs::read(&source).unwrap(), before);
        assert_eq!(image::image_dimensions(&copy).unwrap(), (20, 40));
        let exif = exif_of(&copy).unwrap();
        assert!(exif
            .get_field(exif::Tag::Orientation, exif::In::PRIMARY)
            .is_none());

        let second = save_edited_copy(&source, &edits).unwrap();
        assert_eq!(second, dir.join("Foto (bearbeitet 2).jpg"));
        fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn writing_never_replaces_existing_files() {
        let dir = test_dir("noclobber");
        let taken = dir.join("Bild.jpg");
        fs::write(&taken, b"fremde Datei").unwrap();
        let alternative = |n| numbered_alternative(&taken, n);
        let written = write_new_file(b"neu", &taken, &alternative).unwrap();
        assert_eq!(written, dir.join("Bild (2).jpg"));
        assert_eq!(fs::read(&taken).unwrap(), b"fremde Datei");
        assert_eq!(fs::read(&written).unwrap(), b"neu");
        // No temporary files are left behind.
        assert_eq!(fs::read_dir(&dir).unwrap().count(), 2);

        // Concurrent "save edited copy" calls get distinct files.
        let source = dir.join("Grüße aus Köln.jpg");
        rotated_jpeg(&source);
        let edits = EditStack {
            contrast: 0.3,
            ..EditStack::default()
        };
        let mut copies: Vec<PathBuf> = std::thread::scope(|scope| {
            let handles: Vec<_> = (0..4)
                .map(|_| scope.spawn(|| save_edited_copy(&source, &edits).unwrap()))
                .collect();
            handles.into_iter().map(|h| h.join().unwrap()).collect()
        });
        copies.sort();
        copies.dedup();
        assert_eq!(copies.len(), 4, "{copies:?}");
        for copy in &copies {
            assert_eq!(image::image_dimensions(copy).unwrap(), (20, 40));
        }
        assert!(!fs::read_dir(&dir).unwrap().any(|e| e
            .unwrap()
            .file_name()
            .to_string_lossy()
            .ends_with(".part")));
        fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn errors_cancel_and_lenient_mode() {
        let dir = test_dir("errors");
        let good = dir.join("gut.png");
        RgbImage::from_pixel(20, 20, Rgb([1, 2, 3]))
            .save(&good)
            .unwrap();
        let bad = dir.join("kaputt.jpg");
        fs::write(&bad, b"kein bild").unwrap();
        let items = [(bad.clone(), None), (good.clone(), None)];
        let options = ExportOptions::default();

        let error = export(
            &items,
            &dir.join("a"),
            &options,
            &AtomicBool::new(false),
            &mut no_progress(),
        )
        .unwrap_err();
        assert!(error.to_string().contains("kaputt.jpg"), "{error}");

        let report = export_detailed(
            &items,
            &dir.join("b"),
            &options,
            &AtomicBool::new(false),
            &mut no_progress(),
        )
        .unwrap();
        assert_eq!(report.written, vec![dir.join("b").join("gut.jpg")]);
        assert_eq!(report.failed.len(), 1);
        assert_eq!(report.failed[0].0, bad);

        let cancelled = export(
            &items,
            &dir.join("c"),
            &options,
            &AtomicBool::new(true),
            &mut no_progress(),
        )
        .unwrap();
        assert!(cancelled.is_empty());
        fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn rgb_icc_profiles_are_kept() {
        let dir = test_dir("icc");
        let mut written = Vec::new();
        for space in [b"RGB ", b"CMYK"] {
            let mut icc = vec![0u8; 132];
            icc[16..20].copy_from_slice(space);
            let source = dir.join(format!("{}.jpg", String::from_utf8_lossy(space).trim()));
            let mut bytes = Vec::new();
            let mut encoder = JpegEncoder::new_with_quality(&mut bytes, 90);
            encoder.set_icc_profile(icc.clone()).unwrap();
            encoder
                .write_image(&[80u8; 16 * 16 * 3], 16, 16, ExtendedColorType::Rgb8)
                .unwrap();
            fs::write(&source, bytes).unwrap();
            let out = export(
                &[(source, None)],
                &dir.join("out"),
                &ExportOptions::default(),
                &AtomicBool::new(false),
                &mut no_progress(),
            )
            .unwrap();
            let (_, read_back) = edits::decode_oriented_with_icc(&out[0]).unwrap();
            written.push((icc, read_back));
        }
        assert_eq!(written[0].1.as_ref(), Some(&written[0].0));
        assert_eq!(written[1].1, None);
        fs::remove_dir_all(dir).unwrap();
    }

    /// Real camera files (EXIF orientations 1/3/6/8, Canon/Nikon EXIF with GPS):
    /// `MEDIASORTER_IMAGING_SAMPLES=<dir> cargo test --lib export -- --ignored`
    #[test]
    #[ignore]
    fn real_samples_export() {
        let dir = PathBuf::from(
            std::env::var_os("MEDIASORTER_IMAGING_SAMPLES").expect("MEDIASORTER_IMAGING_SAMPLES"),
        );
        let out = test_dir("samples");
        let items: Vec<(PathBuf, Option<EditStack>)> = ["1", "3", "6", "8"]
            .iter()
            .map(|n| (dir.join(format!("Landscape_{n}.jpg")), None))
            .collect();
        let options = ExportOptions {
            max_edge: Some(900),
            name_template: "{name}_{n}".to_owned(),
            ..ExportOptions::default()
        };
        let written = export(
            &items,
            &out,
            &options,
            &AtomicBool::new(false),
            &mut no_progress(),
        )
        .unwrap();
        let reference = image::open(&written[0]).unwrap().into_rgb8();
        for path in &written {
            // Every orientation ends up as the same upright 900x600 landscape.
            let image = image::open(path).unwrap().into_rgb8();
            assert_eq!(image.dimensions(), (900, 600), "{}", path.display());
            let diff: u64 = image
                .as_raw()
                .iter()
                .zip(reference.as_raw())
                .map(|(a, b)| a.abs_diff(*b) as u64)
                .sum();
            assert!(
                diff / (image.as_raw().len() as u64) < 8,
                "{}",
                path.display()
            );
            let exif = exif_of(path);
            assert!(exif.is_none_or(|exif| exif
                .get_field(exif::Tag::Orientation, exif::In::PRIMARY)
                .is_none()));
        }

        // GPS, camera and date survive unless stripped.
        let gps = dir.join("gps_sample.jpg");
        let edits = EditStack {
            auto_contrast: true,
            sharpen: 0.4,
            ..EditStack::default()
        };
        let copy = export(
            &[(gps.clone(), Some(edits))],
            &out.join("gps"),
            &ExportOptions {
                max_edge: None,
                name_template: "{datum}".to_owned(),
                ..ExportOptions::default()
            },
            &AtomicBool::new(false),
            &mut no_progress(),
        )
        .unwrap();
        assert_eq!(copy[0].file_name().unwrap(), "2008-10-22.jpg");
        let exif = exif_of(&copy[0]).unwrap();
        for tag in [
            exif::Tag::GPSLatitude,
            exif::Tag::Model,
            exif::Tag::DateTimeOriginal,
        ] {
            assert!(exif.get_field(tag, exif::In::PRIMARY).is_some(), "{tag}");
        }
        fs::remove_dir_all(out).unwrap();
    }

    /// Walks the marker segments up to SOS: every length must land on the next marker.
    fn jpeg_structure_ok(bytes: &[u8]) -> bool {
        if bytes.get(..2) != Some(&[0xFF, 0xD8]) {
            return false;
        }
        let mut at = 2;
        while at + 4 <= bytes.len() {
            if bytes[at] != 0xFF {
                return false;
            }
            let marker = bytes[at + 1];
            let len = u16::from_be_bytes([bytes[at + 2], bytes[at + 3]]) as usize;
            if marker == 0xDA {
                return true;
            }
            at += 2 + len;
        }
        false
    }

    /// A source whose EXIF almost fills the 64 KiB APP1 segment: the copied
    /// EXIF (plus the new pixel dimensions) must never produce a broken JPEG.
    #[test]
    fn oversized_exif_never_corrupts_output() {
        use exif::{Field, In, Tag, Value};
        let dir = test_dir("bigexif");
        let source = dir.join("gross.jpg");
        let description = Field {
            tag: Tag::ImageDescription,
            ifd_num: In::PRIMARY,
            value: Value::Ascii(vec![vec![b'x'; 65_470]]),
        };
        let model = Field {
            tag: Tag::Model,
            ifd_num: In::PRIMARY,
            value: Value::Ascii(vec![b"Testkamera".to_vec()]),
        };
        let mut writer = exif::experimental::Writer::new();
        writer.push_field(&description);
        writer.push_field(&model);
        let mut exif = Cursor::new(Vec::new());
        writer.write(&mut exif, false).unwrap();
        let exif = exif.into_inner();
        assert!((65_500..=65_533).contains(&(exif.len() + 6)), "{}", exif.len());
        let mut bytes = Vec::new();
        let mut encoder = JpegEncoder::new_with_quality(&mut bytes, 90);
        encoder.set_exif_metadata(exif).unwrap();
        encoder
            .write_image(&[90u8; 32 * 16 * 3], 32, 16, ExtendedColorType::Rgb8)
            .unwrap();
        fs::write(&source, bytes).unwrap();
        assert!(read_exif(&source).is_some());

        let out = export(
            &[(source, None)],
            &dir.join("out"),
            &ExportOptions::default(),
            &AtomicBool::new(false),
            &mut no_progress(),
        )
        .unwrap();
        assert!(jpeg_structure_ok(&fs::read(&out[0]).unwrap()));
        let image = image::open(&out[0]).expect("valid JPEG").into_rgb8();
        assert_eq!(image.dimensions(), (32, 16));
        // The small fields survive, the oversized one is dropped.
        let exif = exif_of(&out[0]).expect("EXIF kept");
        assert!(exif.get_field(Tag::Model, In::PRIMARY).is_some());
        fs::remove_dir_all(dir).unwrap();
    }

    /// `cargo test --release --lib export::tests::bench_export -- --ignored --nocapture`
    #[test]
    #[ignore]
    fn bench_export() {
        let dir = test_dir("bench");
        let source = dir.join("gross.jpg");
        let image = RgbImage::from_fn(6000, 4000, |x, y| {
            Rgb([(x % 256) as u8, (y % 256) as u8, ((x ^ y) % 256) as u8])
        });
        image.save(&source).unwrap();
        let edits = EditStack {
            exposure: 0.2,
            contrast: 0.2,
            sharpen: 0.4,
            auto_contrast: true,
            ..EditStack::default()
        };
        let timed = |label: &str, f: &mut dyn FnMut()| {
            let start = std::time::Instant::now();
            f();
            println!("{label}: {} ms", start.elapsed().as_millis());
        };
        timed("decode 6000x4000", &mut || {
            edits::decode_oriented(&source).unwrap();
        });
        let options = ExportOptions {
            watermark: Some(Watermark {
                text: "© Grüße".to_owned(),
                ..Watermark::default()
            }),
            ..ExportOptions::default()
        };
        timed("export 1 x 6000x4000 -> 1600 (edits + watermark)", &mut || {
            export(
                &[(source.clone(), Some(edits.clone()))],
                &dir.join("a"),
                &options,
                &AtomicBool::new(false),
                &mut no_progress(),
            )
            .unwrap();
        });
        let items: Vec<_> = (0..6).map(|_| (source.clone(), Some(edits.clone()))).collect();
        timed("export 6 x 6000x4000 -> 1600", &mut || {
            export(&items, &dir.join("b"), &options, &AtomicBool::new(false), &mut no_progress())
                .unwrap();
        });
        timed("save_edited_copy 6000x4000", &mut || {
            save_edited_copy(&source, &edits).unwrap();
        });
        fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn file_names_are_safe() {
        assert_eq!(sanitize_file_name("a/b:c*?"), "a_b_c__");
        assert_eq!(sanitize_file_name("  Urlaub. "), "Urlaub");
        assert_eq!(sanitize_file_name(""), "Bild");
        assert_eq!(sanitize_file_name("con"), "con_");
        assert_eq!(sanitize_file_name("COM1.tar"), "COM1_.tar");
        assert_eq!(sanitize_file_name("nul.txt.gz"), "nul_.txt.gz");
        assert_eq!(sanitize_file_name("Aux"), "Aux_");
        assert_eq!(sanitize_file_name("COMET"), "COMET");
        assert_eq!(sanitize_file_name("Grüße"), "Grüße");
        let date = NaiveDate::from_ymd_opt(2023, 7, 14);
        assert_eq!(
            expand_template("{name}_{datum}_{n}", Path::new("/x/IMG 1.JPG"), date, 7, 12),
            "IMG 1_2023-07-14_007"
        );
        assert_eq!(
            expand_template("{n}", Path::new("a.jpg"), None, 42, 1500),
            "0042"
        );
        assert_eq!(
            expand_template("{date}", Path::new("a.jpg"), None, 1, 1),
            "ohne-Datum"
        );
        let options: ExportOptions = serde_json::from_str(r#"{"jpeg_quality":80}"#).unwrap();
        assert_eq!(options.max_edge, Some(1600));
        assert_eq!(options.jpeg_quality, 80);
    }
}
