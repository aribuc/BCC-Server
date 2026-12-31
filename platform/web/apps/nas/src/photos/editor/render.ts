/* BCC editor: WebGL2 renderer for the preview and the full-size export. The shaders are shared with the Gallerie app. */
import { colorMatrix, effects, geometry, markupOps, toneLut, type Hist, type Recipe } from "./recipe";
import { copyExif } from "./exif";
import { drawMarkup } from "./markup";
import type { AiState } from "./aiRun";
import VERT from "./shaders/edit.vert.glsl?raw";
import FRAG from "./shaders/edit.frag.glsl?raw";

type AnyCanvas = HTMLCanvasElement | OffscreenCanvas;

function compile(gl: WebGL2RenderingContext, type: number, src: string): WebGLShader {
  const s = gl.createShader(type)!;
  gl.shaderSource(s, src);
  gl.compileShader(s);
  if (!gl.getShaderParameter(s, gl.COMPILE_STATUS)) throw new Error("shader: " + gl.getShaderInfoLog(s));
  return s;
}

/** 4x5 row-major colour matrix -> column-major mat4 + offset vec4 */
function splitColor(m: number[]): { mat: Float32Array; off: Float32Array } {
  const mat = new Float32Array(16);
  for (let i = 0; i < 4; i++) for (let j = 0; j < 4; j++) mat[j * 4 + i] = m[i * 5 + j];
  return { mat, off: new Float32Array([m[4], m[9], m[14], m[19]]) };
}

export class Renderer {
  readonly gl: WebGL2RenderingContext;
  private prog: WebGLProgram;
  private src: WebGLTexture;
  private lut: WebGLTexture;
  private u: Record<string, WebGLUniformLocation | null> = {};
  private srcW = 0;
  private srcH = 0;
  private orientation = 1;
  private hist: Hist | null = null;
  /** largest output tile the GPU can draw in one go */
  readonly maxTile: number;
  readonly maxTexture: number;

  constructor(readonly canvas: AnyCanvas) {
    const gl = canvas.getContext("webgl2", { premultipliedAlpha: false, preserveDrawingBuffer: true, antialias: false }) as WebGL2RenderingContext | null;
    if (!gl) throw new Error("WebGL2 fehlt");
    this.gl = gl;
    const p = gl.createProgram()!;
    gl.attachShader(p, compile(gl, gl.VERTEX_SHADER, VERT));
    gl.attachShader(p, compile(gl, gl.FRAGMENT_SHADER, FRAG));
    gl.linkProgram(p);
    if (!gl.getProgramParameter(p, gl.LINK_STATUS)) throw new Error("program: " + gl.getProgramInfoLog(p));
    this.prog = p;
    for (const n of ["uSrc", "uLut", "uM", "uColor", "uColorOff", "uFx", "uFx2", "uTexel", "uTile", "uTileH"]) this.u[n] = gl.getUniformLocation(p, n);
    this.src = gl.createTexture()!;
    this.lut = gl.createTexture()!;
    const vp = gl.getParameter(gl.MAX_VIEWPORT_DIMS) as Int32Array;
    this.maxTile = Math.min(4096, vp[0], vp[1], gl.getParameter(gl.MAX_RENDERBUFFER_SIZE) as number);
    this.maxTexture = gl.getParameter(gl.MAX_TEXTURE_SIZE) as number;
  }

  /** Picture to edit. `orientation` is the EXIF value still to apply (1 when the decoder already turned it). */
  setSource(bmp: ImageBitmap, orientation: number): void {
    const gl = this.gl;
    this.srcW = bmp.width; this.srcH = bmp.height; this.orientation = orientation; this.hist = null;
    gl.bindTexture(gl.TEXTURE_2D, this.src);
    gl.pixelStorei(gl.UNPACK_FLIP_Y_WEBGL, false);
    gl.pixelStorei(gl.UNPACK_PREMULTIPLY_ALPHA_WEBGL, false);
    gl.texImage2D(gl.TEXTURE_2D, 0, gl.RGBA8, gl.RGBA, gl.UNSIGNED_BYTE, bmp);
    gl.generateMipmap(gl.TEXTURE_2D);
    gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MIN_FILTER, gl.LINEAR_MIPMAP_LINEAR);
    gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MAG_FILTER, gl.LINEAR);
    gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_WRAP_S, gl.CLAMP_TO_EDGE);
    gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_WRAP_T, gl.CLAMP_TO_EDGE);
    this.hist = histogramOf(bmp);
  }

  get sourceSize(): { w: number; h: number; orientation: number } { return { w: this.srcW, h: this.srcH, orientation: this.orientation }; }

  /** Whole picture into the canvas at w x h (preview). */
  draw(r: Recipe, w: number, h: number): void {
    if (this.canvas.width !== w) this.canvas.width = w;
    if (this.canvas.height !== h) this.canvas.height = h;
    const g = geometry(r, this.srcW, this.srcH, this.orientation);
    this.pass(r, g.m, w, h, 0, 0, w, h, Math.max(1, g.outW / w));
  }

  /** One tile of the full-size output (canvas is resized to the tile). */
  drawTile(r: Recipe, m: number[], outW: number, outH: number, x: number, y: number, tw: number, th: number): void {
    if (this.canvas.width !== tw) this.canvas.width = tw;
    if (this.canvas.height !== th) this.canvas.height = th;
    this.pass(r, m, outW, outH, x, y, tw, th, 1);
  }

  /** Histogram of the unedited picture (for "Verbessern" and the suggestions). */
  histogram(): Hist {
    return this.hist ?? { r: new Uint32Array(256), g: new Uint32Array(256), b: new Uint32Array(256), l: new Uint32Array(256) };
  }

  private pass(r: Recipe, m: number[], outW: number, outH: number, x: number, y: number, tw: number, th: number, texelScale: number): void {
    const gl = this.gl;
    gl.viewport(0, 0, tw, th);
    gl.useProgram(this.prog);
    gl.activeTexture(gl.TEXTURE0);
    gl.bindTexture(gl.TEXTURE_2D, this.src);
    gl.uniform1i(this.u.uSrc, 0);
    gl.activeTexture(gl.TEXTURE1);
    gl.bindTexture(gl.TEXTURE_2D, this.lut);
    gl.pixelStorei(gl.UNPACK_ALIGNMENT, 1);
    gl.texImage2D(gl.TEXTURE_2D, 0, gl.R8, 256, 1, 0, gl.RED, gl.UNSIGNED_BYTE, toneLut(r));
    gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MIN_FILTER, gl.LINEAR);
    gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MAG_FILTER, gl.LINEAR);
    gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_WRAP_S, gl.CLAMP_TO_EDGE);
    gl.uniform1i(this.u.uLut, 1);
    gl.uniformMatrix3fv(this.u.uM, true, new Float32Array(m));
    const c = splitColor(colorMatrix(r));
    gl.uniformMatrix4fv(this.u.uColor, false, c.mat);
    gl.uniform4fv(this.u.uColorOff, c.off);
    const e = effects(r);
    gl.uniform4f(this.u.uFx, e.shadows, e.highlights, e.pop, e.vignette);
    gl.uniform4f(this.u.uFx2, e.sharpen, e.denoise, e.skin, e.blue);
    gl.uniform2f(this.u.uTexel, texelScale / this.srcW, texelScale / this.srcH);
    gl.uniform4f(this.u.uTile, x, y, outW, outH);
    gl.uniform1f(this.u.uTileH, th);
    gl.drawArrays(gl.TRIANGLES, 0, 3);
  }
}

function histogramOf(bmp: ImageBitmap): Hist {
  const s = Math.min(1, 256 / Math.max(bmp.width, bmp.height));
  const w = Math.max(1, Math.round(bmp.width * s)), h = Math.max(1, Math.round(bmp.height * s));
  const c = new OffscreenCanvas(w, h).getContext("2d", { willReadFrequently: true })!;
  c.drawImage(bmp, 0, 0, w, h);
  const d = c.getImageData(0, 0, w, h).data;
  const out: Hist = { r: new Uint32Array(256), g: new Uint32Array(256), b: new Uint32Array(256), l: new Uint32Array(256) };
  for (let i = 0; i < d.length; i += 4) {
    out.r[d[i]]++; out.g[d[i + 1]]++; out.b[d[i + 2]]++;
    out.l[Math.round(0.2126 * d[i] + 0.7152 * d[i + 1] + 0.0722 * d[i + 2])]++;
  }
  return out;
}

/** Decodes a JPEG upright (the browser applies the EXIF turn), shrunk only if the GPU cannot hold it. */
export async function decodeUpright(bytes: Uint8Array, maxTexture: number): Promise<ImageBitmap> {
  const blob = new Blob([bytes as BlobPart], { type: "image/jpeg" });
  const bmp = await createImageBitmap(blob, { imageOrientation: "from-image" });
  if (bmp.width <= maxTexture && bmp.height <= maxTexture) return bmp;
  const s = maxTexture / Math.max(bmp.width, bmp.height);
  const small = await createImageBitmap(bmp, { resizeWidth: Math.floor(bmp.width * s), resizeHeight: Math.floor(bmp.height * s), resizeQuality: "high" });
  bmp.close();
  return small;
}

/**
 * Full-size edited JPEG (quality 92) of `src` with `r`, drawn in tiles when larger than the GPU allows.
 * KI steps (`r.ai`) run first on the upright original. The original's EXIF (date, place, camera) is carried over with orientation 1 and the new size.
 */
export async function exportJpeg(src: Uint8Array, r: Recipe, onAi?: (s: AiState) => void): Promise<{ jpeg: Uint8Array; w: number; h: number }> {
  const glCanvas = new OffscreenCanvas(1, 1);
  const rd = new Renderer(glCanvas);
  let bmp = await decodeUpright(src, rd.maxTexture);
  try {
    if (r.ai.length) {   // KI first, on the upright original at full size (aiRun is big: loaded only here)
      const { applyAi } = await import("./aiRun");
      const done = await applyAi(bmp, r.ai, onAi);
      bmp.close();
      bmp = done;
    }
    rd.setSource(bmp, 1);
    const g = geometry(r, bmp.width, bmp.height, 1);
    const out = new OffscreenCanvas(g.outW, g.outH);
    const ctx = out.getContext("2d")!;
    const T = rd.maxTile;
    for (let y = 0; y < g.outH; y += T) {
      for (let x = 0; x < g.outW; x += T) {
        const tw = Math.min(T, g.outW - x), th = Math.min(T, g.outH - y);
        rd.drawTile(r, g.m, g.outW, g.outH, x, y, tw, th);
        // a lost GPU context gives black tiles: stop instead of saving a broken picture
        if (rd.gl.isContextLost()) throw new Error("Die Grafikkarte hat abgebrochen. Bitte nochmal speichern.");
        ctx.drawImage(glCanvas, 0, 0, tw, th, x, y, tw, th);
      }
    }
    drawMarkup(ctx, markupOps(r.markup, r.geo.crop, g.outW, g.outH));   // drawing goes on top of the finished picture
    const blob = await out.convertToBlob({ type: "image/jpeg", quality: 0.92 });
    const jpeg = new Uint8Array(await blob.arrayBuffer());
    return { jpeg: copyExif(src, jpeg, g.outW, g.outH), w: g.outW, h: g.outH };
  } finally {
    bmp.close();
    rd.gl.getExtension("WEBGL_lose_context")?.loseContext();
  }
}
