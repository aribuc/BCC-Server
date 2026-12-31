/* Editor recipe -> derived values (npm test, Node). The same vectors are checked by the Gallerie app (RecipeTest). */
import { autoEnhance, colorMatrix, copyable, effects, FILTERS, geometry, isIdentity, markupFits, markupOps, MARK_COLORS, MARKUP_BUDGET, parseRecipe, pasteRecipe, simplifyPts, suggestions, toneLut, turnMarkup, turnRecipe, type Hist, type Mark, type Recipe } from "./recipe";
import vectors from "./vectors/recipe-vectors.json";

let failed = 0;
function t(name: string, fn: () => void) {
  try { fn(); console.log("ok  ", name); } catch (e) { failed++; console.log("FAIL", name, e); }
}
function eq(a: unknown, b: unknown, what = "") {
  const sa = JSON.stringify(a), sb = JSON.stringify(b);
  if (sa !== sb) throw new Error(`${what}: ${sa} != ${sb}`);
}
function near(a: number[], b: number[], what = "", tol = 1e-5) {
  if (a.length !== b.length) throw new Error(`${what}: length ${a.length} != ${b.length}`);
  a.forEach((x, i) => { if (Math.abs(x - b[i]) > tol) throw new Error(`${what}[${i}]: ${a} != ${b}`); });
}
/** map an output point (u,v) through the projective matrix to source uv */
function apply(m: number[], u: number, v: number): [number, number] {
  const x = m[0] * u + m[1] * v + m[2], y = m[3] * u + m[4] * v + m[5], z = m[6] * u + m[7] * v + m[8];
  return [x / z, y / z];
}
const R = (o: unknown): Recipe => parseRecipe(o);
const ID = R({});

t("parse: empty is identity, clamps, ignores unknown fields", () => {
  eq(isIdentity(ID), true);
  eq(R({ tone: { bright: 500 } }).tone.bright, 100);
  eq(R({ geo: { straighten: -90 } }).geo.straighten, -45);
  eq(R({ geo: { rot: 45 } }).geo.rot, 0);
  eq(R({ color: { sharpen: -20 } }).color.sharpen, 0);
  eq(isIdentity(R({ foo: 1, tone: { bar: 2 } })), true);
  eq(isIdentity(R({ tone: { bright: 1 } })), false);
  eq(R({ filter: { name: "nope", amount: 50 } }).filter, null);
});

t("geometry: identity maps corners to corners, same size", () => {
  const g = geometry(ID, 400, 300, 1);
  eq([g.outW, g.outH], [400, 300]);
  near(apply(g.m, 0, 0), [0, 0]); near(apply(g.m, 1, 1), [1, 1]); near(apply(g.m, 1, 0), [1, 0]);
});

t("geometry: rotate 90 clockwise swaps size, top-left shows old bottom-left", () => {
  const g = geometry(R({ geo: { rot: 90 } }), 400, 300, 1);
  eq([g.outW, g.outH], [300, 400]);
  near(apply(g.m, 0, 0), [0, 1]);
  near(apply(g.m, 1, 0), [0, 0]);
});

t("geometry: rotate 180 and flip", () => {
  near(apply(geometry(R({ geo: { rot: 180 } }), 400, 300, 1).m, 0, 0), [1, 1]);
  near(apply(geometry(R({ geo: { flipH: true } }), 400, 300, 1).m, 0, 0.5), [1, 0.5]);
});

t("geometry: EXIF orientation 6 is shown upright (like rot 90), 8 the other way", () => {
  const g6 = geometry(ID, 400, 300, 6);
  eq([g6.outW, g6.outH], [300, 400]);
  near(apply(g6.m, 0, 0), [0, 1]);
  const g8 = geometry(ID, 400, 300, 8);
  near(apply(g8.m, 0, 0), [1, 0]);
});

t("geometry: crop picks the inner part", () => {
  const g = geometry(R({ geo: { crop: [0.25, 0.5, 0.75, 1] } }), 400, 300, 1);
  eq([g.outW, g.outH], [200, 150]);
  near(apply(g.m, 0, 0), [0.25, 0.5]);
  near(apply(g.m, 1, 1), [0.75, 1]);
});

t("geometry: straighten keeps the centre and zooms so no empty corners", () => {
  const g = geometry(R({ geo: { straighten: 10 } }), 400, 300, 1);
  eq([g.outW, g.outH], [400, 300]);
  near(apply(g.m, 0.5, 0.5), [0.5, 0.5]);
  for (const [u, v] of [[0, 0], [1, 0], [0, 1], [1, 1]]) {
    const [x, y] = apply(g.m, u, v);
    if (x < -1e-6 || x > 1 + 1e-6 || y < -1e-6 || y > 1 + 1e-6) throw new Error(`corner ${u},${v} outside: ${x},${y}`);
  }
});

t("geometry: perspective maps the frame onto the chosen quad", () => {
  const q = [0.1, 0.2, 0.9, 0.1, 0.8, 0.9, 0.2, 0.8];
  const g = geometry(R({ geo: { persp: q } }), 400, 300, 1);
  near(apply(g.m, 0, 0), [0.1, 0.2]); near(apply(g.m, 1, 0), [0.9, 0.1]);
  near(apply(g.m, 1, 1), [0.8, 0.9]); near(apply(g.m, 0, 1), [0.2, 0.8]);
});

t("tone: identity LUT, brightness +100 lifts 25% grey to 50%", () => {
  eq(Array.from(toneLut(ID)), Array.from({ length: 256 }, (_, i) => i));
  const l = toneLut(R({ tone: { bright: 100 } }));
  eq(l[64] >= 127 && l[64] <= 128, true, "64->" + l[64]);
  eq(l[0], 0); eq(l[255], 255);
  const c = toneLut(R({ tone: { contrast: 100 } }));
  eq(c[64] < 64 && c[192] > 192, true, "contrast S");
  // gentle like other photo apps: +100 must not crush a 25% grey to black-ish (was 40 with the full S-curve)
  eq(c[64] >= 48 && c[192] <= 207, true, "contrast gentle " + c[64] + "/" + c[192]);
  const d = toneLut(R({ tone: { bright: -100 } }));
  eq(d[128] < 128, true);
});

t("color: identity matrix; saturation -100 is grey; warmth moves red up, blue down", () => {
  near(colorMatrix(ID), [1, 0, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 1, 0]);
  const g = colorMatrix(R({ color: { sat: -100 } }));
  near(g.slice(0, 3), [0.2126, 0.7152, 0.0722]); near(g.slice(5, 8), [0.2126, 0.7152, 0.0722]);
  const w = colorMatrix(R({ color: { warmth: 100 } }));
  eq(w[0] > 1 && w[12] < 1, true);
});

t("effects: scaled to -1..1 / 0..1", () => {
  const e = effects(R({ tone: { shadows: 50, highlights: -100 }, color: { pop: 20, vignette: 100, sharpen: 40, denoise: 100, skin: -50, blue: 10 } }));
  near([e.shadows, e.highlights, e.pop, e.vignette, e.sharpen, e.denoise, e.skin, e.blue], [0.5, -1, 0.2, 1, 0.4, 1, -0.5, 0.1]);
});

t("filters: every filter changes the picture, amount 0 is identity", () => {
  eq(FILTERS.length >= 6, true);
  for (const f of FILTERS) {
    const r = R({ filter: { name: f.name, amount: 100 } });
    const changed = JSON.stringify(colorMatrix(r)) !== JSON.stringify(colorMatrix(ID)) || JSON.stringify(Array.from(toneLut(r))) !== JSON.stringify(Array.from(toneLut(ID)));
    eq(changed, true, f.name);
    eq(isIdentity(R({ filter: { name: f.name, amount: 0 } })), true, f.name + " 0");
  }
});

/** histogram of a picture whose channels are spread evenly between lo and hi (0..255) */
function hist(r: [number, number], g: [number, number], b: [number, number]): Hist {
  const h = (lo: number, hi: number) => { const a = new Uint32Array(256); for (let i = lo; i <= hi; i++) a[i] = 100; return a; };
  const l = new Uint32Array(256);
  for (let i = 0; i < 256; i++) {
    const k = Math.round(0.2126 * (r[0] + (r[1] - r[0]) * i / 255) + 0.7152 * (g[0] + (g[1] - g[0]) * i / 255) + 0.0722 * (b[0] + (b[1] - b[0]) * i / 255));
    l[k] += 100;
  }
  return { r: h(...r), g: h(...g), b: h(...b), l };
}

t("auto: dark picture gets brighter, blue cast gets warmer, good picture stays near identity", () => {
  const dark = autoEnhance(hist([0, 90], [0, 90], [0, 90]));
  eq(dark.tone.bright > 0, true, "dark bright " + dark.tone.bright);
  const blue = autoEnhance(hist([20, 200], [30, 210], [60, 250]));
  eq(blue.color.warmth > 0, true, "blue warmth " + blue.color.warmth);
  const good = autoEnhance(hist([2, 253], [2, 253], [2, 253]));
  const vals = [...Object.values(good.tone), ...Object.values(good.color)] as number[];
  eq(vals.every((v) => Math.abs(v) <= 10), true, "good " + JSON.stringify(good));
});

t("suggestions: Dynamisch, Warm, Kühl", () => {
  const s = suggestions(hist([0, 200], [0, 200], [0, 200]));
  eq(s.map((x) => x.label), ["Dynamisch", "Warm", "Kühl"]);
  eq(s[1].recipe.color.warmth > s[2].recipe.color.warmth, true);
});

t("copyable keeps tone, colour and filter only", () => {
  const r = R({ geo: { rot: 90, crop: [0, 0, 0.5, 0.5] }, tone: { bright: 20 }, filter: { name: FILTERS[0].name, amount: 50 } });
  const c = copyable(r);
  eq(c.geo, ID.geo); eq(c.tone.bright, 20); eq(c.filter, r.filter);
});

t("markup: parse keeps valid marks, drops invalid ones", () => {
  const ok: unknown[] = [
    { t: "pen", c: 2, w: 1, pts: [0.1, 0.2, 0.3, 0.4] },
    { t: "hl", c: 4, w: 2, pts: [0.5, 0.5] },
    { t: "text", c: 0, s: 1, x: 0.5, y: 0.25, text: "Hallo" },
  ];
  const bad: unknown[] = [
    { t: "brush", c: 1, w: 1, pts: [0, 0] },
    { t: "pen", c: 9, w: 1, pts: [0, 0] },
    { t: "pen", c: 1, w: 3, pts: [0, 0] },
    { t: "pen", c: 1, w: 1, pts: new Array(4002).fill(0.5) },
    { t: "pen", c: 1, w: 1, pts: [0.1] },
    { t: "text", c: 1, s: 1, x: 0.5, y: 0.5, text: "x".repeat(201) },
    { t: "text", c: 1, s: 1, x: 0.5, y: 0.5, text: "" },
  ];
  const r = R({ markup: [...ok, ...bad] });
  eq(r.markup.length, 3);
  eq(r.markup[0], ok[0]);
  eq(r.markup[2], ok[2]);
  eq(R({ markup: [{ t: "pen", c: 1, w: 1, pts: [1.5, 0.123456] }] }).markup[0], { t: "pen", c: 1, w: 1, pts: [1, 0.1235] });
  eq(R({ markup: new Array(250).fill(ok[0]) }).markup.length, 200);
  eq(ID.markup, []);
  eq(isIdentity(R({ markup: ok })), false);
  eq(copyable(R({ markup: ok })).markup, []);
  eq(MARK_COLORS, ["#FFFFFF", "#000000", "#E53935", "#FB8C00", "#FDD835", "#43A047", "#1E88E5", "#8E24AA"]);
});

t("markup: turning 90 four times / flipping twice gives the same marks", () => {
  const m: Mark[] = R({ markup: [{ t: "pen", c: 1, w: 0, pts: [0.2, 0.1, 0.7, 0.33] }, { t: "text", c: 1, s: 0, x: 0.3, y: 0.6, text: "a" }] }).markup;
  eq(turnMarkup(m, "rot")[0], { t: "pen", c: 1, w: 0, pts: [0.9, 0.2, 0.67, 0.7] });
  eq(turnMarkup(turnMarkup(turnMarkup(turnMarkup(m, "rot"), "rot"), "rot"), "rot"), m);
  eq(turnMarkup(m, "flip")[1], { t: "text", c: 1, s: 0, x: 0.7, y: 0.6, text: "a" });
  eq(turnMarkup(turnMarkup(m, "flip"), "flip"), m);
});

t("markup: ops in output pixels, sizes from the frame's shorter side", () => {
  const pen: Mark = { t: "pen", c: 2, w: 1, pts: [0.75, 0.5, 1, 1] };
  const o = markupOps([pen], [0.5, 0, 1, 1], 1000, 2000);
  eq(o.length, 1);
  const l = o[0] as Extract<typeof o[0], { kind: "line" }>;
  near(l.pts, [500, 1000, 1000, 2000]);
  eq(l.color, "#E53935"); eq(l.alpha, 1);
  near([l.width], [0.012 * 2000]);    // frame is 2000 x 2000
  const big = markupOps([pen], [0, 0, 1, 1], 4000, 3000)[0] as typeof l;
  near([big.width], [36]);
  const small = markupOps([pen], [0, 0, 1, 1], 400, 300)[0] as typeof l;
  near([small.width], [3.6]);
  const hl = markupOps([{ t: "hl", c: 4, w: 1, pts: [0, 0] }], [0, 0, 1, 1], 400, 300)[0] as typeof l;
  eq(hl.alpha, 0.4); near([hl.width], [3.6 * 3]);
  const tx = markupOps([{ t: "text", c: 0, s: 2, x: 0.5, y: 0.25, text: "Hi" }], [0, 0, 1, 1], 400, 300)[0];
  eq(tx.kind, "text");
  const tt = tx as Extract<typeof tx, { kind: "text" }>;
  near([tt.x, tt.y, tt.size], [200, 75, 0.11 * 300]);
  eq(tt.color, "#FFFFFF"); eq(tt.text, "Hi");
});

t("markup: strokes are simplified (straight line -> 2 points, corner kept)", () => {
  const line: number[] = [];
  for (let i = 0; i <= 100; i++) line.push(i / 100, i / 200);
  eq(simplifyPts(line), [0, 0, 1, 0.5]);
  const ell: number[] = [];
  for (let i = 0; i <= 50; i++) ell.push(i / 100, 0);
  for (let i = 1; i <= 50; i++) ell.push(0.5, i / 100);
  eq(simplifyPts(ell), [0, 0, 0.5, 0, 0.5, 0.5]);
  const jitter = [0, 0, 0.3, 0.0005, 0.6, -0.0005, 1, 0];
  eq(simplifyPts(jitter), [0, 0, 1, 0]);
  eq(simplifyPts([0.2, 0.3]), [0.2, 0.3]);
});

t("markup: size budget keeps the saved meta under the server limit (~16 KB)", () => {
  eq(markupFits([]), true);
  const wild: number[] = [];
  for (let i = 0; i < 2000; i++) wild.push(((i * 7919) % 1000) / 1000, ((i * 104729) % 997) / 997);
  eq(markupFits([{ t: "pen", c: 1, w: 1, pts: wild.map((v) => Math.round(v * 1e4) / 1e4) }]), false);
  // a full recipe with markup at the budget, plus the other photo fields, stays below 16 KB of JSON
  const full = R({ geo: { rot: 90, straighten: 3.5, crop: [0.1, 0.1, 0.9, 0.9], persp: [0.1, 0.1, 0.9, 0.1, 0.9, 0.9, 0.1, 0.9], aspect: 0.7071 },
    tone: { bright: 11, contrast: 22, hi: -33, shadow: 44, white: 5, black: -6 }, color: { sat: 20, warm: 30, tint: -10 }, filter: { name: "bw", amount: 60 } });
  const pad = "x".repeat(MARKUP_BUDGET);
  if (JSON.stringify({ name: "IMG_20261201_123456_edited.jpg", size: 123456789, mtime: 1764590000, mime: "image/jpeg",
    x: { w: 4000, h: 3000, taken: 1764590000, tz: 60, lat: 52.123456, lon: 13.123456, cam: "Some Camera Model XYZ", orig: "0123456789abcdef0123456789abcdef", edit: { ...full, markup: pad } } }).length > 15000) throw new Error("too big");
});

t("turnRecipe: Dokument stays straight when turning; marks stay on the same spot", () => {
  const r = R({ geo: { persp: [0.1, 0.2, 0.9, 0.1, 0.8, 0.9, 0.2, 0.8], aspect: 0.5, crop: [0.1, 0.1, 0.9, 0.9] },
    markup: [{ t: "pen", c: 1, w: 0, pts: [0.2, 0.1] }] });
  const t1 = turnRecipe(r, "rot");
  eq(t1.geo.rot, 90);
  eq(t1.geo.persp, [0.2, 0.2, 0.8, 0.1, 0.9, 0.9, 0.1, 0.8]);
  eq(t1.geo.aspect, 2);
  eq(t1.geo.crop, [0, 0, 1, 1]);
  eq(t1.markup, turnMarkup(r.markup, "rot"));
  const r4x = turnRecipe(turnRecipe(turnRecipe(t1, "rot"), "rot"), "rot");
  eq(r4x.geo.persp, r.geo.persp); eq(r4x.geo.aspect, 0.5); eq(r4x.markup, r.markup);
  const f1 = turnRecipe(r, "flip");
  eq(f1.geo.flipH, true);
  eq(f1.geo.persp, [0.1, 0.1, 0.9, 0.2, 0.8, 0.8, 0.2, 0.9]);
  eq(f1.geo.aspect, 0.5);
  eq(f1.geo.crop, [0.1, 0.1, 0.9, 0.9]);
  const f2 = turnRecipe(f1, "flip");
  eq(f2.geo, r.geo); eq(f2.markup, r.markup);
  eq(turnRecipe(R({}), "rot").geo.persp, null);
});

t("paste keeps the target's geometry and marks, takes tone, colour, filter", () => {
  const target = R({ geo: { rot: 90, crop: [0.1, 0.1, 0.9, 0.9] }, tone: { bright: -50 }, markup: [{ t: "pen", c: 1, w: 1, pts: [0, 0] }] });
  const clip = copyable(R({ geo: { flipH: true }, tone: { bright: 30 }, color: { sat: 20 }, filter: { name: "bw", amount: 60 } }));
  const p = pasteRecipe(target, clip);
  eq(p.geo, target.geo); eq(p.markup, target.markup);
  eq(p.tone.bright, 30); eq(p.color.sat, 20); eq(p.filter, { name: "bw", amount: 60 });
});

t("geometry: frame aspect changes only the output size", () => {
  const plain = geometry(R({ geo: { persp: [0.1, 0.1, 0.9, 0.1, 0.9, 0.9, 0.1, 0.9] } }), 1000, 1000, 1);
  const g = geometry(R({ geo: { persp: [0.1, 0.1, 0.9, 0.1, 0.9, 0.9, 0.1, 0.9], aspect: 0.5 } }), 1000, 1000, 1);
  eq([g.outW, g.outH], [707, 1414]);
  near(g.m, plain.m);
  eq(R({ geo: { aspect: 0.1 } }).geo.aspect, null);
  eq(R({ geo: { aspect: 6 } }).geo.aspect, null);
  eq(ID.geo.aspect, null);
  eq(isIdentity(R({ geo: { aspect: 1.5 } })), false);
  const c = geometry(R({ geo: { aspect: 2, crop: [0, 0, 0.5, 1] } }), 1000, 1000, 1);
  eq([c.outW, c.outH], [707, 707]);
});

t("vectors: frozen values (also checked by the Gallerie app)", () => {
  const vs = vectors as { recipe: unknown; w: number; h: number; o: number; outW: number; outH: number; m: number[]; lut: number[]; color: number[]; fx: number[]; ops: unknown[] }[];
  eq(vs.length >= 20, true, "count");
  eq(vs.filter((v) => v.ops.length > 0).length >= 3, true, "markup cases");
  eq(vs.filter((v) => (v.recipe as { geo?: { aspect?: number } }).geo?.aspect).length >= 2, true, "aspect cases");
  for (const v of vs) {
    const r = R(v.recipe), g = geometry(r, v.w, v.h, v.o), e = effects(r);
    const what = JSON.stringify(v.recipe);
    eq([g.outW, g.outH], [v.outW, v.outH], what);
    near(g.m, v.m, what + " m", 1e-5);
    eq(Array.from(toneLut(r)), v.lut, what + " lut");
    near(colorMatrix(r), v.color, what + " color", 1e-5);
    near([e.shadows, e.highlights, e.pop, e.vignette, e.sharpen, e.denoise, e.skin, e.blue], v.fx, what + " fx");
    eq(JSON.stringify(markupOps(r.markup, r.geo.crop, g.outW, g.outH), (_k, x) => (typeof x === "number" ? Math.round(x * 1e4) / 1e4 : x)), JSON.stringify(v.ops), what + " ops");
  }
});

if (failed) { console.log(`${failed} recipe test(s) failed`); (globalThis as unknown as { process: { exit(n: number): void } }).process.exit(1); }
console.log("recipe: all ok");
