/* Greeting + photo of the day (npm test) – same cases as the app's GreetingTest. */
import { greeting, photoOfDay } from "./greeting";
import type { Photo } from "./gallery";

let failed = 0;
function eq(name: string, got: unknown, want: unknown) {
  if (got === want) console.log("ok  ", name);
  else { failed++; console.log("FAIL", name, JSON.stringify(got), "!=", JSON.stringify(want)); }
}
eq("morning", greeting(7, "Mia Muster"), "Good morning, Mia");
eq("day", greeting(12, "Mia"), "Good afternoon, Mia");
eq("evening no name", greeting(19, undefined), "Good evening");
eq("blank name", greeting(2, "  "), "Good evening");
eq("10 is morning", greeting(10, "Anna"), "Good morning, Anna");
eq("11 is day", greeting(11, "Anna"), "Good afternoon, Anna");
eq("18 is evening", greeting(18, "Anna"), "Good evening, Anna");
eq("5 is morning", greeting(5, "Anna"), "Good morning, Anna");
eq("4 is evening", greeting(4, "Anna"), "Good evening, Anna");
eq("login name gets a capital", greeting(12, "mia"), "Good afternoon, Mia");

const at = (y: number, m: number, d: number) => new Date(y, m - 1, d, 12).getTime() / 1000;
function photo(id: string, when: number, o: Partial<Photo> = {}): Photo {
  const name = o.name ?? `${id}.jpg`;
  return { id, name, path: o.path ?? `Galerie/${name}`, space: o.space ?? "u1", size: 1, mime: null, sha: null, video: o.video ?? false,
    when, added: when, favorite: o.favorite ?? false, archived: false };
}
const today = new Date(2026, 11, 16, 9);
const old = photo("a", at(2020, 12, 16)), fav = photo("b", at(2021, 3, 3), { favorite: true });
eq("photoOfDayPrefersSameDayEarlierYear", photoOfDay([fav, old], today), old);
eq("photoOfDaySkipsVideosLockedScreenshots", photoOfDay([
  photo("v", at(2020, 12, 16), { video: true }), photo("l", at(2020, 12, 16), { space: "locked:u1" }),
  photo("s", at(2020, 12, 16), { name: "Screenshot_1.png" }), photo("p", at(2020, 12, 16), { name: "a.jpg", path: "Bilder/Screenshots/a.jpg" }),
], today), undefined);
const f2 = photo("f", at(2025, 5, 1), { favorite: true }), o2 = photo("o", at(2025, 6, 1));
eq("photoOfDayFavoritesNext", photoOfDay([o2, f2], today), f2);
eq("photoOfDaySameYearTodayDoesNotCount", photoOfDay([photo("n", at(2026, 12, 16)), f2], today), f2);
const two = [photo("a", at(2025, 1, 1)), photo("b", at(2025, 2, 1))];
eq("photoOfDayStableForDay", photoOfDay(two, today), photoOfDay([...two].reverse(), today));
eq("photoOfDayChangesNextDay", photoOfDay(two, today) !== photoOfDay(two, new Date(2026, 11, 17, 9)), true);
eq("photoOfDaySkipsArchivedHiddenAndAlbumCopies", photoOfDay([
  { ...photo("ar", at(2020, 12, 16)), archived: true }, { ...photo("hb", at(2020, 12, 16)), hiddenBy: "x" },
  photo("al", at(2020, 12, 16), { space: "album:a1" }),
], today), undefined);
if (failed) { console.log(failed, "failed"); (globalThis as unknown as { process: { exit(n: number): void } }).process.exit(1); }
