/**
 * Video edit in the browser (Stufe 3) with mediabunny (MPL-2.0): reads the video straight from the encrypted store
 * (the service worker answers Range requests), writes H.264/AAC MP4 into a private OPFS file that is deleted right after
 * the upload or a cancel. Locked-folder videos never come here (canEditVideo); a still needs no file (grabFrame).
 */
import {
  ALL_FORMATS, BlobSource, CanvasSink, Conversion, ConversionCanceledError, Input, Mp4OutputFormat, Output,
  QUALITY_HIGH, StreamTarget, UrlSource, canEncodeVideo, type CropRectangle, type InputVideoTrack, type Rotation,
} from "mediabunny";
import { ApiError } from "@ui/api";
import { hasSound, soundLost, videoDuration, videoOut, type VideoRecipe } from "./videoRecipe";
import { canEditInBrowser, tempDir } from "./videoTemp";

export { canEditInBrowser, clearVideoTemp } from "./videoTemp";
const NOPE = "Dieses Video kann der Browser nicht bearbeiten.";
const ABORTED = "Abgebrochen";
const NO_SOUND = "Den Ton dieses Videos kann der Browser nicht bearbeiten. Mit „Ton aus“ geht es.";

/** The picture as shown after the recipe's turn: width, height. `dw`/`dh` = display size (container rotation applied). */
const turned = (r: VideoRecipe, dw: number, dh: number) => (r.rot % 180 ? [dh, dw] : [dw, dh]);

function cropRect(r: VideoRecipe, dw: number, dh: number): CropRectangle {
  const [W, H] = turned(r, dw, dh);
  const o = videoOut(r, dw, dh);
  return {
    left: Math.max(0, Math.min(W - o.w, Math.floor(W * r.crop[0]))),
    top: Math.max(0, Math.min(H - o.h, Math.floor(H * r.crop[1]))),
    width: o.w, height: o.h,
  };
}

async function videoTrack(input: Input): Promise<InputVideoTrack> {
  let vt: InputVideoTrack | null = null;
  try { vt = await input.getPrimaryVideoTrack(); } catch { throw new ApiError(0, NOPE); }
  if (!vt || !(await vt.canDecode())) throw new ApiError(0, NOPE);
  return vt;
}

export type VideoExport = { file: File; w: number; h: number; dur: number; done: () => Promise<void> };

/** Makes the edited video. `onProgress` 0..1. Call `done()` after the upload (or on an error) to delete the temp file. */
export async function exportVideo(srcUrl: string, r: VideoRecipe, onProgress: (f: number) => void,
                                  signal: AbortSignal): Promise<VideoExport> {
  if (!canEditInBrowser()) throw new ApiError(0, NOPE);
  const dir = await tempDir();
  const name = `${Date.now()}-${Math.random().toString(36).slice(2)}.mp4`;
  const fh = await dir.getFileHandle(name, { create: true });
  const ws = await fh.createWritable();
  const done = async () => { await dir.removeEntry(name).catch(() => {}); };
  const input = new Input({ source: new UrlSource(srcUrl), formats: ALL_FORMATS });
  let conv: Conversion | null = null;
  const stop = () => { void conv?.cancel(); };
  signal.addEventListener("abort", stop);
  try {
    if (signal.aborted) throw new ApiError(-1, ABORTED);
    const vt = await videoTrack(input);
    const dw = vt.displayWidth, dh = vt.displayHeight;
    const o = videoOut(r, dw, dh);
    if (!(await canEncodeVideo("avc", { width: o.w, height: o.h }))) throw new ApiError(0, NOPE);
    const srcDur = await input.computeDuration();
    const output = new Output({ format: new Mp4OutputFormat(), target: new StreamTarget(ws as unknown as WritableStream, { chunked: true }) });
    let base: number | null = null;
    conv = await Conversion.init({
      input, output, tracks: "primary",
      trim: r.trim ? { start: r.trim[0], end: r.trim[1] } : undefined,
      video: {
        rotate: r.rot as Rotation, crop: cropRect(r, dw, dh), width: o.w, height: o.h, fit: "fill",
        codec: "avc", quality: QUALITY_HIGH, forceTranscode: true, allowTransformationMetadata: false,
        // tempo: stretch the time stamps from the first frame on (sound is dropped at speed != 1, see hasSound)
        process: r.speed === 1 ? undefined : (s) => {
          base ??= s.timestamp;
          s.setTimestamp(base + (s.timestamp - base) / r.speed);
          s.setDuration(s.duration / r.speed);
          return s;
        },
      },
      audio: hasSound(r) ? { codec: "aac" } : { discard: true },
    });
    if (!conv.isValid) throw new ApiError(0, NOPE);
    if (soundLost(r, conv.discardedTracks)) throw new ApiError(0, NO_SOUND);
    if (signal.aborted) throw new ApiError(-1, ABORTED);
    conv.onProgress = (p) => onProgress(Math.max(0, Math.min(1, p)));
    await conv.execute();
    const file = await fh.getFile();
    return { file, w: o.w, h: o.h, dur: videoDuration(r, srcDur), done };
  } catch (e) {
    await ws.abort().catch(() => {});
    await done();
    if (e instanceof ConversionCanceledError || signal.aborted) throw new ApiError(-1, ABORTED);
    if (e instanceof ApiError) throw e;
    throw new ApiError(0, NOPE);
  } finally {
    signal.removeEventListener("abort", stop);
    input.dispose();
  }
}

async function toJpeg(canvas: HTMLCanvasElement | OffscreenCanvas): Promise<Uint8Array> {
  const blob = "convertToBlob" in canvas
    ? await canvas.convertToBlob({ type: "image/jpeg", quality: 0.92 })
    : await new Promise<Blob | null>((res) => canvas.toBlob(res, "image/jpeg", 0.92));
  if (!blob) throw new ApiError(0, NOPE);
  return new Uint8Array(await blob.arrayBuffer());
}

/** One picture of the video at `t` seconds (source time), turned and cropped like the recipe; `maxSide` scales down. */
export async function grabFrame(src: string | Blob, r: VideoRecipe, t: number,
                                maxSide?: number): Promise<{ jpeg: Uint8Array; w: number; h: number }> {
  const input = new Input({ source: typeof src === "string" ? new UrlSource(src) : new BlobSource(src), formats: ALL_FORMATS });
  try {
    const vt = await videoTrack(input);
    const dw = vt.displayWidth, dh = vt.displayHeight;
    const o = videoOut(r, dw, dh);
    const f = maxSide ? Math.min(1, maxSide / Math.max(o.w, o.h)) : 1;
    const w = Math.max(1, Math.round(o.w * f)), h = Math.max(1, Math.round(o.h * f));
    const sink = new CanvasSink(vt, {
      rotation: ((vt.rotation + r.rot) % 360) as Rotation, crop: cropRect(r, dw, dh), width: w, height: h, fit: "fill",
    });
    const start = await vt.getFirstTimestamp().catch(() => 0);
    const wc = (await sink.getCanvas(Math.max(start, t))) ?? (await sink.getCanvas(start));
    if (!wc) throw new ApiError(0, NOPE);
    return { jpeg: await toJpeg(wc.canvas), w, h };
  } catch (e) {
    if (e instanceof ApiError) throw e;
    throw new ApiError(0, NOPE);
  } finally {
    input.dispose();
  }
}
