/**
 * Names in a folder. The server cannot read them, so it cannot refuse a second entry with the same name (moved here, restored from
 * the trash, made on two devices at once). Without help only the newest of them could be opened, the content of the others was lost to sight.
 */
export interface Entry { id: string; name: string; dir: boolean; updatedAt: number }

/** `name`, or "Bild (2).jpg" / "Urlaub (2)" if it is taken. */
export function freeName(name: string, dir: boolean, taken: (name: string) => boolean): string {
  const dot = dir ? -1 : name.lastIndexOf("."), stem = dot > 0 ? name.slice(0, dot) : name, ext = dot > 0 ? name.slice(dot) : "";
  let out = name;
  for (let i = 2; taken(out); i++) out = `${stem} (${i})${ext}`;
  return out;
}

/** The entries of one folder that need another name to be told apart: id -> name. Folders first, then the newest keeps its name. */
export function shownNames(list: Entry[]): Map<string, string> {
  const out = new Map<string, string>(), all = new Set(list.map((x) => x.name));
  if (all.size === list.length) return out;
  const used = new Set<string>();
  for (const x of [...list].sort((a, b) => Number(b.dir) - Number(a.dir) || b.updatedAt - a.updatedAt || (a.id < b.id ? -1 : 1))) {
    const name = used.has(x.name) ? freeName(x.name, x.dir, (s) => used.has(s) || all.has(s)) : x.name;
    used.add(name);
    if (name !== x.name) out.set(x.id, name);
  }
  return out;
}

type Linked = { id: string; space: string; dir: boolean; deletedAt: number | null; meta: Record<string, unknown> };
const link = (n: Linked, k: "orig" | "hiddenBy") => { const v = ((n.meta.x ?? {}) as Record<string, unknown>)[k]; return typeof v === "string" && v ? v : null; };

/**
 * An edited photo is one photo for the person, but two files: the edited version and the original hidden behind it. The originals
 * hidden behind `list` (same space, not in `list`). Not those that a version outside of `list` needs that is still there.
 */
export function hiddenOriginals<T extends Linked>(list: T[], all: Iterable<T>): T[] {
  const chosen = new Map(list.map((n) => [n.id, n])), found = new Map<string, T>(), needed = new Set<string>();
  if (!list.some((n) => link(n, "orig"))) return [];
  for (const n of all) {
    if (chosen.has(n.id) || n.dir) continue;
    const o = link(n, "orig"), v = chosen.get(link(n, "hiddenBy") ?? "");
    if (o && n.deletedAt === null) needed.add(o);
    if (v && v.space === n.space && link(v, "orig") === n.id) found.set(n.id, n);
  }
  return [...found.values()].filter((o) => !needed.has(o.id));
}

/** Is this an original in the trash whose edited version lies there, too? Then the trash shows only that one. */
export function behindVersion(n: Linked, node: (id: string) => Linked | undefined): boolean {
  const v = node(link(n, "hiddenBy") ?? "");
  return !!v && v.deletedAt !== null && v.space === n.space && link(v, "orig") === n.id;
}

/**
 * Everything of these photos that must not stay readable when they get locked: the hidden original, and older versions (or the
 * original) in the trash. First what is not to be seen anyway, the chosen ones last. Other photos in the time line stay.
 */
export function wholePhotos<T extends Linked>(list: T[], all: Iterable<T>): T[] {
  const byId = new Map<string, T>(), byOrig = new Map<string, T[]>(), out = new Map(list.map((n) => [n.id, n]));
  for (const n of all) {
    if (n.dir) continue;
    byId.set(n.id, n);
    const o = link(n, "orig");
    if (o) (byOrig.get(o) ?? byOrig.set(o, []).get(o)!).push(n);
  }
  const todo = [...list];
  for (let n = todo.pop(); n; n = todo.pop()) {
    const root = link(n, "orig"), o = root ? byId.get(root) : undefined;
    const near = [...(byOrig.get(n.id) ?? []), ...(root ? byOrig.get(root) ?? [] : [])].filter((v) => v.deletedAt !== null);
    if (o && (o.deletedAt !== null || link(o, "hiddenBy") === n.id)) near.push(o);
    for (const x of near) if (x.space === n.space && !out.has(x.id)) { out.set(x.id, x); todo.push(x); }
  }
  return [...[...out.values()].slice(list.length), ...list];
}
