#![cfg_attr(not(test), windows_subsystem = "windows")]
//! MediaSorter-Setup: installiert/aktualisiert MediaSorter für den angemeldeten Nutzer,
//! richtet das BCC-Zertifikat ein und bietet BCC-Sync an. `--uninstall` entfernt MediaSorter.

mod bcc;
mod install;
mod pack;
#[cfg(feature = "shots")]
mod shots;
mod win;

use std::path::PathBuf;

use install::{Options, Target};
use slint::ComponentHandle;

slint::include_modules!();

static PAYLOAD: &[u8] = include_bytes!(concat!(env!("OUT_DIR"), "/payload.bin"));

const SYNC_NOTE_SKIPPED: &str = "Du findest MediaSorter im Startmenü.";

fn target() -> anyhow::Result<Target> {
    let mut t = Target::for_user()?;
    // Schon installiert (evtl. an anderem Ort): dort aktualisieren bzw. entfernen.
    if let Some(dir) = win::reg_get_str(&t.reg_key, "InstallLocation") {
        let dir = PathBuf::from(dir);
        if dir.join(install::APP_EXE).is_file() || dir.join(install::UNINSTALLER).is_file() {
            t.dir = dir;
        }
    }
    Ok(t)
}

fn set_ui(weak: &slint::Weak<SetupWindow>, f: impl FnOnce(&SetupWindow) + Send + 'static) {
    let weak = weak.clone();
    let _ = slint::invoke_from_event_loop(move || {
        if let Some(w) = weak.upgrade() {
            f(&w);
        }
    });
}

fn fail(weak: &slint::Weak<SetupWindow>, e: anyhow::Error) {
    let msg = format!("{e:#}");
    set_ui(weak, move |w| {
        w.set_error(msg.into());
        w.set_page(5);
    });
}

/// Schritt nach den Programmdateien: Zertifikat sicherstellen, dann „Fertig“.
fn finish(weak: &slint::Weak<SetupWindow>, setup: PathBuf, note: String) {
    let weak = weak.clone();
    std::thread::spawn(move || {
        set_ui(&weak, |w| w.set_status("BCC-Zertifikat wird eingerichtet …".into()));
        let mut note = note;
        if let Err(e) = bcc::ensure_ca(&setup) {
            note = format!("{note}\nHinweis: {e:#} Die BCC-Websites zeigen dann eine Warnung.");
        }
        set_ui(&weak, move |w| {
            w.set_done_note(note.into());
            w.set_page(4);
        });
    });
}

fn run_install(weak: &slint::Weak<SetupWindow>, t: Target, setup: PathBuf, options: Options) {
    let weak = weak.clone();
    set_ui(&weak, |w| {
        w.set_progress(0.0);
        w.set_status("Programmdateien werden kopiert …".into());
        w.set_page(1);
    });
    std::thread::spawn(move || {
        if win::is_running(install::APP_EXE) {
            return fail(&weak, anyhow::anyhow!("MediaSorter ist noch geöffnet. Bitte schließen und erneut versuchen."));
        }
        let w2 = weak.clone();
        let mut last = -1.0f32;
        let result = install::install(PAYLOAD, &t, &setup, options, move |p| {
            if p - last >= 0.01 || p >= 1.0 {
                last = p;
                set_ui(&w2, move |w| w.set_progress(p));
            }
        });
        if let Err(e) = result {
            return fail(&weak, e);
        }
        if bcc::sync_installed() {
            finish(&weak, setup, SYNC_NOTE_SKIPPED.into());
        } else {
            set_ui(&weak, |w| w.set_page(2));
        }
    });
}

fn run_sync(weak: &slint::Weak<SetupWindow>, setup: PathBuf) {
    let weak = weak.clone();
    set_ui(&weak, |w| {
        w.set_progress(0.0);
        w.set_status("BCC-Sync wird vom NAS geladen …".into());
        w.set_page(3);
    });
    std::thread::spawn(move || {
        let w2 = weak.clone();
        let result = bcc::download_sync(move |p| set_ui(&w2, move |w| w.set_progress(p * 0.9))).and_then(|file| {
            set_ui(&weak, |w| w.set_status("BCC-Sync wird eingerichtet – bitte die Windows-Abfrage bestätigen.".into()));
            bcc::install_sync(&file)
        });
        match result {
            Ok(()) => {
                set_ui(&weak, |w| w.set_progress(1.0));
                finish(&weak, setup, "BCC-Sync ist auch installiert und läuft unten im Infobereich. MediaSorter findest du im Startmenü.".into());
            }
            Err(e) => fail(&weak, e),
        }
    });
}

fn main() {
    let args: Vec<String> = std::env::args().collect();
    if args.iter().any(|a| a == "--admin-cert") {
        std::process::exit(bcc::admin_install_ca());
    }
    #[cfg(feature = "shots")]
    if let Some(dir) = std::env::var_os("SETUP_SHOTS") {
        return shots::run(PathBuf::from(dir));
    }
    let uninstall = args.iter().any(|a| a == "--uninstall");
    let setup = std::env::current_exe().unwrap_or_default();

    let ui = SetupWindow::new().expect("Fenster");
    let mut t = match target() {
        Ok(t) => t,
        Err(e) => {
            ui.set_error(format!("{e:#}").into());
            ui.set_page(5);
            let _ = ui.run();
            return;
        }
    };
    ui.set_version(install::VERSION.into());
    ui.set_update(t.installed_version().is_some());
    ui.set_location(t.dir.display().to_string().into());
    ui.set_page(if uninstall { 10 } else { 0 });
    // Letzte Aktion für „Erneut versuchen“: 0 = Installieren, 1 = BCC-Sync, 2 = Entfernen
    let last = std::rc::Rc::new(std::cell::Cell::new(if uninstall { 2 } else { 0 }));

    let weak = ui.as_weak();
    let t_cell = std::rc::Rc::new(std::cell::RefCell::new(t.clone()));
    {
        let (weak, t_cell, setup, last) = (weak.clone(), t_cell.clone(), setup.clone(), last.clone());
        ui.on_install(move || {
            let w = weak.upgrade().unwrap();
            last.set(0);
            run_install(&weak, t_cell.borrow().clone(), setup.clone(), Options { desktop: w.get_desktop() });
        });
    }
    {
        let (weak, t_cell) = (weak.clone(), t_cell.clone());
        ui.on_change_location(move || {
            if let Some(dir) = rfd::FileDialog::new().set_title("Speicherort für MediaSorter").pick_folder() {
                let dir = dir.join("MediaSorter");
                t_cell.borrow_mut().dir = dir.clone();
                if let Some(w) = weak.upgrade() {
                    w.set_location(dir.display().to_string().into());
                }
            }
        });
    }
    {
        let (weak, setup, last) = (weak.clone(), setup.clone(), last.clone());
        ui.on_sync_yes(move || {
            last.set(1);
            run_sync(&weak, setup.clone());
        });
    }
    {
        let (weak, setup) = (weak.clone(), setup.clone());
        ui.on_sync_no(move || {
            set_ui(&weak, |w| w.set_page(1));
            finish(&weak, setup.clone(), SYNC_NOTE_SKIPPED.into());
        });
    }
    {
        let (weak, t_cell, setup, last) = (weak.clone(), t_cell.clone(), setup.clone(), last.clone());
        ui.on_retry(move || {
            let w = weak.upgrade().unwrap();
            if last.get() == 2 {
                w.set_page(10);
            } else if last.get() == 1 {
                run_sync(&weak, setup.clone());
            } else {
                run_install(&weak, t_cell.borrow().clone(), setup.clone(), Options { desktop: w.get_desktop() });
            }
        });
    }
    {
        let t_cell = t_cell.clone();
        ui.on_launch(move || {
            let t = t_cell.borrow();
            let _ = win::launch(&t.app(), &t.dir);
            let _ = slint::quit_event_loop();
        });
    }
    ui.on_cancel(|| {
        let _ = slint::quit_event_loop();
    });
    let leftover = std::rc::Rc::new(std::cell::RefCell::new(Vec::<PathBuf>::new()));
    {
        let (weak, leftover) = (weak.clone(), leftover.clone());
        t = t_cell.borrow().clone();
        ui.on_uninstall(move || {
            let w = weak.upgrade().unwrap();
            w.set_busy(true);
            if win::is_running(install::APP_EXE) {
                w.set_busy(false);
                w.set_error("MediaSorter ist noch geöffnet. Bitte schließen und erneut versuchen.".into());
                w.set_page(5);
                return;
            }
            match install::uninstall(&t, w.get_keep_data()) {
                Ok(left) => {
                    *leftover.borrow_mut() = left;
                    w.set_done_note(
                        if w.get_keep_data() { "Deine Bibliothek ist noch da, falls du MediaSorter wieder installierst." } else { "Alles entfernt. Deine Fotos sind unverändert." }
                            .into(),
                    );
                    w.set_page(11);
                }
                Err(e) => {
                    w.set_error(format!("{e:#}").into());
                    w.set_page(5);
                }
            }
            w.set_busy(false);
        });
    }
    let _ = ui.run();
    // Das laufende Deinstallieren.exe kann sich nicht selbst löschen: kurz nach dem Ende aufräumen.
    let left = leftover.borrow();
    if !left.is_empty() {
        let dir = t_cell.borrow().dir.clone();
        if dir.file_name().is_some_and(|n| n == "MediaSorter") {
            use std::os::windows::process::CommandExt;
            let _ = std::process::Command::new("cmd")
                .arg("/C")
                .raw_arg(format!("ping -n 3 127.0.0.1 >nul & rmdir /s /q \"{}\"", dir.display()))
                .creation_flags(0x0800_0000)
                .spawn();
        }
    }
}
