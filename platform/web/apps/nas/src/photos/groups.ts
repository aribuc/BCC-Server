/** Order and headings of the photo grid: by day, month or year (local time), newest first. Pure (tested in Node). */
import type { Photo } from "./gallery";

export type GroupKind = "day" | "month" | "year" | "none";
/** `from[g]` = first photo of group g in `order` (one more entry at the end). */
export interface Arranged { order: Photo[]; from: Int32Array; keys: string[]; kind: GroupKind }

const MONTHS = ["Januar", "Februar", "März", "April", "Mai", "Juni", "Juli", "August", "September", "Oktober", "November", "Dezember"];
const SHORT = ["Jan.", "Feb.", "März", "Apr.", "Mai", "Juni", "Juli", "Aug.", "Sept.", "Okt.", "Nov.", "Dez."];
const DAYS = ["So.", "Mo.", "Di.", "Mi.", "Do.", "Fr.", "Sa."];

export const monthTitle = (d: Date) => `${MONTHS[d.getMonth()]} ${d.getFullYear()}`;
/** short form for the bubble of the time scale: "Dez. 2024" */
export const monthShort = (d: Date) => `${SHORT[d.getMonth()]} ${d.getFullYear()}`;

/** "Heute", "Gestern", "Mo., 21. Dez." (this year) or "Mo., 21. Dez. 2024". */
export function dayTitle(d: Date, now: Date): string {
  const days = Math.round((Date.UTC(now.getFullYear(), now.getMonth(), now.getDate()) - Date.UTC(d.getFullYear(), d.getMonth(), d.getDate())) / 86400000);
  if (days === 0) return "Heute";
  if (days === 1) return "Gestern";
  return `${DAYS[d.getDay()]}, ${d.getDate()}. ${SHORT[d.getMonth()]}${d.getFullYear() === now.getFullYear() ? "" : ` ${d.getFullYear()}`}`;
}

export function groupTitle(kind: GroupKind, sec: number, now: Date): string {
  const d = new Date(sec * 1000);
  return kind === "day" ? dayTitle(d, now) : kind === "month" ? monthTitle(d) : kind === "year" ? String(d.getFullYear()) : "";
}

/** Sorts newest first (by date taken or by date added) and cuts the list into groups. Only the first photo of a group
 *  needs a Date: the rest is compared with the group's first second (30,000 photos in a few milliseconds). */
export function arrange(items: Photo[], kind: GroupKind, by: "when" | "added" = "when"): Arranged {
  const order = [...items].sort((a, b) => b[by] - a[by] || (a.name < b.name ? -1 : a.name > b.name ? 1 : 0));
  const from: number[] = [], keys: string[] = [];
  let start = Infinity;
  order.forEach((p, i) => {
    if (i > 0 && (kind === "none" || p[by] >= start)) return;
    const d = new Date(p[by] * 1000), y = d.getFullYear(), m = kind === "year" ? 0 : d.getMonth(), day = kind === "day" ? d.getDate() : 1;
    start = new Date(y, m, day).getTime() / 1000;
    from.push(i); keys.push(kind === "none" ? "all" : kind === "year" ? `${y}` : kind === "month" ? `${y}-${m + 1}` : `${y}-${m + 1}-${day}`);
  });
  from.push(order.length);
  return { order, from: Int32Array.from(from), keys, kind };
}

/** The most frequent names, at most `max`: places under a day's heading. */
export function topNames(names: (string | undefined)[], max = 2): string[] {
  const n = new Map<string, number>();
  for (const x of names) if (x) n.set(x, (n.get(x) ?? 0) + 1);
  return [...n.entries()].sort((a, b) => b[1] - a[1]).slice(0, max).map(([x]) => x);
}
