/* Photo colour (npm test) – same cases as the app's PhotoColorTest. */
import { backdrop, contrast, hsl, photoColor } from "./photoColor";

let failed = 0;
function ok(name: string, cond: boolean, info?: unknown) {
  if (cond) console.log("ok  ", name);
  else { failed++; console.log("FAIL", name, JSON.stringify(info)); }
}
function px(...runs: [number, number][]): Uint8ClampedArray {
  const n = runs.reduce((s, r) => s + r[0], 0);
  const a = new Uint8ClampedArray(n * 4);
  let i = 0;
  for (const [count, rgb] of runs) for (let k = 0; k < count; k++) { a[i++] = rgb >> 16; a[i++] = (rgb >> 8) & 255; a[i++] = rgb & 255; a[i++] = 255; }
  return a;
}
const hueOf = (c: number) => hsl(c)[0];

const red = photoColor(px([100, 0xff0000]));
const [rh, rs, rl] = hsl(red);
ok("ofRedPhotoIsMutedRed", (rh < 1 || rh > 359) && rs <= 0.451 && rl >= 0.349 && rl <= 0.601, hsl(red));
const g = photoColor(px([50, 0x000000], [50, 0xffffff], [10, 0x2e7d32]));
ok("ofIgnoresBlackAndWhite", Math.abs(hueOf(g) - 120) <= 15, hsl(g));
ok("ofGreyPhotoStaysGrey", hsl(photoColor(px([100, 0x808080])))[1] === 0, hsl(photoColor(px([100, 0x808080]))));
ok("ofEmptyIsWarmGrey", photoColor(new Uint8ClampedArray(0)) === 0x8a7a6a);
for (const c of [0xff0000, 0xffff00, 0x0000ff, 0x808080]) {
  ok("backdropDarkIsReadableWithWhite " + c.toString(16), contrast(backdrop(c, true), 0xffffff) >= 7, contrast(backdrop(c, true), 0xffffff));
  ok("backdropLightIsReadableWithText " + c.toString(16), contrast(backdrop(c, false), 0x2b2420) >= 7, contrast(backdrop(c, false), 0x2b2420));
}
if (failed) { console.log(failed, "failed"); (globalThis as unknown as { process: { exit(n: number): void } }).process.exit(1); }
