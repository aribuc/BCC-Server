/**
 * "Erinnerungen auf diesem Gerät": signs this browser up with the push service of its maker (Apple, Mozilla, Google, Microsoft) and
 * tells our server where to send to. The reminders are sealed for a key pair that exists only here. What is needed to open them lies in
 * IndexedDB, where the worker (e2e-sw.js, event "push") finds it although no page is open.
 */
import { ApiError, get, post, request } from "@ui/api";
import { isApp, isApple, isIpad } from "@ui/app";
import * as c from "../e2e/crypto";
import { idbGet, idbPut } from "../e2e/idb";
import { deviceName } from "../e2e/keys";
import { RINGING, silence } from "../e2e/session";
import { sealCard, sealRing } from "./remind";
import { deviceZone, local } from "./time";

/** The person who is signed in, with their key pair. */
export interface Who { me: string; priv: CryptoKey; pub: c.Bytes }
/** What stays on this device while its reminders are on. */
interface Own {
  id: string; user: string; name: string;
  /** public key of the server the browser signed up with */
  server: string;
  /** Key pair of this device. The private one cannot be read by scripts; only if the worker cannot use such a key (Safari may fail to
   *  hand one to a worker) its parts are kept instead. */
  key: CryptoKey | JsonWebKey; pub: string;
  /** see remind.ts, and what it was made from */
  card: string; of: string;
}

/** on / off = possible; denied = refused in the settings; home = iPad, iPhone: only from the home screen; old = update first; no = not in this browser */
export type Way = "on" | "off" | "denied" | "home" | "old" | "no";
const able = () => "PushManager" in window && "Notification" in window && !!navigator.serviceWorker;
/** "Dieses iPad klingelt", "Hat das iPad Internet?" */
export const device = () => (isIpad() ? "iPad" : isApple() ? "iPhone" : "Gerät");

export async function way(me: string): Promise<Way> {
  if (isApple() && !isApp()) return "home";
  if (!able()) return isApple() ? "old" : "no";
  if (Notification.permission === "denied") return "denied";
  return Notification.permission === "granted" && (await idbGet<Own>(RINGING))?.user === me ? "on" : "off";
}

async function toWorker(message: object, wait = 5000): Promise<unknown> {
  const worker = (await navigator.serviceWorker.ready).active;
  return new Promise((ok) => {
    const ch = new MessageChannel(), t = setTimeout(() => ok(undefined), wait);
    ch.port1.onmessage = (m) => { clearTimeout(t); ok(m.data); };
    worker?.postMessage(message, [ch.port2]);
  });
}
/** Can the worker open what is sealed for this device? undefined = it does not say. */
const opens = async (own: Own) => (await toWorker({ type: "bcc-push-try", id: "try", box: await sealRing(c.unb64(own.pub), own.id, "try", "{}") })) as boolean | undefined;

async function withKey(own: Omit<Own, "key" | "pub">, readable: boolean): Promise<Own> {
  const kp = await crypto.subtle.generateKey({ name: "ECDH", namedCurve: "P-256" }, readable, ["deriveBits"]);
  return { ...own, pub: c.b64(new Uint8Array(await crypto.subtle.exportKey("raw", kp.publicKey))),
    key: readable ? await crypto.subtle.exportKey("jwk", kp.privateKey) : kp.privateKey };
}
/** A key pair for this device that the worker can use, with a card about it for the person's other devices. */
async function make(who: Who, hidden: string[], server: string, id: string): Promise<Own> {
  const start = { id, user: who.me, server, name: isIpad() ? "iPad" : isApple() ? "iPhone" : deviceName().replace(/ \(.*/, ""), card: "", of: "" };
  let own = await withKey(start, false), ok: boolean | undefined;
  try { await idbPut(RINGING, own); ok = await opens(own); } catch { ok = false; }                // a key that cannot be stored at all
  if (ok === false) { own = await withKey(start, true); await idbPut(RINGING, own); ok = await opens(own); }
  if (!ok) throw new Error("Bitte lade die Seite neu und versuche es noch einmal.");
  return describe(own, who, hidden);
}
/** A new card if something in it changed: the person's key, the time zone, the hidden calendars. */
async function describe(own: Own, who: Who, hidden: string[]): Promise<Own> {
  const zone = deviceZone(), of = JSON.stringify([c.b64(who.pub), own.pub, zone, [...hidden].sort()]);
  if (own.of === of) return own;
  const fresh = { ...own, of, card: await sealCard(who.priv, who.pub, own.id, { pub: own.pub, zone, hidden }) };
  await idbPut(RINGING, fresh);
  return fresh;
}

const signedUp = async () => (await navigator.serviceWorker.ready).pushManager.getSubscription();
/** The browser's address at its push service; a new one if there is none or if it belongs to another server. */
async function address(own: Own): Promise<PushSubscription> {
  const old = await signedUp(), by = old?.options.applicationServerKey;
  if (old && (!by || c.b64(new Uint8Array(by)) === own.server)) return old;
  await old?.unsubscribe();
  const { pushManager } = await navigator.serviceWorker.ready;
  try { return await pushManager.subscribe({ userVisibleOnly: true, applicationServerKey: c.unb64(own.server) }); } catch (e) {
    throw new Error((e as Error).name === "NotAllowedError" ? "Dieser Browser erlaubt der Seite keine Mitteilungen."
      : isApple() ? `Der Mitteilungsdienst von Apple antwortet nicht. Hat das ${device()} Internet?`
        : "Der Mitteilungsdienst dieses Browsers antwortet nicht. Manche Browser haben keinen (z. B. Helium), mit Firefox, Chrome oder Edge geht es.");
  }
}
/** Tells our server where to send to and who may make the lists. It knows then whether this device needs a new one (next sync). */
async function tell(own: Own): Promise<void> {
  const sub = await address(own), k = (n: PushEncryptionKeyName) => c.b64(new Uint8Array(sub.getKey(n)!));
  const { key } = await request<{ key: string }>("PUT", `/api/calendar/push/${own.id}`,
    { name: own.name, endpoint: sub.endpoint, p256dh: k("p256dh"), auth: k("auth"), card: own.card }, { background: true });
  if (key === own.server) return;
  // the server has a new key: only messages for an address made with this one get through now
  const moved = { ...own, server: key };
  await idbPut(RINGING, moved);
  await (await signedUp())?.unsubscribe();
  return tell(moved);
}

/** Call it right in the tap, the browser only asks then. */
export async function switchOn(who: Who, hidden: string[]): Promise<void> {
  const answer = Notification.permission === "granted" ? "granted" : await Notification.requestPermission();
  if (answer !== "granted") throw new Error(answer === "denied" ? "Mitteilungen sind nicht erlaubt." : "Tippe bei der Frage bitte auf „Erlauben“.");
  try { await tell(await make(who, hidden, (await get<{ key: string }>("/api/calendar/push")).key, c.newId())); } catch (e) { await silence(); throw e; }
}
export async function switchOff(): Promise<void> {
  const own = await idbGet<Own>(RINGING);
  // without a connection the server notices it later: the address is gone
  if (own) await request("DELETE", `/api/calendar/push/${own.id}`).catch(() => {});
  await silence();
}

/** After opening the site: does everything still fit (new sign-in, new address, time zone, hidden calendars)? */
export async function check(who: Who, hidden: string[]): Promise<void> {
  const own = await idbGet<Own>(RINGING);
  if (!own) return;
  if (own.user !== who.me) return silence();                                    // somebody else had them on here
  if (!able() || Notification.permission !== "granted") return;                 // goes on as soon as it is allowed again
  await tell((await opens(own)) === false ? await make(who, hidden, own.server, own.id) : await describe(own, who, hidden));
}

/** A reminder to try it out, the real way over the server. The worker tells the page when it has arrived (`bcc-push-shown` with this id). */
export async function probe(who: Who, hidden: string[], id: string): Promise<void> {
  const quarter = 900_000, start = (Math.floor(Date.now() / quarter) + 2) * quarter;
  const plain = JSON.stringify({ v: 1, title: "Probe-Erinnerung", start, end: start + 4 * quarter, allDay: false, loc: "So sehen deine Erinnerungen aus",
    cal: "", ev: "", day: local(start, deviceZone()).day });
  const go = async () => {
    const own = await idbGet<Own>(RINGING);
    if (!own) throw new Error("Schalte die Erinnerungen zuerst ein.");
    await post(`/api/calendar/push/${own.id}/test`, { id, box: await sealRing(c.unb64(own.pub), own.id, id, plain) });
  };
  try { await go(); } catch (e) {
    if (!(e instanceof ApiError && (e.status === 404 || e.status === 410))) throw e;
    // the push service or the server does not know this device any more: sign up again, once
    if (e.status === 410) await (await signedUp())?.unsubscribe();
    await check(who, hidden);
    await go();
  }
}

/** What the server says about this device: "" = fine. */
export async function trouble(): Promise<string> {
  const mine = (await get<{ devices: { here: boolean; error: string }[] }>("/api/calendar/push", { background: true })).devices.find((d) => d.here);
  return mine?.error ?? "";
}
