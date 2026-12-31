/**
 * Formats of the locked folder (pure crypto, no WebAuthn). Same as the apps (Kotlin port) - vectors: store.json "locked".
 * The key of the folder is SpaceKey.from("locked:<person>", d), derived like any other space.
 *  - device wrap: ECIES(device public key, d), info bcc-locked-wrap-v1, aad locked:<person>:<deviceId>
 *  - recovery copy: seal(rcKey, d, "locked-rc:<person>"); rcKey = PBKDF2(code, keys.kdf.rc.salt, rounds) is derived by the caller
 *  - settings: seal(own.nk, json, "prefs:<key>") with the own:<person> space key
 */
import { type Bytes, type SpaceKey, INFO_LOCKED, eciesWrap, eciesUnwrap, seal, open, fromUtf8, utf8, unb64 } from "./crypto";

const deviceAad = (person: string, deviceId: string) => `locked:${person}:${deviceId}`;
const recoveryAad = (person: string) => `locked-rc:${person}`;
const prefsAad = (key: string) => `prefs:${key}`;

export const wrapForDevice = (person: string, deviceId: string, devicePub: Bytes, d: Bytes): Promise<string> =>
  eciesWrap(devicePub, d, INFO_LOCKED, deviceAad(person, deviceId));

export const unwrapForDevice = (person: string, deviceId: string, devicePriv: CryptoKey, wrap: string): Promise<Bytes> =>
  eciesUnwrap(devicePriv, wrap, INFO_LOCKED, deviceAad(person, deviceId));

export const wrapRecovery = (person: string, rcKey: Bytes, d: Bytes): Promise<string> => seal(rcKey, d, recoveryAad(person));

export const unwrapRecovery = (person: string, rcKey: Bytes, wrap: string): Promise<Bytes> => open(rcKey, wrap, recoveryAad(person));

export const sealPrefs = (own: SpaceKey, key: string, value: unknown): Promise<string> =>
  seal(own.nk, utf8(JSON.stringify(value)), prefsAad(key));

export async function openPrefs<T>(own: SpaceKey, key: string, blob: string): Promise<T> {
  return JSON.parse(fromUtf8(await open(own.nk, blob, prefsAad(key)))) as T;
}

/** Short fingerprint of a device key, shown before "Freigeben": first 6 bytes of sha256(raw pub) as hex, "ab12 cd34 ef56".
 *  Same function in the apps (LockedApi.fingerprint); vector: store.json locked.device_fp. */
export async function deviceFingerprint(pubB64: string): Promise<string> {
  const raw = unb64(pubB64);
  const h = new Uint8Array(await crypto.subtle.digest("SHA-256", raw.slice().buffer as ArrayBuffer)).subarray(0, 6);
  const hex = [...h].map((x) => x.toString(16).padStart(2, "0")).join("");
  return `${hex.slice(0, 4)} ${hex.slice(4, 8)} ${hex.slice(8, 12)}`;
}

/** May device [id] be removed? Not when it is the last approved one and there is no recovery copy (rc_wrap): then nobody
 *  could open the folder again. Same rule as the apps (lockedRemoveBlocked) and the server (409). */
export function lockedRemoveBlocked(devices: { id: string; wrap: string | null }[], id: string, hasRecovery: boolean): boolean {
  if (hasRecovery) return false;
  const target = devices.find((d) => d.id === id);
  if (!target) return false;
  return !!target.wrap && !devices.some((d) => d.id !== id && !!d.wrap);
}

export const NO_SHA = "Mindestens ein Foto hat keine Prüfsumme und lässt sich deshalb nicht sperren (die Handys würden es sonst wieder hochladen).";

/** The SHA-256 (hex, lower case) of photos going into the locked folder. Every one needs it, else "backup-skip" misses it
 *  and a phone uploads the photo again: then nothing moves (throws NO_SHA). */
export function lockShas(list: { sha: string | null }[]): string[] {
  if (list.some((n) => !n.sha)) throw new Error(NO_SHA);
  return list.map((n) => (n.sha as string).toLowerCase());
}

/** A setting with a version check: read (value + seq), change, write with the expected seq. When another device wrote in
 *  between (write gives false = 409), read again and apply the change to the new value; at most [tries] times.
 *  [change] returns null when nothing needs writing. Returns the value now stored. */
export async function casUpdate<T>(read: () => Promise<{ value: T | null; seq: number }>,
                                   write: (value: T, seq: number) => Promise<boolean>,
                                   change: (cur: T | null) => T | null, tries = 3): Promise<T | null> {
  for (let i = 0; i < tries; i++) {
    const { value, seq } = await read();
    const next = change(value);
    if (next === null) return value;
    if (await write(next, seq)) return next;
  }
  throw new Error("Die Einstellung wurde gleichzeitig auf einem anderen Gerät geändert – bitte noch einmal versuchen.");
}
