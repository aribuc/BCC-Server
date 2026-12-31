/** Swiping sideways on touch screens turns the page: the content follows the finger a little, then the next page comes in. */
import { useCallback, useRef } from "react";

export function useSwipe(onStep: (n: 1 | -1) => void): (el: HTMLElement | null) => void {
  const step = useRef(onStep);
  step.current = onStep;
  const off = useRef<(() => void) | null>(null);
  return useCallback((el) => {
    off.current?.();
    off.current = null;
    if (!el) return;
    let x = 0, y = 0, dx = 0, side: boolean | null = null;
    const page = () => el.firstElementChild as HTMLElement | null;
    const start = (e: TouchEvent) => { side = e.touches.length === 1 ? null : false; x = e.touches[0].clientX; y = e.touches[0].clientY; dx = 0; };
    const move = (e: TouchEvent) => {
      if (side === false) return;
      dx = e.touches[0].clientX - x;
      const dy = Math.abs(e.touches[0].clientY - y);
      if (side === null) { if (Math.abs(dx) > 12 && Math.abs(dx) > dy * 1.6) side = true; else { if (dy > 10) side = false; return; } }
      const p = page();
      if (p) { p.style.transition = "none"; p.style.transform = `translateX(${dx * 0.55}px)`; p.style.opacity = String(1 - Math.min(0.5, Math.abs(dx) / 500)); }
    };
    const end = () => {
      if (side !== true) return;
      side = false;
      const p = page();
      if (Math.abs(dx) > 56) { step.current(dx < 0 ? 1 : -1); return; }
      if (p) { p.style.transition = "transform .3s var(--ease-out), opacity .3s var(--ease-out)"; p.style.transform = ""; p.style.opacity = ""; }
    };
    el.addEventListener("touchstart", start, { passive: true });
    el.addEventListener("touchmove", move, { passive: true });
    el.addEventListener("touchend", end);
    el.addEventListener("touchcancel", end);
    off.current = () => { el.removeEventListener("touchstart", start); el.removeEventListener("touchmove", move); el.removeEventListener("touchend", end); el.removeEventListener("touchcancel", end); };
  }, []);
}
