/** The sidebar of the calendar: a small month to jump around and the calendars to show or hide. */
import { useEffect, useMemo, useRef, useState } from "react";
import type { CSSProperties, KeyboardEvent } from "react";
import { Check, ChevronLeft, ChevronRight, Eye } from "lucide-react";
import { Button } from "@ui/components";
import { WD, longDay, monthWeeks, titleOf, type Item, type View } from "./arrange";
import { dotsOf } from "./MonthView";
import { cls } from "./parts";
import { addMonths, dayOf, dow, ymd } from "./time";
import type { Ev } from "./model";

export function MiniMonth({ anchor, view, today, itemsIn, paint, onPick }: {
  anchor: number; view: View; today: number; itemsIn: (first: number, days: number) => Item[]; paint: (e: Ev) => CSSProperties; onPick: (day: number) => void;
}) {
  const firstOf = (d: number) => dayOf(ymd(d).y, ymd(d).m, 1);
  const [page, setPage] = useState(() => firstOf(anchor));
  useEffect(() => setPage(firstOf(anchor)), [anchor]);
  const weeks = useMemo(() => monthWeeks(page, true), [page]);
  const items = useMemo(() => itemsIn(weeks[0], 42), [itemsIn, weeks]);
  const grid = useRef<HTMLDivElement>(null);
  const month = ymd(page).m;
  /** the one day the Tab key reaches; the arrow keys go on from there */
  const stop = anchor >= weeks[0] && anchor < weeks[0] + 42 ? anchor : page;
  const keys = (e: KeyboardEvent) => {
    const by = { ArrowLeft: -1, ArrowRight: 1, ArrowUp: -7, ArrowDown: 7 }[e.key];
    const at = Number((e.target as HTMLElement).dataset.day);
    if (!by || Number.isNaN(at)) return;
    e.preventDefault(); e.stopPropagation();
    if (at + by < weeks[0] || at + by >= weeks[0] + 42 || ymd(at + by).m !== month) setPage(firstOf(at + by));
    requestAnimationFrame(() => grid.current?.querySelector<HTMLElement>(`[data-day="${at + by}"]`)?.focus());
  };
  return (
    <div className="cal-mini">
      <div className="cal-mini-head">
        <strong>{titleOf("month", page)}</strong>
        <Button variant="ghost" size="sm" icon={<ChevronLeft size={18} />} aria-label="Voriger Monat" onClick={() => setPage(addMonths(page, -1))} />
        <Button variant="ghost" size="sm" icon={<ChevronRight size={18} />} aria-label="Nächster Monat" onClick={() => setPage(addMonths(page, 1))} />
      </div>
      <div className="cal-mini-grid" ref={grid} onKeyDown={keys}>
        {WD.map((w) => <span key={w} aria-hidden="true">{w[0]}</span>)}
        {weeks.flatMap((w) => WD.map((_, k) => {
          const d = w + k, inWeek = view === "week" && anchor >= w && anchor < w + 7;
          return (
            <button key={d} type="button" data-day={d} tabIndex={d === stop ? 0 : -1} aria-label={longDay(d, ymd(today).y)} aria-current={d === today ? "date" : undefined}
              className={cls(ymd(d).m !== month && "other", d === today && "today", inWeek && "week", inWeek && dow(d) === 1 && "a", inWeek && dow(d) === 7 && "z", !inWeek && d === anchor && "sel")}
              onClick={() => onPick(d)}>
              <b>{ymd(d).d}</b>
              <span className="cal-dots">{dotsOf(items, d, paint, 3).map((c, i) => <i key={i} className="cal-tint cal-dot" style={c} />)}</span>
            </button>
          );
        }))}
      </div>
    </div>
  );
}

export interface CalRow { id: string; name: string; note?: string; readOnly?: boolean; on: boolean; style: CSSProperties }

export function CalendarList({ groups, onToggle }: { groups: { title: string; rows: CalRow[] }[]; onToggle: (id: string, on: boolean) => void }) {
  return (
    <div className="cal-lists">
      {groups.filter((g) => g.rows.length).map((g) => (
        <section key={g.title} aria-label={g.title}>
          <h2>{g.title}</h2>
          {g.rows.map((c) => (
            <label key={c.id} className="cal-check cal-tint" style={c.style}>
              <input type="checkbox" checked={c.on} onChange={(e) => onToggle(c.id, e.target.checked)} />
              <span className="cal-box"><Check size={14} strokeWidth={3.4} /></span>
              <span className="cal-check-name">{c.name}{c.note && <small>{c.note}</small>}</span>
              {c.readOnly && <Eye size={15} aria-label="Nur ansehen" />}
            </label>
          ))}
        </section>
      ))}
    </div>
  );
}
