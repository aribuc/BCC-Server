/** Tiny IndexedDB key/value store (the master key as non-readable CryptoKey, the encrypted feed copy). */
const DB = "bcc-e2e";
const STORE = "kv";
let dbp: Promise<IDBDatabase> | null = null;

function db(): Promise<IDBDatabase> {
  dbp ??= new Promise((resolve, reject) => {
    const r = indexedDB.open(DB, 1);
    r.onupgradeneeded = () => r.result.createObjectStore(STORE);
    r.onsuccess = () => resolve(r.result);
    r.onerror = () => { dbp = null; reject(r.error); };
  });
  return dbp;
}

async function run<T>(mode: IDBTransactionMode, fn: (s: IDBObjectStore) => IDBRequest): Promise<T> {
  const d = await db();
  return new Promise((resolve, reject) => {
    const t = d.transaction(STORE, mode);
    const r = fn(t.objectStore(STORE));
    t.oncomplete = () => resolve(r.result as T);
    t.onerror = () => reject(t.error);
    t.onabort = () => reject(t.error);
  });
}

export async function idbGet<T>(k: string): Promise<T | undefined> {
  try { return await run<T | undefined>("readonly", (s) => s.get(k)); } catch { return undefined; }
}
export const idbPut = (k: string, v: unknown) => run<void>("readwrite", (s) => s.put(v, k));
export async function idbDel(k: string) { try { await run<void>("readwrite", (s) => s.delete(k)); } catch { /* ignore */ } }
