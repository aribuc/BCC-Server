//! Windows-Helfer: Registry (HKCU), Verknüpfungen, Start mit Admin-Rechten, Zertifikatsspeicher.

use std::{
    ffi::OsStr,
    os::windows::ffi::OsStrExt,
    path::{Path, PathBuf},
};

use anyhow::{bail, Context, Result};
use windows_sys::Win32::{
    Foundation::{CloseHandle, ERROR_FILE_NOT_FOUND, ERROR_SUCCESS},
    Security::Cryptography::{
        CertCloseStore, CertCreateCertificateContext, CertFindCertificateInStore, CertFreeCertificateContext,
        CertAddEncodedCertificateToStore, CertOpenStore, CERT_FIND_EXISTING, CERT_STORE_ADD_REPLACE_EXISTING, CERT_STORE_PROV_SYSTEM_W, CERT_STORE_READONLY_FLAG,
        CERT_SYSTEM_STORE_LOCAL_MACHINE, PKCS_7_ASN_ENCODING, X509_ASN_ENCODING,
    },
    System::{
        Registry::{
            RegCloseKey, RegCreateKeyExW, RegDeleteTreeW, RegGetValueW, RegOpenKeyExW, RegSetValueExW, HKEY,
            HKEY_CURRENT_USER, HKEY_LOCAL_MACHINE, KEY_READ, KEY_WRITE, REG_DWORD, REG_OPTION_NON_VOLATILE, REG_SZ,
            RRF_RT_REG_SZ,
        },
        Threading::{GetExitCodeProcess, WaitForSingleObject, INFINITE},
    },
    UI::{
        Shell::{ShellExecuteExW, SEE_MASK_NOASYNC, SEE_MASK_NOCLOSEPROCESS, SHELLEXECUTEINFOW},
        WindowsAndMessaging::SW_HIDE,
    },
};

pub fn wide(s: impl AsRef<OsStr>) -> Vec<u16> {
    s.as_ref().encode_wide().chain(std::iter::once(0)).collect()
}

// ---- Registry (HKCU) ----

fn open(root: HKEY, key: &str, access: u32, create: bool) -> Option<HKEY> {
    let mut h: HKEY = std::ptr::null_mut();
    let k = wide(key);
    let rc = unsafe {
        if create {
            RegCreateKeyExW(root, k.as_ptr(), 0, std::ptr::null(), REG_OPTION_NON_VOLATILE, access, std::ptr::null(), &mut h, std::ptr::null_mut())
        } else {
            RegOpenKeyExW(root, k.as_ptr(), 0, access, &mut h)
        }
    };
    (rc == ERROR_SUCCESS).then_some(h)
}

pub fn reg_set_str(key: &str, name: &str, value: &str) -> Result<()> {
    let h = open(HKEY_CURRENT_USER, key, KEY_WRITE, true).context("Registry-Eintrag lässt sich nicht anlegen")?;
    let v = wide(value);
    let rc = unsafe { RegSetValueExW(h, wide(name).as_ptr(), 0, REG_SZ, v.as_ptr().cast(), (v.len() * 2) as u32) };
    unsafe { RegCloseKey(h) };
    if rc != ERROR_SUCCESS {
        bail!("Registry-Wert {name} lässt sich nicht schreiben ({rc})");
    }
    Ok(())
}

pub fn reg_set_dword(key: &str, name: &str, value: u32) -> Result<()> {
    let h = open(HKEY_CURRENT_USER, key, KEY_WRITE, true).context("Registry-Eintrag lässt sich nicht anlegen")?;
    let rc = unsafe { RegSetValueExW(h, wide(name).as_ptr(), 0, REG_DWORD, (&value as *const u32).cast(), 4) };
    unsafe { RegCloseKey(h) };
    if rc != ERROR_SUCCESS {
        bail!("Registry-Wert {name} lässt sich nicht schreiben ({rc})");
    }
    Ok(())
}

fn get_str(root: HKEY, key: &str, name: &str) -> Option<String> {
    let mut buf = vec![0u16; 1024];
    let mut len = (buf.len() * 2) as u32;
    let rc = unsafe {
        RegGetValueW(root, wide(key).as_ptr(), wide(name).as_ptr(), RRF_RT_REG_SZ, std::ptr::null_mut(), buf.as_mut_ptr().cast(), &mut len)
    };
    if rc != ERROR_SUCCESS {
        return None;
    }
    let n = (len as usize / 2).saturating_sub(1);
    Some(String::from_utf16_lossy(&buf[..n]))
}

/// Schreibt einen DWORD unter HKEY_LOCAL_MACHINE (nur im Admin-Modus).
pub fn hklm_set_dword(key: &str, name: &str, value: u32) -> Result<()> {
    let h = open(HKEY_LOCAL_MACHINE, key, KEY_WRITE, true).context("Registry")?;
    let rc = unsafe { RegSetValueExW(h, wide(name).as_ptr(), 0, REG_DWORD, (&value as *const u32).cast(), 4) };
    unsafe { RegCloseKey(h) };
    if rc != ERROR_SUCCESS {
        bail!("Registry-Wert {name} ({rc})");
    }
    Ok(())
}

pub fn reg_get_str(key: &str, name: &str) -> Option<String> {
    get_str(HKEY_CURRENT_USER, key, name)
}

/// Gibt es den Schlüssel unter HKEY_LOCAL_MACHINE (nur lesen)?
pub fn hklm_exists(key: &str) -> bool {
    match open(HKEY_LOCAL_MACHINE, key, KEY_READ, false) {
        Some(h) => {
            unsafe { RegCloseKey(h) };
            true
        }
        None => false,
    }
}

/// Löscht den Schlüssel samt Inhalt; fehlt er, ist das kein Fehler.
pub fn reg_delete(key: &str) -> Result<()> {
    let rc = unsafe { RegDeleteTreeW(HKEY_CURRENT_USER, wide(key).as_ptr()) };
    if rc != ERROR_SUCCESS && rc != ERROR_FILE_NOT_FOUND {
        bail!("Registry-Eintrag lässt sich nicht entfernen ({rc})");
    }
    let _ = unsafe { windows_sys::Win32::System::Registry::RegDeleteKeyW(HKEY_CURRENT_USER, wide(key).as_ptr()) };
    Ok(())
}

// ---- Ordner, Verknüpfungen ----

/// Desktop des Nutzers (auch wenn er z. B. in OneDrive liegt).
pub fn desktop_dir() -> Option<PathBuf> {
    use windows::Win32::UI::Shell::{FOLDERID_Desktop, SHGetKnownFolderPath, KF_FLAG_DEFAULT};
    unsafe {
        let p = SHGetKnownFolderPath(&FOLDERID_Desktop, KF_FLAG_DEFAULT, None).ok()?;
        let s = p.to_string().ok();
        windows::Win32::System::Com::CoTaskMemFree(Some(p.0 as _));
        s.map(PathBuf::from)
    }
}

pub fn create_shortcut(lnk: &Path, target: &Path, workdir: &Path, description: &str) -> Result<()> {
    use windows::{
        core::{Interface, HSTRING},
        Win32::{
            System::Com::{CoCreateInstance, CoInitializeEx, IPersistFile, CLSCTX_INPROC_SERVER, COINIT_APARTMENTTHREADED},
            UI::Shell::{IShellLinkW, ShellLink},
        },
    };
    if let Some(parent) = lnk.parent() {
        std::fs::create_dir_all(parent).ok();
    }
    unsafe {
        let _ = CoInitializeEx(None, COINIT_APARTMENTTHREADED);
        let link: IShellLinkW = CoCreateInstance(&ShellLink, None, CLSCTX_INPROC_SERVER).context("Verknüpfung")?;
        link.SetPath(&HSTRING::from(target.as_os_str())).context("Verknüpfung")?;
        link.SetWorkingDirectory(&HSTRING::from(workdir.as_os_str())).context("Verknüpfung")?;
        link.SetDescription(&HSTRING::from(description)).context("Verknüpfung")?;
        link.SetIconLocation(&HSTRING::from(target.as_os_str()), 0).context("Verknüpfung")?;
        let file: IPersistFile = link.cast().context("Verknüpfung")?;
        file.Save(&HSTRING::from(lnk.as_os_str()), true)
            .with_context(|| format!("Verknüpfung {} lässt sich nicht speichern", lnk.display()))?;
    }
    Ok(())
}

// ---- Prozesse ----

/// Startet `exe args` mit Admin-Rechten (Windows fragt per UAC) und wartet. Ergebnis: Exit-Code.
/// Abgelehnte UAC-Abfrage → Fehler.
pub fn run_elevated(exe: &Path, args: &str) -> Result<u32> {
    let verb = wide("runas");
    let file = wide(exe);
    let params = wide(args);
    let mut info: SHELLEXECUTEINFOW = unsafe { std::mem::zeroed() };
    info.cbSize = std::mem::size_of::<SHELLEXECUTEINFOW>() as u32;
    info.fMask = SEE_MASK_NOCLOSEPROCESS | SEE_MASK_NOASYNC;
    info.lpVerb = verb.as_ptr();
    info.lpFile = file.as_ptr();
    info.lpParameters = params.as_ptr();
    info.nShow = SW_HIDE;
    if unsafe { ShellExecuteExW(&mut info) } == 0 || info.hProcess.is_null() {
        bail!("Die Windows-Abfrage wurde abgelehnt.");
    }
    let mut code = 1u32;
    unsafe {
        WaitForSingleObject(info.hProcess, INFINITE);
        GetExitCodeProcess(info.hProcess, &mut code);
        CloseHandle(info.hProcess);
    }
    Ok(code)
}

/// Läuft ein Programm mit diesem Dateinamen gerade (für diesen Nutzer sichtbar)?
pub fn is_running(image: &str) -> bool {
    use std::os::windows::process::CommandExt;
    std::process::Command::new("tasklist")
        .args(["/FI", &format!("IMAGENAME eq {image}"), "/NH", "/FO", "CSV"])
        .creation_flags(0x0800_0000) // CREATE_NO_WINDOW
        .output()
        .map(|o| String::from_utf8_lossy(&o.stdout).to_ascii_lowercase().contains(&format!("\"{}\"", image.to_ascii_lowercase())))
        .unwrap_or(false)
}

/// Startet ein Programm normal (ohne Admin).
pub fn launch(exe: &Path, workdir: &Path) -> Result<()> {
    std::process::Command::new(exe).current_dir(workdir).spawn().context("Start fehlgeschlagen")?;
    Ok(())
}

// ---- Zertifikat ----

/// Steht das Zertifikat (DER) im Stammzertifikat-Speicher des Rechners?
pub fn cert_in_machine_root(der: &[u8]) -> bool {
    unsafe {
        let store = CertOpenStore(
            CERT_STORE_PROV_SYSTEM_W,
            0,
            0,
            CERT_SYSTEM_STORE_LOCAL_MACHINE | CERT_STORE_READONLY_FLAG,
            wide("ROOT").as_ptr().cast(),
        );
        if store.is_null() {
            return false;
        }
        let ctx = CertCreateCertificateContext(X509_ASN_ENCODING | PKCS_7_ASN_ENCODING, der.as_ptr(), der.len() as u32);
        let mut found = false;
        if !ctx.is_null() {
            let hit = CertFindCertificateInStore(store, X509_ASN_ENCODING | PKCS_7_ASN_ENCODING, 0, CERT_FIND_EXISTING, ctx.cast(), std::ptr::null());
            if !hit.is_null() {
                found = true;
                CertFreeCertificateContext(hit);
            }
            CertFreeCertificateContext(ctx);
        }
        CertCloseStore(store, 0);
        found
    }
}

/// Trägt das Zertifikat (DER) in den Stammzertifikat-Speicher des Rechners ein (braucht Admin-Rechte).
pub fn add_cert_to_machine_root(der: &[u8]) -> Result<()> {
    unsafe {
        let store = CertOpenStore(CERT_STORE_PROV_SYSTEM_W, 0, 0, CERT_SYSTEM_STORE_LOCAL_MACHINE, wide("ROOT").as_ptr().cast());
        if store.is_null() {
            bail!("Zertifikatsspeicher lässt sich nicht öffnen");
        }
        let ok = CertAddEncodedCertificateToStore(
            store,
            X509_ASN_ENCODING | PKCS_7_ASN_ENCODING,
            der.as_ptr(),
            der.len() as u32,
            CERT_STORE_ADD_REPLACE_EXISTING,
            std::ptr::null_mut(),
        );
        CertCloseStore(store, 0);
        if ok == 0 {
            bail!("Zertifikat lässt sich nicht eintragen");
        }
    }
    Ok(())
}
