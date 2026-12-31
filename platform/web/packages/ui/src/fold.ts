/**
 * Folding the sidebar away and back. The page gets its final width at once; what then stands elsewhere is shown where it was
 * and glides to its new place, together with the edge of the page. Laying out a grid anew in every frame would let its cards
 * jump from row to row.
 *
 * `data-glide="cards"`: the children of this grid glide. `data-glide="self"`: this element does, e.g. a title below a grid.
 * A page that knows its places itself (the photo grid) takes part with onFold().
 */
export const GLIDE = { duration: 320, easing: "cubic-bezier(.2, 0, 0, 1)" };

/** `before`: the old layout is still there. `after`: the final one is, for a moment, before anything is drawn. `done`: it stands still. */
interface Part { before: () => void; after: () => void; done: () => void }
const parts = new Set<Part>();
export function onFold(p: Part): () => void { parts.add(p); return () => { parts.delete(p); }; }

interface Place { x: number; y: number; w: number; h: number }
/** below the top bar */
const TOP = 64;
let places = new Map<Element, Place>();
let anchor: { el: Element; y: number } | null = null;
let running: Animation[] = [];
let frozen: HTMLElement[] = [];

/** The cards in view and some more around them. They stand in reading order. */
function near(grid: HTMLElement): Element[] {
  const c = grid.children, n = c.length;
  if (n <= 300) return [...c];
  const first = (is: (r: DOMRect) => boolean) => {
    let lo = 0, hi = n;
    while (lo < hi) { const m = (lo + hi) >> 1; if (is(c[m].getBoundingClientRect())) hi = m; else lo = m + 1; }
    return lo;
  };
  const high = window.innerHeight;
  return [...c].slice(Math.max(0, first((r) => r.bottom > 0) - 60), first((r) => r.top > high) + 60);
}
/** Sideways from the edge of the page, which moves by itself; up and down in the window. */
function measure(): Map<Element, Place> {
  const m = new Map<Element, Place>();
  document.querySelectorAll<HTMLElement>("[data-glide]").forEach((el) => {
    const self = el.dataset.glide === "self", left = (self ? el.parentElement! : el).getBoundingClientRect().left;
    for (const c of self ? [el] : near(el)) { const r = c.getBoundingClientRect(); m.set(c, { x: r.left - left, y: r.top, w: r.width, h: r.height }); }
  });
  return m;
}
const grids = () => [...document.querySelectorAll<HTMLElement>('[data-glide="cards"]')];
const free = () => { frozen.forEach((el) => { el.style.width = el.style.willChange = ""; }); frozen = []; };

export function foldBefore() {
  parts.forEach((p) => p.before());
  places = measure();
  // scrolled into a grid: its first card in view stays where it is
  anchor = null;
  for (const g of grids()) {
    const r = g.getBoundingClientRect();
    if (r.top >= TOP || r.bottom <= TOP) continue;
    const el = near(g).find((c) => places.get(c)!.y >= TOP);
    if (el) anchor = { el, y: places.get(el)!.y };
  }
}

export function foldAfter() {
  running.forEach((a) => a.cancel());
  running = [];
  free();
  parts.forEach((p) => p.after());
  if (anchor) window.scrollBy({ top: anchor.el.getBoundingClientRect().top - anchor.y, behavior: "instant" });
  const old = places, now = measure(), high = window.innerHeight;
  const widths = grids().map((el) => [el, el.getBoundingClientRect().width] as const);
  now.forEach((n, el) => {
    const o = old.get(el), seen = n.y < high && n.y + n.h > 0;
    if (!n.w || !n.h || (!seen && !(o && o.y < high && o.y + o.h > 0))) return;
    if (!o) { running.push(el.animate([{ opacity: 0 }, { opacity: 1 }], GLIDE)); return; }
    const dx = o.x - n.x, dy = o.y - n.y, flat = Math.abs(o.w - n.w) < 0.5 && Math.abs(o.h - n.h) < 0.5;
    if (flat && Math.abs(dx) < 0.5 && Math.abs(dy) < 0.5) return;
    // a title keeps its letters as they are, a card grows
    const size = el.matches('[data-glide="self"]') || flat ? "" : ` scale(${o.w / n.w}, ${o.h / n.h})`;
    running.push(el.animate([{ transformOrigin: "0 0", transform: `translate(${dx}px, ${dy}px)${size}` }, { transformOrigin: "0 0", transform: "none" }], GLIDE));
  });
  // the layout of the grids is final, only their place still moves: as one picture, however many cards there are
  widths.forEach(([el, w]) => { el.style.width = `${w}px`; el.style.willChange = "transform"; frozen.push(el); });
  places = new Map();
  anchor = null;
}

export function foldDone() {
  free();
  parts.forEach((p) => p.done());
}
