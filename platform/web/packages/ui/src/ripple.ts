/** Material-style ripple: a soft wave spreads from the touch point on buttons and navigation items.
 *  One listener for the whole page; elements opt in by class (see SELECTOR). */
const SELECTOR = ".btn, .nav a, .bottom-nav a, .ripple, .am-row";

function install() {
  if (typeof document === "undefined" || (window as unknown as { __bccRipple?: boolean }).__bccRipple) return;
  (window as unknown as { __bccRipple?: boolean }).__bccRipple = true;
  const still = matchMedia("(prefers-reduced-motion: reduce)");

  document.addEventListener("pointerdown", (e) => {
    if (e.button !== 0 || still.matches) return;
    const el = (e.target as Element | null)?.closest?.(SELECTOR) as HTMLElement | null;
    if (!el || (el as HTMLButtonElement).disabled) return;
    const r = el.getBoundingClientRect();
    const x = e.clientX - r.left;
    const y = e.clientY - r.top;
    const size = 2 * Math.hypot(Math.max(x, r.width - x), Math.max(y, r.height - y));
    const wave = document.createElement("span");
    wave.className = "ripple-wave";
    wave.setAttribute("aria-hidden", "true");
    wave.style.cssText = `width:${size}px;height:${size}px;left:${x - size / 2}px;top:${y - size / 2}px`;
    el.appendChild(wave);
    const end = () => {
      window.removeEventListener("pointerup", end);
      window.removeEventListener("pointercancel", end);
      wave.classList.add("out");
      setTimeout(() => wave.remove(), 450);
    };
    window.addEventListener("pointerup", end);
    window.addEventListener("pointercancel", end);
  }, { passive: true });
}

install();
