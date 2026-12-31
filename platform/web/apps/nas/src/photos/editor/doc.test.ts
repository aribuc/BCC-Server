/* Document finder (npm test, Node). The Gallerie app runs the same cases (DocTest). */
import { docAspect, findDocument, moveQuad } from "./doc";
import { parseRecipe } from "./recipe";

let failed = 0;
function t(name: string, fn: () => void) {
  try { fn(); console.log("ok  ", name); } catch (e) { failed++; console.log("FAIL", name, e); }
}
function nearQuad(got: number[] | null, want: number[], what: string, tol = 0.03) {
  if (!got) throw new Error(`${what}: no document found`);
  got.forEach((x, i) => { if (Math.abs(x - want[i]) > tol) throw new Error(`${what}[${i}]: ${got} != ${want}`); });
}

/** Grey picture: `paper` inside the quad (TL, TR, BR, BL in 0..1), `back` outside, plus +-noise (fixed seed). */
function synth(w: number, h: number, quad: number[] | null, paper: number, back: number, noise: number): Uint8Array {
  let seed = 12345;
  const rnd = () => { seed = (seed * 1103515245 + 12345) % 2147483648; return seed / 2147483648; };
  const out = new Uint8Array(w * h);
  const inside = (x: number, y: number) => {
    if (!quad) return false;
    for (let i = 0; i < 4; i++) {
      const ax = quad[i * 2] * w, ay = quad[i * 2 + 1] * h, bx = quad[(i * 2 + 2) % 8] * w, by = quad[(i * 2 + 3) % 8] * h;
      if ((bx - ax) * (y - ay) - (by - ay) * (x - ax) < 0) return false;
    }
    return true;
  };
  for (let y = 0; y < h; y++) for (let x = 0; x < w; x++) {
    const v = (inside(x + 0.5, y + 0.5) ? paper : back) + (rnd() * 2 - 1) * noise;
    out[y * w + x] = Math.max(0, Math.min(255, Math.round(v)));
  }
  return out;
}
function turned(cx: number, cy: number, hw: number, hh: number, deg: number, w: number, h: number): number[] {
  const a = (deg * Math.PI) / 180, c = Math.cos(a), s = Math.sin(a), q: number[] = [];
  for (const [dx, dy] of [[-hw, -hh], [hw, -hh], [hw, hh], [-hw, hh]]) q.push((cx + dx * c - dy * s) / w, (cy + dx * s + dy * c) / h);
  return q;
}

t("straight sheet on a dark table", () => {
  const q = [0.2, 0.15, 0.8, 0.15, 0.8, 0.85, 0.2, 0.85];
  nearQuad(findDocument(synth(240, 180, q, 230, 60, 20), 240, 180), q, "straight");
});

t("sheet turned by 15 degrees", () => {
  const q = turned(120, 90, 60, 70, 15, 240, 180);
  nearQuad(findDocument(synth(240, 180, q, 220, 50, 25), 240, 180), q, "turned");
});

t("sheet seen at an angle (trapezoid)", () => {
  const q = [0.3, 0.12, 0.72, 0.18, 0.86, 0.88, 0.12, 0.82];
  nearQuad(findDocument(synth(256, 192, q, 240, 90, 15), 256, 192), q, "trapezoid");
});

t("aspect: A4 sheet in slight perspective is about 0.707", () => {
  const a = docAspect([0.3, 0.1, 0.7, 0.1, 0.72, 0.694, 0.28, 0.694], 1000, 1000);
  if (Math.abs(a - 0.707) > 0.05) throw new Error("aspect " + a);
  const wide = docAspect([0, 0, 1, 0, 1, 1, 0, 1], 400, 100);
  if (Math.abs(wide - 4) > 1e-9) throw new Error("wide " + wide);
});

t("moving a corner of a found document keeps its shape right; a plain perspective fix stays free", () => {
  const found = parseRecipe({ geo: { persp: [0.3, 0.1, 0.7, 0.1, 0.72, 0.694, 0.28, 0.694], aspect: 0.707 } });
  const q = [0, 0, 1, 0, 1, 0.5, 0, 0.5];
  const m = moveQuad(found, q, 400, 200);
  if (m.geo.persp?.join() !== q.join()) throw new Error("persp " + m.geo.persp);
  if (Math.abs((m.geo.aspect ?? 0) - 4) > 1e-9) throw new Error("aspect " + m.geo.aspect);
  const free = moveQuad(parseRecipe({}), q, 400, 200);
  if (free.geo.aspect !== null || free.geo.persp?.join() !== q.join()) throw new Error("free " + JSON.stringify(free.geo));
});

t("no sheet: all bright, all dark, pure noise, sheet fills everything", () => {
  for (const [what, img] of [
    ["bright", synth(200, 150, null, 0, 230, 5)],
    ["dark", synth(200, 150, null, 0, 30, 5)],
    ["noise", synth(200, 150, null, 0, 128, 127)],
    ["full", synth(200, 150, [0, 0, 1, 0, 1, 1, 0, 1], 230, 40, 10)],
  ] as [string, Uint8Array][]) {
    const got = findDocument(img, 200, 150);
    if (got !== null) throw new Error(`${what}: found ${got}`);
  }
});

t("small sheet (under 20 %) is not a document", () => {
  const q = [0.4, 0.4, 0.6, 0.4, 0.6, 0.6, 0.4, 0.6];
  const got = findDocument(synth(200, 150, q, 230, 40, 10), 200, 150);
  if (got !== null) throw new Error("found " + got);
});

t("bright sky over dark land is not a document (covers a whole edge)", () => {
  const sky = synth(240, 180, [0, 0, 1, 0, 1, 0.55, 0, 0.55], 200, 70, 10);
  const got = findDocument(sky, 240, 180);
  if (got !== null) throw new Error("found " + got);
  const side = synth(240, 180, [0, 0, 0.5, 0, 0.5, 1, 0, 1], 220, 50, 10);
  if (findDocument(side, 240, 180) !== null) throw new Error("left half found");
  const band = synth(240, 180, [0, 0.3, 1, 0.3, 1, 0.65, 0, 0.65], 210, 60, 10);
  if (findDocument(band, 240, 180) !== null) throw new Error("band from edge to edge found");
});

t("sheet that touches one edge only in part is still found", () => {
  const q = [0.15, 0, 0.6, 0, 0.6, 0.8, 0.15, 0.8];
  nearQuad(findDocument(synth(240, 180, q, 230, 60, 10), 240, 180), [0.15, 0, 0.6, 0, 0.6, 0.8, 0.15, 0.8], "edge", 0.04);
});

if (failed) { console.log(`${failed} doc test(s) failed`); (globalThis as unknown as { process: { exit(n: number): void } }).process.exit(1); }
console.log("doc: all ok");
