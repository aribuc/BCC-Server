/** Times for "switch off until": plain functions, tested in wake.test.ts. */

/** The next time the clock shows hh:mm: today, or tomorrow when that is less than five minutes away (the server needs a moment to switch off). */
export function nextTime(hhmm: string, now: Date): Date | null {
  const m = /^([01]\d|2[0-3]):([0-5]\d)/.exec(hhmm);
  if (!m) return null;
  const at = (days: number) => new Date(now.getFullYear(), now.getMonth(), now.getDate() + days, Number(m[1]), Number(m[2]));
  return at(0).getTime() >= now.getTime() + 5 * 60_000 ? at(0) : at(1);
}

/** "heute um 18:00 Uhr", "morgen um 07:00 Uhr" */
export function wakeText(t: Date, now: Date): string {
  const time = t.toLocaleTimeString("de-DE", { hour: "2-digit", minute: "2-digit" });
  return `${t.toDateString() === now.toDateString() ? "heute" : "morgen"} um ${time} Uhr`;
}

/** "am Mittwoch, 23. Dezember, um 07:00 Uhr": for a window that stays open for hours */
export function wakeDate(t: Date): string {
  return `am ${t.toLocaleDateString("de-DE", { weekday: "long", day: "numeric", month: "long" })}, um ${t.toLocaleTimeString("de-DE", { hour: "2-digit", minute: "2-digit" })} Uhr`;
}

/** "45 Minuten", "1 Stunde", "6 Stunden 40 Minuten" */
export function spanText(ms: number): string {
  const all = Math.max(1, Math.round(ms / 60_000)), h = Math.floor(all / 60), m = all % 60;
  return [h && `${h} ${h === 1 ? "Stunde" : "Stunden"}`, m && `${m} ${m === 1 ? "Minute" : "Minuten"}`].filter(Boolean).join(" ");
}
