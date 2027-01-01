/// <reference lib="webworker" />
/*
 * Runs the KI models (MODNet and the sky model, picture in, mask out; the eraser runs on the server) off the main thread (onnxruntime-web, WASM, one thread). The model bytes come from models.ts;
 * the WASM file is served from the own build, never from a CDN.
 */
import * as ort from "onnxruntime-web/wasm";
import type { ModelName } from "./models";

ort.env.wasm.numThreads = 1;
ort.env.wasm.proxy = false;

export type AiJob = { id: number; name: ModelName; model: Uint8Array | null; input: Float32Array; w: number; h: number };
export type AiReply = { id: number; ok: true; data: Uint8Array | Float32Array } | { id: number; ok: false; error: string };

const sessions = new Map<string, Promise<ort.InferenceSession>>();
function session(name: string, model: Uint8Array | null): Promise<ort.InferenceSession> {
  let s = sessions.get(name);
  if (!s) {
    if (!model) throw new Error("The model is missing");
    s = ort.InferenceSession.create(model, { executionProviders: ["wasm"] });
    sessions.set(name, s);
    s.catch(() => sessions.delete(name));
  }
  return s;
}

self.onmessage = async (ev: MessageEvent<AiJob>) => {
  const j = ev.data;
  try {
    const s = await session(j.name, j.model);
    const r = await s.run({ [s.inputNames[0]]: new ort.Tensor("float32", j.input, [1, 3, j.h, j.w]) });
    const data = r[s.outputNames[0]].data as Float32Array;
    (self as unknown as Worker).postMessage({ id: j.id, ok: true, data } satisfies AiReply, [data.buffer]);
  } catch (e) {
    (self as unknown as Worker).postMessage({ id: j.id, ok: false, error: (e as Error).message || String(e) } satisfies AiReply);
  }
};
