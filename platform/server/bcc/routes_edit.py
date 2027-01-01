"""Photo editor helpers on the server: the eraser (LaMa) runs in bcc-inpaint, a service without network.

The device sends only the 512x512 cut-out around the erased spot (RGB + mask), no file name, no metadata.
The bytes are passed through in memory and never stored or logged.
"""
import socket
import struct
import threading
import time
from collections import deque

from fastapi import APIRouter, HTTPException, Request, Response
from starlette.concurrency import run_in_threadpool

from . import auth
from .routes_store import PERSON_APPS, _read_body

router = APIRouter(prefix="/api/edit", tags=["edit"])
EDIT = auth.session_for(PERSON_APPS)

SOCK = "/run/bcc-inpaint/sock"
REQ = 512 * 512 * 4            # RGB + mask
OUT = 512 * 512 * 3            # RGB
PER_MINUTE = 30
TIMEOUT = 60
WAIT = 30                      # a second job of the same person waits this long for the first one

_lock = threading.Condition()
_running: set[str] = set()
_recent: dict[str, deque] = {}


def reset_limits() -> None:
    with _lock:
        _running.clear()
        _recent.clear()


def busy(user: str) -> bool:
    with _lock:
        return user in _running


def _take(user: str) -> None:
    """Blocks (in a worker thread) while the same person's previous job runs; then counts this one."""
    with _lock:
        if not _lock.wait_for(lambda: user not in _running, timeout=WAIT):
            raise HTTPException(429, "The eraser is busy right now.")
        now = time.monotonic()
        q = _recent.setdefault(user, deque())
        while q and now - q[0] > 60:
            q.popleft()
        if len(q) >= PER_MINUTE:
            raise HTTPException(429, "Too many jobs for the eraser. Please wait a moment.")
        q.append(now)
        _running.add(user)


def _exact(c: socket.socket, n: int) -> bytes:
    buf = bytearray()
    while len(buf) < n:
        part = c.recv(min(1 << 20, n - len(buf)))
        if not part:
            raise ConnectionError("closed")
        buf += part
    return bytes(buf)


def _ask(data: bytes) -> bytes:
    c = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    c.settimeout(TIMEOUT)
    try:
        c.connect(SOCK)
        c.sendall(struct.pack(">I", len(data)) + data)
        n = struct.unpack(">I", _exact(c, 4))[0]
        return _exact(c, n) if n == OUT else b""
    finally:
        c.close()


@router.post("/erase")
async def erase(request: Request, s: auth.Session = EDIT):
    data = await _read_body(request, REQ)
    if len(data) != REQ:
        raise HTTPException(400, "Wrong part of the picture.")
    await run_in_threadpool(_take, s.user)
    try:
        out = await run_in_threadpool(_ask, data)
    except (OSError, ConnectionError):
        out = b""
    finally:
        with _lock:
            _running.discard(s.user)
            _lock.notify_all()
    if len(out) != OUT:
        raise HTTPException(503, "The eraser is not available right now.")
    return Response(out, media_type="application/octet-stream", headers={"Cache-Control": "no-store"})
