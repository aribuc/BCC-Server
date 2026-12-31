/*
 * Photo colour: one calm colour per photo (placeholders, viewer background, greeting header).
 * Same algorithm as the app (de.bcc.fotos.ui.PhotoColor) – keep both in step. Colours are 0xRRGGBB numbers.
 */
export const WARM_GREY = 0x8a7a6a;

/** [hue 0-360, saturation 0-1, lightness 0-1] */
export function hsl(rgb: number): [number, number, number] {
  const r = ((rgb >> 16) & 255) / 255, g = ((rgb >> 8) & 255) / 255, b = (rgb & 255) / 255;
  const max = Math.max(r, g, b), min = Math.min(r, g, b), l = (max + min) / 2, d = max - min;
  if (d === 0) return [0, 0, l];
  const s = d / (1 - Math.abs(2 * l - 1));
  let h = max === r ? ((g - b) / d) % 6 : max === g ? (b - r) / d + 2 : (r - g) / d + 4;
  h *= 60;
  if (h < 0) h += 360;
  return [h, Math.min(1, s), l];
}

export function fromHsl(h: number, s: number, l: number): number {
  const c = (1 - Math.abs(2 * l - 1)) * s, x = c * (1 - Math.abs(((h / 60) % 2) - 1)), m = l - c / 2;
  const [r, g, b] = h < 60 ? [c, x, 0] : h < 120 ? [x, c, 0] : h < 180 ? [0, c, x] : h < 240 ? [0, x, c] : h < 300 ? [x, 0, c] : [c, 0, x];
  const to = (v: number) => Math.min(255, Math.max(0, Math.round((v + m) * 255)));
  return (to(r) << 16) | (to(g) << 8) | to(b);
}

function mute(rgb: number): number {
  const [h, s, l] = hsl(rgb);
  return fromHsl(h, Math.min(s, 0.45), Math.min(0.6, Math.max(0.35, l)));
}

/** Most present colourful tone, muted; black/white pixels don't count. `rgba` = canvas pixels. */
export function photoColor(rgba: Uint8ClampedArray): number {
  const n = rgba.length >> 2;
  if (n === 0) return WARM_GREY;
  const weight = new Array<number>(12).fill(0), sum = Array.from({ length: 12 }, () => [0, 0, 0, 0]);
  const all = [0, 0, 0, 0], kept = [0, 0, 0, 0];
  for (let i = 0; i < n; i++) {
    const r = rgba[i * 4], g = rgba[i * 4 + 1], b = rgba[i * 4 + 2];
    all[0] += r; all[1] += g; all[2] += b; all[3]++;
    const [h, s, l] = hsl((r << 16) | (g << 8) | b);
    if (l < 0.08 || l > 0.92) continue;
    kept[0] += r; kept[1] += g; kept[2] += b; kept[3]++;
    const k = Math.floor(h / 30) % 12;
    weight[k] += s;
    const t = sum[k]; t[0] += r; t[1] += g; t[2] += b; t[3]++;
  }
  let best = 0;
  for (let k = 1; k < 12; k++) if (weight[k] > weight[best]) best = k;
  const pick = kept[3] === 0 ? all : weight[best] > 0 ? sum[best] : kept;
  const avg = (i: number) => Math.round(pick[i] / pick[3]);
  return mute((avg(0) << 16) | (avg(1) << 8) | avg(2));
}

/** Background in the photo's tone: dark = viewer/dark mode, light = light mode. Text stays readable. */
export function backdrop(rgb: number, dark: boolean): number {
  const [h, s] = hsl(rgb);
  return dark ? fromHsl(h, Math.min(s, 0.35), 0.14) : fromHsl(h, Math.min(s, 0.3), 0.92);
}

function lum(rgb: number): number {
  const ch = (v: number) => { const c = v / 255; return c <= 0.03928 ? c / 12.92 : ((c + 0.055) / 1.055) ** 2.4; };
  return 0.2126 * ch((rgb >> 16) & 255) + 0.7152 * ch((rgb >> 8) & 255) + 0.0722 * ch(rgb & 255);
}

/** WCAG contrast ratio (1–21). */
export function contrast(a: number, b: number): number {
  const x = lum(a), y = lum(b);
  return (Math.max(x, y) + 0.05) / (Math.min(x, y) + 0.05);
}

/** White or warm near-black, whichever reads better on `rgb`. */
export function onColor(rgb: number): number {
  return contrast(rgb, 0xffffff) >= contrast(rgb, 0x1f1a17) ? 0xffffff : 0x1f1a17;
}

export const hex = (rgb: number) => "#" + rgb.toString(16).padStart(6, "0");
