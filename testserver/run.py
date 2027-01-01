"""BCC test server: the real server code with made-up accounts, for this computer only (127.0.0.1).

  venv/bin/python run.py              start (Ctrl+C stops it)
  venv/bin/python run.py --no-eraser  like a weak server: it cannot erase, the phone has to
  venv/bin/python run.py --fresh      delete all accounts, photos and sign-ins first (the server code stays the same)
"""
import ast
import datetime
import hashlib
import ipaddress
import os
import shutil
import signal
import socket
import ssl
import subprocess
import sys
import tempfile
import time
from pathlib import Path

HERE = Path(__file__).resolve().parent
SERVER = HERE.parent / "platform" / "server"
DATA, STATE = HERE / "data", HERE / "data" / "state"
SITE, WWW = DATA / "site", DATA / "www"
# On a real server the start page is on 443. A normal user may not open that port, emulator.sh maps it for the test phone.
NAS, ADMIN, HOME = 8443, 8444, 8442
ACCOUNTS = {"testa": "user", "testb": "user", "admin": "admin"}
PASSWORD = "test-1234"          # of all three; they exist only here

if "--fresh" in sys.argv:
    shutil.rmtree(STATE, ignore_errors=True)
for d in ("users", "familie", "trash", "store", "deploy/requests", "deploy/logs"):
    (STATE / d).mkdir(parents=True, exist_ok=True)
for d in (SITE / "updates", SITE / "apps", WWW / "home", WWW / "nas", WWW / "admin"):
    d.mkdir(parents=True, exist_ok=True)

# Every path has to be set: the defaults are those of a real server.
os.environ.update({
    "BCC_DB": f"{STATE}/bcc.db", "BCC_NAS_USERS": f"{STATE}/users", "BCC_NAS_FAMILY": f"{STATE}/familie",
    "BCC_NAS_TRASH": f"{STATE}/trash", "BCC_STORE": f"{STATE}/store", "BCC_DEPLOY_DIR": f"{STATE}/deploy", "BCC_RELEASE": f"{STATE}/none",
    "BCC_ROOT_CA": f"{SITE}/bcc-root-ca.crt", "BCC_HEALTH_STATE": f"{STATE}/health.state",
    "BCC_BACKUP_STATE": f"{STATE}/backup.json", "BCC_HA_KEY": f"{STATE}/none", "BCC_ALERTS_KEY": f"{STATE}/none",
    "BCC_VPN_KEY": f"{STATE}/none", "BCC_VAULT_TOKEN": f"{STATE}/none", "BCC_NAS_MOUNT": "", "BCC_USE_SUDO": "0",
    "BCC_PRIV": f"{STATE}/bcc-priv", "BCC_TEST_LOG": f"{STATE}/priv.log", "BCC_MODELS": f"{SITE}/updates",
})
sys.path.insert(0, str(SERVER))
sys.dont_write_bytecode = True


def fake_root_helper() -> None:
    """The stand-in for bcc-priv (root commands) from the server's own tests."""
    tree = ast.parse((SERVER / "tests" / "conftest.py").read_text())
    text = next(ast.literal_eval(n.value) for n in tree.body if isinstance(n, ast.Assign) and n.targets[0].id == "FAKE_PRIV")
    (STATE / "bcc-priv").write_text(text)
    (STATE / "bcc-priv").chmod(0o700)


def make_certificates() -> None:
    from cryptography import x509
    from cryptography.hazmat.primitives import hashes, serialization
    from cryptography.hazmat.primitives.asymmetric import ec
    from cryptography.x509.oid import NameOID

    def name(cn):
        return x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, cn)])

    def build(cn, key, signer, extensions):
        now = datetime.datetime.now(datetime.timezone.utc)
        b = (x509.CertificateBuilder().subject_name(name(cn)).issuer_name(name("BCC Test CA")).public_key(key.public_key())
             .serial_number(x509.random_serial_number()).not_valid_before(now - datetime.timedelta(days=1))
             .not_valid_after(now + datetime.timedelta(days=800)))
        for e, critical in extensions:
            b = b.add_extension(e, critical)
        return b.sign(signer, hashes.SHA256())

    ca_key, key = ec.generate_private_key(ec.SECP256R1()), ec.generate_private_key(ec.SECP256R1())
    ca = build("BCC Test CA", ca_key, ca_key, [(x509.BasicConstraints(True, 0), True)])
    names = [x509.DNSName("localhost")] + [x509.IPAddress(ipaddress.ip_address(i)) for i in ("127.0.0.1", "10.0.2.2")]
    cert = build("BCC Test", key, ca_key, [(x509.SubjectAlternativeName(names), False), (x509.BasicConstraints(False, None), True)])
    pem = serialization.Encoding.PEM
    (DATA / "key.pem").touch(0o600)
    (DATA / "key.pem").write_bytes(key.private_bytes(pem, serialization.PrivateFormat.PKCS8, serialization.NoEncryption()))
    (SITE / "bcc-root-ca.crt").write_bytes(ca.public_bytes(pem))
    (DATA / "cert.pem").write_bytes(cert.public_bytes(pem) + ca.public_bytes(pem))


def server_code() -> str:
    """Same code as serverCode() in the app (data/ServerCode.kt)."""
    der = ssl.PEM_cert_to_DER_cert((SITE / "bcc-root-ca.crt").read_text())
    n = int.from_bytes(hashlib.sha256(der).digest()[:10], "big")
    s = "".join("0123456789ABCDEFGHJKMNPQRSTVWXYZ"[n >> 5 * i & 31] for i in range(15, -1, -1))
    return "-".join(s[i:i + 4] for i in range(0, 16, 4))


fake_root_helper()
if not (DATA / "cert.pem").exists():
    make_certificates()

import uvicorn  # noqa: E402
from starlette.exceptions import HTTPException  # noqa: E402
from starlette.middleware.exceptions import ExceptionMiddleware  # noqa: E402
from starlette.staticfiles import StaticFiles  # noqa: E402

from bcc import auth, db, netconf, routes_edit  # noqa: E402
netconf.IP = "127.0.0.1"        # its default is the address of the real server; must happen before bcc.main is loaded
from bcc.main import app  # noqa: E402


class Website(StaticFiles):
    """Like Caddy's try_files {path} /index.html"""
    async def get_response(self, path, scope):
        try:
            return await super().get_response(path, scope)
        except HTTPException as e:
            if e.status_code != 404 or path.startswith("e2e/"):
                raise
            return await super().get_response("index.html", scope)


files = ExceptionMiddleware(StaticFiles(directory=SITE))
websites = {port: ExceptionMiddleware(Website(directory=WWW / name, html=True)) for port, name in ((NAS, "nas"), (ADMIN, "admin"), (HOME, "home"))}


async def front(scope, receive, send):
    """What Caddy does on a real server: /api to the server code, downloads and websites from files."""
    path = scope.get("path", "")
    if scope["type"] != "http" or path.startswith("/api/"):
        return await app(scope, receive, send)
    if path == "/bcc-root-ca.crt" or path.startswith(("/updates/", "/apps/")):
        return await files(scope, receive, send)
    return await websites[scope["server"][1]](scope, receive, send)


def listen(port: int) -> socket.socket:
    s = socket.socket()
    s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    s.bind(("127.0.0.1", port))
    return s


for user, role in ACCOUNTS.items():
    if role == "user":
        (STATE / "users" / user / "Familie").mkdir(parents=True, exist_ok=True)
        (STATE / "trash" / user).mkdir(exist_ok=True)
    db.conn().execute("INSERT OR IGNORE INTO users (name, pw_hash, role, created_at) VALUES (?,?,?,?)",
                      (user, auth.hash_pw(PASSWORD), role, int(time.time())))

sockets = [listen(p) for p in (NAS, ADMIN, HOME)]
with tempfile.TemporaryDirectory(prefix="bcc-test-") as tmp:      # a short path: the name of a Unix socket has at most 107 characters
    routes_edit.SOCK = f"{tmp}/sock"
    eraser = None if "--no-eraser" in sys.argv else subprocess.Popen([sys.executable, str(SERVER / "bcc" / "inpaint.py"), routes_edit.SOCK])
    print(f"BCC test server\n  Server-Code     {server_code()}\n  Accounts        {', '.join(ACCOUNTS)} (password in run.py)\n"
          f"  Photos/NAS      https://127.0.0.1:{NAS}\n  Administration  https://127.0.0.1:{ADMIN}\n  Start page      https://127.0.0.1:{HOME}", flush=True)
    signal.signal(signal.SIGTERM, lambda *_: sys.exit())      # else a plain `kill` skips the clean-up and leaves the eraser running
    try:
        uvicorn.Server(uvicorn.Config(front, ssl_certfile=str(DATA / "cert.pem"), ssl_keyfile=str(DATA / "key.pem"))).run(sockets=sockets)
    finally:
        if eraser: eraser.terminate()
