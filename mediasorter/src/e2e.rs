//! End-to-end encryption of the BCC store, same format as the apps (E2e.kt), the NAS website (crypto.ts) and
//! BCC-Sync (E2e.cs): P-256 ECDH, AES-256-GCM, HKDF-SHA256, base64url without padding,
//! AES-GCM = nonce(12) || ct+tag, ECIES = ephemeral public key (65) || nonce || ct+tag.
//! Reference vectors: bcc-platform/server/tests/vectors/store.json.

use aes_gcm::aead::{Aead, KeyInit, Payload};
use aes_gcm::{Aes256Gcm, Nonce};
use anyhow::{anyhow, bail, Result};
use base64::engine::general_purpose::URL_SAFE_NO_PAD;
use base64::Engine;
use hmac::{Hmac, Mac};
use p256::elliptic_curve::sec1::ToEncodedPoint;
use p256::{PublicKey, SecretKey};
use rand_core::{OsRng, RngCore};
use sha2::{Digest, Sha256};

pub const CHUNK: usize = 4 * 1024 * 1024;
pub const INFO_SPACE: &str = "bcc-space-wrap-v1";
pub const INFO_PAIR: &str = "bcc-pair-v1";
pub const INFO_FK_PUB: &str = "bcc-fk-pub-v1";
const BAD: &str = "Daten passen nicht zum Schlüssel";

pub fn random<const N: usize>() -> [u8; N] {
    let mut b = [0u8; N];
    OsRng.fill_bytes(&mut b);
    b
}

pub fn new_key() -> [u8; 32] {
    random::<32>()
}

pub fn new_id() -> String {
    b64(&random::<16>())
}

pub fn b64(b: &[u8]) -> String {
    URL_SAFE_NO_PAD.encode(b)
}

pub fn unb64(s: &str) -> Result<Vec<u8>> {
    let t: String = s.trim_end_matches('=').replace('+', "-").replace('/', "_");
    URL_SAFE_NO_PAD.decode(t).map_err(|_| anyhow!("Ungültige Daten vom Server"))
}

pub fn hex(b: &[u8]) -> String {
    b.iter().map(|x| format!("{x:02x}")).collect()
}

pub fn unhex(h: &str) -> Result<Vec<u8>> {
    if !h.len().is_multiple_of(2) {
        bail!("ungültige Hex-Zahl");
    }
    (0..h.len())
        .step_by(2)
        .map(|i| u8::from_str_radix(&h[i..i + 2], 16).map_err(|_| anyhow!("ungültige Hex-Zahl")))
        .collect()
}

pub fn ct_eq(a: &[u8], b: &[u8]) -> bool {
    a.len() == b.len() && a.iter().zip(b).fold(0u8, |d, (x, y)| d | (x ^ y)) == 0
}

pub fn sha256(b: &[u8]) -> [u8; 32] {
    Sha256::digest(b).into()
}

// ------------------------------------------------------------------ AES-GCM

fn gcm(key: &[u8]) -> Result<Aes256Gcm> {
    if key.len() != 32 {
        bail!("ungültiger Schlüssel");
    }
    Aes256Gcm::new_from_slice(key).map_err(|_| anyhow!("ungültiger Schlüssel"))
}

fn enc(key: &[u8], nonce: &[u8; 12], aad: &[u8], plain: &[u8]) -> Result<Vec<u8>> {
    gcm(key)?.encrypt(Nonce::from_slice(nonce), Payload { msg: plain, aad }).map_err(|_| anyhow!(BAD))
}

fn dec(key: &[u8], nonce: &[u8], aad: &[u8], ct: &[u8]) -> Result<Vec<u8>> {
    if nonce.len() != 12 || ct.len() < 16 {
        bail!(BAD);
    }
    gcm(key)?.decrypt(Nonce::from_slice(nonce), Payload { msg: ct, aad }).map_err(|_| anyhow!(BAD))
}

pub fn seal_raw(key: &[u8], plain: &[u8], aad: &str, nonce: Option<[u8; 12]>) -> Result<Vec<u8>> {
    let nonce = nonce.unwrap_or_else(random::<12>);
    let mut out = nonce.to_vec();
    out.extend(enc(key, &nonce, aad.as_bytes(), plain)?);
    Ok(out)
}

pub fn seal(key: &[u8], plain: &[u8], aad: &str) -> Result<String> {
    Ok(b64(&seal_raw(key, plain, aad, None)?))
}

/// Fails when the key is wrong or the data was changed.
pub fn open_raw(key: &[u8], raw: &[u8], aad: &str) -> Result<Vec<u8>> {
    if raw.len() <= 28 {
        bail!(BAD);
    }
    dec(key, &raw[..12], aad.as_bytes(), &raw[12..])
}

pub fn open(key: &[u8], sealed: &str, aad: &str) -> Result<Vec<u8>> {
    open_raw(key, &unb64(sealed)?, aad)
}

// ------------------------------------------------------------------ KDFs

pub fn hmac(key: &[u8], data: &[u8]) -> [u8; 32] {
    let mut m = <Hmac<Sha256> as Mac>::new_from_slice(key).expect("HMAC nimmt jede Schlüssellänge");
    m.update(data);
    m.finalize().into_bytes().into()
}

/// HKDF-SHA256 with 32 zero bytes as salt, 32 bytes out.
pub fn hkdf(ikm: &[u8], info: &str) -> [u8; 32] {
    let prk = hmac(&[0u8; 32], ikm);
    let mut t = info.as_bytes().to_vec();
    t.push(1);
    hmac(&prk, &t)
}

// ------------------------------------------------------------------ P-256

fn secret(d: &[u8]) -> Result<SecretKey> {
    if d.len() != 32 {
        bail!("ungültiger Schlüssel");
    }
    SecretKey::from_slice(d).map_err(|_| anyhow!("ungültiger Schlüssel"))
}

/// Public key (0x04 || X || Y) of a private scalar d.
pub fn public_from_scalar(d: &[u8]) -> Result<Vec<u8>> {
    Ok(secret(d)?.public_key().to_encoded_point(false).as_bytes().to_vec())
}

pub fn ecdh(d: &[u8], pub_raw: &[u8]) -> Result<[u8; 32]> {
    if pub_raw.len() != 65 || pub_raw[0] != 4 {
        bail!("kein P-256-Schlüssel");
    }
    let p = PublicKey::from_sec1_bytes(pub_raw).map_err(|_| anyhow!("kein P-256-Schlüssel"))?;
    let shared = p256::ecdh::diffie_hellman(secret(d)?.to_nonzero_scalar(), p.as_affine());
    let mut out = [0u8; 32];
    out.copy_from_slice(shared.raw_secret_bytes());
    Ok(out)
}

pub fn new_scalar() -> [u8; 32] {
    loop {
        let d = random::<32>();
        if secret(&d).is_ok() {
            return d;
        }
    }
}

/// The private scalar inside a PKCS#8 P-256 key (as made by WebCrypto / Android).
pub fn scalar_from_pkcs8(der: &[u8]) -> Result<[u8; 32]> {
    for i in 0..der.len().saturating_sub(36) {
        if der[i..i + 5] == [0x02, 0x01, 0x01, 0x04, 0x20] {
            let mut d = [0u8; 32];
            d.copy_from_slice(&der[i + 5..i + 37]);
            secret(&d)?;
            return Ok(d);
        }
    }
    bail!("Schlüssel-Format unbekannt")
}

/// PKCS#8 of a scalar, the same bytes WebCrypto exports (with public key).
pub fn pkcs8_from_scalar(d: &[u8]) -> Result<Vec<u8>> {
    let mut out = unhex("308187020100301306072a8648ce3d020106082a8648ce3d030107046d306b0201010420")?;
    out.extend_from_slice(d);
    out.extend(unhex("a144034200")?);
    out.extend(public_from_scalar(d)?);
    Ok(out)
}

/// Wraps a key for the owner of `recipient` (raw public key).
pub fn ecies_wrap(recipient: &[u8], key: &[u8], info: &str, aad: &str) -> Result<String> {
    let eph = new_scalar();
    let kek = hkdf(&ecdh(&eph, recipient)?, info);
    let mut out = public_from_scalar(&eph)?;
    out.extend(seal_raw(&kek, key, aad, None)?);
    Ok(b64(&out))
}

pub fn ecies_unwrap(d: &[u8], wrapped: &str, info: &str, aad: &str) -> Result<Vec<u8>> {
    let raw = unb64(wrapped)?;
    if raw.len() <= 65 + 28 {
        bail!(BAD);
    }
    let kek = hkdf(&ecdh(d, &raw[..65])?, info);
    open_raw(&kek, &raw[65..], aad)
}

// ------------------------------------------------------------------ file content

pub fn chunks_for(size: u64) -> u64 {
    size.div_ceil(CHUNK as u64)
}

pub fn round_size(size: u64) -> u64 {
    size.div_ceil(4096) * 4096
}

fn chunk_nonce(prefix: &[u8], n: u32) -> Result<[u8; 12]> {
    if prefix.len() != 8 {
        bail!(BAD);
    }
    let mut b = [0u8; 12];
    b[..8].copy_from_slice(prefix);
    b[8..].copy_from_slice(&n.to_be_bytes());
    Ok(b)
}

fn chunk_aad(id: &str, n: u32, last: bool) -> String {
    format!("chunk:{id}:{n}:{}", u8::from(last))
}

/// Encrypted chunk without nonce (it follows from the file's prefix and n).
pub fn chunk_seal(fk: &[u8], prefix: &[u8], id: &str, n: u32, last: bool, plain: &[u8]) -> Result<Vec<u8>> {
    enc(fk, &chunk_nonce(prefix, n)?, chunk_aad(id, n, last).as_bytes(), plain)
}

pub fn chunk_open(fk: &[u8], prefix: &[u8], id: &str, n: u32, last: bool, sealed: &[u8]) -> Result<Vec<u8>> {
    dec(fk, &chunk_nonce(prefix, n)?, chunk_aad(id, n, last).as_bytes(), sealed)
}

/// Content fingerprint inside a space.
pub fn fp(fp_key: &[u8], sha: &[u8]) -> String {
    hex(&hmac(fp_key, sha))
}

// ------------------------------------------------------------------ recovery code (same as the apps)

const CODE_ALPHABET: &str = "0123456789ABCDEFGHJKMNPQRSTVWXYZ";

pub fn normalize_code(input: &str) -> String {
    input
        .to_uppercase()
        .chars()
        .filter(|c| c.is_ascii_alphanumeric())
        .map(|c| match c {
            'O' => '0',
            'I' | 'L' => '1',
            'U' => 'V',
            c => c,
        })
        .collect()
}

pub fn valid_code(c: &str) -> bool {
    c.len() == 24 && c.chars().all(|ch| CODE_ALPHABET.contains(ch))
}

/// Key of one space (own:<person> or family), derived like SpaceKey in the apps.
#[derive(Clone)]
pub struct SpaceKey {
    pub id: String,
    pub d: [u8; 32],
    pub kw: [u8; 32],
    pub nk: [u8; 32],
    pub fp_key: [u8; 32],
}

impl SpaceKey {
    pub fn new(id: &str, d: &[u8]) -> Result<Self> {
        if d.len() != 32 {
            bail!("ungültiger Schlüssel");
        }
        let mut dd = [0u8; 32];
        dd.copy_from_slice(d);
        Ok(Self {
            id: id.to_string(),
            d: dd,
            kw: hkdf(d, "bcc-fk-wrap-v1"),
            nk: hkdf(d, "bcc-rk-meta-v1"),
            fp_key: hkdf(d, "bcc-rk-fp-v1"),
        })
    }

    pub fn unwrap(id: &str, wrapped: &str, person_d: &[u8]) -> Result<Self> {
        Self::new(id, &ecies_unwrap(person_d, wrapped, INFO_SPACE, &format!("space:{id}"))?)
    }

    pub fn wrap_fk(&self, node_id: &str, fk: &[u8]) -> Result<String> {
        seal(&self.kw, fk, &format!("node:{node_id}"))
    }

    /// kind "pub" = wrapped by the server during the changeover.
    pub fn unwrap_fk(&self, node_id: &str, wrapped: &str, kind: &str) -> Result<Vec<u8>> {
        let aad = format!("node:{node_id}");
        if kind == "pub" {
            ecies_unwrap(&self.d, wrapped, INFO_FK_PUB, &aad)
        } else {
            open(&self.kw, wrapped, &aad)
        }
    }
}

/// bcc-platform/server/tests/vectors (shared crypto test vectors), next to this project.
#[cfg(test)]
pub fn vectors_dir() -> std::path::PathBuf {
    std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("../../bcc-platform/server/tests/vectors")
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::Value;

    fn v() -> Value {
        serde_json::from_slice(&std::fs::read(vectors_dir().join("store.json")).unwrap()).unwrap()
    }

    fn s(d: &Value, a: &str, b: &str) -> String {
        d[a][b].as_str().unwrap().to_string()
    }

    fn u(x: &str) -> Vec<u8> {
        unb64(x).unwrap()
    }

    #[test]
    fn pkcs8_and_space() {
        let d = v();
        let person = scalar_from_pkcs8(&u(&s(&d, "person", "pkcs8"))).unwrap();
        assert_eq!(b64(&person), s(&d, "person", "d"));
        assert_eq!(b64(&pkcs8_from_scalar(&person).unwrap()), s(&d, "person", "pkcs8"));
        assert_eq!(b64(&public_from_scalar(&person).unwrap()), s(&d, "person", "pub"));
        let sk = SpaceKey::unwrap(&s(&d, "space", "id"), &s(&d, "space", "wrap"), &person).unwrap();
        assert_eq!(b64(&sk.d), s(&d, "space", "d"));
        assert_eq!(b64(&sk.kw), s(&d, "space", "kw"));
        assert_eq!(b64(&sk.nk), s(&d, "space", "nk"));
        assert_eq!(b64(&sk.fp_key), s(&d, "space", "fp_key"));
    }

    #[test]
    fn file_key_meta_fp() {
        let d = v();
        let sk = SpaceKey::new(&s(&d, "space", "id"), &u(&s(&d, "space", "d"))).unwrap();
        let id = s(&d, "node", "id");
        let fk = u(&s(&d, "node", "fk"));
        assert_eq!(sk.unwrap_fk(&id, &s(&d, "node", "fkwrap_rk"), "rk").unwrap(), fk);
        assert_eq!(sk.unwrap_fk(&id, &s(&d, "node", "fkwrap_pub"), "pub").unwrap(), fk);
        let meta = open(&fk, &s(&d, "node", "meta"), &format!("meta:{id}")).unwrap();
        assert_eq!(String::from_utf8(meta).unwrap(), s(&d, "node", "meta_plain"));
        assert_eq!(fp(&sk.fp_key, &unhex(&s(&d, "node", "sha256")).unwrap()), s(&d, "node", "fp"));
        let size = d["node"]["size"].as_u64().unwrap();
        assert_eq!(chunks_for(size), d["node"]["chunks"].as_u64().unwrap());
        assert_eq!(round_size(size), d["node"]["size_rounded"].as_u64().unwrap());
        assert_eq!(sk.unwrap_fk(&id, &sk.wrap_fk(&id, &fk).unwrap(), "rk").unwrap(), fk);
        assert!(sk.unwrap_fk("otherAAAAAAAAAAAAAA", &s(&d, "node", "fkwrap_rk"), "rk").is_err());
    }

    #[test]
    fn chunks_and_thumb() {
        let d = v();
        let size = d["node"]["size"].as_u64().unwrap() as usize;
        let content: Vec<u8> = b"BCC-E2E-".iter().cycle().take(size).copied().collect();
        assert_eq!(hex(&sha256(&content)), s(&d, "node", "sha256"));
        let fk = u(&s(&d, "node", "fk"));
        let prefix = u(&s(&d, "node", "prefix"));
        let id = s(&d, "node", "id");
        let c0 = chunk_seal(&fk, &prefix, &id, 0, false, &content[..CHUNK]).unwrap();
        assert_eq!(hex(&sha256(&c0)), s(&d, "node", "chunk0_sha256"));
        let tail = &content[2 * CHUNK..];
        let c2 = u(&s(&d, "node", "chunk2"));
        assert_eq!(chunk_open(&fk, &prefix, &id, 2, true, &c2).unwrap(), tail);
        assert_eq!(b64(&chunk_seal(&fk, &prefix, &id, 2, true, tail).unwrap()), s(&d, "node", "chunk2"));
        assert!(chunk_open(&fk, &prefix, &id, 2, false, &c2).is_err());
        let thumb = open_raw(&fk, &u(&s(&d, "node", "thumb")), &format!("thumb:{id}:256")).unwrap();
        assert_eq!(hex(&thumb), format!("ffd8{}ffd9", hex(b"thumb")));
    }

    #[test]
    fn pairing_album_ecies() {
        let d = v();
        let mk = ecies_unwrap(
            &u(&s(&d, "pair", "device_d")),
            &s(&d, "pair", "wrap"),
            INFO_PAIR,
            &format!("pair:{}", s(&d, "pair", "code")),
        )
        .unwrap();
        assert_eq!(b64(&mk), s(&d, "pair", "mk"));
        let name = open(&u(&s(&d, "space", "nk")), &s(&d, "album", "meta"), &format!("album:{}", s(&d, "album", "id"))).unwrap();
        assert_eq!(String::from_utf8(name).unwrap(), s(&d, "album", "name"));
        let k = new_scalar();
        let w = ecies_wrap(&public_from_scalar(&k).unwrap(), &mk, INFO_PAIR, "pair:X").unwrap();
        assert_eq!(ecies_unwrap(&k, &w, INFO_PAIR, "pair:X").unwrap(), mk);
        assert!(ecies_unwrap(&k, &w, INFO_PAIR, "pair:Y").is_err());
        let mut bad = public_from_scalar(&k).unwrap();
        bad[40] ^= 1;
        assert!(ecdh(&k, &bad).is_err());
    }

    #[test]
    fn recovery_code() {
        assert_eq!(normalize_code("abcd-efgh ijkl-mnop qrst-uvwx"), "ABCDEFGH1JK1MN0PQRSTVVWX");
        assert!(valid_code(&normalize_code("abcd-efgh ijkl-mnop qrst-uvwx")));
        assert!(!valid_code("ABC"));
    }
}
