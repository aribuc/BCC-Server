// @ts-expect-error -- node types are not installed; the test runs in node
import assert from "node:assert/strict";
declare const process: { env: Record<string, string | undefined> };
import { emptyState, restoreHeld, syncBookmarks, tooMany } from "./bookmarks";
import type { Change, Kind, LocalNode, Out, Rec, Remote, Root, State, Tree } from "./bookmarks";
import { between, rising, spread } from "./order";

// ---------------------------------------------------------------- order keys
for (const [a, b] of [[null, null], [null, "1"], ["z", null], ["a", "b"], ["a", "a1"], ["V", "V5"], ["zz", null], [null, "01"]] as const) {
  const m = between(a, b);
  assert.ok((a === null || a < m) && (b === null || m < b), `${a} < ${m} < ${b}`);
}
const many = spread(5000, null, null);
assert.deepEqual([...many].sort(), many); assert.equal(new Set(many).size, 5000); assert.ok(Math.max(...many.map((k) => k.length)) <= 6);
let front = "V"; for (let i = 0; i < 300; i++) front = between(null, front);
assert.deepEqual([...rising(["a", "d", "b", "c", null, "e"])].sort(), [0, 2, 3, 5]);

// ---------------------------------------------------------------- a browser and a server in memory
class Fake implements Tree {
  nodes = new Map<string, LocalNode>(); kids = new Map<string, string[]>(); n = 0;
  roots: Partial<Record<Root, string>> = {};
  constructor(readonly name: string, roots: Root[], private separators: boolean, private tidy = false) { for (const r of roots) { this.roots[r] = r + "_"; this.kids.set(r + "_", []); } }
  async read() {
    const out: LocalNode[] = [];
    const walk = (p: string) => { for (const id of this.kids.get(p) ?? []) { if (Object.values(this.roots).includes(id)) continue; out.push({ ...this.nodes.get(id)! }); walk(id); } };
    for (const r of Object.values(this.roots)) walk(r!);
    return { roots: { ...this.roots }, nodes: out };
  }
  async makeRoot(r: Root) { const n = this.add("other_", "f", r); this.roots[r] = n.id; return n.id; }
  add(parent: string, kind: Kind, title: string, url?: string, index = 1e9): LocalNode {
    if (!this.kids.has(parent)) throw new Error("Can't find parent");
    const n: LocalNode = { id: `${this.name}${++this.n}`, parent, kind, title, ...(url !== undefined ? { url: this.tidy && !url.endsWith("/") ? url + "/" : url } : {}) };
    this.nodes.set(n.id, n); if (kind === "f") this.kids.set(n.id, []);
    this.kids.get(parent)!.splice(index, 0, n.id);
    return n;
  }
  async create(parent: string, kind: Kind, title: string, url?: string) { return kind === "s" && !this.separators ? null : { ...this.add(parent, kind, title, url) }; }
  async update(id: string, _k: Kind, title: string, url?: string) { const n = this.nodes.get(id)!; n.title = title; if (url !== undefined) n.url = this.tidy && !url.endsWith("/") ? url + "/" : url; return { ...n }; }
  async move(id: string, parent: string, index = 1e9) {
    const n = this.nodes.get(id); if (!n || !this.kids.has(parent)) throw new Error("gone");
    for (let p: string | undefined = parent; p; p = this.nodes.get(p)?.parent) if (p === id) throw new Error("into itself");
    const from = this.kids.get(n.parent)!; from.splice(from.indexOf(id), 1);
    this.kids.get(parent)!.splice(index, 0, id); n.parent = parent;
  }
  async remove(id: string) {
    const n = this.nodes.get(id); if (!n) throw new Error("gone");
    for (const k of [...(this.kids.get(id) ?? [])]) await this.remove(k);
    const l = this.kids.get(n.parent)!; l.splice(l.indexOf(id), 1); this.nodes.delete(id); this.kids.delete(id);
  }
  /** "folder/folder/title url" in order, without separators and with the plain address. */
  view(): string[] {
    const out: string[] = [];
    const walk = (p: string, path: string) => {
      for (const id of this.kids.get(p) ?? []) {
        const n = this.nodes.get(id)!;
        if (Object.values(this.roots).includes(id) || n.kind === "s") continue;
        out.push(`${path}${n.title}${n.url ? " " + n.url.replace(/\/$/, "") : "/"}`); if (n.kind === "f") walk(id, `${path}${n.title}/`);
      }
    };
    for (const r of ["toolbar", "menu", "other", "mobile"] as Root[]) if (this.roots[r]) walk(this.roots[r]!, r + ":");
    return out;
  }
}
class Server {
  items = new Map<string, { rec: Rec | null; seq: number }>(); seq = 0; writes = 0;
  /** Called before each push: another device can get in between. */
  before: (() => Promise<void>) | null = null;
  device(): Remote {
    let at = 0;
    return {
      pull: async () => { const out: Change[] = [...this.items].filter(([, i]) => i.seq > at).map(([id, i]) => ({ id, rec: i.rec && { ...i.rec }, seq: i.seq })); at = this.seq; return out; },
      push: async (list: Out[]) => {
        const b = this.before; this.before = null; if (b) await b();
        const done = new Map<string, number>();
        for (const o of list) { if ((this.items.get(o.id)?.seq ?? 0) !== o.base) continue; this.writes++; this.items.set(o.id, { rec: o.rec && { ...o.rec }, seq: ++this.seq }); done.set(o.id, this.seq); }
        return done;
      },
    };
  }
}
let ids = 0; const newId = () => `g${++ids}`;
class Device {
  st: State = emptyState(); remote: Remote;
  constructor(readonly t: Fake, srv: Server) { this.remote = srv.device(); }
  sync() { return syncBookmarks(this.t, this.st, this.remote, newId); }
  /** The extension was stopped before it could save. */
  copy() { return JSON.stringify(this.st); }
}
const CR: Root[] = ["toolbar", "other", "mobile"], FF: Root[] = ["toolbar", "menu", "other", "mobile"];

// ---------------------------------------------------------------- first sync: join, do not double
{
  const s = new Server(), a = new Device(new Fake("a", CR, false), s), b = new Device(new Fake("b", FF, true, true), s);
  const f = a.t.add("toolbar_", "f", "Schule"); a.t.add(f.id, "u", "Mathe", "https://m.de"); a.t.add("toolbar_", "u", "Nur A", "https://a.de");
  const g = b.t.add("toolbar_", "f", "Schule"); b.t.add(g.id, "u", "Mathe", "https://m.de"); b.t.add(g.id, "u", "Bio", "https://b.de");
  b.t.add("menu_", "u", "Menü", "https://menu.de"); b.t.add("menu_", "s", "", undefined);
  await a.sync(); await b.sync(); await a.sync(); await b.sync();
  assert.deepEqual(a.t.view(), b.t.view());
  assert.equal(a.t.view().filter((x) => x.includes("Schule/")).length, 2 + 1);
  assert.ok(a.t.view().includes("menu:Menü https://menu.de"));
  const w = s.writes; for (let i = 0; i < 3; i++) { await a.sync(); await b.sync(); }
  assert.equal(s.writes, w, "nothing changed, nothing sent (addresses spelled differently, separators)");
  // the separator survives on the browser that has none
  assert.equal(b.t.kids.get("menu_")!.length, 2);
}
// ---------------------------------------------------------------- one move = one record; order arrives
{
  const s = new Server(), a = new Device(new Fake("a", CR, false), s), b = new Device(new Fake("b", FF, true), s);
  for (let i = 0; i < 200; i++) a.t.add("toolbar_", "u", `T${i}`, `https://x${i}.de`);
  await a.sync(); await b.sync(); assert.deepEqual(a.t.view(), b.t.view());
  const w = s.writes, id = a.t.kids.get("toolbar_")![150];
  await a.t.move(id, "toolbar_", 0); await a.sync(); assert.equal(s.writes, w + 1);
  await b.sync(); assert.deepEqual(a.t.view(), b.t.view()); assert.ok(b.t.view()[0].startsWith("toolbar:T150"));
}
// ---------------------------------------------------------------- conflicts
{
  const s = new Server(), a = new Device(new Fake("a", CR, false), s), b = new Device(new Fake("b", FF, true), s);
  const f = a.t.add("other_", "f", "Reise"); const x = a.t.add(f.id, "u", "Zug", "https://zug.de"); const y = a.t.add(f.id, "u", "Bus", "https://bus.de");
  await a.sync(); await b.sync();
  const bf = b.t.kids.get("other_")![0]; const [bx] = b.t.kids.get(bf)!;
  // deleted here, renamed there -> the rename wins; new bookmark in a folder deleted elsewhere -> the folder comes back
  await a.t.remove(x.id); await b.t.update(bx, "u", "Zug neu", "https://zug.de");
  await b.sync(); await a.sync(); await b.sync();
  assert.deepEqual(a.t.view(), b.t.view()); assert.ok(a.t.view().some((v) => v.includes("Zug neu")));
  await a.t.remove(f.id); b.t.add(bf, "u", "Schiff", "https://s.de");
  await b.sync(); await a.sync(); await b.sync(); await a.sync();
  assert.deepEqual(a.t.view(), b.t.view()); assert.ok(a.t.view().some((v) => v.includes("Reise/Schiff")), a.t.view().join("\n"));
  // the other way round: the deletion is already on the server
  void y; const af = a.t.kids.get("other_")!.at(-1)!;
  b.t.add(b.t.kids.get("other_")!.at(-1)!, "u", "Rad", "https://rad.de"); await a.t.remove(af);
  await a.sync(); await b.sync(); await a.sync();
  assert.deepEqual(a.t.view(), b.t.view()); assert.ok(b.t.view().some((v) => v.includes("Reise/Rad")), b.t.view().join("\n"));
  // another device is faster between reading and writing
  await a.t.update(a.t.kids.get("other_")!.at(-1)!, "f", "Urlaub"); await b.t.update(b.t.kids.get("other_")!.at(-1)!, "f", "Ferien");
  s.before = async () => { await b.sync(); };
  await a.sync(); await b.sync(); assert.deepEqual(a.t.view(), b.t.view()); assert.ok(a.t.view().some((v) => v.includes("Urlaub/")), a.t.view().join("\n"));
}
// ---------------------------------------------------------------- stopped in the middle: no doubles
{
  const s = new Server(), a = new Device(new Fake("a", CR, false), s), b = new Device(new Fake("b", FF, true), s);
  for (let i = 0; i < 20; i++) a.t.add("toolbar_", "u", `T${i}`, `https://x${i}.de`);
  await a.sync(); const before = b.copy(); await b.sync();
  b.st = JSON.parse(before); b.remote = s.device();                              // forgot everything it just did
  await b.sync(); await a.sync(); assert.equal(b.t.view().length, 20); assert.deepEqual(a.t.view(), b.t.view());
}
// ---------------------------------------------------------------- many gone at once: ask first
{
  assert.ok(!tooMany(15, 20) && tooMany(16, 20) && !tooMany(30, 100) && tooMany(31, 100));
  const s = new Server(), a = new Device(new Fake("a", CR, false), s), b = new Device(new Fake("b", FF, true), s);
  for (let i = 0; i < 100; i++) a.t.add("toolbar_", "u", `T${i}`, `https://x${i}.de`);
  await a.sync(); await b.sync(); const full = b.t.view();
  for (const id of [...a.t.kids.get("toolbar_")!].slice(0, 60)) await a.t.remove(id);
  assert.equal((await a.sync()).held, 60); await b.sync(); assert.equal(b.t.view().length, 100);
  restoreHeld(a.st); await a.sync(); assert.deepEqual(a.t.view(), full); await b.sync(); assert.deepEqual(b.t.view(), full);
  for (const id of [...a.t.kids.get("toolbar_")!].slice(0, 60)) await a.t.remove(id);
  await a.sync(); a.st.allow = true; await a.sync(); await b.sync(); assert.equal(b.t.view().length, 40); assert.equal(a.st.allow, undefined);
}
// "delete everywhere" counts once: what was missing came back before that sync, so the next big loss asks again
{
  const s = new Server(), a = new Device(new Fake("a", CR, false), s);
  for (let i = 0; i < 100; i++) a.t.add("toolbar_", "u", `T${i}`, `https://x${i}.de`);
  await a.sync(); a.st.allow = true; await a.sync();
  for (const id of [...a.t.kids.get("toolbar_")!].slice(0, 60)) await a.t.remove(id);
  assert.equal((await a.sync()).held, 60);
}
// ---------------------------------------------------------------- 20,000 bookmarks: taking over a big clean-up must not take minutes
{
  const s = new Server(), a = new Device(new Fake("a", CR, false), s), b = new Device(new Fake("b", CR, false), s);
  for (let f = 0; f < 200; f++) { const d = a.t.add("other_", "f", `F${f}`); for (let i = 0; i < 100; i++) a.t.add(d.id, "u", `T${f}-${i}`, `https://x${f}-${i}.de`); }
  const time = async (what: string, fn: () => Promise<unknown>) => { const t = Date.now(); await fn(); const ms = Date.now() - t; assert.ok(ms < 5000, `${what}: ${ms} ms`); if (process.env.TIMES) console.log(what, ms, "ms"); };
  await time("first upload", () => a.sync()); await time("first download", () => b.sync());
  assert.deepEqual(a.t.view(), b.t.view());
  for (const id of [...a.t.kids.get("other_")!].slice(0, 100)) await a.t.remove(id);
  a.st.allow = true; await time("delete 10,100", () => a.sync()); await time("take over", () => b.sync());
  assert.equal(b.t.view().length, 100 * 101); assert.deepEqual(a.t.view(), b.t.view());
}
// ---------------------------------------------------------------- three devices, thousands of random steps: always the same in the end, nothing lost
let seed = 7; const rnd = (n: number) => { seed = (seed * 1103515245 + 12345) & 0x7fffffff; return (seed >> 8) % n; };
for (let run = 0; run < 150; run++) {
  const s = new Server();
  const d = [new Device(new Fake("a", CR, false), s), new Device(new Fake("b", FF, true), s), new Device(new Fake("c", FF, true, true), s)];
  const made = new Set<string>(), removed = new Set<string>();
  for (let step = 0; step < 60; step++) {
    const x = d[rnd(3)], all = [...x.t.nodes.values()].filter((n) => !Object.values(x.t.roots).includes(n.id));
    const folders = [...x.t.kids.keys()], n = all[rnd(all.length || 1)];
    try {
      switch (rnd(10)) {
        case 0: case 1: case 2: { const t = `B${run}-${step}`; x.t.add(folders[rnd(folders.length)], "u", t, `https://${t}.de`, rnd(4)); made.add(t); break; }
        case 3: x.t.add(folders[rnd(folders.length)], "f", `F${rnd(3)}`, undefined, rnd(4)); break;
        case 4: if (n) await x.t.move(n.id, folders[rnd(folders.length)], rnd(5)); break;
        case 5: if (n?.kind === "u") { removed.add(n.title); await x.t.remove(n.id); } break;
        case 6: if (n?.kind === "f" && !(x.t.kids.get(n.id)!.length)) await x.t.remove(n.id); break;
        case 7: if (x !== d[0]) x.t.add(folders[rnd(folders.length)], "s", "", undefined, rnd(4)); break;
        default: await x.sync();
      }
    } catch (e) { if (!/itself|gone/.test(String(e))) throw e; }
  }
  for (let i = 0; i < 6; i++) for (const x of d) await x.sync();
  assert.deepEqual(d[0].t.view(), d[1].t.view(), `run ${run}`); assert.deepEqual(d[1].t.view(), d[2].t.view(), `run ${run}`);
  const w = s.writes; for (const x of d) await x.sync(); assert.equal(s.writes, w, `run ${run}: comes to rest`);
  const text = d[0].t.view().join("\n") + "\n";
  for (const t of made) if (!removed.has(t)) assert.equal(text.split(`${t} https`).length - 1, 1, `run ${run}: ${t} is there exactly once`);
}
console.log("browser sync: bookmarks ok");
