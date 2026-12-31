/** German public holidays, computed in the browser (port of Holidays.kt). */
import { dayOf, dow } from "./time";

export const STATES: Record<string, string> = {
  BW: "Baden-Württemberg", BY: "Bayern", BE: "Berlin", BB: "Brandenburg", HB: "Bremen", HH: "Hamburg", HE: "Hessen",
  MV: "Mecklenburg-Vorpommern", NI: "Niedersachsen", NW: "Nordrhein-Westfalen", RP: "Rheinland-Pfalz", SL: "Saarland",
  SN: "Sachsen", ST: "Sachsen-Anhalt", SH: "Schleswig-Holstein", TH: "Thüringen",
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
    [D(1, 1), "Neujahr"], [e - 2, "Karfreitag"], [e, "Ostersonntag"], [e + 1, "Ostermontag"], [D(5, 1), "Tag der Arbeit"],
    [e + 39, "Christi Himmelfahrt"], [e + 49, "Pfingstsonntag"], [e + 50, "Pfingstmontag"], [D(10, 3), "Tag der Deutschen Einheit"],
    [D(12, 25), "1. Weihnachtstag"], [D(12, 26), "2. Weihnachtstag"],
  ];
  const add = (states: string, d: number, name: string) => { if (states.split(",").includes(state)) all.push([d, name]); };
  add("BW,BY,ST", D(1, 6), "Heilige Drei Könige");
  if (year >= 2019) add("BE", D(3, 8), "Internationaler Frauentag");
  if (year >= 2023) add("MV", D(3, 8), "Internationaler Frauentag");
  add("BW,BY,HE,NW,RP,SL", e + 60, "Fronleichnam");
  add("SL", D(8, 15), "Mariä Himmelfahrt");
  if (year >= 2019) add("TH", D(9, 20), "Weltkindertag");
  if (year >= 2018) add("HB,HH,NI,SH", D(10, 31), "Reformationstag");
  add("BB,MV,SN,ST,TH", D(10, 31), "Reformationstag");
  add("BW,BY,NW,RP,SL", D(11, 1), "Allerheiligen");
  const n23 = D(11, 23);
  add("SN", n23 - (((dow(n23) - 3 + 7) % 7) || 7), "Buß- und Bettag");      // Wednesday before 23 November
  return all.sort((a, b) => a[0] - b[0]);
}
