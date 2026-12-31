/** Browser API and the extension's own small storage. */
import type { State } from "./bookmarks";
import type { Own, Start } from "./tabs";
import type { Update } from "./update";

const g = globalThis as unknown as { browser?: WebExt; chrome: WebExt };
export const wx: WebExt = g.browser ?? g.chrome;

export interface Login { base: string; token: string; user: string; device: string }
export interface Settings { bookmarks: boolean; history: boolean; tabs: boolean; /** open the tabs of the other devices at the start */ open: boolean; name: string }
/** o = when somebody went to this address (missing: sent by version 1.0). */
export interface OpenTab { u: string; t: string; o?: number }
/** a = number of the tab in front. */
export interface DeviceTabs { n: string; at: number; tabs: OpenTab[]; a?: number }
/** marks = bookmarks in sync. need: "login" = sign in again, "wiped" = the data on the server was deleted, "hold" = many bookmarks are missing here. */
export interface Status { last?: number; marks?: number; error?: string; need?: "login" | "wiped" | "hold"; held?: number }
export interface Stored {
  login?: Login;
  settings?: Settings;
  /** Position in the server's feed. all (with seq 0) = also deleted records, because a kind was switched on again. */
  feed?: { epoch: string; seq: number; all?: boolean };
  bookmarks?: State;
  /** Folders that stand for roots this browser does not have. */
  roots?: Record<string, string>;
  /** Open tabs of the other devices by device id. */
  tabs?: Record<string, DeviceTabs>;
  sentTabs?: { sum: string; at: number };
  /** Tabs of this browser (tabs.ts). */
  own?: Own;
  /** The browser was started, the tabs of the other devices are still to be opened. since = last change made here before. */
  start?: Start & { since: number };
  /** Visits before this moment are on the server. */
  visits?: number;
  status?: Status;
  update?: Update;
  /** An old copy of this extension (loaded by hand) is still installed here. */
  old?: boolean;
}

export async function load<K extends keyof Stored>(...keys: K[]): Promise<Pick<Stored, K>> { return await wx.storage.local.get(keys) as Pick<Stored, K>; }
export const save = (v: Partial<Stored>) => wx.storage.local.set(v as Record<string, unknown>);
export const drop = (...keys: (keyof Stored)[]) => wx.storage.local.remove(keys);

export const DEFAULTS: Settings = { bookmarks: true, history: true, tabs: true, open: true, name: "" };
export const settings = async (): Promise<Settings> => ({ ...DEFAULTS, ...(await load("settings")).settings });
export const webAddress = (u?: string): u is string => !!u && /^https?:\/\//i.test(u) && u.length <= 4000;

/** What the pages ask the background to do. */
export type Ask = { do: "sync" } | { do: "settings"; settings: Settings } | { do: "hold"; remove: boolean } | { do: "restart" } | { do: "logout" } | { do: "wipe" };
export async function ask(m: Ask): Promise<void> {
  const r = await wx.runtime.sendMessage(m) as { error?: string } | undefined;
  if (r?.error) throw new Error(r.error);
}
