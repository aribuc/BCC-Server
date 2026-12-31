/** Deleted photos and videos of the gallery folder. The general trash leaves them out, so they get their own page here. */
import * as session from "../e2e/session";
import { colOf, isMedia, isVideo, type Photo } from "./gallery";

export const TRASH_DAYS = 30;

/** `added` holds the time of deletion here, so the grid shows what was deleted last first. */
export function trashed(): Photo[] {
  const s = session.current();
  if (!s) return [];
  return s.galleryTrash().filter((n) => (n.space === s.ownSpace || n.space === "family") && isMedia(n.name, n.mime)).map((n) => {
    const x = (n.meta.x ?? {}) as Record<string, unknown>, num = (k: string) => (typeof x[k] === "number" && (x[k] as number) > 0 ? (x[k] as number) : undefined);
    return { id: n.id, name: n.name, path: s.pathOf(n), space: n.space, size: n.size, mime: n.mime, sha: n.sha, video: isVideo(n.name, n.mime), when: n.taken ?? n.mtime,
      added: n.deletedAt!, favorite: false, archived: false, w: num("w"), h: num("h"), dur: num("dur"), color: colOf(x) } as Photo;
  });
}
export const daysLeft = (p: Photo) => Math.max(0, Math.ceil((p.added + TRASH_DAYS * 86400 - Date.now() / 1000) / 86400));
export const syncTrash = async () => { await session.current()?.sync(); };
export const restorePhotos = async (ids: string[]) => { await session.current()!.restore(ids); };
export const purgePhotos = async (ids: string[]) => { await session.current()!.purge(ids); };
