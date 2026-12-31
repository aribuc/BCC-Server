/**
 * Two-way bookmark sync. No browser events are needed: every run compares the bookmarks as they are now with the state
 * of the last sync (`shadow`), so nothing is lost when the browser stops the extension in between.
 *
 * One record per bookmark or folder: random id, id of its folder, order key, name, address. Both sides changed the same
 * record: this device wins (its change is newer than what it last saw); a change beats a deletion. Bookmarks both
 * devices already had (same folder, address and name) are joined instead of doubled.
 */
import { rising, spread } from "./order";

export type Kind = "u" | "f" | "s";                        // address, folder, separator (Firefox)
export interface Rec { p: string; o: string; k: Kind; n: string; u?: string }
/** `l` = id in this browser (null = it cannot hold it, e.g. separators in Chromium), `ln`/`lu` = name and address as the
 * browser shows them (it may tidy up addresses), `s` = number of the server's record (0 = not there yet), `back` = to be
 * created here again. */
export interface Shadow extends Rec { l: string | null; ln: string; lu?: string; s: number; back?: boolean }

export const ROOTS = ["toolbar", "menu", "other", "mobile"] as const;
export type Root = (typeof ROOTS)[number];
const isRoot = (id: string): id is Root => (ROOTS as readonly string[]).includes(id);

export interface LocalNode { id: string; parent: string; kind: Kind; title: string; url?: string }

/** The bookmarks of this browser. Children are listed in their order, parents before children. */
export interface Tree {
  read(): Promise<{ roots: Partial<Record<Root, string>>; nodes: LocalNode[] }>;
  /** Folder that stands for a root this browser does not have (e.g. Firefox' bookmarks menu). */
  makeRoot(r: Root): Promise<string>;
  /** Appends to the folder; null = this browser cannot store it. */
  create(parent: string, kind: Kind, title: string, url?: string): Promise<LocalNode | null>;
  update(id: string, kind: Kind, title: string, url?: string): Promise<LocalNode>;
  move(id: string, parent: string, index?: number): Promise<void>;
  remove(id: string): Promise<void>;
}

export interface Change { id: string; rec: Rec | null; seq: number }
export interface Out { id: string; rec: Rec | null; base: number }
export interface Remote {
  /** Changes since the last call, newest state per record. */
  pull(): Promise<Change[]>;
  /** Returns the new numbers; ids missing in it met a newer record on the server. */
  push(items: Out[]): Promise<Map<string, number>>;
}

export interface State { shadow: Record<string, Shadow>; /** deletions waiting for the person's OK */ hold?: string[]; allow?: boolean }
export const emptyState = (): State => ({ shadow: {} });

/** More than this at once is rather a broken or new profile than somebody tidying up: ask first. */
export const tooMany = (gone: number, all: number) => gone > Math.max(15, all * 0.3);

/** One spelling per address (https://x.de = https://x.de/). */
const plain = (u?: string) => { if (u === undefined) return ""; try { return new URL(u).href; } catch { return u; } };
const same = (a: Rec, b: Rec) => a.p === b.p && a.o === b.o && a.k === b.k && a.n === b.n && a.u === b.u;
const rec = (s: Rec): Rec => ({ p: s.p, o: s.o, k: s.k, n: s.n, ...(s.u !== undefined ? { u: s.u } : {}) });

export interface Result { applied: number; sent: number; held: number }

export async function syncBookmarks(tree: Tree, st: State, remote: Remote, newId: () => string): Promise<Result> {
  const out: Result = { applied: 0, sent: 0, held: 0 };
  for (let round = 0; round < 5; round++) {
    const incoming = new Map((await remote.pull()).map((c) => [c.id, c]));
    const shown = new Map<string, LocalNode>();
    const local = await diff(tree, st, newId, shown);
    out.applied += await apply(tree, st, incoming, local);

    const gone = [...local].filter(([, r]) => r === null).map(([id]) => id);
    const all = Object.values(st.shadow).filter((s) => s.l !== null).length;
    if (gone.length && !st.allow && tooMany(gone.length, all)) {
      st.hold = gone;
      gone.forEach((id) => local.delete(id));
      out.held = gone.length;
    } else { delete st.hold; delete st.allow; }           // the OK counts for this time only

    // folders first, so that another device never sees a bookmark without its folder
    const items: Out[] = [...local].map(([id, r]) => ({ id, rec: r, base: st.shadow[id]?.s ?? 0 }))
      .sort((a, b) => Number(b.rec?.k === "f") - Number(a.rec?.k === "f"));
    if (!items.length) return out;
    const done = await remote.push(items);
    for (const i of items) {
      const seq = done.get(i.id);
      if (seq === undefined) continue;
      out.sent++;
      if (!i.rec) { delete st.shadow[i.id]; continue; }
      const n = shown.get(i.id);
      Object.assign(st.shadow[i.id], i.rec, { s: seq }, n ? { ln: n.title, lu: n.url } : {});
    }
    if (done.size === items.length) return out;             // else: somebody was faster, merge and try again
  }
  return out;
}

/** The person said no: put back what is missing here. */
export function restoreHeld(st: State) {
  for (const id of st.hold ?? []) { const s = st.shadow[id]; if (s) { s.l = null; s.back = true; } }
  delete st.hold;
}

/** What changed in this browser since the last sync. New entries get their id (and a shadow with number 0) here; `shown` =
 * how the browser spells the changed ones (goes into the shadow once the server has them). */
async function diff(tree: Tree, st: State, newId: () => string, shown: Map<string, LocalNode>): Promise<Map<string, Rec | null>> {
  const { roots, nodes } = await tree.read();
  const changed = new Map<string, Rec | null>();
  const idOf = new Map<string, string>();
  for (const r of ROOTS) if (roots[r]) idOf.set(roots[r]!, r);
  for (const [id, s] of Object.entries(st.shadow)) if (s.l !== null) idOf.set(s.l, id);

  const children = new Map<string, LocalNode[]>();
  for (const n of nodes) { const l = children.get(n.parent); if (l) l.push(n); else children.set(n.parent, [n]); }
  const present = new Set<string>();
  const queue = [...Object.values(roots)].filter((x): x is string => !!x);
  while (queue.length) {
    const folder = queue.shift()!, p = idOf.get(folder)!;
    const list = children.get(folder) ?? [];
    // entries that kept their folder and their order keep their key
    const keys = list.map((n) => { const s = idOf.has(n.id) ? st.shadow[idOf.get(n.id)!] : undefined; return s && s.p === p ? s.o : null; });
    const keep = rising(keys);
    const order: string[] = [];
    for (let i = 0; i < list.length;) {
      if (keep.has(i)) { order[i] = keys[i]!; i++; continue; }
      let j = i;
      while (j < list.length && !keep.has(j)) j++;
      spread(j - i, i ? order[i - 1] : null, j < list.length ? keys[j] : null).forEach((o, k) => { order[i + k] = o; });
      i = j;
    }
    list.forEach((n, i) => {
      let id = idOf.get(n.id);
      const old = id ? st.shadow[id] : undefined;
      if (!id) { id = newId(); idOf.set(n.id, id); }
      present.add(id);
      // the browser's own spelling of what we wrote is not a change
      const now: Rec = { p, o: order[i], k: n.kind, n: old && old.ln === n.title ? old.n : n.title };
      const u = old && old.lu === n.url ? old.u : n.url;
      if (u !== undefined) now.u = u;
      if (!old) { st.shadow[id] = { ...now, l: n.id, ln: n.title, lu: n.url, s: 0 }; changed.set(id, now); }
      else if (!same(old, now) || old.s === 0) { changed.set(id, now); shown.set(id, n); }
      if (n.kind === "f") queue.push(n.id);
    });
  }
  for (const [id, s] of Object.entries(st.shadow)) if (s.l !== null && !present.has(id)) changed.set(id, null);
  return changed;
}

async function apply(tree: Tree, st: State, incoming: Map<string, Change>, local: Map<string, Rec | null>): Promise<number> {
  const todo = new Map<string, Rec>();
  const gone: string[] = [];
  for (const [id, c] of incoming) {
    const s = st.shadow[id];
    if (s && c.seq <= s.s) continue;                          // my own change coming back
    const mine = local.get(id);
    if (c.rec === null) {
      if (!s) continue;
      if (mine) { s.s = c.seq; continue; }                    // changed here, deleted there: keep it
      local.delete(id);
      gone.push(id);
    } else if (mine) {
      s!.s = c.seq;                                           // both changed it: mine is the newer one
    } else {
      if (mine === null) { s!.l = null; local.delete(id); }   // deleted here, changed there: bring it back
      todo.set(id, c.rec);
    }
  }
  for (const [id, s] of Object.entries(st.shadow)) if (s.back && !todo.has(id)) todo.set(id, rec(s));      // restoreHeld
  // something new for a folder that was deleted here: the folder comes back with it
  for (const [, r] of todo) for (let p = r.p; local.get(p) === null && local.has(p); p = st.shadow[p].p) {
    local.delete(p);
    st.shadow[p].l = null;
    if (!todo.has(p)) todo.set(p, rec(st.shadow[p]));
  }
  if (!todo.size && !gone.length) return 0;

  const roots = { ...(await tree.read()).roots };
  const localOf = async (p: string): Promise<{ id: string; l: string }> => {
    if (isRoot(p)) return { id: p, l: (roots[p] ??= await tree.makeRoot(p)) };
    const s = st.shadow[p];
    if (s?.l && s.k === "f" && !gone.includes(p)) return { id: p, l: s.l };
    return localOf("other");                                  // its folder is gone: do not lose the bookmark
  };
  /** New entries of this browser by folder, address and name (for joining). */
  const mineBy = new Map<string, string[]>();
  const where = (p: string, k: Kind, n: string, u?: string) => JSON.stringify([p, k, n, plain(u)]);
  for (const [id, r] of local) if (r && st.shadow[id].s === 0) {
    const key = where(r.p, r.k, r.n, r.u), l = mineBy.get(key);
    if (l) l.push(id); else mineBy.set(key, [id]);
  }

  const touched = new Set<string>();
  const busy = new Set<string>();
  let count = 0;
  const put = async (id: string, r: Rec): Promise<void> => {
    if (busy.has(id)) return;
    busy.add(id);
    const up = todo.get(r.p);
    if (up) await put(r.p, up);
    const old = st.shadow[id];
    const parent = await localOf(r.p);
    const seq = incoming.get(id)?.seq ?? old?.s ?? 0;
    const twin = old ? undefined : mineBy.get(where(r.p, r.k, r.n, r.u))?.shift();
    if (twin) {                                               // both devices had it already
      const t = st.shadow[twin];
      delete st.shadow[twin];
      local.delete(twin);
      st.shadow[id] = { ...r, l: t.l, ln: t.ln, lu: t.lu, s: seq };
      // what lies in a joined folder now belongs to the common folder
      for (const [k, x] of local) if (x && x.p === twin) {
        const key = where(twin, x.k, x.n, x.u), list = mineBy.get(key);
        x.p = id;
        if (st.shadow[k].s === 0) st.shadow[k].p = id;
        if (list) { mineBy.delete(key); mineBy.set(where(id, x.k, x.n, x.u), list); }
      }
      touched.add(parent.l);
      return;
    }
    count++;
    let node: LocalNode | null = null;
    try {
      if (old?.l) {
        if (old.p !== r.p) await tree.move(old.l, parent.l);
        node = old.n !== r.n || old.u !== r.u ? await tree.update(old.l, r.k, r.n, r.u) : { id: old.l, parent: parent.l, kind: r.k, title: old.ln, url: old.lu };
      } else node = await tree.create(parent.l, r.k, r.n, r.u);
    } catch { node = old?.l ? { id: old.l, parent: parent.l, kind: r.k, title: old.ln, url: old.lu } : null; }
    st.shadow[id] = { ...r, l: node?.id ?? null, ln: node?.title ?? r.n, lu: node?.url ?? r.u, s: seq };
    touched.add(parent.l);
  };
  // in the order of the folders: a first import then only appends
  for (const [id, r] of [...todo].sort((a, b) => (a[1].o < b[1].o ? -1 : a[1].o > b[1].o ? 1 : a[0] < b[0] ? -1 : 1))) await put(id, r);

  // deepest first; a folder that still holds something new stays and is sent again
  const nowAt = (id: string): Rec | undefined => { const m = local.get(id); return m === null ? undefined : m ?? st.shadow[id]; };
  const depth = (id: string): number => { let d = 0; for (let s = nowAt(id); s && d < 200; s = nowAt(s.p)) d++; return d; };
  // where the entries are now counts, not where they were at the last sync; a separator alone keeps no folder
  const inside = new Map<string, number>();
  const note = (id: string, n: number) => { const s = st.shadow[id], p = nowAt(id)?.p; if (p && s.l !== null && s.k !== "s") inside.set(p, (inside.get(p) ?? 0) + n); };
  if (gone.length) for (const id of Object.keys(st.shadow)) note(id, 1);
  for (const id of gone.sort((a, b) => depth(b) - depth(a))) {
    const s = st.shadow[id];
    if (inside.get(id)) { note(id, -1); s.s = incoming.get(id)!.seq; local.set(id, rec(s)); note(id, 1); continue; }     // stays, and with it the folder it is in
    if (s.l) { try { await tree.remove(s.l); } catch { /* already gone */ } count++; }
    note(id, -1);
    delete st.shadow[id];
  }
  await arrange(tree, st, touched, (id) => (local.get(id) ?? st.shadow[id]).o);
  return count;
}

/** Brings the touched folders into the common order (with what was just moved here). Only moves towards the front, that means the same in every browser. */
async function arrange(tree: Tree, st: State, folders: Set<string>, orderOf: (id: string) => string) {
  if (!folders.size) return;
  const { nodes } = await tree.read();
  const idOf = new Map<string, string>();
  for (const [id, s] of Object.entries(st.shadow)) if (s.l !== null) idOf.set(s.l, id);
  for (const f of folders) {
    const now = nodes.filter((n) => n.parent === f).map((n) => n.id);
    const want = [...now].sort((a, b) => byOrder(idOf.get(a), idOf.get(b), orderOf));
    for (let i = 0; i < want.length; i++) {
      if (now[i] === want[i]) continue;
      try { await tree.move(want[i], f, i); } catch { continue; }
      now.splice(now.indexOf(want[i]), 1);
      now.splice(i, 0, want[i]);
    }
  }
}

/** By key, same key (two devices at the same moment): by id. Unknown entries last. */
function byOrder(a: string | undefined, b: string | undefined, orderOf: (id: string) => string): number {
  if (!a || !b) return Number(!a) - Number(!b);
  const x = orderOf(a), y = orderOf(b);
  return x < y ? -1 : x > y ? 1 : a < b ? -1 : a > b ? 1 : 0;
}
