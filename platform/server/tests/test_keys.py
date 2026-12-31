"""Personal E2E keys without password (/api/keys/*): first device, device list, pairing by code, revoking."""
import base64
import json

import pytest

from conftest import H, add_user


def b(s: str) -> str:
    return base64.urlsafe_b64encode(s.encode()).decode().rstrip("=")


def login(client, name, pin, path="/api/calendar/login"):
    r = client.post(path, json={"name": name, "password": pin}, headers=H)
    assert r.status_code == 200, r.text
    client.cookies.clear()
    return {**H, "Authorization": "Bearer " + r.json()["token"]}


def dev(i):
    return {"id": f"device{i:04d}", "name": f"Handy {i}", "pub": b(f"devpub{i}")}


KEYS = {"pub": b("pub"), "priv": b("priv")}


@pytest.fixture()
def anna(client, env):
    add_user("anna", "4817")
    return login(client, "anna", "4817")


@pytest.fixture()
def ben(client, env):
    add_user("ben", "2468")
    return login(client, "ben", "2468")


def test_first_device_sets_keys(client, anna):
    assert client.get("/api/keys/me", headers=anna).json()["keys"] is None
    r = client.put("/api/keys", json={**KEYS, "device": dev(1)}, headers=anna)
    assert r.status_code == 200, r.text
    me = client.get("/api/keys/me", headers=anna).json()
    assert me["keys"]["pub"] == KEYS["pub"] and me["keys"]["priv"] == KEYS["priv"] and me["keys"]["mk_rc"] is None
    assert [d["id"] for d in me["devices"]] == ["device0001"]
    people = client.get("/api/keys/people", headers=anna).json()["people"]
    assert {"name": "anna", "pub": KEYS["pub"], "me": True} in people


def test_keys_cannot_be_replaced(client, anna):
    client.put("/api/keys", json={**KEYS, "device": dev(1)}, headers=anna)
    assert client.put("/api/keys", json={"pub": b("other"), "priv": b("x"), "device": dev(2)}, headers=anna).status_code == 409
    # same key again (second app on the same phone): only registers the device
    assert client.put("/api/keys", json={**KEYS, "device": dev(2)}, headers=anna).status_code == 200
    assert len(client.get("/api/keys/devices", headers=anna).json()["devices"]) == 2


def test_recovery_code(client, anna):
    client.put("/api/keys", json={**KEYS, "device": dev(1)}, headers=anna)
    kdf = json.dumps({"rc": {"salt": "x", "rounds": 600000}})
    assert client.post("/api/keys/rc", json={"mk_rc": b("rc"), "kdf": kdf}, headers=anna).status_code == 200
    k = client.get("/api/keys/me", headers=anna).json()["keys"]
    assert k["mk_rc"] == b("rc") and k["kdf"] == kdf


def test_pair_flow(client, anna):
    client.put("/api/keys", json={**KEYS, "device": dev(1)}, headers=anna)
    new = login(client, "anna", "4817")
    code = client.post("/api/keys/pair", json={"device": dev(2)}, headers=new).json()["code"]
    assert len(code) == 8
    assert client.get(f"/api/keys/pair/{code}/result", headers=new).json() == {"waiting": True}
    info = client.get(f"/api/keys/pair/{code.lower()}", headers=anna).json()
    assert info["device"]["name"] == "Handy 2"
    assert client.post(f"/api/keys/pair/{code}/approve", json={"wrap": b("wrapped-mk")}, headers=anna).status_code == 200
    assert client.get(f"/api/keys/pair/{code}/result", headers=new).json() == {"wrap": b("wrapped-mk")}
    assert [d["id"] for d in client.get("/api/keys/devices", headers=anna).json()["devices"]] == ["device0001", "device0002"]


def test_pair_requester_cannot_approve_itself(client, anna):
    client.put("/api/keys", json={**KEYS, "device": dev(1)}, headers=anna)
    new = login(client, "anna", "4817")
    code = client.post("/api/keys/pair", json={"device": dev(2)}, headers=new).json()["code"]
    assert client.post(f"/api/keys/pair/{code}/approve", json={"wrap": b("w")}, headers=new).status_code == 403


def test_pair_other_person_404(client, anna, ben):
    code = client.post("/api/keys/pair", json={"device": dev(2)}, headers=anna).json()["code"]
    assert client.get(f"/api/keys/pair/{code}", headers=ben).status_code == 404
    assert client.post(f"/api/keys/pair/{code}/approve", json={"wrap": b("w")}, headers=ben).status_code == 404
    assert client.get(f"/api/keys/pair/{code}/result", headers=ben).status_code == 404


def test_pair_result_once(client, anna):
    client.put("/api/keys", json={**KEYS, "device": dev(1)}, headers=anna)
    new = login(client, "anna", "4817")
    code = client.post("/api/keys/pair", json={"device": dev(2)}, headers=new).json()["code"]
    client.post(f"/api/keys/pair/{code}/approve", json={"wrap": b("w")}, headers=anna)
    assert client.get(f"/api/keys/pair/{code}/result", headers=new).status_code == 200
    assert client.get(f"/api/keys/pair/{code}/result", headers=new).status_code == 404


def test_pair_result_only_for_requester(client, anna):
    client.put("/api/keys", json={**KEYS, "device": dev(1)}, headers=anna)
    new = login(client, "anna", "4817")
    code = client.post("/api/keys/pair", json={"device": dev(2)}, headers=new).json()["code"]
    client.post(f"/api/keys/pair/{code}/approve", json={"wrap": b("w")}, headers=anna)
    assert client.get(f"/api/keys/pair/{code}/result", headers=anna).status_code == 404


def test_pair_expires(client, anna, monkeypatch):
    import time as _t
    client.put("/api/keys", json={**KEYS, "device": dev(1)}, headers=anna)
    new = login(client, "anna", "4817")
    code = client.post("/api/keys/pair", json={"device": dev(2)}, headers=new).json()["code"]
    real = _t.time
    monkeypatch.setattr(_t, "time", lambda: real() + 11 * 60)
    assert client.get(f"/api/keys/pair/{code}", headers=anna).status_code == 404


def test_revoke_device_kills_session(client, anna):
    from bcc import db
    client.put("/api/keys", json={**KEYS, "device": dev(1)}, headers=anna)
    tok = login(client, "anna", "4817")
    db.conn().execute("UPDATE sessions SET device = 'device0002' WHERE token_hash = ?",
                      (__import__("hashlib").sha256(tok["Authorization"][7:].encode()).hexdigest(),))
    client.put("/api/keys", json={**KEYS, "device": dev(2)}, headers=tok)
    assert client.delete("/api/keys/devices/device0002", headers=anna).status_code == 200
    assert client.get("/api/keys/me", headers=tok).status_code == 401
    devs = client.get("/api/keys/devices", headers=anna).json()["devices"]
    assert [d["id"] for d in devs] == ["device0001"]


def test_calendar_keys_still_work(client, anna):
    from test_calendar import KEYS as CK
    cal = login(client, "anna", "4817", "/api/calendar/login")
    assert client.put("/api/calendar/keys", json=CK, headers=cal).status_code == 200
    k = client.get("/api/keys/me", headers=anna).json()["keys"]
    assert k["pub"] == CK["pub"] and k["has_pw"] is True


def test_family_device_has_no_keys(client, env):
    from bcc import db
    add_user("laptop", "9999")
    db.conn().execute("UPDATE users SET kind = 'device' WHERE name = 'laptop'")
    r = client.post("/api/sync/login", json={"name": "laptop", "password": "9999"}, headers=H)
    hdr = {**H, "Authorization": "Bearer " + r.json()["token"]}
    assert client.get("/api/keys/me", headers=hdr).status_code == 401


# ------------------------------------------------------------------ new master key from a device that still has the key
def _person_key():
    from cryptography.hazmat.primitives.asymmetric import ec
    from cryptography.hazmat.primitives.serialization import Encoding, PublicFormat
    from bcc import e2ecrypto as x
    k = ec.generate_private_key(ec.SECP256R1())
    return k, x.b64(k.public_key().public_bytes(Encoding.X962, PublicFormat.UncompressedPoint))


def _proof(k, ch):
    from cryptography.hazmat.primitives.asymmetric import ec
    from bcc import e2ecrypto as x
    shared = k.exchange(ec.ECDH(), ec.EllipticCurvePublicKey.from_encoded_point(ec.SECP256R1(), x.unb64(ch["eph"])))
    return x.b64(x.hkdf(shared, "bcc-rekey-v1:" + ch["id"]))


REKEY_KDF = json.dumps({"rc": {"salt": "y", "rounds": 600000}})


def test_rekey_with_proof(client, anna):
    k, pub = _person_key()
    client.put("/api/keys", json={"pub": pub, "priv": b("old"), "device": dev(1)}, headers=anna)
    ch = client.post("/api/keys/rekey/challenge", headers=anna).json()
    r = client.post("/api/keys/rekey", json={"id": ch["id"], "proof": _proof(k, ch), "priv": b("new"), "mk_rc": b("rc2"),
                                             "kdf": REKEY_KDF}, headers=anna)
    assert r.status_code == 200, r.text
    me = client.get("/api/keys/me", headers=anna).json()["keys"]
    assert me["pub"] == pub and me["priv"] == b("new") and me["mk_rc"] == b("rc2") and me["kdf"] == REKEY_KDF
    # one challenge, one use
    again = client.post("/api/keys/rekey", json={"id": ch["id"], "proof": _proof(k, ch), "priv": b("x"), "mk_rc": b("x"),
                                                 "kdf": REKEY_KDF}, headers=anna)
    assert again.status_code == 403
    assert client.get("/api/keys/me", headers=anna).json()["keys"]["priv"] == b("new")


def test_rekey_keeps_the_way_to_the_locked_folders_copy(client, anna):
    k, pub = _person_key()
    client.put("/api/keys", json={"pub": pub, "priv": b("old"), "mk_rc": b("rc1"), "kdf": '{"rc": {"salt": "c2FsdA", "rounds": 1}}',
                                  "device": dev(1)}, headers=anna)
    client.post("/api/store/locked", json={"pub": b("room"), "device": {"id": "phone-0001", "name": "Handy", "pub": b("d"), "wrap": b("w")}},
                headers=anna)
    client.put("/api/store/locked/recovery", json={"wrap": b("copy")}, headers=anna)
    ch = client.post("/api/keys/rekey/challenge", headers=anna).json()
    body = {"id": ch["id"], "proof": "wrong", "priv": b("new"), "mk_rc": b("rc2"), "kdf": REKEY_KDF}
    assert client.post("/api/keys/rekey", json=body, headers=anna).status_code == 403
    assert client.get("/api/store/locked", headers=anna).json()["rc_kdf"] is None        # refused: the code is still the same
    ch = client.post("/api/keys/rekey/challenge", headers=anna).json()
    assert client.post("/api/keys/rekey", json={**body, "id": ch["id"], "proof": _proof(k, ch)}, headers=anna).status_code == 200
    assert client.get("/api/store/locked", headers=anna).json()["rc_kdf"] == '{"rc": {"salt": "c2FsdA", "rounds": 1}}'


def test_rekey_needs_the_private_key(client, anna, ben):
    k, pub = _person_key()
    other, _ = _person_key()
    client.put("/api/keys", json={"pub": pub, "priv": b("old"), "device": dev(1)}, headers=anna)
    ch = client.post("/api/keys/rekey/challenge", headers=anna).json()
    body = {"id": ch["id"], "proof": _proof(other, ch), "priv": b("evil"), "mk_rc": b("rc"), "kdf": REKEY_KDF}
    assert client.post("/api/keys/rekey", json=body, headers=anna).status_code == 403
    assert client.get("/api/keys/me", headers=anna).json()["keys"]["priv"] == b("old")
    # a challenge belongs to its person only
    ch2 = client.post("/api/keys/rekey/challenge", headers=anna).json()
    body = {"id": ch2["id"], "proof": _proof(k, ch2), "priv": b("evil"), "mk_rc": b("rc"), "kdf": REKEY_KDF}
    assert client.post("/api/keys/rekey", json=body, headers=ben).status_code in (403, 404)
    assert client.get("/api/keys/me", headers=anna).json()["keys"]["priv"] == b("old")


def test_rekey_without_keys(client, anna):
    assert client.post("/api/keys/rekey/challenge", headers=anna).status_code == 404


def test_opening_the_pairing_page_again_and_again(client, env):
    """After the fifth look at it the page said "bitte 10 Minuten warten"."""
    from conftest import H, add_user
    add_user("anna", "4817")
    def hdr():
        t = client.post("/api/calendar/login", json={"name": "anna", "password": "4817"}, headers=H).json()["token"]
        client.cookies.clear()
        return {**H, "Authorization": "Bearer " + t}
    a, other = hdr(), hdr()
    body = {"device": {"id": "dev-neu-0001", "name": "Tablet", "pub": "cHVi"}}
    first = client.post("/api/keys/pair", json=body, headers=other).json()["code"]
    codes = [client.post("/api/keys/pair", json=body, headers=a) for _ in range(8)]
    assert [r.status_code for r in codes] == [200] * 8
    assert client.get(f"/api/keys/pair/{codes[-1].json()['code']}/result", headers=a).json() == {"waiting": True}
    assert client.get(f"/api/keys/pair/{first}/result", headers=other).status_code == 200        # another device keeps its code
