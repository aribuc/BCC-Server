//! Where the app stores things (catalog, models, tile cache).

use std::path::PathBuf;

use directories::ProjectDirs;

fn project_dirs() -> Option<ProjectDirs> {
    ProjectDirs::from("de", "ari", "mediasorter")
}

/// Persistent data: catalog database, downloaded models.
/// Linux: ~/.local/share/mediasorter, Windows: %APPDATA%\ari\mediasorter\data
/// `MEDIASORTER_DATA_DIR` overrides the place (tests, harness).
pub fn data_dir() -> Option<PathBuf> {
    if let Some(dir) = std::env::var_os("MEDIASORTER_DATA_DIR") {
        return Some(PathBuf::from(dir));
    }
    project_dirs().map(|dirs| dirs.data_dir().to_path_buf())
}

/// Data that can be thrown away: previews, map tiles.
/// `MEDIASORTER_CACHE_DIR` overrides the place (tests, harness).
pub fn cache_dir() -> Option<PathBuf> {
    if let Some(dir) = std::env::var_os("MEDIASORTER_CACHE_DIR") {
        return Some(PathBuf::from(dir));
    }
    project_dirs().map(|dirs| dirs.cache_dir().to_path_buf())
}

pub fn catalog_path() -> Option<PathBuf> {
    data_dir().map(|dir| dir.join("catalog.sqlite3"))
}

/// Folder for ONNX models (faces, content search).
pub fn models_dir() -> Option<PathBuf> {
    data_dir().map(|dir| dir.join("models"))
}

pub fn tiles_dir() -> Option<PathBuf> {
    cache_dir().map(|dir| dir.join("tiles"))
}
