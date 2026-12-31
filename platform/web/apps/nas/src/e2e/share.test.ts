/* Sharing core (npm test, Node WebCrypto): link entries carry their own meta + file key under the album key. */
import * as c from "./crypto";
import { SpaceKey } from "./crypto";
import { changedSpaces, linkBody, linkMeta, partnerTodo, parseAlbumMeta, vanished } from "./share";
import { contentId, type Node } from "./store";

let failed = 0;
const pending: Promise<void>[] = [];
function t(name: string, fn: () => void | Promise<void>) {
  const bad = (e: unknown) => { failed++; console.log("FAIL", name, e); };
  try {
    const r = fn();
    if (r) pending.push(r.then(() => console.log("ok  ", name), bad)); else console.log("ok  ", name);
  } catch (e) { bad(e); }
}
function eq(a: unknown, b: unknown, what = "") {
  const sa = JSON.stringify(a), sb = JSON.stringify(b);
  if (sa !== sb) throw new Error(`${what}: ${sa} != ${sb}`);
}

t("changedSpaces: only keys that came, went or differ", () => {
  const k = (n: number) => new Uint8Array(32).fill(n);
  const seen = new Map([["own:a", k(1)], ["family", k(2)], ["album:x", k(3)]]);
  const now = new Map([["own:a", k(1)], ["family", k(9)], ["album:y", k(4)]]);
  eq([...changedSpaces(seen, now)].sort(), ["album:x", "album:y", "family"]);
  eq([...changedSpaces(now, new Map(now))], []);
});

t("linkMeta strips orig and hiddenBy", () => {
  const input = { n: "a.jpg", x: { orig: "o", hiddenBy: "h", taken: 5 } };
  eq(linkMeta(input), { n: "a.jpg", x: { taken: 5 } });
  eq(input, { n: "a.jpg", x: { orig: "o", hiddenBy: "h", taken: 5 } }, "input unchanged");
  eq(linkMeta({ n: "b.jpg", x: { orig: "o" } }), { n: "b.jpg" }, "empty x goes");
});

t("linkBody round trip", async () => {
  const B = await SpaceKey.from("album:AAAAAAAAAAAAAAAAAAAAAA", new Uint8Array(32).fill(7));
  const fk = new Uint8Array(32).fill(3);
  const sha = "ab".repeat(32);
  const n = { id: "orig1", src: null, fk, sha, meta: { n: "a.jpg", h: sha, x: { orig: "o", taken: 9 } } } as unknown as Node;
  const body = await linkBody(n, B, "new1");
  eq(c.hex(await B.unwrapFk("new1", body.fkwrap, "rk")), c.hex(fk), "fk");
  const m = JSON.parse(c.fromUtf8(await c.open(fk, body.meta, "meta:new1")));
  eq(m, { n: "a.jpg", h: sha, x: { taken: 9 } }, "meta");
  eq(body.src, "orig1", "src");
  eq(body.space, B.id, "space");
  eq(body.fp, await c.fp(B.fpKey, c.unhex(sha)), "fp");
  const n2 = { ...n, id: "link1", src: "orig1" } as Node;
  eq((await linkBody(n2, B, "new2")).src, "link1", "src of a link = the link (server maps to origin)");
});

t("contentId uses src", async () => {
  eq(contentId({ id: "x", src: "y" }), "y");
  eq(contentId({ id: "x", src: null }), "x");
  const fk = new Uint8Array(32).fill(1), prefix = new Uint8Array(8).fill(2);
  const sealed = await c.chunkSeal(fk, prefix, "y", 0, true, c.utf8("hallo"));
  eq(c.fromUtf8(await c.chunkOpen(fk, prefix, contentId({ id: "x", src: "y" }), 0, true, sealed)), "hallo");
});

t("vanished drops only rows older than the album list", () => {
  const rowAt = new Map([["a", 5], ["b", 20], ["c", 5], ["d", 5]]);
  const rows: [string, string][] = [["a", "album:x"], ["b", "album:y"], ["c", "album:k"], ["d", "own:anna"], ["e", "album:x"]];
  // list asked for at 10: y came later (just shared with me) -> stays; k is listed; own spaces never; e from the saved copy (0)
  eq(vanished(rows, new Set(["album:k"]), 10, rowAt), ["a", "e"]);
  eq(vanished(rows, new Set(["album:k"]), 0, rowAt), [], "list not loaded");
});

t("rekeyProof: device and server get the same answer", async () => {
  const person = await c.newKeyPair(), server = await c.newKeyPair();
  const mine = await c.rekeyProof(person.priv, server.pubRaw, "ch1");
  // the server side: ECDH(server key, person public key)
  const theirs = c.b64(await c.hkdf(await c.ecdh(server.priv, await c.publicFromRaw(person.pubRaw)), "bcc-rekey-v1:ch1"));
  eq(mine, theirs);
  const other = await c.newKeyPair();
  if (await c.rekeyProof(other.priv, server.pubRaw, "ch1") === theirs) throw new Error("other key gives the same answer");
  if (await c.rekeyProof(person.priv, server.pubRaw, "ch2") === theirs) throw new Error("answer not bound to the id");
});

t("partner: own media from the start date, not locked/archived/already shared, oldest first, at most `max`", () => {
  const ph = (id: string, when: number, x: Partial<{ space: string; archived: boolean; sha: string | null; media: boolean }> = {}) =>
    ({ id, when, space: "own:anna", archived: false, sha: "s" + id, media: true, ...x });
  const list = [ph("new", 300), ph("old", 100), ph("mid", 200), ph("lk", 250, { space: "locked:anna" }), ph("fam", 260, { space: "family" }),
    ph("arc", 270, { archived: true }), ph("nosha", 280, { sha: null }), ph("doc", 290, { media: false }), ph("done", 295)];
  eq(partnerTodo(list, "own:anna", 150, new Set(["done"])), ["mid", "new"]);
  eq(partnerTodo(list, "own:anna", 0, new Set(), 1), ["old"]);
});
t("album meta: name and partner start date; old plain names still work", () => {
  eq(parseAlbumMeta(JSON.stringify({ n: "Urlaub" })), { name: "Urlaub", auto: undefined });
  eq(parseAlbumMeta(JSON.stringify({ n: "Partnerfreigabe mit ben", a: 1700000000 })), { name: "Partnerfreigabe mit ben", auto: 1700000000 });
  eq(parseAlbumMeta("Alter Name"), { name: "Alter Name", auto: undefined });
  eq(parseAlbumMeta(JSON.stringify({ n: "x", a: "bad" })), { name: "x", auto: undefined });
});

Promise.all(pending).then(() => {
  if (failed) { console.log(`${failed} share test(s) failed`); (globalThis as unknown as { process: { exit(n: number): void } }).process.exit(1); }
  console.log("share: all ok");
});
