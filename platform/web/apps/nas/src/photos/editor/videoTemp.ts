/** The private OPFS folder for edited videos (videoExport.ts). Own module: the gallery cleans it up without loading mediabunny. */
const TEMP = "video-edit";

/** WebCodecs and the private file system (OPFS) are there: needed to make an edited video in the browser. */
export function canEditInBrowser(): boolean {
  return typeof VideoEncoder !== "undefined" && typeof VideoDecoder !== "undefined" &&
    typeof navigator !== "undefined" && !!navigator.storage?.getDirectory;
}

export async function tempDir(): Promise<FileSystemDirectoryHandle> {
  return (await navigator.storage.getDirectory()).getDirectoryHandle(TEMP, { create: true });
}

/** Deletes left-over temp files (a closed tab, a crash). Files younger than an hour may belong to another open tab. */
export async function clearVideoTemp(): Promise<void> {
  try {
    if (!navigator.storage?.getDirectory) return;
    const dir = await tempDir();
    const old: string[] = [];
    for await (const [name, h] of (dir as unknown as { entries(): AsyncIterable<[string, FileSystemHandle]> }).entries()) {
      if (h.kind !== "file") { old.push(name); continue; }
      try { if (Date.now() - (await (h as FileSystemFileHandle).getFile()).lastModified > 3600_000) old.push(name); } catch { old.push(name); }
    }
    for (const n of old) await dir.removeEntry(n, { recursive: true }).catch(() => {});
  } catch { /* no OPFS: nothing to clear */ }
}
