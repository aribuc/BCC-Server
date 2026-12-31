/** The gallery on the encrypted store (all decrypted here in the browser). */
import { ApiError } from "@ui/api";
import { photoColor } from "@ui/photoColor";
import * as session from "../e2e/session";
import type { Album, Node } from "../e2e/store";
import { previews } from "../backend";
import * as share from "../e2e/share";
import type { Person } from "../e2e/share";
import { loadKept } from "./cleanup";
import { canEditInfo, colOf, exifTaken, galleryDir, isMedia, isVideo, withEdits, withInfo, type InfoEdit, type Photo } from "./gallery";
import type { MemPhoto } from "./memories";

const st = () => {
  const s = session.current();
  if (!s) throw new ApiError(0, "Die Fotos gibt es nur mit dem verschlüsselten Speicher.");
  return s;
};
export const available = () => !!session.current();

export async function photos(): Promise<Photo[]> {
  const s = st();
  await s.sync();
  const own = s.ownSpace;
  return withEdits(s.files().filter((n) => (n.space === own || n.space === "family") && isMedia(n.name, n.mime)).map((n) => toPhoto(n)));
}

/** What the timeline shows: never anything of the locked folder, no archived photos. */
export const timeline = (list: Photo[]) => list.filter((p) => !p.space.startsWith("locked:") && !p.archived);

/** Rückblicke input: timeline photos (no shared albums, no replaced originals), oldest first, day in local time. */
export function memoryInput(list: Photo[]): MemPhoto[] {
  return timeline(list).filter((p) => !p.space.startsWith("album:") && !p.hiddenBy).sort((a, b) => a.when - b.when).map((p) => {
    const t = new Date(p.when * 1000);
    const day = `${t.getFullYear()}-${String(t.getMonth() + 1).padStart(2, "0")}-${String(t.getDate()).padStart(2, "0")}`;
    return { id: p.id, day, lat: p.lat !== undefined && p.lon !== undefined ? p.lat : undefined, lon: p.lat !== undefined && p.lon !== undefined ? p.lon : undefined, fav: p.favorite };
  });
}

// ------------------------------------------------------------ locked folder
export const ownSpace = () => st().ownSpace;
/** Photos of the open locked folder (empty while locked). */
export function lockedPhotos(): Photo[] { return withEdits(st().lockedFiles().map((n) => toPhoto(n))); }

/** Into the locked folder; opens it first (Windows Hello) when needed. */
export async function moveToLocked(ids: string[]) {
  const s = st();
  if (!s.lockedOpen) {
    const state = (await session.lockedKeys()?.look())?.state;
    if (state !== "ready") throw new ApiError(0, state === "none"
      ? "Richte zuerst den gesperrten Ordner ein (Fotos › Gesperrt)."
      : "Dieser Browser hat noch keinen Zugang zum gesperrten Ordner (Fotos › Gesperrt).");
    await session.unlockLocked("hello");
  }
  try { await s.moveToLocked(ids); } finally { session.forgetInWorker(); }      // the worker had these as normal files
}

export async function moveFromLocked(ids: string[]) {
  const s = st();
  try { await s.moveFromLocked(ids); } finally { session.forgetInWorker(); }
}

function toPhoto(n: Node): Photo {
  const s = st();
  const f = s.flag(n.id);
  const x = (n.meta.x ?? {}) as Record<string, unknown>;
  const pos = (k: string) => (typeof x[k] === "number" && (x[k] as number) > 0 ? (x[k] as number) : undefined);
  const deg = (k: string, max: number) => (typeof x[k] === "number" && Number.isFinite(x[k]) && Math.abs(x[k] as number) <= max ? (x[k] as number) : undefined);
  return {
    id: n.id, name: n.name, path: s.pathOf(n), space: n.space, size: n.size, mime: n.mime, sha: n.sha, video: isVideo(n.name, n.mime),
    when: n.taken ?? n.mtime, added: n.createdAt, favorite: f.favorite, archived: f.archived,
    w: pos("w"), h: pos("h"), dur: pos("dur"), cam: typeof x.cam === "string" && x.cam ? x.cam : undefined,
    orig: typeof x.orig === "string" ? x.orig : undefined, hiddenBy: typeof x.hiddenBy === "string" ? x.hiddenBy : undefined,
    edit: x.edit ?? undefined, by: n.by ?? undefined, lat: deg("lat", 90), lon: deg("lon", 180),
    place: typeof x.place === "string" && x.place ? x.place : undefined, desc: typeof x.desc === "string" && x.desc ? x.desc : undefined,
    color: colOf(x),
  };
}

// Colours of older photos (no x.col), worked out here from their preview; only in this tab's memory.
const seenColors = new Map<string, number>();
const MAX_SEEN = 20000;
/** The photo's colour: stored with it, or worked out from its preview earlier. */
export function colorOf(p: Photo): number | undefined { return p.color ?? seenColors.get(p.id); }
export function rememberColor(id: string, rgb: number) {
  if (seenColors.size >= MAX_SEEN) seenColors.delete(seenColors.keys().next().value as string);
  seenColors.set(id, rgb);
}

/** Colour of a picture file for x.col: drawn tiny (≤ 64 px), muted (photoColor). */
async function fileColor(file: File): Promise<number | undefined> {
  try {
    const bmp = await createImageBitmap(file, { resizeWidth: 64, resizeQuality: "low" });
    const cv = new OffscreenCanvas(bmp.width, bmp.height);
    const g = cv.getContext("2d");
    if (!g) return undefined;
    g.drawImage(bmp, 0, 0);
    bmp.close();
    return photoColor(g.getImageData(0, 0, cv.width, cv.height).data);
  } catch { return undefined; }
}

/** Infos bearbeiten: date, place, description into the photo's meta. */
export async function setInfo(p: Photo, e: InfoEdit) {
  if (!canEditInfo(p)) throw new ApiError(0, "Die Infos eines geteilten Fotos ändert nur, wer es geteilt hat.");
  await st().setX(p.id, (x) => withInfo(x, e));
}

export async function albums(): Promise<Album[]> { const s = st(); await s.sync(); return s.albums(); }

export const thumb = (p: Photo, size = 256, more = "") => session.thumbUrlFor(p, size, more);
export function original(p: Photo, download = false) {
  const n = st().node(p.id);
  return n ? session.fileUrlFor(n, download) : "about:blank";
}

export const setFavorite = (p: Photo, on: boolean) => st().setFlag(p.id, { favorite: on });

export function setArchived(p: Photo, on: boolean) {
  if (p.space.startsWith("locked:")) return Promise.reject(new ApiError(0, "Gesperrte Fotos lassen sich nicht archivieren."));
  return st().setFlag(p.id, { archived: on });
}

/** Archived photos (own + family), never anything of the locked folder (photos() does not list it). */
export const archive = (list: Photo[]) => list.filter((p) => p.archived && !p.space.startsWith("locked:"));

/** Cleanup suggestions the person kept ("Behalten"): ids, encrypted pref "cleanup-kept". Rejects when the read fails. */
export const keptIds = () => loadKept(() => st().prefs.get<string[]>("cleanup-kept"));
/** Adds to "cleanup-kept" with a version check (another device may keep photos at the same time: the sets are merged). */
export async function addKept(ids: string[]): Promise<Set<string>> {
  const got = await st().prefs.update<string[]>("cleanup-kept", (cur) => {
    const have = new Set(Array.isArray(cur) ? cur.filter((x) => typeof x === "string") : []);
    return ids.some((i) => !have.has(i)) ? [...new Set([...have, ...ids])] : null;
  });
  return new Set(Array.isArray(got) ? got : []);
}

/** Into the trash (30 days, restore in "Papierkorb" of the app or here). */
export async function toTrash(ids: string[]) {
  await st().trashPhotos(ids);
}

/** Upload into Galerie/JJJJ/MM of the photo date; content that is already there is skipped. */
export async function uploadPhoto(file: File, progress: (n: number) => void, signal: AbortSignal): Promise<"done" | "known"> {
  if (!isMedia(file.name, file.type || null)) throw new ApiError(400, "Kein Foto oder Video.");
  let taken: number | null = null;
  if (/^image\/jpe?g$/.test(file.type) || /\.jpe?g$/i.test(file.name)) {
    try { taken = exifTaken(new Uint8Array(await file.slice(0, 256 * 1024).arrayBuffer())); } catch { /* no date */ }
  }
  const when = taken ?? Math.floor(file.lastModified / 1000);
  const col = (file.type || "").startsWith("image/") || /\.(jpe?g|png|webp|heic|heif|gif|avif)$/i.test(file.name) ? await fileColor(file) : undefined;
  return st().upload(galleryDir(when), file, progress, signal, previews, { taken: when, ...(col !== undefined ? { x: { col } } : {}) });
}

// ------------------------------------------------------------ shared albums (only family persons)
export type { Person };
const ses = (): share.Session => {
  const keys = session.currentKeys();
  if (!keys) throw new ApiError(0, "Verschlüsselung noch nicht bereit.");
  return { keys, store: st() };
};
export const me = () => ses().keys.me;
export const isShared = (a: Album) => a.space.startsWith("album:");
/** Owner and members of a shared album (from the space list). */
export function sharedInfo(albumId: string): { owner: string; members: string[] } {
  return ses().keys.albumSpaces.get(`album:${albumId}`) ?? { owner: "", members: [] };
}
/** Photos and videos of a shared album (never in the timeline). */
export function sharedPhotos(albumId: string): Photo[] {
  return st().files().filter((n) => n.space === `album:${albumId}` && isMedia(n.name, n.mime)).map((n) => toPhoto(n));
}
/** Partnerfreigabe: start (shared album with one person; my photos from [since] on go in by themselves). */
export async function createPartner(person: Person, since: number): Promise<string> {
  return share.createShared(ses(), `Partnerfreigabe mit ${person.name}`, [person], [], since);
}

let partnerRun: Promise<number> | null = null;
/** Puts my new photos into my Partnerfreigaben (one run at a time; up to 200 per album and run). Returns how many. */
export function syncPartner(list: Photo[]): Promise<number> {
  partnerRun ??= (async () => {
    const s = st();
    let added = 0;
    for (const a of await s.albums()) {
      if (a.auto === undefined || a.owner !== me() || !isShared(a)) continue;
      const done = new Set(s.files().filter((n) => n.space === a.space && n.src).map((n) => n.src as string));
      const ids = share.partnerTodo(list.map((p) => ({ id: p.id, when: p.when, space: p.space, archived: p.archived || !!p.hiddenBy, sha: p.sha, media: true })),
        s.ownSpace, a.auto, done);
      if (ids.length) added += await share.addToShared(ses(), a.id, ids);
    }
    return added;
  })().finally(() => { partnerRun = null; });
  return partnerRun;
}

/** Shared albums I am in, after reloading the space list (an album shared with me appears, one I left goes). */
export async function sharedAlbums(): Promise<Album[]> {
  await share.refresh(ses());
  return (await st().albums()).filter(isShared);
}
/** Photos that may be shared: not locked, not already an entry of a shared album. */
export const shareable = (p: Photo) => !p.space.startsWith("locked:") && !p.space.startsWith("album:") && !!p.sha;
export const persons = () => share.persons();
export const createShared = (name: string, people: Person[], ids: string[]) => share.createShared(ses(), name, people, ids);
export const addToShared = (albumId: string, ids: string[]) => share.addToShared(ses(), albumId, ids);
export const addPeople = (albumId: string, people: Person[]) => share.addPeople(ses(), albumId, people);
export const removePerson = (albumId: string, name: string) => share.removePerson(ses(), albumId, name);
export const leaveShared = (albumId: string) => share.leave(ses(), albumId);
export const removeEntries = (ids: string[]) => share.removeEntries(ses(), ids);
export const deleteShared = (albumId: string) => share.deleteShared(ses(), albumId);
export const renameShared = (albumId: string, name: string, auto?: number) => share.renameShared(ses(), albumId, name, auto);
/** May I take this entry out of the shared album? (my own entries; the owner any) */
export function canRemoveShared(p: Photo, albumId: string): boolean {
  const m = me();
  return p.by === m || sharedInfo(albumId).owner === m;
}
