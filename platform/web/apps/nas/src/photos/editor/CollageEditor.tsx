/*
 * Collage of 2..9 photos: pick a layout, white border on/off, drag a photo in its cell to move it, wheel / two fingers
 * to zoom. Saved as one 3000 x 3000 JPEG (quality 92). Photos are loaded upright and at most 3000 px.
 */
import { useEffect, useRef, useState } from "react";
import type { PointerEvent as RPointerEvent, WheelEvent as RWheelEvent } from "react";
import { X } from "lucide-react";
import { Button, Loading, useToast } from "@ui/components";
import * as d from "../data";
import type { Photo } from "../gallery";
import { LAYOUTS, cellRects, cellSource, type Cell } from "./collage";
import { decodeUpright } from "./render";
import "./editor.css";

const SIZE = 3000;
type View = { zoom: number; cx: number; cy: number };

function draw(ctx: CanvasRenderingContext2D | OffscreenCanvasRenderingContext2D, size: number, layout: Cell[], border: boolean,
  bmps: ImageBitmap[], views: View[]) {
  ctx.fillStyle = "#FFFFFF";
  ctx.fillRect(0, 0, size, size);
  ctx.imageSmoothingQuality = "high";
  cellRects(layout, size, border).forEach(([x, y, w, h], i) => {
    const b = bmps[i], v = views[i];
    if (!b || w <= 0 || h <= 0) return;
    const [sx, sy, sw, sh] = cellSource(b.width, b.height, w, h, v.zoom, v.cx, v.cy);
    ctx.drawImage(b, sx, sy, sw, sh, x, y, w, h);
  });
}

export default function CollageEditor({ photos, save, onDone }: {
  photos: Photo[]; save: (jpeg: Uint8Array) => Promise<void>; onDone: (saved: boolean) => void;
}) {
  const toast = useToast();
  const n = Math.min(9, Math.max(2, photos.length)) as keyof typeof LAYOUTS;
  const [li, setLi] = useState(0);
  const [border, setBorder] = useState(true);
  const [bmps, setBmps] = useState<ImageBitmap[] | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [views, setViews] = useState<View[]>(() => photos.map(() => ({ zoom: 1, cx: 0.5, cy: 0.5 })));
  const [side, setSide] = useState(300);
  const [busy, setBusy] = useState(false);
  const stage = useRef<HTMLDivElement>(null);
  const canvas = useRef<HTMLCanvasElement>(null);
  const layout = LAYOUTS[n][li];

  useEffect(() => {
    let gone = false;
    const got: ImageBitmap[] = [];
    (async () => {
      try {
        for (const p of photos) {
          const bytes = new Uint8Array(await (await fetch(d.original(p))).arrayBuffer());
          got.push(await decodeUpright(bytes, photos.length <= 4 ? 2400 : 1600));   // up to 9 pictures must fit in a phone's memory
          if (gone) return;
        }
        setBmps(got);
      } catch { if (!gone) setError("Ein Foto lässt sich nicht öffnen."); }
    })();
    return () => { gone = true; got.forEach((b) => b.close()); };
  }, [photos]);

  useEffect(() => {
    const el = stage.current;
    if (!el) return;
    const ro = new ResizeObserver(() => setSide(Math.max(120, Math.floor(Math.min(el.clientWidth, el.clientHeight) - 24))));
    ro.observe(el);
    return () => ro.disconnect();
  }, []);

  useEffect(() => {
    const c = canvas.current;
    if (!c || !bmps) return;
    const px = Math.round(side * devicePixelRatio);
    c.width = px; c.height = px;
    draw(c.getContext("2d")!, px, layout, border, bmps, views);
  }, [bmps, side, layout, border, views]);

  useEffect(() => {
    const k = (e: KeyboardEvent) => { if (e.key === "Escape" && !busy) onDone(false); };
    window.addEventListener("keydown", k);
    return () => window.removeEventListener("keydown", k);
  }, [busy, onDone]);

  // ---- moving and zooming a photo in its cell (CSS px of the preview)
  const pts = useRef(new Map<number, { x: number; y: number }>());
  const grab = useRef<{ cell: number; dist: number; zoom: number } | null>(null);
  const cellAt = (x: number, y: number) =>
    cellRects(layout, side, border).findIndex(([cx, cy, w, h]) => x >= cx && x < cx + w && y >= cy && y < cy + h);
  const local = (e: { clientX: number; clientY: number }) => {
    const r = canvas.current!.getBoundingClientRect();
    return { x: e.clientX - r.left, y: e.clientY - r.top };
  };
  const spread = () => { const [a, b] = [...pts.current.values()]; return a && b ? Math.hypot(a.x - b.x, a.y - b.y) : 0; };
  const setView = (i: number, f: (v: View) => View) => setViews((vs) => vs.map((v, k) => (k === i ? f(v) : v)));
  const down = (e: RPointerEvent) => {
    if (!bmps) return;
    const p = local(e);
    pts.current.set(e.pointerId, p);
    (e.target as Element).setPointerCapture(e.pointerId);
    if (pts.current.size === 1) {
      const cell = cellAt(p.x, p.y);
      grab.current = cell >= 0 ? { cell, dist: 0, zoom: views[cell].zoom } : null;
    } else if (grab.current) { grab.current.dist = spread(); grab.current.zoom = views[grab.current.cell].zoom; }
  };
  const move = (e: RPointerEvent) => {
    const last = pts.current.get(e.pointerId), g = grab.current;
    if (!last || !g || !bmps) return;
    const p = local(e);
    pts.current.set(e.pointerId, p);
    if (pts.current.size >= 2) {                                          // two fingers: zoom
      if (g.dist > 0) { const z = Math.min(4, Math.max(1, (g.zoom * spread()) / g.dist)); setView(g.cell, (v) => ({ ...v, zoom: z })); }
      return;
    }
    const [, , w, h] = cellRects(layout, side, border)[g.cell];
    const b = bmps[g.cell];
    setView(g.cell, (v) => {
      const [, , sw, sh] = cellSource(b.width, b.height, w, h, v.zoom, v.cx, v.cy);
      const hx = sw / 2 / b.width, hy = sh / 2 / b.height;
      const clamp = (val: number, half: number) => Math.min(1 - half, Math.max(half, val));
      return { ...v, cx: clamp(v.cx - ((p.x - last.x) * sw) / w / b.width, hx), cy: clamp(v.cy - ((p.y - last.y) * sh) / h / b.height, hy) };
    });
  };
  const up = (e: RPointerEvent) => {
    pts.current.delete(e.pointerId);
    if (!pts.current.size) grab.current = null;
    else if (grab.current) grab.current.dist = 0;
  };
  const wheel = (e: RWheelEvent) => {
    if (!bmps) return;
    const p = local(e);
    const cell = cellAt(p.x, p.y);
    if (cell < 0) return;
    setView(cell, (v) => ({ ...v, zoom: Math.min(4, Math.max(1, v.zoom * Math.exp(-e.deltaY * 0.002))) }));
  };

  const doSave = async () => {
    if (!bmps) return;
    setBusy(true);
    try {
      const oc = new OffscreenCanvas(SIZE, SIZE);
      draw(oc.getContext("2d")!, SIZE, layout, border, bmps, views);
      const blob = await oc.convertToBlob({ type: "image/jpeg", quality: 0.92 });
      await save(new Uint8Array(await blob.arrayBuffer()));
      toast("ok", "Collage gespeichert.");
      onDone(true);
    } catch (e) { toast("bad", (e as Error).message || "Speichern ging nicht."); }
    finally { setBusy(false); }
  };

  return (
    <div className="editor" role="dialog" aria-modal="true" aria-label="Collage">
      <div className="ed-bar">
        <Button variant="ghost" icon={<X size={20} />} aria-label="Abbrechen" onClick={() => onDone(false)} disabled={busy} />
        <span className="grow ellipsis small">Collage</span>
        <Button variant="primary" onClick={doSave} loading={busy} disabled={!bmps}>Speichern</Button>
      </div>
      <div className="ed-stage" ref={stage}>
        {error ? <p className="ed-error">{error}</p> : !bmps && <Loading />}
        <canvas ref={canvas} className="col-canvas" style={{ width: side, height: side, display: bmps ? "block" : "none" }}
          onPointerDown={down} onPointerMove={move} onPointerUp={up} onPointerCancel={up} onWheel={wheel} />
      </div>
      <div className="ed-panel">
        <div className="ed-strip">
          {LAYOUTS[n].map((l, i) => (
            <button key={i} className={"col-layout" + (li === i ? " on" : "")} aria-label={`Vorlage ${i + 1}`} aria-pressed={li === i} onClick={() => setLi(i)}>
              <svg viewBox="0 0 100 100">{cellRects(l, 100, true).map(([x, y, w, h], k) => <rect key={k} x={x} y={y} width={w} height={h} rx={3} />)}</svg>
            </button>
          ))}
          <button className={"chip col-border" + (border ? " on" : "")} aria-pressed={border} onClick={() => setBorder((b) => !b)}>Rand</button>
        </div>
      </div>
    </div>
  );
}
