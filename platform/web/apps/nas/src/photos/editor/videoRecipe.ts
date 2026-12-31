/**
 * Video edit recipe (Stufe 3): stored in x.edit of an edited video with "t": "video". Pure functions; the same in the
 * Gallerie app (editor/VideoRecipe.kt, VideoRecipeTest runs the same cases).
 * trim in seconds of the source, crop 0..1 of the turned picture, speed 0.25..2. Sound only at speed 1 and not muted.
 * stab = stabilise (Stufe 3b): only the app can do it, the browser keeps the flag but cannot save such a video.
 */
export type VideoRecipe = {
  v: 1; t: "video"; trim: [number, number] | null; mute: boolean;
  rot: 0 | 90 | 180 | 270; crop: [number, number, number, number]; speed: number; stab: boolean;
};

export const SPEEDS = [0.25, 0.5, 1, 1.5, 2];
const MIN_TRIM = 0.5, MIN_CROP = 0.05;
const r4 = (x: number) => Math.round(x * 1e4) / 1e4 + 0;
const num = (x: unknown) => (typeof x === "number" && Number.isFinite(x) ? x : NaN);
const clamp = (x: number, lo: number, hi: number) => Math.min(hi, Math.max(lo, x));

export function parseVideo(json: unknown, dur?: number): VideoRecipe {
  const o = json && typeof json === "object" && !Array.isArray(json) ? (json as Record<string, unknown>) : {};
  let trim: [number, number] | null = null;
  if (Array.isArray(o.trim) && o.trim.length === 2) {
    const a = r4(Math.max(0, num(o.trim[0]))), b = r4(dur !== undefined ? Math.min(dur, num(o.trim[1])) : num(o.trim[1]));
    if (Number.isFinite(a) && Number.isFinite(b) && b - a >= MIN_TRIM) trim = [a, b];
  }
  let crop: [number, number, number, number] = [0, 0, 1, 1];
  if (Array.isArray(o.crop) && o.crop.length === 4) {
    const c = o.crop.map((x) => r4(clamp(num(x), 0, 1)));
    if (c.every(Number.isFinite) && c[2] - c[0] >= MIN_CROP && c[3] - c[1] >= MIN_CROP) crop = c as [number, number, number, number];
  }
  const rot = num(o.rot);
  return {
    v: 1, t: "video", trim, mute: o.mute === true,
    rot: (rot === 90 || rot === 180 || rot === 270 ? rot : 0) as VideoRecipe["rot"],
    crop, speed: SPEEDS.includes(num(o.speed)) ? num(o.speed) : 1, stab: o.stab === true,
  };
}

export const isIdentityVideo = (r: VideoRecipe) =>
  r.trim === null && !r.mute && r.rot === 0 && r.speed === 1 && r.crop.join() === "0,0,1,1" && !r.stab;

/** 90° clockwise; the crop turns with the picture ((x, y) -> (1 - y, x)). */
export function turnVideo(r: VideoRecipe): VideoRecipe {
  const [x0, y0, x1, y1] = r.crop;
  return { ...r, rot: ((r.rot + 90) % 360) as VideoRecipe["rot"], crop: [r4(1 - y1), x0, r4(1 - y0), x1] };
}

/** Output size in pixels: `srcW` x `srcH` as shown (container rotation applied), turned, cropped, even. */
export function videoOut(r: VideoRecipe, srcW: number, srcH: number): { w: number; h: number } {
  const [W, H] = r.rot % 180 ? [srcH, srcW] : [srcW, srcH];
  const even = (x: number) => Math.max(2, Math.floor(x / 2) * 2);
  return { w: even(Math.floor(W * (r.crop[2] - r.crop[0]) + 1e-6)), h: even(Math.floor(H * (r.crop[3] - r.crop[1]) + 1e-6)) };
}

/** Length of the result in seconds. */
export const videoDuration = (r: VideoRecipe, dur: number) => (r.trim ? r.trim[1] - r.trim[0] : dur) / r.speed;

export const hasSound = (r: VideoRecipe) => !r.mute && r.speed === 1;

/** True when the recipe keeps sound but the browser dropped the audio track (cannot decode it or cannot make AAC). */
export const soundLost = (r: VideoRecipe, discarded: { track: { type: string }; reason: string }[]) =>
  hasSound(r) && discarded.some((d) => d.track.type === "audio" && d.reason !== "discarded_by_user");
