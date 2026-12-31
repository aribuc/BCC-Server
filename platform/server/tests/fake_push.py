"""A push service like the ones of Apple, Mozilla and Google, for tests on this computer: it takes the messages of the server over https,
is as strict as they are (RFC 8030, 8188, 8291, 8292) and can open them, because it also plays the browser that signed up.

As a program (test with a real browser):  python fake_push.py <port> <folder>   makes ca.pem and serves
  POST /new           -> a new browser: {"endpoint", "p256dh", "auth"}
  POST /answer/<code> -> this answer for everything from now on (201 = normal), /once/<code> only for the next message
  GET  /got           -> the messages so far
"""
import base64
import datetime
import ipaddress
import json
import os
import ssl
import struct
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.asymmetric.utils import encode_dss_signature
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.kdf.hkdf import HKDF
from cryptography.x509.oid import NameOID


def b64(b: bytes) -> str:
    return base64.urlsafe_b64encode(b).rstrip(b"=").decode()


def unb64(s: str) -> bytes:
    return base64.urlsafe_b64decode(s + "=" * (-len(s) % 4))


def certificate(folder: str) -> tuple[str, str]:
    """An own authority and a certificate for 127.0.0.1, only for this test. -> (ca.pem, chain with key)"""
    ca_file, server_file = os.path.join(folder, "ca.pem"), os.path.join(folder, "server.pem")
    if not os.path.exists(server_file):
        now = datetime.datetime.now(datetime.timezone.utc)

        def cert(name, key, issuer, issuer_key, ca):
            c = (x509.CertificateBuilder().subject_name(name).issuer_name(issuer).public_key(key.public_key()).serial_number(x509.random_serial_number())
                 .not_valid_before(now - datetime.timedelta(days=1)).not_valid_after(now + datetime.timedelta(days=30))
                 .add_extension(x509.BasicConstraints(ca, None), critical=True)
                 .add_extension(x509.SubjectKeyIdentifier.from_public_key(key.public_key()), critical=False)
                 .add_extension(x509.AuthorityKeyIdentifier.from_issuer_public_key(issuer_key.public_key()), critical=False)
                 .add_extension(x509.KeyUsage(not ca, False, False, False, False, ca, ca, False, False), critical=True))
            if not ca:
                c = c.add_extension(x509.SubjectAlternativeName([x509.IPAddress(ipaddress.ip_address(i)) for i in ("127.0.0.1", "10.0.2.2")]), critical=False)
            return c.sign(issuer_key, hashes.SHA256())
        ca_key, key = ec.generate_private_key(ec.SECP256R1()), ec.generate_private_key(ec.SECP256R1())
        ca_name, name = (x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, n)]) for n in ("Test push authority", "Test push service"))
        ca = cert(ca_name, ca_key, ca_name, ca_key, True)
        pem = serialization.Encoding.PEM
        with open(ca_file, "wb") as f:
            f.write(ca.public_bytes(pem))
        with open(server_file, "wb") as f:
            f.write(cert(name, key, ca_name, ca_key, False).public_bytes(pem) + ca.public_bytes(pem)
                    + key.private_bytes(pem, serialization.PrivateFormat.PKCS8, serialization.NoEncryption()))
    return ca_file, server_file


class Fake:
    """browsers: number -> (private key, auth). got: the messages that were taken. answers: codes for the next messages, then `code`."""
    def __init__(self, folder: str, port: int = 0):
        self.browsers, self.got, self.answers, self.code, self.headers = {}, [], [], 201, {}
        self.tried = 0
        self.ca, chain = certificate(folder)
        ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        ctx.load_cert_chain(chain)
        fake = self

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *a):
                pass

            def answer(self, code, body=b"", headers=()):
                self.send_response(code)
                for k, v in (("Access-Control-Allow-Origin", "*"), ("Content-Length", str(len(body))), *headers):
                    self.send_header(k, v)
                self.end_headers()
                self.wfile.write(body)

            def do_GET(self):
                self.answer(200, json.dumps(fake.got).encode())

            def do_POST(self):
                body = self.rfile.read(int(self.headers.get("Content-Length") or 0))
                if self.path == "/new":
                    return self.answer(200, json.dumps(fake.browser()).encode())
                if self.path.startswith("/answer/"):
                    fake.code = int(self.path.rsplit("/", 1)[1])
                    return self.answer(200)
                if self.path.startswith("/once/"):
                    fake.answers.append(int(self.path.rsplit("/", 1)[1]))
                    return self.answer(200)
                fake.tried += 1
                code = fake.answers.pop(0) if fake.answers else fake.code
                if code != 201:
                    return self.answer(code, b"", fake.headers.items())
                try:
                    fake.got.append(fake.check(self.path, dict(self.headers.items()), body))
                    self.answer(201)
                except Exception as e:  # noqa: BLE001
                    print(f"fake push service refused a message: {type(e).__name__} {e}", flush=True)
                    self.answer(400)

        self.http = ThreadingHTTPServer(("127.0.0.1", port), Handler)
        self.http.socket = ctx.wrap_socket(self.http.socket, server_side=True)
        self.host = f"127.0.0.1:{self.http.server_address[1]}"
        threading.Thread(target=self.http.serve_forever, daemon=True).start()

    def close(self):
        self.http.shutdown()
        self.http.server_close()

    def browser(self) -> dict:
        n, key, auth = len(self.browsers) + 1, ec.generate_private_key(ec.SECP256R1()), os.urandom(16)
        self.browsers[str(n)] = (key, auth)
        raw = key.public_key().public_bytes(serialization.Encoding.X962, serialization.PublicFormat.UncompressedPoint)
        return {"endpoint": f"https://{self.host}/send/{n}", "p256dh": b64(raw), "auth": b64(auth)}

    def check(self, path: str, h: dict, body: bytes) -> dict:
        """Everything the real ones insist on. -> the opened message with its headers"""
        n = path.removeprefix("/send/")
        key, auth = self.browsers[n]
        assert len(body) <= 4096, f"too big: {len(body)}"
        assert h["Content-Encoding"] == "aes128gcm" and h["TTL"].isdigit() and h["Urgency"] in ("very-low", "low", "normal", "high")
        assert 0 < len(h["Topic"]) <= 32 and all(c.isalnum() or c in "-_" for c in h["Topic"])
        # who sent it (RFC 8292)
        kind, rest = h["Authorization"].split(" ", 1)
        part = dict(p.strip().split("=", 1) for p in rest.split(","))
        head, claims, sig = part["t"].split(".")
        c = json.loads(unb64(claims))
        assert kind == "vapid" and json.loads(unb64(head)) == {"typ": "JWT", "alg": "ES256"}
        assert c["aud"] == f"https://{self.host}" and time.time() < c["exp"] <= time.time() + 86400 and c["sub"].startswith("mailto:")
        raw = unb64(sig)
        ec.EllipticCurvePublicKey.from_encoded_point(ec.SECP256R1(), unb64(part["k"])).verify(
            encode_dss_signature(int.from_bytes(raw[:32], "big"), int.from_bytes(raw[32:], "big")), f"{head}.{claims}".encode(), ec.ECDSA(hashes.SHA256()))
        return {"browser": n, "ttl": int(h["TTL"]), "topic": h["Topic"], "urgency": h["Urgency"], "key": part["k"], "claims": c, "size": len(body),
                "message": json.loads(self.open(key, auth, body))}

    @staticmethod
    def open(key, auth: bytes, body: bytes) -> bytes:
        """RFC 8291, the side of the browser."""
        salt, (size, idlen) = body[:16], struct.unpack(">IB", body[16:21])
        sender, sealed = body[21:21 + idlen], body[21 + idlen:]
        assert size >= 18 and idlen == 65

        def kdf(secret, salt, info, n):
            return HKDF(hashes.SHA256(), n, salt, info).derive(secret)
        mine = key.public_key().public_bytes(serialization.Encoding.X962, serialization.PublicFormat.UncompressedPoint)
        shared = key.exchange(ec.ECDH(), ec.EllipticCurvePublicKey.from_encoded_point(ec.SECP256R1(), sender))
        ikm = kdf(shared, auth, b"WebPush: info\0" + mine + sender, 32)
        plain = AESGCM(kdf(ikm, salt, b"Content-Encoding: aes128gcm\0", 16)).decrypt(kdf(ikm, salt, b"Content-Encoding: nonce\0", 12), sealed, None)
        assert plain.rstrip(b"\0")[-1:] == b"\x02"
        return plain.rstrip(b"\0")[:-1]


if __name__ == "__main__":
    os.makedirs(sys.argv[2], exist_ok=True)
    f = Fake(sys.argv[2], int(sys.argv[1]))
    print(f"fake push service on https://{f.host}, authority {f.ca}", flush=True)
    threading.Event().wait()
