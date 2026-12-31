"""Calendar reminders on devices whose calendar is closed: iPad, iPhone, every browser (Web Push).

The way of a reminder: a client of the person (website or calendar app, they have the keys) works out what rings when, seals each
reminder for the receiving device and uploads the list (routes in routes_calendar.py, /api/calendar/push/*). This module sends every
box at its time to the push service of the browser maker, which hands it to the device; only the device can open it.
All connections go out, nothing has to be reachable from the internet. The server knows the devices and the times, never a title or
a place. The push service knows that something was sent, not what: the message is encrypted once more on the way (RFC 8291).

Times are in ms (UTC) like in the browser.
"""
import http.client
import json
import os
import re
import ssl
import struct
import threading
import time

from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.asymmetric.utils import decode_dss_signature
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.kdf.hkdf import HKDF

from . import config, db
from .e2ecrypto import b64, unb64

MINUTE, HOUR, DAY = 60_000, 3_600_000, 86_400_000
MAX_DEVICES = 10            # per person
MAX_ITEMS = 300             # reminders per device
MAX_BOX = 3600              # one sealed reminder (base64url text): with everything around it one message, 4096 bytes at most
MAX_CARD = 16 * 1024
AHEAD = 70 * DAY            # lists reach 60 days ahead, nothing later is taken
BACK = 12 * HOUR            # how far back a list may begin (reminders that are still waiting for the push service)
MAX_TTL = 28 * 86400        # seconds the push service keeps a message for a device that is switched off
TIMEOUT = 10                # seconds
CONTACT = "mailto:bcc@example.com"      # the standard wants an address, it tells nothing about us
# the push services of Safari, Firefox, Edge and Chrome - an address comes from the browser, so nothing else is ever called
HOSTS = re.compile(r"(?:[a-z0-9-]+\.)+(?:push\.apple\.com|push\.services\.mozilla\.com|notify\.windows\.com)|fcm\.googleapis\.com")


def ms() -> int:
    return int(time.time() * 1000)


# ---------------------------------------------------------------- the push services
def address(url: str) -> tuple[str, str] | None:
    """(host, path) of a push address, None if it does not belong to a push service we know."""
    m = re.fullmatch(r"https://([A-Za-z0-9.-]{1,253}(?::[0-9]{1,5})?)(/[!\"$-~]{1,1000})", url or "")
    if not m:
        return None
    host = m[1].lower().removesuffix(":443")
    return (host, m[2]) if HOSTS.fullmatch(host) or host == config.PUSH_TEST_HOST else None


_own: dict = {}             # path of the key file, the key, proofs made with it
_own_lock = threading.Lock()


def _key() -> ec.EllipticCurvePrivateKey:
    """The server's own key: with it the push services see that the messages come from the server the browser signed up with. Made
    once and part of the backup - with another one every device would have to switch its reminders on again."""
    path = os.path.join(os.path.dirname(config.DB_PATH), "push-key")
    with _own_lock:
        if _own.get("path") != path:
            if not os.path.exists(path):
                pem = ec.generate_private_key(ec.SECP256R1()).private_bytes(
                    serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8, serialization.NoEncryption())
                with os.fdopen(os.open(path + ".new", os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600), "wb") as f:
                    f.write(pem)
                    f.flush()
                    os.fsync(f.fileno())
                os.replace(path + ".new", path)
            with open(path, "rb") as f:
                _own.update(path=path, key=serialization.load_pem_private_key(f.read(), None), proofs={})
        return _own["key"]


def _raw(pub: ec.EllipticCurvePublicKey) -> bytes:
    return pub.public_bytes(serialization.Encoding.X962, serialization.PublicFormat.UncompressedPoint)


def public_key() -> str:
    """What a browser needs to sign up (applicationServerKey)."""
    return b64(_raw(_key().public_key()))


def _proof(host: str) -> str:
    """Signed proof who we are, for one push service (RFC 8292). Good for half a day, a new one every hour."""
    key, now = _key(), int(time.time())
    token, made = _own["proofs"].get(host, ("", 0))
    if not 0 <= now - made < 3600:
        text = b64(b'{"typ":"JWT","alg":"ES256"}') + "." + b64(json.dumps(
            {"aud": f"https://{host}", "exp": now + 12 * 3600, "sub": CONTACT}, separators=(",", ":")).encode())
        r, s = decode_dss_signature(key.sign(text.encode(), ec.ECDSA(hashes.SHA256())))
        token = f"{text}.{b64(r.to_bytes(32, 'big') + s.to_bytes(32, 'big'))}"
        _own["proofs"][host] = (token, now)
    return f"vapid t={token}, k={public_key()}"


def encrypt(plain: bytes, p256dh: bytes, auth: bytes, eph: ec.EllipticCurvePrivateKey | None = None, salt: bytes | None = None) -> bytes:
    """Encrypt a message for one browser (RFC 8291, aes128gcm). eph and salt only for the test vector of the standard."""
    eph, salt = eph or ec.generate_private_key(ec.SECP256R1()), salt or os.urandom(16)
    mine = _raw(eph.public_key())

    def kdf(secret: bytes, salt: bytes, info: bytes, n: int) -> bytes:
        return HKDF(hashes.SHA256(), n, salt, info).derive(secret)
    shared = eph.exchange(ec.ECDH(), ec.EllipticCurvePublicKey.from_encoded_point(ec.SECP256R1(), p256dh))
    ikm = kdf(shared, auth, b"WebPush: info\0" + p256dh + mine, 32)
    key, nonce = kdf(ikm, salt, b"Content-Encoding: aes128gcm\0", 16), kdf(ikm, salt, b"Content-Encoding: nonce\0", 12)
    return salt + struct.pack(">IB", 4096, len(mine)) + mine + AESGCM(key).encrypt(nonce, plain + b"\x02", None)


def _tls() -> ssl.SSLContext:
    c = ssl.create_default_context()
    if config.PUSH_TEST_CA:
        c.load_verify_locations(config.PUSH_TEST_CA)
    return c


def post(device, message: dict, ttl: int, topic: str) -> tuple[int, int]:
    """Hand a message to the push service. -> (its answer, 0 = not reached; seconds it asks us to wait)"""
    host, path = address(device["endpoint"]) or ("", "")
    if not host:
        return 0, 0
    c = http.client.HTTPSConnection(host, timeout=TIMEOUT, context=_tls())      # follows no redirects
    try:
        body = encrypt(json.dumps(message, separators=(",", ":")).encode(), unb64(device["p256dh"]), unb64(device["auth"]))
        c.request("POST", path, body, {
            "Authorization": _proof(host), "Content-Encoding": "aes128gcm", "Content-Type": "application/octet-stream",
            "TTL": str(max(60, min(MAX_TTL, ttl))), "Urgency": "high", "Topic": topic})
        r = c.getresponse()
        wait = r.getheader("Retry-After") or ""
        if not 200 <= r.status < 300:
            print(f"push: {host} answered {r.status}", flush=True)
        return r.status, int(wait) if re.fullmatch(r"[0-9]{1,6}", wait) else 0
    except (OSError, ValueError, http.client.HTTPException) as e:
        print(f"push: {host} not reached ({type(e).__name__})", flush=True)
        return 0, 0
    finally:
        c.close()


# ---------------------------------------------------------------- devices and their lists (inside a transaction of the caller)
class Refused(Exception):
    """(status, text for the person)"""


def register(c, did: str, user: str, session: str, name: str, endpoint: str, p256dh: str, auth: str, card: str):
    """Switch the reminders on for a device, or renew it: new address, new card, new sign-in."""
    old = c.execute("SELECT * FROM cal_push WHERE id = ?", (did,)).fetchone()
    if old is not None and old["user"] != user:
        raise Refused(409, "Diese Kennung ist schon vergeben.")
    # one browser has one session and one address: what it had before under another id is over
    c.execute("DELETE FROM cal_push WHERE id != ? AND (session = ? OR endpoint = ?)", (did, session, endpoint))
    if old is None:
        if c.execute("SELECT COUNT(*) AS n FROM cal_push WHERE user = ?", (user,)).fetchone()["n"] >= MAX_DEVICES:
            raise Refused(400, f"Erinnerungen gehen auf höchstens {MAX_DEVICES} Geräten. Schalte sie zuerst auf einem anderen aus.")
        c.execute("INSERT INTO cal_push (id, session, user, name, endpoint, p256dh, auth, card, created_at) VALUES (?,?,?,?,?,?,?,?,?)",
                  (did, session, user, name, endpoint, p256dh, auth, card, int(time.time())))
    else:
        new = old["card"] != card
        c.execute("UPDATE cal_push SET session = ?, name = ?, endpoint = ?, p256dh = ?, auth = ?, card = ?, rev = rev + ?, "
                  "fresh = CASE WHEN ? THEN 0 ELSE fresh END WHERE id = ?", (session, name, endpoint, p256dh, auth, card, new, new, did))
    return c.execute("SELECT * FROM cal_push WHERE id = ?", (did,)).fetchone()


def state(c, user: str) -> int:
    """Number of the last change in what the person sees."""
    return c.execute(
        "SELECT MAX(MAX(k.seq, COALESCE((SELECT MAX(seq) FROM cal_events WHERE calendar = k.id), 0), "
        "COALESCE((SELECT MAX(seq) FROM cal_gone WHERE calendar = k.id), 0))) AS n "
        "FROM cal_members m JOIN cal_calendars k ON k.id = m.calendar WHERE m.user = ?", (user,)).fetchone()["n"] or 0


def _lacks(d, newest: int, now: int) -> bool:
    """Does the device need a new list? (new device or lost access, something changed, half of the time it covers is over)"""
    return not d["fresh"] or d["seq"] < newest or now >= d["made"] + (d["until"] - d["made"]) // 2


def needs(c, user: str) -> dict | None:
    """For the sync answer: the devices of the person that need a new list, to be made for the time after `start`."""
    devices = c.execute("SELECT * FROM cal_push WHERE user = ? ORDER BY created_at, id", (user,)).fetchall()
    now, newest = ms(), state(c, user) if devices else 0
    out = []
    for d in devices:
        if _lacks(d, newest, now):
            # normally from now on (a minute of slack); earlier if something is still waiting for the push service
            first = c.execute("SELECT MIN(at) AS at FROM cal_push_queue WHERE device = ? AND sent = 0", (d["id"],)).fetchone()["at"]
            start = max(now - BACK, min(now - MINUTE, first - 1 if first else now))
            out.append({"id": d["id"], "rev": d["rev"], "card": d["card"], "start": start})
    return {"now": now, "devices": out} if out else None


def replace(c, d, seq: int, rev: int, start: int, until: int, items: list) -> int:
    """The new list of a device: complete for everything that rings after `start`. items: objects with id, at, exp, box."""
    now = ms()
    if not now - BACK - HOUR <= start <= now + HOUR or not start < until <= now + AHEAD or len(items) > MAX_ITEMS:
        raise Refused(400, "Ungültige Liste.")
    if rev != d["rev"] or seq < d["seq"]:
        raise Refused(409, "Es gibt schon eine neuere Liste.")
    keep = {i.id for i in items}
    for r in c.execute("SELECT id FROM cal_push_queue WHERE device = ? AND sent = 0 AND at > ?", (d["id"], start)).fetchall():
        if r["id"] not in keep:
            c.execute("DELETE FROM cal_push_queue WHERE device = ? AND id = ?", (d["id"], r["id"]))
    for i in items:
        if start < i.at <= until and max(i.at, now) < i.exp < now + 3650 * DAY:
            # already sent (the row is still there): never again
            c.execute("INSERT INTO cal_push_queue (device, id, at, exp, box, due) VALUES (?,?,?,?,?,?) "
                      "ON CONFLICT(device, id) DO UPDATE SET exp = excluded.exp, box = excluded.box WHERE sent = 0",
                      (d["id"], i.id, i.at, i.exp, i.box, i.at))
    c.execute("UPDATE cal_push SET fresh = 1, seq = ?, made = ?, until = ?, stale = 0, nudges = 0 WHERE id = ?", (seq, now, until, d["id"]))
    return c.execute("SELECT COUNT(*) AS n FROM cal_push_queue WHERE device = ? AND sent = 0", (d["id"],)).fetchone()["n"]


# ---------------------------------------------------------------- sending
class Sender:
    """Sleeps until the next reminder is due. A power cut may come at any moment: what is sent is noted on the disk at once, what is not
    is still there after the start. If the note is missing nevertheless, the same message goes out again and takes the place of the first
    one on the device (Topic, tag)."""

    def __init__(self):
        self.wake = threading.Event()        # there is a new list
        self.busy = threading.Lock()         # nobody sends the same reminder at the same time

    def run(self, stop: threading.Event) -> None:
        looked = None
        while not stop.is_set():
            wait = 60.0
            try:
                self.deliver()
                if looked is None or time.monotonic() - looked > 600:
                    self.look_after()
                    looked = time.monotonic()
                due = self._c().execute("SELECT MIN(due) AS due FROM cal_push_queue WHERE sent = 0").fetchone()["due"]
                wait = min(60.0, max(0.0, (due - ms()) / 1000)) if due is not None else 60.0      # at least every minute: the clock may be set
            except Exception as e:  # noqa: BLE001
                print(f"push: {type(e).__name__}", flush=True)
            self.wake.wait(wait)
            self.wake.clear()

    @staticmethod
    def _c():
        c = db.conn()
        c.execute("PRAGMA synchronous = FULL")
        return c

    def deliver(self, upto: int = 0, seconds: float = 3600) -> tuple[int, int]:
        """Send what is due - before the server is switched off also what rings until `upto`. -> (sent, still waiting)"""
        end, sent, left, down = time.monotonic() + seconds, 0, 0, {}
        with self.busy:
            c, now = self._c(), ms()
            c.execute("DELETE FROM cal_push_queue WHERE sent = 0 AND exp <= ?", (now,))
            for r in c.execute("SELECT device, id FROM cal_push_queue WHERE sent = 0 AND (due <= ? OR at <= ?) ORDER BY at", (now, upto)).fetchall():
                m = c.execute("SELECT * FROM cal_push_queue q JOIN cal_push d ON d.id = q.device WHERE q.device = ? AND q.id = ? AND sent = 0",
                              (r["device"], r["id"])).fetchone()
                if m is None:
                    continue                             # changed or gone in the meantime
                host = m["endpoint"].split("/")[2]
                if host in down or time.monotonic() > end:       # does not answer: one try is enough for this round
                    c.execute("UPDATE cal_push_queue SET due = MAX(due, ?) WHERE device = ? AND id = ?", (down.get(host, 0), r["device"], r["id"]))
                    left += 1
                    continue
                message = {"id": r["id"], "at": m["at"], "exp": m["exp"], "box": m["box"]}
                status, wait = post(m, message, (m["exp"] - now) // 1000, r["id"])
                if 200 <= status < 300:
                    sent += 1
                    c.execute("UPDATE cal_push_queue SET sent = ?, box = '' WHERE device = ? AND id = ?", (ms(), r["device"], r["id"]))
                    c.execute("UPDATE cal_push SET error = '' WHERE id = ? AND error != ''", (r["device"],))
                    # it answers again: do not let the others wait any longer
                    c.execute("UPDATE cal_push_queue SET due = at WHERE sent = 0 AND due > at AND device IN "
                              "(SELECT id FROM cal_push WHERE endpoint LIKE ?)", (f"https://{host}/%",))
                elif not self.gone(c, m["device"], status):
                    left += 1
                    # not reached: 15 s, 30 s, ... 10 min; refused: 1 min, 2 min, ... 1 h
                    pause = min(3600, wait) or (min(3600, 60 * 2 ** min(m["tries"], 9)) if status else min(600, 15 * 2 ** min(m["tries"], 9)))
                    c.execute("UPDATE cal_push_queue SET tries = tries + 1, due = ? WHERE device = ? AND id = ?",
                              (ms() + pause * 1000, r["device"], r["id"]))
                    if not status or status in (429, 503):
                        down[host] = ms() + pause * 1000
        return sent, left

    @staticmethod
    def gone(c, did: str, status: int) -> bool:
        """After an answer that is not a yes. True: the device does not want messages any more (app removed, forbidden, new address)."""
        if status in (404, 410):
            c.execute("DELETE FROM cal_push WHERE id = ?", (did,))
            return True
        c.execute("UPDATE cal_push SET error = ? WHERE id = ?", (f"Antwort {status}" if status else "nicht erreichbar", did))
        return False

    def look_after(self) -> None:
        """Every few minutes: forget old notes. And lists that nobody renews: only the person's own devices can make them, so ask to open
        the calendar once (after a day, at most three times, not at night)."""
        c, now = self._c(), ms()
        c.execute("DELETE FROM cal_push_queue WHERE sent > 0 AND at < ?", (now - DAY,))
        newest: dict = {}
        for d in c.execute("SELECT * FROM cal_push").fetchall():
            if d["user"] not in newest:
                newest[d["user"]] = state(c, d["user"])
            if not _lacks(d, newest[d["user"]], now):
                if d["stale"]:
                    c.execute("UPDATE cal_push SET stale = 0, nudges = 0 WHERE id = ?", (d["id"],))
            elif not d["stale"]:
                c.execute("UPDATE cal_push SET stale = ? WHERE id = ?", (now, d["id"]))
            elif now - d["stale"] >= DAY and d["nudges"] < 3 and now - d["nudged"] >= 14 * DAY and 9 <= time.localtime(now / 1000).tm_hour < 20:
                status, _ = post(d, {"renew": True}, 86400, "renew")
                if 200 <= status < 300:
                    c.execute("UPDATE cal_push SET nudges = nudges + 1, nudged = ? WHERE id = ?", (now, d["id"]))
                else:
                    self.gone(c, d["id"], status)


sender = Sender()
