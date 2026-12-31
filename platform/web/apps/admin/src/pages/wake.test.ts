import { nextTime, spanText, wakeDate, wakeText } from "./wake";

let fails = 0;
const eq = (a: unknown, b: unknown, what: string) => {
  if (JSON.stringify(a) !== JSON.stringify(b)) { fails++; console.error(`FAIL ${what}: ${JSON.stringify(a)} != ${JSON.stringify(b)}`); }
};
const at = (d: number, h: number, m: number, s = 0) => new Date(2026, 11, d, h, m, s);
const next = (t: string, now: Date) => nextTime(t, now)?.getTime();

eq(next("07:00", at(22, 23, 50)), at(23, 7, 0).getTime(), "in the evening: tomorrow morning");
eq(next("07:00", at(23, 0, 20)), at(23, 7, 0).getTime(), "after midnight: the same day");
eq(next("18:30", at(22, 14, 0)), at(22, 18, 30).getTime(), "later today");
eq(next("14:05", at(22, 14, 0)), at(22, 14, 5).getTime(), "five minutes are enough");
eq(next("14:05", at(22, 14, 0, 30)), at(23, 14, 5).getTime(), "less than five minutes: tomorrow");
eq(next("14:00", at(22, 14, 0)), at(23, 14, 0).getTime(), "right now: tomorrow");
eq(next("07:00", new Date(2026, 11, 31, 22, 0)), new Date(2027, 0, 1, 7, 0).getTime(), "over the end of the year");
eq(next("07:00:00", at(22, 23, 50)), at(23, 7, 0).getTime(), "with seconds");
for (const bad of ["", "7:00", "24:00", "12:60", "abc"]) eq(nextTime(bad, at(22, 14, 0)), null, `not a time: ${bad}`);

eq(wakeText(at(23, 7, 0), at(22, 23, 50)), "morgen um 07:00 Uhr", "tomorrow");
eq(wakeText(at(23, 7, 0), at(23, 0, 20)), "heute um 07:00 Uhr", "today");
eq(wakeDate(at(23, 7, 0)), "am Mittwoch, 23. Dezember, um 07:00 Uhr", "with the date");
eq(spanText(7 * 3600_000 + 10 * 60_000), "7 Stunden 10 Minuten", "hours and minutes");
eq(spanText(3600_000), "1 Stunde", "one hour");
eq(spanText(61 * 60_000), "1 Stunde 1 Minute", "singular");
eq(spanText(5 * 60_000), "5 Minuten", "minutes only");
eq(spanText(10_000), "1 Minute", "never empty");

if (fails) { console.error(`wake: ${fails} failed`); (globalThis as unknown as { process: { exit(n: number): void } }).process.exit(1); }
console.log("wake: ok");
