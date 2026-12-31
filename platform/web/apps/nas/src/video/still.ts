/**
 * The picture that stands for a video: one second after the start, like on the phones. Films often begin black, then it is
 * one from further on.
 */

/** Where to look for it, in seconds, one place after the other. */
export function places(seconds: number): number[] {
  if (!(seconds > 0)) return [0];                           // length unknown
  const first = Math.min(1, seconds / 3);
  if (!isFinite(seconds)) return [first];                   // a recording that does not say how long it is
  return [first, ...[0.1, 0.25, 0.5].map((f) => f * seconds).filter((t) => t > first + 0.5)];
}

/** Darker than this at its brightest spot: look further on. */
export const DIM = 48;
/** This dark: nobody sees anything on it. */
export const BLACK = 16;

/** Brightest spot of RGBA pixels, 0 to 255; -1 = nothing was drawn at all. */
export function brightest(px: ArrayLike<number>): number {
  let most = -1;
  for (let i = 0; i < px.length; i += 4) if (px[i + 3]) most = Math.max(most, (px[i] * 3 + px[i + 1] * 6 + px[i + 2]) / 10);
  return most;
}
/** The same for a picture or a video, on a coarse copy of it. */
export function light(source: CanvasImageSource): number {
  const cv = document.createElement("canvas");
  cv.width = cv.height = 16;
  const g = cv.getContext("2d", { willReadFrequently: true });
  if (!g) return 255;
  g.drawImage(source, 0, 0, 16, 16);
  return brightest(g.getImageData(0, 0, 16, 16).data);
}

/**
 * Opens a video the browser can play and stops at one place after the other until `look` is content. Only parts of the file
 * are read, so it may be of any size. Ends without a word when the browser cannot show it or after `ms`.
 */
export async function visit(url: string, ms: number, look: (v: HTMLVideoElement, light: number) => Promise<boolean>): Promise<void> {
  const v = document.createElement("video"), timers: ReturnType<typeof setTimeout>[] = [];
  const after = (t: number) => new Promise<false>((ok) => { timers.push(setTimeout(() => ok(false), t)); });
  const over = Promise.race([after(ms), new Promise<false>((ok) => { v.onerror = () => ok(false); })]);
  const on = (what: string) => Promise.race([over, new Promise<true>((ok) => v.addEventListener(what, () => ok(true), { once: true }))]);
  v.muted = true; v.playsInline = true; v.preload = "auto";
  // Safari draws nothing of a video that is not in the page
  v.ariaHidden = "true"; v.style.cssText = "position:fixed;left:0;top:0;width:2px;height:2px;opacity:0;pointer-events:none";
  document.body.append(v);
  try {
    const open = on("loadedmetadata");
    v.src = url;
    // a tablet may wait with loading until the video is to play
    void after(2500).then(() => (v.readyState ? undefined : v.play().then(() => v.pause()))).catch(() => {});
    // no size: only its sound can be played here (HEVC in many browsers)
    if (!(await open) || !v.videoWidth) return;
    for (const at of places(v.duration)) {
      const there = on("seeked");
      v.currentTime = at;
      if (!(await there)) return;
      let l = light(v);
      for (let i = 0; l < 0 && i < 10; i++) { await after(100); l = light(v); }        // not there yet
      if (l >= 0 && await look(v, l)) return;
    }
  } finally { timers.forEach(clearTimeout); v.onerror = null; v.remove(); v.removeAttribute("src"); v.load(); }
}
