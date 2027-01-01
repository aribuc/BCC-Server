"""Protection against floods (DoS): a token bucket per client IP."""
import threading
import time

from starlette.responses import JSONResponse


# ---------------------------------------------------------------- rate limit (per client IP, token bucket)
RATE = 40.0      # requests per second on average
BURST = 400      # short bursts are fine (e.g. a grid with many thumbnails)


def say(text: str) -> str:
    """Text from outside for one line of the log. fail2ban shuts out whoever stands in a line "RATE LIMIT from ...": only the
    server itself may write one, else any device could have another one (or the router) shut out."""
    return "".join(ch if ch.isprintable() else " " for ch in text).replace("RATE LIMIT", "RATE-LIMIT")


# Largest body of a request. A body is read completely before anybody looks at who sent it: without a limit one huge request
# without any sign-in fills the memory of the server. Files come in pieces of 4 MB, bookmarks in up to 500 at a time.
MAX_BODY = {"": 8 * 1024 * 1024, "/api/browser/push": 64 * 1024 * 1024}


def _limited(receive, limit: int):
    """For a request that does not say how long it is: beyond the limit it counts as broken off."""
    seen = 0

    async def part():
        nonlocal seen
        m = await receive()
        seen += len(m.get("body") or b"")
        return m if seen <= limit else {"type": "http.disconnect"}
    return part


class RateLimit:
    """Plain ASGI middleware (keeps upload streaming intact). Too many requests from one address -> 429,
    logged as "RATE LIMIT from <ip>" so fail2ban can block that address for a while."""

    def __init__(self, app):
        self.app = app
        self.buckets: dict[str, list[float]] = {}
        self.logged: dict[str, float] = {}
        self.lock = threading.Lock()

    async def __call__(self, scope, receive, send):
        if scope["type"] != "http":
            return await self.app(scope, receive, send)
        headers = dict(scope.get("headers") or [])
        xff = headers.get(b"x-forwarded-for", b"").decode("latin-1")
        ip = xff.split(",")[-1].strip() if xff else (scope.get("client") or ("?",))[0]
        now = time.monotonic()
        with self.lock:
            tokens, last = self.buckets.get(ip, [BURST, now])
            tokens = min(BURST, tokens + (now - last) * RATE)
            allowed = tokens >= 1
            self.buckets[ip] = [tokens - 1 if allowed else tokens, now]
            if len(self.buckets) > 5000:                     # forget idle addresses
                self.buckets = {k: v for k, v in self.buckets.items() if now - v[1] < 60}
            log = not allowed and now - self.logged.get(ip, 0) > 10
            if log:
                self.logged[ip] = now
        if allowed:
            limit = MAX_BODY.get(scope.get("path", ""), MAX_BODY[""])
            size = headers.get(b"content-length", b"")
            if size.isdigit() and int(size) > limit:
                return await JSONResponse({"detail": "Too large."}, status_code=413, headers={"Connection": "close"})(scope, receive, send)
            return await self.app(scope, receive if size.isdigit() else _limited(receive, limit), send)
        if log:
            print(f"RATE LIMIT from {say(ip)} ({say(scope.get('path') or '')})", flush=True)
        resp = JSONResponse({"detail": "Too many requests. Please wait a moment."}, status_code=429, headers={"Retry-After": "5"})
        await resp(scope, receive, send)
