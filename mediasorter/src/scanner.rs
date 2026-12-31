use std::{
    path::{Path, PathBuf},
    time::UNIX_EPOCH,
};

use anyhow::{Context, Result};
use chrono::{DateTime, NaiveDateTime, Utc};
use exif::{In, Tag, Value};
use serde::Serialize;
use tokio::{fs, task::JoinSet};

use crate::formats::{self, Format};

#[derive(Clone, Copy, Debug, Serialize, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
pub enum MediaKind {
    Image,
    Video,
}

#[derive(Clone, Debug, Serialize)]
pub struct MediaRecord {
    pub path: PathBuf,
    pub kind: MediaKind,
    pub size_bytes: u64,
    pub modified_at: Option<DateTime<Utc>>,
    pub captured_at: Option<String>,
    pub capture_offset: Option<String>,
    pub location: Option<GpsLocation>,
    pub camera_make: Option<String>,
    pub camera_model: Option<String>,
    pub camera_settings: Vec<MetadataItem>,
    pub width: Option<u32>,
    pub height: Option<u32>,
    pub duration_secs: Option<f64>,
}

#[derive(Clone, Debug, Serialize)]
pub struct GpsLocation {
    pub latitude: f64,
    pub longitude: f64,
}

#[derive(Clone, Debug, Serialize)]
pub struct MetadataItem {
    pub label: String,
    pub value: String,
}

pub async fn scan_roots(roots: Vec<PathBuf>, parallelism: usize) -> Result<Vec<MediaRecord>> {
    scan_roots_with_progress(roots, parallelism, |_| {}).await
}

/// Scans all `roots` recursively. `progress` is called with the number of
/// media files processed so far every time a file has been analysed.
pub async fn scan_roots_with_progress(
    roots: Vec<PathBuf>,
    parallelism: usize,
    mut progress: impl FnMut(usize),
) -> Result<Vec<MediaRecord>> {
    let mut directories = roots;
    let mut jobs = JoinSet::new();
    let mut records = Vec::new();

    while let Some(directory) = directories.pop() {
        let mut entries = match fs::read_dir(&directory).await {
            Ok(entries) => entries,
            Err(error) => {
                eprintln!("Skipping {}: {error}", directory.display());
                continue;
            }
        };

        loop {
            let entry = match entries.next_entry().await {
                Ok(Some(entry)) => entry,
                Ok(None) => break,
                Err(error) => {
                    eprintln!("Error reading {}: {error}", directory.display());
                    break;
                }
            };

            let path = entry.path();
            let file_type = match entry.file_type().await {
                Ok(file_type) => file_type,
                Err(error) => {
                    eprintln!("Skipping {}: {error}", path.display());
                    continue;
                }
            };

            if file_type.is_dir() {
                directories.push(path);
            } else if file_type.is_file() && media_kind(&path).is_some() {
                while jobs.len() >= parallelism {
                    collect_completed(&mut jobs, &mut records).await;
                    progress(records.len());
                }
                jobs.spawn_blocking(move || extract_media(path));
            }
        }
    }

    while !jobs.is_empty() {
        collect_completed(&mut jobs, &mut records).await;
        progress(records.len());
    }

    Ok(records)
}

async fn collect_completed(jobs: &mut JoinSet<Result<MediaRecord>>, records: &mut Vec<MediaRecord>) {
    if let Some(result) = jobs.join_next().await {
        match result {
            Ok(Ok(record)) => records.push(record),
            Ok(Err(error)) => eprintln!("Metadata extraction failed: {error:#}"),
            Err(error) => eprintln!("Metadata worker failed: {error}"),
        }
    }
}

/// Reads file system metadata, EXIF data and dimensions of a single media file.
pub fn extract_media(path: PathBuf) -> Result<MediaRecord> {
    let metadata = std::fs::metadata(&path)
        .with_context(|| format!("could not read file metadata for {}", path.display()))?;
    let kind = media_kind(&path).context("unsupported media type")?;
    let (exif, width, height, duration_secs) = match kind {
        MediaKind::Image => {
            let image = formats::image_metadata(&path);
            (exif_metadata(image.exif.as_ref()), image.width, image.height, None)
        }
        // Ohne ffprobe bleiben die Videofelder leer.
        MediaKind::Video => match formats::probe_video(&path) {
            Ok(video) => (video_metadata(&video), video.width, video.height, video.duration_secs),
            Err(_) => (exif_metadata(None), None, None, None),
        },
    };
    let modified_at = metadata
        .modified()
        .ok()
        .and_then(|time| time.duration_since(UNIX_EPOCH).ok())
        .and_then(|duration| DateTime::from_timestamp(duration.as_secs() as i64, 0));

    Ok(MediaRecord {
        path,
        kind,
        size_bytes: metadata.len(),
        modified_at,
        captured_at: exif.captured_at,
        capture_offset: exif.capture_offset,
        location: exif.location,
        camera_make: exif.camera_make,
        camera_model: exif.camera_model,
        camera_settings: exif.camera_settings,
        width,
        height,
        duration_secs,
    })
}

struct ExifMetadata {
    captured_at: Option<String>,
    capture_offset: Option<String>,
    location: Option<GpsLocation>,
    camera_make: Option<String>,
    camera_model: Option<String>,
    camera_settings: Vec<MetadataItem>,
}

/// Aufnahmezeit, Ort und Kamera eines Videos (aus ffprobe-Tags).
fn video_metadata(video: &formats::VideoInfo) -> ExifMetadata {
    ExifMetadata {
        captured_at: video.creation_time.map(|time| time.format("%Y-%m-%dT%H:%M:%S").to_string()),
        capture_offset: video.creation_time.map(|time| time.format("%:z").to_string()),
        location: video.location.map(|(latitude, longitude)| GpsLocation { latitude, longitude }),
        camera_make: video.make.clone(),
        camera_model: video.model.clone(),
        camera_settings: Vec::new(),
    }
}

fn exif_metadata(exif: Option<&exif::Exif>) -> ExifMetadata {
    let Some(exif) = exif else {
        return ExifMetadata {
            captured_at: None,
            capture_offset: None,
            location: None,
            camera_make: None,
            camera_model: None,
            camera_settings: Vec::new(),
        };
    };

    let captured_at = ascii_value(exif, Tag::DateTimeOriginal).and_then(|raw| {
        NaiveDateTime::parse_from_str(&raw, "%Y:%m:%d %H:%M:%S")
            .ok()
            .map(|datetime| datetime.format("%Y-%m-%dT%H:%M:%S").to_string())
    });
    let captured_at = captured_at.map(|mut datetime| {
        if let Some(subseconds) = ascii_value(exif, Tag::SubSecTimeOriginal) {
            let subseconds = subseconds.trim();
            if !subseconds.is_empty() {
                datetime.push('.');
                datetime.push_str(subseconds);
            }
        }
        datetime
    });
    let capture_offset = ascii_value(exif, Tag::OffsetTimeOriginal);
    let camera_make = exif.get_field(Tag::Make, In::PRIMARY).map(|field| {
        field
            .display_value()
            .to_string()
            .trim_matches('"')
            .to_owned()
    });
    let camera_model = exif.get_field(Tag::Model, In::PRIMARY).map(|field| {
        field
            .display_value()
            .to_string()
            .trim_matches('"')
            .to_owned()
    });
    let location = gps_location(exif);
    let camera_settings = camera_settings(exif);
    ExifMetadata {
        captured_at,
        capture_offset,
        location,
        camera_make,
        camera_model,
        camera_settings,
    }
}

fn ascii_value(exif: &exif::Exif, tag: Tag) -> Option<String> {
    let field = exif.get_field(tag, In::PRIMARY)?;
    let Value::Ascii(values) = &field.value else {
        return None;
    };
    values.first().map(|value| {
        String::from_utf8_lossy(value)
            .trim_end_matches('\0')
            .trim()
            .to_owned()
    })
}

fn gps_location(exif: &exif::Exif) -> Option<GpsLocation> {
    let latitude = gps_coordinate(exif, Tag::GPSLatitude, Tag::GPSLatitudeRef)?;
    let longitude = gps_coordinate(exif, Tag::GPSLongitude, Tag::GPSLongitudeRef)?;
    Some(GpsLocation {
        latitude,
        longitude,
    })
}

fn gps_coordinate(exif: &exif::Exif, value_tag: Tag, reference_tag: Tag) -> Option<f64> {
    let field = exif.get_field(value_tag, In::PRIMARY)?;
    let Value::Rational(parts) = &field.value else {
        return None;
    };
    if parts.len() < 3 {
        return None;
    }
    let degrees = rational_value(parts[0])?;
    let minutes = rational_value(parts[1])?;
    let seconds = rational_value(parts[2])?;
    let direction = ascii_value(exif, reference_tag)?;
    let mut coordinate = degrees + minutes / 60.0 + seconds / 3600.0;
    if direction.eq_ignore_ascii_case("S") || direction.eq_ignore_ascii_case("W") {
        coordinate = -coordinate;
    }
    Some(coordinate)
}

fn rational_value(value: exif::Rational) -> Option<f64> {
    (value.denom != 0).then_some(value.num as f64 / value.denom as f64)
}

fn camera_settings(exif: &exif::Exif) -> Vec<MetadataItem> {
    [
        (Tag::ExposureTime, "Belichtungszeit"),
        (Tag::FNumber, "Blende"),
        (Tag::PhotographicSensitivity, "ISO"),
        (Tag::FocalLength, "Brennweite"),
        (Tag::FocalLengthIn35mmFilm, "Kleinbild-Brennweite"),
        (Tag::ExposureBiasValue, "Belichtungskorrektur"),
        (Tag::ExposureProgram, "Belichtungsprogramm"),
        (Tag::MeteringMode, "Messmodus"),
        (Tag::Flash, "Blitz"),
        (Tag::WhiteBalance, "Weißabgleich"),
        (Tag::LensModel, "Objektiv"),
    ]
    .into_iter()
    .filter_map(|(tag, label)| {
        exif.get_field(tag, In::PRIMARY).map(|field| MetadataItem {
            label: label.to_owned(),
            value: field.display_value().with_unit(exif).to_string(),
        })
    })
    .collect()
}

/// Medienart anhand der Endung (Groß-/Kleinschreibung egal): Raster, RAW, HEIF/AVIF, Video.
pub fn media_kind(path: &Path) -> Option<MediaKind> {
    match formats::format_of(path)? {
        Format::Video => Some(MediaKind::Video),
        Format::Raster | Format::Raw | Format::Heif => Some(MediaKind::Image),
    }
}

pub fn is_video(path: &Path) -> bool {
    matches!(media_kind(path), Some(MediaKind::Video))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn media_kind_covers_raw_heif_and_video_case_insensitively() {
        for name in ["a.CR3", "b.nef", "c.Dng", "d.raf", "e.IIQ", "f.3fr", "g.HEIC", "h.avif", "i.jpg"] {
            assert_eq!(media_kind(Path::new(name)), Some(MediaKind::Image), "{name}");
        }
        for name in ["a.MP4", "b.mts", "c.webm"] {
            assert_eq!(media_kind(Path::new(name)), Some(MediaKind::Video), "{name}");
        }
        assert_eq!(media_kind(Path::new("x.txt")), None);
        assert!(is_video(Path::new("clip.MOV")));
    }

    #[test]
    fn extract_media_fills_video_fields_when_ffprobe_exists() {
        let Some(ffmpeg) = formats::ffmpeg_path() else { return };
        let dir = std::env::temp_dir().join(format!("mediasorter-scanner-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let path = dir.join("clip.mp4");
        let ok = std::process::Command::new(ffmpeg)
            .args(["-hide_banner", "-loglevel", "error", "-y", "-f", "lavfi", "-i"])
            .args(["testsrc2=size=160x90:rate=10:duration=2", "-pix_fmt", "yuv420p"])
            .args(["-metadata", "creation_time=2022-03-04T05:06:07Z"])
            .arg(&path)
            .status()
            .is_ok_and(|status| status.success());
        if !ok || formats::ffprobe_path().is_none() {
            return;
        }
        let record = extract_media(path).unwrap();
        assert_eq!(record.kind, MediaKind::Video);
        assert_eq!((record.width, record.height), (Some(160), Some(90)));
        assert!((record.duration_secs.unwrap() - 2.0).abs() < 0.2);
        assert!(record.captured_at.is_some() && record.capture_offset.is_some());
        std::fs::remove_dir_all(dir).unwrap();
    }
}
