#!/usr/bin/python3 -I
"""bcc-inpaint - the eraser of the photo editor (LaMa), run by systemd without network and without write access.

bcc-api hands over one 512x512 cut-out at a time over a Unix socket (/run/bcc-inpaint/sock, group nas):
  request : 4 bytes length (big endian) + 512*512*3 bytes RGB + 512*512 bytes mask (1 = fill)
  answer  : 4 bytes length + 512*512*3 bytes RGB, or length 0 when the request was wrong or the model failed
Pictures stay in memory only and are never written or logged. The model is loaded on the first job and dropped
after a few idle minutes. Standalone on purpose: only the standard library, numpy and onnxruntime (Debian packages).
"""
import hashlib
import json
import os
import socket
import struct
import sys
import time

SIDE = 512
N = SIDE * SIDE
REQ = N * 4            # RGB + mask
OUT = N * 3            # RGB
IDLE = 300             # seconds without a job before the model is dropped
MODELS = os.environ.get("BCC_MODELS", "/srv/site/updates")


def run(sess, req: bytes) -> bytes:
    """One eraser job: RGB bytes 0..255 + mask -> filled RGB bytes (LaMa wants 0..1 in, gives 0..255 out)."""
    import numpy as np
    if len(req) != REQ:
        raise ValueError("wrong size")
    a = np.frombuffer(req, dtype=np.uint8)
    img = a[:OUT].reshape(SIDE, SIDE, 3).transpose(2, 0, 1)[None].astype(np.float32) / 255.0
    mask = (a[OUT:] > 0).astype(np.float32).reshape(1, 1, SIDE, SIDE)
    out = sess.run(None, {"image": img, "mask": mask})[0]
    rgb = np.clip(np.rint(out[0]), 0, 255).astype(np.uint8).transpose(1, 2, 0)
    return rgb.tobytes()


def recv_exact(c: socket.socket, n: int) -> bytes:
    buf = bytearray()
    while len(buf) < n:
        part = c.recv(min(1 << 20, n - len(buf)))
        if not part:
            raise ConnectionError("closed")
        buf += part
    return bytes(buf)


def _reply(c: socket.socket, data: bytes) -> None:
    c.sendall(struct.pack(">I", len(data)) + data)


def serve(srv: socket.socket, load, idle: float = IDLE) -> None:
    """Answer jobs one after the other; `load()` gives the model session (kept until `idle` seconds without a job)."""
    sess, last = None, time.monotonic()
    srv.settimeout(min(30.0, idle))
    while True:
        try:
            c, _ = srv.accept()
        except socket.timeout:
            if sess is not None and time.monotonic() - last > idle:
                sess = None                     # free the ~1 GB of the model while nobody erases
            continue
        with c:
            c.settimeout(60)
            try:
                n = struct.unpack(">I", recv_exact(c, 4))[0]
                if n != REQ:
                    _reply(c, b"")
                    continue
                req = recv_exact(c, n)
                if sess is None:
                    try:
                        sess = load()
                    except Exception as e:      # model missing/unreadable: say why (paths only, never picture data)
                        print(f"bcc-inpaint: the model cannot be loaded: {type(e).__name__}: {e}", file=sys.stderr, flush=True)
                        _reply(c, b"")
                        continue
                _reply(c, run(sess, req))
            except (OSError, ValueError, ConnectionError):
                pass
            except Exception as e:              # model error: say no, keep serving; never log picture data
                print(f"bcc-inpaint: error {type(e).__name__}", file=sys.stderr, flush=True)
                try:
                    _reply(c, b"")
                except OSError:
                    pass
            finally:
                last = time.monotonic()


def load_lama():
    import onnxruntime as ort
    with open(os.path.join(MODELS, "models.json"), encoding="utf-8") as f:
        m = json.load(f)["lama"]
    path = os.path.join(MODELS, "models", os.path.basename(m["file"]))
    with open(path, "rb") as f:
        data = f.read()
    if hashlib.sha256(data).hexdigest() != m["sha256"]:
        raise RuntimeError("The checksum of the model is wrong")
    o = ort.SessionOptions()
    o.intra_op_num_threads = os.cpu_count() or 2
    return ort.InferenceSession(data, sess_options=o, providers=["CPUExecutionProvider"])


def main() -> None:
    if os.environ.get("LISTEN_FDS") == "1":     # systemd socket activation (bcc-inpaint.socket)
        srv = socket.socket(fileno=3)
    else:
        srv = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        srv.bind(sys.argv[1])
        srv.listen(4)
    serve(srv, load_lama)


if __name__ == "__main__":
    main()
