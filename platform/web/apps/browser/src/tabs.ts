/**
 * Open tabs: which ones are open here, which were closed here on purpose, and which tabs of the other devices to open when
 * the browser starts. Pure functions on stored state (the background script can be stopped at any time).
 *
 * Every tab carries `o`, the moment somebody went to that address. A tab opened by the sync keeps the `o` of the other
 * device. Closed here later than `o` = never opened here again, unless somebody goes to that address anew.
 */
import type { DeviceTabs, OpenTab } from "./wx";

/** id = tab in the running browser (none = from the last session), u = address the other devices get, r = where the page
 * led by itself (sign-in, redirect), b = opened by the sync and not used yet. */
export interface Entry { id?: number; u: string; o: number; r?: string; b?: 1 }
/** left = addresses closed or left here, with the moment. at = last change made here. seen = numbers of all tabs at the last look. */
export interface Own { list: Entry[]; left: Record<string, number>; at: number; seen?: number[] }
export interface Now { id: number; url: string; title: string; active: boolean; pinned: boolean }
/** What the browser did at its start. resume = it brought back the last session. */
export interface Start { resume: boolean; active?: number; at: number }

export const emptyOwn = (): Own => ({ list: [], left: {}, at: 0 });
const KEEP_LEFT = 400;
const LEFT_FOR = 60 * 86_400_000;
export const MONTH = 30 * 86_400_000;
export const MAX_OPEN = 30;

/** One spelling per address; a plain "#chapter" is the same page, "#/route" is not. */
export function key(u: string): string {
  try { const x = new URL(u); if (!/^#[/!]/.test(x.hash)) x.hash = ""; return x.href; } catch { return u; }
}
const shown = (e: Entry) => key(e.r ?? e.u);

function leave(own: Own, e: Entry, now: number) {
  for (const u of [e.u, e.r]) if (u) own.left[key(u)] = now;
  own.at = now;
  const all = Object.entries(own.left);
  if (all.length > KEEP_LEFT + 50) own.left = Object.fromEntries(all.filter(([, t]) => now - t < LEFT_FOR).sort((a, b) => b[1] - a[1]).slice(0, KEEP_LEFT));
}

/** The browser was started: numbers of tabs from the last session mean nothing any more. */
export const forgetIds = (own: Own) => { for (const e of own.list) delete e.id; };

/** A known tab went to another address. */
export function went(own: Own, id: number, url: string, active: boolean, now: number) {
  const e = own.list.find((x) => x.id === id);
  if (!e || shown(e) === key(url)) return;
  if (!active && e.b) { e.r = url; return; }              // nobody was there: the page led on by itself
  if (active) { leave(own, e, now); e.o = now; }
  e.u = url; delete e.r; delete e.b;
}
/** A tab was closed. Together with its window it stays in the list: that may be the end of the session. */
export function closed(own: Own, id: number, withWindow: boolean, now: number) {
  const i = own.list.findIndex((x) => x.id === id);
  if (i < 0 || withWindow) return;
  leave(own, own.list[i], now);
  own.list.splice(i, 1);
}
/** Brings the list in line with the tabs that are really open. first = first look after the start of the browser.
 * Not to be called without any window: then the last state stays. Returns true when the browser brought back the last session. */
export function look(own: Own, tabs: Now[], first: boolean, now: number): boolean {
  const old = own.list, used = new Set<Entry>();
  const pick = (ok: (e: Entry) => boolean) => { const e = old.find((x) => !used.has(x) && ok(x)); if (e) used.add(e); return e; };
  const byId = tabs.map((t) => pick((e) => e.id === t.id && shown(e) === key(t.url)));
  let back = 0;
  own.list = tabs.map((t, i) => {
    let e = byId[i];
    if (!e) { e = pick((x) => (x.id === undefined || !tabs.some((o) => o.id === x.id)) && (shown(x) === key(t.url) || key(x.u) === key(t.url))); if (e && first && !t.pinned) back++; }
    if (e) return { ...e, id: t.id };
    const same = old.find((x) => x.id === t.id);          // moved on without telling
    if (same?.b && !t.active && !used.has(same)) { used.add(same); return { ...same, r: t.url }; }
    own.at = now;
    return { id: t.id, u: t.url, o: now };
  });
  const gone = old.filter((e) => !used.has(e));
  if (!first) for (const e of gone) leave(own, e, now);   // its window was closed, others are still open
  return first && back > 0 && back * 2 >= old.length;
}

/** What the other devices get to see. */
export function told(own: Own, tabs: Now[], max: number): { tabs: OpenTab[]; a?: number } {
  const byId = new Map(own.list.map((e) => [e.id, e]));
  const list = tabs.filter((t) => byId.has(t.id)).slice(0, max);
  const a = list.findIndex((t) => t.active);
  return { tabs: list.map((t) => { const e = byId.get(t.id)!; return { u: e.u, t: t.title.slice(0, 200), o: e.o }; }), ...(a < 0 ? {} : { a }) };
}

const devices = (others: Record<string, DeviceTabs>, now: number) => Object.values(others).filter((d) => now - d.at < MONTH).sort((a, b) => b.at - a.at);

/** Tabs of the other devices that are missing here, most recently used device first. */
export function missing(own: Own, others: Record<string, DeviceTabs>, now: number, max = MAX_OPEN): OpenTab[] {
  const here = new Set(own.list.flatMap((e) => [key(e.u), shown(e)]));
  const out: OpenTab[] = [];
  for (const d of devices(others, now)) for (const t of d.tabs) {
    const k = key(t.u);
    if (here.has(k) || !/^https?:/i.test(t.u) || (own.left[k] ?? -1) >= (t.o ?? 0)) continue;
    here.add(k); out.push(t);
  }
  return out.slice(0, max);
}
/** The page the person looked at last, when that was on another device (since = last change made here). */
export function lastSeen(others: Record<string, DeviceTabs>, since: number, now: number): string | undefined {
  const d = devices(others, now)[0];
  return d && d.at > since && d.a !== undefined ? d.tabs[d.a]?.u : undefined;
}
