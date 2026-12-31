//! Non-destructive edit pipeline.
//!
//! An [`EditStack`] is stored as JSON in the catalog (`media.edit_json`) and
//! applied on the fly to the decoded, EXIF-oriented image. Processing order:
//!
//! 1. rotate (multiples of 90°) and horizontal flip
//! 2. straighten (free rotation + auto-crop to the largest inscribed rectangle)
//! 3. crop (normalised to the image after steps 1 and 2)
//! 4. tone: automatic levels, white/black point, exposure, contrast,
//!    shadows/highlights, warmth, tint, saturation
//! 5. filter (blended in by its strength)
//! 6. noise reduction, clarity (local contrast), sharpen (unsharp mask)
//! 7. vignette
//!
//! All per-channel tone curves are folded into 256-entry lookup tables; the
//! colour operations (saturation, warmth, tint, filter matrices) are folded into
//! a single 3x3 fixed-point matrix. Every pass is parallelised over rows with
//! `std::thread::scope`. Images are processed as 8-bit RGB (or RGBA when the
//! source has an alpha channel, which is carried along unchanged).

use std::path::Path;

use anyhow::{Context, Result};
use image::{DynamicImage, ImageDecoder, ImageReader, RgbImage, RgbaImage};
use serde::{Deserialize, Deserializer, Serialize};

use crate::formats::{self, Format};

/// Crop rectangle, normalised to 0..1 relative to the rotated/straightened image.
#[derive(Serialize, Deserialize, Clone, Copy, PartialEq, Debug)]
#[serde(default)]
pub struct CropRect {
    #[serde(deserialize_with = "lenient_f32")]
    pub x: f32,
    #[serde(deserialize_with = "lenient_f32")]
    pub y: f32,
    #[serde(deserialize_with = "lenient_f32")]
    pub width: f32,
    #[serde(deserialize_with = "lenient_f32")]
    pub height: f32,
}

/// Accepts a number or anything else (e.g. `null`, which serde_json writes for
/// NaN/infinity) as NaN; [`EditStack::sanitized`] then turns it into the
/// neutral value instead of rejecting the whole stack.
fn lenient_f32<'de, D: Deserializer<'de>>(deserializer: D) -> Result<f32, D::Error> {
    #[derive(Deserialize)]
    #[serde(untagged)]
    enum Raw {
        Number(f32),
        Other(serde::de::IgnoredAny),
    }
    Ok(match Raw::deserialize(deserializer)? {
        Raw::Number(value) => value,
        Raw::Other(_) => f32::NAN,
    })
}

impl Default for CropRect {
    fn default() -> Self {
        Self {
            x: 0.0,
            y: 0.0,
            width: 1.0,
            height: 1.0,
        }
    }
}

impl CropRect {
    /// True when the rectangle covers the whole image (cropping is a no-op).
    pub fn is_full(&self) -> bool {
        let (x, y, w, h) = self.sanitized();
        x <= 1e-4 && y <= 1e-4 && w >= 1.0 - 1e-4 && h >= 1.0 - 1e-4
    }

    fn sanitized(&self) -> (f32, f32, f32, f32) {
        let x = finite(self.x).clamp(0.0, 1.0);
        let y = finite(self.y).clamp(0.0, 1.0);
        // An invalid size means "up to the edge", not "zero pixels".
        let size = |v: f32| if v.is_finite() { v } else { 1.0 };
        let w = size(self.width).clamp(0.0, 1.0 - x);
        let h = size(self.height).clamp(0.0, 1.0 - y);
        (x, y, w, h)
    }

    /// Pixel rectangle `(x, y, width, height)` for an image of the given size; at least 1x1.
    pub fn to_pixels(&self, width: u32, height: u32) -> (u32, u32, u32, u32) {
        let (x, y, w, h) = self.sanitized();
        let px = ((x * width as f32).round() as u32).min(width.saturating_sub(1));
        let py = ((y * height as f32).round() as u32).min(height.saturating_sub(1));
        let pw = ((w * width as f32).round() as u32)
            .min(width.saturating_sub(px))
            .max(1);
        let ph = ((h * height as f32).round() as u32)
            .min(height.saturating_sub(py))
            .max(1);
        (px, py, pw, ph)
    }
}

/// One-click looks, applied after the tone adjustments.
#[derive(Serialize, Clone, Copy, PartialEq, Eq, Debug, Default, Hash)]
pub enum Filter {
    #[default]
    None,
    BlackWhite,
    Sepia,
    Warm,
    Cool,
    Vintage,
    Vivid,
    Fade,
    Drama,
}

impl Filter {
    /// In the order the editor shows them.
    pub const ALL: [Filter; 9] = [
        Filter::None,
        Filter::Vivid,
        Filter::Drama,
        Filter::Warm,
        Filter::Cool,
        Filter::Vintage,
        Filter::Fade,
        Filter::BlackWhite,
        Filter::Sepia,
    ];

    /// German label for the UI.
    pub fn label(self) -> &'static str {
        match self {
            Filter::None => "Original",
            Filter::BlackWhite => "Schwarzweiß",
            Filter::Sepia => "Sepia",
            Filter::Warm => "Warm",
            Filter::Cool => "Kühl",
            Filter::Vintage => "Vintage",
            Filter::Vivid => "Lebhaft",
            Filter::Fade => "Verblasst",
            Filter::Drama => "Dramatisch",
        }
    }

    fn from_name(name: &str) -> Filter {
        Filter::ALL
            .into_iter()
            .find(|filter| format!("{filter:?}").eq_ignore_ascii_case(name))
            .unwrap_or_default()
    }
}

// Lenient: unknown names (e.g. from a newer version) fall back to `Filter::None`
// instead of making the whole edit stack unreadable.
impl<'de> Deserialize<'de> for Filter {
    fn deserialize<D: Deserializer<'de>>(deserializer: D) -> Result<Self, D::Error> {
        #[derive(Deserialize)]
        #[serde(untagged)]
        enum Raw {
            Name(String),
            Other(serde::de::IgnoredAny),
        }
        Ok(match Raw::deserialize(deserializer)? {
            Raw::Name(name) => Filter::from_name(&name),
            Raw::Other(_) => Filter::None,
        })
    }
}

/// Tone curves of new edits. Version 1 (up to MediaSorter 1.0.4) cut highlights off hard; photos edited back
/// then keep their look.
pub const VERSION: u8 = 2;

fn first_version() -> u8 {
    1
}

/// Non-destructive edits of one image. Missing fields in stored JSON take
/// their default (neutral) value, so older JSON keeps loading.
#[derive(Serialize, Deserialize, Clone, PartialEq, Debug)]
#[serde(default)]
pub struct EditStack {
    #[serde(default = "first_version")]
    pub version: u8,
    /// Clockwise rotation in degrees, multiples of 90 (on top of the EXIF orientation).
    pub rotate: i32,
    /// Mirror horizontally (after rotating).
    pub flip_h: bool,
    /// Normalised crop after rotation and straightening.
    pub crop: Option<CropRect>,
    /// Free rotation in degrees (-10..10, positive = clockwise), auto-cropped.
    #[serde(deserialize_with = "lenient_f32")]
    pub straighten: f32,
    /// One tap "Automatisch": levels, brightness and a colour cast, all measured on the picture.
    pub auto: bool,
    /// Automatic contrast and colour of version 1.
    pub auto_contrast: bool,
    pub auto_color: bool,
    /// -1..1 (±2 EV).
    #[serde(deserialize_with = "lenient_f32")]
    pub exposure: f32,
    /// -1..1.
    #[serde(deserialize_with = "lenient_f32")]
    pub contrast: f32,
    /// -1..1 (negative recovers bright areas).
    #[serde(deserialize_with = "lenient_f32")]
    pub highlights: f32,
    /// -1..1 (positive lifts dark areas).
    #[serde(deserialize_with = "lenient_f32")]
    pub shadows: f32,
    /// -1..1, white point (positive = brighter whites).
    #[serde(deserialize_with = "lenient_f32")]
    pub white: f32,
    /// -1..1, black point (positive = deeper blacks).
    #[serde(deserialize_with = "lenient_f32")]
    pub black: f32,
    /// -1..1 (-1 = greyscale).
    #[serde(deserialize_with = "lenient_f32")]
    pub saturation: f32,
    /// -1..1 (negative = cooler/bluer).
    #[serde(deserialize_with = "lenient_f32")]
    pub warmth: f32,
    /// -1..1 (negative = greener, positive = more magenta).
    #[serde(deserialize_with = "lenient_f32")]
    pub tint: f32,
    /// -1..1, contrast against the surroundings of a pixel.
    #[serde(deserialize_with = "lenient_f32")]
    pub clarity: f32,
    /// 0..1.
    #[serde(deserialize_with = "lenient_f32")]
    pub sharpen: f32,
    /// 0..1.
    #[serde(deserialize_with = "lenient_f32")]
    pub denoise: f32,
    pub filter: Filter,
    /// Strength of the filter, 0..1.
    #[serde(deserialize_with = "lenient_f32")]
    pub filter_amount: f32,
    /// -1..1 (positive darkens the corners).
    #[serde(deserialize_with = "lenient_f32")]
    pub vignette: f32,
}

impl Default for EditStack {
    fn default() -> Self {
        Self {
            version: VERSION,
            rotate: 0,
            flip_h: false,
            crop: None,
            straighten: 0.0,
            auto: false,
            auto_contrast: false,
            auto_color: false,
            exposure: 0.0,
            contrast: 0.0,
            highlights: 0.0,
            shadows: 0.0,
            white: 0.0,
            black: 0.0,
            saturation: 0.0,
            warmth: 0.0,
            tint: 0.0,
            clarity: 0.0,
            sharpen: 0.0,
            denoise: 0.0,
            filter: Filter::None,
            filter_amount: 1.0,
            vignette: 0.0,
        }
    }
}

const EPS: f32 = 1e-3;

impl EditStack {
    /// True when [`apply`] would return the image unchanged.
    pub fn is_identity(&self) -> bool {
        let s = self.sanitized();
        s.rotate == 0
            && !s.flip_h
            && s.crop.is_none_or(|crop| crop.is_full())
            && s.straighten.abs() < EPS
            && !s.has_tone()
            && !s.has_details()
            && s.vignette.abs() < EPS
    }

    /// Noise reduction, clarity, sharpening: passes that look at the neighbourhood of a pixel.
    fn has_details(&self) -> bool {
        self.sharpen >= EPS || self.denoise >= EPS || self.clarity.abs() >= EPS
    }

    /// Turns the picture as it is seen by 90° steps (clockwise); mirroring, straightening and the crop come along.
    pub fn turn(&mut self, degrees: i32) {
        let quarters = degrees.div_euclid(90).rem_euclid(4);
        // The rotation comes before the mirror, there it runs the other way round.
        let step = if self.flip_h { -90 } else { 90 };
        self.rotate = normalize_rotation(self.rotate + quarters * step);
        for _ in 0..quarters {
            if let Some(crop) = &mut self.crop {
                *crop = CropRect { x: 1.0 - crop.y - crop.height, y: crop.x, width: crop.height, height: crop.width };
            }
        }
    }

    /// Mirrors the picture as it is seen.
    pub fn mirror(&mut self) {
        self.flip_h = !self.flip_h;
        self.straighten = -self.straighten;
        if let Some(crop) = &mut self.crop {
            crop.x = 1.0 - crop.x - crop.width;
        }
    }

    /// The geometry only: what a filter preview keeps.
    pub fn geometry(&self) -> EditStack {
        EditStack {
            rotate: self.rotate,
            flip_h: self.flip_h,
            crop: self.crop,
            straighten: self.straighten,
            ..EditStack::default()
        }
    }

    pub fn has_tone(&self) -> bool {
        self.auto
            || self.auto_contrast
            || self.auto_color
            || (self.filter != Filter::None && self.filter_amount >= EPS)
            || [
                self.exposure,
                self.contrast,
                self.highlights,
                self.shadows,
                self.white,
                self.black,
                self.saturation,
                self.warmth,
                self.tint,
            ]
            .iter()
            .any(|value| value.abs() >= EPS)
    }

    /// Clamps every value into its valid range and replaces NaN/inf by 0.
    /// `rotate` becomes 0, 90, 180 or 270.
    pub fn sanitized(&self) -> EditStack {
        let unit = |value: f32| finite(value).clamp(-1.0, 1.0);
        EditStack {
            version: self.version.clamp(1, VERSION),
            rotate: normalize_rotation(self.rotate),
            flip_h: self.flip_h,
            crop: self.crop.map(|crop| {
                let (x, y, width, height) = crop.sanitized();
                CropRect {
                    x,
                    y,
                    width,
                    height,
                }
            }),
            straighten: finite(self.straighten).clamp(-45.0, 45.0),
            auto: self.auto,
            auto_contrast: self.auto_contrast,
            auto_color: self.auto_color,
            exposure: unit(self.exposure),
            contrast: unit(self.contrast),
            highlights: unit(self.highlights),
            shadows: unit(self.shadows),
            white: unit(self.white),
            black: unit(self.black),
            saturation: unit(self.saturation),
            warmth: unit(self.warmth),
            tint: unit(self.tint),
            clarity: unit(self.clarity),
            sharpen: finite(self.sharpen).clamp(0.0, 1.0),
            denoise: finite(self.denoise).clamp(0.0, 1.0),
            filter: self.filter,
            filter_amount: if self.filter_amount.is_finite() { self.filter_amount.clamp(0.0, 1.0) } else { 1.0 },
            vignette: unit(self.vignette),
        }
    }

    /// Output size of [`apply`] for a source image of `width` x `height`.
    pub fn output_size(&self, width: u32, height: u32) -> (u32, u32) {
        if width == 0 || height == 0 || self.is_identity() {
            return (width, height);
        }
        let s = self.sanitized();
        let (mut w, mut h) = if s.rotate % 180 == 90 {
            (height, width)
        } else {
            (width, height)
        };
        if s.straighten.abs() >= EPS {
            (w, h) = straightened_size(w, h, s.straighten);
        }
        if let Some(crop) = s.crop.filter(|crop| !crop.is_full()) {
            let (_, _, cw, ch) = crop.to_pixels(w, h);
            (w, h) = (cw, ch);
        }
        (w, h)
    }
}

fn finite(value: f32) -> f32 {
    if value.is_finite() {
        value
    } else {
        0.0
    }
}

/// Maps any angle to 0, 90, 180 or 270 (rounding to the nearest quarter turn).
fn normalize_rotation(degrees: i32) -> i32 {
    let quarter = (degrees as f64 / 90.0).round() as i64;
    (quarter.rem_euclid(4) * 90) as i32
}

/// Serialises the [sanitized](EditStack::sanitized) stack (so NaN/infinity
/// never reach the JSON).
pub fn to_json(edits: &EditStack) -> String {
    serde_json::to_string(&edits.sanitized()).unwrap_or_else(|_| "{}".to_owned())
}

/// Parses stored edits and returns them [sanitized](EditStack::sanitized).
/// Empty input yields the identity stack; missing fields, `null` numbers and
/// unknown filter names fall back to neutral values.
pub fn from_json(json: &str) -> Result<EditStack> {
    if json.trim().is_empty() {
        return Ok(EditStack::default());
    }
    let mut edits = serde_json::from_str::<EditStack>(json)
        .map(|edits| edits.sanitized())
        .context("Bearbeitungsdaten sind beschädigt")?;
    // Without tone the curves do not matter: later changes may use the new ones.
    if !edits.has_tone() {
        edits.version = VERSION;
    }
    Ok(edits)
}

/// Decodes an image file and applies its EXIF orientation.
pub fn decode_oriented(path: &Path) -> Result<DynamicImage> {
    decode_oriented_with_icc(path).map(|(image, _)| image)
}

/// Like [`decode_oriented`], additionally returns the embedded ICC profile.
///
/// RAW and HEIC files go through [`formats::decode`], the same picture the viewer shows: the `image` crate cannot
/// read HEIC, and of a RAW file it would return the tiny thumbnail in the first TIFF directory.
pub fn decode_oriented_with_icc(path: &Path) -> Result<(DynamicImage, Option<Vec<u8>>)> {
    if !matches!(formats::format_of(path), Some(Format::Raster) | None) || formats::sniff_heif(path) {
        return Ok((formats::decode(path)?, None));
    }
    let mut decoder = ImageReader::open(path)
        .with_context(|| format!("Bild kann nicht geöffnet werden: {}", path.display()))?
        .with_guessed_format()
        .with_context(|| format!("Bild kann nicht gelesen werden: {}", path.display()))?
        .into_decoder()
        .context("Bildformat wird nicht unterstützt")?;
    crate::formats::check_size(&decoder, path)?;
    let icc = decoder
        .icc_profile()
        .ok()
        .flatten()
        .filter(|icc| !icc.is_empty());
    let orientation = decoder.orientation().ok();
    let mut image =
        DynamicImage::from_decoder(decoder).context("Bild konnte nicht dekodiert werden")?;
    if let Some(orientation) = orientation {
        image.apply_orientation(orientation);
    }
    Ok((image, icc))
}

/// Applies the edit stack. An identity stack returns the input unchanged;
/// otherwise the result is `Rgb8` (or `Rgba8` if the input has alpha).
pub fn apply(image: DynamicImage, edits: &EditStack) -> DynamicImage {
    if edits.is_identity() || image.width() == 0 || image.height() == 0 {
        return image;
    }
    let edits = edits.sanitized();
    let mut buf = Buf::from_image(image);

    // Geometry (resampling), tone and filter are fused into one pass, row by row. Noise reduction, clarity and
    // sharpening look at neighbours and get a pass each. The vignette joins the last pass.
    let geometry = Geometry::plan(buf.width, buf.height, &edits);
    let (width, height) = geometry
        .as_ref()
        .map_or((buf.width, buf.height), |g| (g.width, g.height));
    let tone = edits
        .has_tone()
        .then(|| Tone::new(&edits, &buf, geometry.as_ref()));
    let vignette = (edits.vignette.abs() >= EPS).then(|| Vignette::new(width, height, edits.vignette));
    let first = Post {
        tone: tone.as_ref(),
        vignette: if edits.has_details() { None } else { vignette.as_ref() },
    };

    match &geometry {
        Some(geometry) => buf = geometry.resample(&buf, first),
        None if !first.is_empty() => {
            let (stride, ch) = (buf.stride(), buf.channels);
            par_rows(&mut buf.data, stride, |first_row, block| {
                for (i, row) in block.chunks_exact_mut(stride).enumerate() {
                    first.apply(ch, first_row + i, row);
                }
            });
        }
        None => {}
    }
    if edits.has_details() {
        let last = Post { tone: None, vignette: vignette.as_ref() };
        let none = Post { tone: None, vignette: None };
        let (clarity, sharp) = (edits.clarity.abs() >= EPS, edits.sharpen >= EPS);
        if edits.denoise >= EPS {
            buf = denoise(&buf, edits.denoise, if clarity || sharp { none } else { last });
        }
        if clarity {
            Clarity::new(&buf, edits.clarity).apply(&mut buf, if sharp { none } else { last });
        }
        if sharp {
            buf = sharpen(&buf, edits.sharpen, last);
        }
    }
    buf.into_image()
}

// ---------------------------------------------------------------------------
// Pixel buffer + parallel helper

struct Buf {
    width: usize,
    height: usize,
    /// 3 (RGB) or 4 (RGBA).
    channels: usize,
    data: Vec<u8>,
}

impl Buf {
    fn from_image(image: DynamicImage) -> Self {
        let (width, height) = (image.width() as usize, image.height() as usize);
        if image.color().has_alpha() {
            Self {
                width,
                height,
                channels: 4,
                data: image.into_rgba8().into_raw(),
            }
        } else {
            Self {
                width,
                height,
                channels: 3,
                data: image.into_rgb8().into_raw(),
            }
        }
    }

    fn into_image(self) -> DynamicImage {
        let (w, h) = (self.width as u32, self.height as u32);
        let fallback = || DynamicImage::new_rgb8(w, h);
        if self.channels == 4 {
            RgbaImage::from_raw(w, h, self.data)
                .map(DynamicImage::ImageRgba8)
                .unwrap_or_else(fallback)
        } else {
            RgbImage::from_raw(w, h, self.data)
                .map(DynamicImage::ImageRgb8)
                .unwrap_or_else(fallback)
        }
    }

    fn new(width: usize, height: usize, channels: usize) -> Self {
        Self {
            width,
            height,
            channels,
            data: vec![0; width * height * channels],
        }
    }

    fn stride(&self) -> usize {
        self.width * self.channels
    }
}

fn thread_count() -> usize {
    std::thread::available_parallelism()
        .map(|n| n.get())
        .unwrap_or(4)
        .clamp(1, 32)
}

/// Runs `f(first_row, rows)` on disjoint blocks of whole rows of `data` in parallel.
fn par_rows<F>(data: &mut [u8], stride: usize, f: F)
where
    F: Fn(usize, &mut [u8]) + Sync,
{
    if stride == 0 || data.is_empty() {
        return;
    }
    let rows = data.len() / stride;
    let threads = thread_count().min(rows.div_ceil(16)).max(1);
    if threads == 1 || data.len() < 1 << 16 {
        f(0, data);
        return;
    }
    let rows_per_block = rows.div_ceil(threads);
    std::thread::scope(|scope| {
        for (index, block) in data.chunks_mut(rows_per_block * stride).enumerate() {
            let f = &f;
            scope.spawn(move || f(index * rows_per_block, block));
        }
    });
}

/// Per-row operations applied right after a row has been produced, while it
/// is still in the cache.
#[derive(Clone, Copy)]
struct Post<'a> {
    tone: Option<&'a Tone>,
    vignette: Option<&'a Vignette>,
}

impl Post<'_> {
    fn is_empty(&self) -> bool {
        self.tone.is_none() && self.vignette.is_none()
    }

    fn apply(&self, channels: usize, y: usize, row: &mut [u8]) {
        if channels == 4 {
            self.apply_typed(y, row.as_chunks_mut::<4>().0);
        } else {
            self.apply_typed(y, row.as_chunks_mut::<3>().0);
        }
    }

    fn apply_typed<const C: usize>(&self, y: usize, row: &mut [[u8; C]]) {
        if let Some(tone) = self.tone {
            tone.apply(row);
        }
        if let Some(vignette) = self.vignette {
            vignette.apply(y, row);
        }
    }
}

// ---------------------------------------------------------------------------
// Geometry

/// Quarter-turn rotation, horizontal flip, straightening and cropping folded
/// into one affine map from output pixels to source pixels.
struct Geometry {
    width: usize,
    height: usize,
    /// Source pixel coordinates of output pixel (0, 0) and the steps per
    /// output column (`ax`, `ay`) and per output row (`bx`, `by`).
    ox: f64,
    oy: f64,
    ax: f64,
    ay: f64,
    bx: f64,
    by: f64,
    /// Bilinear sampling (straighten); otherwise exact pixel copies.
    bilinear: bool,
}

impl Geometry {
    /// `None` when the geometry is unchanged.
    fn plan(src_width: usize, src_height: usize, edits: &EditStack) -> Option<Self> {
        let straighten = edits.straighten.abs() >= EPS;
        let crop = edits.crop.filter(|crop| !crop.is_full());
        let (rotate, flip) = (edits.rotate, edits.flip_h);
        if rotate == 0 && !flip && !straighten && crop.is_none() {
            return None;
        }
        let (rw, rh) = if rotate % 180 == 90 {
            (src_height as u32, src_width as u32)
        } else {
            (src_width as u32, src_height as u32)
        };
        let (tw, th) = if straighten {
            straightened_size(rw, rh, edits.straighten)
        } else {
            (rw, rh)
        };
        let (cx, cy, ow, oh) = match crop {
            Some(crop) => crop.to_pixels(tw, th),
            None => (0, 0, tw, th),
        };
        let (sin, cos) = if straighten {
            (edits.straighten as f64).to_radians().sin_cos()
        } else {
            (0.0, 1.0)
        };
        let (sw, sh) = (src_width as f64, src_height as f64);
        let (rw, rh, tw, th) = (rw as f64, rh as f64, tw as f64, th as f64);
        let (cx, cy) = (cx as f64, cy as f64);
        // Continuous output position (pixel centres at +0.5) -> source position.
        let map = |x: f64, y: f64| -> (f64, f64) {
            // Undo the crop offset and the straightening (inverse of a
            // clockwise rotation around the centre; the y axis points down).
            let (dx, dy) = (x + cx - tw / 2.0, y + cy - th / 2.0);
            let mut u = dx * cos + dy * sin + rw / 2.0;
            let v = -dx * sin + dy * cos + rh / 2.0;
            // The flip mirrors the rotated image, so it is undone first.
            if flip {
                u = rw - u;
            }
            match rotate {
                90 => (v, sh - u),
                180 => (sw - u, sh - v),
                270 => (sw - v, u),
                _ => (u, v),
            }
        };
        let (ox, oy) = map(0.5, 0.5);
        let (x1, y1) = map(1.5, 0.5);
        let (x2, y2) = map(0.5, 1.5);
        Some(Self {
            width: ow as usize,
            height: oh as usize,
            // -0.5 turns positions into pixel indices.
            ox: ox - 0.5,
            oy: oy - 0.5,
            ax: x1 - ox,
            ay: y1 - oy,
            bx: x2 - ox,
            by: y2 - oy,
            bilinear: straighten,
        })
    }

    /// Index of the source pixel nearest to output pixel (x, y).
    fn nearest(&self, x: usize, y: usize, src_width: usize, src_height: usize) -> usize {
        let (x, y) = (x as f64, y as f64);
        let sx = (self.ox + self.ax * x + self.bx * y).round();
        let sy = (self.oy + self.ay * x + self.by * y).round();
        let sx = sx.clamp(0.0, (src_width - 1) as f64) as usize;
        let sy = sy.clamp(0.0, (src_height - 1) as f64) as usize;
        sy * src_width + sx
    }

    fn resample(&self, src: &Buf, post: Post<'_>) -> Buf {
        if src.channels == 4 {
            self.resample_typed::<4>(src, post)
        } else {
            self.resample_typed::<3>(src, post)
        }
    }

    fn resample_typed<const C: usize>(&self, src: &Buf, post: Post<'_>) -> Buf {
        let mut out = Buf::new(self.width, self.height, C);
        let (w, h) = (src.width, src.height);
        let (max_x, max_y) = ((w - 1) as i64, (h - 1) as i64);
        // 16.16 fixed point; the rounding error stays far below 1/256 px per tile.
        let to_fixed = |v: f64| (v * 65536.0).round() as i64;
        let (step_x, step_y) = (to_fixed(self.ax), to_fixed(self.ay));
        let pixels: &[[u8; C]] = src.data.as_chunks::<C>().0;
        let stride = out.stride();
        let out_width = self.width;
        // Work in tiles: with quarter-turn rotations an output row walks down
        // a source column, which would miss the cache on every pixel.
        const TILE_ROWS: usize = 16;
        const TILE_COLS: usize = 64;
        par_rows(&mut out.data, stride, |first_row, block| {
            for (strip_index, strip) in block.chunks_mut(TILE_ROWS * stride).enumerate() {
                let strip_row = first_row + strip_index * TILE_ROWS;
                for x_start in (0..out_width).step_by(TILE_COLS) {
                    let x_end = (x_start + TILE_COLS).min(out_width);
                    for (i, row) in strip.chunks_exact_mut(stride).enumerate() {
                        let y = (strip_row + i) as f64;
                        let mut sx = to_fixed(self.ox + self.bx * y + self.ax * x_start as f64);
                        let mut sy = to_fixed(self.oy + self.by * y + self.ay * x_start as f64);
                        let row = &mut row.as_chunks_mut::<C>().0[x_start..x_end];
                        if !self.bilinear {
                            for px in row.iter_mut() {
                                let x = ((sx + 0x8000) >> 16).clamp(0, max_x) as usize;
                                let y = ((sy + 0x8000) >> 16).clamp(0, max_y) as usize;
                                *px = pixels[y * w + x];
                                sx += step_x;
                                sy += step_y;
                            }
                            continue;
                        }
                        for px in row.iter_mut() {
                            let cx = sx.clamp(0, max_x << 16);
                            let cy = sy.clamp(0, max_y << 16);
                            sx += step_x;
                            sy += step_y;
                            let (x0, y0) = ((cx >> 16) as usize, (cy >> 16) as usize);
                            let fx = ((cx >> 8) & 255) as u32;
                            let fy = ((cy >> 8) & 255) as u32;
                            let x1 = (x0 + 1).min(w - 1);
                            let y1 = (y0 + 1).min(h - 1);
                            let (a, b) = (pixels[y0 * w + x0], pixels[y0 * w + x1]);
                            let (c, d) = (pixels[y1 * w + x0], pixels[y1 * w + x1]);
                            for k in 0..C {
                                let top = a[k] as u32 * (256 - fx) + b[k] as u32 * fx;
                                let bottom = c[k] as u32 * (256 - fx) + d[k] as u32 * fx;
                                px[k] = ((top * (256 - fy) + bottom * fy + (1 << 15)) >> 16) as u8;
                            }
                        }
                    }
                }
                if !post.is_empty() {
                    for (i, row) in strip.chunks_exact_mut(stride).enumerate() {
                        post.apply_typed(strip_row + i, row.as_chunks_mut::<C>().0);
                    }
                }
            }
        });
        out
    }
}

/// Size of the largest axis-aligned rectangle inside a `w` x `h` rectangle
/// rotated by `angle` radians.
fn largest_inscribed(w: f64, h: f64, angle: f64) -> (f64, f64) {
    if w <= 0.0 || h <= 0.0 {
        return (0.0, 0.0);
    }
    let width_is_longer = w >= h;
    let (long, short) = if width_is_longer { (w, h) } else { (h, w) };
    let (sin, cos) = (angle.sin().abs(), angle.cos().abs());
    if sin < 1e-12 {
        return (w, h);
    }
    if short <= 2.0 * sin * cos * long || (sin - cos).abs() < 1e-10 {
        // Half-constrained: two corners touch the longer sides.
        let x = 0.5 * short;
        if width_is_longer {
            (x / sin, x / cos)
        } else {
            (x / cos, x / sin)
        }
    } else {
        // Fully constrained: all four corners touch the rotated rectangle.
        let cos_2a = cos * cos - sin * sin;
        ((w * cos - h * sin) / cos_2a, (h * cos - w * sin) / cos_2a)
    }
}

fn straightened_size(width: u32, height: u32, degrees: f32) -> (u32, u32) {
    let (w, h) = largest_inscribed(width as f64, height as f64, (degrees as f64).to_radians());
    (
        (w.floor() as u32).clamp(1, width.max(1)),
        (h.floor() as u32).clamp(1, height.max(1)),
    )
}

// ---------------------------------------------------------------------------
// Tone + filter

const LUMA: [f32; 3] = [0.299, 0.587, 0.114];
type Mat3 = [[f32; 3]; 3];
const IDENTITY: Mat3 = [[1.0, 0.0, 0.0], [0.0, 1.0, 0.0], [0.0, 0.0, 1.0]];

fn mat_mul(a: &Mat3, b: &Mat3) -> Mat3 {
    std::array::from_fn(|i| std::array::from_fn(|j| (0..3).map(|k| a[i][k] * b[k][j]).sum()))
}

/// Saturation matrix: `factor` 0 = greyscale, 1 = unchanged, >1 = more colourful.
fn saturation_matrix(factor: f32) -> Mat3 {
    std::array::from_fn(|i| {
        std::array::from_fn(|j| (1.0 - factor) * LUMA[j] + if i == j { factor } else { 0.0 })
    })
}

fn diagonal(r: f32, g: f32, b: f32) -> Mat3 {
    [[r, 0.0, 0.0], [0.0, g, 0.0], [0.0, 0.0, b]]
}

fn is_identity_matrix(m: &Mat3) -> bool {
    m.iter()
        .flatten()
        .zip(IDENTITY.iter().flatten())
        .all(|(a, b)| (a - b).abs() < 1e-4)
}

fn smoothstep(edge0: f32, edge1: f32, x: f32) -> f32 {
    let t = ((x - edge0) / (edge1 - edge0)).clamp(0.0, 1.0);
    t * t * (3.0 - 2.0 * t)
}

fn srgb_to_linear(v: f32) -> f32 {
    if v <= 0.04045 {
        v / 12.92
    } else {
        ((v + 0.055) / 1.055).powf(2.4)
    }
}

fn linear_to_srgb(v: f32) -> f32 {
    if v <= 0.003_130_8 {
        v * 12.92
    } else {
        1.055 * v.powf(1.0 / 2.4) - 0.055
    }
}

type Curve = fn(usize, f32) -> f32;

/// Matrix and optional per-channel curve of a filter (the curve runs after the matrix).
fn filter_parts(filter: Filter) -> (Mat3, Option<Curve>) {
    const SEPIA: Mat3 = [
        [0.393, 0.769, 0.189],
        [0.349, 0.686, 0.168],
        [0.272, 0.534, 0.131],
    ];
    match filter {
        Filter::None => (IDENTITY, None),
        Filter::BlackWhite => (
            saturation_matrix(0.0),
            Some(|_, v| v + 0.15 * (smoothstep(0.0, 1.0, v) - v)),
        ),
        Filter::Sepia => (SEPIA, None),
        Filter::Warm => (IDENTITY, Some(|c, v| v.powf([0.88, 0.97, 1.15][c]))),
        Filter::Cool => (IDENTITY, Some(|c, v| v.powf([1.12, 1.0, 0.88][c]))),
        Filter::Vintage => {
            let mix: Mat3 = std::array::from_fn(|i| {
                std::array::from_fn(|j| 0.65 * IDENTITY[i][j] + 0.35 * SEPIA[i][j])
            });
            let matrix = mat_mul(&mix, &saturation_matrix(0.8));
            (
                matrix,
                Some(|c, v| [0.08, 0.06, 0.10][c] + [0.88, 0.84, 0.74][c] * v),
            )
        }
        Filter::Vivid => (
            saturation_matrix(1.4),
            Some(|_, v| v + 0.3 * (smoothstep(0.0, 1.0, v) - v)),
        ),
        Filter::Fade => (saturation_matrix(0.75), Some(|_, v| 0.12 + 0.82 * v)),
        Filter::Drama => (
            saturation_matrix(0.85),
            Some(|_, v| {
                let v = (v * 1.04 - 0.04).max(0.0);
                0.97 * (v + 0.7 * (smoothstep(0.0, 1.0, v) - v))
            }),
        ),
    }
}

/// "Automatisch", like the Gallerie app and the website do it: black/white point from the darkest and brightest
/// half percent, middle tones towards 45 % and a gentle correction of a colour cast.
#[derive(Clone, Copy, Debug, PartialEq)]
struct Auto {
    lo: f32,
    hi: f32,
    gamma: f32,
    warmth: f32,
}

impl Auto {
    const OFF: Auto = Auto { lo: 0.0, hi: 1.0, gamma: 1.0, warmth: 0.0 };

    fn measure(samples: &[[u8; 3]]) -> Auto {
        if samples.is_empty() {
            return Auto::OFF;
        }
        let mut hist = [0u64; 256];
        let (mut red, mut blue, mut luma_sum) = (0f64, 0f64, 0f64);
        for px in samples {
            let luma: f32 = (0..3).map(|c| LUMA[c] * px[c] as f32).sum();
            hist[(luma.round() as usize).min(255)] += 1;
            luma_sum += luma as f64;
            red += px[0] as f64;
            blue += px[2] as f64;
        }
        let Some((lo, hi)) = percentile_range(&hist) else { return Auto::OFF };
        let count = samples.len() as f64 * 255.0;
        let (mean, red, blue) = ((luma_sum / count) as f32, (red / count) as f32, (blue / count) as f32);
        // Small corrections would only be noise, large ones look artificial.
        let lo = if lo < 0.02 { 0.0 } else { lo.min(0.1) };
        let hi = if hi > 0.98 { 1.0 } else { hi.max(0.9) };
        let middle = ((mean - lo) / (hi - lo)).clamp(0.02, 0.98);
        let bright = if (middle - 0.45).abs() < 0.06 {
            0.0
        } else {
            (-(0.45f32.ln() / middle.ln()).log2()).clamp(-0.6, 0.6)
        };
        let cast = ((blue - red) / (red + blue).max(0.05) * 2.5).clamp(-0.4, 0.4);
        Auto { lo, hi, gamma: 2f32.powf(-bright), warmth: if cast.abs() < 0.06 { 0.0 } else { cast } }
    }
}

/// Fraction of pixels clipped on each end by the auto stretches.
const CLIP_FRACTION: f64 = 0.005;

/// 0.5 %/99.5 % percentiles of a histogram, or `None` for (nearly) flat images.
fn percentile_range(hist: &[u64; 256]) -> Option<(f32, f32)> {
    let total: u64 = hist.iter().sum();
    if total == 0 {
        return None;
    }
    let clip = (total as f64 * CLIP_FRACTION) as u64;
    fn first_beyond<'a>(
        mut iter: impl Iterator<Item = (usize, &'a u64)>,
        clip: u64,
    ) -> Option<usize> {
        let mut acc = 0;
        iter.find(|(_, count)| {
            acc += **count;
            acc > clip
        })
        .map(|(value, _)| value)
    }
    let lo = first_beyond(hist.iter().enumerate(), clip)?;
    let hi = first_beyond(hist.iter().enumerate().rev(), clip)?;
    // Avoid absurd gains on (nearly) flat images.
    (hi > lo && hi - lo >= 16).then_some((lo as f32 / 255.0, hi as f32 / 255.0))
}

fn stretch(v: f32, range: Option<(f32, f32)>) -> f32 {
    match range {
        Some((lo, hi)) => ((v - lo) / (hi - lo)).clamp(0.0, 1.0),
        None => v,
    }
}

fn to_u8(x: f32) -> u8 {
    (x * 255.0).round().clamp(0.0, 255.0) as u8
}

/// Tone and filter as lookup tables plus an optional fixed-point colour matrix:
/// `lut2[matrix * lut1[pixel]]`. Without matrix, `lut1` already contains `lut2`.
struct Tone {
    lut1: [[u8; 256]; 3],
    /// Shadows/highlights by brightness: factor and summand for all three channels, in 1/1024.
    lift: Option<[[i32; 2]; 256]>,
    matrix: Option<[[i32; 3]; 3]>,
    lut2: [[u8; 256]; 3],
}

impl Tone {
    /// `src` is the unprocessed image; the auto histograms are sampled from
    /// the pixels that end up in the output after `geometry`.
    fn new(edits: &EditStack, src: &Buf, geometry: Option<&Geometry>) -> Self {
        let mut samples: Vec<[u8; 3]> = Vec::new();
        if edits.auto || edits.auto_color || edits.auto_contrast {
            let (w, h) = geometry.map_or((src.width, src.height), |g| (g.width, g.height));
            // A regular grid of about 250k samples.
            let step = ((w * h) as f64 / 250_000.0).sqrt().max(1.0) as usize;
            samples.reserve((w / step + 1) * (h / step + 1));
            for y in (0..h).step_by(step) {
                for x in (0..w).step_by(step) {
                    let index = match geometry {
                        Some(g) => g.nearest(x, y, src.width, src.height),
                        None => y * src.width + x,
                    };
                    let offset = index * src.channels;
                    samples.push([src.data[offset], src.data[offset + 1], src.data[offset + 2]]);
                }
            }
        }

        // Auto colour: per-channel percentile stretch.
        let mut color_ranges = [None; 3];
        if edits.auto_color {
            let mut hists = [[0u64; 256]; 3];
            for px in &samples {
                for (hist, &value) in hists.iter_mut().zip(px) {
                    hist[value as usize] += 1;
                }
            }
            for (range, hist) in color_ranges.iter_mut().zip(&hists) {
                *range = percentile_range(hist);
            }
        }
        let color_lut: [[u8; 256]; 3] = std::array::from_fn(|c| {
            std::array::from_fn(|v| to_u8(stretch(v as f32 / 255.0, color_ranges[c])))
        });

        // Auto contrast: luminance percentile stretch (measured after auto
        // colour), applied equally to all channels so hues are kept.
        let mut luma_range = None;
        if edits.auto_contrast {
            let mut hist = [0u64; 256];
            for px in &samples {
                let luma: f32 = (0..3)
                    .map(|c| LUMA[c] * color_lut[c][px[c] as usize] as f32)
                    .sum();
                hist[(luma.round() as usize).min(255)] += 1;
            }
            luma_range = percentile_range(&hist);
        }

        let auto = if edits.auto { Auto::measure(&samples) } else { Auto::OFF };
        let classic = edits.version < 2;
        let gain = 2f32.powf(edits.exposure * 2.0);
        // White and black point move the ends of the scale by up to a quarter.
        let (white, black) = (edits.white * 0.25, edits.black * 0.25);
        let span = (1.0 - white - black).max(0.05);
        let levels = |x: f32| {
            let mut x = ((x - auto.lo) / (auto.hi - auto.lo)).clamp(0.0, 1.0);
            if auto.gamma != 1.0 {
                x = x.powf(auto.gamma);
            }
            if white != 0.0 || black != 0.0 {
                x = ((x - black) / span).clamp(0.0, 1.0);
            }
            x
        };
        let contrast = if edits.contrast >= 0.0 {
            1.0 + edits.contrast
        } else {
            1.0 + 0.75 * edits.contrast
        };
        // The weights x(1-x)² and x²(1-x) peak at 1/3 (shadows) and 2/3
        // (highlights); 27/4 normalises the peak to 1, 0.14 keeps the curves monotonic.
        let (shadows, highlights) = (edits.shadows * 0.14, edits.highlights * 0.14);
        let tone_curve = |c: usize, v: usize| -> f32 {
            let mut x = levels(stretch(color_lut[c][v] as f32 / 255.0, luma_range));
            if !classic {
                if gain > 1.0 + 1e-4 {
                    // Brighter without cutting off: white stays white, bright parts come closer to it.
                    x = linear_to_srgb(1.0 - (1.0 - srgb_to_linear(x)).max(0.0).powf(gain));
                } else if gain < 1.0 - 1e-4 {
                    x = linear_to_srgb(srgb_to_linear(x) * gain);
                }
                if edits.contrast >= EPS {
                    // S curve that never cuts off: steeper in the middle, softer towards black and white.
                    let s = |x: f32| 1.0 / (1.0 + (-8.0 * edits.contrast * (x - 0.5)).exp());
                    x = (s(x) - s(0.0)) / (s(1.0) - s(0.0));
                } else {
                    x += (0.25 - 0.5 * x) * -0.7 * edits.contrast;
                }
                return x.clamp(0.0, 1.0);
            }
            if (gain - 1.0).abs() > 1e-4 {
                x = linear_to_srgb((srgb_to_linear(x) * gain).min(1.0));
            }
            x = ((x - 0.5) * contrast + 0.5).clamp(0.0, 1.0);
            x += shadows * x * (1.0 - x) * (1.0 - x) * 6.75;
            x += highlights * x * x * (1.0 - x) * 6.75;
            x.clamp(0.0, 1.0)
        };
        let lut1: [[u8; 256]; 3] =
            std::array::from_fn(|c| std::array::from_fn(|v| to_u8(tone_curve(c, v))));

        let lift = (!classic && (edits.shadows.abs() >= EPS || edits.highlights.abs() >= EPS)).then(|| {
            // The same bumps at 1/3 and 2/3, black and white stay where they are. Opening up (lighter shadows,
            // darker highlights) may go further than the opposite before brighter parts would end up darker.
            let weight = |amount: f32, opens: bool| amount * 6.75 * if opens { 0.2 } else { 0.14 };
            let shadows = weight(edits.shadows, edits.shadows > 0.0);
            let highlights = weight(edits.highlights, edits.highlights < 0.0);
            std::array::from_fn(|l| {
                let l = l.max(1) as f32 / 255.0;
                let target = l + shadows * l * (1.0 - l) * (1.0 - l) + highlights * l * l * (1.0 - l);
                let gain = target / l;
                let (gain, add) = if target > l {
                    // Half by multiplying (keeps the colours), half towards white (keeps noise and bright colours calm).
                    let share = (target - l) / (1.0 - l);
                    ((1.0 - share + gain) / 2.0, share / 2.0 * 255.0)
                } else {
                    (gain, 0.0)
                };
                [(gain * 1024.0).round() as i32, (add * 1024.0).round() as i32]
            })
        });

        let warmth = (edits.warmth + auto.warmth).clamp(-1.0, 1.0) * 0.12;
        let (filter_matrix, filter_curve) = filter_parts(edits.filter);
        let amount = edits.filter_amount;
        let filter_matrix: Mat3 = std::array::from_fn(|i| {
            std::array::from_fn(|j| IDENTITY[i][j] + (filter_matrix[i][j] - IDENTITY[i][j]) * amount)
        });
        let color_matrix = mat_mul(
            &diagonal(1.0 + warmth, (1.0 + warmth * 0.15) * (1.0 - edits.tint * 0.1), 1.0 - warmth),
            &saturation_matrix(1.0 + edits.saturation),
        );
        let matrix = mat_mul(&filter_matrix, &color_matrix);
        let lut2: [[u8; 256]; 3] = std::array::from_fn(|c| {
            std::array::from_fn(|v| match filter_curve {
                Some(curve) => {
                    let x = v as f32 / 255.0;
                    to_u8(x + (curve(c, x) - x) * amount)
                }
                None => v as u8,
            })
        });

        if lift.is_none() && is_identity_matrix(&matrix) {
            // Pure per-channel work: fold both tables into one.
            let lut1 =
                std::array::from_fn(|c| std::array::from_fn(|v| lut2[c][lut1[c][v] as usize]));
            return Self { lut1, lift: None, matrix: None, lut2 };
        }
        let matrix = std::array::from_fn(|i| {
            std::array::from_fn(|j| (matrix[i][j] * 4096.0).round() as i32)
        });
        Self { lut1, lift, matrix: Some(matrix), lut2 }
    }

    fn apply<const C: usize>(&self, row: &mut [[u8; C]]) {
        let lut1 = &self.lut1;
        let Some(m) = &self.matrix else {
            for px in row {
                px[0] = lut1[0][px[0] as usize];
                px[1] = lut1[1][px[1] as usize];
                px[2] = lut1[2][px[2] as usize];
            }
            return;
        };
        let lut2 = &self.lut2;
        for px in row {
            let mut r = lut1[0][px[0] as usize] as i32;
            let mut g = lut1[1][px[1] as usize] as i32;
            let mut b = lut1[2][px[2] as usize] as i32;
            if let Some(lift) = &self.lift {
                let [gain, add] = lift[((r * 77 + g * 150 + b * 29) >> 8) as usize];
                let to = |v: i32| (v * gain + add + 512) >> 10;
                (r, g, b) = (to(r), to(g), to(b));
            }
            for c in 0..3 {
                let v = (m[c][0] * r + m[c][1] * g + m[c][2] * b + 2048) >> 12;
                px[c] = lut2[c][v.clamp(0, 255) as usize];
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Noise reduction, clarity, sharpen (unsharp mask) and vignette

/// Smooths noise but not edges: average of the neighbours, each weighted by how similar it is.
fn denoise(src: &Buf, strength: f32, post: Post<'_>) -> Buf {
    if src.channels == 4 {
        denoise_typed::<4>(src, strength, post)
    } else {
        denoise_typed::<3>(src, strength, post)
    }
}

fn denoise_typed<const C: usize>(src: &Buf, strength: f32, post: Post<'_>) -> Buf {
    let (w, h) = (src.width as i32, src.height as i32);
    // Grain gets coarser with the size of the picture.
    let step = ((w.max(h) as f32 / 2500.0).round() as i32).clamp(1, 3);
    const RING: [(i32, i32); 12] = [
        (-1, 0), (1, 0), (0, -1), (0, 1), (-1, -1), (1, -1), (-1, 1), (1, 1), (-2, 0), (2, 0), (0, -2), (0, 2),
    ];
    // Weight by the sum of the channel differences.
    let sigma = 12.0 + 58.0 * strength;
    let weights: Vec<u32> = (0..=765)
        .map(|d| ((-(d * d) as f32 / (2.0 * sigma * sigma)).exp() * 256.0 * strength.sqrt()).round() as u32)
        .collect();
    let pixels: &[[u8; C]] = src.data.as_chunks::<C>().0;
    let mut out = Buf::new(src.width, src.height, C);
    let stride = out.stride();
    par_rows(&mut out.data, stride, |first_row, block| {
        for (i, row) in block.chunks_exact_mut(stride).enumerate() {
            let y = (first_row + i) as i32;
            let lines: [&[[u8; C]]; 5] = std::array::from_fn(|k| {
                let line = (y + (k as i32 - 2) * step).clamp(0, h - 1) as usize * src.width;
                &pixels[line..line + src.width]
            });
            for (x, px) in row.as_chunks_mut::<C>().0.iter_mut().enumerate() {
                let centre = lines[2][x];
                let mut sum = [centre[0] as u32 * 256, centre[1] as u32 * 256, centre[2] as u32 * 256];
                let mut total = 256;
                for (dx, dy) in RING {
                    let near = lines[(dy + 2) as usize][(x as i32 + dx * step).clamp(0, w - 1) as usize];
                    let difference = near[0].abs_diff(centre[0]) as usize
                        + near[1].abs_diff(centre[1]) as usize
                        + near[2].abs_diff(centre[2]) as usize;
                    let weight = weights[difference];
                    for c in 0..3 {
                        sum[c] += near[c] as u32 * weight;
                    }
                    total += weight;
                }
                *px = centre;
                for c in 0..3 {
                    px[c] = ((sum[c] + total / 2) / total) as u8;
                }
            }
            post.apply(C, first_row + i, row);
        }
    });
    out
}

/// Local contrast: every pixel against the average brightness of its surroundings (about 2 % of the picture).
struct Clarity {
    /// Small, blurred brightness map.
    map: Vec<f32>,
    width: usize,
    height: usize,
    cell: usize,
    amount: f32,
}

impl Clarity {
    fn new(src: &Buf, amount: f32) -> Self {
        let cell = (src.width.max(src.height) / 200).max(1);
        let (width, height) = (src.width.div_ceil(cell), src.height.div_ceil(cell));
        let mut map = vec![0f32; width * height];
        let ch = src.channels;
        let threads = thread_count().min(height.div_ceil(8)).max(1);
        let rows = height.div_ceil(threads);
        std::thread::scope(|scope| {
            for (index, block) in map.chunks_mut(rows * width).enumerate() {
                scope.spawn(move || {
                    for (i, line) in block.chunks_mut(width).enumerate() {
                        let top = (index * rows + i) * cell;
                        let bottom = (top + cell).min(src.height);
                        for (cx, value) in line.iter_mut().enumerate() {
                            let (left, right) = (cx * cell, ((cx + 1) * cell).min(src.width));
                            let (mut sum, mut count) = (0u32, 0u32);
                            // Every other row and column is enough for an average.
                            for y in (top..bottom).step_by(2) {
                                let row = &src.data[y * src.stride()..];
                                for px in row[left * ch..right * ch].chunks_exact(ch).step_by(2) {
                                    sum += px[0] as u32 * 77 + px[1] as u32 * 150 + px[2] as u32 * 29;
                                    count += 256;
                                }
                            }
                            *value = sum as f32 / count.max(1) as f32;
                        }
                    }
                });
            }
        });
        for _ in 0..2 {
            blur_lines(&mut map, width, 3);
            map = transpose(&map, width, height);
            blur_lines(&mut map, height, 3);
            map = transpose(&map, height, width);
        }
        Self { map, width, height, cell, amount }
    }

    fn apply(&self, buf: &mut Buf, post: Post<'_>) {
        let (stride, ch, width) = (buf.stride(), buf.channels, buf.width);
        // Neighbouring cells and the share of the right one, per column.
        let at = |pixel: usize, cells: usize| {
            let p = ((pixel as f32 + 0.5) / self.cell as f32 - 0.5).clamp(0.0, (cells - 1) as f32);
            let first = p as usize;
            (first, (first + 1).min(cells - 1), p.fract())
        };
        let columns: Vec<(usize, usize, f32)> = (0..width).map(|x| at(x, self.width)).collect();
        let strength = self.amount * if self.amount > 0.0 { 0.7 } else { 0.5 };
        let saturation = 1.0 + 0.15 * self.amount;
        par_rows(&mut buf.data, stride, |first_row, block| {
            let mut line = vec![0f32; self.width];
            for (i, row) in block.chunks_exact_mut(stride).enumerate() {
                let (top, bottom, share) = at(first_row + i, self.height);
                let (a, b) = (&self.map[top * self.width..], &self.map[bottom * self.width..]);
                for (value, (a, b)) in line.iter_mut().zip(a.iter().zip(b)) {
                    *value = a + (b - a) * share;
                }
                for (px, &(left, right, share)) in row.chunks_exact_mut(ch).zip(&columns) {
                    let around = line[left] + (line[right] - line[left]) * share;
                    let [r, g, b] = [px[0] as f32, px[1] as f32, px[2] as f32];
                    let luma = 0.3 * r + 0.59 * g + 0.11 * b;
                    let difference = (luma - around) * strength;
                    // Soft limit, otherwise bright rims appear along strong edges.
                    let shift = luma + difference / (1.0 + difference.abs() / 48.0);
                    px[0] = (shift + (r - luma) * saturation + 0.5) as u8;
                    px[1] = (shift + (g - luma) * saturation + 0.5) as u8;
                    px[2] = (shift + (b - luma) * saturation + 0.5) as u8;
                }
                post.apply(ch, first_row + i, row);
            }
        });
    }
}

/// Box blur along the lines, edges repeated.
fn blur_lines(map: &mut [f32], width: usize, radius: usize) {
    let mut copy = vec![0f32; width];
    for line in map.chunks_exact_mut(width) {
        copy.copy_from_slice(line);
        let get = |i: isize| copy[i.clamp(0, width as isize - 1) as usize];
        let r = radius as isize;
        let mut sum: f32 = (-r..=r).map(get).sum();
        for (x, value) in line.iter_mut().enumerate() {
            *value = sum / (2 * r + 1) as f32;
            sum += get(x as isize + r + 1) - get(x as isize - r);
        }
    }
}

fn transpose(map: &[f32], width: usize, height: usize) -> Vec<f32> {
    (0..width * height).map(|i| map[(i % height) * width + i / height]).collect()
}

/// Integer Gaussian kernel whose weights sum to exactly 256, so that 8-bit
/// samples can be accumulated in `u16`.
fn gaussian_kernel(sigma: f32) -> Vec<u16> {
    let radius = (sigma * 2.5).ceil().max(1.0) as i32;
    let weights: Vec<f32> = (-radius..=radius)
        .map(|i| (-(i * i) as f32 / (2.0 * sigma * sigma)).exp())
        .collect();
    let sum: f32 = weights.iter().sum();
    let mut kernel: Vec<i32> = weights
        .iter()
        .map(|w| (w / sum * 256.0).round() as i32)
        .collect();
    let error = 256 - kernel.iter().sum::<i32>();
    kernel[radius as usize] += error;
    kernel.into_iter().map(|w| w.clamp(0, 256) as u16).collect()
}

fn sharpen(src: &Buf, strength: f32, post: Post<'_>) -> Buf {
    let (w, h, ch) = (src.width, src.height, src.channels);
    let stride = src.stride();
    // Radius grows with the image so the effect looks similar at every size.
    let sigma = (w.max(h) as f32 / 2500.0).clamp(0.8, 2.5);
    let kernel = gaussian_kernel(sigma);
    let radius = kernel.len() / 2;
    let amount = (strength * 1.6 * 256.0) as i32;
    // Differences up to this size count as noise and are not amplified.
    const THRESHOLD: i32 = 2;

    // Horizontal blur (edge pixels replicated).
    let mut blurred = vec![0u8; src.data.len()];
    par_rows(&mut blurred, stride, |first_row, block| {
        let pad = radius * ch;
        let mut padded = vec![0u8; stride + 2 * pad];
        let mut acc = vec![0u16; stride];
        for (i, out_row) in block.chunks_exact_mut(stride).enumerate() {
            let y = first_row + i;
            let row = &src.data[y * stride..(y + 1) * stride];
            let (left, right) = (&row[..ch], &row[stride - ch..]);
            for r in 0..radius {
                padded[r * ch..(r + 1) * ch].copy_from_slice(left);
                let at = pad + stride + r * ch;
                padded[at..at + ch].copy_from_slice(right);
            }
            padded[pad..pad + stride].copy_from_slice(row);
            // Maximum: 128 + 255 * 256 = 65408, fits into u16.
            acc.fill(128);
            for (k, &weight) in kernel.iter().enumerate() {
                let shifted = &padded[k * ch..k * ch + stride];
                for (a, &v) in acc.iter_mut().zip(shifted) {
                    *a += weight * v as u16;
                }
            }
            for (o, &a) in out_row.iter_mut().zip(&acc) {
                *o = (a >> 8) as u8;
            }
        }
    });

    // Vertical blur combined with the unsharp mask.
    let mut out = Buf::new(w, h, ch);
    par_rows(&mut out.data, stride, |first_row, block| {
        let mut acc = vec![0u16; stride];
        for (i, out_row) in block.chunks_exact_mut(stride).enumerate() {
            let y = first_row + i;
            acc.fill(128);
            for (k, &weight) in kernel.iter().enumerate() {
                let sy = (y + k).saturating_sub(radius).min(h - 1);
                let row = &blurred[sy * stride..(sy + 1) * stride];
                for (a, &v) in acc.iter_mut().zip(row) {
                    *a += weight * v as u16;
                }
            }
            let original = &src.data[y * stride..(y + 1) * stride];
            for ((o, &a), &v) in out_row.iter_mut().zip(&acc).zip(original) {
                let v = v as i32;
                let diff = v - (a >> 8) as i32;
                *o = if diff.abs() > THRESHOLD {
                    (v + ((diff * amount) >> 8)).clamp(0, 255) as u8
                } else {
                    v as u8
                };
            }
            if ch == 4 {
                for (o, v) in out_row
                    .as_chunks_mut::<4>()
                    .0
                    .iter_mut()
                    .zip(original.as_chunks::<4>().0)
                {
                    o[3] = v[3];
                }
            }
            post.apply(ch, y, out_row);
        }
    });
    out
}

/// Darkening (or lightening) towards the corners, as a factor table over the squared
/// normalised distance from the centre (corners = 1).
struct Vignette {
    lighten: bool,
    lut: Vec<u32>,
    dx2: Vec<f32>,
    dy2: Vec<f32>,
}

impl Vignette {
    const STEPS: usize = 1024;

    fn new(width: usize, height: usize, strength: f32) -> Self {
        // Factor in 1/256 units.
        let lut = (0..=Self::STEPS)
            .map(|i| {
                let d = (i as f32 / Self::STEPS as f32).sqrt();
                let f = 1.0 - strength.abs() * if strength > 0.0 { 0.85 } else { 0.6 } * smoothstep(0.3, 1.05, d);
                (f.clamp(0.0, 1.0) * 256.0).round() as u32
            })
            .collect();
        let axis = |len: usize| -> Vec<f32> {
            let center = len as f32 / 2.0;
            (0..len)
                .map(|i| {
                    let d = (i as f32 + 0.5 - center) / center;
                    d * d * 0.5 * Self::STEPS as f32
                })
                .collect()
        };
        Self {
            lighten: strength < 0.0,
            lut,
            dx2: axis(width),
            dy2: axis(height),
        }
    }

    fn apply<const C: usize>(&self, y: usize, row: &mut [[u8; C]]) {
        let dy = self.dy2.get(y).copied().unwrap_or(0.0);
        for (px, &dx) in row.iter_mut().zip(&self.dx2) {
            let f = self.lut[((dx + dy) as usize).min(Self::STEPS)];
            if f < 256 {
                for v in &mut px[..3] {
                    *v = if self.lighten {
                        255 - (((255 - *v as u32) * f + 128) >> 8) as u8
                    } else {
                        ((*v as u32 * f + 128) >> 8) as u8
                    };
                }
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use image::{Rgb, Rgba};

    fn rgb(img: &DynamicImage, x: u32, y: u32) -> [u8; 3] {
        img.as_rgb8().expect("rgb8").get_pixel(x, y).0
    }

    /// 4x2 image with a unique colour per pixel.
    fn numbered() -> DynamicImage {
        DynamicImage::ImageRgb8(RgbImage::from_fn(4, 2, |x, y| {
            Rgb([(x * 10 + y) as u8, 100, 200])
        }))
    }

    fn gradient(w: u32, h: u32) -> DynamicImage {
        DynamicImage::ImageRgb8(RgbImage::from_fn(w, h, |x, y| {
            let v = (x * 255 / (w - 1)) as u8;
            Rgb([v, ((y * 255) / (h - 1)) as u8, 255 - v])
        }))
    }

    fn flat(w: u32, h: u32, color: [u8; 3]) -> DynamicImage {
        DynamicImage::ImageRgb8(RgbImage::from_pixel(w, h, Rgb(color)))
    }

    fn grey(v: u8) -> DynamicImage {
        flat(4, 4, [v, v, v])
    }

    fn with(f: impl FnOnce(&mut EditStack)) -> EditStack {
        let mut edits = EditStack::default();
        f(&mut edits);
        edits
    }

    fn run(image: &DynamicImage, f: impl FnOnce(&mut EditStack)) -> [u8; 3] {
        rgb(&apply(image.clone(), &with(f)), 0, 0)
    }

    #[test]
    fn identity_is_noop() {
        let source = gradient(64, 48);
        assert!(EditStack::default().is_identity());
        assert!(with(|e| e.rotate = 360).is_identity());
        assert!(with(|e| e.crop = Some(CropRect::default())).is_identity());
        assert!(with(|e| e.exposure = f32::NAN).is_identity());
        assert!(!with(|e| e.vignette = 0.2).is_identity());
        assert_eq!(apply(source.clone(), &EditStack::default()), source);
        // 16-bit sources stay untouched too.
        let deep =
            DynamicImage::ImageRgb16(image::ImageBuffer::from_pixel(3, 3, Rgb([1000u16, 2, 3])));
        assert_eq!(apply(deep.clone(), &EditStack::default()), deep);
        assert_eq!(EditStack::default().output_size(30, 20), (30, 20));
    }

    #[test]
    fn rotate_and_flip_map_pixels() {
        let src = numbered();
        let r90 = apply(src.clone(), &with(|e| e.rotate = 90));
        assert_eq!((r90.width(), r90.height()), (2, 4));
        // Clockwise: the bottom-left source pixel becomes top-left.
        assert_eq!(rgb(&r90, 0, 0), rgb(&src, 0, 1));
        assert_eq!(rgb(&r90, 1, 0), rgb(&src, 0, 0));
        assert_eq!(rgb(&r90, 0, 3), rgb(&src, 3, 1));

        let r180 = apply(src.clone(), &with(|e| e.rotate = 180));
        assert_eq!(rgb(&r180, 0, 0), rgb(&src, 3, 1));

        let r270 = apply(src.clone(), &with(|e| e.rotate = -90));
        assert_eq!((r270.width(), r270.height()), (2, 4));
        assert_eq!(rgb(&r270, 0, 0), rgb(&src, 3, 0));
        assert_eq!(with(|e| e.rotate = -90).output_size(4, 2), (2, 4));

        let flipped = apply(src.clone(), &with(|e| e.flip_h = true));
        assert_eq!(rgb(&flipped, 0, 0), rgb(&src, 3, 0));
        assert_eq!(rgb(&flipped, 3, 1), rgb(&src, 0, 1));

        // The flip mirrors the rotated image.
        let both = apply(
            src,
            &with(|e| {
                e.rotate = 90;
                e.flip_h = true;
            }),
        );
        assert_eq!(rgb(&both, 1, 0), rgb(&r90, 0, 0));
        assert_eq!(rgb(&both, 0, 3), rgb(&r90, 1, 3));
    }

    #[test]
    fn geometry_matches_reference_transforms() {
        let src = DynamicImage::ImageRgb8(RgbImage::from_fn(37, 23, |x, y| {
            Rgb([(x * 7) as u8, (y * 11) as u8, (x * y) as u8])
        }));
        let cases: [(EditStack, DynamicImage); 6] = [
            (with(|e| e.rotate = 90), src.rotate90()),
            (with(|e| e.rotate = 180), src.rotate180()),
            (with(|e| e.rotate = 270), src.rotate270()),
            (with(|e| e.flip_h = true), src.fliph()),
            (
                with(|e| {
                    e.rotate = 90;
                    e.flip_h = true;
                }),
                src.rotate90().fliph(),
            ),
            (
                with(|e| {
                    e.rotate = 270;
                    e.crop = Some(CropRect {
                        x: 0.25,
                        y: 0.5,
                        width: 0.5,
                        height: 0.25,
                    });
                }),
                // 23x37 after rotating: x 6..17 (round(5.75)=6, w round(11.5)=12), y 19..28 (9 rows)
                src.rotate270().crop_imm(6, 19, 12, 9),
            ),
        ];
        for (edits, expected) in cases {
            let out = apply(src.clone(), &edits);
            assert_eq!(out, expected, "{edits:?}");
            assert_eq!(
                edits.output_size(37, 23),
                (expected.width(), expected.height())
            );
        }
    }

    #[test]
    fn turning_and_mirroring_what_is_seen() {
        let src = DynamicImage::ImageRgb8(RgbImage::from_fn(40, 24, |x, y| {
            Rgb([(x * 6) as u8, (y * 10) as u8, (x * y) as u8])
        }));
        for rotate in [0, 90, 180, 270] {
            for flip_h in [false, true] {
                let stack = with(|e| {
                    e.rotate = rotate;
                    e.flip_h = flip_h;
                    e.crop = Some(CropRect { x: 0.25, y: 0.5, width: 0.5, height: 0.25 });
                });
                let seen = apply(src.clone(), &stack);
                let check = |f: fn(&mut EditStack), expected: DynamicImage| {
                    let mut changed = stack.clone();
                    f(&mut changed);
                    assert_eq!(apply(src.clone(), &changed), expected, "{stack:?} -> {changed:?}");
                };
                check(|e| e.turn(90), seen.rotate90());
                check(|e| e.turn(-90), seen.rotate270());
                check(|e| e.turn(180), seen.rotate180());
                check(|e| e.turn(0), seen.clone());
                check(EditStack::mirror, seen.fliph());
            }
        }
        // A straightened picture leans to the other side in the mirror.
        let mut stack = with(|e| e.straighten = 6.0);
        stack.mirror();
        assert_eq!((stack.flip_h, stack.straighten), (true, -6.0));
    }

    #[test]
    fn degenerate_sizes_never_panic() {
        let everything = EditStack {
            straighten: 45.0,
            crop: Some(CropRect {
                x: 0.9,
                y: 0.9,
                width: 0.5,
                height: 0.5,
            }),
            ..full_stack()
        };
        for (w, h) in [(1, 1), (1, 7), (7, 1), (2, 3), (3, 300), (300, 2)] {
            let src = DynamicImage::ImageRgba8(RgbaImage::from_pixel(w, h, Rgba([9, 99, 199, 128])));
            for edits in [full_stack(), everything.clone(), with(|e| e.straighten = -0.01)] {
                let out = apply(src.clone(), &edits);
                assert!(out.width() >= 1 && out.height() >= 1);
                assert_eq!((out.width(), out.height()), edits.output_size(w, h));
            }
        }
        // A grey (L8) source becomes RGB.
        let luma = DynamicImage::ImageLuma8(image::GrayImage::from_pixel(5, 5, image::Luma([77])));
        assert_eq!(apply(luma, &with(|e| e.rotate = 90)).color(), image::ColorType::Rgb8);
    }

    #[test]
    fn crop_selects_region() {
        let src = gradient(100, 50);
        let edits = with(|e| {
            e.crop = Some(CropRect {
                x: 0.5,
                y: 0.2,
                width: 0.25,
                height: 0.5,
            })
        });
        let out = apply(src.clone(), &edits);
        assert_eq!((out.width(), out.height()), (25, 25));
        assert_eq!(edits.output_size(100, 50), (25, 25));
        assert_eq!(rgb(&out, 0, 0), rgb(&src, 50, 10));
        assert_eq!(rgb(&out, 24, 24), rgb(&src, 74, 34));
        // Out-of-range values are clamped, never panic.
        let wild = with(|e| {
            e.crop = Some(CropRect {
                x: 1.5,
                y: -3.0,
                width: 9.0,
                height: f32::NAN,
            })
        });
        let out = apply(src, &wild);
        assert!(out.width() >= 1 && out.height() >= 1);
        assert_eq!(
            CropRect {
                x: 0.5,
                ..CropRect::default()
            }
            .to_pixels(0, 0),
            (0, 0, 1, 1)
        );
    }

    #[test]
    fn straighten_rotates_and_autocrops() {
        // Left half black, right half white: a vertical edge in the middle.
        let src = DynamicImage::ImageRgb8(RgbImage::from_fn(200, 100, |x, _| {
            if x < 100 {
                Rgb([0, 0, 0])
            } else {
                Rgb([255, 255, 255])
            }
        }));
        let edits = with(|e| e.straighten = 10.0);
        let out = apply(src, &edits);
        assert!(out.width() < 200 && out.height() < 100);
        assert_eq!((out.width(), out.height()), edits.output_size(200, 100));
        let (w, h) = largest_inscribed(200.0, 100.0, 10f64.to_radians());
        assert_eq!(
            (out.width(), out.height()),
            (w.floor() as u32, h.floor() as u32)
        );
        // The inscribed rect really fits: its rotated corners lie inside the source.
        let (sin, cos) = 10f64.to_radians().sin_cos();
        let corner_x = (w / 2.0) * cos + (h / 2.0) * sin;
        let corner_y = (w / 2.0) * sin + (h / 2.0) * cos;
        assert!(corner_x <= 100.0 + 1e-6 && corner_y <= 50.0 + 1e-6);
        // Rotated clockwise: the top of the edge lies right of its bottom.
        let edge = |y: u32| {
            (0..out.width())
                .find(|&x| rgb(&out, x, y)[0] > 127)
                .unwrap_or(0)
        };
        let (top, bottom) = (edge(0), edge(out.height() - 1));
        assert!(top > bottom + 10, "top {top} bottom {bottom}");
        // No fill colour in the corners.
        assert_eq!(rgb(&out, 0, 0), [0, 0, 0]);
        assert_eq!(
            rgb(&out, out.width() - 1, out.height() - 1),
            [255, 255, 255]
        );
    }

    #[test]
    fn auto_contrast_stretches_range() {
        let src = DynamicImage::ImageRgb8(RgbImage::from_fn(100, 10, |x, _| {
            let v = 100 + (x * 50 / 99) as u8;
            Rgb([v, v, v])
        }));
        let out = apply(src, &with(|e| e.auto_contrast = true));
        let (lo, hi) = (rgb(&out, 0, 0), rgb(&out, 99, 0));
        assert!(lo[0] < 10 && hi[0] > 245, "{lo:?} {hi:?}");
        assert_eq!(lo[0], lo[1]);
        // Flat images are left alone.
        assert_eq!(run(&grey(90), |e| e.auto_contrast = true), [90, 90, 90]);
    }

    #[test]
    fn auto_color_removes_cast() {
        // Blue-tinted gradient: blue never drops below 80.
        let src = DynamicImage::ImageRgb8(RgbImage::from_fn(100, 10, |x, _| {
            let v = (x * 170 / 99) as u8;
            Rgb([v, v, v + 80])
        }));
        let mid = rgb(&apply(src, &with(|e| e.auto_color = true)), 50, 0);
        assert!(mid[2].abs_diff(mid[0]) <= 3, "{mid:?}");
    }

    #[test]
    fn exposure_contrast_shadows_highlights() {
        assert!(run(&grey(100), |e| e.exposure = 0.5)[0] > 130);
        assert!(run(&grey(100), |e| e.exposure = -0.5)[0] < 80);

        assert!(run(&grey(200), |e| e.contrast = 0.5)[0] > 210);
        assert!(run(&grey(60), |e| e.contrast = 0.5)[0] < 50);
        assert!(run(&grey(200), |e| e.contrast = 1.0)[0] > 230);
        assert!(run(&grey(60), |e| e.contrast = 1.0)[0] < 30);
        assert!(run(&grey(200), |e| e.contrast = -1.0)[0] < 180);

        assert!(run(&grey(50), |e| e.shadows = 1.0)[0] > 70);
        assert!(run(&grey(250), |e| e.shadows = 1.0)[0] <= 251);
        assert!(run(&grey(190), |e| e.highlights = -1.0)[0] < 170);
        assert!(run(&grey(10), |e| e.highlights = -1.0)[0] >= 9);
        assert!(run(&grey(190), |e| e.highlights = 1.0)[0] > 210);
        // White stays white, and a dark red does not turn grey when it gets lighter.
        assert_eq!(run(&grey(255), |e| e.highlights = -1.0)[0], 255);
        let red = run(&flat(1, 1, [60, 20, 20]), |e| e.shadows = 1.0);
        assert!(red[0] > 85 && red[0] as f32 / red[1] as f32 > 2.0, "{red:?}");
    }

    const OLD_LIGHT: (&str, [[u8; 3]; 3]) = (
        r#"{"exposure":0.4,"contrast":0.3,"highlights":-0.6,"shadows":0.5,"auto_contrast":true}"#,
        [[0, 0, 255], [100, 121, 255], [255, 255, 0]],
    );
    const OLD_COLOUR: (&str, [[u8; 3]; 3]) = (
        r#"{"saturation":0.35,"warmth":-0.4,"auto_color":true,"filter":"Vintage","sharpen":0.4,"vignette":0.5}"#,
        [[23, 17, 151], [122, 109, 130], [217, 204, 54]],
    );

    /// Photos edited with MediaSorter 1.0.4 look the same as before: values measured with that version.
    #[test]
    fn old_edits_keep_their_look() {
        let src = DynamicImage::ImageRgb8(RgbImage::from_fn(6, 1, |x, _| {
            Rgb([(x * 50) as u8, (40 + x * 35) as u8, (250 - x * 45) as u8])
        }));
        let old = |json: &str| {
            let edits = from_json(json).unwrap();
            assert_eq!(edits.version, 1, "{json}");
            let out = apply(src.clone(), &edits);
            [0, 2, 5].map(|x| rgb(&out, x, 0))
        };
        assert_eq!(old(OLD_LIGHT.0), OLD_LIGHT.1);
        assert_eq!(old(OLD_COLOUR.0), OLD_COLOUR.1);
        // Only turned or cropped: nothing of the old curves is needed any more.
        assert_eq!(from_json(r#"{"rotate":90,"sharpen":0.5}"#).unwrap().version, VERSION);
        assert_eq!(from_json(&to_json(&with(|e| e.exposure = 0.5))).unwrap().version, VERSION);
    }

    #[test]
    fn brighter_does_not_cut_off() {
        // Bright parts stay apart instead of becoming one white patch.
        let bright = |v: u8| run(&grey(v), |e| e.exposure = 0.6)[0];
        assert!(bright(200) < bright(225) && bright(225) < bright(245), "{} {} {}", bright(200), bright(225), bright(245));
        assert_eq!(bright(255), 255);
        assert_eq!(bright(0), 0);
        // Every control keeps the order of the brightness values.
        for f in [
            |e: &mut EditStack| e.contrast = 1.0,
            |e: &mut EditStack| e.contrast = -1.0,
            |e: &mut EditStack| e.highlights = -1.0,
            |e: &mut EditStack| e.shadows = 1.0,
            |e: &mut EditStack| {
                e.shadows = -1.0;
                e.highlights = 1.0;
            },
            |e: &mut EditStack| {
                e.shadows = 1.0;
                e.highlights = -1.0;
            },
            |e: &mut EditStack| e.filter = Filter::Drama,
        ] {
            let values: Vec<u8> = (0..=255).step_by(5).map(|v| run(&grey(v as u8), f)[0]).collect();
            assert!(values.windows(2).all(|pair| pair[0] <= pair[1].saturating_add(1)), "{values:?}");
        }
    }

    #[test]
    fn white_and_black_point() {
        assert!(run(&grey(200), |e| e.white = 1.0)[0] >= 254);
        assert_eq!(run(&grey(0), |e| e.white = 1.0)[0], 0);
        assert!(run(&grey(255), |e| e.white = -1.0)[0] < 215);
        assert_eq!(run(&grey(50), |e| e.black = 1.0)[0], 0);
        assert_eq!(run(&grey(255), |e| e.black = 1.0)[0], 255);
        assert!(run(&grey(0), |e| e.black = -1.0)[0] > 40);
    }

    #[test]
    fn tint_and_filter_strength() {
        let magenta = run(&grey(128), |e| e.tint = 1.0);
        assert!(magenta[1] < 120 && magenta[0].abs_diff(magenta[2]) <= 1, "{magenta:?}");
        let green = run(&grey(128), |e| e.tint = -1.0);
        assert!(green[1] > 135, "{green:?}");

        let src = flat(4, 4, [200, 100, 50]);
        let strength = |amount: f32| {
            run(&src, |e| {
                e.filter = Filter::BlackWhite;
                e.filter_amount = amount;
            })
        };
        assert_eq!(strength(0.0), [200, 100, 50]);
        let (half, full) = (strength(0.5), strength(1.0));
        assert!(full[0] == full[1] && full[1] == full[2]);
        assert!(half[0] < 200 && half[0] > full[0] && half[2] > 50 && half[2] < full[2], "{half:?} {full:?}");
        assert!(with(|e| {
            e.filter = Filter::Sepia;
            e.filter_amount = 0.0;
        })
        .is_identity());
    }

    #[test]
    fn automatic_lifts_dull_pictures_only() {
        // Dark and flat with a slight blue cast.
        let dull = DynamicImage::ImageRgb8(RgbImage::from_fn(100, 10, |x, _| {
            let v = 20 + x as u8;
            Rgb([v, v, v + 14])
        }));
        let out = apply(dull.clone(), &with(|e| e.auto = true));
        let average = |image: &DynamicImage| {
            let rgb = image.to_rgb8();
            let sum = rgb.pixels().fold([0u32; 3], |sum, px| std::array::from_fn(|c| sum[c] + px[c] as u32));
            sum.map(|v| v / rgb.pixels().len() as u32)
        };
        let (before, after) = (average(&dull), average(&out));
        assert!(after[1] > before[1] + 20, "{before:?} {after:?}");
        assert!(after[2] * before[0] < before[2] * after[0], "{before:?} {after:?}");
        // A picture that already uses the whole range hardly changes.
        let good = gradient(256, 16);
        let out = apply(good.clone(), &with(|e| e.auto = true));
        let (before, after) = (average(&good), average(&out));
        assert!(before.iter().zip(&after).all(|(a, b)| a.abs_diff(*b) <= 12), "{before:?} {after:?}");
        assert_eq!(run(&grey(90), |e| e.auto = true), [90, 90, 90]);
    }

    #[test]
    fn clarity_works_on_local_contrast() {
        // Bright and dark patches: clarity pushes them apart, a flat area stays as it is.
        let src = DynamicImage::ImageRgb8(RgbImage::from_fn(300, 200, |x, y| {
            let v = if x < 150 { 128 } else if (x / 5 + y / 5) % 2 == 0 { 110 } else { 150 };
            Rgb([v, v, v])
        }));
        let more = apply(src.clone(), &with(|e| e.clarity = 1.0));
        assert!(rgb(&more, 40, 100)[0].abs_diff(128) <= 1);
        let (dark, light) = (rgb(&more, 202, 102), rgb(&more, 207, 102));
        let (dark, light) = (dark[0].min(light[0]), dark[0].max(light[0]));
        assert!(light - dark > 50, "{dark} {light}");
        let less = apply(src, &with(|e| e.clarity = -1.0));
        let (dark, light) = (rgb(&less, 202, 102), rgb(&less, 207, 102));
        assert!(dark[0].abs_diff(light[0]) < 30, "{dark:?} {light:?}");
        // One pixel is enough.
        assert_eq!(run(&grey(90), |e| e.clarity = 1.0), [90, 90, 90]);
    }

    #[test]
    fn denoise_keeps_edges() {
        let noise = |x: u32, y: u32| ((x * 7919 + y * 104_729 + x * y * 31) % 17) as i32 - 8;
        let src = DynamicImage::ImageRgb8(RgbImage::from_fn(80, 40, |x, y| {
            let v = (if x < 40 { 60 } else { 200 } + noise(x, y)) as u8;
            Rgb([v, v, v])
        }));
        let out = apply(src.clone(), &with(|e| e.denoise = 1.0));
        let spread = |image: &DynamicImage, from: u32, to: u32| {
            let values: Vec<i32> =
                (from..to).flat_map(|x| (5..35).map(move |y| (x, y))).map(|(x, y)| rgb(image, x, y)[0] as i32).collect();
            let mean = values.iter().sum::<i32>() / values.len() as i32;
            values.iter().map(|v| (v - mean).abs()).sum::<i32>() as f32 / values.len() as f32
        };
        assert!(spread(&out, 5, 35) < spread(&src, 5, 35) * 0.5, "{} {}", spread(&out, 5, 35), spread(&src, 5, 35));
        assert!(rgb(&out, 39, 20)[0] < 75 && rgb(&out, 40, 20)[0] > 185);
    }

    #[test]
    fn saturation_and_warmth() {
        let color = flat(4, 4, [200, 100, 50]);
        let g = run(&color, |e| e.saturation = -1.0);
        assert!(
            g[0].abs_diff(g[1]) <= 1 && g[1].abs_diff(g[2]) <= 1,
            "{g:?}"
        );
        let vivid = run(&color, |e| e.saturation = 0.5);
        assert!(vivid[0] > 220 && vivid[2] < 30, "{vivid:?}");
        // Neutral grey stays neutral when saturating.
        assert_eq!(run(&grey(128), |e| e.saturation = 1.0), [128, 128, 128]);

        let warm = run(&grey(128), |e| e.warmth = 1.0);
        assert!(warm[0] > 135 && warm[2] < 120, "{warm:?}");
        let cool = run(&grey(128), |e| e.warmth = -1.0);
        assert!(cool[0] < 120 && cool[2] > 135, "{cool:?}");
    }

    #[test]
    fn filters_change_colors() {
        let src = flat(4, 4, [200, 100, 50]);
        let bw = run(&src, |e| e.filter = Filter::BlackWhite);
        assert!(bw[0] == bw[1] && bw[1] == bw[2]);
        let sepia = run(&src, |e| e.filter = Filter::Sepia);
        assert!(sepia[0] > sepia[1] && sepia[1] > sepia[2]);
        let warm = run(&grey(128), |e| e.filter = Filter::Warm);
        assert!(warm[0] > warm[2]);
        let cool = run(&grey(128), |e| e.filter = Filter::Cool);
        assert!(cool[2] > cool[0]);
        assert!(run(&grey(0), |e| e.filter = Filter::Fade)[0] > 20);
        assert!(run(&grey(0), |e| e.filter = Filter::Vintage)[0] > 10);
        let vivid = run(&src, |e| e.filter = Filter::Vivid);
        assert!(vivid[0] > 200 && vivid[2] < 50);
        for filter in Filter::ALL.into_iter().skip(1) {
            assert_ne!(
                run(&src, |e| e.filter = filter),
                [200, 100, 50],
                "{filter:?}"
            );
            assert!(!filter.label().is_empty());
        }
    }

    #[test]
    fn sharpen_increases_edge_contrast() {
        let src = DynamicImage::ImageRgb8(RgbImage::from_fn(40, 10, |x, _| {
            if x < 20 {
                Rgb([100, 100, 100])
            } else {
                Rgb([150, 150, 150])
            }
        }));
        let out = apply(src, &with(|e| e.sharpen = 1.0));
        assert!(rgb(&out, 19, 5)[0] < 90);
        assert!(rgb(&out, 20, 5)[0] > 160);
        // Flat regions stay untouched.
        assert_eq!(rgb(&out, 2, 0), [100, 100, 100]);
        assert_eq!(rgb(&out, 37, 9), [150, 150, 150]);
    }

    #[test]
    fn vignette_darkens_corners_only() {
        let out = apply(flat(101, 81, [200, 200, 200]), &with(|e| e.vignette = 1.0));
        assert_eq!(rgb(&out, 50, 40), [200, 200, 200]);
        assert!(rgb(&out, 0, 0)[0] < 60);
        assert!(rgb(&out, 100, 80)[0] < 60);
        assert!(rgb(&out, 50, 0)[0] > rgb(&out, 0, 0)[0]);
        let out = apply(flat(101, 81, [100, 100, 100]), &with(|e| e.vignette = -1.0));
        assert_eq!(rgb(&out, 50, 40), [100, 100, 100]);
        assert!(rgb(&out, 0, 0)[0] > 180);
    }

    #[test]
    fn alpha_is_preserved() {
        let src = DynamicImage::ImageRgba8(RgbaImage::from_fn(10, 6, |x, _| {
            Rgba([100, 50, 25, (x * 20) as u8])
        }));
        let out = apply(
            src,
            &with(|e| {
                e.rotate = 180;
                e.exposure = 0.3;
                e.sharpen = 0.5;
                e.vignette = 0.1;
            }),
        );
        let out = out.as_rgba8().expect("rgba");
        assert_eq!(out.get_pixel(9, 0).0[3], 0);
        assert_eq!(out.get_pixel(0, 0).0[3], 180);
        assert!(out.get_pixel(5, 3).0[0] > 100);
    }

    #[test]
    fn json_roundtrip_and_compat() {
        let edits = EditStack {
            rotate: 270,
            flip_h: true,
            crop: Some(CropRect {
                x: 0.1,
                y: 0.2,
                width: 0.5,
                height: 0.6,
            }),
            straighten: -3.5,
            auto: true,
            auto_contrast: true,
            auto_color: true,
            exposure: 0.25,
            contrast: -0.5,
            highlights: 0.1,
            shadows: 0.2,
            white: 0.15,
            black: -0.25,
            saturation: 0.3,
            warmth: -0.4,
            tint: 0.35,
            clarity: -0.45,
            sharpen: 0.6,
            denoise: 0.65,
            filter: Filter::Vintage,
            filter_amount: 0.55,
            vignette: -0.7,
            ..EditStack::default()
        };
        let json = to_json(&edits);
        assert_eq!(from_json(&json).unwrap(), edits);

        // Old/partial JSON, unknown fields and unknown filters still load.
        let old = from_json(r#"{"rotate":90,"filter":"Lomo","future_field":1}"#).unwrap();
        assert_eq!(old, with(|e| e.rotate = 90));
        assert_eq!(
            from_json(r#"{"filter":{"x":1},"crop":{"x":0.5}}"#)
                .unwrap()
                .crop
                .unwrap()
                .width,
            0.5,
            "default width reaches the right edge"
        );
        assert_eq!(from_json("{}").unwrap(), EditStack::default());
        assert_eq!(from_json("  ").unwrap(), EditStack::default());
        assert_eq!(
            from_json(r#"{"filter":"sepia"}"#).unwrap().filter,
            Filter::Sepia
        );
        assert!(from_json("{nope").is_err());

        // Non-finite values (serialised by serde_json as `null`) must not make
        // the stored stack unreadable.
        let broken = EditStack {
            exposure: f32::NAN,
            vignette: f32::INFINITY,
            crop: Some(CropRect {
                x: f32::NAN,
                ..CropRect::default()
            }),
            ..with(|e| e.contrast = 0.5)
        };
        let back = from_json(&to_json(&broken)).expect("readable");
        assert_eq!(back.contrast, 0.5);
        assert_eq!(back.exposure, 0.0);
        assert!(from_json(r#"{"exposure":null,"contrast":0.25}"#).is_ok());
    }

    #[test]
    fn decode_oriented_reads_files() {
        let dir = std::env::temp_dir().join(format!("media-sorter-edits-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let path = dir.join("plain.png");
        RgbImage::from_pixel(30, 20, Rgb([1, 2, 3]))
            .save(&path)
            .unwrap();
        let image = decode_oriented(&path).unwrap();
        assert_eq!((image.width(), image.height()), (30, 20));
        assert!(decode_oriented(&dir.join("missing.jpg")).is_err());
        std::fs::remove_dir_all(dir).unwrap();
    }

    fn full_stack() -> EditStack {
        EditStack {
            rotate: 90,
            flip_h: true,
            crop: Some(CropRect {
                x: 0.05,
                y: 0.05,
                width: 0.9,
                height: 0.9,
            }),
            straighten: 4.0,
            auto: true,
            auto_contrast: true,
            auto_color: true,
            exposure: 0.2,
            contrast: 0.3,
            highlights: -0.4,
            shadows: 0.4,
            white: 0.1,
            black: 0.1,
            saturation: 0.3,
            warmth: 0.2,
            tint: -0.2,
            clarity: 0.4,
            sharpen: 0.5,
            denoise: 0.5,
            filter: Filter::Vivid,
            filter_amount: 0.8,
            vignette: 0.5,
            ..EditStack::default()
        }
    }

    #[test]
    fn full_stack_runs() {
        let out = apply(gradient(300, 200), &full_stack());
        assert_eq!(
            (out.width(), out.height()),
            full_stack().output_size(300, 200)
        );
    }

    /// `cargo test --release --lib edits -- --ignored --nocapture`
    #[test]
    #[ignore]
    fn bench_full_stack() {
        for (w, h, limit_ms) in [(2400u32, 1600u32, 150u128), (6000, 4000, 1500)] {
            let image = DynamicImage::ImageRgb8(RgbImage::from_fn(w, h, |x, y| {
                Rgb([(x % 256) as u8, (y % 256) as u8, ((x ^ y) % 256) as u8])
            }));
            let _ = apply(image.clone(), &full_stack());
            let mut best = u128::MAX;
            for _ in 0..3 {
                let input = image.clone();
                let start = std::time::Instant::now();
                let out = apply(input, &full_stack());
                best = best.min(start.elapsed().as_millis());
                assert!(out.width() > 0);
            }
            println!("full stack {w}x{h}: {best} ms (limit {limit_ms} ms)");
            assert!(best < limit_ms, "{w}x{h} took {best} ms");
        }
    }
}
