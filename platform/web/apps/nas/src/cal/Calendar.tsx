/**
 * Kalender: the BCC calendar in the browser (same data as the calendar app, decrypted only here).
 * Day, week, month and list view, search, all own and shared calendars, repetitions and holidays; create, change, delete
 * (for a series: only this, this and following, or all). It fills the frame of the site: button and calendars in the sidebar,
 * date and view in the top bar.
 */
import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import type { CSSProperties } from "react";
import { useNavigate, useSearchParams } from "react-router-dom";
import { CalendarDays, Check, ChevronDown, ChevronLeft, ChevronRight, Columns3, LayoutGrid, List, Plus, Search, Settings, Square, X } from "lucide-react";
import { Alert, Button, Empty, Loading, usePresence, useToast } from "@ui/components";
import { InFrame, useCloseMenu } from "@ui/shell";
import { isApp, isApple } from "@ui/app";
import { AsAppDialog } from "../AsApp";
import { HOLIDAYS, blankEv, holidayEvents, isView, place, rangeOf, search, stepOf, titleOf, visible, type Box, type Item, type View } from "./arrange";
import { DeviceReminders } from "./DeviceReminders";
import { Editor, SCOPES, remindersFor } from "./Editor";
import { EventCard } from "./EventCard";
import { STATES } from "./holidays";
import { Ask, Layer, layerOpen, useClickWatch, useLayer, useMedia } from "./layer";
import { AgendaView, DayCard, DayList, SearchResults } from "./Lists";
import { calStore, hiddenHere, lookAfter, pref, refresh, setPref, who } from "./live";
import { PALETTE, cssColor, newEvId, writable, type Cal, type Ev, type Inst } from "./model";
import { MonthPocket, MonthView } from "./MonthView";
import { GHOST, cap, cls, type NewSlot } from "./parts";
import { switchOn, way } from "./push";
import { describe } from "./recurrence";
import { draftOf, remove, seriesOf, type Change, type Scope } from "./series";
import { CalendarList, MiniMonth, type CalRow } from "./Side";
import { TimeGrid } from "./TimeGrid";
import { deviceZone, local, midnight, ymd, zoned } from "./time";
import { tintVars } from "./tints";
import { useSwipe } from "./swipe";
import "./cal.css";

const VIEWS: { v: View; label: string; key: string; icon: JSX.Element }[] = [
  { v: "day", label: "Tag", key: "D", icon: <Square size={18} /> }, { v: "week", label: "Woche", key: "W", icon: <Columns3 size={18} /> },
  { v: "month", label: "Monat", key: "M", icon: <LayoutGrid size={18} /> }, { v: "agenda", label: "Terminübersicht", key: "A", icon: <List size={18} /> },
];
const KEYS: [string, string][] = [["T", "Heute"], ["D  W  M  A", "Tag, Woche, Monat, Terminübersicht"], ["←  →  oder  K  J", "Zurück und weiter"], ["N", "Neuer Termin"], ["/", "Suchen"], ["Esc", "Schließen"]];
const FALLBACK = 0xff039be5 | 0;
const YEAR = 366;
/** ms after a change here until it is synced: the reminders of other devices follow it, and a few changes in a row are one. */
const SOON = 2500;

export default function CalendarPage() {
  const toast = useToast(), closeMenu = useCloseMenu();
  const zone = deviceZone();
  const store = calStore();
  const phone = useMedia("(max-width: 600px)"), narrow = useMedia("(max-width: 860px)");
  const [ver, setVer] = useState(0);
  const [error, setError] = useState<string | null>(null);
  const [ready, setReady] = useState(() => !!store?.cals.size);
  const [view, setViewState] = useState<View>(() => { const v = pref("bcc-cal-view", "month"); return isView(v) ? v : "month"; });
  const [now, setNow] = useState(() => Date.now());
  const today = local(now, zone).day;
  const [anchor, setAnchor] = useState(today);
  const [turn, setTurn] = useState(0);
  const [span, setSpan] = useState(42);
  const [hidden, setHidden] = useState<Set<string>>(() => new Set(pref("bcc-cal-hidden", "").split(",").filter(Boolean)));
  const [state, setState] = useState(() => pref("bcc-cal-holidays", ""));
  const [query, setQuery] = useState<string | null>(null);
  const [card, setCard] = useState<{ x: Item; at: Box | null; found: boolean } | null>(null);
  const [more, setMore] = useState<{ day: number; at: Box } | null>(null);
  const [edit, setEdit] = useState<{ inst: Inst | null; draft: Ev; at?: () => Box | null } | null>(null);
  const [ghost, setGhost] = useState<Ev | null>(null);
  const [settings, setSettings] = useState(false), [asApp, setAsApp] = useState(false);
  const [askDelete, setAskDelete] = useState<Inst | null>(null);
  const [busy, setBusy] = useState(false);
  /** The app of an iPad or iPhone could give reminders, but they are off: the editor says so. */
  const [mute, setMute] = useState(false);
  const top = useRef<number | null>(null), calm = useRef<ReturnType<typeof setTimeout>>();
  // cards and the editor stay a moment longer to fade out
  const lastCard = useRef("");
  if (card) lastCard.current = card.x.key;
  const lastEdit = useRef(edit), editor = usePresence(!!edit, 200);
  if (edit) lastEdit.current = edit;
  useClickWatch();

  const soon = useRef<ReturnType<typeof setTimeout>>();
  const reload = useCallback(async () => {
    if (!store) return false;
    clearTimeout(soon.current); soon.current = undefined;
    let ok = false;
    try { await refresh(store); setError(null); setVer((v) => v + 1); ok = true; } catch (e) { setError((e as Error).message); }
    setReady(true);
    return ok;
  }, [store]);
  /** something was changed here */
  const changed = useCallback(() => {
    setVer((v) => v + 1);
    clearTimeout(soon.current);
    soon.current = setTimeout(reload, SOON);
  }, [reload]);
  useEffect(() => {
    void reload().then(() => lookAfter());
    // put aside right after a change: do not wait, the page may be stopped any moment
    const wake = () => { setNow(Date.now()); if (!document.hidden || soon.current) reload(); if (!document.hidden) void lookAfter(); };
    const t = setInterval(() => { if (!document.hidden) reload(); }, 60_000), clock = setInterval(() => setNow(Date.now()), 20_000);
    document.addEventListener("visibilitychange", wake);
    return () => { clearInterval(t); clearInterval(clock); document.removeEventListener("visibilitychange", wake); if (soon.current) reload(); };
  }, [reload]);

  const lookMute = useCallback(async () => { const w = who(); if (w && isApp() && isApple()) setMute((await way(w.me)) === "off"); }, []);
  useEffect(() => { void lookMute(); }, [lookMute, settings]);
  const ring = async () => {
    try { await switchOn(who()!, hiddenHere()); void lookAfter(true); } catch (e) { toast("bad", (e as Error).message); }
    void lookMute();
  };

  // ------------------------------------------------------------ what is shown
  const holOn = state !== "off" && !hidden.has(HOLIDAYS);
  // eslint-disable-next-line react-hooks/exhaustive-deps
  const events = useMemo(() => (store ? store.list().filter((e) => !e.deleted && !hidden.has(e.calendar)) : []), [store, ver, hidden]);
  const itemsIn = useCallback((first: number, days: number): Item[] => {
    const list = holOn ? [...events, ...holidayEvents(first, first + days - 1, state, zone)] : events;
    return visible(list, midnight(first, zone), midnight(first + days, zone), zone).map((i) => place(i, zone));
  }, [events, holOn, state, zone]);
  const { first, days } = rangeOf(view, anchor);
  const length = view === "agenda" ? span : days;
  const items = useMemo(() => itemsIn(first, length), [itemsIn, first, length]);
  const paint = useCallback((e: Ev): CSSProperties => tintVars(cssColor(e.calendar === HOLIDAYS ? PALETTE[5][1] : e.color ?? store?.cals.get(e.calendar)?.color ?? FALLBACK)),
    // eslint-disable-next-line react-hooks/exhaustive-deps
    [store, ver]);
  const calName = useCallback((id: string) => (id === HOLIDAYS ? "Feiertage" : store?.cals.get(id)?.name ?? ""), [store]);
  const found = useMemo(() => {
    if (query === null) return { next: [], past: [] };
    return search(holOn ? [...events, ...holidayEvents(today, today + YEAR, state, zone)] : events, query, calName, now, zone);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [query, events, holOn, state, today, calName, zone]);
  const ghostItem = useMemo(() => {
    if (!ghost) return null;
    const start = ghost.allDay ? midnight(ghost.start, zone) : ghost.start, end = ghost.allDay ? midnight(ghost.end, zone) : ghost.end;
    return { ...place({ ev: ghost, start, end, orig: ghost.start }, zone), key: GHOST };
  }, [ghost, zone]);

  // ------------------------------------------------------------ moving around
  const go = useCallback((day: number, dir?: number) => { setTurn(dir ?? Math.sign(day - anchor)); setSpan(42); setAnchor(day); }, [anchor]);
  const step = useCallback((n: 1 | -1) => go(stepOf(view, anchor, n), n), [go, view, anchor]);
  const setView = useCallback((v: View) => { setTurn(0); setSpan(42); setViewState(v); setPref("bcc-cal-view", v); setQuery(null); }, []);
  const showDay = (day: number) => { setMore(null); setCard(null); setQuery(null); go(day, 0); setView(phone && view === "month" ? "month" : "day"); };
  const pickDay = (day: number) => { setQuery(null); go(day); closeMenu(); };
  const swipe = useSwipe(step);

  const cals: Cal[] = store ? [...store.cals.values()].sort((a, b) => a.name.localeCompare(b.name, "de")) : [];
  const own = cals.filter((c) => c.owner === store?.me && !c.family), others = cals.filter((c) => c.owner !== store?.me || c.family);
  const mayWrite = [...own, ...others].filter(writable);

  // a tap on a reminder leads here (App.tsx): show the day and the event
  const [params] = useSearchParams(), navigate = useNavigate(), wish = params.get("termin");
  useEffect(() => {
    if (!wish || !ready || !store) return;
    const day = /^-?\d{1,6}$/.test(params.get("tag") ?? "") ? Number(params.get("tag")) : today;
    navigate("/kalender", { replace: true });
    setMore(null); setQuery(null); go(day, 0);
    const look = () => {
      const i = visible(store.list(), midnight(day, zone), midnight(day + 1, zone), zone).find((x) => x.ev.id === wish);
      setCard(i ? { x: place(i, zone), at: null, found: false } : null);
      return !!i;
    };
    // the site may have been in the background since before the event was made: get the news first
    if (!look()) void reload().then((ok) => { if (ok && !look()) toast("bad", "Diesen Termin gibt es an dem Tag nicht mehr."); });
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [wish, ready]);

  const newOn = (slot?: NewSlot) => {
    if (!mayWrite.length) { toast("bad", "Du hast keinen Kalender, in den du schreiben darfst."); return; }
    const inView = today >= first && today < first + days, day = slot?.day ?? (view === "month" && phone ? anchor : inView ? today : anchor);
    const allDay = slot?.last !== undefined;
    const from = slot?.from ?? (day === today ? Math.min(23 * 3600, (Math.floor(local(Date.now(), zone).sec / 3600) + 1) * 3600) : 9 * 3600);
    const start = allDay ? day : zoned(day, from, zone), end = allDay ? slot!.last! + 1 : zoned(day, slot?.to ?? from + 3600, zone);
    const cal = mayWrite.find((c) => !hidden.has(c.id)) ?? mayWrite[0];
    const draft = blankEv({ id: newEvId(), calendar: cal.id, start, end, tz: zone, allDay, reminders: remindersFor(allDay) });
    if ((view === "week" || view === "day") && !slot) { top.current = Math.max(0, from - 2 * 3600); document.querySelector(".cal-scroll")?.scrollTo({ top: (top.current / 3600) * (phone ? 56 : 48) }); }
    setCard(null); setMore(null); setGhost(draft);
    setEdit({ inst: null, draft, at: () => document.querySelector(".cal .cal-ghost")?.getBoundingClientRect() ?? null });
  };
  const open = (x: Item, el: HTMLElement, x0?: number) => {
    const r = el.getBoundingClientRect();
    // beside a bar over the whole width there is no room: use the place that was clicked (none with the keyboard: near its start)
    const wide = r.width > window.innerWidth * 0.4, x1 = x0 || r.left + 120;
    const at = { left: wide ? x1 - 6 : r.left, right: wide ? x1 + 6 : r.right, top: r.top, bottom: r.bottom };
    setMore(null); setCard({ x, at, found: query !== null });
  };
  const close = () => { setEdit(null); setGhost(null); };

  // ------------------------------------------------------------ deleting, with a way back
  const doDelete = async (i: Inst, scope: Scope) => {
    if (!store) return;
    setBusy(true);
    try {
      const changes = remove(i, scope, store.list());
      const before = changes.map((c) => store.events.get(("put" in c ? c.put : c.del).id)).filter((e): e is Ev => !!e && !e.deleted);
      await store.apply(changes);
      close(); setCard(null);
      toast("ok", "Termin gelöscht.", { label: "Rückgängig", run: () => bringBack(before.map((put) => ({ put }))) });
    } catch (e) { toast("bad", (e as Error).message); }
    finally { setBusy(false); setAskDelete(null); changed(); }
  };
  const startDelete = (i: Inst) => { if (store && seriesOf(i, store.list())) { setCard(null); setAskDelete(i); } else doDelete(i, "all"); };
  const bringBack = async (changes: Change[]) => {
    if (!store) return;
    try { await store.apply(changes); toast("ok", "Termin ist wieder da."); } catch (e) { toast("bad", (e as Error).message); }
    changed();
  };

  // ------------------------------------------------------------ keyboard
  const onKey = useRef<(e: KeyboardEvent) => void>(() => {});
  onKey.current = (e) => {
    if (e.ctrlKey || e.metaKey || e.altKey || e.defaultPrevented || layerOpen()) return;
    if (e.key === "Escape" && query !== null) { setQuery(null); return; }
    if ((e.target as HTMLElement).closest?.("input:not([type=checkbox]), textarea, select, [contenteditable]")) return;
    const v = VIEWS.find((x) => x.key.toLowerCase() === e.key.toLowerCase());
    const run = v ? () => setView(v.v) : { t: () => { setQuery(null); go(today); }, n: () => newOn(), "/": () => setQuery(query ?? ""), j: () => step(1), k: () => step(-1), arrowright: () => step(1), arrowleft: () => step(-1) }[e.key.toLowerCase()];
    if (run) { e.preventDefault(); run(); }
  };
  useEffect(() => {
    const on = (e: KeyboardEvent) => onKey.current(e);
    window.addEventListener("keydown", on);
    return () => window.removeEventListener("keydown", on);
  }, []);

  if (!store) return <Alert tone="info">Der Kalender braucht den BCC-Schlüssel dieses Browsers – bitte neu anmelden.</Alert>;

  const toggle = (id: string, on: boolean) => {
    const n = new Set(hidden);
    if (on) n.delete(id); else n.add(id);
    if (id === HOLIDAYS && on && state === "off") { setState(""); setPref("bcc-cal-holidays", ""); }
    setHidden(n); setPref("bcc-cal-hidden", [...n].join(","));
    // what is switched off here does not ring here either
    clearTimeout(calm.current);
    calm.current = setTimeout(() => lookAfter(true), SOON);
  };
  const row = (c: Cal): CalRow => ({ id: c.id, name: c.name, note: c.owner === store.me ? undefined : cap(c.owner), readOnly: !writable(c), on: !hidden.has(c.id), style: tintVars(cssColor(c.color)) as CSSProperties });
  const holRow: CalRow = { id: HOLIDAYS, name: "Feiertage", note: STATES[state] ?? "bundesweit", on: holOn, style: tintVars(cssColor(PALETTE[5][1])) as CSSProperties };
  const form = lastEdit.current;
  const title = titleOf(view, anchor, phone ? ymd(today).y : undefined), shown = VIEWS.find((x) => x.v === view)!;
  const common = { items, today, now, zone, paint, picked: card?.x.key ?? null, ghost: ghostItem, onOpen: open, onDay: showDay, onNew: newOn };
  const c = card && { cal: store.cals.get(card.x.i.ev.calendar), series: seriesOf(card.x.i, store.list()) };
  const mayEdit = !!c?.cal && writable(c.cal);
  const hasCals = cals.length > 0;

  return (
    <div className="cal">
      <InFrame at="top">{hasCals && <button className="new-btn ripple" onClick={() => newOn()} title="Neuer Termin (N)"><Plus size={24} />Termin</button>}</InFrame>
      <InFrame at="fab">{hasCals && query === null && <button className="fab" aria-label="Neuer Termin" onClick={() => newOn()}><Plus size={24} /></button>}</InFrame>
      <InFrame at="side">
        {ready && hasCals && <>
          <MiniMonth anchor={anchor} view={view} today={today} itemsIn={itemsIn} paint={paint} onPick={pickDay} />
          <CalendarList onToggle={toggle} groups={[{ title: "Meine Kalender", rows: own.map(row) }, { title: "Familie und andere", rows: [...others.map(row), holRow] }]} />
          {narrow && <Button variant="ghost" className="cal-side-settings" icon={<Settings size={18} />} onClick={() => { closeMenu(); setSettings(true); }}>Einstellungen</Button>}
        </>}
      </InFrame>
      <InFrame at="bar">
        {query !== null ? (
          <div className="cal-bar">
            <div className="hsearch cal-search" role="search">
              <Search size={20} />
              <input autoFocus placeholder="Termine suchen" aria-label="Termine suchen" value={query} onChange={(e) => setQuery(e.target.value)} />
              <button type="button" aria-label="Suche schließen" onClick={() => setQuery(null)}><X size={20} /></button>
            </div>
          </div>
        ) : (
          <div className="cal-bar">
            {!narrow && <Button className="cal-today-btn" title="Heute (T)" onClick={() => go(today)}>Heute</Button>}
            {!phone && <span className="cal-steps">
              <Button variant="ghost" icon={<ChevronLeft size={22} />} aria-label="Zurück" title="Zurück (K)" onClick={() => step(-1)} />
              <Button variant="ghost" icon={<ChevronRight size={22} />} aria-label="Weiter" title="Weiter (J)" onClick={() => step(1)} />
            </span>}
            <h1 className="cal-title" aria-live="polite">{narrow ? title.replace(/ \d{4}(?= –)/, "") : title}</h1>
            <span className="grow" />
            <Button variant="ghost" icon={<Search size={21} />} aria-label="Suchen" title="Suchen (/)" onClick={() => setQuery("")} />
            {narrow ? <Button variant="ghost" className="cal-today-ico" aria-label="Heute" onClick={() => go(today)}><i>{ymd(today).d}</i></Button>
              : <Button variant="ghost" icon={<Settings size={21} />} aria-label="Einstellungen" title="Einstellungen" onClick={() => setSettings(true)} />}
            <ViewMenu shown={shown} narrow={narrow} onPick={setView} />
          </div>
        )}
      </InFrame>

      {error && <div className="cal-error"><Alert>{error}</Alert></div>}
      {!ready ? <Loading label="Kalender werden entschlüsselt…" /> : !hasCals
        ? <Empty icon={<CalendarDays size={26} />} title="Noch kein Kalender" text="Richte in der BCC-Kalender-App deinen Kalender ein – danach erscheint er hier." />
        : query !== null ? <SearchResults query={query} found={found} calName={calName} {...common} />
          : <div className="cal-turn" ref={swipe}>
            <div key={view === "month" ? `m${ymd(anchor).y}-${ymd(anchor).m}` : `${view}${first}`} className={cls("cal-view", turn > 0 && "next", turn < 0 && "prev")}>
              {view === "week" ? <TimeGrid first={first} count={7} phone={phone} top={top} {...common} />
                : view === "day" ? <TimeGrid first={first} count={1} phone={phone} top={top} {...common} />
                  : view === "agenda" ? <AgendaView first={first} days={length} onMore={span < 3 * YEAR ? () => setSpan((s) => s + Math.max(42, s)) : null} {...common} />
                    : phone ? <MonthPocket anchor={anchor} items={items} today={today} paint={paint} onPick={(d) => go(d)}><DayList day={anchor} {...common} /></MonthPocket>
                      : <MonthView anchor={anchor} onTurn={step} onWeek={(d) => { go(d, 0); setView("week"); }} onMore={(day, el) => { const r = el.getBoundingClientRect(); setMore({ day, at: r }); }} {...common} />}
            </div>
          </div>}

      <Layer key={lastCard.current} open={!!card} at={() => card?.at ?? null} label="Termin" onClose={() => setCard(null)} className="cal-event-card">
        {card && c && <EventCard x={card.x} zone={zone} today={today} style={paint(card.x.i.ev)}
          calendar={`${calName(card.x.i.ev.calendar)}${c.cal && c.cal.owner !== store.me ? ` (${cap(c.cal.owner)})` : ""}`}
          repeat={c.series ? describe(c.series.rrule, card.x.first) : null}
          note={c.cal && !mayEdit ? "Diesen Kalender kannst du nur ansehen." : card.x.i.ev.by ? `Zuletzt geändert von ${card.x.i.ev.by === store.me ? "dir" : cap(card.x.i.ev.by)}` : undefined}
          onShow={card.found ? () => { const d = card.x.first; top.current = Math.max(0, card.x.from - 2 * 3600); setCard(null); setQuery(null); go(d, 0); } : undefined}
          onEdit={mayEdit ? () => { const { at } = card; setCard(null); setGhost(null); setEdit({ inst: card.x.i, draft: draftOf(card.x.i, store.list()), at: () => at }); } : undefined}
          onDelete={mayEdit ? () => startDelete(card.x.i) : undefined} onClose={() => setCard(null)} />}
      </Layer>
      <Layer open={!!more} at={() => more?.at ?? null} label="Termine des Tages" onClose={() => setMore(null)} className="cal-more-card">
        {more && <DayCard day={more.day} onClose={() => setMore(null)} {...common} />}
      </Layer>
      {editor.mounted && form && <Editor key={form.draft.id + (form.inst?.orig ?? "")} open={!!edit} store={store} cals={mayWrite} inst={form.inst} draft={form.draft} at={form.at} paint={paint}
        onDraft={(e) => { if (edit && !edit.inst) setGhost(e); }} onClose={close} onConflict={() => setVer((v) => v + 1)} onDelete={() => form.inst && startDelete(form.inst)} onRing={mute ? ring : undefined}
        onSaved={(text) => { close(); toast("ok", text); changed(); }} />}
      <Ask open={!!askDelete} busy={busy} title="Wiederholten Termin löschen" text="Welche Termine der Serie sollen weg?" onClose={() => setAskDelete(null)}
        answers={SCOPES.map(([s, t]) => ({ label: t, run: () => askDelete && doDelete(askDelete, s) }))} />
      <Layer open={settings} modal label="Einstellungen" onClose={() => setSettings(false)} className="cal-settings">
        <h2>Einstellungen</h2>
        <DeviceReminders onHow={() => { setSettings(false); setAsApp(true); }} />
        <label className="cal-field"><span>Feiertage</span>
          <select data-focus className="cal-in" value={state} onChange={(e) => { setState(e.target.value); setPref("bcc-cal-holidays", e.target.value); if (e.target.value !== "off" && hidden.has(HOLIDAYS)) toggle(HOLIDAYS, true); }}>
            <option value="">Nur bundesweite</option>
            {Object.entries(STATES).map(([k, v]) => <option key={k} value={k}>{v}</option>)}
            <option value="off">Keine</option>
          </select></label>
        {!narrow && <><h3>Tastenkürzel</h3><dl>{KEYS.map(([k, t]) => <div key={k}><dt>{k}</dt><dd>{t}</dd></div>)}</dl></>}
        <div className="cal-ask-foot"><Button variant="primary" onClick={() => setSettings(false)}>Fertig</Button></div>
      </Layer>
      <AsAppDialog open={asApp} onClose={() => setAsApp(false)} />
    </div>
  );
}

function ViewMenu({ shown, narrow, onPick }: { shown: (typeof VIEWS)[number]; narrow: boolean; onPick: (v: View) => void }) {
  const [open, setOpen] = useState(false);
  const ref = useRef<HTMLDivElement>(null);
  useLayer(ref, open, () => setOpen(false));
  return (
    <div className="menu-wrap cal-views" ref={ref} tabIndex={-1} onKeyDown={(e) => {
      if (!open || (e.key !== "ArrowDown" && e.key !== "ArrowUp")) return;
      const l = [...ref.current!.querySelectorAll<HTMLElement>("[role=menuitemradio]")], at = l.indexOf(document.activeElement as HTMLElement);
      e.preventDefault(); l[(at + (e.key === "ArrowDown" ? 1 : -1) + l.length) % l.length]?.focus();
    }}>
      {narrow ? <Button variant="ghost" icon={shown.icon} aria-label={`Ansicht: ${shown.label}`} aria-haspopup="menu" aria-expanded={open} onClick={() => setOpen(!open)} />
        : <Button aria-haspopup="menu" aria-expanded={open} title="Ansicht" onClick={() => setOpen(!open)}>{shown.label}<ChevronDown size={18} /></Button>}
      {open && <div className="menu card" role="menu" aria-label="Ansicht">
        {VIEWS.map((x) => (
          <button key={x.v} type="button" role="menuitemradio" aria-checked={x.v === shown.v} data-focus={x.v === shown.v || undefined} onClick={() => { setOpen(false); onPick(x.v); }}>
            {x.icon}{x.label}<span className="grow" />{x.v === shown.v ? <Check size={18} /> : !narrow && <kbd>{x.key}</kbd>}
          </button>
        ))}
      </div>}
    </div>
  );
}
