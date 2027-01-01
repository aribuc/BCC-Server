//! BCC certificate (always set up along) and BCC-Sync (downloaded from the NAS and installed if wanted).

use std::path::{Path, PathBuf};

use anyhow::{bail, Context, Result};

/// Root certificate of the first BCC server, its content pinned with SHA-256. Empty in the setup for everybody
/// (platform/deploy/for-everyone.sh): then there is neither a certificate to set up nor a server with BCC-Sync.
pub const CA_PEM: &[u8] = include_bytes!("../assets/bcc_root.crt");
pub const CA_SHA256: &str = "5cfaf157999f3358c68004628f673a63ed39bbd5453c8f6c08decdc457be6c64";
const SERVER: &str = "https://192.168.178.89";
const SYNC_UNINSTALL_KEY: &str = r"Software\Microsoft\Windows\CurrentVersion\Uninstall\BCC-Sync";
const MAX_SETUP: u64 = 300 << 20;

pub fn sha256_hex(data: &[u8]) -> String {
    use sha2::Digest;
    sha2::Sha256::digest(data).iter().map(|b| format!("{b:02x}")).collect()
}

/// DER bytes from the PEM file.
pub fn ca_der() -> Result<Vec<u8>> {
    use base64::Engine;
    let text = std::str::from_utf8(CA_PEM).context("Certificate")?;
    let body: String = text
        .lines()
        .skip_while(|l| !l.starts_with("-----BEGIN CERTIFICATE"))
        .skip(1)
        .take_while(|l| !l.starts_with("-----END"))
        .collect();
    base64::engine::general_purpose::STANDARD.decode(body.trim()).context("Certificate")
}

/// Download path and SHA-256 from `windows.json` ({"version","sha256","url"}); only paths on our own server.
pub fn parse_manifest(json: &str) -> Result<(String, String)> {
    let v: serde_json::Value = serde_json::from_str(json).context("The answer of the server is not valid")?;
    let url = v["url"].as_str().unwrap_or("");
    let sha = v["sha256"].as_str().unwrap_or("").to_ascii_lowercase();
    let path_ok = url.starts_with('/')
        && !url.starts_with("//")
        && !url.contains("..")
        && !url.contains(['\\', ':', '?', '#']);
    if !path_ok || sha.len() != 64 || !sha.bytes().all(|b| b.is_ascii_hexdigit()) {
        bail!("The answer of the server is not valid");
    }
    Ok((url.to_string(), sha))
}

pub fn check_sha(data: &[u8], want: &str) -> Result<()> {
    if sha256_hex(data) != want.to_ascii_lowercase() {
        bail!("The downloaded BCC-Sync file is damaged (the checksum does not fit).");
    }
    Ok(())
}

// ---- certificate ----

/// Does the certificate still have to be set up?
pub fn ca_missing() -> bool {
    ca_der().map(|der| !crate::win::cert_in_machine_root(&der)).unwrap_or(true)
}

/// Runs with admin rights (`--admin-cert`): certificate into the machine store + Firefox policy,
/// exactly like the BCC-Sync setup. Exit code 0 = good.
pub fn admin_install_ca() -> i32 {
    // No file in between: the built-in, checked certificate goes straight into the store.
    if sha256_hex(CA_PEM) != CA_SHA256 {
        return 3;
    }
    let Ok(der) = ca_der() else { return 4 };
    if crate::win::add_cert_to_machine_root(&der).is_err() {
        return 5;
    }
    let _ = crate::win::hklm_set_dword(r"Software\Policies\Mozilla\Firefox\Certificates", "ImportEnterpriseRoots", 1);
    0
}

/// Sets up the certificate (one Windows prompt) if it is missing.
pub fn ensure_ca(setup_exe: &Path) -> Result<()> {
    if CA_PEM.is_empty() || !ca_missing() {
        return Ok(());
    }
    let code = crate::win::run_elevated(setup_exe, "--admin-cert")?;
    if code != 0 {
        bail!("The BCC certificate could not be set up (error {code}).");
    }
    Ok(())
}

// ---- BCC-Sync ----

pub fn sync_installed() -> bool {
    crate::win::hklm_exists(SYNC_UNINSTALL_KEY)
}

fn agent() -> Result<ureq::Agent> {
    use std::sync::Arc;
    use ureq::tls::{PemItem, RootCerts, TlsConfig};
    let certs: Vec<_> = ureq::tls::parse_pem(CA_PEM)
        .filter_map(|i| match i {
            Ok(PemItem::Certificate(c)) => Some(c),
            _ => None,
        })
        .collect();
    let tls = TlsConfig::builder().root_certs(RootCerts::Specific(Arc::new(certs))).build();
    Ok(ureq::Agent::config_builder()
        .user_agent("MediaSorter-Setup")
        .timeout_connect(Some(std::time::Duration::from_secs(6)))
        .timeout_per_read(Some(std::time::Duration::from_secs(30)))
        .max_redirects(0)
        .tls_config(tls)
        .build()
        .into())
}

const OFFLINE: &str = "The server cannot be reached – only at home in the Wi-Fi, or with the VPN of the BCC app switched on.";

/// Downloads the BCC-Sync setup from the NAS, checks the checksum and stores it in the temp folder.
pub fn download_sync(mut progress: impl FnMut(f32)) -> Result<PathBuf> {
    use std::io::Read;
    let agent = agent()?;
    let json = agent
        .get(format!("{SERVER}/updates/windows.json"))
        .call()
        .context(OFFLINE)?
        .body_mut()
        .read_to_string()
        .context(OFFLINE)?;
    let (path, sha) = parse_manifest(&json)?;
    let mut resp = agent.get(format!("{SERVER}{path}")).call().context(OFFLINE)?;
    let total = resp.body().content_length().unwrap_or(0).max(1);
    let mut data = Vec::new();
    let mut reader = resp.body_mut().with_config().limit(MAX_SETUP).reader();
    let mut buf = vec![0u8; 256 << 10];
    loop {
        let n = reader.read(&mut buf).context(OFFLINE)?;
        if n == 0 {
            break;
        }
        data.extend_from_slice(&buf[..n]);
        progress((data.len() as f32 / total as f32).min(1.0));
    }
    check_sha(&data, &sha)?;
    let file = std::env::temp_dir().join("bcc-sync-setup.exe");
    std::fs::write(&file, &data).context("The BCC-Sync setup cannot be saved")?;
    Ok(file)
}

/// Installs BCC-Sync silently (one Windows prompt); this also sets up the certificate.
pub fn install_sync(setup: &Path) -> Result<()> {
    let code = crate::win::run_elevated(setup, "/S");
    let _ = std::fs::remove_file(setup);
    match code? {
        0 => Ok(()),
        c => bail!("BCC-Sync could not be installed (error {c})."),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ca_is_the_pinned_bcc_root() {
        if CA_PEM.is_empty() {
            return;
        }
        assert_eq!(sha256_hex(CA_PEM), CA_SHA256);
        let der = ca_der().unwrap();
        assert_eq!(der[0], 0x30, "DER beginnt mit SEQUENCE");
        assert!(der.len() > 300 && der.len() < 2000, "{}", der.len());
    }

    #[test]
    fn manifest_only_own_server_paths() {
        let sha = "a".repeat(64);
        let ok = format!(r#"{{"version":"1.2","sha256":"{sha}","url":"/bcc-sync-setup.exe"}}"#);
        assert_eq!(parse_manifest(&ok).unwrap(), ("/bcc-sync-setup.exe".to_string(), sha.clone()));
        for bad in [
            format!(r#"{{"sha256":"{sha}","url":"https://evil.example/x.exe"}}"#),
            format!(r#"{{"sha256":"{sha}","url":"//evil.example/x.exe"}}"#),
            format!(r#"{{"sha256":"{sha}","url":"/../x.exe"}}"#),
            r#"{"sha256":"zz","url":"/bcc-sync-setup.exe"}"#.to_string(),
            r#"{"url":"/bcc-sync-setup.exe"}"#.to_string(),
            "kein json".to_string(),
        ] {
            assert!(parse_manifest(&bad).is_err(), "{bad}");
        }
    }

    #[test]
    fn sha_mismatch_is_rejected() {
        let want = sha256_hex(b"setup");
        assert!(check_sha(b"setup", &want).is_ok());
        assert!(check_sha(b"setup", &want.to_uppercase()).is_ok());
        assert!(check_sha(b"setupX", &want).is_err());
    }
}
