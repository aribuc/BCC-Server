"""SRP-6a (RFC 5054 3072-bit group, SHA-256): login without sending the PIN.

The client proves it knows the PIN; the server only stores the verifier v = g^x.
Exact formulas (shared with the Android, web and Windows clients, see tests/vectors/srp.json):
  x  = int(PBKDF2-HMAC-SHA256(pin, salt || name, iter, 32))     v = g^x mod N
  k  = H(N || PAD(g))      u = H(PAD(A) || PAD(B))               K = H(PAD(S))
  M1 = H(PAD(A) || PAD(B) || K)        M2 = H(PAD(A) || M1 || K)
"""
import base64
import hashlib
import hmac
import json
import secrets
import sys

N = int(
    "FFFFFFFFFFFFFFFFC90FDAA22168C234C4C6628B80DC1CD129024E088A67CC74"
    "020BBEA63B139B22514A08798E3404DDEF9519B3CD3A431B302B0A6DF25F1437"
    "4FE1356D6D51C245E485B576625E7EC6F44C42E9A637ED6B0BFF5CB6F406B7ED"
    "EE386BFB5A899FA5AE9F24117C4B1FE649286651ECE45B3DC2007CB8A163BF05"
    "98DA48361C55D39A69163FA8FD24CF5F83655D23DCA3AD961C62F356208552BB"
    "9ED529077096966D670C354E4ABC9804F1746C08CA18217C32905E462E36CE3B"
    "E39E772C180E86039B2783A2EC07A28FB5C55DF06F4C52C9DE2BCBF695581718"
    "3995497CEA956AE515D2261898FA051015728E5A8AAAC42DAD33170D04507A33"
    "A85521ABDF1CBA64ECFB850458DBEF0A8AEA71575D060C7DB3970F85A6E1E4C7"
    "ABF5AE8CDB0933D71E8C94E04A25619DCEE3D2261AD2EE6BF12FFA06D98A0864"
    "D87602733EC86A64521F2B18177B200CBBE117577A615D6C770988C0BAD946E2"
    "08E24FA074E5AB3143DB5BFCE0FD108E4B82D120A93AD2CAFFFFFFFFFFFFFFFF", 16)
G = 5
NBYTES = 384


def pad(n: int) -> bytes:
    return n.to_bytes(NBYTES, "big")


def H(*parts: bytes) -> bytes:
    h = hashlib.sha256()
    for p in parts:
        h.update(p)
    return h.digest()


def b64e(b: bytes) -> str:
    return base64.urlsafe_b64encode(b).decode().rstrip("=")


def b64d(s: str) -> bytes:
    return base64.urlsafe_b64decode(s + "=" * (-len(s) % 4))


def _int(b: bytes) -> int:
    return int.from_bytes(b, "big")


K_MULT = _int(H(pad(N), pad(G)))


def derive_x(name: str, pin: str, salt: bytes, iters: int) -> int:
    return _int(hashlib.pbkdf2_hmac("sha256", pin.encode(), salt + name.encode(), iters, 32))


def verifier(name: str, pin: str, salt: bytes, iters: int) -> int:
    return pow(G, derive_x(name, pin, salt, iters), N)


def server_start(v: int, b: int | None = None) -> tuple[int, int]:
    """Returns (b, B). b is the server's secret for this attempt."""
    b = b if b is not None else secrets.randbits(256)
    return b, (K_MULT * v + pow(G, b, N)) % N


def _session(v: int, b: int, B: int, A: int) -> tuple[int, bytes] | None:
    if A % N == 0:
        return None
    u = _int(H(pad(A), pad(B)))
    if u == 0:
        return None
    S = pow(A * pow(v, u, N) % N, b, N)
    return S, H(pad(S))


def server_finish(v: int, b: int, B: int, A: int, m1: bytes) -> bytes | None:
    """Checks the client proof M1; returns M2 (server proof) or None."""
    s = _session(v, b, B, A)
    if s is None:
        return None
    K = s[1]
    if not hmac.compare_digest(H(pad(A), pad(B), K), m1):
        return None
    return H(pad(A), m1, K)


def client_proof(name: str, pin: str, salt: bytes, iters: int, a: int, B: int) -> tuple[int, bytes, bytes]:
    """Client side (reference for tests and vectors): returns (A, M1, K)."""
    if B % N == 0:
        raise ValueError("bad B")
    A = pow(G, a, N)
    u = _int(H(pad(A), pad(B)))
    x = derive_x(name, pin, salt, iters)
    S = pow((B - K_MULT * pow(G, x, N)) % N, a + u * x, N)
    K = H(pad(S))
    return A, H(pad(A), pad(B), K), K


def vector(name: str, pin: str, salt: bytes, iters: int, a: int, b: int) -> dict:
    """All intermediate values of one login, hex (numbers) / base64url (hashes)."""
    x = derive_x(name, pin, salt, iters)
    v = pow(G, x, N)
    _, B = server_start(v, b)
    A, m1, K = client_proof(name, pin, salt, iters, a, B)
    u = _int(H(pad(A), pad(B)))
    S = pow(A * pow(v, u, N) % N, b, N)
    m2 = server_finish(v, b, B, A, m1)
    hx = lambda n: format(n, "x")
    return {"x": hx(x), "v": hx(v), "k": hx(K_MULT), "A": hx(A), "B": hx(B), "u": hx(u), "S": hx(S),
            "K": b64e(K), "M1": b64e(m1), "M2": b64e(m2)}


if __name__ == "__main__" and sys.argv[1:] == ["--vectors"]:
    cases = []
    for name, pin, iters in (("anna", "4817", 1000), ("ben-2", "ä1b2", 1000), ("mama", "0000", 210000)):
        salt, a, b = secrets.token_bytes(16), secrets.randbits(256), secrets.randbits(256)
        cases.append({"name": name, "pin": pin, "salt": b64e(salt), "iter": iters, "a": format(a, "x"), "b": format(b, "x"),
                      **vector(name, pin, salt, iters, a, b)})
    print(json.dumps({"about": "SRP-6a test vectors, formulas in server/bcc/srp.py", "N": format(N, "x"), "g": G,
                      "cases": cases}, indent=1, ensure_ascii=False))
