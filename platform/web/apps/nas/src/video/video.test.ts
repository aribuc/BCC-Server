/* The own AVI player (npm test, Node): reader, sound, pictures, engine. The checksums stand for pictures and sound that were
   compared with ffmpeg, picture by picture. */
// @ts-expect-error -- node types are not installed; the test runs in node
import { createHash } from "node:crypto";
// @ts-expect-error -- node types are not installed; the test runs in node
import { readFileSync } from "node:fs";
import { codecName, isAvi, keyBefore, openAvi, startsAsAvi, type Avi, type Source } from "./avi";
import { Engine, type Info, type Trouble } from "./engine";
import { wholeJpeg } from "./pictures";
import { ac3Frame, ima, ms, pcm } from "./sound";
import { brightest, places } from "./still";

const process = (globalThis as unknown as { process: { env: Record<string, string | undefined>; exitCode: number; exit(n: number): void; on(what: "exit", f: () => void): void } }).process;
let failed = 0, done = false;
process.on("exit", () => { if (!done) { console.log("FAIL stopped in the middle: something never answered"); process.exitCode = 1; } });
async function t(name: string, fn: () => void | Promise<void>) {
  try { await fn(); console.log("ok  ", name); } catch (e) { failed++; console.log("FAIL", name, e); }
}
function eq(a: unknown, b: unknown, what = "") {
  const sa = JSON.stringify(a), sb = JSON.stringify(b);
  if (sa !== sb) throw new Error(`${what}: ${sa} != ${sb}`);
}
const DIR = "apps/nas/src/video/";                          // npm test runs in web/
const file = (name: string) => new Uint8Array(readFileSync(DIR + name));
const sha = (b: Uint8Array | string) => createHash("sha256").update(b).digest("hex");
const source = (b: Uint8Array): Source => ({ size: b.length, read: async (from, to) => b.slice(Math.max(0, from), Math.min(b.length, to)) });

/* ---- a small AVI file, put together by hand */
const s4 = (x: string) => [...x].map((c) => c.charCodeAt(0));
const w2 = (n: number) => [n & 255, (n >> 8) & 255], w4 = (n: number) => [...w2(n & 0xffff), ...w2(Math.floor(n / 65536) & 0xffff)];
const chunk = (id: string, b: number[]) => [...s4(id), ...w4(b.length), ...b, ...(b.length & 1 ? [0] : [])];
const list = (id: string, ...parts: number[][]) => chunk("LIST", [...s4(id), ...parts.flat()]);
const strh = (kind: string, handler: string, scale: number, rate: number, n: number, unit: number) => chunk("strh", [...s4(kind), ...s4(handler), ...w4(0), ...w4(0), ...w4(0), ...w4(scale), ...w4(rate), ...w4(0), ...w4(n), ...w4(0), ...w4(0xffffffff), ...w4(unit), ...w4(0), ...w4(0)]);
const JPEGS = [1, 2, 3, 4].map((k) => [0xff, 0xd8, 0xff, 0xc0, 0, 11, 8, 0, 16, 0, 16, 1, 1, 0x11, 0, 0xff, 0xda, 0, 8, 1, 1, 0, 0, 63, 0, ...Array.from({ length: 10 * k + (k & 1) }, (_, i) => i & 127), 0xff, 0xd9]);
type Way = "from the pictures" | "from the file" | "lists" | "wrong" | "none" | "cut off";
function build(way: Way): Uint8Array {
  const sounds = [1, 2, 3, 4].map((k) => Array.from({ length: 800 }, (_, i) => (i * k) & 255));
  const heads = (video: number[], sound: number[]) => list("hdrl", chunk("avih", [...w4(100000), ...Array(52).fill(0)]),
    list("strl", strh("vids", "MJPG", 1, 10, 4, 0), chunk("strf", [...w4(40), ...w4(16), ...w4(16), ...w2(1), ...w2(24), ...s4("MJPG"), ...Array(20).fill(0)]), video),
    list("strl", strh("auds", "\0\0\0\0", 1, 8000, 3200, 1), chunk("strf", [...w2(1), ...w2(1), ...w4(8000), ...w4(8000), ...w2(1), ...w2(8), ...w2(0)]), sound));
  const none = way === "lists" ? chunk("indx", Array(40).fill(0)) : [];
  const head = heads(none, none), movi: number[] = s4("movi"), base = 12 + head.length + 8;
  const at: [string, number, number][] = [];
  JPEGS.forEach((j, k) => { for (const [id, b] of [["00dc", j], ["01wb", sounds[k]]] as [string, number[]][]) { at.push([id, movi.length, b.length]); for (const x of chunk(id, b)) movi.push(x); } });
  let top = head, tail: number[] = [];
  if (way === "lists") {
    const supers = [0, 1].map((n) => {
      const mine = at.filter(([id]) => id.startsWith(`0${n}`)), place = base + movi.length;
      const ix = chunk(`ix0${n}`, [...w2(2), 0, 1, ...w4(mine.length), ...s4(n ? "01wb" : "00dc"), ...w4(base), ...w4(0), ...w4(0), ...mine.flatMap(([, p, l]) => [...w4(p + 8), ...w4(l)])]);
      for (const x of ix) movi.push(x);
      return chunk("indx", [...w2(4), 0, 0, ...w4(1), ...s4(n ? "01wb" : "00dc"), ...w4(0), ...w4(0), ...w4(0), ...w4(place), ...w4(0), ...w4(ix.length), ...w4(4)]);
    });
    top = heads(supers[0], supers[1]);
  } else if (way !== "none" && way !== "cut off") {
    const add = way === "from the file" ? base : way === "wrong" ? 7 : 0;
    tail = chunk("idx1", at.flatMap(([id, p, l]) => [...s4(id), ...w4(16), ...w4(p + add), ...w4(l)]));
  }
  const pictures = [...s4("LIST"), ...w4(way === "cut off" ? 0 : movi.length), ...movi], body = [...s4("AVI "), ...top, ...pictures, ...tail];
  return new Uint8Array([...s4("RIFF"), ...w4(way === "cut off" ? 0 : body.length), ...body]);
}
const where = (a: Avi) => [a.video!, a.sound!].map((x) => Array.from({ length: x.count }, (_, i) => [x.at[i], x.len[i]]));

/* ---- the engine without a browser */
const wasm = WebAssembly.compile(file("mpeg4/mpeg4.wasm"));
type Pic = { width: number; height: number; data: Uint8Array; close(): void };
async function play(b: Uint8Array, jump = 0) {
  let open = 0, ready: () => void = () => {}, over: () => void = () => {}, shown = 0, now = jump;
  const out = { info: null as Info | null, trouble: null as Trouble | null, pictures: [] as { at: number; data: Uint8Array }[], sound: [] as { at: number; rate: number; data: Float32Array[] }[], still: -1, left: 0 };
  const pic = (data: Uint8Array, width: number, height: number) => { open++; return { width, height, data, close: () => { open--; } } as Pic as unknown as ImageBitmap; };
  const e = new Engine(b.length, async (from, to) => b.slice(from, to), { rgba: async (d, w, h) => pic(new Uint8Array(d), w, h), jpeg: async (d) => pic(d.slice(), 16, 16), mpeg4: () => wasm }, {
    progress() {}, ready(i, first) { out.info = i; first.close(); ready(); }, bad(x) { out.trouble = x; ready(); over(); },
    picture(run, at, image) { const p = image as unknown as Pic; out.pictures.push({ at, data: p.data }); p.close(); shown++; now = Math.max(now, at); queueMicrotask(() => e.at(run, shown, now)); },
    sound(_, at, rate, data) { out.sound.push({ at, rate, data }); }, quiet() {}, still() { out.still = out.pictures.length; }, end() { over(); },
  }, 16 * 1024);
  const answer = (start: (ok: () => void) => void) => new Promise<void>((ok, bad) => { const limit = setTimeout(() => bad(new Error("never answers")), 8000); start(() => { clearTimeout(limit); ok(); }); });
  await answer((ok) => { ready = ok; void e.open(); });
  // like on the page the clock goes on when the pictures are over
  const clock = setInterval(() => { if (out.still >= 0) e.at(1, shown, (now += 0.5)); }, 1);
  try { if (out.info && !out.trouble) await answer((ok) => { over = ok; e.from(1, jump, false); }); } finally { clearInterval(clock); e.close(); }
  out.left = open;
  return out;
}
const pictureSum = (p: { at: number; data: Uint8Array }[]) => { const h = createHash("sha256"); for (const x of p) h.update(x.at.toFixed(4)).update(x.data); return h.digest("hex").slice(0, 24); };
const soundSum = (data: Float32Array[]) => sha(new Uint8Array(new Int16Array(data.flatMap((d) => [...d].map((x) => Math.round(x * 32767)))).buffer)).slice(0, 24);

const SUMS = JSON.parse(readFileSync(DIR + "test/sums.json", "utf8")) as Record<string, string | number>;
const now: Record<string, string | number> = {};
const known = (name: string, value: string | number) => { now[name] = value; if (!process.env.NEW_SUMS) eq(value, SUMS[name], name); };

async function main() {
  await t("mpeg4.wasm belongs to mpeg4.c (else: run mpeg4/build.sh)", () => eq(readFileSync(DIR + "mpeg4/mpeg4.wasm.source", "utf8").trim().split(/\s/)[0], sha(file("mpeg4/mpeg4.c"))));
  await t("what is an AVI file", () => {
    eq([isAvi("Urlaub.AVI"), isAvi("a.divx"), isAvi("x", "video/x-msvideo"), isAvi("a.mp4", "video/mp4"), isAvi("avi.txt")], [true, true, true, false, false]);
    eq([startsAsAvi(build("none")), startsAsAvi(new Uint8Array(20))], [true, false]);
    eq(["DIV3", "MP43", "dvsd", "IV50", "cvid", "WMV3", "AB\0C"].map(codecName), ["DivX 3", "DivX 3", "DV", "Indeo", "Cinepak", "Windows Media", "ABC"]);
  });

  const plain = await openAvi(source(build("from the pictures")));
  await t("reader: pictures, sound and their times", async () => {
    eq([plain.video!.kind, plain.video!.width, plain.video!.tick, plain.video!.count], ["jpeg", 16, 0.1, 4]);
    eq([plain.sound!.tag, plain.sound!.rate, Array.from(plain.sound!.time)], [1, 8000, [0, 0.1, 0.2, 0.3]]);
    const b = build("from the pictures");
    eq(where(plain)[0].map(([at, len]) => [...b.subarray(at, at + len)]), JPEGS);
  });
  for (const way of ["from the file", "wrong", "none", "cut off"] as Way[]) await t(`reader: index ${way}`, async () => eq(where(await openAvi(source(build(way)))), where(plain)));
  await t("reader: lists of the newer files", async () => {
    const b = build("lists"), a = await openAvi(source(b));
    eq(where(a)[0].map(([at, len]) => [...b.subarray(at, at + len)]), JPEGS);
    eq(a.sound!.count, 4);
  });
  await t("reader: no AVI, nothing in it", async () => {
    const why = async (b: Uint8Array) => openAvi(source(b)).then(() => "opened", (e) => (e as Error).message);
    eq([await why(new Uint8Array(100)), await why(build("none").slice(0, 60))], ["avi", "empty"]);
    // only the start was copied: the prepared (still empty) index in the header is no picture
    for (const n of [40, 200, 4000, 8900]) eq(await why(file("test/halb.avi").slice(0, n)), "empty", `${n} bytes`);
  });

  await t("sound: numbers of 8, 16, 24 bits, telephone curves", () => {
    eq([...pcm(new Uint8Array([0, 128, 255]), 1, 8, "int")[0]], [-1, 0, 127 / 128]);
    eq(pcm(new Uint8Array([0, 128, 255, 127]), 2, 16, "int").map((x) => [...x]), [[-1], [32767 / 32768]]);
    eq([...pcm(new Uint8Array([0, 0, 128, 0, 0, 64]), 1, 24, "int")[0]], [-1, 0.5]);
    eq([...pcm(new Uint8Array([0, 0xff, 0x80]), 1, 8, "u")[0]].map((x) => Math.round(x * 32768)), [-32124, 0, 32124]);
    eq([...pcm(new Uint8Array([0x55, 0xd5, 0x2a]), 1, 8, "a")[0]].map((x) => Math.round(x * 32768)), [-8, 8, -32256]);
  });
  await t("sound: ADPCM blocks", () => {
    const b = Uint8Array.from({ length: 512 }, (_, i) => (i * 73 + (i >> 3) * 31) & 255), m = b.slice();
    for (const p of [0, 256]) { b[p + 2] = 40; b[p + 3] = 0; b[p + 6] = 12; b[p + 7] = 0; m[p] = 1; m[p + 1] = 2; }
    known("ima", soundSum(ima(b, 2, 256))); known("ms", soundSum(ms(m, 2, 256)));
  });
  await t("sound: AC-3 frames", () => {
    eq(ac3Frame(new Uint8Array([0x0b, 0x77, 0, 0, 0x14, 0x40, 0x43, 0xe1, 0, 0]), 0), { length: 768, mode: 2, bass: false });
    eq(ac3Frame(new Uint8Array(20), 0), null);
  });

  await t("JPEG of cameras: the tables everybody knows are added", () => {
    const w = wholeJpeg(new Uint8Array([9, 9, ...JPEGS[0], ...JPEGS[1]]))!;
    const at = w.data.findIndex((x, i) => x === 0xff && w.data[i + 1] === 0xc4), len = (w.data[at + 2] << 8) | w.data[at + 3];
    eq([w.data[0], w.data[1], w.height, len, w.data.length], [0xff, 0xd8, 16, 418, JPEGS[0].length + 420]);        // only the first of two halves
    eq(sha(w.data.slice(at + 4, at + 2 + len)).slice(0, 24), "f361ab42f71ff019275c5224");
    const again = wholeJpeg(w.data)!;
    eq(again.data.length, w.data.length, "added only once");
  });

  for (const name of ["xvid", "halb"]) {
    const b = file(`test/${name}.avi`);
    await t(`${name}.avi: all pictures and the sound`, async () => {
      const p = await play(b);
      eq([p.trouble, p.left, p.still, p.info!.width, p.info!.height], [null, 0, p.pictures.length, 112, 80]);
      if (p.pictures.some((x, i) => i && x.at <= p.pictures[i - 1].at)) throw new Error("order");
      known(`${name} pictures`, p.pictures.length); known(`${name} sum`, pictureSum(p.pictures));
      const s = p.sound.map((x) => x.data[0]);
      if (p.sound.some((x, i) => i && Math.abs(x.at - p.sound[i - 1].at - p.sound[i - 1].data[0].length / x.rate) > 1e-6)) throw new Error("gap in the sound");
      known(`${name} sound`, soundSum([Float32Array.from(s.flatMap((x) => [...x]))]));
    });
    await t(`${name}.avi: jumping shows the picture that belongs there`, async () => {
      const all = (await play(b)).pictures.map((x) => ({ at: x.at, sum: sha(x.data) })), a = await openAvi(source(b)), v = a.video!;
      // once more with an index that calls every packet a whole picture: xvid.avi has tiny ones that say so themselves
      const all16 = b.slice();
      for (let i = b.length - 16 * (v.count + a.sound!.count); i < b.length; i += 16) if (b[i + 2] === 100) all16[i + 4] |= 16;
      eq((await openAvi(source(all16))).video!.key.every((k, i) => k || !v.len[i]), true, "index changed");
      let exact = 0;
      for (const f of [b, all16]) for (let n = 0; n < v.count; n++) {
        const at = (v.start + n + 0.4) * v.tick, p = await play(f, at), first = p.pictures[0].at, i = all.findIndex((x) => Math.abs(x.at - first) < 1e-6);
        // a whole picture can stand in the file two places before it is shown: jumping there shows it a moment early
        const late = first > at + 1e-6, key = await keyBefore(source(f), v, n);
        if (late ? i > 0 && (n - key > 1 || first - at > 2 * v.tick) : i + 1 < all.length && all[i + 1].at <= at) throw new Error(`at ${at}: shows ${first}`);
        eq(p.pictures.map((x) => [x.at, sha(x.data)]), all.slice(i).map((x) => [x.at, x.sum]), `from ${at} on`);
        exact += late ? 0 : 1;
      }
      if (exact < 1.5 * v.count) throw new Error(`only ${exact} of ${2 * v.count} exact`);
    });
    await t(`${name}.avi: damaged files end, too`, async () => {
      let seed = 7;
      const r = (n: number) => { seed = (Math.imul(seed, 1103515245) + 12345) >>> 0; return (seed >>> 8) % n; };
      for (let k = 0; k < 24; k++) {
        const d = b.slice(0, k % 4 ? b.length : 3000 + r(b.length - 3000));
        for (let i = 0; i < 1 + k * 4; i++) d[(k % 3 ? 2100 : 12) + r(d.length - 2200)] = r(256);
        const p = await play(d);
        if (!p.info && !p.trouble) throw new Error(`no answer for ${k}`);
        eq(p.left, 0, `pictures left open in ${k}`);
      }
    });
  }
  await t("a camera's JPEG video through the engine", async () => {
    const p = await play(build("from the pictures"));
    eq([p.pictures.map((x) => Math.round(x.at * 10)), p.pictures.map((x) => x.data.length - 420), p.sound.reduce((n, x) => n + x.data[0].length, 0)], [[0, 1, 2, 3], JPEGS.map((j) => j.length), 3200]);
  });
  await t("the sound goes on when the pictures are over", async () => {
    // the last packets are empty, as programs write them when nothing moves any more
    const b = file("test/halb.avi").slice(), a = await openAvi(source(b)), index = b.length - 16 * (a.video!.count + a.sound!.count);
    let n = 0;
    for (let i = index; i + 16 <= b.length; i += 16) if (b[i + 2] === 100 && ++n > 6) b.fill(0, i + 12, i + 16);
    const p = await play(b);
    eq([p.trouble, p.still, p.pictures.length < 8, p.sound[p.sound.length - 1].at > 1.5], [null, p.pictures.length, true, true]);
  });
  await t("a format nobody here can play has a name", async () => {
    const d = build("from the pictures");
    for (let k = 0; k + 4 < d.length; k++) if (String.fromCharCode(...d.subarray(k, k + 4)) === "MJPG") d.set(s4("DIV3"), k);
    for (let k = 0; k + 1 < d.length; k++) if (d[k] === 0xff && d[k + 1] === 0xd8) d[k] = 0;
    eq((await play(d)).trouble, { why: "format", name: "DivX 3" });
  });

  await t("preview: a second after the start, then further on", () => {
    eq(places(120), [1, 12, 30, 60], "film");
    eq(places(4), [1, 2], "short: no place twice");
    eq(places(0.6), [0.6 / 3], "a moment");
    eq([places(0), places(NaN), places(Infinity)], [[0], [0], [1]], "length unknown");
  });
  await t("preview: how bright a picture is", () => {
    const px = (...l: number[][]) => new Uint8ClampedArray(l.flat());
    eq(brightest(px([0, 0, 0, 255], [0, 0, 0, 255])), 0, "black");
    eq(brightest(px([0, 0, 0, 255], [255, 255, 255, 255], [9, 9, 9, 255])), 255, "one bright spot is enough");
    eq(brightest(px([200, 0, 0, 255])) < brightest(px([0, 200, 0, 255])), true, "green looks brighter than red");
    eq(brightest(px([0, 0, 0, 0], [0, 0, 0, 0])), -1, "nothing drawn yet is not black");
  });

  done = true;
  if (process.env.NEW_SUMS) console.log(JSON.stringify(now, null, 1));
  if (failed) { console.log(failed, "failed"); process.exit(1); }
}
void main();
