/** One sync run: read the server's feed, bring in what is new, send what changed here. Nothing is kept in memory between
 * runs - browsers stop the background script at any time. */
import { ApiError, get, post } from "./api";
import { emptyState, syncBookmarks } from "./bookmarks";
import type { Change, Out, Rec } from "./bookmarks";
import { b64, random } from "../../nas/src/e2e/crypto";
import { mine, openOthers, passOver } from "./open";
import { Sealer, visits } from "./store";
import type { Visit } from "./store";
import { BrowserTree } from "./tree";
import { load, save, settings, webAddress, wx } from "./wx";
import type { DeviceTabs, Status } from "./wx";

const DAY = 86_400_000;
const KEEP = 90 * DAY;                                   // like the server and Chromium
const FIRST_VISITS = 20_000;
const TAKE: Record<string, number> = { b: 60_000, h: 15_000, t: 1_000_000 };   // longest sealed record (server: MAX_BLOB)

interface Item { id: string; blob: string | null; seq: number }
interface Page { epoch: string; items: Item[]; seq: number; more: boolean; /** an old copy of the extension is still installed here */ old?: boolean }
interface VisitRec { u: string; t: string; v: number }

/** The data on the server was deleted (by another device): do not fill it up again without asking. */
export class Wiped extends Error {}

async function inGroups<A, B>(list: A[], fn: (a: A) => Promise<B>, size = 100): Promise<B[]> {
  const out: B[] = [];
  for (let i = 0; i < list.length; i += size) out.push(...await Promise.all(list.slice(i, i + size).map(fn)));
  return out;
}

export async function syncAll(): Promise<Status> {
  const st = await load("login", "feed", "bookmarks", "roots", "tabs", "sentTabs", "visits");
  const on = await settings();
  const box = await Sealer.load();
  if (!st.login || !box) return { need: "login" };
  const me = `t:${st.login.device}`;
  let feed = st.feed ?? { epoch: "", seq: 0 };
  let marks = st.bookmarks ?? emptyState();
  const tabs: Record<string, DeviceTabs> = feed.seq && !feed.all ? { ...st.tabs } : {};
  let changes: Change[] = [], old = false, took = false;

  // ---------------------------------------------------------------- reading
  const open = async <T>(i: Item): Promise<T | null> => { try { return await box.open<T>(i.id, i.blob!); } catch { return null; } };   // not from my devices: leave it alone
  async function pull() {
    for (;;) {
      const p = await get<Page>(`/api/browser/changes?since=${feed.seq}${feed.all ? "&deleted=1" : ""}&v=${wx.runtime.getManifest().version}`);
      if (p.old) { old = true; took ||= !feed.seq; }
      if (feed.epoch && p.epoch !== feed.epoch) throw new Wiped();
      if (p.seq < feed.seq) {                // the server is older than what I know (restored): compare everything again
        feed = { epoch: p.epoch, seq: 0 };
        marks = emptyState();
        changes = [];
        continue;
      }
      const seen: Visit[] = [], away: string[] = [];
      for (const { i, v } of await inGroups(p.items, async (i) => ({ i, v: i.blob === null ? null : await open<unknown>(i) }))) {
        if (i.blob !== null && v === null) continue;
        if (i.id[0] === "b") { if (on.bookmarks) changes.push({ id: i.id.slice(2), rec: v as Rec | null, seq: i.seq }); }
        else if (i.id[0] === "t") { if (i.id !== me) { if (v) tabs[i.id.slice(2)] = v as DeviceTabs; else delete tabs[i.id.slice(2)]; } }
        else if (on.history) { if (v) { const r = v as VisitRec; seen.push({ id: i.id, u: r.u, t: r.t, v: r.v, m: r.v }); } else away.push(i.id); }
      }
      await visitsIn(seen, away);
      feed = { epoch: p.epoch, seq: p.seq };              // after the first page the server sends deleted records anyway
      if (!p.more) return;
    }
  }

  // ---------------------------------------------------------------- writing
  /** My own writes come back in the feed; when nobody else wrote in between, there is no need to read them. */
  const passed = (seqs: number[]) => { for (const s of seqs.sort((a, b) => a - b)) if (s === feed.seq + 1) feed.seq = s; };
  async function push(items: { id: string; value: unknown; base?: number }[]): Promise<Map<string, number>> {
    const done = new Map<string, number>();
    const seqs: number[] = [];
    for (let i = 0; i < items.length;) {
      const part: { id: string; blob: string | null; base?: number }[] = [];
      for (let size = 0; i < items.length && part.length < 500 && size < 4_000_000; i++) {
        const { id, value, base } = items[i];
        const blob = value === null ? null : await box!.seal(id, value);
        if (blob && blob.length > TAKE[id[0]]) { done.set(id, base ?? 0); continue; }     // e.g. a huge script as bookmark: stays here
        size += blob?.length ?? 0;
        part.push({ id, blob, ...(base === undefined ? {} : { base }) });
      }
      if (!part.length) continue;
      const r = await post<{ done: { id: string; seq: number }[] }>("/api/browser/push", { epoch: feed.epoch, items: part })
        .catch((e) => { throw e instanceof ApiError && e.status === 409 ? new Wiped() : e; });
      for (const d of r.done) { done.set(d.id, d.seq); seqs.push(d.seq); }
    }
    passed(seqs);
    return done;
  }

  // ---------------------------------------------------------------- history
  async function visitsIn(list: Visit[], away: string[]) {
    if (!list.length && !away.length) return;
    const old = await visits.many([...list.map((v) => v.id), ...away]);
    const news = list.filter((v) => v.v > (old.get(v.id)?.v ?? 0) && v.v > Date.now() - KEEP && webAddress(v.u));
    await visits.del(away);
    for (const id of away) { const v = old.get(id); if (v && !v.gone) try { await wx.history.deleteUrl({ url: v.u }); } catch { /* not there */ } }
    // one after the other in small groups: a stopped run continues where it was
    for (let i = 0; i < news.length; i += 200) {
      const part = news.slice(i, i + 200);
      for (const v of part) {
        v.m = Math.max(v.v, old.get(v.id)?.m ?? 0);
        try {
          if (FIREFOX) await wx.history.addUrl({ url: v.u, title: v.t || undefined, visitTime: v.v });
          // Chromium always writes "now": only what is from today, the rest is in the extension's own history page
          else if (Date.now() - v.v < DAY) { await wx.history.addUrl({ url: v.u }); v.m = Date.now() + 1000; }
        } catch { /* an address this browser does not take */ }
      }
      await visits.put(part);
    }
  }
  async function visitsOut() {
    const gone = await visits.gone();
    if (gone.length) { await push(gone.map((v) => ({ id: v.id, value: null }))); await visits.del(gone.map((v) => v.id)); }
    const now = Date.now();
    const found = (await wx.history.search({ text: "", startTime: st.visits ? st.visits - 60_000 : now - KEEP, maxResults: FIRST_VISITS }))
      .filter((h) => webAddress(h.url) && h.lastVisitTime);
    const list = await inGroups(found, async (h): Promise<Visit> => { const v = Math.round(h.lastVisitTime!); return { id: await box!.visitId(h.url!), u: h.url!, t: (h.title ?? "").slice(0, 300), v, m: v }; });
    const known = await visits.many(list.map((v) => v.id));
    const news = list.filter((v) => v.v > (known.get(v.id)?.m ?? 0));
    for (let i = 0; i < news.length; i += 500) {
      const part = news.slice(i, i + 500);
      await push(part.map((v) => ({ id: v.id, value: { u: v.u, t: v.t, v: v.v } satisfies VisitRec })));
      await visits.put(part);
    }
    st.visits = now;
    await visits.prune(now - KEEP);
  }

  // ---------------------------------------------------------------- open tabs
  async function tabsOut() {
    const list = await mine();
    if (!list) return;
    const sum = JSON.stringify([on.name, list]);
    if (st.sentTabs?.sum === sum && Date.now() - st.sentTabs.at < DAY) return;
    await push([{ id: me, value: { n: on.name, at: Date.now(), ...list } satisfies DeviceTabs }]);
    st.sentTabs = { sum, at: Date.now() };
  }

  // ---------------------------------------------------------------- all together
  let held = 0;
  await pull();
  if (on.bookmarks) {
    const roots = { ...st.roots };
    let first = true;
    const r = await syncBookmarks(new BrowserTree(roots), marks, {
      pull: async () => { if (!first) await pull(); first = false; const c = changes; changes = []; return newest(c); },
      push: async (list: Out[]) => {
        const done = await push(list.map((o) => ({ id: `b:${o.id}`, value: o.rec, base: o.base })));
        return new Map([...done].map(([id, seq]) => [id.slice(2), seq]));
      },
    }, () => b64(random(12)));
    held = r.held;
    st.roots = roots;
  }
  if (took) await passOver(tabs);
  await save({ feed, bookmarks: marks, roots: st.roots ?? {}, tabs, old });
  await openOthers(tabs, on.tabs && on.open);
  if (on.tabs) await tabsOut();
  if (on.history) await visitsOut();
  await save({ feed, sentTabs: st.sentTabs, visits: st.visits });
  const n = Object.values(marks.shadow).filter((s) => s.k === "u").length;
  return { last: Date.now(), ...(on.bookmarks ? { marks: n } : {}), ...(held ? { need: "hold" as const, held } : {}) };
}

/** Only the last state of each record. */
const newest = (list: Change[]) => [...new Map(list.map((c) => [c.id, c])).values()];
