// Packs the finished app (target/release/media-sorter.exe) + DLLs/licenses into payload.bin.
// DLL folder: MS_SETUP_DIST (default: ../../_persist/dist/MediaSorter-win64, without its MediaSorter.exe).
// If the release exe is missing, an empty archive is embedded (tests/development); the setup then says so.

#[path = "src/pack.rs"]
mod pack;

use std::path::{Path, PathBuf};

fn collect(dir: &Path, base: &Path, out: &mut Vec<(String, Vec<u8>)>) {
    let Ok(read) = std::fs::read_dir(dir) else { return };
    let mut items: Vec<_> = read.flatten().collect();
    items.sort_by_key(|e| e.file_name());
    for item in items {
        let path = item.path();
        if path.is_dir() {
            collect(&path, base, out);
            continue;
        }
        let name = path.strip_prefix(base).unwrap().to_string_lossy().replace('\\', "/");
        if name.eq_ignore_ascii_case("MediaSorter.exe") {
            continue;
        }
        println!("cargo:rerun-if-changed={}", path.display());
        out.push((name, std::fs::read(&path).unwrap()));
    }
}

fn main() {
    let manifest = PathBuf::from(std::env::var("CARGO_MANIFEST_DIR").unwrap());
    let exe = manifest.join("../target/release/media-sorter.exe");
    let dist = std::env::var_os("MS_SETUP_DIST")
        .map(PathBuf::from)
        .unwrap_or_else(|| manifest.join("../../_persist/dist/MediaSorter-win64"));
    println!("cargo:rerun-if-changed={}", exe.display());
    println!("cargo:rerun-if-env-changed=MS_SETUP_DIST");
    println!("cargo:rerun-if-env-changed=MS_SETUP_EMPTY");

    // Icon of the setup (Explorer, taskbar): the same resource as the app.
    if std::env::var("CARGO_CFG_TARGET_ENV").as_deref() == Ok("msvc") {
        let res = manifest.join("../icons/app.res");
        println!("cargo:rerun-if-changed={}", res.display());
        println!("cargo:rustc-link-arg-bin=MediaSorter-Setup={}", res.display());
    }

    let mut files = Vec::new();
    if std::env::var_os("MS_SETUP_EMPTY").is_none() && exe.is_file() {
        files.push(("MediaSorter.exe".to_string(), std::fs::read(&exe).unwrap()));
        collect(&dist, &dist, &mut files);
    } else {
        println!("cargo:warning=No release exe: setup without content (only for tests).");
    }
    let archive = pack::pack(&files).expect("Archive");
    let out = PathBuf::from(std::env::var("OUT_DIR").unwrap()).join("payload.bin");
    std::fs::write(out, archive).unwrap();

    slint_build::compile_with_config(
        "ui/setup.slint",
        slint_build::CompilerConfiguration::new().with_style("fluent".into()),
    )
    .expect("Slint");
}
