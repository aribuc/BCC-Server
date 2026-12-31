/**
 * Shared albums (only with family persons, Google Photos style): every shared album is its own space album:<id> with
 * its own key, given to each member (ECIES). A photo is shared as a new entry with its own meta and file key under
 * the album key; the server hard-links the encrypted content of the original (no copy, no re-encryption).
 */
import { ApiError, get, post, request } from "@ui/api";
import * as c from "./crypto";
import { SpaceKey } from "./crypto";
import type { Keys } from "./keys";
import type { Node, Store } from "./store";

export interface Session { keys: Keys; store: Store }
export interface Person { name: string; pub: string }

/** Meta of a shared entry: without what points back into my own library (original of an edit, who hid it). */
export function linkMeta(meta: Record<string, unknown>): Record<string, unknown> {
  const out = { ...meta };
  if (out.x && typeof out.x === "object") {
    const x = { ...(out.x as Record<string, unknown>) };
    delete x.orig; delete x.hiddenBy;
    if (Object.keys(x).length) out.x = x; else delete out.x;
  }
  return out;
}

/** Body of POST /api/store/nodes/<newId>/link: same file key, sealed under the album key. */
export async function linkBody(n: Node, sk: SpaceKey, newId: string) {
  if (!n.sha) throw new ApiError(400, "Dieses Foto lässt sich nicht teilen.");
  return {
    src: n.id, space: sk.id,
    meta: await c.seal(n.fk, c.utf8(JSON.stringify(linkMeta(n.meta))), `meta:${newId}`),
    fkwrap: await sk.wrapFk(newId, n.fk),
    fp: await c.fp(sk.fpKey, c.unhex(n.sha)),
  };
}

/** Family persons with a BCC key (without me). */
export async function persons(): Promise<Person[]> {
  return (await get<{ persons: Person[] }>("/api/store/persons")).persons;
}

const spaceOf = (albumId: string) => `album:${albumId}`;
/** Encrypted album meta: name, and for a Partnerfreigabe the start date (seconds) of the photos shared automatically. */
const albumMeta = (sk: SpaceKey, albumId: string, name: string, auto?: number) =>
  c.seal(sk.nk, c.utf8(JSON.stringify(auto !== undefined ? { n: name, a: auto } : { n: name })), `album:${albumId}`);

export function parseAlbumMeta(plain: string): { name: string; auto: number | undefined } {
  try {
    const o = JSON.parse(plain) as { n?: unknown; a?: unknown };
    if (o && typeof o === "object" && typeof o.n === "string") {
      return { name: o.n, auto: typeof o.a === "number" && Number.isFinite(o.a) && o.a >= 0 ? o.a : undefined };
    }
  } catch { /* an old plain name */ }
  return { name: plain, auto: undefined };
}

export interface PartnerPhoto { id: string; when: number; space: string; archived: boolean; sha: string | null; media: boolean }

/** Partnerfreigabe: my own photos/videos from [since] on that are not in the album yet ([done] = their ids), oldest first. */
export function partnerTodo(list: PartnerPhoto[], own: string, since: number, done: ReadonlySet<string>, max = 200): string[] {
  return list.filter((p) => p.space === own && p.media && !!p.sha && !p.archived && p.when >= since && !done.has(p.id))
    .sort((a, b) => a.when - b.when || (a.id < b.id ? -1 : 1)).slice(0, max).map((p) => p.id);
}

function keyOf(s: Session, albumId: string): SpaceKey {
  const sk = s.keys.spaces.get(spaceOf(albumId));
  if (!sk) throw new ApiError(404, "Album nicht gefunden.");
  return sk;
}

function checkPeople(s: Session, people: Person[]) {
  for (const p of people) if (!s.keys.trusted(p.name, p.pub)) throw new ApiError(409, `Der Schlüssel von ${p.name} hat sich geändert.`);
}

/** Space list and copy again (an album shared with me appears, one I left goes). */
export async function refresh(s: Session) {
  await s.keys.syncSpaces();
  await s.store.redecrypt();
  await s.store.sync();
}

/** New shared album with these persons and photos; returns its id. */
export async function createShared(s: Session, name: string, people: Person[], ids: string[], auto?: number): Promise<string> {
  checkPeople(s, people);
  const me = s.keys.pubRaw;
  if (!me) throw new ApiError(0, "Verschlüsselung noch nicht bereit.");
  const albumId = c.newId(), space = spaceOf(albumId);
  const kp = await c.newKeyPair();
  const sk = await SpaceKey.from(space, kp.d);
  await post("/api/store/spaces", { id: space, pub: c.b64(kp.pubRaw), wrap: await c.eciesWrap(me, sk.d, c.INFO_SPACE, `space:${space}`) });
  await request("PUT", `/api/store/albums/${albumId}`, { space, meta: await albumMeta(sk, albumId, name, auto), shared: true });
  await s.keys.syncSpaces();
  await addPeople(s, albumId, people);
  await addToShared(s, albumId, ids);
  return albumId;
}

/** Shares photos into the album; photos of the locked folder never. Returns how many are new there. */
export async function addToShared(s: Session, albumId: string, ids: string[]): Promise<number> {
  const sk = keyOf(s, albumId);
  let added = 0;
  for (const id of ids) {
    const n = s.store.node(id);
    if (!n || n.dir || s.store.isLocked(n) || !n.sha) continue;
    const newId = c.newId();
    const r = await post<{ id: string; created: boolean }>(`/api/store/nodes/${newId}/link`, await linkBody(n, sk, newId));
    if (r.created) added++;
  }
  await s.store.sync();
  return added;
}

export async function addPeople(s: Session, albumId: string, people: Person[]) {
  checkPeople(s, people);
  const sk = keyOf(s, albumId), space = spaceOf(albumId);
  for (const p of people) {
    await post(`/api/store/spaces/${space}/grant`, { member: p.name, wrap: await c.eciesWrap(c.unb64(p.pub), sk.d, c.INFO_SPACE, `space:${space}`) });
  }
  await s.keys.syncSpaces();
}

/** The owner takes a person out (the server refuses that person every later fetch). */
export async function removePerson(s: Session, albumId: string, name: string) {
  await request("DELETE", `/api/store/spaces/${spaceOf(albumId)}/members/${encodeURIComponent(name)}`);
  await s.keys.syncSpaces();
}

/** Leave an album someone else shared with me. */
export async function leave(s: Session, albumId: string) {
  await removePerson(s, albumId, s.keys.me);
  await refresh(s);
}

/** Take shared entries out of the album (own entries, or any as the owner); gone for everybody at once. */
export async function removeEntries(s: Session, ids: string[]) {
  for (let i = 0; i < ids.length; i += 1000) await post("/api/store/delete", { ids: ids.slice(i, i + 1000) });
  await s.store.sync();
}

/** Delete the whole shared album (owner only): entries and members go; the originals stay. */
export async function deleteShared(s: Session, albumId: string) {
  await request("DELETE", `/api/store/albums/${albumId}`);
  await refresh(s);
}

export async function renameShared(s: Session, albumId: string, name: string, auto?: number) {
  const sk = keyOf(s, albumId);
  await request("PUT", `/api/store/albums/${albumId}`, { space: spaceOf(albumId), meta: await albumMeta(sk, albumId, name, auto), shared: true });
  await s.store.sync();
}

/** Spaces whose key came, went or is different since `seen` (only their rows need decrypting again). */
export function changedSpaces(seen: ReadonlyMap<string, Uint8Array>, now: ReadonlyMap<string, Uint8Array>): Set<string> {
  const out = new Set<string>();
  const same = (a: Uint8Array, b: Uint8Array) => a.length === b.length && a.every((x, i) => x === b[i]);
  for (const [id, d] of now) { const o = seen.get(id); if (!o || !same(o, d)) out.add(id); }
  for (const id of seen.keys()) if (!now.has(id)) out.add(id);
  return out;
}

/**
 * Rows (id, space) of shared albums that left my album list: only rows that were here before that list was asked for
 * ([listedAt], 0 = list not loaded -> none). An album shared with me after that simply is not in the list yet.
 */
export function vanished(rows: Iterable<[string, string]>, known: { has(space: string): boolean }, listedAt: number,
  rowAt: ReadonlyMap<string, number>): string[] {
  if (!listedAt) return [];
  const out: string[] = [];
  for (const [id, space] of rows) if (space.startsWith("album:") && !known.has(space) && (rowAt.get(id) ?? 0) < listedAt) out.push(id);
  return out;
}
