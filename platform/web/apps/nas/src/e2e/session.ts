/**
 * The encrypted store of the logged-in person in this tab: keys, decrypted file list, and the service worker that
 * turns encrypted files into normal URLs (/e2e/f/<id>/<name>, /e2e/t/<id>/<size>).
 */
import { idbDel, idbGet } from "./idb";
import { Keys } from "./keys";
import type { KeyState } from "./keys";
import { LockedKeys } from "./lockedKeys";
import { Store, contentId } from "./store";
import type { Node } from "./store";

let keys: Keys | null = null;
let store: Store | null = null;
let swReady: Promise<boolean> | null = null;

/** null = the old (unencrypted) NAS way is used for this person. */
export const current = () => store;
export const currentKeys = () => keys;

const EXT_MIME: Record<string, string> = {
  jpg: "image/jpeg", jpeg: "image/jpeg", png: "image/png", gif: "image/gif", webp: "image/webp", avif: "image/avif", bmp: "image/bmp",
  heic: "image/heic", heif: "image/heif", svg: "image/svg+xml", pdf: "application/pdf", txt: "text/plain", md: "text/markdown",
  csv: "text/csv", tsv: "text/tab-separated-values", json: "application/json", log: "text/plain", xml: "application/xml",
  html: "text/html", htm: "text/html", mp4: "video/mp4", m4v: "video/mp4", mov: "video/quicktime", webm: "video/webm",
  mkv: "video/x-matroska", avi: "video/x-msvideo", divx: "video/x-msvideo", "3gp": "video/3gpp", mp3: "audio/mpeg", m4a: "audio/mp4", wav: "audio/wav", ogg: "audio/ogg",
  opus: "audio/ogg", flac: "audio/flac", zip: "application/zip",
};
export function mimeOf(n: Pick<Node, "mime" | "name">): string {
  if (n.mime) return n.mime;
  const ext = n.name.toLowerCase().split(".").pop() ?? "";
  return EXT_MIME[ext] ?? "application/octet-stream";
}

function registerWorker(): Promise<boolean> {
  swReady ??= (async () => {
    if (!("serviceWorker" in navigator)) return false;
    navigator.serviceWorker.addEventListener("message", (e: MessageEvent) => {
      if (e.data?.type !== "bcc-e2e-need") return;
      const port = e.ports[0];
      const n = store?.node(String(e.data.id));
      if (!n || !n.prefix) { port?.postMessage(null); return; }
      // the raw file key, not a CryptoKey: Safari (iPad) may fail to pass a CryptoKey to the worker (previews stayed empty)
      try {
        port?.postMessage({ raw: n.fk.slice(), prefix: n.prefix, src: contentId(n), chunks: n.chunks, size: n.size, mime: mimeOf(n), name: n.name,
          locked: store?.isLocked(n) ?? false });
      } catch { port?.postMessage(null); }
    });
    try {
      const reg = await navigator.serviceWorker.register("/e2e-sw.js", { scope: "/" });
      void reg.update().catch(() => {});       // the browser itself looks for a new one only when the page has been quiet for a while
      await navigator.serviceWorker.ready;
      if (!navigator.serviceWorker.controller) {
        await new Promise<void>((resolve) => {
          const t = setTimeout(resolve, 3000);
          navigator.serviceWorker.addEventListener("controllerchange", () => { clearTimeout(t); resolve(); }, { once: true });
        });
      }
      return !!navigator.serviceWorker.controller;
    } catch { return false; }
  })();
  return swReady;
}

export interface StartResult { state: KeyState; keys: Keys; worker: boolean }

/** After login: loads the key (or says it is still locked on this browser). */
export async function start(user: string): Promise<StartResult> {
  const k = new Keys(user);
  lockNow();
  locked = null;
  const worker = await registerWorker();       // the worker decrypts /e2e/... for pictures, videos and downloads
  forgetInWorker();                          // in case the last page closed without saying so
  const state = await k.load(worker);
  keys = k;
  if (state === "ready" && worker) await openStore();
  return { state, keys: k, worker };
}

/** Key is ready (after pairing / code): load the file list. */
export async function openStore() {
  if (!keys) return;
  lockNow();
  store = new Store(keys);
  await store.sync();
}

/** Where the worker finds what it needs for calendar reminders while no page is open (cal/push.ts). */
export const RINGING = "push";
/** This browser gives no more reminders: signed out, switched off, or somebody else signed in. */
export async function silence() {
  if (!(await idbGet(RINGING))) return;
  await idbDel(RINGING);
  const reg = await navigator.serviceWorker?.getRegistration();
  // what is still shown on the device names events of this person
  await reg?.getNotifications?.().then((l) => l.forEach((n) => n.close())).catch(() => {});
  // the address at the push service ends; it may ask its server for that, so do not wait for long
  await Promise.race([reg?.pushManager?.getSubscription().then((s) => s?.unsubscribe()).catch(() => {}), new Promise((r) => setTimeout(r, 3000))]);
}

export async function stop(forgetKey: boolean) {
  lockNow();
  locked = null;
  if (forgetKey) await silence();
  navigator.serviceWorker?.controller?.postMessage({ type: "bcc-e2e-forget", previews: forgetKey });
  if (forgetKey) { await keys?.forget(); await store?.forget(); }
  keys = null;
  store = null;
}

// ------------------------------------------------------------ locked folder (key only in RAM; 5 min idle, hidden or reload = locked)
const IDLE_MS = 5 * 60 * 1000;
let locked: LockedKeys | null = null;
let lastActive = 0;
let idleTimer: ReturnType<typeof setInterval> | null = null;
const lockListeners = new Set<() => void>();

/** The locked-folder keys of the logged-in person (null before login). */
export function lockedKeys(): LockedKeys | null {
  if (!locked && keys) locked = new LockedKeys(keys);
  return locked;
}
export const lockedOpen = () => !!store?.lockedOpen;
export function onLockChange(fn: () => void): () => void { lockListeners.add(fn); return () => { lockListeners.delete(fn); }; }
/** The worker forgets all file keys it got (it asks the page again for the ones still open). */
export const forgetInWorker = () => navigator.serviceWorker?.controller?.postMessage({ type: "bcc-e2e-forget" });

const touch = () => { lastActive = Date.now(); };
function checkIdle() { if (lockedOpen() && Date.now() - lastActive > IDLE_MS) lockNow(); }
const onVisible = () => { if (document.visibilityState === "visible") checkIdle(); };
const ACTIVITY = ["pointerdown", "keydown", "wheel", "touchstart"] as const;

function watchIdle(on: boolean) {
  if (on && !idleTimer) {
    touch();
    ACTIVITY.forEach((e) => window.addEventListener(e, touch, { passive: true, capture: true }));
    document.addEventListener("visibilitychange", onVisible);
    idleTimer = setInterval(checkIdle, 15_000);
  } else if (!on && idleTimer) {
    ACTIVITY.forEach((e) => window.removeEventListener(e, touch, { capture: true }));
    document.removeEventListener("visibilitychange", onVisible);
    clearInterval(idleTimer);
    idleTimer = null;
  }
}

/** Opens the folder: Windows Hello (or the recovery code), then its photos are read into RAM. */
export async function unlockLocked(how: "hello" | { code: string } | "setup" | "anew" = "hello") {
  const s = store, lk = lockedKeys();
  if (!s || !lk) throw new Error("Bitte melde dich neu an.");
  try {                                        // any failure (cancelled, server, ...) ends locked, nothing left in RAM
    const sk = how === "setup" || how === "anew" ? await lk.setup(how === "anew")
      : how === "hello" ? await lk.unlock() : await lk.unlockWithRecovery(how.code);
    await s.openLocked(sk, lk.pub);
  } catch (e) { lockNow(); throw e; }
  watchIdle(true);
  lockListeners.forEach((f) => f());
}

/** Forget the folder key, its decrypted photos here and in the worker. */
export function lockNow() {
  const was = !!locked?.open || lockedOpen();
  store?.closeLocked();
  locked?.lock();
  watchIdle(false);
  forgetInWorker();
  if (was) lockListeners.forEach((f) => f());
}

if (typeof window !== "undefined") {
  window.addEventListener("pagehide", () => lockNow());
  window.addEventListener("beforeunload", () => lockNow());
}

// ------------------------------------------------------------ URLs for the views (the worker decrypts them)
export function fileUrlFor(n: Node, download: boolean) {
  return `/e2e/f/${n.id}/${encodeURIComponent(n.name)}${download ? "?dl=1" : ""}`;
}
/** previews made anew while this page is open: the browser itself still remembers the old one for the old address */
const renewed = new Set<string>();
export const renewThumb = (id: string) => { renewed.add(id); };
/** `more` goes into the address, e.g. "tile" (e2e-sw.js) */
export function thumbUrlFor(n: Pick<Node, "id">, size: number, more = ""): string {
  const query = [more, renewed.has(n.id) ? "new" : ""].filter(Boolean).join("&");
  return `/e2e/t/${n.id}/${size > 256 ? 1024 : 256}${query && `?${query}`}`;
}
