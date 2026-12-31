/* KI tools, the pure part (npm test, Node). The same vectors are checked by the Gallerie app (AiTest). */
import { packErase, unpackErase, ERASE_REQ, ERASE_OUT, memoErase } from "./ai";
import { blurRadius, boxBlur3, composite, cropMask, ERASE_EDGE, ERASE_W, eraseCrop, eraseEdge, eraseOf, blurOf, growSky, hasPerson, headOf, lightMix, modnetSize, skyInfo, skyMix, type SkyLook, parseAi, strokeMask, withBlur, withErase } from "./ai";
import { copyable, isIdentity, markupFits, MARKUP_BUDGET, parseRecipe, pasteRecipe } from "./recipe";
import vectors from "./vectors/ai-vectors.json";

let failed = 0;
function t(name: string, fn: () => void) {
  try { fn(); console.log("ok  ", name); } catch (e) { failed++; console.log("FAIL", name, e); }
}
function eq(a: unknown, b: unknown, what = "") {
  const sa = JSON.stringify(a), sb = JSON.stringify(b);
  if (sa !== sb) throw new Error(`${what}: ${sa} != ${sb}`);
}
const zeros = (m: Uint8Array) => { let n = 0; for (const v of m) if (v === 0) n++; return n; };

t("parseKeepsOrderAndDropsBad", () => {
  const a = parseAi([
    { tool: "blur", amount: 140 },
    { tool: "erase", strokes: [{ w: 1, pts: [0.5, 0.5] }, { w: 7, pts: [0.1, 0.1] }, { w: 0, pts: [0.2] }, { w: 2, pts: [-1, 2, 0.3, 0.4] }] },
    { tool: "sky" },
    { tool: "erase", strokes: [{ w: 0, pts: [0.9, 0.9] }] },
  ]);
  eq(a, [{ tool: "erase", strokes: [{ w: 1, pts: [0.5, 0.5] }, { w: 2, pts: [0, 1, 0.3, 0.4] }] }, { tool: "blur", amount: 100 }]);
  eq(parseAi("x"), []);
  eq(parseAi([{ tool: "blur", amount: 0 }]), []);
  eq(parseAi([{ tool: "erase", strokes: [] }]), []);
});

t("identityWithoutAi", () => {
  eq(isIdentity(parseRecipe({})), true);
  eq(parseRecipe({}).ai, []);
  eq(isIdentity(parseRecipe({ ai: [{ tool: "blur", amount: 30 }] })), false);
  eq(isIdentity(parseRecipe({ ai: [{ tool: "erase", strokes: [{ w: 0, pts: [0.5, 0.5] }] }] })), false);
});

t("helpers read and write the list", () => {
  let r = parseRecipe({});
  r = withBlur(r, 40);
  r = withErase(r, [{ w: 1, pts: [0.1, 0.2] }]);
  eq(r.ai, [{ tool: "erase", strokes: [{ w: 1, pts: [0.1, 0.2] }] }, { tool: "blur", amount: 40 }]);
  eq(blurOf(r), 40);
  eq(eraseOf(r), [{ w: 1, pts: [0.1, 0.2] }]);
  eq(withBlur(withErase(r, []), 0).ai, []);
  eq(parseRecipe(JSON.parse(JSON.stringify(r))).ai, r.ai);
});

t("sky and light from the app stay when the website changes something else", () => {
  let r = parseRecipe({ ai: [{ tool: "light", amount: 30, at: [0.25, 0.5] }, { tool: "sky", look: "sunset", amount: 80 }] });
  r = withBlur(r, 40);
  eq(r.ai, [{ tool: "sky", look: "sunset", amount: 80 }, { tool: "blur", amount: 40 }, { tool: "light", amount: 30, at: [0.25, 0.5] }]);
  eq(parseRecipe(JSON.parse(JSON.stringify(r))).ai, r.ai);
});

t("pasteKeepsTargetAi", () => {
  const target = parseRecipe({ ai: [{ tool: "blur", amount: 30 }] });
  const clip = parseRecipe({ tone: { bright: 20 }, ai: [{ tool: "erase", strokes: [{ w: 0, pts: [0.5, 0.5] }] }] });
  eq(pasteRecipe(target, clip).ai, target.ai);
  eq(copyable(clip).ai, []);
});

t("strokeMaskDot", () => {
  const m = strokeMask([{ w: 1, pts: [0.5, 0.5] }], 100, 100);
  eq(m.length, 10000);
  // diameter 0.05 * 100 = 5 px, radius 2.5 around (50,50): pixel centres within 2.5
  let n = 0;
  for (let y = 0; y < 100; y++) for (let x = 0; x < 100; x++) if (Math.hypot(x + 0.5 - 50, y + 0.5 - 50) <= 2.5) n++;
  eq(zeros(m), n);
  eq(m[50 * 100 + 50], 0);
  eq(m[50 * 100 + 53], 255);
  eq(m[0], 255);
});

t("strokeMask line covers the segment", () => {
  const m = strokeMask([{ w: 0, pts: [0.1, 0.5, 0.9, 0.5] }], 200, 100);   // r = 0.02*100/2 = 1 px
  for (let x = 21; x < 179; x++) eq(m[50 * 200 + x], 0, "x" + x);
  eq(m[40 * 200 + 100], 255);
});

t("maskCoversBorder", () => {
  const m = strokeMask([{ w: 2, pts: [0, 0, 1, 1, 0, 1, 1, 0] }], 64, 48);
  eq(m.length, 64 * 48);
  eq(m[0], 0);
  eq(m[64 * 48 - 1], 0);
  if (zeros(m) < 64 * 48 / 4) throw new Error("too few");
});

t("modnetSizeMultipleOf32", () => {
  eq(modnetSize(4000, 3000), [512, 384]);
  eq(modnetSize(3000, 4000), [384, 512]);
  eq(modnetSize(100, 100), [512, 512]);
  eq(modnetSize(5000, 100), [512, 32]);
  for (const [w, h] of [[1234, 567], [4032, 3024], [1080, 1920]]) {
    const [a, b] = modnetSize(w, h);
    eq([a % 32, b % 32, Math.max(a, b)], [0, 0, 512]);
  }
});

t("blurRadiusScales", () => {
  eq(blurRadius(100, 4000, 3000), 80);
  eq(blurRadius(50, 4000, 3000), 40);
  eq(blurRadius(1, 100, 50), 1);
  eq(blurRadius(100, 512, 384), 10);
});

t("noPersonDetected", () => {
  eq(hasPerson(new Uint8Array(100)), false);
  const a = new Uint8Array(100); a.fill(255, 0, 1);
  eq(hasPerson(a), false);          // 1 % < 2 %
  a.fill(255, 0, 3);
  eq(hasPerson(a), true);
});

t("compositeBlends", () => {
  const o = new Uint8ClampedArray([200, 100, 0, 255, 200, 100, 0, 255, 200, 100, 0, 255]);
  const b = new Uint8ClampedArray([0, 0, 100, 255, 0, 0, 100, 255, 0, 0, 100, 255]);
  const out = composite(o, b, new Uint8Array([255, 0, 128]));
  eq(Array.from(out), [200, 100, 0, 255, 0, 0, 100, 255, 100, 50, 50, 255]);
});

t("boxBlur3 keeps flat areas and the size", () => {
  const a = new Uint8ClampedArray(6 * 4 * 4).fill(77);
  eq(Array.from(boxBlur3(a, 6, 4, 2)), Array.from(a));
});

t("budgetCountsErase", () => {
  eq(ERASE_W, [0.02, 0.05, 0.1]);
  const pts = Array.from({ length: 1000 }, (_, i) => (i % 97) / 97);
  const big = [{ w: 1 as const, pts }];
  eq(markupFits([], []), true);
  eq(markupFits([], big), JSON.stringify(big).length <= MARKUP_BUDGET);
  eq(markupFits([{ t: "pen", c: 0, w: 0, pts }], big), false);
});

const holeMask = (w: number, h: number, x0: number, y0: number, x1: number, y1: number) => {
  const m = new Uint8Array(w * h).fill(255);
  for (let y = y0; y <= y1; y++) for (let x = x0; x <= x1; x++) m[y * w + x] = 0;
  return m;
};

t("eraseCropNoHole", () => eq(eraseCrop(new Uint8Array(12).fill(255), 4, 3), null));

t("eraseCropTwiceTheHole", () => {
  // hole 479 x 514 in 3000 x 2000: crop side 2 x 514, scaled to 512 for MI-GAN
  eq(eraseCrop(holeMask(3000, 2000, 2243, 1126, 2721, 1639), 3000, 2000), { x: 1969, y: 869, w: 1028, h: 1028, sw: 512, sh: 512 });
});

t("eraseCropAtLeast512", () => {
  eq(eraseCrop(holeMask(4000, 3000, 1995, 1495, 2004, 1504), 4000, 3000), { x: 1744, y: 1244, w: 512, h: 512, sw: 512, sh: 512 });
});

t("eraseCropStaysInside", () => {
  eq(eraseCrop(holeMask(1000, 800, 0, 0, 9, 9), 1000, 800), { x: 0, y: 0, w: 512, h: 512, sw: 512, sh: 512 });
  eq(eraseCrop(holeMask(1000, 800, 990, 790, 999, 799), 1000, 800), { x: 488, y: 288, w: 512, h: 512, sw: 512, sh: 512 });
});

t("eraseCropSmallPictures", () => {
  eq(eraseCrop(holeMask(600, 300, 0, 100, 599, 120), 600, 300), { x: 0, y: 0, w: 600, h: 300, sw: 512, sh: 256 });
  eq(eraseCrop(holeMask(100, 80, 50, 40, 50, 40), 100, 80), { x: 0, y: 0, w: 100, h: 80, sw: 100, sh: 80 });
});

t("cropMaskNearest", () => {
  const m = new Uint8Array(16).map((_, i) => i);
  eq(Array.from(cropMask(m, 4, { x: 0, y: 0, w: 4, h: 4, sw: 2, sh: 2 })), [5, 7, 13, 15]);
  eq(Array.from(cropMask(m, 4, { x: 1, y: 2, w: 2, h: 2, sw: 2, sh: 2 })), [9, 10, 13, 14]);
});

t("eraseEdgeGrowsAndFeathers", () => {
  // 41 x 1 line, hole at x = 0: full up to 8 px, soft to 16 px, then untouched
  const m = new Uint8Array(41).fill(255); m[0] = 0;
  const e = eraseEdge(m, 41, 1);
  eq([e.alpha[0], e.alpha[8], e.alpha[12], e.alpha[15], e.alpha[16], e.alpha[40]], [255, 255, 128, 32, 0, 0]);
  eq([e.mask[0], e.mask[15], e.mask[16]], [1, 1, 0]);
  eq(ERASE_EDGE, { grow: 8, feather: 8 });
});

t("eraseEdgeDiagonalAndEmpty", () => {
  const m = new Uint8Array(20 * 20).fill(255); m[0] = 0;
  eq(eraseEdge(m, 20, 20).alpha[6 * 20 + 6], 255);
  const none = eraseEdge(new Uint8Array(9).fill(255), 3, 3);
  eq([Math.max(...none.alpha), Math.max(...none.mask)], [0, 0]);
});

t("vectorsMatch", () => {
  const v = vectors as unknown as { masks: { strokes: never; w: number; h: number; zeros: number[] }[]; sizes: { w: number; h: number; out: number[] }[];
    radii: { a: number; w: number; h: number; r: number }[]; blur: { w: number; h: number; r: number; src: number[]; out: number[] };
    parse: { in: unknown; out: unknown }[]; crops: { w: number; h: number; rect: number[]; out: unknown }[];
    cropMask: { strokes: never; w: number; h: number; crop: { x: number; y: number; w: number; h: number; sw: number; sh: number }; out: number[] };
    edge: { strokes: never; w: number; h: number; alpha: number[] } };
  for (const k of v.masks) {
    const m = strokeMask(k.strokes, k.w, k.h), z: number[] = [];
    m.forEach((x, i) => { if (x === 0) z.push(i); });
    eq(z, k.zeros, "mask");
  }
  for (const k of v.sizes) eq(modnetSize(k.w, k.h), k.out, "size");
  for (const k of v.radii) eq(blurRadius(k.a, k.w, k.h), k.r, "radius");
  eq(Array.from(boxBlur3(new Uint8ClampedArray(v.blur.src), v.blur.w, v.blur.h, v.blur.r)), v.blur.out, "blur");
  for (const k of v.parse) eq(parseAi(k.in), k.out, "parse");
  for (const k of v.crops) eq(eraseCrop(holeMask(k.w, k.h, k.rect[0], k.rect[1], k.rect[2], k.rect[3]), k.w, k.h), k.out, "crop");
  eq(Array.from(cropMask(strokeMask(v.cropMask.strokes, v.cropMask.w, v.cropMask.h), v.cropMask.w, v.cropMask.crop)), v.cropMask.out, "cropMask");
  eq(Array.from(eraseEdge(strokeMask(v.edge.strokes, v.edge.w, v.edge.h), v.edge.w, v.edge.h).alpha), v.edge.alpha, "edge");
  if (v.masks.length < 3 || v.crops.length < 5 || !v.edge) throw new Error("vectors missing");
});

t("skyAndLightMatch", () => {
  const v = vectors.look, { w, h, row } = v, mask = Uint8Array.from(v.mask), wide = growSky(mask, w, h), info = skyInfo(new Uint8ClampedArray(v.src), mask, w, h);
  eq(Array.from(wide), v.wide); eq(info, v.info);
  // two strips, like on a big photo
  const rows = (f: (px: Uint8ClampedArray, a: number, b: number, y0: number) => void) => {
    const px = new Uint8ClampedArray(v.src), n = row * w;
    f(px.subarray(0, 4 * n), 0, n, 0); f(px.subarray(4 * n), n, w * h, row);
    return Array.from(px);
  };
  for (const s of v.skies) eq(rows((px, a, b, y) => skyMix(px, mask.subarray(a, b), wide.subarray(a, b), w, h, y, s.look as SkyLook, s.amount, info)), s.out, s.look);
  const person = Uint8Array.from(v.light.person), at = headOf(person, w, h);
  eq(at, v.light.head);
  eq(rows((px, a, b, y) => lightMix(px, person.subarray(a, b), w, h, y, v.light.amount, at)), v.light.out, "light");
});

const EN = 512 * 512;
t("packEraseLayout", () => {
  const rgba = new Uint8ClampedArray(EN * 4), mask = new Uint8Array(EN);
  rgba.set([10, 20, 30, 99], 0); rgba.set([1, 2, 3, 4], 4);
  mask[5] = 1; mask[6] = 200;
  const b = packErase(rgba, mask);
  eq(b.length, ERASE_REQ); eq(ERASE_REQ, 1048576);
  eq([...b.slice(0, 6)], [10, 20, 30, 1, 2, 3]);
  eq([b[3 * EN + 4], b[3 * EN + 5], b[3 * EN + 6]], [0, 1, 1]);
});

t("packEraseWrongSize", () => {
  let n = 0;
  try { packErase(new Uint8ClampedArray(16), new Uint8Array(EN)); } catch { n++; }
  try { packErase(new Uint8ClampedArray(EN * 4), new Uint8Array(3)); } catch { n++; }
  eq(n, 2);
});

t("unpackEraseRgba", () => {
  const rgb = new Uint8Array(ERASE_OUT); rgb.set([7, 8, 9, 4, 5, 6]);
  const px = unpackErase(rgb);
  eq(px.length, EN * 4);
  eq([...px.slice(0, 8)], [7, 8, 9, 255, 4, 5, 6, 255]);
  let n = 0; try { unpackErase(new Uint8Array(5)); } catch { n++; } eq(n, 1);
});

const memoRuns: Promise<void>[] = [];
t("memoEraseReusesSameJob", () => {
  let calls = 0;
  const f = memoErase(async (b: Uint8Array) => { calls++; return new Uint8Array([b[0] + 1]); }, async (b) => String(b[0]), 2);
  memoRuns.push((async () => {
    eq([...await f(new Uint8Array([1]))], [2]);
    eq([...await f(new Uint8Array([1]))], [2]);
    eq(calls, 1, "same job once");
    await f(new Uint8Array([2])); await f(new Uint8Array([3]));
    await f(new Uint8Array([1]));
    eq(calls, 4, "oldest dropped after 2");
    let bad = 0;
    const g = memoErase(async () => { bad++; throw new Error("x"); }, async () => "k", 2);
    await g(new Uint8Array(1)).catch(() => 0); await g(new Uint8Array(1)).catch(() => 0);
    eq(bad, 2, "errors are not kept");
  })());
});
await Promise.all(memoRuns).catch((e) => { failed++; console.log("FAIL memoEraseReusesSameJob", e); });

if (failed) { console.log(failed + " failed"); (globalThis as unknown as { process: { exit(n: number): void } }).process.exit(1); }

