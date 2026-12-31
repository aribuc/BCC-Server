// `as_chunks` ist zu neu (Rust 1.88); `!(a >= b)` behandelt NaN absichtlich als „nein“.
#![allow(clippy::chunks_exact_to_as_chunks, clippy::neg_cmp_op_on_partial_ord)]

pub mod catalog;
pub mod duplicates;
pub mod e2e;
pub mod edits;
pub mod export;
pub mod faces;
pub mod filedate;
pub mod fileops;
pub mod formats;
pub mod geo;
pub mod indexer;
pub mod library;
pub mod maptiles;
pub mod nas;
pub mod paths;
pub mod scanner;
pub mod search;
pub mod semantic;
pub mod srp;
pub mod store;
pub mod thumbnails;
pub mod watcher;
pub mod xmp;

use std::{
    path::Path,
    process::{Command, Stdio},
};

/// Opens a video in VLC. Falls back to the system's default player when VLC
/// is not installed.
pub fn open_video(path: &Path) -> Result<(), String> {
    if std::env::var_os("MS_HARNESS").is_some() {
        println!("[harness] würde Video öffnen: {}", path.display());
        return Ok(());
    }
    if !scanner::is_video(path) {
        return Err("Die Datei ist kein unterstütztes Video.".to_owned());
    }

    for vlc in vlc_candidates() {
        let spawned = Command::new(&vlc)
            .arg(path)
            .stdin(Stdio::null())
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .spawn();
        if spawned.is_ok() {
            return Ok(());
        }
    }

    open_with_default_app(path).map_err(|error| format!("Video konnte nicht geöffnet werden (VLC nicht gefunden): {error}"))
}

fn vlc_candidates() -> Vec<std::path::PathBuf> {
    #[cfg(target_os = "windows")]
    {
        let mut candidates = vec![std::path::PathBuf::from("vlc.exe")];
        for variable in ["ProgramFiles", "ProgramFiles(x86)"] {
            if let Some(dir) = std::env::var_os(variable) {
                candidates.push(std::path::PathBuf::from(dir).join("VideoLAN").join("VLC").join("vlc.exe"));
            }
        }
        candidates
    }
    #[cfg(not(target_os = "windows"))]
    {
        vec![std::path::PathBuf::from("vlc")]
    }
}

fn open_with_default_app(path: &Path) -> std::io::Result<()> {
    #[cfg(target_os = "windows")]
    let mut command = {
        let mut command = Command::new("explorer");
        command.arg(path);
        command
    };
    #[cfg(target_os = "macos")]
    let mut command = {
        let mut command = Command::new("open");
        command.arg(path);
        command
    };
    #[cfg(not(any(target_os = "windows", target_os = "macos")))]
    let mut command = {
        let mut command = Command::new("xdg-open");
        command.arg(path);
        command
    };
    command.stdin(Stdio::null()).stdout(Stdio::null()).stderr(Stdio::null()).spawn().map(|_| ())
}

/// Zeigt die Datei markiert im Dateimanager (Dolphin, Nautilus und andere verstehen das über D-Bus),
/// sonst wenigstens ihren Ordner.
#[cfg(not(target_os = "windows"))]
pub fn show_in_file_manager(path: &Path) -> std::io::Result<()> {
    let service = "org.freedesktop.FileManager1";
    let marked = Command::new("busctl")
        .args(["--user", "call", service, "/org/freedesktop/FileManager1", service, "ShowItems", "ass", "1"])
        .args([file_uri(path).as_str(), ""])
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .status();
    if marked.is_ok_and(|status| status.success()) {
        return Ok(());
    }
    open_with_default_app(path.parent().unwrap_or(path))
}

/// `file://`-Adresse, alles außer einfachen Zeichen als `%XX`.
#[cfg(not(target_os = "windows"))]
fn file_uri(path: &Path) -> String {
    use std::os::unix::ffi::OsStrExt;
    let mut uri = "file://".to_owned();
    for &byte in path.as_os_str().as_bytes() {
        if byte.is_ascii_alphanumeric() || b"/-._~".contains(&byte) {
            uri.push(byte as char);
        } else {
            uri.push_str(&format!("%{byte:02X}"));
        }
    }
    uri
}

/// Rechen-Threads für Hintergrundarbeit: alle Kerne bis auf einen (für die Oberfläche).
/// shortcut: Obergrenze 16 begrenzt den Speicher (je Thread ein dekodiertes Bild); bei Bedarf anheben.
pub fn background_workers() -> usize {
    std::thread::available_parallelism().map_or(2, |n| n.get().saturating_sub(1)).clamp(1, 16)
}

/// Senkt die Priorität des aufrufenden Threads, damit die Oberfläche flüssig bleibt
/// (Linux: nice 10, vererbt sich auf danach gestartete Threads; Windows: THREAD_PRIORITY_LOWEST).
pub fn lower_thread_priority() {
    #[cfg(target_os = "linux")]
    {
        extern "C" {
            fn setpriority(which: i32, who: u32, prio: i32) -> i32;
        }
        // PRIO_PROCESS (0) mit who = 0 betrifft unter Linux nur den aufrufenden Thread.
        // SAFETY: reiner Systemaufruf ohne Zeiger.
        unsafe { setpriority(0, 0, 10) };
    }
    #[cfg(windows)]
    {
        #[link(name = "kernel32")]
        extern "system" {
            fn GetCurrentThread() -> isize;
            fn SetThreadPriority(thread: isize, priority: i32) -> i32;
        }
        // SAFETY: Pseudo-Handle des eigenen Threads, kein Speicherzugriff.
        unsafe { SetThreadPriority(GetCurrentThread(), -2) };
    }
}

/// Freie Fläche des Hauptbildschirms ohne Taskleiste, in logischen Pixeln (Breite, Höhe).
#[cfg(windows)]
pub fn work_area() -> Option<(f32, f32)> {
    #[repr(C)]
    #[derive(Default)]
    struct Rect {
        left: i32,
        top: i32,
        right: i32,
        bottom: i32,
    }
    #[repr(C)]
    #[derive(Default)]
    struct MonitorInfo {
        size: u32,
        monitor: Rect,
        work: Rect,
        flags: u32,
    }
    #[repr(C)]
    struct Point {
        x: i32,
        y: i32,
    }
    #[link(name = "user32")]
    extern "system" {
        fn MonitorFromPoint(point: Point, flags: u32) -> isize;
        fn GetMonitorInfoW(monitor: isize, info: *mut MonitorInfo) -> i32;
    }
    #[link(name = "shcore")]
    extern "system" {
        fn GetDpiForMonitor(monitor: isize, kind: i32, x: *mut u32, y: *mut u32) -> i32;
    }
    let mut info = MonitorInfo { size: std::mem::size_of::<MonitorInfo>() as u32, ..Default::default() };
    let (mut dpi, mut dpi_y) = (0u32, 0u32);
    // SAFETY: Alle Zeiger zeigen auf eigene Variablen; `size` nennt Windows die Größe von `info`.
    let known = unsafe {
        let monitor = MonitorFromPoint(Point { x: 0, y: 0 }, 1); // 1: Hauptbildschirm
        GetMonitorInfoW(monitor, &mut info) != 0 && GetDpiForMonitor(monitor, 0, &mut dpi, &mut dpi_y) == 0
    };
    let scale = dpi as f32 / 96.0;
    (known && dpi > 0)
        .then(|| ((info.work.right - info.work.left) as f32 / scale, (info.work.bottom - info.work.top) as f32 / scale))
}

/// Größe, auf die ein Fenster von `wanted` schrumpfen muss, damit es samt Rahmen auf die freie Fläche
/// `area` passt; `None`, wenn es schon passt.
pub fn shrunk_window(wanted: (f32, f32), area: (f32, f32)) -> Option<(f32, f32)> {
    const FRAME: (f32, f32) = (16.0, 40.0);
    let room = (area.0 - FRAME.0, area.1 - FRAME.1);
    (wanted.0 > room.0 || wanted.1 > room.1).then(|| (wanted.0.min(room.0), wanted.1.min(room.1)))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn window_shrinks_only_on_small_screens() {
        let wanted = (1440.0, 920.0);
        assert_eq!(shrunk_window(wanted, (1920.0, 1032.0)), None, "Full HD bei 100 %");
        assert_eq!(shrunk_window(wanted, (1536.0, 816.0)), Some((1440.0, 776.0)), "Full HD bei 125 %");
        assert_eq!(shrunk_window(wanted, (1366.0, 720.0)), Some((1350.0, 680.0)), "kleiner Laptop");
    }

    #[cfg(not(target_os = "windows"))]
    #[test]
    fn file_uri_escapes_everything_unusual() {
        assert_eq!(file_uri(Path::new("/home/x/Größe & Übung 1%.jpg")), "file:///home/x/Gr%C3%B6%C3%9Fe%20%26%20%C3%9Cbung%201%25.jpg");
    }
}
