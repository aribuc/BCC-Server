/**
 * The part of RFC 5545 RRULE the calendar app supports (port of Recurrence.kt, same results):
 * FREQ=DAILY|WEEKLY|MONTHLY|YEARLY, INTERVAL, COUNT, UNTIL, BYDAY (2TU, -1FR), BYMONTHDAY (also negative), BYMONTH.
 */
import type { Ev, Inst } from "./model";
import { endMs, startMs } from "./model";
import { addMonths, dayOf, deviceZone, dow, local, midnight, monthLength, ymd, zoned } from "./time";

export interface Rule {
  freq: "DAILY" | "WEEKLY" | "MONTHLY" | "YEARLY"; interval: number; count: number | null;
  until: number | null;                       // last allowed day (inclusive, in the event's zone)
  byDay: [number, number][];                  // (position 0 = every, 2 = second, -1 = last; ISO day 1..7)
  byMonthDay: number[]; byMonth: number[];
}

const DAYS: Record<string, number> = { MO: 1, TU: 2, WE: 3, TH: 4, FR: 5, SA: 6, SU: 7 };
const CODE = ["", "MO", "TU", "WE", "TH", "FR", "SA", "SU"];

export function parseRule(s: string | null | undefined, zone = deviceZone()): Rule | null {
  if (!s || !s.trim()) return null;
  const m = new Map<string, string>();
  for (const p of s.replace(/^RRULE:/, "").split(";")) {
    const i = p.indexOf("=");
    if (i > 0) m.set(p.slice(0, i).toUpperCase(), p.slice(i + 1));
  }
  const freq = m.get("FREQ")?.toUpperCase();
  if (freq !== "DAILY" && freq !== "WEEKLY" && freq !== "MONTHLY" && freq !== "YEARLY") return null;
  let until: number | null = null;
  const u = m.get("UNTIL");
  if (u) {
    const y = Number(u.slice(0, 4)), mo = Number(u.slice(4, 6)), d = Number(u.slice(6, 8));
    if (u.length >= 16 && u.endsWith("Z")) {
      const ms = Date.UTC(y, mo - 1, d, Number(u.slice(9, 11)), Number(u.slice(11, 13)), Number(u.slice(13, 15)));
      if (!Number.isNaN(ms)) until = local(ms, zone).day;
    } else if (!Number.isNaN(y + mo + d)) until = dayOf(y, mo, d);
  }
  const int = (v: string | undefined) => (v !== undefined && /^-?\d+$/.test(v.trim()) ? Number(v) : null);
  const byDay: [number, number][] = [];
  for (const t of (m.get("BYDAY") ?? "").split(",").filter(Boolean)) {
    const day = DAYS[t.slice(-2).toUpperCase()];
    const pos = t.slice(0, -2).trim() === "" ? 0 : int(t.slice(0, -2));
    if (day && pos !== null) byDay.push([pos, day]);
  }
  const iv = int(m.get("INTERVAL")), cnt = int(m.get("COUNT"));
  return {
    freq, interval: iv === null ? 1 : Math.min(1000, Math.max(1, iv)), count: cnt === null ? null : Math.min(100_000, Math.max(1, cnt)), until, byDay,
    byMonthDay: (m.get("BYMONTHDAY") ?? "").split(",").map(int).filter((x): x is number => x !== null && x >= -31 && x <= 31 && x !== 0),
    byMonth: (m.get("BYMONTH") ?? "").split(",").map(int).filter((x): x is number => x !== null && x >= 1 && x <= 12),
  };
}

export function formatRule(r: Rule): string {
  const out = [`FREQ=${r.freq}`];
  if (r.interval !== 1) out.push(`INTERVAL=${r.interval}`);
  if (r.count !== null) out.push(`COUNT=${r.count}`);
  if (r.until !== null) { const { y, m, d } = ymd(r.until); out.push(`UNTIL=${y}${String(m).padStart(2, "0")}${String(d).padStart(2, "0")}`); }
  if (r.byDay.length) out.push("BYDAY=" + r.byDay.map(([n, d]) => (n !== 0 ? `${n}` : "") + CODE[d]).join(","));
  if (r.byMonthDay.length) out.push("BYMONTHDAY=" + r.byMonthDay.join(","));
  if (r.byMonth.length) out.push("BYMONTH=" + r.byMonth.join(","));
  return out.join(";");
}

const MAX_STEPS = 200_000;
const nextOrSame = (day: number, d: number) => day + ((d - dow(day) + 7) % 7);
const uniqSorted = (l: number[]) => [...new Set(l)].sort((a, b) => a - b);

function monthDays(r: Rule, first: number, dtstart: number): number[] {
  const { y, m } = ymd(first);
  const len = monthLength(y, m);
  const out: number[] = [];
  for (const [n, d] of r.byDay) {
    const all: number[] = [];
    for (let x = nextOrSame(first, d); ymd(x).m === m; x += 7) all.push(x);
    if (n === 0) out.push(...all);
    else if (n > 0) { if (all[n - 1] !== undefined) out.push(all[n - 1]); }
    else if (all[all.length + n] !== undefined) out.push(all[all.length + n]);
  }
  for (const md of r.byMonthDay) { const day = md > 0 ? md : len + md + 1; if (day >= 1 && day <= len) out.push(first + day - 1); }
  const sd = ymd(dtstart).d;
  if (!r.byDay.length && !r.byMonthDay.length && sd <= len) out.push(first + sd - 1);
  return uniqSorted(out);
}

function daysOf(r: Rule, ps: number, dtstart: number): number[] {
  switch (r.freq) {
    case "DAILY": return [ps];
    case "WEEKLY": return uniqSorted((r.byDay.length ? r.byDay.map((x) => x[1]) : [dow(dtstart)]).map((d) => nextOrSame(ps, d)));
    case "MONTHLY": { const { y, m } = ymd(ps); return monthDays(r, dayOf(y, m, 1), dtstart); }
    default: {
      const s = ymd(dtstart), year = ymd(ps).y;
      return (r.byMonth.length ? [...r.byMonth] : [s.m]).sort((a, b) => a - b).flatMap((mo) => {
        const first = dayOf(year, mo, 1);
        if (!r.byDay.length && !r.byMonthDay.length) return s.d <= monthLength(year, mo) ? [first + s.d - 1] : [];
        return monthDays(r, first, dtstart);
      });
    }
  }
}

function periodStart(r: Rule, dtstart: number, k: number): number {
  switch (r.freq) {
    case "DAILY": return dtstart + k * r.interval;
    case "WEEKLY": return dtstart - (dow(dtstart) - 1) + 7 * k * r.interval;
    case "MONTHLY": { const { y, m } = ymd(dtstart); return addMonths(dayOf(y, m, 1), k * r.interval); }
    default: return dayOf(ymd(dtstart).y + k * r.interval, 1, 1);
  }
}

/** Days of all occurrences that start on or before `lastDay`, in order, honoring COUNT/UNTIL (counted from the start). */
export function* dates(r: Rule, dtstart: number, lastDay: number): Generator<number> {
  let n = 0;
  for (let k = 0, steps = 0; steps < MAX_STEPS; steps++, k++) {
    const ps = periodStart(r, dtstart, k);
    if (ps > lastDay) return;
    for (const d of daysOf(r, ps, dtstart)) {
      if (d < dtstart) continue;
      if (d > lastDay) return;
      if (r.until !== null && d > r.until) return;
      if (r.count !== null && n >= r.count) return;
      n++;
      yield d;
    }
  }
}

function add(out: Inst[], ev: Ev, s: number, e: number, orig: number, from: number, to: number) {
  const end = e <= s ? s + 1 : e;
  if (s < to && end > from) out.push({ ev, start: s, end, orig });
}

/** All instances overlapping [from, to) (ms). Overrides replace their instance; exdates and deleted events are left out. */
export function instances(events: Iterable<Ev>, from: number, to: number, zone = deviceZone()): Inst[] {
  const live = [...events].filter((e) => !e.deleted);
  const ids = new Set(live.map((e) => e.id));
  const replaced = new Map<string, Set<number>>();
  for (const e of live) if (e.parent && e.orig !== null) (replaced.get(e.parent) ?? replaced.set(e.parent, new Set()).get(e.parent)!).add(e.orig);
  const out: Inst[] = [];
  for (const ev of live) {
    if (ev.parent && ev.orig !== null) {
      if (ids.has(ev.parent)) add(out, ev, startMs(ev, zone), endMs(ev, zone), ev.orig, from, to);
      continue;
    }
    const rule = parseRule(ev.rrule, ev.tz);
    if (!rule) { add(out, ev, startMs(ev, zone), endMs(ev, zone), ev.start, from, to); continue; }
    const ex = new Set([...ev.exdates, ...(replaced.get(ev.id) ?? [])]);
    if (ev.allDay) {
      const len = ev.end - ev.start;
      for (const d of dates(rule, ev.start, local(to, zone).day)) {
        if (ex.has(d)) continue;
        add(out, ev, midnight(d, zone), midnight(d + len, zone), d, from, to);
      }
    } else {
      const sl = local(ev.start, ev.tz);
      const dur = ev.end - ev.start;
      for (const d of dates(rule, sl.day, local(to, ev.tz).day + 1)) {
        const s = zoned(d, sl.sec, ev.tz);
        if (ex.has(s)) continue;
        if (s >= to) break;
        add(out, ev, s, s + dur, s, from, to);
      }
    }
  }
  return out.sort((a, b) => a.start - b.start || Number(!a.ev.allDay) - Number(!b.ev.allDay) || (b.end - b.start) - (a.end - a.start)
    || a.ev.title.localeCompare(b.ev.title));
}

/** Number of instances before `orig` (for "this and following" on a series with COUNT). */
export function countBefore(ev: Ev, orig: number): number {
  const r = parseRule(ev.rrule, ev.tz);
  if (!r) return 0;
  let n = 0;
  if (ev.allDay) { for (const d of dates(r, ev.start, orig)) if (d < orig) n++; }
  else {
    const sl = local(ev.start, ev.tz);
    for (const d of dates(r, sl.day, local(orig, ev.tz).day)) if (zoned(d, sl.sec, ev.tz) < orig) n++;
  }
  return n;
}

/** Last allowed day before an instance (UNTIL when a series is split). */
export const dayBefore = (ev: Ev, orig: number) => (ev.allDay ? orig - 1 : local(orig, ev.tz).day - 1);

const DAY_NAMES = ["", "Montag", "Dienstag", "Mittwoch", "Donnerstag", "Freitag", "Samstag", "Sonntag"];
const MONTHS = ["Januar", "Februar", "März", "April", "Mai", "Juni", "Juli", "August", "September", "Oktober", "November", "Dezember"];
const ordinal = (n: number) => ({ 1: "ersten", 2: "zweiten", 3: "dritten", 4: "vierten", 5: "fünften", [-1]: "letzten" } as Record<number, string>)[n] ?? `${n}.`;
const joinDe = (l: string[]) => (l.length <= 1 ? l.join("") : l.slice(0, -1).join(", ") + " und " + l[l.length - 1]);

/** German description, e.g. "Wöchentlich am Montag und Mittwoch, 5 Mal". */
export function describe(rrule: string | null, start: number): string {
  const r = parseRule(rrule);
  if (!r) return "Einmalig";
  const every = r.interval > 1;
  const s = ymd(start);
  let base: string;
  if (r.freq === "DAILY") base = every ? `Alle ${r.interval} Tage` : "Täglich";
  else if (r.freq === "WEEKLY") {
    const days = [...new Set(r.byDay.length ? r.byDay.map((x) => x[1]) : [dow(start)])].sort();
    const names = days.join() === "1,2,3,4,5" ? "Montag bis Freitag" : joinDe(days.map((d) => DAY_NAMES[d]));
    base = (every ? `Alle ${r.interval} Wochen` : "Wöchentlich") + " am " + names;
  } else if (r.freq === "MONTHLY") {
    const part = r.byDay.length ? r.byDay.map(([n, d]) => `am ${ordinal(n)} ${DAY_NAMES[d]}`).join(" und ")
      : r.byMonthDay.length ? "am " + r.byMonthDay.map((x) => (x === -1 ? "letzten Tag" : `${x}.`)).join(", ") : `am ${s.d}.`;
    base = (every ? `Alle ${r.interval} Monate` : "Monatlich") + " " + part;
  } else base = (every ? `Alle ${r.interval} Jahre` : "Jährlich") + ` am ${s.d}. ${MONTHS[s.m - 1]}`;
  if (r.count !== null) return `${base}, ${r.count} Mal`;
  if (r.until !== null) { const u = ymd(r.until); return `${base}, bis ${u.d}. ${MONTHS[u.m - 1].slice(0, 3)}. ${u.y}`; }
  return base;
}
