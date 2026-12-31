/**
 * Scroll memory of the photo pages: "back" lands where one was, also after closing a photo or an album. The browser's own
 * memory does not fit, because the grid moves along under the open photo.
 */
import { useLayoutEffect, useRef } from "react";
import { useLocation, useNavigationType } from "react-router-dom";

const KEY = "bcc-fotos-scroll";
let where = new Map<string, number>();
try { where = new Map(JSON.parse(sessionStorage.getItem(KEY) ?? "[]") as [string, number][]); } catch { /* starts empty */ }
let next = 0;
/** Where the page that is just being built should start; valid once. */
export function takeScroll(): number { const y = next; next = 0; return y; }

export function useScrollMemory() {
  const loc = useLocation(), type = useNavigationType(), path = loc.pathname + loc.search;
  const last = useRef({ path: "", key: "" });
  // decided while drawing: the grid of the new page asks before this component's effects run
  if (last.current.path !== path) next = type === "POP" ? where.get(loc.key) ?? 0 : 0;
  useLayoutEffect(() => {
    const before = last.current;
    last.current = { path, key: loc.key };
    if (before.path === path) { where.set(loc.key, window.scrollY); return; }      // only a photo was opened or closed
    if (type !== "REPLACE" || before.path) window.scrollTo(0, next);
  }, [path, loc.key, type]);
  useLayoutEffect(() => {
    const old = history.scrollRestoration;
    history.scrollRestoration = "manual";
    const on = () => { where.set(last.current.key, Math.round(window.scrollY)); };
    const keep = () => { try { sessionStorage.setItem(KEY, JSON.stringify([...where].slice(-60))); } catch { /* full */ } };
    window.addEventListener("scroll", on, { passive: true });
    window.addEventListener("pagehide", keep);
    return () => { history.scrollRestoration = old; window.removeEventListener("scroll", on); window.removeEventListener("pagehide", keep); };
  }, []);
}
