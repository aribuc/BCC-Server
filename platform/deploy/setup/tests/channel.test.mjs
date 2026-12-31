/* channel.js against the vectors made by channel.py: node channel.test.mjs [code salt-hex path sealed-hex bound-hex] */
import assert from "node:assert";
import { createRequire } from "node:module";
import { readFileSync } from "node:fs";
const C = createRequire(import.meta.url)("../web/channel.js"), v = JSON.parse(readFileSync(new URL("vectors.json", import.meta.url)));
const dec = (b) => Buffer.from(b).toString();
assert.equal(C.hex(C.sha256(C.text("abc"))), "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
for (const n of [0, 55, 56, 63, 64, 65, 119, 120, 1000]) {
  const { createHash } = await import("node:crypto"); const d = new Uint8Array(n).fill(97);
  assert.equal(C.hex(C.sha256(d)), createHash("sha256").update(d).digest("hex"));
}
assert.equal(C.normalise(v.typed), v.code);
for (const bad of ["", "7K3Q", v.code + "0", v.code.replace("7", "U"), null]) assert.equal(C.normalise(bad), null);
const keys = C.derive(v.code, C.unhex(v.salt));
for (const m of v.messages) {
  const bound = C.unhex(m.bound), sealed = C.unhex(m.sealed);
  assert.equal(C.hex(C.seal(keys, m.direction, m.path, C.text(m.text), bound, C.unhex(m.nonce))), m.sealed);
  assert.equal(dec(C.unseal(keys, m.direction, m.path, sealed, bound)), m.text);
  assert.equal(C.unseal(keys, m.direction === "C" ? "S" : "C", m.path, sealed, bound), null);
  assert.equal(C.unseal(keys, m.direction, m.path + "x", sealed, bound), null);
  for (const at of [0, 16, sealed.length - 1]) { const b = sealed.slice(); b[at] ^= 1; assert.equal(C.unseal(keys, m.direction, m.path, b, bound), null); }
  if (bound.length) { const b = bound.slice(); b[3] ^= 1; assert.equal(C.unseal(keys, m.direction, m.path, sealed, b), null); }
}
assert.equal(C.unseal(C.derive("0".repeat(16), C.unhex(v.salt)), "C", "/api/state", C.unhex(v.messages[1].sealed)), null);
/* a message with random nonce for the Python side */
console.log(JSON.stringify({ code: v.code, salt: v.salt, path: "/api/start", sealed: C.hex(C.seal(keys, "C", "/api/start", C.text("Grüße 🦋"))) }));
