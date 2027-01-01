"""NAS disk dropped out: the API answers 503 with a clear message instead of a 500 traceback."""
import pytest

from bcc import config, quota
from conftest import H, add_user


def login(client, name, pin):
    r = client.post("/api/nas/login", json={"name": name, "password": pin}, headers=H)
    assert r.status_code == 200, r.text
    client.cookies.clear()
    return {**H, "Authorization": "Bearer " + r.json()["token"]}


def test_missing_nas_disk_gives_503(client, env, monkeypatch):
    add_user("anna", "4817")
    hdr = login(client, "anna", "4817")

    def gone(*a, **kw):
        raise FileNotFoundError(2, "No such file or directory", config.STORE)

    monkeypatch.setattr(quota, "summary", gone)
    r = client.get("/api/nas/usage", headers=hdr)
    assert r.status_code == 503
    assert "disk with your files" in r.json()["detail"]


def test_other_missing_files_stay_500(client, env, monkeypatch):
    add_user("anna", "4817")
    hdr = login(client, "anna", "4817")

    def other(*a, **kw):
        raise FileNotFoundError(2, "No such file or directory", "/etc/something")

    monkeypatch.setattr(quota, "summary", other)
    with pytest.raises(FileNotFoundError):        # not turned into 503: a real bug stays visible
        client.get("/api/nas/usage", headers=hdr)
