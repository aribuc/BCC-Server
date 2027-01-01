/** The browser's bookmarks for the sync (bookmarks.ts). */
import type { Kind, LocalNode, Root, Tree } from "./bookmarks";
import { wx } from "./wx";

const FF: Record<string, Root> = { toolbar_____: "toolbar", menu________: "menu", unfiled_____: "other", mobile______: "mobile" };
const CR_TYPE: Record<string, Root> = { "bookmarks-bar": "toolbar", other: "other", mobile: "mobile" };
const CR_ID: Record<string, Root> = { "1": "toolbar", "2": "other", "3": "mobile" };
const NAMES: Record<Root, string> = { toolbar: "Bookmarks bar", menu: "Bookmarks menu", other: "Other bookmarks", mobile: "Mobile bookmarks" };

/** the names an older version gave these folders */
const OLD: Record<Root, string> = { toolbar: "Lesezeichenleiste", menu: "Lesezeichen-Menü", other: "Weitere Lesezeichen", mobile: "Mobile Lesezeichen" };

const kind = (b: WxBookmark): Kind => (b.type === "separator" ? "s" : b.type === "folder" || (!b.type && b.url === undefined) ? "f" : "u");
const node = (b: WxBookmark, parent: string): LocalNode => ({ id: b.id, parent, kind: kind(b), title: b.title ?? "", ...(kind(b) === "u" ? { url: b.url ?? "" } : {}) });

export class BrowserTree implements Tree {
  /** `extra` = folders standing for missing roots; kept by the caller. */
  constructor(readonly extra: Record<string, string>) {}

  async read() {
    const top = (await wx.bookmarks.getTree())[0].children ?? [];
    const roots: Partial<Record<Root, string>> = {};
    const byId = new Map<string, WxBookmark>();
    const index = (b: WxBookmark) => { byId.set(b.id, b); b.children?.forEach(index); };
    top.forEach(index);
    // Chromium can show the folders of a Google account next to the local ones: take one set only
    for (const b of [...top].sort((a, z) => Number(!!z.syncing) - Number(!!a.syncing))) {
      const r = FIREFOX ? FF[b.id] : b.folderType ? CR_TYPE[b.folderType] : CR_ID[b.id];
      if (r) roots[r] ??= b.id;
    }
    for (const [r, id] of Object.entries(this.extra)) {
      if (!roots[r as Root] && byId.has(id)) roots[r as Root] = id; else delete this.extra[r];
    }
    const isRoot = new Set(Object.values(roots));
    const nodes: LocalNode[] = [];
    const walk = (p: string) => {
      for (const b of byId.get(p)?.children ?? []) {
        if (isRoot.has(b.id)) continue;
        nodes.push(node(b, p));
        if (b.children) walk(b.id);
      }
    };
    isRoot.forEach((id) => walk(id!));
    return { roots, nodes };
  }

  async makeRoot(r: Root): Promise<string> {
    if (!FIREFOX && r === "mobile") try { return (await wx.bookmarks.get("3"))[0].id; } catch { /* hidden or not there */ }
    const { roots, nodes } = await this.read();
    const parent = roots.other ?? roots.toolbar!;
    const old = nodes.find((n) => n.parent === parent && n.kind === "f" && (n.title === NAMES[r] || n.title === OLD[r]));
    return this.extra[r] = old?.id ?? (await wx.bookmarks.create({ parentId: parent, title: NAMES[r] })).id;
  }

  async create(parent: string, k: Kind, title: string, url?: string): Promise<LocalNode | null> {
    if (!FIREFOX && (k === "s" || url?.startsWith("place:"))) return null;          // only Firefox knows these
    const type = k === "s" ? "separator" : k === "f" ? "folder" : "bookmark";
    const b = await wx.bookmarks.create({ parentId: parent, ...(FIREFOX ? { type } : {}), ...(k === "s" ? {} : { title }), ...(k === "u" ? { url } : {}) });
    return node(b, parent);
  }
  async update(id: string, k: Kind, title: string, url?: string): Promise<LocalNode> {
    if (k === "s") return node((await wx.bookmarks.get(id))[0], "");
    const b = await wx.bookmarks.update(id, { title, ...(k === "u" ? { url } : {}) });
    return node(b, b.parentId ?? "");
  }
  async move(id: string, parent: string, index?: number) { await wx.bookmarks.move(id, { parentId: parent, ...(index === undefined ? {} : { index }) }); }
  async remove(id: string) { await wx.bookmarks.removeTree(id); }
}
