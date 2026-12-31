/** Month: bars over the days, lines with time and title, "n weitere" for the rest. On phones: small with dots, the chosen day below. */
import { useLayoutEffect, useMemo, useRef, useState } from "react";
import type { CSSProperties, ReactNode } from "react";
import { WD, byTime, fit, lanes, longDay, monthWeeks, onDay, shortMonth, weekNumber, type Item } from "./arrange";
import { justClosed } from "./layer";
import { Chip, cls, type ViewProps } from "./parts";
import { dow, ymd } from "./time";

/** Height of the day number and of one line, as in cal.css. */
const HEAD = 34, LANE = 24;
let turned = 0, wheel = 0;

export function MonthView({ anchor, onWeek, onMore, onTurn, ...p }: ViewProps & {
  anchor: number; onWeek: (day: number) => void; onMore: (day: number, el: HTMLElement) => void; onTurn: (n: 1 | -1) => void;
}) {
  const { m: month, y } = ymd(anchor);
  // eslint-disable-next-line react-hooks/exhaustive-deps
  const weeks = useMemo(() => monthWeeks(anchor), [month, y]);
  const box = useRef<HTMLDivElement>(null);
  const [room, setRoom] = useState(3);
  useLayoutEffect(() => {
    const el = box.current;
    if (!el) return;
    const put = () => setRoom(Math.max(1, Math.floor((el.scrollHeight / weeks.length - HEAD) / LANE)));
    put();
    const size = new ResizeObserver(put);
    size.observe(el);
    return () => size.disconnect();
  }, [weeks.length]);
  const all = useMemo(() => (p.ghost ? [...p.items, p.ghost] : p.items), [p.items, p.ghost]);

  // a click makes an event on that day, drawing one over several days
  const from = useRef<number | null>(null), touch = useRef(false);
  const [draw, setDraw] = useState<[number, number] | null>(null);
  const at = (e: { clientX: number; clientY: number }) => {
    const el = box.current!, r = el.getBoundingClientRect(), kw = el.querySelector(".cal-wkno")!.clientWidth;
    const c = Math.floor(((e.clientX - r.left - kw) / (el.clientWidth - kw)) * 7), w = Math.floor((e.clientY - r.top + el.scrollTop) / (el.scrollHeight / weeks.length));
    return weeks[Math.min(weeks.length - 1, Math.max(0, w))] + Math.min(6, Math.max(0, c));
  };
  const free = (e: { target: EventTarget }) => !(e.target as Element).closest("button") && !justClosed();

  return (
    <div className="cal-month">
      <div className="cal-month-head"><span>KW</span>{WD.map((w) => <span key={w}>{w}</span>)}</div>
      <div className="cal-weeks" ref={box} style={{ "--rows": weeks.length } as CSSProperties}
        onPointerDown={(e) => {
          touch.current = e.pointerType === "touch";
          if (e.button !== 0 || touch.current || !free(e)) return;
          from.current = at(e);
          e.currentTarget.setPointerCapture(e.pointerId);
        }}
        onPointerMove={(e) => { const a = from.current; if (a === null) return; const b = at(e); if (a !== b || draw) setDraw([Math.min(a, b), Math.max(a, b)]); }}
        onPointerUp={() => { const a = from.current; from.current = null; setDraw(null); if (a !== null) p.onNew(draw && draw[0] !== draw[1] ? { day: draw[0], last: draw[1] } : { day: a }); }}
        onPointerCancel={() => { from.current = null; setDraw(null); }}
        onClick={(e) => { if (touch.current && free(e)) p.onNew({ day: at(e) }); }}
        onWheel={(e) => {
          const el = e.currentTarget;
          if (e.ctrlKey || el.scrollHeight > el.clientHeight + 2 || e.timeStamp - turned < 400) return;
          wheel += e.deltaY;
          if (Math.abs(wheel) > 80) { onTurn(wheel > 0 ? 1 : -1); wheel = 0; turned = e.timeStamp; }
        }}>
        {weeks.map((w) => {
          const { shown, hidden } = fit(lanes(all, w, 7), 7, room);
          return (
            <div key={w} className="cal-week">
              <button type="button" className="cal-wkno" title={`Kalenderwoche ${weekNumber(w)} anzeigen`} aria-label={`Kalenderwoche ${weekNumber(w)}`} onClick={() => onWeek(w)}>{weekNumber(w)}</button>
              {WD.map((_, k) => {
                const d = w + k, { d: n, m } = ymd(d);
                return (
                  <div key={d} className={cls("cal-cell", m !== month && "other", d === p.today && "today", k > 4 && "weekend", draw && d >= draw[0] && d <= draw[1] && "sel")}>
                    <button type="button" className={cls("cal-num", n === 1 && "wide")} aria-label={longDay(d, ymd(p.today).y)} aria-current={d === p.today ? "date" : undefined}
                      onClick={() => p.onDay(d)}>{n === 1 ? `1. ${shortMonth(m)}` : n}</button>
                  </div>
                );
              })}
              <div className="cal-lanes">
                {shown.map((s) => <Chip key={s.item.key} x={s.item} left={s.left} right={s.right} {...p} style={{ gridColumn: `${s.from + 1} / ${s.to + 2}`, gridRow: s.lane + 1 }} />)}
                {hidden.map((n, c) => n > 0 && (
                  <button key={`m${c}`} type="button" className="cal-more" style={{ gridColumn: c + 1, gridRow: room }} onClick={(e) => onMore(w + c, e.currentTarget)}>{n} weitere</button>
                ))}
              </div>
            </div>
          );
        })}
      </div>
    </div>
  );
}

/** Up to `max` different colours of the events on a day, for the dots. */
export function dotsOf(items: Item[], day: number, paint: ViewProps["paint"], max: number): CSSProperties[] {
  const seen = new Map<string, CSSProperties>();
  for (const x of onDay(items, day).sort(byTime)) {
    const c = paint(x.i.ev);
    seen.set(String((c as Record<string, string>)["--m"]), c);
    if (seen.size === max) break;
  }
  return [...seen.values()];
}

export function MonthPocket({ anchor, items, today, paint, onPick, children }: Pick<ViewProps, "items" | "today" | "paint"> & {
  anchor: number; onPick: (day: number) => void; children: ReactNode;
}) {
  const month = ymd(anchor).m;
  return (
    <div className="cal-pocket">
      <div className="cal-pocket-grid">
        {WD.map((w) => <span key={w} className="cal-pocket-wd">{w}</span>)}
        {monthWeeks(anchor).flatMap((w) => WD.map((_, k) => {
          const d = w + k, n = onDay(items, d).length;
          return (
            <button key={d} type="button" className={cls("cal-pocket-day", ymd(d).m !== month && "other", d === today && "today", d === anchor && "sel", dow(d) > 5 && "weekend")}
              aria-label={`${longDay(d, ymd(today).y)}${n ? `, ${n} ${n === 1 ? "Termin" : "Termine"}` : ""}`} aria-current={d === today ? "date" : undefined} aria-pressed={d === anchor} onClick={() => onPick(d)}>
              <b className="cal-num">{ymd(d).d}</b>
              <span className="cal-dots">{dotsOf(items, d, paint, 4).map((c, i) => <i key={i} className="cal-tint cal-dot" style={c} />)}</span>
            </button>
          );
        }))}
      </div>
      {children}
    </div>
  );
}
