/* Calendar reminders on devices whose calendar is closed (npm test): the shared vectors (the calendar app and the server check the same
   file), the lists for the server, and the worker that shows them. */
// @ts-expect-error -- node types are not installed; the test runs in node
import { readFileSync } from "node:fs";
// @ts-expect-error -- node types are not installed; the test runs in node
import { createContext, runInContext } from "node:vm";
import vec from "../e2e/vectors/push.json";
import store from "../e2e/vectors/store.json";
import * as c from "../e2e/crypto";
import { blankEv } from "./arrange";
import type { Ev } from "./model";
import { due, idKey, openCard, plainOf, ringId, sealCard, sealRing, sendLists } from "./remind";
import { CalStore, INFO_CAL, sealEvent } from "./store";
import { DAY_MS, dayOf, zoned } from "./time";

let failed = 0;
async function t(name: string, fn: () => Promise<void> | void) {
  try { await fn(); console.log("ok  ", name); } catch (e) { failed++; console.log("FAIL", name, e); }
}
function eq(a: unknown, b: unknown, what = "") {
  const sa = JSON.stringify(a), sb = JSON.stringify(b);
  if (sa !== sb) throw new Error(`${what}: ${sa} != ${sb}`);
}
const person = await c.privateFromPkcs8(c.unb64(vec.person.pkcs8)), personPub = c.unb64(vec.person.pub), did = vec.device.id;
type Json = Partial<Ev> & Pick<Ev, "id" | "calendar" | "start" | "end" | "tz">;

// ------------------------------------------------------------ same format, same times
await t("card of a device", async () => {
  const card = await openCard(person, personPub, did, vec.card.sealed);
  eq(card, { pub: vec.device.pub, zone: "Europe/Berlin", hidden: ["cal-arbeit"] });
  eq(await openCard(person, personPub, did, await sealCard(person, personPub, did, card)), card, "own seal");
  let bad = 0;
  await openCard(person, personPub, "other-device", vec.card.sealed).catch(() => bad++);
  const other = await c.newKeyPair();
  await openCard(other.priv, other.pubRaw, did, vec.card.sealed).catch(() => bad++);
  eq(bad, 2, "only for this device and this person");
});
await t("names of reminders", async () => {
  const key = await idKey(c.unb64(vec.calendar_key));
  for (const x of vec.ids) eq(await ringId(key, did, x.event, x.orig, x.minutes, x.at), x.id);
});
for (const l of vec.lists) await t(`what rings when: ${l.name}`, () => {
  const got = due((l.events as Json[]).map(blankEv), l.hidden, l.zone, l.start, l.until);
  const known = new Set(vec.calendars.map((x) => x.id));               // the vectors have an event in a calendar the person cannot see
  eq(got.filter((r) => known.has(r.i.ev.calendar)).map((r) => ({ ev: r.i.ev.id, at: r.at, exp: r.exp, day: r.day, minutes: r.minutes })), l.expect);
});

// ------------------------------------------------------------ the worker
interface Shown { title: string; o: { body: string; tag: string; data: { ev?: string; day?: number }; icon: string; badge: string } }
/** e2e-sw.js with a small store, pages and notifications. */
function worker(kept: Record<string, unknown>, pages: { url: string; focused: boolean }[] = []) {
  const on = new Map<string, ((e: unknown) => void)[]>(), shown: Shown[] = [], told: unknown[] = [], opened: string[] = [], sent: { url: string; body: Record<string, unknown> }[] = [], order: string[] = [];
  const db = { transaction: () => { const tx: Record<string, unknown> = {}; const done = (result: unknown) => { queueMicrotask(() => (tx.oncomplete as () => void)()); return { result }; };
    return Object.assign(tx, { objectStore: () => ({ get: (k: string) => done(kept[k]), put: (v: unknown, k: string) => { kept[k] = v; return done(k); } }) }); }, close() {} };
  const clients = pages.map((p, n) => ({ ...p, postMessage: (m: unknown) => { told.push(m); }, focus: async () => { order.push(`page ${n}`); } }));
  const ctx = createContext({ URL, TextEncoder, TextDecoder, Intl, crypto: globalThis.crypto, atob, encodeURIComponent, setTimeout, clearTimeout, console,
    indexedDB: { open: () => { const r: Record<string, unknown> = { result: db }; queueMicrotask(() => (r.onsuccess as () => void)()); return r; } },
    fetch: async (url: string, o: { body: string }) => { sent.push({ url, body: JSON.parse(o.body) }); return {}; },
    self: { addEventListener: (n: string, f: (e: unknown) => void) => on.set(n, [...(on.get(n) ?? []), f]), location: { origin: "https://nas" },
      registration: { showNotification: async (title: string, o: Shown["o"]) => { shown.push({ title, o: { ...o, data: { ...o.data } } }); }, pushManager: { subscribe: async (o: { applicationServerKey: Uint8Array }) => ({ toJSON: () => ({ endpoint: `new for ${c.b64(new Uint8Array(o.applicationServerKey))}`, keys: { p256dh: "p", auth: "a" } }) }) } },
      clients: { matchAll: async () => [...clients], openWindow: async (u: string) => { opened.push(u); } } } });
  runInContext(readFileSync("apps/nas/public/e2e-sw.js", "utf8"), ctx);
  const fire = async (name: string, e: Record<string, unknown>) => { const all: Promise<unknown>[] = []; for (const f of on.get(name) ?? []) f({ ...e, waitUntil: (p: Promise<unknown>) => all.push(p) }); await Promise.all(all); };
  return { ctx: ctx as { ringText: (r: unknown, now: number, zone?: string) => string; openRing: (own: unknown, id: string, box: string) => Promise<unknown> },
    shown, told, opened, sent, order, kept, fire, push: (m: unknown) => fire("push", { data: m === undefined ? null : { json: () => JSON.parse(typeof m === "string" ? m : JSON.stringify(m)) } }) };
}
const d = c.unb64(vec.device.d), pub = c.unb64(vec.device.pub);
const jwk = { kty: "EC", crv: "P-256", d: vec.device.d, x: c.b64(pub.subarray(1, 33)), y: c.b64(pub.subarray(33)) };
const own = { id: did, name: "iPad", card: vec.card.sealed, server: vec.person.pub };

await t("the worker opens the boxes and says when it is", async () => {
  for (const key of [await c.privateFromScalar(d), jwk]) {
    const w = worker({ push: { ...own, key } });
    for (const b of vec.boxes) {
      const r = await w.ctx.openRing({ ...own, key }, b.id, b.box) as { title: string };
      eq(r, JSON.parse(b.plain));
      eq(w.ctx.ringText(r, b.now, b.zone), b.text);
    }
  }
});
await t("a reminder arrives", async () => {
  const w = worker({ push: { ...own, key: await c.privateFromScalar(d) } }, [{ url: "https://nas/fotos", focused: false }]);
  const [b] = vec.boxes;
  await w.push({ id: b.id, at: b.now, exp: b.now + 1, box: b.box });
  eq(w.shown.map((x) => [x.title, x.o.tag, x.o.data, x.o.icon, x.o.badge]), [[b.title, b.id, { ev: "e1", day: 20815 }, "/app/icon-192.png", "/app/badge-96.png"]]);
  eq(w.shown[0].o.body.includes("14:00 – 15:00 · Praxis") || Intl.DateTimeFormat().resolvedOptions().timeZone !== "Europe/Berlin", true, w.shown[0].o.body);
  eq(w.told, [{ type: "bcc-push-shown", id: b.id }]);
});
await t("it always shows something", async () => {
  const [b, other] = vec.boxes, key = await c.privateFromScalar(d), m = { id: b.id, at: b.now, exp: b.now, box: b.box };
  const hint = ["BCC Kalender", "Erinnerung an einen Termin"];
  const cases: [string, Record<string, unknown>, unknown][] = [["signed out", {}, m], ["other key", { push: { ...own, key: (await c.newKeyPair()).priv } }, m], ["box of another reminder", { push: { ...own, key } }, { ...m, box: other.box }],
    ["for another device", { push: { ...own, id: "x", key } }, m], ["no text", { push: { ...own, key } }, "{"], ["empty", { push: { ...own, key } }, undefined]];
  for (const [name, kept, message] of cases) {
    const w = worker(kept);
    await w.push(message);
    eq(w.shown.map((x) => [x.title, x.o.body]), [hint], name);
  }
  const w = worker({});
  await w.push({ renew: true });
  eq(w.shown[0].o.body, "Öffne den Kalender einmal, damit du weiter an alles erinnert wirst.");
});
await t("a tap brings the site to the front or opens it", async () => {
  const tap = async (pages: { url: string; focused: boolean }[], data: unknown) => { const w = worker({}, pages); let closed = 0; await w.fire("notificationclick", { notification: { data, close: () => { closed++; } } }); eq(closed, 1); return w; };
  let w = await tap([{ url: "https://nas/fotos", focused: false }, { url: "https://nas/kalender?x", focused: false }], { ev: "e1", day: 5 });
  eq([w.order, w.told, w.opened], [["page 1"], [{ type: "bcc-cal-show", ev: "e1", day: 5 }], []], "the calendar is open somewhere");
  w = await tap([{ url: "https://nas/kalender", focused: false }, { url: "https://nas/fotos", focused: true }], { ev: "e1", day: 5 });
  eq(w.order, ["page 1"], "the one in front");
  w = await tap([], { ev: "a b", day: 5 });
  eq([w.opened, (w.kept["push-open"] as { url: string }).url], [["/kalender?termin=a%20b&tag=5"], "/kalender?termin=a%20b&tag=5"], "closed");
  w = await tap([], undefined);
  eq(w.opened, ["/kalender"], "without an event");
});
await t("a new address of the push service goes to our server", async () => {
  let w = worker({ push: { ...own, key: jwk } });
  await w.fire("pushsubscriptionchange", { newSubscription: null });
  eq(w.sent, [{ url: `/api/calendar/push/${did}`, body: { name: "iPad", endpoint: `new for ${vec.person.pub}`, p256dh: "p", auth: "a", card: vec.card.sealed } }]);
  w = worker({});
  await w.fire("pushsubscriptionchange", {});
  eq(w.sent, [], "switched off");
});
await t("the page asks whether the worker can use the key", async () => {
  const box = await sealRing(pub, did, "try", "{}");
  const ask = async (kept: Record<string, unknown>) => { let got: unknown; await worker(kept).fire("message", { data: { type: "bcc-push-try", id: "try", box }, ports: [{ postMessage: (m: unknown) => { got = m; } }] }); return got; };
  eq([await ask({ push: { ...own, key: jwk } }), await ask({ push: { ...own, key: null } }), await ask({})], [true, false, false]);
});

// ------------------------------------------------------------ the calendars and their lists
const Z = "Europe/Berlin", at = (y: number, m: number, day: number, h = 0) => zoned(dayOf(y, m, day), h * 3600, Z);
const me = await c.privateFromPkcs8(c.unb64(store.person.pkcs8)), mePub = c.unb64(store.person.pub), calKey = c.unb64(vec.calendar_key);
const cal = { id: "cal-familie", owner: "anna", role: "owner", name: "Familie", color: 0, family: false, members: [], key: calKey };
const calOut = { id: cal.id, owner: "anna", role: "owner", seq: 1, members: [], key: await c.eciesWrap(mePub, calKey, INFO_CAL, `ck:${cal.id}`), blob: await c.seal(calKey, c.utf8('{"name":"Familie"}'), `cal:${cal.id}`) };
const out = async (e: Ev, seq: number, more = {}) => ({ id: e.id, calendar: cal.id, seq, by: "anna", deleted: false, blob: await sealEvent(cal, e), ...more });
const event = (id: string, p: Partial<Ev> = {}) => blankEv({ id, calendar: cal.id, title: id, start: at(2027, 1, 10, 10), end: at(2027, 1, 10, 11), tz: Z, reminders: [30], ...p });
interface Call { method: string; url: string; body: Record<string, unknown> | null }
/** The server: `answer` says what comes back (a status or an object), at once or later. */
function server(answer: (r: Call) => unknown) {
  const calls: Call[] = [];
  globalThis.fetch = (async (url: string, o: { method: string; body?: string }) => {
    const r = { method: o.method, url, body: o.body ? JSON.parse(o.body) : null };
    calls.push(r);
    const a = url === "/api/calendar/me" ? { user: "anna" } : await answer(r);
    return typeof a === "number" ? { ok: false, status: a, text: async () => "{}" } : { ok: true, status: 200, text: async () => JSON.stringify(a) };
  }) as unknown as typeof fetch;
  return calls;
}
const answerOf = (cursor: number, events: unknown[], more = {}) => ({ reset: false, cursor, calendars: [calOut], events, ...more });

await t("syncs one after the other, an older answer never wins", async () => {
  const free: (() => void)[] = [], first = await out(event("a", { title: "alt" }), 5), second = await out(event("a", { title: "neu" }), 9);
  let n = 0;
  const calls = server(async (r) => { if (r.method === "PUT") return { seq: 7 }; const mine = ++n; await new Promise<void>((ok) => free.push(ok)); return mine === 1 ? answerOf(5, [first]) : answerOf(9, [second]); });
  const s = new CalStore(me, mePub), wait = () => new Promise((ok) => setTimeout(ok, 5));
  s.me = "anna"; s.cals.set(cal.id, cal);
  const a = s.sync();
  await wait();
  await s.apply([{ put: event("a", { title: "hier geändert" }) }]);                  // while the first answer is on its way
  const b = s.sync(), b2 = s.sync();
  await wait();
  eq(calls.filter((x) => x.method === "GET").length, 1, "the second one waits");
  free.shift()!(); await a;
  eq(s.events.get("a")?.title, "hier geändert");
  await wait(); free.shift()!(); await Promise.all([b, b2]);
  eq([s.events.get("a")?.title, s.state, calls.filter((x) => x.method === "GET").map((x) => x.url)], ["neu", 9, ["/api/calendar/sync?since=0", "/api/calendar/sync?since=5"]]);
});
await t("an event that moved out of sight is gone", async () => {
  const answers = [answerOf(3, [await out(event("a"), 2), await out(event("b"), 3)]), answerOf(4, [await out(event("a"), 4, { deleted: true, moved: true })])];
  server(() => answers.shift());
  const s = new CalStore(me, mePub);
  await s.sync(); eq(s.list().map((e) => e.id), ["a", "b"]);
  await s.sync(); eq(s.list().map((e) => e.id), ["b"]);
});

const dev = await c.newKeyPair(), now = at(2027, 1, 1, 12);
const wantedFor = async (id: string, hidden: string[] = [], who = { priv: me, pub: mePub }) =>
  ({ id, rev: 3, start: now - 60_000, card: await sealCard(who.priv, who.pub, id, { pub: c.b64(dev.pubRaw), zone: Z, hidden }) });
interface Item { id: string; at: number; exp: number; box: string }
const openItem = async (id: string, i: Item) => JSON.parse(c.fromUtf8(await c.eciesUnwrap(dev.priv, i.box, "bcc-cal-push-v1", `push:${id}:${i.id}`)));

await t("lists for the devices that need one", async () => {
  const stranger = await c.newKeyPair();
  const events = [await out(event("a", { title: "Zahnarzt", loc: "Praxis" }), 2), await out(event("b", { reminders: [] }), 3), await out(event("c", { reminders: [10, 10, 60] }), 4)];
  const devices = [await wantedFor("device-of-a-stranger", [], { priv: stranger.priv, pub: stranger.pubRaw }), await wantedFor("ipad-1"), await wantedFor("ipad-2", [cal.id])];
  const calls = server((r) => (r.method === "PUT" ? { waiting: 1 } : answerOf(4, events, { push: { now, devices } })));
  const s = new CalStore(me, mePub);
  await s.sync(); await sendLists(s);
  const puts = calls.filter((x) => x.method === "PUT");
  eq(puts.map((x) => [x.url, x.body!.seq, x.body!.rev, x.body!.start, x.body!.until, (x.body!.items as Item[]).length]),
    [["/api/calendar/push/ipad-1/list", 4, 3, now - 60_000, now + 60 * DAY_MS, 3], ["/api/calendar/push/ipad-2/list", 4, 3, now - 60_000, now + 60 * DAY_MS, 0]]);
  const items = puts[0].body!.items as Item[], start = at(2027, 1, 10, 10);
  eq(items.map((i) => i.at), [start - 3600_000, start - 1800_000, start - 600_000]);
  eq(await openItem("ipad-1", items[1]), { v: 1, title: "Zahnarzt", start, end: start + 3600_000, allDay: false, loc: "Praxis", cal: "Familie", ev: "a", day: dayOf(2027, 1, 10) });
  eq([...new Set(items.map((i) => c.unb64(i.box).length))], [65 + 12 + 256 + 16], "the size tells nothing");
  eq(s.wanted, null);
  await sendLists(s);
  eq(calls.filter((x) => x.method === "PUT").length, 2, "nothing twice");
});
await t("too many reminders: whole moments, the rest later", async () => {
  // seven at the same moment, hour after hour: number 300 is in the middle of such a moment
  const many = await Promise.all(Array.from({ length: 310 }, (_, n) => out(event(`e${n}`, { start: now + (1 + Math.floor(n / 7)) * 3600_000, end: now + (2 + Math.floor(n / 7)) * 3600_000, reminders: [0] }), n + 1)));
  const devices = [await wantedFor("ipad-1")];
  const calls = server((r) => (r.method === "PUT" ? {} : answerOf(310, many, { push: { now, devices } })));
  const s = new CalStore(me, mePub);
  await s.sync(); await sendLists(s);
  let { items, until } = calls[calls.length - 1].body as { items: Item[]; until: number };
  eq([items.length, items[293].at, until], [294, now + 42 * 3600_000, now + 43 * 3600_000 - 1]);
  const same = await Promise.all(Array.from({ length: 310 }, (_, n) => out(event(`e${n}`), 400 + n)));
  server((r) => { if (r.method !== "PUT") return answerOf(800, same, { push: { now, devices } }); calls.push(r); return {}; });
  await s.sync(); await sendLists(s);
  ({ items, until } = calls[calls.length - 1].body as { items: Item[]; until: number });
  eq([items.length, until], [300, at(2027, 1, 10, 10) - 1800_000], "all at the same moment");
});
await t("what fails is left to the next sync", async () => {
  const devices = [await wantedFor("ipad-1"), await wantedFor("ipad-2")], events = [await out(event("a"), 2)];
  let status = 409;
  const calls = server((r) => (r.method === "PUT" ? status : answerOf(2, events, { push: { now, devices } })));
  const s = new CalStore(me, mePub), puts = () => calls.filter((x) => x.method === "PUT").length;
  await s.sync(); await sendLists(s);
  eq(puts(), 2, "another device was quicker: go on with the others");
  status = 401;
  await s.sync(); await sendLists(s);
  eq(puts(), 3, "signed out: stop");
});
await t("what a box says", () => {
  const whole = event("w", { title: "🦷".repeat(300), loc: "x".repeat(500), allDay: true, start: 100, end: 103 });
  const r = JSON.parse(plainOf({ i: { ev: whole, start: 1, end: 2, orig: 100 }, minutes: 420, at: 0, exp: 0, day: 107 }, "K".repeat(90)));
  eq([[...r.title].length, r.loc.length, r.cal.length, r.start, r.end, r.day], [200, 120, 60, 107, 110, 107]);
});

if (failed) { console.log(`${failed} failed`); throw new Error("tests failed"); }
console.log("all ok");
