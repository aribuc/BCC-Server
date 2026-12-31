/* Draws "Markieren" (pen, highlighter, text) on a 2D canvas: the preview overlay and the saved JPEG use the same code. */
import type { MarkOp } from "./recipe";

type Ctx = CanvasRenderingContext2D | OffscreenCanvasRenderingContext2D;

export function drawMarkup(ctx: Ctx, ops: MarkOp[]): void {
  for (const o of ops) {
    ctx.save();
    if (o.kind === "line") {
      ctx.globalAlpha = o.alpha;
      ctx.strokeStyle = o.color;
      ctx.lineWidth = o.width;
      ctx.lineCap = "round";
      ctx.lineJoin = "round";
      ctx.beginPath();
      ctx.moveTo(o.pts[0], o.pts[1]);
      if (o.pts.length === 2) ctx.lineTo(o.pts[0], o.pts[1]);          // a tap = a dot
      for (let i = 2; i < o.pts.length; i += 2) ctx.lineTo(o.pts[i], o.pts[i + 1]);
      ctx.stroke();
    } else {
      ctx.fillStyle = o.color;
      ctx.font = `bold ${o.size}px sans-serif`;
      ctx.textAlign = "center";
      ctx.textBaseline = "middle";
      ctx.fillText(o.text, o.x, o.y);
    }
    ctx.restore();
  }
}

/** Index of the topmost text whose box (about 0.6 x size per letter, 1.2 x size high) holds (x, y), or -1. */
export function hitText(ops: MarkOp[], x: number, y: number): number {
  for (let i = ops.length - 1; i >= 0; i--) {
    const o = ops[i];
    if (o.kind !== "text") continue;
    const hw = Math.max(o.size * 0.6, o.text.length * o.size * 0.6) / 2, hh = o.size * 0.6;
    if (Math.abs(x - o.x) <= hw && Math.abs(y - o.y) <= hh) return i;
  }
  return -1;
}
