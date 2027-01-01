/**
 * The key of the locked folder (locked:<person>) in this browser. It is never wrapped with the person key:
 *  - each device has its own P-256 key pair; the server keeps the folder key wrapped for that device (lock_devices)
 *  - here the device's private scalar is sealed with the WebAuthn PRF value (Windows Hello / passkey):
 *    IndexedDB "bcc-locked:<person>" = {deviceId, credId, pub, dSealed}, dSealed = seal(prf, deviceD, "locked-dev")
 *  - the opened folder key lives only in RAM until lock()
 * Kept apart from locked.ts so that file stays pure crypto (tested in Node against the vectors).
 */
import { ApiError, get, post, request } from "@ui/api";
import * as c from "./crypto";
import { SpaceKey } from "./crypto";
import { idbGet, idbPut, idbDel } from "./idb";
import type { Keys } from "./keys";
import { deviceId, deviceName } from "./keys";
import { deviceFingerprint, unwrapForDevice, unwrapRecovery, wrapForDevice, wrapRecovery } from "./locked";
import { NoPrf, createPrfCredential, getPrf, prfSupported } from "./webauthn";

export interface Device { id: string; name: string; pub: string; wrap: string | null; created_at: number }
/** rc_kdf set = the emergency copy still belongs to an older recovery code; empty = nothing in it, may be set up anew. */
interface LockedRow { exists: boolean; pub: string | null; devices: Device[]; rc_wrap: string | null; rc_kdf?: string | null; empty?: boolean }
interface Local { deviceId: string; credId: string; pub: string; dSealed: string }
export type LockedState = "none" | "ready" | "pending" | "unregistered";
export type Copy = "none" | "old" | "ok";
/** What the closed page shows. fingerprint = of this browser's device key, to compare with the approving device. */
export interface Closed { state: LockedState; copy: Copy; empty: boolean; fingerprint: string | null }
const copyOf = (r: LockedRow): Copy => (!r.rc_wrap ? "none" : r.rc_kdf ? "old" : "ok");

/** The server still has an approved slot with another key for this browser's id (409 on POST /locked/devices). */
const STALE = "This browser is still approved with an old key. Remove it on an approved device " +
  "under “Devices with access” and then ask again.";
const asked = (e: unknown) => (e instanceof ApiError && e.status === 409 ? new ApiError(409, STALE) : e);

export class LockedKeys {
  private key: SpaceKey | null = null;
  /** Public key of the open folder: the server takes a photo in only if it was sealed for the folder of today. */
  pub: string | null = null;

  constructor(private keys: Keys) {}

  static supported(): Promise<boolean> { return prfSupported(); }

  private get me() { return this.keys.me; }
  get space() { return `locked:${this.me}`; }
  private slot() { return `bcc-locked:${this.me}`; }
  /** A new device record waits here until the server took it; the record in slot() is only replaced after that. */
  private staged() { return `bcc-locked-new:${this.me}`; }
  private info() { return get<LockedRow>("/api/store/locked"); }

  /** This browser's record that the server knows; a staged one whose request went through (page closed before the
   *  final write) is taken over here. */
  private async local(devices: Device[]): Promise<Local | undefined> {
    const known = (l?: Local) => !!l && devices.some((x) => x.id === l.deviceId && x.pub === l.pub);
    const l = await idbGet<Local>(this.slot());
    if (known(l)) return l;
    const n = await idbGet<Local>(this.staged());
    if (n && known(n)) { await this.commit(n); return n; }
    return l;
  }
  private async commit(l: Local) { await idbPut(this.slot(), l); await idbDel(this.staged()); }

  /** The open folder key (null = locked). */
  get open(): SpaceKey | null { return this.key; }

  async look(): Promise<Closed> {
    const r = await this.info();
    const l = r.exists ? await this.local(r.devices) : undefined;
    const d = l && r.devices.find((x) => x.id === l.deviceId && x.pub === l.pub);
    return {
      state: !r.exists ? "none" : !d ? "unregistered" : d.wrap ? "ready" : "pending", copy: copyOf(r), empty: !!r.empty,
      fingerprint: l ? await deviceFingerprint(l.pub).catch(() => null) : null,
    };
  }

  /** New device key for this browser, sealed with a new Windows Hello / passkey credential (asks the person). */
  private async newDevice(): Promise<{ local: Local; pubRaw: c.Bytes }> {
    if (!(await LockedKeys.supported())) throw new NoPrf();
    const { credId, prf } = await createPrfCredential(this.me);
    const kp = await c.newKeyPair();
    const local: Local = { deviceId: deviceId(), credId, pub: c.b64(kp.pubRaw), dSealed: await c.seal(prf, kp.d, "locked-dev") };
    prf.fill(0); kp.d.fill(0);
    return { local, pubRaw: kp.pubRaw };
  }

  private check(d: c.Bytes, pub: string | null) {
    if (!pub || c.b64(c.publicFromScalar(d)) !== pub) { d.fill(0); throw new ApiError(0, "The key does not fit the locked folder."); }
  }
  private async use(d: c.Bytes, pub: string | null): Promise<SpaceKey> {
    this.check(d, pub);
    this.key = await SpaceKey.from(this.space, d);
    this.pub = pub;
    return this.key;
  }

  /** First device: creates the folder. WebAuthn comes first, so a browser without PRF creates nothing.
   *  [anew] = instead of the one that no device can open any more (the server allows it only while that one is empty). */
  async setup(anew = false): Promise<SpaceKey> {
    const { local, pubRaw } = await this.newDevice();
    const room = await c.newKeyPair();
    const wrap = await wrapForDevice(this.me, local.deviceId, pubRaw, room.d);
    await idbPut(this.staged(), local);        // staged: kept if the page dies right after the POST, never over slot()
    try {
      await post("/api/store/locked", { pub: c.b64(room.pubRaw), device: { id: local.deviceId, name: deviceName(), pub: local.pub, wrap },
        ...(anew ? { replace: true } : {}) });
    } catch (e) {
      room.d.fill(0);
      await idbDel(this.staged());             // the existing record (another tab may have just made the folder) stays
      if (!anew && e instanceof ApiError && e.status === 409) throw new ApiError(409, "The locked folder already exists. Please reload.");
      throw e;
    }
    await this.commit(local);
    return this.use(room.d, c.b64(room.pubRaw));
  }

  /** Another browser: asks for access; an unlocked device approves it ("Freigeben"). */
  async register(): Promise<void> {
    const { local } = await this.newDevice();
    await idbPut(this.staged(), local);
    try { await post("/api/store/locked/devices", { id: local.deviceId, name: deviceName(), pub: local.pub }); }
    catch (e) { await idbDel(this.staged()); throw asked(e); }
    await this.commit(local);
  }

  /** Windows Hello / passkey -> device key -> folder key (kept in RAM only). */
  async unlock(): Promise<SpaceKey> {
    const r = await this.info();
    const l = await this.local(r.devices);
    const dev = l && r.devices.find((x) => x.id === l.deviceId && x.pub === l.pub);
    if (!l || !dev) throw new ApiError(0, "This browser is not signed up for the locked folder.");
    if (!dev.wrap) throw new ApiError(0, "This browser is still waiting for approval.");
    const prf = await getPrf(l.credId);
    let devD: c.Bytes;
    try { devD = await c.open(prf, l.dSealed, "locked-dev"); }
    catch { throw new ApiError(0, "Windows Hello does not match this browser. Please sign in again."); }
    finally { prf.fill(0); }
    const priv = await c.privateFromScalar(devD);
    devD.fill(0);
    let d: c.Bytes;
    try { d = await unwrapForDevice(this.me, l.deviceId, priv, dev.wrap); }
    catch { throw new ApiError(0, "The key of this browser does not match. Please sign in again."); }
    return this.use(d, r.pub);
  }

  /** Forget the folder key (the store drops the decrypted nodes itself). */
  lock() {
    const k = this.key;
    this.key = null; this.pub = null;
    if (k) for (const b of [k.d, k.kw, k.nk, k.fpKey]) b.fill(0);
  }

  async devices(): Promise<Device[]> { return (await this.info()).devices; }
  /** Devices and whether a recovery copy exists (for the "last device" rule). */
  async overview(): Promise<{ devices: Device[]; hasRecovery: boolean }> {
    const r = await this.info();
    return { devices: r.devices, hasRecovery: !!r.rc_wrap };
  }
  async pending(): Promise<Device[]> { return (await this.devices()).filter((d) => !d.wrap); }
  get thisDevice() { return deviceId(); }

  private need(): SpaceKey {
    if (!this.key) throw new ApiError(0, "Please open the locked folder first.");
    return this.key;
  }

  /** Hands the folder key to a waiting device (needs the folder open here). [pub] = the key whose fingerprint the person
   *  compared; when the server now has another one, nothing is handed over. */
  async approve(id: string, pub: string) {
    const k = this.need();
    const dev = (await this.devices()).find((d) => d.id === id);
    if (!dev) throw new ApiError(404, "This device no longer exists.");
    if (dev.pub !== pub) throw new ApiError(409, "The key of this device has changed. Please compare the check code again.");
    await post(`/api/store/locked/devices/${encodeURIComponent(id)}/grant`, { wrap: await wrapForDevice(this.me, id, c.unb64(dev.pub), k.d) });
  }

  async remove(id: string) {
    await request("DELETE", `/api/store/locked/devices/${encodeURIComponent(id)}`);
    if (id === deviceId()) { await idbDel(this.slot()); this.lock(); }
  }

  /** Emergency copy with the recovery code (entered once, never stored). */
  async saveRecovery(code: string) {
    const k = this.need();
    const { rcKey, mk } = await this.keys.recoveryKey(code);
    mk.fill(0);
    await request("PUT", "/api/store/locked/recovery", { wrap: await wrapRecovery(this.me, rcKey, k.d) });
    rcKey.fill(0);
  }

  async copy(): Promise<Copy> { return copyOf(await this.info()); }

  /** Opens with the recovery code, then signs this browser in and approves it right away. */
  async unlockWithRecovery(code: string): Promise<SpaceKey> {
    const r = await this.info();
    if (!r.rc_wrap) throw new ApiError(0, "There is no emergency copy of the locked folder.");
    let rcKey: c.Bytes;
    if (r.rc_kdf) rcKey = await this.keys.olderCodeKey(code, r.rc_kdf);
    else {
      const k = await this.keys.recoveryKey(code);
      k.mk.fill(0);
      rcKey = k.rcKey;
    }
    let d: c.Bytes;
    try { d = await unwrapRecovery(this.me, rcKey, r.rc_wrap); }
    catch { throw new ApiError(0, r.rc_kdf ? "This code does not fit. The folder still opens with the code that was valid before your new one."
      : "The code is right, but the emergency copy of the folder was made with an older code."); }
    finally { rcKey.fill(0); }
    this.check(d, r.pub);
    // the key is only kept once this browser is registered and approved; any failure forgets it
    try {
      const { local, pubRaw } = await this.newDevice();
      await idbPut(this.staged(), local);
      let registered = false;
      try {
        try { await post("/api/store/locked/devices", { id: local.deviceId, name: deviceName(), pub: local.pub }); }
        catch (e) { throw asked(e); }
        registered = true;
        await post(`/api/store/locked/devices/${encodeURIComponent(local.deviceId)}/grant`,
          { wrap: await wrapForDevice(this.me, local.deviceId, pubRaw, d) });
      } catch (e) {
        await idbDel(this.staged());
        // no orphan waiting slot: the slot just made goes again (best effort)
        if (registered) await request("DELETE", `/api/store/locked/devices/${encodeURIComponent(local.deviceId)}`).catch(() => undefined);
        throw e;
      }
      await this.commit(local);
    } catch (e) { d.fill(0); throw e; }
    return this.use(d, r.pub);
  }
}
