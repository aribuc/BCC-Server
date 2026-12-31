"""Locked-folder formats (Gallerie): the `locked` section of tests/vectors/store.json was made with Node
(make_locked_vectors.mjs); this checks it independently with bcc.e2ecrypto (Python `cryptography`)."""
import json
import os

from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.serialization import Encoding, PublicFormat

from bcc import e2ecrypto as e

with open(os.path.join(os.path.dirname(__file__), "vectors", "store.json"), encoding="utf-8") as f:
    V = json.load(f)
L = V["locked"]
INFO = "bcc-locked-wrap-v1"


def _priv(d: bytes) -> ec.EllipticCurvePrivateKey:
    return ec.derive_private_key(int.from_bytes(d, "big"), ec.SECP256R1())


def _raw_pub(k) -> bytes:
    return k.public_key().public_bytes(Encoding.X962, PublicFormat.UncompressedPoint)


def test_device_wrap_opens_and_matches_byte_exact():
    d = e.unb64(L["d"])
    dev = _priv(e.unb64(L["device_d"]))
    assert e.b64(_raw_pub(dev)) == L["device_pub"]
    assert e.ecies_unwrap(e.unb64(L["device_d"]), L["device_wrap"], INFO, f"locked:{L['person']}:{L['device_id']}") == d
    # recompute with the fixed ephemeral key and nonce
    eph = _priv(e.unb64(L["device_eph_d"]))
    kek = e.hkdf(eph.exchange(ec.ECDH(), dev.public_key()), INFO)
    again = _raw_pub(eph) + e.seal(kek, d, L["device_aad"], e.unb64(L["device_nonce"]))
    assert e.b64(again) == L["device_wrap"]
    # new wrap by the server-side helper opens too; wrong person / device id fail
    w = e.ecies_wrap(L["device_pub"], d, INFO, L["device_aad"])
    assert e.ecies_unwrap(e.unb64(L["device_d"]), w, INFO, L["device_aad"]) == d
    for aad in (f"locked:bob:{L['device_id']}", f"locked:{L['person']}:dev-8"):
        try:
            e.ecies_unwrap(e.unb64(L["device_d"]), L["device_wrap"], INFO, aad)
        except Exception:
            continue
        raise AssertionError("aad not bound")


def test_recovery_wrap():
    d, rc = e.unb64(L["d"]), e.unb64(L["rc_key"])
    assert L["rc_aad"] == f"locked-rc:{L['person']}"
    assert e.open_(rc, e.unb64(L["rc_wrap"]), L["rc_aad"]) == d
    assert e.b64(e.seal(rc, d, L["rc_aad"], e.unb64(L["rc_nonce"]))) == L["rc_wrap"]


def test_space_key_derivation_and_prefs():
    d = e.unb64(L["d"])
    assert L["space_id"] == f"locked:{L['person']}"
    assert e.b64(e.hkdf(d, "bcc-fk-wrap-v1")) == L["space_kw"]
    assert e.b64(e.hkdf(d, "bcc-rk-meta-v1")) == L["space_nk"]
    assert e.b64(e.hkdf(d, "bcc-rk-fp-v1")) == L["space_fp_key"]
    nk = e.unb64(V["space"]["nk"])                      # name key of own:anna
    assert L["prefs_aad"] == f"prefs:{L['prefs_key']}"
    plain = e.open_(nk, e.unb64(L["prefs_blob"]), L["prefs_aad"])
    assert plain.decode("utf-8") == L["prefs_value_plain"]
    assert json.loads(plain) == {"sort": "date", "cols": 3, "ä": "ü"}
    assert e.b64(e.seal(nk, plain, L["prefs_aad"], e.unb64(L["prefs_nonce"]))) == L["prefs_blob"]


def test_device_fingerprint():
    """Shown on both clients before "Freigeben": first 6 bytes of sha256(raw pub) as hex, "ab12 cd34 ef56"."""
    import hashlib
    h = hashlib.sha256(e.unb64(L["device_pub"])).hexdigest()[:12]
    assert " ".join(h[i:i + 4] for i in range(0, 12, 4)) == L["device_fp"] == "7db6 f132 0111"
