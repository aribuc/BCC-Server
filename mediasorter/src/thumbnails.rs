//! Decoding, resizing and disk caching of image previews.
//!
//! Everything in here is synchronous and meant to run on worker threads.
//! The result is a plain pixel buffer so it can cross thread boundaries;
//! the UI turns it into a `slint::Image` on the event loop.

use std::{
    collections::hash_map::DefaultHasher,
    fs,
    hash::{Hash, Hasher},
    io::Cursor,
    path::{Path, PathBuf},
    time::UNIX_EPOCH,
};

use anyhow::{Context, Result};
use image::{codecs::jpeg::JpegEncoder, DynamicImage, ImageReader, RgbImage, RgbaImage};

use crate::formats;

const CACHE_VERSION: &str = "thumbnail-v2";
const JPEG_QUALITY: u8 = 86;

/// Decoded pixels, either RGB (opaque images) or RGBA (images with alpha).
pub struct Pixels {
    pub width: u32,
    pub height: u32,
    pub has_alpha: bool,
    pub data: Vec<u8>,
}

impl Pixels {
    fn from_image(image: DynamicImage) -> Self {
        let (width, height) = (image.width(), image.height());
        if image.color().has_alpha() {
            Self { width, height, has_alpha: true, data: image.into_rgba8().into_raw() }
        } else {
            Self { width, height, has_alpha: false, data: image.into_rgb8().into_raw() }
        }
    }
}

/// Platform cache directory for thumbnails
/// (`~/.cache/de.ari.mediasorter/thumbnails` on Linux,
/// `%LOCALAPPDATA%\de.ari.mediasorter\thumbnails` on Windows).
pub fn default_cache_dir() -> Option<PathBuf> {
    #[cfg(target_os = "windows")]
    let base = std::env::var_os("LOCALAPPDATA").map(PathBuf::from);
    #[cfg(target_os = "macos")]
    let base = std::env::var_os("HOME").map(|home| PathBuf::from(home).join("Library/Caches"));
    #[cfg(not(any(target_os = "windows", target_os = "macos")))]
    let base = std::env::var_os("XDG_CACHE_HOME")
        .map(PathBuf::from)
        .filter(|path| path.is_absolute())
        .or_else(|| std::env::var_os("HOME").map(|home| PathBuf::from(home).join(".cache")));

    base.map(|base| base.join("de.ari.mediasorter").join("thumbnails"))
}

/// Returns a small preview for the grid, served from the disk cache when possible.
pub fn cached_thumbnail(path: &Path, cache_dir: Option<&Path>, max_edge: u32) -> Result<Pixels> {
    let key = cache_key(path, max_edge)?;
    let cache_files = cache_dir.map(|dir| {
        (dir.join(format!("{key:016x}.jpg")), dir.join(format!("{key:016x}.png")))
    });

    if let Some((jpg, png)) = &cache_files {
        for file in [jpg, png] {
            if let Ok(image) = ImageReader::open(file).and_then(|reader| {
                reader.decode().map_err(std::io::Error::other)
            }) {
                return Ok(Pixels::from_image(image));
            }
        }
    }

    let thumbnail = shrink(formats::decode_for_edge(path, max_edge)?, max_edge);

    if let (Some(dir), Some((jpg, png))) = (cache_dir, &cache_files) {
        if fs::create_dir_all(dir).is_ok() {
            let _ = write_cache_file(&thumbnail, jpg, png);
        }
    }

    Ok(Pixels::from_image(thumbnail))
}

/// Returns a large version of the image for the viewer. Not cached on disk.
pub fn preview(path: &Path, max_edge: u32) -> Result<Pixels> {
    Ok(Pixels::from_image(shrink(formats::decode_for_edge(path, max_edge)?, max_edge)))
}

/// Makes the long edge at most `max_edge` pixels long. Every pixel counts by the area it covers of the new one:
/// as sharp as the filters of the `image` crate for making pictures smaller, but many times faster.
pub fn shrink(image: DynamicImage, max_edge: u32) -> DynamicImage {
    let from = (image.width() as usize, image.height() as usize);
    let Some((width, height)) = formats::fit_within(image.width(), image.height(), max_edge) else { return image };
    let to = (width as usize, height as usize);
    if image.color().has_alpha() {
        let pixels = area::<4>(&image.into_rgba8(), from, to);
        DynamicImage::ImageRgba8(RgbaImage::from_raw(width, height, pixels).expect("size fits"))
    } else {
        let pixels = area::<3>(&image.into_rgb8(), from, to);
        DynamicImage::ImageRgb8(RgbImage::from_raw(width, height, pixels).expect("size fits"))
    }
}

/// For every new pixel the first source pixel and the weights of the following ones; together exactly `ONE`.
struct Spans {
    first: Vec<usize>,
    weights: Vec<u32>,
    count: usize,
}

const ONE: u32 = 1 << 12;

impl Spans {
    fn new(from: usize, to: usize) -> Self {
        let step = from as f64 / to as f64;
        let count = (from.div_ceil(to) + 1).min(from);
        let mut spans = Self { first: Vec::with_capacity(to), weights: Vec::with_capacity(to * count), count };
        for i in 0..to {
            let (start, end) = (i as f64 * step, (i + 1) as f64 * step);
            let first = (start as usize).min(from - count);
            let mut left = ONE;
            for j in first..first + count {
                let covered = (end.min((j + 1) as f64) - start.max(j as f64)).max(0.0);
                let weight = ((covered / step * ONE as f64).round() as u32).min(left);
                left -= weight;
                spans.weights.push(weight);
            }
            // What rounding left over goes to the middle one.
            let middle = spans.weights.len() - count + count / 2;
            spans.weights[middle] += left;
            spans.first.push(first);
        }
        spans
    }

    fn get(&self, index: usize) -> (usize, &[u32]) {
        (self.first[index], &self.weights[index * self.count..][..self.count])
    }
}

fn area<const C: usize>(src: &[u8], (w, h): (usize, usize), (tw, th): (usize, usize)) -> Vec<u8> {
    let (columns, rows) = (&Spans::new(w, tw), &Spans::new(h, th));
    let stride = tw * C;
    let mut out = vec![0u8; stride * th];
    let fill = |from: usize, block: &mut [u8]| {
        let mut sums = vec![0u32; w * C];
        for (i, line) in block.chunks_exact_mut(stride).enumerate() {
            let (first, weights) = rows.get(from + i);
            sums.fill(0);
            for (row, &weight) in src[first * w * C..].chunks_exact(w * C).zip(weights) {
                for (sum, &value) in sums.iter_mut().zip(row) {
                    *sum += value as u32 * weight;
                }
            }
            let sums = sums.as_chunks::<C>().0;
            for (x, px) in line.as_chunks_mut::<C>().0.iter_mut().enumerate() {
                let (first, weights) = columns.get(x);
                // 255 * ONE * ONE plus the rounding just fits into 32 bits.
                let mut total = [ONE * ONE / 2; C];
                for (sum, &weight) in sums[first..].iter().zip(weights) {
                    for c in 0..C {
                        total[c] += sum[c] * weight;
                    }
                }
                *px = total.map(|v| (v / (ONE * ONE)) as u8);
            }
        }
    };
    // Grid pictures are made by many workers at once; a large view should be there quickly.
    let threads = if tw.max(th) <= 640 { 1 } else { std::thread::available_parallelism().map_or(4, |n| n.get()).min(16) };
    if threads == 1 {
        fill(0, &mut out);
    } else {
        let per_thread = th.div_ceil(threads);
        std::thread::scope(|scope| {
            for (index, block) in out.chunks_mut(per_thread * stride).enumerate() {
                let fill = &fill;
                scope.spawn(move || fill(index * per_thread, block));
            }
        });
    }
    out
}

fn cache_key(path: &Path, max_edge: u32) -> Result<u64> {
    let metadata = fs::metadata(path).context("Bilddaten nicht lesbar")?;
    let mut hasher = DefaultHasher::new();
    CACHE_VERSION.hash(&mut hasher);
    path.hash(&mut hasher);
    metadata.len().hash(&mut hasher);
    metadata
        .modified()
        .ok()
        .and_then(|time| time.duration_since(UNIX_EPOCH).ok())
        .map(|duration| duration.as_nanos())
        .unwrap_or_default()
        .hash(&mut hasher);
    max_edge.hash(&mut hasher);
    Ok(hasher.finish())
}

fn write_cache_file(image: &DynamicImage, jpg: &Path, png: &Path) -> Result<()> {
    let mut output = Cursor::new(Vec::new());
    let target = if image.color().has_alpha() {
        image.write_to(&mut output, image::ImageFormat::Png)?;
        png
    } else {
        let rgb = image.to_rgb8();
        JpegEncoder::new_with_quality(&mut output, JPEG_QUALITY).encode_image(&rgb)?;
        jpg
    };
    // Erst in eine eigene Temp-Datei, dann umbenennen: Ein anderer Thread liest sonst eine halb geschriebene Datei.
    static NEXT: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(0);
    let n = NEXT.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
    let tmp = target.with_extension(format!("tmp{}-{n}", std::process::id()));
    fs::write(&tmp, output.into_inner())?;
    if let Err(error) = fs::rename(&tmp, target) {
        let _ = fs::remove_file(&tmp);
        // Ein anderer Thread war schneller: seine Datei ist genauso gut.
        if !target.is_file() {
            return Err(error.into());
        }
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::{cached_thumbnail, preview, shrink};
    use std::{
        fs,
        time::{SystemTime, UNIX_EPOCH},
    };

    fn test_dir(name: &str) -> std::path::PathBuf {
        let unique = SystemTime::now().duration_since(UNIX_EPOCH).unwrap().as_nanos();
        std::env::temp_dir().join(format!("media-sorter-{name}-{}-{unique}", std::process::id()))
    }

    #[test]
    fn thumbnail_is_resized_and_cached() {
        let dir = test_dir("thumbnail");
        let source = dir.join("source.png");
        let cache_dir = dir.join("cache");
        fs::create_dir_all(&dir).unwrap();
        image::RgbImage::from_pixel(160, 90, image::Rgb([90, 150, 210])).save(&source).unwrap();

        let first = cached_thumbnail(&source, Some(&cache_dir), 64).unwrap();
        let second = cached_thumbnail(&source, Some(&cache_dir), 64).unwrap();

        assert_eq!((first.width, first.height), (64, 36));
        assert_eq!((second.width, second.height), (64, 36));
        assert!(!first.has_alpha);
        assert_eq!(first.data.len(), 64 * 36 * 3);
        assert_eq!(fs::read_dir(&cache_dir).unwrap().count(), 1);
        fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn shrinking_averages_the_covered_pixels() {
        use image::{imageops::FilterType, DynamicImage, Rgb, RgbImage, Rgba, RgbaImage};
        // White stays white, whatever the ratio is.
        for (w, h, edge) in [(1000, 700, 999), (1000, 700, 480), (37, 900, 641), (5000, 3, 700), (3, 2, 1)] {
            let small = shrink(DynamicImage::ImageRgb8(RgbImage::from_pixel(w, h, Rgb([255; 3]))), edge).into_rgb8();
            assert_eq!(small.width().max(small.height()), edge);
            assert!(small.pixels().all(|px| px.0 == [255; 3]), "{w}x{h} {edge}");
        }
        // Halving is the average of four pixels.
        let checks = RgbImage::from_fn(8, 8, |x, y| if (x + y) % 2 == 0 { Rgb([200, 0, 10]) } else { Rgb([100, 0, 30]) });
        assert!(shrink(checks.into(), 4).into_rgb8().pixels().all(|px| px.0 == [150, 0, 20]));
        // Nearly the same as the slow filter, in one and in several threads.
        let photo = DynamicImage::ImageRgb8(RgbImage::from_fn(1200, 800, |x, y| {
            Rgb([(x / 5) as u8, (y / 4) as u8, (128.0 + 100.0 * ((x * y) as f32 / 9000.0).sin()) as u8])
        }));
        for edge in [300, 700] {
            let (ours, theirs) = (shrink(photo.clone(), edge).into_rgb8(), photo.resize(edge, edge, FilterType::Triangle).into_rgb8());
            assert_eq!(ours.dimensions(), theirs.dimensions());
            let off: u64 = ours.iter().zip(theirs.iter()).map(|(a, b)| a.abs_diff(*b) as u64).sum();
            assert!(off < ours.len() as u64 * 2, "{edge}: {off}");
        }
        let clear = shrink(DynamicImage::ImageRgba8(RgbaImage::from_pixel(90, 60, Rgba([9, 8, 7, 0]))), 30);
        assert_eq!(clear.into_rgba8().get_pixel(29, 19).0, [9, 8, 7, 0]);
    }

    #[test]
    fn transparent_images_keep_alpha() {
        let dir = test_dir("alpha");
        let source = dir.join("source.png");
        fs::create_dir_all(&dir).unwrap();
        image::RgbaImage::from_pixel(40, 40, image::Rgba([1, 2, 3, 0])).save(&source).unwrap();

        let pixels = cached_thumbnail(&source, Some(&dir.join("cache")), 20).unwrap();
        assert!(pixels.has_alpha);
        assert_eq!(pixels.data.len(), 20 * 20 * 4);
        fs::remove_dir_all(dir).unwrap();
    }

    /// `MS_BENCH=<folder> cargo test --release --lib bench_preview -- --ignored --nocapture`
    #[test]
    #[ignore]
    fn bench_preview() {
        use image::imageops::FilterType;
        let Some(dir) = std::env::var_os("MS_BENCH") else { return };
        let files: Vec<_> = fs::read_dir(dir).unwrap().filter_map(|entry| Some(entry.ok()?.path())).take(12).collect();
        for edge in [480, 2400] {
            let start = std::time::Instant::now();
            for file in &files {
                preview(file, edge).unwrap();
            }
            let now = start.elapsed() / files.len() as u32;
            let start = std::time::Instant::now();
            for file in &files {
                let image = crate::formats::decode(file).unwrap();
                let _ = if edge < 640 { image.thumbnail(edge, edge) } else { image.resize(edge, edge, FilterType::Triangle) };
            }
            println!("{edge} px: {:?} statt {:?}", now, start.elapsed() / files.len() as u32);
        }
    }

    #[test]
    fn preview_keeps_small_images_untouched() {
        let dir = test_dir("preview");
        let source = dir.join("source.png");
        fs::create_dir_all(&dir).unwrap();
        image::RgbImage::from_pixel(30, 20, image::Rgb([0, 0, 0])).save(&source).unwrap();

        let pixels = preview(&source, 2000).unwrap();
        assert_eq!((pixels.width, pixels.height), (30, 20));
        fs::remove_dir_all(dir).unwrap();
    }
}
