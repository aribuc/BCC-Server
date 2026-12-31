/*
 * Prints vectors/ai-vectors.json from the current ai.ts. Only run after a deliberate change:
 *   esbuild apps/nas/src/photos/editor/gen-ai-vectors.ts --bundle --platform=node --format=esm --outfile=dist/gen-ai.mjs && node dist/gen-ai.mjs > apps/nas/src/photos/editor/vectors/ai-vectors.json
 * Then run the Gallerie AiTest after porting the change to Ai.kt.
 */
import { blurRadius, boxBlur3, cropMask, eraseCrop, eraseEdge, growSky, headOf, lightMix, modnetSize, parseAi, skyInfo, skyMix, strokeMask, type EraseStroke } from "./ai";

const S = (w: 0 | 1 | 2, ...pts: number[]): EraseStroke => ({ w, pts });
const maskCases: { strokes: EraseStroke[]; w: number; h: number }[] = [
  { strokes: [S(1, 0.5, 0.5)], w: 40, h: 30 },
  { strokes: [S(0, 0.1, 0.2, 0.8, 0.7)], w: 50, h: 40 },
  { strokes: [S(2, 0, 0, 0.3, 0.1, 0.6, 0.05), S(1, 0.9, 0.9)], w: 33, h: 47 },
  { strokes: [S(2, 0.99, 0.01, 1, 1)], w: 64, h: 20 },
];
const masks = maskCases.map((c) => {
  const z: number[] = [];
  strokeMask(c.strokes, c.w, c.h).forEach((x, i) => { if (x === 0) z.push(i); });
  return { ...c, zeros: z };
});
const sizes = [[4000, 3000], [3000, 4000], [1234, 567], [4032, 3024], [1080, 1920], [5000, 100], [100, 100], [517, 513]].map(([w, h]) => ({ w, h, out: modnetSize(w, h) }));
const radii = [[100, 4000, 3000], [37, 4032, 3024], [1, 100, 50], [63, 512, 384], [99, 6000, 9000]].map(([a, w, h]) => ({ a, w, h, r: blurRadius(a, w, h) }));
let seed = 3;
const rnd = () => ((seed = (seed * 1103515245 + 12345) >>> 0) >>> 24);
const bw = 9, bh = 7, src = Array.from({ length: bw * bh * 4 }, (_, i) => (i % 4 === 3 ? 255 : rnd()));
const blur = { w: bw, h: bh, r: 2, src, out: Array.from(boxBlur3(new Uint8ClampedArray(src), bw, bh, 2)) };
const parseIn: unknown[] = [
  [{ tool: "blur", amount: 140 }, { tool: "erase", strokes: [{ w: 1, pts: [0.5, 0.5] }, { w: 7, pts: [0.1, 0.1] }, { w: 2, pts: [-1, 2, 0.33333, 0.4] }] }],
  [{ tool: "blur", amount: 12.6 }], [{ tool: "blur", amount: 0 }], "x", null,
  [{ tool: "light", amount: 30, at: [0.123456, 2] }, { tool: "sky", look: "sunset", amount: 80 }, { tool: "light", amount: 9 }, { tool: "blur", amount: 5 }],
  [{ tool: "light", amount: 50, at: [1] }, { tool: "sky", look: "green", amount: 80 }], [{ tool: "erase", strokes: [] }, { tool: "erase", strokes: [{ w: 0, pts: [0.1, 0.1] }] }],
];
const parse = parseIn.map((x) => ({ in: x, out: parseAi(x) }));
const rect = (w: number, h: number, x0: number, y0: number, x1: number, y1: number) => {
  const m = new Uint8Array(w * h).fill(255);
  for (let y = y0; y <= y1; y++) for (let x = x0; x <= x1; x++) m[y * w + x] = 0;
  return m;
};
const crops = [[3000, 2000, 2243, 1126, 2721, 1639], [4032, 3024, 10, 2900, 700, 3020], [1000, 800, 990, 790, 999, 799], [600, 300, 0, 100, 599, 120],
  [100, 80, 50, 40, 50, 40], [5000, 700, 100, 100, 4900, 600], [1080, 1920, 300, 800, 777, 1333]]
  .map(([w, h, x0, y0, x1, y1]) => ({ w, h, rect: [x0, y0, x1, y1], out: eraseCrop(rect(w, h, x0, y0, x1, y1), w, h) }));
const cm = { strokes: [S(2, 0.2, 0.3, 0.7, 0.6)], w: 50, h: 40, crop: { x: 3, y: 2, w: 30, h: 20, sw: 13, sh: 9 } };
const cropMaskV = { ...cm, out: Array.from(cropMask(strokeMask(cm.strokes, cm.w, cm.h), cm.w, cm.crop)) };
const ed = { strokes: [S(0, 0.3, 0.4, 0.6, 0.5)], w: 48, h: 36 };
const edge = { ...ed, alpha: Array.from(eraseEdge(strokeMask(ed.strokes, ed.w, ed.h), ed.w, ed.h).alpha) };
// a pale sky with a cloud and a twig over dark ground; the same picture with a person in the middle
const sw = 24, sh = 20, sn = sw * sh;
const scene = Array.from({ length: sn * 4 }, (_, i) => {
  const p = i >> 2, x = p % sw, y = Math.floor(p / sw), c = i % 4;
  if (c === 3) return 255;
  if (y >= 12) return [70, 95, 40][c] + (rnd() >> 4);
  if (x === 7) return 35 + c;
  return [168, 172, 180][c] + (x > 14 && y < 6 ? 60 : 0) + (rnd() >> 5);
});
const skyM = Uint8Array.from({ length: sn }, (_, p) => (p >= 12 * sw ? 0 : p % sw === 7 || p % sw === 8 ? 90 : 250));
const wide = growSky(skyM, sw, sh), info = skyInfo(new Uint8ClampedArray(scene), skyM, sw, sh);
const person = Uint8Array.from({ length: sn }, (_, p) => { const x = p % sw, y = Math.floor(p / sw); return x > 8 && x < 16 && y > 3 ? 255 : x === 8 && y > 5 ? 120 : 0; });
const row = 4;      // the second strip starts here
const inRows = (f: (px: Uint8ClampedArray, a: number, b: number, y0: number) => void): number[] => {
  const px = new Uint8ClampedArray(scene);
  f(px.subarray(0, 4 * row * sw), 0, row * sw, 0); f(px.subarray(4 * row * sw), row * sw, sn, row);
  return Array.from(px);
};
const skies = (["blue", "sunset"] as const).map((look) => ({ look, amount: 80, out: inRows((px, a, b, y0) => skyMix(px, skyM.subarray(a, b), wide.subarray(a, b), sw, sh, y0, look, 80, info)) }));
const at = headOf(person, sw, sh);
const light = { person: Array.from(person), head: at, amount: 70, out: inRows((px, a, b, y0) => lightMix(px, person.subarray(a, b), sw, sh, y0, 70, at)) };
const look = { w: sw, h: sh, row, src: scene, mask: Array.from(skyM), wide: Array.from(wide), info, skies, light };
(globalThis as unknown as { process: { stdout: { write(s: string): void } } }).process.stdout.write(JSON.stringify({ masks, sizes, radii, blur, parse, crops, cropMask: cropMaskV, edge, look }) + "\n");
