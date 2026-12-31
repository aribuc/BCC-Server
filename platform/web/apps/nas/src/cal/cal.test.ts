/* Calendar logic, same cases as the calendar app's LogicTest/SeriesTest (npm test, Node 22). */
import store from "../e2e/vectors/store.json";
import vec from "../e2e/vectors/calendar.json";
import * as c from "../e2e/crypto";
import type { Ev, Inst } from "./model";
import { evFromJson, evToJson } from "./model";
import { countBefore, describe, instances } from "./recurrence";
import { draftOf, remove, save, type Change } from "./series";
import { easter, holidays } from "./holidays";
import { openCalendar, openEvent, sealEvent } from "./store";
import { DAY_MS, dayOf, isoDay, local, midnight, zoned } from "./time";
import { beside, blankEv, blocks, drawn, duration, fit, holidayEvents, lanes, monthWeeks, onDay, place, rangeOf, reminderText, search, stepOf, titleOf, visible,
  weekNumber, when, type Item } from "./arrange";
import { PALETTE, cssColor } from "./model";
import { contrast, tint } from "./tints";

let failed = 0;
async function t(name: string, fn: () => Promise<void> | void) {
  try { await fn(); console.log("ok  ", name); } catch (e) { failed++; console.log("FAIL", name, e); }
}
function eq(a: unknown, b: unknown, what = "") {
  const sa = JSON.stringify(a), sb = JSON.stringify(b);
  if (sa !== sb) throw new Error(`${what}: ${sa} != ${sb}`);
}

const Z = "Europe/Berlin";
const ms = (y: number, m: number, d: number, h = 0, min = 0) => zoned(dayOf(y, m, d), h * 3600 + min * 60, Z);
const ev = (p: Partial<Ev>): Ev => ({ id: "a", calendar: "c", title: "T", desc: "", loc: "", allDay: false, start: 0, end: 0, tz: Z, rrule: null,
  exdates: [], parent: null, orig: null, color: null, reminders: [], created: 0, updated: 0, seq: 0, by: "", deleted: false, extra: {}, ...p });
const days = (l: Inst[]) => l.map((i) => isoDay(local(i.start, Z).day));
const hour = (msv: number) => Math.floor(local(msv, Z).sec / 3600);

await t("vectors: calendar key, meta, event (the app's format)", async () => {
  const priv = await c.privateFromPkcs8(c.unb64(store.person.pkcs8));
  const cal = await openCalendar(priv, { id: vec.calendar.id, owner: "anna", blob: vec.calendar.blob, seq: 1, role: "owner", key: vec.calendar.wrap, members: [] });
  eq(c.b64(cal.key), vec.calendar.key, "key");
  const meta = JSON.parse(vec.calendar.meta_plain);
  eq(cal.name, meta.name); eq(cal.color, meta.color); eq(cal.family, meta.family === true);
  const e = await openEvent(cal, { id: vec.event.id, calendar: vec.calendar.id, blob: vec.event.blob, seq: 3, by: "anna", deleted: false });
  const plain = JSON.parse(vec.event.plain);
  eq(e.title, plain.title); eq(e.rrule, plain.rrule); eq(e.start, plain.start);
  eq(e.extra, { future: "kept" }, "unknown field kept");
  const back = JSON.parse(c.fromUtf8(await c.open(cal.key, await sealEvent(cal, e), `ev:${cal.id}:${e.id}`)));
  eq(back, JSON.parse(evToJson(evFromJson(e.id, cal.id, vec.event.plain))));
  eq(back.future, "kept");
});

await t("weekly BYDAY with COUNT, counted from the start", () => {
  const e = ev({ start: ms(2026, 11, 2, 17), end: ms(2026, 11, 2, 18), rrule: "FREQ=WEEKLY;BYDAY=MO,WE;COUNT=5" });
  eq(days(instances([e], ms(2026, 11, 1), ms(2027, 1, 1), Z)), ["2026-11-02", "2026-11-04", "2026-11-09", "2026-11-11", "2026-11-16"]);
  eq(days(instances([e], ms(2026, 11, 10), ms(2027, 1, 1), Z)), ["2026-11-11", "2026-11-16"]);
});
await t("keeps wall clock over DST", () => {
  const e = ev({ start: ms(2026, 10, 20, 9), end: ms(2026, 10, 20, 10), rrule: "FREQ=DAILY" });
  eq(instances([e], ms(2026, 10, 24), ms(2026, 10, 27), Z).map((i) => hour(i.start)), [9, 9, 9]);
});
await t("monthly nth weekday, last day, skips the 31st", () => {
  const w = (s: number, r: string) => days(instances([ev({ start: s, end: s + 3600_000, rrule: r })], ms(2026, 1, 1), ms(2026, 4, 1), Z));
  eq(w(ms(2026, 1, 13, 19), "FREQ=MONTHLY;BYDAY=2TU"), ["2026-01-13", "2026-02-10", "2026-03-10"]);
  eq(w(ms(2026, 1, 31, 8), "FREQ=MONTHLY;BYMONTHDAY=-1"), ["2026-01-31", "2026-02-28", "2026-03-31"]);
  eq(w(ms(2026, 1, 31, 8), "FREQ=MONTHLY"), ["2026-01-31", "2026-03-31"]);
});
await t("yearly all-day 29 Feb, exdate, override, orphan", () => {
  const b = ev({ allDay: true, start: dayOf(2020, 2, 29), end: dayOf(2020, 3, 1), rrule: "FREQ=YEARLY" });
  eq(days(instances([b], ms(2021, 1, 1), ms(2029, 1, 1), Z)), ["2024-02-29", "2028-02-29"]);
  const s = ev({ start: ms(2026, 11, 2, 17), end: ms(2026, 11, 2, 18), rrule: "FREQ=DAILY;COUNT=4", exdates: [ms(2026, 11, 3, 17)] });
  const o = ev({ id: "o", title: "verschoben", start: ms(2026, 11, 4, 20), end: ms(2026, 11, 4, 21), parent: "a", orig: ms(2026, 11, 4, 17) });
  const r = instances([s, o], ms(2026, 11, 1), ms(2026, 12, 1), Z);
  eq(r.map((i) => i.ev.title), ["T", "verschoben", "T"]);
  eq(hour(r[1].start), 20);
  eq(instances([o], ms(2026, 11, 1), ms(2026, 12, 1), Z).length, 0);
});
await t("UNTIL in UTC is a local day", () => {
  const e = ev({ start: ms(2026, 12, 30, 0, 30), end: ms(2026, 12, 30, 1, 30), rrule: "FREQ=DAILY;UNTIL=20261231T233000Z" });
  eq(days(instances([e], ms(2026, 12, 1), ms(2027, 2, 1), Z)), ["2026-12-30", "2026-12-31", "2027-01-01"]);
  eq(countBefore(e, ms(2027, 1, 1, 0, 30)), 2);
});
await t("describes in German", () => {
  eq(describe("FREQ=WEEKLY;BYDAY=MO,WE;COUNT=5", dayOf(2026, 11, 2)), "Wöchentlich am Montag und Mittwoch, 5 Mal");
  eq(describe("FREQ=MONTHLY;BYDAY=2TU", dayOf(2026, 1, 13)), "Monatlich am zweiten Dienstag");
  eq(describe("FREQ=WEEKLY;BYDAY=MO,TU,WE,TH,FR", dayOf(2026, 1, 13)), "Wöchentlich am Montag bis Freitag");
});
await t("holidays", () => {
  eq(isoDay(easter(2026)), "2026-04-05"); eq(isoDay(easter(2027)), "2027-03-28");
  const nw = holidays(2026, "NW").map((x) => x[1]);
  if (!nw.includes("Fronleichnam") || !nw.includes("Allerheiligen") || nw.includes("Reformationstag")) throw new Error(String(nw));
  if (!holidays(2026, "SN").some(([d, n]) => n === "Buß- und Bettag" && isoDay(d) === "2026-11-18")) throw new Error("Buß- und Bettag");
  eq(holidays(2026, "off").length, 0);
});

// ---- series (weekly on Monday, 10 times, 9-10)
const d0 = dayOf(2026, 1, 5);
const series = ev({ id: "s", title: "Turnen", start: zoned(d0, 9 * 3600, Z), end: zoned(d0, 10 * 3600, Z), rrule: "FREQ=WEEKLY;COUNT=10" });
const inst = (l: Ev[]) => instances(l, zoned(d0, 0, Z), zoned(dayOf(2027, 1, 5), 0, Z), Z);
const puts = (ch: Change[]) => ch.filter((x): x is { put: Ev } => "put" in x).map((x) => x.put);

await t("series: only this = override", () => {
  const i = inst([series])[3];
  const ch = save(i, { ...draftOf(i, [series]), title: "Ausfall" }, "this", [series]);
  eq(ch.length, 1);
  const o = puts(ch)[0];
  eq([o.parent, o.orig, o.rrule], ["s", i.orig, null]);
  const all = inst([series, o]);
  eq(all.length, 10); eq(all[3].ev.title, "Ausfall");
});
await t("series: this and following splits", () => {
  const i = inst([series])[4];
  const all = inst(puts(save(i, { ...draftOf(i, [series]), title: "Neu" }, "following", [series])));
  eq(all.length, 10);
  eq(all.filter((x) => x.ev.title === "Turnen").length, 4);
  eq(all.filter((x) => x.ev.title === "Neu").length, 6);
});
await t("series: delete this adds exdate", () => {
  const i = inst([series])[2];
  const ch = remove(i, "this", [series]);
  eq(ch.length, 1);
  const s2 = puts(ch)[0];
  if (!s2.exdates.includes(i.orig)) throw new Error("no exdate");
  eq(inst([s2]).length, 9);
});
await t("series: delete following ends the series", () => {
  const i = inst([series])[6];
  eq(inst([puts(remove(i, "following", [series]))[0]]).length, 6);
});
await t("series: all moves the time", () => {
  const i = inst([series])[5];
  const d = draftOf(i, [series]);
  const s2 = puts(save(i, { ...d, start: d.start + 3600_000, end: d.end + 3600_000 }, "all", [series]))[0];
  eq(s2.id, "s");
  const l = inst([s2]);
  eq(l[0].start, zoned(d0, 10 * 3600, Z)); eq(l.length, 10);
});

// ------------------------------------------------------------ arrange.ts: what goes where on the page
const D = (y: number, m: number, d: number) => dayOf(y, m, d);
const item = (p: Partial<Ev>): Item => { const e = ev(p); return place({ ev: e, start: e.allDay ? midnight(e.start, Z) : e.start, end: e.allDay ? midnight(e.end, Z) : e.end, orig: e.start }, Z); };
const timed = (id: string, a: number, b: number) => item({ id, title: id, start: a, end: b });
const whole = (id: string, a: number, last = a) => item({ id, title: id, allDay: true, start: a, end: last + 1 });
const seg = (l: ReturnType<typeof lanes>) => l.map((s) => `${s.item.i.ev.id}:${s.left ? "<" : ""}${s.from}-${s.to}${s.right ? ">" : ""}/${s.lane}`);

await t("page: week numbers at the turn of the year", () => {
  eq([D(2026, 12, 22), D(2026, 12, 31), D(2027, 1, 3), D(2027, 1, 4), D(2025, 12, 29), D(2024, 12, 30), D(2021, 1, 1), D(2020, 12, 31)].map(weekNumber), [52, 53, 53, 1, 1, 1, 53, 53]);
});
await t("page: weeks of a month", () => {
  eq(monthWeeks(D(2026, 12, 22)).map(isoDay), ["2026-11-30", "2026-12-07", "2026-12-14", "2026-12-21", "2026-12-28"]);
  eq(monthWeeks(D(2027, 2, 10)).map(isoDay), ["2027-02-01", "2027-02-08", "2027-02-15", "2027-02-22"]);      // exactly four
  eq(monthWeeks(D(2027, 2, 10), true).length, 6);
  eq(monthWeeks(D(2026, 8, 1)).length, 6);
});
await t("page: ranges, steps, titles", () => {
  eq(rangeOf("week", D(2026, 12, 31)), { first: D(2026, 12, 28), days: 7 });
  eq(rangeOf("month", D(2026, 12, 31)), { first: D(2026, 11, 30), days: 35 });
  eq(isoDay(stepOf("month", D(2026, 1, 31), 1)), "2026-02-28");
  eq(isoDay(stepOf("week", D(2026, 12, 31), 1)), "2027-01-07");
  eq(titleOf("month", D(2026, 12, 22)), "Dezember 2026");
  eq(titleOf("week", D(2026, 12, 22)), "Dezember 2026");
  eq(titleOf("week", D(2026, 12, 1)), "Nov. – Dez. 2026");
  eq(titleOf("week", D(2026, 12, 31)), "Dez. 2026 – Jan. 2027");
  eq(titleOf("week", D(2026, 6, 30)), "Juni – Juli 2026");
  eq(titleOf("day", D(2026, 12, 22)), "22. Dezember 2026");
  // on a phone, in 2026
  eq([titleOf("month", D(2026, 12, 22), 2026), titleOf("month", D(2027, 9, 1), 2026), titleOf("day", D(2026, 12, 22), 2026), titleOf("day", D(2027, 1, 3), 2026)],
    ["Dezember", "Sep. 2027", "22. Dezember", "3. Jan. 2027"]);
  eq([titleOf("week", D(2026, 12, 1), 2026), titleOf("week", D(2026, 12, 31), 2026), titleOf("week", D(2026, 12, 31), 2027)], ["Nov. – Dez.", "Dez. – Jan. 2027", "Dez. – Jan."]);
});
await t("page: placing events on days", () => {
  const p = (x: Item) => [isoDay(x.first), isoDay(x.last), x.from / 60, x.to / 60, x.bar];
  eq(p(timed("a", ms(2026, 12, 22, 14), ms(2026, 12, 22, 15, 30))), ["2026-12-22", "2026-12-22", 840, 930, false]);
  eq(p(timed("a", ms(2026, 12, 22, 22), ms(2026, 12, 23))), ["2026-12-22", "2026-12-22", 1320, 1440, false]);       // until midnight
  eq(p(timed("a", ms(2026, 12, 31, 20), ms(2027, 1, 1, 2))), ["2026-12-31", "2027-01-01", 1200, 120, false]);
  eq(p(timed("a", ms(2026, 12, 18, 16), ms(2026, 12, 20, 12))), ["2026-12-18", "2026-12-20", 960, 720, true]);       // longer than a day = bar
  eq(p(whole("a", D(2026, 12, 24), D(2026, 12, 26))), ["2026-12-24", "2026-12-26", 0, 1440, true]);
  eq(p(whole("a", D(2026, 3, 29))), ["2026-03-29", "2026-03-29", 0, 1440, true]);                                     // 23 hours long
  eq(p(whole("a", D(2026, 10, 25))), ["2026-10-25", "2026-10-25", 0, 1440, true]);                                    // 25 hours long
  eq(p(timed("a", ms(2026, 3, 29, 1), ms(2026, 3, 29, 4))), ["2026-03-29", "2026-03-29", 60, 240, false]);           // wall clock, not elapsed time
  const night = timed("a", ms(2026, 12, 31, 20), ms(2027, 1, 1, 2));
  eq([onDay([night], D(2026, 12, 31)).length, onDay([night], D(2027, 1, 1)).length], [1, 0]);                         // lists: on the day it starts
});
await t("page: bars over several days", () => {
  const mon = D(2026, 12, 21);
  eq(seg(lanes([whole("a", mon + 1), whole("trip", mon + 1, mon + 4)], mon, 7)), ["trip:1-4/0", "a:1-1/1"]);
  eq(seg(lanes([whole("x", mon - 2, mon + 1), whole("y", mon + 5, mon + 9)], mon, 7)), ["x:<0-1/0", "y:5-6>/0"]);
  // timed ones after whole days, by time; free lanes are used again
  eq(seg(lanes([timed("c", ms(2026, 12, 21, 18), ms(2026, 12, 21, 19)), timed("b", ms(2026, 12, 21, 8), ms(2026, 12, 21, 9)), whole("a", mon), whole("t", mon + 1, mon + 2)], mon, 7)),
    ["t:1-2/0", "a:0-0/0", "b:0-0/1", "c:0-0/2"]);
  const many = lanes([1, 2, 3, 4, 5].map((n) => whole(`e${n}`, mon)).concat(whole("z", mon + 1)), mon, 7);
  const f = fit(many, 7, 3);
  eq([f.shown.map((s) => s.item.i.ev.id), f.hidden], [["e1", "e2", "z"], [3, 0, 0, 0, 0, 0, 0]]);
  const three = lanes([1, 2, 3].map((n) => whole(`e${n}`, mon)), mon, 7);
  eq([fit(three, 7, 3).shown.length, fit(three, 7, 3).hidden[0], fit(three, 7, 0).shown.length, fit(three, 7, 0).hidden[0]], [3, 0, 0, 3]);
});
await t("page: a bar in the last lane makes room for 'more'", () => {
  const mon = D(2026, 12, 21);
  const l = lanes([whole("long", mon, mon + 1), whole("a", mon), whole("b", mon), whole("c", mon)], mon, 7);
  const f = fit(l, 7, 3);
  eq([f.shown.map((s) => s.item.i.ev.id), f.hidden.slice(0, 3)], [["long", "a"], [2, 0, 0]]);
  // every event is either drawn or counted
  for (const room of [0, 1, 2, 3, 4, 5]) {
    const r = fit(l, 7, room);
    for (let k = 0; k < 7; k++) eq(r.shown.filter((s) => s.from <= k && s.to >= k).length + r.hidden[k], l.filter((s) => s.from <= k && s.to >= k).length, `room ${room} day ${k}`);
  }
});
await t("page: overlapping events side by side", () => {
  const d = D(2026, 12, 22), at = (h: number, m = 0) => ms(2026, 12, 22, h, m);
  const b = (l: Item[]) => blocks(l, d).map((x) => `${x.item.i.ev.id}:${x.col}+${x.span}/${x.cols}`);
  eq(b([timed("a", at(9), at(10)), timed("b", at(10), at(11))]), ["a:0+1/1", "b:0+1/1"]);                               // one after the other
  eq(b([timed("a", at(9), at(11)), timed("b", at(10), at(12)), timed("c", at(11), at(13))]), ["a:0+1/2", "b:1+1/2", "c:0+1/2"]);
  eq(b([timed("a", at(9), at(12)), timed("b", at(9), at(10)), timed("c", at(9), at(10)), timed("d", at(10, 30), at(11))]), ["a:0+1/3", "b:1+1/3", "c:2+1/3", "d:1+2/3"]);
  eq(b([timed("a", at(9), at(9, 10)), timed("b", at(9, 15), at(10))]), ["a:0+1/2", "b:1+1/2"]);                          // short ones need room for their title
  const all = blocks([timed("p", at(8), at(12)), timed("q", at(8, 30), at(9)), timed("r", at(8, 45), at(10)), timed("s", at(9, 30), at(11)), timed("u", at(11, 30), at(13))], d);
  for (const x of all) for (const y of all) if (x !== y && x.from < y.to && y.from < x.to) eq(x.col + x.span <= y.col || y.col + y.span <= x.col, true, "blocks overlap");
});
await t("page: an event over midnight is cut at the day", () => {
  const x = timed("a", ms(2026, 12, 31, 22), ms(2027, 1, 1, 2));
  const [a] = blocks([x], D(2026, 12, 31)), [b] = blocks([x], D(2027, 1, 1));
  eq([a.from / 3600, a.to / 3600, a.cutTop, a.cutEnd, b.from / 3600, b.to / 3600, b.cutTop, b.cutEnd], [22, 24, false, true, 0, 2, true, false]);
  const [late] = blocks([timed("b", ms(2026, 12, 31, 23, 55), ms(2027, 1, 1))], D(2026, 12, 31));
  eq([late.from >= 0, late.to], [true, 86_400]);
});
await t("page: drawing a new event with the mouse", () => {
  eq(drawn(9 * 3600 + 100, 10 * 3600 + 1000), { from: 9 * 3600, to: 10 * 3600 + 1800 });
  eq(drawn(10 * 3600 + 1000, 9 * 3600 + 100), { from: 9 * 3600, to: 10 * 3600 + 1800 });
  eq(drawn(86_300, 90_000), { from: 85_500, to: 86_400 });
  eq(drawn(-50, 10), { from: 0, to: 900 });
});
await t("page: long series are found faster, but the same dates", () => {
  const list = [
    ev({ id: "w", start: ms(2021, 1, 4, 8), end: ms(2021, 1, 4, 9), rrule: "FREQ=WEEKLY;BYDAY=MO,TH", exdates: [ms(2026, 12, 24, 8)] }),
    ev({ id: "w2", start: ms(2021, 1, 6, 8), end: ms(2021, 1, 6, 9), rrule: "FREQ=WEEKLY;INTERVAL=2" }),
    ev({ id: "w3", start: ms(2021, 1, 5, 22), end: ms(2021, 1, 6, 3), rrule: "FREQ=WEEKLY;INTERVAL=3;UNTIL=20261230T230000Z" }),
    ev({ id: "d", allDay: true, start: D(2022, 3, 1), end: D(2022, 3, 3), rrule: "FREQ=DAILY;INTERVAL=5" }),
    ev({ id: "n", start: ms(2020, 5, 1, 7), end: ms(2020, 5, 1, 8), rrule: "FREQ=DAILY;COUNT=2500" }),
    ev({ id: "m", start: ms(2019, 1, 31, 7), end: ms(2019, 1, 31, 8), rrule: "FREQ=MONTHLY" }),
    ev({ id: "y", allDay: true, start: D(1980, 12, 23), end: D(1980, 12, 24), rrule: "FREQ=YEARLY" }),
    ev({ id: "y29", allDay: true, start: D(1996, 2, 29), end: D(1996, 3, 1), rrule: "FREQ=YEARLY" }),
    ev({ id: "y3", start: ms(2001, 3, 28, 2), end: ms(2001, 3, 29, 1), rrule: "FREQ=YEARLY;INTERVAL=3" }),
    ev({ id: "m2", start: ms(2019, 10, 25, 2), end: ms(2019, 10, 25, 4), rrule: "FREQ=MONTHLY;INTERVAL=5", exdates: [ms(2026, 12, 25, 2)] }),
    ev({ id: "m1", allDay: true, start: D(2015, 1, 28), end: D(2015, 2, 4), rrule: "FREQ=MONTHLY;UNTIL=20261231" }),
    ev({ id: "mo", start: ms(2018, 1, 9, 7), end: ms(2018, 1, 9, 8), rrule: "FREQ=MONTHLY;BYDAY=2TU" }),
    ev({ id: "a1", allDay: true, start: D(2026, 12, 20), end: D(2026, 12, 21) }), ev({ id: "a2", allDay: true, start: D(2026, 12, 28), end: D(2026, 12, 30) }),
    ev({ id: "a3", allDay: true, start: D(2025, 7, 1), end: D(2027, 7, 1) }), ev({ id: "a4", allDay: true, start: D(2021, 1, 1), end: D(2021, 1, 2) }),
    ev({ id: "o", parent: "w", orig: ms(2026, 12, 21, 8), start: ms(2026, 12, 22, 10), end: ms(2026, 12, 22, 11) }),
    ev({ id: "x", start: ms(2026, 12, 24, 18), end: ms(2026, 12, 24, 23) }),
  ];
  const show = (l: Inst[]) => l.map((i) => `${i.ev.id}@${i.start}-${i.end}/${i.orig}`);
  for (const [a, n] of [[D(2026, 12, 21), 7], [D(2026, 3, 23), 14], [D(2026, 10, 19), 14], [D(2021, 1, 1), 40], [D(2020, 12, 1), 20], [D(2027, 5, 3), 35], [D(2028, 2, 21), 14], [D(2027, 3, 22), 14], [D(2026, 1, 1), 365]] as const) {
    const x = instances(list, midnight(a, Z), midnight(a + n, Z), Z), y = visible(list, midnight(a, Z), midnight(a + n, Z), Z);
    eq(show(y), show(x), isoDay(a));
    eq(y.every((i) => list.includes(i.ev)), true, "the events themselves");
  }
});
await t("page: holidays as events", () => {
  const l = holidayEvents(D(2026, 12, 24), D(2027, 1, 6), "BY", Z);
  eq(l.map((e) => `${isoDay(e.start)} ${e.title}`), ["2026-12-25 1. Weihnachtstag", "2026-12-26 2. Weihnachtstag", "2027-01-01 Neujahr", "2027-01-06 Heilige Drei Könige"]);
  eq(new Set(l.map((e) => e.id)).size, 4);
  eq(holidayEvents(D(2026, 1, 1), D(2026, 12, 31), "off", Z), []);
});
await t("page: dates in words", () => {
  eq(when(timed("a", ms(2026, 12, 22, 14), ms(2026, 12, 22, 15)), 2026), ["Dienstag, 22. Dezember", "14:00 – 15:00"]);
  eq(when(timed("a", ms(2026, 12, 31, 20), ms(2027, 1, 1, 2)), 2026), ["Donnerstag, 31. Dezember, 20:00 –", "Freitag, 1. Januar 2027, 02:00"]);
  eq(when(whole("a", D(2026, 12, 22)), 2027), ["Dienstag, 22. Dezember 2026", "Ganztägig"]);
  eq(when(whole("a", D(2026, 12, 22), D(2026, 12, 24)), 2026), ["22. – 24. Dezember", "Ganztägig, 3 Tage"]);
  eq(when(whole("a", D(2026, 12, 28), D(2027, 1, 3)), 2026), ["28. Dezember 2026 – 3. Januar 2027", "Ganztägig, 7 Tage"]);
  eq(when(whole("a", D(2026, 7, 30), D(2026, 8, 2)), 2026)[0], "30. Juli – 2. August");
  eq([duration(45 * 60_000), duration(90 * 60_000), duration(DAY_MS * 2 + 3600_000)], ["45 Min.", "1 Std. 30 Min.", "2 Tage 1 Std."]);
  eq([0, 10, 60, 120, 1440, 10_080].map((m) => reminderText(m, false)), ["Zum Terminbeginn", "10 Minuten vorher", "1 Stunde vorher", "2 Stunden vorher", "1 Tag vorher", "1 Woche vorher"]);
  eq([-540, 420, 900, 2340, 9540].map((m) => reminderText(m, true)), ["Am Tag um 09:00", "Am Vortag um 17:00", "Am Vortag um 09:00", "2 Tage vorher um 09:00", "1 Woche vorher um 09:00"]);
});
await t("page: cards stay inside the window", () => {
  const box = (l: number, t2: number, w: number, h: number) => ({ left: l, top: t2, right: l + w, bottom: t2 + h });
  eq(beside(box(300, 200, 100, 40), 400, 300, 1360, 860).left, 408);                    // right of it
  eq(beside(box(1200, 200, 100, 40), 400, 300, 1360, 860).left, 792);                   // left of it
  const below = beside(box(100, 200, 1100, 24), 400, 300, 1360, 860); eq([below.left, below.top], [450, 232]);
  for (const b of [box(300, 840, 100, 40), box(-50, -80, 100, 40), box(0, 0, 1360, 860), null]) {
    const p = beside(b, 400, 300, 1360, 860);
    eq(p.left >= 12 && p.top >= 12 && p.left + 400 <= 1348 && p.top + 300 <= 848, true, JSON.stringify(p));
  }
});
await t("page: search", () => {
  const now = ms(2026, 12, 22, 12), names: Record<string, string> = { c: "Anna", f: "Familie" };
  const list = [
    ev({ id: "old", title: "Zahnarzt", loc: "Praxis Weiß", start: ms(2026, 3, 2, 9), end: ms(2026, 3, 2, 10) }),
    ev({ id: "new", title: "Zahnarzt Kontrolle", start: ms(2027, 2, 2, 9), end: ms(2027, 2, 2, 10) }),
    ev({ id: "today", title: "zahnärztin anrufen", start: ms(2026, 12, 22, 8), end: ms(2026, 12, 22, 9) }),
    ev({ id: "s", title: "Fußball", calendar: "f", start: ms(2025, 1, 7, 17), end: ms(2025, 1, 7, 18), rrule: "FREQ=WEEKLY" }),
    ev({ id: "s2", title: "Fußball Turnier", calendar: "f", parent: "s", orig: ms(2026, 12, 29, 17), start: ms(2026, 12, 30, 10), end: ms(2026, 12, 30, 15) }),
    ev({ id: "end", title: "Schwimmkurs", start: ms(2025, 1, 7, 17), end: ms(2025, 1, 7, 18), rrule: "FREQ=WEEKLY;COUNT=3" }),
    ev({ id: "bd", title: "Geburtstag Oma", allDay: true, start: D(1950, 12, 22), end: D(1950, 12, 23), rrule: "FREQ=YEARLY" }),
    ev({ id: "gone", title: "Zahnarzt", start: now, end: now + 1, deleted: true }),
  ];
  const f = (q: string) => { const r = search(list, q, (id) => names[id], now, Z); return [r.next.map((i) => `${i.ev.id} ${isoDay(local(i.start, Z).day)}`), r.past.map((i) => i.ev.id)]; };
  eq(f("zahn"), [["today 2026-12-22", "new 2027-02-02"], ["old"]]);
  eq(f("ZAHNARZT weiß"), [[], ["old"]]);
  eq(f("fußball"), [["s 2026-12-22", "s2 2026-12-30"], []]);
  eq(f("familie"), [["s 2026-12-22", "s2 2026-12-30"], []]);
  eq(f("schwimm"), [[], ["end"]]);
  eq(f("oma"), [["bd 2026-12-22"], []]);
  eq(f("  "), [[], []]);
});
await t("page: text on every calendar colour can be read", () => {
  for (const [name, argb] of PALETTE) {
    const x = tint(cssColor(argb));
    eq(contrast(x.fill, x.ink) >= 4.2 && contrast(x.darkFill, x.darkInk) >= 5, true, `${name} ${contrast(x.fill, x.ink).toFixed(2)} ${contrast(x.darkFill, x.darkInk).toFixed(2)}`);
  }
  eq(blankEv({ id: "a", calendar: "c", start: 1, end: 2, tz: Z }).reminders, []);
});

if (failed) { console.log(`${failed} calendar test(s) failed`); (globalThis as unknown as { process: { exit(n: number): void } }).process.exit(1); }
console.log("calendar: all ok");
