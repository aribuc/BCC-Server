"""The page and its messages: plain http in the home network, every message sealed (channel.py)."""
import http.server
import ipaddress
import json
import os
import threading
import time

import channel
from plan import Bad

HERE = os.path.dirname(os.path.abspath(__file__))
FILES = {"/": ("index.html", "text/html; charset=utf-8"), "/style.css": ("style.css", "text/css; charset=utf-8"),
         "/app.js": ("app.js", "text/javascript; charset=utf-8"), "/channel.js": ("channel.js", "text/javascript; charset=utf-8"),
         "/inter.woff2": ("inter.woff2", "font/woff2"), "/icon.svg": ("icon.svg", "image/svg+xml")}
MAX_BODY = 64 * 1024
HEADERS = {
    "Content-Security-Policy": "default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self' data:; font-src 'self'; connect-src http:; "
                               "base-uri 'none'; form-action 'none'; frame-ancestors 'none'",
    "X-Content-Type-Options": "nosniff", "X-Frame-Options": "DENY", "Referrer-Policy": "no-referrer", "Cache-Control": "no-store"}


class Guard:
    """Slows down wrong codes. 80 random bits can't be guessed, this only keeps the noise away."""
    FREE, WINDOW, NEW_CODE = 4, 900, 30

    def __init__(self, clock=time.monotonic):
        self.clock, self.lock = clock, threading.Lock()
        self.wrong: dict[str, list[float]] = {}
        self.total = 0

    def wait(self, ip: str) -> int:
        """Seconds until this device may try again."""
        with self.lock:
            now = self.clock()
            tries = self.wrong[ip] = [t for t in self.wrong.get(ip, []) if t > now - self.WINDOW]
            if not tries:
                del self.wrong[ip]
            if len(tries) < self.FREE:
                return 0
            left = tries[-1] + min(60, 2 ** (len(tries) - self.FREE + 1)) - now
            return int(left) + 1 if left > 0 else 0

    def fail(self, ip: str) -> bool:
        """-> True after so many tries that a new code is due."""
        with self.lock:
            if len(self.wrong) > 1000:
                self.wrong.clear()
            self.wrong.setdefault(ip, []).append(self.clock())
            self.total += 1
            if self.total < self.NEW_CODE:
                return False
            self.total = 0
            return True

    def good(self, ip: str) -> None:
        with self.lock:
            self.wrong.pop(ip, None)
            self.total = 0


class Site:
    """What all connections share."""

    def __init__(self, engine):
        self.engine = engine
        self.channel = channel.Channel(engine.s["code"])
        self.guard = Guard()
        self.lan = None                                   # set with the address; None = everybody who can reach it (tests)
        self.room = threading.BoundedSemaphore(48)

    def action(self, path: str, a: dict) -> dict:
        e = self.engine
        if path == "/api/state":
            return e.view()
        if path == "/api/scan":
            e.rescan()
        elif path == "/api/draft":
            e.draft(a.get("draft"))
        elif path == "/api/key":
            return e.check_key("naskey" if a.get("what") == "naskey" else "backupkey", str(a.get("disk") or ""), a.get("key"))
        elif path == "/api/review":
            return e.review(a.get("draft"))
        elif path == "/api/start":
            e.start(a.get("draft"), a.get("erase"), a.get("serious"), a.get("secrets"))
        elif path == "/api/secret":
            e.give(a.get("secrets"))
        elif path == "/api/retry":
            e.retry()
        elif path == "/api/over":
            e.over()
        elif path == "/api/log":
            return {"log": e.m.log_tail()}
        elif path == "/api/sheet":
            return e.sheet()
        elif path == "/api/done":
            if a.get("saved") is not True:
                raise Bad("Hak bitte erst ab, dass du den Notfall-Zettel sicher aufgehoben hast.")
            e.done()
        else:
            raise Bad("Unbekannte Anfrage.")
        return {}

    def message(self, path: str, ip: str, body: bytes) -> tuple[int, bytes]:
        """body = first 8 bytes of the salt | sealed message"""
        wait = self.guard.wait(ip)
        if wait:
            return 429, json.dumps({"wait": wait}).encode()
        ch = self.channel
        if body[:8] != ch.salt[:8]:
            return 409, json.dumps({"salt": ch.salt.hex()}).encode()      # after a restart; costs no try
        try:
            plain, nonce, keys = ch.read(path, body[8:])
        except channel.Refused as e:
            if str(e) == "replay":
                return 400, b'{"error": "replay"}'
            if self.guard.fail(ip) and self.engine.s["stage"] == "ask" and time.time() - self.engine.contact > 600:
                ch.change_code(self.engine.new_code())                    # nobody with the right code is at work
            return 403, json.dumps({"error": "code", "wait": self.guard.wait(ip)}).encode()
        self.guard.good(ip)
        self.engine.contact = time.time()
        try:
            a = json.loads(plain or b"{}")
            out = {"ok": True, **self.action(path, a if isinstance(a, dict) else {})}
        except Bad as e:
            out = {"ok": False, "error": str(e)}
        except Exception as e:  # noqa: BLE001
            self.engine.m.log(f"page {path}: {type(e).__name__}: {e}")
            out = {"ok": False, "error": "Das hat nicht geklappt. Versuch es bitte noch einmal."}
        return 200, ch.answer(keys, path, json.dumps(out, ensure_ascii=False).encode(), nonce)


class Handler(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    timeout = 20
    site: Site

    def setup(self):
        super().setup()
        self.inside = self.site.room.acquire(blocking=False)

    def finish(self):
        super().finish()
        if self.inside:
            self.site.room.release()

    def _welcome(self) -> bool:
        ok = self.inside
        if ok and self.site.lan:
            ip = ipaddress.ip_address(self.client_address[0])
            ok = ip in self.site.lan or ip.is_loopback
        if not ok:
            self.close_connection = True
        return ok

    def _send(self, status: int, data: bytes, kind: str = "application/json", extra: dict | None = None):
        self.send_response(status)
        for k, v in {**HEADERS, "Content-Type": kind, "Content-Length": str(len(data)), **(extra or {})}.items():
            self.send_header(k, v)
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(data)

    def do_GET(self):
        if not self._welcome():
            return
        path = self.path.split("?")[0]
        if path == "/hello":                              # may be asked from the old address after a restart: nothing secret in it
            return self._send(200, json.dumps({"app": "bcc-setup", "salt": self.site.channel.salt.hex()}).encode(), extra={"Access-Control-Allow-Origin": "*"})
        if path not in FILES:
            return self._send(404, b"Nicht gefunden", "text/plain; charset=utf-8")
        name, kind = FILES[path]
        with open(os.path.join(HERE, "web", name), "rb") as f:
            self._send(200, f.read(), kind)

    do_HEAD = do_GET

    def do_OPTIONS(self):                                 # the page of the old address may talk to the new one (every message is sealed)
        if self._welcome():
            self._send(204, b"", extra={"Access-Control-Allow-Origin": "*", "Access-Control-Allow-Headers": "content-type", "Access-Control-Max-Age": "600"})

    def do_POST(self):
        if not self._welcome():
            return
        n = self.headers.get("Content-Length") or ""
        if not n.isdigit() or int(n) > MAX_BODY or self.headers.get("Transfer-Encoding"):
            self.close_connection = True
            return self._send(413, b"{}")
        status, data = self.site.message(self.path, self.client_address[0], self.rfile.read(int(n)))
        self._send(status, data, "application/octet-stream" if status == 200 else "application/json", {"Access-Control-Allow-Origin": "*"})

    def version_string(self):
        return "BCC"

    def log_message(self, *a):
        pass


class Server(http.server.ThreadingHTTPServer):
    daemon_threads = True
    request_queue_size = 64

    def handle_error(self, request, client_address):
        pass                                              # a phone that went away in the middle


def serve(site: Site, ip: str, port: int) -> Server:
    s = Server((ip, port), type("H", (Handler,), {"site": site}))
    threading.Thread(target=s.serve_forever, kwargs={"poll_interval": 0.2}, daemon=True).start()
    return s


class Door:
    """The redirect on port 80. Once the real web server needs the port it stays shut - also if that moment came before the door was
    open: after a power cut the setup goes on at once, while the network is still being looked for."""

    def __init__(self):
        self._lock, self._server, self._shut = threading.Lock(), None, False

    def open(self, *where) -> None:
        with self._lock:
            if not self._shut and not self._server:
                self._server = redirect(*where)

    def close(self, for_good: bool = False) -> None:
        with self._lock:
            self._shut = self._shut or for_good
            if self._server:
                self._server.shutdown()
                self._server.server_close()
                self._server = None


def redirect(ip: str, to: str, port: int = 80) -> Server | None:
    """Whoever types only the address gets to the wizard - until the real web server needs port 80."""
    class H(http.server.BaseHTTPRequestHandler):
        timeout = 5

        def do_GET(self):
            self.send_response(302)
            for k, v in {"Location": to, "Cache-Control": "no-store", "Content-Length": "0", "Connection": "close"}.items():
                self.send_header(k, v)
            self.end_headers()

        def log_message(self, *a):
            pass
    try:
        s = Server((ip, port), H)
    except OSError:
        return None
    threading.Thread(target=s.serve_forever, kwargs={"poll_interval": 0.2}, daemon=True).start()
    return s
