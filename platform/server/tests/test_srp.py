"""SRP-6a math (bcc.srp) and the shared cross-platform test vectors."""
import json
import os

from bcc import srp

VEC = os.path.join(os.path.dirname(__file__), "vectors", "srp.json")


def _login(pin_client, pin_server="4817"):
    salt = bytes(range(16))
    v = srp.verifier("anna", pin_server, salt, 1000)
    b, B = srp.server_start(v)
    A, m1, k = srp.client_proof("anna", pin_client, salt, 1000, 12345678901234567890, B)
    return srp.server_finish(v, b, B, A, m1), A, m1, k


def test_roundtrip():
    m2, A, m1, k = _login("4817")
    assert m2 == srp.H(srp.pad(A), m1, k)


def test_wrong_pin():
    assert _login("4818")[0] is None


def test_rejects_zero_a():
    v = srp.verifier("anna", "4817", b"s" * 16, 1000)
    b, B = srp.server_start(v)
    for bad in (0, srp.N, 2 * srp.N):
        assert srp.server_finish(v, b, B, bad, b"x" * 32) is None


def test_group():
    assert srp.N.bit_length() == 3072 and srp.G == 5
    assert format(srp.N, "X").endswith("4B82D120A93AD2CAFFFFFFFFFFFFFFFF")
    assert pow(srp.G, srp.N - 1, srp.N) == 1


def test_vectors():
    data = json.load(open(VEC, encoding="utf-8"))
    assert len(data["cases"]) >= 3
    for c in data["cases"]:
        got = srp.vector(c["name"], c["pin"], srp.b64d(c["salt"]), c["iter"],
                         int(c["a"], 16), int(c["b"], 16))
        for key in ("x", "v", "k", "A", "B", "u", "S", "K", "M1", "M2"):
            assert got[key] == c[key], (c["pin"], key)
