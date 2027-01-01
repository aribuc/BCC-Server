// No console window on Windows in the release build.
#![cfg_attr(all(windows, not(debug_assertions)), windows_subsystem = "windows")]

mod app;
#[cfg(debug_assertions)]
mod harness;

slint::include_modules!();

fn main() -> Result<(), slint::PlatformError> {
    #[cfg(debug_assertions)]
    harness::install_from_env();
    app::run()
}
