/**
 * New versions of this extension. The browser fetches and installs them by itself: the publishing tool on the server
 * writes the address for that into the manifest. This part only looks more often than the browser does (every few hours),
 * tells the person how things are, and helps copies that cannot update themselves.
 */
import { load, save, wx } from "./wx";
import type { Login } from "./wx";

const LOOK = 3_600_000;
const LATE = 86_400_000;

/** v = newest version on the server, since = when it was first seen as newer, file = the package for Android. */
export interface Update { at: number; v?: string; since?: number; file?: string }

/** 1.10 is newer than 1.9. */
export function newer(a: string, b: string): boolean {
  const x = a.split(".").map(Number), y = b.split(".").map(Number);
  for (let i = 0; i < Math.max(x.length, y.length); i++) if ((x[i] ?? 0) !== (y[i] ?? 0)) return (x[i] ?? 0) > (y[i] ?? 0);
  return false;
}

/** The start page of the server the person signed in to: versions and the guide are there. */
export function home(login: Login | undefined, from = wx.runtime.getManifest().update_url): string | null {
  if (!login) return null;
  const { hostname } = new URL(login.base);
  try { const u = new URL(from!); if (u.hostname === hostname) return u.origin; } catch { /* loaded by hand */ }
  return `https://${hostname}`;
}

/** What the server says -> what is remembered. */
export function noted(old: Update | undefined, m: { version?: unknown; crx?: unknown } | null, mine: string, now: number): Update {
  if (typeof m?.version !== "string" || !/^\d+(\.\d+){0,3}$/.test(m.version)) return { ...old, at: now };
  if (!newer(m.version, mine)) return { at: now, v: m.version };
  const file = typeof m.crx === "string" && /^\/apps\/[\w./-]+\.crx$/.test(m.crx) ? { file: m.crx } : {};
  return { at: now, v: m.version, since: old?.v === m.version && old.since ? old.since : now, ...file };
}

/** none = nothing newer, soon = the browser does it, help = it needs the person. */
export function state(u: Update | undefined, mine: string, byHand: boolean, now: number): "none" | "soon" | "help" {
  if (!u?.v || !newer(u.v, mine)) return "none";
  return byHand || now - (u.since ?? now) > LATE ? "help" : "soon";
}

/** Together with a sync, at most once an hour. */
export async function lookForUpdate(): Promise<void> {
  const { login, update } = await load("login", "update"), now = Date.now(), from = home(login);
  if (!from || (update && now - update.at < LOOK && now >= update.at)) return;
  let r: Response;
  try {
    r = await fetch(`${from}/updates/apps/browser-sync-${FIREFOX ? "firefox" : "browser"}.json`,
      { cache: "no-store", credentials: "omit", redirect: "error", signal: AbortSignal.timeout(15_000) });
  } catch { return; }                                     // server off or away from home: again with the next sync
  const next = noted(update, r.ok ? await r.json().catch(() => null) : null, wx.runtime.getManifest().version, now);
  await save({ update: next });
  if (next.since) try { await wx.runtime.requestUpdateCheck?.(); } catch { /* not in Firefox */ }      // now instead of in a few hours
}

/** byHand = the browser never updates this copy. */
export async function thisCopy(): Promise<{ byHand: boolean; android: boolean }> {
  const [self, p] = await Promise.all([wx.management?.getSelf().catch(() => null), wx.runtime.getPlatformInfo().catch(() => null)]);
  return { byHand: self?.installType === "development", android: p?.os === "android" };
}
