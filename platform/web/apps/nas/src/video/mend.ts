/**
 * Videos without a preview, or with one that is only black: they came from a program that makes none, or this site could not
 * read them when they were uploaded. The browser makes it when such a video comes into view, one after the other, and stores
 * it encrypted like every preview: from then on all devices have it. What no browser can read here is left to the app.
 */
import { aviPreviews, videoPreviews } from "../backend";
import * as session from "../e2e/session";
import { hash } from "../photos/ratio";
import { isAvi } from "./avi";
import { BLACK, light } from "./still";

const tried = new Set<string>();
let line: Promise<unknown> = Promise.resolve();
/** reading a video takes a few megabytes */
const saving = () => {
  const net = (navigator as { connection?: { saveData?: boolean; type?: string } }).connection;
  return !!net?.saveData || net?.type === "cellular";
};
const pause = (ms: number) => new Promise((ok) => setTimeout(ok, ms));
/** somebody is watching something: the line to the server is theirs */
const watching = () => !!document.querySelector("video:not([aria-hidden]), .avi canvas");

/* Videos this browser can make nothing of (hashes of their ids): read once and not at every visit. Its next version tries
   again; raise the number here when this site learns to read more. */
const KEY = "bcc-ohne-bild-1";
let hopeless: Set<number> | null = null;
function given(): Set<number> {
  if (hopeless) return hopeless;
  try {
    const kept = JSON.parse(localStorage.getItem(KEY) ?? "{}") as { by?: string; ids?: number[] };
    hopeless = new Set(kept.by === navigator.userAgent ? kept.ids : []);
  } catch { hopeless = new Set(); }
  return hopeless;
}
function giveUp(id: string) {
  given().add(hash(id));
  try { localStorage.setItem(KEY, JSON.stringify({ by: navigator.userAgent, ids: [...given()].slice(-3000) })); } catch { /* private window */ }
}

/** The worker keeps the previews on this device: this one is to be asked for again. */
const askAgain = (id: string) => new Promise<void>((ok) => {
  const { port1, port2 } = new MessageChannel();
  const t = setTimeout(ok, 2000);
  port1.onmessage = () => { clearTimeout(t); port1.close(); ok(); };
  navigator.serviceWorker?.controller?.postMessage({ type: "bcc-e2e-redo", id }, [port2]);
});
async function showsSomething(b: Blob): Promise<boolean> {
  const bmp = await createImageBitmap(b);
  try { return light(bmp) > BLACK; } finally { bmp.close(); }
}

/**
 * `black`: there is a preview, but nothing can be seen on it. `wanted`: is the video still in view when its turn comes?
 * true = now there is a good one, and `thumbUrlFor` gives a new address for it.
 */
export function mendPreview(id: string, wanted: () => boolean, black = false): Promise<boolean> {
  const store = session.current(), n = store?.node(id);
  // videos of others cannot be changed, and nothing about the locked folder happens by itself
  if (!store || !n || n.src || tried.has(id) || store.isLocked(n) || saving() || (!black && given().has(hash(id)))) return Promise.resolve(false);
  const now = line.then(async () => {
    while (wanted() && watching()) await pause(1000);
    if (!wanted() || tried.has(id)) return false;
    if (black) await askAgain(id);
    const there = await fetch(session.thumbUrlFor(n, 256), { cache: "no-store" });
    // another device was faster
    if (there.ok && (!black || await showsSomething(await there.blob()))) { session.renewThumb(id); return true; }
    // really none, and not just a server that does not answer
    if (!there.ok && there.status !== 404) return false;
    tried.add(id);
    if (given().has(hash(id))) return false;
    const url = session.fileUrlFor(n, false), t0 = performance.now(), most = 30_000;
    const made = isAvi(n.name, n.mime) ? await aviPreviews({ url, size: n.size }) : await videoPreviews(url, most);
    const small = made.get(256);
    if (small && (!black || await showsSomething(small))) {
      await store.addThumbs(id, made);
      if (black) await askAgain(id);
      session.renewThumb(id);
      return true;
    }
    // was it the video, or is the line slow or gone?
    if (performance.now() - t0 < most - 5000 && (await (await fetch(url, { headers: { Range: "bytes=0-0" } })).arrayBuffer()).byteLength) giveUp(id);
    return false;
  }).catch(() => false);
  line = now;
  return now;
}
