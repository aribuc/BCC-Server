"""Calendar API (/api/calendar/*): restricted login, keys, sharing, sync, conflicts, trash."""
import base64
import json
import time

import pytest

from conftest import H, add_user


def b(s: str) -> str:
    """Stand-in for an encrypted block (the server only checks base64url and size)."""
    return base64.urlsafe_b64encode(s.encode()).decode().rstrip("=")


KEYS = {"pub": b("pub"), "priv": b("priv"), "mk_pw": b("mkpw"), "mk_rc": b("mkrc"),
        "kdf": json.dumps({"pw": {"salt": "x", "rounds": 600000}, "rc": {"salt": "y", "rounds": 600000}})}


def login(client, name, pin):
    r = client.post("/api/calendar/login", json={"name": name, "password": pin}, headers=H)
    assert r.status_code == 200, r.text
    client.cookies.clear()
    return {**H, "Authorization": "Bearer " + r.json()["token"]}


@pytest.fixture()
def anna(client, env):
    add_user("anna", "4817")
    return login(client, "anna", "4817")


@pytest.fixture()
def ben(client, env):
    add_user("ben", "2468")
    return login(client, "ben", "2468")


def setup_keys(client, who, **kw):
    assert client.put("/api/calendar/keys", json={**KEYS, **kw}, headers=who).status_code == 200


def test_nas_website_session_may_use_the_calendar(client, env):
    """The NAS website (cookie of the "nas" app) reads and writes the calendar; admin sessions may not."""
    from bcc import auth
    add_user("anna", "4817")
    client.cookies.set("bcc_nas", auth.create_session("anna", "nas", "127.0.0.1"))
    assert client.get("/api/calendar/me").json()["user"] == "anna"
    assert client.get("/api/calendar/sync?since=0").status_code == 200
    client.cookies.clear()
    add_user("chef", "adminpass1", role="admin")
    client.cookies.set("bcc_nas", auth.create_session("chef", "admin", "127.0.0.1"))
    assert client.get("/api/calendar/me").status_code == 401


def test_login_is_restricted(client, anna):
    assert client.get("/api/calendar/me", headers=anna).json() == {"user": "anna", "keys": None}
    assert client.get("/api/nas/me", headers=anna).status_code == 401
    assert client.get("/api/photos/info", headers=anna).status_code == 401
    assert client.post("/api/calendar/login", json={"name": "anna", "password": "0000"}, headers=H).status_code == 401
    assert client.post("/api/calendar/login", json={"name": "anna", "password": "4817"}).status_code == 403
    # writes need the CSRF header
    no_csrf = {"Authorization": anna["Authorization"]}
    assert client.put("/api/calendar/keys", json=KEYS, headers=no_csrf).status_code == 403
    # family devices can't log in
    from bcc import db
    add_user("familien-laptop", "1234")
    db.conn().execute("UPDATE users SET kind = 'device' WHERE name = 'familien-laptop'")
    assert client.post("/api/calendar/login", json={"name": "familien-laptop", "password": "1234"}, headers=H).status_code == 401
    assert client.post("/api/calendar/logout", headers=anna).json() == {"ok": True}
    assert client.get("/api/calendar/me", headers=anna).status_code == 401


def test_keys_setup_once_then_only_wraps_change(client, anna):
    setup_keys(client, anna)
    me = client.get("/api/calendar/me", headers=anna).json()["keys"]
    assert me["pub"] == KEYS["pub"] and me["mk_rc"] == KEYS["mk_rc"]
    assert client.put("/api/calendar/keys", json=KEYS, headers=anna).status_code == 409
    # new password: only mk_pw changes
    assert client.post("/api/calendar/keys/wraps", json={"mk_pw": b("new"), "kdf": KEYS["kdf"]}, headers=anna).status_code == 200
    me = client.get("/api/calendar/me", headers=anna).json()["keys"]
    assert me["mk_pw"] == b("new") and me["mk_rc"] == KEYS["mk_rc"] and me["priv"] == KEYS["priv"]
    # garbage is refused
    assert client.post("/api/calendar/keys/wraps", json={"mk_pw": "nicht base64!", "kdf": KEYS["kdf"]}, headers=anna).status_code == 400
    assert client.post("/api/calendar/keys/wraps", json={"mk_pw": b("x"), "kdf": "{kaputt"}, headers=anna).status_code == 400


def test_calendar_sharing_and_sync(client, anna, ben):
    setup_keys(client, anna)
    # ben has no keys yet: anna can't share with him
    people = client.get("/api/calendar/people", headers=anna).json()["people"]
    assert [(p["name"], p["pub"] is not None, p["me"]) for p in people] == [("anna", True, True), ("ben", False, False)]
    r = client.post("/api/calendar/calendars", json={"id": "cal-anna-0001", "blob": b("Familie"), "key": b("ck-anna")}, headers=anna)
    assert r.status_code == 200 and r.json()["role"] == "owner"
    assert client.put("/api/calendar/calendars/cal-anna-0001/members/ben", json={"role": "reader", "key": b("ck-ben")},
                      headers=anna).status_code == 409
    setup_keys(client, ben, pub=b("pub-ben"))
    r = client.put("/api/calendar/calendars/cal-anna-0001/members/ben", json={"role": "reader", "key": b("ck-ben")}, headers=anna)
    assert [(m["user"], m["role"]) for m in r.json()["members"]] == [("anna", "owner"), ("ben", "reader")]
    # unknown person, bad role
    assert client.put("/api/calendar/calendars/cal-anna-0001/members/nobody", json={"role": "reader", "key": b("k")}, headers=anna).status_code == 404
    assert client.put("/api/calendar/calendars/cal-anna-0001/members/ben", json={"role": "owner", "key": b("k")}, headers=anna).status_code == 400

    # anna adds events, ben sees them with his own wrapped key
    assert client.put("/api/calendar/events/ev-00000001", json={"calendar": "cal-anna-0001", "blob": b("Zahnarzt")}, headers=anna).status_code == 200
    s = client.get("/api/calendar/sync", params={"since": 0}, headers=ben).json()
    assert s["reset"] is False
    assert [(c["id"], c["role"], c["key"]) for c in s["calendars"]] == [("cal-anna-0001", "reader", b("ck-ben"))]
    assert [(e["id"], e["blob"], e["by"], e["deleted"]) for e in s["events"]] == [("ev-00000001", b("Zahnarzt"), "anna", False)]
    cursor = s["cursor"]
    # a reader can't write, can't share
    assert client.put("/api/calendar/events/ev-00000002", json={"calendar": "cal-anna-0001", "blob": b("x")}, headers=ben).status_code == 403
    assert client.delete("/api/calendar/events/ev-00000001", headers=ben).status_code == 403
    assert client.put("/api/calendar/calendars/cal-anna-0001", json={"blob": b("y")}, headers=ben).status_code == 403
    # only changes after the cursor come again
    assert client.get("/api/calendar/sync", params={"since": cursor}, headers=ben).json()["events"] == []
    client.put("/api/calendar/calendars/cal-anna-0001/members/ben", json={"role": "editor", "key": b("ck-ben")}, headers=anna)
    assert client.put("/api/calendar/events/ev-00000002", json={"calendar": "cal-anna-0001", "blob": b("Kino")}, headers=ben).status_code == 200
    ch = client.get("/api/calendar/sync", params={"since": cursor}, headers=anna).json()["events"]
    assert [(e["id"], e["by"]) for e in ch] == [("ev-00000002", "ben")]

    # someone who is not a member sees nothing of it
    add_user("cara", "1357")
    cara = login(client, "cara", "1357")
    assert client.get("/api/calendar/sync", headers=cara).json()["calendars"] == []
    assert client.get("/api/calendar/sync", params={"calendar": "cal-anna-0001"}, headers=cara).status_code == 404
    assert client.put("/api/calendar/events/ev-00000001", json={"calendar": "cal-anna-0001", "blob": b("x")}, headers=cara).status_code == 404

    # unshare: ben loses access immediately
    client.delete("/api/calendar/calendars/cal-anna-0001/members/ben", headers=anna)
    assert client.get("/api/calendar/sync", headers=ben).json()["calendars"] == []
    assert client.put("/api/calendar/events/ev-00000002", json={"calendar": "cal-anna-0001", "blob": b("x")}, headers=ben).status_code == 404


def test_conflict_trash_and_move(client, anna):
    setup_keys(client, anna)
    for cid in ("cal-a-000001", "cal-b-000001"):
        client.post("/api/calendar/calendars", json={"id": cid, "blob": b(cid), "key": b("k")}, headers=anna)
    seq = client.put("/api/calendar/events/ev-00000001", json={"calendar": "cal-a-000001", "blob": b("v1")}, headers=anna).json()["seq"]
    seq2 = client.put("/api/calendar/events/ev-00000001", json={"calendar": "cal-a-000001", "blob": b("v2"), "base": seq}, headers=anna).json()["seq"]
    assert seq2 > seq
    # an edit based on the old version is refused, the answer carries the current one
    r = client.put("/api/calendar/events/ev-00000001", json={"calendar": "cal-a-000001", "blob": b("v3"), "base": seq}, headers=anna)
    assert r.status_code == 409 and r.json()["detail"]["event"]["blob"] == b("v2")
    # move to the other calendar
    client.put("/api/calendar/events/ev-00000001", json={"calendar": "cal-b-000001", "blob": b("v3")}, headers=anna)
    ev = client.get("/api/calendar/sync", headers=anna).json()["events"]
    assert [(e["id"], e["calendar"]) for e in ev] == [("ev-00000001", "cal-b-000001")]
    # trash: stays as a deleted entry, PUT restores it
    assert client.delete("/api/calendar/events/ev-00000001", headers=anna).status_code == 200
    ev = client.get("/api/calendar/sync", headers=anna).json()["events"]
    assert ev[0]["deleted"] is True and ev[0]["blob"] == b("v3")
    client.put("/api/calendar/events/ev-00000001", json={"calendar": "cal-b-000001", "blob": b("v3")}, headers=anna)
    assert client.get("/api/calendar/sync", headers=anna).json()["events"][0]["deleted"] is False
    # bad ids and too big blocks
    assert client.put("/api/calendar/events/x", json={"calendar": "cal-b-000001", "blob": b("v")}, headers=anna).status_code == 400
    assert client.put("/api/calendar/events/ev-00000009", json={"calendar": "cal-b-000001", "blob": "A" * (64 * 1024 + 4)}, headers=anna).status_code == 413


def test_trash_purge_forces_reset_of_old_cursors(client, anna):
    from bcc import routes_calendar
    setup_keys(client, anna)
    client.post("/api/calendar/calendars", json={"id": "cal-a-000001", "blob": b("a"), "key": b("k")}, headers=anna)
    client.put("/api/calendar/events/ev-00000001", json={"calendar": "cal-a-000001", "blob": b("v")}, headers=anna)
    old = client.get("/api/calendar/sync", headers=anna).json()["cursor"]
    client.delete("/api/calendar/events/ev-00000001", headers=anna)
    assert routes_calendar.purge(now=int(time.time()) + 31 * 86400) == 1
    assert client.get("/api/calendar/sync", params={"since": old}, headers=anna).json()["reset"] is True
    fresh = client.get("/api/calendar/sync", params={"since": 0}, headers=anna).json()
    assert fresh["reset"] is False and fresh["events"] == []
    assert client.get("/api/calendar/sync", params={"since": fresh["cursor"]}, headers=anna).json()["reset"] is False


def test_owner_delete_member_leave_and_key_reset(client, anna, ben):
    setup_keys(client, anna)
    setup_keys(client, ben)
    client.post("/api/calendar/calendars", json={"id": "cal-a-000001", "blob": b("a"), "key": b("k")}, headers=anna)
    client.put("/api/calendar/calendars/cal-a-000001/members/ben", json={"role": "editor", "key": b("k")}, headers=anna)
    client.post("/api/calendar/calendars", json={"id": "cal-b-000001", "blob": b("b"), "key": b("k")}, headers=ben)
    client.put("/api/calendar/calendars/cal-b-000001/members/anna", json={"role": "editor", "key": b("k")}, headers=ben)
    # ben leaves anna's calendar, it stays for anna
    assert client.delete("/api/calendar/calendars/cal-a-000001", headers=ben).json()["left"] is True
    assert [c["id"] for c in client.get("/api/calendar/sync", headers=anna).json()["calendars"]] == ["cal-a-000001", "cal-b-000001"]
    # anna resets her keys (password and code lost): her own calendars go, shared ones are left
    setup_keys(client, anna, pub=b("pub2"), reset=True)
    assert client.get("/api/calendar/sync", headers=anna).json()["calendars"] == []
    assert [c["id"] for c in client.get("/api/calendar/sync", headers=ben).json()["calendars"]] == ["cal-b-000001"]
    # the repeated create (offline queue) is accepted for the owner
    assert client.post("/api/calendar/calendars", json={"id": "cal-b-000001", "blob": b("b"), "key": b("k")}, headers=ben).status_code == 200
    assert client.post("/api/calendar/calendars", json={"id": "cal-b-000001", "blob": b("b"), "key": b("k")}, headers=anna).status_code == 409
    # deleting the account removes everything of it
    from bcc import db
    db.conn().execute("DELETE FROM users WHERE name = 'ben'")
    assert client.get("/api/calendar/sync", headers=anna).json()["calendars"] == []


def test_calendar_shared_later_comes_with_all_its_events(client, anna, ben):
    """ben's phone has synced for months when anna shares a calendar with him: what is in it already must arrive, too."""
    setup_keys(client, anna)
    setup_keys(client, ben)
    for cid, who in (("cal-anna-0001", anna), ("cal-ben-00001", ben)):
        client.post("/api/calendar/calendars", json={"id": cid, "blob": b(cid), "key": b("k")}, headers=who)
    client.put("/api/calendar/events/ev-anna-old", json={"calendar": "cal-anna-0001", "blob": b("old")}, headers=anna)
    client.put("/api/calendar/events/ev-ben-old", json={"calendar": "cal-ben-00001", "blob": b("ben")}, headers=ben)
    cursor = client.get("/api/calendar/sync", headers=ben).json()["cursor"]
    client.put("/api/calendar/calendars/cal-anna-0001/members/ben", json={"role": "reader", "key": b("k")}, headers=anna)
    s = client.get("/api/calendar/sync", params={"since": cursor}, headers=ben).json()
    assert [e["id"] for e in s["events"]] == ["ev-anna-old"]
    # only once: with the next change of his rights nothing comes again
    client.put("/api/calendar/calendars/cal-anna-0001/members/ben", json={"role": "editor", "key": b("k")}, headers=anna)
    assert client.get("/api/calendar/sync", params={"since": s["cursor"]}, headers=ben).json()["events"] == []
    # taken away and given back
    client.delete("/api/calendar/calendars/cal-anna-0001/members/ben", headers=anna)
    cursor = client.get("/api/calendar/sync", params={"since": s["cursor"]}, headers=ben).json()["cursor"]
    client.put("/api/calendar/calendars/cal-anna-0001/members/ben", json={"role": "reader", "key": b("k")}, headers=anna)
    assert [e["id"] for e in client.get("/api/calendar/sync", params={"since": cursor}, headers=ben).json()["events"]] == ["ev-anna-old"]


def test_event_moved_out_of_sight(client, anna, ben):
    """anna moves an event from the shared calendar into her own: for ben it is gone, for her it is in the other calendar."""
    setup_keys(client, anna)
    setup_keys(client, ben)
    for cid in ("cal-shared-01", "cal-private-1", "cal-both-0001"):
        client.post("/api/calendar/calendars", json={"id": cid, "blob": b(cid), "key": b("k")}, headers=anna)
    for cid in ("cal-shared-01", "cal-both-0001"):
        client.put(f"/api/calendar/calendars/{cid}/members/ben", json={"role": "editor", "key": b("k")}, headers=anna)

    def put(cal, blob):
        return client.put("/api/calendar/events/ev-00000001", json={"calendar": cal, "blob": b(blob)}, headers=anna).json()["seq"]

    def news(who, since):
        s = client.get("/api/calendar/sync", params={"since": since}, headers=who).json()
        return [(e["calendar"], e["blob"], e["deleted"], e.get("moved", False), e["by"]) for e in s["events"]], s["cursor"]
    put("cal-shared-01", "sealed for shared")
    _, at = news(ben, 0)
    put("cal-private-1", "sealed for private")
    gone = ("cal-shared-01", b("sealed for shared"), True, True, "anna")          # with the old block: ben can't open the new one
    assert news(ben, at) == ([gone], at + 1)
    assert news(anna, at)[0] == [("cal-private-1", b("sealed for private"), False, False, "anna")]
    assert client.put("/api/calendar/events/ev-00000001", json={"calendar": "cal-shared-01", "blob": b("x")}, headers=ben).status_code == 404
    # on to a calendar he can see: there it is again, and nothing says that it is gone
    put("cal-both-0001", "sealed for both")
    assert news(ben, at)[0] == [("cal-both-0001", b("sealed for both"), False, False, "anna")]
    put("cal-private-1", "again")
    assert [x[0] for x in news(ben, 0)[0]] == ["cal-shared-01", "cal-both-0001"] and all(x[3] for x in news(ben, 0)[0])
    # and back
    put("cal-shared-01", "back")
    assert news(ben, at)[0] == [("cal-shared-01", b("back"), False, False, "anna")]


def test_moved_events_are_forgotten_after_30_days(client, anna):
    from bcc import routes_calendar
    setup_keys(client, anna)
    for cid in ("cal-a-000001", "cal-b-000001"):
        client.post("/api/calendar/calendars", json={"id": cid, "blob": b(cid), "key": b("k")}, headers=anna)
    client.put("/api/calendar/events/ev-00000001", json={"calendar": "cal-a-000001", "blob": b("1")}, headers=anna)
    before = client.get("/api/calendar/sync", headers=anna).json()["cursor"]
    client.put("/api/calendar/events/ev-00000001", json={"calendar": "cal-b-000001", "blob": b("2")}, headers=anna)
    assert routes_calendar.purge(int(time.time()) + 29 * 86400) == 0
    assert routes_calendar.purge(int(time.time()) + 31 * 86400) == 1
    # who has not synced since then starts all over
    assert client.get("/api/calendar/sync", params={"since": before}, headers=anna).json()["reset"] is True
    assert [e["calendar"] for e in client.get("/api/calendar/sync", headers=anna).json()["events"]] == ["cal-b-000001"]


def test_database_from_before_the_reminders(env):
    """The tables of 2026-12 without the new column: nobody gets everything again."""
    import sqlite3
    from bcc import config, db, routes_calendar
    c = sqlite3.connect(config.DB_PATH)
    c.executescript("""
        CREATE TABLE users (name TEXT PRIMARY KEY, pw_hash TEXT, role TEXT NOT NULL, created_at INTEGER NOT NULL, last_login INTEGER);
        CREATE TABLE cal_calendars (id TEXT PRIMARY KEY, owner TEXT NOT NULL REFERENCES users(name) ON DELETE CASCADE, blob TEXT NOT NULL,
            seq INTEGER NOT NULL, created_at INTEGER NOT NULL);
        CREATE TABLE cal_members (calendar TEXT NOT NULL REFERENCES cal_calendars(id) ON DELETE CASCADE,
            user TEXT NOT NULL REFERENCES users(name) ON DELETE CASCADE, role TEXT NOT NULL, key TEXT NOT NULL, PRIMARY KEY (calendar, user));
        INSERT INTO users VALUES ('anna', NULL, 'user', 1, NULL);
        INSERT INTO cal_calendars VALUES ('cal-a-000001', 'anna', 'x', 5, 1);
        INSERT INTO cal_members VALUES ('cal-a-000001', 'anna', 'owner', 'k');""")
    c.commit()
    c.close()
    routes_calendar.conn()
    assert [tuple(r) for r in db.conn().execute("SELECT calendar, user, seq FROM cal_members")] == [("cal-a-000001", "anna", 0)]


def test_new_calendar_keys_never_lock_the_files(client, env):
    """The key of the calendar opens the files, too: "forgot password, start again" in an old calendar app made all of them unreadable."""
    from test_store import b, person
    anna = person(client, "anna", "4817")
    keys = {"pub": b("new"), "priv": b("p"), "mk_pw": b("w"), "mk_rc": b("r"), "kdf": "{}", "reset": True}
    assert client.post("/api/store/spaces", json={"id": "own:anna", "pub": b("sp"), "wrap": b("w")}, headers=anna).status_code == 200
    r = client.put("/api/calendar/keys", json=keys, headers=anna)
    assert r.status_code == 409 and "your files" in r.json()["detail"]
    assert client.get("/api/calendar/me", headers=anna).json()["keys"]["pub"] == b("pub-anna")
