"""Reference vectors for the calendar format (calendar app Crypto.kt/Store.kt and the NAS website must read them).

Run:  python server/tests/vectors/make_calendar_vectors.py   (needs `cryptography`; only for regenerating)
Uses the person key of store.json: the calendar key is wrapped for it like the app does (ECIES, "bcc-cal-wrap-v1").
"""
import base64
import json
import os
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(HERE, "..", ".."))
from bcc import e2ecrypto as E  # noqa: E402

store = json.load(open(os.path.join(HERE, "store.json")))
pub = store["person"]["pub"]
cid, eid = "c0ffee00c0ffee00c0ffee00c0ffee00", "e0e0e0e0e0e0e0e0e0e0e0e0e0e0e0e0"
ck = bytes(range(32))
meta = json.dumps({"v": 1, "name": "Familie", "color": -16728876, "family": True})
event = json.dumps({"v": 1, "title": "Zahnarzt üöä", "desc": "", "loc": "Praxis", "allDay": False, "start": 1795000000000,
                    "end": 1795003600000, "tz": "Europe/Berlin", "rrule": "FREQ=WEEKLY;BYDAY=MO,WE;COUNT=4",
                    "reminders": [10], "created": 1, "updated": 2, "future": "kept"}, ensure_ascii=False)
out = {
    "calendar": {"id": cid, "key": E.b64(ck), "wrap": E.ecies_wrap(pub, ck, "bcc-cal-wrap-v1", f"ck:{cid}"),
                 "blob": E.b64(E.seal(ck, meta.encode(), f"cal:{cid}")), "meta_plain": meta},
    "event": {"id": eid, "blob": E.b64(E.seal(ck, event.encode(), f"ev:{cid}:{eid}")), "plain": event},
}
json.dump(out, open(os.path.join(HERE, "calendar.json"), "w", encoding="utf-8"), indent=1, ensure_ascii=False)
print("ok")
