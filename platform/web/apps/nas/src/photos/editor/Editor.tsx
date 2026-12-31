/**
 * Photo editor (like Google Fotos): Vorschläge, Zuschneiden, Anpassen, Filter, Markieren. Renders with WebGL2 (render.ts),
 * the recipe (recipe.ts) is the same as in the Gallerie app. Hold the picture to see the original.
 * Markup is drawn on a 2D canvas on top (markup.ts), the same code that draws it into the saved JPEG.
 * "KI" (Stufe 4): erase and background blur run on a smaller preview copy (aiRun.ts); saving runs them at full size.
 */
import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import type { PointerEvent as RPointerEvent, ReactNode } from "react";
import { Crop, FlipHorizontal2, RotateCw, SlidersHorizontal, Sparkles, Wand2, X, Palette, Grid2x2, PenLine, Highlighter, Type, Undo2, ScanLine, ClipboardCopy, WandSparkles, Eraser, Aperture } from "lucide-react";
import { Button, Dialog, Input, Loading, useToast } from "@ui/components";
import type { Photo } from "../gallery";
import * as d from "../data";
import { autoEnhance, copyable, FILTERS, geometry, isIdentity, MARK_COLORS, markupFits, markupOps, parseRecipe, pasteRecipe, simplifyPts, suggestions, turnRecipe, type Mark, type Recipe } from "./recipe";
import { decodeUpright, Renderer } from "./render";
import { drawMarkup, hitText } from "./markup";
import { docAspect, findDocument, moveQuad } from "./doc";
import { setCopiedEdit } from "./clip";
import { blurOf, eraseOf, ERASE_W, parseAi, withBlur, withErase, type EraseStroke } from "./ai";
import { NO_ZOOM, pan, zoomAt, type View } from "./zoom";
import type { AiState } from "./aiRun";
import "./editor.css";

type Tab = "suggest" | "crop" | "adjust" | "filter" | "markup" | "ai";
type Tool = "pen" | "hl" | "text";
const WIDTHS = ["Dünn", "Mittel", "Dick"];
const COLOR_NAMES = ["Weiß", "Schwarz", "Rot", "Orange", "Gelb", "Grün", "Blau", "Lila"];
type Corner = "nw" | "n" | "ne" | "e" | "se" | "s" | "sw" | "w" | "move";
const ID = parseRecipe({});
const same = (a: Recipe, b: Recipe) => JSON.stringify(a) === JSON.stringify(b);

const SLIDERS: { group: "tone" | "color"; key: string; label: string; min: number }[] = [
  { group: "tone", key: "bright", label: "Helligkeit", min: -100 },
  { group: "tone", key: "contrast", label: "Kontrast", min: -100 },
  { group: "tone", key: "white", label: "Weißpunkt", min: -100 },
  { group: "tone", key: "highlights", label: "Lichter", min: -100 },
  { group: "tone", key: "shadows", label: "Schatten", min: -100 },
  { group: "tone", key: "black", label: "Schwarzpunkt", min: -100 },
  { group: "color", key: "sat", label: "Sättigung", min: -100 },
  { group: "color", key: "warmth", label: "Wärme", min: -100 },
  { group: "color", key: "tint", label: "Farbton", min: -100 },
  { group: "color", key: "skin", label: "Hautton", min: -100 },
  { group: "color", key: "blue", label: "Blautöne", min: -100 },
  { group: "color", key: "pop", label: "Pop", min: -100 },
  { group: "color", key: "vignette", label: "Vignette", min: -100 },
  { group: "color", key: "sharpen", label: "Schärfen", min: 0 },
  { group: "color", key: "denoise", label: "Entrauschen", min: 0 },
];
const ASPECTS: { label: string; a: number | "orig" | null }[] = [
  { label: "Frei", a: null }, { label: "Original", a: "orig" }, { label: "1:1", a: 1 }, { label: "4:3", a: 4 / 3 },
  { label: "3:4", a: 3 / 4 }, { label: "16:9", a: 16 / 9 }, { label: "9:16", a: 9 / 16 },
];
const clamp = (x: number, lo: number, hi: number) => Math.min(hi, Math.max(lo, x));
/** long side of the picture the KI preview is computed on */
const AI_PREVIEW = 1536;
const MODEL_MB = { modnet: 26, sky: 88 };
const AI_RUNS = { erase: "Wird entfernt …", blur: "Hintergrund wird unscharf …", sky: "Der Himmel wird ausgetauscht …", light: "Das Licht wird gesetzt …" };

/** Largest crop of pixel ratio `a` (w/h) inside the frame W x H, centred on the current crop. */
function fitAspect(crop: number[], a: number, W: number, H: number): [number, number, number, number] {
  const [x0, y0, x1, y1] = crop, cx = (x0 + x1) / 2, cy = (y0 + y1) / 2;
  let w = (x1 - x0) * W, h = w / a;
  if (h > (y1 - y0) * H) { h = (y1 - y0) * H; w = h * a; }
  if (w > W) { w = W; h = w / a; }
  if (h > H) { h = H; w = h * a; }
  const nw = w / W, nh = h / H;
  const nx = clamp(cx - nw / 2, 0, 1 - nw), ny = clamp(cy - nh / 2, 0, 1 - nh);
  return [nx, ny, nx + nw, ny + nh];
}

export default function Editor({ photo, startRecipe, onDone, save }: {
  photo: Photo; startRecipe: Recipe | null; onDone: (saved: boolean) => void;
  /** writes the edited picture (Task 5 wires the save dialog); without it Speichern only closes */
  save?: (r: Recipe, src: Uint8Array) => Promise<boolean>;
}) {
  const toast = useToast();
  const start = useMemo(() => startRecipe ?? ID, [startRecipe]);
  const [r, setR] = useState<Recipe>(start);
  const [tab, setTab] = useState<Tab>("suggest");
  const [persp, setPersp] = useState(false);
  const [aspect, setAspect] = useState<number | "orig" | null>(null);
  const [before, setBefore] = useState(false);
  const [src, setSrc] = useState<Uint8Array | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [ask, setAsk] = useState(false);
  const [busy, setBusy] = useState(false);
  const [thumbs, setThumbs] = useState<Record<string, string>>({});
  const [box, setBox] = useState({ w: 0, h: 0 });
  const stage = useRef<HTMLDivElement>(null);
  const canvas = useRef<HTMLCanvasElement>(null);
  const rd = useRef<Renderer | null>(null);
  const [ready, setReady] = useState(false);
  const dirty = !same(r, start);
  const mk = useRef<HTMLCanvasElement>(null);
  const [tool, setTool] = useState<Tool>("pen");
  const [color, setColor] = useState(2);
  const [width, setWidth] = useState(1);
  const [live, setLive] = useState<Mark | null>(null);
  const [textDlg, setTextDlg] = useState<{ i: number | null; x: number; y: number; text: string } | null>(null);
  // KI: the original stays as a bitmap; KI results (preview size) are kept per `ai` list
  const orig = useRef<ImageBitmap | null>(null);
  const aiSmall = useRef<ImageBitmap | null>(null);
  const aiCache = useRef(new Map<string, ImageBitmap>());
  const gpuSrc = useRef<ImageBitmap | null>(null);
  const [srcVer, setSrcVer] = useState(0);
  const [pend, setPend] = useState<EraseStroke[]>([]);
  const [eraseW, setEraseW] = useState<0 | 1 | 2>(1);
  const [aiState, setAiState] = useState<AiState | null>(null);
  const [aiSlow, setAiSlow] = useState(false);

  // ---- load the original, set up the GPU
  useEffect(() => {
    let alive = true;
    (async () => {
      try {
        const bytes = new Uint8Array(await (await fetch(d.original(photo))).arrayBuffer());
        const renderer = new Renderer(canvas.current!);
        const bmp = await decodeUpright(bytes, renderer.maxTexture);
        if (!alive) { bmp.close(); return; }
        renderer.setSource(bmp, 1);
        orig.current = bmp; gpuSrc.current = bmp;
        rd.current = renderer;
        setSrc(bytes);
        setReady(true);
        // small renderer for the suggestion and filter previews
        const small = await createImageBitmap(bmp, { resizeWidth: Math.max(1, Math.round(160 * bmp.width / Math.max(bmp.width, bmp.height))), resizeQuality: "medium" });
        const tc = document.createElement("canvas");
        const tr = new Renderer(tc);
        tr.setSource(small, 1);
        const hist = renderer.histogram();
        const out: Record<string, string> = {};
        const snap = (key: string, rec: Recipe) => {
          const g = geometry(rec, small.width, small.height, 1);
          tr.draw(rec, g.outW, g.outH);
          out[key] = tc.toDataURL("image/jpeg", 0.8);
        };
        snap("auto", autoEnhance(hist));
        suggestions(hist).forEach((s) => snap("s:" + s.label, s.recipe));
        snap("f:none", ID);
        for (const f of FILTERS) snap("f:" + f.name, parseRecipe({ filter: { name: f.name, amount: 100 } }));
        small.close();   // the original (bmp) stays: the KI tab goes back to it
        tr.gl.getExtension("WEBGL_lose_context")?.loseContext();
        if (alive) setThumbs(out);
      } catch (e) { if (alive) setError((e as Error).message || "Das Foto lässt sich nicht bearbeiten."); }
    })();
    return () => {
      alive = false; rd.current?.gl.getExtension("WEBGL_lose_context")?.loseContext(); rd.current = null;
      orig.current?.close(); aiSmall.current?.close(); for (const b of aiCache.current.values()) b.close();
      orig.current = aiSmall.current = gpuSrc.current = null; aiCache.current.clear();
    };
  }, [photo.id]);   // eslint-disable-line react-hooks/exhaustive-deps

  // ---- stage size
  useEffect(() => {
    const el = stage.current;
    if (!el) return;
    const ro = new ResizeObserver(() => setBox({ w: el.clientWidth, h: el.clientHeight }));
    ro.observe(el);
    return () => ro.disconnect();
  }, []);

  // what is shown: in "Zuschneiden" the whole frame (crop drawn on top), while fixing perspective also without it
  const shown = useMemo<Recipe>(() => {
    if (before) return ID;
    if (tab === "ai") return { ...r, geo: ID.geo, markup: [] };   // strokes are in 0..1 of the whole upright picture
    if (tab !== "crop") return r;
    return { ...r, geo: { ...r.geo, crop: [0, 0, 1, 1], persp: persp ? null : r.geo.persp, aspect: persp ? null : r.geo.aspect } };
  }, [r, tab, persp, before]);
  const src0 = rd.current?.sourceSize;
  const g = useMemo(() => (src0 ? geometry(shown, src0.w, src0.h, 1) : null), [shown, src0?.w, src0?.h]);   // eslint-disable-line react-hooks/exhaustive-deps
  const pad = tab === "crop" ? 28 : 8;
  const scale = g && box.w ? Math.min((box.w - pad * 2) / g.outW, (box.h - pad * 2) / g.outH, 4) : 0;
  const cssW = g ? Math.max(1, Math.round(g.outW * scale)) : 0, cssH = g ? Math.max(1, Math.round(g.outH * scale)) : 0;

  // ---- draw, at most ~30 times a second
  const last = useRef(0);
  const raf = useRef(0);
  useEffect(() => {
    if (!ready || !g || !rd.current || !cssW) return;
    cancelAnimationFrame(raf.current);
    const draw = () => {
      const now = performance.now();
      if (now - last.current < 33) { raf.current = requestAnimationFrame(draw); return; }
      last.current = now;
      const dpr = Math.min(2, window.devicePixelRatio || 1);
      const k = Math.min(1, rd.current!.maxTile / Math.max(cssW * dpr, cssH * dpr));
      rd.current!.draw(shown, Math.round(cssW * dpr * k), Math.round(cssH * dpr * k));
    };
    raf.current = requestAnimationFrame(draw);
  }, [ready, shown, cssW, cssH, g, srcVer]);

  // ---- KI result as the GPU source (computed on a preview copy, kept until `ai` changes)
  const aiKey = before ? "[]" : JSON.stringify(r.ai);
  useEffect(() => {
    const R0 = rd.current, base = orig.current;
    setAiState(null); setAiSlow(false);
    if (!ready || !R0 || !base) return;
    const use = (b: ImageBitmap) => { if (gpuSrc.current !== b) { R0.setSource(b, 1); gpuSrc.current = b; setSrcVer((v) => v + 1); } };
    if (aiKey === "[]") { use(base); return; }
    const hit = aiCache.current.get(aiKey);
    if (hit) { use(hit); return; }
    let live = true;
    const t = window.setTimeout(async () => {
      try {
        if (!aiSmall.current) {
          const k = Math.min(1, AI_PREVIEW / Math.max(base.width, base.height));
          aiSmall.current = await createImageBitmap(base, { resizeWidth: Math.max(1, Math.round(base.width * k)), resizeHeight: Math.max(1, Math.round(base.height * k)), resizeQuality: "high" });
        }
        const { applyAi } = await import("./aiRun");
        const out = await applyAi(aiSmall.current, JSON.parse(aiKey), (st) => {
          if (!live) return;
          if (st.phase === "slow") setAiSlow(true);
          else if (st.phase === "noPerson") toast("bad", "Keine Person gefunden");
          else if (st.phase === "noSky") toast("bad", "Kein Himmel gefunden");
          else setAiState(st);
        });
        const c = aiCache.current;
        c.set(aiKey, out);
        while (c.size > 4) { const [k0, b0] = c.entries().next().value!; if (b0 !== gpuSrc.current) b0.close(); c.delete(k0); }
        if (live && rd.current === R0) use(out);
      } catch (e) {
        if (live) toast("bad", (e as Error).message || "KI ging nicht.");
      } finally {
        if (live) { setAiState(null); setAiSlow(false); }
      }
    }, 300);
    return () => { live = false; clearTimeout(t); };
  }, [aiKey, ready]);   // eslint-disable-line react-hooks/exhaustive-deps
  const aiBusy = aiState !== null;

  // ---- markup on top (not while comparing, not while moving the perspective corners)
  const showMarks = !before && !(tab === "crop" && persp) && tab !== "ai";
  useEffect(() => {
    const c = mk.current;
    if (!c || !cssW) return;
    const dpr = Math.min(2, window.devicePixelRatio || 1);
    const w = Math.round(cssW * dpr), h = Math.round(cssH * dpr);
    if (c.width !== w) c.width = w;
    if (c.height !== h) c.height = h;
    const ctx = c.getContext("2d")!;
    ctx.clearRect(0, 0, w, h);
    if (showMarks) drawMarkup(ctx, markupOps(live ? [...shown.markup, live] : shown.markup, shown.geo.crop, w, h));
    if (tab === "ai" && !before) {   // strokes not yet removed: red (the canvas itself is half transparent)
      ctx.strokeStyle = ctx.fillStyle = "#ff1a1a"; ctx.lineCap = ctx.lineJoin = "round";
      for (const s of pend) {
        const lw = ERASE_W[s.w] * Math.min(w, h);
        if (s.pts.length === 2) { ctx.beginPath(); ctx.arc(s.pts[0] * w, s.pts[1] * h, lw / 2, 0, 2 * Math.PI); ctx.fill(); continue; }
        ctx.lineWidth = lw; ctx.beginPath();
        for (let i = 0; i < s.pts.length; i += 2) ctx.lineTo(s.pts[i] * w, s.pts[i + 1] * h);
        ctx.stroke();
      }
    }
  }, [shown, live, cssW, cssH, showMarks, tab, pend, before]);

  // ---- actions
  const set = (group: "tone" | "color", key: string, v: number) =>
    setR((p) => (group === "tone" ? { ...p, tone: { ...p.tone, [key]: v } } : { ...p, color: { ...p.color, [key]: v } }));
  const frame = useCallback(() => {
    if (!src0) return { W: 1, H: 1 };
    const f = geometry({ ...r, geo: { ...r.geo, crop: [0, 0, 1, 1] } }, src0.w, src0.h, 1);
    return { W: f.outW, H: f.outH };
  }, [r, src0]);
  const chooseAspect = (a: number | "orig" | null) => {
    setAspect(a);
    if (a === null || !src0) return;
    const { W, H } = frame();
    const ratio = a === "orig" ? W / H : a;
    setR((p) => ({ ...p, geo: { ...p.geo, crop: fitAspect(p.geo.crop, ratio, W, H) } }));
  };
  const rotate = () => setR((p) => turnRecipe(p, "rot"));
  const flip = () => setR((p) => turnRecipe(p, "flip"));
  /** "Dokument": find the sheet on a small grey copy of the turned picture, then straighten it to its own shape. */
  const findDoc = () => {
    const R0 = rd.current;
    if (!R0 || !src0) return;
    const base: Recipe = { ...ID, geo: { ...ID.geo, rot: r.geo.rot, flipH: r.geo.flipH } };
    const f = geometry(base, src0.w, src0.h, 1);
    const s = Math.min(1, 256 / Math.max(f.outW, f.outH));
    const w = Math.max(8, Math.round(f.outW * s)), h = Math.max(8, Math.round(f.outH * s));
    R0.draw(base, w, h);
    const px = new Uint8Array(w * h * 4);
    R0.gl.readPixels(0, 0, w, h, R0.gl.RGBA, R0.gl.UNSIGNED_BYTE, px);
    const gray = new Uint8Array(w * h);
    for (let y = 0; y < h; y++) for (let x = 0; x < w; x++) {   // GL rows start at the bottom
      const i = ((h - 1 - y) * w + x) * 4;
      gray[y * w + x] = Math.round(0.2126 * px[i] + 0.7152 * px[i + 1] + 0.0722 * px[i + 2]);
    }
    const q = findDocument(gray, w, h);
    setAspect(null);
    if (!q) {
      toast("bad", "Kein Dokument gefunden");
      setPersp(true);
      setR((p) => ({ ...p, geo: { ...p.geo, aspect: null } })); // fix by hand: free shape (also draws the picture again)
      return;
    }
    setPersp(false);
    setR((p) => ({ ...p, geo: { ...p.geo, straighten: 0, persp: q, aspect: docAspect(q, f.outW, f.outH), crop: [0, 0, 1, 1] } }));
  };
  const copyEdit = () => { setCopiedEdit(copyable(r)); toast("ok", "Bearbeitung kopiert"); };
  const reset = () => { setR(ID); setAspect(null); setPersp(false); setPend([]); };
  const cancel = () => (dirty ? setAsk(true) : onDone(false));
  const doSave = async () => {
    if (!src) return;
    if (!save) { onDone(false); return; }
    setBusy(true);
    try { if (await save(r, src)) onDone(true); }
    catch (e) { toast("bad", (e as Error).message); }
    finally { setBusy(false); }
  };

  useEffect(() => {
    const k = (e: KeyboardEvent) => { if (e.key === "Escape" && !ask && !busy && !textDlg) { e.stopPropagation(); cancel(); } };
    window.addEventListener("keydown", k, true);
    return () => window.removeEventListener("keydown", k, true);
  });

  // ---- hold to compare (not while cropping)
  const holdTimer = useRef(0);
  const holdStart = () => { if (tab === "crop" || tab === "markup" || tab === "ai") return; holdTimer.current = window.setTimeout(() => setBefore(true), 120); };
  const holdEnd = () => { clearTimeout(holdTimer.current); setBefore(false); };

  // ---- crop / perspective handles
  const drag = useRef<{ kind: Corner | number; x: number; y: number; crop: number[]; quad: number[] } | null>(null);
  const down = (kind: Corner | number) => (e: RPointerEvent) => {
    e.preventDefault(); e.stopPropagation();
    (e.target as Element).setPointerCapture(e.pointerId);
    drag.current = { kind, x: e.clientX, y: e.clientY, crop: [...r.geo.crop], quad: r.geo.persp ? [...r.geo.persp] : [0, 0, 1, 0, 1, 1, 0, 1] };
  };
  const move = (e: RPointerEvent) => {
    const dr = drag.current;
    if (!dr || !cssW) return;
    const dx = (e.clientX - dr.x) / cssW, dy = (e.clientY - dr.y) / cssH;
    if (typeof dr.kind === "number") {
      const q = [...dr.quad], i = dr.kind;
      q[i * 2] = clamp(dr.quad[i * 2] + dx, 0, 1); q[i * 2 + 1] = clamp(dr.quad[i * 2 + 1] + dy, 0, 1);
      setR((p) => {
        if (!src0) return parseRecipe({ ...p, geo: { ...p.geo, persp: q } });
        const f = geometry({ ...ID, geo: { ...ID.geo, rot: p.geo.rot, flipH: p.geo.flipH } }, src0.w, src0.h, 1);
        return moveQuad(p, q, f.outW, f.outH);
      });
      return;
    }
    let [x0, y0, x1, y1] = dr.crop;
    const MIN = 0.05, k = dr.kind;
    if (k === "move") {
      const w = x1 - x0, h = y1 - y0;
      x0 = clamp(x0 + dx, 0, 1 - w); y0 = clamp(y0 + dy, 0, 1 - h); x1 = x0 + w; y1 = y0 + h;
    } else {
      if (k.includes("w")) x0 = clamp(x0 + dx, 0, x1 - MIN);
      if (k.includes("e")) x1 = clamp(x1 + dx, x0 + MIN, 1);
      if (k.includes("n")) y0 = clamp(y0 + dy, 0, y1 - MIN);
      if (k.includes("s")) y1 = clamp(y1 + dy, y0 + MIN, 1);
      if (aspect !== null) {
        const { W, H } = frame();
        const a = aspect === "orig" ? W / H : aspect;
        // keep the ratio: width leads for corners and side handles, height for top/bottom handles
        if (k === "n" || k === "s") { const w = ((y1 - y0) * H * a) / W, cx = (x0 + x1) / 2; x0 = cx - w / 2; x1 = cx + w / 2; }
        else {
          const h = ((x1 - x0) * W) / a / H;
          if (k.includes("n")) y0 = y1 - h; else if (k.includes("s")) y1 = y0 + h; else { const cy = (y0 + y1) / 2; y0 = cy - h / 2; y1 = cy + h / 2; }
        }
        if (x0 < 0 || y0 < 0 || x1 > 1 || y1 > 1) return;   // would leave the picture: keep the last valid crop
      }
    }
    setR((p) => ({ ...p, geo: { ...p.geo, crop: [x0, y0, x1, y1] } }));
  };
  const up = () => { drag.current = null; };

  // ---- drawing ("Markieren"): points go into the frame (0..1 before crop)
  const strokeRef = useRef<{ mark: Mark & { t: "pen" | "hl" }; lx: number; ly: number } | null>(null);
  const textDrag = useRef<{ i: number; x: number; y: number; moved: boolean } | null>(null);
  const toFrame = (e: RPointerEvent) => {
    const b = mk.current!.getBoundingClientRect(), [x0, y0, x1, y1] = r.geo.crop;
    const u = clamp((e.clientX - b.left) / b.width, 0, 1), v = clamp((e.clientY - b.top) / b.height, 0, 1);
    return { x: x0 + u * (x1 - x0), y: y0 + v * (y1 - y0), px: u * cssW, py: v * cssH };
  };
  // ---- "Wegradieren": strokes in 0..1 of the upright original (the KI tab shows it uncropped)
  const eraseRef = useRef<{ lx: number; ly: number } | null>(null);
  const uv = (e: RPointerEvent) => {
    const b = mk.current!.getBoundingClientRect();
    const u = clamp((e.clientX - b.left) / b.width, 0, 1), v = clamp((e.clientY - b.top) / b.height, 0, 1);
    return { u, v, px: u * cssW, py: v * cssH };
  };
  // ---- zoom (not while cropping): wheel/pinch around the pointer, space+drag or middle button moves, "1:1" back
  const zoomOn = tab !== "crop";
  const [view, setView] = useState<View>(NO_ZOOM);
  const zbox = useRef<HTMLDivElement>(null);
  const zs = useRef({ view, zoomOn, w: cssW, h: cssH });
  zs.current = { view, zoomOn, w: cssW, h: cssH };
  const touches = useRef(new Map<number, { x: number; y: number }>());
  const pinch = useRef<{ d: number; mx: number; my: number } | null>(null);
  const panFrom = useRef<{ x: number; y: number } | null>(null);
  const space = useRef(false);
  useEffect(() => { if (!zoomOn) setView(NO_ZOOM); }, [zoomOn]);
  useEffect(() => { setView(NO_ZOOM); }, [cssW, cssH]);
  /** client point -> point of the unzoomed picture box */
  const local = (cx: number, cy: number) => {
    const b = zbox.current!.getBoundingClientRect(), v = zs.current.view;
    return [cx - (b.left - v.x), cy - (b.top - v.y)] as const;
  };
  useEffect(() => {
    const el = stage.current;
    if (!el) return;
    const wheel = (e: WheelEvent) => {
      const z = zs.current;
      if (!z.zoomOn || !zbox.current || !z.w) return;
      e.preventDefault();
      const [px, py] = local(e.clientX, e.clientY);
      setView(zoomAt(z.view, Math.exp(-e.deltaY * (e.deltaMode === 1 ? 0.05 : 0.002)), px, py, z.w, z.h));
    };
    const key = (e: KeyboardEvent) => {
      const t = e.target as HTMLElement | null;
      if (e.code === "Space" && !(t && (t.isContentEditable || /^(INPUT|TEXTAREA|SELECT|BUTTON)$/.test(t.tagName)))) {
        space.current = e.type === "keydown";
        if (e.type === "keydown") e.preventDefault();
      }
    };
    el.addEventListener("wheel", wheel, { passive: false });
    window.addEventListener("keydown", key);
    window.addEventListener("keyup", key);
    return () => { el.removeEventListener("wheel", wheel); window.removeEventListener("keydown", key); window.removeEventListener("keyup", key); };
  }, []);
  /** a second finger turns the stroke of the first into a pinch: that stroke is dropped */
  const dropStroke = () => {
    if (eraseRef.current) { eraseRef.current = null; setPend((q) => q.slice(0, -1)); }
    if (strokeRef.current) { strokeRef.current = null; setLive(null); }
    textDrag.current = null;
  };
  const two = () => {
    const [a, b] = [...touches.current.values()];
    const [ax, ay] = local(a.x, a.y), [bx, by] = local(b.x, b.y);
    return { d: Math.max(1, Math.hypot(ax - bx, ay - by)), mx: (ax + bx) / 2, my: (ay + by) / 2 };
  };
  const zoomDown = (e: RPointerEvent) => {
    if (!zoomOn || !cssW) return;
    if (e.pointerType === "touch") {
      touches.current.set(e.pointerId, { x: e.clientX, y: e.clientY });
      if (touches.current.size === 2) { e.stopPropagation(); e.preventDefault(); dropStroke(); pinch.current = two(); }
      return;
    }
    if (e.button === 1 || (space.current && e.button === 0)) {
      e.stopPropagation(); e.preventDefault();
      (e.currentTarget as Element).setPointerCapture(e.pointerId);
      panFrom.current = { x: e.clientX, y: e.clientY };
    }
  };
  const zoomMove = (e: RPointerEvent) => {
    if (touches.current.has(e.pointerId)) touches.current.set(e.pointerId, { x: e.clientX, y: e.clientY });
    const p = pinch.current, f = panFrom.current;
    if (p && touches.current.size >= 2) {
      e.stopPropagation();
      const n = two();
      setView((v) => pan(zoomAt(v, n.d / p.d, p.mx, p.my, cssW, cssH), n.mx - p.mx, n.my - p.my, cssW, cssH));
      pinch.current = n;
    } else if (f) {
      e.stopPropagation();
      setView((v) => pan(v, e.clientX - f.x, e.clientY - f.y, cssW, cssH));
      panFrom.current = { x: e.clientX, y: e.clientY };
    }
  };
  const zoomUp = (e: RPointerEvent) => {
    touches.current.delete(e.pointerId);
    if (pinch.current) { e.stopPropagation(); if (touches.current.size < 2) pinch.current = null; }
    if (panFrom.current) { e.stopPropagation(); panFrom.current = null; }
  };
  const markDown = (e: RPointerEvent) => {
    if (pinch.current) return;
    if (tab === "ai") {
      if (!cssW || aiBusy) return;
      e.preventDefault(); e.stopPropagation();
      (e.target as Element).setPointerCapture(e.pointerId);
      const p = uv(e);
      eraseRef.current = { lx: p.px, ly: p.py };
      setPend((q) => [...q, { w: eraseW, pts: [p.u, p.v] }]);
      return;
    }
    if (tab !== "markup" || !cssW) return;
    e.preventDefault(); e.stopPropagation();
    (e.target as Element).setPointerCapture(e.pointerId);
    const p = toFrame(e);
    if (tool === "text") {
      const i = hitText(markupOps(r.markup, r.geo.crop, cssW, cssH), p.px, p.py);
      if (i >= 0) textDrag.current = { i, x: e.clientX, y: e.clientY, moved: false };
      else setTextDlg({ i: null, x: p.x, y: p.y, text: "" });
      return;
    }
    strokeRef.current = { mark: { t: tool, c: color, w: width, pts: [p.x, p.y] }, lx: p.px, ly: p.py };
    setLive(strokeRef.current.mark);
  };
  const markMove = (e: RPointerEvent) => {
    const er = eraseRef.current;
    if (er) {
      const p = uv(e);
      if (Math.hypot(p.px - er.lx, p.py - er.ly) < 2) return;
      er.lx = p.px; er.ly = p.py;
      setPend((q) => {
        const last = q[q.length - 1];
        return last && last.pts.length < 4000 ? [...q.slice(0, -1), { ...last, pts: [...last.pts, p.u, p.v] }] : q;
      });
      return;
    }
    const st = strokeRef.current, td = textDrag.current;
    if (td) {
      if (Math.hypot(e.clientX - td.x, e.clientY - td.y) < 4 && !td.moved) return;
      td.moved = true;
      const p = toFrame(e);
      setR((q) => ({ ...q, markup: q.markup.map((m, k) => (k === td.i && m.t === "text" ? { ...m, x: p.x, y: p.y } : m)) }));
      return;
    }
    if (!st) return;
    const p = toFrame(e);
    if (Math.hypot(p.px - st.lx, p.py - st.ly) < 2 || st.mark.pts.length >= 4000) return;
    st.lx = p.px; st.ly = p.py;
    st.mark = { ...st.mark, pts: [...st.mark.pts, p.x, p.y] };
    setLive(st.mark);
  };
  const markUp = () => {
    if (eraseRef.current) {
      eraseRef.current = null;
      setPend((q) => (q.length ? [...q.slice(0, -1), { ...q[q.length - 1], pts: simplifyPts(q[q.length - 1].pts) }] : q));
      return;
    }
    const st = strokeRef.current, td = textDrag.current;
    strokeRef.current = null; textDrag.current = null;
    if (td) {
      const m = r.markup[td.i];
      if (td.moved) setR((q) => parseRecipe(q));                // rounds the new place
      else if (m && m.t === "text") setTextDlg({ i: td.i, x: m.x, y: m.y, text: m.text });
      return;
    }
    if (st) {
      setLive(null);
      const mark = { ...st.mark, pts: simplifyPts(st.mark.pts) };
      if (!markupFits([...r.markup, mark], eraseOf(r))) { toast("bad", "Zu viele Striche. Lösche erst etwas."); return; }
      setR((q) => parseRecipe({ ...q, markup: [...q.markup, mark] }));
    }
  };
  const textOk = () => {
    const dl = textDlg;
    if (!dl) return;
    const text = dl.text.trim().slice(0, 200);
    setTextDlg(null);
    if (!text) return;
    const next: Mark[] = dl.i === null
      ? [...r.markup, { t: "text", c: color, s: width, x: dl.x, y: dl.y, text }]
      : r.markup.map((m, k) => (k === dl.i && m.t === "text" ? { ...m, text } : m));
    if (!markupFits(next, eraseOf(r))) { toast("bad", "Zu viele Striche. Lösche erst etwas."); return; }
    setR((q) => parseRecipe({ ...q, markup: next }));
  };
  const textDelete = () => {
    const dl = textDlg;
    setTextDlg(null);
    if (dl && dl.i !== null) setR((q) => ({ ...q, markup: q.markup.filter((_m, k) => k !== dl.i) }));
  };

  const applyErase = () => {
    // same rounding as a saved recipe (4 decimals), so the preview is what gets saved
    const next = eraseOf({ ai: parseAi([{ tool: "erase", strokes: [...eraseOf(r), ...pend] }]) });
    if (!markupFits(r.markup, next)) { toast("bad", "Zu viele Striche. Lösche erst etwas."); return; }
    setR((p) => withErase(p, next));
    setPend([]);
  };
  const undoErase = () => (pend.length ? setPend((q) => q.slice(0, -1)) : setR((p) => withErase(p, eraseOf(p).slice(0, -1))));
  const blur = blurOf(r);
  const aiMsg = aiSlow ? "Dauert hier lange – in der App geht es schneller"
    : aiState?.phase === "load" ? `KI-Modell wird vom NAS geladen (${MODEL_MB[aiState.model]} MB) – ${Math.round(aiState.progress * 100)} %`
    : aiState?.phase === "run" ? AI_RUNS[aiState.tool] : null;

  const cropBox = r.geo.crop;
  const quad = r.geo.persp ?? [0, 0, 1, 0, 1, 1, 0, 1];
  const filterName = r.filter?.name ?? null;

  const panel: Record<Tab, ReactNode> = {
    suggest: (
      <div className="ed-strip">
        {/* suggestions change only tone, colour and filter: crop, turn and drawing stay */}
        <Thumb label="Original" src={thumbs["f:none"]} on={isIdentity(copyable(r))} onClick={() => setR(pasteRecipe(r, ID))} />
        <Thumb label="Verbessern" src={thumbs.auto} on={false} onClick={() => rd.current && setR(pasteRecipe(r, autoEnhance(rd.current.histogram())))} />
        {rd.current && suggestions(rd.current.histogram()).map((s) => (
          <Thumb key={s.label} label={s.label} src={thumbs["s:" + s.label]} on={same(copyable(r), copyable(s.recipe))} onClick={() => setR(pasteRecipe(r, s.recipe))} />
        ))}
      </div>
    ),
    crop: (
      <div className="ed-crop">
        <div className="ed-chips">
          {ASPECTS.map((x) => <button key={x.label} className={"chip" + (aspect === x.a ? " on" : "")} onClick={() => chooseAspect(x.a)}>{x.label}</button>)}
        </div>
        <label className="ed-slider">
          <span>Begradigen <b>{r.geo.straighten.toFixed(1)}°</b></span>
          <input type="range" min={-45} max={45} step={0.5} value={r.geo.straighten}
            onChange={(e) => setR((p) => ({ ...p, geo: { ...p.geo, straighten: Number(e.target.value) } }))}
            onDoubleClick={() => setR((p) => ({ ...p, geo: { ...p.geo, straighten: 0 } }))} />
        </label>
        <div className="ed-row">
          <Button variant="ghost" icon={<RotateCw size={18} />} onClick={rotate}>Drehen</Button>
          <Button variant="ghost" icon={<FlipHorizontal2 size={18} />} onClick={flip}>Spiegeln</Button>
          <Button variant={persp ? "tonal" : "ghost"} icon={<Grid2x2 size={18} />} onClick={() => setPersp((x) => !x)}>Perspektive</Button>
          <Button variant="ghost" icon={<ScanLine size={18} />} onClick={findDoc}>Dokument</Button>
        </div>
      </div>
    ),
    adjust: (
      <div className="ed-sliders">
        {SLIDERS.map((s) => {
          const v = (s.group === "tone" ? r.tone : r.color)[s.key as never] as number;
          return (
            <label key={s.key} className="ed-slider">
              <span onDoubleClick={() => set(s.group, s.key, 0)}>{s.label} <b>{v}</b></span>
              <input type="range" min={s.min} max={100} step={1} value={v} onChange={(e) => set(s.group, s.key, Number(e.target.value))}
                onDoubleClick={() => set(s.group, s.key, 0)} />
            </label>
          );
        })}
      </div>
    ),
    filter: (
      <div className="ed-filter">
        <div className="ed-strip">
          <Thumb label="Keiner" src={thumbs["f:none"]} on={!filterName} onClick={() => setR((p) => ({ ...p, filter: null }))} />
          {FILTERS.map((f) => (
            <Thumb key={f.name} label={f.label} src={thumbs["f:" + f.name]} on={filterName === f.name}
              onClick={() => setR((p) => ({ ...p, filter: { name: f.name, amount: p.filter?.name === f.name ? p.filter.amount : 100 } }))} />
          ))}
        </div>
        {r.filter && (
          <label className="ed-slider">
            <span>Stärke <b>{r.filter.amount}</b></span>
            <input type="range" min={0} max={100} step={1} value={r.filter.amount}
              onChange={(e) => setR((p) => ({ ...p, filter: p.filter && { ...p.filter, amount: Number(e.target.value) } }))} />
          </label>
        )}
      </div>
    ),
    markup: (
      <div className="ed-crop">
        <div className="ed-row">
          {([["pen", "Stift", <PenLine size={18} key="i" />], ["hl", "Textmarker", <Highlighter size={18} key="i" />], ["text", "Text", <Type size={18} key="i" />]] as [Tool, string, ReactNode][]).map(([t, label, icon]) => (
            <Button key={t} variant={tool === t ? "tonal" : "ghost"} icon={icon} onClick={() => setTool(t)} aria-pressed={tool === t}>{label}</Button>
          ))}
          <span className="grow" />
          <Button variant="ghost" icon={<Undo2 size={18} />} disabled={!r.markup.length} onClick={() => setR((p) => ({ ...p, markup: p.markup.slice(0, -1) }))}>Rückgängig</Button>
        </div>
        <div className="ed-chips">
          {MARK_COLORS.map((c, i) => (
            <button key={c} className={"ed-swatch" + (color === i ? " on" : "")} style={{ background: c }} aria-label={COLOR_NAMES[i]} aria-pressed={color === i} onClick={() => setColor(i)} />
          ))}
        </div>
        <div className="ed-chips">
          {WIDTHS.map((label, i) => <button key={label} className={"chip" + (width === i ? " on" : "")} onClick={() => setWidth(i)}>{label}</button>)}
        </div>
      </div>
    ),
    ai: (
      <div className="ed-crop">
        <div className="ed-row">
          <span className="small"><b>Wegradieren</b></span>
          <span className="grow" />
          <Button variant="ghost" icon={<Undo2 size={18} />} disabled={aiBusy || (!pend.length && !eraseOf(r).length)} onClick={undoErase}>Rückgängig</Button>
          <Button variant="tonal" icon={<Eraser size={18} />} disabled={aiBusy || !pend.length} onClick={applyErase}>Entfernen</Button>
        </div>
        <div className="ed-chips">
          {WIDTHS.map((label, i) => <button key={label} className={"chip" + (eraseW === i ? " on" : "")} onClick={() => setEraseW(i as 0 | 1 | 2)}>{label}</button>)}
        </div>
        <div className="ed-row">
          <Button variant={blur ? "tonal" : "ghost"} icon={<Aperture size={18} />} aria-pressed={blur > 0}
            onClick={() => setR((p) => withBlur(p, blur ? 0 : 50))}>Hintergrund unscharf</Button>
        </div>
        {blur > 0 && (
          <label className="ed-slider">
            <span>Stärke <b>{blur}</b></span>
            <input type="range" min={1} max={100} step={1} value={blur} onChange={(e) => setR((p) => withBlur(p, Number(e.target.value)))} />
          </label>
        )}
        {aiMsg && <p className="small muted ed-aimsg" role="status">{aiMsg}</p>}
      </div>
    ),
  };

  return (
    <div className="editor" role="dialog" aria-modal="true" aria-label={`${photo.name} bearbeiten`}>
      <div className="ed-bar">
        <Button variant="ghost" icon={<X size={20} />} aria-label="Abbrechen" onClick={cancel} disabled={busy} />
        <span className="grow ellipsis small">Bearbeiten</span>
        {!isIdentity(copyable(r)) && <Button variant="ghost" icon={<ClipboardCopy size={20} />} aria-label="Bearbeitung kopieren" title="Bearbeitung kopieren" onClick={copyEdit} />}
        <Button variant="ghost" onClick={reset} disabled={busy || isIdentity(r)}>Zurücksetzen</Button>
        <Button variant="primary" onClick={doSave} loading={busy} disabled={!ready || !dirty}>Speichern</Button>
      </div>
      <div className={"ed-stage" + (view.s > 1 ? " zoomed" : "")} ref={stage} onPointerDown={holdStart} onPointerUp={holdEnd} onPointerCancel={holdEnd} onPointerLeave={holdEnd}
        onPointerDownCapture={zoomDown} onPointerMoveCapture={zoomMove} onPointerUpCapture={zoomUp} onPointerCancelCapture={zoomUp}>
        {error ? <p className="ed-error">{error}</p> : !ready && <Loading />}
        <div className="ed-canvas" ref={zbox} onPointerMove={move} onPointerUp={up} onPointerCancel={up}
          style={{ width: cssW, height: cssH, visibility: ready ? "visible" : "hidden", transformOrigin: "0 0", transform: view.s > 1 ? `translate(${view.x}px, ${view.y}px) scale(${view.s})` : undefined }}>
          <canvas ref={canvas} />
          <canvas ref={mk} className={"ed-mark" + (tab === "markup" || tab === "ai" ? " on" : "") + (tab === "ai" ? " ai" : "")}
            onPointerDown={markDown} onPointerMove={markMove} onPointerUp={markUp} onPointerCancel={markUp} />
          {ready && tab === "crop" && !persp && !before && (
            <div className="ed-cropbox" style={{ left: `${cropBox[0] * 100}%`, top: `${cropBox[1] * 100}%`, width: `${(cropBox[2] - cropBox[0]) * 100}%`, height: `${(cropBox[3] - cropBox[1]) * 100}%` }}
              onPointerDown={down("move")}>
              {(["nw", "n", "ne", "e", "se", "s", "sw", "w"] as Corner[]).map((c) => <span key={c} className={"ed-h ed-h-" + c} onPointerDown={down(c)} />)}
            </div>
          )}
          {ready && tab === "crop" && persp && (
            <svg className="ed-quad" viewBox="0 0 1 1" preserveAspectRatio="none">
              <polygon points={[0, 1, 2, 3].map((i) => `${quad[i * 2]},${quad[i * 2 + 1]}`).join(" ")} />
            </svg>
          )}
          {ready && tab === "crop" && persp && [0, 1, 2, 3].map((i) => (
            <span key={i} className="ed-h ed-qh" style={{ left: `${quad[i * 2] * 100}%`, top: `${quad[i * 2 + 1] * 100}%` }} onPointerDown={down(i)} />
          ))}
        </div>
        {before && <span className="ed-badge">Original</span>}
        {view.s > 1 && <button className="ed-zoom" onClick={() => setView(NO_ZOOM)} aria-label="Zoom zurück">1:1</button>}
      </div>
      <div className="ed-panel">{ready && panel[tab]}</div>
      <nav className="ed-tabs">
        {([["suggest", "Vorschläge", <Sparkles size={20} key="i" />], ["crop", "Zuschneiden", <Crop size={20} key="i" />],
          ["adjust", "Anpassen", <SlidersHorizontal size={20} key="i" />], ["filter", "Filter", <Palette size={20} key="i" />],
          ["markup", "Markieren", <PenLine size={20} key="i" />], ["ai", "KI", <WandSparkles size={20} key="i" />]] as [Tab, string, ReactNode][]).map(([t, label, icon]) => (
          <button key={t} className={tab === t ? "on" : ""} onClick={() => { setTab(t); setPersp(false); }} aria-pressed={tab === t}>{icon}<span>{label}</span></button>
        ))}
      </nav>
      <Dialog open={ask} onClose={() => setAsk(false)} title="Änderungen verwerfen?"
        footer={<><Button onClick={() => setAsk(false)}>Weiter bearbeiten</Button><Button variant="danger" onClick={() => onDone(false)}>Verwerfen</Button></>}>
        <p className="muted" style={{ margin: 0 }}>Deine Änderungen an diesem Foto gehen verloren.</p>
      </Dialog>
      <Dialog open={!!textDlg} onClose={() => setTextDlg(null)} title={textDlg?.i === null ? "Text" : "Text ändern"}
        footer={<>
          {textDlg?.i !== null && <Button variant="danger" onClick={textDelete}>Löschen</Button>}
          <Button onClick={() => setTextDlg(null)}>Abbrechen</Button>
          <Button variant="primary" onClick={textOk} disabled={!textDlg?.text.trim()}>OK</Button>
        </>}>
        <Input autoFocus maxLength={200} value={textDlg?.text ?? ""} aria-label="Text"
          onChange={(e) => { const v = e.target.value; setTextDlg((x) => x && { ...x, text: v }); }}
          onKeyDown={(e) => { if (e.key === "Enter") textOk(); }} />
      </Dialog>
    </div>
  );
}

function Thumb({ label, src, on, onClick }: { label: string; src?: string; on: boolean; onClick: () => void }) {
  return (
    <button className={"ed-thumb" + (on ? " on" : "")} onClick={onClick}>
      <span className="ed-thumb-img">{src ? <img src={src} alt="" /> : <Wand2 size={20} />}</span>
      <span className="small">{label}</span>
    </button>
  );
}
