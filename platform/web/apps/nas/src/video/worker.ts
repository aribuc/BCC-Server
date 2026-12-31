/// <reference lib="webworker" />
/** Runs the engine off the main thread. The page fetches the bytes: only its requests are sure to be decrypted. */
import { Engine, type Info, type Trouble } from "./engine";
import wasm from "./mpeg4/mpeg4.wasm?url";

export type ToWorker = { type: "open"; size: number } | { type: "bytes"; id: number; data: ArrayBuffer | null }
  | { type: "from"; run: number; time: number; look: boolean } | { type: "at"; run: number; shown: number; now: number };
export type FromWorker = { type: "need"; id: number; from: number; to: number } | { type: "progress"; part: number } | { type: "ready"; info: Info; first: ImageBitmap }
  | { type: "bad"; trouble: Trouble } | { type: "picture"; run: number; at: number; image: ImageBitmap }
  | { type: "sound"; run: number; at: number; rate: number; data: Float32Array[] } | { type: "quiet"; run: number } | { type: "still"; run: number } | { type: "end"; run: number };

const post = (m: FromWorker, give: Transferable[] = []) => (self as unknown as Worker).postMessage(m, give);
const waiting = new Map<number, (b: ArrayBuffer | null) => void>();
let id = 0, engine: Engine | null = null;

const load = (from: number, to: number) => new Promise<Uint8Array>((ok, bad) => {
  waiting.set(++id, (b) => (b ? ok(new Uint8Array(b)) : bad(new Error("network"))));
  post({ type: "need", id, from, to });
});

self.onmessage = (e: MessageEvent<ToWorker>) => {
  const m = e.data;
  if (m.type === "bytes") { waiting.get(m.id)?.(m.data); waiting.delete(m.id); }
  else if (m.type === "from") engine?.from(m.run, m.time, m.look);
  else if (m.type === "at") engine?.at(m.run, m.shown, m.now);
  else {
    engine = new Engine(m.size, load, {
      rgba: (data, w, h) => createImageBitmap(new ImageData(data, w, h)),
      jpeg: (data) => createImageBitmap(new Blob([data], { type: "image/jpeg" })),
      mpeg4: async () => WebAssembly.compile(await (await fetch(wasm)).arrayBuffer()),
    }, {
      progress: (part) => post({ type: "progress", part }),
      ready: (info, first) => post({ type: "ready", info, first }, [first]),
      bad: (trouble) => post({ type: "bad", trouble }),
      picture: (run, at, image) => post({ type: "picture", run, at, image }, [image]),
      sound: (run, at, rate, data) => { const own = data.map((c) => c.slice()); post({ type: "sound", run, at, rate, data: own }, own.map((c) => c.buffer)); },
      quiet: (run) => post({ type: "quiet", run }),
      still: (run) => post({ type: "still", run }),
      end: (run) => post({ type: "end", run }),
    });
    void engine.open();
  }
};
