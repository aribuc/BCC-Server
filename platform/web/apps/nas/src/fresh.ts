/**
 * Keeps an open page usable after a server release. Parts that are loaded later (Fotos, Kalender, …) have new names then, the old ones
 * are gone. In a browser one would reload the page; an app on the home screen has no button for that and stays open for days.
 */
import { isApp } from "@ui/app";
import { uploading } from "./uploads";

const LAST = "bcc-neu-geladen";
const CHECK_MS = 60_000;

/** Would a reload lose something or disturb? */
const busy = () => uploading() || !!document.querySelector(".overlay, .pviewer, .editor, .mem-show, .selbar, .cal-float")
  || !!(document.activeElement as HTMLInputElement | null)?.value;

const scriptOf = (html: string) => /<script[^>]*\stype="module"[^>]*\ssrc="([^"]+)"/.exec(html)?.[1];
/** `html` = the page as the server has it now, `mine` = the script this page runs with. */
export const isNewer = (html: string, mine: string | null | undefined) => { const now = scriptOf(html); return !!now && !!mine && now !== mine; };

export function keepFresh(): void {
  // a part of the old version is gone (or the server is off, then the page "nicht erreichbar" takes over)
  window.addEventListener("vite:preloadError", (e) => {
    const last = Number(sessionStorage.getItem(LAST) ?? 0);
    if (busy() || Date.now() - last < 20_000) return;        // not in a loop, and never while something is open
    sessionStorage.setItem(LAST, String(Date.now()));
    e.preventDefault();
    location.reload();
  });
  if (!isApp()) return;
  let checked = Date.now();
  document.addEventListener("visibilitychange", async () => {
    if (document.visibilityState !== "visible" || Date.now() - checked < CHECK_MS) return;
    checked = Date.now();
    try {
      const html = await (await fetch("/", { cache: "no-store" })).text();
      const mine = document.querySelector('script[type="module"][src]')?.getAttribute("src");
      if (isNewer(html, mine) && !busy()) location.reload();
    } catch { /* server off: nothing to do */ }
  });
}
