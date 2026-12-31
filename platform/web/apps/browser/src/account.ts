/** Signing in and getting the person's key into this browser. */
import { b64, publicFromScalar, SpaceKey, unb64 } from "../../nas/src/e2e/crypto";
import { idbDel } from "../../nas/src/e2e/idb";
import { deviceId, deviceName, Keys } from "../../nas/src/e2e/keys";
import * as srp from "../../nas/src/e2e/srp";
import { ApiError, get, post, useServer } from "./api";
import { forgetAll, keepKeys, Sealer } from "./store";
import { drop, load, save, settings, wx } from "./wx";

type Start = { mode: "legacy" } | { mode: "srp"; sid: string; salt: string; iter: number; B: string };

/** What people type ("192.168.…", "nas.…") -> addresses to try. The website of the NAS also answers on port 8443. */
export function servers(input: string): string[] {
  const t = input.trim().replace(/^(?!https?:\/\/)/i, "https://");
  let u: URL;
  try { u = new URL(t); } catch { throw new ApiError(0, "Diese Adresse stimmt nicht."); }
  if (u.protocol !== "https:") throw new ApiError(0, "Die Adresse muss mit https:// anfangen.");
  return u.port ? [u.origin] : [u.origin, `https://${u.hostname}:8443`];
}

/** Must be the first call in the click: browsers only ask for access right after one. */
export const allow = (base: string) => wx.permissions.request({ origins: [`https://${new URL(base).hostname}/*`] });

async function find(list: string[]): Promise<string> {
  let last: unknown;
  for (const b of list) {
    useServer(b);
    try { await get("/api/health"); return b; } catch (e) { last = e; }
  }
  throw last;
}

export async function login(addresses: string[], name: string, pin: string): Promise<void> {
  const old = (await load("login")).login;
  await drop("login");                                   // otherwise the old address and token would be used
  try {
    const base = await find(addresses);
    const st = await post<Start>("/api/auth/srp/start", { name, app: "browser" });
    if (st.mode !== "srp") throw new ApiError(0, "Name oder PIN falsch. Bei einem neuen Konto: Melde dich zuerst einmal auf der NAS-Website an.");
    const p = await srp.proof(name.trim().toLowerCase(), pin, unb64(st.salt), st.iter, srp.fromB64(st.B));
    const r = await post<{ user: string; token: string; M2: string }>("/api/auth/srp/finish", { sid: st.sid, A: srp.toB64(p.A), M1: b64(p.m1), device: deviceId() });
    if (!(await srp.checkM2(p, r.M2))) throw new ApiError(0, "Der Server konnte sich nicht ausweisen. Die Anmeldung wurde abgebrochen.");
    if (old && old.user !== r.user) { await drop("feed", "bookmarks", "roots", "tabs", "sentTabs", "visits"); await forgetAll(); await idbDel(`mk:${old.user}`); }
    const s = await settings();
    await save({ login: { base, token: r.token, user: r.user, device: deviceId() }, status: {}, settings: { ...s, name: s.name || thisBrowser() } });
  } catch (e) {
    if (old) await save({ login: old });
    throw e;
  }
}

/** "Helium auf Linux": Chromium relatives tell their name only here. */
function thisBrowser(): string {
  const plain = deviceName("").replace(/ \(\)$/, "");
  const brands = (navigator as unknown as { userAgentData?: { brands: { brand: string }[] } }).userAgentData?.brands ?? [];
  const own = brands.map((b) => b.brand).find((b) => !/chrom|not.?a|brand/i.test(b));
  return own ? plain.replace(/^\S+/, own.replace(/^Microsoft /, "")) : plain;
}

/** The own space only: this session may not see any other one. */
class OwnKey extends Keys {
  constructor(me: string) { super(me, "Browser-Sync"); }
  override async syncSpaces() {
    if (!this.priv) return;
    const k = await get<{ pub: string; wrap: string }>("/api/browser/key");
    const own = await SpaceKey.unwrap(`own:${this.me}`, k.wrap, this.priv);
    if (b64(publicFromScalar(own.d)) !== k.pub) throw new ApiError(0, "Der Schlüssel passt nicht.");
    await keepKeys(own.d);
    await idbDel(`mk:${this.me}`);                       // the master key opens all files: not needed here any more
  }
}

/** null = ready, otherwise the key has to come from another device first. */
export async function openKey(user: string): Promise<OwnKey | null> {
  if (await Sealer.load()) return null;
  const k = new OwnKey(user);
  if ((await k.load(false)) === "ready") return null;
  if (!k.exists) throw new ApiError(0, "Für dein Konto gibt es noch keinen BCC-Schlüssel. Öffne zuerst einmal die BCC-App oder „Meine Dateien“ auf der NAS-Website.");
  return k;
}
export type { OwnKey };
