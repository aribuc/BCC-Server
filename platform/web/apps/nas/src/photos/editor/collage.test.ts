/* Collage layouts and fitting (npm test, Node). The Gallerie app runs the same cases (CollageTest). */
import { LAYOUTS, cellRects, cellSource, collageName } from "./collage";

let failed = 0;
function t(name: string, fn: () => void) {
  try { fn(); console.log("ok  ", name); } catch (e) { failed++; console.log("FAIL", name, e); }
}
function eq(a: unknown, b: unknown, what = "") {
  const sa = JSON.stringify(a), sb = JSON.stringify(b);
  if (sa !== sb) throw new Error(`${what}: ${sa} != ${sb}`);
}
const near = (a: number, b: number, what: string, tol = 1e-9) => { if (Math.abs(a - b) > tol) throw new Error(`${what}: ${a} != ${b}`); };

t("every count 2..9 has two layouts with that many cells", () => {
  for (let n = 2; n <= 9; n++) {
    const ls = LAYOUTS[n as keyof typeof LAYOUTS];
    eq(ls.length, 2, `layouts for ${n}`);
    ls.forEach((l, i) => eq(l.length, n, `cells in ${n}/${i}`));
  }
});

t("every layout covers the square without gaps or overlap", () => {
  for (let n = 2; n <= 9; n++) LAYOUTS[n as keyof typeof LAYOUTS].forEach((l, li) => {
    let sum = 0;
    for (const [x, y, w, h] of l) {
      if (x < -1e-9 || y < -1e-9 || x + w > 1 + 1e-9 || y + h > 1 + 1e-9 || w <= 0 || h <= 0) throw new Error(`${n}/${li}: cell out of range`);
      sum += w * h;
    }
    near(sum, 1, `${n}/${li} area`);
    for (let i = 0; i < l.length; i++) for (let j = i + 1; j < l.length; j++) {
      const [a, b] = [l[i], l[j]];
      const ox = Math.min(a[0] + a[2], b[0] + b[2]) - Math.max(a[0], b[0]);
      const oy = Math.min(a[1] + a[3], b[1] + b[3]) - Math.max(a[1], b[1]);
      if (ox > 1e-9 && oy > 1e-9) throw new Error(`${n}/${li}: cells ${i} and ${j} overlap`);
    }
  });
});

t("cellRects with border: inside the picture, 45 px between and around at 3000", () => {
  for (let n = 2; n <= 9; n++) LAYOUTS[n as keyof typeof LAYOUTS].forEach((l, li) => {
    const r = cellRects(l, 3000, true);
    for (const [x, y, w, h] of r) {
      if (x < 45 || y < 45 || x + w > 3000 - 45 || y + h > 3000 - 45) throw new Error(`${n}/${li}: border < 45 px: ${[x, y, w, h]}`);
    }
    for (let i = 0; i < r.length; i++) for (let j = i + 1; j < r.length; j++) {
      const [a, b] = [r[i], r[j]];
      const gx = Math.max(a[0], b[0]) - Math.min(a[0] + a[2], b[0] + b[2]);
      const gy = Math.max(a[1], b[1]) - Math.min(a[1] + a[3], b[1] + b[3]);
      if (Math.max(gx, gy) < 45) throw new Error(`${n}/${li}: gap ${Math.max(gx, gy)} between ${i} and ${j}`);
    }
  });
});

t("cellRects without border: edge to edge", () => {
  eq(cellRects(LAYOUTS[2][0], 3000, false), [[0, 0, 1500, 3000], [1500, 0, 1500, 3000]]);
});

t("cellSource: a panorama fills a tall cell without stretching, inside the picture", () => {
  const [sx, sy, sw, sh] = cellSource(4000, 1000, 500, 1000, 1, 0.5, 0.5);
  near(sw / sh, 0.5, "ratio");
  eq([sx, sy, sw, sh], [1750, 0, 500, 1000]);
});

t("cellSource: zoom 2 halves the cut; cx 0 / 1 push to the edge, never past it", () => {
  const z = cellSource(4000, 1000, 500, 1000, 2, 0.5, 0.5);
  near(z[2], 250, "zoom sw");
  eq(cellSource(4000, 1000, 500, 1000, 1, 0, 0.5)[0], 0);
  const r = cellSource(4000, 1000, 500, 1000, 1, 1, 0.5);
  eq(r[0] + r[2], 4000);
  const tall = cellSource(900, 1600, 1000, 500, 1, 0.5, 1);    // portrait photo in a wide cell: cut moves down to the edge
  near(tall[2] / tall[3], 2, "tall ratio");
  near(tall[1] + tall[3], 1600, "tall bottom");
});

t("collageName: Collage_JJJJMMTT_HHMMSS.jpg in local time", () => {
  eq(collageName(new Date(2026, 11, 1, 17, 5, 9)), "Collage_20261201_170509.jpg");
});

if (failed) { console.log(`${failed} collage test(s) failed`); (globalThis as unknown as { process: { exit(n: number): void } }).process.exit(1); }
console.log("collage: all ok");
