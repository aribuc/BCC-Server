"""The code the apps ask for at a server they do not know (docs: Server-Code)."""
import base64
import importlib.util
import os
import ssl
import subprocess
import sys

import pytest

from bcc import config, routes_admin
from conftest import H, add_user

HERE = os.path.dirname(__file__)
VECTOR = "f022fb7c3be493beefcbafaef1d36dac67c215054450ebf30d85b31149639d88"


def test_vector(monkeypatch):
    class Known:
        def __init__(self, _):
            pass

        def digest(self):
            return bytes.fromhex(VECTOR)
    pem = "-----BEGIN CERTIFICATE-----\n" + base64.b64encode(b"x" * 30).decode() + "\n-----END CERTIFICATE-----\n"
    monkeypatch.setattr(routes_admin.hashlib, "sha256", Known)
    assert routes_admin.server_code(pem) == "Y0HF-PZ1V-WJ9V-XVYB"


@pytest.mark.skipif(not os.path.exists(os.path.join(os.path.dirname(__file__), "..", "..", "deploy", "setup")), reason="deploy/ is not part of the sealed test copy")
def test_same_as_the_wizard(tmp_path):
    subprocess.run(["openssl", "req", "-x509", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:prime256v1", "-nodes", "-subj", "/CN=Test", "-days", "9",
                    "-keyout", tmp_path / "k", "-out", tmp_path / "c.pem"], check=True, capture_output=True)
    pem = (tmp_path / "c.pem").read_text()
    path = os.path.join(HERE, "../../deploy/setup/machine.py")
    sys.path.insert(0, os.path.dirname(path))
    try:
        spec = importlib.util.spec_from_file_location("setup_machine", path)
        m = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(m)
    finally:
        sys.path.pop(0)
        for name in ("plan", "disks", "channel"):
            sys.modules.pop(name, None)
    assert routes_admin.server_code(pem) == m.server_code(pem)


def test_route(client, env, tmp_path, monkeypatch):
    assert client.get("/api/admin/server-code").status_code == 401
    add_user("admin", "adminpass1", role="admin")
    assert client.post("/api/admin/login", json={"name": "admin", "password": "adminpass1"}, headers=H).status_code == 200
    monkeypatch.setattr(config, "ROOT_CA", str(tmp_path / "none.crt"))
    assert client.get("/api/admin/server-code").status_code == 503
    (tmp_path / "ca.crt").write_text(ssl.DER_cert_to_PEM_cert(b"x" * 40))
    monkeypatch.setattr(config, "ROOT_CA", str(tmp_path / "ca.crt"))
    r = client.get("/api/admin/server-code").json()
    assert len(r["code"]) == 19 and r["address"]
