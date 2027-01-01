//! SRP-6a client: proves the PIN to the server without sending it (platform/server/bcc/srp.py,
//! vectors server/tests/vectors/srp.json, same as BCC-Sync windows/Srp.cs).
//! RFC 5054 3072-bit group, g = 5, SHA-256, numbers padded to 384 bytes,
//! x = PBKDF2-HMAC-SHA256(pin, salt || name, iter, 32).

use anyhow::{bail, Result};
use num_bigint::BigUint;
use sha2::{Digest, Sha256};

const N_HEX: &str = "FFFFFFFFFFFFFFFFC90FDAA22168C234C4C6628B80DC1CD129024E088A67CC74020BBEA63B139B22514A08798E3404DDEF9519B3CD3A431B302B0A6DF25F14374FE1356D6D51C245E485B576625E7EC6F44C42E9A637ED6B0BFF5CB6F406B7EDEE386BFB5A899FA5AE9F24117C4B1FE649286651ECE45B3DC2007CB8A163BF0598DA48361C55D39A69163FA8FD24CF5F83655D23DCA3AD961C62F356208552BB9ED529077096966D670C354E4ABC9804F1746C08CA18217C32905E462E36CE3BE39E772C180E86039B2783A2EC07A28FB5C55DF06F4C52C9DE2BCBF6955817183995497CEA956AE515D2261898FA051015728E5A8AAAC42DAD33170D04507A33A85521ABDF1CBA64ECFB850458DBEF0A8AEA71575D060C7DB3970F85A6E1E4C7ABF5AE8CDB0933D71E8C94E04A25619DCEE3D2261AD2EE6BF12FFA06D98A0864D87602733EC86A64521F2B18177B200CBBE117577A615D6C770988C0BAD946E208E24FA074E5AB3143DB5BFCE0FD108E4B82D120A93AD2CAFFFFFFFFFFFFFFFF";
const N_BYTES: usize = 384;
pub const ITER: u32 = 210_000;

pub fn n() -> BigUint {
    BigUint::parse_bytes(N_HEX.as_bytes(), 16).unwrap_or_default()
}

fn g() -> BigUint {
    BigUint::from(5u32)
}

pub fn pad(v: &BigUint) -> Vec<u8> {
    let b = v.to_bytes_be();
    let mut out = vec![0u8; N_BYTES.saturating_sub(b.len())];
    out.extend_from_slice(&b);
    out
}

fn h(parts: &[&[u8]]) -> [u8; 32] {
    let mut d = Sha256::new();
    for p in parts {
        d.update(p);
    }
    d.finalize().into()
}

fn big(b: &[u8]) -> BigUint {
    BigUint::from_bytes_be(b)
}

pub fn k() -> BigUint {
    big(&h(&[&pad(&n()), &pad(&g())]))
}

pub fn x(name: &str, pin: &str, salt: &[u8], iter: u32) -> BigUint {
    let mut s = salt.to_vec();
    s.extend_from_slice(name.as_bytes());
    let mut out = [0u8; 32];
    pbkdf2::pbkdf2_hmac::<Sha256>(pin.as_bytes(), &s, iter, &mut out);
    big(&out)
}

pub struct Proof {
    pub a_pub: BigUint,
    pub m1: [u8; 32],
    pub key: [u8; 32],
}

/// Client side of one login; `a` only for tests.
pub fn make(name: &str, pin: &str, salt: &[u8], iter: u32, b_pub: &BigUint, a: Option<BigUint>) -> Result<Proof> {
    let n = n();
    if (b_pub % &n) == BigUint::default() {
        bail!("The answer of the server is not valid");
    }
    let a = match a {
        Some(a) => a,
        None => big(&crate::e2e::random::<32>()),
    };
    let a_pub = g().modpow(&a, &n);
    let u = big(&h(&[&pad(&a_pub), &pad(b_pub)]));
    if u == BigUint::default() {
        bail!("The answer of the server is not valid");
    }
    let x = x(name, pin, salt, iter);
    let kgx = (k() * g().modpow(&x, &n)) % &n;
    let base = ((b_pub % &n) + &n - kgx) % &n;
    let s = base.modpow(&(a + u * x), &n);
    let key = h(&[&pad(&s)]);
    let m1 = h(&[&pad(&a_pub), &pad(b_pub), &key]);
    Ok(Proof { a_pub, m1, key })
}

pub fn check_m2(p: &Proof, m2: &[u8]) -> bool {
    let want = h(&[&pad(&p.a_pub), &p.m1, &p.key]);
    m2.len() == 32 && crate::e2e::ct_eq(m2, &want)
}

/// Verifier for the PIN just typed (POST /api/auth/srp/register).
pub fn registration(name: &str, pin: &str) -> serde_json::Value {
    let salt = crate::e2e::random::<16>();
    let v = g().modpow(&x(name, pin, &salt, ITER), &n());
    serde_json::json!({"salt": crate::e2e::b64(&salt), "iter": ITER, "v": crate::e2e::b64(&pad(&v))})
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::e2e::unb64;

    fn hex(s: &str) -> BigUint {
        BigUint::parse_bytes(s.as_bytes(), 16).unwrap()
    }

    #[test]
    fn vectors() {
        let path = crate::e2e::vectors_dir().join("srp.json");
        let d: serde_json::Value = serde_json::from_slice(&std::fs::read(path).unwrap()).unwrap();
        assert_eq!(hex(d["N"].as_str().unwrap()), n());
        for c in d["cases"].as_array().unwrap() {
            let s = |k: &str| c[k].as_str().unwrap().to_string();
            let salt = unb64(&s("salt")).unwrap();
            let iter = c["iter"].as_u64().unwrap() as u32;
            assert_eq!(x(&s("name"), &s("pin"), &salt, iter), hex(&s("x")));
            assert_eq!(k(), hex(&s("k")));
            let p = make(&s("name"), &s("pin"), &salt, iter, &hex(&s("B")), Some(hex(&s("a")))).unwrap();
            assert_eq!(p.a_pub, hex(&s("A")));
            assert_eq!(crate::e2e::b64(&p.key), s("K"));
            assert_eq!(crate::e2e::b64(&p.m1), s("M1"));
            assert!(check_m2(&p, &unb64(&s("M2")).unwrap()));
        }
    }

    #[test]
    fn rejects_zero_b() {
        assert!(make("a", "1", b"s", 1, &n(), None).is_err());
    }
}
