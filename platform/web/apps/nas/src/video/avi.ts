/**
 * AVI files: what is inside, and where each picture and each piece of sound lies. No browser can play this container, so the
 * site has its own player for it (AviPlayer.tsx). The files can be several gigabytes: only the parts in use are read.
 */

/** Where the bytes come from: the encrypted store or a file that is about to be uploaded. */
export interface Source { readonly size: number; read(from: number, to: number): Promise<Uint8Array> }

/** The store encrypts 4 MB at a time, so reading less costs just as much. */
export const BLOCK = 4 * 1024 * 1024;

/** Reads whole blocks and keeps the last ones: pictures and sound lie next to each other. */
export class Blocks implements Source {
  private have = new Map<number, Promise<Uint8Array>>();
  constructor(readonly size: number, private load: (from: number, to: number) => Promise<Uint8Array>, private block = BLOCK, private keep = 8) {}
  private get(n: number): Promise<Uint8Array> {
    let b = this.have.get(n);
    if (b) this.have.delete(n);
    else {
      b = this.load(n * this.block, Math.min(this.size, (n + 1) * this.block));
      b.catch(() => this.have.delete(n));
    }
    this.have.set(n, b);                                    // the one used last is at the end
    if (this.have.size > this.keep) this.have.delete(this.have.keys().next().value!);
    return b;
  }
  /** Loads what comes after `at`, so that playing does not have to wait for it. */
  ahead(at: number) {
    const n = Math.floor(at / this.block) + 1;
    for (const k of [n, n + 1]) if (k * this.block < this.size && !this.have.has(k)) this.get(k).catch(() => {});
  }
  async read(from: number, to: number): Promise<Uint8Array> {
    to = Math.min(to, this.size);
    if (from >= to) return new Uint8Array(0);
    const a = Math.floor(from / this.block), z = Math.floor((to - 1) / this.block);
    if (a === z) return (await this.get(a)).subarray(from - a * this.block, to - a * this.block);
    const out = new Uint8Array(to - from);
    for (let n = a; n <= z; n++) {
      const start = n * this.block, b = await this.get(n);
      const part = b.subarray(Math.max(0, from - start), Math.min(b.length, to - start));
      out.set(part, Math.max(0, start - from));
    }
    return out;
  }
}

const u16 = (b: Uint8Array, i: number) => b[i] | (b[i + 1] << 8);
const u32 = (b: Uint8Array, i: number) => (b[i] | (b[i + 1] << 8) | (b[i + 2] << 16) | (b[i + 3] << 24)) >>> 0;
const i32 = (b: Uint8Array, i: number) => u32(b, i) | 0;
const u64 = (b: Uint8Array, i: number) => u32(b, i) + u32(b, i + 4) * 2 ** 32;
const name = (b: Uint8Array, i: number) => String.fromCharCode(b[i], b[i + 1], b[i + 2], b[i + 3]);

export const isAvi = (file: string, mime?: string | null) => /\.(avi|divx)$/i.test(file) || /^video\/(x-msvideo|avi|msvideo|vnd\.avi|x-avi|divx)$/.test(mime ?? "");
/** The first bytes tell it for certain, whatever the name of the file is. */
export const startsAsAvi = (b: Uint8Array) => b.length >= 12 && name(b, 0) === "RIFF" && name(b, 8).startsWith("AVI");

/** The pieces of one stream in the order of the file. */
export class Pieces {
  at = new Float64Array(256); len = new Uint32Array(256); key = new Uint8Array(256); count = 0;
  /** Is there anything in it at all? Empty places alone are no video. */
  get empty() { return !this.len.subarray(0, this.count).some((n) => n > 0); }
  add(at: number, len: number, key: boolean) {
    if (this.count === this.at.length) {
      const more = <T extends Float64Array | Uint32Array | Uint8Array>(old: T, neu: T) => { neu.set(old); return neu; };
      const n = this.count * 2;
      this.at = more(this.at, new Float64Array(n)); this.len = more(this.len, new Uint32Array(n)); this.key = more(this.key, new Uint8Array(n));
    }
    this.at[this.count] = at; this.len[this.count] = len; this.key[this.count++] = key ? 1 : 0;
  }
}

interface Head { kind: string; handler: string; start: number; tick: number; unit: number; format: Uint8Array; index: Uint8Array | null; shape: number }

export type VideoKind = "mpeg4" | "jpeg" | "h264" | "raw";
export interface VideoTrack extends Pieces {
  kind: VideoKind | null;                                   // null: nothing here can show it
  codec: string; width: number; height: number; upright: boolean; bits: number; extra: Uint8Array; palette: Uint8Array;
  /** width : height as it should look, 0 = not said */
  shape: number;
  tick: number; start: number;                              // seconds per picture; the number of empty places before the first
}
export interface SoundTrack extends Pieces {
  tag: number; channels: number; rate: number; perSecond: number; align: number; bits: number; extra: Uint8Array;
  /** when each piece starts, in seconds */
  time: Float64Array;
}
export interface Avi { video: VideoTrack | null; sound: SoundTrack | null }

/** The names the many programs of that time gave to the same few formats. */
const MPEG4 = "FMP4 DIVX DX50 XVID MP4S M4S2 DIV1 BLZ0 MP4V UMP4 WV1F SEDG RMP4 3IV2 3IVX WAWV FFDS FVFW DCOD MVXM PM4V SMP4 DXGM VIDM M4T3 GEOX HDX4 DM4V DMK2 DYM4 DIGI EPHV EM4A M4CC SN40 VSPX ULDX GEOV SIPP SM4V XVIX DREX QMP4 PLV1 GLV4 GMP4 MNM4 GTM4".split(" ");
const JPEG = "MJPG JPEG JPGL IJPG DMB1 AVRN AVDJ ACDV QIVG CJPG LJPG AVI1 MJPA SLMJ".split(" ");
const H264 = "H264 X264 AVC1 DAVC SMV2 VSSH Q264 V264 GAVC UMSV".split(" ");
const RAW = "RGB  DIB  RAW  YUY2 YUYV YUNV UYVY UYNV HDYC I420 IYUV YV12 Y800 Y8   GREY".match(/.{4}(?= |$)/g)!;
const NAMES: [RegExp, string][] = [
  [/^(DIV[3-6]|MP4[123]|AP41|COL[01]|MPG[34]|DVX3|3IVD)$/, "DivX 3"], [/^(DV[A-Z0-9]{2}|CDV.|SL25)$/, "DV"], [/^(IV[0-9]{2}|RT21)$/, "Indeo"], [/^CVID$/, "Cinepak"],
  [/^(WMV.|WVC1|WMVA|WVP2)$/, "Windows Media"], [/^(MPG[12]|MPEG|M[12]V1|PIM[12]|VCR2)$/, "MPEG-2"], [/^(CRAM|MSVC|WHAM|MRLE|RLE )$/, "Microsoft Video"],
  [/^(H263|U263|S263|FLV1|I263|M263|L263|VIVO)$/, "H.263"], [/^(HEVC|H265|X265|HVC1)$/, "H.265"], [/^(TSCC|TSC2)$/, "TechSmith"], [/^FPS1$/, "Fraps"], [/^(HFYU|FFVH|LAGS|FFV1|ULRG|ULY.)$/, "Huffyuv"]];
export const codecName = (codec: string) => NAMES.find(([r]) => r.test(codec.toUpperCase()))?.[1] ?? (codec.replace(/[^\x21-\x7e]/g, "") || "unbekannt");

function kindOf(codec: string): VideoKind | null {
  const c = codec.toUpperCase();
  return MPEG4.includes(c) ? "mpeg4" : JPEG.includes(c) ? "jpeg" : H264.includes(c) ? "h264" : RAW.includes(c) || /^[\0\x03]\0\0\0$/.test(codec) ? "raw" : null;
}
/** Some files name a format nobody knows: look at the first picture. */
export function kindFrom(b: Uint8Array): VideoKind | null {
  if (b[0] === 0xff && b[1] === 0xd8) return "jpeg";
  const i = b[0] === 0 && b[1] === 0 ? (b[2] === 1 ? 3 : b[2] === 0 && b[3] === 1 ? 4 : 0) : 0;
  if (!i) return null;
  if ([0x00, 0x20, 0xb0, 0xb3, 0xb5, 0xb6].includes(b[i])) return "mpeg4";
  return [0x67, 0x47, 0x27, 0x68, 0x65, 0x45, 0x25, 0x09, 0x06].includes(b[i]) ? "h264" : null;
}

/** Programs fill places where nothing moves with a tiny packet that calls itself a whole picture. A real one is never that small (bytes from its start on). */
export const SMALLEST = 12;

/** Does a picture start here that needs no other one? null = cannot tell. */
export function startsKey(kind: VideoKind, b: Uint8Array): boolean | null {
  if (kind === "jpeg" || kind === "raw") return b.length > 0;
  for (let i = 0; i + 4 < b.length; i++) {
    if (b[i] || b[i + 1] || b[i + 2] !== 1) continue;
    if (kind === "mpeg4") { if (b[i + 3] === 0xb6) return b[i + 4] >> 6 === 0 && b.length - i >= SMALLEST; }
    else { const t = b[i + 3] & 31; if (t === 5 || t === 7) return true; if (t === 1) return false; }
  }
  if (kind === "h264" && b.length > 4 && b[0] === 0) {       // with lengths in front instead of start codes
    const t = b[4] & 31;
    if (t === 5 || t === 7) return true;
    if (t === 1) return false;
  }
  return null;
}

/** Lists inside a header: calls `on` for each chunk, `list` = the list it is in. */
function chunks(b: Uint8Array, from: number, to: number, list: string, on: (id: string, from: number, to: number, list: string, start: boolean) => void) {
  for (let i = from; i + 8 <= to;) {
    const id = name(b, i), end = Math.min(to, i + 8 + u32(b, i + 4));
    if (id === "LIST") { const kind = name(b, i + 8); on(id, i + 12, end, kind, true); chunks(b, i + 12, end, kind, on); }
    else on(id, i + 8, end, list, false);
    i = end + ((end - i) & 1);
  }
}

function readHeads(b: Uint8Array): Head[] {
  const all: Head[] = [];
  let perPicture = 0;
  chunks(b, 0, b.length, "hdrl", (id, from, to, list, start) => {
    const h = all[all.length - 1];
    if (start && list === "strl") all.push({ kind: "", handler: "", start: 0, tick: 0, unit: 0, format: new Uint8Array(0), index: null, shape: 0 });
    else if (id === "avih") perPicture = u32(b, from) / 1e6;
    else if (!h || list !== "strl") return;
    else if (id === "strh" && to - from >= 48) {
      const scale = u32(b, from + 20), rate = u32(b, from + 24), t = scale / rate;
      h.kind = name(b, from); h.handler = name(b, from + 4); h.unit = u32(b, from + 44);
      h.tick = t > 0 && Number.isFinite(t) ? t : 0;
      if (h.kind === "vids" && (h.tick < 1 / 1000 || h.tick > 60)) h.tick = perPicture || 1 / 25;
      h.start = u32(b, from + 28);
      if (h.start * h.tick > 3600) h.start = 0;                                     // nonsense
    } else if (id === "strf") h.format = b.slice(from, to);
    else if (id === "indx") h.index = b.slice(from, to);
    else if (id === "vprp" && to - from >= 32) {
      const a = u32(b, from + 20), shape = (a >>> 16) / (a & 0xffff);
      if (shape > 0.3 && shape < 4) h.shape = shape;
    }
  });
  return all;
}

/** Index of the newer files (OpenDML, also over 2 GB): one list per stream, in several parts all over the file. */
async function fromLists(src: Source, h: Head, out: Pieces) {
  const list = (b: Uint8Array) => {
    if (b.length < 24 || b[3] !== 1) return;
    const step = 4 * Math.max(2, u16(b, 0)), base = u64(b, 12), n = Math.min(u32(b, 4), Math.floor((b.length - 24) / step));
    for (let i = 0; i < n; i++) {
      const len = u32(b, 24 + i * step + 4), at = base + u32(b, 24 + i * step);
      if (at < src.size) out.add(at, len & 0x7fffffff, len < 0x80000000);
    }
  };
  const b = h.index!;
  if (b[3] === 1) { list(b); return; }
  const n = Math.min(u32(b, 4), Math.floor((b.length - 24) / 16));
  for (let i = 0; i < n; i++) {
    const at = u64(b, 24 + 16 * i), len = u32(b, 24 + 16 * i + 8);
    if (at && len > 8 && at < src.size) list((await src.read(at, at + len)).subarray(8));
  }
}

/** "01wb" -> 1; -1 = not a piece of a stream */
function streamOf(b: Uint8Array, i: number): number {
  const a = b[i] - 48, c = b[i + 1] - 48;
  if (a < 0 || a > 9 || c < 0 || c > 9) return -1;
  const kind = String.fromCharCode(b[i + 2], b[i + 3]);
  return ["dc", "db", "wb", "iv", "sb"].includes(kind) || (b[i + 2] === 100 && b[i + 3] > 32) ? a * 10 + c : -1;
}

/** The one index at the end of the older files. Its places count from the start of the pictures or of the file. */
async function fromIndex(src: Source, at: number, to: number, movie: number, tracks: Pieces[]): Promise<boolean> {
  const b = await src.read(at, to), ok: number[] = [];
  for (let e = 0; e + 16 <= b.length; e += 16) if (tracks[streamOf(b, e)] && u32(b, e + 12)) ok.push(e);
  if (!ok.length) return false;
  const first = await src.read(movie + 4, movie + 12);
  const right = async (base: number) => {
    for (const e of [ok[0], ok[ok.length >> 1]]) {
      const h = await src.read(base + u32(b, e + 8), base + u32(b, e + 8) + 8);
      if (h.length < 8 || streamOf(h, 0) !== streamOf(b, e)) return false;
    }
    return true;
  };
  for (const base of [movie, 0, ...(streamOf(first, 0) >= 0 ? [movie + 4 - u32(b, ok[0] + 8)] : [])]) {
    if (!(await right(base))) continue;
    for (let e = 0; e + 16 <= b.length; e += 16) {
      const t = tracks[streamOf(b, e)], place = base + u32(b, e + 8) + 8;
      if (t && place <= src.size) t.add(place, u32(b, e + 12), !!(b[e + 4] & 16));
    }
    return true;
  }
  return false;
}

/** No index (a recording that was cut off) or a wrong one: go through the whole file. */
async function fromPieces(src: Source, movies: [number, number][], tracks: Pieces[], kinds: (VideoKind | null)[], progress?: (part: number) => void) {
  let shown = 0;
  for (const [from, to] of movies) for (let i = from + 4; i + 8 <= to;) {
    const h = await src.read(i, i + 8 + 256), n = u32(h, 4), id = name(h, 0), t = streamOf(h, 0);
    if (progress && i - shown > BLOCK) progress((shown = i) / src.size);
    if (id === "LIST" || id === "RIFF") { i += 12; continue; }                      // "rec " around pieces that belong together
    if (t >= 0 && i + 8 + n <= src.size) tracks[t]?.add(i + 8, n, kinds[t] ? startsKey(kinds[t]!, h.subarray(8, 8 + n)) ?? false : true);
    else if (t >= 0 || !/^(ix\d\d|\d\d..|JUNK|idx1)$/.test(id) || i + 8 + n > src.size) { i++; continue; }        // broken here: look for the next piece
    i += 8 + n + (n & 1);
  }
}

/** Reads the header and the index. Throws "avi" when it is none, "empty" when there is nothing to show. */
export async function openAvi(src: Source, progress?: (part: number) => void): Promise<Avi> {
  if (!startsAsAvi(await src.read(0, 12))) throw new Error("avi");
  let heads: Head[] = [], index: [number, number] | null = null;
  const movies: [number, number][] = [];
  for (let at = 0; at + 12 <= src.size;) {
    const h = await src.read(at, at + 12), id = name(h, 0), n = u32(h, 4), kind = name(h, 8), end = Math.min(src.size, at + 8 + n);
    if (id === "RIFF") { at += 12; continue; }
    if (id === "LIST" && kind === "hdrl" && !heads.length) heads = readHeads(await src.read(at + 12, Math.min(end, at + 8 * BLOCK)));
    else if (id === "LIST" && kind === "movi") {
      movies.push([at + 8, n > 4 ? end : src.size]);        // no length: the recording was cut off
      if (n <= 4 || heads.some((x) => x.index)) break;      // the lists say everything
    } else if (id === "idx1" && !index) index = [at + 8, end];
    else if (!/^[\x20-\x7e]{4}$/.test(id)) break;
    at = at + 8 + n + (n & 1);
  }
  const fresh = () => heads.map(() => new Pieces());
  let tracks = fresh();
  const kinds = heads.map((h) => (h.kind === "vids" ? kindOf(h.format.length >= 20 ? name(h.format, 16) : h.handler) ?? kindOf(h.handler) : null));
  const some = () => tracks.some((t, i) => heads[i].kind === "vids" && t.count);
  if (heads.some((h) => h.index)) for (const [i, h] of heads.entries()) if (h.index) await fromLists(src, h, tracks[i]);
  if (some() && !(await places(src, tracks, heads))) tracks = fresh();
  if (!some() && index && movies.length) { tracks = fresh(); await fromIndex(src, index[0], index[1], movies[0][0], tracks); }
  if (!some()) { tracks = fresh(); await fromPieces(src, movies.length ? movies : [[8, src.size]], tracks, kinds, progress); }

  let video: VideoTrack | null = null, sound: SoundTrack | null = null;
  for (const [i, h] of heads.entries()) {
    const f = h.format, t = tracks[i];
    if (h.kind === "vids" && !video && !t.empty && f.length >= 40) {
      let codec = name(f, 16), kind = kindOf(codec);
      if (!kind && kindOf(h.handler)) { kind = kindOf(h.handler); if (!/^[\x20-\x7e]{4}$/.test(codec)) codec = h.handler; }
      if (!kind || kind === "raw") {
        const at = t.len.findIndex((n) => n > 0);
        const seen = at < 0 ? null : kindFrom(await src.read(t.at[at], t.at[at] + 8));
        if (seen && (!kind || seen === "jpeg")) kind = seen;
      }
      const size = Math.min(f.length, Math.max(40, u32(f, 0))), bits = u16(f, 14), colours = bits <= 8 ? Math.min(256, u32(f, 32) || 1 << bits) * 4 : 0;
      video = Object.assign(t, { kind, codec, width: Math.abs(i32(f, 4)), height: Math.abs(i32(f, 8)), upright: i32(f, 8) < 0, bits,
        extra: f.slice(bits <= 8 ? 40 + colours : 40), palette: f.slice(size, size + colours), shape: h.shape, tick: h.tick, start: h.start });
    } else if (h.kind === "auds" && !sound && t.count && f.length >= 14) {
      const align = u16(f, 12), perSecond = u32(f, 8), extra = f.slice(18, 18 + (f.length >= 18 ? u16(f, 16) : 0));
      let tag = u16(f, 0);
      if (tag === 0xfffe && extra.length >= 8) tag = u16(extra, 6);
      // when each piece starts: counted in bytes, or each piece (or block) is one step
      let unit = h.unit, tick = h.tick;
      if (unit && align && unit !== align && tag !== 0x55) unit = align;
      if (!tick || (unit && perSecond && Math.abs(unit / tick / perSecond - 1) > 0.5)) { unit = 1; tick = 1 / (perSecond || 16000); }
      const time = new Float64Array(t.count);
      for (let k = 0, sum = h.start; k < t.count; k++) { time[k] = sum * tick; sum += unit ? t.len[k] / unit : align ? Math.ceil(t.len[k] / align) : 1; }
      sound = Object.assign(t, { tag, channels: Math.max(1, u16(f, 2)), rate: u32(f, 4), perSecond, align, bits: f.length >= 16 ? u16(f, 14) : 0, extra, time });
    }
  }
  if (!video) throw new Error("empty");
  return { video, sound };
}

/** Do the lists point at pieces at all? (Some programs cut files without correcting them.) */
async function places(src: Source, tracks: Pieces[], heads: Head[]): Promise<boolean> {
  for (const [i, t] of tracks.entries()) {
    if (heads[i].kind !== "vids" || !t.count) continue;
    for (const k of [0, t.count >> 1]) {
      const h = await src.read(t.at[k] - 8, t.at[k]);
      if (h.length < 8 || streamOf(h, 0) !== i) return false;
    }
  }
  return true;
}

export const length = (avi: Avi) => {
  const v = avi.video!, s = avi.sound;
  const pictures = (v.start + v.count) * v.tick, last = s ? s.time[s.count - 1] + (s.perSecond ? s.len[s.count - 1] / s.perSecond : 0) : 0;
  return last < pictures * 1.5 + 5 ? Math.max(pictures, last) : pictures;
};

/** The last picture at or before n that needs no other one. The index often tells it, the picture itself for certain. */
export async function keyBefore(src: Source, v: VideoTrack, n: number): Promise<number> {
  if (v.kind === "jpeg" || v.kind === "raw") return n;
  let marked = 0;
  for (let i = 0; i < v.count; i++) marked += v.key[i];
  const listed = marked > 0 && marked < v.count;
  for (let i = n, looked = 0; i > 0 && looked < 4000; i--) {
    if ((listed && !v.key[i]) || !v.len[i]) continue;
    looked++;
    if (startsKey(v.kind!, await src.read(v.at[i], v.at[i] + Math.min(512, v.len[i]))) ?? !!v.key[i]) return i;
  }
  return 0;
}
