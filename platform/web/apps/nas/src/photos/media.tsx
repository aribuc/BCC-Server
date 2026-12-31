/** Small things all photo views share. */
import { useEffect, useRef, useState } from "react";
import { Film, Image as ImageIcon } from "lucide-react";
import * as d from "./data";
import { canEditPhoto, canFrame, type Photo } from "./gallery";
import { canEditInBrowser } from "./editor/videoTemp";
import { isAvi } from "../video/avi";
import { showPreview, wantsSharp } from "./previews";
import { save } from "../save";

export const clock = (s: number) => {
  const t = Math.round(s), h = Math.floor(t / 3600), two = (n: number) => String(n).padStart(2, "0");
  return h ? `${h}:${two(Math.floor(t / 60) % 60)}:${two(t % 60)}` : `${Math.floor(t / 60)}:${two(t % 60)}`;
};
export const count = (n: number, one = "Foto", many = "Fotos") => `${n.toLocaleString("de-DE")} ${n === 1 ? one : many}`;

/** what the browser can show itself */
export const SHOWABLE = ["image/jpeg", "image/png", "image/webp", "image/gif", "image/bmp", "image/avif", "image/svg+xml"];
export const showable = (p: Photo) => !!p.mime && SHOWABLE.includes(p.mime);
/** what the editor can open: own photos and the locked folder (family photos belong to someone else) */
export const canEdit = (p: Photo) => canEditPhoto(p, d.ownSpace());
/** videos: own ones fully, locked-folder ones only for a still; needs WebCodecs. AVI files can only be played. */
export const canOpenVideo = (p: Photo) => p.video && canFrame(p, d.ownSpace()) && canEditInBrowser() && !isAvi(p.name, p.mime);
/** photos (no videos) that fit into one collage */
export const canCollage = (p: Photo) => !p.video && showable(p);

export const download = (...photos: Photo[]) => save(photos.map((p) => ({ url: d.original(p, true), name: p.name })));

export const calm = () => matchMedia("(prefers-reduced-motion: reduce)").matches;

/** "Freitag, 21. Dezember 2026, 14:32 Uhr" */
export const fullDate = (sec: number) => {
  const t = new Date(sec * 1000);
  return `${t.toLocaleDateString("de-DE", { weekday: "long", day: "numeric", month: "long", year: "numeric" })}, ${t.toLocaleTimeString("de-DE", { hour: "2-digit", minute: "2-digit" })} Uhr`;
};

/** Picture that fills its box (album covers, cards): small preview first, the sharp one on top. */
export function Cover({ p, sharp = true }: { p: Photo; sharp?: boolean }) {
  const img = useRef<HTMLImageElement>(null);
  useEffect(() => {
    const el = img.current;
    if (!el) return;
    const r = el.getBoundingClientRect();
    return showPreview(el, p, sharp && wantsSharp(Math.max(r.width, r.height) * 1.4, 0));
  }, [p.id, sharp]);   // eslint-disable-line react-hooks/exhaustive-deps
  return <><span className="pcover-ph">{p.video ? <Film size={26} /> : <ImageIcon size={26} />}</span><img ref={img} alt="" decoding="async" draggable={false} /></>;
}

export function useMedia(query: string): boolean {
  const [on, setOn] = useState(() => matchMedia(query).matches);
  useEffect(() => {
    const m = matchMedia(query), f = () => setOn(m.matches);
    f();
    m.addEventListener("change", f);
    return () => m.removeEventListener("change", f);
  }, [query]);
  return on;
}
