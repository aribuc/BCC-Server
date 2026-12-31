"""bcc-inpaint: packing of the eraser job and the length-prefixed socket protocol (no onnxruntime needed)."""
import os
import socket
import struct
import threading

import pytest

from bcc import inpaint

UNITS = os.path.join(os.path.dirname(__file__), "..", "..", "deploy")


@pytest.fixture()
def np():
    return pytest.importorskip("numpy")

N = 512 * 512


class FakeSess:
    def __init__(self):
        self.seen = None

    def run(self, _names, feeds):
        import numpy as np
        self.seen = feeds
        out = np.zeros((1, 3, 512, 512), dtype=np.float32)
        out[0, 0, 0, 0] = 300.0      # clipped to 255
        out[0, 1, 0, 0] = -5.0       # clipped to 0
        out[0, 2, 0, 0] = 127.6      # rounded to 128
        return [out]


def job(px0=(255, 0, 51), mask_at=5):
    rgb = bytearray(N * 3)
    rgb[0:3] = bytes(px0)
    mask = bytearray(N)
    mask[mask_at] = 1
    return bytes(rgb) + bytes(mask)


def test_run_scales_and_packs(np):
    s = FakeSess()
    out = inpaint.run(s, job())
    img, m = s.seen["image"], s.seen["mask"]
    assert img.shape == (1, 3, 512, 512) and img.dtype == np.float32
    assert img[0, 0, 0, 0] == pytest.approx(1.0) and img[0, 1, 0, 0] == 0 and img[0, 2, 0, 0] == pytest.approx(0.2)
    assert m.shape == (1, 1, 512, 512) and m[0, 0, 0, 5] == 1.0 and m.sum() == 1.0
    assert len(out) == inpaint.OUT == N * 3
    assert out[0:3] == bytes([255, 0, 128])


def test_run_rejects_wrong_size(np):
    with pytest.raises(ValueError):
        inpaint.run(FakeSess(), b"x" * 10)


def _ask(path, data):
    c = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    c.connect(path)
    c.sendall(struct.pack(">I", len(data)) + data)
    n = struct.unpack(">I", inpaint.recv_exact(c, 4))[0]
    body = inpaint.recv_exact(c, n)
    c.close()
    return body


@pytest.mark.skipif(not hasattr(socket, "AF_UNIX"), reason="Unix-Sockets")
def test_serve_roundtrip(tmp_path, np):
    path = str(tmp_path / "sock")
    srv = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    srv.bind(path)
    srv.listen(1)
    threading.Thread(target=inpaint.serve, args=(srv, FakeSess, 2), daemon=True).start()
    assert len(_ask(path, job())) == inpaint.OUT
    assert _ask(path, b"bad") == b""


def _unit(name):
    if not os.path.isdir(UNITS):
        pytest.skip("deploy/ is not part of the sealed test copy (server/ only); runs in the full checkout")
    out = {}
    for line in open(os.path.join(UNITS, name), encoding="utf-8"):
        if "=" in line and not line.lstrip().startswith("#"):
            k, v = line.strip().split("=", 1)
            out[k] = v
    return out


def test_socket_unit_reachable_for_nas():
    u = _unit("bcc-inpaint.socket")
    # the folder /run/bcc-inpaint must be enterable by bcc-api (user nas); the socket itself is the gate
    assert u["DirectoryMode"] == "0755"
    assert (u["SocketGroup"], u["SocketMode"]) == ("nas", "0660")


def test_service_errors_reach_the_journal():
    u = _unit("bcc-inpaint.service")
    assert u["StandardOutput"] == "null" and u["StandardError"] == "journal"


@pytest.mark.skipif(not hasattr(socket, "AF_UNIX"), reason="Unix-Sockets")
def test_serve_model_missing_says_no(tmp_path, capsys):
    path = str(tmp_path / "sock")
    srv = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    srv.bind(path)
    srv.listen(1)

    def load():
        raise FileNotFoundError("/srv/stacks/caddy/site/updates/models.json")

    threading.Thread(target=inpaint.serve, args=(srv, load, 2), daemon=True).start()
    assert _ask(path, bytes(inpaint.REQ)) == b""
    err = capsys.readouterr().err
    assert "FileNotFoundError" in err and "models.json" in err
