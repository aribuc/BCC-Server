/*
 * Prints vectors/recipe-vectors.json from the current recipe.ts. Only run after a deliberate formula change:
 *   esbuild apps/nas/src/photos/editor/gen-vectors.ts --bundle --platform=node --format=esm --outfile=dist/gen.mjs && node dist/gen.mjs > apps/nas/src/photos/editor/vectors/recipe-vectors.json
 * Then run the Gallerie RecipeTest after porting the change to Recipe.kt.
 */
import { colorMatrix, effects, FILTERS, geometry, markupOps, parseRecipe, toneLut } from "./recipe";

const cases: { recipe: unknown; w: number; h: number; o: number }[] = [
  { recipe: {}, w: 400, h: 300, o: 1 },
  { recipe: { geo: { rot: 90 } }, w: 400, h: 300, o: 1 },
  { recipe: { geo: { rot: 180 } }, w: 400, h: 300, o: 1 },
  { recipe: { geo: { rot: 270 } }, w: 400, h: 300, o: 1 },
  { recipe: {}, w: 4000, h: 3000, o: 6 },
  { recipe: {}, w: 4000, h: 3000, o: 8 },
  { recipe: {}, w: 4000, h: 3000, o: 3 },
  { recipe: { geo: { rot: 90, flipH: true } }, w: 4000, h: 3000, o: 6 },
  { recipe: { geo: { straighten: 10 } }, w: 400, h: 300, o: 1 },
  { recipe: { geo: { straighten: -33.5, rot: 90 } }, w: 1000, h: 700, o: 1 },
  { recipe: { geo: { flipH: true } }, w: 400, h: 300, o: 1 },
  { recipe: { geo: { crop: [0.1, 0.1, 0.9, 0.9] } }, w: 400, h: 300, o: 1 },
  { recipe: { geo: { persp: [0.1, 0.2, 0.9, 0.1, 0.8, 0.9, 0.2, 0.8] } }, w: 400, h: 300, o: 1 },
  { recipe: { geo: { rot: 270, straighten: 5, persp: [0.05, 0, 1, 0.1, 0.95, 1, 0, 0.9], crop: [0.2, 0, 1, 0.75] } }, w: 6000, h: 4000, o: 6 },
];
for (const k of ["bright", "contrast", "highlights", "shadows", "white", "black"]) for (const v of [-100, 100]) cases.push({ recipe: { tone: { [k]: v } }, w: 10, h: 10, o: 1 });
for (const k of ["sat", "warmth", "tint", "skin", "blue", "pop", "vignette"]) for (const v of [-100, 100]) cases.push({ recipe: { color: { [k]: v } }, w: 10, h: 10, o: 1 });
for (const k of ["sharpen", "denoise"]) cases.push({ recipe: { color: { [k]: 100 } }, w: 10, h: 10, o: 1 });
for (const f of FILTERS) for (const a of [50, 100]) cases.push({ recipe: { filter: { name: f.name, amount: a } }, w: 10, h: 10, o: 1 });
cases.push({ recipe: { tone: { bright: 30, contrast: -20, black: 15 }, color: { sat: 40, warmth: -25, tint: 10 }, filter: { name: "film", amount: 70 } }, w: 10, h: 10, o: 1 });
cases.push({ recipe: { geo: { persp: [0.1, 0.05, 0.9, 0.1, 0.95, 0.9, 0.05, 0.95], aspect: 0.7071 } }, w: 4000, h: 3000, o: 1 });
cases.push({ recipe: { geo: { rot: 90, aspect: 1.5, crop: [0.1, 0.2, 0.8, 0.9] } }, w: 4000, h: 3000, o: 6 });
const MARKS = [
  { t: "pen", c: 2, w: 1, pts: [0.1, 0.1, 0.5, 0.6, 0.9, 0.2] },
  { t: "hl", c: 4, w: 2, pts: [0.2, 0.8, 0.7, 0.8] },
  { t: "text", c: 0, s: 1, x: 0.5, y: 0.4, text: "Hallo" },
];
cases.push({ recipe: { markup: MARKS }, w: 400, h: 300, o: 1 });
cases.push({ recipe: { geo: { crop: [0.25, 0, 0.75, 0.5] }, markup: MARKS }, w: 4000, h: 3000, o: 1 });
cases.push({ recipe: { geo: { rot: 90, aspect: 0.75 }, markup: MARKS }, w: 4000, h: 3000, o: 6 });

const r6 = (x: number) => Math.round(x * 1e6) / 1e6 + 0;
const out = cases.map((c) => {
  const r = parseRecipe(c.recipe), g = geometry(r, c.w, c.h, c.o), e = effects(r);
  return { ...c, outW: g.outW, outH: g.outH, m: g.m.map(r6), lut: Array.from(toneLut(r)), color: colorMatrix(r).map(r6),
    fx: [e.shadows, e.highlights, e.pop, e.vignette, e.sharpen, e.denoise, e.skin, e.blue],
    ops: JSON.parse(JSON.stringify(markupOps(r.markup, r.geo.crop, g.outW, g.outH), (_k, x) => (typeof x === "number" ? Math.round(x * 1e4) / 1e4 : x))) };
});
const json = "[\n" + out.map((x) => "  " + JSON.stringify(x)).join(",\n") + "\n]\n";
(globalThis as unknown as { process: { stdout: { write(s: string): void } } }).process.stdout.write(json);
