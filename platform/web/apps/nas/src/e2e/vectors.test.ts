/* Checks the browser crypto against the shared vectors (npm test). Runs in Node 22 (WebCrypto built in). */
import store from "./vectors/store.json";
import srpv from "./vectors/srp.json";
import * as c from "./crypto";
import * as srp from "./srp";
import * as locked from "./locked";

let failed = 0;
async function t(name: string, fn: () => Promise<void>) {
  try { await fn(); console.log("ok  ", name); } catch (e) { failed++; console.log("FAIL", name, e); }
}
function eq(a: unknown, b: unknown, what = "") {
  const sa = a instanceof Uint8Array ? c.hex(a) : String(a);
  const sb = b instanceof Uint8Array ? c.hex(b) : String(b);
  if (sa !== sb) throw new Error(`${what}: ${sa} != ${sb}`);
}

const content = (() => {
  const pat = c.utf8("BCC-E2E-");
  const out = new Uint8Array(store.node.size);
  for (let i = 0; i < out.length; i++) out[i] = pat[i % 8];
  return out;
})();

await t("public from scalar", async () => {
  eq(c.b64(c.publicFromScalar(c.unb64(store.person.d))), store.person.pub);
  eq(c.b64(c.publicFromScalar(c.unb64(store.space.d))), store.space.pub);
});
await t("space wrap + derived keys", async () => {
  const person = await c.privateFromPkcs8(c.unb64(store.person.pkcs8));
  const sk = await c.SpaceKey.unwrap(store.space.id, store.space.wrap, person);
  eq(c.b64(sk.d), store.space.d);
  eq(c.b64(sk.kw), store.space.kw);
  eq(c.b64(sk.nk), store.space.nk);
  eq(c.b64(sk.fpKey), store.space.fp_key);
});
await t("file key rk + pub, meta, fp", async () => {
  const sk = await c.SpaceKey.from(store.space.id, c.unb64(store.space.d));
  const id = store.node.id;
  eq(c.b64(await sk.unwrapFk(id, store.node.fkwrap_rk, "rk")), store.node.fk);
  eq(c.b64(await sk.unwrapFk(id, store.node.fkwrap_pub, "pub")), store.node.fk);
  const fk = c.unb64(store.node.fk);
  eq(c.fromUtf8(await c.open(fk, store.node.meta, `meta:${id}`)), store.node.meta_plain);
  eq(await c.fp(sk.fpKey, c.unhex(store.node.sha256)), store.node.fp);
  eq(c.chunksFor(store.node.size), store.node.chunks);
  eq(c.roundSize(store.node.size), store.node.size_rounded);
  const w = await sk.wrapFk(id, fk);
  eq(c.b64(await sk.unwrapFk(id, w, "rk")), store.node.fk);
});
await t("sha256 in pieces", async () => {
  const s = new c.Sha256();
  for (let i = 0; i < content.length; i += 1_000_003) s.update(content.subarray(i, i + 1_000_003));
  eq(c.hex(s.digest()), store.node.sha256);
  eq(c.hex(new c.Sha256().update(new Uint8Array(0)).digest()), "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855");
  eq(c.hex(new c.Sha256().update(c.utf8("a".repeat(56))).digest()), c.hex(await c.sha256(c.utf8("a".repeat(56)))));
});
await t("chunks", async () => {
  const fk = c.unb64(store.node.fk), prefix = c.unb64(store.node.prefix), id = store.node.id;
  const c0 = await c.chunkSeal(fk, prefix, id, 0, false, content.subarray(0, c.CHUNK));
  eq(c.hex(await c.sha256(c0)), store.node.chunk0_sha256);
  const last = await c.chunkOpen(fk, prefix, id, 2, true, c.unb64(store.node.chunk2));
  eq(c.hex(last), c.hex(content.subarray(2 * c.CHUNK)));
  let bad = false;
  try { await c.chunkOpen(fk, prefix, id, 2, false, c.unb64(store.node.chunk2)); } catch { bad = true; }
  eq(bad, true, "last flag bound");
  eq(c.hex(await c.openRaw(fk, c.unb64(store.node.thumb), `thumb:${id}:256`)), "ffd85468756d62ffd9".replace("5468756d62", c.hex(c.utf8("thumb"))));
});
await t("pairing + album", async () => {
  const dev = await c.privateFromScalar(c.unb64(store.pair.device_d));
  eq(c.b64(await c.eciesUnwrap(dev, store.pair.wrap, c.INFO_PAIR, `pair:${store.pair.code}`)), store.pair.mk);
  const nk = c.unb64(store.space.nk);
  eq(c.fromUtf8(await c.open(nk, store.album.meta, `album:${store.album.id}`)), store.album.name);
  const kp = await c.newKeyPair();
  const w = await c.eciesWrap(kp.pubRaw, c.unb64(store.pair.mk), c.INFO_PAIR, "pair:X");
  eq(c.b64(await c.eciesUnwrap(kp.priv, w, c.INFO_PAIR, "pair:X")), store.pair.mk);
  eq(c.b64(c.publicFromScalar(kp.d)), c.b64(kp.pubRaw));
});
await t("srp", async () => {
  for (const v of srpv.cases) {
    const salt = c.unb64(v.salt);
    eq((await srp.x(v.name, v.pin, salt, v.iter)).toString(16), BigInt("0x" + v.x).toString(16), v.name + " x");
    const p = await srp.proof(v.name, v.pin, salt, v.iter, BigInt("0x" + v.B), BigInt("0x" + v.a));
    eq(p.A.toString(16), BigInt("0x" + v.A).toString(16), v.name + " A");
    eq(c.b64(p.key), v.K, v.name + " K");
    eq(c.b64(p.m1), v.M1, v.name + " M1");
    eq(await srp.checkM2(p, v.M2), true, v.name + " M2");
  }
});
await t("locked vectors roundtrip", async () => {
  const v = store.locked;
  const d = c.unb64(v.d);
  // device wrap (vector from Node + server-side Python test) opens with the device key
  const devPriv = await c.privateFromScalar(c.unb64(v.device_d));
  eq(c.b64(c.publicFromScalar(c.unb64(v.device_d))), v.device_pub);
  eq(c.b64(await locked.unwrapForDevice(v.person, v.device_id, devPriv, v.device_wrap)), v.d);
  // fresh wrap roundtrip, bound to person + device id
  const w = await locked.wrapForDevice(v.person, v.device_id, c.unb64(v.device_pub), d);
  eq(c.b64(await locked.unwrapForDevice(v.person, v.device_id, devPriv, w)), v.d);
  for (const [p, id] of [["bob", v.device_id], [v.person, "dev-8"]]) {
    let bad = false;
    try { await locked.unwrapForDevice(p, id, devPriv, v.device_wrap); } catch { bad = true; }
    eq(bad, true, `device wrap bound to ${p}/${id}`);
  }
  // recovery copy
  const rcKey = c.unb64(v.rc_key);
  eq(c.b64(await locked.unwrapRecovery(v.person, rcKey, v.rc_wrap)), v.d);
  eq(c.b64(await locked.unwrapRecovery(v.person, rcKey, await locked.wrapRecovery(v.person, rcKey, d))), v.d);
  eq(v.rc_wrap, c.b64(await c.sealRaw(rcKey, d, v.rc_aad, c.unb64(v.rc_nonce))), "rc wrap byte-exact");
  let badRc = false;
  try { await locked.unwrapRecovery("bob", rcKey, v.rc_wrap); } catch { badRc = true; }
  eq(badRc, true, "rc wrap bound to person");
  // locked space key derives like every other space
  const sk = await c.SpaceKey.from(v.space_id, d);
  eq(c.b64(sk.kw), v.space_kw);
  eq(c.b64(sk.nk), v.space_nk);
  eq(c.b64(sk.fpKey), v.space_fp_key);
  // prefs under own:<person> name key
  const own = await c.SpaceKey.from(store.space.id, c.unb64(store.space.d));
  eq(JSON.stringify(await locked.openPrefs(own, v.prefs_key, v.prefs_blob)), v.prefs_value_plain);
  const back = await locked.openPrefs<{ sort: string }>(own, v.prefs_key, await locked.sealPrefs(own, v.prefs_key, { sort: "name" }));
  eq(back.sort, "name");
  eq(v.prefs_blob, c.b64(await c.sealRaw(own.nk, c.utf8(v.prefs_value_plain), v.prefs_aad, c.unb64(v.prefs_nonce))), "prefs blob byte-exact");
  let badPrefs = false;
  try { await locked.openPrefs(own, "other", v.prefs_blob); } catch { badPrefs = true; }
  eq(badPrefs, true, "prefs bound to key");
});
await t("locked device fingerprint", async () => {
  eq(await locked.deviceFingerprint(store.locked.device_pub), store.locked.device_fp);
  eq(await locked.deviceFingerprint(store.locked.device_pub), "7db6 f132 0111");
  eq(/^[0-9a-f]{4} [0-9a-f]{4} [0-9a-f]{4}$/.test(await locked.deviceFingerprint(store.person.pub)), true, "format");
});
await t("locked: last approved device without recovery copy stays", async () => {
  const devs = [{ id: "a", wrap: "w" }, { id: "b", wrap: null }];
  eq(locked.lockedRemoveBlocked(devs, "a", false), true, "last approved");
  eq(locked.lockedRemoveBlocked(devs, "a", true), false, "with recovery copy");
  eq(locked.lockedRemoveBlocked(devs, "b", false), false, "waiting device");
  eq(locked.lockedRemoveBlocked([...devs, { id: "c", wrap: "w" }], "a", false), false, "another approved");
  eq(locked.lockedRemoveBlocked(devs, "x", false), false, "unknown");
});
await t("locked: moving needs a checksum on every photo", async () => {
  eq(locked.lockShas([{ sha: "AB" }, { sha: "cd" }]).join(","), "ab,cd");
  let bad = "";
  try { locked.lockShas([{ sha: "ab" }, { sha: null }]); } catch (e) { bad = (e as Error).message; }
  eq(bad, locked.NO_SHA);
});
await t("prefs: version check retries with the newer value", async () => {
  // server: seq 5 holds ["a"]; another device writes ["a","x"] (seq 6) just before our first write
  let stored: { value: string[]; seq: number } = { value: ["a"], seq: 5 };
  let reads = 0;
  const read = async () => { reads++; return { ...stored }; };
  let raced = false;
  const write = async (v: string[], seq: number) => {
    if (!raced) { raced = true; stored = { value: ["a", "x"], seq: 6 }; }
    if (seq !== stored.seq) return false;
    stored = { value: v, seq: seq + 1 };
    return true;
  };
  const union = (add: string[]) => (cur: string[] | null) => [...new Set([...(cur ?? []), ...add])];
  const got = await locked.casUpdate(read, write, union(["b"]));
  eq(JSON.stringify(got), JSON.stringify(["a", "x", "b"]));
  eq(JSON.stringify(stored), JSON.stringify({ value: ["a", "x", "b"], seq: 7 }));
  eq(reads, 2, "re-read once");
  // nothing to change: no write
  const none = await locked.casUpdate(read, async () => { throw new Error("no write"); }, () => null);
  eq(JSON.stringify(none), JSON.stringify(["a", "x", "b"]));
  // always losing: gives up after 3 tries
  let tries = 0, gaveUp = false;
  try { await locked.casUpdate(read, async () => { tries++; return false; }, union(["c"])); } catch { gaveUp = true; }
  eq(gaveUp && tries === 3, true, "3 tries");
});
await t("recovery code", async () => {
  eq(c.normalizeCode("abcd-efgh-ijkl-mnop-qrst-uvwx"), "ABCDEFGH1JK1MN0PQRSTVVWX");
});

if (failed) { console.log(`${failed} FAILED`); (globalThis as unknown as { process: { exit(n: number): void } }).process.exit(1); }
console.log("ALL OK");
