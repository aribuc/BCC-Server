/*
 * KI models for the editor (Stufe 4). They come only from the own server (/updates/models.json + /updates/models/<file>),
 * are checked against the SHA-256 in that list and kept in the Cache Storage. A wrong checksum is never used or kept.
 */
export type ModelName = "modnet" | "sky";
interface Entry { file: string; sha256: string; size: number }

const CACHE = "bcc-models";
const hex = (b: ArrayBuffer) => Array.from(new Uint8Array(b), (x) => x.toString(16).padStart(2, "0")).join("");

export async function checkSha(bytes: Uint8Array, want: string): Promise<boolean> {
  return hex(await crypto.subtle.digest("SHA-256", bytes as BufferSource)) === want.toLowerCase();
}

/** Reads a response body with progress 0..1 (size from the model list). */
async function readAll(res: Response, size: number, onProgress: (f: number) => void): Promise<Uint8Array> {
  if (!res.body) return new Uint8Array(await res.arrayBuffer());
  const out = new Uint8Array(size);
  const rd = res.body.getReader();
  let n = 0;
  for (;;) {
    const { done, value } = await rd.read();
    if (done) break;
    if (n + value.length > size) throw new Error("The model is broken");
    out.set(value, n);
    n += value.length;
    onProgress(n / size);
  }
  if (n !== size) throw new Error("The model is not complete. Please try again");
  return out;
}

const memo = new Map<ModelName, Promise<Uint8Array>>();

/** The model list from the NAS. A host without the route answers with the website (HTML), which counts as "not there". */
export async function modelList(res: Response): Promise<Partial<Record<string, Entry>>> {
  if (!res.ok || !(res.headers.get("content-type") ?? "").includes("json")) throw new Error("The AI models are not on the server yet.");
  return (await res.json()) as Partial<Record<string, Entry>>;
}

/** The model's bytes, from the cache or the NAS. Throws "Modell fehlerhaft" on a wrong checksum. */
export function loadModel(name: ModelName, onProgress: (f: number) => void = () => {}): Promise<Uint8Array> {
  let p = memo.get(name);
  if (!p) {
    p = fetchModel(name, onProgress);
    memo.set(name, p);
    p.catch(() => memo.delete(name));
  }
  return p;
}

/** Lets the page's copy go once the worker has its own session (it is loaded again from the cache if needed). */
export function forgetModel(name: ModelName): void {
  memo.delete(name);
}

async function fetchModel(name: ModelName, onProgress: (f: number) => void): Promise<Uint8Array> {
  const e = (await modelList(await fetch("/updates/models.json", { cache: "no-cache" })))[name];
  if (!e || !/^[a-z0-9-]+\.onnx$/.test(e.file)) throw new Error("This AI model is missing on the server.");
  const url = `/updates/models/${e.file}`;
  const cache = await caches.open(CACHE).catch(() => null);
  const hit = await cache?.match(url);
  if (hit) {
    const b = new Uint8Array(await hit.arrayBuffer());
    if (await checkSha(b, e.sha256)) { onProgress(1); return b; }
    await cache!.delete(url);
  }
  const res = await fetch(url, { cache: "no-store" });
  if (!res.ok) throw new Error("The AI model could not be loaded.");
  const b = await readAll(res, e.size, onProgress);
  if (!(await checkSha(b, e.sha256))) throw new Error("The model is broken");
  // only this model's current file stays in the cache
  if (cache) {
    for (const k of await cache.keys()) if (new URL(k.url).pathname.startsWith(`/updates/models/${name}-`)) await cache.delete(k);
    await cache.put(url, new Response(b as BodyInit, { headers: { "Content-Type": "application/octet-stream" } }));
  }
  return b;
}
