/**
 * Proportions (width / height) of photos that carry no size: uploads of this website store none. They are learned from the
 * loaded preview and remembered on this device, so the next visit has the right shapes before anything is loaded.
 * Kept per photo: a 32-bit hash of its id and one byte. No ids, names or dates; nothing of the locked folder.
 */
import type { Photo } from "./gallery";

/** what we assume until we know better: phones take 4:3 photos and 16:9 videos */
const GUESS = 4 / 3, GUESS_VIDEO = 16 / 9;
/** one byte for 1:5 … 5:1, evenly in steps of about 1.3 % */
const LOW = Math.log(0.2), SPAN = Math.log(5) - LOW;
export const toByte = (r: number) => Math.max(1, Math.min(255, Math.round(((Math.log(r) - LOW) / SPAN) * 254) + 1));
export const fromByte = (b: number) => Math.exp(((b - 1) / 254) * SPAN + LOW);

/** FNV-1a, 32 bit */
export function hash(id: string): number {
  let h = 0x811c9dc5;
  for (let i = 0; i < id.length; i++) h = Math.imul(h ^ id.charCodeAt(i), 0x01000193);
  return h >>> 0;
}

const MAX = 40_000;
export function pack(m: Map<number, number>): string {
  const list = [...m].slice(-MAX), b = new Uint8Array(list.length * 5), v = new DataView(b.buffer);
  list.forEach(([h, r], i) => { v.setUint32(i * 5, h); b[i * 5 + 4] = r; });
  let s = "";
  for (let i = 0; i < b.length; i += 8190) s += btoa(String.fromCharCode(...b.subarray(i, i + 8190)));      // 8190 = multiple of 3: parts can be joined
  return s;
}
export function unpack(s: string | null): Map<number, number> {
  const m = new Map<number, number>();
  if (!s) return m;
  try {
    const raw = atob(s);
    for (let i = 0; i + 5 <= raw.length; i += 5)
      m.set(((raw.charCodeAt(i) << 24) | (raw.charCodeAt(i + 1) << 16) | (raw.charCodeAt(i + 2) << 8) | raw.charCodeAt(i + 3)) >>> 0, raw.charCodeAt(i + 4));
  } catch { /* damaged: learn again */ }
  return m;
}

// ------------------------------------------------------------ this device's memory
const locked = (p: Photo) => p.space.startsWith("locked:");
let known = new Map<number, number>();
/** locked folder: only while this tab lives */
const secret = new Map<string, number>();
let slot = "";
let timer: ReturnType<typeof setTimeout> | undefined;

/** Reads what this device knows about the photos of `me` (once per person). */
export function openRatios(me: string) {
  const key = `bcc-fotos-form:${me}`;
  if (slot === key) return;
  slot = key;
  try { known = unpack(localStorage.getItem(key)); } catch { known = new Map(); }
}

function save() {
  timer = undefined;
  try { localStorage.setItem(slot, pack(known)); } catch { /* private window or full: works without */ }
}
if (typeof window !== "undefined") window.addEventListener("pagehide", () => { if (timer) { clearTimeout(timer); save(); } });

/** true when the shape is really known (from the photo itself or learned earlier) */
export const hasRatio = (p: Photo) => !!(p.w && p.h) || (locked(p) ? secret.has(p.id) : known.has(hash(p.id)));

export function ratioOf(p: Photo): number {
  if (p.w && p.h) return p.w / p.h;
  if (locked(p)) return secret.get(p.id) ?? (p.video ? GUESS_VIDEO : GUESS);
  const b = known.get(hash(p.id));
  return b ? fromByte(b) : p.video ? GUESS_VIDEO : GUESS;
}

/** From a loaded preview. Returns true when this was news. */
export function learnRatio(p: Photo, w: number, h: number): boolean {
  if (!w || !h || (p.w && p.h)) return false;
  if (locked(p)) { const old = secret.get(p.id); secret.set(p.id, w / h); return !old; }
  const id = hash(p.id), b = toByte(w / h);
  if (Math.abs((known.get(id) ?? -9) - b) <= 1) return false;      // previews of 256 and 1024 px differ by a rounding step
  known.set(id, b);
  timer ??= setTimeout(save, 1500);
  return true;
}
