// @ts-expect-error -- node types are not installed; the test runs in node
import assert from "node:assert/strict";
import type { Login, Stored } from "./wx";

// ---------------------------------------------------------------- a browser and a server in memory
const g = globalThis as unknown as Record<string, unknown>;
const HOUR = 3_600_000, T0 = 1_800_000_000_000;
let clock = T0, stored: Stored = {}, answer: unknown = null, asked: string[] = [], checks = 0;
const manifest: { version: string; update_url?: string } = { version: "1.2.0", update_url: "https://192.0.2.1/updates/browser/browser-sync.xml" };
Date.now = () => clock;
g.FIREFOX = false;
g.chrome = {
  runtime: { getManifest: () => manifest, requestUpdateCheck: async () => { checks++; return { status: "throttled" }; }, getPlatformInfo: async () => ({ os: "android" }) },
  management: { getSelf: async () => ({ installType: "development" }) },
  storage: { local: { get: async (k: (keyof Stored)[]) => Object.fromEntries(k.map((x) => [x, stored[x]])), set: async (v: Stored) => { stored = { ...stored, ...v }; } } },
};
g.fetch = async (u: string) => { asked.push(u); if (answer instanceof Error) throw answer; return { ok: answer !== 404, json: async () => { if (answer === "html") throw new SyntaxError(); return answer; } }; };
const { home, lookForUpdate, newer, noted, state, thisCopy } = await import("./update");
const login = (base: string) => ({ base }) as Login;

// ---------------------------------------------------------------- versions
for (const [a, b] of [["1.10.0", "1.9.0"], ["1.2.1", "1.2"], ["2", "1.99.99"], ["1.2.0.1", "1.2.0"]]) { assert.ok(newer(a, b), `${a} > ${b}`); assert.ok(!newer(b, a)); }
assert.ok(!newer("1.2", "1.2.0") && !newer("1.2.0", "1.2"));

// ---------------------------------------------------------------- where to look
assert.equal(home(undefined), null);                                                       // not signed in: no access anyway
assert.equal(home(login("https://192.0.2.1:8443")), "https://192.0.2.1");
assert.equal(home(login("https://192.0.2.1:8443"), "https://192.0.2.1:9443/updates/x.xml"), "https://192.0.2.1:9443");
assert.equal(home(login("https://192.0.2.7:8443")), "https://192.0.2.7");                  // the server got another address
assert.equal(home(login("https://nas.example:8443"), "kaputt"), "https://nas.example");    // loaded by hand

// ---------------------------------------------------------------- what is remembered
const file = "/apps/browser-sync/browser/browser-sync-1.3.0.crx";
assert.deepEqual(noted(undefined, { version: "1.2.0", crx: file }, "1.2.0", 5), { at: 5, v: "1.2.0" });
assert.deepEqual(noted(undefined, { version: "1.3.0", crx: file }, "1.2.0", 5), { at: 5, v: "1.3.0", since: 5, file });
assert.equal(noted({ at: 5, v: "1.3.0", since: 5 }, { version: "1.3.0" }, "1.2.0", 9).since, 5);       // still the same one
assert.equal(noted({ at: 5, v: "1.3.0", since: 5 }, { version: "1.4.0" }, "1.2.0", 9).since, 9);
for (const crx of ["https://evil.example/x.crx", "//evil.example/x.crx", "/apps/x.exe", 7]) assert.equal(noted(undefined, { version: "1.3.0", crx }, "1.2.0", 5).file, undefined);
for (const m of [null, {}, { version: 7 }, { version: "neu" }]) assert.deepEqual(noted({ at: 1, v: "1.3.0", since: 1 }, m, "1.2.0", 9), { at: 9, v: "1.3.0", since: 1 });

// ---------------------------------------------------------------- what the person sees
const u = { at: 0, v: "1.3.0", since: T0 };
assert.equal(state(undefined, "1.2.0", false, T0), "none");
assert.equal(state(u, "1.3.0", false, T0), "none");                                        // just updated, not looked again yet
assert.equal(state(u, "1.2.0", false, T0 + 20 * HOUR), "soon");
assert.equal(state(u, "1.2.0", false, T0 + 25 * HOUR), "help");                            // the browser should have done it long ago
assert.equal(state(u, "1.2.0", true, T0), "help");                                         // loaded by hand: it never will

// ---------------------------------------------------------------- looking
await lookForUpdate();
assert.deepEqual(asked, []);
stored.login = login("https://192.0.2.1:8443"); answer = { version: "1.2.0", crx: file };
await lookForUpdate(); clock += HOUR / 2; await lookForUpdate();
assert.deepEqual(asked, ["https://192.0.2.1/updates/apps/browser-sync-browser.json"]);     // once an hour
assert.equal(checks, 0);
clock += HOUR; answer = { version: "1.3.0", crx: file };
await lookForUpdate();
assert.deepEqual(stored.update, { at: clock, v: "1.3.0", since: clock, file }); assert.equal(checks, 1);
const since = clock;
asked = []; clock += 2 * HOUR; answer = new TypeError("offline");
await lookForUpdate(); clock += HOUR / 12; await lookForUpdate();                           // no answer: with every sync until there is one
assert.equal(asked.length, 2); assert.equal(stored.update!.at, since);
for (const bad of [404, "html"]) { clock += 2 * HOUR; answer = bad; await lookForUpdate(); assert.deepEqual(stored.update, { at: clock, v: "1.3.0", since, file }); }
clock -= 90 * 24 * HOUR; asked = []; await lookForUpdate(); assert.equal(asked.length, 1); // the clock was wrong before
manifest.version = "1.3.0"; clock += 2 * HOUR; answer = { version: "1.3.0" }; checks = 0;
await lookForUpdate();
assert.deepEqual(stored.update, { at: clock, v: "1.3.0" }); assert.equal(checks, 0);

assert.deepEqual(await thisCopy(), { byHand: true, android: true });
console.log("update.test: ok");
