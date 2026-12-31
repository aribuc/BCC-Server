/** Events below each other: the list of dates, one day (phones and "n weitere") and what the search found. */
import { Fragment, useEffect, useRef } from "react";
import { CalendarSearch, X } from "lucide-react";
import { Button, Empty } from "@ui/components";
import { MONTHS, WD, byTime, hm, lastShown, longDay, onDay, place, shortMonth, type Item } from "./arrange";
import type { Inst } from "./model";
import { Chip, cls, inWords, nameOf, type ViewProps } from "./parts";
import { dow, ymd } from "./time";

type ListProps = Pick<ViewProps, "items" | "today" | "now" | "paint" | "picked" | "onOpen" | "onDay">;

function Row({ x, day, extra, ...p }: { x: Item; day: number; extra?: string } & Pick<ViewProps, "today" | "now" | "paint" | "picked" | "onOpen">) {
  const e = x.i.ev, days = lastShown(x) - x.first + 1;
  const time = e.allDay || (x.bar && day > x.first && day < x.last) ? "Ganztägig" : x.bar ? (day === x.first ? `ab ${hm(x.from)}` : `bis ${hm(x.to)}`) : `${hm(x.from)} – ${hm(x.to)}`;
  const sub = [days > 1 && `Tag ${day - x.first + 1} von ${days}`, e.loc, extra].filter(Boolean).join(" · ");
  return (
    <button type="button" className={cls("cal-tint cal-row", x.i.end <= p.now && "past", p.picked === x.key && "picked")} style={p.paint(e)} aria-label={inWords(x, p.today)}
      onClick={(ev) => p.onOpen(x, ev.currentTarget, ev.clientX)}>
      <span className="cal-row-time">{time}</span>
      <i className="cal-row-bar" />
      <span className="cal-row-text"><strong>{nameOf(e)}</strong>{sub && <small>{sub}</small>}</span>
    </button>
  );
}

/** Day number and weekday at the left edge of a list. */
const DayMark = ({ day, today, onDay: show }: { day: number; today: number; onDay: (d: number) => void }) => (
  <button type="button" className={cls("cal-mark", day === today && "today")} aria-label={longDay(day, ymd(today).y)} onClick={() => show(day)}>
    <b className="cal-num">{ymd(day).d}</b><span>{day === today ? "Heute" : `${WD[dow(day) - 1]}, ${shortMonth(ymd(day).m)}`}</span>
  </button>
);

export function AgendaView({ first, days, onMore, ...p }: ListProps & { first: number; days: number; onMore: (() => void) | null }) {
  const end = useRef<HTMLDivElement>(null);
  const more = useRef(onMore);
  more.current = onMore;
  // the next weeks come by themselves when the end of the list gets near
  useEffect(() => {
    const el = end.current;
    if (!el) return;
    const io = new IntersectionObserver((l) => { if (l.some((x) => x.isIntersecting)) more.current?.(); }, { rootMargin: "400px" });
    io.observe(el);
    return () => io.disconnect();
  }, [days]);
  const list: [number, Item[]][] = [];
  for (let d = first; d < first + days; d++) {
    const l = onDay(p.items, d).sort(byTime);
    if (l.length || d === p.today) list.push([d, l]);
  }
  let month = ymd(first).m;
  return (
    <div className="cal-scroll cal-list" tabIndex={-1}>
      {!list.length && !onMore && <Empty icon={<CalendarSearch size={26} />} title="Keine Termine" text="In den nächsten Jahren steht hier nichts an." />}
      {list.map(([d, l]) => {
        const { m, y } = ymd(d), head = m !== month;
        month = m;
        return (
          <Fragment key={d}>
            {head && <h2 className="cal-list-month">{MONTHS[m - 1]} {y}</h2>}
            <section className="cal-day-rows" aria-label={longDay(d, ymd(p.today).y)}>
              <DayMark day={d} today={p.today} onDay={p.onDay} />
              <div>{l.length ? l.map((x) => <Row key={x.key} x={x} day={d} {...p} />) : <p className="cal-none">Heute steht nichts an.</p>}</div>
            </section>
          </Fragment>
        );
      })}
      {onMore && <div ref={end} className="cal-list-end"><Button variant="ghost" onClick={onMore}>Weitere Termine anzeigen</Button></div>}
    </div>
  );
}

/** The chosen day below the small month. */
export function DayList({ day, ...p }: ListProps & { day: number }) {
  const l = onDay(p.items, day).sort(byTime);
  return (
    <div className="cal-day-list" key={day}>
      <h2>{longDay(day, ymd(p.today).y)}{day === p.today && <em>Heute</em>}</h2>
      {l.length ? l.map((x) => <Row key={x.key} x={x} day={day} {...p} />) : <p className="cal-none">Nichts geplant</p>}
    </div>
  );
}

/** All events of a day, for "n weitere". */
export function DayCard({ day, onClose, ...p }: ListProps & { day: number; onClose: () => void }) {
  return (
    <div className="cal-day-card">
      <Button variant="ghost" size="sm" icon={<X size={18} />} aria-label="Schließen" onClick={onClose} />
      <button type="button" className={cls("cal-day-card-head", day === p.today && "today")} title="Tag anzeigen" onClick={() => p.onDay(day)}>
        <span>{WD[dow(day) - 1]}</span><b className="cal-num">{ymd(day).d}</b>
      </button>
      <div>{onDay(p.items, day).sort(byTime).map((x) => <Chip key={x.key} x={x} left={x.first < day} right={lastShown(x) > day} {...p} />)}</div>
    </div>
  );
}

export function SearchResults({ query, found, zone, calName, ...p }: Omit<ListProps, "items"> & {
  query: string; found: { next: Inst[]; past: Inst[] }; zone: string; calName: (id: string) => string;
}) {
  const rows = (l: Inst[]) => l.map((i) => place(i, zone)).map((x) => (
    <section key={x.key} className="cal-day-rows found">
      <button type="button" className={cls("cal-mark", x.first === p.today && "today")} aria-label={longDay(x.first)} onClick={() => p.onDay(x.first)}>
        <b className="cal-num">{ymd(x.first).d}</b><span>{WD[dow(x.first) - 1]}, {shortMonth(ymd(x.first).m)} {ymd(x.first).y}</span>
      </button>
      <div><Row x={x} day={x.first} extra={calName(x.i.ev.calendar)} {...p} /></div>
    </section>
  ));
  const none = !found.next.length && !found.past.length;
  return (
    <div className="cal-scroll cal-list" tabIndex={-1}>
      {none && <Empty icon={<CalendarSearch size={26} />} title={query.trim() ? "Nichts gefunden" : "Wonach suchst du?"}
        text={query.trim() ? "Versuch es mit einem anderen Wort oder blende weitere Kalender ein." : "Gesucht wird in Titel, Ort, Beschreibung und Kalendername."} />}
      {found.next.length > 0 && <><h2 className="cal-list-month">Ab heute</h2>{rows(found.next)}</>}
      {found.past.length > 0 && <><h2 className="cal-list-month">Früher</h2>{rows(found.past.slice(0, 200))}</>}
    </div>
  );
}
