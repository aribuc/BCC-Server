// Adds the `locked` section (end-to-end locked folder, Gallerie) to store.json and web/apps/nas/src/e2e/vectors/store.json.
// Run: node server/tests/vectors/make_locked_vectors.mjs   (Node only, no packages; existing sections stay untouched)
// Independent check on the server side: server/tests/test_locked_vectors.py (uses bcc/e2ecrypto.py).
import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

const here = path.dirname(fileURLToPath(import.meta.url));
const b64 = (b) => Buffer.from(b).toString("base64url");
const hkdf = (ikm, info) => Buffer.from(crypto.hkdfSync("sha256", ikm, Buffer.alloc(32), info, 32));
const seal = (key, plain, aad, nonce) => {
  const c = crypto.createCipheriv("aes-256-gcm", key, nonce);
  c.setAAD(Buffer.from(aad));
  const ct = Buffer.concat([c.update(plain), c.final()]);
  return Buffer.concat([nonce, ct, c.getAuthTag()]);
};
const ecdh = (d) => { const e = crypto.createECDH("prime256v1"); e.setPrivateKey(d); return e; };
const scalar = (byte) => Buffer.alloc(32, byte);
const ecies = (recipientPub, key, info, aad, ephD, nonce) => {
  const eph = ecdh(ephD);
  const kek = hkdf(eph.computeSecret(recipientPub), info);
  return Buffer.concat([eph.getPublicKey(), seal(kek, key, aad, nonce)]);
};

const person = "anna", deviceId = "dev-7";
const d = Buffer.from(Array.from({ length: 32 }, (_, i) => 0x40 + i));       // locked space key (private scalar)
const devD = scalar(0x55);
const devPub = ecdh(devD).getPublicKey();
const rcKey = Buffer.from(Array.from({ length: 32 }, (_, i) => 200 - i));    // already derived by PBKDF2 in real use
const file = path.join(here, "store.json");
const raw = fs.readFileSync(file, "utf8");
const eol = raw.includes("\r\n") ? "\r\n" : "\n";                    // keep the file's line endings
const out = JSON.parse(raw);
const nk = Buffer.from(out.space.nk, "base64url");                            // name key of own:anna
const prefsKey = "locked.view", prefsValue = { sort: "date", cols: 3, ä: "ü" };

out.locked = {
  person, device_id: deviceId, d: b64(d), space_id: `locked:${person}`,
  space_kw: b64(hkdf(d, "bcc-fk-wrap-v1")), space_nk: b64(hkdf(d, "bcc-rk-meta-v1")), space_fp_key: b64(hkdf(d, "bcc-rk-fp-v1")),
  device_d: b64(devD), device_pub: b64(devPub),
  device_eph_d: b64(scalar(0x66)), device_nonce: b64(Buffer.alloc(12, 21)),
  device_aad: `locked:${person}:${deviceId}`,
  device_wrap: b64(ecies(devPub, d, "bcc-locked-wrap-v1", `locked:${person}:${deviceId}`, scalar(0x66), Buffer.alloc(12, 21))),
  rc_key: b64(rcKey), rc_nonce: b64(Buffer.alloc(12, 22)), rc_aad: `locked-rc:${person}`,
  rc_wrap: b64(seal(rcKey, d, `locked-rc:${person}`, Buffer.alloc(12, 22))),
  prefs_key: prefsKey, prefs_value_plain: JSON.stringify(prefsValue), prefs_nonce: b64(Buffer.alloc(12, 23)),
  prefs_aad: `prefs:${prefsKey}`,
  prefs_blob: b64(seal(nk, Buffer.from(JSON.stringify(prefsValue)), `prefs:${prefsKey}`, Buffer.alloc(12, 23))),
};
const text = (JSON.stringify(out, null, 1) + "\n").replace(/\n/g, eol);
fs.writeFileSync(file, text);
fs.writeFileSync(path.join(here, "../../../web/apps/nas/src/e2e/vectors/store.json"), text);
console.log("wrote locked section");
