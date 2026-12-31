//! Speicherorte der App (Katalog, Modelle, Kachel-Cache).

use std::path::PathBuf;

use directories::ProjectDirs;

fn project_dirs() -> Option<ProjectDirs> {
    ProjectDirs::from("de", "ari", "mediasorter")
}

/// Persistente Daten: Katalog-Datenbank, heruntergeladene Modelle.
/// Linux: ~/.local/share/mediasorter, Windows: %APPDATA%\ari\mediasorter\data
/// `MEDIASORTER_DATA_DIR` überschreibt den Ort (Tests, Harness).
pub fn data_dir() -> Option<PathBuf> {
    if let Some(dir) = std::env::var_os("MEDIASORTER_DATA_DIR") {
        return Some(PathBuf::from(dir));
    }
    project_dirs().map(|dirs| dirs.data_dir().to_path_buf())
}

/// Wegwerfbare Daten: Vorschaubilder, Kartenkacheln.
/// `MEDIASORTER_CACHE_DIR` überschreibt den Ort (Tests, Harness).
pub fn cache_dir() -> Option<PathBuf> {
    if let Some(dir) = std::env::var_os("MEDIASORTER_CACHE_DIR") {
        return Some(PathBuf::from(dir));
    }
    project_dirs().map(|dirs| dirs.cache_dir().to_path_buf())
}

pub fn catalog_path() -> Option<PathBuf> {
    data_dir().map(|dir| dir.join("catalog.sqlite3"))
}

/// Verzeichnis für ONNX-Modelle (Gesichter, Inhaltssuche).
pub fn models_dir() -> Option<PathBuf> {
    data_dir().map(|dir| dir.join("models"))
}

pub fn tiles_dir() -> Option<PathBuf> {
    cache_dir().map(|dir| dir.join("tiles"))
}
