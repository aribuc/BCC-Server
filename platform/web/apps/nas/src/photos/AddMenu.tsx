/** "Neu": upload photos, share an album, make a collage. In the sidebar, and as a floating button on phones. */
import { Suspense, lazy, useEffect, useRef, useState } from "react";
import { ImagePlus, LayoutGrid, Plus, Users } from "lucide-react";
import { useToast } from "@ui/components";
import { InFrame } from "@ui/shell";
import * as d from "./data";
import type { Photo } from "./gallery";
import { PhotoPicker } from "./Albums";
import { canCollage } from "./media";
import ShareSheet from "./ShareSheet";
import { saveCollage } from "./editor/save";

const CollageEditor = lazy(() => import("./editor/CollageEditor"));

export function AddMenu({ list, reload, onUpload }: { list: Photo[]; reload: () => void; onUpload: () => void }) {
  const toast = useToast();
  const [pick, setPick] = useState<"album" | "collage" | null>(null);
  const [share, setShare] = useState<Photo[] | null>(null);
  const [collage, setCollage] = useState<Photo[] | null>(null);
  const chosen = (ids: string[]) => { const set = new Set(ids); return list.filter((p) => set.has(p.id)); };
  const items = (close: () => void) => <>
    <button role="menuitem" onClick={() => { close(); onUpload(); }}><ImagePlus size={18} /> Fotos hochladen</button>
    <div className="menu-sep" />
    <button role="menuitem" onClick={() => { close(); setPick("album"); }}><Users size={18} /> Geteiltes Album</button>
    <button role="menuitem" onClick={() => { close(); setPick("collage"); }}><LayoutGrid size={18} /> Collage</button>
  </>;
  return (
    <>
      <InFrame at="top"><Menu items={items} /></InFrame>
      <InFrame at="fab"><Menu items={items} fab /></InFrame>
      {pick === "album" && <PhotoPicker photos={d.timeline(list).filter(d.shareable)} busy={false} title="Fotos für ein geteiltes Album" verb="teilen" onClose={() => setPick(null)} onPick={(ids) => { setPick(null); setShare(chosen(ids)); }} />}
      {pick === "collage" && <PhotoPicker photos={d.timeline(list).filter(canCollage)} busy={false} title="Fotos für die Collage" verb="verwenden" least={2} most={9} onClose={() => setPick(null)} onPick={(ids) => { setPick(null); setCollage(chosen(ids)); }} />}
      {share && <ShareSheet photos={share} onDone={(ok) => { setShare(null); if (ok) reload(); }} />}
      {collage && <Suspense fallback={null}><CollageEditor photos={collage} save={(j) => saveCollage(collage, j)}
        onDone={(saved) => { setCollage(null); if (saved) { toast("ok", "Collage gespeichert."); reload(); } }} /></Suspense>}
    </>
  );
}

function Menu({ items, fab }: { items: (close: () => void) => JSX.Element; fab?: boolean }) {
  const [open, setOpen] = useState(false);
  const ref = useRef<HTMLDivElement>(null);
  useEffect(() => {
    if (!open) return;
    const out = (e: MouseEvent) => { if (!ref.current?.contains(e.target as Node)) setOpen(false); };
    const esc = (e: KeyboardEvent) => { if (e.key === "Escape") setOpen(false); };
    document.addEventListener("mousedown", out); document.addEventListener("keydown", esc);
    return () => { document.removeEventListener("mousedown", out); document.removeEventListener("keydown", esc); };
  }, [open]);
  return (
    <div className={`new-wrap ${fab ? "is-fab" : ""}`} ref={ref}>
      {fab ? <button className="fab" aria-label="Neu" aria-haspopup="menu" aria-expanded={open} onClick={() => setOpen((o) => !o)}><Plus size={26} /></button>
        : <button className="new-btn" aria-haspopup="menu" aria-expanded={open} onClick={() => setOpen((o) => !o)}><Plus size={22} /> Neu</button>}
      {open && <div className="menu card new-menu" role="menu">{items(() => setOpen(false))}</div>}
    </div>
  );
}
