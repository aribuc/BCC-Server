/**
 * Saving an edit (website): a new JPEG next to the photo, never over it.
 * "replace": the new version carries x.orig (the real original) + x.edit (the recipe), the original gets x.hiddenBy and
 * is only hidden; an older version goes to the trash. "copy": an ordinary new photo.
 * If something stops halfway, the new version stays visible as a copy: nothing is lost.
 */
import { ApiError, post } from "@ui/api";
import * as session from "../../e2e/session";
import { previews } from "../../backend";
import { editPlan, editedName, frameName, galleryDir, versionX, type Photo } from "../gallery";
import { collageName } from "./collage";
import type { Recipe } from "./recipe";
import { exportJpeg } from "./render";
import type { AiState } from "./aiRun";
import { parseVideo, type VideoRecipe } from "./videoRecipe";

/** mediabunny is big: loaded only when a video is saved */
const vx = () => import("./videoExport");

const st = () => {
  const s = session.current();
  if (!s) throw new ApiError(0, "Die Fotos gibt es nur mit dem verschlüsselten Speicher.");
  return s;
};

export { editedName };

async function trash(id: string) {
  const s = st();
  await post("/api/store/delete", { ids: [id] });
  await s.sync();
  await s.syncLocked();
}

/** `src` = the bytes the recipe applies to (the original when the photo is already an edited version). */
export async function saveEdit(photo: Photo, recipe: Recipe, mode: "replace" | "copy", src?: Uint8Array, onAi?: (s: AiState) => void): Promise<void> {
  const s = st();
  const n = s.node(photo.id);
  if (!n) throw new ApiError(404, "Foto nicht gefunden.");
  if (n.space === "family") throw new ApiError(403, "Familienfotos lassen sich hier nicht bearbeiten.");
  const out = await exportJpeg(src ?? new Uint8Array(await (await fetch(session.fileUrlFor(n, false))).arrayBuffer()), recipe, onAi);
  const plan = editPlan(photo, mode === "replace");
  const base = s.node(plan.orig) ?? n;
  const pl = { space: n.space, dir: n.parent };
  const file = new File([out.jpeg as BlobPart], editedName(photo.name, s.namesIn(pl.space, pl.dir)), { type: "image/jpeg", lastModified: Date.now() });
  const x = versionX(base.meta.x as Record<string, unknown> | undefined, out.w, out.h,
    mode === "replace" ? { orig: plan.orig, edit: recipe } : { edit: recipe });
  const { id } = await s.uploadTo(pl, file, () => {}, undefined, previews, { taken: photo.when, x, keepDup: true });
  if (!id) throw new ApiError(0, "Speichern ging nicht.");
  await s.copyFlagsAndAlbums(photo.id, id);
  if (plan.hide) await s.updateX(plan.hide, { hiddenBy: id });
  if (plan.trash) await trash(plan.trash);                     // the older version
}

/** "Bearbeitung einfügen": saves one photo after the other. An edited version is re-made from its original (its
 *  recipe already holds the crop). A failed photo does not stop the rest; its name is returned. */
export async function saveEdits(items: { photo: Photo; recipe: Recipe }[], mode: "replace" | "copy",
  onStep: (done: number, total: number) => void): Promise<{ ok: number; failed: string[] }> {
  let ok = 0;
  const failed: string[] = [];
  for (let i = 0; i < items.length; i++) {
    const { photo, recipe } = items[i];
    try {
      let src: Uint8Array | undefined;
      if (photo.orig && photo.canRevert) {
        const o = st().node(photo.orig);
        if (!o) throw new ApiError(404, "Original nicht gefunden.");
        src = new Uint8Array(await (await fetch(session.fileUrlFor(o, false))).arrayBuffer());
      }
      await saveEdit(photo, recipe, mode, src);
      ok++;
    } catch { failed.push(photo.name); }
    onStep(i + 1, items.length);
  }
  return { ok, failed };
}

/** Collage: a new 3000 x 3000 photo dated now. All photos from the locked folder -> the locked folder, else the own
 *  gallery folder of this month (family photos may be in it; the result is always ours). */
export async function saveCollage(photos: Photo[], jpeg: Uint8Array): Promise<void> {
  const s = st();
  const now = new Date(), taken = Math.floor(now.getTime() / 1000);
  const locked = photos.length > 0 && photos.every((p) => p.space.startsWith("locked:"));
  const pl = locked ? { space: s.lockedSpace, dir: null } : (s.place(galleryDir(taken)) ?? (await s.mkdirs(galleryDir(taken))));
  const file = new File([jpeg as BlobPart], collageName(now), { type: "image/jpeg", lastModified: now.getTime() });
  const { id } = await s.uploadTo(pl, file, () => {}, undefined, previews, { taken, x: { w: 3000, h: 3000 }, keepDup: true });
  if (!id) throw new ApiError(0, "Speichern ging nicht.");
}

/** The node a video recipe applies to: the original while it is there, else the video itself. */
function videoSource(video: Photo) {
  const s = st();
  const n = s.node(video.id);
  if (!n) throw new ApiError(404, "Video nicht gefunden.");
  if (n.space === "family") throw new ApiError(403, "Familienvideos lassen sich hier nicht bearbeiten.");
  const src = video.orig && video.canRevert ? s.node(video.orig) : n;
  if (!src) throw new ApiError(404, "Original nicht gefunden.");
  return { s, n, src };
}

/** Edited video: made in a private temp file (never in the locked folder), uploaded like a photo edit, temp file gone. */
export async function saveVideoEdit(video: Photo, r: VideoRecipe, mode: "replace" | "copy",
                                    onProgress: (f: number) => void, signal: AbortSignal): Promise<void> {
  const { s, n, src } = videoSource(video);
  if (n.space.startsWith("locked:")) throw new ApiError(403, "Videos im Tresor lassen sich nur als Standbild speichern.");
  const { exportVideo, grabFrame } = await vx();
  const ex = await exportVideo(session.fileUrlFor(src, false), r, (f) => onProgress(f * 0.9), signal);
  try {
    const plan = editPlan(video, mode === "replace");
    const base = s.node(plan.orig) ?? n;
    const pl = { space: n.space, dir: n.parent };
    const file = new File([ex.file], editedName(video.name, s.namesIn(pl.space, pl.dir), "mp4"), { type: "video/mp4", lastModified: Date.now() });
    // straight from the new file, with the decoder that is loaded already
    const thumbs = async () => {
      const out = new Map<number, Blob>();
      const t = Math.min(1, ex.dur / 3);
      for (const size of [256, 1024]) {
        const g = await grabFrame(file, parseVideo({}), t, size).catch(() => null);
        if (g) out.set(size, new Blob([g.jpeg as BlobPart], { type: "image/jpeg" }));
      }
      return out;
    };
    const x = versionX(base.meta.x as Record<string, unknown> | undefined, ex.w, ex.h,
      mode === "replace" ? { orig: plan.orig, edit: r } : { edit: r });
    x.dur = Math.round(ex.dur * 1000) / 1000;
    const { id } = await s.uploadTo(pl, file, (d) => onProgress(0.9 + 0.1 * Math.min(1, d / Math.max(1, file.size))), signal,
      thumbs, { taken: video.when, x, keepDup: true });
    if (!id) throw new ApiError(0, "Speichern ging nicht.");
    await s.copyFlagsAndAlbums(video.id, id);
    if (plan.hide) await s.updateX(plan.hide, { hiddenBy: id });
    if (plan.trash) await trash(plan.trash);
  } finally {
    await ex.done();
  }
}

/** A still of the video at `t` seconds as a new photo next to it (also in the locked folder: it stays in memory). */
export async function saveFrame(video: Photo, r: VideoRecipe, t: number): Promise<void> {
  const { s, n, src } = videoSource(video);
  const g = await (await vx()).grabFrame(session.fileUrlFor(src, false), r, t);
  const pl = { space: n.space, dir: n.parent };
  const taken = video.when + Math.floor(t);
  const file = new File([g.jpeg as BlobPart], frameName(video.name, s.namesIn(pl.space, pl.dir)), { type: "image/jpeg", lastModified: Date.now() });
  const x = versionX(src.meta.x as Record<string, unknown> | undefined, g.w, g.h);
  x.taken = taken;
  const { id } = await s.uploadTo(pl, file, () => {}, undefined, previews, { taken, x, keepDup: true });
  if (!id) throw new ApiError(0, "Speichern ging nicht.");
}

/** Shows the original again and puts the edited version into the trash. */
export async function revertEdit(photo: Photo): Promise<void> {
  if (!photo.orig || !photo.canRevert) throw new ApiError(0, "Das Original ist nicht mehr da.");
  const s = st();
  await s.updateX(photo.orig, { hiddenBy: null });
  await trash(photo.id);
}
