/** German public holidays, computed in the browser (port of Holidays.kt). */
import { dayOf, dow } from "./time";

export const STATES: Record<string, string> = {
  BW: "Baden-Württemberg", BY: "Bavaria", BE: "Berlin", BB: "Brandenburg", HB: "Bremen", HH: "Hamburg", HE: "Hesse",
  MV: "Mecklenburg-Vorpommern", NI: "Lower Saxony", NW: "North Rhine-Westphalia", RP: "Rhineland-Palatinate", SL: "Saarland",
  SN: "Saxony", ST: "Saxony-Anhalt", SH: "Schleswig-Holstein", TH: "Thuringia",
};

/** Easter Sunday as epoch day (anonymous Gregorian algorithm). */
export function easter(year: number): number {
  const a = year % 19, b = Math.floor(year / 100), c = year % 100, d = Math.floor(b / 4), e = b % 4;
  const f = Math.floor((b + 8) / 25), g = Math.floor((b - f + 1) / 3), h = (19 * a + b - d - g + 15) % 30;
  const i = Math.floor(c / 4), k = c % 4, l = (32 + 2 * e + 2 * i - h - k) % 7, m = Math.floor((a + 11 * h + 22 * l) / 451);
  return dayOf(year, Math.floor((h + l - 7 * m + 114) / 31), ((h + l - 7 * m + 114) % 31) + 1);
}

/** state "" = only nationwide ones, "off" = none. */
export function holidays(year: number, state: string): [number, string][] {
  if (state === "off") return [];
  const e = easter(year), D = (m: number, d: number) => dayOf(year, m, d);
  const all: [number, string][] = [
    [D(1, 1), "New Year's Day"], [e - 2, "Good Friday"], [e, "Easter Sunday"], [e + 1, "Easter Monday"], [D(5, 1), "Labour Day"],
    [e + 39, "Ascension Day"], [e + 49, "Whit Sunday"], [e + 50, "Whit Monday"], [D(10, 3), "Day of German Unity"],
    [D(12, 25), "Christmas Day"], [D(12, 26), "Second Day of Christmas"],
  ];
  const add = (states: string, d: number, name: string) => { if (states.split(",").includes(state)) all.push([d, name]); };
  add("BW,BY,ST", D(1, 6), "Epiphany");
  if (year >= 2019) add("BE", D(3, 8), "International Women's Day");
  if (year >= 2023) add("MV", D(3, 8), "International Women's Day");
  add("BW,BY,HE,NW,RP,SL", e + 60, "Corpus Christi");
  add("SL", D(8, 15), "Assumption Day");
  if (year >= 2019) add("TH", D(9, 20), "World Children's Day");
  if (year >= 2018) add("HB,HH,NI,SH", D(10, 31), "Reformation Day");
  add("BB,MV,SN,ST,TH", D(10, 31), "Reformation Day");
  add("BW,BY,NW,RP,SL", D(11, 1), "All Saints' Day");
  const n23 = D(11, 23);
  add("SN", n23 - (((dow(n23) - 3 + 7) % 7) || 7), "Day of Repentance and Prayer");      // Wednesday before 23 November
  return all.sort((a, b) => a[0] - b[0]);
}
