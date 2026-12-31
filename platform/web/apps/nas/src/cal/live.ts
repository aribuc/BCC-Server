/**
 * The calendars of the signed-in person for the whole site: one store that stays in memory while one looks at files or photos, the lists
 * of reminders for closed devices, and the reminders of this device. The calendar page uses it, and App.tsx some seconds after the
 * site was opened, so the reminders stay up to date although somebody only looks at files.
 */
import { idbGet } from "../e2e/idb";
import * as session from "../e2e/session";
import * as push from "./push";
import { sendLists } from "./remind";
import { CalStore } from "./store";

export function pref(k: string, d: string): string { try { return localStorage.getItem(k) ?? d; } catch { return d; } }
export function setPref(k: string, v: string) { try { localStorage.setItem(k, v); } catch { /* memory only */ } }
/** Calendars switched off in the sidebar of this browser; they do not ring here either. */
export const hiddenHere = () => pref("bcc-cal-hidden", "").split(",").filter(Boolean);

let shared: CalStore | null = null;
/** null: this browser has no key (yet). */
export function calStore(): CalStore | null {
  const k = session.currentKeys();
  if (!k?.priv) return null;
  if (shared?.priv !== k.priv) { shared = new CalStore(k.priv, k.pubRaw); looked = 0; }
  return shared;
}
export function who(): push.Who | null {
  const k = session.currentKeys(), pub = k?.pubRaw;
  return k?.priv && pub ? { me: k.me, priv: k.priv, pub } : null;
}

/** What changed since the last time; the lists of reminders follow by themselves. */
export async function refresh(store: CalStore): Promise<void> {
  await store.sync();
  void sendLists(store);
}

const EVERY = 6 * 3600_000;
let looked = 0;
/** Are the reminders of this device still in order? Now and then, or at once (`now`) when something was changed here. */
export async function lookAfter(now = false): Promise<void> {
  const store = calStore(), me = who();
  if (!store || !me || (!now && Date.now() - looked < EVERY) || !(await idbGet(session.RINGING))) return;
  looked = Date.now();
  try { await push.check(me, hiddenHere()); await refresh(store); } catch { looked = 0; /* no connection: next time */ }
}
