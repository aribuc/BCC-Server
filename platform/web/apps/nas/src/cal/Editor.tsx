/** Create or change an event: title, time, repetition, reminders, place, description, calendar; for a series it asks how far the change reaches. */
import { useEffect, useRef, useState } from "react";
import type { CSSProperties, FormEvent, ReactNode } from "react";
import { AlignLeft, Bell, CalendarDays, Clock, MapPin, Repeat, Trash2, X } from "lucide-react";
import { Button, useToast } from "@ui/components";
import { MONTHS, duration, hm, reminderText, weekday, type Box } from "./arrange";
import { Ask, Layer } from "./layer";
import type { Cal, Ev, Inst } from "./model";
import { cap } from "./parts";
import { device } from "./push";
import { describe, parseRule } from "./recurrence";
import { save, seriesOf, type Change, type Scope } from "./series";
import type { CalStore } from "./store";
import { dayOf, deviceZone, dow, isoDay, local, ymd, zoned } from "./time";

type Freq = "" | "DAILY" | "WEEKLY" | "MONTHLY" | "YEARLY" | "keep";
/** Reminders of a new event, as in the calendar app: 30 minutes before, for whole days the evening before at 17:00. */
export const remindersFor = (allDay: boolean) => [allDay ? 420 : 30];

/** The choices of the calendar app (Editor.kt), in minutes before the start; whole days: before midnight, negative = on the day itself. */
const TIMED = [0, 5, 10, 15, 30, 60, 120, 1440, 2880, 10080], WHOLE = [-540, 420, 900, 2340, 9540];
const MOST = 40320;

const parseHm = (s: string) => { const [h, m] = s.split(":").map(Number); return (h || 0) * 3600 + (m || 0) * 60; };
const parseDay = (s: string) => { const [y, m, d] = s.split("-").map(Number); return dayOf(y, m, d); };
/** A reminder that is being typed ("Benutzerdefiniert …"): minutes, or for whole days a number of days and the time. */
interface Typed { n: string; at: string }
const typedMinutes = (t: Typed | null, allDay: boolean): number | null => {
  const m = !t || t.n === "" ? null : allDay ? Number(t.n) * 1440 - parseHm(t.at) / 60 : Number(t.n);
  return m === null || m > MOST ? null : m;
};
const ordered = (l: number[]) => [...new Set(l)].sort((a, b) => a - b);
const Row = ({ icon, children, top }: { icon: ReactNode; children: ReactNode; top?: boolean }) => <div className={`cal-line ${top ? "top" : ""}`}>{icon}<div>{children}</div></div>;

export function Editor({ open, store, cals, inst, draft, at, paint, onDraft, onClose, onSaved, onConflict, onDelete, onRing }: {
  /** false while it closes */
  open: boolean;
  store: CalStore;
  /** calendars one may write to */
  cals: Cal[];
  /** null = a new event */
  inst: Inst | null; draft: Ev; at?: () => Box | null; paint: (e: Ev) => CSSProperties;
  /** what it would look like now, for the preview in the calendar */
  onDraft: (e: Ev) => void;
  onClose: () => void; onSaved: (text: string) => void; onConflict: () => void; onDelete: () => void;
  /** in the app of an iPad or iPhone that does not give reminders yet: switch them on */
  onRing?: () => void;
}) {
  const toast = useToast();
  const tz = draft.tz;
  const s0 = draft.allDay ? { day: draft.start, sec: 9 * 3600 } : local(draft.start, tz);
  const e0 = draft.allDay ? { day: draft.end - 1, sec: 10 * 3600 } : local(draft.end, tz);
  const rule = parseRule(draft.rrule, tz);
  const simple = rule && rule.interval === 1 && rule.count === null && rule.until === null && !rule.byMonthDay.length && !rule.byMonth.length
    && (rule.freq === "WEEKLY" ? rule.byDay.length === 0 || (rule.byDay.length === 1 && rule.byDay[0][0] === 0 && rule.byDay[0][1] === dow(s0.day)) : !rule.byDay.length);
  const [f, setF] = useState(() => {
    // the same number of minutes means something else for whole days, so both kinds have their own list; none stays none
    const list = (allDay: boolean) => (allDay === draft.allDay ? draft.reminders : !inst || draft.reminders.length ? remindersFor(allDay) : []);
    return {
      title: draft.title, loc: draft.loc, desc: draft.desc, calendar: draft.calendar, allDay: draft.allDay,
      sd: isoDay(s0.day), st: hm(s0.sec), ed: isoDay(e0.day), et: hm(e0.sec), repeat: (!rule ? "" : simple ? rule.freq : "keep") as Freq,
      timed: ordered(list(false)), whole: ordered(list(true)), typed: null as Typed | null,
    };
  });
  const start0 = useRef(f);
  // the line about it stays once they are switched on, so nothing moves
  const muted = useRef(false);
  if (onRing) muted.current = true;
  /** the last complete start day: while a date is typed the field is empty at times, and the end still has to follow */
  const lastDay = useRef(s0.day);
  const [ask, setAsk] = useState<"series" | "drop" | null>(null);
  const [busy, setBusy] = useState(false);
  const series = inst ? seriesOf(inst, store.list()) : null;
  const set = (p: Partial<typeof f>) => setF((x) => ({ ...x, ...p }));
  /** The page syncs while the form is open, so the store knows the newest version and would not notice that this form started
   *  from an older one: saving would silently undo what another device changed. */
  const versions = () => (inst ? [inst.ev.id, series?.id ?? ""].map((id) => store.events.get(id)?.seq).join() : "");
  const started = useRef(versions());
  /** What the last try wanted to write: a second one after a lost connection writes the same, not another copy with a new id. */
  const tried = useRef<{ what: string; changes: Change[] } | null>(null);

  const build = (): Ev | null => {
    const sd = parseDay(f.sd), ed = parseDay(f.ed);
    if (Number.isNaN(sd) || Number.isNaN(ed)) return null;
    let start: number, end: number;
    if (f.allDay) { start = sd; end = Math.max(sd, ed) + 1; }
    else {
      start = zoned(sd, parseHm(f.st), tz); end = zoned(ed, parseHm(f.et), tz);
      if (end <= start) end = start + 3600_000;
    }
    const typed = typedMinutes(f.typed, f.allDay), reminders = f.allDay ? f.whole : f.timed;
    const rrule = f.repeat === "keep" ? draft.rrule : f.repeat === "" ? null : f.repeat === "WEEKLY"
      ? `FREQ=WEEKLY;BYDAY=${["MO", "TU", "WE", "TH", "FR", "SA", "SU"][dow(sd) - 1]}` : `FREQ=${f.repeat}`;
    return { ...draft, title: f.title.trim(), loc: f.loc.trim(), desc: f.desc, calendar: f.calendar, allDay: f.allDay, start, end, rrule,
      reminders: typed === null ? reminders : ordered([...reminders, typed]) };
  };
  const now = build();
  const report = useRef(onDraft);
  report.current = onDraft;
  // eslint-disable-next-line react-hooks/exhaustive-deps
  useEffect(() => { const e = build(); if (e) report.current(e); }, [f]);

  const store1 = async (scope: Scope) => {
    if (!now) { toast("bad", "Bitte ein gültiges Datum eingeben."); return; }
    if (f.typed?.n && typedMinutes(f.typed, f.allDay) === null) { setAsk(null); toast("bad", tooMuch(f.allDay)); return; }
    if (versions() !== started.current) {
      started.current = versions();
      setAsk(null); onConflict();
      toast("bad", "Der Termin wurde inzwischen auf einem anderen Gerät geändert. Speichere noch einmal, wenn deine Fassung gelten soll.");
      return;
    }
    setBusy(true);
    try {
      const what = JSON.stringify([scope, now]);
      if (tried.current?.what !== what) tried.current = { what, changes: inst ? save(inst, now, scope, store.list()) : [{ put: now }] };
      await store.apply(tried.current.changes);
      onSaved(inst ? "Termin gespeichert." : "Termin angelegt.");
    } catch (e) {
      toast("bad", (e as Error).message);
      started.current = versions();                            // a part may be written already
      if ((e as { status?: number }).status === 409) onConflict();
    } finally { setBusy(false); setAsk(null); }
  };
  const submit = (e: FormEvent) => { e.preventDefault(); if (busy) return; if (series) setAsk("series"); else store1("all"); };
  const changed = JSON.stringify(f) !== JSON.stringify(start0.current);
  const leave = () => { if (busy) return; if (changed) setAsk("drop"); else onClose(); };

  const sd = parseDay(f.sd);
  const label = (r: Freq): string => {
    if (Number.isNaN(sd)) return r;
    const { d, m } = ymd(sd);
    return { "": "Einmalig", DAILY: "Täglich", WEEKLY: `Wöchentlich am ${weekday(sd)}`, MONTHLY: `Monatlich am ${d}.`, YEARLY: `Jährlich am ${d}. ${MONTHS[m - 1]}`, keep: describe(draft.rrule, s0.day) }[r];
  };
  const tooEarly = !f.allDay && !!now && zoned(parseDay(f.ed), parseHm(f.et), tz) <= now.start;

  return (
    <Layer open={open} at={at} label={inst ? "Termin bearbeiten" : "Neuer Termin"} onClose={leave} className="cal-editor">
      <form onSubmit={submit} className="cal-edit cal-tint" style={now ? paint(now) : undefined}>
        <div className="cal-edit-top"><span>{inst ? "Termin bearbeiten" : "Neuer Termin"}</span>
          <Button type="button" variant="ghost" icon={<X size={20} />} aria-label="Schließen" onClick={leave} /></div>
        <div className="cal-line title"><i className="cal-shape" />
          <input data-focus className="cal-title-in" placeholder="Was steht an?" aria-label="Titel" value={f.title} maxLength={500} autoComplete="off" onChange={(e) => set({ title: e.target.value })} /></div>
        <Row icon={<Clock size={19} />} top>
          <div className={`cal-when ${f.allDay ? "whole" : ""}`}>
            <span>Beginn</span>
            <input className="cal-in" type="date" aria-label="Beginn, Datum" value={f.sd} required onChange={(e) => {
              const nd = e.target.value, delta = parseDay(nd) - lastDay.current;
              if (!Number.isNaN(delta)) lastDay.current += delta;
              set({ sd: nd, ed: Number.isNaN(delta) ? f.ed : isoDay(parseDay(f.ed) + delta) });
            }} />
            {!f.allDay && <input className="cal-in" type="time" aria-label="Beginn, Uhrzeit" value={f.st} required onChange={(e) => {
              const end = parseHm(f.et) + parseHm(e.target.value) - parseHm(f.st);
              set({ st: e.target.value, ...(f.sd === f.ed && end > 0 && end < 86400 ? { et: hm(end) } : {}) });
            }} />}
            <span>Ende</span>
            <input className="cal-in" type="date" aria-label="Ende, Datum" value={f.ed} min={f.sd} required onChange={(e) => set({ ed: e.target.value })} />
            {!f.allDay && <input className="cal-in" type="time" aria-label="Ende, Uhrzeit" value={f.et} required onChange={(e) => set({ et: e.target.value })} />}
          </div>
          <div className="cal-when-foot">
            <label className="cal-switch"><input type="checkbox" role="switch" checked={f.allDay} onChange={(e) => set({ allDay: e.target.checked, typed: null })} /><i />Ganztägig</label>
            {now && <span className="faint">{tooEarly ? "Ende vor Beginn: wird 1 Std." : f.allDay ? (now.end - now.start === 1 ? "1 Tag" : `${now.end - now.start} Tage`) : duration(now.end - now.start)}</span>}
          </div>
          {!f.allDay && tz !== deviceZone() && <small>Uhrzeiten in der Zeitzone {tz.replace(/_/g, " ")}</small>}
        </Row>
        <Row icon={<Repeat size={19} />}>
          <select className="cal-in" aria-label="Wiederholung" value={f.repeat} onChange={(e) => set({ repeat: e.target.value as Freq })}>
            {(["", "DAILY", "WEEKLY", "MONTHLY", "YEARLY"] as Freq[]).map((r) => <option key={r} value={r}>{label(r)}</option>)}
            {draft.rrule && !simple && <option value="keep">{label("keep")}</option>}
          </select>
        </Row>
        <Row icon={<Bell size={19} />} top>
          <Reminders list={f.allDay ? f.whole : f.timed} allDay={f.allDay} typed={f.typed} onTyped={(typed) => set({ typed })}
            onChange={(l) => set({ [f.allDay ? "whole" : "timed"]: ordered(l), typed: null })} />
          {muted.current && (f.allDay ? f.whole : f.timed).length > 0 && <div className="cal-rem-mute">
            {`Dieses ${device()} meldet sich ${onRing ? "noch nicht" : "jetzt"}.`}{onRing && <Button type="button" variant="ghost" onClick={onRing}>Einschalten</Button>}
          </div>}
        </Row>
        <Row icon={<MapPin size={19} />}><input className="cal-in" placeholder="Ort" aria-label="Ort" value={f.loc} maxLength={500} autoComplete="off" onChange={(e) => set({ loc: e.target.value })} /></Row>
        <Row icon={<AlignLeft size={19} />} top><textarea className="cal-in" rows={2} placeholder="Beschreibung" aria-label="Beschreibung" value={f.desc} onChange={(e) => set({ desc: e.target.value })} /></Row>
        <Row icon={<CalendarDays size={19} />}>
          <select className="cal-in" aria-label="Kalender" value={f.calendar} onChange={(e) => set({ calendar: e.target.value })}>
            {cals.map((c) => <option key={c.id} value={c.id}>{c.name}{c.owner !== store.me ? ` (${cap(c.owner)})` : ""}</option>)}
          </select>
        </Row>
        <div className="cal-edit-foot">
          {inst && <Button type="button" variant="ghost" className="danger-text" icon={<Trash2 size={17} />} disabled={busy} aria-label="Löschen" onClick={onDelete}><span>Löschen</span></Button>}
          <span className="grow" />
          <Button type="button" variant="ghost" disabled={busy} onClick={leave}>Abbrechen</Button>
          <Button type="submit" variant="primary" loading={busy}>Speichern</Button>
        </div>
      </form>
      <Ask open={ask === "series"} busy={busy} title="Wiederholten Termin ändern" text="Welche Termine der Serie sollen sich ändern?" onClose={() => setAsk(null)}
        answers={SCOPES.map(([s, t]) => ({ label: t, variant: s === "this" ? "primary" : "secondary", run: () => store1(s) }))} />
      <Ask open={ask === "drop"} title="Änderungen verwerfen?" text="Der Termin ist noch nicht gespeichert." onClose={() => setAsk(null)}
        answers={[{ label: "Verwerfen", variant: "danger", run: onClose }]} />
    </Layer>
  );
}
const tooMuch = (allDay: boolean) => `Bitte eine Zahl zwischen 0 und ${allDay ? MOST / 1440 : MOST}.`;
/** Reminders with the choices and words of the calendar app. What is typed counts at once, also without a tap on "Hinzufügen". */
function Reminders({ list, allDay, typed, onChange, onTyped }: {
  list: number[]; allDay: boolean; typed: Typed | null; onChange: (l: number[]) => void; onTyped: (t: Typed | null) => void;
}) {
  const minutes = typedMinutes(typed, allDay), add = () => { if (minutes !== null) onChange([...list, minutes]); };
  return (
    <div className="cal-rems">
      {list.map((m) => (
        <div key={m} className="cal-rem"><span>{reminderText(m, allDay)}</span>
          <Button type="button" variant="ghost" icon={<X size={18} />} aria-label={`${reminderText(m, allDay)}: entfernen`} title="Entfernen" onClick={() => onChange(list.filter((x) => x !== m))} /></div>
      ))}
      {!typed ? (
        <select className="cal-in" aria-label="Erinnerung hinzufügen" value="" onChange={(e) => {
          if (e.target.value === "own") onTyped({ n: "", at: "09:00" }); else onChange([...list, Number(e.target.value)]);
        }}>
          <option value="" disabled hidden>Erinnerung hinzufügen</option>
          {(allDay ? WHOLE : TIMED).filter((m) => !list.includes(m)).map((m) => <option key={m} value={m}>{reminderText(m, allDay)}</option>)}
          <option value="own">Benutzerdefiniert …</option>
        </select>
      ) : <>
        <div className="cal-rem-own" onKeyDown={(e) => { if (e.key === "Enter") { e.preventDefault(); add(); } }}>
          <input autoFocus className="cal-in" inputMode="numeric" autoComplete="off" aria-label={allDay ? "Tage vorher" : "Minuten vorher"} value={typed.n}
            onChange={(e) => onTyped({ ...typed, n: e.target.value.replace(/\D/g, "").slice(0, 5) })} />
          <span>{allDay ? "Tage vorher um" : "Minuten vorher"}</span>
          {allDay && <input className="cal-in" type="time" aria-label="Uhrzeit der Erinnerung" value={typed.at} onChange={(e) => onTyped({ ...typed, at: e.target.value })} />}
          <Button type="button" disabled={typed.n !== "" && minutes === null} onClick={typed.n ? add : () => onTyped(null)}>{typed.n ? "Hinzufügen" : "Abbrechen"}</Button>
        </div>
        {typed.n && minutes === null && <small className="cal-rem-bad" role="alert">{tooMuch(allDay)}</small>}
      </>}
    </div>
  );
}
/** How far a change of a series reaches. */
export const SCOPES: [Scope, string][] = [["this", "Nur diesen Termin"], ["following", "Diesen und alle folgenden"], ["all", "Alle Termine der Serie"]];
