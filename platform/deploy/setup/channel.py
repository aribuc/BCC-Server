"""Sealed messages between the page and the wizard.

The wizard speaks plain http in the home network: at the first contact no phone knows the certificate of the new server, and a
warning would be the wrong start. So every message is sealed with keys made from the setup code, which only stands on the
server's screen (the QR code carries it behind the "#", that part never leaves the browser).

  keys      HKDF-SHA256(code, salt of this start, "bcc-setup v1") -> k_enc, k_mac (32 bytes each)
  message   nonce (16 random bytes) | ct | tag (32 bytes)
  ct        plain XOR HMAC(k_enc, nonce | 0) | HMAC(k_enc, nonce | 1) | ...           (counter: 4 bytes, big endian)
  tag       HMAC(k_mac, nonce | direction | length of the path (2 bytes) | path | bound | ct)
  direction "C" page -> server, "S" server -> page; bound = nonce of the request, only in answers

Every nonce of the page is accepted once. The salt is new at every start, so nothing recorded before works afterwards.
web/channel.js is the same in plain JavaScript; tests/vectors.json checks both.
"""
import hmac
import secrets
import threading

ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"        # the one of the recovery codes: no I, L, O, U
CODE_LENGTH = 16                                     # 16 * 5 = 80 random bits
NONCE, TAG = 16, 32
MAX_SEEN = 200_000                                   # nonces remembered per salt, then a new salt starts


class Refused(Exception):
    """Wrong code, changed on the way, or sent a second time."""


def new_code() -> str:
    return "".join(secrets.choice(ALPHABET) for _ in range(CODE_LENGTH))


def normalise(text: str) -> str | None:
    """What a person typed -> the 16 characters, or None."""
    code = "".join(c for c in (text or "").upper() if not c.isspace() and c not in "-–—").translate(str.maketrans("OIL", "011"))
    return code if len(code) == CODE_LENGTH and all(c in ALPHABET for c in code) else None


def pretty(code: str) -> str:
    return "-".join(code[i:i + 4] for i in range(0, len(code), 4))


def _mac(key: bytes, data: bytes) -> bytes:
    return hmac.digest(key, data, "sha256")


def derive(code: str, salt: bytes) -> tuple[bytes, bytes]:
    info = b"bcc-setup v1"
    prk = _mac(salt, code.encode())
    enc = _mac(prk, info + b"\x01")
    return enc, _mac(prk, enc + info + b"\x02")


def _xor(key: bytes, nonce: bytes, data: bytes) -> bytes:
    stream = b"".join(_mac(key, nonce + i.to_bytes(4, "big")) for i in range((len(data) + 31) // 32))
    return (int.from_bytes(data, "big") ^ int.from_bytes(stream[:len(data)], "big")).to_bytes(len(data), "big")


def _tag(key: bytes, nonce: bytes, direction: bytes, path: str, bound: bytes, ct: bytes) -> bytes:
    p = path.encode()
    return _mac(key, nonce + direction + len(p).to_bytes(2, "big") + p + bound + ct)


def seal(keys: tuple[bytes, bytes], direction: bytes, path: str, plain: bytes, bound: bytes = b"", nonce: bytes | None = None) -> bytes:
    nonce = nonce or secrets.token_bytes(NONCE)
    ct = _xor(keys[0], nonce, plain)
    return nonce + ct + _tag(keys[1], nonce, direction, path, bound, ct)


def unseal(keys: tuple[bytes, bytes], direction: bytes, path: str, blob: bytes, bound: bytes = b"") -> bytes:
    if len(blob) < NONCE + TAG:
        raise Refused("too short")
    nonce, ct, tag = blob[:NONCE], blob[NONCE:-TAG], blob[-TAG:]
    if not hmac.compare_digest(tag, _tag(keys[1], nonce, direction, path, bound, ct)):
        raise Refused("tag")
    return _xor(keys[0], nonce, ct)


class Channel:
    """The server's end: one code, one salt, every nonce once."""

    def __init__(self, code: str):
        self.lock = threading.Lock()
        self.code = code
        self._fresh()

    def _fresh(self) -> None:
        self.salt = secrets.token_bytes(16)
        self.keys = derive(self.code, self.salt)
        self.seen: set[bytes] = set()

    def change_code(self, code: str) -> None:
        with self.lock:
            self.code = code
            self._fresh()

    def read(self, path: str, blob: bytes) -> tuple[bytes, bytes, tuple[bytes, bytes]]:
        """-> (message, its nonce, the keys for the answer)"""
        with self.lock:
            keys = self.keys
            plain = unseal(keys, b"C", path, blob)       # first the tag: a stranger can't fill the memory with nonces
            nonce = blob[:NONCE]
            if nonce in self.seen:
                raise Refused("replay")
            self.seen.add(nonce)
            if len(self.seen) >= MAX_SEEN:
                self._fresh()                            # the page asks for the new salt by itself
            return plain, nonce, keys

    @staticmethod
    def answer(keys: tuple[bytes, bytes], path: str, plain: bytes, bound: bytes) -> bytes:
        return seal(keys, b"S", path, plain, bound)
