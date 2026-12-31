/** Measures the sharpness of 256px previews off the main thread. In: {req, bitmap}; out: {req, score|null}. */
import { sharpness } from "./cleanup";

const scope = self as unknown as { onmessage: ((e: MessageEvent) => void) | null; postMessage(m: unknown): void };

scope.onmessage = (e: MessageEvent<{ req: number; bitmap: ImageBitmap }>) => {
  const { req, bitmap } = e.data;
  try {
    const w = bitmap.width, h = bitmap.height;
    const c = new OffscreenCanvas(w, h);
    const ctx = c.getContext("2d", { willReadFrequently: true })!;
    ctx.drawImage(bitmap, 0, 0);
    const px = ctx.getImageData(0, 0, w, h).data;
    const gray = new Uint8Array(w * h);
    for (let i = 0; i < gray.length; i++) gray[i] = (px[i * 4] * 77 + px[i * 4 + 1] * 150 + px[i * 4 + 2] * 29) >> 8;
    scope.postMessage({ req, score: sharpness(gray, w, h) });
  } catch { scope.postMessage({ req, score: null }); } finally { bitmap.close(); }
};
