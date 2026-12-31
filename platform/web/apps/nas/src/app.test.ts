/* The site as an app on the iPad (npm test): window detection, saving through the share sheet, noticing a new version. */
import { inWindow } from "@ui/app";
import { LIMIT, TooBig, fetchAll, save } from "./save";
import { isNewer } from "./fresh";

let failed = 0;
function eq(name: string, got: unknown, want: unknown) {
  if (JSON.stringify(got) === JSON.stringify(want)) console.log("ok  ", name);
  else { failed++; console.log("FAIL", name, JSON.stringify(got), "!=", JSON.stringify(want)); }
}

/* iPad 10 (820 x 1180). The status bar takes 24 to 32 points when the page starts below it. */
const pad = (width: number, height: number, landscape: boolean) => inWindow({ width, height, screenW: 820, screenH: 1180, landscape });
eq("portrait, full screen", pad(820, 1180, false), false);
eq("portrait, below the status bar", pad(820, 1148, false), false);
eq("landscape, full screen", pad(1180, 788, true), false);
eq("rounding of a zoomed page is no window", pad(1179.4, 788, true), false);
eq("half of the screen", pad(584, 788, true), true);
eq("as wide as the screen, but lower", pad(1180, 560, true), true);
eq("small window in portrait", pad(500, 700, false), true);
eq("screen that turns its size with the device", inWindow({ width: 1180, height: 790, screenW: 1180, screenH: 820, landscape: true }), false);

/* files for the share sheet */
type Sent = { status?: number; head?: Record<string, string>; parts: number[][] };
const answers = new Map<string, Sent>();
(globalThis as { fetch: unknown }).fetch = async (url: string) => {
  const a = answers.get(url)!;
  return new Response(new ReadableStream({ start(c) { a.parts.forEach((p) => c.enqueue(new Uint8Array(p))); c.close(); } }), { status: a.status ?? 200, headers: a.head });
};
const never = new AbortController().signal;
answers.set("/a", { head: { "content-length": "5", "content-type": "image/jpeg" }, parts: [[1, 2, 3], [4, 5]] });
answers.set("/b", { head: { "content-type": "text/plain" }, parts: [[104, 105]] });
const seen: number[][] = [];
const [a] = await fetchAll([{ url: "/a", name: "Foto.jpg" }], (d, t) => seen.push([d, t]), never);
eq("name and type", [a.name, a.type, a.size], ["Foto.jpg", "image/jpeg", 5]);
eq("bytes in order", [...new Uint8Array(await a.arrayBuffer())], [1, 2, 3, 4, 5]);
eq("progress", seen, [[3, 5], [5, 5]]);
const both = await fetchAll([{ url: "/a", name: "Foto.jpg" }, { url: "/b", name: "Zettel.txt" }], () => {}, never);
eq("two files", [both.map((f) => f.name), await both[1].text()], [["Foto.jpg", "Zettel.txt"], "hi"]);

const problem = async (url: string) => { try { await fetchAll([{ url, name: "x" }], () => {}, never); return "ok"; } catch (e) { return e instanceof TooBig ? "too big" : (e as Error).message; } };
answers.set("/huge", { head: { "content-length": String(LIMIT + 1) }, parts: [[1]] });
eq("too big is refused before loading", await problem("/huge"), "too big");
answers.set("/cut", { head: { "content-length": "9" }, parts: [[1, 2]] });
eq("cut off is noticed", await problem("/cut"), "Die Datei kam nicht vollständig an.");
answers.set("/gone", { status: 404, parts: [[1]] });
eq("missing file is noticed", await problem("/gone"), "Die Datei konnte nicht geladen werden.");

/* new version on the server */
const html = (n: string) => `<!doctype html><html><head><script type="module" crossorigin src="/assets/index-${n}.js"></script></head></html>`;
eq("same version", isNewer(html("abc"), "/assets/index-abc.js"), false);
eq("new version", isNewer(html("def"), "/assets/index-abc.js"), true);
eq("some other page is no new version", isNewer("<h1>Anmelden</h1>", "/assets/index-abc.js"), false);

/* Downloads have to open the address: Chromium takes a link with `download` past the worker, then every file is the website (31.12.2026). */
const made: { tag: string; src?: string }[] = [];
Object.assign(globalThis, { matchMedia: () => ({ matches: false }), setTimeout: (fn: () => void) => fn(), document: { createElement: (tag: string) => { const e = { tag, click() {}, remove() {} }; made.push(e); return e; }, body: { appendChild() {} } } });
save([{ url: "/e2e/f/1/a.jpg?dl=1", name: "a.jpg" }, { url: "/e2e/f/2/b.jpg?dl=1", name: "b.jpg" }]);
eq("downloads go through the worker", made.map((e) => [e.tag, e.src]), [["iframe", "/e2e/f/1/a.jpg?dl=1"], ["iframe", "/e2e/f/2/b.jpg?dl=1"]]);

if (failed) { console.log(failed, "failed"); (globalThis as unknown as { process: { exit(n: number): void } }).process.exit(1); }
