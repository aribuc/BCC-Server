/*
 * Collage: layouts (cells in 0..1 of the square), the pixel boxes with the white border, and which part of a photo
 * fills a cell (cover, no stretching). Pure functions; same code in the Gallerie app (editor/Collage.kt).
 */
export type Cell = [number, number, number, number];

/** rows from top to bottom: [height, number of equal cells] */
function rows(spec: [number, number][]): Cell[] {
  const out: Cell[] = [];
  let y = 0;
  for (const [h, n] of spec) {
    for (let i = 0; i < n; i++) out.push([i / n, y, 1 / n, h]);
    y += h;
  }
  return out;
}
/** columns from left to right: [width, number of equal cells] */
const cols = (spec: [number, number][]): Cell[] => rows(spec).map(([x, y, w, h]) => [y, x, h, w]);
const T = 1 / 3;

export const LAYOUTS: Record<2 | 3 | 4 | 5 | 6 | 7 | 8 | 9, Cell[][]> = {
  2: [cols([[0.5, 1], [0.5, 1]]), rows([[0.5, 1], [0.5, 1]])],
  3: [[[0, 0, 0.5, 1], [0.5, 0, 0.5, 0.5], [0.5, 0.5, 0.5, 0.5]], rows([[0.5, 1], [0.5, 2]])],
  4: [rows([[0.5, 2], [0.5, 2]]), rows([[2 * T, 1], [T, 3]])],
  5: [rows([[0.5, 2], [0.5, 3]]), [[0, 0, 0.5, 1], [0.5, 0, 0.25, 0.5], [0.75, 0, 0.25, 0.5], [0.5, 0.5, 0.25, 0.5], [0.75, 0.5, 0.25, 0.5]]],
  6: [rows([[0.5, 3], [0.5, 3]]), rows([[T, 2], [T, 2], [T, 2]])],
  7: [rows([[T, 3], [T, 1], [T, 3]]), [[0, 0, 0.5, 2 * T], [0.5, 0, 0.5, T], [0.5, T, 0.5, T], ...rows([[T, 4]]).map(([x, , w, h]) => [x, 2 * T, w, h] as Cell)]],
  8: [rows([[0.5, 4], [0.5, 4]]), rows([[T, 3], [T, 2], [T, 3]])],
  9: [rows([[T, 3], [T, 3], [T, 3]]), rows([[T, 4], [T, 1], [T, 4]])],
};

/** Pixel boxes [x, y, w, h] in a size x size square. With border: 1.5 % of the width around and between the cells. */
export function cellRects(layout: Cell[], size: number, border: boolean): number[][] {
  const b = border ? size * 0.015 : 0;
  const edge = (v: number) => Math.abs(v) < 1e-9 || Math.abs(v - 1) < 1e-9;
  return layout.map(([x, y, w, h]) => {
    const x0 = Math.round(x * size + (edge(x) ? b : b / 2)), x1 = Math.round((x + w) * size - (edge(x + w) ? b : b / 2));
    const y0 = Math.round(y * size + (edge(y) ? b : b / 2)), y1 = Math.round((y + h) * size - (edge(y + h) ? b : b / 2));
    return [x0, y0, x1 - x0, y1 - y0];
  });
}

/** Part of the photo [sx, sy, sw, sh] that fills a cellW x cellH cell: same shape as the cell, `zoom` 1..4, centred on
 *  (cx, cy) in 0..1 of the photo but never past its edge. */
export function cellSource(imgW: number, imgH: number, cellW: number, cellH: number, zoom: number, cx: number, cy: number): number[] {
  const s = Math.max(cellW / imgW, cellH / imgH) * Math.min(4, Math.max(1, zoom));
  const sw = Math.min(imgW, cellW / s), sh = Math.min(imgH, cellH / s);
  const clamp = (v: number, hi: number) => Math.min(Math.max(v, 0), hi);
  return [clamp(cx * imgW - sw / 2, imgW - sw), clamp(cy * imgH - sh / 2, imgH - sh), sw, sh];
}

/** Collage_JJJJMMTT_HHMMSS.jpg (local time) */
export function collageName(now: Date): string {
  const p = (n: number) => String(n).padStart(2, "0");
  return `Collage_${now.getFullYear()}${p(now.getMonth() + 1)}${p(now.getDate())}_${p(now.getHours())}${p(now.getMinutes())}${p(now.getSeconds())}.jpg`;
}
