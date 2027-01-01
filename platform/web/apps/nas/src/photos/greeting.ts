/* Greeting and "Foto des Tages" at the top of Fotos. Same rules as the app (de.bcc.fotos.ui.Greeting). */
import type { Photo } from "./gallery";

/** "Guten Morgen/Tag/Abend, <first name>"; morning 5–10, day 11–17, evening 18–4. */
export function greeting(hour: number, displayName?: string | null): string {
  const g = hour >= 5 && hour <= 10 ? "Good morning" : hour >= 11 && hour <= 17 ? "Good afternoon" : "Good evening";
  const first = (displayName ?? "").trim().split(/\s+/)[0];
  return first ? `${g}, ${first.charAt(0).toUpperCase()}${first.slice(1)}` : g;
}

function fits(p: Photo): boolean {
  if (p.video || p.archived || p.hiddenBy || p.space.startsWith("locked:") || p.space.startsWith("album:")) return false;
  return !/screenshot/i.test(p.name) && !/screenshot/i.test(p.path);
}

/** One photo for today, the same all day: "heute vor X Jahren" first, then favourites, then any. */
export function photoOfDay(photos: Photo[], today: Date): Photo | undefined {
  const ok = photos.filter(fits);
  const m = today.getMonth(), d = today.getDate(), y = today.getFullYear();
  const sameDay = ok.filter((p) => { const t = new Date(p.when * 1000); return t.getMonth() === m && t.getDate() === d && t.getFullYear() < y; });
  const pool = sameDay.length ? sameDay : ok.some((p) => p.favorite) ? ok.filter((p) => p.favorite) : ok;
  if (!pool.length) return undefined;
  const sorted = [...pool].sort((a, b) => (a.id < b.id ? -1 : a.id > b.id ? 1 : 0));
  const day = Math.floor(Date.UTC(y, m, d) / 86400000);
  return sorted[((day % sorted.length) + sorted.length) % sorted.length];
}

/** Line under "Foto des Tages": "Heute vor 3 Jahren" or its date. */
export function photoOfDayNote(p: Photo, today: Date): string {
  const t = new Date(p.when * 1000), y = today.getFullYear() - t.getFullYear();
  if (y > 0 && t.getMonth() === today.getMonth() && t.getDate() === today.getDate()) return `${y} ${y === 1 ? "year" : "years"} ago today`;
  return t.toLocaleDateString("en-GB", { day: "numeric", month: "long", year: "numeric" });
}
