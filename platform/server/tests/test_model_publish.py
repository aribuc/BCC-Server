"""bcc-app-publish --model: KI models for the Gallerie editor go to /updates/models/ (Stufe 4)."""
import hashlib
import importlib.machinery
import importlib.util
import json
import os

import pytest

HERE = os.path.dirname(os.path.abspath(__file__))
SCRIPT = os.path.join(HERE, "..", "..", "deploy", "bcc-app-publish")


@pytest.fixture
def pub(tmp_path, monkeypatch):
    if not os.path.exists(SCRIPT):
        pytest.skip("deploy/ is not part of the sealed test copy (server/ only); runs in the full checkout")
    loader = importlib.machinery.SourceFileLoader("bcc_app_publish", SCRIPT)
    spec = importlib.util.spec_from_loader("bcc_app_publish", loader)
    m = importlib.util.module_from_spec(spec)
    loader.exec_module(m)
    site = tmp_path / "site"
    monkeypatch.setattr(m, "MODELS", str(site / "updates" / "models"))
    monkeypatch.setattr(m, "MODELS_INDEX", str(site / "updates" / "models.json"))
    m.site = site
    return m


def onnx(tmp_path, body=b"model-bytes", name="m.onnx"):
    p = tmp_path / name
    p.write_bytes(b"\x08\x07" + body)
    return str(p), hashlib.sha256(p.read_bytes()).hexdigest()


def index(m):
    return json.loads((m.site / "updates" / "models.json").read_text())


def test_publish_model_writes_file_and_index(pub, tmp_path):
    p, sha = onnx(tmp_path)
    name = pub.publish_model("migan", p, sha)
    assert name == f"migan-{sha[:8]}.onnx"
    assert index(pub) == {"migan": {"file": name, "sha256": sha, "size": os.path.getsize(p)}}
    assert (pub.site / "updates" / "models" / name).read_bytes() == open(p, "rb").read()


def test_wrong_sha_is_refused(pub, tmp_path):
    p, sha = onnx(tmp_path)
    with pytest.raises(SystemExit):
        pub.publish_model("migan", p, "0" * 64)
    assert not (pub.site / "updates").exists() or not os.listdir(pub.site / "updates" / "models")


@pytest.mark.parametrize("bad", ["Migan", "a", "../x", "x/y", ""])
def test_bad_name_refused(pub, tmp_path, bad):
    p, sha = onnx(tmp_path)
    with pytest.raises(SystemExit):
        pub.publish_model(bad, p, sha)


def test_not_onnx_refused(pub, tmp_path):
    p = tmp_path / "z.onnx"
    p.write_bytes(b"PK\x03\x04zip")
    with pytest.raises(SystemExit):
        pub.publish_model("migan", str(p), hashlib.sha256(p.read_bytes()).hexdigest())


def test_replace_keeps_new_removes_old(pub, tmp_path):
    p1, s1 = onnx(tmp_path, b"one", "a.onnx")
    p2, s2 = onnx(tmp_path, b"two", "b.onnx")
    n1 = pub.publish_model("modnet", p1, s1)
    n2 = pub.publish_model("modnet", p2, s2)
    files = os.listdir(pub.site / "updates" / "models")
    assert files == [n2] and n1 != n2
    assert index(pub)["modnet"]["sha256"] == s2


def test_other_models_stay(pub, tmp_path):
    p1, s1 = onnx(tmp_path, b"one", "a.onnx")
    p2, s2 = onnx(tmp_path, b"two", "b.onnx")
    pub.publish_model("migan", p1, s1)
    pub.publish_model("modnet", p2, s2)
    assert set(index(pub)) == {"migan", "modnet"}


def test_size_cap(pub, tmp_path, monkeypatch):
    monkeypatch.setattr(pub, "MAX_MODEL", 10)
    p, sha = onnx(tmp_path, b"x" * 20)
    with pytest.raises(SystemExit):
        pub.publish_model("migan", p, sha)


def test_fetch_loads_only_what_is_missing(pub, tmp_path, monkeypatch):
    up = tmp_path / "uploads"
    up.mkdir()
    monkeypatch.setattr(pub, "UPLOADS", str(up))
    a, sa = onnx(tmp_path, b"one", "a.onnx")
    b, sb = onnx(tmp_path, b"two", "b.onnx")
    lst = tmp_path / "models.txt"

    def fetch(*models):
        lst.write_text("# comment\n\n" + "".join(f"{n} {s} file://{p}\n" for n, s, p in models))
        pub.fetch_models(str(lst))
        assert not os.listdir(up)

    fetch(("modnet", sa, a), ("lama", sb, b))
    assert {n: x["sha256"] for n, x in index(pub).items()} == {"modnet": sa, "lama": sb}
    # both are here: the address is not even opened
    fetch(("modnet", sa, "/gone"), ("lama", sb, "/gone"))
    # the file is gone (restored server), or the list names a newer one: loaded again
    os.remove(pub.site / "updates" / "models" / index(pub)["lama"]["file"])
    fetch(("modnet", sb, b), ("lama", sb, b))
    assert {n: x["sha256"] for n, x in index(pub).items()} == {"modnet": sb, "lama": sb}
    assert len(os.listdir(pub.site / "updates" / "models")) == 2
    # a power cut left an empty file behind: loaded again
    path = pub.site / "updates" / "models" / index(pub)["lama"]["file"]
    path.write_bytes(b"")
    fetch(("modnet", sb, b), ("lama", sb, b))
    assert path.stat().st_size == index(pub)["lama"]["size"]


def test_failed_fetch_ends_with_an_error_and_keeps_the_old_model(pub, tmp_path, monkeypatch):
    monkeypatch.setattr(pub, "UPLOADS", str(tmp_path))
    a, sa = onnx(tmp_path, b"one", "a.onnx")
    pub.publish_model("lama", a, sa)
    lst = tmp_path / "models.txt"
    before = sorted(os.listdir(tmp_path)) + ["models.txt"]
    for line in (f"lama {'0' * 64} file://{a}", f"lama {'0' * 64} file:///gone", f"lama {'0' * 64} http://127.0.0.1:9/x"):
        lst.write_text(line + "\n")
        with pytest.raises(SystemExit) as e:       # systemd tries again later
            pub.fetch_models(str(lst))
        assert e.value.code == 1
        assert index(pub)["lama"]["sha256"] == sa
        assert sorted(os.listdir(tmp_path)) == sorted(before)
    monkeypatch.setattr(pub, "MAX_MODEL", 3)
    lst.write_text(f"lama {'0' * 64} file://{a}\n")
    with pytest.raises(SystemExit):
        pub.fetch_models(str(lst))
    assert sorted(os.listdir(tmp_path)) == sorted(before)


def test_the_real_list_is_well_formed(pub):
    with open(os.path.join(os.path.dirname(SCRIPT), "models.txt")) as f:
        rows = [x.split() for x in f if not x.startswith("#")]
    assert {r[0] for r in rows} == {"modnet", "sky", "lama"}
    for name, sha, url in rows:
        assert pub.MODEL_RE.match(name) and len(sha) == 64 and url.startswith("https://") and "/resolve/main/" not in url
