fn main() {
    // Windows gives the main thread only 1 MB of stack; the large Slint interface needs more in the debug build.
    if std::env::var("CARGO_CFG_TARGET_ENV").as_deref() == Ok("msvc") {
        println!("cargo:rustc-link-arg-bin=media-sorter=/STACK:16777216");
        // App icon into the exe (taskbar, Explorer). icons/app.res = rc.exe from icons/app.rc + app.ico.
        let res = std::path::Path::new(&std::env::var("CARGO_MANIFEST_DIR").unwrap()).join("icons/app.res");
        println!("cargo:rerun-if-changed={}", res.display());
        println!("cargo:rustc-link-arg-bin=media-sorter={}", res.display());
    }
    // The same look of the widgets on Linux and Windows.
    let config = slint_build::CompilerConfiguration::new().with_style("fluent".into());
    slint_build::compile_with_config("ui/main.slint", config).expect("Slint UI compilation failed");
}
