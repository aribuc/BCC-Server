"""The sealed channel: same bytes as the page (node), nothing works twice, nothing can be changed on the way."""
import json
import os
import shutil
import subprocess
import sys

import pytest

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.dirname(HERE))
import channel  # noqa: E402

V = json.load(open(os.path.join(HERE, "vectors.json")))
KEYS = channel.derive(V["code"], bytes.fromhex(V["salt"]))


def test_vectors():
    assert (KEYS[0].hex(), KEYS[1].hex()) == (V["enc"], V["mac"])
    for m in V["messages"]:
        args = m["direction"].encode(), m["path"]
        bound = bytes.fromhex(m["bound"])
        sealed = channel.seal(KEYS, *args, m["text"].encode(), bound, bytes.fromhex(m["nonce"]))
        assert sealed.hex() == m["sealed"]
        assert channel.unseal(KEYS, *args, sealed, bound).decode() == m["text"]


@pytest.mark.skipif(not shutil.which("node"), reason="node fehlt")
def test_page_and_server_speak_the_same():
    r = subprocess.run(["node", os.path.join(HERE, "channel.test.mjs")], capture_output=True, text=True)
    assert r.returncode == 0, r.stderr
    m = json.loads(r.stdout)
    keys = channel.derive(m["code"], bytes.fromhex(m["salt"]))
    assert channel.unseal(keys, b"C", m["path"], bytes.fromhex(m["sealed"])).decode() == "Grüße 🦋"


def test_code():
    for _ in range(50):
        c = channel.new_code()
        assert len(c) == 16 and set(c) <= set(channel.ALPHABET)
        assert channel.normalise(channel.pretty(c).lower()) == c
    assert channel.normalise(V["typed"]) == V["code"]
    assert channel.normalise("oOiIlL0011223344") == "0011110011223344"
    for bad in ("", "ABCD", V["code"] + "7", V["code"][:-1] + "U", V["code"][:-1] + "ß", None):
        assert channel.normalise(bad) is None


def test_every_message_once():
    ch = channel.Channel(V["code"])
    msg = channel.seal(ch.keys, b"C", "/api/state", b"{}")
    plain, nonce, keys = ch.read("/api/state", msg)
    assert plain == b"{}" and nonce == msg[:16]
    with pytest.raises(channel.Refused, match="replay"):
        ch.read("/api/state", msg)
    answer = ch.answer(keys, "/api/state", b"ok", nonce)
    assert channel.unseal(ch.keys, b"S", "/api/state", answer, nonce) == b"ok"
    with pytest.raises(channel.Refused):            # the answer to another request
        channel.unseal(ch.keys, b"S", "/api/state", answer, bytes(16))
    with pytest.raises(channel.Refused):            # an answer sent back as a request
        ch.read("/api/state", answer)


def test_changed_on_the_way():
    ch = channel.Channel(V["code"])
    msg = channel.seal(ch.keys, b"C", "/api/plan", b"system=a")
    for i in range(len(msg)):
        bad = bytearray(msg)
        bad[i] ^= 1
        with pytest.raises(channel.Refused):
            ch.read("/api/plan", bytes(bad))
    with pytest.raises(channel.Refused):
        ch.read("/api/start", msg)                  # for another address
    with pytest.raises(channel.Refused):
        ch.read("/api/plan", msg[:40])
    assert not ch.seen                              # refused messages leave nothing behind
    assert ch.read("/api/plan", msg)[0] == b"system=a"


def test_new_start_new_salt_and_wrong_code():
    a, b = channel.Channel(V["code"]), channel.Channel(V["code"])
    msg = channel.seal(a.keys, b"C", "/api/state", b"{}")
    with pytest.raises(channel.Refused):            # recorded before the restart
        b.read("/api/state", msg)
    with pytest.raises(channel.Refused):
        a.read("/api/state", channel.seal(channel.derive("0" * 16, a.salt), b"C", "/api/state", b"{}"))
    a.change_code("1" * 16)
    with pytest.raises(channel.Refused):
        a.read("/api/state", msg)


def test_memory_stays_small(monkeypatch):
    monkeypatch.setattr(channel, "MAX_SEEN", 5)
    ch = channel.Channel(V["code"])
    salt = ch.salt
    for _ in range(5):
        ch.read("/x", channel.seal(ch.keys, b"C", "/x", b""))
    assert ch.salt != salt and not ch.seen          # a new salt: the page derives its keys again
