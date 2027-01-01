"""End-to-end encrypted store (/api/store/*): spaces, nodes, chunks, feed, trash, duplicates, rewrap, flags, albums."""
import base64
import secrets

import pytest

from conftest import H, add_user

CHUNK = 4 * 1024 * 1024


def b(s: str) -> str:
    return base64.urlsafe_b64encode(s.encode()).decode().rstrip("=")


def nid() -> str:
    return secrets.token_urlsafe(16)


def login(client, name, pin, path="/api/calendar/login"):
    r = client.post(path, json={"name": name, "password": pin}, headers=H)
    assert r.status_code == 200, r.text
    client.cookies.clear()
    return {**H, "Authorization": "Bearer " + r.json()["token"]}


def person(client, name, pin):
    add_user(name, pin)
    hdr = login(client, name, pin)
    r = client.put("/api/keys", json={"pub": b("pub-" + name), "priv": b("priv"),
                                      "device": {"id": f"dev-{name}-0001", "name": "Handy"}}, headers=hdr)
    assert r.status_code == 200, r.text
    return hdr


@pytest.fixture()
def anna(client, env):
    hdr = person(client, "anna", "4817")
    assert client.post("/api/store/spaces", json={"id": "own:anna", "pub": b("sp"), "wrap": b("w")}, headers=hdr).status_code == 200
    return hdr


@pytest.fixture()
def ben(client, env):
    hdr = person(client, "ben", "2468")
    assert client.post("/api/store/spaces", json={"id": "own:ben", "pub": b("sp"), "wrap": b("w")}, headers=hdr).status_code == 200
    return hdr


def mkdir(client, hdr, space="own:anna", parent=None):
    i = nid()
    r = client.put(f"/api/store/nodes/{i}", json={"space": space, "parent": parent, "kind": "dir", "meta": b("dir"),
                                                   "fkwrap": b("fk")}, headers=hdr)
    assert r.status_code == 200, r.text
    return i


def mkfile(client, hdr, space="own:anna", parent=None, size=4096, fp=None, upload=True):
    i = nid()
    chunks = -(-size // CHUNK)
    r = client.put(f"/api/store/nodes/{i}", json={"space": space, "parent": parent, "kind": "file", "meta": b("file"),
                                                   "fkwrap": b("fk"), "size": size, "chunks": chunks, "fp": fp}, headers=hdr)
    assert r.status_code == 200, r.text
    if upload:
        for n in range(chunks):
            plain = CHUNK if n < chunks - 1 else size - CHUNK * (chunks - 1)
            assert client.put(f"/api/store/nodes/{i}/chunks/{n}", content=b"x" * (plain + 16), headers=hdr).status_code == 200
    return i


def feed(client, hdr, since=0, limit=2000):
    r = client.get(f"/api/store/changes?since={since}&limit={limit}", headers=hdr)
    assert r.status_code == 200, r.text
    return r.json()


# ---------------------------------------------------------------- spaces
def test_first_request_on_a_new_server(client, env):
    """The website asks for the spaces before anything else: the store's tables do not exist at that moment."""
    hdr = person(client, "anna", "4817")
    r = client.get("/api/store/spaces?v=2", headers=hdr)
    assert r.status_code == 200, r.text


def test_create_own_space(client, anna):
    sp = client.get("/api/store/spaces", headers=anna).json()
    assert [x["id"] for x in sp["spaces"]] == ["own:anna"] and sp["spaces"][0]["wrap"] == b("w")
    assert sp["creatable"] == ["family"]
    assert client.post("/api/store/spaces", json={"id": "own:anna", "pub": b("x"), "wrap": b("y")}, headers=anna).status_code == 409


def test_everybody_uses_the_store(client, anna, ben):
    for h in (anna, ben):
        assert client.get("/api/store/spaces", headers=h).json()["mode"] == "store"


def test_cannot_create_others_space(client, anna):
    add_user("ben", "2468")
    assert client.post("/api/store/spaces", json={"id": "own:ben", "pub": b("x"), "wrap": b("y")}, headers=anna).status_code == 403


def test_family_create_and_grant(client, anna, ben):
    assert client.post("/api/store/spaces", json={"id": "family", "pub": b("fam"), "wrap": b("wa")}, headers=anna).status_code == 200
    fam = [x for x in client.get("/api/store/spaces", headers=anna).json()["spaces"] if x["id"] == "family"][0]
    assert fam["missing"] == [{"name": "ben", "pub": b("pub-ben")}]
    assert client.post("/api/store/spaces/family/grant", json={"member": "ben", "wrap": b("wb")}, headers=anna).status_code == 200
    fam = [x for x in client.get("/api/store/spaces", headers=ben).json()["spaces"] if x["id"] == "family"][0]
    assert fam["wrap"] == b("wb") and fam["members"] == ["anna", "ben"]


def test_grant_needs_membership(client, anna, ben):
    client.post("/api/store/spaces", json={"id": "family", "pub": b("fam"), "wrap": b("wa")}, headers=anna)
    assert client.post("/api/store/spaces/family/grant", json={"member": "ben", "wrap": b("x")}, headers=ben).status_code == 404
    assert client.post("/api/store/spaces/own:anna/grant", json={"member": "ben", "wrap": b("x")}, headers=anna).status_code == 403


def test_device_request_and_grant(client, anna):
    from bcc import db
    client.post("/api/store/spaces", json={"id": "family", "pub": b("fam"), "wrap": b("wa")}, headers=anna)
    add_user("laptop", "9999")
    db.conn().execute("UPDATE users SET kind = 'device' WHERE name = 'laptop'")
    dev = {**H, "Authorization": "Bearer " + client.post("/api/sync/login", json={"name": "laptop", "password": "9999"},
                                                          headers=H).json()["token"]}
    assert client.post("/api/store/devices/request", json={"pub": b("devpub")}, headers=dev).json()["member"] is False
    assert client.get("/api/store/spaces", headers=dev).json() == {"spaces": [], "creatable": [], "mode": "store", "migration": []}
    fam = [x for x in client.get("/api/store/spaces", headers=anna).json()["spaces"] if x["id"] == "family"][0]
    assert fam["pending_devices"][0]["name"] == "laptop"
    assert client.post("/api/store/spaces/family/grant", json={"member": "dev:laptop", "wrap": b("wd")}, headers=anna).status_code == 200
    sp = client.get("/api/store/spaces", headers=dev).json()["spaces"]
    assert [x["id"] for x in sp] == ["family"] and sp[0]["wrap"] == b("wd")
    i = mkfile(client, dev, space="family")
    assert [n["id"] for n in feed(client, anna)["nodes"]] == [i]
    assert client.post("/api/store/spaces", json={"id": "own:laptop", "pub": b("x"), "wrap": b("y")}, headers=dev).status_code == 403


# ---------------------------------------------------------------- nodes
def test_dir_and_file_roundtrip(client, anna):
    d = mkdir(client, anna)
    f = mkfile(client, anna, parent=d, size=CHUNK + 4096)
    nodes = {n["id"]: n for n in feed(client, anna)["nodes"]}
    assert nodes[d]["kind"] == "dir" and nodes[f]["parent"] == d and nodes[f]["chunks"] == 2 and nodes[f]["by"] == "anna"
    r = client.get(f"/api/store/nodes/{f}/chunks/1", headers=anna)
    assert r.status_code == 200 and len(r.content) == 4096 + 16
    assert client.put(f"/api/store/nodes/{f}/thumbs/256", content=b"t" * 100, headers=anna).status_code == 200
    assert client.get(f"/api/store/nodes/{f}/thumbs/256", headers=anna).content == b"t" * 100
    assert client.get(f"/api/store/nodes/{f}/thumbs/1024", headers=anna).status_code == 404


def test_incomplete_not_in_feed(client, anna):
    f = mkfile(client, anna, size=CHUNK + 4096, fp="f" * 43, upload=False)
    assert feed(client, anna)["nodes"] == []
    assert client.put(f"/api/store/nodes/{f}/chunks/0", content=b"x" * (CHUNK + 16), headers=anna).status_code == 200
    assert client.get(f"/api/store/nodes/{f}", headers=anna).json()["missing"] == [1]
    assert client.post("/api/store/exists", json={"space": "own:anna", "fps": ["f" * 43]}, headers=anna).json()["have"] == []
    assert client.put(f"/api/store/nodes/{f}/chunks/1", content=b"x" * (4096 + 16), headers=anna).status_code == 200
    assert [n["id"] for n in feed(client, anna)["nodes"]] == [f]


def test_chunk_size_rules(client, anna):
    f = mkfile(client, anna, size=CHUNK + 4096, upload=False)
    assert client.put(f"/api/store/nodes/{f}/chunks/0", content=b"x" * (CHUNK + 17), headers=anna).status_code == 413
    assert client.put(f"/api/store/nodes/{f}/chunks/0", content=b"x" * 100, headers=anna).status_code == 400
    assert client.put(f"/api/store/nodes/{f}/chunks/2", content=b"x" * 100, headers=anna).status_code == 400


def test_size_and_chunks_must_match(client, anna):
    r = client.put(f"/api/store/nodes/{nid()}", json={"space": "own:anna", "kind": "file", "meta": b("m"), "fkwrap": b("k"),
                                                     "size": 4096, "chunks": 2}, headers=anna)
    assert r.status_code == 400
    r = client.put(f"/api/store/nodes/{nid()}", json={"space": "own:anna", "kind": "file", "meta": b("m"), "fkwrap": b("k"),
                                                     "size": 1000, "chunks": 1}, headers=anna)
    assert r.status_code == 400


def test_foreign_space_404(client, anna, ben):
    f = mkfile(client, anna)
    for url in (f"/api/store/nodes/{f}", f"/api/store/nodes/{f}/chunks/0", f"/api/store/nodes/{f}/thumbs/256"):
        assert client.get(url, headers=ben).status_code == 404
    assert client.put(f"/api/store/nodes/{f}/chunks/0", content=b"x" * 4112, headers=ben).status_code == 404
    assert client.put(f"/api/store/nodes/{nid()}", json={"space": "own:anna", "kind": "dir", "meta": b("m"), "fkwrap": b("k")},
                      headers=ben).status_code == 404
    assert client.post("/api/store/delete", json={"ids": [f]}, headers=ben).status_code == 404
    assert client.get("/api/store/duplicates?space=own:anna", headers=ben).status_code == 404
    assert feed(client, ben)["nodes"] == []


def test_move_between_spaces(client, anna, ben):
    client.post("/api/store/spaces", json={"id": "family", "pub": b("fam"), "wrap": b("wa")}, headers=anna)
    f = mkfile(client, anna)
    body = {"space": "family", "kind": "file", "meta": b("m2"), "fkwrap": b("k2"), "size": 4096, "chunks": 1}
    assert client.put(f"/api/store/nodes/{f}", json=body, headers=anna).status_code == 200
    client.post("/api/store/spaces/family/grant", json={"member": "ben", "wrap": b("wb")}, headers=anna)
    assert [n["space"] for n in feed(client, ben)["nodes"]] == ["family"]
    # ben can't move it into anna's own space
    assert client.put(f"/api/store/nodes/{f}", json={**body, "space": "own:anna"}, headers=ben).status_code == 404
    d = mkdir(client, anna)
    assert client.put(f"/api/store/nodes/{d}", json={"space": "family", "kind": "dir", "meta": b("m"), "fkwrap": b("k")},
                      headers=anna).status_code == 400


def test_parent_must_be_dir_same_space(client, anna):
    f = mkfile(client, anna)
    r = client.put(f"/api/store/nodes/{nid()}", json={"space": "own:anna", "parent": f, "kind": "dir", "meta": b("m"),
                                                     "fkwrap": b("k")}, headers=anna)
    assert r.status_code == 400
    a = mkdir(client, anna)
    bb = mkdir(client, anna, parent=a)
    r = client.put(f"/api/store/nodes/{a}", json={"space": "own:anna", "parent": bb, "kind": "dir", "meta": b("m"),
                                                  "fkwrap": b("k")}, headers=anna)
    assert r.status_code == 400


def test_quota_rejects(client, anna, monkeypatch):
    from bcc import quota
    monkeypatch.setattr(quota, "share", lambda: 3 * CHUNK)
    mkfile(client, anna, size=2 * CHUNK)
    r = client.put(f"/api/store/nodes/{nid()}", json={"space": "own:anna", "kind": "file", "meta": b("m"), "fkwrap": b("k"),
                                                     "size": 2 * CHUNK, "chunks": 2}, headers=anna)
    assert r.status_code == 507
    assert client.get("/api/store/usage", headers=anna).json()["own"] == 2 * CHUNK


def test_feed_paging(client, anna):
    ids = [mkdir(client, anna) for _ in range(5)]
    got, since = [], 0
    while True:
        f = feed(client, anna, since, limit=2)
        got += [n["id"] for n in f["nodes"]]
        since = f["seq"]
        if not f["more"]:
            break
    assert got == ids
    assert feed(client, anna, since)["nodes"] == []


def test_meta_limit(client, anna):
    r = client.put(f"/api/store/nodes/{nid()}", json={"space": "own:anna", "kind": "dir", "meta": "A" * 30000, "fkwrap": b("k")},
                   headers=anna)
    assert r.status_code == 413


# ---------------------------------------------------------------- trash, duplicates, rewrap, flags, albums
def test_trash_cycle(client, anna):
    d = mkdir(client, anna)
    f = mkfile(client, anna, parent=d)
    assert client.post("/api/store/purge", json={"ids": [f]}, headers=anna).status_code == 409
    client.post("/api/store/delete", json={"ids": [d]}, headers=anna)
    nodes = {n["id"]: n for n in feed(client, anna)["nodes"]}
    assert nodes[d]["deleted_at"] and nodes[f]["deleted_at"]
    client.post("/api/store/restore", json={"ids": [f]}, headers=anna)
    nodes = {n["id"]: n for n in feed(client, anna)["nodes"]}
    assert nodes[d]["deleted_at"] is None and nodes[f]["deleted_at"] is None
    s1 = feed(client, anna)["seq"]
    client.post("/api/store/delete", json={"ids": [d]}, headers=anna)
    assert client.post("/api/store/purge", json={"ids": [d]}, headers=anna).status_code == 200
    assert client.get(f"/api/store/nodes/{f}", headers=anna).status_code == 404
    f2 = feed(client, anna, s1 - 1)
    assert "reset" not in f2 and f2["purged"] > s1 - 1


def test_purge_of_an_older_item_still_tells_devices(client, anna):
    old, new = mkfile(client, anna), mkfile(client, anna)
    client.post("/api/store/delete", json={"ids": [old]}, headers=anna)
    client.post("/api/store/delete", json={"ids": [new]}, headers=anna)
    client.post("/api/store/purge", json={"ids": [new]}, headers=anna)
    p1 = feed(client, anna)["purged"]                  # a phone rebuilds its copy and remembers this
    client.post("/api/store/purge", json={"ids": [old]}, headers=anna)     # e.g. the 30-day cleanup, older number
    assert feed(client, anna)["purged"] > p1           # otherwise the phone keeps showing it in the trash


def test_purge_of_something_already_gone_is_ok(client, anna):
    f, g = mkfile(client, anna), mkfile(client, anna)
    client.post("/api/store/delete", json={"ids": [f, g]}, headers=anna)
    assert client.post("/api/store/purge", json={"ids": [f]}, headers=anna).status_code == 200
    # a phone with an old copy empties the trash: what is gone already must not stop the rest
    assert client.post("/api/store/purge", json={"ids": [f, g]}, headers=anna).status_code == 200
    assert client.get(f"/api/store/nodes/{g}", headers=anna).status_code == 404
    p1 = feed(client, anna)["purged"]
    assert client.post("/api/store/purge", json={"ids": [f]}, headers=anna).status_code == 200
    assert feed(client, anna)["purged"] > p1           # the old copy only had ghosts: make it reload


def test_cleanup_purges_old_and_half(client, anna, env):
    import time
    from bcc import routes_store
    f = mkfile(client, anna)
    half = mkfile(client, anna, size=CHUNK + 4096, upload=False)
    client.put(f"/api/store/nodes/{half}/chunks/0", content=b"x" * (CHUNK + 16), headers=anna)
    client.post("/api/store/delete", json={"ids": [f]}, headers=anna)
    assert routes_store.cleanup(int(time.time()) + 3600) == 0
    assert routes_store.cleanup(int(time.time()) + 2 * 86400) == 1          # the half upload
    assert routes_store.cleanup(int(time.time()) + 31 * 86400) == 1         # the trash
    assert not [p for p in (env["tmp"] / "store").rglob("c*") if p.is_file()]   # chunk files (folders are random ids)


def test_exists_and_duplicates(client, anna):
    a1 = mkfile(client, anna, fp="a" * 43)
    a2 = mkfile(client, anna, fp="a" * 43)
    mkfile(client, anna, fp="b" * 43)
    a3 = mkfile(client, anna, fp="a" * 43)
    r = client.post("/api/store/exists", json={"space": "own:anna", "fps": ["a" * 43, "c" * 43]}, headers=anna).json()
    assert r["have"] == ["a" * 43]
    assert client.get("/api/store/duplicates?space=own:anna", headers=anna).json()["groups"] == [[a1, a2, a3]]
    client.post("/api/store/delete", json={"ids": [a3]}, headers=anna)
    assert client.get("/api/store/duplicates?space=own:anna", headers=anna).json()["groups"] == [[a1, a2]]


def test_rewrap_only_pub(client, anna):
    i = nid()
    client.put(f"/api/store/nodes/{i}", json={"space": "own:anna", "kind": "file", "meta": b("m"), "fkwrap": b("pubwrap"),
                                              "fkwrap_kind": "pub", "size": 0, "chunks": 0}, headers=anna)
    j = mkfile(client, anna)
    r = client.post("/api/store/rewrap", json={"items": [{"id": i, "fkwrap": b("rk"), "fp": "d" * 43},
                                                         {"id": j, "fkwrap": b("evil")}]}, headers=anna)
    assert r.json()["done"] == 1
    nodes = {n["id"]: n for n in feed(client, anna)["nodes"]}
    assert nodes[i]["fkwrap_kind"] == "rk" and nodes[i]["fkwrap"] == b("rk") and nodes[i]["fp"] == "d" * 43
    assert nodes[j]["fkwrap"] == b("fk")


def test_flags_per_person(client, anna, ben):
    client.post("/api/store/spaces", json={"id": "family", "pub": b("fam"), "wrap": b("wa")}, headers=anna)
    client.post("/api/store/spaces/family/grant", json={"member": "ben", "wrap": b("wb")}, headers=anna)
    f = mkfile(client, anna, space="family")
    assert client.post("/api/store/flags", json={"id": f, "favorite": True}, headers=anna).status_code == 200
    assert feed(client, anna)["flags"] == [{"node": f, "favorite": True, "archived": False}]
    assert feed(client, ben)["flags"] == []


def test_album_crud_and_feed(client, anna, ben):
    client.post("/api/store/spaces", json={"id": "family", "pub": b("fam"), "wrap": b("wa")}, headers=anna)
    client.post("/api/store/spaces/family/grant", json={"member": "ben", "wrap": b("wb")}, headers=anna)
    f = mkfile(client, anna, space="family")
    own = mkfile(client, anna)
    a = nid()
    assert client.put(f"/api/store/albums/{a}", json={"space": "family", "meta": b("Urlaub")}, headers=anna).status_code == 200
    assert client.put(f"/api/store/albums/{a}/items", json={"add": [f]}, headers=anna).status_code == 200
    assert client.put(f"/api/store/albums/{a}/items", json={"add": [own]}, headers=anna).status_code == 400
    al = feed(client, anna)["albums"]
    assert al[0]["items"] == [f] and al[0]["shared"] is False
    assert feed(client, ben)["albums"] == []
    client.put(f"/api/store/albums/{a}", json={"space": "family", "meta": b("Urlaub"), "shared": True}, headers=anna)
    assert [x["id"] for x in feed(client, ben)["albums"]] == [a]
    assert client.put(f"/api/store/albums/{a}", json={"space": "family", "meta": b("x")}, headers=ben).status_code == 403
    assert client.delete(f"/api/store/albums/{a}", headers=anna).status_code == 200
    assert feed(client, anna)["albums"][0]["deleted"] is True


# ---------------------------------------------------------------- locked room, settings
def lock_body(did="phone-0001"):
    return {"pub": b("lockpub"), "device": {"id": did, "name": "Handy", "pub": b("devpub"), "wrap": b("w1")}}


def move_body(space, kind="file", parent=None, size=4096):
    return {"space": space, "parent": parent, "kind": kind, "meta": b("m2"), "fkwrap": b("k2"),
            "size": size if kind == "file" else 0, "chunks": 1 if kind == "file" else 0}


def family_device(client, anna):
    from bcc import db
    client.post("/api/store/spaces", json={"id": "family", "pub": b("fam"), "wrap": b("wa")}, headers=anna)
    add_user("laptop", "9999")
    db.conn().execute("UPDATE users SET kind = 'device' WHERE name = 'laptop'")
    return {**H, "Authorization": "Bearer " + client.post("/api/sync/login", json={"name": "laptop", "password": "9999"},
                                                           headers=H).json()["token"]}


def test_locked_create_only_self(client, anna, ben):
    assert client.get("/api/store/locked", headers=anna).json() == {"exists": False, "pub": None, "devices": [], "rc_wrap": None,
                                                                    "rc_kdf": None, "empty": True}
    assert client.post("/api/store/locked", json=lock_body(), headers=anna).status_code == 200
    assert client.post("/api/store/locked", json=lock_body(), headers=anna).status_code == 409
    got = client.get("/api/store/locked", headers=anna).json()
    assert got["exists"] and got["pub"] == b("lockpub") and got["rc_wrap"] is None
    assert [(d["id"], d["name"], d["pub"], d["wrap"]) for d in got["devices"]] == [("phone-0001", "Handy", b("devpub"), b("w1"))]
    assert client.get("/api/store/locked", headers=ben).json()["exists"] is False
    assert client.post("/api/store/spaces/locked:anna/grant", json={"member": "ben", "wrap": b("x")}, headers=anna).status_code == 403
    assert client.post("/api/store/spaces", json={"id": "locked:anna", "pub": b("x"), "wrap": b("y")}, headers=anna).status_code == 403
    assert client.put("/api/store/locked/recovery", json={"wrap": b("rc")}, headers=anna).status_code == 200
    assert client.get("/api/store/locked", headers=anna).json()["rc_wrap"] == b("rc")
    assert client.put("/api/store/locked/recovery", json={"wrap": b("rc")}, headers=ben).status_code == 404
    # the person row never holds a usable wrap
    from bcc import db
    r = db.conn().execute("SELECT wrap FROM space_members WHERE space = 'locked:anna' AND member = 'anna'").fetchone()
    assert r["wrap"] == "-"


def test_locked_set_up_anew_only_while_empty(client, anna, ben, env):
    """The phone is gone, the recovery code too: an empty folder may be set up anew, one with photos never."""
    client.post("/api/store/locked", json=lock_body(), headers=anna)
    client.post("/api/store/locked/devices", json={"id": "pc-0001", "name": "PC", "pub": b("pcpub")}, headers=anna)
    client.put("/api/store/locked/recovery", json={"wrap": b("rc")}, headers=anna)
    kept, junk = mkfile(client, anna), mkfile(client, anna)
    for f in (kept, junk):
        assert client.put(f"/api/store/nodes/{f}", json=move_body("locked:anna"), headers=anna).status_code == 200
    assert client.post("/api/store/delete?locked=1", json={"ids": [junk]}, headers=anna).status_code == 200
    before = client.get("/api/store/locked", headers=anna).json()
    assert before["empty"] is False
    new = {**lock_body("phone-0002"), "pub": b("newpub"), "replace": True}
    r = client.post("/api/store/locked", json=new, headers=anna)
    assert r.status_code == 409 and "liegen noch Fotos" in r.json()["detail"]
    assert client.get("/api/store/locked", headers=anna).json() == before            # nothing was touched
    assert client.put(f"/api/store/nodes/{kept}", json=move_body("own:anna"), headers=anna).status_code == 200
    assert client.get("/api/store/locked", headers=anna).json()["empty"] is True     # only a deleted one left
    assert client.post("/api/store/locked", json={**new, "replace": False}, headers=anna).status_code == 409
    assert client.post("/api/store/locked", json=new, headers=anna).status_code == 200
    got = client.get("/api/store/locked", headers=anna).json()
    assert got["pub"] == b("newpub") and [d["id"] for d in got["devices"]] == ["phone-0002"]      # the old devices are out
    assert got["rc_wrap"] is None and got["empty"] is True
    assert [n["id"] for n in client.get("/api/store/changes?since=0&locked=1", headers=anna).json()["nodes"]] == [kept]
    # the other person and the own space did not notice; without a folder it simply makes one
    assert client.get("/api/store/locked", headers=ben).json()["exists"] is False
    assert client.post("/api/store/locked", json=new, headers=ben).status_code == 200


def test_old_locked_key_takes_no_photo_after_a_new_start(client, anna):
    """A device that still has the old folder open must not lock a photo away with a key nobody has any more."""
    client.post("/api/store/locked", json=lock_body(), headers=anna)
    a, z = mkfile(client, anna), mkfile(client, anna)
    into = move_body("locked:anna")
    assert client.put(f"/api/store/nodes/{a}", json={**into, "skey": b("other")}, headers=anna).status_code == 409
    assert client.put(f"/api/store/nodes/{a}", json=into, headers=anna).status_code == 200              # apps of today
    assert client.put(f"/api/store/nodes/{a}", json=move_body("own:anna"), headers=anna).status_code == 200
    client.post("/api/store/locked", json={**lock_body(), "pub": b("newpub"), "replace": True}, headers=anna)
    r = client.put(f"/api/store/nodes/{z}", json=into, headers=anna)
    assert r.status_code == 409 and "aktualisiere" in r.json()["detail"]
    r = client.put(f"/api/store/nodes/{z}", json={**into, "skey": b("lockpub")}, headers=anna)
    assert r.status_code == 409 and "öffne ihn noch einmal" in r.json()["detail"]
    assert [n["space"] for n in feed(client, anna)["nodes"] if n["id"] == z] == ["own:anna"]             # still where it was
    assert client.put(f"/api/store/nodes/{z}", json={**into, "skey": b("newpub")}, headers=anna).status_code == 200


def test_new_recovery_code_keeps_the_old_way_into_the_locked_folder(client, anna):
    import json
    kdf = [json.dumps({"rc": {"salt": b(f"salt{i}"), "rounds": 600000}}) for i in range(4)]
    assert client.post("/api/keys/rc", json={"mk_rc": b("rc0"), "kdf": kdf[0]}, headers=anna).status_code == 200
    room = lambda: client.get("/api/store/locked", headers=anna).json()     # noqa: E731
    client.post("/api/store/locked", json=lock_body(), headers=anna)
    client.post("/api/keys/rc", json={"mk_rc": b("rc1"), "kdf": kdf[1]}, headers=anna)
    assert room()["rc_kdf"] is None                                          # no emergency copy, nothing to remember
    client.put("/api/store/locked/recovery", json={"wrap": b("copy")}, headers=anna)
    for i in (2, 3):                                                         # two new codes: the copy belongs to the one before them
        assert client.post("/api/keys/rc", json={"mk_rc": b(f"rc{i}"), "kdf": kdf[i]}, headers=anna).status_code == 200
        assert room()["rc_wrap"] == b("copy") and room()["rc_kdf"] == kdf[1]
    client.put("/api/store/locked/recovery", json={"wrap": b("copy3")}, headers=anna)
    assert room()["rc_kdf"] is None
    # the calendar app changes the code its own way; a new calendar password alone is no new code
    client.post("/api/calendar/keys/wraps", json={"mk_pw": b("pw"), "kdf": kdf[3]}, headers=anna)
    assert room()["rc_kdf"] is None
    client.post("/api/calendar/keys/wraps", json={"mk_rc": b("rc4"), "kdf": kdf[0]}, headers=anna)
    assert room()["rc_kdf"] == kdf[3]


def test_lock_meta_of_an_older_server_gets_its_new_columns(client, anna):
    from bcc import db, routes_store as rs
    c = rs.conn()
    c.executescript("DROP TABLE lock_meta; CREATE TABLE lock_meta (person TEXT PRIMARY KEY, rc_wrap TEXT); "
                    "INSERT INTO lock_meta VALUES ('anna', 'old');")
    rs.conn._ready = None
    assert dict(rs.conn().execute("SELECT * FROM lock_meta").fetchone()) == {"person": "anna", "rc_wrap": "old", "rc_kdf": None, "renewed": 0}
    assert db.config.DB_PATH == rs.conn._ready


def test_spaces_hide_locked(client, anna, ben):
    client.post("/api/store/locked", json=lock_body(), headers=anna)
    assert [x["id"] for x in client.get("/api/store/spaces", headers=anna).json()["spaces"]] == ["own:anna"]
    sp = client.get("/api/store/spaces?locked=1", headers=anna).json()["spaces"]
    assert [x["id"] for x in sp] == ["locked:anna", "own:anna"]
    assert sp[0] == {"id": "locked:anna", "pub": b("lockpub")}
    assert [x["id"] for x in client.get("/api/store/spaces?locked=1", headers=ben).json()["spaces"]] == ["own:ben"]


def test_changes_hide_locked(client, anna):
    client.post("/api/store/locked", json=lock_body(), headers=anna)
    f = mkfile(client, anna)
    assert client.put(f"/api/store/nodes/{f}", json=move_body("locked:anna"), headers=anna).status_code == 200
    assert client.post("/api/store/flags", json={"id": f, "favorite": True}, headers=anna).status_code == 400
    r = feed(client, anna)
    assert [(n["id"], n["deleted_at"] is not None, n["meta"]) for n in r["nodes"]] == [(f, True, "")]
    r = client.get("/api/store/changes?since=0&locked=1", headers=anna).json()
    assert [(n["id"], n["space"]) for n in r["nodes"]] == [(f, "locked:anna")] and r["nodes"][0]["meta"] == b("m2")
    # no albums, no duplicate search, no exists in the locked room
    assert client.put(f"/api/store/albums/{nid()}", json={"space": "locked:anna", "meta": b("al")}, headers=anna).status_code == 400
    assert client.get("/api/store/duplicates?space=locked:anna", headers=anna).status_code == 400
    assert client.post("/api/store/exists", json={"space": "locked:anna", "fps": []}, headers=anna).status_code == 400


def test_locked_device_flow(client, anna, ben):
    client.post("/api/store/locked", json=lock_body(), headers=anna)
    assert client.post("/api/store/locked/devices", json={"id": "pc-0001", "name": "PC", "pub": b("pcpub")}, headers=ben).status_code == 404
    assert client.post("/api/store/locked/devices", json={"id": "pc-0001", "name": "PC", "pub": b("pcpub")}, headers=anna).status_code == 200
    devs = {d["id"]: d for d in client.get("/api/store/locked", headers=anna).json()["devices"]}
    assert devs["pc-0001"]["wrap"] is None
    assert client.post("/api/store/locked/devices/pc-0001/grant", json={"wrap": b("w2")}, headers=anna).status_code == 200
    devs = {d["id"]: d for d in client.get("/api/store/locked", headers=anna).json()["devices"]}
    assert devs["pc-0001"]["wrap"] == b("w2")
    # an approved device keeps its key: a new pub is refused, the same pub keeps the wrap
    r = client.post("/api/store/locked/devices", json={"id": "pc-0001", "name": "PC2", "pub": b("new")}, headers=anna)
    assert r.status_code == 409
    assert client.post("/api/store/locked/devices", json={"id": "pc-0001", "name": "PC2", "pub": b("pcpub")}, headers=anna).status_code == 200
    d = {d["id"]: d for d in client.get("/api/store/locked", headers=anna).json()["devices"]}["pc-0001"]
    assert (d["wrap"], d["pub"], d["name"]) == (b("w2"), b("pcpub"), "PC2")
    assert client.post("/api/store/locked/devices/nope-0001/grant", json={"wrap": b("w")}, headers=anna).status_code == 404
    assert client.post("/api/store/locked/devices/pc-0001/grant", json={"wrap": b("w2")}, headers=ben).status_code == 404
    assert client.delete("/api/store/locked/devices/pc-0001", headers=ben).status_code == 404
    assert client.delete("/api/store/locked/devices/pc-0001", headers=anna).status_code == 200
    assert [d["id"] for d in client.get("/api/store/locked", headers=anna).json()["devices"]] == ["phone-0001"]


def test_move_into_locked_rules(client, anna, ben):
    client.post("/api/store/locked", json=lock_body(), headers=anna)
    f = mkfile(client, anna)
    assert client.put(f"/api/store/nodes/{f}", json=move_body("locked:anna"), headers=anna).status_code == 200
    # back out to own is fine, out to family is not
    client.post("/api/store/spaces", json={"id": "family", "pub": b("fam"), "wrap": b("wa")}, headers=anna)
    r = client.put(f"/api/store/nodes/{f}", json=move_body("family"), headers=anna)
    assert r.status_code == 403
    assert client.put(f"/api/store/nodes/{f}", json=move_body("own:anna"), headers=anna).status_code == 200
    assert client.put(f"/api/store/nodes/{f}", json=move_body("locked:anna"), headers=anna).status_code == 200
    # family -> locked
    g = mkfile(client, anna, space="family")
    r = client.put(f"/api/store/nodes/{g}", json=move_body("locked:anna"), headers=anna)
    assert r.status_code == 403 and r.json()["detail"] == "Nur eigene Fotos lassen sich sperren."
    # folders
    d = mkdir(client, anna)
    assert client.put(f"/api/store/nodes/{d}", json=move_body("locked:anna", kind="dir"), headers=anna).status_code == 400
    assert client.put(f"/api/store/nodes/{nid()}", json=move_body("locked:anna", kind="dir"), headers=anna).status_code == 400
    # new node with a parent
    assert client.put(f"/api/store/nodes/{nid()}", json=move_body("locked:anna", parent=d), headers=anna).status_code == 400
    # new file without parent is fine
    assert client.put(f"/api/store/nodes/{nid()}", json=move_body("locked:anna"), headers=anna).status_code == 200
    # ben cannot reach anna's locked room
    assert client.put(f"/api/store/nodes/{nid()}", json=move_body("locked:anna"), headers=ben).status_code == 404
    assert client.get(f"/api/store/nodes/{f}", headers=ben).status_code == 404


def test_move_into_locked_clears_flags_and_albums(client, anna):
    client.post("/api/store/locked", json=lock_body(), headers=anna)
    f = mkfile(client, anna)
    client.post("/api/store/flags", json={"id": f, "favorite": True, "archived": True}, headers=anna)
    al = nid()
    assert client.put(f"/api/store/albums/{al}", json={"space": "own:anna", "meta": b("al")}, headers=anna).status_code == 200
    assert client.put(f"/api/store/albums/{al}/items", json={"add": [f]}, headers=anna).status_code == 200
    assert client.put(f"/api/store/nodes/{f}", json=move_body("locked:anna"), headers=anna).status_code == 200
    from bcc import db
    assert db.conn().execute("SELECT COUNT(*) AS n FROM node_flags WHERE node = ? AND (favorite OR archived)", (f,)).fetchone()["n"] == 0
    assert db.conn().execute("SELECT COUNT(*) AS n FROM album_items WHERE node = ?", (f,)).fetchone()["n"] == 0
    assert feed(client, anna)["albums"][0]["items"] == []


def test_locked_move_reaches_other_devices(client, anna):
    client.post("/api/store/locked", json=lock_body(), headers=anna)
    f = mkfile(client, anna)
    client.post("/api/store/flags", json={"id": f, "favorite": True}, headers=anna)
    al = nid()
    client.put(f"/api/store/albums/{al}", json={"space": "own:anna", "meta": b("al")}, headers=anna)
    client.put(f"/api/store/albums/{al}/items", json={"add": [f]}, headers=anna)
    before = feed(client, anna)
    assert [n["id"] for n in before["nodes"]] == [f] and before["albums"][0]["items"] == [f]
    assert client.put(f"/api/store/nodes/{f}", json=move_body("locked:anna"), headers=anna).status_code == 200
    r = feed(client, anna, since=before["seq"])
    assert [(n["id"], n["deleted_at"] is not None, n["meta"], n["fkwrap"], n["fp"]) for n in r["nodes"]] == [(f, True, "", "", None)]
    assert [(a["id"], a["items"]) for a in r["albums"]] == [(al, [])]
    assert r["flags"] == [{"node": f, "favorite": False, "archived": False}]


def test_locked_counts_to_quota(client, anna):
    from bcc import quota
    client.post("/api/store/locked", json=lock_body(), headers=anna)
    before = quota.user_used("anna")
    r = client.put(f"/api/store/nodes/{nid()}", json=move_body("locked:anna", size=8192), headers=anna)
    assert r.status_code == 200
    assert quota.user_used("anna") == before + 8192
    # moving between own and locked keeps the total
    f = mkfile(client, anna, size=4096)
    mid = quota.user_used("anna")
    assert client.put(f"/api/store/nodes/{f}", json=move_body("locked:anna"), headers=anna).status_code == 200
    assert quota.user_used("anna") == mid


def test_dev_session_cannot_touch_locked(client, anna):
    dev = family_device(client, anna)
    assert client.post("/api/store/devices/request", json={"pub": b("devpub")}, headers=dev).status_code == 200
    assert client.post("/api/store/spaces/family/grant", json={"member": "dev:laptop", "wrap": b("wd")}, headers=anna).status_code == 200
    fam = mkfile(client, dev, space="family")
    client.post("/api/store/locked", json=lock_body(), headers=anna)
    mine = mkfile(client, anna)
    client.put(f"/api/store/nodes/{mine}", json=move_body("locked:anna"), headers=anna)
    for call in (lambda: client.get("/api/store/locked", headers=dev),
                 lambda: client.post("/api/store/locked", json=lock_body(), headers=dev),
                 lambda: client.post("/api/store/locked/devices", json={"id": "pc-0001", "name": "PC", "pub": b("p")}, headers=dev),
                 lambda: client.post("/api/store/locked/devices/phone-0001/grant", json={"wrap": b("x")}, headers=dev),
                 lambda: client.delete("/api/store/locked/devices/phone-0001", headers=dev),
                 lambda: client.put("/api/store/locked/recovery", json={"wrap": b("x")}, headers=dev),
                 lambda: client.get("/api/store/prefs", headers=dev),
                 lambda: client.put("/api/store/prefs/theme", json={"blob": b("x")}, headers=dev)):
        assert call().status_code == 403
    assert [x["id"] for x in client.get("/api/store/spaces?locked=1", headers=dev).json()["spaces"]] == ["family"]
    assert [n["id"] for n in client.get("/api/store/changes?locked=1", headers=dev).json()["nodes"]] == [fam]
    assert [n["id"] for n in feed(client, dev)["nodes"]] == [fam]
    assert client.get(f"/api/store/nodes/{mine}", headers=dev).status_code == 404


def test_prefs_roundtrip_and_limits(client, anna, ben):
    assert client.get("/api/store/prefs", headers=anna).json()["prefs"] == {}
    assert client.put("/api/store/prefs/grid-size", json={"blob": b("one")}, headers=anna).status_code == 200
    assert client.put("/api/store/prefs/grid-size", json={"blob": b("two")}, headers=anna).status_code == 200
    assert client.put("/api/store/prefs/theme", json={"blob": b("t")}, headers=ben).status_code == 200
    assert client.get("/api/store/prefs", headers=anna).json()["prefs"] == {"grid-size": b("two")}
    assert client.get("/api/store/prefs", headers=ben).json()["prefs"] == {"theme": b("t")}
    assert client.put("/api/store/prefs/Bad_Key", json={"blob": b("x")}, headers=anna).status_code == 400
    assert client.put("/api/store/prefs/" + "a" * 41, json={"blob": b("x")}, headers=anna).status_code == 400
    assert client.put("/api/store/prefs/ok", json={"blob": "not base64!"}, headers=anna).status_code == 400
    # up to 1 MiB (backup-skip with many thousand locked photos), above that "zu groß"
    assert client.put("/api/store/prefs/ok", json={"blob": "A" * (1024 * 1024 - 4)}, headers=anna).status_code == 200
    assert client.put("/api/store/prefs/ok", json={"blob": "A" * (1024 * 1024)}, headers=anna).status_code == 200
    assert client.put("/api/store/prefs/ok", json={"blob": "A" * (1024 * 1024 + 1)}, headers=anna).status_code == 413
    assert client.put("/api/store/prefs/ok", json={"blob": "A" * (1024 * 1024 + 4)}, headers=anna).status_code == 413


def test_locked_grant_only_waiting_and_pub_fixed(client, anna):
    client.post("/api/store/locked", json=lock_body(), headers=anna)
    assert client.post("/api/store/locked/devices", json={"id": "pc-0001", "name": "PC", "pub": b("pcpub")}, headers=anna).status_code == 200
    # still waiting: a new pub replaces the old one (it has no key yet)
    assert client.post("/api/store/locked/devices", json={"id": "pc-0001", "name": "PC", "pub": b("pc2")}, headers=anna).status_code == 200
    assert client.post("/api/store/locked/devices/pc-0001/grant", json={"wrap": b("w2")}, headers=anna).status_code == 200
    # a second grant would overwrite the wrap: refused
    r = client.post("/api/store/locked/devices/pc-0001/grant", json={"wrap": b("evil")}, headers=anna)
    assert r.status_code == 409
    assert client.post("/api/store/locked/devices/phone-0001/grant", json={"wrap": b("evil")}, headers=anna).status_code == 409
    devs = {d["id"]: d for d in client.get("/api/store/locked", headers=anna).json()["devices"]}
    assert (devs["pc-0001"]["wrap"], devs["pc-0001"]["pub"], devs["phone-0001"]["wrap"]) == (b("w2"), b("pc2"), b("w1"))
    # the first device cannot be swapped either
    assert client.post("/api/store/locked/devices", json={"id": "phone-0001", "name": "X", "pub": b("evil")}, headers=anna).status_code == 409


def test_locked_device_id_checked(client, anna):
    client.post("/api/store/locked", json=lock_body(), headers=anna)
    assert client.post("/api/store/locked/devices/a%20b/grant", json={"wrap": b("w")}, headers=anna).status_code == 400
    assert client.post("/api/store/locked/devices/abc/grant", json={"wrap": b("w")}, headers=anna).status_code == 400
    assert client.delete("/api/store/locked/devices/abc", headers=anna).status_code == 400
    assert client.delete("/api/store/locked/devices/" + "a" * 65, headers=anna).status_code == 400


def test_locked_remove_last_device_needs_recovery(client, anna):
    client.post("/api/store/locked", json=lock_body(), headers=anna)
    client.post("/api/store/locked/devices", json={"id": "pc-0001", "name": "PC", "pub": b("pcpub")}, headers=anna)
    # the waiting device may go, the last approved one not (no recovery copy)
    r = client.delete("/api/store/locked/devices/phone-0001", headers=anna)
    assert r.status_code == 409 and "Notfallkopie" in r.json()["detail"]
    assert client.delete("/api/store/locked/devices/pc-0001", headers=anna).status_code == 200
    # two approved devices: one may go
    client.post("/api/store/locked/devices", json={"id": "pc-0002", "name": "PC", "pub": b("pcpub")}, headers=anna)
    client.post("/api/store/locked/devices/pc-0002/grant", json={"wrap": b("w2")}, headers=anna)
    assert client.delete("/api/store/locked/devices/pc-0002", headers=anna).status_code == 200
    assert client.delete("/api/store/locked/devices/phone-0001", headers=anna).status_code == 409
    # with a recovery copy the last one may go
    client.put("/api/store/locked/recovery", json={"wrap": b("rc")}, headers=anna)
    assert client.delete("/api/store/locked/devices/phone-0001", headers=anna).status_code == 200
    assert client.get("/api/store/locked", headers=anna).json()["devices"] == []


def test_trash_refuses_locked_without_flag(client, anna):
    client.post("/api/store/locked", json=lock_body(), headers=anna)
    f = mkfile(client, anna)
    g = mkfile(client, anna)
    assert client.put(f"/api/store/nodes/{f}", json=move_body("locked:anna"), headers=anna).status_code == 200
    # a normal client (e.g. the BCC app mirroring a phone deletion) cannot trash a locked photo
    r = client.post("/api/store/delete", json={"ids": [g, f]}, headers=anna)
    assert r.status_code == 409 and r.json()["detail"] == "Fotos im gesperrten Ordner lassen sich hier nicht löschen."
    from bcc import db
    assert db.conn().execute("SELECT COUNT(*) AS n FROM nodes WHERE deleted_at IS NOT NULL").fetchone()["n"] == 0
    # the locked UI says so explicitly
    assert client.post("/api/store/delete?locked=1", json={"ids": [f]}, headers=anna).status_code == 200
    assert client.post("/api/store/restore", json={"ids": [f]}, headers=anna).status_code == 409
    assert client.post("/api/store/purge", json={"ids": [f]}, headers=anna).status_code == 409
    assert client.post("/api/store/restore?locked=1", json={"ids": [f]}, headers=anna).status_code == 200
    assert client.post("/api/store/delete?locked=1", json={"ids": [f]}, headers=anna).status_code == 200
    assert client.post("/api/store/purge?locked=1", json={"ids": [f]}, headers=anna).status_code == 200
    assert client.get(f"/api/store/nodes/{f}", headers=anna).status_code == 404
    # ordinary photos keep working without the flag
    assert client.post("/api/store/delete", json={"ids": [g]}, headers=anna).status_code == 200


def test_prefs_seq_check(client, anna):
    assert client.get("/api/store/prefs", headers=anna).json()["seqs"] == {}
    # seq 0 = "it does not exist yet"
    r = client.put("/api/store/prefs/backup-skip", json={"blob": b("a"), "seq": 0}, headers=anna)
    assert r.status_code == 200
    s1 = r.json()["seq"]
    got = client.get("/api/store/prefs", headers=anna).json()
    assert got["prefs"] == {"backup-skip": b("a")} and got["seqs"] == {"backup-skip": s1}
    assert client.put("/api/store/prefs/backup-skip", json={"blob": b("x"), "seq": 0}, headers=anna).status_code == 409
    r = client.put("/api/store/prefs/backup-skip", json={"blob": b("b"), "seq": s1}, headers=anna)
    assert r.status_code == 200 and r.json()["seq"] > s1
    # someone else wrote in between: the stale writer gets 409 and the value stays
    r = client.put("/api/store/prefs/backup-skip", json={"blob": b("c"), "seq": s1}, headers=anna)
    assert r.status_code == 409
    assert client.get("/api/store/prefs", headers=anna).json()["prefs"]["backup-skip"] == b("b")
    # without seq: the old behaviour (last writer wins)
    assert client.put("/api/store/prefs/backup-skip", json={"blob": b("d")}, headers=anna).status_code == 200
    assert client.get("/api/store/prefs", headers=anna).json()["prefs"]["backup-skip"] == b("d")


def test_many_thumbs_in_one_answer(client, anna, ben):
    a1, a2, a3 = (mkfile(client, anna) for _ in range(3))
    b1 = mkfile(client, ben, space="own:ben")
    client.put(f"/api/store/nodes/{a1}/thumbs/256", content=b"x" * 50, headers=anna)
    client.put(f"/api/store/nodes/{a3}/thumbs/256", content=b"y" * 60, headers=anna)
    client.put(f"/api/store/nodes/{b1}/thumbs/256", content=b"z" * 70, headers=ben)
    r = client.post("/api/store/thumbs", json={"size": "256", "ids": [a3, a2, b1, "gibtsnicht", a1]}, headers=anna)
    assert r.status_code == 200
    zero = b"\0\0\0\0"      # no preview, somebody else's photo, unknown id: all look the same
    assert r.content == b"\0\0\0\x3c" + b"y" * 60 + zero * 3 + b"\0\0\0\x32" + b"x" * 50
    for bad in ({"size": "512", "ids": [a1]}, {"size": "256", "ids": []}, {"size": "256", "ids": [a1] * 65}):
        assert client.post("/api/store/thumbs", json=bad, headers=anna).status_code in (400, 422)
    client.cookies.clear()
    assert client.post("/api/store/thumbs", json={"size": "256", "ids": [a1]}, headers=H).status_code == 401


# ---------------------------------------------------------------- bug hunt 2026-12-25
def family(client, anna, ben):
    assert client.post("/api/store/spaces", json={"id": "family", "pub": b("fp"), "wrap": b("w")}, headers=anna).status_code == 200
    assert client.post("/api/store/spaces/family/grant", json={"member": "ben", "wrap": b("w")}, headers=anna).status_code == 200


def test_a_family_file_taken_into_own_files_leaves_the_others(client, anna, ben):
    """It stayed in their lists for ever, with name and preview, and could not be opened."""
    family(client, anna, ben)
    f = mkfile(client, anna, space="family")
    d = feed(client, ben)
    assert f in [n["id"] for n in d["nodes"]]
    body = {"space": "own:anna", "parent": None, "kind": "file", "meta": b("m2"), "fkwrap": b("fk2"), "size": 4096, "chunks": 1}
    assert client.put(f"/api/store/nodes/{f}", json=body, headers=anna).status_code == 200
    d2 = feed(client, ben, since=d["seq"])
    assert [(n["id"], n["space"], n["meta"], n["fkwrap"], n["deleted_at"] is not None) for n in d2["nodes"]] == [(f, "family", "", "", True)]
    assert "own:anna" not in str(d2)                                     # says nothing about where it went
    assert [n["meta"] for n in feed(client, anna, since=d["seq"])["nodes"]] == [b("m2")]       # she simply has it
    assert feed(client, ben, since=d2["seq"])["nodes"] == []
    # in small pages nothing gets lost
    seen, since = [], d["seq"]
    while True:
        p = feed(client, ben, since=since, limit=1)
        seen += [n["id"] for n in p["nodes"]]
        since = p["seq"]
        if not p["more"]:
            break
    assert seen == [f]
    # and back again
    assert client.put(f"/api/store/nodes/{f}", json={**body, "space": "family", "meta": b("m3")}, headers=anna).status_code == 200
    assert [(n["id"], n["meta"]) for n in feed(client, ben, since=d["seq"])["nodes"]] == [(f, b("m3"))]


def test_a_note_about_a_file_that_left_does_not_stay_for_ever(client, anna, ben):
    import time
    from bcc import routes_store
    family(client, anna, ben)
    f = mkfile(client, anna, space="family")
    before = feed(client, ben)
    client.put(f"/api/store/nodes/{f}", json={"space": "own:anna", "parent": None, "kind": "file", "meta": b("m2"), "fkwrap": b("fk2"),
                                              "size": 4096, "chunks": 1}, headers=anna)
    routes_store.cleanup(int(time.time()) + 31 * 86400)
    after = feed(client, ben, since=before["seq"])
    assert after["nodes"] == [] and after["purged"] > before["purged"]       # a device that slept that long starts again


def test_upload_into_a_folder_that_was_just_thrown_away(client, anna):
    """Another device put the folder into the trash: the new file was in no list and went for good with "Papierkorb leeren"."""
    top = mkdir(client, anna)
    d = mkdir(client, anna, parent=top)
    old = mkfile(client, anna, parent=d)
    assert client.post("/api/store/delete", json={"ids": [top]}, headers=anna).status_code == 200
    new = mkfile(client, anna, parent=d)
    state = {n["id"]: n["deleted_at"] is not None for n in feed(client, anna)["nodes"]}
    assert state == {top: False, d: False, old: True, new: False}
    # the same for moving something there
    other = mkfile(client, anna)
    client.post("/api/store/delete", json={"ids": [top]}, headers=anna)
    client.put(f"/api/store/nodes/{other}", json={"space": "own:anna", "parent": d, "kind": "file", "meta": b("m"), "fkwrap": b("k"),
                                                  "size": 4096, "chunks": 1}, headers=anna)
    state = {n["id"]: n["deleted_at"] is not None for n in feed(client, anna)["nodes"]}
    assert state == {top: False, d: False, old: True, new: True, other: False}


def test_a_cancelled_upload_leaves_nothing_on_the_disk(client, anna, env, monkeypatch):
    """The last piece was still on its way when the upload was cancelled: it stayed on the disk for ever."""
    import os
    from bcc import routes_store
    write = routes_store._write
    for path in ("chunks/0", "thumbs/256"):
        f = mkfile(client, anna, upload=False)

        def gone_meanwhile(p, data):
            c = routes_store.conn()
            with routes_store.tx(c):
                routes_store._purge_rows(c, [f])
            write(p, data)
        monkeypatch.setattr(routes_store, "_write", gone_meanwhile)
        assert client.put(f"/api/store/nodes/{f}/{path}", content=b"x" * 4112, headers=anna).status_code == 404
        monkeypatch.setattr(routes_store, "_write", write)
        assert not os.path.exists(routes_store._dir(f))


def test_full_disk_is_said_and_leaves_no_rests(client, anna, env, monkeypatch):
    import errno
    import os
    from bcc import routes_store
    f = mkfile(client, anna, upload=False)

    def full(fd):
        raise OSError(errno.ENOSPC, "No space left on device")
    monkeypatch.setattr(routes_store.os, "fsync", full)
    r = client.put(f"/api/store/nodes/{f}/chunks/0", content=b"x" * 4112, headers=anna)
    assert r.status_code == 507 and "voll" in r.json()["detail"]
    assert os.listdir(routes_store._dir(f)) == []


def test_after_a_restored_backup_devices_start_again(client, anna, env):
    """The numbers of the change feed go back with the database: the devices (ahead of it) saw no change any more."""
    from bcc import db
    mkfile(client, anna)
    d = feed(client, anna)
    ahead = d["seq"] + 500                                      # what this device had seen before the disk broke
    r = feed(client, anna, since=ahead)
    assert r["purged"] > ahead                                  # its copy is thrown away and built again from 0
    again = feed(client, anna)
    assert len(again["nodes"]) == 1 and again["seq"] >= ahead and again["purged"] == r["purged"]
    f = mkfile(client, anna)
    late = feed(client, anna, since=again["seq"])
    assert [n["id"] for n in late["nodes"]] == [f] and late["purged"] == again["purged"]       # once is enough
    # a made-up number does not push the counter into nowhere
    n = db.conn().execute("SELECT v FROM store_meta WHERE k = 'seq'").fetchone()["v"]
    assert client.get("/api/store/changes?since=9000000000000000", headers=anna).status_code == 200
    assert client.get("/api/store/changes?since=99999999999999999999999", headers=anna).status_code in (200, 422)
    assert db.conn().execute("SELECT v FROM store_meta WHERE k = 'seq'").fetchone()["v"] == n
