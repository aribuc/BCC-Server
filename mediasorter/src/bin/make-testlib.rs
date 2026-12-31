//! Erzeugt eine realistische Testbibliothek (Entwicklungswerkzeug).
//! `cargo run --bin make-testlib -- <zielordner> [anzahl]`
//! Fotos mit EXIF (Datum, Kamera, GPS, Orientierung) in Jahres-/Ereignisordnern,
//! exakte und ähnliche Duplikate sowie (falls ffmpeg vorhanden) kurze Videos.

use std::{
    fs,
    io::Cursor,
    path::{Path, PathBuf},
    process::Command,
};

use exif::{experimental::Writer, Field, In, Rational, Tag, Value};
use image::{codecs::jpeg::JpegEncoder, Rgb, RgbImage};

struct Rng(u64);

impl Rng {
    fn next(&mut self) -> u64 {
        self.0 ^= self.0 << 13;
        self.0 ^= self.0 >> 7;
        self.0 ^= self.0 << 17;
        self.0
    }
    fn range(&mut self, max: u64) -> u64 {
        self.next() % max.max(1)
    }
    fn float(&mut self) -> f32 {
        (self.next() % 10_000) as f32 / 10_000.0
    }
}

const CAMERAS: [(&str, &str); 5] = [
    ("Canon", "Canon EOS 80D"),
    ("Apple", "iPhone 13"),
    ("Google", "Pixel 7"),
    ("SONY", "ILCE-7M3"),
    ("NIKON CORPORATION", "NIKON D750"),
];

struct Event {
    folder: &'static str,
    year: i32,
    month: u32,
    day: u32,
    place: Option<(f64, f64)>,
}

const EVENTS: [Event; 12] = [
    Event { folder: "2016/Sommer an der Ostsee", year: 2016, month: 7, day: 12, place: Some((54.0924, 12.0991)) },
    Event { folder: "2017/Weihnachten", year: 2017, month: 12, day: 24, place: Some((48.1372, 11.5756)) },
    Event { folder: "2018/Paris", year: 2018, month: 4, day: 3, place: Some((48.8566, 2.3522)) },
    Event { folder: "2019/Urlaub Italien", year: 2019, month: 8, day: 5, place: Some((41.9028, 12.4964)) },
    Event { folder: "2019/Geburtstag Oma", year: 2019, month: 3, day: 17, place: None },
    Event { folder: "2020/Wandern Alpen", year: 2020, month: 9, day: 20, place: Some((47.4210, 10.9849)) },
    Event { folder: "2021/Berlin", year: 2021, month: 5, day: 8, place: Some((52.5200, 13.4050)) },
    Event { folder: "2022/New York", year: 2022, month: 10, day: 2, place: Some((40.7128, -74.0060)) },
    Event { folder: "2023/Hochzeit Lena & Tom", year: 2023, month: 6, day: 24, place: Some((50.9375, 6.9603)) },
    Event { folder: "2024/Garten", year: 2024, month: 5, day: 1, place: None },
    Event { folder: "2025/Skiurlaub", year: 2025, month: 2, day: 14, place: Some((47.0707, 11.0960)) },
    Event { folder: "Handy/Kamera", year: 2026, month: 3, day: 2, place: Some((51.3397, 12.3731)) },
];

fn ascii(text: &str) -> Value {
    Value::Ascii(vec![text.as_bytes().to_vec()])
}

fn dms(value: f64) -> Value {
    let value = value.abs();
    let degrees = value.floor();
    let minutes = ((value - degrees) * 60.0).floor();
    let seconds = ((value - degrees) * 60.0 - minutes) * 60.0;
    Value::Rational(vec![
        Rational { num: degrees as u32, denom: 1 },
        Rational { num: minutes as u32, denom: 1 },
        Rational { num: (seconds * 1000.0) as u32, denom: 1000 },
    ])
}

fn exif_block(date: &str, camera: (&str, &str), gps: Option<(f64, f64)>, orientation: u16, w: u32, h: u32) -> Vec<u8> {
    let mut fields = vec![
        Field { tag: Tag::Make, ifd_num: In::PRIMARY, value: ascii(camera.0) },
        Field { tag: Tag::Model, ifd_num: In::PRIMARY, value: ascii(camera.1) },
        Field { tag: Tag::Orientation, ifd_num: In::PRIMARY, value: Value::Short(vec![orientation]) },
        Field { tag: Tag::DateTimeOriginal, ifd_num: In::PRIMARY, value: ascii(date) },
        Field { tag: Tag::DateTime, ifd_num: In::PRIMARY, value: ascii(date) },
        Field { tag: Tag::OffsetTimeOriginal, ifd_num: In::PRIMARY, value: ascii("+02:00") },
        Field { tag: Tag::PixelXDimension, ifd_num: In::PRIMARY, value: Value::Long(vec![w]) },
        Field { tag: Tag::PixelYDimension, ifd_num: In::PRIMARY, value: Value::Long(vec![h]) },
        Field { tag: Tag::FNumber, ifd_num: In::PRIMARY, value: Value::Rational(vec![Rational { num: 28, denom: 10 }]) },
        Field { tag: Tag::ExposureTime, ifd_num: In::PRIMARY, value: Value::Rational(vec![Rational { num: 1, denom: 250 }]) },
        Field { tag: Tag::PhotographicSensitivity, ifd_num: In::PRIMARY, value: Value::Short(vec![200]) },
        Field { tag: Tag::FocalLength, ifd_num: In::PRIMARY, value: Value::Rational(vec![Rational { num: 35, denom: 1 }]) },
    ];
    if let Some((lat, lon)) = gps {
        fields.push(Field { tag: Tag::GPSLatitudeRef, ifd_num: In::PRIMARY, value: ascii(if lat >= 0.0 { "N" } else { "S" }) });
        fields.push(Field { tag: Tag::GPSLatitude, ifd_num: In::PRIMARY, value: dms(lat) });
        fields.push(Field { tag: Tag::GPSLongitudeRef, ifd_num: In::PRIMARY, value: ascii(if lon >= 0.0 { "E" } else { "W" }) });
        fields.push(Field { tag: Tag::GPSLongitude, ifd_num: In::PRIMARY, value: dms(lon) });
    }
    let mut writer = Writer::new();
    for field in &fields {
        writer.push_field(field);
    }
    let mut buffer = Cursor::new(Vec::new());
    writer.write(&mut buffer, false).expect("EXIF schreiben");
    buffer.into_inner()
}

fn paint(rng: &mut Rng, width: u32, height: u32, label: u32) -> RgbImage {
    let base = [rng.range(255) as f32, rng.range(255) as f32, rng.range(255) as f32];
    let accent = [rng.range(255) as f32, rng.range(255) as f32, rng.range(255) as f32];
    let (cx, cy, radius) = (rng.float() * width as f32, rng.float() * height as f32, (0.15 + rng.float() * 0.3) * width as f32);
    let horizon = (0.4 + rng.float() * 0.3) * height as f32;
    let mut image = RgbImage::from_fn(width, height, |x, y| {
        let (fx, fy) = (x as f32, y as f32);
        let sky = fy < horizon;
        let t = fy / height as f32;
        let mut px = if sky {
            [base[0] * (1.0 - t * 0.5), base[1] * (1.0 - t * 0.4), base[2] * (1.0 - t * 0.2) + 40.0 * t]
        } else {
            [accent[0] * (0.6 + 0.4 * t), accent[1] * (0.6 + 0.4 * t), accent[2] * (0.5 + 0.3 * t)]
        };
        let d = ((fx - cx).powi(2) + (fy - cy).powi(2)).sqrt();
        if d < radius {
            let k = 1.0 - d / radius;
            px = [px[0] + 120.0 * k, px[1] + 100.0 * k, px[2] + 60.0 * k];
        }
        Rgb([px[0].min(255.0) as u8, px[1].min(255.0) as u8, px[2].min(255.0) as u8])
    });
    // Große Nummer als Blockziffern, damit man Bilder im UI unterscheiden kann.
    let digits = label.to_string();
    let scale = (width / 60).max(4);
    for (i, ch) in digits.chars().enumerate() {
        let glyph = DIGITS[ch.to_digit(10).unwrap_or(0) as usize];
        for (row, bits) in glyph.iter().enumerate() {
            for col in 0..3 {
                if bits & (0b100 >> col) != 0 {
                    for dy in 0..scale {
                        for dx in 0..scale {
                            let x = scale * 2 + (i as u32 * 4 + col) * scale + dx;
                            let y = scale * 2 + row as u32 * scale + dy;
                            if x < width && y < height {
                                image.put_pixel(x, y, Rgb([250, 250, 245]));
                            }
                        }
                    }
                }
            }
        }
    }
    image
}

const DIGITS: [[u8; 5]; 10] = [
    [0b111, 0b101, 0b101, 0b101, 0b111],
    [0b010, 0b110, 0b010, 0b010, 0b111],
    [0b111, 0b001, 0b111, 0b100, 0b111],
    [0b111, 0b001, 0b111, 0b001, 0b111],
    [0b101, 0b101, 0b111, 0b001, 0b001],
    [0b111, 0b100, 0b111, 0b001, 0b111],
    [0b111, 0b100, 0b111, 0b101, 0b111],
    [0b111, 0b001, 0b010, 0b010, 0b010],
    [0b111, 0b101, 0b111, 0b101, 0b111],
    [0b111, 0b101, 0b111, 0b001, 0b111],
];

fn write_jpeg(path: &Path, image: &RgbImage, exif: Option<&[u8]>, quality: u8) {
    let mut jpeg = Vec::new();
    JpegEncoder::new_with_quality(&mut jpeg, quality).encode_image(image).expect("JPEG");
    let mut out = Vec::with_capacity(jpeg.len() + 4096);
    out.extend_from_slice(&jpeg[..2]);
    if let Some(exif) = exif {
        let len = (exif.len() + 8) as u16;
        out.extend_from_slice(&[0xFF, 0xE1]);
        out.extend_from_slice(&len.to_be_bytes());
        out.extend_from_slice(b"Exif\0\0");
        out.extend_from_slice(exif);
    }
    out.extend_from_slice(&jpeg[2..]);
    fs::write(path, out).expect("Datei schreiben");
}

fn main() {
    let mut args = std::env::args().skip(1);
    let root = PathBuf::from(args.next().expect("Zielordner angeben"));
    let count: u32 = args.next().and_then(|n| n.parse().ok()).unwrap_or(240);
    let mut rng = Rng(0x9E37_79B9_7F4A_7C15);
    let mut written = 0;
    let mut first_paths = Vec::new();

    for n in 0..count {
        let event = &EVENTS[(n as usize) % EVENTS.len()];
        let dir = root.join(event.folder);
        fs::create_dir_all(&dir).expect("Ordner");
        let camera = CAMERAS[rng.range(CAMERAS.len() as u64) as usize];
        let portrait = rng.range(5) == 0;
        let (width, height) = if portrait { (900, 1200) } else if rng.range(4) == 0 { (1600, 900) } else { (1200, 800) };
        let day = event.day + (n / EVENTS.len() as u32) / 12;
        let minute = (n * 7) % 60;
        let hour = 9 + (n / 3) % 10;
        let date = format!("{}:{:02}:{:02} {:02}:{:02}:{:02}", event.year, event.month, day.min(28), hour, minute, n % 60);
        let gps = event.place.map(|(lat, lon)| (lat + (rng.float() as f64 - 0.5) * 0.02, lon + (rng.float() as f64 - 0.5) * 0.02));
        // Hochformat teilweise über EXIF-Orientierung (gespeichert quer, Orientation 6).
        let rotated = portrait && rng.range(2) == 0;
        let (store_w, store_h, orientation) = if rotated { (height, width, 6) } else { (width, height, 1) };
        let image = paint(&mut rng, store_w, store_h, n + 1);
        let exif = exif_block(&date, camera, gps, orientation, store_w, store_h);
        let prefix = match camera.0 {
            "Apple" => "IMG_",
            "Google" => "PXL_",
            "SONY" => "DSC",
            "NIKON CORPORATION" => "DSC_",
            _ => "IMG_",
        };
        let path = dir.join(format!("{prefix}{:04}.jpg", 1000 + n));
        write_jpeg(&path, &image, Some(&exif), 88);
        if first_paths.len() < 6 {
            first_paths.push((path.clone(), image));
        }
        written += 1;
    }

    // Bilder ohne EXIF
    let scans = root.join("Scans");
    fs::create_dir_all(&scans).expect("Ordner");
    for n in 0..8 {
        let image = paint(&mut rng, 1000, 1400, 900 + n);
        write_jpeg(&scans.join(format!("Scan {:02}.jpg", n + 1)), &image, None, 85);
        written += 1;
    }

    // Duplikate: exakte Kopie + verkleinerte, neu komprimierte Version
    let dupes = root.join("Duplikate");
    fs::create_dir_all(&dupes).expect("Ordner");
    for (i, (path, image)) in first_paths.iter().enumerate().take(4) {
        let name = path.file_name().map(|n| n.to_string_lossy().to_string()).unwrap_or_default();
        fs::copy(path, dupes.join(format!("Kopie von {name}"))).expect("Kopie");
        let small = image::imageops::resize(image, image.width() / 2, image.height() / 2, image::imageops::FilterType::Triangle);
        write_jpeg(&dupes.join(format!("klein_{i}.jpg")), &small, None, 70);
        written += 2;
    }

    // Videos
    let videos = root.join("Videos");
    fs::create_dir_all(&videos).expect("Ordner");
    let mut made_videos = 0;
    for (i, pattern) in ["testsrc2", "mandelbrot", "smptebars"].iter().enumerate() {
        let target = videos.join(format!("Clip {}.mp4", i + 1));
        let status = Command::new("ffmpeg")
            .args(["-hide_banner", "-loglevel", "error", "-y", "-f", "lavfi", "-i"])
            .arg(format!("{pattern}=size=1280x720:rate=25"))
            .args(["-t", "3", "-pix_fmt", "yuv420p", "-metadata", "creation_time=2022-10-03T14:20:00Z"])
            .arg(&target)
            .status();
        if matches!(status, Ok(s) if s.success()) {
            made_videos += 1;
        }
    }
    println!("{written} Bilder und {made_videos} Videos in {} erzeugt", root.display());
}
