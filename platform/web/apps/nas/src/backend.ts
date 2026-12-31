/**
 * One place for everything the views do with files. All of it happens here in the browser: the files live in
 * the end-to-end encrypted store, the server only sees encrypted blocks.
 */
import { ApiError } from "@ui/api";
import * as session from "./e2e/session";
import { AREAS, BACKUP } from "./e2e/store";
import { parent } from "./lib";
import type { Item, Listing, TrashItem } from "./lib";
import { isAvi } from "./video/avi";
import { DIM, visit } from "./video/still";

/** The open store - App.tsx only shows the file views once it is open. */
function st() {
  const s = session.current();
  if (!s) throw new ApiError(401, "Bitte melde dich neu an.");
  return s;
}

function checkName(name: string) {
  if (!name || name.includes("/") || name === "." || name === "..") throw new ApiError(400, "Ungültiger Name.");
}

/** A folder with the name of an area would vanish from "Meine Dateien". */
function checkArea(dir: string, name: string) {
  if (dir === "" && AREAS.includes(name)) throw new ApiError(400, `„${name}“ gibt es schon als eigenen Bereich. Bitte nimm einen anderen Namen.`);
}

export async function list(path: string): Promise<Listing> {
  const s = st();
  await s.sync();
  const items = s.list(path);
  if (!items) throw new ApiError(404, "Ordner nicht gefunden.");
  return { path, items };
}

export async function search(text: string): Promise<Item[]> {
  const s = st();
  await s.sync();
  return s.search(text);
}

export async function mkdir(path: string, name: string) { checkName(name); checkArea(path, name); await st().mkdir(path, name); }
export async function rename(path: string, name: string) {
  checkName(name);
  if (st().find(path)?.dir) checkArea(parent(path), name);
  await st().rename(path, name);
}
export async function remove(paths: string[]) { await st().delete(paths); }

export async function move(paths: string[], dest: string) {
  for (const p of paths) if (dest === p || dest.startsWith(p + "/")) throw new ApiError(400, "Ein Ordner kann nicht in sich selbst verschoben werden.");
  await st().move(paths, dest);
}

// ------------------------------------------------------------ trash
export async function trash(): Promise<{ items: TrashItem[]; days: number }> {
  const s = st();
  await s.sync();
  return { items: s.trash(), days: 30 };
}
export async function restore(id: string) { await st().restore(id); }
export async function purge(id: string) { await st().purge(id); }
export async function emptyTrash() { await st().emptyTrash(); }

// ------------------------------------------------------------ phone backups (own space, folder "Handy-Backup")
export async function backups(path: string): Promise<Listing> {
  const s = st();
  await s.sync();
  return { path, items: s.list(path ? `${BACKUP}/${path}` : BACKUP) ?? [] };
}
export const backupPath = (p: string) => `${BACKUP}/${p}`;

// ------------------------------------------------------------ URLs (the worker decrypts /e2e/... in the browser)
/** Download (inline=false) or show in the page. */
export function fileUrl(path: string, inline = false): string {
  const n = st().find(path);
  return n ? session.fileUrlFor(n, !inline) : "about:blank";
}

/** null = no preview picture (the view shows an icon). */
export function thumbUrl(path: string, size: number): string | null {
  const n = st().find(path);
  return n ? session.thumbUrlFor(n, size) : null;
}

/** The file at this path, for what works with the file itself. */
export const idOf = (path: string): string | undefined => st().find(path)?.id;

const SHOWABLE = ["image/png", "image/jpeg", "image/gif", "image/webp", "image/avif", "image/bmp"];
/** Big picture for the preview: the original when the browser can show it, otherwise the 1024 preview. */
export function pictureUrl(path: string): string {
  const n = st().find(path);
  if (!n) return "about:blank";
  return SHOWABLE.includes(session.mimeOf(n)) ? session.fileUrlFor(n, false) : session.thumbUrlFor(n, 1024);
}

/** Longer texts are shown up to here; somebody may have a log file of many gigabytes. */
export const TEXT_MAX = 2 * 1024 * 1024;
export async function beginning(path: string): Promise<string> {
  const r = await fetch(fileUrl(path, true), { credentials: "same-origin", headers: { Range: `bytes=0-${TEXT_MAX - 1}` } });
  if (r.status === 416) return "";                              // an empty file
  if (!r.ok) throw new Error("Konnte nicht geladen werden.");
  return r.text();
}

/** CSV/TSV table, read and split here in the browser. */
export async function table(path: string): Promise<string[][]> {
  const text = await beginning(path);
  return parseCsv(text, /\.tsv$/i.test(path) ? "	" : guessSep(text)).slice(0, 500).map((row) => row.slice(0, 50));
}

function guessSep(text: string) {
  const line = text.split("\n", 1)[0] ?? "";
  const count = (c: string) => line.split(c).length;
  return [";", ",", "\t"].reduce((a, b) => (count(b) > count(a) ? b : a), ",");
}

export function parseCsv(text: string, sep: string): string[][] {
  const rows: string[][] = [];
  let row: string[] = [], cell = "", quoted = false;
  for (let i = 0; i < text.length; i++) {
    const ch = text[i];
    if (quoted) {
      if (ch === '"') { if (text[i + 1] === '"') { cell += '"'; i++; } else quoted = false; }
      else cell += ch;
    } else if (ch === '"' && cell === "") quoted = true;
    else if (ch === sep) { row.push(cell); cell = ""; }
    else if (ch === "\n") { row.push(cell.replace(/\r$/, "")); rows.push(row); row = []; cell = ""; }
    else cell += ch;
  }
  if (cell || row.length) { row.push(cell.replace(/\r$/, "")); rows.push(row); }
  return rows;
}

// ------------------------------------------------------------ upload
export function upload(dir: string, file: File, progress: (loaded: number) => void, signal: AbortSignal, again = false): Promise<unknown> {
  const s = st();
  if (!file.name || file.name.includes("/")) return Promise.reject(new ApiError(400, "Ungültiger Name."));
  return s.upload(dir, file, progress, signal, previews, undefined, again);
}

const PICTURES = ["image/jpeg", "image/png", "image/webp", "image/gif", "image/bmp", "image/avif"];

/** Preview pictures (256 / 1024, JPEG) are made here, before encrypting – the server cannot see the photo. */
export async function previews(file: File): Promise<Map<number, Blob>> {
  if (isAvi(file.name, file.type)) return aviPreviews(file);
  const type = session.mimeOf({ mime: file.type, name: file.name });
  if (type.startsWith("video/")) {
    const url = URL.createObjectURL(file);
    try { return await videoPreviews(url, 10_000); } finally { URL.revokeObjectURL(url); }
  }
  if (!PICTURES.includes(type) || file.size > 80 * 1024 * 1024) return new Map();
  let bmp: ImageBitmap;
  try { bmp = await createImageBitmap(file, { imageOrientation: "from-image" }); } catch { return new Map(); }
  try { return await shrink(bmp, bmp.width, bmp.height); } finally { bmp.close(); }
}

/** The two sizes of a picture that is to be shown `w` × `h`. */
async function shrink(source: CanvasImageSource, w: number, h: number): Promise<Map<number, Blob>> {
  const out = new Map<number, Blob>();
  for (const size of [256, 1024]) {
    const f = Math.min(1, size / Math.max(w, h));
    const cw = Math.max(1, Math.round(w * f)), ch = Math.max(1, Math.round(h * f));
    const canvas = document.createElement("canvas");
    canvas.width = cw; canvas.height = ch;
    const g = canvas.getContext("2d");
    if (!g) break;
    g.drawImage(source, 0, 0, cw, ch);
    const blob = await new Promise<Blob | null>((r) => canvas.toBlob(r, "image/jpeg", 0.82));
    if (blob) out.set(size, blob);
  }
  return out;
}

/** AVI: the browser cannot read it, our own player can. Only parts of the file are read, so it may be of any size. */
export async function aviPreviews(from: File | { url: string; size: number }): Promise<Map<number, Blob>> {
  const { stillOf } = await import("./video/player");
  const still = await stillOf(from);
  if (!still) return new Map();
  try { return await shrink(still.image, Math.round(still.info.height * still.info.shape), still.info.height); } finally { still.image.close(); }
}

/** Any other video, at an address: the browser itself shows a picture of it. Empty when it cannot. */
export async function videoPreviews(url: string, ms: number): Promise<Map<number, Blob>> {
  let made = new Map<number, Blob>(), most = -1;
  await visit(url, ms, async (v, light) => {
    if (light > most) { most = light; made = await shrink(v, v.videoWidth, v.videoHeight); }
    return light >= DIM;
  });
  return made;
}
