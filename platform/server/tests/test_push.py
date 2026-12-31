"""Calendar reminders on devices whose calendar is closed (push.py): devices, lists, sending, the night, lost access, signing out.
The push service is a strict fake on this computer that opens and checks every message (fake_push.py)."""
import json
import os
import stat
import time

import pytest

from bcc import auth, config, db, push, routes_calendar
from bcc import e2ecrypto as E
from conftest import H, add_user
from fake_push import Fake
from test_calendar import b, login, setup_keys

VEC = json.load(open(os.path.join(os.path.dirname(__file__), "vectors", "push.json"), encoding="utf-8"))
CAL, CARD, DID = "/api/calendar", b("card"), "ipad-000000000001"
NOW = 1_800_000_000_000          # the clock of the tests stands still unless they move it


@pytest.fixture()
def service(tmp_path, monkeypatch):
    """The push service, reached like a real one: over https, its certificate is checked."""
    f = Fake(str(tmp_path))
    monkeypatch.setattr(config, "PUSH_TEST_HOST", f.host)
    monkeypatch.setattr(config, "PUSH_TEST_CA", f.ca)
    yield f
    f.close()


@pytest.fixture()
def clock(monkeypatch):
    class Clock:
        now = NOW

        def forward(self, ms):
            self.now += ms
    c = Clock()
    monkeypatch.setattr(push, "ms", lambda: c.now)
    monkeypatch.setattr(push.Sender, "run", lambda self, stop: None)      # nothing is sent by itself
    monkeypatch.setattr(push, "sender", push.Sender())
    monkeypatch.setattr(routes_calendar, "_tests", {})
    return c


def web(client, name, n=1):
    """A browser that is signed in to the website: headers with its cookie (the client itself keeps none)."""
    return {**H, "Cookie": f"bcc_nas={auth.create_session(name, 'nas', '127.0.0.1', 'Safari iPad')}"}


@pytest.fixture()
def anna(clock, client, env):
    add_user("anna", "4817")
    h = web(client, "anna")
    setup_keys(client, h)
    client.post(CAL + "/calendars", json={"id": "cal-anna-01", "blob": b("Anna"), "key": b("k")}, headers=h)
    return h


@pytest.fixture()
def ben(client, anna):
    add_user("ben", "2468")
    h = web(client, "ben")
    setup_keys(client, h, pub=b("pub-ben"))
    return h


def device(client, who, service, did=DID, card=CARD, code=200):
    r = client.put(f"{CAL}/push/{did}", json={"name": "Safari · iPad", **service.browser(), "card": card}, headers=who)
    assert r.status_code == code, r.text
    out = r.json()
    assert out.pop("key", push.public_key()) == push.public_key()      # a browser notices when the server got a new one
    return out


def sync(client, who, since=0):
    r = client.get(CAL + "/sync", params={"since": since}, headers=who)
    assert r.status_code == 200
    return r.json()


def item(n, at, length=push.HOUR, box=None):
    return {"id": f"reminder-{n:013d}", "at": at, "exp": at + length, "box": box or b(f"box {n}")}


def send_list(client, who, items, did=DID, code=200, **over):
    """What a client of the person does: sync, make the list for the device, upload it."""
    s = sync(client, who)
    d = next((d for d in s.get("push", {"devices": []})["devices"] if d["id"] == did), None)
    rows = db.conn().execute("SELECT rev FROM cal_push WHERE id = ?", (did,)).fetchone()
    now = push.ms()
    body = {"seq": s["cursor"], "rev": rows["rev"], "start": d["start"] if d else now - push.MINUTE, "until": now + 60 * push.DAY, "items": items, **over}
    r = client.put(f"{CAL}/push/{did}/list", json=body, headers=who)
    assert r.status_code == code, r.text
    return r.json()


def event(client, who, eid="ev-00000001", cal="cal-anna-01", blob="x"):
    r = client.put(f"{CAL}/events/{eid}", json={"calendar": cal, "blob": b(blob)}, headers=who)
    assert r.status_code == 200, r.text
    return r.json()["seq"]


def waiting(did=DID):
    return [r["id"][-2:] for r in db.conn().execute("SELECT id FROM cal_push_queue WHERE device = ? AND sent = 0 ORDER BY at", (did,))]


# ---------------------------------------------------------------- the message on its way
def test_encryption_like_the_example_of_the_standard():
    """RFC 8291, section 5."""
    from cryptography.hazmat.primitives.asymmetric import ec
    eph = ec.derive_private_key(int.from_bytes(E.unb64("yfWPiYE-n46HLnH0KqZOF1fJJU3MYrct3AELtAQ-oRw"), "big"), ec.SECP256R1())
    out = push.encrypt(b"When I grow up, I want to be a watermelon",
                       E.unb64("BCVxsr7N_eNgVRqvHtD0zTZsEc6-VV-JvLexhqUzORcxaOzi6-AYWXvTBHm4bjyPjs7Vd8pZGH6SRpkNtoIAiw4"),
                       E.unb64("BTBZMqHH6r4Tts7J_aSIgg"), eph, E.unb64("DGv6ra1nlYgDCS1FRnbzlw"))
    assert E.b64(out) == ("DGv6ra1nlYgDCS1FRnbzlwAAEABBBP4z9KsN6nGRTbVYI_c7VJSPQTBtkgcy27mlmlMoZIIgDll6e3vCYLocInmYWAmS6TlzAC8wEqKK6PBru3jl7A_yl95bQpu6cVPTpK"
                          "4Mqgkf1CXztLVBSt2Ks3oZwbuwXPXLWyouBWLVWGNWQexSgSxsj_Qulcy4a-fN")


@pytest.mark.parametrize("url,ok", [
    ("https://web.push.apple.com/QGuQyavXutnMH...~-_", True), ("https://updates.push.services.mozilla.com/wpush/v2/gAAAA_-", True),
    ("https://eu.updates.push.services.mozilla.com/x", True), ("https://fcm.googleapis.com/fcm/send/a:b", True), ("https://FCM.googleapis.com:443/wp/a", True),
    ("https://wns2-db5p.notify.windows.com/w/?token=BQYA%2bA%3d", True),
    ("http://web.push.apple.com/x", False), ("https://push.apple.com/x", False), ("https://web.push.apple.com.example.org/x", False),
    ("https://evilpush.apple.com/x", False), ("https://web.push.apple.com@example.org/x", False), ("https://example.org/?https://web.push.apple.com/x", False),
    ("https://web.push.apple.com:8443/x", False), ("https://192.168.178.1/x", False), ("https://127.0.0.1:8100/api", False), ("https://localhost/x", False),
    ("https://web.push.apple.com", False), ("https://web.push.apple.com/a b", False), ("https://web.push.apple.com/a\r\nHost: x", False),
    ("https://web.push.apple.com/a\n", False), ("https://web.push.apple.com/#a", False), ("https://googleapis.com/x", False),
    ("https://storage.googleapis.com/x", False), ("https://web.push.apple.com/" + "a" * 1001, False), ("", False), ("ftp://web.push.apple.com/x", False)])
def test_only_known_push_services(url, ok):
    assert (push.address(url) is not None) is ok


def test_own_key_is_made_once_and_only_for_the_service(env):
    k = push.public_key()
    path = os.path.join(os.path.dirname(config.DB_PATH), "push-key")
    assert len(E.unb64(k)) == 65 and stat.S_IMODE(os.stat(path).st_mode) == 0o600
    push._own.clear()                     # restart
    assert push.public_key() == k and sorted(p for p in os.listdir(os.path.dirname(path)) if "push" in p) == ["push-key"]


# ---------------------------------------------------------------- devices
def test_register_list_remove(client, anna, service):
    r = client.get(CAL + "/push", headers=anna).json()
    assert r["devices"] == [] and len(E.unb64(r["key"])) == 65
    assert device(client, anna, service) == {"id": DID, "rev": 1, "fresh": False}
    mine = web(client, "anna")
    device(client, mine, service, "handy-00000000001")
    rows = client.get(CAL + "/push", headers=mine).json()["devices"]
    assert sorted((d["id"], d["name"], d["here"], d["waiting"], d["error"]) for d in rows) == [
        ("handy-00000000001", "Safari · iPad", True, 0, ""), (DID, "Safari · iPad", False, 0, "")]
    assert "endpoint" not in json.dumps(rows) and "https" not in json.dumps(rows)          # the address stays with the server
    client.delete(f"{CAL}/push/{DID}", headers=anna)
    assert [d["id"] for d in client.get(CAL + "/push", headers=anna).json()["devices"]] == ["handy-00000000001"]


def test_what_is_refused(client, anna, ben, service):
    good = {"name": "x", **service.browser(), "card": CARD}
    url = f"{CAL}/push/{DID}"
    assert client.put(url, json=good, headers=H).status_code == 401
    assert client.put(url, json=good, headers={k: v for k, v in anna.items() if k != "X-BCC-Request"}).status_code == 403
    for bad in ({"endpoint": "https://example.org/send/1"}, {"endpoint": "https://192.168.178.1/reboot"}, {"p256dh": b("kurz")}, {"p256dh": E.b64(b"\4" + bytes(64))},
                {"auth": b("kurz")}, {"auth": "nicht base64!"}, {"card": ""}, {"card": "{}"}):
        assert client.put(url, json={**good, **bad}, headers=anna).status_code == 400, bad
    assert client.put(url, json={**good, "card": "A" * (push.MAX_CARD + 4)}, headers=anna).status_code == 413
    assert client.put(f"{CAL}/push/kurz", json=good, headers=anna).status_code == 400
    assert client.get(CAL + "/push", headers=anna).json()["devices"] == []
    # another person can't take the device over, read it, fill it or remove it
    device(client, anna, service)
    assert client.put(url, json=good, headers=ben).status_code == 409
    body = {"seq": 1, "rev": 1, "start": NOW, "until": NOW + push.DAY, "items": []}
    assert client.put(url + "/list", json=body, headers=ben).status_code == 404
    assert client.post(url + "/test", json={"id": "reminder-1", "box": b("x")}, headers=ben).status_code == 404
    client.delete(url, headers=ben)
    assert client.get(CAL + "/push", headers=ben).json()["devices"] == [] and "push" not in sync(client, ben)
    assert [d["id"] for d in client.get(CAL + "/push", headers=anna).json()["devices"]] == [DID]


def test_limits(client, anna, service):
    who = [web(client, "anna") for _ in range(push.MAX_DEVICES + 1)]
    for n in range(push.MAX_DEVICES):
        device(client, who[n], service, f"device-{n:04d}")
    r = client.put(f"{CAL}/push/device-9999", json={"name": "x", **service.browser(), "card": CARD}, headers=who[-1])
    assert r.status_code == 400 and "höchstens 10" in r.json()["detail"]
    device(client, who[0], service, "device-0000")                              # renewing one of them is fine
    did, full = "device-0000", [item(n, NOW + n * 1000 + 1000) for n in range(push.MAX_ITEMS + 1)]
    send_list(client, anna, full, did, code=413)
    assert send_list(client, anna, full[:-1], did) == {"waiting": push.MAX_ITEMS}
    send_list(client, anna, [item(1, NOW + 1000, box="A" * (push.MAX_BOX + 4))], did, code=413)
    send_list(client, anna, [{**item(1, NOW + 1000), "id": "x" * 40}], did, code=400)           # too long as a topic
    for wrong in ({"until": NOW + 100 * push.DAY}, {"until": NOW - push.DAY}, {"start": NOW - 3 * push.DAY}, {"start": NOW + 3 * push.DAY}):
        send_list(client, anna, [], did, code=400, **wrong)
    assert len(waiting(did)) == push.MAX_ITEMS


def test_same_browser_again(client, anna, ben, service):
    """New address, new sign-in, another id, another person: one browser is one device."""
    sub = service.browser()

    def put(who, did, **over):
        return client.put(f"{CAL}/push/{did}", json={"name": "x", **sub, "card": CARD, **over}, headers=who)
    put(anna, DID)
    send_list(client, anna, [item(1, NOW + push.HOUR)])
    me = {"id": DID, "key": push.public_key()}
    assert put(anna, DID).json() == {**me, "rev": 1, "fresh": True}                             # nothing new: the list stays good
    assert put(anna, DID, **service.browser()).json() == {**me, "rev": 1, "fresh": True}        # new address
    assert put(anna, DID, card=b("other")).json() == {**me, "rev": 2, "fresh": False}            # other calendars, key or time zone: a new list
    assert waiting() == ["01"]                                                                   # ... until then the old one rings
    again = web(client, "anna")
    put(again, DID)
    client.post("/api/calendar/logout", headers=anna)                                           # the old sign-in: does not matter any more
    assert waiting() == ["01"]
    assert put(again, "ipad-000000000002").status_code == 200                                   # the browser lost its memory
    assert [d["id"] for d in client.get(CAL + "/push", headers=again).json()["devices"]] == ["ipad-000000000002"]
    assert put(ben, "ipad-000000000003").status_code == 200                                     # now ben uses this iPad
    assert client.get(CAL + "/push", headers=again).json()["devices"] == []


# ---------------------------------------------------------------- who needs a list, which list counts
def test_sync_names_the_devices_that_need_a_list(client, anna, ben, service, clock):
    assert "push" not in sync(client, anna)
    device(client, anna, service)
    p = sync(client, anna)["push"]
    assert p == {"now": NOW, "devices": [{"id": DID, "rev": 1, "card": CARD, "start": NOW - push.MINUTE}]}
    assert "push" not in sync(client, ben) and "push" not in client.get(CAL + "/sync", params={"calendar": "cal-anna-01"}, headers=anna).json()
    send_list(client, anna, [item(1, NOW + push.HOUR)])
    assert "push" not in sync(client, anna)
    event(client, anna)                                                            # something new
    assert "push" in sync(client, anna)
    send_list(client, anna, [])
    client.put(CAL + "/calendars/cal-anna-01/members/ben", json={"role": "editor", "key": b("k")}, headers=anna)
    send_list(client, anna, [])
    event(client, ben, "ev-00000002")                                              # ... from somebody else
    assert "push" in sync(client, anna)
    send_list(client, anna, [])
    client.post(CAL + "/calendars", json={"id": "cal-ben-001", "blob": b("Ben"), "key": b("k")}, headers=ben)
    event(client, ben, "ev-00000003", "cal-ben-001")                               # nothing that concerns her
    assert "push" not in sync(client, anna)
    event(client, ben, "ev-00000002", "cal-ben-001")                               # moved to where she can't see it
    assert "push" in sync(client, anna)
    send_list(client, anna, [])
    clock.forward(29 * push.DAY)
    assert "push" not in sync(client, anna)
    clock.forward(2 * push.DAY)                                                    # less than 30 days left
    assert "push" in sync(client, anna)
    # so many reminders that the list ends after ten days: a new one after five
    send_list(client, anna, [], until=clock.now + 10 * push.DAY)
    assert "push" not in sync(client, anna)
    clock.forward(5 * push.DAY)
    assert "push" in sync(client, anna)


def test_older_state_never_replaces_a_newer_one(client, anna, service):
    device(client, anna, service)
    old = sync(client, anna)["cursor"]
    event(client, anna)
    send_list(client, anna, [item(2, NOW + push.HOUR)])
    r = send_list(client, anna, [item(1, NOW + push.HOUR)], seq=old, code=409)
    assert "neuere" in r["detail"] and waiting() == ["02"]
    send_list(client, anna, [item(1, NOW + push.HOUR)], rev=0, code=409)
    # a number from the future does not lock the others out
    send_list(client, anna, [item(3, NOW + push.HOUR)], seq=10 ** 9)
    event(client, anna)
    send_list(client, anna, [item(4, NOW + push.HOUR)])
    assert waiting() == ["04"]


def test_new_list_replaces_what_has_not_rung(client, anna, service, clock):
    device(client, anna, service)
    send_list(client, anna, [item(1, NOW + push.MINUTE), item(2, NOW + 2 * push.HOUR), item(3, NOW + 3 * push.HOUR)])
    clock.forward(2 * push.MINUTE)
    assert push.sender.deliver() == (1, 0)
    event(client, anna)
    # 1 has rung and comes again, 2 is gone, 3 has a new text, 4 is new, 5 was over before it came, 6 rings before the list begins,
    # 7 after its end, 8 is nonsense
    send_list(client, anna, [item(1, NOW + push.MINUTE), item(3, NOW + 3 * push.HOUR, box=b("new")), item(4, NOW + 4 * push.HOUR),
                             item(5, clock.now - 2, 1), item(6, clock.now - 2 * push.HOUR, 3 * push.HOUR),
                             item(7, NOW + 61 * push.DAY), item(8, NOW + push.HOUR, 10 ** 30)])
    assert waiting() == ["03", "04"]
    clock.forward(4 * push.HOUR)
    assert push.sender.deliver() == (1, 0)                                          # 3 is over, 4 not yet
    assert [m["message"]["id"][-2:] for m in service.got] == ["01", "04"]


# ---------------------------------------------------------------- sending
def test_the_whole_way_to_the_device(client, anna, service, clock):
    """What a client sealed comes out on the device; the server and the push service only see when."""
    v = VEC["boxes"][0]
    device(client, anna, service)
    send_list(client, anna, [{"id": v["id"], "at": NOW + push.HOUR, "exp": NOW + 2 * push.HOUR, "box": v["box"]}])
    assert push.sender.deliver() == (0, 0) and service.got == []                   # not yet
    clock.forward(push.HOUR)
    assert push.sender.deliver() == (1, 0)
    m = service.got[0]
    assert m["message"] == {"id": v["id"], "at": NOW + push.HOUR, "exp": NOW + 2 * push.HOUR, "box": v["box"]}
    assert (m["ttl"], m["topic"], m["urgency"], m["key"]) == (3600, v["id"], "high", push.public_key())
    assert m["claims"]["sub"] == "mailto:bcc@example.com"
    plain = E.ecies_unwrap(E.unb64(VEC["device"]["d"]), m["message"]["box"], "bcc-cal-push-v1", f"push:{VEC['device']['id']}:{v['id']}")
    assert plain.decode().rstrip(" ") == v["plain"] and len(plain) % 256 == 0
    # nothing of the box is kept, nothing goes out twice
    assert [tuple(r) for r in db.conn().execute("SELECT box, sent FROM cal_push_queue")] == [("", clock.now)]
    assert push.sender.deliver() == (0, 0)


def test_biggest_reminder_fits_into_one_message(client, anna, service, clock):
    device(client, anna, service)
    send_list(client, anna, [{"id": "r" * 32, "at": NOW + 1000, "exp": NOW + push.HOUR, "box": "A" * push.MAX_BOX}])
    clock.forward(1000)
    assert push.sender.deliver() == (1, 0) and 3700 < service.got[0]["size"] <= 4096


def test_tries_again_with_growing_pauses(client, anna, service, clock, capsys):
    device(client, anna, service)
    ipad2 = web(client, "anna")
    device(client, ipad2, service, "ipad-000000000002")
    for did in (DID, "ipad-000000000002"):
        send_list(client, anna, [item(1, NOW + 1000, 3 * push.HOUR), item(2, NOW + 2000, 3 * push.HOUR)], did)
    clock.forward(3000)
    host, config.PUSH_TEST_HOST = config.PUSH_TEST_HOST, "127.0.0.1:1"               # no internet (nobody answers there)
    db.conn().execute("UPDATE cal_push SET endpoint = replace(endpoint, ?, '127.0.0.1:1')", (host,))
    assert push.sender.deliver() == (0, 4)
    assert capsys.readouterr().out.count("not reached") == 1                         # one try is enough to know
    pauses = []
    for _ in range(12):
        due = db.conn().execute("SELECT MIN(due) FROM cal_push_queue WHERE sent = 0").fetchone()[0]
        assert push.sender.deliver() == (0, 0)                                       # not before that
        pauses.append((due - clock.now) // 1000)
        clock.now = due
        assert push.sender.deliver() == (0, 4)
    assert pauses[:7] == [15, 30, 60, 120, 240, 480, 600] and max(pauses) == 600
    assert client.get(CAL + "/push", headers=anna).json()["devices"][0]["error"] == "nicht erreichbar"
    config.PUSH_TEST_HOST = host                                                     # and there it is again: all of them at once
    db.conn().execute("UPDATE cal_push SET endpoint = replace(endpoint, '127.0.0.1:1', ?)", (host,))
    clock.forward(600_000)
    assert push.sender.deliver() == (4, 0) and len(service.got) == 4
    assert client.get(CAL + "/push", headers=anna).json()["devices"][0]["error"] == ""


def test_busy_service_is_left_alone_as_long_as_it_wants(client, anna, service, clock):
    device(client, anna, service)
    send_list(client, anna, [item(1, NOW + 1000), item(2, NOW + 1000)])
    clock.forward(1000)
    service.answers, service.headers = [429], {"Retry-After": "120"}
    assert push.sender.deliver() == (0, 2) and service.tried == 1
    clock.forward(119_000)
    assert push.sender.deliver() == (0, 0) and service.tried == 1
    clock.forward(1000)
    assert push.sender.deliver() == (2, 0)


def test_one_that_answers_wakes_the_others(client, anna, service, clock):
    device(client, anna, service)
    send_list(client, anna, [item(1, NOW + 1000, push.DAY), item(2, NOW + 90_000, push.DAY)])
    clock.forward(1000)
    service.answers = [500]
    assert push.sender.deliver() == (0, 1)
    db.conn().execute("UPDATE cal_push_queue SET due = ? WHERE tries = 1", (NOW + 10 * push.HOUR,))
    clock.forward(90_000)
    assert push.sender.deliver() == (1, 0) and push.sender.deliver() == (1, 0)


def test_what_nobody_needs_any_more_is_not_sent(client, anna, service, clock):
    """An outage without warning: afterwards only what is still useful."""
    device(client, anna, service)
    send_list(client, anna, [item(1, NOW + push.HOUR, push.HOUR), item(2, NOW + push.HOUR, 9 * push.HOUR), item(3, NOW + 9 * push.HOUR)])
    clock.forward(8 * push.HOUR)
    assert push.Sender().deliver() == (1, 0)
    assert service.got[0]["message"]["id"].endswith("02") and service.got[0]["ttl"] == 2 * 3600 and waiting() == ["03"]


@pytest.mark.parametrize("code", [404, 410])
def test_device_that_does_not_want_any_more(client, anna, service, clock, code):
    device(client, anna, service)
    other = web(client, "anna")
    device(client, other, service, "ipad-000000000002")
    for did in (DID, "ipad-000000000002"):
        send_list(client, anna, [item(1, NOW + 1000), item(2, NOW + 1000)], did)
    clock.forward(1000)
    service.answers = [code]
    assert push.sender.deliver() == (2, 0)
    assert len(client.get(CAL + "/push", headers=anna).json()["devices"]) == 1
    assert db.conn().execute("SELECT COUNT(*) FROM cal_push_queue WHERE sent = 0").fetchone()[0] == 0


def test_restart_loses_nothing_and_repeats_nothing(client, anna, service, clock):
    device(client, anna, service)
    send_list(client, anna, [item(1, NOW + 1000), item(2, NOW + 5000)])
    clock.forward(1000)
    assert push.sender.deliver() == (1, 0)
    db._local.conn.close()
    db._local.conn = None                                                          # power cut
    clock.forward(5000)
    assert push.Sender().deliver() == (1, 0)
    assert [m["message"]["id"][-2:] for m in service.got] == ["01", "02"]


def test_thread_sends_at_the_right_moment(env, client, service, monkeypatch):
    """The real thread of the server with the real clock: a new list wakes it, then it sleeps exactly until the time has come."""
    add_user("anna", "4817")
    h = web(client, "anna")
    setup_keys(client, h)
    device(client, h, service)
    at = push.ms() + 1500
    send_list(client, h, [item(1, at), item(2, at + 3_600_000)])
    while not service.got and push.ms() < at + 5000:
        time.sleep(0.01)
    assert 0 <= push.ms() - at < 1000 and [m["message"]["id"][-2:] for m in service.got] == ["01"]


# ---------------------------------------------------------------- the night
def here():
    from fastapi.testclient import TestClient
    from bcc.main import app
    return TestClient(app, base_url="http://127.0.0.1", client=("127.0.0.1", 4711))


def test_before_the_night_everything_until_the_start(client, anna, service, clock, tmp_path):
    (tmp_path / "no-alerts-key").write_text("testkey")
    device(client, anna, service)
    wake = NOW // 1000 + 8 * 3600
    night = [item(1, NOW + push.HOUR, 12 * push.HOUR), item(2, wake * 1000 + 9 * push.MINUTE), item(3, wake * 1000 + 11 * push.MINUTE)]
    send_list(client, anna, night)
    key = {"X-BCC-Alert-Key": "testkey"}
    # only the server itself may ask for it
    assert client.post(CAL + "/push/flush", json={"until": wake}, headers=key).status_code == 403
    with here() as c:
        assert c.post(CAL + "/push/flush", json={"until": wake + 600}).status_code == 403
        assert c.post(CAL + "/push/flush", json={"until": wake + 600}, headers={**key, "X-Forwarded-For": "127.0.0.1"}).status_code == 403
        assert service.got == []
        assert c.post(CAL + "/push/flush", json={"until": wake + 600}, headers=key).json() == {"sent": 2, "left": 0}
        assert c.post(CAL + "/push/flush", json={"until": wake + 600}, headers=key).json() == {"sent": 0, "left": 0}
    assert [(m["message"]["id"][-2:], m["ttl"]) for m in service.got] == [("01", 13 * 3600), ("02", 9 * 3600 + 540)]      # good until the event is over
    # the morning after: a new list with the same reminders, and nothing rings a second time
    clock.forward(8 * push.HOUR + 9 * push.MINUTE)
    event(client, anna)
    send_list(client, anna, night)
    assert push.Sender().deliver() == (0, 0) and waiting() == ["03"]
    clock.forward(2 * push.MINUTE)
    assert push.sender.deliver() == (1, 0) and len(service.got) == 3


def test_night_without_internet(client, anna, service, clock):
    """Nothing gets through before the server goes off: then it goes out after the start, as long as it is useful."""
    device(client, anna, service)
    send_list(client, anna, [item(1, NOW + push.HOUR, 12 * push.HOUR), item(2, NOW + 2 * push.HOUR)])
    service.answers = [503]
    assert push.sender.deliver(upto=NOW + 8 * push.HOUR, seconds=20) == (0, 2)
    clock.forward(8 * push.HOUR)
    assert push.Sender().deliver() == (1, 0) and service.got[0]["message"]["id"].endswith("01")


def test_flush_takes_no_longer_than_it_may(client, anna, service, clock):
    device(client, anna, service)
    send_list(client, anna, [item(n, NOW + push.HOUR) for n in range(1, 4)])
    assert push.sender.deliver(upto=NOW + 8 * push.HOUR, seconds=-1) == (0, 3) and service.tried == 0


# ---------------------------------------------------------------- the end of it
def shared(client, anna, ben, service):
    """ben sees anna's calendar and his device rings for it."""
    client.put(CAL + "/calendars/cal-anna-01/members/ben", json={"role": "editor", "key": b("k")}, headers=anna)
    device(client, ben, service, "ben-000000000001")
    send_list(client, ben, [item(1, NOW + push.HOUR)], "ben-000000000001")
    assert waiting("ben-000000000001") == ["01"] and "push" not in sync(client, ben)
    return sync(client, ben)["cursor"]


def how_unshare(client, anna, ben): client.delete(CAL + "/calendars/cal-anna-01/members/ben", headers=anna)
def how_leave(client, anna, ben): client.delete(CAL + "/calendars/cal-anna-01", headers=ben)
def how_delete(client, anna, ben): client.delete(CAL + "/calendars/cal-anna-01", headers=anna)
def how_reset(client, anna, ben): setup_keys(client, anna, reset=True)
def how_account(client, anna, ben): db.conn().execute("DELETE FROM users WHERE name = 'anna'")


@pytest.mark.parametrize("lose", [how_unshare, how_leave, how_delete, how_reset, how_account])
def test_lost_calendar_does_not_ring_any_more(client, anna, ben, service, clock, lose):
    before = shared(client, anna, ben, service)
    lose(client, anna, ben)
    assert waiting("ben-000000000001") == []
    # a list from before (a phone that did not know yet) is refused, the next sync asks for a new one
    send_list(client, ben, [item(1, NOW + push.HOUR)], "ben-000000000001", seq=before, code=409)
    s = sync(client, ben)
    assert s["calendars"] == [] and [d["id"] for d in s["push"]["devices"]] == ["ben-000000000001"]
    send_list(client, ben, [], "ben-000000000001")
    assert "push" not in sync(client, ben)


def sign_out(client, h, env): client.post("/api/nas/logout", headers=h)


def end_in_the_verwaltung(client, h, env):
    add_user("chef", "adminpass1", role="admin")
    a = {**H, "Cookie": f"bcc_admin={auth.create_session('chef', 'admin', '127.0.0.1')}"}
    s = next(s for s in client.get("/api/admin/sessions", headers=a).json()["sessions"] if s["user"] == "anna")
    assert s["rings"] is True
    assert client.post(f"/api/admin/sessions/{s['id']}/end", headers=a).status_code == 200


def end_all(client, h, env): auth.end_user_sessions("anna")
def remove_account(client, h, env): db.conn().execute("DELETE FROM users WHERE name = 'anna'")
def switch_off(client, h, env): client.delete(f"{CAL}/push/{DID}", headers=h)


@pytest.mark.parametrize("end", [sign_out, end_in_the_verwaltung, end_all, remove_account, switch_off])
def test_signed_out_is_silent(client, anna, service, clock, env, end):
    device(client, anna, service)
    send_list(client, anna, [item(1, NOW + 1000)])
    end(client, anna, env)
    clock.forward(1000)
    assert push.sender.deliver() == (0, 0) and service.got == []
    for t in ("cal_push", "cal_push_queue"):
        assert db.conn().execute(f"SELECT COUNT(*) FROM {t}").fetchone()[0] == 0


class Round:
    """Lets the hourly clean-up of the server run once."""
    n = 0

    def wait(self, _):
        self.n += 1
        return self.n > 2


def test_rings_although_nobody_opened_the_website_for_a_month(client, anna, service, clock):
    """The login ends after 30 days like every other one, the reminders do not."""
    from bcc import main
    quiet = web(client, "anna")
    device(client, anna, service)
    phone = login(client, "anna", "4817")
    send_list(client, phone, [item(1, NOW + push.HOUR)])
    c = db.conn()
    c.execute("UPDATE sessions SET last_seen = last_seen - ? WHERE app = 'nas'", (31 * 86400,))
    assert client.get("/api/nas/me", headers=anna).status_code == 401 and client.get("/api/nas/me", headers=quiet).status_code == 401
    assert c.execute("SELECT COUNT(*) FROM sessions WHERE app = 'nas'").fetchone()[0] == 1       # the one that rings is still there
    main._housekeeping(Round())
    assert waiting() == ["01"]
    # signed in again: the browser reports itself, the old session is not needed any more
    device(client, web(client, "anna"), service)
    main._housekeeping(Round())
    assert waiting() == ["01"] and c.execute("SELECT COUNT(*) FROM sessions WHERE app = 'nas'").fetchone()[0] == 1


# ---------------------------------------------------------------- try it out, stay informed
def test_test_reminder(client, anna, service, clock):
    device(client, anna, service)
    url, body = f"{CAL}/push/{DID}/test", {"id": "reminder-test", "box": b("box")}
    assert client.post(url, json=body, headers=anna).json() == {"ok": True}
    assert service.got[0]["message"] == {"id": "reminder-test", "at": NOW, "exp": NOW + push.HOUR, "box": b("box")}
    assert client.post(url, json=body, headers=anna).status_code == 429
    clock.forward(5000)
    service.code = 403
    r = client.post(url, json=body, headers=anna)
    assert r.status_code == 503 and "403" in r.json()["detail"] and client.get(CAL + "/push", headers=anna).json()["devices"][0]["error"] == "Antwort 403"
    clock.forward(5000)
    service.code = 410
    r = client.post(url, json=body, headers=anna)
    assert r.status_code == 410 and "nicht mehr angemeldet" in r.json()["detail"]
    assert client.post(url, json=body, headers=anna).status_code == 404
    service.code = 201                                                  # the browser signs up anew and tries again, without waiting
    device(client, anna, service)
    assert client.post(url, json=body, headers=anna).json() == {"ok": True}


def test_asks_to_open_the_calendar_when_nobody_renews_the_list(client, anna, service, clock, monkeypatch):
    monkeypatch.setenv("TZ", "Europe/Berlin")
    time.tzset()
    try:
        clock.now = int(time.mktime((2027, 1, 18, 12, 0, 0, 0, 0, -1))) * 1000
        device(client, anna, service)
        send_list(client, anna, [])
        look = push.sender.look_after
        look()
        event(client, anna)                                     # entered on another device, nobody makes a list
        look()
        clock.forward(23 * push.HOUR)
        look()
        assert service.got == []
        clock.forward(10 * push.HOUR)                           # a day later, but at night
        look()
        assert service.got == []
        clock.forward(12 * push.HOUR)
        look()
        look()
        assert [m["message"] for m in service.got] == [{"renew": True}]
        for _ in range(60):                                     # not every day, and not forever
            clock.forward(push.DAY)
            look()
        assert len(service.got) == 3
        send_list(client, anna, [])
        look()
        assert db.conn().execute("SELECT stale, nudges FROM cal_push").fetchone()[:] == (0, 0)
    finally:
        monkeypatch.undo()
        time.tzset()


def test_old_notes_are_forgotten(client, anna, service, clock):
    device(client, anna, service)
    send_list(client, anna, [item(1, NOW + 1000)])
    clock.forward(1000)
    push.sender.deliver()
    push.sender.look_after()
    assert db.conn().execute("SELECT COUNT(*) FROM cal_push_queue").fetchone()[0] == 1
    clock.forward(25 * push.HOUR)
    push.sender.look_after()
    assert db.conn().execute("SELECT COUNT(*) FROM cal_push_queue").fetchone()[0] == 0


def test_vectors():
    """The other sides have the same ones (website, calendar app)."""
    v = VEC["card"]
    from cryptography.hazmat.primitives.asymmetric import ec
    own = ec.derive_private_key(int.from_bytes(E.unb64(VEC["person"]["d"]), "big"), ec.SECP256R1())
    key = E.hkdf(own.exchange(ec.ECDH(), own.public_key()), "bcc-cal-push-dev-v1")
    assert E.open_(key, E.unb64(v["sealed"]), f"push-dev:{VEC['device']['id']}").decode() == v["plain"]
    for x in VEC["boxes"]:
        assert E.ecies_unwrap(E.unb64(VEC["device"]["d"]), x["box"], "bcc-cal-push-v1", f"push:{VEC['device']['id']}:{x['id']}").decode().rstrip(" ") == x["plain"]
        assert len(x["box"]) <= push.MAX_BOX
    for lst in VEC["lists"]:
        assert [e["at"] for e in lst["expect"]] == sorted(e["at"] for e in lst["expect"]) and all(e["at"] < e["exp"] for e in lst["expect"])
        assert all(lst["start"] < e["at"] <= lst["until"] for e in lst["expect"])
    web_copy = os.path.join(os.path.dirname(__file__), "..", "..", "web", "apps", "nas", "src", "e2e", "vectors", "push.json")
    if os.path.exists(web_copy):
        assert json.load(open(web_copy, encoding="utf-8")) == VEC
