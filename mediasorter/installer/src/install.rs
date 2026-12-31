//! Installieren, Aktualisieren und Entfernen (nur für den angemeldeten Nutzer, ohne Admin).
//! Fotos werden nie angefasst: nur Programmordner, Verknüpfungen, Registry-Eintrag und
//! (auf Wunsch) die App-Daten von MediaSorter.

use std::path::{Path, PathBuf};

use anyhow::{bail, Context, Result};

use crate::{pack, win};

pub const APP_EXE: &str = "MediaSorter.exe";
pub const UNINSTALLER: &str = "Deinstallieren.exe";
pub const VERSION: &str = env!("CARGO_PKG_VERSION");

/// Wohin installiert wird. Tests setzen alles auf einen Testordner und einen Test-Registry-Zweig.
#[derive(Clone, Debug)]
pub struct Target {
    pub dir: PathBuf,
    pub start_menu: PathBuf,
    pub desktop: PathBuf,
    /// Unterschlüssel unter HKEY_CURRENT_USER
    pub reg_key: String,
    /// App-Daten (Katalog, Schlüssel) und Cache (Vorschaubilder) von MediaSorter
    pub data_dirs: Vec<PathBuf>,
}

impl Target {
    pub fn for_user() -> Result<Self> {
        let env = |k: &str| std::env::var_os(k).map(PathBuf::from).with_context(|| format!("{k} fehlt"));
        let local = env("LOCALAPPDATA")?;
        let roaming = env("APPDATA")?;
        Ok(Self {
            dir: local.join("Programs").join("MediaSorter"),
            start_menu: roaming.join(r"Microsoft\Windows\Start Menu\Programs\MediaSorter.lnk"),
            desktop: win::desktop_dir().unwrap_or_else(|| env("USERPROFILE").unwrap_or_default().join("Desktop")).join("MediaSorter.lnk"),
            reg_key: r"Software\Microsoft\Windows\CurrentVersion\Uninstall\MediaSorter".into(),
            data_dirs: vec![roaming.join(r"ari\mediasorter"), local.join(r"ari\mediasorter")],
        })
    }

    pub fn app(&self) -> PathBuf {
        self.dir.join(APP_EXE)
    }

    /// Installierte Version (aus der Registry), falls vorhanden.
    pub fn installed_version(&self) -> Option<String> {
        win::reg_get_str(&self.reg_key, "DisplayVersion").filter(|_| self.app().is_file())
    }
}

#[derive(Clone, Copy, Debug)]
pub struct Options {
    pub desktop: bool,
}

/// Installiert oder aktualisiert. `progress` bekommt 0.0..=1.0.
pub fn install(archive: &[u8], target: &Target, setup_exe: &Path, options: Options, mut progress: impl FnMut(f32)) -> Result<()> {
    let total = pack::total_size(archive).map_err(anyhow::Error::msg)?;
    if total == 0 {
        bail!("Dieses Setup enthält keine Programmdateien.");
    }
    ensure_ours(&target.dir)?;
    let parent = target.dir.parent().context("Ungültiger Speicherort")?;
    std::fs::create_dir_all(parent).with_context(|| format!("{} lässt sich nicht anlegen", parent.display()))?;
    let fresh = target.dir.with_extension("neu");
    let old = target.dir.with_extension("alt");
    let _ = std::fs::remove_dir_all(&fresh);
    let _ = std::fs::remove_dir_all(&old);

    // Erst vollständig daneben entpacken, dann tauschen: nie halb installiert.
    let result = (|| -> Result<()> {
        pack::unpack(archive, &fresh, |n| progress(0.95 * n as f32 / total as f32)).map_err(anyhow::Error::msg)?;
        std::fs::copy(setup_exe, fresh.join(UNINSTALLER)).context("Deinstallationsprogramm lässt sich nicht kopieren")?;
        Ok(())
    })();
    if let Err(e) = result {
        let _ = std::fs::remove_dir_all(&fresh);
        return Err(e);
    }
    if target.dir.exists() {
        if let Err(e) = std::fs::rename(&target.dir, &old) {
            let _ = std::fs::remove_dir_all(&fresh);
            return Err(anyhow::anyhow!("MediaSorter ist noch geöffnet. Bitte schließen und erneut versuchen. ({e})"));
        }
    }
    if let Err(e) = std::fs::rename(&fresh, &target.dir) {
        let _ = std::fs::rename(&old, &target.dir);
        let _ = std::fs::remove_dir_all(&fresh);
        return Err(anyhow::anyhow!("Installieren fehlgeschlagen: {e}"));
    }
    let _ = std::fs::remove_dir_all(&old);

    let app = target.app();
    win::create_shortcut(&target.start_menu, &app, &target.dir, "Fotos und Videos ordnen")?;
    if options.desktop {
        win::create_shortcut(&target.desktop, &app, &target.dir, "Fotos und Videos ordnen")?;
    } else {
        let _ = std::fs::remove_file(&target.desktop);
    }
    let uninstall = format!("\"{}\" --uninstall", target.dir.join(UNINSTALLER).display());
    let k = &target.reg_key;
    win::reg_set_str(k, "DisplayName", "MediaSorter")?;
    win::reg_set_str(k, "DisplayVersion", VERSION)?;
    win::reg_set_str(k, "Publisher", "BCC Familie")?;
    win::reg_set_str(k, "DisplayIcon", &app.display().to_string())?;
    win::reg_set_str(k, "InstallLocation", &target.dir.display().to_string())?;
    win::reg_set_str(k, "UninstallString", &uninstall)?;
    win::reg_set_dword(k, "EstimatedSize", u32::try_from(dir_size(&target.dir) / 1024).unwrap_or(u32::MAX))?;
    win::reg_set_dword(k, "NoModify", 1)?;
    win::reg_set_dword(k, "NoRepair", 1)?;
    progress(1.0);
    Ok(())
}

/// Entfernt Programm, Verknüpfungen und Registry-Eintrag; `keep_data = false` löscht auch Bibliothek/Cache.
/// Der Programmordner darf das laufende Deinstallationsprogramm enthalten: was nicht löschbar ist, bleibt
/// stehen und wird von `cleanup_later` erledigt.
pub fn uninstall(target: &Target, keep_data: bool) -> Result<Vec<PathBuf>> {
    ensure_ours(&target.dir)?;
    let _ = std::fs::remove_file(&target.start_menu);
    let _ = std::fs::remove_file(&target.desktop);
    win::reg_delete(&target.reg_key)?;
    let mut left = Vec::new();
    remove_all(&target.dir, &mut left);
    if !keep_data {
        for dir in &target.data_dirs {
            remove_all(dir, &mut left);
        }
    }
    Ok(left)
}

/// Ein vorhandener Ordner wird nur ersetzt/gelöscht, wenn er eine MediaSorter-Installation ist (oder leer).
fn ensure_ours(dir: &Path) -> Result<()> {
    let empty = std::fs::read_dir(dir).map(|mut d| d.next().is_none()).unwrap_or(true);
    if !empty && !dir.join(APP_EXE).is_file() && !dir.join(UNINSTALLER).is_file() {
        bail!("Am Speicherort {} liegt schon ein anderer Ordner. Bitte einen anderen Speicherort wählen.", dir.display());
    }
    Ok(())
}

fn remove_all(path: &Path, left: &mut Vec<PathBuf>) {
    if !path.exists() {
        return;
    }
    if std::fs::remove_dir_all(path).is_ok() {
        return;
    }
    // Einzeln, damit nur die gesperrte Datei (z. B. das laufende Deinstallieren.exe) übrig bleibt.
    if let Ok(items) = std::fs::read_dir(path) {
        for item in items.flatten() {
            let p = item.path();
            if p.is_dir() {
                remove_all(&p, left);
            } else if std::fs::remove_file(&p).is_err() {
                left.push(p);
            }
        }
    }
    if std::fs::remove_dir(path).is_err() && left.is_empty() {
        left.push(path.to_path_buf());
    }
}

fn dir_size(dir: &Path) -> u64 {
    std::fs::read_dir(dir)
        .map(|items| {
            items
                .flatten()
                .map(|e| {
                    let p = e.path();
                    if p.is_dir() { dir_size(&p) } else { e.metadata().map(|m| m.len()).unwrap_or(0) }
                })
                .sum()
        })
        .unwrap_or(0)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn target(name: &str) -> (Target, PathBuf) {
        let root = std::env::temp_dir().join(format!("ms-setup-{name}-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&root);
        std::fs::create_dir_all(&root).unwrap();
        let t = Target {
            dir: root.join("Programs").join("MediaSorter"),
            start_menu: root.join("Start").join("MediaSorter.lnk"),
            desktop: root.join("Desktop").join("MediaSorter.lnk"),
            reg_key: format!(r"Software\MediaSorter-Test\{name}-{}", std::process::id()),
            data_dirs: vec![root.join("data"), root.join("cache")],
        };
        std::fs::create_dir_all(t.start_menu.parent().unwrap()).unwrap();
        std::fs::create_dir_all(t.desktop.parent().unwrap()).unwrap();
        (t, root)
    }

    fn archive(content: &[u8]) -> Vec<u8> {
        pack::pack(&[
            (APP_EXE.to_string(), content.to_vec()),
            ("licenses/LICENSE".to_string(), b"MIT".to_vec()),
        ])
        .unwrap()
    }

    fn setup_exe(root: &Path) -> PathBuf {
        let p = root.join("setup.exe");
        std::fs::write(&p, b"setup").unwrap();
        p
    }

    #[test]
    fn install_update_uninstall() {
        let (t, root) = target("full");
        let setup = setup_exe(&root);
        let mut last = 0.0;
        install(&archive(b"v1"), &t, &setup, Options { desktop: true }, |p| last = p).unwrap();
        assert_eq!(last, 1.0);
        assert_eq!(std::fs::read(t.app()).unwrap(), b"v1");
        assert_eq!(std::fs::read(t.dir.join(UNINSTALLER)).unwrap(), b"setup");
        assert!(t.start_menu.is_file() && t.desktop.is_file());
        assert_eq!(t.installed_version().as_deref(), Some(VERSION));
        let un = win::reg_get_str(&t.reg_key, "UninstallString").unwrap();
        assert!(un.ends_with("Deinstallieren.exe\" --uninstall"), "{un}");

        // Aktualisieren ohne Desktop-Verknüpfung: alte Dateien weg, keine Reste daneben
        std::fs::write(t.dir.join("alt.txt"), b"x").unwrap();
        install(&archive(b"v2"), &t, &setup, Options { desktop: false }, |_| {}).unwrap();
        assert_eq!(std::fs::read(t.app()).unwrap(), b"v2");
        assert!(!t.dir.join("alt.txt").exists());
        assert!(!t.desktop.exists());
        assert!(!t.dir.with_extension("neu").exists() && !t.dir.with_extension("alt").exists());

        // Entfernen, Bibliothek behalten
        std::fs::create_dir_all(&t.data_dirs[0]).unwrap();
        std::fs::write(t.data_dirs[0].join("catalog.sqlite3"), b"db").unwrap();
        let left = uninstall(&t, true).unwrap();
        assert!(left.is_empty(), "{left:?}");
        assert!(!t.dir.exists() && !t.start_menu.exists());
        assert!(t.installed_version().is_none());
        assert!(win::reg_get_str(&t.reg_key, "DisplayName").is_none());
        assert!(t.data_dirs[0].join("catalog.sqlite3").is_file());

        // Nochmal installieren und alles entfernen
        install(&archive(b"v3"), &t, &setup, Options { desktop: false }, |_| {}).unwrap();
        uninstall(&t, false).unwrap();
        assert!(!t.data_dirs[0].exists());
        std::fs::remove_dir_all(&root).unwrap();
        let _ = win::reg_delete(r"Software\MediaSorter-Test");
    }

    #[test]
    fn broken_archive_leaves_old_install() {
        let (t, root) = target("broken");
        let setup = setup_exe(&root);
        install(&archive(b"v1"), &t, &setup, Options { desktop: false }, |_| {}).unwrap();
        let mut bad = archive(b"v2");
        bad.truncate(bad.len() - 2);
        assert!(install(&bad, &t, &setup, Options { desktop: false }, |_| {}).is_err());
        assert_eq!(std::fs::read(t.app()).unwrap(), b"v1");
        assert!(!t.dir.with_extension("neu").exists());
        assert!(install(&pack::pack(&[]).unwrap(), &t, &setup, Options { desktop: false }, |_| {}).is_err());
        uninstall(&t, false).unwrap();
        std::fs::remove_dir_all(&root).unwrap();
    }

    #[test]
    fn refuses_foreign_existing_folder() {
        let (t, root) = target("foreign");
        let setup = setup_exe(&root);
        std::fs::create_dir_all(&t.dir).unwrap();
        std::fs::write(t.dir.join("urlaub.jpg"), b"jpg").unwrap();
        let err = install(&archive(b"v1"), &t, &setup, Options { desktop: false }, |_| {}).unwrap_err();
        assert!(err.to_string().contains("anderen Speicherort"), "{err}");
        assert_eq!(std::fs::read(t.dir.join("urlaub.jpg")).unwrap(), b"jpg");
        assert!(uninstall(&t, true).is_err());
        assert!(t.dir.join("urlaub.jpg").is_file());
        std::fs::remove_dir_all(&root).unwrap();
    }

    #[test]
    fn uninstall_never_touches_other_folders() {
        let (t, root) = target("photos");
        let setup = setup_exe(&root);
        let photos = root.join("Bilder");
        std::fs::create_dir_all(&photos).unwrap();
        std::fs::write(photos.join("urlaub.jpg"), b"jpg").unwrap();
        install(&archive(b"v1"), &t, &setup, Options { desktop: true }, |_| {}).unwrap();
        uninstall(&t, false).unwrap();
        assert!(photos.join("urlaub.jpg").is_file());
        std::fs::remove_dir_all(&root).unwrap();
    }
}
