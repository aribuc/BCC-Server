/** Search in the photos: the field in the top bar with suggestions, and the page with the results. */
import { useDeferredValue, useEffect, useLayoutEffect, useMemo, useRef, useState } from "react";
import { Link, useLocation, useNavigate } from "react-router-dom";
import { CalendarDays, Camera, MapPin, Search, X } from "lucide-react";
import { Empty, Loading } from "@ui/components";
import type { Album } from "../e2e/store";
import * as d from "./data";
import type { Photo } from "./gallery";
import { AlbumCard } from "./Albums";
import { Grid } from "./Grid";
import { Cover, count } from "./media";
import { landOf, placeOf, usePlaces } from "./geo";
import { countBy, fillIndex, matchName, newIndex, search, type SearchIndex } from "./search";

const PAGE = "/fotos/suche";
const queryOf = (s: string) => new URLSearchParams(s).get("q") ?? "";

// ------------------------------------------------------------ one index for this tab, built in parts so nothing stands still
interface Built { list: Photo[]; places: number; albums: Album[]; ix: SearchIndex; done: number }
let built: Built | null = null;
function useIndex(list: Photo[], on: boolean): Built | null {
  const places = usePlaces(on ? list : NONE);
  const [, draw] = useState(0);
  useEffect(() => {
    if (!on || (built && built.list === list && built.places === places && built.done === list.length)) return;
    let alive = true, timer: ReturnType<typeof setTimeout>;
    (async () => {
      const albums = await d.albums().catch(() => [] as Album[]);
      if (!alive) return;
      const names = new Map<string, string[]>();
      for (const a of albums) for (const id of a.items) names.set(id, [...(names.get(id) ?? []), a.name]);
      const b: Built = { list, places, albums, ix: newIndex(list), done: 0 };
      const place = (p: Photo) => [placeOf(p), landOf(p)].filter(Boolean).join(" ") || undefined;
      const part = () => {
        const end = performance.now() + 7;
        while (b.done < list.length && performance.now() < end) { fillIndex(b.ix, b.done, b.done + 200, { place, albums: names }); b.done = Math.min(list.length, b.done + 200); }
        if (!alive) return;
        if (b.done < list.length) timer = setTimeout(part, 0); else { built = b; draw((n) => n + 1); }
      };
      part();
    })();
    return () => { alive = false; clearTimeout(timer); };
  }, [list, places, on]);
  return built?.list === list ? built : null;
}
const NONE: Photo[] = [];

// ------------------------------------------------------------ field in the top bar
export function SearchField({ list }: { list: Photo[] }) {
  const { pathname, search: qs } = useLocation(), nav = useNavigate(), on = pathname === PAGE;
  const [text, setText] = useState(on ? queryOf(qs) : "");
  const [open, setOpen] = useState(false);
  const typed = useRef(false), form = useRef<HTMLFormElement>(null), input = useRef<HTMLInputElement>(null);
  useIndex(list, open || on);                                // ready before the first letter
  useEffect(() => setOpen(false), [pathname]);
  useEffect(() => { if (!on) { setText(""); typed.current = false; } else if (!typed.current) setText(queryOf(qs)); }, [on, qs]);
  useEffect(() => {
    if (!typed.current) return;
    const t = setTimeout(() => { typed.current = false; const q = text.trim(); if (q || on) nav(q ? `${PAGE}?q=${encodeURIComponent(q)}` : PAGE, { replace: on }); }, 140);
    return () => clearTimeout(t);
  }, [text]);   // eslint-disable-line react-hooks/exhaustive-deps
  useEffect(() => {
    if (!open) return;
    const out = (e: MouseEvent) => { if (!form.current?.contains(e.target as Node)) setOpen(false); };
    document.addEventListener("mousedown", out);
    return () => document.removeEventListener("mousedown", out);
  }, [open]);
  useEffect(() => {                                         // "/" jumps into the search, like on many sites
    const k = (e: KeyboardEvent) => { if (e.key === "/" && !(e.target as HTMLElement).closest("input, textarea, [contenteditable]") && !document.querySelector(".overlay, .pviewer, .editor, .mem-show")) { e.preventDefault(); input.current?.focus(); } };
    window.addEventListener("keydown", k);
    return () => window.removeEventListener("keydown", k);
  }, []);
  return (
    <form ref={form} className={`hsearch psearch ${open && !text ? "open" : ""}`} role="search" onSubmit={(e) => { e.preventDefault(); setOpen(false); input.current?.blur(); if (text.trim()) nav(`${PAGE}?q=${encodeURIComponent(text.trim())}`, { replace: on }); }}
      onKeyDown={(e) => { if (e.key === "Escape") { setOpen(false); input.current?.blur(); } }} onBlur={(e) => { if (e.relatedTarget && !form.current?.contains(e.relatedTarget as Node)) setOpen(false); }}>
      <Search size={18} />
      <input ref={input} value={text} placeholder="In deinen Fotos suchen" aria-label="In deinen Fotos suchen" enterKeyHint="search" autoComplete="off"
        onFocus={() => setOpen(true)} onChange={(e) => { typed.current = true; setText(e.target.value); }} />
      {text && <button type="button" aria-label="Suche leeren" onClick={() => { typed.current = true; setText(""); input.current?.focus(); }}><X size={17} /></button>}
      {open && !text && !on && <div className="psuggest card"><Suggestions list={list} small onPick={() => setOpen(false)} /></div>}
    </form>
  );
}

/** Places, years and cameras of the own photos, to start without typing. */
function Suggestions({ list, small, onPick }: { list: Photo[]; small?: boolean; onPick?: () => void }) {
  const known = usePlaces(list);
  const s = useMemo(() => {
    const l = d.timeline(list);
    return { places: countBy(l, placeOf).slice(0, small ? 5 : 12), years: countBy(l, (p) => String(new Date(p.when * 1000).getFullYear())).sort((a, b) => +b.label - +a.label).slice(0, small ? 8 : 30), cams: countBy(l, (p) => p.cam).slice(0, small ? 4 : 12) };
  }, [list, small, known]);   // eslint-disable-line react-hooks/exhaustive-deps
  const to = (q: string) => `${PAGE}?q=${encodeURIComponent(q)}`;
  const chips = (title: string, icon: JSX.Element, l: { label: string; n: number }[]) => l.length > 0 && (
    <section><h3>{icon}{title}</h3><div className="chips">{l.map((x) => <Link key={x.label} className="chip" to={to(x.label)} onClick={onPick} title={count(x.n)}>{x.label}</Link>)}</div></section>
  );
  return (
    <div className="psuggestions">
      {s.places.length > 0 && <section><h3><MapPin size={16} />Orte</h3><div className="psug-places">
        {s.places.map((x) => <Link key={x.label} to={to(x.label)} className="psug-place" onClick={onPick}><span className="pcover"><Cover p={x.cover} sharp={!small} /></span><span className="ellipsis">{x.label}</span></Link>)}
      </div></section>}
      {chips("Jahre", <CalendarDays size={16} />, s.years)}
      {chips("Kameras", <Camera size={16} />, s.cams)}
      <p className="faint small">Du kannst auch nach Monat, Wochentag oder Tageszeit suchen, zum Beispiel „Dezember 2024“, „Samstag abends“, „Weihnachten“, „Video“ oder „Favorit“.</p>
    </div>
  );
}

// ------------------------------------------------------------ results
export function SearchPage({ list, reload }: { list: Photo[]; reload: () => void }) {
  const q = queryOf(useLocation().search), wanted = useDeferredValue(q);
  const b = useIndex(list, true);
  const hits = useMemo(() => (b && wanted ? d.timeline(search(b.ix, wanted)) : NONE), [b, wanted]);
  const albums = useMemo(() => (b && wanted ? b.albums.filter((a) => matchName(a.name, wanted)).slice(0, 6) : []), [b, wanted]);
  const byId = useMemo(() => (albums.length ? new Map(list.map((p) => [p.id, p])) : null), [albums, list]);
  const first = useRef(true);
  useLayoutEffect(() => { if (first.current) first.current = false; else window.scrollTo(0, 0); }, [wanted]);
  if (!q) return <><div className="phead"><div className="grow"><h1>Suche</h1><p>Wonach suchst du?</p></div></div><Suggestions list={list} /></>;
  if (!b || !wanted) return <Loading label="Fotos werden durchsucht…" />;
  return (
    <Grid items={hits} reload={reload} lockable title={`„${wanted}“`} note={hits.length ? count(hits.length, "Treffer", "Treffer") : undefined}
      before={albums.length > 0 && <section className="phits"><h2>Alben</h2><div className="palbums" data-glide="cards">{albums.map((a) => {
        const items = a.items.map((id) => byId?.get(id)).filter((p): p is Photo => !!p);
        return <AlbumCard key={a.id} a={a} cover={items.find((p) => p.id === a.cover) ?? items[0]} n={a.items.length} note="" />;
      })}</div></section>}
      empty={<Empty icon={<Search size={26} />} title={albums.length ? "Keine einzelnen Fotos gefunden" : "Nichts gefunden"} text="Versuche es mit einem Ort, einem Monat, einer Kamera oder einem Wort aus dem Namen oder der Beschreibung." />} />
  );
}
