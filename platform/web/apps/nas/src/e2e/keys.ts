/**
 * The "BCC-Schlüssel" of the logged-in person in this browser (same rules as KeyManager in the apps, Keys.kt):
 * no password; the first device creates it, a new browser gets the master key by pairing (QR + "Freigeben" in the BCC app)
 * or with the recovery code. The master key is kept in IndexedDB as a key scripts cannot read back.
 */
import { ApiError, get, post, request } from "@ui/api";
import * as c from "./crypto";
import { SpaceKey } from "./crypto";
import { idbDel, idbGet, idbPut } from "./idb";

interface KeysRow { pub: string; priv: string; mk_rc: string | null; kdf: string | null }
interface SpaceRow { id: string; pub: string; wrap: string; members: string[]; missing: { name: string; pub: string | null }[]; owner?: string }
interface SpacesOut { spaces: SpaceRow[]; creatable: string[] }

export function deviceId(): string {
  try {
    let id = localStorage.getItem("bcc-device-id");
    if (!id) { id = c.newId(); localStorage.setItem("bcc-device-id", id); }
    return id;
  } catch { return c.newId(); }
}

export function deviceName(what = "NAS-Website"): string {
  const ua = navigator.userAgent;
  const browser = /Edg\//.test(ua) ? "Edge" : /Firefox\//.test(ua) ? "Firefox" : /Chrome\//.test(ua) ? "Chrome" : /Safari\//.test(ua) ? "Safari" : "Browser";
  const os = /Windows/.test(ua) ? "Windows" : /Android/.test(ua) ? "Android" : /iPhone|iPad/.test(ua) ? "iOS" : /Mac OS/.test(ua) ? "macOS" : /Linux/.test(ua) ? "Linux" : "";
  return `${browser}${os ? " auf " + os : ""} (${what})`;
}

export type KeyState = "ready" | "locked";

/** A new recovery code (24 characters) and the master key sealed under it. */
async function recoveryFor(mk: c.Bytes): Promise<{ code: string; mk_rc: string; kdf: string }> {
  const code = Array.from(c.random(24), (b) => "0123456789ABCDEFGHJKMNPQRSTVWXYZ"[b & 31]).join("");
  const salt = c.random(16);
  const kdf = JSON.stringify({ v: 1, rc: { salt: c.b64(salt), rounds: 100_000 } });
  return { code, mk_rc: await c.seal(await c.pbkdf2(code, salt, 100_000), mk, "mk"), kdf };
}

/** Recovery code -> its key, with the salt and rounds from [kdf]. */
function codeKey(code: string, kdf: string): Promise<c.Bytes> {
  const rc = JSON.parse(kdf).rc as { salt: string; rounds: number };
  return c.pbkdf2(code, c.unb64(rc.salt), rc.rounds);
}

export class Keys {
  priv: CryptoKey | null = null;
  spaces = new Map<string, SpaceKey>();
  /** Shared albums I am in (server list, also when the key could not be opened): owner and members. */
  albumSpaces = new Map<string, { owner: string; members: string[] }>();
  /** true after the first space list came from the server (before that nothing may be pruned). */
  spacesLoaded = false;
  /** When the request behind [albumSpaces] started (performance.now()); 0 = not loaded. */
  albumsAt = 0;
  /** Set when this browser created the key just now: the recovery code to show once. */
  newCode: string | null = null;
  private keys: KeysRow | null = null;

  /** `what` = how this app is called in the list of devices. */
  constructor(readonly me: string, private what?: string) {}

  private device(pub?: string) { return { id: deviceId(), name: deviceName(this.what), ...(pub ? { pub } : {}) }; }
  private slot() { return `mk:${this.me}`; }

  /** `canCreate` = this browser can show encrypted files; only then may it make the very first key (and show its code). */
  async load(canCreate = true): Promise<KeyState> {
    const me = await get<{ keys: KeysRow | null; devices: { id: string }[] }>("/api/keys/me");
    this.keys = me.keys;
    if (!me.keys) {
      if (!canCreate) return "locked";
      const mk = c.newKey();
      const kp = await c.newKeyPair();
      const pkcs8 = new Uint8Array(await crypto.subtle.exportKey("pkcs8", kp.priv));
      const pub = c.b64(kp.pubRaw);
      const { code, mk_rc, kdf } = await recoveryFor(mk);
      const row: KeysRow = { pub, priv: await c.seal(mk, pkcs8, "priv"), mk_rc, kdf };
      try {
        await request("PUT", "/api/keys", { ...row, device: this.device() });
      } catch (e) {
        if (e instanceof ApiError && e.status === 409) return this.load(canCreate);
        throw e;
      }
      this.keys = row;
      this.newCode = code;
      await this.ready(mk);
      return "ready";
    }
    const mk = await idbGet<CryptoKey>(this.slot());
    if (mk && (await this.unlock(mk))) {
      if (!me.devices.some((d) => d.id === deviceId())) {
        await request("PUT", "/api/keys", { pub: me.keys.pub, priv: me.keys.priv, device: this.device() });
      }
      await this.syncSpaces();
      return "ready";
    }
    if (mk) await idbDel(this.slot());       // the key was replaced: pair again
    return "locked";
  }

  private async unlock(mk: c.AesKey): Promise<boolean> {
    if (!this.keys) return false;
    try {
      this.priv = await c.privateFromPkcs8(await c.open(mk, this.keys.priv, "priv"));
      return true;
    } catch { return false; }
  }

  private async ready(raw: c.Bytes) {
    const mk = await c.lockedAes(raw);
    raw.fill(0);
    if (!(await this.unlock(mk))) throw new ApiError(0, "Der Schlüssel passt nicht.");
    await idbPut(this.slot(), mk);
    await this.syncSpaces();
  }

  // ------------------------------------------------------------ pairing (this browser is the new device)
  private pairPriv: CryptoKey | null = null;

  /** Returns the short code; shown as QR "bccpair:<code>" for the BCC app. */
  async startPairing(): Promise<string> {
    const kp = await c.newKeyPair();
    this.pairPriv = kp.priv;
    return (await post<{ code: string }>("/api/keys/pair", { device: this.device(c.b64(kp.pubRaw)) })).code;
  }

  /** true once a paired device approved; then the key is ready here. */
  async pollPairing(code: string): Promise<boolean> {
    const r = await get<{ waiting?: boolean; wrap?: string }>(`/api/keys/pair/${code}/result`, { background: true });
    if (r.waiting || !r.wrap) return false;
    if (!this.pairPriv) throw new ApiError(0, "Kopplung abgebrochen – bitte neu starten.");
    const mk = await c.eciesUnwrap(this.pairPriv, r.wrap, c.INFO_PAIR, `pair:${code}`);
    this.pairPriv = null;
    await this.ready(mk);
    return true;
  }

  /** The person has a key (made by the first app or the website). */
  get exists() { return !!this.keys; }
  get hasRecovery() { return !!this.keys?.mk_rc; }

  /**
   * New master key and recovery code for the same key pair, made on a device that can still open the key. The private
   * key is sealed again; the old code and devices that only know the old master key stop working (they pair again or
   * use the new code). Returns the new code - show it once.
   */
  async rekey(): Promise<string> {
    const old = await idbGet<CryptoKey>(this.slot());
    if (!this.keys || !old || !this.priv) throw new ApiError(0, "Der BCC-Schlüssel ist in diesem Browser gesperrt.");
    const pkcs8 = await c.open(old, this.keys.priv, "priv");
    const ch = await post<{ id: string; eph: string }>("/api/keys/rekey/challenge", {});
    const proof = await c.rekeyProof(this.priv, c.unb64(ch.eph), ch.id);
    const mk = c.newKey();
    const { code, mk_rc, kdf } = await recoveryFor(mk);
    const priv = await c.seal(mk, pkcs8, "priv");
    pkcs8.fill(0);
    await post("/api/keys/rekey", { id: ch.id, proof, priv, mk_rc, kdf });
    this.keys = { ...this.keys, priv, mk_rc, kdf };
    await this.ready(mk);
    return code;
  }

  /** pbkdf2(code, kdf.rc.salt, kdf.rc.rounds), checked against mk_rc (a wrong code fails here, not later). */
  async recoveryKey(input: string): Promise<{ rcKey: c.Bytes; mk: c.Bytes }> {
    const code = c.normalizeCode(input);
    if (!this.keys || !c.validCode(code) || !this.keys.mk_rc || !this.keys.kdf) throw new ApiError(0, "Code ungültig.");
    const rcKey = await codeKey(code, this.keys.kdf);
    try { return { rcKey, mk: await c.open(rcKey, this.keys.mk_rc, "mk") }; }
    catch { throw new ApiError(0, "Code falsch."); }
  }

  /** The key of an older recovery code. Nothing here can check it any more; what it opens tells (locked folder). */
  async olderCodeKey(input: string, kdf: string): Promise<c.Bytes> {
    const code = c.normalizeCode(input);
    if (!c.validCode(code)) throw new ApiError(0, "Code ungültig.");
    return codeKey(code, kdf);
  }

  async unlockWithCode(input: string) {
    const { mk } = await this.recoveryKey(input);
    if (!this.keys) throw new ApiError(0, "Code ungültig.");
    await this.ready(mk);
    await request("PUT", "/api/keys", { pub: this.keys.pub, priv: this.keys.priv, device: this.device() });
  }

  /** Logout: the key stays only if the person wants this browser remembered (default: forget). */
  async forget() { await idbDel(this.slot()); this.priv = null; this.spaces.clear(); }

  // ------------------------------------------------------------ spaces
  async syncSpaces() {
    const priv = this.priv;
    const pubRaw = this.keys ? c.unb64(this.keys.pub) : null;
    if (!priv || !pubRaw) return;
    const t0 = performance.now();
    let r = await get<SpacesOut>("/api/store/spaces?v=2");
    if (r.creatable.length) {
      for (const sid of r.creatable) {
        const kp = await c.newKeyPair();
        const sk = await SpaceKey.from(sid, kp.d);
        try {
          await post("/api/store/spaces", { id: sid, pub: c.b64(kp.pubRaw), wrap: await c.eciesWrap(pubRaw, sk.d, c.INFO_SPACE, `space:${sid}`) });
        } catch (e) { if (!(e instanceof ApiError && e.status === 409)) throw e; }
      }
      r = await get<SpacesOut>("/api/store/spaces?v=2");
    }
    this.spaces.clear();
    this.albumSpaces = new Map(r.spaces.filter((s) => s.id.startsWith("album:")).map((s) => [s.id, { owner: s.owner ?? "", members: s.members }]));
    this.spacesLoaded = true;
    this.albumsAt = t0;
    for (const s of r.spaces) {
      let sk: SpaceKey;
      try { sk = await SpaceKey.unwrap(s.id, s.wrap, priv); } catch { continue; }
      if (c.b64(c.publicFromScalar(sk.d)) !== s.pub) continue;      // does not belong to this space
      this.spaces.set(s.id, sk);
      if (s.id === "family") {
        for (const p of s.missing) {
          if (!p.pub || !this.trusted(p.name, p.pub)) continue;
          try {
            await post("/api/store/spaces/family/grant", { member: p.name, wrap: await c.eciesWrap(c.unb64(p.pub), sk.d, c.INFO_SPACE, "space:family") });
          } catch { /* next time */ }
        }
      }
    }
  }

  /** Remembers each person's public key the first time; a later different key is not trusted automatically. */
  trusted(name: string, pub: string): boolean {
    try {
      const known = JSON.parse(localStorage.getItem(`bcc-known-pubs:${this.me}`) ?? "{}") as Record<string, string>;
      if (known[name]) return known[name] === pub;
      known[name] = pub;
      localStorage.setItem(`bcc-known-pubs:${this.me}`, JSON.stringify(known));
      return true;
    } catch { return false; }
  }

  own() { return this.spaces.get(`own:${this.me}`); }
  /** My public key (raw), to wrap a new space key for myself. */
  get pubRaw(): c.Bytes | null { return this.keys ? c.unb64(this.keys.pub) : null; }
}
