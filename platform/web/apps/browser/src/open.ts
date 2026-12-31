/** The tabs of this browser: follows them, and opens those of the other devices after the start (rules: tabs.ts). */
import { closed, emptyOwn, forgetIds, key, lastSeen, look, missing, told, went } from "./tabs";
import type { Now, Own, Start } from "./tabs";
import { drop, load, save, webAddress, wx } from "./wx";
import type { DeviceTabs, OpenTab } from "./wx";

const LATE = 15 * 60_000;             // the NAS was not there at the start: later than this nobody expects tabs to pop up
const MAX_TABS = 400;
const pause = (ms: number) => new Promise<void>((r) => setTimeout(r, ms));

/** One change of the stored list at a time. */
let tail: Promise<unknown> = Promise.resolve();
function locked<T>(fn: () => Promise<T>): Promise<T> { const p = tail.then(fn); tail = p.catch(() => undefined); return p; }

const front = (t: WxTab, w?: number) => t.active && (w === undefined || t.windowId === w);
async function open(): Promise<Now[]> {
  const [last] = await wx.tabs.query({ active: true, lastFocusedWindow: true });
  return (await wx.tabs.query({})).filter((t) => !t.incognito && t.id !== undefined).sort((a, b) => a.windowId - b.windowId || a.index - b.index)
    .map((t) => ({ id: t.id!, url: t.url || t.pendingUrl || "", title: t.title ?? "", active: front(t, last?.windowId), pinned: t.pinned }));
}
const web = (l: Now[]) => l.filter((t) => webAddress(t.url) && t.url.length <= 2000);

type Begin = Start & { since: number; /** already passed on */ told?: boolean };
/** First look after the start of the browser: did it bring back the last session? Waits until it is done with that.
 * The start is noticed twice, because not every browser reports it (onStartup): none of the old tabs is there any more. */
async function started(own: Own): Promise<void> {
  if ((await wx.storage.session.get("start")).start) return;
  let list: Now[] = [], calm = 0;
  for (let i = 0; i < 20 && calm < 3; i++) {
    await pause(400);
    const l = await open(), same = (x: Now[]) => x.map((t) => t.id + t.url).join();
    calm = l.length && same(l) === same(list) ? calm + 1 : 0;
    list = l;
  }
  const since = own.at, told = !!own.seen?.length && !list.some((t) => own.seen!.includes(t.id));
  forgetIds(own);
  const resume = look(own, web(list), true, Date.now());
  own.seen = list.map((t) => t.id);
  const start: Begin = { resume, active: list.find((t) => t.active)?.id, at: Date.now(), since, told };
  await save({ own, ...(told ? { start } : {}) });
  await wx.storage.session.set({ start });
}
const change = (fn: (own: Own) => void) => locked(async () => {
  const own = (await load("own")).own ?? emptyOwn();
  await started(own);
  const was = JSON.stringify(own);
  fn(own);
  if (JSON.stringify(own) !== was) await save({ own });
});

/** soon = asks for a sync in a moment. */
export function follow(soon: () => void) {
  wx.tabs.onUpdated.addListener((id, c, t) => {
    if (!c.url || t.incognito) return;
    const now = Date.now();
    void change((own) => went(own, id, c.url!, t.active, now)).then(soon);
  });
  wx.tabs.onRemoved.addListener((id, i) => { const now = Date.now(); void change((own) => closed(own, id, i.isWindowClosing, now)).then(() => { if (!i.isWindowClosing) soon(); }); });
  wx.tabs.onActivated.addListener(soon);
}
/** At the start of the browser: remember that the tabs of the other devices are to be opened (after the next reading). */

export async function begin() {
  await change(() => undefined);
  const { start } = await wx.storage.session.get("start") as { start: Begin };
  if (start.told) return;
  await wx.storage.session.set({ start: { ...start, told: true } });
  await save({ start });
}

/** The state for the other devices, null = no window open (the last state stays). */
export const mine = () => locked(async () => {
  const own = (await load("own")).own ?? emptyOwn();
  await started(own);
  const all = await open(), list = web(all);
  if (!all.length) return null;
  look(own, list, false, Date.now());
  own.seen = all.map((t) => t.id);
  await save({ own });
  return told(own, list, MAX_TABS);
});

/** This copy took the place of an old one: what the other devices have open was already offered there, and closed or left open. */
export const passOver = (others: Record<string, DeviceTabs>) => locked(async () => {
  const own = (await load("own")).own ?? emptyOwn(), now = Date.now();
  await started(own);
  look(own, web(await open()), false, now);
  for (const t of missing(own, others, now, Infinity)) own.left[key(t.u)] = now;
  await save({ own });
});

export async function openOthers(others: Record<string, DeviceTabs>, on: boolean) {
  const { start } = await load("start");
  if (!start) return;
  await drop("start");                                    // once per start, even when something goes wrong below
  if (!on || Date.now() - start.at > LATE) return;
  await locked(async () => {
    const own = (await load("own")).own ?? emptyOwn();
    const all = await open();
    if (!all.length) return;
    look(own, web(all), false, Date.now());
    const add = missing(own, others, Date.now());
    for (const t of add) {
      const id = await create(t);
      if (id !== undefined) { own.list.push({ id, u: t.u, o: t.o ?? 0, b: 1 }); await save({ own }); }
    }
    const last = start.resume ? lastSeen(others, start.since, Date.now()) : undefined;
    if (!last) return;
    const now = await open(), at = now.find((t) => t.active), to = own.list.find((e) => key(e.u) === key(last));
    if (to?.id !== undefined && at?.id === start.active) await wx.tabs.update(to.id, { active: true });      // unless the person is already somewhere else
  });
}
async function create(t: OpenTab): Promise<number | undefined> {
  try { return (await wx.tabs.create({ url: t.u, active: false, ...(FIREFOX ? { discarded: true, title: t.t || t.u } : {}) })).id; } catch { return undefined; }
}
