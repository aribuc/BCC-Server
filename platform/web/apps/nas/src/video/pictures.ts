/**
 * From the packets of an AVI file to pictures. DivX and Xvid are decoded by the own small module (mpeg4/), JPEG and H.264 by
 * the browser. Each picture belongs to a place in the file (its number), which is when it has to be shown.
 */
import type { VideoTrack } from "./avi";

/** What only a browser can do (the tests bring their own). */
export interface Maker {
  rgba(data: Uint8ClampedArray, w: number, h: number): Promise<ImageBitmap>;
  jpeg(data: Uint8Array): Promise<ImageBitmap>;
  mpeg4(): Promise<WebAssembly.Module>;
}
/** `make` is only called when the picture is wanted; it has to take the data at once. */
export type Give = (place: number, make: () => Promise<ImageBitmap | null>) => void;

export interface Pictures {
  /** width : height, 0 = as many as there are pixels */
  shape: number;
  /** The packet at `place`. The pictures that are ready go to `give`, always in the order they are shown. */
  put(data: Uint8Array, place: number, key: boolean): void | Promise<void>;
  /** There are no more: hand out the rest. */
  end(): void | Promise<void>;
  /** The next packet is the key picture at `place`. */
  restart(place: number): void | Promise<void>;
  /** Behind the sound, or on the way to a place: leave out what no other picture needs. */
  hurry(on: boolean): void;
  close(): void;
}

/* ---- DivX, Xvid */
interface Wasm { memory: WebAssembly.Memory; input(n: number): number; decode(): number; finish(): number; restart(): void; result(i: number): number; info(what: number): number; hurry(on: number): void }

class Mpeg4 implements Pictures {
  shape = 0;
  private next = 0;
  constructor(private w: Wasm, private make: Maker, private give: Give) {}
  put(data: Uint8Array, place: number) {
    const { w } = this;
    if (data.length) {
      const at = w.input(data.length);
      if (!at) throw new Error("memory");
      new Uint8Array(w.memory.buffer, at, data.length).set(data);
      const n = w.decode();
      if (n < 0) throw new Error("format");
      this.out(n);
    }
    // an empty packet: the picture before stays for one more
    this.next = Math.max(this.next, w.info(5) ? place : place + 1);
  }
  private out(n: number) {
    const { w } = this, wide = w.info(0), high = w.info(1);
    this.shape = wide && high ? (wide * w.info(2)) / (high * w.info(3)) : 0;
    for (let i = 0; i < n; i++) this.give(this.next++, () => {
      const p = w.result(i);
      return p ? this.make.rgba(new Uint8ClampedArray(w.memory.buffer, p, wide * high * 4).slice(), wide, high) : Promise.resolve(null);
    });
  }
  end() { this.out(this.w.finish()); }
  restart(place: number) { this.w.restart(); this.next = place; }
  hurry(on: boolean) { this.w.hurry(on ? 1 : 0); }
  close() {}
}

/* ---- JPEG */
const DHT = (() => {
  const lists = [
    "0000010501010101010100000000000000000102030405060708090a0b",
    "100002010303020403050504040000017d01020300041105122131410613516107227114328191a1082342b1c11552d1f02433627282090a161718191a25262728292a3435363738393a43" +
    "4445464748494a535455565758595a636465666768696a737475767778797a838485868788898a92939495969798999aa2a3a4a5a6a7a8a9aab2b3b4b5b6b7b8b9bac2c3c4c5c6c7c8c9ca" +
    "d2d3d4d5d6d7d8d9dae1e2e3e4e5e6e7e8e9eaf1f2f3f4f5f6f7f8f9fa",
    "0100030101010101010101010000000000000102030405060708090a0b",
    "1100020102040403040705040400010277000102031104052131061241510761711322328108144291a1b1c109233352f0156272d10a162434e125f11718191a262728292a35363738393a" +
    "434445464748494a535455565758595a636465666768696a737475767778797a82838485868788898a92939495969798999aa2a3a4a5a6a7a8a9aab2b3b4b5b6b7b8b9bac2c3c4c5c6c7c8" +
    "c9cad2d3d4d5d6d7d8d9dae2e3e4e5e6e7e8e9eaf2f3f4f5f6f7f8f9fa",
  ];
  const b = lists.join("").match(/../g)!.map((x) => parseInt(x, 16));
  return new Uint8Array([0xff, 0xc4, (b.length + 2) >> 8, (b.length + 2) & 255, ...b]);
})();

/** Cameras leave out the tables everybody knows, and pictures in two halves (every second row) come one after the other. */
export function wholeJpeg(b: Uint8Array): { data: Uint8Array; height: number } | null {
  let i = 0, tables = false, height = 0;
  while (i + 1 < b.length && !(b[i] === 0xff && b[i + 1] === 0xd8)) i++;
  const from = i;
  for (i += 2; i + 4 < b.length;) {
    if (b[i] !== 0xff) { i++; continue; }
    const m = b[i + 1];
    if (m === 0xff) { i++; continue; }
    if (m === 0xc4) tables = true;
    if (m >= 0xc0 && m <= 0xc2) height = (b[i + 5] << 8) | b[i + 6];
    if (m === 0xda) {
      // only up to its end: the second half, if there is one, is another picture
      let end = b.length;
      for (let k = i + 2; k + 1 < b.length; k++) if (b[k] === 0xff && b[k + 1] === 0xd9) { end = k + 2; break; }
      if (tables) return { data: b.subarray(from, end), height };
      const out = new Uint8Array(end - from + DHT.length);
      out.set(b.subarray(from, i)); out.set(DHT, i - from); out.set(b.subarray(i, end), i - from + DHT.length);
      return { data: out, height };
    }
    i += 2 + ((b[i + 2] << 8) | b[i + 3]);
  }
  return null;
}

class Jpeg implements Pictures {
  shape: number;
  private running: Promise<unknown>[] = [];
  constructor(v: VideoTrack, private make: Maker, private give: Give) { this.shape = v.width && v.height ? v.width / v.height : 0; }
  async put(data: Uint8Array, place: number) {
    const j = data.length ? wholeJpeg(data) : null;
    if (!j) return;
    let started: Promise<ImageBitmap | null> | null = null;
    this.give(place, () => (started = this.make.jpeg(j.data).catch(() => null)));
    if (!started) return;
    this.running.push(started);
    if (this.running.length > 3) await this.running.shift();                       // the browser decodes several at once
  }
  async end() { await Promise.all(this.running.splice(0)); }
  restart() { this.running = []; }
  hurry() {} close() {}
}

/* ---- H.264 */
/** The parts of a packet with start codes: [first byte, behind the last one] */
export function parts(b: Uint8Array): [number, number][] {
  const out: [number, number][] = [];
  for (let i = 0; i + 3 < b.length; i++) {
    if (b[i] || b[i + 1] || b[i + 2] !== 1) continue;
    if (out.length) out[out.length - 1][1] = i && !b[i - 1] ? i - 1 : i;
    out.push([i + 3, b.length]);
    i += 2;
  }
  return out;
}
/** What the browser has to know first: profile and size stand in the "SPS", which is in the header or in front of a picture. */
export function avcConfig(extra: Uint8Array, first: Uint8Array): { codec: string; description?: Uint8Array; head: Uint8Array } | null {
  const hex = (b: Uint8Array, i: number) => "avc1." + [b[i], b[i + 1], b[i + 2]].map((x) => x.toString(16).padStart(2, "0")).join("");
  const codes = first[0] === 0 && first[1] === 0 && (first[2] === 1 || (first[2] === 0 && first[3] === 1));
  if (extra[0] === 1 && extra.length > 8) {
    if (!codes) return { codec: hex(extra, 1), description: extra, head: new Uint8Array(0) };
    const head: number[] = [];
    let i = 5;
    for (const mask of [31, 255]) for (let n = extra[i++] & mask; n > 0 && i + 2 < extra.length; n--) {
      const len = (extra[i] << 8) | extra[i + 1];
      head.push(0, 0, 0, 1, ...extra.subarray(i + 2, i + 2 + len));
      i += 2 + len;
    }
    return { codec: hex(extra, 1), head: new Uint8Array(head) };
  }
  for (const b of [first, extra]) for (const [i] of parts(b)) if ((b[i] & 31) === 7) return { codec: hex(b, i + 1), head: b === extra ? extra : new Uint8Array(0) };
  return null;
}

class Avc implements Pictures {
  shape = 0;
  private dec: VideoDecoder | null = null;
  private places: number[] = [];
  private config: VideoDecoderConfig | null = null;
  private head = new Uint8Array(0);
  constructor(private v: VideoTrack, private give: Give) { this.shape = v.shape; }
  private start() {
    this.dec = new VideoDecoder({
      output: (f) => {
        if (!this.v.shape && f.displayWidth && f.displayHeight) this.shape = f.displayWidth / f.displayHeight;
        const place = this.places.shift();
        let taken: Promise<ImageBitmap | null> | null = null;
        if (place !== undefined) this.give(place, () => (taken = createImageBitmap(f).catch(() => null)));
        // the decoder has only a few places for pictures: give them back at once
        if (taken) (taken as Promise<unknown>).finally(() => f.close()); else f.close();
      },
      error: () => {},                                       // closed now: goes on with the next key picture
    });
    this.dec.configure(this.config!);
  }
  async put(data: Uint8Array, place: number, key: boolean) {
    if (!data.length) return;
    if (!this.config) {
      const c = typeof VideoDecoder === "function" ? avcConfig(this.v.extra, data) : null;
      if (!c) throw new Error("format");
      const config: VideoDecoderConfig = { codec: c.codec, ...(c.description ? { description: c.description } : {}) };
      if (!(await VideoDecoder.isConfigSupported(config).catch(() => null))?.supported) throw new Error("format");
      this.config = config; this.head = c.head;
    }
    if (!this.dec || this.dec.state !== "configured") { if (!key) return; this.places = []; this.start(); }
    let all = data;
    if (key && this.head.length) { all = new Uint8Array(this.head.length + data.length); all.set(this.head); all.set(data, this.head.length); }
    this.places.push(place);
    this.places.sort((a, b) => a - b);
    try { this.dec!.decode(new EncodedVideoChunk({ type: key ? "key" : "delta", timestamp: place * 1000, data: all })); } catch { this.places.pop(); return; }
    for (let i = 0; this.dec!.decodeQueueSize > 6 && i < 400; i++) await new Promise((r) => setTimeout(r, 4));
  }
  async end() { if (this.dec?.state === "configured") await this.dec.flush().catch(() => {}); }
  restart() { this.places = []; if (this.dec && this.dec.state !== "closed") this.dec.close(); this.dec = null; }
  hurry() {}
  close() { this.restart(); }
}

/* ---- as they are */
/** Turns a picture that is not compressed into red, green, blue; null = this kind is not known. */
export function rawReader(v: VideoTrack): ((b: Uint8Array) => Uint8ClampedArray | null) | null {
  const { width: w, height: h, bits } = v, c = v.codec.toUpperCase(), out = new Uint8ClampedArray(w * h * 4).fill(255);
  const yuv = (o: number, y: number, u: number, r: number) => {
    const l = 298 * (y - 16) + 128;
    out[o] = (l + 409 * (r - 128)) >> 8; out[o + 1] = (l - 100 * (u - 128) - 208 * (r - 128)) >> 8; out[o + 2] = (l + 516 * (u - 128)) >> 8;
  };
  if (/^(YUY2|YUYV|YUNV|UYVY|UYNV|HDYC)$/.test(c)) {
    const y0 = c[0] === "Y" ? 0 : 1, row = ((w + 1) >> 1) * 4;
    return (b) => {
      if (b.length < row * h) return null;
      for (let y = 0; y < h; y++) for (let x = 0; x < w; x++) {
        const p = y * row + (x >> 1) * 4;
        yuv((y * w + x) * 4, b[p + y0 + (x & 1) * 2], b[p + 1 - y0], b[p + 3 - y0]);
      }
      return out;
    };
  }
  if (/^(I420|IYUV|YV12)$/.test(c)) {
    const cw = (w + 1) >> 1, ch = (h + 1) >> 1, one = w * h, two = one + cw * ch, [U, V] = c === "YV12" ? [two, one] : [one, two];
    return (b) => {
      if (b.length < two + cw * ch) return null;
      for (let y = 0; y < h; y++) for (let x = 0; x < w; x++) { const p = (y >> 1) * cw + (x >> 1); yuv((y * w + x) * 4, b[y * w + x], b[U + p], b[V + p]); }
      return out;
    };
  }
  if (/^(Y800|Y8 {2}|GREY)$/.test(c)) return (b) => {
    if (b.length < w * h) return null;
    for (let i = 0; i < w * h; i++) out[4 * i] = out[4 * i + 1] = out[4 * i + 2] = b[i];
    return out;
  };
  if (![8, 16, 24, 32].includes(bits)) return null;
  const row = ((w * bits + 31) >> 5) * 4, e = v.extra, own = codecIsFields(v.codec) && e.length >= 12;
  const masks = own ? [0, 4, 8].map((i) => (e[i] | (e[i + 1] << 8) | (e[i + 2] << 16) | (e[i + 3] << 24)) >>> 0) : [0x7c00, 0x3e0, 0x1f];
  const low = masks.map((m) => Math.max(0, 31 - Math.clz32(m & -m))), top = masks.map((m, i) => (m >>> low[i]) || 1);
  return (b) => {
    if (b.length < row * h) return null;
    for (let y = 0; y < h; y++) {
      const from = (v.upright ? y : h - 1 - y) * row;        // normally the last row comes first
      for (let x = 0; x < w; x++) {
        const o = (y * w + x) * 4;
        if (bits === 8) { const p = b[from + x] * 4; out[o] = v.palette[p + 2]; out[o + 1] = v.palette[p + 1]; out[o + 2] = v.palette[p]; }
        else if (bits === 16) { const q = b[from + 2 * x] | (b[from + 2 * x + 1] << 8); for (let k = 0; k < 3; k++) out[o + k] = (((q & masks[k]) >>> low[k]) * 255) / top[k]; }
        else { const p = from + (x * bits) / 8; out[o] = b[p + 2]; out[o + 1] = b[p + 1]; out[o + 2] = b[p]; }
      }
    }
    return out;
  };
}
const codecIsFields = (c: string) => c.charCodeAt(0) === 3;

class Raw implements Pictures {
  shape = 0;
  constructor(private v: VideoTrack, private read: (b: Uint8Array) => Uint8ClampedArray | null, private make: Maker, private give: Give) {}
  put(data: Uint8Array, place: number) {
    if (data.length) this.give(place, () => { const p = this.read(data); return p ? this.make.rgba(p.slice(), this.v.width, this.v.height) : Promise.resolve(null); });
  }
  end() {} restart() {} hurry() {} close() {}
}

/** The decoder for this video. Throws "format" when there is none. */
export async function pictures(v: VideoTrack, make: Maker, give: Give): Promise<Pictures> {
  if (v.kind === "mpeg4") {
    const w = (await WebAssembly.instantiate(await make.mpeg4(), {})).exports as unknown as Wasm, dec = new Mpeg4(w, make, give);
    if (v.extra.length > 8) dec.put(v.extra, 0);            // some write the header of the video only there
    return dec;
  }
  if (v.kind === "jpeg") return new Jpeg(v, make, give);
  if (v.kind === "h264") return new Avc(v, give);
  const read = v.kind === "raw" && v.width && v.height && v.width * v.height <= 4096 * 4096 ? rawReader(v) : null;
  if (!read) throw new Error("format");
  return new Raw(v, read, make, give);
}
