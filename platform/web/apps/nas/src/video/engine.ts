/**
 * Plays an AVI file: reads it, decodes pictures and sound a little ahead and hands them out. Runs in a worker (worker.ts), so
 * that the page stays smooth; the page shows the pictures in time with the sound (AviPlayer.tsx).
 */
import { Blocks, SMALLEST, codecName, keyBefore, length, openAvi, type Avi, type SoundTrack, type Source, type VideoTrack } from "./avi";
import { pictures, type Maker, type Pictures } from "./pictures";
import { join, soundDecoder, soundName, type SoundDecoder } from "./sound";

export interface Info {
  /** width : height as it should look, and how many rows of pixels there are */
  shape: number; width: number; height: number;
  duration: number; tick: number;
  /** its rate; null = the video has no sound */
  sound: number | null;
  /** the name of a sound format that cannot be played */
  silent: string | null;
}
export type Trouble = { why: "format"; name: string } | { why: "broken" | "network" };

export interface Out {
  progress(part: number): void;
  ready(info: Info, first: ImageBitmap): void;
  bad(t: Trouble): void;
  picture(run: number, at: number, image: ImageBitmap): void;
  sound(run: number, at: number, rate: number, data: Float32Array[]): void;
  /** the sound is over, there may be more pictures */
  quiet(run: number): void;
  /** the pictures are over, there may be more sound (the last one stays) */
  still(run: number): void;
  /** nothing comes after this */
  end(run: number): void;
}

/** so much sound is ready before it is needed, in seconds */
const SOUND_AHEAD = 3;
/** sound is handed out in pieces of this length */
const PIECE = 0.25;

/** The sound of the file, decoded piece by piece. */
class Voice {
  /** sound is ready up to here */
  until = 0;
  done = false;
  private n = 0; private pos = 0; private from = 0;
  private held: Float32Array[][] = []; private heldAt = 0; private heldFor = 0; private rate = 0;
  constructor(private src: Source, private s: SoundTrack, private dec: SoundDecoder) {}

  async seek(t: number) {
    await this.dec.reset();
    let a = 0, z = this.s.count;                            // the last piece that starts at or before t …
    while (a + 1 < z) { const m = (a + z) >> 1; if (this.s.time[m] <= t) a = m; else z = m; }
    if ([0x55, 0x50, 0x2000].includes(this.s.tag)) while (a > 0 && this.s.time[a] > t - 0.15) a--;       // … a bit earlier: these need a moment to get in
    this.n = a; this.pos = this.s.time[a]; this.from = t; this.until = t; this.done = false;
    this.held = []; this.heldFor = 0;
  }
  private take(): { at: number; rate: number; data: Float32Array[] } | null {
    if (!this.held.length) return null;
    const p = { at: this.heldAt, rate: this.rate, data: join(this.held) };
    this.held = []; this.heldFor = 0;
    return p;
  }
  /** Decodes one piece of the file; returns the sound when there is enough of it. */
  async step(): Promise<{ at: number; rate: number; data: Float32Array[] } | null> {
    if (this.n >= this.s.count) { this.done = true; return this.take(); }
    const k = this.n++, r = this.s.len[k] ? await this.dec.decode(await this.src.read(this.s.at[k], this.s.at[k] + this.s.len[k])) : null;
    // a gap in the recording, or its clock runs differently: go with the file
    if (Math.abs(this.s.time[k] - this.pos) > 0.3) this.pos = this.s.time[k];
    if (!r) return null;
    const n = r.data[0].length, at = this.pos;
    this.pos += n / r.rate;
    const cut = Math.max(0, Math.round((Math.max(this.from, this.until) - at) * r.rate));     // already handed out, or before the place we want
    if (cut >= n) return null;
    let ready = null;
    const start = at + cut / r.rate;
    if (this.held.length && (r.rate !== this.rate || start - this.until > 0.002 || r.data.length !== this.held[0].length)) ready = this.take();
    if (!this.held.length) { this.heldAt = start - this.until < 0.002 && start > this.until - 0.002 && this.until > this.from ? this.until : start; this.rate = r.rate; }
    this.held.push(cut ? r.data.map((c) => c.subarray(cut)) : r.data);
    this.heldFor += (n - cut) / r.rate;
    this.until = this.heldAt + this.heldFor;
    return ready ?? (this.heldFor >= PIECE ? this.take() : null);
  }
  close() { this.dec.close(); }
}

export class Engine {
  private src: Blocks;
  private avi!: Avi;
  private v!: VideoTrack;
  private pics: Pictures | null = null;
  private voice: Voice | null = null;
  private current = 0;                                      // the run that counts; an older one stops as soon as it notices
  private running: Promise<void> = Promise.resolve();
  private wake: () => void = () => {};
  private shown = 0; private made = 0; private lost = 0; private now = 0; private closed = false;
  /** the place from which on pictures are wanted */
  private wanted = 0;
  private sending: Promise<void> = Promise.resolve();
  private peek: ((image: ImageBitmap | null) => void) | null = null;
  private most = 8;

  constructor(size: number, load: (from: number, to: number) => Promise<Uint8Array>, private make: Maker, private out: Out, block?: number) { this.src = new Blocks(size, load, block); }

  async open() {
    let format = "";
    try {
      this.avi = await openAvi(this.src, (p) => this.out.progress(p));
      const v = (this.v = this.avi.video!), s = this.avi.sound;
      format = codecName(v.codec);
      if (!v.kind) throw new Error("format");
      this.pics = await pictures(v, this.make, (place, make) => this.give(place, make));
      const first = await this.first();
      if (this.closed) { first?.close(); return; }
      if (!first) throw new Error("broken");
      this.most = Math.max(4, Math.min(16, Math.floor(64e6 / (first.width * first.height * 4))));
      const dec = s ? await soundDecoder(s).catch(() => null) : null;
      if (dec) this.voice = new Voice(this.src, s!, dec);
      this.out.ready({ shape: this.pics.shape || first.width / first.height, width: first.width, height: first.height, duration: length(this.avi), tick: v.tick,
        sound: dec ? s!.rate : null, silent: s && !dec ? soundName(s.tag) : null }, first);
    } catch (e) { this.fail(e, format); }
  }
  private fail(e: unknown, format = "") {
    if (this.closed) return;
    const m = (e as Error)?.message ?? "";
    this.out.bad(m === "network" ? { why: "network" } : m === "format" ? { why: "format", name: format || codecName(this.v?.codec ?? "") } : { why: "broken" });
  }

  /** The first picture there is: shows the shape of the video and that it can be decoded. */
  private async first(): Promise<ImageBitmap | null> {
    const v = this.v;
    for (let n = 0, tries = 0; n < v.count && tries < 5; n++) {
      if (!v.len[n]) continue;
      const data = await this.packet(n), key = this.isKey(n, data);
      if (!key && n < v.count - 1 && tries === 0 && n < 300) continue;
      tries++;
      const got = await this.one(n, data);
      if (got) return got;
    }
    return null;
  }
  private isKey(n: number, data: Uint8Array): boolean {
    const v = this.v;
    if (v.kind === "jpeg" || v.kind === "raw") return true;
    for (let i = 0; i + 4 < Math.min(data.length, 600); i++) if (!data[i] && !data[i + 1] && data[i + 2] === 1) {
      if (v.kind === "mpeg4") { if (data[i + 3] === 0xb6) return data[i + 4] >> 6 === 0 && data.length - i >= SMALLEST; } else { const t = data[i + 3] & 31; if (t === 5 || t === 7) return true; if (t === 1) return !!v.key[n] && n === 0; }
    }
    return !!v.key[n];
  }
  private packet(n: number) { return this.v.len[n] ? this.src.read(this.v.at[n], this.v.at[n] + this.v.len[n]) : Promise.resolve(new Uint8Array(0)); }

  /** Only the key picture n. */
  private async one(n: number, data: Uint8Array): Promise<ImageBitmap | null> {
    const p = this.pics!;
    let image: ImageBitmap | null = null, got = false;
    await p.restart(n);
    this.wanted = n;
    this.peek = (i) => { if (got) i?.close(); else { image = i; got = !!i; } };
    try { await p.put(data, n, true); await p.end(); await this.sending; } finally { this.peek = null; }
    return image;
  }

  /** A picture is ready. Before the place we want it is only decoded, not made. */
  private give(place: number, make: () => Promise<ImageBitmap | null>) {
    if (place < this.wanted) return;
    const run = this.current, at = (this.v.start + place) * this.v.tick, peek = this.peek, image = make();
    if (!peek) this.made++;
    this.sending = this.sending.then(async () => {
      const i = await image.catch(() => null);
      if (peek) peek(i);
      else if (run !== this.current || this.closed) i?.close();
      else if (i) this.out.picture(run, at, i);
      else { this.lost++; this.wake(); }                    // a broken one: the picture before stays
    });
  }

  /** Go to `time` and play from there; with `look` only show the nearest key picture (while the slider is moved). */
  from(run: number, time: number, look: boolean) {
    this.current = run;
    this.wake();
    this.running = this.running.then(() => (run === this.current && !this.closed ? this.play(run, time, look) : undefined)).catch((e) => { if (run === this.current) this.fail(e); });
  }
  /** The page has taken `shown` pictures of this run and is at `now`. */
  at(run: number, shown: number, now: number) {
    if (run !== this.current) return;
    this.shown = Math.max(this.shown, shown); this.now = now;
    this.wake();
  }

  private async play(run: number, time: number, look: boolean) {
    const v = this.v, p = this.pics!, old = () => run !== this.current || this.closed;
    let place = Math.max(0, Math.min(v.count - 1, Math.floor(time / v.tick - v.start + 1e-6)));
    while (place > 0 && !v.len[place]) place--;             // an empty place: still shows the picture before
    let n = await keyBefore(this.src, v, place);
    if (old()) return;
    if (look) {
      const image = await this.one(n, await this.packet(n));
      if (old()) image?.close(); else { if (image) this.out.picture(run, (v.start + n) * v.tick, image); this.out.end(run); }
      return;
    }
    this.shown = this.made = this.lost = 0; this.now = time; this.wanted = place;
    await p.restart(n);
    await this.voice?.seek(time);
    let ended = false, breath = performance.now();
    while (!old()) {
      const voice = this.voice, full = this.made - this.lost - this.shown >= this.most, seen = (v.start + n) * v.tick;
      const loud = !voice || voice.done || voice.until > this.now + SOUND_AHEAD;
      if (!loud && (full || ended || voice!.until < Math.max(time, seen) + 0.5)) {
        const s = await voice!.step();
        if (old()) return;
        if (s) this.out.sound(run, s.at, s.rate, s.data);
        if (voice!.done) this.out.quiet(run);
      } else if (!full && !ended) {
        if (n < v.count) {
          p.hurry(n < place - 1 || seen < this.now - 0.15);
          const data = await this.packet(n);
          if (old()) return;
          await p.put(data, n, !!v.key[n] || n === 0 || v.kind === "jpeg" || v.kind === "raw" || (v.kind === "h264" && this.isKey(n, data)));
          this.src.ahead(v.at[n]);
          n++;
        } else { await p.end(); ended = true; void this.sending.then(() => { if (!old()) this.out.still(run); }); }
      } else if (ended && (!voice || voice.done)) {
        await this.sending;
        if (!old()) this.out.end(run);
        return;
      } else await new Promise<void>((ok) => { this.wake = ok; });
      if (performance.now() - breath > 12) { await tick(); breath = performance.now(); }               // let messages in
    }
  }

  close() {
    this.closed = true; this.current = -1;
    this.wake();
    this.running.finally(() => { this.pics?.close(); this.voice?.close(); });
  }
}

/** A turn of the event loop without the waiting time of setTimeout. */
const tick = () => new Promise<void>((ok) => {
  const { port1, port2 } = new MessageChannel();
  port1.onmessage = () => { port1.close(); ok(); };
  port2.postMessage(0);
});
