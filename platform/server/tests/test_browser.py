"""BCC Browser-Sync (/api/browser): sealed records, feed, conflicts, separation of persons."""
import pytest
from conftest import H
from test_store import anna, b, ben  # noqa: F401 - fixtures (a person with an own space, session of another app)

U = "/api/browser"


def session(name, ip="127.0.0.1", device=None):
    from bcc import auth
    return {**H, "Authorization": "Bearer " + auth.create_session(name, "browser", ip, "Mozilla/5.0 (X11; Linux x86_64) Chrome/159.0.0.0", device)}


@pytest.fixture()
def pc(client, anna):  # noqa: F811
    return session("anna")


@pytest.fixture()
def pc_ben(client, ben):  # noqa: F811
    return session("ben")


def epoch(client, hdr):
    return client.get(f"{U}/changes", headers=hdr).json()["epoch"]


def push(client, hdr, items, ep=None, status=200):
    r = client.post(f"{U}/push", json={"epoch": ep or epoch(client, hdr), "items": items}, headers=hdr)
    assert r.status_code == status, r.text
    return r.json()


def test_feed_and_conflicts(client, pc):
    r = push(client, pc, [{"id": "b:one", "blob": b("1"), "base": 0}, {"id": "t:pc", "blob": b("tabs")}])
    assert [d["seq"] for d in r["done"]] == [1, 2] and r["conflicts"] == []
    f = client.get(f"{U}/changes", headers=pc).json()
    assert [(i["id"], i["blob"]) for i in f["items"]] == [("b:one", b("1")), ("t:pc", b("tabs"))] and f["seq"] == 2 and not f["more"]
    # a second device that knows seq 1 wins once, the other one with the same number has to merge first
    assert push(client, pc, [{"id": "b:one", "blob": b("2"), "base": 1}])["done"] == [{"id": "b:one", "seq": 3}]
    assert push(client, pc, [{"id": "b:one", "blob": b("3"), "base": 1}, {"id": "b:two", "blob": b("x"), "base": 0}])["conflicts"] == ["b:one"]
    assert [i["id"] for i in client.get(f"{U}/changes?since=2", headers=pc).json()["items"]] == ["b:one", "b:two"]


def test_deleted_records(client, pc):
    push(client, pc, [{"id": "b:one", "blob": b("1"), "base": 0}])
    assert push(client, pc, [{"id": "b:one", "blob": None, "base": 1}, {"id": "h:never", "blob": None}])["done"] == [
        {"id": "b:one", "seq": 2}, {"id": "h:never", "seq": 0}]
    assert client.get(f"{U}/changes?since=1", headers=pc).json()["items"] == [{"id": "b:one", "blob": None, "seq": 2}]
    new = client.get(f"{U}/changes", headers=pc).json()
    assert new["items"] == [] and new["seq"] == 2
    again = client.get(f"{U}/changes?deleted=1", headers=pc).json()     # was away for a while: must hear about it
    assert again["items"] == [{"id": "b:one", "blob": None, "seq": 2}]


def test_pages(client, pc):
    for k in range(3):
        push(client, pc, [{"id": f"h:{k}-{i}", "blob": b("v")} for i in range(500)])
    a = client.get(f"{U}/changes", headers=pc).json()
    assert len(a["items"]) == 1000 and a["more"] and a["seq"] == 1000
    z = client.get(f"{U}/changes?since={a['seq']}", headers=pc).json()
    assert len(z["items"]) == 500 and not z["more"] and z["seq"] == 1500


def test_wipe_starts_a_new_epoch(client, pc):
    old = epoch(client, pc)
    push(client, pc, [{"id": "b:one", "blob": b("1"), "base": 0}])
    assert client.delete(U, headers=pc).status_code == 200
    f = client.get(f"{U}/changes", headers=pc).json()
    assert f["items"] == [] and f["epoch"] != old
    push(client, pc, [{"id": "b:one", "blob": b("1"), "base": 1}], ep=old, status=409)


def test_persons_are_apart_and_input_is_checked(client, pc, pc_ben):
    push(client, pc, [{"id": "b:one", "blob": b("1"), "base": 0}])
    assert client.get(f"{U}/changes", headers=pc_ben).json()["items"] == []
    client.delete(U, headers=pc_ben)
    assert len(client.get(f"{U}/changes", headers=pc).json()["items"]) == 1
    for bad in ({"id": "x:1", "blob": b("1")}, {"id": "b:../a", "blob": b("1")}, {"id": "b:1", "blob": "<html>"}):
        push(client, pc, [bad], status=400)
    push(client, pc, [{"id": "h:1", "blob": b("x" * 20000)}], status=413)
    assert client.post(f"{U}/push", json={"epoch": "x", "items": [{"id": "b:1", "blob": b("1")}] * 501}, headers=pc).status_code == 422
    client.cookies.clear()
    assert client.get(f"{U}/changes", headers=H).status_code == 401


def test_old_history_goes(client, pc, monkeypatch):
    import time
    from bcc import routes_browser
    push(client, pc, [{"id": "h:old", "blob": b("1")}, {"id": "b:old", "blob": b("1"), "base": 0}])
    later = time.time() + 91 * 86400
    monkeypatch.setattr(routes_browser.time, "time", lambda: later)
    monkeypatch.setattr(routes_browser.auth.config, "NAS_IDLE", 10 ** 9)
    push(client, pc, [{"id": "h:new", "blob": b("2")}])
    assert [i["id"] for i in client.get(f"{U}/changes", headers=pc).json()["items"]] == ["b:old", "h:new"]


def test_the_extension_gets_nothing_else(client, pc, anna):  # noqa: F811
    """Its session opens the browser data and the own key, no files; other sessions do not open the browser data."""
    assert client.get(f"{U}/key", headers=pc).json() == {"pub": b("sp"), "wrap": b("w")}
    assert client.get("/api/keys/me", headers=pc).status_code == 200
    for path in ("/api/store/spaces", "/api/store/changes?space=own:anna", "/api/store/prefs", "/api/nas/me", "/api/keys/devices", "/api/keys/people"):
        assert client.get(path, headers=pc).status_code == 401, path
    for path in ("/api/keys/rekey/challenge", "/api/keys/pair/ABCDEF/approve", "/api/store/thumbs"):
        assert client.post(path, json={"wrap": b("w"), "size": 256, "ids": []}, headers=pc).status_code == 401, path
    assert client.get(f"{U}/changes", headers=anna).status_code == 401
    assert client.post(f"{U}/logout", headers=pc).status_code == 200
    assert client.get(f"{U}/changes", headers=pc).status_code == 401


def test_no_own_space_yet(client, env):
    from test_store import person
    person(client, "carl", "1357")
    assert client.get(f"{U}/key", headers=session("carl")).status_code == 404


def test_old_copy_pauses_next_to_the_new_one(client, pc_ben, anna, monkeypatch):  # noqa: F811
    """Old extension (loaded by hand, up to 1.1) and the one that updates itself in one browser: bookmarks must not be saved twice."""
    from bcc import db, routes_browser
    old, phone = session("anna", device="old"), session("anna", ip="127.0.0.2", device="phone")
    for hdr, tabs in ((old, "t:old"), (phone, "t:phone")):
        push(client, hdr, [{"id": tabs, "blob": b("tabs")}])
    new = session("anna", device="new")
    changes = lambda hdr, more="": client.get(f"{U}/changes?{more}", headers=hdr)      # noqa: E731
    # the first reading of the new one: the old one had the same device until now, its tabs are gone from the list
    first = changes(new, "since=0&v=1.2.0").json()
    assert first["old"] and [i["id"] for i in first["items"]] == ["t:phone"] and first["seq"] == 3
    push(client, new, [{"id": "t:new", "blob": b("tabs")}])
    # from now on the old one gets a reason instead of data, but it can still sign out
    for r in (changes(old), client.post(f"{U}/push", json={"epoch": first["epoch"], "items": [{"id": "b:1", "blob": b("1"), "base": 0}]}, headers=old)):
        assert r.status_code == 410 and "remove this old one" in r.json()["detail"]
    # nobody else is concerned: other device, other person, the new one itself
    assert [i["id"] for i in changes(phone, "since=2").json()["items"]] == ["t:old", "t:new"]
    assert changes(pc_ben).status_code == 200 and "old" not in changes(phone).json()
    assert changes(new, "since=4&v=1.2.0").json()["old"]                # as long as it is there: the extension tells the person
    agent = db.conn().execute("SELECT agent FROM sessions WHERE device = 'new'").fetchone()["agent"]
    assert agent.endswith("Chrome/159.0.0.0 BCC-Browser-Sync/1.2.0")
    changes(new, "since=4&v=1.3.0")
    assert db.conn().execute("SELECT agent FROM sessions WHERE device = 'new'").fetchone()["agent"] == agent.replace("1.2.0", "1.3.0")
    # two new ones side by side (two browsers on one PC) are fine
    second = session("anna", device="second")
    assert changes(second, "v=1.3.0").status_code == 200 and changes(new, "since=4&v=1.3.0").status_code == 200
    # the old one was removed
    db.conn().execute("UPDATE sessions SET last_seen = last_seen - ? WHERE device = 'old'", (routes_browser.TOGETHER + 60,))
    assert "old" not in changes(new, "since=4&v=1.3.0").json()
    # the new one was removed instead: the old one goes on
    db.conn().execute("UPDATE sessions SET last_seen = last_seen - ? WHERE device IN ('new', 'second')", (routes_browser.TOGETHER + 60,))
    assert changes(old).status_code == 200
    assert client.post(f"{U}/logout", headers=old).status_code == 200


@pytest.mark.parametrize("v", ["", "x", "1.2.0'--", "1" * 30])
def test_only_a_real_version_counts(client, pc, v):
    old, r = session("anna"), client.get(f"{U}/changes", params={"v": v}, headers=pc)
    assert r.status_code == 200 and "old" not in r.json()
    assert client.get(f"{U}/changes", headers=old).status_code == 200
