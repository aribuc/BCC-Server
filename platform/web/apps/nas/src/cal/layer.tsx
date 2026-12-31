/**
 * What floats above the calendar: cards beside an event, menus and small questions. One place for Escape, clicks beside it,
 * keyboard focus and the way in and out. On phones a card is a sheet from below, with the look of the other dialogs.
 */
import { useEffect, useLayoutEffect, useRef, useState } from "react";
import type { ReactNode, RefObject } from "react";
import { createPortal } from "react-dom";
import { Button, usePresence } from "@ui/components";
import { beside, type Box } from "./arrange";

export function useMedia(query: string): boolean {
  const [on, setOn] = useState(() => window.matchMedia(query).matches);
  useEffect(() => {
    const m = window.matchMedia(query), f = () => setOn(m.matches);
    f();
    m.addEventListener("change", f);
    return () => m.removeEventListener("change", f);
  }, [query]);
  return on;
}

/** Open layers, the last one is on top. */
const stack: object[] = [];
export const layerOpen = () => stack.length > 0;
let closedOne = false;
/** True during the click that just closed a card, so the same click does not also create an event. */
export const justClosed = () => closedOne;
/** Once per page, before any layer opens (its listener has to come first). */
export function useClickWatch() {
  useEffect(() => {
    const on = () => { closedOne = false; };
    document.addEventListener("pointerdown", on, true);
    return () => document.removeEventListener("pointerdown", on, true);
  }, []);
}

const FOCUSABLE = "a[href], button:not(:disabled), input:not(:disabled), select:not(:disabled), textarea:not(:disabled)";

/** Escape or a click beside it closes the topmost layer; Tab stays inside; afterwards the focus is back where it was. */
export function useLayer(ref: RefObject<HTMLElement>, active: boolean, onClose: () => void) {
  const close = useRef(onClose);
  close.current = onClose;
  useEffect(() => {
    const el = ref.current;
    if (!active || !el) return;
    const me = {}, before = document.activeElement as HTMLElement | null;
    const top = () => stack[stack.length - 1] === me;
    stack.push(me);
    const first = el.querySelector<HTMLElement>("[data-focus]");
    if (first) first.focus({ preventScroll: true });
    else if (!el.contains(document.activeElement)) el.focus({ preventScroll: true });
    const key = (e: KeyboardEvent) => {
      if (!top()) return;
      if (e.key === "Escape") { e.preventDefault(); close.current(); return; }
      if (e.key !== "Tab") return;
      const all = [...el.querySelectorAll<HTMLElement>(FOCUSABLE)].filter((x) => x.tabIndex >= 0 && x.getClientRects().length > 0);
      if (!all.length) return;
      const at = document.activeElement, edge = e.shiftKey ? all[0] : all[all.length - 1];
      if (at === edge || at === el || !el.contains(at)) { e.preventDefault(); (e.shiftKey ? all[all.length - 1] : all[0]).focus(); }
    };
    const down = (e: PointerEvent) => { if (top() && !el.contains(e.target as Node)) { closedOne = true; close.current(); } };
    window.addEventListener("keydown", key);
    document.addEventListener("pointerdown", down, true);
    return () => {
      window.removeEventListener("keydown", key);
      document.removeEventListener("pointerdown", down, true);
      stack.splice(stack.indexOf(me), 1);
      const now = document.activeElement;
      if (before?.isConnected && (!now || now === document.body || el.contains(now))) before.focus({ preventScroll: true });
    };
  }, [active, ref]);
}

interface FloatProps { at?: () => Box | null; modal?: boolean; onClose: () => void; label: string; className?: string; children: ReactNode }

/** A card beside `at` (in the middle without it), a question with everything else dimmed (`modal`), or a sheet on phones. */
export function Layer({ open, children, ...p }: FloatProps & { open: boolean }) {
  const { mounted, closing } = usePresence(open, 200);
  // on its way out it keeps showing what it showed last
  const last = useRef<ReactNode>(null);
  if (open) last.current = children;
  return mounted ? createPortal(<Floating {...p} closing={closing}>{last.current}</Floating>, document.body) : null;
}

function Floating({ at, modal, closing, onClose, label, className = "", children }: FloatProps & { closing: boolean }) {
  const ref = useRef<HTMLDivElement>(null);
  const [framed] = useState(() => modal || window.matchMedia("(max-width: 600px)").matches);
  const from = useRef(at);
  useLayoutEffect(() => {
    const el = ref.current;
    if (framed || !el) return;
    const box = from.current?.() ?? null;
    const put = () => {
      const p = beside(box, el.offsetWidth, el.offsetHeight, window.innerWidth, window.innerHeight);
      el.style.left = `${p.left}px`; el.style.top = `${p.top}px`; el.style.transformOrigin = p.origin;
    };
    put();
    const size = new ResizeObserver(put);
    size.observe(el);
    window.addEventListener("resize", put);
    return () => { size.disconnect(); window.removeEventListener("resize", put); };
  }, [framed]);
  useLayer(ref, !closing, onClose);
  const box = (cls: string) => (
    <div ref={ref} className={`${cls} cal-float ${className}`} role="dialog" aria-modal={framed || undefined} aria-label={label} tabIndex={-1}>{children}</div>
  );
  return framed ? <div className={`overlay ${closing ? "closing" : ""}`}>{box("dialog")}</div> : box(`cal-pop ${closing ? "closing" : ""}`);
}

/** A short question with a few answers below each other. */
export function Ask({ open, title, text, answers, busy, onClose }: {
  open: boolean; title: string; text?: string; busy?: boolean; onClose: () => void;
  answers: { label: string; variant?: "primary" | "secondary" | "danger"; run: () => void }[];
}) {
  return (
    <Layer open={open} modal label={title} onClose={() => !busy && onClose()} className="cal-ask">
      <h2>{title}</h2>
      {text && <p>{text}</p>}
      <div className="stack">
        {answers.map((a) => <Button key={a.label} block disabled={busy} variant={a.variant ?? "secondary"} onClick={a.run}>{a.label}</Button>)}
      </div>
      <div className="cal-ask-foot"><Button variant="ghost" disabled={busy} onClick={onClose}>Abbrechen</Button></div>
    </Layer>
  );
}
