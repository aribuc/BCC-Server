fn main() {
    // Windows gibt dem Haupt-Thread nur 1 MB Stack; die große Slint-Oberfläche braucht im Debug-Build mehr.
    if std::env::var("CARGO_CFG_TARGET_ENV").as_deref() == Ok("msvc") {
        println!("cargo:rustc-link-arg-bin=media-sorter=/STACK:16777216");
        // App-Icon in die Exe (Taskleiste, Explorer). icons/app.res = rc.exe aus icons/app.rc + app.ico.
        let res = std::path::Path::new(&std::env::var("CARGO_MANIFEST_DIR").unwrap()).join("icons/app.res");
        println!("cargo:rerun-if-changed={}", res.display());
        println!("cargo:rustc-link-arg-bin=media-sorter={}", res.display());
    }
    // Gleiches Widget-Aussehen unter Linux und Windows.
    let config = slint_build::CompilerConfiguration::new().with_style("fluent".into());
    slint_build::compile_with_config("ui/main.slint", config).expect("Slint UI compilation failed");
}
