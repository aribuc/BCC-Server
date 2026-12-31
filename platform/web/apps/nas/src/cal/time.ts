/**
 * Days and time zones without a library. A "day" is an epoch day (days since 1970-01-01, like LocalDate.toEpochDay in
 * the calendar app); times are epoch milliseconds. Zone conversion uses Intl (the browser's tz database).
 */
export const DAY_MS = 86_400_000;

export interface Ymd { y: number; m: number; d: number }

export const dayOf = (y: number, m: number, d: number) => Math.floor(Date.UTC(y, m - 1, d) / DAY_MS);
export function ymd(day: number): Ymd {
  const t = new Date(day * DAY_MS);
  return { y: t.getUTCFullYear(), m: t.getUTCMonth() + 1, d: t.getUTCDate() };
}
/** 1 = Monday ... 7 = Sunday (ISO, like java.time.DayOfWeek). */
export const dow = (day: number) => ((((day + 3) % 7) + 7) % 7) + 1;
export const monthLength = (y: number, m: number) => new Date(Date.UTC(y, m, 0)).getUTCDate();
export const addMonths = (day: number, n: number) => {
  const { y, m, d } = ymd(day);
  const t = (y * 12 + (m - 1)) + n;
  const ny = Math.floor(t / 12), nm = (t % 12) + 1;
  return dayOf(ny, nm, Math.min(d, monthLength(ny, nm)));
};
export const isoDay = (day: number) => {
  const { y, m, d } = ymd(day);
  return `${y}-${String(m).padStart(2, "0")}-${String(d).padStart(2, "0")}`;
};

export const deviceZone = () => {
  try { return Intl.DateTimeFormat().resolvedOptions().timeZone || "UTC"; } catch { return "UTC"; }
};

const fmts = new Map<string, Intl.DateTimeFormat>();
function fmt(tz: string): Intl.DateTimeFormat {
  let f = fmts.get(tz);
  if (!f) {
    try {
      f = new Intl.DateTimeFormat("en-US", { timeZone: tz, hourCycle: "h23", year: "numeric", month: "numeric", day: "numeric",
        hour: "numeric", minute: "numeric", second: "numeric" });
    } catch { f = fmt("UTC"); }
    fmts.set(tz, f);
  }
  return f;
}

/** Wall clock of `ms` in `tz`: the day and the seconds since midnight. */
export function local(ms: number, tz: string): { day: number; sec: number } {
  const p: Record<string, number> = {};
  for (const x of fmt(tz).formatToParts(new Date(ms))) if (x.type !== "literal") p[x.type] = Number(x.value);
  const day = dayOf(p.year, p.month, p.day);
  return { day, sec: (p.hour % 24) * 3600 + p.minute * 60 + p.second };
}

/** UTC offset (ms) of `tz` at the instant `ms`. */
const offset = (ms: number, tz: string) => {
  const whole = ms - (((ms % 1000) + 1000) % 1000);
  const l = local(whole, tz);
  return l.day * DAY_MS + l.sec * 1000 - whole;
};

/** The instant of a wall clock time in `tz`. Like java.time: in an overlap the earlier instant, in a DST gap the
 *  time is moved later by the gap (the offset from before the change is used). */
export function zoned(day: number, sec: number, tz: string): number {
  const wall = day * DAY_MS + sec * 1000;
  const before = offset(wall - 14 * 3600_000, tz);
  const offs = [before, offset(wall, tz), offset(wall + 14 * 3600_000, tz)];
  const hits = offs.map((o) => wall - o).filter((t) => { const l = local(t, tz); return l.day * DAY_MS + l.sec * 1000 === wall; });
  return hits.length ? Math.min(...hits) : wall - before;
}

/** Midnight of an epoch day in `tz` (all-day events are shown in the device zone). */
export const midnight = (day: number, tz: string) => zoned(day, 0, tz);
