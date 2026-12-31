/**
 * The page's side of the AVI player: draws the pictures the worker decoded and plays the sound. The clock is the one of the
 * sound output, so that both stay together; without sound it is the one of the page.
 */
import { startsAsAvi } from "./avi";
import type { Info, Trouble } from "./engine";
import { DIM, light, places } from "./still";
import type { FromWorker, ToWorker } from "./worker";

export type State = "loading" | "playing" | "paused" | "waiting" | "ended";
export interface Watch {
  ready(info: Info): void;
  state(s: State): void;
  time(t: number): void;
  progress(part: number): void;
  bad(t: Trouble): void;
}
/** Where the video is: an address that answers requests for parts, or a file. */
export type From = { url: string; size: number } | File;

/** stays the same for the next video */
let loud = 1, muted = false;

const pause = (ms: number) => new Promise((ok) => setTimeout(ok, ms));
async function bytes(from: From, a: number, b: number, stop: AbortSignal): Promise<ArrayBuffer | null> {
  if (from instanceof Blob) return from.slice(a, b).arrayBuffer().catch(() => null);
  // the server may be restarting or the Wi-Fi gone for a moment
  for (let i = 0; i < 6 && !stop.aborted; i++) {
    try {
      const r = await fetch(from.url, { headers: { Range: `bytes=${a}-${b - 1}` }, signal: stop, credentials: "same-origin" });
      if (r.ok) { const all = await r.arrayBuffer(); return r.status === 206 ? all : all.slice(a, b); }
      if (r.status === 404) return null;
    } catch { /* again */ }
    await pause(500 * (i + 1));
  }
  return null;
}
const start = () => new Worker(new URL("./worker.ts", import.meta.url), { type: "module" });
/** Answers the worker's questions for bytes. */
function serve(w: Worker, from: From, stop: AbortSignal, on: (m: FromWorker) => void) {
  const tell = (m: ToWorker, give: Transferable[] = []) => w.postMessage(m, give);
  w.onmessage = (e: MessageEvent<FromWorker>) => {
    const m = e.data;
    if (m.type !== "need") { on(m); return; }
    void bytes(from, m.from, m.to, stop).then((data) => { if (!stop.aborted) tell({ type: "bytes", id: m.id, data }, data ? [data] : []); });
  };
  w.onerror = () => on({ type: "bad", trouble: { why: "broken" } });
  tell({ type: "open", size: from instanceof Blob ? from.size : from.size });
  return tell;
}

/** Is this an AVI file, whatever its name says? */
export async function reallyAvi(from: From): Promise<boolean> {
  const b = await bytes(from, 0, 12, new AbortController().signal);
  return !!b && startsAsAvi(new Uint8Array(b));
}

/** A picture of an AVI file for its preview (which one: still.ts), and how it is to be shown; null = cannot be shown. */
export function stillOf(from: From, ms = 30000): Promise<{ image: ImageBitmap; info: Info } | null> {
  return new Promise((ok) => {
    const w = start(), stop = new AbortController();
    let best: { image: ImageBitmap; info: Info } | null = null, most = -1, left: number[] = [], run = 0;
    const done = () => { clearTimeout(t); stop.abort(); w.terminate(); ok(best); };
    const t = setTimeout(done, ms);
    // the first one exactly there, the others only near it
    const next = () => { if (most >= DIM || !left.length) done(); else tell({ type: "from", run: ++run, time: left.shift()!, look: run > 1 }); };
    const tell = serve(w, from, stop.signal, (m) => {
      if (stop.signal.aborted) return;
      if (m.type === "ready") { best = { image: m.first, info: m.info }; left = places(m.info.duration); next(); }
      else if (m.type === "picture") {
        const l = best && m.run === run ? light(m.image) : -1;
        if (l > most) { best!.image.close(); best!.image = m.image; most = l; } else m.image.close();
        if (m.run === run) next();
      } else if (m.type === "bad") done();
      else if (m.type === "end" && m.run === run) next();
    });
  });
}

export class Player {
  private w = start();
  private stop = new AbortController();
  private tell: (m: ToWorker) => void;
  private g: CanvasRenderingContext2D;
  private info: Info | null = null;
  private ctx: AudioContext | null = null;
  private gain: GainNode | null = null;
  /** the browser has allowed the sound */
  private heard = false;
  /** the page's own clock for videos without sound */
  private own = { at: 0, since: 0 };

  private run = 0; private shown = 0; private told = 0; private last = -1;
  private pictures: { at: number; image: ImageBitmap }[] = [];
  private sounds: { at: number; rate: number; data: Float32Array[] }[] = [];
  private playing = new Set<AudioBufferSourceNode>();
  private soundTo = 0; private over = false;
  /** all pictures are here, the last one stays while the sound goes on */
  private still = false;
  /** clock time of the beginning of the video; null = waits for enough pictures and sound */
  private zero: number | null = null;
  private place = 0;                                        // where it stands while the clock does not run
  private want = false; private hidden = false;
  private looking = false; private next: number | null = null;
  private frame = 0; private lock: { release(): Promise<void> } | null = null;
  state: State = "loading";

  constructor(private canvas: HTMLCanvasElement, from: From, private watch: Watch, play: boolean) {
    this.g = canvas.getContext("2d", { alpha: false })!;
    this.want = play;
    this.tell = serve(this.w, from, this.stop.signal, (m) => this.got(m));
    document.addEventListener("visibilitychange", this.seen);
  }

  private set(s: State) {
    if (s === this.state) return;
    this.state = s;
    this.watch.state(s);
    void this.awake(s === "playing" || s === "waiting");
  }
  /** The screen stays on, as with every other video. */
  private async awake(on: boolean) {
    try {
      const api = (navigator as { wakeLock?: { request(k: "screen"): Promise<{ release(): Promise<void> }> } }).wakeLock;
      if (on && !this.lock && api) { const l = await api.request("screen"); if (this.state === "playing" || this.state === "waiting") this.lock = l; else await l.release(); }
      else if (!on && this.lock) { const l = this.lock; this.lock = null; await l.release(); }
    } catch { /* then it goes dark */ }
  }

  private got(m: FromWorker) {
    if (this.stop.signal.aborted) { if ("image" in m) m.image.close(); return; }
    if (m.type === "progress") this.watch.progress(m.part);
    else if (m.type === "bad") { this.halt(); this.watch.bad(m.trouble); }
    else if (m.type === "ready") {
      this.info = m.info;
      this.canvas.width = m.info.width; this.canvas.height = m.info.height;
      this.draw(m.first);
      this.watch.ready(m.info);
      if (this.want) this.begin(0); else { this.zero = null; this.set("paused"); }
    } else if (m.type === "picture") {
      if (m.run !== this.run) { m.image.close(); return; }
      if (this.looking) { this.draw(m.image); return; }
      if (this.last < 0 && !this.pictures.length) this.g.drawImage(m.image, 0, 0, this.canvas.width, this.canvas.height);        // at once, whatever the clock says
      this.pictures.push(m);
      this.ready();
    } else if (m.type === "sound") {
      if (m.run !== this.run) return;
      this.soundTo = m.at + m.data[0].length / m.rate;
      if (this.zero === null) this.sounds.push(m); else this.sound(m);
      this.ready();
    } else if (m.type === "quiet") {
      if (m.run === this.run) { this.soundTo = Infinity; this.ready(); }
    } else if (m.type === "still") {
      if (m.run === this.run) { this.still = true; this.ready(); }
    } else if (m.type === "end" && m.run === this.run) {
      if (this.looking) { this.looking = false; if (this.next !== null) this.look(this.next); return; }
      this.over = true;
      this.ready();
    }
  }
  private draw(image: ImageBitmap) { this.g.drawImage(image, 0, 0, this.canvas.width, this.canvas.height); image.close(); }

  /* ---- the clock */
  private clock() { return this.ctx ? this.ctx.currentTime : this.own.at + (this.own.since ? (performance.now() - this.own.since) / 1000 : 0); }
  private async go(): Promise<boolean> {
    if (!this.ctx) { this.own.since ||= performance.now(); return true; }
    // without a tap on the page some browsers do not allow sound, and then never answer
    await Promise.race([this.ctx.resume().catch(() => {}), pause(500)]);
    return (this.heard = this.ctx.state === "running");
  }
  private rest() {
    if (this.ctx) void this.ctx.suspend().catch(() => {});
    else { this.own.at = this.clock(); this.own.since = 0; }
  }
  /** The moment of the video that is seen and heard now. */
  now(): number {
    if (this.zero === null) return this.place;
    const late = this.ctx ? this.ctx.outputLatency || this.ctx.baseLatency || 0 : 0;
    return Math.max(this.place, this.clock() - this.zero - late);
  }

  /** Is there enough to go on? */
  private ready() {
    if (!this.want || this.hidden || this.looking || !this.info || this.state === "playing") return;
    const t = this.zero === null ? this.place : this.now(), sound = !this.ctx || this.over || this.soundTo > Math.min(t + 0.4, this.info.duration - 0.05);
    if (!this.over && ((this.pictures.length < 3 && !this.still) || !sound)) return;
    this.set("playing");
    if (this.zero === null) {
      this.zero = this.clock() + (this.ctx ? 0.03 : 0) - this.place;
      for (const s of this.sounds.splice(0)) this.sound(s);
    }
    const run = this.run;
    void this.go().then((ok) => {
      if (!ok && run === this.run && this.state === "playing") { this.want = false; this.rest(); this.set("paused"); }
    });
    cancelAnimationFrame(this.frame);
    this.frame = requestAnimationFrame(this.step);
  }

  private sound(s: { at: number; rate: number; data: Float32Array[] }) {
    const { ctx, gain } = this;
    if (!ctx || !gain || this.zero === null) return;
    const n = s.data[0].length, b = ctx.createBuffer(s.data.length, n, s.rate), src = ctx.createBufferSource();
    s.data.forEach((d, c) => b.copyToChannel(d, c));
    src.buffer = b;
    src.connect(gain);
    const at = Math.round((this.zero + s.at) * ctx.sampleRate) / ctx.sampleRate, late = ctx.currentTime - at;
    if (late >= n / s.rate) return;
    if (late > 0) src.start(0, late); else src.start(at);
    this.playing.add(src);
    src.onended = () => { this.playing.delete(src); src.disconnect(); };
  }

  /** Every time the screen is drawn: show the picture that belongs there. */
  private step = () => {
    if (this.state !== "playing" || !this.info) return;
    const t = this.now(), half = Math.min(0.01, this.info.tick / 2);
    let pic: { at: number; image: ImageBitmap } | null = null;
    while (this.pictures.length && this.pictures[0].at <= t + half) { pic?.image.close(); pic = this.pictures.shift()!; this.shown++; }
    if (pic) { this.last = pic.at; this.draw(pic.image); }
    if (this.shown !== this.told || this.frame % 12 === 0) { this.told = this.shown; this.tell({ type: "at", run: this.run, shown: this.shown, now: t }); }
    this.watch.time(Math.min(t, this.info.duration));
    if ((this.over || (this.still && t >= this.info.duration)) && !this.pictures.length && t >= Math.max(this.last + this.info.tick, Math.min(this.soundTo, this.info.duration))) {
      this.halt(); this.place = this.info.duration; this.want = false;
      this.watch.time(this.info.duration);
      this.set("ended");
      return;
    }
    // nothing more to show or to hear: wait until there is (short delays are not worth stopping the sound)
    if (!this.over && ((!this.still && !this.pictures.length && t > Math.max(this.last, this.place) + 0.8) || (this.ctx && this.soundTo < t + 0.02))) { this.place = t; this.rest(); this.set("waiting"); this.tell({ type: "at", run: this.run, shown: this.shown, now: t }); return; }
    this.frame = requestAnimationFrame(this.step);
  };

  /** Stops the clock and forgets everything that was ready. */
  private halt() {
    cancelAnimationFrame(this.frame);
    this.rest();
    for (const s of this.playing) { s.onended = null; try { s.stop(); } catch { /* never started */ } s.disconnect(); }
    this.playing.clear();
    for (const p of this.pictures) p.image.close();
    this.pictures = []; this.sounds = [];
    this.zero = null;
  }
  private begin(t: number) {
    if (this.info?.sound && !this.ctx) this.open(this.info.sound);
    this.halt();
    this.run++; this.shown = this.told = 0; this.last = -1; this.soundTo = t; this.over = this.still = false; this.looking = false; this.next = null;
    this.place = t;
    this.set(this.want ? "waiting" : "paused");
    this.tell({ type: "from", run: this.run, time: t, look: false });
  }
  private open(rate: number) {
    try {
      const session = (navigator as { audioSession?: { type: string } }).audioSession;
      if (session) session.type = "playback";               // iPad: also with the switch on silent, like other videos
      // the rate of the file: then the pieces join without a click
      try { this.ctx = new AudioContext({ sampleRate: rate, latencyHint: "playback" }); } catch { this.ctx = new AudioContext(); }
      this.gain = this.ctx.createGain();
      this.gain.connect(this.ctx.destination);
      this.volume(loud, muted);
    } catch { this.ctx = null; }
  }

  /* ---- what the buttons do */
  play() {
    if (!this.info || this.want) return;
    this.want = true;
    // Safari allows sound only during a tap, and pictures may still be missing now
    if (this.ctx && !this.heard) void this.ctx.resume().then(() => { this.heard = true; if (this.state !== "playing") this.rest(); }, () => {});
    if (this.state === "ended") { this.begin(0); return; }
    if (this.run === 0 || this.looking) { this.begin(this.place); return; }
    this.set("waiting");
    this.ready();
  }
  pause() {
    if (!this.want) return;
    this.want = false;
    this.place = this.now();
    cancelAnimationFrame(this.frame);
    this.rest();
    this.set("paused");
  }
  toggle() { if (this.want) this.pause(); else this.play(); }
  /** While the slider moves only key pictures are shown; `end` = let go. */
  seek(t: number, end: boolean) {
    if (!this.info) return;
    t = Math.max(0, Math.min(t, this.info.duration - this.info.tick));
    this.watch.time(t);
    if (end) { this.begin(t); return; }
    if (this.looking) { this.next = t; this.place = t; return; }
    this.halt();
    this.look(t);
  }
  private look(t: number) {
    this.next = null; this.looking = true; this.place = t;
    this.run++;
    this.tell({ type: "from", run: this.run, time: t, look: true });
  }
  volume(v: number, off: boolean) {
    loud = v; muted = off;
    if (this.gain) this.gain.gain.value = off ? 0 : v * v;
  }
  get level() { return { loud, muted }; }
  get duration() { return this.info?.duration ?? 0; }

  /** In the background nothing is drawn: stop, and go on when the page is back. */
  private seen = () => {
    const away = document.visibilityState === "hidden";
    if (away === this.hidden) return;
    this.hidden = away;
    if (!this.want) return;
    if (away) { this.place = this.now(); cancelAnimationFrame(this.frame); this.rest(); this.set("waiting"); } else this.ready();
  };

  close() {
    document.removeEventListener("visibilitychange", this.seen);
    this.halt();
    this.want = false;
    this.state = "ended";
    void this.awake(false);
    this.stop.abort();
    this.w.terminate();
    void this.ctx?.close().catch(() => {});
  }
}
