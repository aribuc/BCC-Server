/**
 * Reminders for devices whose calendar is closed (server push.py, worker e2e-sw.js). Only the person's own devices can read the
 * calendars, so one of them works out what rings when and seals every reminder for the receiving device. The server learns the times,
 * nothing else. Same rules and same format as in the calendar app (Remind.kt); both are checked with e2e/vectors/push.json.
 */
import { ApiError, request } from "@ui/api";
import * as c from "../e2e/crypto";
import { HOLIDAYS, visible } from "./arrange";
import type { Ev, Inst } from "./model";
import type { CalStore } from "./store";
import { DAY_MS, local, zoned } from "./time";

export const INFO_PUSH = "bcc-cal-push-v1";
/** A list reaches this far ahead, the server asks for a new one when half of it is over. */
const AHEAD = 60 * DAY_MS;
/** The earliest reminder rings four weeks before its event (Editor). */
const LOOKAHEAD = 35 * DAY_MS;
const MAX = 300;

/** Sync answer of the server: devices of the person that need a new list, for the time after `start`. */
export interface Wanted { now: number; devices: { id: string; rev: number; card: string; start: number }[] }

// ------------------------------------------------------------ the card of a device
/** What a device tells the person's other devices about itself. The server keeps it but can neither read nor replace it: it is sealed
 *  with a key that only the person's own key can make. */
export interface Card { pub: string; zone: string; hidden: string[] }

const cardKey = async (priv: CryptoKey, pub: c.Bytes) => c.hkdf(await c.ecdh(priv, await c.publicFromRaw(pub)), "bcc-cal-push-dev-v1");

export async function sealCard(priv: CryptoKey, pub: c.Bytes, device: string, card: Card): Promise<string> {
  return c.seal(await cardKey(priv, pub), c.utf8(JSON.stringify({ v: 1, ...card })), `push-dev:${device}`);
}
export async function openCard(priv: CryptoKey, pub: c.Bytes, device: string, sealed: string): Promise<Card> {
  const o = JSON.parse(c.fromUtf8(await c.open(await cardKey(priv, pub), sealed, `push-dev:${device}`))) as Partial<Card>;
  if (typeof o.pub !== "string") throw new Error("Karte ohne Schlüssel");
  return { pub: o.pub, zone: typeof o.zone === "string" ? o.zone : "Europe/Berlin", hidden: Array.isArray(o.hidden) ? o.hidden : [] };
}

// ------------------------------------------------------------ what rings when
/** `at` = when it rings, `exp` = when it is pointless, `day` = the day of the event on the device. */
export interface Ring { i: Inst; minutes: number; at: number; exp: number; day: number }

/** What rings on a device after `from` until `to`, in this order. Reminders of whole days follow the clock on the wall ("am Vortag um
 *  17:00" also when the clocks change in the night), the others ring a fixed time before the event. */
export function due(events: Ev[], hidden: string[], zone: string, from: number, to: number): Ring[] {
  const list = events.filter((e) => !e.deleted && e.calendar !== HOLIDAYS && !hidden.includes(e.calendar));
  const out: Ring[] = [];
  for (const i of visible(list, from - DAY_MS, to + LOOKAHEAD, zone)) {
    if (!i.ev.reminders.length) continue;
    const { day } = local(i.start, zone);
    for (const minutes of new Set(i.ev.reminders)) {
      const at = i.ev.allDay ? zoned(day, -minutes * 60, zone) : i.start - minutes * 60_000;
      if (at > from && at <= to) out.push({ i, minutes, at, exp: Math.max(i.end, at + 600_000), day });
    }
  }
  return out.sort((a, b) => a.at - b.at || a.i.start - b.i.start || (a.i.ev.id < b.i.ev.id ? -1 : 1));
}

// ------------------------------------------------------------ sealed for the device
export const idKey = (calendar: c.Bytes) => c.hkdf(calendar, "bcc-cal-push-id-v1");
/** The same reminder has the same name whoever makes the list, so it never rings twice. The server cannot tell what is behind it. */
export const ringId = async (key: c.Bytes, device: string, event: string, orig: number, minutes: number, at: number) =>
  c.b64((await c.hmac(key, c.utf8(`${device}:${event}:${orig}:${minutes}:${at}`))).subarray(0, 16));

const cut = (s: string, n: number) => (s.length > n ? [...s].slice(0, n).join("") : s);
/** What the device gets to know. Whole days: start and end are days (the end is the day after). */
export function plainOf(r: Ring, calendar: string): string {
  const { ev, start, end } = r.i, whole = ev.allDay;
  return JSON.stringify({ v: 1, title: cut(ev.title, 200), start: whole ? r.day : start, end: whole ? r.day + Math.max(1, ev.end - ev.start) : end,
    allDay: whole, loc: cut(ev.loc, 120), cal: cut(calendar, 60), ev: ev.id, day: r.day });
}
/** `plain` for one device. Filled up, so that the size does not tell how long the title is. */
export function sealRing(pub: c.Bytes, device: string, id: string, plain: string): Promise<string> {
  const raw = c.utf8(plain), full = new Uint8Array(Math.ceil(raw.length / 256) * 256).fill(32);
  full.set(raw);
  return c.eciesWrap(pub, full, INFO_PUSH, `push:${device}:${id}`);
}

// ------------------------------------------------------------ lists for the server
async function send(store: CalStore, w: Wanted, d: Wanted["devices"][number]): Promise<void> {
  const card = await openCard(store.priv, store.pub!, d.id, d.card), pub = c.unb64(card.pub), seq = store.state;
  let until = w.now + AHEAD, rings = due(store.list(), card.hidden, card.zone, d.start, until);
  if (rings.length > MAX) {                              // too many: whole moments only, the rest comes with the next list
    const next = rings[MAX].at, fit = rings.filter((r) => r.at < next);
    rings = fit.length ? fit : rings.slice(0, MAX);
    until = fit.length ? next - 1 : next;
  }
  const keys = new Map<string, Promise<c.Bytes>>();
  const items = [];
  for (const r of rings) {
    const cal = store.cals.get(r.i.ev.calendar);
    if (!cal) continue;
    const key = await (keys.get(cal.id) ?? keys.set(cal.id, idKey(cal.key)).get(cal.id)!);
    const id = await ringId(key, d.id, r.i.ev.id, r.i.orig, r.minutes, r.at);
    items.push({ id, at: r.at, exp: r.exp, box: await sealRing(pub, d.id, id, plainOf(r, cal.name)) });
  }
  await request("PUT", `/api/calendar/push/${d.id}/list`, { seq, rev: d.rev, start: d.start, until, items }, { background: true });
}

let running = false;
/** Makes the lists the server asked for in the last sync. Whatever goes wrong here: the next sync asks again. */
export async function sendLists(store: CalStore): Promise<void> {
  if (running || !store.pub) return;
  running = true;
  try {
    for (let w = store.wanted; w; w = store.wanted) {
      store.wanted = null;
      for (const d of w.devices) {
        await new Promise((r) => setTimeout(r));         // working out the times takes a moment: let the page draw in between
        try { await send(store, w, d); } catch (e) {
          // not for this key, or another device was quicker: the others still get theirs
          if (e instanceof ApiError && (e.status === 0 || e.status === 401)) return;
        }
      }
    }
  } finally { running = false; }
}
