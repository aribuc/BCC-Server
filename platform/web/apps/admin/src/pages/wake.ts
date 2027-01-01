/** Times for "switch off until": plain functions, tested in wake.test.ts. */

/** The next time the clock shows hh:mm: today, or tomorrow when that is less than five minutes away (the server needs a moment to switch off). */
export function nextTime(hhmm: string, now: Date): Date | null {
  const m = /^([01]\d|2[0-3]):([0-5]\d)/.exec(hhmm);
  if (!m) return null;
  const at = (days: number) => new Date(now.getFullYear(), now.getMonth(), now.getDate() + days, Number(m[1]), Number(m[2]));
  return at(0).getTime() >= now.getTime() + 5 * 60_000 ? at(0) : at(1);
}

/** "today at 18:00", "tomorrow at 07:00" */
export function wakeText(t: Date, now: Date): string {
  const time = t.toLocaleTimeString("en-GB", { hour: "2-digit", minute: "2-digit" });
  return `${t.toDateString() === now.toDateString() ? "today" : "tomorrow"} at ${time}`;
}

/** "on Wednesday 23 December at 07:00": for a window that stays open for hours */
export function wakeDate(t: Date): string {
  return `on ${t.toLocaleDateString("en-GB", { weekday: "long", day: "numeric", month: "long" }).replace(",", "")} at ${t.toLocaleTimeString("en-GB", { hour: "2-digit", minute: "2-digit" })}`;
}

/** "45 minutes", "1 hour", "6 hours 40 minutes" */
export function spanText(ms: number): string {
  const all = Math.max(1, Math.round(ms / 60_000)), h = Math.floor(all / 60), m = all % 60;
  return [h && `${h} ${h === 1 ? "hour" : "hours"}`, m && `${m} ${m === 1 ? "minute" : "minutes"}`].filter(Boolean).join(" ");
}
