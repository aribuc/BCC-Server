"""Reference vectors for the end-to-end store format (apps on Android, web and Windows must all pass them).

Run:  python server/tests/vectors/make_store_vectors.py   (needs the `cryptography` package; only for regenerating)
Format: see platform/docs/verschluesselung.md, table "Formate".
"""
import base64
import hashlib
import hmac
import json
import os

from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.kdf.hkdf import HKDF
from cryptography.hazmat.primitives.serialization import Encoding, NoEncryption, PrivateFormat, PublicFormat

CHUNK = 4 * 1024 * 1024


def b64(b: bytes) -> str:
    return base64.urlsafe_b64encode(b).rstrip(b"=").decode()


def hkdf(ikm: bytes, info: str) -> bytes:
    return HKDF(hashes.SHA256(), 32, bytes(32), info.encode()).derive(ikm)


def key_from_scalar(d: int) -> ec.EllipticCurvePrivateKey:
    return ec.derive_private_key(d, ec.SECP256R1())


def raw_pub(k) -> bytes:
    return k.public_key().public_bytes(Encoding.X962, PublicFormat.UncompressedPoint)


def scalar(k) -> bytes:
    return k.private_numbers().private_value.to_bytes(32, "big")


def seal(key: bytes, plain: bytes, aad: str, nonce: bytes) -> bytes:
    return nonce + AESGCM(key).encrypt(nonce, plain, aad.encode())


def ecies(recipient_pub, key: bytes, info: str, aad: str, eph, nonce: bytes) -> bytes:
    kek = hkdf(eph.exchange(ec.ECDH(), recipient_pub), info)
    return raw_pub(eph) + seal(kek, key, aad, nonce)


def chunk(fk: bytes, prefix: bytes, nid: str, n: int, last: bool, plain: bytes) -> bytes:
    nonce = prefix + n.to_bytes(4, "big")
    return AESGCM(fk).encrypt(nonce, plain, f"chunk:{nid}:{n}:{1 if last else 0}".encode())


def main() -> None:
    person = key_from_scalar(0x1F2E3D4C5B6A79880123456789ABCDEF0123456789ABCDEF0123456789ABCDEF)
    space = key_from_scalar(0x0BADC0FFEE0DDF00D0123456789ABCDEFFEDCBA98765432100112233445566)
    eph1 = key_from_scalar(0x1111111111111111111111111111111111111111111111111111111111111111)
    eph2 = key_from_scalar(0x2222222222222222222222222222222222222222222222222222222222222222)
    eph3 = key_from_scalar(0x3333333333333333333333333333333333333333333333333333333333333333)
    d = scalar(space)
    kw, nk, fpk = hkdf(d, "bcc-fk-wrap-v1"), hkdf(d, "bcc-rk-meta-v1"), hkdf(d, "bcc-rk-fp-v1")
    fk = bytes(range(32))
    mk = bytes(range(100, 132))
    nid = "AAECAwQFBgcICQoLDA0ODw"
    prefix = bytes.fromhex("0102030405060708")
    content = (b"BCC-E2E-" * (CHUNK // 8 * 2 + 16))[: 2 * CHUNK + 100]    # 3 chunks, last = 100 bytes
    sha = hashlib.sha256(content).digest()
    meta = json.dumps({"n": "Urlaub ä.jpg", "s": len(content), "m": 1764100000, "t": "image/jpeg", "h": sha.hex(),
                       "np": b64(prefix)}, ensure_ascii=False, separators=(",", ":")).encode()
    out = {
        "person": {"d": b64(scalar(person)), "pub": b64(raw_pub(person)),
                   "pkcs8": b64(person.private_bytes(Encoding.DER, PrivateFormat.PKCS8, NoEncryption()))},
        "space": {"id": "own:anna", "d": b64(d), "pub": b64(raw_pub(space)),
                  "wrap": b64(ecies(person.public_key(), d, "bcc-space-wrap-v1", "space:own:anna", eph1, bytes(12))),
                  "kw": b64(kw), "nk": b64(nk), "fp_key": b64(fpk)},
        "node": {"id": nid, "fk": b64(fk),
                 "fkwrap_rk": b64(seal(kw, fk, f"node:{nid}", bytes([7] * 12))),
                 "fkwrap_pub": b64(ecies(space.public_key(), fk, "bcc-fk-pub-v1", f"node:{nid}", eph2, bytes([8] * 12))),
                 "meta_plain": meta.decode(), "meta": b64(seal(fk, meta, f"meta:{nid}", bytes([9] * 12))),
                 "size": len(content), "size_rounded": -(-len(content) // 4096) * 4096, "chunks": 3,
                 "sha256": sha.hex(), "fp": hmac.new(fpk, sha, hashlib.sha256).hexdigest(),
                 "prefix": b64(prefix),
                 "content_pattern": "BCC-E2E- repeated, first size bytes",
                 "chunk0_sha256": hashlib.sha256(chunk(fk, prefix, nid, 0, False, content[:CHUNK])).hexdigest(),
                 "chunk2": b64(chunk(fk, prefix, nid, 2, True, content[2 * CHUNK:])),
                 "thumb": b64(seal(fk, b"\xff\xd8thumb\xff\xd9", f"thumb:{nid}:256", bytes([10] * 12)))},
        "pair": {"code": "ABCD2345", "mk": b64(mk), "device_d": b64(scalar(eph3)),
                 "wrap": b64(ecies(eph3.public_key(), mk, "bcc-pair-v1", "pair:ABCD2345", eph1, bytes([11] * 12)))},
        "album": {"id": "al1", "name": "Sommer", "meta": b64(seal(nk, "Sommer".encode(), "album:al1", bytes([12] * 12)))},
    }
    path = os.path.join(os.path.dirname(__file__), "store.json")
    with open(path, "w", encoding="utf-8") as f:
        json.dump(out, f, indent=1, ensure_ascii=False)
        f.write("\n")
    print("wrote", path)


if __name__ == "__main__":
    main()
