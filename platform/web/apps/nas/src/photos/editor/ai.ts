/*
 * KI tools (Stufe 4), the pure part: recipe list, erase mask, sizes, blur and compositing. No DOM, no ONNX.
 * The Gallerie app has the same code (de.bcc.fotos.editor.Ai); vectors/ai-vectors.json keeps both equal.
 * Coordinates are 0..1 of the upright original (EXIF turn applied, before any turn, crop or perspective).
 */
export interface EraseStroke { w: 0 | 1 | 2; pts: number[] }
export type SkyLook = "blue" | "sunset";
/** light: `at` = where it falls (0..1), left out = on the head. */
export type AiStep = { tool: "erase"; strokes: EraseStroke[] } | { tool: "sky"; look: SkyLook; amount: number }
  | { tool: "blur"; amount: number } | { tool: "light"; amount: number; at?: [number, number] };

/** Brush diameter as part of the shorter picture side. */
export const ERASE_W = [0.02, 0.05, 0.1];
const MAX_STROKES = 200, MAX_POINTS = 2000;

const clamp = (x: number, lo: number, hi: number) => Math.min(hi, Math.max(lo, x));
const num = (x: unknown, d = 0) => (typeof x === "number" && Number.isFinite(x) ? x : d);
const r4 = (x: number) => Math.round(x * 1e4) / 1e4 + 0;

function parseStroke(x: unknown): EraseStroke | null {
  if (!x || typeof x !== "object") return null;
  const o = x as Record<string, unknown>, p = o.pts;
  if (!(o.w === 0 || o.w === 1 || o.w === 2) || !Array.isArray(p) || p.length < 2 || p.length % 2 || p.length > MAX_POINTS * 2) return null;
  return { w: o.w, pts: p.map((v) => r4(clamp(num(v), 0, 1))) };
}

const RANK = ["erase", "sky", "blur", "light"];
const percent = (x: unknown) => Math.round(clamp(num(x), 0, 100));
/** The order the steps run in; empty ones are left out. */
const tidy = (l: AiStep[]): AiStep[] => l.filter((s) => (s.tool === "erase" ? s.strokes.length > 0 : s.amount > 0)).sort((a, b) => RANK.indexOf(a.tool) - RANK.indexOf(b.tool));

function parseStep(x: unknown): AiStep | null {
  if (!x || typeof x !== "object") return null;
  const o = x as Record<string, unknown>;
  if (o.tool === "erase" && Array.isArray(o.strokes))
    return { tool: "erase", strokes: o.strokes.map(parseStroke).filter((k): k is EraseStroke => k !== null).slice(0, MAX_STROKES) };
  if (o.tool === "blur") return { tool: "blur", amount: percent(o.amount) };
  if (o.tool === "sky" && (o.look === "blue" || o.look === "sunset")) return { tool: "sky", look: o.look, amount: percent(o.amount) };
  if (o.tool === "light") {
    const at = Array.isArray(o.at) && o.at.length === 2 ? o.at.map((v) => r4(clamp(num(v), 0, 1))) : null;
    return { tool: "light", amount: percent(o.amount), ...(at && { at: at as [number, number] }) };
  }
  return null;
}

/** Recipe field `ai`: each tool at most once, in the order of RANK. */
export function parseAi(x: unknown): AiStep[] {
  const out: AiStep[] = [];
  for (const v of Array.isArray(x) ? x : []) {
    const s = parseStep(v);
    if (s && !out.some((k) => k.tool === s.tool)) out.push(s);
  }
  return tidy(out);
}

type HasAi = { ai: AiStep[] };
const step = <T extends AiStep["tool"]>(r: HasAi, t: T) => r.ai.find((s) => s.tool === t) as Extract<AiStep, { tool: T }> | undefined;
const put = <R extends HasAi>(r: R, s: AiStep): R => ({ ...r, ai: tidy([...r.ai.filter((k) => k.tool !== s.tool), s]) });
export const eraseOf = (r: HasAi): EraseStroke[] => step(r, "erase")?.strokes ?? [];
export const blurOf = (r: HasAi): number => step(r, "blur")?.amount ?? 0;
export const withErase = <R extends HasAi>(r: R, strokes: EraseStroke[]): R => put(r, { tool: "erase", strokes });
export const withBlur = <R extends HasAi>(r: R, amount: number): R => put(r, { tool: "blur", amount: percent(amount) });

/** Erase mask at w x h: 255 = keep, 0 = fill. Round brush; pixel centres at (i + 0.5). */
export function strokeMask(strokes: EraseStroke[], w: number, h: number): Uint8Array {
  const m = new Uint8Array(w * h).fill(255);
  const side = Math.min(w, h);
  for (const s of strokes) {
    const r = (ERASE_W[s.w] * side) / 2, r2 = r * r;
    const n = s.pts.length / 2;
    for (let i = 0; i < Math.max(1, n - 1); i++) {
      const ax = s.pts[2 * i] * w, ay = s.pts[2 * i + 1] * h;
      const j = Math.min(i + 1, n - 1);
      const bx = s.pts[2 * j] * w, by = s.pts[2 * j + 1] * h;
      const dx = bx - ax, dy = by - ay, len2 = dx * dx + dy * dy;
      const x0 = Math.max(0, Math.floor(Math.min(ax, bx) - r)), x1 = Math.min(w - 1, Math.ceil(Math.max(ax, bx) + r));
      const y0 = Math.max(0, Math.floor(Math.min(ay, by) - r)), y1 = Math.min(h - 1, Math.ceil(Math.max(ay, by) + r));
      for (let y = y0; y <= y1; y++) {
        const py = y + 0.5;
        for (let x = x0; x <= x1; x++) {
          const px = x + 0.5;
          const t = len2 > 0 ? clamp(((px - ax) * dx + (py - ay) * dy) / len2, 0, 1) : 0;
          const ex = px - (ax + t * dx), ey = py - (ay + t * dy);
          if (ex * ex + ey * ey <= r2) m[y * w + x] = 0;
        }
      }
    }
  }
  return m;
}

/** Part of the picture the eraser model sees, and the size it is scaled to (long side at most 512). */
export interface EraseCrop { x: number; y: number; w: number; h: number; sw: number; sh: number }
const half = (v: number) => Math.floor(v + 0.5);

/**
 * Crop around the hole: twice the hole's longer side (at least 512), inside the picture. The model's own crop adds
 * only 256 px, which leaves too little around big holes in big photos (it then fills with made-up colours).
 */
export function eraseCrop(mask: Uint8Array, w: number, h: number): EraseCrop | null {
  let x0 = w, y0 = h, x1 = -1, y1 = -1;
  for (let y = 0; y < h; y++) {
    const row = y * w;
    for (let x = 0; x < w; x++) if (mask[row + x] === 0) { if (x < x0) x0 = x; if (x > x1) x1 = x; if (y < y0) y0 = y; y1 = y; }
  }
  if (x1 < 0) return null;
  const side = Math.max(2 * Math.max(x1 - x0 + 1, y1 - y0 + 1), 512);
  const cw = Math.min(w, side), ch = Math.min(h, side);
  const x = clamp(half((x0 + x1 + 1) / 2 - cw / 2), 0, w - cw), y = clamp(half((y0 + y1 + 1) / 2 - ch / 2), 0, h - ch);
  const k = Math.min(1, 512 / Math.max(cw, ch));
  return { x, y, w: cw, h: ch, sw: Math.max(1, half(cw * k)), sh: Math.max(1, half(ch * k)) };
}

/** The mask inside the crop at sw x sh (nearest pixel centre). */
export function cropMask(mask: Uint8Array, w: number, c: EraseCrop): Uint8Array {
  const out = new Uint8Array(c.sw * c.sh);
  for (let j = 0; j < c.sh; j++) {
    const row = (c.y + Math.floor(((j + 0.5) * c.h) / c.sh)) * w + c.x;
    for (let i = 0; i < c.sw; i++) out[j * c.sw + i] = mask[row + Math.floor(((i + 0.5) * c.w) / c.sw)];
  }
  return out;
}

/** Eraser edge in model pixels: the hole grows by `grow`, then fades out over `feather` (no hard seam). */
export const ERASE_EDGE = { grow: 8, feather: 8 };

/**
 * For the model's hole mask (w x h, 0 = hole): `mask` 1 = the model fills it (hole, grown, and the soft edge),
 * `alpha` 0..255 = how much of the fill goes into the picture. Distance is the 3-4 chamfer (units of 1/3 px).
 */
export function eraseEdge(hole: Uint8Array, w: number, h: number): { mask: Uint8Array; alpha: Uint8Array } {
  const INF = 1 << 29, d = new Int32Array(w * h);
  for (let i = 0; i < d.length; i++) d[i] = hole[i] === 0 ? 0 : INF;
  const at = (x: number, y: number) => (x < 0 || y < 0 || x >= w || y >= h ? INF : d[y * w + x]);
  for (let y = 0; y < h; y++) for (let x = 0; x < w; x++) {
    const i = y * w + x;
    d[i] = Math.min(d[i], at(x - 1, y) + 3, at(x - 1, y - 1) + 4, at(x, y - 1) + 3, at(x + 1, y - 1) + 4);
  }
  for (let y = h - 1; y >= 0; y--) for (let x = w - 1; x >= 0; x--) {
    const i = y * w + x;
    d[i] = Math.min(d[i], at(x + 1, y) + 3, at(x + 1, y + 1) + 4, at(x, y + 1) + 3, at(x - 1, y + 1) + 4);
  }
  const g = 3 * ERASE_EDGE.grow, f = 3 * ERASE_EDGE.feather;
  const alpha = new Uint8Array(w * h), mask = new Uint8Array(w * h);
  for (let i = 0; i < d.length; i++) {
    const a = d[i] <= g ? 255 : d[i] >= g + f ? 0 : Math.floor(((g + f - d[i]) * 255 + (f >> 1)) / f);
    alpha[i] = a; mask[i] = a > 0 ? 1 : 0;
  }
  return { mask, alpha };
}

/** MODNet input size: long side 512, both sides multiples of 32 (at least 32). */
export function modnetSize(w: number, h: number): [number, number] {
  const s = 512 / Math.max(w, h);
  const f = (x: number) => Math.max(32, Math.round((x * s) / 32) * 32);
  return w >= h ? [512, f(h)] : [f(w), 512];
}

/** Box radius for "Hintergrund unscharf": up to 2 % of the long side, at least 1. */
export const blurRadius = (amount: number, w: number, h: number) => Math.max(1, Math.round((amount / 100) * 0.02 * Math.max(w, h)));

/** MODNet found someone (or the sky model a sky) when the mean alpha is above 2 %. */
export function hasPerson(alpha: Uint8Array): boolean {
  let s = 0;
  for (const a of alpha) s += a;
  return s > 0.02 * 255 * alpha.length;
}

/** Person (alpha) over the blurred background, RGBA in and out. */
export function composite(orig: Uint8ClampedArray, blurred: Uint8ClampedArray, alpha: Uint8Array): Uint8ClampedArray {
  const out = new Uint8ClampedArray(orig.length);
  for (let i = 0; i < alpha.length; i++) {
    const a = alpha[i], k = 4 * i;
    for (let c = 0; c < 3; c++) out[k + c] = Math.floor((a * orig[k + c] + (255 - a) * blurred[k + c] + 127) / 255);
    out[k + 3] = 255;
  }
  return out;
}

/** Three box passes in x and y (close to a Gauss blur), edges clamped, integer rounding the same in the app. */
export function boxBlur3(rgba: Uint8ClampedArray, w: number, h: number, r: number): Uint8ClampedArray {
  let a = new Uint8ClampedArray(rgba), b = new Uint8ClampedArray(rgba.length);
  const win = 2 * r + 1;
  const line = (src: Uint8ClampedArray, dst: Uint8ClampedArray, start: number, step: number, n: number) => {
    for (let c = 0; c < 3; c++) {
      let s = 0;
      for (let k = -r; k <= r; k++) s += src[start + clamp(k, 0, n - 1) * step + c];
      for (let i = 0; i < n; i++) {
        dst[start + i * step + c] = Math.floor((2 * s + win) / (2 * win));
        s += src[start + Math.min(i + r + 1, n - 1) * step + c] - src[start + Math.max(i - r, 0) * step + c];
      }
    }
    for (let i = 0; i < n; i++) dst[start + i * step + 3] = src[start + i * step + 3];
  };
  for (let pass = 0; pass < 3; pass++) {
    for (let y = 0; y < h; y++) line(a, b, y * w * 4, 4, w);
    [a, b] = [b, a];
    for (let x = 0; x < w; x++) line(a, b, x * 4, w * 4, h);
    [a, b] = [b, a];
  }
  return a;
}

/** Eraser job for the server (bcc-inpaint): 512 x 512 RGB rows, then the mask (1 = fill). Nothing else goes over. */
export const ERASE_SIDE = 512;
export const ERASE_REQ = ERASE_SIDE * ERASE_SIDE * 4;
export const ERASE_OUT = ERASE_SIDE * ERASE_SIDE * 3;

export function packErase(rgba: Uint8ClampedArray, mask: Uint8Array): Uint8Array {
  const n = ERASE_SIDE * ERASE_SIDE;
  if (rgba.length !== n * 4 || mask.length !== n) throw new Error("Wrong part of the picture");
  const b = new Uint8Array(ERASE_REQ);
  for (let i = 0; i < n; i++) {
    b[3 * i] = rgba[4 * i]; b[3 * i + 1] = rgba[4 * i + 1]; b[3 * i + 2] = rgba[4 * i + 2];
    b[3 * n + i] = mask[i] ? 1 : 0;
  }
  return b;
}

/** The server's answer (RGB) as RGBA pixels for an ImageData. */
export function unpackErase(rgb: Uint8Array): Uint8ClampedArray {
  const n = ERASE_SIDE * ERASE_SIDE;
  if (rgb.length !== ERASE_OUT) throw new Error("Wrong answer from the eraser");
  const px = new Uint8ClampedArray(n * 4);
  for (let i = 0; i < n; i++) {
    px[4 * i] = rgb[3 * i]; px[4 * i + 1] = rgb[3 * i + 1]; px[4 * i + 2] = rgb[3 * i + 2]; px[4 * i + 3] = 255;
  }
  return px;
}

/**
 * The same eraser job again (blur slider moved, "Original" held, save after the preview) gets the kept answer instead
 * of a new server call. Keeps the last `n` answers; failed calls are not kept. Same job in flight = same promise.
 */
export function memoErase(call: (job: Uint8Array) => Promise<Uint8Array>, keyOf: (job: Uint8Array) => Promise<string>, n = 4) {
  const kept = new Map<string, Promise<Uint8Array>>();
  return async (job: Uint8Array): Promise<Uint8Array> => {
    const k = await keyOf(job);
    let p = kept.get(k);
    if (p) { kept.delete(k); kept.set(k, p); return p; }
    p = call(job);
    kept.set(k, p);
    while (kept.size > n) kept.delete(kept.keys().next().value as string);
    p.catch(() => { if (kept.get(k) === p) kept.delete(k); });
    return p;
  };
}

/** The sky model's input is SKY_SIDE x SKY_SIDE, its answer too. */
export const SKY_SIDE = 320;
const lum = (r: number, g: number, b: number) => 0.299 * r + 0.587 * g + 0.114 * b;

/** How bright the sky is (60th percentile, 1..255) and where it ends (0..1 of the height), from the small picture and its mask. */
export function skyInfo(rgba: Uint8ClampedArray, mask: Uint8Array, w: number, h: number): { base: number; end: number } {
  const hist = new Int32Array(256);
  let n = 0, end = 0;
  for (let i = 0; i < w * h; i++) {
    if (mask[i] > 127) end = Math.floor(i / w) + 1;
    if (mask[i] > 204) { hist[Math.floor(lum(rgba[4 * i], rgba[4 * i + 1], rgba[4 * i + 2]))]++; n++; }
  }
  let base = 0, seen = 0;
  while (base < 255 && seen + hist[base] < 0.6 * n) seen += hist[base++];
  return { base: Math.max(1, base), end: Math.max(1, end) / h };
}

/** The mask grown by 5 and softened by 2: how far to look for gaps between branches that the model missed. */
export function growSky(mask: Uint8Array, w: number, h: number): Uint8Array {
  const window = (src: Uint8Array, r: number, f: (v: number, n: number) => number, join: (a: number, b: number) => number) => {
    const out = new Uint8Array(w * h);
    for (let y = 0; y < h; y++) for (let x = 0; x < w; x++) {
      let v = 0, n = 0;
      for (let j = Math.max(0, y - r); j <= Math.min(h - 1, y + r); j++) for (let i = Math.max(0, x - r); i <= Math.min(w - 1, x + r); i++) { v = join(v, src[j * w + i]); n++; }
      out[y * w + x] = f(v, n);
    }
    return out;
  };
  return window(window(mask, 5, (v) => v, Math.max), 2, (v, n) => Math.floor(v / n), (a, b) => a + b);
}

/** Per look: colour at the top, at the horizon, of bright clouds, and the light on everything below. */
const SKIES: Record<SkyLook, number[][]> = {
  blue: [[52, 112, 190], [150, 196, 232], [255, 250, 244], [1, 1, 1]],
  sunset: [[88, 74, 132], [255, 158, 84], [255, 214, 170], [1, 0.86, 0.74]],
};

/**
 * New sky for the rows from y0 on, in place. The old sky's light and dark stay (clouds, and dark twigs inside the mask);
 * pale grey next to the sky counts as sky too, that is what shines through branches.
 */
export function skyMix(px: Uint8ClampedArray, mask: Uint8Array, wide: Uint8Array, w: number, h: number, y0: number, look: SkyLook, amount: number, info: { base: number; end: number }): void {
  const [top, low, cloud, ground] = SKIES[look], k = amount / 100;
  for (let p = 0; p < mask.length; p++) {
    const q = 4 * p, r = px[q], g = px[q + 1], b = px[q + 2];
    const rel = lum(r, g, b) / info.base;
    const gap = (wide[p] / 255) * clamp((rel - 0.62) / 0.2, 0, 1) * (1 - Math.min(1, (Math.max(r, g, b) - Math.min(r, g, b)) / 60));
    const m = Math.max(mask[p] / 255, gap);
    const t = Math.min(1, (y0 + Math.floor(p / w)) / (info.end * h));
    const c = clamp((rel - 1) * 2.2, 0, 1), d = Math.pow(Math.min(1, rel), 1.25) * (1 - c);
    for (let j = 0; j < 3; j++) {
      const v = px[q + j], sky = (top[j] * (1 - t) + low[j] * t) * d + cloud[j] * c;
      px[q + j] = Math.floor(v + (v * ground[j] * (1 - m) + sky * m - v) * k + 0.5);
    }
  }
}

/** Where the head probably is (0..1): the middle of the top 18 % of the person. */
export function headOf(alpha: Uint8Array, w: number, h: number): [number, number] {
  let y0 = -1, y1 = 0;
  for (let y = 0; y < h; y++) {
    let n = 0;
    for (let x = 0; x < w; x++) if (alpha[y * w + x] > 127) n++;
    if (n > 0.02 * w) { if (y0 < 0) y0 = y; y1 = y; }
  }
  if (y0 < 0) return [0.5, 0.5];
  const band = 0.18 * (y1 - y0);
  let sum = 0, n = 0;
  for (let y = y0; y <= y0 + band; y++) for (let x = 0; x < w; x++) if (alpha[y * w + x] > 127) { sum += x + 0.5; n++; }
  return [sum / n / w, (y0 + 0.6 * band) / h];
}

/** Portrait light on the rows from y0 on, in place: a soft round lamp at (x, y) that only falls on the person. Black stays black. */
export function lightMix(px: Uint8ClampedArray, alpha: Uint8Array, w: number, h: number, y0: number, amount: number, [x, y]: [number, number]): void {
  const r2 = (0.5 * Math.min(w, h)) ** 2;
  for (let p = 0; p < alpha.length; p++) {
    if (alpha[p] === 0) continue;
    const dx = (p % w) + 0.5 - x * w, dy = y0 + Math.floor(p / w) + 0.5 - y * h, f = 1 - (dx * dx + dy * dy) / r2;
    if (f <= 0) continue;
    const q = 4 * p, l = lum(px[q], px[q + 1], px[q + 2]) / 255;
    const g = (amount / 100) * f * f * (alpha[p] / 255) * clamp((l - 0.02) / 0.15, 0, 1);
    if (g === 0) continue;
    const s = (1 - Math.pow(1 - Math.min(1, l), 1 + 1.6 * g)) / l;
    for (let j = 0; j < 3; j++) px[q + j] = Math.floor(Math.min(255, px[q + j] * s) + 0.5);
  }
}
