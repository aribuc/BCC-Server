/**
 * Calendar data as in the calendar app (Model.kt). Timed events: start/end = epoch ms shown in `tz`.
 * All-day: start/end = epoch days, end exclusive. A changed single instance of a series is its own event with
 * parent = series id and orig = the instance's original start (same units as start).
 */
import { deviceZone, midnight } from "./time";

export interface Ev {
  id: string; calendar: string; title: string; desc: string; loc: string; allDay: boolean; start: number; end: number;
  tz: string; rrule: string | null; exdates: number[]; parent: string | null; orig: number | null; color: number | null;
  reminders: number[]; created: number; updated: number;
  /** server fields (not encrypted) */
  seq: number; by: string; deleted: boolean;
  /** fields of the JSON this site does not know (kept when saving, so newer apps lose nothing) */
  extra: Record<string, unknown>;
}

export interface Inst { ev: Ev; start: number; end: number; orig: number }
export const instKey = (i: Inst) => `${i.ev.id}@${i.orig}`;

export interface Member { user: string; role: string }
export interface Cal {
  id: string; owner: string; role: string; name: string; color: number; family: boolean; members: Member[];
  key: Uint8Array; local?: boolean;
}
export const writable = (c: Cal) => c.role === "owner" || c.role === "editor";

export const newEvId = () => Array.from(crypto.getRandomValues(new Uint8Array(16)), (b) => b.toString(16).padStart(2, "0")).join("");

const KNOWN = ["v", "title", "desc", "loc", "allDay", "start", "end", "tz", "rrule", "exdates", "parent", "orig", "color", "reminders", "created", "updated"];

export function evToJson(e: Ev): string {
  const o: Record<string, unknown> = { ...e.extra, v: 1, title: e.title, desc: e.desc, loc: e.loc, allDay: e.allDay, start: e.start, end: e.end, tz: e.tz };
  if (e.rrule) o.rrule = e.rrule;
  if (e.exdates.length) o.exdates = e.exdates;
  if (e.parent) o.parent = e.parent;
  if (e.orig !== null) o.orig = e.orig;
  if (e.color !== null) o.color = e.color;
  o.reminders = e.reminders;
  o.created = e.created; o.updated = e.updated;
  return JSON.stringify(o);
}

export function evFromJson(id: string, calendar: string, s: string, seq = 0, by = "", deleted = false): Ev {
  const o = JSON.parse(s) as Record<string, unknown>;
  const str = (k: string) => (typeof o[k] === "string" ? (o[k] as string) : "");
  const nums = (k: string) => (Array.isArray(o[k]) ? (o[k] as unknown[]).filter((x): x is number => typeof x === "number") : []);
  const extra: Record<string, unknown> = {};
  for (const k of Object.keys(o)) if (!KNOWN.includes(k)) extra[k] = o[k];
  if (typeof o.start !== "number" || typeof o.end !== "number") throw new Error("Termin ohne Zeit");
  return {
    id, calendar, title: str("title"), desc: str("desc"), loc: str("loc"), allDay: o.allDay === true, start: o.start, end: o.end,
    tz: str("tz") || deviceZone(), rrule: str("rrule") || null, exdates: nums("exdates"), parent: str("parent") || null,
    orig: typeof o.orig === "number" ? o.orig : null, color: typeof o.color === "number" ? o.color : null,
    reminders: nums("reminders"), created: typeof o.created === "number" ? o.created : 0, updated: typeof o.updated === "number" ? o.updated : 0,
    seq, by, deleted, extra,
  };
}

export const recurring = (e: Ev) => !!e.rrule && e.rrule.trim() !== "";
export const startMs = (e: Ev, zone = deviceZone()) => (e.allDay ? midnight(e.start, zone) : e.start);
export const endMs = (e: Ev, zone = deviceZone()) => (e.allDay ? midnight(e.end, zone) : e.end);

/** Google Calendar's colors (also used for calendars), ARGB ints as in the app. */
export const PALETTE: [string, number][] = [
  ["Tomate", 0xffd50000 | 0], ["Flamingo", 0xffe67c73 | 0], ["Mandarine", 0xfff4511e | 0], ["Banane", 0xfff6bf26 | 0],
  ["Salbei", 0xff33b679 | 0], ["Basilikum", 0xff0b8043 | 0], ["Pfau", 0xff039be5 | 0], ["Heidelbeere", 0xff3f51b5 | 0],
  ["Lavendel", 0xff7986cb | 0], ["Traube", 0xff8e24aa | 0], ["Graphit", 0xff616161 | 0],
];
export const cssColor = (argb: number) => `#${((argb >>> 0) & 0xffffff).toString(16).padStart(6, "0")}`;
