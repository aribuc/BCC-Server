"""Nobody can fill the memory of the server with one huge request (a login needs no sign-in, and its body is read first)."""
import asyncio

from conftest import H


def ask(app, headers, parts):
    """Runs one request against the app. -> (status, bytes of the body the server took)"""
    taken, status = [0], [None]

    async def receive():
        if taken[0] >= len(parts):
            return {"type": "http.disconnect"}
        taken[0] += 1
        return {"type": "http.request", "body": parts[taken[0] - 1], "more_body": taken[0] < len(parts)}

    async def send(m):
        if m["type"] == "http.response.start":
            status[0] = m["status"]
    scope = {"type": "http", "asgi": {"version": "3.0"}, "http_version": "1.1", "method": "POST", "scheme": "https", "path": "/api/nas/login",
             "raw_path": b"/api/nas/login", "query_string": b"", "root_path": "", "client": ("10.0.0.9", 1), "server": ("x", 443),
             "headers": [(b"content-type", b"application/json"), (b"x-bcc-request", b"1"), *headers]}
    asyncio.run(app(scope, receive, send))
    return status[0], sum(len(p) for p in parts[:taken[0]])


def test_huge_bodies_are_refused(client):
    from bcc.main import app
    mb = b" " * 1024 * 1024
    status, taken = ask(app, [(b"content-length", str(500 * len(mb)).encode())], [mb] * 40)
    assert status == 413 and taken == 0
    status, taken = ask(app, [], [mb] * 40)                       # says no length
    assert status in (400, 413) and taken <= 10 * len(mb)
    status, _ = ask(app, [(b"content-length", b"quatsch")], [b"{}"])
    assert status in (400, 422)


def test_the_largest_allowed_uploads_still_fit(client, env):
    from test_store import CHUNK, b, mkfile, person
    anna = person(client, "anna", "4817")
    client.post("/api/store/spaces", json={"id": "own:anna", "pub": b("sp"), "wrap": b("w")}, headers=anna)
    mkfile(client, anna, size=CHUNK)
    assert client.put("/api/store/prefs/backup-skip", json={"blob": "A" * 1024 * 1024}, headers=anna).status_code == 200
    # bookmarks come in up to 500 at a time
    r = client.post("/api/browser/push", content=b" " * (30 * 1024 * 1024) + b"{}", headers={**H, "content-type": "application/json"})
    assert r.status_code in (401, 422)
