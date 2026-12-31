/** Order keys: texts that sort like the entries in a folder. Between two keys there is always room for another one, so
 * moving one bookmark changes one record and not the numbers of all its neighbours. */
const D = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz";

/** A key a < x < b (null = open end). Keys never end with "0", otherwise nothing would fit in front of them. */
export function between(a: string | null, b: string | null): string {
  if (a !== null && b !== null && a >= b) throw new Error(`order ${a} >= ${b}`);
  let out = "";
  for (let i = 0; ; i++) {
    const lo = a !== null && i < a.length ? D.indexOf(a[i]) : 0;
    const hi = b !== null && i < b.length ? D.indexOf(b[i]) : D.length;
    if (hi - lo > 1) return out + D[(lo + hi) >> 1];
    out += D[lo];
    if (hi > lo) b = null;        // already smaller than b: only a matters from here on
  }
}

/** n keys between a and b, evenly spread (short keys for a big first import). */
export function spread(n: number, a: string | null, b: string | null): string[] {
  if (n <= 0) return [];
  const mid = between(a, b), left = (n - 1) >> 1;
  return [...spread(left, a, mid), mid, ...spread(n - 1 - left, mid, b)];
}

/** Longest rising run of the keys (indexes): these entries stay where they are, only the others were moved. */
export function rising(keys: (string | null)[]): Set<number> {
  const tails: number[] = [], prev: number[] = [];
  keys.forEach((k, i) => {
    if (k === null) return;
    let lo = 0, hi = tails.length;
    while (lo < hi) { const m = (lo + hi) >> 1; if (keys[tails[m]]! < k) lo = m + 1; else hi = m; }
    prev[i] = lo > 0 ? tails[lo - 1] : -1;
    tails[lo] = i;
  });
  const out = new Set<number>();
  for (let i = tails.length ? tails[tails.length - 1] : -1; i >= 0; i = prev[i]) out.add(i);
  return out;
}
