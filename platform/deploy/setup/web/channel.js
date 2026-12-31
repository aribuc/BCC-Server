/* Sealed messages between this page and the wizard, the same as ../channel.py (explained there).
   Plain JavaScript on purpose: a page opened with http has no crypto.subtle, and the phone may be an old one. */
var Channel = (function () {
  "use strict";
  var ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ", NONCE = 16, TAG = 32;
  var K = new Uint32Array([
    0x428a2f98,0x71374491,0xb5c0fbcf,0xe9b5dba5,0x3956c25b,0x59f111f1,0x923f82a4,0xab1c5ed5,0xd807aa98,0x12835b01,0x243185be,0x550c7dc3,0x72be5d74,0x80deb1fe,0x9bdc06a7,0xc19bf174,
    0xe49b69c1,0xefbe4786,0x0fc19dc6,0x240ca1cc,0x2de92c6f,0x4a7484aa,0x5cb0a9dc,0x76f988da,0x983e5152,0xa831c66d,0xb00327c8,0xbf597fc7,0xc6e00bf3,0xd5a79147,0x06ca6351,0x14292967,
    0x27b70a85,0x2e1b2138,0x4d2c6dfc,0x53380d13,0x650a7354,0x766a0abb,0x81c2c92e,0x92722c85,0xa2bfe8a1,0xa81a664b,0xc24b8b70,0xc76c51a3,0xd192e819,0xd6990624,0xf40e3585,0x106aa070,
    0x19a4c116,0x1e376c08,0x2748774c,0x34b0bcb5,0x391c0cb3,0x4ed8aa4a,0x5b9cca4f,0x682e6ff3,0x748f82ee,0x78a5636f,0x84c87814,0x8cc70208,0x90befffa,0xa4506ceb,0xbef9a3f7,0xc67178f2]);
  var START = [0x6a09e667,0xbb67ae85,0x3c6ef372,0xa54ff53a,0x510e527f,0x9b05688c,0x1f83d9ab,0x5be0cd19];
  var W = new Uint32Array(64);

  /* one block of 64 bytes into the state */
  function block(h, d, at) {
    var a = h[0], b = h[1], c = h[2], e = h[4], f = h[5], g = h[6], q = h[3], p = h[7], i, x, y, s, t;
    for (i = 0; i < 16; i++, at += 4) W[i] = (d[at] << 24) | (d[at + 1] << 16) | (d[at + 2] << 8) | d[at + 3];
    for (; i < 64; i++) {
      x = W[i - 15]; y = W[i - 2];
      W[i] = ((x >>> 7 | x << 25) ^ (x >>> 18 | x << 14) ^ (x >>> 3)) + W[i - 7] + ((y >>> 17 | y << 15) ^ (y >>> 19 | y << 13) ^ (y >>> 10)) + W[i - 16];
    }
    for (i = 0; i < 64; i++) {
      s = (p + ((e >>> 6 | e << 26) ^ (e >>> 11 | e << 21) ^ (e >>> 25 | e << 7)) + ((e & f) ^ (~e & g)) + K[i] + W[i]) | 0;
      t = (((a >>> 2 | a << 30) ^ (a >>> 13 | a << 19) ^ (a >>> 22 | a << 10)) + ((a & b) ^ (a & c) ^ (b & c))) | 0;
      p = g; g = f; f = e; e = (q + s) | 0; q = c; c = b; b = a; a = (s + t) | 0;
    }
    h[0] += a; h[1] += b; h[2] += c; h[3] += q; h[4] += e; h[5] += f; h[6] += g; h[7] += p;
  }
  /* finish a hash: `before` bytes are already in the state */
  function finish(state, before, data) {
    var h = new Uint32Array(state), full = data.length - data.length % 64, i;
    for (i = 0; i < full; i += 64) block(h, data, i);
    var rest = data.length - full, end = new Uint8Array(rest + 9 > 64 ? 128 : 64), bits = (before + data.length) * 8;
    end.set(data.subarray(full)); end[rest] = 0x80;
    var v = new DataView(end.buffer); v.setUint32(end.length - 8, Math.floor(bits / 4294967296)); v.setUint32(end.length - 4, bits >>> 0);
    for (i = 0; i < end.length; i += 64) block(h, end, i);
    var out = new Uint8Array(32), o = new DataView(out.buffer);
    for (i = 0; i < 8; i++) o.setUint32(i * 4, h[i]);
    return out;
  }
  function sha256(data) { return finish(START, 0, data); }
  /* a key for HMAC: the state after its first block, inside and outside */
  function hmacKey(key) {
    if (key.length > 64) key = sha256(key);
    var i, inside = new Uint8Array(64), outside = new Uint8Array(64), a = new Uint32Array(START), b = new Uint32Array(START);
    inside.set(key); outside.set(key);
    for (i = 0; i < 64; i++) { inside[i] ^= 0x36; outside[i] ^= 0x5c; }
    block(a, inside, 0); block(b, outside, 0);
    return { a: a, b: b };
  }
  function hmac(k, data) { return finish(k.b, 64, finish(k.a, 64, data)); }

  function join() {
    var n = 0, i, at = 0;
    for (i = 0; i < arguments.length; i++) n += arguments[i].length;
    var out = new Uint8Array(n);
    for (i = 0; i < arguments.length; i++) { out.set(arguments[i], at); at += arguments[i].length; }
    return out;
  }
  function text(s) { return new TextEncoder().encode(s); }
  function hex(b) { var s = "", i; for (i = 0; i < b.length; i++) s += (b[i] < 16 ? "0" : "") + b[i].toString(16); return s; }
  function unhex(s) { var b = new Uint8Array(s.length / 2), i; for (i = 0; i < b.length; i++) b[i] = parseInt(s.substr(i * 2, 2), 16); return b; }

  /* what a person typed -> the 16 characters, or null */
  function normalise(s) {
    s = String(s || "").toUpperCase().replace(/[\s\-–—]/g, "").replace(/O/g, "0").replace(/[IL]/g, "1");
    if (s.length !== 16) return null;
    for (var i = 0; i < 16; i++) if (ALPHABET.indexOf(s[i]) < 0) return null;
    return s;
  }
  function derive(code, salt) {
    var info = text("bcc-setup v1"), prk = hmacKey(hmac(hmacKey(salt), text(code)));
    var enc = hmac(prk, join(info, [1]));
    return { enc: hmacKey(enc), mac: hmacKey(hmac(prk, join(enc, info, [2]))) };
  }
  function xor(key, nonce, data) {
    var out = new Uint8Array(data.length), head = join(nonce, [0, 0, 0, 0]), v = new DataView(head.buffer), i, j, s;
    for (i = 0; i * 32 < data.length; i++) {
      v.setUint32(16, i); s = hmac(key, head);
      for (j = 0; j < 32 && i * 32 + j < data.length; j++) out[i * 32 + j] = data[i * 32 + j] ^ s[j];
    }
    return out;
  }
  function tag(key, nonce, direction, path, bound, ct) {
    var p = text(path);
    return hmac(key, join(nonce, text(direction), [p.length >> 8, p.length & 255], p, bound, ct));
  }
  function seal(keys, direction, path, plain, bound, nonce) {
    if (!nonce) { nonce = new Uint8Array(NONCE); crypto.getRandomValues(nonce); }
    var ct = xor(keys.enc, nonce, plain);
    return join(nonce, ct, tag(keys.mac, nonce, direction, path, bound || [], ct));
  }
  /* -> the message, or null if it was not made with this code for this request */
  function unseal(keys, direction, path, blob, bound) {
    if (blob.length < NONCE + TAG) return null;
    var nonce = blob.subarray(0, NONCE), ct = blob.subarray(NONCE, blob.length - TAG), got = blob.subarray(blob.length - TAG);
    var want = tag(keys.mac, nonce, direction, path, bound || [], ct), bad = 0, i;
    for (i = 0; i < TAG; i++) bad |= got[i] ^ want[i];
    return bad ? null : xor(keys.enc, nonce, ct);
  }
  return { normalise: normalise, derive: derive, seal: seal, unseal: unseal, sha256: sha256, hex: hex, unhex: unhex, text: text, NONCE: NONCE };
})();
if (typeof module !== "undefined") module.exports = Channel;
