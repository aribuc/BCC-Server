"""Stufe 4: the KI models must be reachable from the NAS web app host, not only from the start page."""
import re
from pathlib import Path

import pytest

_FILE = Path(__file__).resolve().parents[2] / "deploy" / "Caddyfile"
if not _FILE.exists():
    pytest.skip("deploy/ is not part of the sealed test copy (server/ only); runs in the full checkout", allow_module_level=True)
CADDY = _FILE.read_text(encoding="utf-8")


def snippet(name: str) -> str:
    m = re.search(r"^\(" + re.escape(name) + r"\) \{\n(.*?)\n\}", CADDY, re.S | re.M)
    assert m, name
    return m.group(1)


def test_app_hosts_serve_models():
    app = snippet("app")
    assert "import models" in app
    models = snippet("models")
    assert "/updates/models.json" in models and "/updates/models/*" in models
    assert "root * /srv/site" in models and "file_server" in models
    # nothing else of /srv/site (apks, updates) leaks onto the app hosts
    assert "/updates/*" not in models and "/apps/*" not in models


def test_encrypted_files_never_become_the_website():
    """Only the worker in the browser can decrypt /e2e/…; past it a download saved index.html as "photo.jpg"."""
    app = snippet("app")
    assert "handle /e2e/* {\n\t\trespond 404\n\t}" in app and app.index("/e2e/*") < app.index("try_files")


def test_models_route_before_spa_fallback():
    app = snippet("app")
    assert app.index("import models") < app.index("try_files")


def test_pages_are_always_fetched_fresh():
    """22.12.2026: the start page kept its old colours after an update, because browsers were allowed to keep it."""
    for name in ("home", "app"):
        body = snippet(name)
        assert '@page not path /assets/*\n\t\theader @page Cache-Control "no-cache"' in body, name
        assert 'header @assets Cache-Control "public, max-age=31536000, immutable"' in body, name
    for host in ("bcc.home.arpa", "https://192.168.178.89"):
        assert re.search(r"^" + re.escape(host) + r" \{\n(\t.*\n)*\timport home\n\}", CADDY, re.M), host
    # no page outside these two snippets falls back to index.html without that rule
    assert CADDY.count("try_files {path} /index.html") == 2


def test_browser_extensions_have_their_type():
    """Without it a browser only saves the file instead of offering to install it; the app hosts do not serve them at all."""
    body = snippet("downloads")
    for ending, kind in (("crx", "application/x-chrome-extension"), ("xpi", "application/x-xpinstall")):
        assert f"@{ending} path /apps/*.{ending}\n\t\theader @{ending} Content-Type {kind}\n" in body
    assert "@appfiles {\n\t\t\tpath /apps/*\n\t\t\tnot path *.xpi\n\t\t}\n\t\theader @appfiles Content-Disposition attachment" in body
    assert "/updates/*" in body and "import downloads" in snippet("home") and "import downloads" not in snippet("app")
