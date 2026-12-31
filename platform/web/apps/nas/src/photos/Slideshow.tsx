/**
 * Rückblicke ("Vor 1 Jahr", trips, "Dein Jahr"), computed here in the browser (memories.ts), as a full-screen slide show:
 * 4 s per photo, ←/→ and swipe, click pauses, Esc closes. The cards that open it are in Home.tsx.
 */
import { useEffect, useMemo, useRef, useState } from "react";
import { ChevronLeft, ChevronRight, Pause, Play, X } from "lucide-react";
import { Button } from "@ui/components";
import * as d from "./data";
import type { Photo } from "./gallery";
import { memories, type Memory } from "./memories";

const SLIDE_MS = 4000;
const offKey = () => { try { return `bcc-memories-off:${d.me()}`; } catch { return "bcc-memories-off"; } };
export function memoriesOff(): boolean { try { return localStorage.getItem(offKey()) === "1"; } catch { return false; } }
export function setMemoriesOff(off: boolean) { try { if (off) localStorage.setItem(offKey(), "1"); else localStorage.removeItem(offKey()); } catch { /* private window */ } }

const todayStr = () => { const t = new Date(); return `${t.getFullYear()}-${String(t.getMonth() + 1).padStart(2, "0")}-${String(t.getDate()).padStart(2, "0")}`; };

/** What there is to remember today. */
export function useMemories(list: Photo[]): Memory[] { return useMemo(() => memories(d.memoryInput(list), todayStr()), [list]); }

export function Slideshow({ memory, byId, onClose }: { memory: Memory; byId: Map<string, Photo>; onClose: () => void }) {
  const photos = useMemo(() => memory.ids.map((id) => byId.get(id)).filter((p): p is Photo => !!p), [memory, byId]);
  const [i, setI] = useState(0);
  const [playing, setPlaying] = useState(true);
  const touch = useRef<{ x: number; y: number } | null>(null);
  const last = photos.length - 1;
  useEffect(() => {
    if (!playing) return;
    if (i >= last) { const t = setTimeout(() => setPlaying(false), SLIDE_MS); return () => clearTimeout(t); }
    const t = setTimeout(() => setI((x) => Math.min(x + 1, last)), SLIDE_MS);
    return () => clearTimeout(t);
  }, [i, playing, last]);
  useEffect(() => {
    const k = (e: KeyboardEvent) => {
      if (e.key === "Escape") onClose();
      else if (e.key === "ArrowRight") setI((x) => Math.min(x + 1, last));
      else if (e.key === "ArrowLeft") setI((x) => Math.max(x - 1, 0));
      else if (e.key === " ") { e.preventDefault(); setPlaying((p) => !p); }
    };
    window.addEventListener("keydown", k);
    return () => window.removeEventListener("keydown", k);
  }, [last, onClose]);
  useEffect(() => { // the next picture already loads
    const n = photos[i + 1];
    if (n) { const img = new Image(); img.src = d.thumb(n, 1024); }
  }, [i, photos]);
  if (!photos.length) return null;
  const p = photos[Math.min(i, last)];
  return (
    <div className="mem-show" role="dialog" aria-modal="true" aria-label={memory.title}
      onPointerDown={(e) => { touch.current = { x: e.clientX, y: e.clientY }; }}
      onPointerUp={(e) => {
        const s = touch.current; touch.current = null;
        if (!s || (e.target as HTMLElement).closest("button")) return;
        const dx = e.clientX - s.x;
        if (Math.abs(dx) > 50 && Math.abs(dx) > Math.abs(e.clientY - s.y)) setI((x) => (dx < 0 ? Math.min(x + 1, last) : Math.max(x - 1, 0)));
        else setPlaying((x) => !x);
      }}>
      <div className="mem-bars">
        {photos.map((q, k) => <span key={q.id} className={k < i ? "done" : k === i ? (playing ? "now run" : "now") : ""} style={k === i ? { animationDuration: `${SLIDE_MS}ms` } : undefined} />)}
      </div>
      <div className="mem-top">
        <div className="grow">
          <strong>{memory.title}</strong>
          <div className="small">{new Date(p.when * 1000).toLocaleDateString("de-DE", { day: "numeric", month: "long", year: "numeric" })}</div>
        </div>
        <Button variant="ghost" icon={playing ? <Pause size={20} /> : <Play size={20} />} aria-label={playing ? "Pause" : "Weiter"} onClick={() => setPlaying((x) => !x)} />
        <Button variant="ghost" icon={<X size={22} />} aria-label="Schließen" onClick={onClose} />
      </div>
      <img key={p.id} className="mem-img" src={d.thumb(p, 1024)} alt="" draggable={false} />
      {i > 0 && <button className="pnav left" aria-label="Vorheriges" onClick={() => setI((x) => Math.max(x - 1, 0))}><ChevronLeft size={30} /></button>}
      {i < last && <button className="pnav right" aria-label="Nächstes" onClick={() => setI((x) => Math.min(x + 1, last))}><ChevronRight size={30} /></button>}
    </div>
  );
}
