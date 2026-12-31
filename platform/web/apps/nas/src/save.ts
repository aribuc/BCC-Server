/**
 * Saving files. In a browser that is a normal download. An app on the iPad's or iPhone's home screen would replace the page by a
 * preview without a way back (WebKit bug 290847). There the file is fetched first and then handed to the share sheet, which offers
 * "In Dateien sichern" and, for pictures and videos, "Bild sichern". <SaveSheet /> shows what is going on.
 */
import { isApp, isApple } from "@ui/app";

export interface FileLink { url: string; name: string }

let asked: FileLink[] | null = null;
const listeners = new Set<() => void>();
const tell = (f: FileLink[] | null) => { asked = f; listeners.forEach((l) => l()); };
export const askedFor = () => asked;
export const onAsked = (fn: () => void) => { listeners.add(fn); return () => { listeners.delete(fn); }; };
export const savedAll = () => tell(null);

/** true = the share sheet has to do it */
export const viaShare = () => isApp() && isApple() && typeof navigator.share === "function";

/** One file: browsers start the download when its address is opened (the worker sends it as an attachment). */
export function saveOne(url: string, name: string): void {
  if (viaShare()) tell([{ url, name }]); else window.location.href = url;
}

/**
 * One or more files, without leaving the page (that would lock the locked folder). `pause` = ms between two downloads.
 * Each one opens in a hidden frame. A link with `download` would go past the worker that decrypts: Chromium asks the server itself then.
 */
export function save(files: FileLink[], pause = 0): void {
  if (!files.length) return;
  if (viaShare()) { tell(files); return; }
  files.forEach((f, i) => setTimeout(() => {
    const frame = document.createElement("iframe");
    frame.hidden = true; frame.src = f.url;
    document.body.appendChild(frame);
    setTimeout(() => frame.remove(), 60_000);        // the browser has long taken over by then
  }, i * pause));
}

/** More does not fit into the memory of a web app. */
export const LIMIT = 700 * 1024 * 1024;
export class TooBig extends Error {}

/** Fetches the files one after the other; `progress` gets the bytes so far and in total (0 = not known yet). */
export async function fetchAll(files: FileLink[], progress: (done: number, total: number) => void, signal: AbortSignal): Promise<File[]> {
  const out: File[] = [];
  let before = 0;
  for (const f of files) {
    const r = await fetch(f.url, { signal, credentials: "same-origin" });
    if (!r.ok || !r.body) throw new Error("Die Datei konnte nicht geladen werden.");
    const size = Number(r.headers.get("content-length") ?? 0);
    if (before + size > LIMIT) { void r.body.cancel(); throw new TooBig(); }
    // small blobs instead of one big buffer: the browser may keep them outside of the page's memory
    const parts: Blob[] = [];
    let got = 0;
    const reader = r.body.getReader();
    for (;;) {
      const { done, value } = await reader.read();
      if (done) break;
      parts.push(new Blob([value]));
      got += value.length;
      if (before + got > LIMIT) { void reader.cancel(); throw new TooBig(); }
      progress(before + got, files.length === 1 ? size : 0);
    }
    if (size && got !== size) throw new Error("Die Datei kam nicht vollständig an.");
    before += got;
    out.push(new File(parts, f.name, { type: r.headers.get("content-type") ?? "" }));
  }
  return out;
}
