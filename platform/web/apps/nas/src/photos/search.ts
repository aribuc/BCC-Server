/**
 * Search in the own photos. All of it happens here in the browser: one index per photo list (built once), after that every
 * keystroke only walks through it. Every word must match: name, folder, place, camera, description or album – or it means
 * something: "December", "2024", "21.12.", "Monday", "evening", "summer", "Christmas", "video", "favourite". English and German.
 * Pure (tested in Node).
 */
import type { Photo } from "./gallery";

export interface SearchIndex {
  photos: Photo[]; text: string[];
  /** date taken, local time: year, month 1-12, day 1-31, weekday 0-6 (0 = Sunday), hour */
  y: Int16Array; m: Uint8Array; d: Uint8Array; wd: Uint8Array; h: Uint8Array;
}

const ASCII = /^[\x00-\x7f]*$/;
/** Small letters without accents; ä = ae, ö = oe, ü = ue, ß = ss, so "muenchen", "münchen" and "Munchen" are the same. */
export function fold(s: string): string {
  let t = s.toLowerCase();
  if (!ASCII.test(t)) t = t.replace(/ß/g, "ss").normalize("NFD").replace(/[\u0300-\u036f]/g, "");
  return t.replace(/([aou])e/g, "$1");
}
/** words, separated by single blanks (also at both ends, so " word" finds the start of a word) */
const words = (s: string) => ` ${fold(s).replace(/[^a-z0-9\u00c0-\uffff]+/g, " ")} `;

/** Folder names a person chose; the gallery's own Galerie/2026/12 says nothing. */
const folder = (path: string) => (path.startsWith("Galerie/") ? "" : path.slice(0, Math.max(0, path.lastIndexOf("/"))));

export interface IndexInput { place: (p: Photo) => string | undefined; albums: Map<string, string[]> }
export function newIndex(photos: Photo[]): SearchIndex {
  const n = photos.length;
  return { photos, text: new Array<string>(n), y: new Int16Array(n), m: new Uint8Array(n), d: new Uint8Array(n), wd: new Uint8Array(n), h: new Uint8Array(n) };
}
/** Fills the entries from..to-1 (in parts, so a big library never holds up the page). */
export function fillIndex(ix: SearchIndex, from: number, to: number, x: IndexInput) {
  for (let i = from; i < Math.min(to, ix.photos.length); i++) {
    const p = ix.photos[i], t = new Date(p.when * 1000);
    ix.y[i] = t.getFullYear(); ix.m[i] = t.getMonth() + 1; ix.d[i] = t.getDate(); ix.wd[i] = t.getDay(); ix.h[i] = t.getHours();
    ix.text[i] = words(`${p.name} ${folder(p.path)} ${x.place(p) ?? ""} ${p.cam ?? ""} ${p.desc ?? ""} ${x.albums.get(p.id)?.join(" ") ?? ""} ${p.space === "family" ? "family Familie" : ""}`);
  }
}
export function buildIndex(photos: Photo[], x: IndexInput): SearchIndex {
  const ix = newIndex(photos);
  fillIndex(ix, 0, photos.length, x);
  return ix;
}

const MONTHS = ["january", "february", "march", "april", "may", "june", "july", "august", "september", "october", "november", "december",
  "januar", "februar", "marz", "april", "mai", "juni", "juli", "august", "september", "oktober", "november", "dezember"];
const WEEKDAYS = ["sunday", "monday", "tuesday", "wednesday", "thursday", "friday", "saturday",
  "sonntag", "montag", "dienstag", "mittwoch", "donnerstag", "freitag", "samstag"].map(fold);
type Test = (i: number) => boolean;
type Meaning = [word: string, least: number, test: (ix: SearchIndex) => Test];
const hours = (a: number, b: number) => (ix: SearchIndex): Test => (a < b ? (i) => ix.h[i] >= a && ix.h[i] < b : (i) => ix.h[i] >= a || ix.h[i] < b);
const season = (...l: number[]) => (ix: SearchIndex): Test => (i) => l.includes(ix.m[i]);
const days = (m: number, a: number, b: number) => (ix: SearchIndex): Test => (i) => ix.m[i] === m && ix.d[i] >= a && ix.d[i] <= b;
const is = (f: (p: Photo) => boolean) => (ix: SearchIndex): Test => (i) => f(ix.photos[i]);
/** words with a meaning (already folded) and how many letters have to be there while typing */
const MEANINGS: Meaning[] = [
  ["morning", 5, hours(5, 12)], ["midday", 4, hours(11, 14)], ["noon", 4, hours(11, 14)], ["afternoon", 5, hours(13, 18)], ["evening", 4, hours(17, 23)], ["night", 5, hours(22, 5)],
  ["spring", 5, season(3, 4, 5)], ["summer", 4, season(6, 7, 8)], ["autumn", 4, season(9, 10, 11)], ["christmas", 5, days(12, 24, 26)],
  ["weekend", 5, (ix) => (i) => ix.wd[i] === 0 || ix.wd[i] === 6], ["movies", 4, is((p) => p.video)], ["photos", 4, is((p) => !p.video)], ["pictures", 5, is((p) => !p.video)],
  ["favourites", 4, is((p) => !!p.favorite)], ["favorites", 5, is((p) => !!p.favorite)],
  ["morgens", 5, hours(5, 10)], ["fruh", 4, hours(5, 10)], ["vormittags", 5, hours(9, 12)], ["mittags", 5, hours(11, 14)],
  ["nachmittags", 6, hours(13, 18)], ["abends", 4, hours(17, 23)], ["nachts", 5, hours(22, 5)],
  ["fruhling", 5, season(3, 4, 5)], ["fruhjahr", 5, season(3, 4, 5)], ["sommer", 4, season(6, 7, 8)], ["herbst", 4, season(9, 10, 11)], ["winter", 4, season(12, 1, 2)],
  ["weihnachten", 5, days(12, 24, 26)], ["heiligabend", 6, days(12, 24, 24)], ["silvester", 4, days(12, 31, 31)], ["neujahr", 4, days(1, 1, 1)],
  ["wochenende", 5, (ix) => (i) => ix.wd[i] === 0 || ix.wd[i] === 6], ["sonnabend", 5, (ix) => (i) => ix.wd[i] === 6],
  ["videos", 4, is((p) => p.video)], ["filme", 4, is((p) => p.video)], ["fotos", 4, is((p) => !p.video)], ["bilder", 4, is((p) => !p.video)],
  ["favoriten", 4, is((p) => !!p.favorite)], ["lieblingsfotos", 5, is((p) => !!p.favorite)],
];

function token(raw: string, ix: SearchIndex, now: Date): Test | null {
  const date = /^(\d{1,2})\.(\d{1,2})\.?(\d{4}|\d{2})?$/.exec(raw);
  if (date) {
    const d = +date[1], m = +date[2], y = date[3] ? (date[3].length === 2 ? 2000 + +date[3] : +date[3]) : 0;
    return (i) => ix.d[i] === d && ix.m[i] === m && (!y || ix.y[i] === y);
  }
  const day = /^(\d{1,2})\.$/.exec(raw);
  if (day) { const d = +day[1]; return (i) => ix.d[i] === d; }
  const t = words(raw).trim();
  if (!t) return null;
  // short words only at the start of a word: "ab" should not find every "Urlaub"
  const find = t.length >= 4 ? t : ` ${t}`;
  const text: Test = (i) => ix.text[i].includes(find);
  if (/^(19|20)\d\d$/.test(t)) { const y = +t, word = ` ${t} `; return (i) => ix.y[i] === y || ix.text[i].includes(word); }
  const ago = ["today", "heute", "yesterday", "gestern"].indexOf(t);
  if (ago >= 0) {
    const w = new Date(now.getFullYear(), now.getMonth(), now.getDate() - (ago < 2 ? 0 : 1));
    return (i) => (ix.y[i] === w.getFullYear() && ix.m[i] === w.getMonth() + 1 && ix.d[i] === w.getDate()) || text(i);
  }
  const month = t.length >= 3 ? MONTHS.findIndex((x) => x.startsWith(t)) % 12 + 1 : 0;
  if (month) return (i) => ix.m[i] === month || text(i);
  const wd = t.length >= 4 ? WEEKDAYS.findIndex((x) => x.startsWith(t) || `${x}s` === t) : -1;
  if (wd >= 0) return (i) => ix.wd[i] === wd % 7 || text(i);
  const known = MEANINGS.find(([x, least]) => t.length >= least && x.startsWith(t));
  if (known) { const meant = known[2](ix); return (i) => meant(i) || text(i); }
  return text;
}

/** Photos that match every word, in the order of the index. */
export function search(ix: SearchIndex, q: string, now = new Date()): Photo[] {
  const tests = q.trim().split(/[\s,;]+/).map((x) => token(x, ix, now)).filter((x): x is Test => !!x);
  if (!tests.length) return [];
  const out: Photo[] = [];
  for (let i = 0; i < ix.photos.length; i++) {
    if (ix.text[i] === undefined) break;                  // index still being built
    let ok = true;
    for (let k = 0; ok && k < tests.length; k++) ok = tests[k](i);
    if (ok) out.push(ix.photos[i]);
  }
  return out;
}

/** Names (albums) in which every word occurs. */
export function matchName(name: string, q: string): boolean {
  const hay = words(name), l = words(q).trim().split(" ").filter(Boolean);
  return l.length > 0 && l.every((t) => hay.includes(t.length >= 4 ? t : ` ${t}`));
}

export interface Suggestion { label: string; n: number; cover: Photo }
/** Photos counted by a label (place, year, camera). Cover: the newest favourite, else the newest photo. */
export function countBy(photos: Photo[], label: (p: Photo) => string | undefined): Suggestion[] {
  const m = new Map<string, Suggestion>();
  const better = (a: Photo, b: Photo) => (a.video !== b.video ? !a.video : a.favorite !== b.favorite ? a.favorite : a.when > b.when);
  for (const p of photos) {
    const k = label(p);
    if (!k) continue;
    const s = m.get(k);
    if (!s) m.set(k, { label: k, n: 1, cover: p });
    else { s.n++; if (better(p, s.cover)) s.cover = p; }
  }
  return [...m.values()].sort((a, b) => b.n - a.n || (a.label < b.label ? -1 : 1));
}
