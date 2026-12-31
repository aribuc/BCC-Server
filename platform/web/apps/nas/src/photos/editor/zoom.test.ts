/* Zoom in the editor, the pure part (npm test, Node). Same checks as the Gallerie app (ZoomTest). */
import { pan, toImage, zoomAt, ZOOM_MAX, type View } from "./zoom";

let failed = 0;
function t(name: string, fn: () => void) {
  try { fn(); console.log("ok  ", name); } catch (e) { failed++; console.log("FAIL", name, e); }
}
function eq(a: unknown, b: unknown, what = "") {
  const sa = JSON.stringify(a), sb = JSON.stringify(b);
  if (sa !== sb) throw new Error(`${what}: ${sa} != ${sb}`);
}
const ONE: View = { s: 1, x: 0, y: 0 };

t("zoomKeepsPointUnderCursor", () => {
  const v = zoomAt(ONE, 2, 100, 100, 400, 400);
  eq(v, { s: 2, x: -100, y: -100 });
  eq(toImage(v, 100, 100, 400, 400), [0.25, 0.25]);
});

t("zoomClamps", () => {
  eq(zoomAt(ONE, 100, 200, 200, 400, 400).s, ZOOM_MAX);
  eq(ZOOM_MAX, 8);
  eq(zoomAt(zoomAt(ONE, 4, 300, 300, 400, 400), 0.01, 10, 10, 400, 400), ONE);
});

t("toImageAtOneIsPlain", () => {
  eq(toImage(ONE, 200, 100, 400, 400), [0.5, 0.25]);
});

t("panStaysInsideThePicture", () => {
  const v = zoomAt(ONE, 2, 0, 0, 400, 300);         // s 2, x 0, y 0
  eq(pan(v, 50, 50, 400, 300), { s: 2, x: 0, y: 0 });
  eq(pan(v, -1000, -1000, 400, 300), { s: 2, x: -400, y: -300 });
  eq(pan(ONE, -30, 0, 400, 300), ONE);
});

if (failed) { console.log(failed + " failed"); (globalThis as unknown as { process: { exit(n: number): void } }).process.exit(1); }
