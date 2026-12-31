"""Shared albums (Gallerie Paket 3): own space per album (album:<id>), link entries (nodes.src), members."""
import pytest

from test_store import CHUNK, anna, ben, b, lock_body, mkfile, move_body, nid, person  # noqa: F401 - fixtures


@pytest.fixture()
def cara(client, env):
    hdr = person(client, "cara", "1357")
    assert client.post("/api/store/spaces", json={"id": "own:cara", "pub": b("sp"), "wrap": b("w")}, headers=hdr).status_code == 200
    return hdr


def album(client, hdr):
    aid = nid()
    space = f"album:{aid}"
    r = client.post("/api/store/spaces", json={"id": space, "pub": b("ap"), "wrap": b("aw")}, headers=hdr)
    assert r.status_code == 200, r.text
    r = client.put(f"/api/store/albums/{aid}", json={"space": space, "meta": b("name"), "shared": True}, headers=hdr)
    assert r.status_code == 200, r.text
    return aid, space


def grant(client, hdr, space, member):
    return client.post(f"/api/store/spaces/{space}/grant", json={"member": member, "wrap": b("w-" + member)}, headers=hdr)


def link(client, hdr, src, space, fp=None, new=None):
    new = new or nid()
    return new, client.post(f"/api/store/nodes/{new}/link", json={"src": src, "space": space, "meta": b("lm"), "fkwrap": b("lk"),
                                                                  "fp": fp or nid()}, headers=hdr)


def photo(client, hdr, space="own:anna"):
    """A complete file with one chunk and a 256 thumb."""
    f = mkfile(client, hdr, space=space)
    assert client.put(f"/api/store/nodes/{f}/thumbs/256", content=b"t" * 40, headers=hdr).status_code == 200
    return f


def feed(client, hdr, v2=True, since=0):
    r = client.get(f"/api/store/changes?since={since}" + ("&v=2" if v2 else ""), headers=hdr)
    assert r.status_code == 200, r.text
    return r.json()


def spaces(client, hdr, v2=True):
    return client.get("/api/store/spaces" + ("?v=2" if v2 else ""), headers=hdr).json()["spaces"]


def test_old_clients_see_no_album_spaces(client, anna):
    aid, space = album(client, anna)
    f = photo(client, anna)
    new, r = link(client, anna, f, space)
    assert r.status_code == 200, r.text
    assert not [s for s in spaces(client, anna, v2=False) if s["id"].startswith("album:")]
    old = feed(client, anna, v2=False)
    assert not [n for n in old["nodes"] if n["space"].startswith("album:")]
    assert not [a for a in old["albums"] if a["space"].startswith("album:")]
    s2 = [s for s in spaces(client, anna) if s["id"] == space][0]
    assert s2["owner"] == "anna" and s2["members"] == ["anna"] and s2["wrap"] == b("aw")
    new_feed = feed(client, anna)
    n = [x for x in new_feed["nodes"] if x["id"] == new][0]
    assert n["src"] == f and n["space"] == space
    assert [a for a in new_feed["albums"] if a["id"] == aid][0]["items"] == [new]


def test_persons_lists_family_with_keys(client, anna, ben, cara):
    r = client.get("/api/store/persons", headers=anna)
    assert r.status_code == 200, r.text
    assert r.json()["persons"] == [{"name": "ben", "pub": b("pub-ben")}, {"name": "cara", "pub": b("pub-cara")}]


def test_grant_album_only_persons_and_reseq(client, anna, ben):
    aid, space = album(client, anna)
    new, _ = link(client, anna, photo(client, anna), space)
    assert grant(client, anna, space, "dev:laptop").status_code == 403
    assert grant(client, anna, space, "nobody").status_code == 404
    assert grant(client, anna, space, "ben").status_code == 200
    got = feed(client, ben)
    assert new in [n["id"] for n in got["nodes"]]
    assert aid in [a["id"] for a in got["albums"]]
    # ben was given the album after anna's last change: the entries came again with new numbers
    assert [s for s in spaces(client, ben) if s["id"] == space][0]["wrap"] == b("w-ben")


def test_link_creates_hardlinked_entry(client, anna, ben):
    aid, space = album(client, anna)
    grant(client, anna, space, "ben")
    f = photo(client, anna)
    new, r = link(client, anna, f, space)
    assert r.status_code == 200 and r.json() == {"id": new, "created": True}
    assert client.get(f"/api/store/nodes/{new}/chunks/0", headers=ben).content == b"x" * (4096 + 16)
    assert client.get(f"/api/store/nodes/{new}/thumbs/256", headers=ben).content == b"t" * 40
    assert client.get(f"/api/store/nodes/{f}/chunks/0", headers=ben).status_code == 404   # the original stays private
    n = client.get(f"/api/store/nodes/{new}", headers=ben).json()
    assert (n["size"], n["chunks"], n["by"], n["src"], n["complete"]) == (4096, 1, "anna", f, True)


def test_link_same_fp_returns_existing(client, anna):
    _, space = album(client, anna)
    f = photo(client, anna)
    a, r1 = link(client, anna, f, space, fp="same-fingerprint-1")
    _, r2 = link(client, anna, f, space, fp="same-fingerprint-1")
    assert r1.json()["created"] is True and r2.json() == {"id": a, "created": False}
    assert len([n for n in feed(client, anna)["nodes"] if n["space"] == space]) == 1


def test_link_of_link_points_to_origin(client, anna):
    _, s1 = album(client, anna)
    _, s2 = album(client, anna)
    f = photo(client, anna)
    l1, _ = link(client, anna, f, s1)
    l2, r = link(client, anna, l1, s2)
    assert r.status_code == 200, r.text
    assert client.get(f"/api/store/nodes/{l2}", headers=anna).json()["src"] == f
    assert client.get(f"/api/store/nodes/{l2}/chunks/0", headers=anna).status_code == 200


def test_link_refuses(client, anna, ben):
    _, space = album(client, anna)
    gone = photo(client, anna)
    client.post("/api/store/delete", json={"ids": [gone]}, headers=anna)
    assert link(client, anna, gone, space)[1].status_code == 400
    half = mkfile(client, anna, size=2 * CHUNK, upload=False)
    assert link(client, anna, half, space)[1].status_code == 400
    client.post("/api/store/locked", json=lock_body(), headers=anna)
    hidden = photo(client, anna)
    assert client.put(f"/api/store/nodes/{hidden}", json=move_body("locked:anna"), headers=anna).status_code == 200
    assert link(client, anna, hidden, space)[1].status_code in (400, 404)
    client.post("/api/store/spaces", json={"id": "family", "pub": b("fam"), "wrap": b("wa")}, headers=anna)
    assert link(client, anna, photo(client, anna), "family")[1].status_code == 400
    assert link(client, ben, photo(client, ben, "own:ben"), space)[1].status_code == 404       # ben is no member
    assert link(client, ben, photo(client, anna), space)[1].status_code == 404                  # not ben's photo
    taken = photo(client, anna)
    new, _ = link(client, anna, taken, space)
    assert link(client, anna, taken, space, new=new)[1].status_code == 409


def test_put_node_refuses_album_space(client, anna):
    _, space = album(client, anna)
    i = nid()
    r = client.put(f"/api/store/nodes/{i}", json={"space": space, "kind": "file", "meta": b("m"), "fkwrap": b("k"),
                                                   "size": 4096, "chunks": 1}, headers=anna)
    assert r.status_code == 400
    f = photo(client, anna)
    assert client.put(f"/api/store/nodes/{f}", json=move_body(space), headers=anna).status_code == 400
    new, _ = link(client, anna, f, space)
    assert client.put(f"/api/store/nodes/{new}", json=move_body("own:anna"), headers=anna).status_code == 400
    assert client.put(f"/api/store/nodes/{new}/thumbs/256", content=b"t" * 40, headers=anna).status_code == 400


def test_remove_entry_rights(client, anna, ben):
    aid, space = album(client, anna)
    grant(client, anna, space, "ben")
    a_entry, _ = link(client, anna, photo(client, anna), space)
    b_entry, _ = link(client, ben, photo(client, ben, "own:ben"), space)
    b_entry2, _ = link(client, ben, photo(client, ben, "own:ben"), space)
    assert client.post("/api/store/delete", json={"ids": [a_entry]}, headers=ben).status_code == 403
    assert client.post("/api/store/delete", json={"ids": [b_entry]}, headers=ben).status_code == 200
    assert client.post("/api/store/delete", json={"ids": [b_entry2]}, headers=anna).status_code == 200
    rows = {n["id"]: n for n in feed(client, anna)["nodes"]}
    assert rows[b_entry]["meta"] == "" and rows[b_entry]["fkwrap"] == "" and rows[b_entry]["deleted_at"]
    assert client.get(f"/api/store/nodes/{b_entry}/chunks/0", headers=anna).status_code == 404
    assert [a for a in feed(client, anna)["albums"] if a["id"] == aid][0]["items"] == [a_entry]
    assert client.post("/api/store/restore", json={"ids": [b_entry]}, headers=ben).status_code == 400
    assert client.post("/api/store/purge", json={"ids": [b_entry]}, headers=ben).status_code == 400


def test_member_removal_rules(client, anna, ben, cara):
    _, space = album(client, anna)
    grant(client, anna, space, "ben")
    grant(client, ben, space, "cara")                  # every member may add persons
    entry, _ = link(client, anna, photo(client, anna), space)
    assert client.delete(f"/api/store/spaces/{space}/members/anna", headers=cara).status_code == 403
    assert client.delete(f"/api/store/spaces/{space}/members/anna", headers=anna).status_code == 400
    assert client.delete(f"/api/store/spaces/{space}/members/cara", headers=cara).status_code == 200
    assert client.delete(f"/api/store/spaces/{space}/members/ben", headers=anna).status_code == 200
    assert client.get(f"/api/store/nodes/{entry}", headers=ben).status_code == 404
    assert client.get(f"/api/store/nodes/{entry}/chunks/0", headers=ben).status_code == 404
    assert not [s for s in spaces(client, ben) if s["id"] == space]
    assert [s for s in spaces(client, anna) if s["id"] == space][0]["members"] == ["anna"]


def test_delete_shared_album(client, anna, ben):
    aid, space = album(client, anna)
    grant(client, anna, space, "ben")
    f = photo(client, anna)
    link(client, anna, f, space)
    assert client.delete(f"/api/store/albums/{aid}", headers=ben).status_code == 403
    assert client.delete(f"/api/store/albums/{aid}", headers=anna).status_code == 200
    assert not [s for s in spaces(client, ben) if s["id"] == space]
    assert not [s for s in spaces(client, anna) if s["id"] == space]
    assert client.get(f"/api/store/nodes/{f}/chunks/0", headers=anna).status_code == 200


def test_lock_original_tombstones_links(client, anna, ben):
    _, space = album(client, anna)
    grant(client, anna, space, "ben")
    f = photo(client, anna)
    entry, _ = link(client, anna, f, space)
    client.post("/api/store/locked", json=lock_body(), headers=anna)
    assert client.put(f"/api/store/nodes/{f}", json=move_body("locked:anna"), headers=anna).status_code == 200
    row = [n for n in feed(client, ben)["nodes"] if n["id"] == entry][0]
    assert row["meta"] == "" and row["deleted_at"]
    assert client.get(f"/api/store/nodes/{entry}/chunks/0", headers=ben).status_code == 404


def test_original_deleted_keeps_link(client, anna, ben):
    _, space = album(client, anna)
    grant(client, anna, space, "ben")
    f = photo(client, anna)
    entry, _ = link(client, anna, f, space)
    client.post("/api/store/delete", json={"ids": [f]}, headers=anna)
    client.post("/api/store/purge", json={"ids": [f]}, headers=anna)
    assert client.get(f"/api/store/nodes/{entry}/chunks/0", headers=ben).content == b"x" * (4096 + 16)


def test_album_row_rules(client, anna, ben):
    aid, space = album(client, anna)
    grant(client, anna, space, "ben")
    other = nid()
    assert client.put(f"/api/store/albums/{other}", json={"space": space, "meta": b("x"), "shared": True}, headers=anna).status_code == 400
    _, bspace = album(client, ben)
    grant(client, ben, bspace, "anna")
    bid = bspace.split(":", 1)[1]
    assert client.put(f"/api/store/albums/{aid}", json={"space": space, "meta": b("ren"), "shared": True}, headers=ben).status_code == 403
    assert client.put(f"/api/store/albums/{aid}", json={"space": space, "meta": b("ren"), "shared": True}, headers=anna).status_code == 200
    # an album row in someone else's album room cannot be made by a member
    third = nid()
    tspace = f"album:{third}"
    client.post("/api/store/spaces", json={"id": tspace, "pub": b("ap"), "wrap": b("aw")}, headers=anna)
    grant(client, anna, tspace, "ben")
    assert client.put(f"/api/store/albums/{third}", json={"space": tspace, "meta": b("x"), "shared": True}, headers=ben).status_code == 403
    assert bid


def test_grant_never_overwrites_a_members_wrap(client, anna, ben, cara):
    _, space = album(client, anna)
    assert grant(client, anna, space, "ben").status_code == 200
    assert grant(client, anna, space, "cara").status_code == 200
    # cara is a member now; a second grant for ben must not replace ben's key
    r = client.post(f"/api/store/spaces/{space}/grant", json={"member": "ben", "wrap": b("evil")}, headers=cara)
    assert r.status_code == 200 and r.json().get("existing") is True
    assert [s for s in spaces(client, ben) if s["id"] == space][0]["wrap"] == b("w-ben")


def test_link_fp_only_matches_same_origin(client, anna):
    _, space = album(client, anna)
    a, _ = link(client, anna, photo(client, anna), space, fp="same-fingerprint-2")
    b2, r = link(client, anna, photo(client, anna), space, fp="same-fingerprint-2")
    assert r.json() == {"id": b2, "created": True} and a != b2


def test_link_failure_leaves_no_directory(client, anna, monkeypatch):
    import os
    from bcc import routes_store
    _, space = album(client, anna)
    f = photo(client, anna)
    monkeypatch.setattr(routes_store.os, "link", lambda *a: (_ for _ in ()).throw(OSError("disk")))
    new = nid()
    try:
        assert link(client, anna, f, space, new=new)[1].status_code == 500
    except OSError:
        pass
    assert not os.path.exists(routes_store._dir(new))


def test_old_clients_get_no_flags_of_album_entries(client, anna):
    _, space = album(client, anna)
    new, _ = link(client, anna, photo(client, anna), space)
    assert client.post("/api/store/flags", json={"id": new, "favorite": True}, headers=anna).status_code == 200
    assert new in [x["node"] for x in feed(client, anna)["flags"]]
    assert new not in [x["node"] for x in feed(client, anna, v2=False)["flags"]]


def test_album_space_without_album_row_can_be_deleted(client, anna, ben):
    aid = nid()
    space = f"album:{aid}"
    assert client.post("/api/store/spaces", json={"id": space, "pub": b("ap"), "wrap": b("aw")}, headers=anna).status_code == 200
    assert client.delete(f"/api/store/albums/{aid}", headers=ben).status_code == 404     # not ben's
    assert client.delete(f"/api/store/albums/{aid}", headers=anna).status_code == 200
    assert space not in [s["id"] for s in spaces(client, anna)]
