/**
 * Layout of the photo grid: rows with the real proportions of the photos, days with few photos side by side in one line,
 * squares on phones. Numbers only (tested in Node). The whole height is known before a single picture is loaded, so the
 * scrollbar is right from the start and only the rows in view have to exist in the page.
 */
export interface GridShape {
  /** width of the grid and the row height we would like (px) */
  width: number; row: number;
  /** between photos; height of a group's heading (0 = none); free space under a line of groups */
  gap: number; head: number; below: number;
  /** several small groups in one line: space between them, least width of one (room for its heading) */
  between: number; least: number;
  /** phones: squares in this many columns */
  cols?: number;
}

/** Groups and photos by index. A group lies in its box (gx, gy, gw, gh); every row belongs to exactly one group. */
export interface GridLayout {
  width: number; height: number; head: number;
  gx: Float32Array; gy: Float64Array; gw: Float32Array; gh: Float32Array;
  /** first row of a group and first photo of a row (one more entry at the end) */
  rowOfGroup: Int32Array; photoOfRow: Int32Array;
  rowY: Float64Array; rowH: Float32Array;
  x: Float32Array; w: Float32Array;
}

/** Very long or very tall pictures are shown a little cropped, else a scroll screenshot would be a thread. */
const MIN_RATIO = 0.42, MAX_RATIO = 4;
export const clampRatio = (r: number) => (r > MAX_RATIO ? MAX_RATIO : r > MIN_RATIO ? r : MIN_RATIO);

/** A line may shrink or grow this much to end flush with the right edge; otherwise it stays as it is. */
const SHRINK = 0.86, GROW = 1.24, GROW_LAST = 1.3;

/** `ratio[i]` = width / height of photo i, `from[g]` = first photo of group g (one more entry at the end).
 *  `hold`: the groups a..b keep their lines (nothing before or after joins them); see anchor handling in Grid.tsx. */
export function layoutGrid(ratio: ArrayLike<number>, from: ArrayLike<number>, s: GridShape, hold?: { a: number; b: number }): GridLayout {
  const groups = Math.max(0, from.length - 1), n = groups ? from[groups] : 0;
  const x = new Float32Array(n), w = new Float32Array(n);
  const gx = new Float32Array(groups), gy = new Float64Array(groups), gw = new Float32Array(groups), gh = new Float32Array(groups);
  const rowOfGroup = new Int32Array(groups + 1);
  const photoOfRow: number[] = [], rowY: number[] = [], rowH: number[] = [];
  const width = Math.max(1, s.width);
  let y = 0;

  /** photos i..j-1 as one row; with `right` the last one ends exactly there. Returns the right edge. */
  const row = (i: number, j: number, left: number, top: number, h: number, right: number): number => {
    let pos = left, edge = left;
    for (let k = i; k < j; k++) {
      const end = right && k === j - 1 ? right : pos + clampRatio(ratio[k]) * h;
      const a = Math.round(pos);
      edge = Math.round(end);
      x[k] = a; w[k] = Math.max(1, edge - a);
      pos = end + s.gap;
    }
    photoOfRow.push(i); rowY.push(top); rowH.push(Math.round(h));
    return edge;
  };

  if (s.cols) {
    const cell = (width - s.gap * (s.cols - 1)) / s.cols, h = Math.round(cell);
    for (let g = 0; g < groups; g++) {
      rowOfGroup[g] = photoOfRow.length;
      let top = y + s.head;
      for (let i = from[g]; i < from[g + 1]; i += s.cols) {
        for (let k = i; k < Math.min(i + s.cols, from[g + 1]); k++) {
          const left = (k - i) * (cell + s.gap);
          x[k] = Math.round(left); w[k] = Math.round(left + cell) - x[k];
        }
        photoOfRow.push(i); rowY.push(top); rowH.push(h);
        top += h + s.gap;
      }
      gy[g] = y; gw[g] = width; gh[g] = top - s.gap - y;
      y = top - s.gap + s.below;
    }
    return finish();
  }

  // ---- groups that fit into one row wait here until their line is full
  let line: number[] = [];
  const sums = new Float64Array(groups);
  const wide = (g: number, h: number) => Math.max(s.least, sums[g] * h + (from[g + 1] - from[g] - 1) * s.gap);
  const lineWide = (h: number, more?: number) => {
    let t = (line.length + (more === undefined ? 0 : 1) - 1) * s.between;
    for (const g of line) t += wide(g, h);
    return more === undefined ? t : t + wide(more, h);
  };
  /** the height at which the line is exactly as wide as the page */
  const solve = (lo: number, hi: number) => {
    for (let i = 0; i < 14; i++) { const mid = (lo + hi) / 2; if (lineWide(mid) > width) hi = mid; else lo = mid; }
    return lo;
  };
  const flush = () => {
    if (!line.length) return;
    const natural = lineWide(s.row);
    const full = natural > width || lineWide(s.row * GROW) >= width;
    const h = natural > width ? solve(s.row * SHRINK, s.row) : full ? solve(s.row, s.row * GROW) : s.row;
    let left = 0;
    line.forEach((g, i) => {
      const own = wide(g, h), padded = own > sums[g] * h + (from[g + 1] - from[g] - 1) * s.gap + 1;
      rowOfGroup[g] = photoOfRow.length;
      gx[g] = Math.round(left); gy[g] = y;
      row(from[g], from[g + 1], left, y + s.head, h, full && !padded && i === line.length - 1 ? width : 0);
      gw[g] = Math.min(width, Math.round(left + own)) - gx[g]; gh[g] = s.head + Math.round(h);
      left += own + s.between;
    });
    y += s.head + Math.round(h) + s.below;
    line = [];
  };

  for (let g = 0; g < groups; g++) {
    const end = from[g + 1];
    let sum = 0;
    for (let i = from[g]; i < end; i++) sum += clampRatio(ratio[i]);
    sums[g] = sum;
    if (hold && (g === hold.a || g === hold.b + 1)) flush();
    if (wide(g, s.row * SHRINK) <= width) {
      if (line.length && lineWide(s.row * SHRINK, g) > width) flush();
      line.push(g);
      continue;
    }
    // ---- a big group: as many rows as it needs, each as wide as the page
    flush();
    rowOfGroup[g] = photoOfRow.length;
    let i = from[g], top = y + s.head, before = s.row;
    while (i < end) {
      let j = i, r = 0, h = Infinity, without = Infinity;
      while (j < end && h > s.row) {
        r += clampRatio(ratio[j++]);
        without = h;
        h = (width - s.gap * (j - i - 1)) / r;
      }
      if (h > s.row) {                                    // the last row: only stretched when it is nearly full
        if (h <= s.row * GROW_LAST) row(i, end, 0, top, h, width);
        else { h = Math.min(s.row * 1.15, Math.max(s.row * 0.85, before)); row(i, end, 0, top, h, 0); }
      } else {
        // one photo less makes the row higher: take whichever is closer to the wanted height
        if (j - i > 1 && without * h < s.row * s.row && without < s.row * 1.6) { j--; h = without; }
        row(i, j, 0, top, h, width);
      }
      before = h;
      top += Math.round(h) + s.gap;
      i = j;
    }
    gy[g] = y; gw[g] = width; gh[g] = top - s.gap - y;
    y = top - s.gap + s.below;
  }
  flush();
  return finish();

  function finish(): GridLayout {
    rowOfGroup[groups] = photoOfRow.length;
    photoOfRow.push(n);
    return { width, height: Math.max(0, y - s.below), head: s.head, gx, gy, gw, gh, rowOfGroup,
      photoOfRow: Int32Array.from(photoOfRow), rowY: Float64Array.from(rowY), rowH: Float32Array.from(rowH), x, w };
  }
}

/** First index in 0..n-1 for which `ok` holds (all after it must hold too), n if none. */
export function firstIndex(n: number, ok: (i: number) => boolean): number {
  let lo = 0, hi = n;
  while (lo < hi) { const mid = (lo + hi) >> 1; if (ok(mid)) hi = mid; else lo = mid + 1; }
  return lo;
}

/** Groups that touch the part top..bottom of the page: [first, last + 1]. */
export function groupsIn(l: GridLayout, top: number, bottom: number): [number, number] {
  const n = l.gy.length;
  const a = firstIndex(n, (g) => l.gy[g] + l.gh[g] > top);
  return [a, Math.max(a, firstIndex(n, (g) => l.gy[g] >= bottom))];
}

/** Rows of a group that touch top..bottom: [first, last + 1]. */
export function rowsIn(l: GridLayout, g: number, top: number, bottom: number): [number, number] {
  const a = l.rowOfGroup[g], n = l.rowOfGroup[g + 1] - a;
  const first = firstIndex(n, (r) => l.rowY[a + r] + l.rowH[a + r] > top);
  return [a + first, a + Math.max(first, firstIndex(n, (r) => l.rowY[a + r] >= bottom))];
}

export const rowOf = (l: GridLayout, i: number) => firstIndex(l.rowY.length, (r) => l.photoOfRow[r + 1] > i);
export const groupOf = (l: GridLayout, i: number) => { const r = rowOf(l, i); return firstIndex(l.gy.length, (g) => l.rowOfGroup[g + 1] > r); };

export type Move = "left" | "right" | "up" | "down" | "first" | "last";
/** Photo reached with an arrow key: up and down go to the photo that lies closest above or below. */
export function step(l: GridLayout, i: number, move: Move): number {
  const n = l.x.length;
  if (move === "left") return Math.max(0, i - 1);
  if (move === "right") return Math.min(n - 1, i + 1);
  if (move === "first") return 0;
  if (move === "last") return n - 1;
  const rows = l.rowY.length, r = rowOf(l, i), y = l.rowY[r], mid = l.x[i] + l.w[i] / 2;
  let a = move === "down" ? firstIndex(rows, (k) => l.rowY[k] > y) : firstIndex(rows, (k) => l.rowY[k] >= y) - 1;
  if (a < 0 || a >= rows) return i;
  if (move === "up") { const top = l.rowY[a]; a = firstIndex(rows, (k) => l.rowY[k] >= top); }
  let best = i, dist = Infinity;
  for (let k = a; k < rows && l.rowY[k] === l.rowY[a]; k++)
    for (let p = l.photoOfRow[k]; p < l.photoOfRow[k + 1]; p++) {
      const d = Math.abs(l.x[p] + l.w[p] / 2 - mid);
      if (d < dist) { dist = d; best = p; }
    }
  return best;
}
