/**
 * Rückblicke (memories), computed here from the decrypted photo list (the server never sees dates or places).
 * Same rules as the Gallerie app's Memories.kt; both are checked against memories-vectors.json.
 */

export interface MemPhoto { id: string; day: string /* YYYY-MM-DD, local */; lat?: number; lon?: number; fav: boolean }
export interface Memory { kind: "day" | "trip" | "year"; title: string; ids: string[]; cover: string }

const MONTHS = ["January", "February", "March", "April", "May", "June", "July", "August", "September", "October", "November", "December"];
const MIN_DAY = 3, MIN_TRIP_DAYS = 2, MIN_TRIP_PHOTOS = 10, AWAY_KM = 100, TRIP_RECENT = 30, MIN_YEAR = 10, MAX_YEAR = 30;

/** days since 1970-01-01 of a YYYY-MM-DD string */
const dayNo = (d: string) => Date.UTC(+d.slice(0, 4), +d.slice(5, 7) - 1, +d.slice(8, 10)) / 86400000;

function km(a: [number, number], b: [number, number]): number {
  const r = (x: number) => (x * Math.PI) / 180;
  const dLat = r(b[0] - a[0]), dLon = r(b[1] - a[1]);
  const h = Math.sin(dLat / 2) ** 2 + Math.cos(r(a[0])) * Math.cos(r(b[0])) * Math.sin(dLon / 2) ** 2;
  return 2 * 6371 * Math.asin(Math.sqrt(h));
}

/** stable: by day, same day keeps the input order */
const byDay = (l: MemPhoto[]) => l.map((p, i) => ({ p, i })).sort((a, b) => (a.p.day < b.p.day ? -1 : a.p.day > b.p.day ? 1 : a.i - b.i)).map((x) => x.p);

function card(kind: Memory["kind"], title: string, list: MemPhoto[]): Memory {
  const s = byDay(list);
  return { kind, title, ids: s.map((p) => p.id), cover: (s.find((p) => p.fav) ?? s[0]).id };
}

const located = (p: MemPhoto) => typeof p.lat === "number" && typeof p.lon === "number";

/** the cell (0.1°) with the most photos, its middle; null without any photo with a place */
function home(list: MemPhoto[]): [number, number] | null {
  const cells = new Map<string, { a: number; b: number; n: number }>();
  for (const p of list) {
    if (!located(p)) continue;
    const a = Math.floor(p.lat! * 10), b = Math.floor(p.lon! * 10), k = `${a},${b}`;
    const c = cells.get(k) ?? { a, b, n: 0 };
    c.n++; cells.set(k, c);
  }
  let best: { a: number; b: number; n: number } | null = null;
  for (const c of cells.values()) {
    if (!best || c.n > best.n || (c.n === best.n && (c.a < best.a || (c.a === best.a && c.b < best.b)))) best = c;
  }
  return best && [(best.a + 0.5) / 10, (best.b + 0.5) / 10];
}

function trips(list: MemPhoto[], today: string): Memory[] {
  const h = home(list);
  if (!h) return [];
  const days = new Map<string, MemPhoto[]>();
  for (const p of list) { const l = days.get(p.day) ?? []; l.push(p); days.set(p.day, l); }
  const away = [...days.entries()].filter(([, ps]) => {
    const at = ps.filter(located);
    return at.length > 0 && at.every((p) => km(h, [p.lat!, p.lon!]) > AWAY_KM);
  }).map(([d]) => d).sort();
  const runs: string[][] = [];
  for (const d of away) {
    const last = runs[runs.length - 1];
    if (last && dayNo(d) === dayNo(last[last.length - 1]) + 1) last.push(d); else runs.push([d]);
  }
  const t = dayNo(today), md = today.slice(5);
  const out: Memory[] = [];
  for (const run of runs) {
    const ps = run.flatMap((d) => days.get(d)!);
    if (run.length < MIN_TRIP_DAYS || ps.length < MIN_TRIP_PHOTOS) continue;
    const start = run[0], end = dayNo(run[run.length - 1]);
    const anniversary = start.slice(5) === md && start.slice(0, 4) < today.slice(0, 4);
    if (!anniversary && !(end >= t - TRIP_RECENT && end <= t)) continue;
    out.push(card("trip", `Trip · ${MONTHS[+start.slice(5, 7) - 1]} ${start.slice(0, 4)}`, list.filter((p) => run.includes(p.day))));
  }
  return out;
}

function onThisDay(list: MemPhoto[], today: string): Memory[] {
  const y = +today.slice(0, 4), md = today.slice(5);
  const byYear = new Map<number, MemPhoto[]>();
  for (const p of list) {
    const py = +p.day.slice(0, 4);
    if (p.day.slice(5) !== md || py >= y) continue;
    const l = byYear.get(y - py) ?? []; l.push(p); byYear.set(y - py, l);
  }
  return [...byYear.entries()].filter(([, l]) => l.length >= MIN_DAY).sort((a, b) => a[0] - b[0])
    .map(([n, l]) => card("day", n === 1 ? "1 year ago" : `${n} years ago`, l));
}

function year(list: MemPhoto[], today: string): Memory[] {
  const y = +today.slice(0, 4), md = today.slice(5);
  const j = md >= "12-20" ? y : md <= "01-31" ? y - 1 : null;
  if (j === null) return [];
  const all = byDay(list.filter((p) => +p.day.slice(0, 4) === j));
  if (all.length < MIN_YEAR) return [];
  const favs = all.filter((p) => p.fav).slice(0, MAX_YEAR);
  const rest = all.filter((p) => !p.fav), k = MAX_YEAR - favs.length, n = rest.length;
  // evenly over the year: index i*(n-1)/(k-1), rounded half up (integer math, same as the app)
  const pick = n <= k ? rest : k <= 0 ? [] : k === 1 ? [rest[0]] : Array.from({ length: k }, (_, i) => rest[Math.floor((i * (n - 1) * 2 + (k - 1)) / (2 * (k - 1)))]);
  return [card("year", `Your year ${j}`, [...favs, ...pick].sort((a, b) => all.indexOf(a) - all.indexOf(b)))];
}

/** Rückblicke for `today` (YYYY-MM-DD): year in review, then "on this day" by years ago, then trips. */
export function memories(list: MemPhoto[], today: string): Memory[] {
  return [...year(list, today), ...onThisDay(list, today), ...trips(list, today)];
}
