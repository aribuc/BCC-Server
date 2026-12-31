/**
 * Time scale at the right edge: years, a dot per month, and a small butterfly that shows where one is. Dragging or clicking
 * jumps there, a bubble names the month. On phones only the handle shows, and only while scrolling.
 */
import { useEffect, useMemo, useRef, useState } from "react";
import type { KeyboardEvent as ReactKey, PointerEvent as ReactPointer } from "react";
import { monthShort, monthTitle, type Arranged } from "./groups";
import { firstIndex, type GridLayout } from "./layout";
import { useMedia } from "./media";

const BAR = 76;       // the grid starts under the top bar

export function Scrubber({ layout, list, box }: { layout: GridLayout; list: Arranged; box: HTMLElement }) {
  const phone = useMedia("(max-width: 860px)");
  const [vh, setVh] = useState(window.innerHeight);
  const track = useRef<HTMLDivElement>(null), handle = useRef<HTMLDivElement>(null), bubble = useRef<HTMLSpanElement>(null);
  const drag = useRef(false), hover = useRef<number | null>(null), fade = useRef<ReturnType<typeof setTimeout>>();
  useEffect(() => { const on = () => setVh(window.innerHeight); window.addEventListener("resize", on); return () => window.removeEventListener("resize", on); }, []);
  const top = phone ? 130 : 88, high = Math.max(80, vh - top - (phone ? 120 : 22));

  /** page position where the grid starts, and how far one can scroll from there */
  const range = () => {
    const start = Math.max(0, box.getBoundingClientRect().top + window.scrollY - BAR);
    return { start, len: Math.max(1, document.documentElement.scrollHeight - window.innerHeight - start) };
  };
  const dateAt = (f: number) => {
    const y = f * range().len, r = Math.min(layout.rowY.length - 1, firstIndex(layout.rowY.length, (k) => layout.rowY[k] + layout.rowH[k] > y));
    return new Date(list.order[layout.photoOfRow[r]].when * 1000);
  };

  const marks = useMemo(() => {
    const years: { y: number; label: string }[] = [], dots: number[] = [], len = Math.max(1, layout.height - vh + BAR + 60);
    let year = 0, month = -1, lastYear = -99, lastDot = -99;
    for (let g = 0; g < layout.gy.length; g++) {
      const d = new Date(list.order[list.from[g]].when * 1000), y = Math.min(1, layout.gy[g] / len) * high;
      if (d.getFullYear() !== year) {
        if (y - lastYear >= 22) { years.push({ y, label: String(d.getFullYear()) }); lastYear = y; lastDot = y + 6; }
        year = d.getFullYear(); month = d.getMonth();
      } else if (d.getMonth() !== month) {
        month = d.getMonth();
        if (y - lastDot >= 7 && y - lastYear >= 14) { dots.push(y); lastDot = y; }
      }
    }
    return { years, dots: dots.filter((y) => !years.some((x) => Math.abs(x.y - y) < 12)) };
  }, [layout, list, vh, high]);

  /** moves the handle and the bubble without drawing anything new */
  const show = () => {
    const { start, len } = range(), f = Math.min(1, Math.max(0, (window.scrollY - start) / len)), h = handle.current, b = bubble.current, t = track.current;
    if (!h || !b || !t) return;
    h.style.transform = `translateY(${(f * high).toFixed(1)}px)`;
    const at = drag.current ? f : hover.current;
    const d = dateAt(at ?? f);
    b.style.transform = `translateY(${((at ?? f) * high).toFixed(1)}px)`;
    b.textContent = monthShort(d);
    t.setAttribute("aria-valuenow", String(Math.round(f * 100)));
    t.setAttribute("aria-valuetext", monthTitle(at === null ? d : dateAt(f)));
  };
  useEffect(() => {
    let frame = 0;
    const on = () => {
      if (!frame) frame = requestAnimationFrame(() => { frame = 0; show(); });
      track.current?.classList.add("moving");
      clearTimeout(fade.current);
      fade.current = setTimeout(() => { if (!drag.current) track.current?.classList.remove("moving"); }, 1100);
    };
    show();
    window.addEventListener("scroll", on, { passive: true });
    return () => { window.removeEventListener("scroll", on); cancelAnimationFrame(frame); clearTimeout(fade.current); };
  });

  if (layout.height < vh * 2.2 || layout.gy.length < 2) return null;
  const go = (f: number) => { const { start, len } = range(); window.scrollTo(0, f <= 0.003 ? 0 : start + Math.min(1, f) * len); };
  const at = (e: ReactPointer) => Math.min(1, Math.max(0, (e.clientY - top) / high));
  const down = (e: ReactPointer<HTMLDivElement>) => {
    if (e.button !== 0) return;
    e.preventDefault();
    e.currentTarget.setPointerCapture(e.pointerId);
    drag.current = true; track.current?.classList.add("dragging");
    go(at(e)); show();
  };
  const move = (e: ReactPointer<HTMLDivElement>) => {
    if (drag.current) go(at(e));
    else if (e.pointerType === "mouse") { hover.current = at(e); show(); }
  };
  const up = () => { drag.current = false; track.current?.classList.remove("dragging"); show(); };
  const keys = (e: ReactKey) => {
    const dir = { ArrowDown: 1, ArrowUp: -1, PageDown: 12, PageUp: -12 }[e.key];
    if (e.key === "Home") { e.preventDefault(); go(0); return; }
    if (e.key === "End") { e.preventDefault(); go(1); return; }
    if (!dir) return;
    e.preventDefault();
    // to the start of the next or previous month (or year)
    const { start, len } = range(), y = window.scrollY - start, n = layout.gy.length;
    const id = (g: number) => { const d = new Date(list.order[list.from[g]].when * 1000); return Math.abs(dir) === 12 ? d.getFullYear() : d.getFullYear() * 12 + d.getMonth(); };
    let g = Math.min(n - 1, Math.max(0, firstIndex(n, (k) => layout.gy[k] + layout.gh[k] > y + 2)));
    const now = id(g);
    if (dir > 0) { while (g < n - 1 && id(g) === now) g++; } else {
      while (g > 0 && id(g - 1) === now) g--;
      if (layout.gy[g] >= y - 4 && g > 0) { const before = id(--g); while (g > 0 && id(g - 1) === before) g--; }
    }
    go(Math.min(1, layout.gy[g] / len));
  };
  return (
    <div ref={track} className={`pscrub ${phone ? "touch" : ""}`} style={{ top, height: high }} role="slider" tabIndex={0} aria-label="Zeitleiste" aria-orientation="vertical" aria-valuemin={0} aria-valuemax={100} aria-valuenow={0}
      onKeyDown={keys} onPointerDown={phone ? undefined : down} onPointerMove={move} onPointerUp={up} onPointerCancel={up} onPointerLeave={() => { hover.current = null; show(); }}>
      {!phone && marks.dots.map((y) => <i key={`m${y}`} style={{ top: y }} />)}
      {!phone && marks.years.map((m) => <span key={m.label} className="pscrub-year" style={{ top: m.y }}>{m.label}</span>)}
      <span ref={bubble} className="pscrub-bubble" aria-hidden />
      <div ref={handle} className="pscrub-handle" onPointerDown={phone ? down : undefined} onPointerMove={phone ? move : undefined} onPointerUp={phone ? up : undefined} onPointerCancel={phone ? up : undefined}>
        <svg viewBox="0 0 32 24" width="30" height="23" aria-hidden>
          <g className="wing left"><path d="M16 12C13 3 6 0 2 3s0 10 6 11c-4 0-5 4-3 6s8 1 11-6z" fill="var(--wing-1)" /></g>
          <g className="wing right"><path d="M16 12c3-9 10-12 14-9s0 10-6 11c4 0 5 4 3 6s-8 1-11-6z" fill="var(--wing-2)" /></g>
          <path d="M16 7v11" stroke="var(--wing-3)" strokeWidth="2.6" strokeLinecap="round" />
        </svg>
      </div>
    </div>
  );
}
