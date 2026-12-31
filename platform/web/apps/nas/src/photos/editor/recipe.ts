/*
 * Editor recipe (version 1) and the numbers the renderer needs. Pure functions, no DOM.
 * The Gallerie app has the same code (de.bcc.fotos.editor.Recipe); vectors/recipe-vectors.json keeps both equal.
 * Change a formula here -> regenerate the vectors (gen-vectors.ts, see there) and port it to Kotlin.
 */
import { eraseOf, parseAi, type AiStep, type EraseStroke } from "./ai";

/** `aspect`: width/height of the frame after the perspective step (set by "Dokument"), null = the picture's own. */
export interface Geo { rot: 0 | 90 | 180 | 270; straighten: number; flipH: boolean; crop: [number, number, number, number]; persp: number[] | null; aspect: number | null }
export interface Tone { bright: number; contrast: number; highlights: number; shadows: number; white: number; black: number }
export interface Color { sat: number; warmth: number; tint: number; skin: number; blue: number; pop: number; vignette: number; sharpen: number; denoise: number }
/** Drawing on the photo. Points are in the frame (0..1 of the turned, straightened, perspective-corrected picture, before crop). */
export type Mark =
  | { t: "pen" | "hl"; c: number; w: number; pts: number[] }
  | { t: "text"; c: number; s: number; x: number; y: number; text: string };
/** `ai`: KI steps on the upright original before everything else (see ai.ts). */
export interface Recipe { v: 1; geo: Geo; tone: Tone; color: Color; filter: { name: string; amount: number } | null; markup: Mark[]; ai: AiStep[] }
export interface Hist { r: Uint32Array; g: Uint32Array; b: Uint32Array; l: Uint32Array }
export interface Effects { shadows: number; highlights: number; pop: number; vignette: number; sharpen: number; denoise: number; skin: number; blue: number }

const TONE_KEYS = ["bright", "contrast", "highlights", "shadows", "white", "black"] as const;
const COLOR_KEYS = ["sat", "warmth", "tint", "skin", "blue", "pop", "vignette", "sharpen", "denoise"] as const;
const POSITIVE_ONLY = new Set(["sharpen", "denoise"]);
const IDENTITY_QUAD = [0, 0, 1, 0, 1, 1, 0, 1];

/** A filter = colour matrix (4x5, offsets in 0..1) plus tone changes, both blended in by `amount`. */
interface FilterDef { name: string; label: string; m: number[]; tone: Partial<Tone>; sat?: number }
const I5 = [1, 0, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 1, 0];
const LUMA = [0.2126, 0.7152, 0.0722];
const GREY = [...LUMA, 0, 0, ...LUMA, 0, 0, ...LUMA, 0, 0, 0, 0, 0, 1, 0];
const FILTER_DEFS: FilterDef[] = [
  { name: "vivid", label: "Lebhaft", m: I5, tone: { contrast: 20 }, sat: 40 },
  { name: "warm", label: "Warm", m: [1.08, 0, 0, 0, 0.02, 0, 1.02, 0, 0, 0, 0, 0, 0.88, 0, 0, 0, 0, 0, 1, 0], tone: { bright: 5 } },
  { name: "cool", label: "Kühl", m: [0.9, 0, 0, 0, 0, 0, 1, 0, 0, 0.01, 0, 0, 1.1, 0, 0.03, 0, 0, 0, 1, 0], tone: {} },
  { name: "film", label: "Film", m: [0.95, 0.05, 0, 0, 0.03, 0, 0.95, 0.05, 0, 0.02, 0.05, 0, 0.9, 0, 0.04, 0, 0, 0, 1, 0], tone: { black: -40, contrast: -15 }, sat: -25 },
  { name: "bw", label: "Schwarzweiß", m: GREY, tone: { contrast: 15 } },
  { name: "sepia", label: "Sepia", m: [0.393, 0.769, 0.189, 0, 0, 0.349, 0.686, 0.168, 0, 0, 0.272, 0.534, 0.131, 0, 0, 0, 0, 0, 1, 0], tone: {} },
  { name: "drama", label: "Dramatisch", m: I5, tone: { contrast: 45, black: 20, bright: -10 }, sat: -15 },
  { name: "fade", label: "Verblasst", m: I5, tone: { black: -60, white: -20 }, sat: -35 },
];
export const FILTERS: { name: string; label: string }[] = FILTER_DEFS.map(({ name, label }) => ({ name, label }));

const clamp = (x: number, lo: number, hi: number) => Math.min(hi, Math.max(lo, x));
const num = (x: unknown, d = 0) => (typeof x === "number" && Number.isFinite(x) ? x : d);
const obj = (x: unknown): Record<string, unknown> => (x && typeof x === "object" && !Array.isArray(x) ? (x as Record<string, unknown>) : {});
const r4 = (x: number) => Math.round(x * 1e4) / 1e4 + 0;
const idx = (x: unknown, max: number) => (Number.isInteger(x) && (x as number) >= 0 && (x as number) <= max ? (x as number) : -1);

export const MARK_COLORS = ["#FFFFFF", "#000000", "#E53935", "#FB8C00", "#FDD835", "#43A047", "#1E88E5", "#8E24AA"];
const MAX_MARKS = 200, MAX_POINTS = 2000, MAX_TEXT = 200;
const PEN_W = [0.006, 0.012, 0.024], TEXT_S = [0.04, 0.07, 0.11], HL_ALPHA = 0.4, HL_WIDTH = 3;

function parseMark(x: unknown): Mark | null {
  const o = obj(x), c = idx(o.c, 7);
  if (c < 0) return null;
  if (o.t === "pen" || o.t === "hl") {
    const w = idx(o.w, 2), p = o.pts;
    if (w < 0 || !Array.isArray(p) || p.length < 2 || p.length % 2 || p.length > MAX_POINTS * 2) return null;
    return { t: o.t, c, w, pts: p.map((v) => r4(clamp(num(v), 0, 1))) };
  }
  if (o.t === "text") {
    const s = idx(o.s, 2);
    if (s < 0 || typeof o.text !== "string" || !o.text || o.text.length > MAX_TEXT) return null;
    return { t: "text", c, s, x: r4(clamp(num(o.x), 0, 1)), y: r4(clamp(num(o.y), 0, 1)), text: o.text };
  }
  return null;
}

export function parseRecipe(json: unknown): Recipe {
  const o = obj(json), g = obj(o.geo), t = obj(o.tone), c = obj(o.color), f = obj(o.filter);
  const rot = num(g.rot);
  const crop = Array.isArray(g.crop) && g.crop.length === 4 ? g.crop.map((x) => clamp(num(x), 0, 1)) : [0, 0, 1, 1];
  const [x0, x1] = crop[0] < crop[2] ? [crop[0], crop[2]] : [0, 1];
  const [y0, y1] = crop[1] < crop[3] ? [crop[1], crop[3]] : [0, 1];
  const persp = Array.isArray(g.persp) && g.persp.length === 8 ? g.persp.map((x) => clamp(num(x), 0, 1)) : null;
  const tone = {} as Tone, color = {} as Color;
  for (const k of TONE_KEYS) tone[k] = clamp(num(t[k]), -100, 100);
  for (const k of COLOR_KEYS) color[k] = clamp(num(c[k]), POSITIVE_ONLY.has(k) ? 0 : -100, 100);
  const fdef = FILTER_DEFS.find((d) => d.name === f.name);
  const aspect = num(g.aspect, NaN);
  const markup = (Array.isArray(o.markup) ? o.markup : []).map(parseMark).filter((m): m is Mark => m !== null).slice(0, MAX_MARKS);
  return {
    v: 1,
    geo: {
      rot: (rot === 90 || rot === 180 || rot === 270 ? rot : 0) as Geo["rot"],
      straighten: clamp(num(g.straighten), -45, 45),
      flipH: g.flipH === true,
      crop: [x0, y0, x1, y1],
      persp: persp && persp.some((x, i) => x !== IDENTITY_QUAD[i]) ? persp : null,
      aspect: aspect >= 0.2 && aspect <= 5 ? aspect : null,
    },
    tone, color,
    filter: fdef ? { name: fdef.name, amount: clamp(num(f.amount, 100), 0, 100) } : null,
    markup,
    ai: parseAi(o.ai),
  };
}

export function isIdentity(r: Recipe): boolean {
  const g = r.geo;
  return g.rot === 0 && g.straighten === 0 && !g.flipH && g.persp === null && g.aspect === null && g.crop.join() === "0,0,1,1" && r.markup.length === 0 && r.ai.length === 0 &&
    TONE_KEYS.every((k) => r.tone[k] === 0) && COLOR_KEYS.every((k) => r.color[k] === 0) && (r.filter === null || r.filter.amount === 0);
}

/** Only tone, colour and filter: what "Bearbeitung auf andere Fotos übertragen" carries over. */
export function copyable(r: Recipe): Recipe {
  const id = parseRecipe({});
  return { ...id, tone: { ...r.tone }, color: { ...r.color }, filter: r.filter && { ...r.filter } };
}

/** "Bearbeitung einfügen": the target keeps its own crop, turn, drawing and KI; tone, colour and filter come from the clip. */
export function pasteRecipe(target: Recipe, clip: Recipe): Recipe {
  return { ...target, tone: { ...clip.tone }, color: { ...clip.color }, filter: clip.filter && { ...clip.filter } };
}

// ---------------------------------------------------------------- markup
/** Marks follow a 90° clockwise turn ((x,y) -> (1-y, x)) or a mirror ((x,y) -> (1-x, y)) of the frame. */
export function turnMarkup(m: Mark[], how: "rot" | "flip"): Mark[] {
  const f = how === "rot" ? (x: number, y: number) => [r4(1 - y), r4(x)] : (x: number, y: number) => [r4(1 - x), y];
  return m.map((k) => {
    if (k.t === "text") { const [x, y] = f(k.x, k.y); return { ...k, x, y }; }
    const pts: number[] = [];
    for (let i = 0; i < k.pts.length; i += 2) pts.push(...f(k.pts[i], k.pts[i + 1]));
    return { ...k, pts };
  });
}

/** Turn (90° clockwise) or mirror the whole edit: the document corners and marks move with the picture. */
export function turnRecipe(r: Recipe, how: "rot" | "flip"): Recipe {
  const g = r.geo, q = g.persp;
  let persp: number[] | null = null;
  if (q) {
    const P = (i: number) => [q[2 * i], q[2 * i + 1]];      // 0 TL, 1 TR, 2 BR, 3 BL
    const f = how === "rot" ? ([x, y]: number[]) => [r4(1 - y), r4(x)] : ([x, y]: number[]) => [r4(1 - x), y];
    const order = how === "rot" ? [3, 0, 1, 2] : [1, 0, 3, 2];
    persp = order.flatMap((i) => f(P(i)));
  }
  const geo = how === "rot"
    ? { ...g, rot: ((g.rot + 90) % 360) as Geo["rot"], crop: [0, 0, 1, 1] as Geo["crop"], persp, aspect: g.aspect === null ? null : r4(1 / g.aspect) }
    : { ...g, flipH: !g.flipH, crop: [r4(1 - g.crop[2]), g.crop[1], r4(1 - g.crop[0]), g.crop[3]] as Geo["crop"], persp };
  return { ...r, geo, markup: turnMarkup(r.markup, how) };
}

/** Saved marks travel inside the photo's encrypted meta, which the server caps; this many JSON chars leaves room for the rest. */
export const MARKUP_BUDGET = 9000;
/** Erase strokes (KI) share the budget with the marks. */
export const markupFits = (m: Mark[], erase: EraseStroke[] = []) => JSON.stringify(m).length + (erase.length ? JSON.stringify(erase).length : 0) <= MARKUP_BUDGET;
export const recipeFits = (r: Recipe) => markupFits(r.markup, eraseOf(r));

/** Fewer points for a hand-drawn line (Ramer–Douglas–Peucker); the ends always stay. */
export function simplifyPts(pts: number[], tol = 0.0015): number[] {
  const n = pts.length / 2;
  if (n <= 2) return pts.slice();
  const keep = new Uint8Array(n);
  keep[0] = keep[n - 1] = 1;
  const stack: [number, number][] = [[0, n - 1]];
  while (stack.length) {
    const [a, b] = stack.pop()!;
    const ax = pts[2 * a], ay = pts[2 * a + 1], dx = pts[2 * b] - ax, dy = pts[2 * b + 1] - ay, len = Math.hypot(dx, dy);
    let far = -1, best = tol;
    for (let i = a + 1; i < b; i++) {
      const px = pts[2 * i] - ax, py = pts[2 * i + 1] - ay;
      const d = len > 0 ? Math.abs(px * dy - py * dx) / len : Math.hypot(px, py);
      if (d > best) { best = d; far = i; }
    }
    if (far >= 0) { keep[far] = 1; stack.push([a, far], [far, b]); }
  }
  const out: number[] = [];
  for (let i = 0; i < n; i++) if (keep[i]) out.push(pts[2 * i], pts[2 * i + 1]);
  return out;
}

export type MarkOp =
  | { kind: "line"; color: string; alpha: number; width: number; pts: number[] }
  | { kind: "text"; color: string; size: number; x: number; y: number; text: string };

/**
 * Draw commands in output pixels. Widths and text sizes follow the frame's shorter side (not the crop),
 * so cropping does not make the lines thinner on the picture. Text (x, y) is the centre of the text.
 */
export function markupOps(m: Mark[], crop: [number, number, number, number], outW: number, outH: number): MarkOp[] {
  const [x0, y0, x1, y1] = crop, sx = outW / (x1 - x0), sy = outH / (y1 - y0), side = Math.min(sx, sy);
  const X = (x: number) => (x - x0) * sx, Y = (y: number) => (y - y0) * sy;
  return m.map((k): MarkOp => {
    if (k.t === "text") return { kind: "text", color: MARK_COLORS[k.c], size: TEXT_S[k.s] * side, x: X(k.x), y: Y(k.y), text: k.text };
    const pts: number[] = [];
    for (let i = 0; i < k.pts.length; i += 2) pts.push(X(k.pts[i]), Y(k.pts[i + 1]));
    const hl = k.t === "hl";
    return { kind: "line", color: MARK_COLORS[k.c], alpha: hl ? HL_ALPHA : 1, width: PEN_W[k.w] * side * (hl ? HL_WIDTH : 1), pts };
  });
}

// ---------------------------------------------------------------- geometry
type M3 = number[];
const mul = (a: M3, b: M3): M3 => {
  const o = new Array(9).fill(0);
  for (let i = 0; i < 3; i++) for (let j = 0; j < 3; j++) for (let k = 0; k < 3; k++) o[i * 3 + j] += a[i * 3 + k] * b[k * 3 + j];
  return o;
};
const T = (x: number, y: number): M3 => [1, 0, x, 0, 1, y, 0, 0, 1];
const S = (x: number, y: number): M3 => [x, 0, 0, 0, y, 0, 0, 0, 1];
const ROT = (a: number): M3 => [Math.cos(a), -Math.sin(a), 0, Math.sin(a), Math.cos(a), 0, 0, 0, 1];
/** shown (u,v) -> stored (u,v) for EXIF orientations 1..8 */
const EXIF: Record<number, M3> = {
  1: [1, 0, 0, 0, 1, 0, 0, 0, 1],
  2: [-1, 0, 1, 0, 1, 0, 0, 0, 1],
  3: [-1, 0, 1, 0, -1, 1, 0, 0, 1],
  4: [1, 0, 0, 0, -1, 1, 0, 0, 1],
  5: [0, 1, 0, 1, 0, 0, 0, 0, 1],
  6: [0, 1, 0, -1, 0, 1, 0, 0, 1],
  7: [0, -1, 1, -1, 0, 1, 0, 0, 1],
  8: [0, -1, 1, 1, 0, 0, 0, 0, 1],
};
const ROT90: M3 = [0, 1, 0, -1, 0, 1, 0, 0, 1];   // after a 90° clockwise turn: new (u,v) -> old (v, 1-u)
const FLIP: M3 = [-1, 0, 1, 0, 1, 0, 0, 0, 1];

/** Unit square -> quad (TL, TR, BR, BL) as a projective 3x3 (Heckbert). */
function squareToQuad(q: number[]): M3 {
  const [x0, y0, x1, y1, x2, y2, x3, y3] = q;
  const sx = x0 - x1 + x2 - x3, sy = y0 - y1 + y2 - y3;
  if (Math.abs(sx) < 1e-12 && Math.abs(sy) < 1e-12) return [x1 - x0, x3 - x0, x0, y1 - y0, y3 - y0, y0, 0, 0, 1];
  const dx1 = x1 - x2, dx2 = x3 - x2, dy1 = y1 - y2, dy2 = y3 - y2, den = dx1 * dy2 - dx2 * dy1;
  const g = (sx * dy2 - dx2 * sy) / den, h = (dx1 * sy - sx * dy1) / den;
  return [x1 - x0 + g * x1, x3 - x0 + h * x3, x0, y1 - y0 + g * y1, y3 - y0 + h * y3, y0, g, h, 1];
}

/**
 * Output size and the projective matrix from output (u,v) in 0..1 to the stored picture's (u,v).
 * Order seen by the person: EXIF upright -> turn by `rot` -> mirror -> straighten (zoomed so no corners are empty)
 * -> perspective (the chosen quad fills the frame) -> crop.
 */
export function geometry(r: Recipe, srcW: number, srcH: number, exifOrientation: number): { outW: number; outH: number; m: number[] } {
  const o = EXIF[exifOrientation] ? exifOrientation : 1;
  const quarter = (o >= 5 ? 1 : 0) + r.geo.rot / 90;
  const [W, H] = quarter % 2 ? [srcH, srcW] : [srcW, srcH];
  const fa = r.geo.aspect, FW = fa ? Math.sqrt(W * H * fa) : W, FH = fa ? FW / fa : H;   // frame size (same area)
  let dihedral = EXIF[o];                                         // frame (u,v) -> stored (u,v)
  for (let i = 0; i < r.geo.rot / 90; i++) dihedral = mul(dihedral, ROT90);
  if (r.geo.flipH) dihedral = mul(dihedral, FLIP);
  const a = (r.geo.straighten * Math.PI) / 180, ca = Math.abs(Math.cos(a)), sa = Math.abs(Math.sin(a));
  const s = Math.max((W * ca + H * sa) / W, (W * sa + H * ca) / H);
  const straight = mul(mul(mul(T(W / 2, H / 2), ROT(-a)), S(1 / s, 1 / s)), T(-W / 2, -H / 2));   // frame px -> turned px
  const persp = r.geo.persp ? mul(mul(S(W, H), squareToQuad(r.geo.persp)), S(1 / W, 1 / H)) : T(0, 0);
  const [x0, y0, x1, y1] = r.geo.crop;
  const crop: M3 = [(x1 - x0) * W, 0, x0 * W, 0, (y1 - y0) * H, y0 * H, 0, 0, 1];   // output (u,v) -> frame px
  let m = mul(dihedral, mul(S(1 / W, 1 / H), mul(straight, mul(persp, crop))));
  m = m.map((x) => x / m[8]);
  return { outW: Math.max(1, Math.round((x1 - x0) * FW)), outH: Math.max(1, Math.round((y1 - y0) * FH)), m: m.map((x) => (Math.abs(x) < 1e-12 ? 0 : x)) };
}

// ---------------------------------------------------------------- tone + colour
function filterOf(r: Recipe): { def: FilterDef; k: number } | null {
  if (!r.filter || r.filter.amount === 0) return null;
  const def = FILTER_DEFS.find((d) => d.name === r.filter!.name);
  return def ? { def, k: r.filter.amount / 100 } : null;
}

function effectiveTone(r: Recipe): Tone {
  const f = filterOf(r), t = { ...r.tone };
  if (f) for (const k of TONE_KEYS) t[k] = clamp(t[k] + (f.def.tone[k] ?? 0) * f.k, -100, 100);
  return t;
}

/** Per-channel curve: black/white point, brightness (gamma), contrast (S-curve). */
/** Contrast at +/-100 is half the full S-curve: the full curve crushed shadows and highlights (felt far too strong). */
const CONTRAST_K = 0.5;

export function toneLut(r: Recipe): Uint8Array {
  const t = effectiveTone(r), out = new Uint8Array(256);
  const b = (t.black / 100) * 0.25, w = (t.white / 100) * 0.25, gamma = Math.pow(2, -t.bright / 100), k = (t.contrast / 100) * CONTRAST_K;
  const den = Math.max(0.05, 1 - w - b);
  for (let i = 0; i < 256; i++) {
    let x = clamp((i / 255 - b) / den, 0, 1);
    x = Math.pow(x, gamma);
    if (k > 0) x = x + (x * x * (3 - 2 * x) - x) * k;
    else if (k < 0) x = x + (0.25 + 0.5 * x - x) * -k;
    out[i] = Math.round(clamp(x, 0, 1) * 255);
  }
  return out;
}

const mul45 = (a: number[], b: number[]): number[] => {   // 4x5 colour matrices, a after b
  const o: number[] = [];
  for (let i = 0; i < 4; i++) {
    for (let j = 0; j < 4; j++) { let s = 0; for (let k = 0; k < 4; k++) s += a[i * 5 + k] * b[k * 5 + j]; o.push(s); }
    let off = a[i * 5 + 4]; for (let k = 0; k < 4; k++) off += a[i * 5 + k] * b[k * 5 + 4]; o.push(off);
  }
  return o;
};
const satM = (s: number): number[] => [
  LUMA[0] * (1 - s) + s, LUMA[1] * (1 - s), LUMA[2] * (1 - s), 0, 0,
  LUMA[0] * (1 - s), LUMA[1] * (1 - s) + s, LUMA[2] * (1 - s), 0, 0,
  LUMA[0] * (1 - s), LUMA[1] * (1 - s), LUMA[2] * (1 - s) + s, 0, 0,
  0, 0, 0, 1, 0];

/** 4x5 row-major colour matrix (RGBA in 0..1, last column = offset): saturation, warmth, tint, then the filter. */
export function colorMatrix(r: Recipe): number[] {
  const f = filterOf(r);
  const sat = 1 + r.color.sat / 100 + (f?.def.sat ?? 0) / 100 * (f?.k ?? 0);
  const t = (r.color.warmth / 100) * 0.12, g = (r.color.tint / 100) * 0.1;
  const warm = [1 + t, 0, 0, 0, 0, 0, 1 - g, 0, 0, 0, 0, 0, 1 - t, 0, 0, 0, 0, 0, 1, 0];
  let m = mul45(warm, satM(Math.max(0, sat)));
  if (f) m = mul45(f.def.m.map((x, i) => I5[i] + (x - I5[i]) * f.k), m);
  return m.map((x) => (Math.abs(x) < 1e-12 ? 0 : x));
}

export function effects(r: Recipe): Effects {
  const t = r.tone, c = r.color;
  return { shadows: t.shadows / 100, highlights: t.highlights / 100, pop: c.pop / 100, vignette: c.vignette / 100,
    sharpen: c.sharpen / 100, denoise: c.denoise / 100, skin: c.skin / 100, blue: c.blue / 100 };
}

// ---------------------------------------------------------------- auto-enhance
function percentile(h: Uint32Array, p: number): number {
  let total = 0; for (const x of h) total += x;
  if (!total) return p < 0.5 ? 0 : 255;
  let acc = 0;
  for (let i = 0; i < 256; i++) { acc += h[i]; if (acc >= total * p) return i; }
  return 255;
}
function mean(h: Uint32Array): number {
  let n = 0, s = 0; for (let i = 0; i < 256; i++) { n += h[i]; s += h[i] * i; }
  return n ? s / n / 255 : 0.5;
}
const dead = (x: number, d: number) => (Math.abs(x) < d ? 0 : Math.round(x));

/** One tap "Verbessern": black/white point from the 0.5/99.5 % luminance, brightness towards a 45 % mean, grey-world warmth. */
export function autoEnhance(h: Hist): Recipe {
  const r = parseRecipe({});
  const lo = percentile(h.l, 0.005) / 255, hi = percentile(h.l, 0.995) / 255;
  r.tone.black = dead(clamp((lo / 0.25) * 100, 0, 40), 8);
  r.tone.white = dead(clamp(((1 - hi) / 0.25) * 100, 0, 40), 8);
  const b = (r.tone.black / 100) * 0.25, w = (r.tone.white / 100) * 0.25;
  const m = clamp((mean(h.l) - b) / Math.max(0.05, 1 - w - b), 0.02, 0.98);
  r.tone.bright = Math.abs(m - 0.45) < 0.06 ? 0 : dead(clamp(-Math.log2(Math.log(0.45) / Math.log(m)) * 100, -60, 60), 5);
  const mr = mean(h.r), mb = mean(h.b);
  r.color.warmth = dead(clamp(((mb - mr) / Math.max(0.05, mr + mb)) * 250, -40, 40), 6);
  return r;
}

export function suggestions(h: Hist): { label: string; recipe: Recipe }[] {
  const base = autoEnhance(h);
  const with_ = (f: (r: Recipe) => void) => { const r = parseRecipe(JSON.parse(JSON.stringify(base))); f(r); return parseRecipe(r); };
  return [
    { label: "Dynamisch", recipe: with_((r) => { r.tone.contrast += 25; r.color.sat += 25; r.color.pop += 20; }) },
    { label: "Warm", recipe: with_((r) => { r.color.warmth += 35; }) },
    { label: "Kühl", recipe: with_((r) => { r.color.warmth -= 35; }) },
  ];
}
