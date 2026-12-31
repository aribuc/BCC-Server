/** Changes to a recurring series like Google: only this, this and following, or all (port of Series.kt). */
import type { Ev, Inst } from "./model";
import { newEvId, recurring } from "./model";
import { countBefore, dayBefore, formatRule, parseRule } from "./recurrence";
import { local, zoned } from "./time";

export type Scope = "this" | "following" | "all";
export type Change = { put: Ev } | { del: Ev };

export function seriesOf(i: Inst, events: Ev[]): Ev | null {
  if (i.ev.parent) return events.find((e) => e.id === i.ev.parent) ?? null;
  return recurring(i.ev) ? i.ev : null;
}

const overrides = (s: Ev, events: Ev[]) => events.filter((e) => e.parent === s.id && !e.deleted);
const dayOfV = (v: number, allDay: boolean, tz: string) => (allDay ? v : local(v, tz).day);

function onDay(d: Ev, day: number): Ev {
  if (d.allDay) return { ...d, start: day, end: day + (d.end - d.start) };
  const s = zoned(day, local(d.start, d.tz).sec, d.tz);
  return { ...d, start: s, end: s + (d.end - d.start) };
}

function sameTiming(a: Ev, b: Ev) {
  if (a.allDay !== b.allDay || a.tz !== b.tz) return false;
  return a.allDay || local(a.start, a.tz).sec === local(b.start, b.tz).sec;
}

function withUntil(s: Ev, orig: number): Ev {
  const r = parseRule(s.rrule, s.tz);
  if (!r) return s;
  const r2 = r.count !== null ? { ...r, count: Math.max(1, countBefore(s, orig)), until: null } : { ...r, until: dayBefore(s, orig) };
  return { ...s, rrule: formatRule(r2) };
}

/** Save an edited instance; draft = the event with the instance's dates and the user's changes. */
export function save(i: Inst, draft: Ev, scope: Scope, events: Ev[]): Change[] {
  const series = seriesOf(i, events);
  if (!series) return [{ put: draft }];
  const origDay = dayOfV(i.orig, series.allDay, series.tz);
  if (draft.calendar !== series.calendar) {
    const base = save(i, { ...draft, calendar: series.calendar }, "all", events).map((c) => ("put" in c ? { put: { ...c.put, calendar: draft.calendar } } : c));
    const gone = new Set(base.filter((c): c is { del: Ev } => "del" in c).map((c) => c.del.id));
    return [...base, ...overrides(series, events).filter((o) => !gone.has(o.id)).map((o) => ({ put: { ...o, calendar: draft.calendar } }))];
  }
  if (scope === "this") {
    const one = { ...draft, rrule: null, exdates: [] };
    return [{ put: i.ev.parent ? { ...one, id: i.ev.id, parent: i.ev.parent, orig: i.ev.orig, created: i.ev.created }
      : { ...one, id: newEvId(), parent: series.id, orig: i.orig, created: 0, seq: 0 } }];
  }
  if (scope === "all") {
    const firstDay = dayOfV(series.start, series.allDay, series.tz);
    const shift = dayOfV(draft.start, draft.allDay, draft.tz) - origDay;
    const moved = onDay(draft, firstDay + shift);
    const keep = sameTiming(series, draft) && draft.rrule === series.rrule && shift === 0;
    const out: Change[] = [{ put: { ...moved, id: series.id, parent: null, orig: null, created: series.created, seq: series.seq,
      exdates: keep ? series.exdates : [] } }];
    if (!keep || !draft.rrule) for (const o of overrides(series, events)) out.push({ del: o });
    return out;
  }
  if (countBefore(series, i.orig) === 0) return save(i, draft, "all", events);
  // the new series first: if the connection breaks off in between, dates are there twice and none is lost
  const out: Change[] = [];
  const r = parseRule(draft.rrule, draft.tz), oldR = parseRule(series.rrule, series.tz);
  const rest = r && oldR?.count != null && draft.rrule === series.rrule
    ? formatRule({ ...r, count: Math.max(1, oldR.count - countBefore(series, i.orig)) }) : draft.rrule;
  const keep = sameTiming(series, draft);
  const nid = newEvId();
  out.push({ put: { ...draft, id: nid, parent: null, orig: null, created: 0, seq: 0, rrule: rest,
    exdates: keep ? series.exdates.filter((x) => x > i.orig) : [] } }, { put: withUntil(series, i.orig) });
  for (const o of overrides(series, events)) {
    if ((o.orig ?? 0) < i.orig) continue;
    out.push({ del: o });
    if (keep && rest) out.push({ put: { ...o, id: newEvId(), parent: nid, created: 0, seq: 0 } });
  }
  return out;
}

export function remove(i: Inst, scope: Scope, events: Ev[]): Change[] {
  const series = seriesOf(i, events);
  if (!series) return [{ del: i.ev }];
  if (scope === "this") {
    // without its changed version the date would be back as it was, so that one goes last
    return [{ put: { ...series, exdates: [...new Set([...series.exdates, i.orig])] } }, ...(i.ev.parent ? [{ del: i.ev }] : [])];
  }
  if (scope === "following" && countBefore(series, i.orig) > 0) {
    return [{ put: withUntil(series, i.orig) }, ...overrides(series, events).filter((o) => (o.orig ?? 0) >= i.orig).map((o) => ({ del: o }))];
  }
  return [{ del: series }, ...overrides(series, events).map((o) => ({ del: o }))];
}

/** The draft for editing an instance: the event with this instance's dates. */
export function draftOf(i: Inst, events: Ev[]): Ev {
  if (i.ev.parent) return { ...i.ev, rrule: seriesOf(i, events)?.rrule ?? null };
  if (!recurring(i.ev)) return i.ev;
  return { ...i.ev, start: i.orig, end: i.orig + (i.ev.end - i.ev.start) };
}
