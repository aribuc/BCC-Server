"""bcc-app-publish: which files are taken as a browser extension, and what the browsers get to update it by themselves."""
import base64
import hashlib
import io
import json
import os
import stat
import tarfile
import zipfile
from xml.etree import ElementTree

import pytest
from test_model_publish import pub  # noqa: F401 - loads the script


def make(tmp_path, files, name="x.zip"):
    p = tmp_path / name
    with zipfile.ZipFile(p, "w") as z:
        for n, text in files.items():
            z.writestr(n, text)
    return str(p)


@pytest.fixture
def me(monkeypatch):
    if os.getuid() == 0:
        pytest.skip("files of root are refused on purpose")
    monkeypatch.setenv("SUDO_UID", str(os.getuid()))


@pytest.mark.parametrize("path", ["manifest.json", "BCC-Browser-Sync/manifest.json"])
def test_extension(pub, me, tmp_path, path):  # noqa: F811
    assert pub.check_file("browser", make(tmp_path, {path: '{"manifest_version": 3}', "a.js": ""})) == ".zip"


@pytest.mark.parametrize("files", [{"a.txt": "x"}, {"a/b/manifest.json": '{"manifest_version": 3}'}, {"manifest.json": "{}"}, {"manifest.json": "kaputt"}])
def test_no_extension(pub, me, tmp_path, files):  # noqa: F811
    with pytest.raises(SystemExit):
        pub.check_file("browser", make(tmp_path, files))


def test_zip_only_for_browsers(pub, me, tmp_path):  # noqa: F811
    z = make(tmp_path, {"manifest.json": '{"manifest_version": 3}'})
    for p in ("windows", "linux", "android"):
        with pytest.raises(SystemExit):
            pub.check_file(p, z)
    (tmp_path / "no.zip").write_text("hallo")
    with pytest.raises(SystemExit):
        pub.check_file("browser", str(tmp_path / "no.zip"))


# ---------------------------------------------------------------- Linux: the start page shows the command that fits
def tgz(path, names):
    with tarfile.open(path, "w:gz") as t:
        for n in names:
            info = tarfile.TarInfo(n)
            info.size = 2
            t.addfile(info, io.BytesIO(b"x\n"))
    return str(path)


LINUX = [("a-1-x86_64.pkg.tar.zst", b"\x28\xb5\x2f\xfd rest", ".pkg.tar.zst", "pacman"), ("a.deb", b"!<arch>\n rest", ".deb", "deb"),
         ("A.AppImage", b"\x7fELF rest", ".appimage", "appimage"), ("a.pkg.tar.gz", [".BUILDINFO", ".PKGINFO", "usr/bin/a"], ".pkg.tar.gz", "pacman"),
         ("a.tar.gz", [".MTREE", ".PKGINFO", "usr/bin/a"], ".tar.gz", "pacman"), ("b.tar.gz", ["a-1", "a-1/PKGBUILD"], ".tar.gz", "pkgbuild"),
         ("c.tar.gz", ["a-1/README", "a-1/x/PKGBUILD"], ".tar.gz", "archive")]


@pytest.mark.parametrize("name, data, ext, kind", LINUX)
def test_linux_kinds(site, pub, tmp_path, name, data, ext, kind):  # noqa: F811
    p = tmp_path / name
    p.write_bytes(data) if isinstance(data, bytes) else tgz(p, data)
    assert pub.check_file("linux", str(p)) == ext
    pub.publish("prog", "linux", str(p), "1.0.0", "Programm", "Neu", False)
    m = json.load(open(pub.INDEX))["apps"][0]["platforms"]["linux"]
    assert (m["kind"], m["url"]) == (kind, f"/apps/prog/linux/prog-1.0.0{ext}")


@pytest.mark.parametrize("name", ["a.pkg.tar.zst", "a.pkg.tar.gz", "a.tar.gz", "a.deb", "a.AppImage", "a.rpm"])
def test_linux_wrong_content(site, pub, tmp_path, name):  # noqa: F811
    (tmp_path / name).write_bytes(b"hallo welt")
    with pytest.raises(SystemExit):
        pub.check_file("linux", str(tmp_path / name))


def test_older_entries_learn_their_kind(site, pub, tmp_path):  # noqa: F811
    pub.publish("prog", "linux", tgz(tmp_path / "a.tar.gz", [".PKGINFO"]), "1.0.0", "Programm", "Neu", False)
    at = os.path.join(pub.MANIFESTS, "prog-linux.json")
    m = json.load(open(at))
    del m["kind"]
    json.dump(m, open(at, "w"))
    pub.main(["--reindex"])
    assert json.load(open(at))["kind"] == json.load(open(pub.INDEX))["apps"][0]["platforms"]["linux"]["kind"] == "pacman"


def test_name_is_kept_for_another_platform(site, pub, tmp_path):  # noqa: F811
    (tmp_path / "a.exe").write_bytes(b"MZ rest")
    pub.publish("prog", "windows", str(tmp_path / "a.exe"), "1.0.0", "Mein Programm", "Neu", False)
    pub.publish("prog", "linux", tgz(tmp_path / "a.tar.gz", ["x"]), "1.0.0", "", "Neu", False)
    assert json.load(open(os.path.join(pub.MANIFESTS, "prog-linux.json")))["name"] == "Mein Programm"


# ---------------------------------------------------------------- what a browser needs to update an extension by itself
HOST = "https://192.168.178.89"


@pytest.fixture
def site(pub, me, monkeypatch, tmp_path):  # noqa: F811
    pytest.importorskip("cryptography")
    for name, path in {"SITE": "", "APPS": "apps", "MANIFESTS": "updates/apps", "INDEX": "updates/apps.json", "BROWSER": "updates/browser"}.items():
        monkeypatch.setattr(pub, name, str(pub.site / path) if path else str(pub.site))
    monkeypatch.setattr(pub, "KEYS", str(tmp_path / "keys" / "browser"))
    return pub.site


def ext(tmp_path, version, folder="BCC-Browser-Sync/", **more):
    m = {"manifest_version": 3, "name": "Test", "version": version, "minimum_chrome_version": "120", **more}
    return make(tmp_path, {f"{folder}manifest.json": json.dumps(m), f"{folder}background.js": "// ü\n" * 50}, f"in-{version}.zip")


def put(pub, path, version, platform="browser"):  # noqa: F811
    pub.publish("browser-sync", platform, path, version, "BCC Browser-Sync", "Neu", False)


def read_crx(data):
    """Reads a CRX3 file as a browser does: the signature must fit the public key, and the key the id."""
    from cryptography.hazmat.primitives import hashes, serialization
    from cryptography.hazmat.primitives.asymmetric import padding

    def fields(b):
        def varint():
            nonlocal i
            n = shift = 0
            while True:
                c, i = b[i], i + 1
                n, shift = n | (c & 127) << shift, shift + 7
                if c < 128:
                    return n
        i, out = 0, {}
        while i < len(b):
            tag, size = varint(), varint()
            assert tag & 7 == 2
            out[tag >> 3], i = b[i:i + size], i + size
        return out

    assert data[:8] == b"Cr24\x03\0\0\0"
    size = int.from_bytes(data[8:12], "little")
    head, archive = fields(data[12:12 + size]), data[12 + size:]
    assert set(head) == {2, 10000}
    proof, signed = fields(head[2]), head[10000]
    serialization.load_der_public_key(proof[1]).verify(
        proof[2], b"CRX3 SignedData\0" + len(signed).to_bytes(4, "little") + signed + archive, padding.PKCS1v15(), hashes.SHA256())
    raw = hashlib.sha256(proof[1]).digest()[:16]
    assert fields(signed) == {1: raw}
    return raw.hex().translate(str.maketrans("0123456789abcdef", "abcdefghijklmnop")), proof[1], zipfile.ZipFile(io.BytesIO(archive))


def listed(site):
    app = ElementTree.parse(site / "updates/browser/browser-sync.xml").getroot().find("{*}app")
    return app.get("appid"), dict(app.find("{*}updatecheck").attrib)


def test_browser_can_update_by_itself(pub, site, tmp_path):  # noqa: F811
    put(pub, ext(tmp_path, "1.2.0"), "1.2.0")
    m = json.loads((site / "updates/apps/browser-sync-browser.json").read_text())
    data = (site / m["crx"][1:]).read_bytes()
    ident, key, z = read_crx(data)
    assert ident == m["id"] and sorted(z.namelist()) == ["background.js", "manifest.json"]
    inside = json.loads(z.read("manifest.json"))
    assert (inside["key"], inside["update_url"]) == (base64.b64encode(key).decode(), f"{HOST}/updates/browser/browser-sync.xml")
    # the list the browser reads
    assert listed(site) == (ident, {"codebase": f"{HOST}{m['crx']}", "version": "1.2.0", "hash_sha256": hashlib.sha256(data).hexdigest(),
                                    "prodversionmin": "120"})
    # Android gets the very same package under another name; loaded by hand it has the same id
    assert (site / m["android"][1:]).read_bytes() == data and m["android"].endswith("-android.zip")
    hand = (site / m["url"][1:]).read_bytes()
    assert (m["sha256"], m["size"]) == (hashlib.sha256(hand).hexdigest(), len(hand))
    with zipfile.ZipFile(io.BytesIO(hand)) as h:
        assert json.loads(h.read("BCC-Browser-Sync/manifest.json")) == inside
    assert json.loads((site / "updates/apps.json").read_text())["apps"][0]["platforms"]["browser"] == m


def test_same_id_for_every_version(pub, site, tmp_path, capsys):  # noqa: F811
    put(pub, ext(tmp_path, "1.9.0"), "1.9.0")
    first = listed(site)[0]
    put(pub, ext(tmp_path, "1.10.0", folder=""), "1.10.0")
    assert listed(site)[0] == first and listed(site)[1]["version"] == "1.10.0"
    pub.remove("browser-sync", None)
    assert not (site / "updates/browser/browser-sync.xml").exists()
    put(pub, ext(tmp_path, "2.0"), "2.0")
    assert listed(site)[0] == first
    # the key is for the server only: neither shown nor published
    pem = tmp_path / "keys/browser/browser-sync.pem"
    assert stat.S_IMODE(pem.stat().st_mode) == 0o600 and stat.S_IMODE(pem.parent.stat().st_mode) == 0o700
    secret = pem.read_text().splitlines()[1]
    out = capsys.readouterr()
    assert "PRIVATE" not in out.out + out.err and secret not in out.out + out.err
    assert not any(b"PRIVATE" in f.read_bytes() for f in site.rglob("*") if f.is_file())


def test_lost_key_is_not_replaced(pub, site, tmp_path, capsys):  # noqa: F811
    put(pub, ext(tmp_path, "1.2.0"), "1.2.0")
    before = {f: f.read_bytes() for f in site.rglob("*") if f.is_file()}
    pem = tmp_path / "keys/browser/browser-sync.pem"
    pem.rename(tmp_path / "away.pem")
    with pytest.raises(SystemExit):
        put(pub, ext(tmp_path, "1.3.0"), "1.3.0")
    assert "from the backup" in capsys.readouterr().err and not pem.exists()
    # the key of another extension does not fit either
    pub.extension_key("other", None)
    (tmp_path / "keys/browser/other.pem").rename(pem)
    with pytest.raises(SystemExit):
        put(pub, ext(tmp_path, "1.3.0"), "1.3.0")
    assert {f: f.read_bytes() for f in site.rglob("*") if f.is_file()} == before


@pytest.mark.parametrize("inside, version, more", [
    ("1.2.0", "1.2.0", {}), ("1.2", "1.2", {}), ("1.1.9", "1.1.9", {}),         # not newer than 1.2.0
    ("1.3.0", "1.4.0", {}), ("1.3.0-beta", "1.3.0-beta", {}), ("1.03.0", "1.03.0", {}), ("1.70000", "1.70000", {}),
    ("1.3.0", "1.3.0", {"browser_specific_settings": {"gecko": {"id": "x@y"}}})])
def test_browser_would_not_take_it(pub, site, tmp_path, inside, version, more):  # noqa: F811
    put(pub, ext(tmp_path, "1.2.0"), "1.2.0")
    before = {f: f.read_bytes() for f in site.rglob("*") if f.is_file()}
    with pytest.raises(SystemExit):
        put(pub, ext(tmp_path, inside, **more), version)
    assert {f: f.read_bytes() for f in site.rglob("*") if f.is_file()} == before


def test_files_outside_of_the_folder(pub, site, tmp_path):  # noqa: F811
    m = json.dumps({"manifest_version": 3, "name": "Test", "version": "1.0"})
    for files in ({"a/manifest.json": m, "b.js": ""}, {"manifest.json": m, "../b.js": ""}):
        with pytest.raises(SystemExit):
            put(pub, make(tmp_path, files), "1.0")
    assert not list((site / "apps/browser-sync/browser").iterdir())


def test_keeps_two_versions(pub, site, tmp_path):  # noqa: F811
    for n, v in enumerate(("1.0", "1.1", "1.2", "1.3")):
        put(pub, ext(tmp_path, v), v)
        for f in (site / "apps/browser-sync/browser").iterdir():
            if f"-{v}" in f.name:
                os.utime(f, (1000 + n, 1000 + n))
    assert sorted(f.name for f in (site / "apps/browser-sync/browser").iterdir()) == [
        f"browser-sync-{v}{e}" for v in ("1.2", "1.3") for e in ("-android.zip", ".crx", ".zip")]


def xpi(tmp_path, version, signed=True, **gecko):
    m = {"manifest_version": 3, "version": version, "browser_specific_settings": {"gecko": {
        "id": "browser-sync@bcc.home.arpa", "strict_min_version": "140.0", "update_url": f"{HOST}/updates/browser/browser-sync-firefox.json", **gecko}}}
    return make(tmp_path, {"manifest.json": json.dumps(m), **({"META-INF/mozilla.rsa": "x"} if signed else {})}, f"in-{version}.xpi")


def test_firefox(pub, site, tmp_path):  # noqa: F811
    path = xpi(tmp_path, "1.2.0")
    put(pub, path, "1.2.0", "firefox")
    with open(path, "rb") as f:
        data = f.read()
    assert (site / "apps/browser-sync/firefox/browser-sync-1.2.0.xpi").read_bytes() == data      # as Mozilla signed it
    assert json.loads((site / "updates/browser/browser-sync-firefox.json").read_text()) == {"addons": {"browser-sync@bcc.home.arpa": {"updates": [{
        "version": "1.2.0", "update_link": f"{HOST}/apps/browser-sync/firefox/browser-sync-1.2.0.xpi",
        "update_hash": f"sha256:{hashlib.sha256(data).hexdigest()}", "applications": {"gecko": {"strict_min_version": "140.0"}}}]}}}
    put(pub, ext(tmp_path, "1.2.0"), "1.2.0")                                                    # both next to each other
    assert set(json.loads((site / "updates/apps.json").read_text())["apps"][0]["platforms"]) == {"browser", "firefox"}
    for bad in (xpi(tmp_path, "1.3.0", signed=False), xpi(tmp_path, "1.3.0", update_url="https://example.org/x.json"), xpi(tmp_path, "1.3.0", id="other@x")):
        with pytest.raises(SystemExit):
            put(pub, bad, "1.3.0", "firefox")
    pub.remove("browser-sync", "firefox")
    assert [f.name for f in (site / "updates/browser").iterdir()] == ["browser-sync.xml"]
