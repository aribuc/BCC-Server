"""Verwaltung > Benutzer > löschen: "löscht das Konto und alle eigenen Dateien endgültig". That is true for the encrypted
store as well, a new account with the same name starts from zero, and nothing that belongs to the others is lost."""
import os

import pytest

from conftest import H, add_user
from test_store import anna, b, ben, family_device, feed, lock_body, login, mkdir, mkfile, move_body, nid, person   # noqa: F401
from test_store_share import album, cara, grant, link, photo, spaces   # noqa: F401


@pytest.fixture()
def admin(client, env):
    add_user("admin", "adminpass1", role="admin")
    r = client.post("/api/admin/login", json={"name": "admin", "password": "adminpass1"}, headers=H)
    hdr = {**H, "Cookie": f"bcc_admin={r.cookies['bcc_admin']}"}
    client.cookies.clear()
    return hdr


def delete(client, admin, name):
    return client.post(f"/api/admin/users/{name}/delete", json={"confirm": name}, headers=admin)


def on_disk(env) -> set:
    return {d for _, dirs, _ in os.walk(env["tmp"] / "store") for d in dirs if len(d) > 2}


def family(client, hdr, *members):
    assert client.post("/api/store/spaces", json={"id": "family", "pub": b("fam"), "wrap": b("wa")}, headers=hdr).status_code == 200
    for m in members:
        assert client.post("/api/store/spaces/family/grant", json={"member": m, "wrap": b("w-" + m)}, headers=hdr).status_code == 200


def test_files_of_a_deleted_person_are_gone(client, anna, ben, admin, env):
    from bcc import db, routes_store
    folder = mkdir(client, anna)
    mine = [mkfile(client, anna, parent=folder), mkfile(client, anna), mkfile(client, anna, upload=False)]
    client.post("/api/store/delete", json={"ids": [mine[1]]}, headers=anna)
    client.put("/api/store/prefs/backup-skip", json={"blob": b("x")}, headers=anna)
    client.post("/api/store/flags", json={"id": mine[0], "favorite": True}, headers=anna)
    client.put(f"/api/store/albums/{nid()}", json={"space": "own:anna", "meta": b("a")}, headers=anna)
    theirs = mkfile(client, ben, space="own:ben")
    assert delete(client, admin, "anna").status_code == 200
    assert on_disk(env) == {theirs}                                     # her part of the disk is free again
    c = db.conn()
    for table, col in (("nodes", "space"), ("spaces", "id"), ("space_members", "member"), ("store_prefs", "person"), ("node_flags", "person"),
                       ("albums", "owner")):
        assert not c.execute(f"SELECT 1 FROM {table} WHERE {col} IN ('anna', 'own:anna')").fetchone(), table
    assert not c.execute("SELECT 1 FROM store_chunks WHERE node IN (?,?,?)", mine).fetchone()
    assert [n["id"] for n in feed(client, ben)["nodes"]] == [theirs]
    assert routes_store.store_bytes("own:ben") == 4096


def test_locked_photos_go_too(client, anna, admin, env):
    from bcc import db
    assert client.post("/api/store/locked", json=lock_body(), headers=anna).status_code == 200
    f = mkfile(client, anna)
    assert client.put(f"/api/store/nodes/{f}", json=move_body("locked:anna"), headers=anna).status_code == 200
    assert delete(client, admin, "anna").status_code == 200
    assert on_disk(env) == set()
    c = db.conn()
    assert not c.execute("SELECT 1 FROM lock_devices").fetchone() and not c.execute("SELECT 1 FROM spaces").fetchone()


def test_a_new_account_with_the_same_name_starts_from_zero(client, anna, ben, admin):
    """Before: "Den Bereich gibt es schon", and the new person could neither open nor make the own files."""
    family(client, ben, "anna")
    assert delete(client, admin, "anna").status_code == 200
    new = person(client, "anna", "1357")
    sp = client.get("/api/store/spaces", headers=new).json()
    assert sp["spaces"] == [] and sp["creatable"] == ["own:anna"]
    assert client.post("/api/store/spaces", json={"id": "own:anna", "pub": b("n"), "wrap": b("w2")}, headers=new).status_code == 200
    fam = [x for x in client.get("/api/store/spaces", headers=ben).json()["spaces"] if x["id"] == "family"][0]
    assert fam["members"] == ["ben"] and [m["name"] for m in fam["missing"]] == ["anna"]      # gets the family key like everybody new


def test_left_overs_of_an_older_deletion_do_not_block_a_new_account(client, anna, ben, admin, env):
    from bcc import db
    family(client, ben, "anna")
    mkfile(client, anna)
    fam = mkfile(client, anna, space="family")
    db.conn().execute("DELETE FROM users WHERE name = 'anna'")          # what deleting did until 2026-12
    r = client.post("/api/admin/users", json={"name": "anna", "pin": "1357"}, headers=admin)
    assert r.status_code == 200, r.text
    sp = client.get("/api/store/spaces", headers=login(client, "anna", "1357")).json()
    assert sp["spaces"] == [] and sp["creatable"] == ["own:anna"]
    assert on_disk(env) == {fam}


def test_family_files_stay(client, anna, ben, admin, env):
    family(client, anna, "ben")
    f = mkfile(client, anna, space="family")
    assert delete(client, admin, "anna").status_code == 200
    assert [n["id"] for n in feed(client, ben)["nodes"]] == [f] and f in on_disk(env)
    assert client.get(f"/api/store/nodes/{f}/chunks/0", headers=ben).status_code == 200


def test_the_last_key_of_the_family_folder_is_not_thrown_away(client, anna, admin, env):
    """Its key lies only with the members: without anna nobody could ever open the family files again."""
    add_user("ben", "2468")                                             # ben has an account but never signed in
    family(client, anna)
    f = mkfile(client, anna, space="family")
    r = delete(client, admin, "anna")
    assert r.status_code == 409 and "family folder" in r.json()["detail"]
    assert "user-delete" not in (env["log"].read_text() if env["log"].exists() else "")
    assert client.get("/api/store/spaces", headers=anna).status_code == 200                    # nothing happened, still signed in
    client.post("/api/store/delete", json={"ids": [f]}, headers=anna)
    assert delete(client, admin, "anna").status_code == 200                                    # an empty one may go
    assert "family" in client.get("/api/store/spaces", headers=login(client, "ben", "2468")).json()["creatable"]
    assert on_disk(env) == set()


def test_an_empty_family_folder_with_only_a_device_in_it_can_be_made_anew(client, anna, admin):
    """A family device never lets a person in: without this nobody would get a family folder again."""
    dev = family_device(client, anna)
    client.post("/api/store/devices/request", json={"pub": b("devpub")}, headers=dev)
    assert client.post("/api/store/spaces/family/grant", json={"member": "dev:laptop", "wrap": b("wd")}, headers=anna).status_code == 200
    assert delete(client, admin, "anna").status_code == 200
    ben = person(client, "ben", "2468")
    assert "family" in client.get("/api/store/spaces", headers=ben).json()["creatable"]


def test_shared_albums_live_on_for_the_others(client, anna, ben, cara, admin, env):
    aid, space = album(client, anna)
    grant(client, anna, space, "ben")
    shown = link(client, anna, photo(client, anna), space)[0]
    alone = album(client, anna)[1]
    link(client, anna, photo(client, anna), alone)
    assert delete(client, admin, "anna").status_code == 200
    assert on_disk(env) == {shown}                                      # ben still sees the picture she shared with him
    assert client.get(f"/api/store/nodes/{shown}/chunks/0", headers=ben).status_code == 200
    s = [s for s in spaces(client, ben) if s["id"] == space][0]
    assert s["members"] == ["ben"] and s["owner"] == "ben"              # somebody has to be able to delete it
    assert client.post("/api/store/delete", json={"ids": [shown]}, headers=ben).status_code == 200
    assert client.delete(f"/api/store/albums/{aid}", headers=ben).status_code == 200


def test_a_shared_calendar_is_not_lost_with_its_maker(client, anna, ben, cara, admin):
    for cid in ("familie-0123456789", "privat-0123456789ab"):
        assert client.post("/api/calendar/calendars", json={"id": cid, "blob": b("k"), "key": b("ka")}, headers=anna).status_code == 200
    for who, role in (("ben", "editor"), ("cara", "reader")):
        assert client.put(f"/api/calendar/calendars/familie-0123456789/members/{who}", json={"role": role, "key": b("k" + who)},
                          headers=anna).status_code == 200
    r = client.put("/api/calendar/events/event-0123456789ab", json={"calendar": "familie-0123456789", "blob": b("zahnarzt")}, headers=anna)
    assert r.status_code == 200, r.text
    assert delete(client, admin, "anna").status_code == 200
    got = client.get("/api/calendar/sync", headers=cara).json()
    assert [(c["id"], c["members"]) for c in got["calendars"]] == [
        ("familie-0123456789", [{"user": "ben", "role": "owner"}, {"user": "cara", "role": "reader"}])]
    assert [e["id"] for e in got["events"]] == ["event-0123456789ab"]
    from bcc import db
    assert [r["id"] for r in db.conn().execute("SELECT id FROM cal_calendars")] == ["familie-0123456789"]     # her own one is gone


def test_a_family_device_can_be_set_up_again(client, anna, admin):
    """New Windows on the family laptop = new key: delete the device in the Verwaltung, make it again, approve it again."""
    from bcc import db
    dev = family_device(client, anna)
    client.post("/api/store/devices/request", json={"pub": b("devpub")}, headers=dev)
    client.post("/api/store/spaces/family/grant", json={"member": "dev:laptop", "wrap": b("wd")}, headers=anna)
    assert [x["id"] for x in client.get("/api/store/spaces", headers=dev).json()["spaces"]] == ["family"]
    assert delete(client, admin, "laptop").status_code == 200
    add_user("laptop", "8888")
    db.conn().execute("UPDATE users SET kind = 'device' WHERE name = 'laptop'")
    r = client.post("/api/sync/login", json={"name": "laptop", "password": "8888"}, headers=H).json()
    dev = {**H, "Authorization": "Bearer " + r["token"]}
    assert client.get("/api/store/spaces", headers=dev).json()["spaces"] == []
    assert client.post("/api/store/devices/request", json={"pub": b("new-key")}, headers=dev).json()["member"] is False
    fam = [x for x in client.get("/api/store/spaces", headers=anna).json()["spaces"] if x["id"] == "family"][0]
    assert [d["name"] for d in fam["pending_devices"]] == ["laptop"]


def test_a_stop_half_way_is_finished_by_the_hourly_clean_up(client, anna, admin, env, monkeypatch):
    from bcc import routes_store
    mkfile(client, anna)
    with monkeypatch.context() as m:
        m.setattr(routes_store, "cleanup", lambda: None)                # the server stops before the files are gone
        assert delete(client, admin, "anna").status_code == 200
    assert len(on_disk(env)) == 1
    routes_store.cleanup()
    assert on_disk(env) == set()


def test_nothing_is_forgotten_while_the_disk_is_away(client, anna, env, monkeypatch):
    """The SSD dropped out: the hourly clean-up removed the rows, and the files stayed on the disk for ever."""
    from bcc import config, routes_store
    f = mkfile(client, anna)
    client.post("/api/store/delete", json={"ids": [f]}, headers=anna)
    later = 4102444800
    with monkeypatch.context() as m:
        m.setattr(config, "NAS_MOUNT", str(env["tmp"] / "unplugged"))
        with pytest.raises(Exception, match="disk with your files"):
            routes_store.cleanup(later)
    assert client.get(f"/api/store/nodes/{f}", headers=anna).status_code == 200
    assert routes_store.cleanup(later) == 1 and on_disk(env) == set()


def test_many_items_are_removed_in_steps(client, anna, env, monkeypatch):
    from bcc import routes_store
    monkeypatch.setattr(routes_store, "PURGE_STEP", 3)
    ids = [mkfile(client, anna) for _ in range(7)]
    keep = mkfile(client, anna)
    client.post("/api/store/delete", json={"ids": ids}, headers=anna)
    assert routes_store.cleanup(4102444800) == 7 and on_disk(env) == {keep}


def test_a_second_try_after_a_failure_works(tmp_path, monkeypatch):
    """Database busy after the Linux account was gone: from then on "unknown user", the account could never be deleted."""
    import importlib.machinery
    import importlib.util
    script = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "..", "helper", "bcc-priv")
    if not os.path.exists(script):
        pytest.skip("helper/ is not part of the sealed test copy (server/ only); runs in the full checkout")
    loader = importlib.machinery.SourceFileLoader("bcc_priv", script)
    m = importlib.util.module_from_spec(importlib.util.spec_from_loader("bcc_priv", loader))
    loader.exec_module(m)
    done = []
    monkeypatch.setattr(m, "USERS", str(tmp_path))
    monkeypatch.setattr(m, "is_nas_user", lambda name: False)
    monkeypatch.setattr(m, "sh", lambda *a, **k: done.append(a))
    monkeypatch.setattr(m, "write_device_shares", lambda: None)
    m.cmd_user_delete(["anna"])
    m.cmd_device_delete(["laptop"])
    assert done == []                       # nothing to do, and no error
    (tmp_path / "anna").mkdir()
    with pytest.raises(SystemExit):
        m.cmd_device_delete(["anna"])       # a person is never deleted as a device


def test_files_of_an_existing_account_are_never_removed_by_the_clean_up(client, anna, env):
    """Should the membership ever get lost (damaged database, half restored backup), the files must wait for a repair."""
    from bcc import db, routes_store
    f = mkfile(client, anna)
    db.conn().execute("DELETE FROM space_members WHERE member = 'anna'")
    assert routes_store.cleanup() == 0
    assert on_disk(env) == {f} and db.conn().execute("SELECT 1 FROM spaces WHERE id = 'own:anna'").fetchone()
