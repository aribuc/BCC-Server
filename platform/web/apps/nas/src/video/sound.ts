/**
 * The sound formats of AVI files. The simple ones (as recorded by cameras) are decoded here, MP3 and AC-3 (films) by small
 * libraries that are only loaded when a file needs them. All of them give numbers from -1 to 1, one list per channel.
 */
import type { SoundTrack } from "./avi";

export interface Pcm { rate: number; data: Float32Array[] }
export interface SoundDecoder {
  /** Decodes the next piece; a rest that is not complete yet waits for the next one. */
  decode(b: Uint8Array): Pcm | null | Promise<Pcm | null>;
  /** The next piece comes from somewhere else. */
  reset(): void | Promise<void>;
  close(): void;
}

/** Collects bytes until there are whole blocks of `size` bytes. */
class Rest {
  private b = new Uint8Array(0);
  add(more: Uint8Array): Uint8Array {
    if (!this.b.length) return more;
    const all = new Uint8Array(this.b.length + more.length);
    all.set(this.b); all.set(more, this.b.length);
    this.b = new Uint8Array(0);
    return all;
  }
  keep(b: Uint8Array) { this.b = b.slice(); }
  clear() { this.b = new Uint8Array(0); }
}

const planes = (channels: number, n: number) => Array.from({ length: channels }, () => new Float32Array(n));

/** Numbers written down as they are: 8, 16, 24 or 32 bits, whole or with a point; or 8 bits on a curve (telephone). */
export function pcm(b: Uint8Array, channels: number, bits: number, kind: "int" | "float" | "a" | "u"): Float32Array[] {
  const size = Math.max(1, bits >> 3), n = Math.floor(b.length / size / channels), out = planes(channels, n), v = new DataView(b.buffer, b.byteOffset, b.byteLength);
  const curve = kind === "a" ? A : kind === "u" ? U : null;
  const at: (i: number) => number = curve ? (i) => curve[b[i]]
    : kind === "float" ? (size === 8 ? (i) => v.getFloat64(i, true) : (i) => v.getFloat32(i, true))
    : size === 1 ? (i) => (b[i] - 128) / 128
    : size === 2 ? (i) => v.getInt16(i, true) / 32768
    : size === 3 ? (i) => ((b[i] | (b[i + 1] << 8) | (b[i + 2] << 16)) << 8) / 2 ** 31
    : (i) => v.getInt32(i, true) / 2 ** 31;
  for (let c = 0; c < channels; c++) for (let i = 0, p = c * size; i < n; i++, p += size * channels) out[c][i] = at(p);
  return out;
}
const U = Float32Array.from({ length: 256 }, (_, i) => {
  const x = ~i & 255, t = ((((x & 15) << 3) + 132) << ((x & 112) >> 4)) - 132;
  return (x & 128 ? -t : t) / 32768;
});
const A = Float32Array.from({ length: 256 }, (_, i) => {
  const x = i ^ 0x55, s = (x & 112) >> 4, t = s ? (((x & 15) << 4) + 264) << (s - 1) : ((x & 15) << 4) + 8;
  return (x & 128 ? t : -t) / 32768;
});

const STEP = [7, 8, 9, 10, 11, 12, 13, 14, 16, 17, 19, 21, 23, 25, 28, 31, 34, 37, 41, 45, 50, 55, 60, 66, 73, 80, 88, 97, 107, 118, 130, 143, 157, 173, 190, 209, 230, 253, 279, 307, 337, 371, 408,
  449, 494, 544, 598, 658, 724, 796, 876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066, 2272, 2499, 2749, 3024, 3327, 3660, 4026, 4428, 4871, 5358, 5894, 6484, 7132, 7845, 8630, 9493, 10442,
  11487, 12635, 13899, 15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767];
const MOVE = [-1, -1, -1, -1, 2, 4, 6, 8];
const short = (v: number) => (v < -32768 ? -32768 : v > 32767 ? 32767 : v);

/** IMA ADPCM: 4 bits per number, the difference to the one before. Every block starts afresh. */
export function ima(b: Uint8Array, channels: number, align: number): Float32Array[] {
  const blocks = Math.floor(b.length / align), rows = Math.floor((align - 4 * channels) / (4 * channels)), each = 1 + rows * 8;
  const out = planes(channels, blocks * each);
  for (let k = 0; k < blocks; k++) for (let c = 0; c < channels; c++) {
    let p = k * align + 4 * c, v = ((b[p] | (b[p + 1] << 8)) << 16) >> 16, at = Math.min(88, b[p + 2]), o = k * each;
    const to = out[c];
    to[o++] = v / 32768;
    p = k * align + 4 * channels + 4 * c;
    for (let r = 0; r < rows; r++, p += 4 * channels) for (let i = 0; i < 8; i++) {
      const x = (b[p + (i >> 1)] >> ((i & 1) * 4)) & 15, s = STEP[at], d = (s >> 3) + (x & 1 ? s >> 2 : 0) + (x & 2 ? s >> 1 : 0) + (x & 4 ? s : 0);
      v = short(x & 8 ? v - d : v + d);
      at = Math.max(0, Math.min(88, at + MOVE[x & 7]));
      to[o++] = v / 32768;
    }
  }
  return out;
}

const GROW = [230, 230, 230, 230, 307, 409, 512, 614, 768, 614, 512, 409, 307, 230, 230, 230];
const PAIRS = [256, 0, 512, -256, 0, 0, 192, 64, 240, 0, 460, -208, 392, -232];
/** Microsoft ADPCM: 4 bits per number, guessed from the last two. */
export function ms(b: Uint8Array, channels: number, align: number, pairs: number[] = PAIRS): Float32Array[] {
  const blocks = Math.floor(b.length / align), each = 2 + Math.floor(((align - 7 * channels) * 2) / channels);
  const out = planes(channels, blocks * each), word = (i: number) => ((b[i] | (b[i + 1] << 8)) << 16) >> 16;
  for (let k = 0; k < blocks; k++) {
    const p = k * align, a: number[] = [], z: number[] = [], step: number[] = [], one: number[] = [], two: number[] = [];
    for (let c = 0; c < channels; c++) {
      const i = Math.min(pairs.length / 2 - 1, b[p + c]);
      one[c] = pairs[2 * i]; two[c] = pairs[2 * i + 1];
      step[c] = word(p + channels + 2 * c); a[c] = word(p + 3 * channels + 2 * c); z[c] = word(p + 5 * channels + 2 * c);
      out[c][k * each] = z[c] / 32768; out[c][k * each + 1] = a[c] / 32768;
    }
    const from = p + 7 * channels, n = (each - 2) * channels;
    for (let i = 0; i < n; i++) {
      const c = i % channels, x = i & 1 ? b[from + (i >> 1)] & 15 : b[from + (i >> 1)] >> 4;
      const v = short(Math.trunc((a[c] * one[c] + z[c] * two[c]) / 256) + (x & 8 ? x - 16 : x) * step[c]);
      z[c] = a[c]; a[c] = v;
      step[c] = Math.max(16, (GROW[x] * step[c]) >> 8);
      out[c][k * each + 2 + Math.floor(i / channels)] = v / 32768;
    }
  }
  return out;
}

/** More than two channels (films): the voices in the middle and the back speakers go to both sides. */
export function stereo(data: Float32Array[], mode: number, bass: boolean): Float32Array[] {
  if (data.length < 3) return data;
  const n = data[0].length, half = Math.SQRT1_2, left = new Float32Array(n), right = new Float32Array(n);
  // the order is: left, right, middle (odd modes), bass, back (one or two)
  const middle = mode & 1 ? data[2] : null, back = 2 + (mode & 1) + (bass ? 1 : 0), bl = mode & 4 ? data[back] : null, br = mode === 6 || mode === 7 ? data[back + 1] : bl;
  const loud = 1 / (1 + (middle ? half * 0.7 : 0) + (bl ? half * 0.5 : 0));
  for (let i = 0; i < n; i++) {
    const m = middle ? middle[i] * half : 0;
    left[i] = (data[0][i] + m + (bl ? bl[i] * half : 0)) * loud;
    right[i] = (data[1][i] + m + (br ? br[i] * half : 0)) * loud;
  }
  return [left, right];
}

const AC3_RATE = [32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 384, 448, 512, 576, 640];
/** The AC-3 frame at i: its length, how the channels are arranged and whether there is one for the bass; null = none starts here. */
export function ac3Frame(b: Uint8Array, i: number): { length: number; mode: number; bass: boolean } | null {
  if (b[i] !== 0x0b || b[i + 1] !== 0x77 || i + 8 > b.length) return null;
  const rate = b[i + 4] >> 6, code = b[i + 4] & 63, k = AC3_RATE[code >> 1];
  if (rate === 3 || !k || b[i + 5] >> 3 > 10) return null;
  const words = rate === 0 ? k * 2 : rate === 2 ? k * 3 : Math.floor((k * 320) / 147) + (code & 1);
  const mode = b[i + 6] >> 5;
  let bit = 3;                                              // behind the mode: loudness of the middle and the back, then the bass
  if (mode & 1 && mode !== 1) bit += 2;
  if (mode & 4) bit += 2;
  if (mode === 2) bit += 2;
  return { length: words * 2, mode, bass: !!((((b[i + 6] << 8) | b[i + 7]) >> (15 - bit)) & 1) };
}

/** Same meaning in both: silence where a piece was broken. */
class Ac3 implements SoundDecoder {
  private rest = new Rest();
  private worker: Worker;
  private id = 0;
  private waiting = new Map<number, { ok: (d: never) => void; bad: (e: Error) => void }>();
  private ctx: Promise<number>;
  constructor() {
    // the library starts its worker from a blob, which this site forbids: talk to the worker directly
    this.worker = new Worker(new URL("../../../../node_modules/@mediabunny/ac3/dist/bundles/mediabunny-ac3.worker.js", import.meta.url), { type: "module" });
    this.worker.onmessage = (e: MessageEvent<{ id: number; success: boolean; data: never; error: Error }>) => {
      const w = this.waiting.get(e.data.id);
      this.waiting.delete(e.data.id);
      if (e.data.success) w?.ok(e.data.data); else w?.bad(e.data.error);
    };
    this.worker.onerror = () => { for (const w of this.waiting.values()) w.bad(new Error("ac3")); this.waiting.clear(); };
    this.ctx = this.ask<{ ctx: number }>("init-decoder", { codec: "ac3" }).then((r) => r.ctx);
  }
  private ask<T>(type: string, data: object): Promise<T> {
    return new Promise((ok, bad) => { this.waiting.set(++this.id, { ok: ok as never, bad }); this.worker.postMessage({ id: this.id, command: { type, data } }); });
  }
  async decode(b: Uint8Array): Promise<Pcm | null> {
    const ctx = await this.ctx, all = this.rest.add(b), parts: Float32Array[][] = [];
    let i = 0, rate = 0;
    while (i + 8 <= all.length) {
      const f = ac3Frame(all, i);
      if (!f) { i++; continue; }
      if (i + f.length > all.length) break;
      const r = await this.ask<{ chunks: { pcmData: ArrayBuffer; channels: number; sampleRate: number; sampleCount: number }[] }>("decode",
        { ctx, encodedData: all.slice(i, i + f.length).buffer, timestamp: 0 }).catch(() => null);
      for (const c of r?.chunks ?? []) {
        rate = c.sampleRate;
        const flat = new Float32Array(c.pcmData);
        parts.push(stereo(Array.from({ length: c.channels }, (_, k) => flat.subarray(k * c.sampleCount, (k + 1) * c.sampleCount)), f.mode, f.bass));
      }
      i += f.length;
    }
    this.rest.keep(all.subarray(i));
    return parts.length ? { rate, data: join(parts) } : null;
  }
  async reset() { this.rest.clear(); await this.ask("flush-decoder", { ctx: await this.ctx }).catch(() => {}); }
  close() { this.worker.terminate(); }
}

/** Pieces with the same channels one after the other. */
export function join(parts: Float32Array[][]): Float32Array[] {
  if (parts.length === 1) return parts[0];
  const n = parts.reduce((s, p) => s + p[0].length, 0), out = planes(Math.max(...parts.map((p) => p.length)), n);
  let at = 0;
  for (const p of parts) { out.forEach((o, c) => o.set(p[c] ?? p[0], at)); at += p[0].length; }
  return out;
}

/** AAC: the browser can do that itself. */
class Aac implements SoundDecoder {
  private out: Float32Array[][] = [];
  private rate = 0;
  private dec: AudioDecoder;
  constructor(private s: SoundTrack) { this.dec = this.make(); }
  private make(): AudioDecoder {
    const dec = new AudioDecoder({
      output: (a) => {
        this.rate = a.sampleRate;
        this.out.push(Array.from({ length: Math.min(2, a.numberOfChannels) }, (_, c) => { const f = new Float32Array(a.numberOfFrames); a.copyTo(f, { planeIndex: c, format: "f32-planar" }); return f; }));
        a.close();
      },
      error: () => {},
    });
    dec.configure({ codec: "mp4a.40.2", sampleRate: this.s.rate, numberOfChannels: this.s.channels, ...(this.s.extra.length >= 2 ? { description: this.s.extra } : {}) });
    return dec;
  }
  async decode(b: Uint8Array): Promise<Pcm | null> {
    if (this.dec.state !== "configured") return null;
    if (b.length) this.dec.decode(new EncodedAudioChunk({ type: "key", timestamp: 0, data: b }));
    for (let i = 0; this.dec.decodeQueueSize > 4 && i < 200; i++) await new Promise((r) => setTimeout(r, 5));
    if (!this.out.length) return null;
    return { rate: this.rate, data: join(this.out.splice(0)) };
  }
  reset() { if (this.dec.state !== "closed") this.dec.close(); this.out = []; this.dec = this.make(); }
  close() { if (this.dec.state !== "closed") this.dec.close(); }
}

/** The names of formats that stay silent. */
export const soundName = (tag: number) => ({ 0x55: "MP3", 0x2000: "AC-3", 0x2001: "DTS", 0x160: "Windows Media", 0x161: "Windows Media", 0x162: "Windows Media", 0xff: "AAC", 0x674f: "Vorbis", 0x6771: "Vorbis",
  0x75: "VoxWare", 0x31: "GSM", 0x42: "G.723", 0x130: "ACELP", 0x401: "Indeo Audio", 0x61: "Duck", 0x62: "Duck" })[tag] ?? `0x${tag.toString(16)}`;

/** The decoder for this sound, or null when there is none (then the video plays without sound). */
export async function soundDecoder(s: SoundTrack): Promise<SoundDecoder | null> {
  const { tag, channels, bits, align, rate, extra } = s, rest = new Rest();
  if (!rate || channels > 8) return null;
  /** whole blocks of n bytes */
  const plain = (n: number, f: (b: Uint8Array) => Float32Array[]): SoundDecoder => ({
    decode(b) {
      const all = rest.add(b), whole = Math.floor(all.length / n) * n;
      if (whole < all.length) rest.keep(all.subarray(whole));
      return whole ? { rate, data: channels > 2 ? f(all.subarray(0, whole)).slice(0, 2) : f(all.subarray(0, whole)) } : null;
    },
    reset() { rest.clear(); }, close() {},
  });
  if (tag === 1 && [8, 16, 24, 32].includes(bits)) return plain((bits >> 3) * channels, (b) => pcm(b, channels, bits, "int"));
  if (tag === 3 && [32, 64].includes(bits)) return plain((bits >> 3) * channels, (b) => pcm(b, channels, bits, "float"));
  if (tag === 6 || tag === 7) return plain(channels, (b) => pcm(b, channels, 8, tag === 6 ? "a" : "u"));
  if (tag === 0x11 && bits === 4 && align > 4 * channels) return plain(align, (b) => ima(b, channels, align));
  if (tag === 2 && align > 7 * channels && channels < 3) {
    const own = extra.length >= 4 ? Array.from({ length: Math.min((extra[2] | (extra[3] << 8)) * 2, (extra.length - 4) >> 1) }, (_, i) => ((extra[4 + 2 * i] | (extra[5 + 2 * i] << 8)) << 16) >> 16) : [];
    return plain(align, (b) => ms(b, channels, align, own.length >= 14 ? own : undefined));
  }
  if (tag === 0x55 || tag === 0x50) {
    const { MPEGDecoder } = await import("mpg123-decoder"), dec = new MPEGDecoder({ enableGapless: false });
    await dec.ready;
    return {
      decode(b) { const r = dec.decode(b); return r.samplesDecoded ? { rate: r.sampleRate, data: channels === 1 ? r.channelData.slice(0, 1) : r.channelData } : null; },
      reset: () => dec.reset(), close: () => dec.free(),
    };
  }
  if (tag === 0x2000) return new Ac3();
  if ((tag === 0xff || tag === 0x1600 || tag === 0x706d) && typeof AudioDecoder === "function") {
    const config = { codec: "mp4a.40.2", sampleRate: rate, numberOfChannels: channels, ...(extra.length >= 2 ? { description: extra } : {}) };
    if ((await AudioDecoder.isConfigSupported(config).catch(() => null))?.supported) return new Aac(s);
  }
  return null;
}
