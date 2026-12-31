/* e2e-sw.js decisions (npm test): pictures go out in one piece (Safari on iPad shows a broken picture for streamed ones). */
// @ts-expect-error -- node types are not installed; the test runs in node
import { readFileSync } from "node:fs";
// @ts-expect-error -- node types are not installed; the test runs in node
import { createContext, runInContext } from "node:vm";

let failed = 0;
function eq(name: string, got: unknown, want: unknown) {
  if (got === want) console.log("ok  ", name);
  else { failed++; console.log("FAIL", name, JSON.stringify(got), "!=", JSON.stringify(want)); }
}
/* two pages: "old" was just closed by a reload and never answers, "new" knows the file */
class Channel { port1: { onmessage: ((m: { data: unknown }) => void) | null } = { onmessage: null }; port2 = this.port1; }
const page = (id: string, answers: boolean) => ({ id, asked: 0, postMessage(_m: unknown, [port]: Channel["port1"][]) { this.asked++; if (answers) queueMicrotask(() => port.onmessage?.({ data: { key: {}, name: id } })); } });
const pages = [page("old", false), page("new", true)];
const ctx = createContext({ self: { addEventListener() {}, location: { origin: "https://nas" }, clients: { matchAll: async () => [...pages] } }, TextEncoder, MessageChannel: Channel,
  setTimeout: () => 0, clearTimeout() {} });
runInContext(readFileSync("apps/nas/public/e2e-sw.js", "utf8"), ctx);
const whole = (ctx as { wholeFile?: (mime: string, range: string | null, dl: boolean, size: number) => boolean }).wholeFile;
eq("wholeFile exists", typeof whole, "function");
if (whole) {
  eq("photo in one piece", whole("image/jpeg", null, false, 5e6), true);
  eq("video streams", whole("video/mp4", null, false, 5e6), false);
  eq("range request streams", whole("image/jpeg", "bytes=0-", false, 5e6), false);
  eq("download streams", whole("image/jpeg", null, true, 5e6), false);
  eq("huge picture streams", whole("image/png", null, false, 200e6), false);
}
const info = (ctx as { info?: (id: string, page: string) => Promise<{ name: string } | null> }).info!;
void info("a", "old");                                       // still waiting for the closed page
const soon = await Promise.race([Promise.all([info("a", "new"), info("a", "new")]), new Promise<null>((r) => setTimeout(() => r(null), 200))]);
eq("new page does not wait for the closed one", soon?.[0]?.name, "new");
eq("same page asks only once", pages[1].asked, 1);

/* the page for "server is off": only when the site itself is opened, never for files, pictures or the server's answers */
type Req = { mode: string; destination: string; url?: string };
const handlers = new Map<string, (e: unknown) => void>();
let server: "on" | "off" | "slow" = "on", kept: string[] = [], removed: string[] = [], timers: (() => void)[] = [];
const off = createContext({ self: { addEventListener: (n: string, f: (e: unknown) => void) => handlers.set(n, f), location: { origin: "https://nas" }, clients: { claim: async () => {}, matchAll: async () => [] }, skipWaiting() {} },
  URL, TextEncoder, MessageChannel: Channel, Request: class { constructor(public url: string) {} }, Response: { error: () => "error" },
  setTimeout: (f: () => void) => timers.push(f), clearTimeout() {},
  fetch: () => server === "on" ? Promise.resolve("page") : server === "off" ? Promise.reject(new Error("off")) : new Promise(() => {}),
  caches: { open: async () => ({ addAll: async (l: { url: string }[]) => { kept = l.map((r) => r.url); } }), keys: async () => ["bcc-offline-0", "bcc-offline-1", "bcc-ki"], delete: async (n: string) => removed.push(n), match: async (u: string) => (kept.includes(u) ? `kept ${u}` : undefined) } });
runInContext(readFileSync("apps/nas/public/e2e-sw.js", "utf8"), off);
const { isPage } = off as { isPage: (r: Req, path: string) => boolean };
const nav: Req = { mode: "navigate", destination: "document" };
eq("opening the site", isPage(nav, "/fotos"), true);
eq("a download is no page", isPage(nav, "/e2e/f/12/name.pdf"), false);
eq("neither is the server's answer", isPage(nav, "/api/nas/thumb"), false);
eq("nor a PDF shown inside the page", isPage({ mode: "navigate", destination: "iframe" }, "/fotos"), false);
eq("nor a script", isPage({ mode: "cors", destination: "script" }, "/assets/x.js"), false);

const wait = async (name: string) => { let p: Promise<unknown> | undefined; handlers.get(name)!({ waitUntil: (x: Promise<unknown>) => { p = x; } }); await p; };
await wait("install"); eq("both files are kept", kept.join(), "/offline.html,/offline.js");
await wait("activate"); eq("only old copies are removed", removed.join(), "bcc-offline-0");
const open = (path: string, r: Req) => { let p: unknown = "network"; handlers.get("fetch")!({ request: { ...r, method: "GET", url: `https://nas${path}` }, respondWith: (x: unknown) => { p = x; } }); return p; };
eq("server on: its page", await open("/fotos", nav), "page");
server = "off"; eq("server off: the kept page", await open("/fotos", nav), "kept /offline.html");
server = "slow"; const slow = open("/", nav); timers.splice(0).forEach((f) => f()); eq("no answer: the kept page", await slow, "kept /offline.html");
eq("its script comes from the copy", await open("/offline.js", { mode: "no-cors", destination: "script" }), "kept /offline.js");
eq("everything else goes to the server", open("/assets/x.js", { mode: "cors", destination: "script" }), "network");

/* previews: many in one request, handed out while the answer still arrives, kept on the device except those of the locked folder */
interface Ask { size: string; ids: string[]; send: (b: Uint8Array | null) => void; signal: AbortSignal }
type Shown = { status: number; body: unknown };
const asks: Ask[] = [], sleeping: { f: () => void; ms: number }[] = [], disk = new Map<string, Map<string, Uint8Array>>();
let now = 1e6, secret = new Set<string>(), broken = new Set<string>();
const told = new Map<string, (e: unknown) => void>();
/** a JPEG as the browser wrote it for a video it could not show: header, tables, the part with the size, … */
const jpeg = (w: number, h: number, kind = 0xc0) => new Uint8Array([0xff, 0xd8, 0xff, 0xe0, 0, 16, 74, 70, 73, 70, 0, 1, 1, 0, 0, 1, 0, 1, 0, 0, 0xff, 0xdb, 0, 67, ...Array(65).fill(3),
  0xff, kind, 0, 17, 8, h >> 8, h & 255, w >> 8, w & 255, 3, 1, 34, 0, 2, 17, 1, 3, 17, 1, 0xff, 0xc4, 0, 4, 0, 0, 0xff, 0xda, 0, 12, 3, 1, 0, 2, 17, 3, 17, 0, 63, 0, 1, 0xff, 0xd9]).buffer;
const many = createContext({ URL, TextEncoder, Uint8Array, DataView, AbortController, MessageChannel: Channel,
  self: { addEventListener: (n: string, f: (e: unknown) => void) => told.set(n, f), location: { origin: "https://nas" }, clients: { matchAll: async () => [
    { id: "p", postMessage: (m: { id: string }, [port]: Channel["port1"][]) => queueMicrotask(() => port.onmessage?.({ data: { key: m.id, locked: secret.has(m.id) } })) }] } },
  Date: { now: () => now }, setTimeout: (f: () => void, ms: number) => { const t = { f, ms }; sleeping.push(t); return t; },
  clearTimeout: (t: never) => { const i = sleeping.indexOf(t); if (i >= 0) sleeping.splice(i, 1); },
  Response: class { constructor(public body: unknown, o?: { status?: number }) { this.status = o?.status ?? 200; } status: number; arrayBuffer() { return (this.body as Uint8Array).slice().buffer; } },
  // "decrypting" gives back the first byte of the encrypted preview (99 = a picture of one pixel); one in `broken` cannot be opened
  crypto: { subtle: { decrypt: async (_a: unknown, key: string, d: Uint8Array) => { if (broken.has(key) && d[16] === 1) throw new Error("no"); return d[16] === 99 ? jpeg(1, 1) : d[16]; } } },
  caches: { delete: async (n: string) => disk.delete(n), open: async (n: string) => { const m = disk.get(n) ?? disk.set(n, new Map()).get(n)!; return {
    match: async (u: string) => (m.has(u) ? { arrayBuffer: async () => m.get(u)!.slice().buffer } : undefined),
    put: async (u: string, r: { body: Uint8Array }) => { m.set(u, r.body); }, keys: async () => [...m.keys()], delete: async (u: string) => m.delete(u) }; } },
  fetch: (url: string, o: { method: string; body: string; headers: Record<string, string>; signal: AbortSignal }) => new Promise((ok, no) => {
    if (url !== "/api/store/thumbs" || o.method !== "POST" || o.headers["X-BCC-Request"] !== "1") { no(new Error("wrong request " + url)); return; }
    const parts: (Uint8Array | null)[] = []; let reader: (() => void) | null = null;
    asks.push({ ...JSON.parse(o.body), signal: o.signal, send: (b) => { parts.push(b); reader?.(); } });
    o.signal.addEventListener("abort", () => { parts.push(null); reader?.(); });
    ok({ ok: true, body: { getReader: () => ({ read: () => new Promise((r) => { const go = () => { if (!parts.length) { reader = go; return; } reader = null; const v = parts.shift(); r(v ? { value: v } : { done: true }); }; go(); }) }) } });
  }) });
runInContext(readFileSync("apps/nas/public/e2e-sw.js", "utf8"), many);
const { serveThumb, gone } = many as { gone: (id: string) => void; serveThumb: (id: string, size: string, tile: boolean, page: string, later: (p: Promise<unknown>) => void) => Promise<Shown> };
const rest = async () => { for (let i = 0; i < 60; i++) await null; await new Promise((r) => setTimeout(r, 0)); };
/** lets the worker's timers of at most `ms` run */
const pass = async (ms: number) => { await rest(); now += ms; for (const t of [...sleeping]) if (t.ms <= ms) { sleeping.splice(sleeping.indexOf(t), 1); t.f(); } await rest(); };
const later: Promise<unknown>[] = [], show = (id: string, size = "256", tile = false) => serveThumb(id, size, tile, "p", (p) => later.push(p));
/** one preview as the server sends it: length, then the bytes (0 = there is none) */
const sealed = (mark: number, len = 60) => { const b = new Uint8Array(4 + len); new DataView(b.buffer).setUint32(0, len); if (len) b[4 + 12 + 16] = mark; return b; };
const join = (...l: Uint8Array[]) => { const o = new Uint8Array(l.reduce((n, x) => n + x.length, 0)); let i = 0; for (const x of l) { o.set(x, i); i += x.length; } return o; };

const row = ["a", "b", "c"].map((id) => show(id)), twice = show("a");
let first: Shown | undefined; void row[0].then((r) => { first = r; });
eq("waits a moment for the whole row", (await rest(), asks.length), 0);
await pass(12); eq("then asks for all of them at once", asks.map((x) => x.ids.join()).join("|"), "a,b,c");
const answer = join(sealed(7), sealed(0, 0), sealed(9));
asks[0].send(answer.subarray(0, 70)); await rest();
eq("the first is shown while the rest still arrives", first?.body, 7);
eq("two tiles with the same photo share it", (await twice).body, 7);
asks[0].send(answer.subarray(70)); await rest();
eq("no preview: 404", (await row[1]).status, 404); eq("the third one", (await row[2]).body, 9);
await Promise.all(later); eq("kept encrypted on the device", [...disk.get("bcc-previews-256")!.keys()].join(), "/e2e/t/a/256,/e2e/t/c/256");
eq("next time without the server", [(await show("a")).body, asks.length].join(), "7,1");
broken.add("d"); disk.get("bcc-previews-256")!.set("/e2e/t/d/256", sealed(1).slice(4)); const again = show("d"); await pass(12); asks[1].send(sealed(5)); eq("a damaged copy is fetched again", (await again).body, 5);
secret.add("s"); const hidden = show("s"); await pass(12); asks[2].send(sealed(3)); eq("locked folder: shown", (await hidden).body, 3);
await Promise.all(later); eq("locked folder: never on the device", disk.get("bcc-previews-256")!.has("/e2e/t/s/256"), false);

/* a preview of one pixel is none: from the server, and one that was kept before; then a better one takes its place */
const { onePixel } = many as { onePixel: (b: ArrayBuffer) => boolean };
eq("one pixel, also progressive", [onePixel(jpeg(1, 1)), onePixel(jpeg(1, 1, 0xc2))].join(), "true,true");
eq("a real picture, a narrow one, a wide one, 257 px", [onePixel(jpeg(256, 144)), onePixel(jpeg(1, 256)), onePixel(jpeg(256, 1)), onePixel(jpeg(257, 257))].join(), "false,false,false,false");
eq("cut off or something else", [onePixel(jpeg(1, 1).slice(0, 60)), onePixel(new ArrayBuffer(0)), onePixel(new Uint8Array(40).buffer)].join(), "false,false,false");
asks.length = 0; const box256 = disk.get("bcc-previews-256")!;
const dot = show("dot"); await pass(12); asks[0].send(sealed(99)); eq("one pixel from the server: there is none", (await dot).status, 404);
await Promise.all(later); eq("and it is not kept", box256.has("/e2e/t/dot/256"), false);
box256.set("/e2e/t/dot/256", sealed(99).slice(4)); const real = show("dot"); await pass(12); asks[1].send(sealed(8)); eq("one that was kept: the server is asked again", (await real).body, 8);
await Promise.all(later); eq("the real one is kept", [(await show("dot")).body, asks.length].join(), "8,2");
disk.set("bcc-previews-1024", new Map([["/e2e/t/dot/1024", sealed(8).slice(4)]]));
let heard = false, work: Promise<unknown> | undefined;
told.get("message")!({ data: { type: "bcc-e2e-redo", id: "dot" }, ports: [{ postMessage: () => { heard = true; } }], waitUntil: (p: Promise<unknown>) => { work = p; } }); await work;
eq("made anew: both sizes are forgotten, others stay", [heard, box256.has("/e2e/t/dot/256"), disk.get("bcc-previews-1024")!.size, box256.has("/e2e/t/a/256")].join(), "true,false,0,true");
const anew = show("dot"); await pass(12); asks[2].send(sealed(6)); eq("and asked for again", (await anew).body, 6);

/* a full grid: 48 per request; tiles getting sharper wait for everything else and are forgotten when they are out of view */
const fill = async (a: Ask) => { a.send(join(...a.ids.map(() => sealed(4)))); await rest(); };
const turn = async () => { for (let i = 0; i < 4; i++) await pass(12); };
const what = (l: Ask[]) => l.map((x) => `${x.size}:${x.ids.length}:${x.ids[0]}`).join();
const status = async (l: Promise<Shown>[]) => [...new Set((await Promise.all(l)).map((r) => r.status))].join();
asks.length = 0;
const sharp = Array.from({ length: 20 }, (_, i) => show("x" + i, "1024", true)), grid = Array.from({ length: 100 }, (_, i) => show("g" + i)), opened = show("photo", "1024");
await turn(); eq("empty tiles first, 48 at once", what(asks), "256:48:g0,256:48:g48,256:4:g96");
for (const a of asks.splice(0)) await fill(a); await Promise.all(grid);
await turn(); eq("then the opened photo, alone", what(asks), "1024:1:photo"); await fill(asks.shift()!); eq("which is there", (await opened).body, 4);
await turn(); eq("then the tiles, one place stays free", what(asks), "1024:8:x0,1024:8:x8");
gone("x19"); gone("x9"); gone("photo"); eq("out of view: no longer waited for", await status([sharp[19]]), "503");
asks[0].send(sealed(4)); await rest();
const few = show("few"); await turn(); eq("a single small one gets through beside them", [what(asks.slice(2)), asks[0].signal.aborted].join(), "256:1:few,false"); await fill(asks[2]); eq("and is there", (await few).body, 4);
const screen = Array.from({ length: 12 }, (_, i) => show("n" + i)); await turn();
eq("a new screen: they make room", asks.slice(0, 2).every((a) => a.signal.aborted), true); eq("for the empty tiles", what(asks.slice(3)), "256:12:n0");
await fill(asks[3]); eq("which are there at once", await status(screen), "200");
eq("what had arrived stays", (await sharp[0]).body, 4); eq("the one out of view does not come back", await status([sharp[9]]), "502");
for (let i = 4; i < 10; i++) { await turn(); if (asks[i]) await fill(asks[i]); }
eq("the rest is asked for again", await status(sharp.filter((_, i) => i !== 9 && i !== 19)), "200");
eq("in the same order, without the ones that are there or gone", asks.slice(4).flatMap((a) => a.ids).join(), Array.from({ length: 18 }, (_, i) => "x" + (i + 1)).filter((x) => x !== "x9").join());
const both = [show("same", "1024", true), show("same", "1024")]; await rest(); gone("same"); await turn(); const last = asks[asks.length - 1]; await fill(last);
eq("a tile and the opened photo share one request, also when the tile is gone", last.ids.join() + (await Promise.all(both)).map((r) => r.body).join(), "same4,4");
asks.length = 0; const trio = ["t1", "t2", "t3"].map((id) => show(id, "1024", true)); await turn(); const now3 = show("t3", "1024"); await turn();
eq("opened while its tile gets sharper: comes first, alone", what(asks), "1024:3:t1,1024:1:t3"); await fill(asks[1]); eq("and is there", (await now3).body, 4);
gone("t1"); const back = show("t1", "1024", true); for (let i = 2; i < 5; i++) { await turn(); if (asks[i]) await fill(asks[i]); }
eq("the other tiles still come", await status(trio.slice(1)), "200"); eq("one back in view too", (await back).body, 4);

/* the pace: after many requests at once 25 per second, far below the 40 the server accepts */
asks.length = 0; now += 60_000; const t0 = now;
for (let i = 0; i < 400; i++) { void show("p" + i); await pass(i % 4 ? 5 : 12); while (sleeping.some((t) => t.ms <= 40)) await pass(40); for (const a of asks.splice(0)) { (globalThis as { sent?: number }).sent = ((globalThis as { sent?: number }).sent ?? 0) + 1; await fill(a); } }
const sent = (globalThis as { sent?: number }).sent ?? 0, seconds = (now - t0) / 1000;
eq(`stays below the limit (${sent} requests in ${Math.round(seconds)} s)`, sent <= 60 + 25 * seconds + 1, true);

/* a silent line: given up, so that the page can ask again */
asks.length = 0; now += 60_000; const lost = show("lost"); await pass(12); await pass(15000); eq("nothing for 15 s: an error, not a wait without end", (await lost).status, 502);
if (failed) { console.log(failed, "failed"); (globalThis as unknown as { process: { exit(n: number): void } }).process.exit(1); }
