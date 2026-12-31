/**
 * The calendars of the person, decrypted only here in the browser (same format as the calendar app):
 * calendar key = ECIES-wrapped for the person's BCC key ("bcc-cal-wrap-v1", aad ck:<cal>), meta and events AES-GCM.
 * The server only sees encrypted blocks.
 */
import { ApiError, get, request } from "@ui/api";
import * as c from "../e2e/crypto";
import type { Cal, Ev } from "./model";
import { evFromJson, evToJson } from "./model";
import type { Wanted } from "./remind";
import type { Change } from "./series";

export const INFO_CAL = "bcc-cal-wrap-v1";

interface CalOut { id: string; owner: string; blob: string; seq: number; role: string; key: string; members: { user: string; role: string }[] }
/** `moved`: the event went to a calendar this person does not see. */
interface EvOut { id: string; calendar: string; blob: string; seq: number; by: string; deleted: boolean; moved?: boolean }
interface SyncOut { reset: boolean; cursor: number; calendars: CalOut[]; events: EvOut[]; push?: Wanted }

export async function openCalendar(priv: CryptoKey, o: CalOut): Promise<Cal> {
  const key = await c.eciesUnwrap(priv, o.key, INFO_CAL, `ck:${o.id}`);
  const meta = JSON.parse(c.fromUtf8(await c.open(key, o.blob, `cal:${o.id}`))) as { name?: string; color?: number; family?: boolean };
  return { id: o.id, owner: o.owner, role: o.role, name: meta.name || "Kalender", color: typeof meta.color === "number" ? meta.color : (0xff039be5 | 0),
    family: meta.family === true, members: o.members, key };
}

export async function openEvent(cal: Cal, o: EvOut): Promise<Ev> {
  const plain = c.fromUtf8(await c.open(cal.key, o.blob, `ev:${o.calendar}:${o.id}`));
  return evFromJson(o.id, o.calendar, plain, o.seq, o.by, o.deleted);
}

export const sealEvent = async (cal: Cal, e: Ev) => c.seal(cal.key, c.utf8(evToJson(e)), `ev:${cal.id}:${e.id}`);

export class CalStore {
  cals = new Map<string, Cal>();
  events = new Map<string, Ev>();
  /** events that could not be decrypted (e.g. key missing) - counted, never shown */
  broken = 0;
  me = "";
  /** devices that need a new list of reminders (remind.ts), as the last sync said */
  wanted: Wanted | null = null;
  private cursor = 0;
  private running: Promise<void> | null = null;
  private next: Promise<void> | null = null;

  constructor(readonly priv: CryptoKey, readonly pub: c.Bytes | null = null) {}

  /** The server's number for the state these events have. */
  get state() { return this.cursor; }

  /** One at a time: answers that overtake each other would bring back an older state. Who asks during a run gets the one after it. */
  sync(): Promise<void> {
    if (!this.running) return (this.running = this.pull().finally(() => { this.running = null; }));
    return (this.next ??= this.running.catch(() => {}).then(() => { this.next = null; return this.sync(); }));
  }

  private async pull(): Promise<void> {
    if (!this.me) this.me = (await get<{ user: string }>("/api/calendar/me")).user;
    let r = await get<SyncOut>(`/api/calendar/sync?since=${this.cursor}`, { background: true });
    if (r.reset) { this.events.clear(); this.cursor = 0; r = await get<SyncOut>("/api/calendar/sync?since=0", { background: true }); }
    const cals = new Map<string, Cal>();
    for (const o of r.calendars) {
      try { cals.set(o.id, await openCalendar(this.priv, o)); } catch { /* not for this key */ }
    }
    this.cals = cals;
    for (const o of r.events) {
      const cal = cals.get(o.calendar);
      if (!cal) continue;
      let e: Ev | null = null;
      if (!o.moved) { try { e = await openEvent(cal, o); } catch { this.broken++; continue; } }
      if ((this.events.get(o.id)?.seq ?? 0) > o.seq) continue;      // changed here while the answer was on its way
      if (e) this.events.set(o.id, e); else this.events.delete(o.id);
    }
    for (const [id, e] of this.events) if (!cals.has(e.calendar)) this.events.delete(id);
    this.cursor = r.cursor;
    this.wanted = r.push ?? null;
  }

  list(): Ev[] { return [...this.events.values()]; }

  /** Write changes (from series.save/remove). A change someone else made in between -> sync and tell. */
  async apply(changes: Change[]): Promise<void> {
    const now = Date.now();
    for (const ch of changes) {
      if ("del" in ch) {
        if (!this.events.has(ch.del.id)) continue;
        const r = await request<{ seq: number }>("DELETE", `/api/calendar/events/${ch.del.id}`);
        this.events.set(ch.del.id, { ...ch.del, deleted: true, seq: r.seq });
        continue;
      }
      const e = ch.put;
      const cal = this.cals.get(e.calendar);
      if (!cal) throw new ApiError(404, "Kalender nicht gefunden.");
      const old = this.events.get(e.id);
      const ev: Ev = { ...e, created: e.created || now, updated: now };
      try {
        const r = await request<{ seq: number }>("PUT", `/api/calendar/events/${e.id}`,
          { calendar: cal.id, blob: await sealEvent(cal, ev), base: old && !old.deleted ? old.seq : null });
        this.events.set(e.id, { ...ev, seq: r.seq, by: this.me, deleted: false });
      } catch (err) {
        if (err instanceof ApiError && err.status === 409) {
          await this.sync();
          throw new ApiError(409, "Der Termin wurde inzwischen auf einem anderen Gerät geändert. Die neue Fassung ist jetzt da – bitte nochmal ändern.");
        }
        throw err;
      }
    }
  }
}
