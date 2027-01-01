"""POST /api/edit/erase: login, exact size, one job at a time and 30 per minute per person, 503 without the service."""
import socket
import struct
import threading

import pytest

from conftest import H, add_user

pytestmark = pytest.mark.skipif(not hasattr(socket, "AF_UNIX"), reason="Unix-Sockets")

REQ, OUT = 512 * 512 * 4, 512 * 512 * 3
JOB = bytes(REQ)


def login(client, name, pin):
    r = client.post("/api/calendar/login", json={"name": name, "password": pin}, headers=H)
    assert r.status_code == 200, r.text
    client.cookies.clear()
    return {**H, "Authorization": "Bearer " + r.json()["token"], "Content-Type": "application/octet-stream"}


def _exact(c, n):
    buf = b""
    while len(buf) < n:
        p = c.recv(n - len(buf))
        if not p:
            raise ConnectionError
        buf += p
    return buf


def fake_service(path, hold: threading.Event | None = None):
    """Answers every job with OUT bytes of 7 (after `hold` is set, if given)."""
    srv = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    srv.bind(path)
    srv.listen(8)

    def loop():
        while True:
            c, _ = srv.accept()
            with c:
                n = struct.unpack(">I", _exact(c, 4))[0]
                _exact(c, n)
                if hold:
                    hold.wait(10)
                c.sendall(struct.pack(">I", OUT) + bytes([7]) * OUT)

    threading.Thread(target=loop, daemon=True).start()
    return srv


@pytest.fixture()
def sock(tmp_path, monkeypatch):
    from bcc import routes_edit
    p = str(tmp_path / "sock")
    monkeypatch.setattr(routes_edit, "SOCK", p)
    routes_edit.reset_limits()
    return p


@pytest.fixture()
def anna(client, env):
    add_user("anna", "4817")
    return login(client, "anna", "4817")


def test_erase_ok(client, sock, anna):
    fake_service(sock)
    r = client.post("/api/edit/erase", content=JOB, headers=anna)
    assert r.status_code == 200, r.text
    assert len(r.content) == OUT and r.content[:3] == b"\x07\x07\x07"


def test_erase_wrong_size_400(client, sock, anna):
    fake_service(sock)
    assert client.post("/api/edit/erase", content=b"x" * 10, headers=anna).status_code == 400


def test_erase_needs_login_401(client, sock):
    assert client.post("/api/edit/erase", content=JOB, headers={**H}).status_code == 401


def test_erase_needs_request_header_403(client, sock, anna):
    hdr = {k: v for k, v in anna.items() if k != "X-BCC-Request"}
    assert client.post("/api/edit/erase", content=JOB, headers=hdr).status_code == 403


def test_erase_no_service_503(client, sock, anna):
    r = client.post("/api/edit/erase", content=JOB, headers=anna)
    assert r.status_code == 503 and r.json()["detail"] == "The eraser is not available right now."


def test_erase_rate_limit_429(client, sock, anna):
    fake_service(sock)
    for _ in range(30):
        assert client.post("/api/edit/erase", content=JOB, headers=anna).status_code == 200
    assert client.post("/api/edit/erase", content=JOB, headers=anna).status_code == 429


def _second_while_first_runs(client, anna, hold):
    first = {}
    t = threading.Thread(target=lambda: first.setdefault("r", client.post("/api/edit/erase", content=JOB, headers=anna)))
    t.start()
    from bcc import routes_edit
    for _ in range(200):                      # wait until the first job is running
        if routes_edit.busy("anna"):
            break
        threading.Event().wait(0.01)
    return first, t


def test_erase_second_job_waits_for_the_first(client, sock, anna):
    hold = threading.Event()
    fake_service(sock, hold)
    first, t = _second_while_first_runs(client, anna, hold)
    threading.Timer(0.3, hold.set).start()    # the first job ends while the second one waits
    assert client.post("/api/edit/erase", content=JOB, headers=anna).status_code == 200
    t.join(10)
    assert first["r"].status_code == 200


def test_erase_busy_too_long_429(client, sock, anna, monkeypatch):
    from bcc import routes_edit
    monkeypatch.setattr(routes_edit, "WAIT", 0.2)
    hold = threading.Event()
    fake_service(sock, hold)
    first, t = _second_while_first_runs(client, anna, hold)
    assert client.post("/api/edit/erase", content=JOB, headers=anna).status_code == 429
    hold.set()
    t.join(10)
    assert first["r"].status_code == 200
