/**
 * The site as an app on the home screen (iPad, iPhone, or installed by another browser). There is no address bar then, so no back
 * and no reload button either. markApp() tells the styles:
 *   html.app   frosted bars, no rubber band
 *   --win      room for the window's buttons. Since iPadOS 26 an app can run in a window of its own; its buttons then lie over
 *              the top left corner of the page, and neither env(safe-area-inset-*) nor titlebar-area-* tells the page about them
 */
const nav = navigator as Navigator & { standalone?: boolean };

/** iPads call themselves a Mac, but have a touch screen. */
export const isIpad = () => /iPad/.test(nav.userAgent) || (nav.platform === "MacIntel" && nav.maxTouchPoints > 1);
export const isApple = () => /iPhone|iPod/.test(nav.userAgent) || isIpad();
export const isApp = () => nav.standalone === true || matchMedia("(display-mode: standalone)").matches;

/** Width of the window's buttons in points, measured by others on a real iPad with iPadOS 26. */
const BUTTONS = 68;
/** The view of a full screen app is only as much shorter than the screen as the status bar is high. */
const BARS = 120;

export interface View { width: number; height: number; screenW: number; screenH: number; landscape: boolean }
/** Is this app in a window (true) or does it fill the screen? All sizes in points. */
export function inWindow(v: View): boolean {
  const short = Math.min(v.screenW, v.screenH), long = Math.max(v.screenW, v.screenH);
  return v.width < (v.landscape ? long : short) - 1 || v.height < (v.landscape ? short : long) - BARS;
}

export function markApp(): void {
  if (!isApp()) return;
  const root = document.documentElement;
  root.classList.add("app");
  // windows with buttons came with iPadOS 26, like anchor positioning
  if (!isIpad() || !CSS.supports("anchor-name: --a")) return;
  const typing = () => !!document.activeElement?.matches("input, textarea, [contenteditable]");
  const measure = () => {
    const vv = window.visualViewport;
    // zoom from the Safari settings (not a pinch): the buttons keep their size, the page's pixels do not
    const zoom = vv && Math.abs(vv.width - innerWidth) < 2 ? vv.scale : 1;
    const windowed = inWindow({ width: vv ? vv.width * vv.scale : innerWidth, height: innerHeight * zoom, screenW: screen.width, screenH: screen.height,
      landscape: screen.orientation ? screen.orientation.type.startsWith("landscape") : innerWidth > innerHeight });
    if (windowed) root.style.setProperty("--win", `${Math.ceil(BUTTONS / zoom)}px`); else root.style.removeProperty("--win");
  };
  measure();
  // the keyboard makes the view shorter too, that is no window: measure again when it is gone
  window.addEventListener("resize", () => { if (!typing()) measure(); });
  document.addEventListener("focusout", () => setTimeout(() => { if (!typing()) measure(); }, 400));
}
