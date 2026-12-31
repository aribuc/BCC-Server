"""bcc-dev copies what a build made as root. A link in the repository or in a build result must never make it read or
overwrite a file of the server (it would publish keys on the download page, without anybody's approval)."""
import importlib.machinery
import importlib.util
import os
import subprocess
import types

import pytest

SCRIPT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "..", "deploy", "bcc-dev")
SHA = "a" * 40


@pytest.fixture
def dev(tmp_path, monkeypatch):
    if not os.path.exists(SCRIPT):
        pytest.skip("deploy/ is not part of the sealed test copy (server/ only); runs in the full checkout")
    loader = importlib.machinery.SourceFileLoader("bcc_dev", SCRIPT)
    m = importlib.util.module_from_spec(importlib.util.spec_from_loader("bcc_dev", loader))
    loader.exec_module(m)
    for name in ("BASE", "REQ", "LOGS", "WORK", "UPLOADS", "KEYS", "CACHE", "SITE"):
        d = tmp_path / name.lower()
        d.mkdir()
        monkeypatch.setattr(m, name, str(d))
    monkeypatch.setattr(m, "STATE", str(tmp_path / "state.json"))
    (tmp_path / "site" / "updates").mkdir()
    (tmp_path / "site" / "bcc-root-ca.crt").write_text("CERT")
    m.secret = tmp_path / "secret"
    m.secret.write_text("MZ top secret key")
    for name in ("as_build", "ensure_image", "notify"):
        monkeypatch.setattr(m, name, lambda *a, **k: None)
    monkeypatch.setattr(m, "sandbox_tests", lambda *a, **k: True)
    monkeypatch.setattr(m.shutil, "chown", lambda *a, **k: None)
    monkeypatch.setattr(m, "run", lambda cmd, **k: subprocess.CompletedProcess(cmd, 0, stdout="", stderr=""))
    m.job = types.SimpleNamespace(r={"id": "20261224-120000-ab12", "sha": SHA, "notes": "", "minor": True}, say=lambda t: None, log=None)
    m.site = tmp_path / "site"
    return m


def published(m) -> str:
    """Everything that lies on the download page now."""
    return "\n".join(p.read_bytes().decode(errors="replace") for p in m.site.rglob("*") if p.is_file())


def windows_tree(tmp_path):
    w = tmp_path / "tree" / "windows"
    w.mkdir(parents=True)
    (w / "App.cs").write_text("class A {}")
    return w


def test_a_link_among_the_windows_results_is_not_published(dev, tmp_path, monkeypatch):
    w = windows_tree(tmp_path)

    def build(job, image, mounts, cmd, **k):
        (w / "out").mkdir(exist_ok=True)
        if cmd[0] == "makensis":
            (w / "out" / "bcc-sync-setup.exe").write_bytes(b"MZ setup")
        else:
            (w / "out" / "BCC-Sync.exe").symlink_to(dev.secret)
    monkeypatch.setattr(dev, "container", build)
    with pytest.raises(RuntimeError, match="Verknüpfung"):
        dev.job_windows(dev.job, str(tmp_path / "tree"))
    assert "top secret" not in published(dev)


def test_a_linked_result_folder_is_not_published(dev, tmp_path, monkeypatch):
    w = windows_tree(tmp_path)
    other = tmp_path / "elsewhere"
    other.mkdir()
    (other / "bcc-sync-setup.exe").write_text("MZ top secret setup")
    (other / "BCC-Sync.exe").write_text("MZ top secret exe")
    monkeypatch.setattr(dev, "container", lambda *a, **k: (w / "out").exists() or (w / "out").symlink_to(other))
    with pytest.raises(RuntimeError, match="Verknüpfung"):
        dev.job_windows(dev.job, str(tmp_path / "tree"))
    assert "top secret" not in published(dev)


def test_windows_results_without_links_are_published(dev, tmp_path, monkeypatch):
    w = windows_tree(tmp_path)

    def build(job, image, mounts, cmd, **k):
        (w / "out").mkdir(exist_ok=True)
        (w / "out" / ("bcc-sync-setup.exe" if cmd[0] == "makensis" else "BCC-Sync.exe")).write_bytes(b"MZ good")
    monkeypatch.setattr(dev, "container", build)
    assert "veröffentlicht" in dev.job_windows(dev.job, str(tmp_path / "tree"))
    assert (dev.site / "bcc-sync.exe").read_bytes() == b"MZ good"


def test_a_link_among_the_built_websites_does_not_reach_the_app_build(dev, tmp_path, monkeypatch):
    """The Verwaltung is built with network access and then copied into the app as root."""
    tree = tmp_path / "tree"
    (tree / "android").mkdir(parents=True)

    def web(*a, **k):
        d = tree / "web" / "dist" / "admin" / "assets"
        d.mkdir(parents=True)
        (d / "index.js").symlink_to(dev.secret)
    monkeypatch.setattr(dev, "container", web)
    with pytest.raises(RuntimeError, match="Verknüpfung"):
        dev.job_android(dev.job, str(tree))
    assert not [p for p in (tree / "android").rglob("*") if p.is_file() and "top secret" in p.read_text()]


def test_a_linked_app_is_not_signed(dev, tmp_path, monkeypatch):
    tree = tmp_path / "tree"
    (tree / "android").mkdir(parents=True)
    monkeypatch.setattr(dev, "build_web", lambda job, t: (tree / "web" / "dist" / "admin").mkdir(parents=True))

    def gradle(*a, **k):
        d = tree / "android" / "app" / "build" / "outputs" / "apk" / "release"
        d.mkdir(parents=True)
        (d / "app-release-unsigned.apk").symlink_to(dev.secret)
    monkeypatch.setattr(dev, "container", gradle)
    with pytest.raises(RuntimeError, match="Verknüpfung"):
        dev.job_android(dev.job, str(tree))


def test_a_commit_with_a_link_is_refused(dev, tmp_path, monkeypatch):
    """e.g. android/app/src/main/assets -> /srv/www: the build would replace the live website."""
    def tar(cmd, **k):
        dest = cmd[cmd.index("-C") + 1]
        os.symlink("/srv/www", os.path.join(dest, "assets"))
        return subprocess.CompletedProcess(cmd, 0)
    monkeypatch.setattr(dev, "run", tar)
    monkeypatch.setattr(dev.subprocess, "Popen", lambda *a, **k: types.SimpleNamespace(stdout=None, returncode=0, wait=lambda: 0))
    with pytest.raises(RuntimeError, match="Verknüpfung"):
        dev.export(SHA, str(tmp_path / "work" / "x"))
