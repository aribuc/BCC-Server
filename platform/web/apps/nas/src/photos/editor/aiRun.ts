/*
 * KI steps on a picture: erase with LaMa on the NAS (only the 512 x 512 cut-out goes there); in the browser background blur and
 * portrait light (MODNet finds the person) and a new sky (sky model). Light and sky are only set in the app, see Gallerie. Input and output are
 * upright bitmaps of the same size; the GPU renderer then does everything else of the recipe.
 */
import { blurRadius, boxBlur3, composite, cropMask, ERASE_SIDE, eraseCrop, eraseEdge, growSky, hasPerson, headOf, lightMix, memoErase,
  modnetSize, packErase, SKY_SIDE, skyInfo, skyMix, strokeMask, unpackErase, type AiStep } from "./ai";
import { forgetModel, loadModel, type ModelName } from "./models";
import type { AiJob, AiReply } from "./aiWorker";

export type AiState = { phase: "load"; model: ModelName; progress: number } | { phase: "run"; tool: AiStep["tool"] } | { phase: "slow" } | { phase: "noPerson" } | { phase: "noSky" };

type JobIn = AiJob extends infer J ? (J extends AiJob ? Omit<J, "id" | "model"> : never) : never;

let worker: Worker | null = null;
let nextId = 1;
const sent = new Set<string>();
const waiting = new Map<number, (r: AiReply) => void>();

/** The model's bytes, or null when the worker already has its session (then nothing is loaded again). */
async function need(name: ModelName, onState: (s: AiState) => void): Promise<Uint8Array | null> {
  return sent.has(name) ? null : loadModel(name, (p) => onState({ phase: "load", model: name, progress: p }));
}

function call(job: JobIn, name: ModelName, model: Uint8Array | null): Promise<Uint8Array | Float32Array> {
  if (!worker) {
    worker = new Worker(new URL("./aiWorker.ts", import.meta.url), { type: "module" });
    worker.onmessage = (e: MessageEvent<AiReply>) => { waiting.get(e.data.id)?.(e.data); waiting.delete(e.data.id); };
    worker.onerror = (e) => { for (const f of waiting.values()) f({ id: 0, ok: false, error: e.message || "KI-Fehler" }); waiting.clear(); worker?.terminate(); worker = null; sent.clear(); };
  }
  const id = nextId++;
  // the model goes over once per worker; after that the worker keeps its session
  const first = !sent.has(name);
  if (first && !model) return Promise.reject(new Error("The model is missing"));
  sent.add(name);
  const msg = { ...job, id, model: first ? model : null } as AiJob;
  return new Promise((ok, bad) => {
    // once the worker has its session, the page drops its copy of the model (LaMa is about 200 MB)
    waiting.set(id, (r) => (r.ok ? (forgetModel(name), ok(r.data)) : (sent.delete(name), bad(new Error(r.error)))));
    worker!.postMessage(msg);
  });
}

function pixels(bmp: ImageBitmap | OffscreenCanvas, w: number, h: number): ImageData {
  const c = new OffscreenCanvas(w, h).getContext("2d", { willReadFrequently: true })!;
  c.imageSmoothingQuality = "high";
  c.drawImage(bmp, 0, 0, w, h);
  return c.getImageData(0, 0, w, h);
}

/** Rows per strip when writing scaled-up results into the picture (keeps the extra memory small on big photos). */
const STRIP = 256;
/** The background is blurred on a copy with at most this long side, then scaled up (same as the app). */
const BLUR_SIDE = 2048;

/** A part of the picture, scaled (high quality) — without a full-size copy. */
function scaled(rgba: ImageData, x: number, y: number, w: number, h: number, sw: number, sh: number): Promise<ImageBitmap> {
  return createImageBitmap(rgba, x, y, w, h, { resizeWidth: sw, resizeHeight: sh, resizeQuality: "high" });
}

/** Draws each source scaled to w x h, one strip of rows at a time; `f` gets each source's strip pixels and the first row. */
function strips(srcs: (ImageBitmap | OffscreenCanvas)[], w: number, h: number, f: (px: Uint8ClampedArray[], y0: number, rows: number) => void): void {
  const cs = srcs.map(() => {
    const c = new OffscreenCanvas(w, Math.min(STRIP, h)).getContext("2d", { willReadFrequently: true })!;
    c.imageSmoothingQuality = "high";
    return c;
  });
  for (let y = 0; y < h; y += STRIP) {
    const rows = Math.min(STRIP, h - y);
    f(cs.map((c, i) => { c.clearRect(0, 0, w, STRIP); c.drawImage(srcs[i], 0, -y, w, h); return c.getImageData(0, 0, w, rows).data; }), y, rows);
  }
}

/** LaMa takes exactly 512 x 512. */
const LAMA = ERASE_SIDE;

/** Sends the cut-out to the NAS eraser (bcc-inpaint) and gets the filled RGB back. */
async function eraseOnServer(job: Uint8Array): Promise<Uint8Array> {
  let r: Response;
  try {
    r = await fetch("/api/edit/erase", { method: "POST", credentials: "same-origin", body: job as BodyInit,
      headers: { "X-BCC-Request": "1", "Content-Type": "application/octet-stream" } });
  } catch {
    throw new Error("Erasing needs a connection to the server.");
  }
  if (!r.ok) {
    const detail = await r.json().then((j: { detail?: unknown }) => (typeof j.detail === "string" ? j.detail : ""), () => "");
    throw new Error(detail || (r.status === 429 ? "The eraser is busy right now." : "The eraser is not available right now."));
  }
  return new Uint8Array(await r.arrayBuffer());
}

/** Same cut-out + mask again -> kept answer (key: SHA-256 of the job, computed here, never sent). */
const eraseKept = memoErase(eraseOnServer, async (job) =>
  Array.from(new Uint8Array(await crypto.subtle.digest("SHA-256", job as BufferSource)), (x) => x.toString(16).padStart(2, "0")).join(""));

async function erase(rgba: ImageData, strokes: Parameters<typeof strokeMask>[0], onState: (s: AiState) => void): Promise<void> {
  const { width: w, height: h, data } = rgba;
  const full = strokeMask(strokes, w, h), crop = eraseCrop(full, w, h);
  if (!crop) return;
  onState({ phase: "run", tool: "erase" });
  // the server sees only the crop around the hole, scaled to 512 x 512; the hole grows a little and gets a soft edge
  const c = { ...crop, sw: LAMA, sh: LAMA }, n = LAMA * LAMA;
  const part = await scaled(rgba, c.x, c.y, c.w, c.h, LAMA, LAMA);
  const small = pixels(part, LAMA, LAMA).data;
  part.close();
  const edge = eraseEdge(cropMask(full, w, c), LAMA, LAMA);
  const res = new ImageData(unpackErase(await eraseKept(packErase(small, edge.mask))), LAMA, LAMA);
  const al = new ImageData(LAMA, LAMA);
  for (let i = 0; i < n; i++) { al.data[4 * i] = edge.alpha[i]; al.data[4 * i + 3] = 255; }
  const rc = new OffscreenCanvas(LAMA, LAMA), ac = new OffscreenCanvas(LAMA, LAMA);
  rc.getContext("2d")!.putImageData(res, 0, 0);
  ac.getContext("2d")!.putImageData(al, 0, 0);
  // back to crop size (strip by strip) and mixed in: full inside the hole, fading out at the edge
  strips([rc, ac], c.w, c.h, ([big, g], y0, rows) => {
    for (let y = 0; y < rows; y++) for (let x = 0; x < c.w; x++) {
      const p = (c.y + y0 + y) * w + c.x + x, k = 4 * (y * c.w + x);
      const a = full[p] === 0 ? 255 : g[k];
      if (a === 0) continue;
      for (let j = 0; j < 3; j++) data[4 * p + j] = Math.floor((data[4 * p + j] * (255 - a) + big[k + j] * a + 127) / 255);
    }
  });
}

type Mask = { data: Uint8Array; w: number; h: number; small: Uint8ClampedArray };

/** Runs a model that answers with one mask; null = it found nothing. Input: (colour / 255 - mean) / std. */
async function findMask(rgba: ImageData, name: ModelName, [w, h]: [number, number], mean: number[], std: number[], onState: (s: AiState) => void): Promise<Mask | null> {
  const model = await need(name, onState), n = w * h;
  const sm = await scaled(rgba, 0, 0, rgba.width, rgba.height, w, h);
  const small = pixels(sm, w, h).data;
  sm.close();
  const input = new Float32Array(3 * n);
  for (let i = 0; i < n; i++) for (let c = 0; c < 3; c++) input[c * n + i] = (small[4 * i + c] / 255 - mean[c]) / std[c];
  const a = await call({ name, input, w, h }, name, model);
  const data = new Uint8Array(n);
  for (let i = 0; i < n; i++) data[i] = Math.round(Math.min(1, Math.max(0, a[i])) * 255);
  return hasPerson(data) ? { data, w, h, small } : null;
}
const HALF = [0.5, 0.5, 0.5];
const findPerson = (rgba: ImageData, onState: (s: AiState) => void) => findMask(rgba, "modnet", modnetSize(rgba.width, rgba.height), HALF, HALF, onState);

/** A mask as a grey picture, for strips(). */
function grey(data: Uint8Array, w: number, h: number): OffscreenCanvas {
  const g = new ImageData(w, h);
  for (let i = 0; i < w * h; i++) { g.data[4 * i] = data[i]; g.data[4 * i + 3] = 255; }
  const c = new OffscreenCanvas(w, h);
  c.getContext("2d")!.putImageData(g, 0, 0);
  return c;
}
const red = (px: Uint8ClampedArray): Uint8Array => Uint8Array.from({ length: px.length / 4 }, (_, i) => px[4 * i]);

async function blur(rgba: ImageData, amount: number, person: Mask): Promise<void> {
  const { width: w, height: h, data } = rgba;
  // background: blurred on a smaller copy (radius scaled the same way), then scaled up
  const k = Math.min(1, BLUR_SIDE / Math.max(w, h));
  const bw = Math.max(1, Math.round(w * k)), bh = Math.max(1, Math.round(h * k));
  const bs = await scaled(rgba, 0, 0, w, h, bw, bh);
  const bpx = pixels(bs, bw, bh);
  bs.close();
  bpx.data.set(boxBlur3(bpx.data, bw, bh, blurRadius(amount, bw, bh)));
  const bc = new OffscreenCanvas(bw, bh);
  bc.getContext("2d")!.putImageData(bpx, 0, 0);
  // alpha and background up to full size and mixed in, strip by strip
  strips([bc, grey(person.data, person.w, person.h)], w, h, ([b, g], y0, rows) => {
    const o = data.subarray(4 * y0 * w, 4 * (y0 + rows) * w);
    o.set(composite(o, b, red(g)));
  });
}

/** Applies the KI steps to an upright picture; returns a new bitmap of the same size. */
export async function applyAi(bmp: ImageBitmap, ai: AiStep[], onState: (s: AiState) => void = () => {}): Promise<ImageBitmap> {
  const slow = setTimeout(() => onState({ phase: "slow" }), 20_000);
  try {
    const rgba = pixels(bmp, bmp.width, bmp.height), { width: w, height: h, data } = rgba;
    let person: Mask | null | undefined;      // blur and light share it
    for (const s of ai) {
      if (s.tool === "erase") { await erase(rgba, s.strokes, onState); continue; }
      if (s.tool === "sky") {
        const m = await findMask(rgba, "sky", [SKY_SIDE, SKY_SIDE], [0.485, 0.456, 0.406], [0.229, 0.224, 0.225], onState);
        if (!m) { onState({ phase: "noSky" }); continue; }
        onState({ phase: "run", tool: "sky" });
        const info = skyInfo(m.small, m.data, m.w, m.h);
        strips([grey(m.data, m.w, m.h), grey(growSky(m.data, m.w, m.h), m.w, m.h)], w, h, ([a, b], y0, rows) =>
          skyMix(data.subarray(4 * y0 * w, 4 * (y0 + rows) * w), red(a), red(b), w, h, y0, s.look, s.amount, info));
        continue;
      }
      onState({ phase: "run", tool: s.tool });
      if (person === undefined) { person = await findPerson(rgba, onState); if (!person) onState({ phase: "noPerson" }); }
      if (!person) continue;
      if (s.tool === "blur") await blur(rgba, s.amount, person);
      else {
        const at = s.at ?? headOf(person.data, person.w, person.h);
        strips([grey(person.data, person.w, person.h)], w, h, ([a], y0, rows) =>
          lightMix(data.subarray(4 * y0 * w, 4 * (y0 + rows) * w), red(a), w, h, y0, s.amount, at));
      }
    }
    return await createImageBitmap(rgba);
  } finally {
    clearTimeout(slow);
  }
}
