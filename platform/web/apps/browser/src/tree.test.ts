// @ts-expect-error -- node types are not installed; the test runs in node
import assert from "node:assert/strict";
import { emptyState, syncBookmarks } from "./bookmarks";
import type { Change, Out, Rec, Remote } from "./bookmarks";

/** The bookmark API of one browser family as documented (ids of the roots, separators, what each one refuses). */
function api(firefox: boolean) {
  let n = 0;
  const f = (id: string, extra: Partial<WxBookmark> = {}): WxBookmark => ({ id, title: id, children: [], ...(firefox ? { type: "folder" as const } : {}), ...extra });
  const root = f("root", { children: firefox ? ["menu________", "toolbar_____", "unfiled_____", "mobile______"].map((i) => f(i)) : [f("1", { folderType: "bookmarks-bar" }), f("2", { folderType: "other" })] });
  const all = (b: WxBookmark): WxBookmark[] => [b, ...(b.children ?? []).flatMap(all)];
  const find = (id: string) => { const b = all(root).find((x) => x.id === id); if (!b) throw new Error("Bookmark not found"); return b; };
  const up = (id: string) => all(root).find((b) => b.children?.some((c) => c.id === id))!;
  return {
    root, find,
    bookmarks: {
      getTree: async () => structuredClone([root]),
      get: async (id: string) => [structuredClone(find(id))],
      create: async (c: { parentId: string; title?: string; url?: string; type?: string }) => {
        if (!firefox && c.type) throw new Error("Unexpected property: 'type'.");
        if (firefox && c.url?.startsWith("javascript:")) throw new Error("Invalid bookmark");
        const b: WxBookmark = { id: `n${++n}`, title: c.title ?? "", ...(firefox ? { type: (c.type ?? (c.url ? "bookmark" : "folder")) as WxBookmark["type"] } : {}), ...(c.type === "separator" ? { url: "data:" } : c.url ? { url: new URL(c.url).href } : { children: [] }) };
        find(c.parentId).children!.push(b);
        return { ...structuredClone(b), parentId: c.parentId };
      },
      update: async (id: string, c: object) => ({ ...structuredClone(Object.assign(find(id), c)), parentId: up(id).id }),
      move: async (id: string, d: { parentId: string; index?: number }) => { const b = find(id), p = up(id); p.children!.splice(p.children!.indexOf(b), 1); find(d.parentId).children!.splice(d.index ?? 1e9, 0, b); return b; },
      removeTree: async (id: string) => { const p = up(id); p.children = p.children!.filter((c) => c.id !== id); },
    },
  };
}

const items = new Map<string, { rec: Rec | null; seq: number }>();
let seq = 0, ids = 0;
function device(): Remote {
  let at = 0;
  return {
    pull: async () => { const out: Change[] = [...items].filter(([, i]) => i.seq > at).map(([id, i]) => ({ id, ...structuredClone(i) })); at = seq; return out; },
    push: async (l: Out[]) => new Map(l.filter((o) => (items.get(o.id)?.seq ?? 0) === o.base).map((o) => { items.set(o.id, { rec: structuredClone(o.rec), seq: ++seq }); return [o.id, seq]; })),
  };
}
const flag = globalThis as unknown as { FIREFOX: boolean; browser: unknown };
const ff = api(true), cr = api(false);
flag.browser = {};                                       // wx.ts takes its API once; below only the methods are exchanged
const { wx } = await import("./wx");
const { BrowserTree } = await import("./tree");
const F = { st: emptyState(), remote: device(), extra: {} }, C = { st: emptyState(), remote: device(), extra: {} as Record<string, string> };
const run = async (firefox: boolean) => {
  flag.FIREFOX = firefox;
  (wx as unknown as { bookmarks: unknown }).bookmarks = (firefox ? ff : cr).bookmarks;
  const d = firefox ? F : C;
  await syncBookmarks(new BrowserTree(d.extra), d.st, d.remote, () => `g${++ids}`);
};
const names = (b: WxBookmark): unknown => (b.type === "separator" ? "---" : b.children ? { [b.title]: b.children.map(names) } : b.title);

// Firefox: menu, separator, a "smart" folder and a normal bookmark
await ff.bookmarks.create({ parentId: "menu________", title: "Im Menü", url: "https://menu.example" });
await ff.bookmarks.create({ parentId: "menu________", type: "separator" });
await ff.bookmarks.create({ parentId: "menu________", title: "Meistbesucht", url: "place:sort=8" });
await ff.bookmarks.create({ parentId: "menu________", title: "Danach", url: "https://danach.example" });
await cr.bookmarks.create({ parentId: "1", title: "Script", url: "javascript:void(0)" });
await cr.bookmarks.create({ parentId: "1", title: "Leiste", url: "https://leiste.example" });
for (let i = 0; i < 2; i++) { await run(true); await run(false); }
assert.deepEqual(names(cr.find("2")), { 2: [{ "Lesezeichen-Menü": ["Im Menü", "Danach"] }] });      // stands for the menu Chromium does not have
assert.deepEqual(names(ff.find("toolbar_____")), { toolbar_____: ["Leiste"] });
assert.deepEqual(names(ff.find("unfiled_____")), { unfiled_____: [] });                             // the stand-in itself is not synced
// a change in the stand-in folder reaches the menu, separator and smart folder stay
const menu = cr.find(C.extra.menu);
await cr.bookmarks.move(menu.children![1].id, { parentId: menu.id, index: 0 });
await cr.bookmarks.create({ parentId: menu.id, title: "Neu", url: "https://neu.example" });
for (let i = 0; i < 2; i++) { await run(false); await run(true); }
const now = (names(ff.find("menu________")) as { menu________: string[] }).menu________;
assert.deepEqual(now.filter((x) => !["---", "Meistbesucht"].includes(x)), ["Danach", "Im Menü", "Neu"]);
assert.equal(now.length, 5);                                                                        // where "Neu" stands next to entries Chromium cannot show is open
assert.equal(cr.find("1").children!.length, 2);                                                     // the script Firefox refuses is still here
const before = seq; await run(true); await run(false); assert.equal(seq, before, "comes to rest");
console.log("browser sync: Firefox and Chromium ok");
