/** Start of Fotos: a greeting, a row of big cards (photo of the day, Rückblicke) and below it the timeline. */
import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import type { ReactNode } from "react";
import { useLocation, useNavigate } from "react-router-dom";
import { ChevronLeft, ChevronRight, EyeOff, Images, Sparkles } from "lucide-react";
import { Empty } from "@ui/components";
import * as d from "./data";
import type { Photo } from "./gallery";
import { greeting, photoOfDay, photoOfDayNote } from "./greeting";
import { Grid, MoreMenu, fly } from "./Grid";
import { Cover, count } from "./media";
import type { Memory } from "./memories";
import { Slideshow, memoriesOff, setMemoriesOff, useMemories } from "./Slideshow";
import { Viewer } from "./Viewer";

export function Home({ list, user, reload }: { list: Photo[]; user?: string; reload: () => void }) {
  const shown = useMemo(() => d.timeline(list), [list]);
  const [off, setOff] = useState(memoriesOff);
  const toggle = () => { setMemoriesOff(!off); setOff(!off); };
  const now = new Date();
  return (
    <Grid items={shown} reload={reload} lockable title={greeting(now.getHours(), user)}
      note={`${now.toLocaleDateString("de-DE", { weekday: "long", day: "numeric", month: "long" })} · ${count(shown.length, "Foto oder Video", "Fotos und Videos")}`}
      actions={<MoreMenu label="Ansicht" items={[{ icon: off ? <Sparkles size={18} /> : <EyeOff size={18} />, label: off ? "Rückblicke einblenden" : "Rückblicke ausblenden", on: toggle }]} />}
      before={shown.length > 0 && <Cards list={list} off={off} reload={reload} />}
      empty={<Empty icon={<Images size={26} />} title="Noch keine Fotos" text="Ziehe Fotos und Videos hierher oder nutze „Neu“. Sie landen in Galerie/Jahr/Monat; was schon da ist, wird übersprungen." />} />
  );
}

function Cards({ list, off, reload }: { list: Photo[]; off: boolean; reload: () => void }) {
  const nav = useNavigate(), loc = useLocation(), state = loc.state as { in?: string } | null;
  const pod = useMemo(() => photoOfDay(list, new Date()), [list]);
  const byId = useMemo(() => new Map(list.map((p) => [p.id, p])), [list]);
  const mems = useMemories(list);
  const [open, setOpen] = useState<Memory | null>(null);
  const close = useCallback(() => setOpen(null), []);
  const back = useCallback(() => nav(-1), [nav]);
  if (!pod && (off || !mems.length)) return null;
  return (
    <>
      <Rail label="Foto des Tages und Rückblicke">
        {pod && <Card p={pod} wide title="Foto des Tages" note={photoOfDayNote(pod, new Date())} onClick={(img) => fly(img, () => nav(loc.pathname, { state: { in: "tag" } }))} />}
        {!off && mems.map((m) => { const c = byId.get(m.cover); return c && <Card key={m.kind + m.title} p={c} title={m.title} note={count(m.ids.length)} onClick={() => setOpen(m)} />; })}
      </Rail>
      {pod && state?.in === "tag" && <Viewer list={[pod]} index={0} onIndex={() => {}} onClose={back} reload={reload} />}
      {open && <Slideshow memory={open} byId={byId} onClose={close} />}
    </>
  );
}

function Card({ p, title, note, wide, onClick }: { p: Photo; title: string; note: string; wide?: boolean; onClick: (img: HTMLImageElement | null) => void }) {
  return (
    <button className={`pcard pcover ${wide ? "wide" : ""}`} onClick={(e) => onClick(e.currentTarget.querySelector("img"))}>
      <Cover p={p} />
      <span className="pcard-text"><strong>{title}</strong><span>{note}</span></span>
    </button>
  );
}

/** A row to push sideways, with arrows where there is a mouse. */
export function Rail({ label, children }: { label: string; children: ReactNode }) {
  const row = useRef<HTMLDivElement>(null);
  const [ends, setEnds] = useState({ left: false, right: false });
  const look = useCallback(() => {
    const el = row.current;
    if (!el) return;
    const left = el.scrollLeft > 8, right = el.scrollLeft + el.clientWidth < el.scrollWidth - 8;
    setEnds((o) => (o.left === left && o.right === right ? o : { left, right }));
  }, []);
  useEffect(() => {
    look();
    const ro = new ResizeObserver(look);
    ro.observe(row.current!);
    return () => ro.disconnect();
  }, [look, children]);
  const go = (dir: number) => row.current?.scrollBy({ left: dir * row.current.clientWidth * 0.8, behavior: "smooth" });
  return (
    <section className="prail" aria-label={label}>
      <div className="prail-row" ref={row} onScroll={look}>{children}</div>
      {ends.left && <button className="prail-go left" aria-label="Zurück blättern" onClick={() => go(-1)}><ChevronLeft size={22} /></button>}
      {ends.right && <button className="prail-go right" aria-label="Weiter blättern" onClick={() => go(1)}><ChevronRight size={22} /></button>}
    </section>
  );
}
