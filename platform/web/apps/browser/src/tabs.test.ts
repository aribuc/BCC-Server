// @ts-expect-error -- node types are not installed; the test runs in node
import assert from "node:assert/strict";
import { closed, emptyOwn, forgetIds, key, lastSeen, look, missing, told, went } from "./tabs";
import type { Now, Own } from "./tabs";
import type { DeviceTabs, OpenTab } from "./wx";

assert.equal(key("https://x.de#kapitel"), "https://x.de/"); assert.notEqual(key("https://x.de/#/a"), key("https://x.de/#/b"));

/** A browser in memory; start page or "continue where you left off". */
let clock = 1000;
class Browser {
  own: Own = emptyOwn(); tabs: Now[] = []; n = 0; sent?: DeviceTabs;
  constructor(readonly name: string, public resume: boolean) {}
  others(all: Browser[]) { return Object.fromEntries(all.filter((b) => b !== this && b.sent).map((b) => [b.name, b.sent!])); }
  open(url: string, active = true) { if (active) for (const t of this.tabs) t.active = false; const t = { id: ++this.n, url, title: url, active, pinned: false }; this.tabs.push(t); return t; }
  go(from: string, url: string, active = true) { const t = this.tabs.find((x) => x.url === from)!; if (active) { for (const x of this.tabs) x.active = false; t.active = true; } t.url = url; went(this.own, t.id, url, active, ++clock); }
  close(url: string) { const t = this.tabs.find((x) => x.url === url)!; this.tabs = this.tabs.filter((x) => x !== t); closed(this.own, t.id, false, ++clock); }
  sync() { if (this.tabs.length) look(this.own, this.web(), false, ++clock); this.send(); }
  web() { return this.tabs.filter((t) => t.url.startsWith("http")); }
  send() { if (this.tabs.length) this.sent = { n: this.name, at: ++clock, ...told(this.own, this.web(), 400) }; }
  quit() { for (const t of this.tabs) closed(this.own, t.id, true, ++clock); }
  /** Returns the addresses opened by the sync. */
  start(all: Browser[]): { opened: string[]; resume: boolean; jump?: string } {
    const last = this.tabs; this.tabs = []; this.n = 0;                       // numbers start again: easy to mix up
    if (this.resume) for (const t of last) this.open(t.url, t.active); else this.open("chrome://newtab");
    const since = this.own.at; forgetIds(this.own);
    const resume = look(this.own, this.web(), true, ++clock);
    const add: OpenTab[] = missing(this.own, this.others(all), clock);
    for (const t of add) { const x = this.open(t.u, false); this.own.list.push({ id: x.id, u: t.u, o: t.o ?? 0, b: 1 }); }
    this.send();
    return { opened: add.map((t) => t.u), resume, jump: resume ? lastSeen(this.others(all), since, clock) : undefined };
  }
}
const X = "https://x.de/", Y = "https://y.de/", Z = "https://z.de/", W = "https://w.de/";

{ // start page: the tabs of the other device open in the background, the start page stays in front
  const a = new Browser("a", false), b = new Browser("b", false), all = [a, b];
  b.open(X); b.open(Y); b.sync(); b.quit();
  let r = a.start(all);
  assert.deepEqual(r.opened, [X, Y]); assert.equal(r.resume, false); assert.equal(a.tabs.find((t) => t.active)!.url, "chrome://newtab");
  // closed here = stays closed here, also after a restart; what was open comes again
  a.close(X); a.sync(); a.quit(); r = a.start(all); assert.deepEqual(r.opened, [Y]);
  // the first device: its own session is gone, but Y is still open on the other one
  r = b.start(all); assert.deepEqual(r.opened, [Y]);
  // gone to X anew on b: news for a
  b.open(X); b.sync(); a.quit(); r = a.start(all); assert.deepEqual(r.opened.sort(), [X, Y]);
}
{ // continue where you left off: nothing doubled, missing ones added, jump to the page used last on the other device
  const a = new Browser("a", true), b = new Browser("b", true), all = [a, b];
  a.start(all); a.open(X); a.open(Z); a.sync(); a.quit();
  assert.deepEqual(b.start(all).opened, [X, Z]); b.open(Y); b.sync(); b.quit();
  let r = a.start(all); assert.deepEqual(r.opened, [Y]); assert.equal(r.resume, true); assert.equal(r.jump, Y);
  // nothing new elsewhere: no jump, nothing opened
  a.open(W); a.sync(); a.quit(); r = a.start(all); assert.deepEqual([r.opened, r.jump], [[], undefined]);
  // closed on b although a still has it: does not come back to b
  b.start(all); b.close(X); b.sync(); b.quit(); assert.ok(!b.start(all).opened.includes(X));
}
{ // a page that leads on by itself is no new page for the other device; moving on by hand is
  const a = new Browser("a", true), b = new Browser("b", true), all = [a, b];
  b.open(X); b.sync(); b.quit(); a.start(all);
  a.go(X, X + "anmelden", false); a.sync();
  assert.deepEqual(a.sent!.tabs.map((t) => t.u), [X]); assert.deepEqual(b.start(all).opened, []);
  a.go(X + "anmelden", Y); a.sync(); b.quit(); assert.deepEqual(b.start(all).opened, [Y]);
  a.quit(); assert.deepEqual(a.start(all).opened, []);                       // X is still open on b, but was left here
}
{ // one of two windows closed: meant; all closed: the last state stays with the other devices
  const a = new Browser("a", false);
  a.open(X); a.open(Y); a.sync();
  closed(a.own, a.tabs[0].id, true, ++clock); a.tabs.shift(); a.sync(); assert.deepEqual(a.sent!.tabs.map((t) => t.u), [Y]); assert.ok(a.own.left[X]);
  a.quit(); const before = a.sent; a.tabs = []; a.sync(); assert.equal(a.sent, before);
}
{ // old version on the other device (no times), limits, strange addresses, a month
  const own = emptyOwn(), d = (tabs: OpenTab[], at = clock): Record<string, DeviceTabs> => ({ b: { n: "b", at, tabs } });
  assert.equal(missing(own, d([{ u: X, t: "" }, { u: X + "#oben", t: "" }, { u: "javascript:alert(1)", t: "" }, { u: "file:///etc", t: "" }]), clock).length, 1);
  own.left[X] = 5; assert.equal(missing(own, d([{ u: X, t: "" }]), clock).length, 0);
  assert.equal(missing(own, d(Array.from({ length: 100 }, (_, i) => ({ u: X + i, t: "" }))), clock).length, 30);
  assert.equal(missing(own, d([{ u: Y, t: "" }], clock), clock + 31 * 86_400_000).length, 0);
  for (let i = 0; i < 2000; i++) { own.list = [{ id: 1, u: X + i, o: 0 }]; closed(own, 1, false, ++clock); }
  assert.ok(Object.keys(own.left).length <= 450);
}
{ // random: two devices, hundreds of steps. Never the same page twice, never something closed here without news
  let seed = 7; const rnd = (n: number) => (seed = (seed * 48271) % 2147483647) % n;
  for (let round = 0; round < 60; round++) {
    const a = new Browser("a", rnd(2) === 0), b = new Browser("b", rnd(2) === 0), all = [a, b];
    for (let i = 0; i < 80; i++) {
      const d = all[rnd(2)], other = d === a ? b : a, web = d.web();
      switch (rnd(5)) {
        case 0: { const u = X + rnd(12); if (!web.some((t) => t.url === u)) d.open(u); break; }
        case 1: if (web.length) d.close(web[rnd(web.length)].url); break;
        case 2: d.sync(); break;
        case 3: if (web.length) { const u = X + rnd(12); if (!web.some((t) => t.url === u)) d.go(web[rnd(web.length)].url, u); } break;
        default: {
          d.sync(); d.quit(); const left = { ...d.own.left };
          const r = d.start(all);
          const urls = d.web().map((t) => t.url); assert.equal(new Set(urls).size, urls.length, "doppelt");
          for (const u of r.opened) { const t = other.sent!.tabs.find((x) => x.u === u)!; assert.ok(!(left[u] >= t.o!), "geschlossen und wieder da"); }
        }
      }
    }
  }
}
console.log("browser tabs ok");
