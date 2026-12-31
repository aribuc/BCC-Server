"""Reference vectors for the reminders on devices whose calendar is closed (server push.py, website cal/remind.ts and e2e-sw.js, calendar
app Remind.kt). All sides must open the same boxes and come to the same times. The expected times are written down here as wall clocks,
worked out by hand, so they check both programs.

Run:  python server/tests/vectors/make_push_vectors.py   (needs `cryptography`; only for regenerating, then copy push.json to
web/apps/nas/src/e2e/vectors/)
"""
import datetime
import hashlib
import hmac
import json
import os
import sys
from zoneinfo import ZoneInfo

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(HERE, "..", ".."))
from cryptography.hazmat.primitives.asymmetric import ec  # noqa: E402
from bcc import e2ecrypto as E  # noqa: E402

BERLIN = "Europe/Berlin"
DAY = 86_400_000


def ms(text: str, zone: str = BERLIN, fold: int = 0) -> int:
    """'2027-03-28 10:00' as a wall clock in the zone."""
    return int(datetime.datetime.strptime(text, "%Y-%m-%d %H:%M").replace(tzinfo=ZoneInfo(zone), fold=fold).timestamp()) * 1000


def day(text: str) -> int:
    return (datetime.date.fromisoformat(text) - datetime.date(1970, 1, 1)).days


def timed(eid, title, begin, minutes, reminders, zone=BERLIN, **more):
    s = ms(begin, zone)
    return {"id": eid, "calendar": "cal-familie", "title": title, "allDay": False, "start": s, "end": s + minutes * 60_000, "tz": zone,
            "reminders": reminders, **more}


def whole(eid, title, first, days, reminders, **more):
    return {"id": eid, "calendar": "cal-familie", "title": title, "allDay": True, "start": day(first), "end": day(first) + days, "tz": BERLIN,
            "reminders": reminders, **more}


def ring(eid, at, exp, on, minutes, zone=BERLIN):
    """What has to come out: rings at / is over at (wall clocks), the day it belongs to and the minutes before the start."""
    return {"ev": eid, "at": ms(at, zone) if isinstance(at, str) else at, "exp": ms(exp, zone) if isinstance(exp, str) else exp, "day": day(on),
            "minutes": minutes}


store = json.load(open(os.path.join(HERE, "store.json")))["person"]
person_d, person_pub = E.unb64(store["d"]), store["pub"]
did, dev_d = "ipad-0123456789abcdef", bytes(range(1, 33))
dev = ec.derive_private_key(int.from_bytes(dev_d, "big"), ec.SECP256R1())
dev_pub = E.b64(dev.public_key().public_bytes(E.Encoding.X962, E.PublicFormat.UncompressedPoint))

# the card of a device: only the person's own key opens and makes it (key agreement of the person's key with itself)
own = ec.derive_private_key(int.from_bytes(person_d, "big"), ec.SECP256R1())
card_key = E.hkdf(own.exchange(ec.ECDH(), E._pub(E.unb64(person_pub))), "bcc-cal-push-dev-v1")
card = json.dumps({"v": 1, "pub": dev_pub, "zone": BERLIN, "hidden": ["cal-arbeit"]}, separators=(",", ":"))

ck = bytes(range(32))
id_key = E.hkdf(ck, "bcc-cal-push-id-v1")


def rid(ev, orig, minutes, at):
    return E.b64(hmac.new(id_key, f"{did}:{ev}:{orig}:{minutes}:{at}".encode(), hashlib.sha256).digest()[:16])


ids = [{"event": e, "orig": o, "minutes": m, "at": a, "id": rid(e, o, m, a)} for e, o, m, a in (
    ("e0e0e0e0e0e0e0e0e0e0e0e0e0e0e0e0", ms("2027-03-28 10:00"), 30, ms("2027-03-28 09:30")), ("geburtstag", day("2027-03-28"), -540, ms("2027-03-28 09:00")))]


def box(plain, now, text, zone=BERLIN):
    text_ = json.dumps(plain, ensure_ascii=False, separators=(",", ":"))
    raw = text_.encode()
    i = rid(plain["ev"], plain["start"], 30, now)
    return {"id": i, "plain": text_, "box": E.ecies_wrap(dev_pub, raw + b" " * (-len(raw) % 256), "bcc-cal-push-v1", f"push:{did}:{i}"),
            "now": now, "zone": zone, "title": plain["title"] or "(Ohne Titel)", "text": text}


def plain(title, start, end, all_day=False, loc="", on=None):
    return {"v": 1, "title": title, "start": start, "end": end, "allDay": all_day, "loc": loc, "cal": "Familie", "ev": "e1", "day": day(on)}


boxes = [
    box(plain("Zahnarzt üöä 🦷", ms("2026-12-28 14:00"), ms("2026-12-28 15:00"), loc="Praxis", on="2026-12-28"), ms("2026-12-28 13:30"),
        "Heute, 14:00 – 15:00 · Praxis"),
    box(plain("", ms("2026-12-29 00:30"), ms("2026-12-29 01:00"), on="2026-12-29"), ms("2026-12-28 23:45"), "Morgen, 00:30 – 01:00"),
    box(plain("Urlaub", ms("2027-01-04 08:00"), ms("2027-01-04 09:15"), on="2027-01-04"), ms("2026-12-28 08:00"), "Mo., 4. Jan., 08:00 – 09:15"),
    box(plain("Geburtstag Oma", day("2026-12-29"), day("2026-12-30"), True, "Köln", on="2026-12-29"), ms("2026-12-28 17:00"), "Morgen, ganztägig · Köln"),
    box(plain("Call", ms("2026-12-28 23:30"), ms("2026-12-29 00:30"), on="2026-12-29"), ms("2026-12-28 23:00"), "Heute, 07:30 – 08:30", "Asia/Tokyo"),
]

cals = [{"id": "cal-familie", "name": "Familie"}, {"id": "cal-arbeit", "name": "Arbeit"}]
spring = [
    timed("chor", "Chor", "2027-03-21 10:00", 90, [30, 1440], rrule="FREQ=WEEKLY;BYDAY=SU;COUNT=3"),
    whole("geburtstag", "Geburtstag", "1980-03-28", 1, [420, -540, 9540, -150], rrule="FREQ=YEARLY"),
    whole("messe", "Messe", "2027-03-27", 3, [-540, 900]),
    timed("anruf", "Telefonat", "2027-04-01 09:00", 30, [10], zone="America/New_York"),
    timed("tabletten", "Tabletten", "2027-03-26 08:00", 10, [5], rrule="FREQ=DAILY;COUNT=4", exdates=[ms("2027-03-27 08:00")]),
    timed("tabletten-28", "Tabletten später", "2027-03-28 09:00", 10, [0], parent="tabletten", orig=ms("2027-03-28 08:00")),
    timed("waise", "Rest einer gelöschten Serie", "2027-03-28 12:00", 10, [0], parent="weg", orig=ms("2027-03-28 12:00")),
    timed("müll", "Müll raus", "2027-03-30 06:00", 0, [0]),
    timed("prüfung", "Prüfung", "2027-06-10 10:00", 60, [40320]),
    timed("vorbei", "schon geklingelt", "2027-03-25 12:20", 60, [30]),
    timed("genau", "genau jetzt", "2027-03-25 12:30", 60, [30]),
    {**timed("weg", "gelöscht", "2027-03-29 12:00", 60, [10]), "deleted": True},
    {**timed("arbeit", "ausgeblendet", "2027-03-29 12:00", 60, [10]), "calendar": "cal-arbeit"},
    {**timed("fremd", "Kalender ohne Zugriff", "2027-03-29 12:00", 60, [10]), "calendar": "cal-fremd"},
]
autumn = [
    whole("reformation", "Reformationstag", "2027-10-31", 1, [-540, 420, -150]),
    timed("chor", "Chor", "2027-10-10 10:00", 90, [1440, 60], rrule="FREQ=WEEKLY;UNTIL=20271107"),
    timed("nacht", "Nachtschicht", "2027-10-30 22:00", 540, [0]),
]
lists = [
    {"name": "spring, clocks go forward", "zone": BERLIN, "hidden": ["cal-arbeit"], "start": ms("2027-03-25 12:00"), "until": ms("2027-05-24 12:00"),
     "events": spring, "expect": [
         ring("tabletten", "2027-03-26 07:55", "2027-03-26 08:10", "2027-03-26", 5),
         ring("messe", "2027-03-26 09:00", "2027-03-30 00:00", "2027-03-27", 900),
         ring("messe", "2027-03-27 09:00", "2027-03-30 00:00", "2027-03-27", -540),
         ring("chor", "2027-03-27 09:00", "2027-03-28 11:30", "2027-03-28", 1440),            # exactly 24 hours before
         ring("geburtstag", "2027-03-27 17:00", "2027-03-29 00:00", "2027-03-28", 420),       # whole days: as the clock on the wall says
         ring("geburtstag", "2027-03-28 03:30", "2027-03-29 00:00", "2027-03-28", -150),      # 02:30 does not exist in this night
         ring("geburtstag", "2027-03-28 09:00", "2027-03-29 00:00", "2027-03-28", -540),
         ring("tabletten-28", "2027-03-28 09:00", "2027-03-28 09:10", "2027-03-28", 0),
         ring("chor", "2027-03-28 09:30", "2027-03-28 11:30", "2027-03-28", 30),
         ring("tabletten", "2027-03-29 07:55", "2027-03-29 08:10", "2027-03-29", 5),
         ring("müll", "2027-03-30 06:00", "2027-03-30 06:10", "2027-03-30", 0),               # no length: still good for ten minutes
         ring("anruf", "2027-04-01 14:50", "2027-04-01 15:30", "2027-04-01", 10),
         ring("chor", "2027-04-03 10:00", "2027-04-04 11:30", "2027-04-04", 1440),
         ring("chor", "2027-04-04 09:30", "2027-04-04 11:30", "2027-04-04", 30),
         ring("prüfung", "2027-05-13 10:00", "2027-06-10 11:00", "2027-06-10", 40320)]},
    {"name": "autumn, clocks go back", "zone": BERLIN, "hidden": [], "start": ms("2027-10-29 00:00"), "until": ms("2027-11-10 00:00"),
     "events": autumn, "expect": [
         ring("chor", "2027-10-30 11:00", "2027-10-31 11:30", "2027-10-31", 1440),
         ring("reformation", "2027-10-30 17:00", "2027-11-01 00:00", "2027-10-31", 420),
         ring("nacht", "2027-10-30 22:00", "2027-10-31 06:00", "2027-10-30", 0),
         ring("reformation", "2027-10-31 02:30", "2027-11-01 00:00", "2027-10-31", -150),     # there are two of them: the first one
         ring("reformation", "2027-10-31 09:00", "2027-11-01 00:00", "2027-10-31", -540),
         ring("chor", "2027-10-31 09:00", "2027-10-31 11:30", "2027-10-31", 60),
         ring("chor", "2027-11-06 10:00", "2027-11-07 11:30", "2027-11-07", 1440),
         ring("chor", "2027-11-07 09:00", "2027-11-07 11:30", "2027-11-07", 60)]},
    {"name": "the device is in another time zone", "zone": "Asia/Tokyo", "hidden": [], "start": ms("2027-10-29 00:00"), "until": ms("2027-11-01 00:00"),
     "events": autumn, "expect": [
         ring("reformation", "2027-10-30 17:00", "2027-11-01 00:00", "2027-10-31", 420, "Asia/Tokyo"),
         ring("chor", ms("2027-10-30 11:00"), ms("2027-10-31 11:30"), "2027-10-31", 1440),
         ring("reformation", "2027-10-31 02:30", "2027-11-01 00:00", "2027-10-31", -150, "Asia/Tokyo"),
         ring("nacht", ms("2027-10-30 22:00"), ms("2027-10-31 06:00"), "2027-10-31", 0),
         ring("reformation", "2027-10-31 09:00", "2027-11-01 00:00", "2027-10-31", -540, "Asia/Tokyo"),
         ring("chor", ms("2027-10-31 09:00"), ms("2027-10-31 11:30"), "2027-10-31", 60)]},
]
out = {
    "person": {k: store[k] for k in ("d", "pub", "pkcs8")},
    "device": {"id": did, "d": E.b64(dev_d), "pub": dev_pub},
    "card": {"plain": card, "sealed": E.b64(E.seal(card_key, card.encode(), f"push-dev:{did}"))},
    "calendar_key": E.b64(ck), "ids": ids, "boxes": boxes, "calendars": cals, "lists": lists,
}
json.dump(out, open(os.path.join(HERE, "push.json"), "w", encoding="utf-8"), indent=1, ensure_ascii=False)
print("ok", [len(x["expect"]) for x in lists])
