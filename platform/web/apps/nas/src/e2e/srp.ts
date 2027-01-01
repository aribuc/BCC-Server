/**
 * SRP-6a client: proves the PIN to the server without sending it (server/bcc/srp.py, vectors server/tests/vectors/srp.json).
 * RFC 5054 3072-bit group, g = 5, SHA-256, numbers padded to 384 bytes, x = PBKDF2-HMAC-SHA256(pin, salt || name, iter, 32).
 */
import { b64, concat, equal, hex, pbkdf2, random, sha256, unb64, unhex, utf8 } from "./crypto";
import type { Bytes } from "./crypto";

export const N = BigInt("0xFFFFFFFFFFFFFFFFC90FDAA22168C234C4C6628B80DC1CD129024E088A67CC74020BBEA63B139B22514A08798E3404DDEF9519B3CD3A431B302B0A6DF25F14374FE1356D6D51C245E485B576625E7EC6F44C42E9A637ED6B0BFF5CB6F406B7EDEE386BFB5A899FA5AE9F24117C4B1FE649286651ECE45B3DC2007CB8A163BF0598DA48361C55D39A69163FA8FD24CF5F83655D23DCA3AD961C62F356208552BB9ED529077096966D670C354E4ABC9804F1746C08CA18217C32905E462E36CE3BE39E772C180E86039B2783A2EC07A28FB5C55DF06F4C52C9DE2BCBF6955817183995497CEA956AE515D2261898FA051015728E5A8AAAC42DAD33170D04507A33A85521ABDF1CBA64ECFB850458DBEF0A8AEA71575D060C7DB3970F85A6E1E4C7ABF5AE8CDB0933D71E8C94E04A25619DCEE3D2261AD2EE6BF12FFA06D98A0864D87602733EC86A64521F2B18177B200CBBE117577A615D6C770988C0BAD946E208E24FA074E5AB3143DB5BFCE0FD108E4B82D120A93AD2CAFFFFFFFFFFFFFFFF");
export const G = 5n;
export const ITER = 210_000;
const NBYTES = 384;

export const pad = (n: bigint): Bytes => unhex(n.toString(16).padStart(NBYTES * 2, "0"));
const int = (b: Bytes) => BigInt("0x" + (hex(b) || "0"));
const h = async (...parts: Bytes[]) => sha256(concat(...parts));

export function modPow(base: bigint, exp: bigint, m: bigint): bigint {
  let r = 1n;
  let b = base % m;
  while (exp > 0n) {
    if (exp & 1n) r = (r * b) % m;
    b = (b * b) % m;
    exp >>= 1n;
  }
  return r;
}
const mod = (a: bigint) => ((a % N) + N) % N;

export const k = async () => int(await h(pad(N), pad(G)));
export const x = async (name: string, pin: string, salt: Bytes, iter: number) => int(await pbkdf2(pin, concat(salt, utf8(name)), iter));

export interface Proof { A: bigint; m1: Bytes; key: Bytes }

/** Client side of one login; `a` only for tests. */
export async function proof(name: string, pin: string, salt: Bytes, iter: number, B: bigint, a: bigint = int(random(32))): Promise<Proof> {
  if (B % N === 0n) throw new Error("Invalid answer from the server");
  const A = modPow(G, a, N);
  const u = int(await h(pad(A), pad(B)));
  if (u === 0n) throw new Error("Invalid answer from the server");
  const xv = await x(name, pin, salt, iter);
  const S = modPow(mod(B - (await k()) * modPow(G, xv, N)), a + u * xv, N);
  const key = await h(pad(S));
  return { A, m1: await h(pad(A), pad(B), key), key };
}

export async function checkM2(p: Proof, m2: string): Promise<boolean> {
  return equal(unb64(m2), await h(pad(p.A), p.m1, p.key));
}

/** Data for POST /api/auth/srp/register (verifier for the PIN just typed). */
export async function registration(name: string, pin: string) {
  const salt = random(16);
  const v = modPow(G, await x(name, pin, salt, ITER), N);
  return { salt: b64(salt), iter: ITER, v: b64(pad(v)) };
}

export const toB64 = (n: bigint) => b64(pad(n));
export const fromB64 = (s: string) => int(unb64(s));
