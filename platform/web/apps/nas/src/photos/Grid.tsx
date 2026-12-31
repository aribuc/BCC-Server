/**
 * The photo grid of every page: rows with the real proportions (squares on phones), headings per day, month or year,
 * selection, keyboard, time scale and the viewer. Only the rows in view are in the page; their places come from layout.ts.
 */
import { Suspense, lazy, memo, useCallback, useEffect, useId, useLayoutEffect, useMemo, useRef, useState } from "react";
import type { KeyboardEvent as ReactKey, MouseEvent as ReactMouse, ReactNode } from "react";
import { flushSync } from "react-dom";
import { useLocation, useNavigate } from "react-router-dom";
import { Archive, ArchiveRestore, Check, CheckCircle2, ClipboardPaste, Download, Film, Heart, Image as ImageIcon, LayoutGrid, Lock, MoreVertical, RotateCcw, Share2, Trash2, X, ZoomIn, ZoomOut } from "lucide-react";
import { Button, Dialog, usePresence, useToast } from "@ui/components";
import { GLIDE, onFold } from "@ui/fold";
import { hex } from "@ui/photoColor";
import * as d from "./data";
import { ZOOM, pasteFor, pasteTargets, zoomStep, type Photo } from "./gallery";
import { arrange, groupTitle, topNames, type Arranged, type GroupKind } from "./groups";
import { firstIndex, groupsIn, layoutGrid, rowOf, rowsIn, step, type GridLayout, type GridShape, type Move } from "./layout";
import { calm, canCollage, clock, count, download, fullDate, useMedia } from "./media";
import { onShape, pausePreviews, preload, showPreview, wantsSharp } from "./previews";
import { hasRatio, ratioOf } from "./ratio";
import { placeOf, usePlaces } from "./geo";
import { takeScroll } from "./scroll";
import { Scrubber } from "./Scrubber";
import { saveCollage, saveEdits } from "./editor/save";
import { useCopiedEdit } from "./editor/clip";
import ShareSheet from "./ShareSheet";
import { Viewer } from "./Viewer";

const CollageEditor = lazy(() => import("./editor/CollageEditor"));

/** row height per zoom step on a page of about 1400 px (wider pages get a little more) */
const ROWS = [360, 270, 200, 136, 84];
const ZOOM_KEY = "photos.zoom";
function loadZoom(): number {
  const v = Number(localStorage.getItem(ZOOM_KEY) ?? 2);
  return Number.isInteger(v) && v >= 0 && v < ZOOM.length ? v : 2;
}

export interface GridProps {
  items: Photo[]; reload: () => void; empty: ReactNode;
  /** no headings, no zoom, no time scale (albums, suggestions) */
  flat?: boolean;
  lockable?: boolean; onKeep?: (ps: Photo[]) => Promise<void>;
  /** id of the shared album shown: only download and "Aus Album entfernen" */
  shared?: string;
  /** heading of the page, with the zoom buttons on its right */
  title?: ReactNode; note?: ReactNode; actions?: ReactNode;
  by?: "when" | "added";
  /** between the heading and the photos (cards of the start page) */
  before?: ReactNode;
  /** the photos lie in the trash: only these two actions */
  bin?: Bin;
}
export interface Bin { restore: (ps: Photo[]) => Promise<void>; purge: (ps: Photo[]) => void }

/** Only one grid of a page has a selection (Aufräumen shows several). */
let clearOther: (() => void) | null = null;

export function Grid({ items, reload, empty, flat, lockable, onKeep, shared, title, note, actions, by = "when", before, bin }: GridProps) {
  const nav = useNavigate(), loc = useLocation(), id = useId();
  const [box, setBox] = useState<HTMLDivElement | null>(null);
  const [width, setWidth] = useState(0);
  const phone = useMedia("(max-width: 600px)");
  const [zoom, setZoom] = useState(loadZoom);
  usePlaces(items);
  const kind: GroupKind = flat ? "none" : zoom === 4 ? "year" : zoom === 3 || (phone && zoom === 2) ? "month" : "day";
  const list = useMemo(() => arrange(items, kind, by), [items, kind, by]);
  const { order, from } = list;

  // ------------------------------------------------------------ places of all photos
  /** the sidebar folds: the page keeps the places it has taken at the beginning */
  const folding = useRef(false);
  useLayoutEffect(() => {
    if (!box) return;
    const on = () => { if (!folding.current) setWidth(box.clientWidth); };
    on();
    const ro = new ResizeObserver(on);
    ro.observe(box);
    return () => ro.disconnect();
  }, [box]);
  const shape = useMemo<GridShape>(() => {
    const z = flat ? 2 : zoom;
    return { width, row: ROWS[z] * Math.min(1.25, Math.max(0.85, 0.9 + (width - 900) / 5000)), gap: phone ? 2 : z >= 3 ? 3 : 4,
      head: kind === "none" ? 0 : kind === "day" ? 44 : 58, below: kind === "day" ? 14 : 22, between: 22, least: 150, cols: phone ? ZOOM[z].cols : undefined };
  }, [width, zoom, phone, kind, flat]);

  // the shapes of the first photos should be known before the first drawing (previews of a first visit)
  const [ready, setReady] = useState(false);
  useEffect(() => {
    if (ready || !order.length) return;
    const first = phone ? [] : order.slice(0, 40).filter((p) => !hasRatio(p));
    if (!first.length) { setReady(true); return; }
    let alive = true;
    preload(first, 900).then(() => alive && setReady(true));
    return () => { alive = false; };
  }, [ready, order, phone]);

  /** shapes in use of photos without a stored size: they stay as they are until the photo is out of view */
  const used = useRef(new Map<string, number>());
  const [turn, setTurn] = useState<{ list?: Arranged; hold?: { a: number; b: number } }>({});
  const scrolled = useRef(0);
  const layout = useMemo(() => {
    if (!width || !ready) return null;
    // read before the page changes: when it gets shorter the browser moves it up by itself
    scrolled.current = window.scrollY;
    const ratios = new Float32Array(order.length);
    for (let i = 0; i < order.length; i++) {
      const p = order[i];
      if (p.w && p.h) { ratios[i] = p.w / p.h; continue; }
      let r = used.current.get(p.id);
      if (r === undefined) used.current.set(p.id, (r = ratioOf(p)));
      ratios[i] = r;
    }
    return layoutGrid(ratios, from, shape, turn.list === list ? turn.hold : undefined);
  }, [list, shape, width, ready, turn]);   // eslint-disable-line react-hooks/exhaustive-deps

  // ------------------------------------------------------------ the part in view
  const [win, setWin] = useState({ top: 0, bottom: 1400 });
  const view = useRef({ top: 0, height: 900 });
  const now = useRef({ layout: null as GridLayout | null, list });
  const look = useCallback(() => {
    if (!box) return;
    const top = -box.getBoundingClientRect().top, height = window.innerHeight;
    view.current = { top, height };
    setWin((w) => (w.top <= Math.max(0, top - 300) && w.bottom >= top + height + 300 && w.bottom - w.top < height * 5 ? w
      : { top: top - 900, bottom: top + height + 1100 }));
  }, [box]);

  const news = useRef(false);
  /** Uses newly learned shapes for everything out of view; the rows in view keep their place. */
  const settle = useCallback(() => {
    const { layout: l, list: li } = now.current, v = view.current;
    if (!news.current || !l || phone || !l.gy.length || folding.current) return;
    news.current = false;
    const [a, b] = groupsIn(l, v.top, v.top + v.height);
    const lo = a < b ? l.photoOfRow[l.rowOfGroup[a]] : -1;
    const hi = a < b ? l.photoOfRow[Math.min(rowsIn(l, b - 1, v.top, v.top + v.height)[1] + 1, l.rowOfGroup[b])] : -1;
    let some = false;
    li.order.forEach((p, i) => {
      if (p.w && p.h) return;
      const old = used.current.get(p.id) ?? 1, r = ratioOf(p);
      if (Math.abs(r / old - 1) < 0.02) return;
      if (i >= lo && i < hi) news.current = true; else { used.current.set(p.id, r); some = true; }
    });
    if (some) setTurn({ list: li, hold: a < b ? { a, b: b - 1 } : undefined });
  }, [phone]);

  useEffect(() => {
    if (!box) return;
    let frame = 0, y = window.scrollY, at = performance.now(), quiet: ReturnType<typeof setTimeout> | undefined;
    const rest = () => { pausePreviews(false); settle(); };
    const on = () => {
      const t = performance.now(), speed = Math.abs(window.scrollY - y) / Math.max(1, t - at);
      y = window.scrollY; at = t;
      if (speed > 6) pausePreviews(true);
      clearTimeout(quiet); quiet = setTimeout(rest, 130);
      if (!frame) frame = requestAnimationFrame(() => { frame = 0; look(); });
    };
    look();
    window.addEventListener("scroll", on, { passive: true });
    window.addEventListener("resize", on);
    const off = onShape(() => { news.current = true; clearTimeout(quiet); quiet = setTimeout(rest, 220); });
    return () => { window.removeEventListener("scroll", on); window.removeEventListener("resize", on); off(); cancelAnimationFrame(frame); clearTimeout(quiet); pausePreviews(false); };
  }, [box, look, settle]);

  /** what is seen in the moment before the sidebar folds: tiles (by number) and headings (by day), half way too; and where the box begins */
  const seen = useRef<{ tiles: Map<number, DOMRect>; heads: Map<number, DOMRect>; left: number; top: number } | null>(null);
  const glides = useRef<Animation[]>([]);
  useEffect(() => {
    if (!box) return;
    const off = onFold({
      before() {
        const at = box.getBoundingClientRect(), by = (sel: string, key: string) => new Map([...box.querySelectorAll<HTMLElement>(sel)]
          .map((el) => [Number(el.closest<HTMLElement>(`[data-${key}]`)!.dataset[key]), el.getBoundingClientRect()] as const));
        seen.current = { tiles: by(".ptile[data-i]", "i"), heads: by(".pday[data-g] > .pday-head", "g"), left: at.left, top: at.top + window.scrollY };
      },
      after() {
        glides.current.forEach((a) => a.cancel());
        folding.current = true;
        setWidth(box.clientWidth);
      },
      done() { folding.current = false; seen.current = null; setWidth(box.clientWidth); settle(); },
    });
    return () => { off(); folding.current = false; };
  }, [box, settle]);

  // a new layout (zoom, window size, photos added or gone, better shapes): what was in view stays in view
  const pointer = useRef<number | null>(null);
  useLayoutEffect(() => {
    const old = now.current.layout, oldList = now.current.list;
    now.current = { layout, list };
    if (!layout || !box) return;
    if (!old) { const y = takeScroll(); if (y) window.scrollTo(0, y); look(); return; }
    const v = view.current, same = oldList === list, line = pointer.current ?? (same && turn.list === list ? 90 : v.height / 2);
    pointer.current = null;
    const topBefore = v.top;
    if (v.top > 60 && old.rowY.length) {
      const r = Math.min(old.rowY.length - 1, firstIndex(old.rowY.length, (k) => old.rowY[k] + old.rowH[k] > v.top + line));
      let i = old.photoOfRow[r];
      if (oldList.order !== order) {
        const at = new Map(order.map((p, k) => [p.id, k]));
        while (i < oldList.order.length && !at.has(oldList.order[i].id)) i++;
        i = i < oldList.order.length ? at.get(oldList.order[i].id)! : order.length - 1;
      }
      let dy = layout.rowY[rowOf(layout, i)] - old.rowY[r];
      // cards above the photos can need fewer rows now
      if (seen.current) dy += box.getBoundingClientRect().top + window.scrollY - seen.current.top;
      if (Math.abs(dy) >= 1) window.scrollTo(0, scrolled.current + dy);
    }
    look();
    // after the tiles that now come into view have been drawn, too (look() above), and before the page is shown
    const was = seen.current;
    if (same && was) { seen.current = null; queueMicrotask(() => { glides.current = glide(box, was, old, topBefore, layout); }); }
  }, [layout]);   // eslint-disable-line react-hooks/exhaustive-deps

  // ------------------------------------------------------------ zoom
  const zoomBy = useCallback((dz: number, y?: number) => {
    pointer.current = y ?? null;
    setZoom((v) => { const n = zoomStep(v, dz); localStorage.setItem(ZOOM_KEY, String(n)); return n; });
  }, []);
  useEffect(() => {
    // Ctrl + mouse wheel / pinch on the touchpad: one step per gesture burst (only the big grids, a page may have several flat ones)
    if (flat) return;
    let last = 0;
    const on = (e: WheelEvent) => {
      if (!e.ctrlKey || document.querySelector(".pviewer, .overlay")) return;
      e.preventDefault();
      if (e.timeStamp - last < 180) return;
      last = e.timeStamp;
      zoomBy(e.deltaY > 0 ? 1 : -1, e.clientY);
    };
    window.addEventListener("wheel", on, { passive: false });
    return () => window.removeEventListener("wheel", on);
  }, [zoomBy, flat]);

  // ------------------------------------------------------------ selection
  const [sel, setSel] = useState<Set<string>>(new Set());
  const [pick, setPick] = useState(false);                  // selecting although nothing is chosen yet (button on phones)
  const picking = sel.size > 0 || pick;
  const anchor = useRef(-1);
  const clear = useCallback(() => { setSel(new Set()); setPick(false); anchor.current = -1; }, []);
  useEffect(() => { setSel((s) => { if (!s.size) return s; const n = order.filter((p) => s.has(p.id)); return n.length === s.size ? s : new Set(n.map((p) => p.id)); }); }, [order]);
  useEffect(() => {
    if (!picking) return;
    if (clearOther !== clear) clearOther?.();
    clearOther = clear;
    return () => { if (clearOther === clear) clearOther = null; };
  }, [picking, clear]);

  // ------------------------------------------------------------ viewer: the open photo is part of the history, so "back" closes it
  const state = loc.state as { foto?: string; in?: string } | null;
  const wanted = state?.in === id ? state.foto : undefined;
  const lastOpen = useRef(-1), base = useRef("");
  const found = useMemo(() => (wanted === undefined ? -1 : order.findIndex((p) => p.id === wanted)), [wanted, order]);
  // gone from the list: its edited version or its restored original follows; if there is none (deleted, archived), the next one takes its place
  const heir = useMemo(() => (wanted === undefined || found >= 0 || !base.current ? -1 : order.findIndex((p) => (p.orig ?? p.id) === base.current)), [wanted, found, order]);
  const open = wanted === undefined ? -1 : found >= 0 ? found : heir >= 0 ? heir : lastOpen.current >= 0 ? Math.min(lastOpen.current, order.length - 1) : -1;
  if (wanted === undefined) { lastOpen.current = -1; base.current = ""; }
  else if (open >= 0) { lastOpen.current = open; base.current = order[open].orig ?? order[open].id; }
  const here = loc.pathname + loc.search;
  const showAt = useCallback((i: number, first?: boolean) => {
    const p = now.current.list.order[i];
    if (p) nav(here, { state: { foto: p.id, in: id }, replace: !first });
  }, [nav, here, id]);
  useEffect(() => { if (wanted !== undefined && found < 0 && open >= 0) showAt(open); }, [wanted, found, open, showAt]);

  /** Scrolls only as far as needed to see photo i. */
  const reveal = useCallback((i: number, middle?: boolean) => {
    const l = now.current.layout;
    if (!l || !box || i < 0 || i >= l.x.length) return;
    const r = rowOf(l, i), top = box.getBoundingClientRect().top + l.rowY[r], h = l.rowH[r], bar = 76;
    if (top >= bar && top + h <= window.innerHeight - 12) return;
    window.scrollBy(0, middle ? top - (window.innerHeight - h) / 2 : top < bar ? top - bar - l.head : top + h - window.innerHeight + 24);
    look();
  }, [box, look]);
  // the page behind follows when one stays at a photo: drawing tiles nobody sees would make the gliding stutter
  const behind = useRef(-1);
  useEffect(() => {
    if (open < 0) { if (behind.current >= 0) reveal(behind.current, true); behind.current = -1; return; }
    behind.current = open;
    const t = setTimeout(() => { behind.current = -1; reveal(open, true); }, 450);
    return () => clearTimeout(t);
  }, [open, reveal]);
  const close = useCallback(() => {
    const doc = document as Document & { startViewTransition?: (cb: () => Promise<unknown>) => Transition };
    const i = lastOpen.current;
    if (behind.current >= 0) { behind.current = -1; flushSync(() => reveal(i, true)); }
    if (!doc.startViewTransition || calm() || i < 0) { nav(-1); return; }
    document.querySelector(".pviewer")?.classList.add("leaving");      // a video flies as its preview
    let img: HTMLImageElement | null = null;
    const t = doc.startViewTransition(async () => {
      nav(-1);
      for (let k = 0; k < 40 && document.querySelector(".pviewer-pic"); k++) await new Promise((ok) => setTimeout(ok, 10));
      img = box?.querySelector<HTMLImageElement>(`[data-i="${i}"] img`) ?? null;
      if (img) img.style.viewTransitionName = "photo-open";
    });
    t.ready.catch(() => {});
    t.finished.finally(() => { if (img) img.style.viewTransitionName = ""; });
  }, [nav, box, reveal]);

  // ------------------------------------------------------------ what the tiles call (one object that never changes, so tiles are not drawn again)
  const [cursor, setCursor] = useState(0);
  const focus = useRef(false);
  const live = useRef({ picking, sel });
  live.current = { picking, sel };
  const on = useMemo<TileActions>(() => {
    const toggle = (i: number, range: boolean) => setSel((s) => {
      const o = now.current.list.order, n = new Set(s);
      if (range && anchor.current >= 0) {
        for (let k = Math.min(anchor.current, i); k <= Math.max(anchor.current, i); k++) if (o[k]) n.add(o[k].id);
      } else if (n.has(o[i].id)) n.delete(o[i].id); else n.add(o[i].id);
      anchor.current = i;
      return n;
    });
    return {
      toggle,
      click(i, e) {
        setCursor(i);
        if (live.current.picking || e.ctrlKey || e.metaKey || e.shiftKey) { toggle(i, e.shiftKey); return; }
        fly(e.currentTarget.querySelector("img"), () => showAt(i, true));
      },
    };
  }, [showAt]);
  const keys = (e: ReactKey<HTMLDivElement>) => {
    const move = ({ ArrowLeft: "left", ArrowRight: "right", ArrowUp: "up", ArrowDown: "down", Home: "first", End: "last" } as Record<string, Move>)[e.key];
    const tile = (e.target as HTMLElement).closest<HTMLElement>("[data-i]");
    if (!layout || !tile || e.ctrlKey || e.altKey || e.metaKey) return;
    const i = Number(tile.dataset.i);
    if (e.key === " " || e.key === "x") { e.preventDefault(); on.toggle(i, e.shiftKey); return; }
    if (!move) return;
    e.preventDefault();
    const n = step(layout, i, move);
    if (e.shiftKey && n !== i) { if (anchor.current < 0) anchor.current = i; const a = anchor.current; on.toggle(n, true); anchor.current = a; }
    focus.current = true;
    setCursor(n); reveal(n);
  };
  // closing the viewer gives the keyboard back to the photo that was open
  const was = useRef(-1);
  useEffect(() => {
    if (open >= 0) { was.current = open; return; }
    if (was.current >= 0 && (!document.activeElement || document.activeElement === document.body)) { focus.current = true; setCursor(was.current); }
    was.current = -1;
  }, [open]);
  useEffect(() => {
    if (!focus.current) return;
    const el = box?.querySelector<HTMLElement>(`[data-i="${cursor}"] .ptile-open`);
    if (el) { focus.current = false; el.focus({ preventScroll: true }); }
  });
  useEffect(() => {
    if (!picking || open >= 0) return;
    const esc = (e: KeyboardEvent) => { if (e.key === "Escape" && !document.querySelector(".overlay, .editor, .menu")) clear(); };
    window.addEventListener("keydown", esc);
    return () => window.removeEventListener("keydown", esc);
  }, [picking, open, clear]);

  const head = (title || !flat) && (
    <div className={`phead ${title ? "" : "bare"}`}>
      {title && <div className="grow"><h1>{title}</h1>{note && <p>{note}</p>}</div>}
      <div className="phead-tools">
        {!!items.length && <Button variant="ghost" className="pick-btn" icon={<CheckCircle2 size={19} />} aria-label="Auswählen" title="Auswählen" onClick={() => (picking ? clear() : setPick(true))} />}
        {!flat && !!items.length && <span className="pzoom">
          <Button variant="ghost" icon={<ZoomOut size={18} />} aria-label="Kleiner" title="Kleiner (Strg + Mausrad)" disabled={zoom === ZOOM.length - 1} onClick={() => zoomBy(1)} />
          <Button variant="ghost" icon={<ZoomIn size={18} />} aria-label="Größer" title="Größer (Strg + Mausrad)" disabled={zoom === 0} onClick={() => zoomBy(-1)} />
        </span>}
        {actions}
      </div>
    </div>
  );
  if (!items.length) return <>{head}{before}{empty}</>;

  const parts: ReactNode[] = [];
  if (layout) {
    const today = new Date(), [a, b] = groupsIn(layout, win.top, win.bottom);
    const rows = Array.from({ length: b - a }, (_, k) => rowsIn(layout, a + k, win.top, win.bottom));
    const lo = b > a ? layout.photoOfRow[rows[0][0]] : 0, hi = b > a ? layout.photoOfRow[rows[b - a - 1][1]] : 0;
    const stop = cursor >= lo && cursor < hi ? cursor : lo;
    rows.forEach(([r0, r1], k) => {
      const g = a + k, i0 = from[g], i1 = from[g + 1];
      const tiles: ReactNode[] = [];
      for (let r = r0; r < r1; r++) for (let i = layout.photoOfRow[r]; i < layout.photoOfRow[r + 1]; i++) {
        const p = order[i];
        tiles.push(<Tile key={p.id} p={p} i={i} left={layout.x[i] - layout.gx[g]} top={layout.rowY[r] - layout.gy[g]} w={layout.w[i]} h={layout.rowH[r]}
          sel={sel.has(p.id)} picking={picking} stop={i === stop} on={on} />);
      }
      let all = sel.size >= i1 - i0;
      for (let i = i0; all && i < i1; i++) all = sel.has(order[i].id);
      const name = groupTitle(kind, order[i0][by], today);
      const where = kind === "day" ? topNames(order.slice(i0, i1).map(placeOf)).filter((x) => x !== title).join(", ") : "";
      parts.push(
        <section key={list.keys[g]} data-g={g} className={`pday ${kind}`} style={{ left: layout.gx[g], top: layout.gy[g], width: layout.gw[g], height: layout.gh[g] }} aria-label={name || undefined}>
          {layout.head > 0 && (
            <div className={`pday-head ${all ? "all" : ""}`} style={{ height: layout.head, lineHeight: `${layout.head - 6}px` }}>
              <button className="pday-check" aria-pressed={all} aria-label={`${name}: alle ${all ? "abwählen" : "auswählen"}`}
                onClick={() => setSel((s) => { const n = new Set(s); for (let i = i0; i < i1; i++) if (all) n.delete(order[i].id); else n.add(order[i].id); return n; })}><Check size={15} strokeWidth={3} /></button>
              <h3>{name}</h3>
              {where && <span className="pday-where">{where}</span>}
              {kind !== "day" && <span className="pday-where">{count(i1 - i0, "Element", "Elemente")}</span>}
            </div>
          )}
          {tiles}
        </section>);
    });
  }
  const chosen = sel.size ? order.filter((p) => sel.has(p.id)) : [];
  return (
    <>
      {head}
      {before}
      {picking && <SelBar chosen={chosen} clear={clear} reload={reload} lockable={lockable} onKeep={onKeep} shared={shared} bin={bin} />}
      <div ref={setBox} className={`pflow ${picking ? "picking" : ""} ${shape.cols ? "cols" : ""} ${!flat && by === "when" ? "scaled" : ""}`} style={{ height: layout ? layout.height : "70vh" }} role="group" aria-label="Fotos" onKeyDown={keys}>
        {parts}
      </div>
      {!flat && by === "when" && layout && box && <Scrubber layout={layout} list={list} box={box} />}
      {open >= 0 && order[open] && <Viewer list={order} index={open} onIndex={showAt} onClose={close} reload={reload} shared={shared} bin={bin} />}
    </>
  );
}

/** The sidebar folds: tiles and headings in view are shown where they were and glide to their new places. */
function glide(box: HTMLElement, was: { tiles: Map<number, DOMRect>; heads: Map<number, DOMRect>; left: number }, old: GridLayout, oldTop: number, next: GridLayout): Animation[] {
  const high = window.innerHeight, top = -box.getBoundingClientRect().top, out: Animation[] = [];
  const go = (el: Element, r: DOMRect | undefined, ox: number, a: number, ow: number, ah: number, x: number, b: number, w: number, h: number) => {
    if (r) { ox = r.left - was.left; a = r.top; ow = r.width; ah = r.height; }
    if ((a + ah < 0 || a > high) && (b + h < 0 || b > high)) return;
    out.push(el.animate([{ transformOrigin: "0 0", transform: `translate(${ox - x}px, ${a - b}px)${w ? ` scale(${ow / w}, ${ah / h})` : ""}` }, { transformOrigin: "0 0", transform: "none" }], GLIDE));
  };
  box.querySelectorAll<HTMLElement>(".ptile[data-i]").forEach((el) => {
    const i = Number(el.dataset.i), a = rowOf(old, i), b = rowOf(next, i);
    go(el, was.tiles.get(i), old.x[i], old.rowY[a] - oldTop, old.w[i], old.rowH[a], next.x[i], next.rowY[b] - top, next.w[i], next.rowH[b]);
  });
  box.querySelectorAll<HTMLElement>(".pday[data-g] > .pday-head").forEach((el) => {
    const g = Number((el.parentElement as HTMLElement).dataset.g);
    go(el, was.heads.get(g), old.gx[g], old.gy[g] - oldTop, 0, old.head, next.gx[g], next.gy[g] - top, 0, next.head);
  });
  return out;
}

// ------------------------------------------------------------ one photo
interface TileActions { toggle: (i: number, range: boolean) => void; click: (i: number, e: ReactMouse<HTMLElement>) => void }
interface TileProps { p: Photo; i: number; left: number; top: number; w: number; h: number; sel: boolean; picking: boolean; stop: boolean; on: TileActions }

const Tile = memo(function Tile({ p, i, left, top, w, h, sel, picking, stop, on }: TileProps) {
  const img = useRef<HTMLImageElement>(null);
  const sharp = wantsSharp(w, h);
  useEffect(() => (img.current ? showPreview(img.current, p, sharp) : undefined), [p.id, sharp]);   // eslint-disable-line react-hooks/exhaustive-deps
  const press = useRef<ReturnType<typeof setTimeout>>(), held = useRef(false);
  const col = d.colorOf(p);
  return (
    <div className={`ptile ${sel ? "sel" : ""}`} data-i={i}
      style={{ left, top, width: w, height: h, ["--tone" as string]: col !== undefined ? `color-mix(in srgb, ${hex(col)} 45%, var(--bg-high))` : undefined }}>
      <button className="ptile-open" tabIndex={stop ? 0 : -1} aria-label={`${p.name}, ${p.video ? "Video, " : ""}${fullDate(p.when)}`} aria-pressed={picking ? sel : undefined}
        onClick={(e) => { if (held.current) { held.current = false; return; } on.click(i, e); }}
        onContextMenu={(e) => { if (held.current) e.preventDefault(); }}
        onPointerDown={(e) => { held.current = false; if (e.pointerType === "touch" && !picking) press.current = setTimeout(() => { held.current = true; navigator.vibrate?.(15); on.toggle(i, false); }, 420); }}
        onPointerUp={() => clearTimeout(press.current)} onPointerCancel={() => clearTimeout(press.current)} onPointerMove={(e) => { if (Math.abs(e.movementX) + Math.abs(e.movementY) > 6) clearTimeout(press.current); }}>
        <span className="ptile-ph">{p.video ? <Film size={24} /> : <ImageIcon size={24} />}</span>
        <img ref={img} alt="" decoding="async" draggable={false} />
      </button>
      {p.video && <span className="ptile-badge">{p.dur ? clock(p.dur) : ""}<Film size={13} /></span>}
      {p.favorite && <Heart className="ptile-fav" size={15} fill="currentColor" aria-hidden />}
      <button className="ptile-check" tabIndex={-1} aria-label={sel ? "Abwählen" : "Auswählen"} onClick={(e) => on.toggle(i, e.shiftKey)}><Check size={16} strokeWidth={3} /></button>
    </div>
  );
});

/** `ready` fails when the browser gives up on the pictures (the window changes its size just now); the page has changed all the same. */
interface Transition { finished: Promise<unknown>; ready: Promise<unknown> }

/** Opens a photo; where the browser can, the tile's picture grows into the viewer (View Transitions). */
export function fly(img: HTMLImageElement | null, open: () => void) {
  const doc = document as Document & { startViewTransition?: (cb: () => Promise<unknown> | undefined) => Transition };
  if (!img || !doc.startViewTransition || calm()) { open(); return; }
  img.style.viewTransitionName = "photo-open";
  // the end picture is taken once the viewer's photo can be drawn (at most 300 ms), else it would fly into an empty box
  doc.startViewTransition(() => {
    img.style.viewTransitionName = "";
    flushSync(open);
    const big = document.querySelector<HTMLImageElement>(".pcell.now .pviewer-pic img");
    return big ? Promise.race([big.decode().catch(() => {}), new Promise((r) => setTimeout(r, 300))]) : undefined;
  }).ready.catch(() => {});
}

// ------------------------------------------------------------ bar for the chosen photos (in place of the top bar)
function SelBar({ chosen, clear, reload, lockable, onKeep, shared, bin }: { bin?: Bin;  chosen: Photo[]; clear: () => void; reload: () => void; lockable?: boolean; onKeep?: (ps: Photo[]) => Promise<void>; shared?: string }) {
  const toast = useToast();
  const [confirm, setConfirm] = useState(false);
  const [busy, setBusy] = useState(false);
  const clip = useCopiedEdit();
  const [pasteAsk, setPasteAsk] = useState(false);
  const [pasteStep, setPasteStep] = useState<string | null>(null);
  const [collage, setCollage] = useState<Photo[] | null>(null);
  const [sharing, setSharing] = useState<Photo[] | null>(null);
  const n = chosen.length;
  const act = async (fn: () => Promise<unknown>, ok: string) => {
    setBusy(true);
    try { await fn(); toast("ok", ok); setConfirm(false); clear(); reload(); } catch (e) { toast("bad", (e as Error).message); } finally { setBusy(false); }
  };
  const targets = clip ? pasteTargets(chosen, d.ownSpace()) : [];
  const skipped = n - targets.length;
  // collage: 2..9 photos (no videos), all from the locked folder or none
  const lockedN = chosen.filter((p) => p.space.startsWith("locked:")).length;
  const collageOk = n >= 2 && n <= 9 && chosen.every(canCollage) && (lockedN === 0 || lockedN === n);
  const paste = async (mode: "replace" | "copy") => {
    if (!clip) return;
    setBusy(true);
    setPasteStep(`0 von ${targets.length} gespeichert`);
    try {
      const res = await saveEdits(targets.map((p) => ({ photo: p, recipe: pasteFor(p, clip) })), mode, (k, all) => setPasteStep(`${k} von ${all} gespeichert`));
      if (res.ok) toast("ok", `${count(res.ok)} bearbeitet.`);
      if (res.failed.length) toast("bad", `Nicht gespeichert (${res.failed.length}): ${res.failed.join(", ")}`);
      setPasteAsk(false); clear(); reload();
    } finally { setBusy(false); setPasteStep(null); }
  };
  useEffect(() => {
    if (shared || bin || !n) return;
    const del = (e: KeyboardEvent) => { if (e.key === "Delete" && !document.querySelector(".overlay, .pviewer, .editor")) setConfirm(true); };
    window.addEventListener("keydown", del);
    return () => window.removeEventListener("keydown", del);
  }, [shared, bin, n]);
  const un = n > 0 && chosen.every((p) => p.archived);
  const items: MenuItem[] = !n ? [] : bin ? [
    { icon: <RotateCcw size={19} />, label: "Wiederherstellen", main: true, on: () => { setBusy(true); bin.restore(chosen).then(clear).finally(() => setBusy(false)); } },
    { icon: <Trash2 size={19} />, label: "Endgültig löschen", danger: true, main: true, on: () => bin.purge(chosen) },
  ] : shared ? [
    { icon: <Download size={19} />, label: "Herunterladen", on: () => download(...chosen), hide: n > 20, main: true },
    { icon: <Trash2 size={19} />, label: "Aus Album entfernen", danger: true, main: true, hide: !chosen.every((p) => d.canRemoveShared(p, shared)),
      on: () => act(() => d.removeEntries(chosen.map((p) => p.id)), `${n} aus dem Album entfernt.`) },
  ] : [
    { icon: <Share2 size={19} />, label: "Teilen", main: true, hide: !chosen.some(d.shareable), on: () => setSharing(chosen.filter(d.shareable)) },
    { icon: <CheckCircle2 size={19} />, label: "Behalten", main: true, hide: !onKeep, on: () => act(() => onKeep!(chosen), `${n} behalten – kommt nicht mehr als Vorschlag.`) },
    { icon: <Heart size={19} />, label: "Favorit", main: true, on: () => act(async () => { const v = chosen.some((p) => !p.favorite); for (const p of chosen) await d.setFavorite(p, v); }, "Favoriten geändert.") },
    { icon: un ? <ArchiveRestore size={19} /> : <Archive size={19} />, label: un ? "Aus Archiv" : "Archivieren", main: true, hide: lockedN > 0,
      on: () => act(async () => { for (const p of chosen) await d.setArchived(p, !un); }, un ? "Aus dem Archiv geholt." : `${n} archiviert.`) },
    { icon: <Trash2 size={19} />, label: "In den Papierkorb", danger: true, main: true, on: () => setConfirm(true) },
    { icon: <Download size={18} />, label: "Herunterladen", hide: n > 20, on: () => download(...chosen) },
    { icon: <LayoutGrid size={18} />, label: "Collage", hide: !collageOk, on: () => setCollage(chosen) },
    { icon: <ClipboardPaste size={18} />, label: "Bearbeitung einfügen", hide: !targets.length, on: () => setPasteAsk(true) },
    { icon: <Lock size={18} />, label: "In gesperrten Ordner", hide: !lockable || !chosen.every((p) => p.space === d.ownSpace()),
      on: () => act(() => d.moveToLocked(chosen.map((p) => p.id)), `${n} in den gesperrten Ordner verschoben.`) },
  ];
  const shown = items.filter((x) => !x.hide), more = shown.filter((x) => !x.main);
  return (
    <>
      <div className="selbar" role="toolbar" aria-label="Auswahl">
        <Button variant="ghost" icon={<X size={20} />} aria-label="Auswahl aufheben" title="Auswahl aufheben (Esc)" onClick={clear} />
        <span className="sel-count grow" aria-live="polite">{n ? `${n.toLocaleString("de-DE")} ausgewählt` : "Tippe Fotos an"}</span>
        {shown.filter((x) => x.main).map((x) => <Button key={x.label} variant="ghost" className={x.danger ? "danger-text" : ""} icon={x.icon} aria-label={x.label} title={x.label} disabled={busy} onClick={x.on}><span className="sel-label">{x.label}</span></Button>)}
        {more.length > 0 && <MoreMenu items={more} label="Weitere Aktionen" />}
      </div>
      {collage && <Suspense fallback={null}><CollageEditor photos={collage} save={(j) => saveCollage(collage, j)}
        onDone={(saved) => { setCollage(null); if (saved) { clear(); reload(); } }} /></Suspense>}
      {sharing && <ShareSheet photos={sharing} onDone={(ok) => { setSharing(null); if (ok) clear(); }} />}
      <Dialog open={confirm} onClose={() => !busy && setConfirm(false)} title="In den Papierkorb?"
        footer={<>
          <Button onClick={() => setConfirm(false)} disabled={busy}>Abbrechen</Button>
          <Button variant="danger" loading={busy} onClick={() => act(() => d.toTrash(chosen.map((p) => p.id)), `${n} in den Papierkorb gelegt.`)}>{n} in den Papierkorb</Button>
        </>}>
        <p className="muted" style={{ margin: 0 }}>{n} {n === 1 ? "Foto/Video kommt" : "Fotos/Videos kommen"} in den Papierkorb und {n === 1 ? "kann" : "können"} dort 30 Tage lang wiederhergestellt werden.</p>
      </Dialog>
      <Dialog open={pasteAsk} onClose={() => !busy && setPasteAsk(false)} title="Bearbeitung einfügen"
        footer={<>
          <Button onClick={() => setPasteAsk(false)} disabled={busy}>Abbrechen</Button>
          <Button onClick={() => paste("copy")} disabled={busy}>Als Kopie</Button>
          <Button variant="primary" loading={busy} onClick={() => paste("replace")}>Ersetzen</Button>
        </>}>
        <p className="muted" style={{ margin: 0 }}>
          {pasteStep ?? <>Die kopierte Bearbeitung kommt auf {count(targets.length)}. Zuschnitt und Markierungen der Fotos bleiben.
            {" "}„Ersetzen“ behält die Originale, „Als Kopie“ legt neue Fotos an.
            {skipped > 0 && <> {skipped} {skipped === 1 ? "ausgewähltes Foto/Video lässt" : "ausgewählte Fotos/Videos lassen"} sich nicht bearbeiten und {skipped === 1 ? "bleibt" : "bleiben"} wie {skipped === 1 ? "es ist" : "sie sind"}.</>}</>}
        </p>
      </Dialog>
    </>
  );
}

// ------------------------------------------------------------ "⋮" with a few actions
export interface MenuItem { icon: ReactNode; label: string; on: () => void; danger?: boolean; hide?: boolean; main?: boolean }
export function MoreMenu({ items, label }: { items: MenuItem[]; label: string }) {
  const [open, setOpen] = useState(false);
  const ref = useRef<HTMLDivElement>(null);
  useEffect(() => {
    if (!open) return;
    const close = (e: MouseEvent) => { if (!ref.current?.contains(e.target as Node)) setOpen(false); };
    const esc = (e: KeyboardEvent) => { if (e.key === "Escape") { e.stopImmediatePropagation(); setOpen(false); } };
    document.addEventListener("mousedown", close);
    document.addEventListener("keydown", esc, true);
    return () => { document.removeEventListener("mousedown", close); document.removeEventListener("keydown", esc, true); };
  }, [open]);
  const menu = usePresence(open, 150);
  return (
    <div className="menu-wrap" ref={ref}>
      <button className="dots" aria-label={label} title={label} aria-expanded={open} onClick={() => setOpen((o) => !o)}><MoreVertical size={20} /></button>
      {menu.mounted && <div className={`menu card ${menu.closing ? "closing" : ""}`} role="menu">
        {items.map((i) => <button key={i.label} role="menuitem" className={i.danger ? "danger" : ""} onClick={() => { setOpen(false); i.on(); }}>{i.icon} {i.label}</button>)}
      </div>}
    </div>
  );
}
