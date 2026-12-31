/*
 * Zoom in the editor: the picture box (w x h, CSS pixels) is shown with translate(x, y) scale(s), origin top left.
 * Pointer positions stay right without this math (they come from the box's on-screen rectangle); it only decides
 * how the view moves. Same functions as the Gallerie app (ui/Zoom.kt).
 */
export type View = { s: number; x: number; y: number };
export const ZOOM_MAX = 8;
export const NO_ZOOM: View = { s: 1, x: 0, y: 0 };

const clamp = (v: number, a: number, b: number) => Math.min(b, Math.max(a, v));

/** The picture always covers its box: no empty edge when zoomed in. */
function fit(s: number, x: number, y: number, w: number, h: number): View {
  return { s, x: clamp(x, w - w * s, 0) || 0, y: clamp(y, h - h * s, 0) || 0 };
}

/** Zoom by `factor` around the point (px, py) of the box; that point stays under the finger/cursor. */
export function zoomAt(v: View, factor: number, px: number, py: number, w: number, h: number): View {
  const s = clamp(v.s * factor, 1, ZOOM_MAX);
  const u = (px - v.x) / v.s, q = (py - v.y) / v.s;
  return fit(s, px - u * s, py - q * s, w, h);
}

/** Move the zoomed picture by (dx, dy) box pixels. */
export function pan(v: View, dx: number, dy: number, w: number, h: number): View {
  return fit(v.s, v.x + dx, v.y + dy, w, h);
}

/** A point of the box -> position in the picture (0..1). */
export function toImage(v: View, px: number, py: number, w: number, h: number): [number, number] {
  return [(px - v.x) / v.s / w, (py - v.y) / v.s / h];
}
