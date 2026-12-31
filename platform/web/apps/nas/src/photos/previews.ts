/**
 * Preview pictures for the tiles: small ones before sharp ones, nothing while the page flies by, and nothing for tiles that
 * are gone again. The worker (e2e-sw.js) fetches many with one request and keeps to the pace the server accepts.
 */
import { photoColor } from "@ui/photoColor";
import * as d from "./data";
import type { Photo } from "./gallery";
import { learnRatio } from "./ratio";
import { mendPreview } from "../video/mend";
import { BLACK, light } from "../video/still";

/** at the same time: small ones (two full requests of the worker), sharp ones */
const MOST = [96, 24];
const running = [0, 0];
interface Job { run: () => void; at: HTMLElement; far?: number }
const jobs: Set<Job>[] = [new Set(), new Set()];
let paused = false;
/** Pixels out of view, 0 = visible: the visible tiles come first. */
function far(at: HTMLElement): number {
  const r = at.getBoundingClientRect();
  return Math.max(0, -r.bottom, r.top - window.innerHeight);
}

/* After an update of the site the worker from before is still at work for a moment (longer when another tab is busy). It asks
   for each preview alone, so until the new one has taken over this page keeps the pace: the server blocks an address that
   goes on asking more than 40 times per second. */
let alone = true, tokens = 200, last = 0;
let timer: ReturnType<typeof setTimeout> | undefined;
function askWorker() {
  const { port1, port2 } = new MessageChannel();
  port1.onmessage = () => { alone = false; port1.close(); pump(); };
  navigator.serviceWorker?.controller?.postMessage({ type: "bcc-e2e-bundles" }, [port2]);
}
askWorker();
navigator.serviceWorker?.addEventListener("controllerchange", askWorker);
function tooSoon(): boolean {
  if (!alone) return false;
  const now = performance.now();
  tokens = Math.min(200, tokens + (now - last) * 0.03);
  last = now;
  if (tokens >= 1) { tokens--; return false; }
  timer ??= setTimeout(() => { timer = undefined; pump(); }, 120);
  return true;
}

function pump() {
  if (paused) return;
  jobs.forEach((waiting, k) => {
    for (const j of waiting) j.far ??= far(j.at);
    for (const j of [...waiting].sort((a, b) => a.far! - b.far!)) {
      if (running[k] >= MOST[k] || tooSoon()) return;
      waiting.delete(j);
      running[k]++;
      j.run();
    }
  });
}
let soon = false;
/** Runs `run` when it is the turn of the tile `at`. Returns how to give the place back or to leave the queue. */
function queue(run: () => void, sharp: boolean, at: HTMLElement): () => void {
  const k = sharp ? 1 : 0;
  let state = 0;                                            // 0 waiting, 1 running, 2 done
  const job: Job = { at, run: () => { state = 1; run(); } };
  jobs[k].add(job);
  // all tiles drawn together ask one after the other: choose when the last one has
  if (!soon) { soon = true; queueMicrotask(() => { soon = false; pump(); }); }
  return () => { if (state === 1) { running[k]--; pump(); } else jobs[k].delete(job); state = 2; };
}
/** While the page is scrolled very fast nothing new is asked for. */
export function pausePreviews(on: boolean) { if (paused !== on) { paused = on; if (!on) pump(); } }

/** loaded once in this tab: appears at once, without fading in */
const seen = new Set<string>();
/** sharp ones loaded for tiles in this tab */
const sharpSeen = new Set<string>();
/** The sharp preview for an opened photo: the one of its tile when it is there already, otherwise its own request (it goes first). */
export const sharpUrl = (p: Photo) => d.thumb(p, 1024, sharpSeen.has(p.id) ? "tile" : "");
const listeners = new Set<() => void>();
/** Tells when the shape of a photo became known. */
export function onShape(fn: () => void): () => void { listeners.add(fn); return () => { listeners.delete(fn); }; }

/** Colour of an older photo from its loaded preview (32 px), kept in memory for the placeholders. */
function learnColor(p: Photo, img: HTMLImageElement) {
  if (d.colorOf(p) !== undefined) return;
  try {
    const cv = document.createElement("canvas");
    cv.width = 32; cv.height = 32;
    const g = cv.getContext("2d", { willReadFrequently: true });
    if (!g) return;
    g.drawImage(img, 0, 0, 32, 32);
    d.rememberColor(p.id, photoColor(g.getImageData(0, 0, 32, 32).data));
  } catch { /* without colour */ }
}
function learn(p: Photo, img: HTMLImageElement) {
  seen.add(p.id);
  if (learnRatio(p, img.naturalWidth, img.naturalHeight)) listeners.forEach((f) => f());
}

/** Is the 256 px preview too coarse for a box of this size on this screen? */
export function wantsSharp(w: number, h: number): boolean {
  const net = (navigator as { connection?: { saveData?: boolean } }).connection;
  return !net?.saveData && Math.max(w, h) * Math.min(2, window.devicePixelRatio || 1) > 300;
}

const AGAIN = [400, 3000];
/** Shows the preview of `p` in `img`: first 256 px, then 1024 px on top of it when `sharp`. Returns the way to stop. */
export function showPreview(img: HTMLImageElement, p: Photo, sharp: boolean): () => void {
  let alive = true, tries = 0, blurred = 0, stage = 0, mended = false;
  let leave: (() => void) | null = null, wait: ReturnType<typeof setTimeout> | undefined, sharpening = false;
  const done = () => { leave?.(); leave = null; sharpening = false; };
  const small = () => d.thumb(p, 256, tries ? String(tries) : "");
  const ask = () => { leave = queue(() => { img.src = small(); }, false, img); };
  const sharpen = () => {
    leave = queue(() => {
      sharpening = true;
      const big = new Image();
      big.src = d.thumb(p, 1024, `tile${blurred || ""}`);
      big.decode().then(() => { sharpSeen.add(p.id); if (alive) img.src = big.src; },
        () => { if (alive && blurred++ < 2) wait = setTimeout(sharpen, 1500); }).finally(done);
    }, true, img);
  };
  /** a video without a preview, or with one that is only black, gets one now */
  const mend = (black: boolean) => {
    mended = true;
    void mendPreview(p.id, () => alive && far(img) < 300, black).then((ok) => {
      if (!alive) return;
      if (ok) { img.parentElement?.classList.remove("failed"); sharpSeen.delete(p.id); }
      if (ok || !black) { stage = 0; ask(); } else if (sharp) sharpen();
    });
  };
  img.onload = () => {
    if (stage++ > 0) return;                                // the sharp one took its place
    done();
    learn(p, img); learnColor(p, img);
    img.parentElement?.classList.remove("failed");
    img.classList.add("in");
    if (p.video && !mended && light(img) <= BLACK) mend(true);
    else if (sharp) wait = setTimeout(sharpen, 200);
  };
  img.onerror = () => {
    done();
    if (p.video && !mended) {
      img.parentElement?.classList.add("failed");
      tries++;
      mend(false);
      return;
    }
    // again soon, then once more later: a busy page may have answered the worker too late
    if (tries < AGAIN.length) wait = setTimeout(ask, AGAIN[tries++]); else img.parentElement?.classList.add("failed");
  };
  if (seen.has(p.id)) { img.classList.add("in", "now"); img.src = small(); } else ask();
  return () => {
    alive = false; clearTimeout(wait);
    if (sharpening) navigator.serviceWorker?.controller?.postMessage({ type: "bcc-e2e-gone", id: p.id });
    done();
    img.onload = img.onerror = null;
    if (!img.complete) img.removeAttribute("src");
  };
}

/** Loads the previews of these photos (for their shapes), at most `ms` long. */
export function preload(photos: Photo[], ms: number): Promise<unknown> {
  const all = Promise.all(photos.map((p) => new Promise<void>((ok) => {
    const img = new Image();
    img.onload = () => { learn(p, img); ok(); };
    img.onerror = () => ok();
    img.src = d.thumb(p);
  })));
  return Promise.race([all, new Promise((ok) => setTimeout(ok, ms))]);
}
