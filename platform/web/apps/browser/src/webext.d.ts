/** The part of the WebExtension API this extension uses (same names in Firefox and Chromium, promises in both). */
interface WxEvent<F extends (...a: never[]) => unknown> { addListener(f: F): void }
interface WxBookmark { id: string; parentId?: string; index?: number; title: string; url?: string; type?: "bookmark" | "folder" | "separator"; folderType?: string; syncing?: boolean; children?: WxBookmark[] }
interface WxHistoryItem { id: string; url?: string; title?: string; lastVisitTime?: number }
interface WxTab { id?: number; windowId: number; index: number; url?: string; pendingUrl?: string; title?: string; incognito: boolean; active: boolean; pinned: boolean }
interface WebExt {
  runtime: {
    getURL(p: string): string; getManifest(): { version: string; update_url?: string };
    /** Chromium only, about once in five hours. */
    requestUpdateCheck?(): Promise<{ status: string; version?: string }>;
    getPlatformInfo(): Promise<{ os: string }>;
    sendMessage(m: unknown): Promise<unknown>; openOptionsPage(): Promise<void>;
    onMessage: WxEvent<(m: never, sender: unknown, reply: (r: unknown) => void) => boolean | void>;
    onInstalled: WxEvent<(d: { reason: string }) => void>; onStartup: WxEvent<() => void>;
  };
  storage: {
    local: { get(k: string | string[]): Promise<Record<string, unknown>>; set(v: Record<string, unknown>): Promise<void>; remove(k: string | string[]): Promise<void> };
    /** Empty after every start of the browser. */
    session: { get(k: string | string[]): Promise<Record<string, unknown>>; set(v: Record<string, unknown>): Promise<void> };
    onChanged: WxEvent<(c: Record<string, unknown>, area: string) => void>;
  };
  alarms: { get(n: string): Promise<unknown>; create(n: string, i: { periodInMinutes?: number; delayInMinutes?: number }): unknown; onAlarm: WxEvent<(a: { name: string }) => void> };
  action: { setBadgeText(d: { text: string }): Promise<void>; setBadgeBackgroundColor(d: { color: string }): Promise<void> };
  /** Without the permission "management" only this one call. */
  management?: { getSelf(): Promise<{ installType: string }> };
  permissions: { request(p: { origins: string[] }): Promise<boolean>; contains(p: { origins: string[] }): Promise<boolean> };
  bookmarks: {
    getTree(): Promise<WxBookmark[]>; get(id: string): Promise<WxBookmark[]>;
    create(b: { parentId?: string; index?: number; title?: string; url?: string; type?: string }): Promise<WxBookmark>;
    update(id: string, c: { title?: string; url?: string }): Promise<WxBookmark>;
    move(id: string, d: { parentId?: string; index?: number }): Promise<WxBookmark>; removeTree(id: string): Promise<void>;
    onCreated: WxEvent<() => void>; onRemoved: WxEvent<() => void>; onChanged: WxEvent<() => void>; onMoved: WxEvent<() => void>;
  };
  history: {
    search(q: { text: string; startTime?: number; maxResults?: number }): Promise<WxHistoryItem[]>;
    addUrl(d: { url: string; title?: string; visitTime?: number }): Promise<void>; deleteUrl(d: { url: string }): Promise<void>;
    onVisitRemoved: WxEvent<(d: { allHistory: boolean; urls?: string[] }) => void>;
  };
  tabs: {
    query(q: object): Promise<WxTab[]>; update(id: number, c: { active: boolean }): Promise<unknown>;
    create(c: { url: string; active?: boolean; /** Firefox: load it when it is looked at */ discarded?: boolean; title?: string }): Promise<WxTab>;
    onUpdated: WxEvent<(id: number, c: { url?: string }, t: WxTab) => void>; onActivated: WxEvent<() => void>;
    onRemoved: WxEvent<(id: number, i: { isWindowClosing: boolean }) => void>;
  };
}
/** Set by the build (build.mjs). */
declare const FIREFOX: boolean;
declare const SERVER: string;
