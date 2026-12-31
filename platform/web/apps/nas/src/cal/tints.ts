/**
 * Calendar colours that can be read: for every calendar or event colour a filled block with matching text, once for the
 * light and once for the dark look. Computed in OKLCH (even brightness steps), so orange does not turn brown.
 */
export interface Tint { fill: string; ink: string; darkFill: string; darkInk: string; mark: string }

const INK = "#1d1828", WHITE = "#ffffff";

type Rgb = [number, number, number];
const parse = (hex: string): Rgb => [1, 3, 5].map((k) => parseInt(hex.slice(k, k + 2), 16) / 255) as Rgb;
const toLinear = (v: number) => (v <= 0.04045 ? v / 12.92 : ((v + 0.055) / 1.055) ** 2.4);
const toGamma = (v: number) => (v <= 0.0031308 ? v * 12.92 : 1.055 * v ** (1 / 2.4) - 0.055);
const hexOf = (c: Rgb) => "#" + c.map((v) => Math.round(Math.min(1, Math.max(0, toGamma(v))) * 255).toString(16).padStart(2, "0")).join("");

function toOklch(hex: string): [number, number, number] {
  const [r, g, b] = parse(hex).map(toLinear);
  const l = Math.cbrt(0.4122214708 * r + 0.5363325363 * g + 0.0514459929 * b), m = Math.cbrt(0.2119034982 * r + 0.6806995451 * g + 0.1073969566 * b),
    s = Math.cbrt(0.0883024619 * r + 0.2817188376 * g + 0.6299787005 * b);
  const a = 1.9779984951 * l - 2.428592205 * m + 0.4505937099 * s, bb = 0.0259040371 * l + 0.7827717662 * m - 0.808675766 * s;
  return [0.2104542553 * l + 0.793617785 * m - 0.0040720468 * s, Math.hypot(a, bb), Math.atan2(bb, a)];
}
function linear(L: number, C: number, h: number): Rgb {
  const a = C * Math.cos(h), b = C * Math.sin(h);
  const l = (L + 0.3963377774 * a + 0.2158037573 * b) ** 3, m = (L - 0.1055613458 * a - 0.0638541728 * b) ** 3, s = (L - 0.0894841775 * a - 1.291485548 * b) ** 3;
  return [4.0767416621 * l - 3.3077115913 * m + 0.2309699292 * s, -1.2684380046 * l + 2.6097574011 * m - 0.3413193965 * s,
    -0.0041960863 * l - 0.7034186147 * m + 1.707614701 * s];
}
/** The colour, with less strength if the screen cannot show it. */
function fromOklch(L: number, C: number, h: number): string {
  let c = C;
  while (c > 0.004 && linear(L, c, h).some((v) => v < -0.0005 || v > 1.0005)) c *= 0.96;
  return hexOf(linear(L, c, h));
}

const luminance = (hex: string) => { const [r, g, b] = parse(hex).map(toLinear); return 0.2126 * r + 0.7152 * g + 0.0722 * b; };
export function contrast(a: string, b: string): number {
  const x = luminance(a), y = luminance(b);
  return (Math.max(x, y) + 0.05) / (Math.min(x, y) + 0.05);
}

const known = new Map<string, Tint>();
export function tint(hex: string): Tint {
  let t = known.get(hex);
  if (!t) {
    const [L, C, h] = toOklch(hex);
    // bright colours (yellow, light green) keep their look and get dark text, the others are deepened a little for white text;
    // orange turns to rust when it is deepened, so it counts as bright earlier
    const bright = L >= (h > 0.55 && h < 1.4 ? 0.64 : 0.685);
    const fill = bright ? hex : fromOklch(Math.min(L, 0.575), C, h);
    const darkFill = fromOklch(Math.min(0.86, 0.7 + Math.max(0, L - 0.5) * 0.5), Math.min(C, 0.16), h);
    t = { fill, ink: bright ? INK : WHITE, darkFill, darkInk: INK, mark: hex };
    known.set(hex, t);
  }
  return t;
}
/** As CSS variables for an element (used by .cal-tint in cal.css). */
export function tintVars(hex: string): Record<string, string> {
  const t = tint(hex);
  return { "--c": t.fill, "--ct": t.ink, "--d": t.darkFill, "--dt": t.darkInk, "--m": t.mark };
}
