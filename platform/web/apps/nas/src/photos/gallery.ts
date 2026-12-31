/**
 * The gallery as in the BCC Gallerie app: own + family photos and videos, favorites/archive, exact duplicates
 * (Duplicates.kt), uploads into Galerie/JJJJ/MM. Pure logic only (tested in Node).
 */
import { parseRecipe, pasteRecipe, type Recipe } from "./editor/recipe";

export const GALLERY_ROOT = "Galerie";

const IMG = ["jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "heif", "avif", "dng", "tif", "tiff"];
const VID = ["mp4", "m4v", "mov", "webm", "mkv", "3gp", "avi"];
const ext = (name: string) => name.toLowerCase().split(".").pop() ?? "";

export const isVideo = (name: string, mime: string | null) => (mime ? mime.startsWith("video/") : false) || VID.includes(ext(name));
export const isImage = (name: string, mime: string | null) => (mime ? mime.startsWith("image/") : false) || IMG.includes(ext(name));
export const isMedia = (name: string, mime: string | null) => isImage(name, mime) || isVideo(name, mime);

export interface Photo {
  id: string; name: string; path: string; space: string; size: number; mime: string | null; sha: string | null; video: boolean;
  /** seconds: when taken (or the file time), when added to the NAS */
  when: number; added: number;
  favorite: boolean; archived: boolean;
  w?: number; h?: number; dur?: number; cam?: string;
  /** where it was taken (EXIF GPS), for Rückblicke trips */
  lat?: number; lon?: number;
  /** written by the person (Infos bearbeiten) */
  place?: string; desc?: string;
  /** edits: this is an edited version of `orig`; `hiddenBy` = the edited version that replaced this original */
  orig?: string; hiddenBy?: string; edit?: unknown;
  /** set by withEdits: the original is still there (not in the trash) */
  canRevert?: boolean;
  /** who put it there (shared albums: "Geteilt von …") */
  by?: string;
  /** photo colour (meta.x.col, 0xRRGGBB): only newer uploads carry it */
  color?: number;
}

/** The photo colour stored in meta.x (optional; old uploads have none). */
export function colOf(x: Record<string, unknown> | undefined): number | undefined {
  const v = x?.col;
  return typeof v === "number" && Number.isInteger(v) && v >= 0 && v <= 0xffffff ? v : undefined;
}

/** Name of an edited copy: IMG_1.HEIC -> IMG_1_bearbeitet.jpg, then _bearbeitet_2 ... (`taken` = names in lower case). */
export function editedName(name: string, taken: Set<string>, ext = "jpg"): string {
  const dot = name.lastIndexOf(".");
  const stem = (dot > 0 ? name.slice(0, dot) : name).replace(/_bearbeitet(_\d+)?$/, "");
  let out = `${stem}_bearbeitet.${ext}`;
  for (let i = 2; taken.has(out.toLowerCase()); i++) out = `${stem}_bearbeitet_${i}.${ext}`;
  return out;
}

/** Name of a still from a video: clip.mp4 -> clip_standbild.jpg, then _standbild_2 ... */
export function frameName(name: string, taken: Set<string>): string {
  const dot = name.lastIndexOf(".");
  const stem = dot > 0 ? name.slice(0, dot) : name;
  let out = `${stem}_standbild.jpg`;
  for (let i = 2; taken.has(out.toLowerCase()); i++) out = `${stem}_standbild_${i}.jpg`;
  return out;
}

/** What saving an edit does to the store. `orig` = the base the new version points to, `hide` = node that gets
 *  x.hiddenBy, `trash` = older version that goes to the trash. Edits chain to the original only while it is there
 *  (canRevert); otherwise the shown version is the new base and nothing is thrown away. */
export function editPlan(photo: Pick<Photo, "id" | "orig" | "canRevert">, replace: boolean): { orig: string; hide: string | null; trash: string | null } {
  const fromOrig = !!photo.orig && photo.canRevert === true;
  const orig = fromOrig ? photo.orig! : photo.id;
  if (!replace) return { orig, hide: null, trash: null };
  return { orig, hide: orig, trash: fromOrig ? photo.id : null };
}

/** meta.x of a new version: the original's photo data (time, place, camera), the new pixel size, and the link back. */
export function versionX(ox: Record<string, unknown> | undefined, w: number, h: number,
                         link?: { orig?: string; edit: unknown }): Record<string, unknown> {
  const x: Record<string, unknown> = {};
  for (const k of ["taken", "tz", "lat", "lon", "cam", "desc", "place"]) if (ox && ox[k] !== undefined && ox[k] !== null) x[k] = ox[k];
  x.w = w; x.h = h;
  if (link?.orig) x.orig = link.orig;
  if (link) x.edit = link.edit;          // a copy keeps its recipe too, so "Bearbeitung kopieren" works on it
  return x;
}

export interface InfoEdit { taken?: number; place?: string; desc?: string }

/** Photo info edited by the person (date, place name, description) merged into the meta x; empty text removes it. */
export function withInfo(ox: Record<string, unknown> | undefined, e: InfoEdit): Record<string, unknown> {
  const x: Record<string, unknown> = { ...(ox ?? {}) };
  if (e.taken !== undefined && Number.isFinite(e.taken) && e.taken > 0) x.taken = Math.floor(e.taken);
  const text = (k: "place" | "desc", v: string | undefined, max: number) => {
    if (v === undefined) return;
    const t = v.trim().slice(0, max);
    if (t) x[k] = t; else delete x[k];
  };
  text("place", e.place, 200);
  text("desc", e.desc, 2000);
  return x;
}

/** Info can be edited where the photo is mine to change: not in a shared album (that entry belongs to who shared it). */
export const canEditInfo = (p: Photo) => !p.space.startsWith("album:");

/** Hides originals that an edited version replaced (only while that version is there) and marks which versions can go back. */
export function withEdits(items: Photo[]): Photo[] {
  const ids = new Set(items.map((p) => p.id));
  return items.filter((p) => !(p.hiddenBy && ids.has(p.hiddenBy)))
    .map((p) => (p.orig ? { ...p, canRevert: ids.has(p.orig) } : p));
}

/** Copies to remove: same content in the same space; kept is favorite > not archived > added first > shortest path.
 *  The family space is shared (albums) and never counts. */
export function extraCopies(items: Photo[]): Photo[] {
  const groups = new Map<string, Photo[]>();
  for (const p of items) {
    if (!p.sha || p.space === "family") continue;
    const k = `${p.space}\u0000${p.sha}`;
    (groups.get(k) ?? groups.set(k, []).get(k)!).push(p);
  }
  const out: Photo[] = [];
  for (const g of groups.values()) {
    if (g.length < 2) continue;
    const keep = [...g].sort((a, b) => Number(a.favorite ? 0 : 1) - Number(b.favorite ? 0 : 1) || Number(a.archived) - Number(b.archived)
      || a.added - b.added || a.path.length - b.path.length || (a.path < b.path ? -1 : a.path > b.path ? 1 : 0))[0];
    out.push(...g.filter((p) => p !== keep));
  }
  return out;
}

const MONTHS = ["Januar", "Februar", "März", "April", "Mai", "Juni", "Juli", "August", "September", "Oktober", "November", "Dezember"];

/** Newest first, grouped by month (local time of this browser). */
export function months(items: Photo[]): { key: string; title: string; items: Photo[] }[] {
  const sorted = [...items].sort((a, b) => b.when - a.when || (a.name < b.name ? -1 : 1));
  const out: { key: string; title: string; items: Photo[] }[] = [];
  for (const p of sorted) {
    const d = new Date(p.when * 1000);
    const key = `${d.getFullYear()}-${d.getMonth()}`;
    if (out[out.length - 1]?.key !== key) out.push({ key, title: `${MONTHS[d.getMonth()]} ${d.getFullYear()}`, items: [] });
    out[out.length - 1].items.push(p);
  }
  return out;
}

/** Zoom levels of the photo grid (like the app): tile size on wide screens, columns on phones; the last shows years. */
export const ZOOM: { tile: number; cols: number; years?: boolean }[] = [
  { tile: 260, cols: 2 }, { tile: 200, cols: 3 }, { tile: 150, cols: 4 }, { tile: 110, cols: 5 }, { tile: 72, cols: 8, years: true },
];
export const zoomStep = (z: number, d: number) => Math.max(0, Math.min(ZOOM.length - 1, Math.min(z, ZOOM.length - 1) + d));

/** Photos by year, newest first (zoomed out all the way). */
export function years(items: Photo[]): { key: string; title: string; items: Photo[] }[] {
  const sorted = [...items].sort((a, b) => b.when - a.when || (a.name < b.name ? -1 : 1));
  const out: { key: string; title: string; items: Photo[] }[] = [];
  for (const p of sorted) {
    const y = String(new Date(p.when * 1000).getFullYear());
    if (out[out.length - 1]?.key !== y) out.push({ key: y, title: y, items: [] });
    out[out.length - 1].items.push(p);
  }
  return out;
}

/** Folder for an upload, like the app's backup: Galerie/2026/03 (local time). */
export function galleryDir(when: number): string {
  const d = new Date(when * 1000);
  return `${GALLERY_ROOT}/${d.getFullYear()}/${String(d.getMonth() + 1).padStart(2, "0")}`;
}

/** EXIF DateTimeOriginal of a JPEG (local wall time -> seconds in this browser's zone), or null. Only reads the header. */
export function exifTaken(b: Uint8Array): number | null {
  if (b.length < 4 || b[0] !== 0xff || b[1] !== 0xd8) return null;
  let i = 2;
  while (i + 4 <= b.length) {
    if (b[i] !== 0xff) return null;
    const marker = b[i + 1], len = (b[i + 2] << 8) | b[i + 3];
    if (marker === 0xda || marker === 0xd9) return null;
    if (marker === 0xe1 && b[i + 4] === 0x45 && b[i + 5] === 0x78 && b[i + 6] === 0x69 && b[i + 7] === 0x66) return tiffDate(b.subarray(i + 10, i + 2 + len));
    i += 2 + len;
  }
  return null;
}

function tiffDate(t: Uint8Array): number | null {
  if (t.length < 8) return null;
  const le = t[0] === 0x49;
  const u16 = (o: number) => (o + 2 > t.length ? -1 : le ? t[o] | (t[o + 1] << 8) : (t[o] << 8) | t[o + 1]);
  const u32 = (o: number) => (o + 4 > t.length ? -1 : le ? (t[o] | (t[o + 1] << 8) | (t[o + 2] << 16)) + t[o + 3] * 0x1000000
    : t[o] * 0x1000000 + ((t[o + 1] << 16) | (t[o + 2] << 8) | t[o + 3]));
  const find = (ifd: number, tag: number): number => {
    if (ifd < 0) return -1;
    const n = u16(ifd);
    for (let k = 0; n > 0 && k < n && k < 500; k++) {
      const e = ifd + 2 + k * 12;
      if (u16(e) === tag) return e;
    }
    return -1;
  };
  const ifd0 = u32(4);
  if (ifd0 < 0) return null;
  let str: number = -1;
  const sub = find(ifd0, 0x8769);
  if (sub >= 0) { const e = find(u32(sub + 8), 0x9003); if (e >= 0) str = u32(e + 8); }
  if (str < 0) { const e = find(ifd0, 0x0132); if (e >= 0) str = u32(e + 8); }
  if (str < 0 || str + 19 > t.length) return null;
  const s = String.fromCharCode(...t.subarray(str, str + 19));
  const m = /^(\d{4}):(\d{2}):(\d{2}) (\d{2}):(\d{2}):(\d{2})$/.exec(s);
  if (!m || m[1] === "0000") return null;
  const ms = new Date(+m[1], +m[2] - 1, +m[3], +m[4], +m[5], +m[6]).getTime();
  return Number.isNaN(ms) ? null : Math.floor(ms / 1000);
}

// ---------------------------------------------------------------- editing several photos
/** what the editor can open: own photos and the locked folder (family photos belong to someone else) */
const EDITABLE = ["image/jpeg", "image/png", "image/webp"];
export const canEditPhoto = (p: Photo, ownSpace: string) =>
  !p.video && !!p.mime && EDITABLE.includes(p.mime) && (p.space === ownSpace || p.space.startsWith("locked:"));

const VIDEO_EDITABLE = ["video/mp4", "video/quicktime", "video/3gpp", "video/webm"];
/** Own videos only: the edited video is made in a temporary private file, which the locked folder must never have. */
export const canEditVideo = (p: Photo, ownSpace: string) =>
  p.video && !!p.mime && VIDEO_EDITABLE.includes(p.mime) && p.space === ownSpace;
/** A still stays in memory until it is stored, so the locked folder may have it too. */
export const canFrame = (p: Photo, ownSpace: string) => p.video && (p.space === ownSpace || p.space.startsWith("locked:"));

/** "Bearbeitung einfügen": the chosen photos that can take a pasted edit. */
export const pasteTargets = (chosen: Photo[], ownSpace: string): Photo[] => chosen.filter((p) => canEditPhoto(p, ownSpace));

/** The recipe a pasted edit gives `p`: an edited version keeps its crop, turn and drawing (it is re-made from its
 *  original); a plain photo, or one whose original is gone, starts from nothing. */
export function pasteFor(p: Photo, clip: Recipe): Recipe {
  const base = p.orig && p.canRevert && p.edit ? parseRecipe(p.edit) : parseRecipe({});
  return pasteRecipe(base, clip);
}

/** Suggested name of a new shared album: the date (range) of its photos, as in Google Photos. `whens` in seconds. */
export function shareName(whens: number[]): string {
  if (!whens.length) return "Geteiltes Album";
  const a = new Date(Math.min(...whens) * 1000), b = new Date(Math.max(...whens) * 1000);
  const day = (d: Date) => `${d.getDate()}.`, month = (d: Date) => MONTHS[d.getMonth()];
  if (a.getFullYear() !== b.getFullYear()) return `${day(a)} ${month(a)} ${a.getFullYear()} – ${day(b)} ${month(b)} ${b.getFullYear()}`;
  if (a.getMonth() !== b.getMonth()) return `${day(a)} ${month(a)} – ${day(b)} ${month(b)} ${b.getFullYear()}`;
  if (a.getDate() !== b.getDate()) return `${day(a)}–${day(b)} ${month(b)} ${b.getFullYear()}`;
  return `${day(a)} ${month(a)} ${a.getFullYear()}`;
}
