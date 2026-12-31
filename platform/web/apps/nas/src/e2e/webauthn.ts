/**
 * Windows Hello / passkey with the WebAuthn PRF extension: the authenticator gives a secret 32-byte value for a fixed
 * salt, only after the person confirmed (face, finger, PIN). That value locks this browser's key of the locked folder.
 * No server check involved: the protection is in the key, not in an assertion.
 */
import * as c from "./crypto";

export const RP_ID = "nas.bcc.home.arpa";
/** The NAS name; elsewhere (local test server) the page's own host, else WebAuthn refuses. */
const rpId = () => (location.hostname === RP_ID ? RP_ID : location.hostname);
const prfSalt = () => c.sha256(c.utf8("bcc-locked-v1"));

type PrfOut = { enabled?: boolean; results?: { first?: ArrayBuffer | ArrayBufferView } };
const prfOf = (cred: PublicKeyCredential) => (cred.getClientExtensionResults() as { prf?: PrfOut }).prf;
const bytesOf = (b: ArrayBuffer | ArrayBufferView) => (b instanceof ArrayBuffer ? new Uint8Array(b) : new Uint8Array(b.buffer, b.byteOffset, b.byteLength).slice());

export class NoPrf extends Error {
  constructor() { super("Dieser Browser kann den gesperrten Ordner nicht öffnen."); }
}

/** Can this browser do WebAuthn with PRF? (Where the browser cannot tell, setup checks it before anything is created.) */
export async function prfSupported(): Promise<boolean> {
  if (typeof window === "undefined" || !window.isSecureContext || !window.PublicKeyCredential) return false;
  const pkc = PublicKeyCredential as unknown as { getClientCapabilities?: () => Promise<Record<string, boolean>> };
  try {
    const caps = await pkc.getClientCapabilities?.();
    if (caps && caps["extension:prf"] === false) return false;
  } catch { /* older browser: try it */ }
  return true;
}

function cancelled(e: unknown): Error {
  const n = (e as { name?: string })?.name;
  if (n === "NotAllowedError" || n === "AbortError") return new Error("Abgebrochen.");
  if (n === "NotSupportedError" || n === "SecurityError") return new NoPrf();
  return e instanceof Error ? e : new Error(String(e));
}

/** New credential for the locked folder; returns its id and the PRF value (asks a second time if the first step gave none). */
export async function createPrfCredential(user: string): Promise<{ credId: string; prf: c.Bytes }> {
  const salt = await prfSalt();
  let cred: PublicKeyCredential;
  try {
    cred = (await navigator.credentials.create({ publicKey: {
      rp: { id: rpId(), name: "BCC NAS – gesperrter Ordner" },
      user: { id: c.random(16) as BufferSource, name: user, displayName: `${user} (gesperrter Ordner)` },
      challenge: c.random(32) as BufferSource,
      pubKeyCredParams: [{ type: "public-key", alg: -7 }, { type: "public-key", alg: -257 }],
      authenticatorSelection: { userVerification: "required", residentKey: "preferred" },
      timeout: 120_000,
      extensions: { prf: { eval: { first: salt } } } as AuthenticationExtensionsClientInputs,
    } })) as PublicKeyCredential;
  } catch (e) { throw cancelled(e); }
  if (!cred) throw new Error("Abgebrochen.");
  const out = prfOf(cred);
  if (!out || out.enabled === false) throw new NoPrf();
  const credId = c.b64(new Uint8Array(cred.rawId));
  const first = out.results?.first;
  return { credId, prf: first ? bytesOf(first) : await getPrf(credId) };
}

/** The PRF value of this credential (Windows Hello / passkey asks the person). */
export async function getPrf(credId: string): Promise<c.Bytes> {
  let cred: PublicKeyCredential;
  try {
    cred = (await navigator.credentials.get({ publicKey: {
      rpId: rpId(), challenge: c.random(32) as BufferSource, userVerification: "required", timeout: 120_000,
      allowCredentials: [{ type: "public-key", id: c.unb64(credId) as BufferSource }],
      extensions: { prf: { eval: { first: await prfSalt() } } } as AuthenticationExtensionsClientInputs,
    } })) as PublicKeyCredential;
  } catch (e) { throw cancelled(e); }
  const first = cred && prfOf(cred)?.results?.first;
  if (!first) throw new NoPrf();
  return bytesOf(first);
}
