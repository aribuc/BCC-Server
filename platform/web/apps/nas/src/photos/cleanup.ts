/**
 * Aufräum-Vorschläge: Screenshots, unscharfe Fotos, Serienbilder. Pure logic (tested in Node);
 * the pixels come from the 256px preview and are measured in cleanup.worker.ts.
 */
import type { Photo } from "./gallery";

/** Typical phone/desktop screen sizes (either orientation). */
const SCREENS = new Set([
  "720x1280", "720x1440", "750x1334", "828x1792", "1080x1920", "1080x2160", "1080x2220", "1080x2340", "1080x2400", "1080x2408",
  "1170x2532", "1179x2556", "1284x2778", "1290x2796", "1440x2560", "1440x3040", "1440x3088", "1440x3200", "1344x2992",
  "1280x720", "1366x768", "1440x900", "1536x864", "1600x900", "1920x1080", "1920x1200", "2560x1440", "2560x1600", "3440x1440", "3840x2160",
]);

export function isScreenshot(p: Photo): boolean {
  if (p.video) return false;
  if (/^Screenshot[_ -]/i.test(p.name) || p.path.includes("/Screenshots/")) return true;
  if (p.cam || !p.w || !p.h) return false;
  return SCREENS.has(`${p.w}x${p.h}`) || SCREENS.has(`${p.h}x${p.w}`);
}

/** Same camera, each shot at most 2 s after the previous one, at least 2 per group, chronological. */
export function bursts(ps: Photo[]): Photo[][] {
  const s = ps.filter((p) => !p.video && p.cam).sort((a, b) => a.when - b.when || (a.name < b.name ? -1 : 1));
  const out: Photo[][] = [];
  let cur: Photo[] = [];
  const flush = () => { if (cur.length >= 2) out.push(cur); cur = []; };
  for (const p of s) {
    const last = cur[cur.length - 1];
    if (last && (last.cam !== p.cam || p.when - last.when > 2)) flush();
    cur.push(p);
  }
  flush();
  return out;
}

/** Variance of the 3x3 Laplace (0 1 0 / 1 -4 1 / 0 1 0) over the inner pixels of an 8-bit gray image. */
export function sharpness(gray: Uint8Array, w: number, h: number): number {
  if (w < 3 || h < 3) return 0;
  let n = 0, sum = 0, sq = 0;
  for (let y = 1; y < h - 1; y++) {
    for (let x = 1; x < w - 1; x++) {
      const i = y * w + x;
      const l = gray[i - 1] + gray[i + 1] + gray[i - w] + gray[i + w] - 4 * gray[i];
      sum += l; sq += l * l; n++;
    }
  }
  const mean = sum / n;
  return sq / n - mean * mean;
}

/**
 * Below this Laplace variance (256px preview) a photo counts as blurry. Tuned on synthetic 64x64 images (see gallery.test.ts),
 * a 4px checkerboard (contrast 25/230): sharp 60 000, box blur r=1 4 800, r=2 690, r=3 31, flat 0.
 * 100 lies between "strongly blurred" (r=3, 31) and "slightly blurred" (r=2, 690): only clearly smeared or empty images are
 * suggested, because a wrong "unscharf" suggestion is worse than a missed one. The user can still keep any suggestion
 * ("Behalten"), and the value is a single constant if real photos show it should move.
 */
export const BLUR_LIMIT = 100;

export interface Suggestions { screens: Photo[]; blurry: Photo[]; bursts: Photo[][] }

/** Never includes locked or archived photos, anything already kept, or videos (Screenshots/blur are image-only). */
export function suggestions(ps: Photo[], sharp: Map<string, number>, kept: Set<string>): Suggestions {
  const ok = ps.filter((p) => !p.space.startsWith("locked:") && !p.archived && !kept.has(p.id) && !p.video);
  const screens = ok.filter(isScreenshot);
  const rest = ok.filter((p) => !isScreenshot(p));
  const blurry = rest.filter((p) => { const s = sharp.get(p.id); return s !== undefined && s < BLUR_LIMIT; });
  return { screens, blurry, bursts: bursts(rest) };
}

/** Reads the kept ids. Absent = empty set; a failed read REJECTS (so it is never mistaken for "nothing kept" and overwritten). */
export async function loadKept(read: () => Promise<string[] | null>): Promise<Set<string>> {
  const v = await read();
  return new Set(Array.isArray(v) ? v.filter((x) => typeof x === "string") : []);
}
