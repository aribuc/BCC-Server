"""disk_total must work after the E2E changeover removed the plaintext tree /srv/nas/users."""
from bcc import config, quota


def test_disk_total_without_users_dir(tmp_path, monkeypatch):
    store = tmp_path / "store"
    store.mkdir()
    monkeypatch.setattr(config, "NAS_USERS", str(tmp_path / "users-gone"))
    monkeypatch.setattr(config, "STORE", str(store))
    assert quota.disk_total() > 0


def test_disk_total_falls_back_to_mount(tmp_path, monkeypatch):
    monkeypatch.setattr(config, "NAS_USERS", str(tmp_path / "a"))
    monkeypatch.setattr(config, "STORE", str(tmp_path / "b"))
    monkeypatch.setattr(config, "NAS_MOUNT", str(tmp_path))
    assert quota.disk_total() > 0
