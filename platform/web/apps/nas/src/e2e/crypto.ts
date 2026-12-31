/**
 * End-to-end encryption of the BCC store in the browser (WebCrypto). Same format as the apps (android/.../E2e.kt):
 * P-256 ECDH, AES-256-GCM, HKDF-SHA256, PBKDF2-HMAC-SHA256, base64url without padding,
 * AES-GCM = nonce(12) || ct+tag, ECIES = ephemeral public key (65) || nonce || ct+tag.
 * Reference vectors: server/tests/vectors/store.json (tested by e2e/vectors.test.ts).
 */
export const CHUNK = 4 * 1024 * 1024;
export const INFO_SPACE = "bcc-space-wrap-v1";
export const INFO_PAIR = "bcc-pair-v1";
export const INFO_FK_PUB = "bcc-fk-pub-v1";
export const INFO_LOCKED = "bcc-locked-wrap-v1";

const subtle = globalThis.crypto.subtle;
const enc = new TextEncoder();
const dec = new TextDecoder();

export type Bytes = Uint8Array;

export const utf8 = (s: string): Bytes => enc.encode(s);
export const fromUtf8 = (b: Bytes): string => dec.decode(b);

export function random(n: number): Bytes {
  const b = new Uint8Array(n);
  globalThis.crypto.getRandomValues(b);
  return b;
}
export const newKey = () => random(32);
export const newId = () => b64(random(16));

export function concat(...parts: Bytes[]): Bytes {
  const out = new Uint8Array(parts.reduce((n, p) => n + p.length, 0));
  let o = 0;
  for (const p of parts) { out.set(p, o); o += p.length; }
  return out;
}

export function b64(b: Bytes): string {
  let s = "";
  for (let i = 0; i < b.length; i += 0x8000) s += String.fromCharCode(...b.subarray(i, i + 0x8000));
  return btoa(s).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}
export function unb64(s: string): Bytes {
  const t = s.replace(/=+$/, "").replace(/-/g, "+").replace(/_/g, "/");
  const bin = atob(t + "===".slice((t.length + 3) % 4));
  const out = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
  return out;
}
export const hex = (b: Bytes) => Array.from(b, (x) => x.toString(16).padStart(2, "0")).join("");
export function unhex(h: string): Bytes {
  const out = new Uint8Array(h.length / 2);
  for (let i = 0; i < out.length; i++) out[i] = parseInt(h.slice(i * 2, i * 2 + 2), 16);
  return out;
}
export function equal(a: Bytes, b: Bytes): boolean {
  if (a.length !== b.length) return false;
  let d = 0;
  for (let i = 0; i < a.length; i++) d |= a[i] ^ b[i];
  return d === 0;
}

// WebCrypto wants ArrayBuffer-backed views
const buf = (b: Bytes): ArrayBuffer => (b.byteOffset === 0 && b.byteLength === b.buffer.byteLength && b.buffer instanceof ArrayBuffer
  ? b.buffer : b.slice().buffer as ArrayBuffer);

export async function sha256(b: Bytes): Promise<Bytes> { return new Uint8Array(await subtle.digest("SHA-256", buf(b))); }

// ------------------------------------------------------------------ AES-GCM
export type AesKey = Bytes | CryptoKey;
async function aes(key: AesKey, use: KeyUsage): Promise<CryptoKey> {
  return key instanceof Uint8Array ? subtle.importKey("raw", buf(key), "AES-GCM", false, [use]) : key;
}

export async function sealRaw(key: AesKey, plain: Bytes, aad: string, nonce: Bytes = random(12)): Promise<Bytes> {
  const ct = await subtle.encrypt({ name: "AES-GCM", iv: buf(nonce), additionalData: buf(utf8(aad)) }, await aes(key, "encrypt"), buf(plain));
  return concat(nonce, new Uint8Array(ct));
}
export const seal = async (key: AesKey, plain: Bytes, aad: string) => b64(await sealRaw(key, plain, aad));

/** Throws when the key is wrong or the data was changed. */
export async function openRaw(key: AesKey, raw: Bytes, aad: string): Promise<Bytes> {
  if (raw.length <= 28) throw new Error("zu kurz");
  const pt = await subtle.decrypt({ name: "AES-GCM", iv: buf(raw.subarray(0, 12)), additionalData: buf(utf8(aad)) },
    await aes(key, "decrypt"), buf(raw.subarray(12)));
  return new Uint8Array(pt);
}
export const open = (key: AesKey, sealed: string, aad: string) => openRaw(key, unb64(sealed), aad);

/** AES key that cannot be read back by scripts (kept in IndexedDB). */
export const lockedAes = (raw: Bytes) => subtle.importKey("raw", buf(raw), "AES-GCM", false, ["encrypt", "decrypt"]);

// ------------------------------------------------------------------ KDFs
export async function hmac(key: Bytes, data: Bytes): Promise<Bytes> {
  const k = await subtle.importKey("raw", buf(key), { name: "HMAC", hash: "SHA-256" }, false, ["sign"]);
  return new Uint8Array(await subtle.sign("HMAC", k, buf(data)));
}

/** HKDF-SHA256 with 32 zero bytes as salt, 32 bytes out (= E2e.hkdf). */
export async function hkdf(ikm: Bytes, info: string): Promise<Bytes> {
  const k = await subtle.importKey("raw", buf(ikm), "HKDF", false, ["deriveBits"]);
  return new Uint8Array(await subtle.deriveBits({ name: "HKDF", hash: "SHA-256", salt: new ArrayBuffer(32), info: buf(utf8(info)) }, k, 256));
}

export async function pbkdf2(password: string | Bytes, salt: Bytes, rounds: number): Promise<Bytes> {
  const pw = typeof password === "string" ? utf8(password) : password;
  if (!pw.length) throw new Error("leeres Passwort");
  const k = await subtle.importKey("raw", buf(pw), "PBKDF2", false, ["deriveBits"]);
  return new Uint8Array(await subtle.deriveBits({ name: "PBKDF2", hash: "SHA-256", salt: buf(salt), iterations: rounds }, k, 256));
}

// ------------------------------------------------------------------ P-256
const P = 0xffffffff00000001000000000000000000000000ffffffffffffffffffffffffn;
const A = P - 3n;
const GX = 0x6b17d1f2e12c4247f8bce6e563a440f277037d812deb33a0f4a13945d898c296n;
const GY = 0x4fe342e2fe1a7f9b8ee7eb4a7c0f9e162bce33576b315ececbb6406837bf51f5n;
type Pt = [bigint, bigint] | null;

const mod = (a: bigint, m: bigint) => ((a % m) + m) % m;
function inv(a: bigint, m: bigint): bigint {
  let [r0, r1, s0, s1] = [mod(a, m), m, 1n, 0n];
  while (r1 !== 0n) { const q = r0 / r1; [r0, r1] = [r1, r0 - q * r1]; [s0, s1] = [s1, s0 - q * s1]; }
  return mod(s0, m);
}
function add(p: Pt, q: Pt): Pt {
  if (!p) return q;
  if (!q) return p;
  let l: bigint;
  if (p[0] === q[0]) {
    if (mod(p[1] + q[1], P) === 0n) return null;
    l = mod((3n * p[0] * p[0] + A) * inv(2n * p[1], P), P);
  } else l = mod((q[1] - p[1]) * inv(q[0] - p[0], P), P);
  const x = mod(l * l - p[0] - q[0], P);
  return [x, mod(l * (p[0] - x) - p[1], P)];
}
const toBig = (b: Bytes) => BigInt("0x" + (hex(b) || "0"));
export function fixed32(n: bigint): Bytes { return unhex(n.toString(16).padStart(64, "0")); }

/** Public key (0x04 || X || Y) of a private scalar d. */
export function publicFromScalar(d: Bytes): Bytes {
  let k = toBig(d);
  let r: Pt = null;
  let base: Pt = [GX, GY];
  while (k > 0n) { if (k & 1n) r = add(r, base); base = add(base, base); k >>= 1n; }
  if (!r) throw new Error("ungültiger Schlüssel");
  return concat(new Uint8Array([4]), fixed32(r[0]), fixed32(r[1]));
}

const EC = { name: "ECDH", namedCurve: "P-256" } as const;

export async function privateFromScalar(d: Bytes, extractable = false): Promise<CryptoKey> {
  const pub = publicFromScalar(d);
  return subtle.importKey("jwk", { kty: "EC", crv: "P-256", d: b64(d), x: b64(pub.subarray(1, 33)), y: b64(pub.subarray(33)), ext: extractable },
    EC, extractable, ["deriveBits"]);
}
export const privateFromPkcs8 = (b: Bytes) => subtle.importKey("pkcs8", buf(b), EC, false, ["deriveBits"]);
export async function publicFromRaw(raw: Bytes): Promise<CryptoKey> {
  if (raw.length !== 65 || raw[0] !== 4) throw new Error("kein P-256-Schlüssel");
  return subtle.importKey("raw", buf(raw), EC, true, []);
}
export async function newKeyPair(): Promise<{ priv: CryptoKey; pubRaw: Bytes; d: Bytes }> {
  const kp = await subtle.generateKey(EC, true, ["deriveBits"]);
  const jwk = await subtle.exportKey("jwk", kp.privateKey);
  return { priv: kp.privateKey, pubRaw: new Uint8Array(await subtle.exportKey("raw", kp.publicKey)), d: unb64(jwk.d!) };
}

export async function ecdh(priv: CryptoKey, pub: CryptoKey): Promise<Bytes> {
  return new Uint8Array(await subtle.deriveBits({ name: "ECDH", public: pub }, priv, 256));
}

/** Answer to the server's one-time key [ephRaw] (POST /api/keys/rekey): proves the person key without sending it. */
export async function rekeyProof(person: CryptoKey, ephRaw: Bytes, id: string): Promise<string> {
  return b64(await hkdf(await ecdh(person, await publicFromRaw(ephRaw)), `bcc-rekey-v1:${id}`));
}

/** Wraps a key for the owner of `recipient` (raw public key). */
export async function eciesWrap(recipient: Bytes, key: Bytes, info: string, aad: string): Promise<string> {
  const eph = await newKeyPair();
  const kek = await hkdf(await ecdh(eph.priv, await publicFromRaw(recipient)), info);
  return b64(concat(eph.pubRaw, await sealRaw(kek, key, aad)));
}

export async function eciesUnwrap(priv: CryptoKey, wrapped: string, info: string, aad: string): Promise<Bytes> {
  const raw = unb64(wrapped);
  if (raw.length <= 65 + 28) throw new Error("zu kurz");
  const kek = await hkdf(await ecdh(priv, await publicFromRaw(raw.subarray(0, 65))), info);
  return openRaw(kek, raw.subarray(65), aad);
}

// ------------------------------------------------------------------ file content
export const chunksFor = (size: number) => Math.ceil(size / CHUNK);
export const roundSize = (size: number) => Math.ceil(size / 4096) * 4096;

function chunkNonce(prefix: Bytes, n: number): Bytes {
  const b = new Uint8Array(12);
  b.set(prefix, 0);
  new DataView(b.buffer).setUint32(8, n);
  return b;
}
const chunkAad = (id: string, n: number, last: boolean) => `chunk:${id}:${n}:${last ? 1 : 0}`;

/** Encrypted chunk without nonce (it follows from the file's prefix and n). */
export async function chunkSeal(fk: AesKey, prefix: Bytes, id: string, n: number, last: boolean, plain: Bytes): Promise<Bytes> {
  return new Uint8Array(await subtle.encrypt({ name: "AES-GCM", iv: buf(chunkNonce(prefix, n)), additionalData: buf(utf8(chunkAad(id, n, last))) },
    await aes(fk, "encrypt"), buf(plain)));
}
export async function chunkOpen(fk: AesKey, prefix: Bytes, id: string, n: number, last: boolean, sealed: Bytes): Promise<Bytes> {
  return new Uint8Array(await subtle.decrypt({ name: "AES-GCM", iv: buf(chunkNonce(prefix, n)), additionalData: buf(utf8(chunkAad(id, n, last))) },
    await aes(fk, "decrypt"), buf(sealed)));
}

/** Content fingerprint inside a space. */
export const fp = async (fpKey: Bytes, sha: Bytes) => hex(await hmac(fpKey, sha));

// ------------------------------------------------------------------ recovery code (same as the apps)
const CODE_ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ";
export const normalizeCode = (input: string) => input.toUpperCase().replace(/[^A-Z0-9]/g, "")
  .replace(/O/g, "0").replace(/[IL]/g, "1").replace(/U/g, "V");
export const validCode = (c: string) => c.length === 24 && [...c].every((ch) => CODE_ALPHABET.includes(ch));

/** Short fingerprint of a public key. */
export const keyFingerprint = async (pub: Bytes) => Array.from((await sha256(pub)).subarray(0, 6), (x) => x.toString(16).padStart(2, "0").toUpperCase()).join(" ");

// ------------------------------------------------------------------ SHA-256 in pieces (WebCrypto can only hash all at once)
const K = new Uint32Array([
  0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5, 0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3,
  0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174, 0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
  0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967, 0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13,
  0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85, 0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
  0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3, 0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208,
  0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2]);

export class Sha256 {
  private h = new Uint32Array([0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a, 0x510e527f, 0x9b05688c, 0x1f83d9ab, 0x5be0cd19]);
  private block = new Uint8Array(64);
  private used = 0;
  private total = 0;
  private w = new Uint32Array(64);

  update(data: Bytes): this {
    let i = 0;
    this.total += data.length;
    if (this.used) {
      const n = Math.min(64 - this.used, data.length);
      this.block.set(data.subarray(0, n), this.used);
      this.used += n; i = n;
      if (this.used < 64) return this;
      this.compress(this.block, 0); this.used = 0;
    }
    for (; i + 64 <= data.length; i += 64) this.compress(data, i);
    if (i < data.length) { this.block.set(data.subarray(i), 0); this.used = data.length - i; }
    return this;
  }

  digest(): Bytes {
    const bits = this.total * 8;
    const pad = new Uint8Array((this.used < 56 ? 56 : 120) - this.used + 8);
    pad[0] = 0x80;
    const dv = new DataView(pad.buffer);
    dv.setUint32(pad.length - 8, Math.floor(bits / 0x100000000));
    dv.setUint32(pad.length - 4, bits >>> 0);
    this.update(pad);
    const out = new Uint8Array(32);
    const o = new DataView(out.buffer);
    for (let j = 0; j < 8; j++) o.setUint32(j * 4, this.h[j]);
    return out;
  }

  private compress(d: Bytes, off: number) {
    const w = this.w;
    for (let j = 0; j < 16; j++) w[j] = (d[off + j * 4] << 24) | (d[off + j * 4 + 1] << 16) | (d[off + j * 4 + 2] << 8) | d[off + j * 4 + 3];
    for (let j = 16; j < 64; j++) {
      const a = w[j - 15], b = w[j - 2];
      const s0 = ((a >>> 7) | (a << 25)) ^ ((a >>> 18) | (a << 14)) ^ (a >>> 3);
      const s1 = ((b >>> 17) | (b << 15)) ^ ((b >>> 19) | (b << 13)) ^ (b >>> 10);
      w[j] = (w[j - 16] + s0 + w[j - 7] + s1) | 0;
    }
    const H = this.h;                                       // read one by one: taking the list apart is slow
    let a = H[0] | 0, b = H[1] | 0, c = H[2] | 0, e0 = H[3] | 0, e = H[4] | 0, f = H[5] | 0, g = H[6] | 0, h = H[7] | 0;
    for (let j = 0; j < 64; j++) {
      const S1 = ((e >>> 6) | (e << 26)) ^ ((e >>> 11) | (e << 21)) ^ ((e >>> 25) | (e << 7));
      const t1 = (h + S1 + ((e & f) ^ (~e & g)) + K[j] + w[j]) | 0;
      const S0 = ((a >>> 2) | (a << 30)) ^ ((a >>> 13) | (a << 19)) ^ ((a >>> 22) | (a << 10));
      const t2 = (S0 + ((a & b) ^ (a & c) ^ (b & c))) | 0;
      h = g; g = f; f = e; e = (e0 + t1) | 0; e0 = c; c = b; b = a; a = (t1 + t2) | 0;
    }
    H[0] += a; H[1] += b; H[2] += c; H[3] += e0; H[4] += e; H[5] += f; H[6] += g; H[7] += h;
  }
}

/** Key of one space (own:<person> or family), derived like SpaceKey in the apps. */
export class SpaceKey {
  private constructor(readonly id: string, readonly d: Bytes, readonly kw: Bytes, readonly nk: Bytes, readonly fpKey: Bytes, private priv?: CryptoKey) {}

  static async from(id: string, d: Bytes): Promise<SpaceKey> {
    return new SpaceKey(id, d, await hkdf(d, "bcc-fk-wrap-v1"), await hkdf(d, "bcc-rk-meta-v1"), await hkdf(d, "bcc-rk-fp-v1"));
  }
  static async unwrap(id: string, wrapped: string, person: CryptoKey): Promise<SpaceKey> {
    return SpaceKey.from(id, await eciesUnwrap(person, wrapped, INFO_SPACE, `space:${id}`));
  }

  wrapFk(nodeId: string, fk: Bytes) { return seal(this.kw, fk, `node:${nodeId}`); }

  /** kind "pub" = wrapped by the server during the changeover. */
  async unwrapFk(nodeId: string, wrapped: string, kind: string): Promise<Bytes> {
    if (kind === "pub") {
      this.priv ??= await privateFromScalar(this.d);
      return eciesUnwrap(this.priv, wrapped, INFO_FK_PUB, `node:${nodeId}`);
    }
    return open(this.kw, wrapped, `node:${nodeId}`);
  }
}
