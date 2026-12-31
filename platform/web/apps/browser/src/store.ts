/** IndexedDB of the extension: the two keys (scripts cannot read them back) and the common history. */
import { b64, fromUtf8, hkdf, lockedAes, open, seal, utf8 } from "../../nas/src/e2e/crypto";
import type { Bytes } from "../../nas/src/e2e/crypto";

/** v = last visit on any device, m = visits up to here are no news for the server, gone = deleted here, still to be told. */
export interface Visit { id: string; u: string; t: string; v: number; m: number; gone?: 1 }

let dbp: Promise<IDBDatabase> | null = null;
function db(): Promise<IDBDatabase> {
  dbp ??= new Promise((resolve, reject) => {
    const r = indexedDB.open("bcc-browser", 1);
    r.onupgradeneeded = () => {
      r.result.createObjectStore("keys");
      const h = r.result.createObjectStore("history", { keyPath: "id" });
      h.createIndex("v", "v");
      h.createIndex("gone", "gone");
    };
    r.onsuccess = () => { r.result.onversionchange = () => { r.result.close(); dbp = null; }; resolve(r.result); };
    r.onerror = () => { dbp = null; reject(r.error); };
  });
  return dbp;
}
async function tx<T>(store: string, mode: IDBTransactionMode, fn: (s: IDBObjectStore) => IDBRequest<T> | void): Promise<T> {
  const d = await db();
  return new Promise((resolve, reject) => {
    const t = d.transaction(store, mode), r = fn(t.objectStore(store));
    t.oncomplete = () => resolve((r ? r.result : undefined) as T);
    t.onerror = t.onabort = () => reject(t.error);
  });
}

// ------------------------------------------------------------------ keys
/** Both keys come from the person's own space key: every device of the person gets the same ones, the server none. */
export async function keepKeys(own: Bytes) {
  const rec = await lockedAes(await hkdf(own, "bcc-browser-v1"));
  const raw = await hkdf(own, "bcc-browser-id-v1");
  const id = await crypto.subtle.importKey("raw", raw.slice().buffer as ArrayBuffer, { name: "HMAC", hash: "SHA-256" }, false, ["sign"]);
  await tx("keys", "readwrite", (s) => { s.put(rec, "rec"); s.put(id, "id"); });
}
export class Sealer {
  private constructor(private rec: CryptoKey, private id: CryptoKey) {}
  static async load(): Promise<Sealer | null> {
    const [rec, id] = [await tx<CryptoKey | undefined>("keys", "readonly", (s) => s.get("rec")), await tx<CryptoKey | undefined>("keys", "readonly", (s) => s.get("id"))];
    return rec && id ? new Sealer(rec, id) : null;
  }
  /** Filled up with spaces, so that the length says little about the address. */
  seal(id: string, value: unknown): Promise<string> {
    const s = JSON.stringify(value), n = utf8(s).length, step = id[0] === "t" ? 4096 : 256;
    return seal(this.rec, utf8(s + " ".repeat((step - n % step) % step)), `browser:${id}`);
  }
  async open<T>(id: string, blob: string): Promise<T> { return JSON.parse(fromUtf8(await open(this.rec, blob, `browser:${id}`))) as T; }
  /** The same address gets the same id on every device. */
  async visitId(url: string): Promise<string> { return "h:" + b64(new Uint8Array(await crypto.subtle.sign("HMAC", this.id, utf8(url).slice().buffer as ArrayBuffer))); }
}

// ------------------------------------------------------------------ history
export const visits = {
  get: (id: string) => tx<Visit | undefined>("history", "readonly", (s) => s.get(id)),
  put: (list: Visit[]) => tx<void>("history", "readwrite", (s) => { for (const v of list) s.put(v); }),
  del: (ids: string[]) => tx<void>("history", "readwrite", (s) => { for (const i of ids) s.delete(i); }),
  gone: () => tx<Visit[]>("history", "readonly", (s) => s.index("gone").getAll(1)),
  async many(ids: string[]): Promise<Map<string, Visit>> {
    const d = await db();
    return new Promise((resolve, reject) => {
      const t = d.transaction("history", "readonly"), out = new Map<string, Visit>();
      for (const i of ids) { const r = t.objectStore("history").get(i); r.onsuccess = () => { if (r.result) out.set(i, r.result as Visit); }; }
      t.oncomplete = () => resolve(out);
      t.onerror = () => reject(t.error);
    });
  },
  async prune(before: number) {
    const old = await tx<IDBValidKey[]>("history", "readonly", (s) => s.index("v").getAllKeys(IDBKeyRange.upperBound(before)));
    if (old.length) await visits.del(old as string[]);
  },
  /** Newest first; every word must be in the title or address. */
  async search(text: string, limit: number): Promise<Visit[]> {
    const words = text.toLowerCase().split(/\s+/).filter(Boolean);
    const d = await db();
    return new Promise((resolve, reject) => {
      const out: Visit[] = [], r = d.transaction("history", "readonly").objectStore("history").index("v").openCursor(null, "prev");
      r.onerror = () => reject(r.error);
      r.onsuccess = () => {
        const cur = r.result;
        if (!cur || out.length >= limit) { resolve(out); return; }
        const v = cur.value as Visit, all = `${v.t} ${v.u}`.toLowerCase();
        if (!v.gone && words.every((w) => all.includes(w))) out.push(v);
        cur.continue();
      };
    });
  },
};

export const forgetAll = async () => { await tx<void>("keys", "readwrite", (s) => { s.clear(); }); await tx<void>("history", "readwrite", (s) => { s.clear(); }); };
