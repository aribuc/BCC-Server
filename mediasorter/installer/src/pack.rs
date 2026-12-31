//! Einfaches Archiv für die Installationsdateien (auch von build.rs benutzt).
//! Aufbau: "MSPK1", dann je Datei: u16 Namenslänge, Name (UTF-8, `/` getrennt), u64 Größe,
//! u64 gepackte Größe, deflate-Daten. Zahlen little-endian.

use std::io::{Read, Write};
use std::path::{Path, PathBuf};

const MAGIC: &[u8] = b"MSPK1";

#[allow(dead_code)]
pub struct Entry {
    pub name: String,
    pub size: u64,
    data: std::ops::Range<usize>,
}

/// Packt `(Name, Inhalt)`; Namen müssen `safe_name` bestehen.
#[allow(dead_code)]
pub fn pack(files: &[(String, Vec<u8>)]) -> Result<Vec<u8>, String> {
    let mut out = MAGIC.to_vec();
    for (name, data) in files {
        if !safe_name(name) {
            return Err(format!("unsicherer Name: {name}"));
        }
        let mut enc = flate2::write::DeflateEncoder::new(Vec::new(), flate2::Compression::best());
        enc.write_all(data).map_err(|e| e.to_string())?;
        let packed = enc.finish().map_err(|e| e.to_string())?;
        out.extend_from_slice(&(name.len() as u16).to_le_bytes());
        out.extend_from_slice(name.as_bytes());
        out.extend_from_slice(&(data.len() as u64).to_le_bytes());
        out.extend_from_slice(&(packed.len() as u64).to_le_bytes());
        out.extend_from_slice(&packed);
    }
    Ok(out)
}

/// Relativer Pfad ohne `..`, Laufwerk, Wurzel oder leere Teile.
pub fn safe_name(name: &str) -> bool {
    !name.is_empty()
        && !name.contains('\\')
        && !name.contains(':')
        && name.split('/').all(|part| !part.is_empty() && part != "." && part != "..")
}

/// Liest das Inhaltsverzeichnis; Fehler bei kaputtem Archiv oder unsicheren Namen.
#[allow(dead_code)]
pub fn entries(archive: &[u8]) -> Result<Vec<Entry>, String> {
    if !archive.starts_with(MAGIC) {
        return Err("Installationsdaten fehlen oder sind beschädigt.".into());
    }
    let bad = || "Installationsdaten sind beschädigt.".to_string();
    let mut pos = MAGIC.len();
    let take = |n: usize, pos: &mut usize| -> Result<std::ops::Range<usize>, String> {
        let end = pos.checked_add(n).filter(|&e| e <= archive.len()).ok_or_else(bad)?;
        let r = *pos..end;
        *pos = end;
        Ok(r)
    };
    let mut out = Vec::new();
    while pos < archive.len() {
        let len = u16::from_le_bytes(archive[take(2, &mut pos)?].try_into().unwrap()) as usize;
        let name = std::str::from_utf8(&archive[take(len, &mut pos)?]).map_err(|_| bad())?.to_owned();
        if !safe_name(&name) {
            return Err(bad());
        }
        let size = u64::from_le_bytes(archive[take(8, &mut pos)?].try_into().unwrap());
        let packed = u64::from_le_bytes(archive[take(8, &mut pos)?].try_into().unwrap());
        let data = take(usize::try_from(packed).map_err(|_| bad())?, &mut pos)?;
        out.push(Entry { name, size, data });
    }
    Ok(out)
}

/// Gesamtgröße aller Dateien (für Fortschritt und „Apps“-Größe).
#[allow(dead_code)]
pub fn total_size(archive: &[u8]) -> Result<u64, String> {
    Ok(entries(archive)?.iter().map(|e| e.size).sum())
}

/// Entpackt alles nach `dest`; `progress(geschriebene Bytes)` nach jedem Block.
#[allow(dead_code)]
pub fn unpack(archive: &[u8], dest: &Path, mut progress: impl FnMut(u64)) -> Result<Vec<PathBuf>, String> {
    let mut written = 0u64;
    let mut files = Vec::new();
    for entry in entries(archive)? {
        let path = dest.join(&entry.name);
        if let Some(parent) = path.parent() {
            std::fs::create_dir_all(parent).map_err(|e| format!("{}: {e}", parent.display()))?;
        }
        let mut dec = flate2::read::DeflateDecoder::new(&archive[entry.data.clone()]);
        let mut file = std::fs::File::create(&path).map_err(|e| format!("{}: {e}", path.display()))?;
        let mut buf = vec![0u8; 1 << 20];
        let mut size = 0u64;
        loop {
            let n = dec.read(&mut buf).map_err(|_| "Installationsdaten sind beschädigt.".to_string())?;
            if n == 0 {
                break;
            }
            file.write_all(&buf[..n]).map_err(|e| format!("{}: {e}", path.display()))?;
            size += n as u64;
            written += n as u64;
            progress(written);
        }
        if size != entry.size {
            return Err("Installationsdaten sind beschädigt.".into());
        }
        files.push(path);
    }
    Ok(files)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn tmp(name: &str) -> PathBuf {
        let dir = std::env::temp_dir().join(format!("ms-setup-test-{name}-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        dir
    }

    #[test]
    fn roundtrip() {
        let files = vec![
            ("MediaSorter.exe".to_string(), vec![7u8; 300_000]),
            ("licenses/onnxruntime/LICENSE".to_string(), b"MIT".to_vec()),
        ];
        let archive = pack(&files).unwrap();
        assert_eq!(total_size(&archive).unwrap(), 300_003);
        let dest = tmp("roundtrip");
        let mut last = 0;
        let out = unpack(&archive, &dest, |n| last = n).unwrap();
        assert_eq!(out.len(), 2);
        assert_eq!(last, 300_003);
        assert_eq!(std::fs::read(dest.join("MediaSorter.exe")).unwrap(), vec![7u8; 300_000]);
        assert_eq!(std::fs::read(dest.join("licenses/onnxruntime/LICENSE")).unwrap(), b"MIT");
        std::fs::remove_dir_all(&dest).unwrap();
    }

    #[test]
    fn rejects_unsafe_names() {
        for name in ["../x", "a/../b", "C:/x", "/abs", "a\\b", "", "a//b", "./a"] {
            assert!(!safe_name(name), "{name}");
            assert!(pack(&[(name.to_string(), vec![1])]).is_err(), "{name}");
        }
        assert!(safe_name("licenses/LICENSE"));
    }

    #[test]
    fn broken_archive_is_an_error() {
        assert!(entries(b"nope").is_err());
        let archive = pack(&[("a.txt".to_string(), vec![1, 2, 3])]).unwrap();
        assert!(entries(&archive[..archive.len() - 1]).is_err());
        // Name nachträglich unsicher gemacht
        let mut evil = archive.clone();
        let at = MAGIC.len() + 2;
        evil[at..at + 5].copy_from_slice(b"../aa");
        assert!(entries(&evil).is_err());
    }
}
