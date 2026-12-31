/*
 * "Dokument": finds a bright sheet on a darker background. Pure functions; same code in the Gallerie app (editor/Doc.kt).
 * Steps: 3x3 blur -> Otsu threshold -> largest bright area (4-neighbours) -> corners = extreme points of x+y and x-y.
 * null when the two grey classes are too close (no sheet), the area is under 20 % / over 97 % of the picture,
 * or the area covers 80 % or more of one picture edge or runs from one edge to the opposite one
 * (bright sky, a wall: not a sheet lying in the picture).
 */
import { parseRecipe, type Recipe } from "./recipe";

const MIN_AREA = 0.2, MAX_AREA = 0.97, MIN_CONTRAST = 40, MAX_EDGE = 0.8;

function blur3(g: Uint8Array, w: number, h: number): Uint8Array {
  const out = new Uint8Array(w * h);
  for (let y = 0; y < h; y++) for (let x = 0; x < w; x++) {
    let s = 0, n = 0;
    for (let dy = -1; dy <= 1; dy++) {
      const yy = y + dy; if (yy < 0 || yy >= h) continue;
      for (let dx = -1; dx <= 1; dx++) { const xx = x + dx; if (xx < 0 || xx >= w) continue; s += g[yy * w + xx]; n++; }
    }
    out[y * w + x] = Math.round(s / n);
  }
  return out;
}

/** Otsu: threshold with the largest between-class variance, plus the gap between the two class means. */
function otsu(g: Uint8Array): { thr: number; gap: number } {
  const hist = new Float64Array(256);
  for (const v of g) hist[v]++;
  const total = g.length;
  let sumAll = 0; for (let i = 0; i < 256; i++) sumAll += i * hist[i];
  let n0 = 0, sum0 = 0, best = -1, thr = 0, gap = 0;
  for (let t = 0; t < 255; t++) {
    n0 += hist[t]; sum0 += t * hist[t];
    const n1 = total - n0;
    if (!n0 || !n1) continue;
    const m0 = sum0 / n0, m1 = (sumAll - sum0) / n1, v = n0 * n1 * (m1 - m0) * (m1 - m0);
    if (v > best) { best = v; thr = t; gap = m1 - m0; }
  }
  return { thr, gap };
}

/** Quad TL, TR, BR, BL in 0..1 of the picture, or null when there is no clear sheet. */
export function findDocument(gray: Uint8Array, w: number, h: number): number[] | null {
  if (w < 8 || h < 8 || gray.length < w * h) return null;
  const g = blur3(gray, w, h);
  const { thr, gap } = otsu(g);
  if (gap < MIN_CONTRAST) return null;
  const label = new Int32Array(w * h).fill(-1), stack = new Int32Array(w * h);
  let bestLabel = -1, bestSize = 0;
  for (let start = 0, next = 0; start < w * h; start++) {
    if (g[start] <= thr || label[start] >= 0) continue;
    let sp = 0, size = 0;
    stack[sp++] = start; label[start] = next;
    while (sp) {
      const i = stack[--sp], x = i % w; size++;
      for (const j of [x > 0 ? i - 1 : -1, x < w - 1 ? i + 1 : -1, i - w, i + w]) {
        if (j >= 0 && j < w * h && label[j] < 0 && g[j] > thr) { label[j] = next; stack[sp++] = j; }
      }
    }
    if (size > bestSize) { bestSize = size; bestLabel = next; }
    next++;
  }
  const area = bestSize / (w * h);
  if (area < MIN_AREA || area > MAX_AREA) return null;
  let top = 0, bottom = 0, left = 0, right = 0;
  for (let x = 0; x < w; x++) { if (label[x] === bestLabel) top++; if (label[(h - 1) * w + x] === bestLabel) bottom++; }
  for (let y = 0; y < h; y++) { if (label[y * w] === bestLabel) left++; if (label[y * w + w - 1] === bestLabel) right++; }
  if (Math.max(top, bottom) >= MAX_EDGE * w || Math.max(left, right) >= MAX_EDGE * h) return null;
  if ((top && bottom) || (left && right)) return null;
  let tl = Infinity, br = -Infinity, tr = -Infinity, bl = Infinity;
  const c = [0, 0, 0, 0, 0, 0, 0, 0];
  for (let i = 0; i < w * h; i++) {
    if (label[i] !== bestLabel) continue;
    const x = (i % w) + 0.5, y = Math.floor(i / w) + 0.5;
    if (x + y < tl) { tl = x + y; c[0] = x; c[1] = y; }
    if (x - y > tr) { tr = x - y; c[2] = x; c[3] = y; }
    if (x + y > br) { br = x + y; c[4] = x; c[5] = y; }
    if (x - y < bl) { bl = x - y; c[6] = x; c[7] = y; }
  }
  return c.map((v, k) => v / (k % 2 ? h : w));
}

/** Width / height of the sheet in pixels: mean of the two widths over the mean of the two heights. */
export function docAspect(quad: number[], W: number, H: number): number {
  const p = (k: number) => [quad[k * 2] * W, quad[k * 2 + 1] * H];
  const d = (a: number[], b: number[]) => Math.hypot(a[0] - b[0], a[1] - b[1]);
  const [tl, tr, br, bl] = [p(0), p(1), p(2), p(3)];
  return (d(tl, tr) + d(bl, br)) / Math.max(1e-9, d(tl, bl) + d(tr, br));
}

/** A corner was moved. A found document (it has a shape) keeps the shape of the moved sheet; a free perspective fix stays free. */
export function moveQuad(r: Recipe, quad: number[], W: number, H: number): Recipe {
  return parseRecipe({ ...r, geo: { ...r.geo, persp: quad, aspect: r.geo.aspect === null ? null : docAspect(quad, W, H) } });
}
