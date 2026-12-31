/**
 * What goes where in the calendar views: days, bars over several days, overlaps, titles, search.
 * Pure functions without React (tested in cal.test.ts). Days are epoch days, times of day are wall clock seconds.
 */
import { holidays } from "./holidays";
import type { Ev, Inst } from "./model";
import { endMs, instKey, recurring, startMs } from "./model";
import { instances, parseRule } from "./recurrence";
import { DAY_MS, addMonths, dayOf, dow, local, midnight, monthLength, ymd, zoned } from "./time";

export const MONTHS = ["Januar", "Februar", "März", "April", "Mai", "Juni", "Juli", "August", "September", "Oktober", "November", "Dezember"];
export const WD = ["Mo", "Di", "Mi", "Do", "Fr", "Sa", "So"];
const WEEKDAYS = ["Montag", "Dienstag", "Mittwoch", "Donnerstag", "Freitag", "Samstag", "Sonntag"];
/** The built-in calendar with the public holidays (same id as in the calendar app). */
export const HOLIDAYS = "holidays";

const p2 = (n: number) => String(n).padStart(2, "0");
/** "14:05"; the end of a day is "00:00". */
export const hm = (sec: number) => `${p2(Math.floor(sec / 3600) % 24)}:${p2(Math.floor(sec / 60) % 60)}`;
export const shortMonth = (m: number) => (MONTHS[m - 1].length <= 4 ? MONTHS[m - 1] : `${MONTHS[m - 1].slice(0, 3)}.`);
export const weekday = (day: number) => WEEKDAYS[dow(day) - 1];
/** "Dienstag, 22. Dezember" (with the year if it is another one than `year`). */
export const longDay = (day: number, year?: number) => {
  const { y, m, d } = ymd(day);
  return `${weekday(day)}, ${d}. ${MONTHS[m - 1]}${y === year ? "" : ` ${y}`}`;
};
const monday = (day: number) => day - (dow(day) - 1);
/** ISO week number (KW): the week belongs to the year of its Thursday. */
export function weekNumber(day: number): number {
  const thu = monday(day) + 3;
  return Math.floor((thu - dayOf(ymd(thu).y, 1, 1)) / 7) + 1;
}
/** Mondays of the weeks that show the month of `day`; always six with `six`, so a small calendar keeps its height. */
export function monthWeeks(day: number, six = false): number[] {
  const { y, m } = ymd(day);
  const a = monday(dayOf(y, m, 1)), last = dayOf(y, m, monthLength(y, m));
  const out: number[] = [];
  for (let w = a; six ? out.length < 6 : w <= last; w += 7) out.push(w);
  return out;
}

// ------------------------------------------------------------ views
export type View = "day" | "week" | "month" | "agenda";
export const isView = (v: string): v is View => ["day", "week", "month", "agenda"].includes(v);

/** The days a view shows around `anchor` (the list of dates starts at the anchor and grows while scrolling). */
export function rangeOf(view: View, anchor: number): { first: number; days: number } {
  if (view === "day") return { first: anchor, days: 1 };
  if (view === "week") return { first: monday(anchor), days: 7 };
  if (view === "agenda") return { first: anchor, days: 42 };
  const w = monthWeeks(anchor);
  return { first: w[0], days: w.length * 7 };
}
export const stepOf = (view: View, anchor: number, n: number) =>
  (view === "day" ? anchor + n : view === "week" ? anchor + 7 * n : addMonths(anchor, n));

/** "Dezember 2026", "Nov. – Dez. 2026", "Dez. 2026 – Jan. 2027", for a day "22. Dezember 2026".
 *  A phone has little room (`now` = the current year): the year only if it is another one, and then the month is short. */
export function titleOf(view: View, anchor: number, now?: number): string {
  const a = ymd(view === "week" ? monday(anchor) : anchor), b = view === "week" ? ymd(monday(anchor) + 6) : a;
  const month = (m: number) => (now === undefined || b.y === now ? MONTHS[m - 1] : shortMonth(m)), year = b.y === now ? "" : ` ${b.y}`;
  if (view === "day") return `${a.d}. ${month(a.m)}${year}`;
  if (a.m === b.m) return `${month(a.m)}${year}`;
  return `${shortMonth(a.m)}${a.y === b.y || now !== undefined ? "" : ` ${a.y}`} – ${shortMonth(b.m)}${year}`;
}

// ------------------------------------------------------------ instances on days
/** An instance placed on days: `first`..`last` (inclusive), `from`/`to` = wall clock on those days.
 *  `bar` = lasts whole days (all-day, or 24 hours and more) and is drawn as one bar over them. */
export interface Item { i: Inst; key: string; first: number; last: number; from: number; to: number; bar: boolean }

export function place(i: Inst, zone: string): Item {
  const key = instKey(i), s = local(i.start, zone);
  if (i.ev.allDay) return { i, key, first: s.day, last: Math.max(s.day, local(i.end - 1, zone).day), from: 0, to: 86_400, bar: true };
  const e = local(i.end, zone), midnightEnd = e.sec === 0 && e.day > s.day;      // until 24:00 = still the day before
  return { i, key, first: s.day, last: midnightEnd ? e.day - 1 : e.day, from: s.sec, to: midnightEnd ? 86_400 : e.sec, bar: i.end - i.start >= DAY_MS };
}
/** Last day in lists and in the month: a party until 2 o'clock belongs to the day it starts on. */
export const lastShown = (x: Item) => (x.bar ? x.last : x.first);
export const onDay = (items: Item[], day: number) => items.filter((x) => x.first <= day && lastShown(x) >= day);
/** Order inside a day: bars first, then by time. */
export const byTime = (a: Item, b: Item) => Number(b.bar) - Number(a.bar) || (a.bar ? a.first - b.first || b.last - a.last : a.from - b.from)
  || a.i.ev.title.localeCompare(b.i.ev.title, "de");

/** A series is counted from its first day on: thousands of steps for one week in view, a birthday since 1950 costs as much.
 *  Same dates, less work: move the start by whole periods to shortly before `from` (with a number of repeats it must be counted). */
function closer(ev: Ev, from: number, zone: string): Ev {
  const r = parseRule(ev.rrule, ev.tz);
  if (!r || r.count !== null) return ev;
  const s = ev.allDay ? { day: ev.start, sec: 0 } : local(ev.start, ev.tz);
  const len = ev.allDay ? ev.end - ev.start : Math.ceil((ev.end - ev.start) / DAY_MS);
  /** what starts before this day is over at `from` */
  const near = local(from, zone).day - len - 9;
  let day = s.day;
  if (r.freq === "DAILY" || r.freq === "WEEKLY") {
    const period = r.interval * (r.freq === "DAILY" ? 1 : 7);
    day += Math.floor((near - s.day) / period) * period;
  } else if (!r.byDay.length && !r.byMonthDay.length && !r.byMonth.length) {
    const period = r.interval * (r.freq === "YEARLY" ? 12 : 1), a = ymd(s.day), b = ymd(near);
    // the 29th to 31st do not exist in every month, such a series stays as it is
    if (a.d < 29) day = addMonths(s.day, Math.floor(((b.y - a.y) * 12 + b.m - a.m - 1) / period) * period);
  }
  if (day <= s.day) return ev;
  if (ev.allDay) return { ...ev, start: day, end: day + len };
  const start = zoned(day, s.sec, ev.tz);
  return { ...ev, start, end: start + (ev.end - ev.start) };
}
/** The same as instances(), but quick for series that run for years and for many events on whole days. */
export function visible(events: Ev[], from: number, to: number, zone: string): Inst[] {
  const own = new Map<Ev, Ev>(), parents = new Set(events.map((e) => e.parent));
  const near: Ev[] = [];
  for (const e of events) {
    if (e.deleted) continue;
    if (!recurring(e) && !e.parent) {
      // midnight in a time zone is at most one day away from the one in UTC
      const far = e.allDay && !parents.has(e.id) && ((e.end + 1) * DAY_MS < from || (e.start - 1) * DAY_MS > to);
      if (!far) near.push(e);
      continue;
    }
    const n = e.parent ? e : closer(e, from, zone);
    if (n !== e) own.set(n, e);
    near.push(n);
  }
  return instances(near, from, to, zone).map((i) => { const e = own.get(i.ev); return e ? { ...i, ev: e } : i; });
}

/** An empty event with these fields (new events, public holidays). */
export const blankEv = (p: Partial<Ev> & Pick<Ev, "id" | "calendar" | "start" | "end" | "tz">): Ev => ({ title: "", desc: "", loc: "", allDay: false,
  rrule: null, exdates: [], parent: null, orig: null, color: null, reminders: [], created: 0, updated: 0, seq: 0, by: "", deleted: false, extra: {}, ...p });
/** The public holidays from day `first` to `last` as all-day events, so every view, the search and the cards know them. */
export function holidayEvents(first: number, last: number, state: string, zone: string): Ev[] {
  const out: Ev[] = [];
  for (let y = ymd(first).y; y <= ymd(last).y; y++) {
    holidays(y, state).forEach(([day, title], n) => {
      if (day >= first && day <= last) out.push(blankEv({ id: `hol-${y}-${n}`, calendar: HOLIDAYS, title, allDay: true, start: day, end: day + 1, tz: zone }));
    });
  }
  return out;
}

// ------------------------------------------------------------ bars in a row of days
/** An event's piece in a row of days: columns from..to (inclusive), `left`/`right` = goes on before/after the row. */
export interface Seg { item: Item; from: number; to: number; left: boolean; right: boolean; lane: number }

/** Lays out `n` days from `first`: events over several days are one bar and come first, each gets the first free lane. */
export function lanes(items: Item[], first: number, n: number): Seg[] {
  const parts = items.filter((x) => x.first < first + n && lastShown(x) >= first).map((item) => {
    const from = Math.max(0, item.first - first), to = Math.min(n - 1, lastShown(item) - first);
    return { item, from, to, left: item.first < first, right: lastShown(item) >= first + n, long: lastShown(item) > item.first };
  }).sort((a, b) => Number(b.long) - Number(a.long) || (a.long ? a.from - b.from || (b.to - b.from) - (a.to - a.from) : 0) || byTime(a.item, b.item));
  const used: boolean[][] = [];
  return parts.map(({ long: _, ...p }) => {
    const free = (l: boolean[]) => { for (let c = p.from; c <= p.to; c++) if (l[c]) return false; return true; };
    let lane = used.findIndex(free);
    if (lane < 0) lane = used.push([]) - 1;
    for (let c = p.from; c <= p.to; c++) used[lane][c] = true;
    return { ...p, lane };
  });
}

/** With room for `room` lanes: what is drawn, and per day how many are left out. The last lane of such a day stays free for "n weitere". */
export function fit(segs: Seg[], n: number, room: number): { shown: Seg[]; hidden: number[] } {
  const covers = (s: Seg, c: number) => s.from <= c && s.to >= c;
  const over = Array.from({ length: n }, (_, c) => segs.some((s) => s.lane >= room && covers(s, c)));
  const shown = segs.filter((s) => s.lane < room - 1 || (s.lane === room - 1 && !over.some((o, c) => o && covers(s, c))));
  const hidden = over.map((_, c) => segs.filter((s) => covers(s, c)).length - shown.filter((s) => covers(s, c)).length);
  return { shown, hidden };
}

// ------------------------------------------------------------ overlaps in a day column
/** An event's piece on one day of the time grid, with its place among the ones at the same time. */
export interface Block { item: Item; from: number; to: number; cutTop: boolean; cutEnd: boolean; col: number; span: number; cols: number }
/** Shorter events are drawn (and laid out) as if they took this long, so their title can be read. */
export const MIN_SEC = 25 * 60;

/** The timed events of `day` side by side: each group of overlapping events shares the width, an event grows to the right while nothing is there. */
export function blocks(items: Item[], day: number): Block[] {
  const list: Block[] = items.filter((x) => !x.bar && x.first <= day && x.last >= day).map((item) => {
    const from = item.first < day ? 0 : item.from, end = item.last > day ? 86_400 : item.to;
    const at = Math.min(from, 86_400 - MIN_SEC);
    return { item, from: at, to: Math.max(end, at + MIN_SEC), cutTop: item.first < day, cutEnd: item.last > day, col: 0, span: 1, cols: 1 };
  }).sort((a, b) => a.from - b.from || b.to - a.to || byTime(a.item, b.item));
  let group: Block[] = [], end = -1;
  const close = () => {
    const cols = Math.max(0, ...group.map((b) => b.col)) + 1;
    for (const b of group) {
      b.cols = cols;
      while (b.col + b.span < cols && !group.some((o) => o.col === b.col + b.span && o.from < b.to && o.to > b.from)) b.span++;
    }
    group = [];
  };
  for (const b of list) {
    if (b.from >= end) { close(); end = -1; }
    while (group.some((o) => o.col === b.col && o.to > b.from)) b.col++;
    group.push(b);
    end = Math.max(end, b.to);
  }
  close();
  return list;
}

/** Start and end of a new event drawn with the mouse: quarter hours, whichever direction it was drawn. */
export function drawn(a: number, b: number): { from: number; to: number } {
  const q = 900, clamp = (s: number) => Math.min(86_400, Math.max(0, s));
  const from = clamp(Math.floor(Math.min(a, b) / q) * q), to = clamp(Math.ceil(Math.max(a, b) / q) * q);
  return { from: Math.min(from, 86_400 - q), to: Math.max(to, from + q) };
}

// ------------------------------------------------------------ in words
const span = (a: number, b: number, year: number) => {
  const s = ymd(a), e = ymd(b), end = `${e.d}. ${MONTHS[e.m - 1]}${e.y === year && s.y === year ? "" : ` ${e.y}`}`;
  return s.y !== e.y ? `${s.d}. ${MONTHS[s.m - 1]} ${s.y} – ${end}` : s.m !== e.m ? `${s.d}. ${MONTHS[s.m - 1]} – ${end}` : `${s.d}. – ${end}`;
};
/** When an event is, on two lines: the date and the time (years only if it is not this year). */
export function when(x: Item, year: number): [string, string] {
  if (x.i.ev.allDay) return x.first === x.last ? [longDay(x.first, year), "Ganztägig"] : [span(x.first, x.last, year), `Ganztägig, ${x.last - x.first + 1} Tage`];
  if (x.first === x.last) return [longDay(x.first, year), `${hm(x.from)} – ${hm(x.to)}`];
  return [`${longDay(x.first, year)}, ${hm(x.from)} –`, `${longDay(x.last, year)}, ${hm(x.to)}`];
}
/** "45 Min.", "1 Std. 30 Min.", "3 Tage". */
export function duration(ms: number): string {
  const min = Math.round(ms / 60_000), d = Math.floor(min / 1440), h = Math.floor((min % 1440) / 60), m = min % 60;
  return [d && `${d} ${d === 1 ? "Tag" : "Tage"}`, h && `${h} Std.`, m && `${m} Min.`].filter(Boolean).join(" ") || "0 Min.";
}
/** A reminder in the words of the calendar app; all-day: minutes before 0:00 of the first day, negative = on the day. */
export function reminderText(m: number, allDay: boolean): string {
  if (allDay) {
    const before = Math.floor((m + 1439) / 1440), at = hm(before * 86_400 - m * 60);
    return before <= 0 ? `Am Tag um ${at}` : before === 1 ? `Am Vortag um ${at}` : before === 7 ? `1 Woche vorher um ${at}` : `${before} Tage vorher um ${at}`;
  }
  const many = (n: number, one: string, more: string) => (n === 1 ? `1 ${one} vorher` : `${n} ${more} vorher`);
  return m === 0 ? "Zum Terminbeginn" : m % 10_080 === 0 ? many(m / 10_080, "Woche", "Wochen") : m % 1440 === 0 ? many(m / 1440, "Tag", "Tage")
    : m % 60 === 0 ? many(m / 60, "Stunde", "Stunden") : many(m, "Minute", "Minuten");
}

// ------------------------------------------------------------ floating cards
export interface Box { left: number; top: number; right: number; bottom: number }
/** Where a card of w × h goes: beside `at` (right, else left), otherwise below or above, always inside the window; without `at` in the middle. */
export function beside(at: Box | null, w: number, h: number, vw: number, vh: number): { left: number; top: number; origin: string } {
  const gap = 8, edge = 12;
  const inX = (x: number) => Math.max(edge, Math.min(x, vw - edge - w)), inY = (y: number) => Math.max(edge, Math.min(y, vh - edge - h));
  if (!at) return { left: inX((vw - w) / 2), top: inY((vh - h) / 2), origin: "center" };
  const top = inY(at.top - 8);
  if (at.right + gap + w <= vw - edge) return { left: at.right + gap, top, origin: `left ${Math.round(at.top - top + 12)}px` };
  if (at.left - gap - w >= edge) return { left: at.left - gap - w, top, origin: `right ${Math.round(at.top - top + 12)}px` };
  const left = inX((at.left + at.right - w) / 2);
  if (at.bottom + gap + h <= vh - edge) return { left, top: at.bottom + gap, origin: "top" };
  if (at.top - gap - h >= edge) return { left, top: at.top - gap - h, origin: "bottom" };
  return { left, top, origin: "center" };
}

// ------------------------------------------------------------ search
/** Every word must be in the title, place, description or calendar name. A series counts once, with its next (or last) date.
 *  `next`: from today on, soonest first; `past`: latest first. */
export function search(events: Ev[], query: string, calName: (id: string) => string, now: number, zone: string): { next: Inst[]; past: Inst[] } {
  const words = query.toLocaleLowerCase("de").split(/\s+/).filter(Boolean);
  const next: Inst[] = [], past: Inst[] = [];
  if (!words.length) return { next, past };
  const today = midnight(local(now, zone).day, zone);
  const live = events.filter((e) => !e.deleted);
  const byId = new Map(live.map((e) => [e.id, e]));
  const changed = new Map<string, Ev[]>();                      // series -> its single changed dates
  for (const e of live) if (e.parent) changed.set(e.parent, [...(changed.get(e.parent) ?? []), e]);
  for (const e of live) {
    const text = `${e.title}\n${e.loc}\n${e.desc}\n${calName(e.calendar)}`.toLocaleLowerCase("de");
    if (!words.every((w) => text.includes(w))) continue;
    const parent = e.parent ? byId.get(e.parent) : undefined;
    if (e.parent && !parent) continue;
    const group = parent ? [e, parent] : [e, ...(changed.get(e.id) ?? [])];
    const dates = (from: number, to: number) => visible(group, from, to, zone).filter((i) => i.ev === e);
    const start = startMs(e, zone);
    const ahead = recurring(e) ? dates(today, today + 400 * DAY_MS)[0] ?? dates(today, today + 4000 * DAY_MS)[0] : undefined;
    if (ahead) { next.push(ahead); continue; }
    const all = dates(start, recurring(e) ? today : Math.max(endMs(e, zone), start + 1));
    const last = all[all.length - 1];
    if (last) (last.end > today ? next : past).push(last);
  }
  return { next: next.sort((a, b) => a.start - b.start), past: past.sort((a, b) => b.start - a.start) };
}
