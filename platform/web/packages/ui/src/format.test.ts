/* Text helpers (npm test). */
import { bytes, date, dateTime, relTime } from "./format";

let failed = 0;
function eq(name: string, got: unknown, want: unknown) {
  if (got === want) console.log("ok  ", name);
  else { failed++; console.log("FAIL", name, JSON.stringify(got), "!=", JSON.stringify(want)); }
}

const now = Date.now() / 1000;
eq("one day is singular", relTime(now - 86400 - 60), "vor 1 Tag");
eq("more days are plural", relTime(now - 3 * 86400), "vor 3 Tagen");
eq("hours stay short", relTime(now - 7200), "vor 2 Std");
// the same texts as the browser's own short way, which makes everything new each time
for (const n of [0, 999, 1024, 1536, 123456789, 5e12]) {
  let v = n, i = 0;
  while (v >= 1024 && i < 4) { v /= 1024; i++; }
  eq(`size ${n}`, bytes(n), `${v.toLocaleString("de-DE", { maximumFractionDigits: i ? 1 : 0 })} ${["B", "KB", "MB", "GB", "TB"][i]}`);
}
eq("no size", bytes(null), "–");
for (const t of [0, 1700000000, 1782190800.5]) {
  eq(`time ${t}`, dateTime(t), new Date(t * 1000).toLocaleString("de-DE", { dateStyle: "medium", timeStyle: "short" }));
  eq(`day ${t}`, date(t), new Date(t * 1000).toLocaleDateString("de-DE", { dateStyle: "medium" }));
}
eq("a broken date is no error", dateTime(NaN), new Date(NaN).toLocaleString("de-DE", { dateStyle: "medium", timeStyle: "short" }));
if (failed) { console.log(failed, "failed"); (globalThis as unknown as { process: { exit(n: number): void } }).process.exit(1); }
