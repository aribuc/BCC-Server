/** Background script: when to sync, and what the pages ask for. */
import { ApiError, post, request } from "./api";
import { restoreHeld } from "./bookmarks";
import { idbDel } from "../../nas/src/e2e/idb";
import { begin, follow } from "./open";
import { forgetAll, Sealer, visits } from "./store";
import { syncAll, Wiped } from "./sync";
import { lookForUpdate } from "./update";
import { drop, load, save, settings, wx } from "./wx";
import type { Ask, Status } from "./wx";

const EVERY = 5;                    // minutes
const SOON = 4_000;                 // after a change to the bookmarks
const TABS = 10_000;                // after a change to the tabs

/** One thing at a time: runs and requests of the pages change the same stored state. */
let tail: Promise<unknown> = Promise.resolve();
function alone<T>(fn: () => Promise<T>): Promise<T> {
  const p = tail.then(fn);
  tail = p.catch(() => undefined);
  return p;
}

async function show(s: Status) {
  await save({ status: s });
  await wx.action.setBadgeText({ text: s.need ? "!" : "" });
  if (s.need) await wx.action.setBadgeBackgroundColor({ color: "#b3261e" });
}

async function once() {
  const { status, login } = await load("status", "login");
  if (!login || !(await Sealer.load())) return;         // not set up yet (or pairing right now)
  if (status?.need === "wiped" || status?.need === "login") return;     // waits for the person
  let next: Status;
  try { next = await syncAll(); }
  catch (e) {
    next = { last: status?.last };
    if (e instanceof Wiped) next.need = "wiped";
    else if (e instanceof ApiError && e.status === 401) next.need = "login";
    else { next.error = e instanceof Error ? e.message : String(e); if (!(e instanceof ApiError)) console.error("sync", e); }
  }
  await show(next);
  void lookForUpdate();
}

let waiting: Promise<void> | null = null;
/** Asked for during a run: one more run afterwards, no matter how often. */
export const sync = (): Promise<void> => waiting ??= alone(() => { waiting = null; return once(); });

let timer: ReturnType<typeof setTimeout> | undefined;
const soon = () => { clearTimeout(timer); timer = setTimeout(() => void sync(), SOON); };

wx.bookmarks.onCreated.addListener(soon);
wx.bookmarks.onRemoved.addListener(soon);
wx.bookmarks.onChanged.addListener(soon);
wx.bookmarks.onMoved.addListener(soon);
let tabTimer: ReturnType<typeof setTimeout> | undefined;
follow(() => { clearTimeout(tabTimer); tabTimer = setTimeout(() => void sync(), TABS); });
wx.runtime.onStartup.addListener(() => void begin().then(sync));
wx.runtime.onInstalled.addListener((d) => {
  void sync();
  void load("login").then(({ login }) => { if (d.reason === "install" && !login) void wx.runtime.openOptionsPage(); });
});
wx.alarms.onAlarm.addListener(() => void sync());
void wx.alarms.get("sync").then((a) => { if (!a) void wx.alarms.create("sync", { periodInMinutes: EVERY }); });

// Single addresses deleted here go everywhere. "Clear everything" stays a matter of this browser (some clear it at every exit).
wx.history.onVisitRemoved.addListener((d) => {
  if (d.allHistory || !d.urls?.length) return;
  void (async () => {
    const box = await Sealer.load();
    if (!box || !(await settings()).history) return;
    const known = await visits.many(await Promise.all(d.urls!.map((u) => box.visitId(u))));
    const old = Date.now() - 85 * 86_400_000;             // the browser itself drops old visits: not the person's wish
    const gone = [...known.values()].filter((v) => v.v > old);
    if (gone.length) { await visits.put(gone.map((v) => ({ ...v, gone: 1 as const }))); soon(); }
  })();
});

async function handle(m: Exclude<Ask, { do: "sync" }>): Promise<void> {
  switch (m.do) {
    case "settings": {
      const old = await settings(), { feed } = await load("feed");
      const on = (k: "bookmarks" | "history" | "tabs") => m.settings[k] && !old[k];
      await save({ settings: m.settings });
      if (feed && (on("bookmarks") || on("history"))) await save({ feed: { ...feed, seq: 0, all: true } });
      if (!m.settings.tabs && old.tabs) await dropTabs();
      return;
    }
    case "hold": {
      const { bookmarks: b } = await load("bookmarks");
      if (!b) return;
      if (m.remove) b.allow = true; else restoreHeld(b);
      return save({ bookmarks: b });
    }
    case "restart":
      await drop("feed", "bookmarks", "tabs", "sentTabs", "visits");
      return show({});
    case "wipe":
      await request("DELETE", "/api/browser");
      return leave();
    case "logout":
      try { await dropTabs(); } catch { /* NAS off: they disappear from the other devices after a month */ }
      return leave();
  }
}

async function dropTabs() {
  const { feed, login } = await load("feed", "login");
  if (feed && login) await post("/api/browser/push", { epoch: feed.epoch, items: [{ id: `t:${login.device}`, blob: null }] });
  await drop("sentTabs", "own");
}
async function leave() {
  const { login } = await load("login");
  try { await post("/api/browser/logout"); } catch { /* the session ends by itself */ }
  if (login) await idbDel(`mk:${login.user}`);            // still there when setting up stopped half-way: it opens all files
  await drop("login", "feed", "bookmarks", "roots", "tabs", "sentTabs", "own", "start", "visits", "old");
  await forgetAll();
  await show({});
}

wx.runtime.onMessage.addListener((m: Ask, _from, reply) => {
  (m.do === "sync" ? sync() : alone(() => handle(m)).then(sync)).then(() => reply({}), (e) => reply({ error: e instanceof Error ? e.message : String(e) }));
  return true;
});
