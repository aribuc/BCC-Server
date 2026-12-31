/**
 * The encrypted store seen as the file tree the website showed before (port of StoreFs in the BCC app, StoreCore.kt):
 * "" = own files, "Familie/..." = family folder, "Handy-Backup/..." = phone backups (own space).
 * The server only sees encrypted rows; this browser keeps them (still encrypted) in IndexedDB and decrypts in memory.
 */
import { ApiError, get, post, request } from "@ui/api";
import * as c from "./crypto";
import type { Keys } from "./keys";
import { idbDel, idbGet, idbPut } from "./idb";
import type { Item, TrashItem } from "../lib";
import { galleryDir } from "../photos/gallery";
import { casUpdate, lockShas, openPrefs, sealPrefs } from "./locked";
import { changedSpaces, parseAlbumMeta, vanished } from "./share";
import { behindVersion, freeName, hiddenOriginals, shownNames, wholePhotos } from "./names";
import { trashSteps } from "./trash";

export const FAMILY = "Familie";
export const BACKUP = "Handy-Backup";
export const GALLERY = "Galerie";
/** Folders at the top of the own files that are shown elsewhere: another one with such a name could not be found again. */
export const AREAS = [BACKUP, FAMILY, GALLERY];
const TRASH_DAYS = 30;
/** Rows decrypted per step; the page gets a breath in between (stays responsive, previews keep loading). */
const PART = 400;
/** The local copy is written at most this often (64 000 rows take a while to store). */
const SAVE_EVERY = 20_000;
const breath = () => new Promise<void>((ok) => setTimeout(ok, 0));

type Row = Record<string, unknown> & { id: string };

export interface Node {
  id: string; space: string; parent: string | null; dir: boolean; name: string; size: number; mtime: number;
  mime: string | null; sha: string | null; prefix: c.Bytes | null; by: string | null; deletedAt: number | null;
  fk: c.Bytes; chunks: number; updatedAt: number; meta: Record<string, unknown>;
  /** when it came to the NAS (seconds) and when it was taken (seconds, from the phone or this site) */
  createdAt: number; taken: number | null;
  /** shared album entry: id of the original whose encrypted content it shares (content AAD uses that id) */
  src: string | null;
}
/** The id the content (chunks, previews) was sealed with: the original's for a shared album entry. */
export const contentId = (n: Pick<Node, "id" | "src">) => n.src ?? n.id;
export interface Flag { favorite: boolean; archived: boolean }
/** An album of the gallery app (its photos are node ids). */
export interface AlbumRow { id: string; owner: string; space: string; meta: string; shared: boolean; cover: string | null; deleted: boolean; items: string[] }
export interface Album { id: string; owner: string; space: string; name: string; shared: boolean; cover: string | null; items: string[];
  /** Partnerfreigabe: my photos from this date (seconds) on go into the album by themselves */
  auto?: number }
interface Place { space: string; dir: string | null }

/** A photo that went into the locked folder: the feed (without locked=1) sends it as an empty deleted row.
 *  Rows of a locked space itself never go into the normal copy (and so never into IndexedDB). */
const gone = (r: Row) => String(r.space).startsWith("locked:") || (r.deleted_at != null && r.meta === "" && r.fkwrap === "");

const str = (v: unknown) => (typeof v === "string" && v ? v : null);
const num = (v: unknown, d = 0) => (typeof v === "number" ? v : d);

export class Store {
  private nodes = new Map<string, Node>();
  private raw = new Map<string, Row>();
  private flagRows = new Map<string, Flag>();
  private albumRows = new Map<string, AlbumRow>();
  /** Row id ("a:<album>" for albums) -> when its feed page arrived (performance.now(); none = from the saved copy). */
  private rowAt = new Map<string, number>();
  private albumNames = new Map<string, { name: string; auto: number | undefined }>();
  private seq = 0;
  private purged = 0;
  private loaded = false;
  private kids: Map<string, Node[]> | null = null;
  private running: Promise<void> | null = null;
  unreadable = 0;

  constructor(private keys: Keys) {}

  private get own() { return `own:${this.keys.me}`; }
  private slot() { return `feed:${this.keys.me}`; }

  // ------------------------------------------------------------ feed
  private async decrypt(r: Row, sk = this.keys.spaces.get(String(r.space))): Promise<Node | null> {
    if (!sk) return null;
    const id = r.id;
    try {
      const fk = await sk.unwrapFk(id, String(r.fkwrap), str(r.fkwrap_kind) ?? "rk");
      const m = JSON.parse(c.fromUtf8(await c.open(fk, String(r.meta), `meta:${id}`))) as Record<string, unknown>;
      return {
        id, space: String(r.space), parent: str(r.parent), dir: r.kind === "dir", name: String(m.n), size: num(m.s),
        mtime: num(m.m, num(r.updated_at)), mime: str(m.t), sha: str(m.h), prefix: str(m.np) ? c.unb64(String(m.np)) : null,
        by: str(r.by), deletedAt: typeof r.deleted_at === "number" ? r.deleted_at : null, fk, chunks: num(r.chunks),
        updatedAt: num(r.updated_at), meta: m, createdAt: num(r.created_at, num(r.updated_at)),
        taken: num((m.x as Record<string, unknown> | undefined)?.taken, num(m.tk)) || null, src: str(r.src),
      };
    } catch { return null; }
  }

  private async apply(rows: Row[]) {
    const done: (Node | null)[] = [];
    for (let i = 0; i < rows.length; i += PART) {
      if (i > 0) await breath();
      done.push(...(await Promise.all(rows.slice(i, i + PART).map((r) => (gone(r) ? null : this.decrypt(r))))));
    }
    rows.forEach((r, i) => {
      if (gone(r)) { this.raw.delete(r.id); this.nodes.delete(r.id); return; }     // not kept, not "unreadable"
      this.raw.set(r.id, r);
      const n = done[i];
      if (n) this.nodes.set(r.id, n); else this.nodes.delete(r.id);
    });
    this.kids = null;
  }

  /** Brings the local copy up to date (cheap when nothing changed). */
  sync(): Promise<void> {
    if (!this.running) {
      this.running = this.syncNow().finally(() => { this.running = null; });
      return this.running;
    }
    // one is running but may have started before the caller's change: one more round right after it
    this.queued ??= this.running.catch(() => {}).then(() => { this.queued = null; return this.sync(); });
    return this.queued;
  }
  private queued: Promise<void> | null = null;

  private async syncNow() {
    if (!this.loaded) {
      this.seenKeys = this.keyPrints();
      const saved = await idbGet<{ seq: number; purged: number; rows: Row[]; flags?: [string, Flag][]; albums?: AlbumRow[] }>(this.slot());
      if (saved) {
        this.seq = saved.seq; this.purged = saved.purged; await this.apply(saved.rows);
        this.flagRows = new Map(saved.flags ?? []);
        for (const a of saved.albums ?? []) this.albumRows.set(a.id, a);
      }
      this.loaded = true;
    }
    let changed = false;
    for (;;) {
      const from = this.seq;
      const r = await get<{ nodes: Row[]; seq: number; more: boolean; purged: number; flags?: ({ node: string } & Flag)[]; albums?: AlbumRow[] }>(
        `/api/store/changes?since=${from}&v=2`, { background: true });
      if (from > 0 && r.purged > this.purged) {          // items removed for good since my copy: build it again
        this.nodes.clear(); this.raw.clear(); this.flagRows.clear(); this.albumRows.clear(); this.rowAt.clear(); this.kids = null; this.seq = 0;
        await idbDel(this.slot());
        continue;
      }
      if (from === 0) this.purged = r.purged;
      const at = performance.now();
      for (const n of r.nodes) this.rowAt.set(n.id, at);
      if (r.nodes.length) { await this.apply(r.nodes); changed = true; }
      for (const f of r.flags ?? []) { this.flagRows.set(f.node, { favorite: f.favorite, archived: f.archived }); changed = true; }
      for (const a of r.albums ?? []) { this.albumRows.set(a.id, a); this.rowAt.set(`a:${a.id}`, at); changed = true; }
      this.seq = r.seq;
      if (!r.more) break;
    }
    if (this.prune()) changed = true;
    if (changed) await this.save();
    this.unreadable = this.raw.size - this.nodes.size;
  }

  /** Space keys the copy was decrypted with (see [redecrypt]). */
  private seenKeys = new Map<string, Uint8Array>();
  private keyPrints() { return new Map([...this.keys.spaces].map(([id, sk]) => [id, sk.d] as [string, Uint8Array])); }

  private lastSave = 0;
  private saveTimer: ReturnType<typeof setTimeout> | null = null;

  /** Writes the copy, but at most every SAVE_EVERY ms (the last change is written a little later). */
  private async save() {
    const wait = this.lastSave + SAVE_EVERY - Date.now();
    if (wait > 0) {
      this.saveTimer ??= setTimeout(() => { this.saveTimer = null; void this.save(); }, wait);
      return;
    }
    this.lastSave = Date.now();
    try {
      await idbPut(this.slot(), { seq: this.seq, purged: this.purged, rows: [...this.raw.values()], flags: [...this.flagRows],
        albums: [...this.albumRows.values()] });
    } catch { /* memory only */ }
  }

  /** Shared albums I left or that were deleted (no longer in my spaces): their rows and album go from the copy. */
  private prune(): boolean {
    if (!this.keys.spacesLoaded) return false;
    const known = this.keys.albumSpaces, at = this.keys.albumsAt;
    let fell = false;
    for (const id of vanished([...this.raw].map(([id, r]) => [id, String(r.space)] as [string, string]), known, at, this.rowAt)) {
      this.raw.delete(id); this.nodes.delete(id); this.rowAt.delete(id); fell = true;
    }
    const albums = [...this.albumRows.values()].map((a) => [`a:${a.id}`, a.space] as [string, string]);
    for (const k of vanished(albums, known, at, this.rowAt)) { this.albumRows.delete(k.slice(2)); this.rowAt.delete(k); fell = true; }
    if (fell) this.kids = null;
    return fell;
  }

  /** Space keys changed (family access arrived, an album shared with me or left): decrypt again, drop what is gone. */
  async redecrypt() {
    // only rows of spaces whose key came, went or changed (all 64 000 again took seconds on every album view)
    const now = this.keyPrints(), changed = changedSpaces(this.seenKeys, now);
    this.seenKeys = now;
    if (changed.size) await this.apply([...this.raw.values()].filter((r) => changed.has(String(r.space))));
    if (this.prune()) await this.save();
    this.unreadable = this.raw.size - this.nodes.size;
  }

  async forget() { this.closeLocked(); if (this.saveTimer) clearTimeout(this.saveTimer); this.saveTimer = null; await idbDel(this.slot()); this.nodes.clear(); this.raw.clear(); this.flagRows.clear(); this.albumRows.clear(); }

  // ------------------------------------------------------------ locked folder (RAM only, loaded with locked=1 while open)
  private lockedKey: c.SpaceKey | null = null;
  private lockedPub: string | null = null;                     // goes with every photo moved in: the server checks the folder is still this one
  private lockedNodes = new Map<string, Node>();
  private lockedSeq = 0;
  private lockedPurged = 0;
  get lockedSpace() { return `locked:${this.keys.me}`; }
  get lockedOpen() { return !!this.lockedKey; }

  /** The folder key was opened (Windows Hello): read the folder's nodes; nothing of it is written to disk. */
  async openLocked(sk: c.SpaceKey, pub: string | null) {
    this.closeLocked();
    this.lockedKey = sk; this.lockedPub = pub;
    await this.syncLocked();
  }

  /** Forgets the folder key and everything decrypted with it. */
  closeLocked() {
    this.lockedKey = null; this.lockedPub = null;
    this.lockedNodes.clear();
    this.lockedSeq = 0; this.lockedPurged = 0;
  }

  async syncLocked() {
    const sk = this.lockedKey;
    if (!sk) return;
    for (;;) {
      const from = this.lockedSeq;
      const r = await get<{ nodes: Row[]; seq: number; more: boolean; purged: number }>(
        `/api/store/changes?since=${from}&locked=1`, { background: true });
      if (this.lockedKey !== sk) return;                        // locked meanwhile
      if (from > 0 && r.purged > this.lockedPurged) { this.lockedNodes.clear(); this.lockedSeq = 0; continue; }
      if (from === 0) this.lockedPurged = r.purged;
      const mine = r.nodes.filter((x) => x.space === sk.id);
      const done = await Promise.all(mine.map((x) => this.decrypt(x, sk)));
      if (this.lockedKey !== sk) return;
      for (const x of r.nodes) if (x.space !== sk.id) this.lockedNodes.delete(x.id);      // moved out
      mine.forEach((x, i) => {
        const n = done[i];
        if (n && n.deletedAt === null && !n.dir) this.lockedNodes.set(x.id, n); else this.lockedNodes.delete(x.id);
      });
      this.lockedSeq = r.seq;
      if (!r.more) break;
    }
  }

  /** Files in the locked folder (empty while it is locked). */
  lockedFiles(): Node[] { return [...this.lockedNodes.values()]; }
  isLocked(n: Node) { return n.space.startsWith("locked:"); }

  private spaceKey(space: string): c.SpaceKey | undefined {
    return this.keys.spaces.get(space) ?? (this.lockedKey && space === this.lockedKey.id ? this.lockedKey : undefined);
  }

  /** Settings shared by the person's devices, sealed with the own space key (server sees only a blob). */
  readonly prefs = {
    get: async <T>(key: string): Promise<T | null> => {
      const own = this.keys.own();
      if (!own) throw new ApiError(0, "Verschlüsselung noch nicht bereit.");
      const blob = (await get<{ prefs: Record<string, string> }>("/api/store/prefs")).prefs[key];
      return blob ? openPrefs<T>(own, key, blob) : null;
    },
    put: async (key: string, value: unknown): Promise<void> => {
      const own = this.keys.own();
      if (!own) throw new ApiError(0, "Verschlüsselung noch nicht bereit.");
      await request("PUT", `/api/store/prefs/${key}`, { blob: await sealPrefs(own, key, value) });
    },
    /** Read, change, write with a version check (another device may write the same setting): on 409 it reads again
     *  and applies [change] to the newer value (at most 3 times). [change] returns null = nothing to write. */
    update: async <T>(key: string, change: (cur: T | null) => T | null): Promise<T | null> => {
      const own = this.keys.own();
      if (!own) throw new ApiError(0, "Verschlüsselung noch nicht bereit.");
      const read = async () => {
        const r = await get<{ prefs: Record<string, string>; seqs?: Record<string, number> }>("/api/store/prefs");
        const blob = r.prefs[key];
        return { value: blob ? await openPrefs<T>(own, key, blob) : null, seq: r.seqs?.[key] ?? 0 };
      };
      const write = async (value: T, seq: number) => {
        try { await request("PUT", `/api/store/prefs/${key}`, { blob: await sealPrefs(own, key, value), seq }); return true; }
        catch (e) { if (e instanceof ApiError && e.status === 409) return false; throw e; }
      };
      try { return await casUpdate<T>(read, write, change); }
      catch (e) { throw e instanceof ApiError ? e : new ApiError(409, (e as Error).message); }
    },
  };

  /** Own photos into the locked folder. First the SHA goes into "backup-skip" (phones don't upload it again), then the move. */
  async moveToLocked(ids: string[]) {
    const sk = this.lockedKey;
    if (!sk) throw new ApiError(0, "Bitte zuerst den gesperrten Ordner öffnen.");
    const chosen = ids.map((id) => this.nodes.get(id)).filter((n): n is Node => !!n && !n.dir && n.space === this.own);
    if (chosen.length < ids.length) throw new ApiError(400, "Nur eigene Fotos lassen sich sperren.");
    // what lies in the trash stays "deleted" in there: nobody sees it any more, and it goes for good after its 30 days
    const list = wholePhotos(chosen, this.nodes.values());
    let shas: string[];
    try { shas = lockShas(list); } catch (e) { throw new ApiError(400, (e as Error).message); }
    if (shas.length) {
      await this.prefs.update<string[]>("backup-skip", (cur) => {
        const skip = new Set((cur ?? []).map((h) => h.toLowerCase()));
        const add = shas.filter((h) => !skip.has(h));
        return add.length ? [...skip, ...new Set(add)] : null;
      });
    }
    for (const n of list) await this.rewrite(n, sk.id, null);
    await this.sync();
    await this.syncLocked();
  }

  /** Back into Galerie/JJJJ/MM of the photo date (a free name there). */
  async moveFromLocked(ids: string[]) {
    if (!this.lockedKey) throw new ApiError(0, "Bitte zuerst den gesperrten Ordner öffnen.");
    const chosen = ids.map((id) => this.lockedNodes.get(id)).filter((n): n is Node => !!n);
    const list = [...chosen, ...hiddenOriginals(chosen, this.lockedNodes.values())];
    for (const n of list) {                                     // the hidden original last: until then its edited version is there
      const pl = await this.mkdirs(galleryDir(n.taken ?? n.mtime));
      const used = new Set(this.children(pl.space, pl.dir).map((x) => x.name.toLowerCase()));
      const dot = n.name.lastIndexOf("."), stem = dot > 0 ? n.name.slice(0, dot) : n.name, ext = dot > 0 ? n.name.slice(dot) : "";
      let name = n.name;
      for (let i = 2; used.has(name.toLowerCase()); i++) name = `${stem} (${i})${ext}`;
      await this.rewrite(n, pl.space, pl.dir, name);
    }
    const moved = new Set(list.map((n) => n.id));
    const still = new Set([...this.lockedNodes.values()].filter((n) => !moved.has(n.id)).map((n) => n.sha?.toLowerCase()));
    const out = new Set(list.map((n) => n.sha?.toLowerCase()).filter((x): x is string => !!x && !still.has(x)));
    if (out.size) {
      await this.prefs.update<string[]>("backup-skip", (cur) => {
        const skip = cur ?? [];
        const keep = skip.filter((h) => !out.has(h.toLowerCase()));
        return keep.length !== skip.length ? keep : null;
      });
    }
    await this.sync();
    await this.syncLocked();
  }

  // ------------------------------------------------------------ gallery (favorites, archive, albums - shared with the app)
  get ownSpace() { return this.own; }
  /** All files that are not in the trash. */
  files(): Node[] { return [...this.nodes.values()].filter((n) => !n.dir && n.deletedAt === null && !this.inTrash(n)); }
  private inTrash(n: Node): boolean {
    for (let p = n.parent ? this.nodes.get(n.parent) : undefined, i = 0; p && i < 200; p = p.parent ? this.nodes.get(p.parent) : undefined, i++)
      if (p.deletedAt !== null) return true;
    return false;
  }
  flag(id: string): Flag { return this.flagRows.get(id) ?? { favorite: false, archived: false }; }
  async setFlag(id: string, f: Partial<Flag>) {
    await post("/api/store/flags", { id, ...f });
    this.flagRows.set(id, { ...this.flag(id), ...f });
    await this.sync();
  }
  async albums(): Promise<Album[]> {
    const out: Album[] = [];
    for (const a of this.albumRows.values()) {
      if (a.deleted) continue;
      const sk = this.keys.spaces.get(a.space);
      if (!sk) continue;
      const k = `${a.id}:${a.meta}`;
      let meta = this.albumNames.get(k);
      if (meta === undefined) {
        try {
          const plain = c.fromUtf8(a.meta.startsWith("p.")
            ? await c.eciesUnwrap(await c.privateFromScalar(sk.d), a.meta.slice(2), c.INFO_FK_PUB, `album:${a.id}`)
            : await c.open(sk.nk, a.meta, `album:${a.id}`));
          meta = parseAlbumMeta(plain);
        } catch { continue; }
        this.albumNames.set(k, meta);
      }
      out.push({ id: a.id, owner: a.owner, space: a.space, name: meta.name, shared: a.shared, cover: a.cover, items: a.items,
        ...(meta.auto !== undefined ? { auto: meta.auto } : {}) });
    }
    return out.sort((x, y) => x.name.localeCompare(y.name, "de"));
  }
  /** Is this content already in the space (not in the trash)? */
  hasContent(space: string, sha: string): boolean {
    for (const n of this.nodes.values()) if (n.space === space && n.sha === sha && !n.dir && n.deletedAt === null && !this.inTrash(n)) return true;
    return false;
  }

  // ------------------------------------------------------------ paths
  /** Names of entries that share theirs with another one in the same folder (names.ts). */
  private shown = new Map<string, string>();
  /** The folders at the top that have their own area on the site (asked with the shown name: a second "Galerie" is "Galerie (2)"). */
  private isArea = (n: Node) => n.dir && AREAS.includes(n.name);
  /** What is in a folder, every entry with a name of its own. */
  children(space: string, dir: string | null): Node[] {
    if (!this.kids) {
      const m = new Map<string, Node[]>();
      for (const n of this.nodes.values()) {
        if (n.deletedAt !== null) continue;
        const k = `${n.space}\n${n.parent ?? ""}`;
        (m.get(k) ?? m.set(k, []).get(k)!).push(n);
      }
      this.shown.clear();
      for (const [k, l] of m) {
        // "Familie" at the own top is always the family area, never a folder of one's own
        const names = shownNames(k === `${this.own}\n` ? [...l, { id: "", name: FAMILY, dir: true, updatedAt: Infinity }] : l);
        if (!names.size) continue;
        for (const [id, name] of names) this.shown.set(id, name);
        m.set(k, l.map((n) => (names.has(n.id) ? { ...n, name: names.get(n.id)! } : n)));
      }
      this.kids = m;
    }
    return this.kids.get(`${space}\n${dir ?? ""}`) ?? [];
  }

  private newest = (l: Node[]) => l.reduce<Node | null>((a, b) => (!a || b.updatedAt > a.updatedAt ? b : a), null);

  place(path: string): Place | null {
    let parts = path.split("/").filter(Boolean);
    let space = this.own;
    if (parts[0] === FAMILY) { space = "family"; parts = parts.slice(1); }
    if (!this.keys.spaces.has(space)) return null;
    let dir: string | null = null;
    for (const p of parts) {
      const d = this.newest(this.children(space, dir).filter((x) => x.dir && x.name === p));
      if (!d) return null;
      dir = d.id;
    }
    return { space, dir };
  }

  find(path: string): Node | null {
    const i = path.lastIndexOf("/");
    const pl = this.place(i < 0 ? "" : path.slice(0, i));
    if (!pl) return null;
    const name = path.slice(i + 1);
    return this.newest(this.children(pl.space, pl.dir).filter((x) => x.name === name));
  }

  node(id: string) { return this.nodes.get(id) ?? this.lockedNodes.get(id); }

  pathOf(n: Node): string {
    const parts: string[] = [];
    let cur: Node | undefined = n;
    this.children(n.space, null);                               // makes the names
    while (cur) { parts.push(this.shown.get(cur.id) ?? cur.name); cur = cur.parent ? this.nodes.get(cur.parent) : undefined; }
    if (n.space === "family") parts.push(FAMILY);
    return parts.reverse().join("/");
  }

  private alive(n: Node): boolean {
    let p = n.parent;
    while (p) { const x = this.nodes.get(p); if (!x || x.deletedAt !== null) return false; p = x.parent; }
    return true;
  }

  item(n: Node, withPath = false): Item {
    return { name: this.shown.get(n.id) ?? n.name, type: n.dir ? "dir" : "file", size: n.dir ? null : n.size, mtime: n.mtime, mime: n.mime,
      ...(withPath ? { path: this.pathOf(n) } : {}), ...(n.by ? { by: n.by } : {}) };
  }

  /** Like the old NAS: the own top also shows "Familie"; app folders stay hidden there. */
  list(path: string): Item[] | null {
    const pl = this.place(path);
    if (!pl) return path.split("/")[0] === FAMILY && !this.keys.spaces.has("family") ? [] : null;
    const l = this.children(pl.space, pl.dir)
      .filter((n) => !(path === "" && this.isArea(n)))
      .map((n) => this.item(n));
    if (path === "" && this.keys.spaces.has("family")) l.push({ name: FAMILY, type: "dir", size: null, mtime: 0, mime: null });
    return l;
  }

  search(q: string): Item[] {
    const needle = q.toLowerCase();
    return [...this.nodes.values()]
      .filter((n) => n.deletedAt === null && n.name.toLowerCase().includes(needle) && this.alive(n)
        && !this.pathOf(n).startsWith(GALLERY + "/"))
      .sort((a, b) => b.mtime - a.mtime).slice(0, 500).map((n) => this.item(n, true));
  }

  // ------------------------------------------------------------ changes
  private async body(id: string, space: string, parent: string | null, dir: boolean, fk: c.Bytes, meta: Record<string, unknown>,
                     size: number, chunks: number, fp: string | null) {
    const sk = this.spaceKey(space);
    if (!sk) throw new ApiError(0, "Kein Schlüssel für diesen Bereich.");
    return { space, parent, kind: dir ? "dir" : "file", meta: await c.seal(fk, c.utf8(JSON.stringify(meta)), `meta:${id}`),
      fkwrap: await sk.wrapFk(id, fk), fkwrap_kind: "rk", size: dir ? 0 : c.roundSize(size), chunks, ...(fp ? { fp } : {}),
      ...(sk === this.lockedKey && this.lockedPub ? { skey: this.lockedPub } : {}) };
  }

  private metaOf(n: Node): Record<string, unknown> {
    if (Object.keys(n.meta).length) return { ...n.meta };
    return { n: n.name, s: n.size, m: n.mtime, ...(n.mime ? { t: n.mime } : {}), ...(n.sha ? { h: n.sha } : {}),
      ...(n.prefix ? { np: c.b64(n.prefix) } : {}) };
  }

  async mkdir(path: string, name: string) {
    const pl = this.place(path);
    if (!pl) throw new ApiError(404, "Ordner nicht gefunden.");
    if (this.children(pl.space, pl.dir).some((x) => x.dir && x.name === name)) return;
    const id = c.newId();
    await request("PUT", `/api/store/nodes/${id}`, await this.body(id, pl.space, pl.dir, true, c.newKey(),
      { n: name, s: 0, m: Math.floor(Date.now() / 1000) }, 0, 0, null));
    await this.sync();
  }

  /** Creates the folders of a path that are missing; returns the last one. */
  mkdirs(path: string): Promise<Place> {
    // one after the other: two parallel uploads into a new month folder must not create it twice
    const run = this.mkLock.then(() => this.mkdirsNow(path));
    this.mkLock = run.catch(() => {});
    return run;
  }
  private mkLock: Promise<unknown> = Promise.resolve();

  private async mkdirsNow(path: string): Promise<Place> {
    let sofar = "";
    for (const p of path.split("/").filter(Boolean)) {
      const next = sofar ? `${sofar}/${p}` : p;
      if (!this.place(next)) await this.mkdir(sofar, p);
      sofar = next;
    }
    const pl = this.place(path);
    if (!pl) throw new ApiError(0, "Verschlüsselung noch nicht bereit.");
    return pl;
  }

  private async rewrite(n: Node, space = n.space, parent = n.parent, name = n.name, base = this.metaOf(n)) {
    const meta = { ...base, n: name };
    const to = this.spaceKey(space);
    if (!to) throw new ApiError(0, "Kein Schlüssel für diesen Bereich.");
    const fp = space !== n.space && n.sha ? await c.fp(to.fpKey, c.unhex(n.sha)) : null;
    await request("PUT", `/api/store/nodes/${n.id}`, await this.body(n.id, space, parent, n.dir, n.fk, meta, n.size, n.chunks, fp));
  }

  /** Changes the meta x of one file (photo info); content and keys stay. */
  async setX(id: string, fn: (x: Record<string, unknown> | undefined) => Record<string, unknown>) {
    const n = this.nodes.get(id);
    if (!n || n.dir) throw new ApiError(404, "Nicht gefunden.");
    const base = this.metaOf(n);
    await this.rewrite(n, n.space, n.parent, n.name, { ...base, x: fn(base.x as Record<string, unknown> | undefined) });
    await this.sync();
  }

  async rename(path: string, name: string) {
    const n = this.find(path);
    if (!n) throw new ApiError(404, "Nicht gefunden.");
    const i = path.lastIndexOf("/");
    const pl = this.place(i < 0 ? "" : path.slice(0, i))!;
    if (this.children(pl.space, pl.dir).some((x) => x.name === name && x.id !== n.id)) throw new ApiError(409, "Name schon vergeben.");
    await this.rewrite(n, n.space, n.parent, name);
    await this.sync();
  }

  async move(paths: string[], dest: string) {
    const to = this.place(dest);
    if (!to) throw new ApiError(404, "Zielordner nicht gefunden.");
    for (const p of paths) { const n = this.find(p); if (n) await this.moveNode(n, to); }
    await this.sync();
  }

  /** Within a space only the parent changes; into the other space keys and name are re-wrapped (content stays). */
  private async moveNode(n: Node, to: Place) {
    const used = new Set(this.children(to.space, to.dir).filter((x) => x.id !== n.id).map((x) => x.name));
    const top = to.space === this.own && to.dir === null && n.dir;
    const name = freeName(n.name, n.dir, (s) => used.has(s) || (top && AREAS.includes(s)));
    if (n.space === to.space || !n.dir) { await this.rewrite(n, to.space, to.dir, name); return; }
    const id = c.newId();
    await request("PUT", `/api/store/nodes/${id}`, await this.body(id, to.space, to.dir, true, c.newKey(), { n: name, s: 0, m: n.mtime }, 0, 0, null));
    for (const ch of this.children(n.space, n.id)) await this.moveNode(ch, { space: to.space, dir: id });
    await post("/api/store/delete", { ids: [n.id] });
  }

  async delete(paths: string[]) {
    const ids = paths.map((p) => this.find(p)?.id).filter((x): x is string => !!x);
    for (let i = 0; i < ids.length; i += 1000) await post("/api/store/delete", { ids: ids.slice(i, i + 1000) });
    await this.sync();
  }

  // ------------------------------------------------------------ trash
  // An edited photo and the original hidden behind it are one photo: they go and come back together (names.ts).
  private pick(ids: string[]) { return ids.map((id) => this.nodes.get(id)).filter((n): n is Node => !!n); }
  /** Photos into the trash. */
  async trashPhotos(ids: string[]) {
    const more = hiddenOriginals(this.pick(ids), this.nodes.values()).filter((n) => n.space === this.own && n.deletedAt === null);
    const all = [...more.map((n) => n.id), ...ids];
    for (let i = 0; i < all.length; i += 1000) await post("/api/store/delete", { ids: all.slice(i, i + 1000) });
    await this.sync();
  }
  private trashedOriginals(ids: string[]) {
    return hiddenOriginals(this.pick(ids), this.nodes.values()).filter((n) => n.deletedAt !== null).map((n) => n.id);
  }
  /** What was deleted with its folder is not listed itself: it comes back with the folder. */
  private deleted(gallery: boolean): Node[] {
    return [...this.nodes.values()]
      .filter((n) => n.deletedAt !== null && (!n.parent || this.nodes.get(n.parent)?.deletedAt !== n.deletedAt))
      .filter((n) => !behindVersion(n, (id) => this.nodes.get(id)) && this.pathOf(n).startsWith(GALLERY + "/") === gallery);
  }
  /** Deleted files of the gallery folder: the Fotos area has its own page for them. */
  galleryTrash(): Node[] { return this.deleted(true).filter((n) => !n.dir); }
  trash(): TrashItem[] {
    return this.deleted(false)
      .sort((a, b) => b.deletedAt! - a.deletedAt!)
      .map((n) => {
        const p = n.parent ? this.nodes.get(n.parent) : undefined;
        return { id: n.id, name: n.name, from: p ? this.pathOf(p) : n.space === "family" ? FAMILY : "", deleted_at: n.deletedAt!,
          type: n.dir ? "dir" : "file", size: n.dir ? null : n.size, purge_at: n.deletedAt! + TRASH_DAYS * 86400 };
      });
  }
  async restore(ids: string | string[]) { const l = [ids].flat(); await this.trashCall("/api/store/restore", [...l, ...this.trashedOriginals(l)]); }
  async purge(ids: string | string[]) { const l = [ids].flat(); await this.trashCall("/api/store/purge", [...this.trashedOriginals(l), ...l]); }
  async emptyTrash() { await this.purge(this.trash().map((t) => t.id)); }

  private trashCall(path: string, ids: string[]) {
    return trashSteps(ids, (list) => post(path, { ids: list }), () => this.sync(), (id) => this.nodes.get(id)?.deletedAt != null);
  }

  // ------------------------------------------------------------ upload
  /**
   * Encrypts and uploads one file into folder `dir` (created if missing). A file with the same name there goes to the
   * trash afterwards (= replaced, like before).
   */
  async upload(dir: string, file: File, progress: (done: number) => void, signal?: AbortSignal,
               thumbs?: (f: File) => Promise<Map<number, Blob>>,
               /** gallery: skip content that is already there, never replace a file of the same name, store the photo date */
               gallery?: { taken: number | null; x?: Record<string, unknown> },
               /** second try after an error: the first one may have arrived all the same */
               again = false): Promise<"done" | "known"> {
    const pl = this.place(dir) ?? (await this.mkdirs(dir));
    return (await this.uploadTo(pl, file, progress, signal, thumbs, gallery, again)).status;
  }

  /** Names in a folder (lower case), also in the open locked folder. */
  namesIn(space: string, dir: string | null): Set<string> {
    const l = space.startsWith("locked:") ? [...this.lockedNodes.values()].filter((n) => n.parent === dir) : this.children(space, dir);
    return new Set(l.filter((x) => x.deletedAt === null).map((x) => x.name.toLowerCase()));
  }

  private async putThumbs(id: string, fk: c.Bytes, thumbs: Map<number, Blob>, signal?: AbortSignal) {
    for (const [s, jpg] of thumbs) await putBytes(`/api/store/nodes/${id}/thumbs/${s}`, await c.sealRaw(fk, new Uint8Array(await jpg.arrayBuffer()), `thumb:${id}:${s}`), signal);
  }
  /** Previews for a file of one's own that has been there for a while without. */
  async addThumbs(id: string, thumbs: Map<number, Blob>) {
    const n = this.node(id);
    if (n) await this.putThumbs(id, n.fk, thumbs);
  }

  /** upload() into a known place (also the open locked folder); returns the new node's id.
   *  gallery.x goes into the meta (edits: orig, edit, taken); gallery.keepDup uploads even when the content is already there. */
  async uploadTo(pl: Place, file: File, progress: (done: number) => void, signal?: AbortSignal,
                 thumbs?: (f: File) => Promise<Map<number, Blob>>,
                 gallery?: { taken: number | null; x?: Record<string, unknown>; keepDup?: boolean }, again = false): Promise<{ status: "done" | "known"; id: string | null }> {
    const locked = pl.space.startsWith("locked:");
    const sk = this.spaceKey(pl.space);
    if (!sk) throw new ApiError(0, "Kein Schlüssel für diesen Bereich.");
    const size = file.size;
    // first pass: SHA-256 of the content (fingerprint + check)
    const h = new c.Sha256();
    for (let off = 0; off < size; off += c.CHUNK) {
      if (signal?.aborted) throw new ApiError(-1, "Abgebrochen");
      h.update(new Uint8Array(await file.slice(off, off + c.CHUNK).arrayBuffer()));
      progress(Math.floor((off + c.CHUNK > size ? size : off + c.CHUNK) * 0.1));
    }
    const sha = h.digest();
    let name = file.name;
    if (gallery) {
      await this.sync();
      if (locked) await this.syncLocked();
      if (!gallery.keepDup && this.hasContent(pl.space, c.hex(sha))) { progress(size); return { status: "known", id: null }; }
      const used = this.namesIn(pl.space, pl.dir);
      const dot = name.lastIndexOf("."), stem = dot > 0 ? name.slice(0, dot) : name, ext = dot > 0 ? name.slice(dot) : "";
      for (let i = 2; used.has(name.toLowerCase()); i++) name = `${stem} (${i})${ext}`;
    }
    if (again && !gallery) {
      await this.sync();
      const there = this.children(pl.space, pl.dir).find((x) => !x.dir && x.sha === c.hex(sha) && this.nodes.get(x.id)?.name === name);
      if (there) { await this.replaceOld(pl, name, there.id); progress(size); return { status: "done", id: there.id }; }
    }
    const fp = await c.fp(sk.fpKey, sha);
    const chunks = c.chunksFor(size);
    const id = c.newId(), fk = c.newKey(), prefix = c.random(8);
    const meta = { n: name, s: size, ...(gallery?.taken ? { tk: gallery.taken } : {}), ...(gallery?.x ? { x: gallery.x } : {}), m: Math.floor(file.lastModified / 1000), ...(file.type ? { t: file.type } : {}), h: c.hex(sha), np: c.b64(prefix) };
    await request("PUT", `/api/store/nodes/${id}`, await this.body(id, pl.space, pl.dir, false, fk, meta, size, chunks, fp));
    try {
      if (thumbs) await this.putThumbs(id, fk, await thumbs(file), signal);
    } catch (e) { if (signal?.aborted) throw e; /* no preview is no reason to fail */ }
    const key = await crypto.subtle.importKey("raw", fk, "AES-GCM", false, ["encrypt"]);
    for (let n = 0; n < chunks; n++) {
      if (signal?.aborted) throw new ApiError(-1, "Abgebrochen");
      const part = new Uint8Array(await file.slice(n * c.CHUNK, (n + 1) * c.CHUNK).arrayBuffer());
      await putBytes(`/api/store/nodes/${id}/chunks/${n}`, await c.chunkSeal(key, prefix, id, n, n === chunks - 1, part), signal);
      progress(Math.floor(size * 0.1 + Math.min(size, (n + 1) * c.CHUNK) * 0.9));
    }
    await this.sync();
    if (locked) await this.syncLocked();
    if (!gallery) await this.replaceOld(pl, name, id);
    return { status: "done", id };
  }
  /** The new one has its name now, the replaced one is shown with another. */
  private async replaceOld(pl: Place, name: string, id: string) {
    const old = this.newest(this.children(pl.space, pl.dir).filter((x) => !x.dir && x.id !== id && this.nodes.get(x.id)?.name === name));
    if (old) { await post("/api/store/delete", { ids: [old.id] }); await this.sync(); }
  }

  /** Changes the gallery extras (meta.x) of a file; null removes a field. Also in the open locked folder. */
  async updateX(id: string, patch: Record<string, unknown | null>) {
    const n = this.node(id);
    if (!n || n.dir) throw new ApiError(404, "Foto nicht gefunden.");
    const meta = this.metaOf(n);
    const x = { ...((meta.x ?? {}) as Record<string, unknown>) };
    for (const [k, v] of Object.entries(patch)) { if (v === null) delete x[k]; else x[k] = v; }
    if (Object.keys(x).length) meta.x = x; else delete meta.x;
    await this.rewrite(n, n.space, n.parent, n.name, meta);
    await this.sync();
    if (this.isLocked(n)) await this.syncLocked();
  }

  /** Favorite, archive and album membership of one photo onto another (edited version). Nothing for the locked folder. */
  async copyFlagsAndAlbums(from: string, to: string) {
    const a = this.node(from), b = this.node(to);
    if (!a || !b || this.isLocked(a) || this.isLocked(b)) return;
    const f = this.flag(from);
    if (f.favorite || f.archived) await this.setFlag(to, { favorite: f.favorite, archived: f.archived });
    for (const al of this.albumRows.values()) {
      if (al.deleted || al.space !== b.space || !al.items.includes(from) || al.items.includes(to)) continue;
      try { await request("PUT", `/api/store/albums/${al.id}/items`, { add: [to], remove: [] }); } catch { /* not allowed to change that album */ }
    }
    await this.sync();
  }

  // ------------------------------------------------------------ content
  async chunk(n: Node, i: number): Promise<c.Bytes> {
    if (!n.prefix) throw new ApiError(0, "Datei ohne Schlüssel-Angaben.");
    return c.chunkOpen(n.fk, n.prefix, contentId(n), i, i === n.chunks - 1, await getBytes(`/api/store/nodes/${n.id}/chunks/${i}`));
  }

  async thumb(n: Node, size: number): Promise<c.Bytes | null> {
    try { return await c.openRaw(n.fk, await getBytes(`/api/store/nodes/${n.id}/thumbs/${size}`), `thumb:${contentId(n)}:${size}`); }
    catch (e) { if (e instanceof ApiError && e.status === 404) return null; throw e; }
  }
}

export async function putBytes(url: string, data: c.Bytes, signal?: AbortSignal) {
  let res: Response;
  try {
    res = await fetch(url, { method: "PUT", body: data as BodyInit, signal, credentials: "same-origin",
      headers: { "X-BCC-Request": "1", "Content-Type": "application/octet-stream" } });
  } catch (e) {
    if (signal?.aborted) throw new ApiError(-1, "Abgebrochen");
    throw new ApiError(0, "Server nicht erreichbar.");
  }
  if (!res.ok) {
    let msg = `Fehler (${res.status})`;
    try { const d = await res.json(); if (typeof d.detail === "string") msg = d.detail; } catch { /* ignore */ }
    throw new ApiError(res.status, msg);
  }
}

export async function getBytes(url: string): Promise<c.Bytes> {
  let res: Response;
  try { res = await fetch(url, { credentials: "same-origin" }); } catch { throw new ApiError(0, "Server nicht erreichbar."); }
  if (!res.ok) throw new ApiError(res.status, res.status === 404 ? "Nicht gefunden." : `Fehler (${res.status})`);
  return new Uint8Array(await res.arrayBuffer());
}
