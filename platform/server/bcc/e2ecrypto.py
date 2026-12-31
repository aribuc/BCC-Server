"""The end-to-end format of the store, server side - used by the test vectors (tests/vectors) only.

It was written for the one-time changeover of the old plaintext folders (2026-11, code removed since).

The server never holds a space key: it encrypts old plaintext files with a fresh file key and wraps that key
with the PUBLIC part of the space key (fkwrap_kind "pub"). Only devices with the space key can open it again.
Format = server/tests/vectors/store.json (same as the apps, the website and BCC-Sync).
"""
import base64
import hashlib
import hmac
import os

from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.kdf.hkdf import HKDF
from cryptography.hazmat.primitives.serialization import Encoding, PublicFormat

INFO_FK_PUB = "bcc-fk-pub-v1"


def b64(b: bytes) -> str:
    return base64.urlsafe_b64encode(b).rstrip(b"=").decode()


def unb64(s: str) -> bytes:
    return base64.urlsafe_b64decode(s + "=" * (-len(s) % 4))


def hkdf(ikm: bytes, info: str) -> bytes:
    return HKDF(hashes.SHA256(), 32, bytes(32), info.encode()).derive(ikm)


def new_id() -> str:
    return b64(os.urandom(16))


def seal(key: bytes, plain: bytes, aad: str, nonce: bytes | None = None) -> bytes:
    nonce = nonce or os.urandom(12)
    return nonce + AESGCM(key).encrypt(nonce, plain, aad.encode())


def open_(key: bytes, sealed: bytes, aad: str) -> bytes:
    return AESGCM(key).decrypt(sealed[:12], sealed[12:], aad.encode())


def _pub(raw: bytes) -> ec.EllipticCurvePublicKey:
    return ec.EllipticCurvePublicKey.from_encoded_point(ec.SECP256R1(), raw)   # checks the point is on the curve


def ecies_wrap(recipient_pub_b64: str, key: bytes, info: str, aad: str) -> str:
    eph = ec.generate_private_key(ec.SECP256R1())
    kek = hkdf(eph.exchange(ec.ECDH(), _pub(unb64(recipient_pub_b64))), info)
    return b64(eph.public_key().public_bytes(Encoding.X962, PublicFormat.UncompressedPoint) + seal(kek, key, aad))


def ecies_unwrap(d: bytes, wrapped_b64: str, info: str, aad: str) -> bytes:
    """Only for tests: opens what ecies_wrap made (needs the private space key, which the server never has)."""
    raw = unb64(wrapped_b64)
    priv = ec.derive_private_key(int.from_bytes(d, "big"), ec.SECP256R1())
    return open_(hkdf(priv.exchange(ec.ECDH(), _pub(raw[:65])), info), raw[65:], aad)


def fp(fp_key: bytes, sha: bytes) -> str:
    return hmac.new(fp_key, sha, hashlib.sha256).hexdigest()
