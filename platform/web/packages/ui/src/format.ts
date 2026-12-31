const UNITS = ["B", "KB", "MB", "GB", "TB"];

// Kept: making one takes far longer than using it, and a folder can have thousands of rows.
const numbers = new Map<number, Intl.NumberFormat>();
const number = (digits: number) => {
  let f = numbers.get(digits);
  if (!f) numbers.set(digits, (f = new Intl.NumberFormat("de-DE", { maximumFractionDigits: digits })));
  return f;
};
const WHEN = new Intl.DateTimeFormat("de-DE", { dateStyle: "medium", timeStyle: "short" }), DAY = new Intl.DateTimeFormat("de-DE", { dateStyle: "medium" });
/** Like toLocaleString: a broken date is a text, not an error. */
const text = (f: Intl.DateTimeFormat, ts: number) => { const d = new Date(ts * 1000); return Number.isNaN(d.getTime()) ? "Invalid Date" : f.format(d); };

export function bytes(n: number | null | undefined, digits = 1): string {
  if (n == null) return "–";
  let i = 0;
  let v = n;
  while (v >= 1024 && i < UNITS.length - 1) {
    v /= 1024;
    i++;
  }
  return `${number(i === 0 ? 0 : digits).format(v)} ${UNITS[i]}`;
}

export function rate(n: number | null | undefined): string {
  return n == null ? "–" : `${bytes(n)}/s`;
}

export function duration(sec: number): string {
  const d = Math.floor(sec / 86400);
  const h = Math.floor((sec % 86400) / 3600);
  const m = Math.floor((sec % 3600) / 60);
  if (d > 0) return `${d} T ${h} Std`;
  if (h > 0) return `${h} Std ${m} Min`;
  return `${m} Min`;
}

export function relTime(ts: number | null | undefined): string {
  if (!ts) return "nie";
  const diff = Date.now() / 1000 - ts;
  if (diff < 60) return "gerade eben";
  if (diff < 3600) return `vor ${Math.floor(diff / 60)} Min`;
  if (diff < 86400) return `vor ${Math.floor(diff / 3600)} Std`;
  if (diff < 7 * 86400) {
    const d = Math.floor(diff / 86400);
    return d === 1 ? "vor 1 Tag" : `vor ${d} Tagen`;
  }
  return dateTime(ts);
}

export function dateTime(ts: number): string {
  return text(WHEN, ts);
}

export function date(ts: number): string {
  return text(DAY, ts);
}

export function pct(n: number | null | undefined): string {
  return n == null ? "–" : `${Math.round(n)} %`;
}

export function temp(n: number | null | undefined): string {
  return n == null ? "–" : `${Math.round(n)} °C`;
}
