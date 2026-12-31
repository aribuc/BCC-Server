/** Day and week: whole days as bars on top, below them the hours with the events as blocks. Drawing on free space makes a new event. */
import { useLayoutEffect, useMemo, useRef, useState } from "react";
import type { CSSProperties, MutableRefObject, PointerEvent as Pointer, ReactNode } from "react";
import { ChevronDown } from "lucide-react";
import { WD, blocks, drawn, fit, hm, lanes, longDay, weekNumber, type Block } from "./arrange";
import { justClosed } from "./layer";
import { Chip, GHOST, cls, ghostName, inWords, nameOf, type NewSlot, type ViewProps } from "./parts";
import { dow, local, ymd } from "./time";

const HALF = 1800;
/** Bars above the hours before "n weitere". */
const BARS = 3;

export function TimeGrid({ first, count, phone, top, ...p }: ViewProps & {
  first: number; count: number; phone: boolean;
  /** the time at the upper edge in seconds, kept while turning pages; null = not scrolled yet */
  top: MutableRefObject<number | null>;
}) {
  const hour = phone ? 56 : 48;
  const days = useMemo(() => Array.from({ length: count }, (_, k) => first + k), [first, count]);
  const [all, setAll] = useState(false);
  const bars = useMemo(() => lanes([...p.items, ...(p.ghost ? [p.ghost] : [])].filter((x) => x.bar), first, count), [p.items, p.ghost, first, count]);
  const more = bars.some((s) => s.lane >= BARS);
  const { shown, hidden } = useMemo(() => fit(bars, count, all ? Infinity : BARS), [bars, count, all]);
  const nowSec = local(p.now, p.zone).sec;
  const nowHere = p.today >= first && p.today < first + count;

  const scroller = useRef<HTMLDivElement>(null);
  useLayoutEffect(() => {
    const el = scroller.current;
    if (!el) return;
    top.current ??= nowHere ? Math.max(0, nowSec - 2 * 3600) : 7 * 3600;
    el.scrollTop = (top.current / 3600) * hour;
    // only when it appears: afterwards the reader scrolls
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  // an event that gets the keyboard focus must not end up behind the sticky heads
  useLayoutEffect(() => {
    const el = scroller.current;
    if (el) el.style.scrollPaddingTop = `${(el.firstElementChild as HTMLElement).offsetHeight + 8}px`;
  }, [shown, phone, count]);

  // ---------------------------------------------------------- new events: draw with the mouse or tap
  const cols = useRef<HTMLDivElement>(null);
  const from = useRef<{ day: number; sec: number; y: number } | null>(null);
  const touch = useRef(false);
  const [draw, setDraw] = useState<{ day: number; from: number; to: number } | null>(null);
  const spot = (e: { clientX: number; clientY: number }) => {
    const r = cols.current!.getBoundingClientRect();
    const col = Math.min(count - 1, Math.max(0, Math.floor(((e.clientX - r.left) / r.width) * count)));
    return { day: first + col, sec: Math.min(86_400, Math.max(0, ((e.clientY - r.top) / hour) * 3600)) };
  };
  const click = ({ day, sec }: { day: number; sec: number }) => {
    const a = Math.min(86_400 - HALF, Math.floor(sec / HALF) * HALF);
    p.onNew({ day, from: a, to: Math.min(86_400, a + 3600) });
  };
  const free = (e: { target: EventTarget }) => !(e.target as Element).closest(".cal-block") && !justClosed();
  const down = (e: Pointer<HTMLDivElement>) => {
    touch.current = e.pointerType === "touch";
    if (e.button !== 0 || touch.current || !free(e)) return;
    from.current = { ...spot(e), y: e.clientY };
    e.currentTarget.setPointerCapture(e.pointerId);
  };
  const move = (e: Pointer<HTMLDivElement>) => {
    const s = from.current, el = scroller.current;
    if (!s || !el || (!draw && Math.abs(e.clientY - s.y) < 5)) return;
    const r = el.getBoundingClientRect();
    if (e.clientY > r.bottom - 24) el.scrollTop += 14; else if (e.clientY < r.top + 90) el.scrollTop -= 14;
    setDraw({ day: s.day, ...drawn(s.sec, spot(e).sec) });
  };
  const up = () => {
    const s = from.current;
    from.current = null;
    setDraw(null);
    if (s) { if (draw) p.onNew(draw); else click(s); }
  };

  const ghost = p.ghost && !p.ghost.bar ? p.ghost : null;
  return (
    <div className={cls("cal-grid", count === 1 && "one", phone && "small")} style={{ "--n": count, "--hour": `${hour}px` } as CSSProperties}>
      <div className="cal-scroll" ref={scroller} tabIndex={-1} onScroll={(e) => { top.current = (e.currentTarget.scrollTop / hour) * 3600; }}>
        <div className="cal-heads">
          <div className="cal-kw" title={`Kalenderwoche ${weekNumber(first)}`}>KW {weekNumber(first)}</div>
          {days.map((d) => (
            <div key={d} className={cls("cal-head", d === p.today && "today", dow(d) > 5 && "weekend")}>
              <span>{WD[dow(d) - 1]}</span>
              <button type="button" className="cal-num" aria-label={longDay(d, ymd(p.today).y)} aria-current={d === p.today ? "date" : undefined}
                onClick={() => p.onDay(d)}>{ymd(d).d}</button>
            </div>
          ))}
          <div className="cal-whole-label">
            {more ? <button type="button" aria-expanded={all} aria-label={all ? "Weniger ganztägige Termine" : "Alle ganztägigen Termine"} onClick={() => setAll(!all)}><ChevronDown size={18} /></button>
              : !phone && <span>ganztägig</span>}
          </div>
          <WholeDays first={first} count={count} onNew={p.onNew}>
            {shown.map((s) => <Chip key={s.item.key} x={s.item} left={s.left} right={s.right} {...p} style={{ gridColumn: `${s.from + 1} / ${s.to + 2}`, gridRow: s.lane + 1 }} />)}
            {hidden.map((n, c) => n > 0 && (
              <button key={`m${c}`} type="button" className="cal-more" style={{ gridColumn: c + 1, gridRow: BARS }} onClick={() => setAll(true)}>{phone ? `+${n}` : `${n} weitere`}</button>
            ))}
          </WholeDays>
        </div>
        <div className="cal-body">
          <div className="cal-hours" aria-hidden="true">
            {Array.from({ length: 23 }, (_, h) => h + 1).map((h) => (
              <span key={h} style={{ top: h * hour }} className={nowHere && Math.abs(nowSec - h * 3600) < 900 ? "covered" : ""}>{hm(h * 3600)}</span>
            ))}
            {nowHere && <b style={{ top: (nowSec / 3600) * hour }}>{hm(nowSec)}</b>}
          </div>
          <div className="cal-cols" ref={cols} onPointerDown={down} onPointerMove={move} onPointerUp={up} onPointerCancel={() => { from.current = null; setDraw(null); }}
            onClick={(e) => { if (touch.current && free(e)) click(spot(e)); }}>
            {days.map((d) => (
              <div key={d} className={cls("cal-col", d === p.today && "today", dow(d) > 5 && "weekend")} role="group" aria-label={longDay(d, ymd(p.today).y)}>
                <div className="cal-stage">
                  {blocks(p.items, d).map((b) => <EventBlock key={b.item.key} b={b} hour={hour} {...p} />)}
                  {ghost && blocks([ghost], d).map((b) => <EventBlock key={GHOST} b={b} hour={hour} {...p} />)}
                  {draw?.day === d && <div className="cal-block cal-ghost plain" style={{ top: (draw.from / 3600) * hour, height: ((draw.to - draw.from) / 3600) * hour - 2, left: 0, right: 0 }}>
                    <strong>Neuer Termin</strong><span>{hm(draw.from)} – {hm(draw.to)}</span>
                  </div>}
                </div>
                {d === p.today && <div className="cal-now" style={{ top: (nowSec / 3600) * hour }} />}
              </div>
            ))}
          </div>
        </div>
      </div>
    </div>
  );
}

function EventBlock({ b, hour, ...p }: { b: Block; hour: number } & Pick<ViewProps, "paint" | "today" | "now" | "picked" | "onOpen">) {
  const x = b.item, e = x.i.ev, height = Math.max(18, ((b.to - b.from) / 3600) * hour - 2), flat = height < 43, ghost = x.key === GHOST;
  const time = b.cutTop ? `bis ${hm(x.to)}` : hm(x.from);
  const look = cls("cal-tint", "cal-block", flat && "flat", b.cutTop && "cut-t", b.cutEnd && "cut-b", !ghost && x.i.end <= p.now && "past",
    p.picked === x.key && "picked", ghost && "cal-ghost");
  const style = { ...p.paint(e), top: (b.from / 3600) * hour, height, left: `${(b.col / b.cols) * 100}%`, width: `calc(${(b.span / b.cols) * 100}% - 2px)`,
    "--lines": Math.max(1, Math.floor((height - 24) / 17)) } as CSSProperties;
  const inside = <>
    <strong>{ghost ? ghostName(e) : nameOf(e)}{flat && <small>, {time}</small>}</strong>
    {!flat && <span>{time}{!b.cutTop && <i className="cal-until"> – {hm(x.to)}</i>}</span>}
    {height >= 62 && e.loc && <span>{e.loc}</span>}
  </>;
  return ghost ? <div className={look} style={style}>{inside}</div>
    : <button type="button" className={look} style={style} aria-label={inWords(x, p.today)} title={inWords(x, p.today)} onClick={(ev) => p.onOpen(x, ev.currentTarget, ev.clientX)}>{inside}</button>;
}

/** The row for whole days: a click makes an event for that day, drawing one over several days. */
function WholeDays({ first, count, onNew, children }: { first: number; count: number; onNew: (s: NewSlot) => void; children: ReactNode }) {
  const ref = useRef<HTMLDivElement>(null);
  const from = useRef<number | null>(null), touch = useRef(false);
  const [draw, setDraw] = useState<[number, number] | null>(null);
  const at = (x: number) => { const r = ref.current!.getBoundingClientRect(); return first + Math.min(count - 1, Math.max(0, Math.floor(((x - r.left) / r.width) * count))); };
  const free = (e: { target: EventTarget }) => e.target === ref.current && !justClosed();
  return (
    <div className="cal-whole" ref={ref}
      onPointerDown={(e) => {
        touch.current = e.pointerType === "touch";
        if (e.button !== 0 || touch.current || !free(e)) return;
        from.current = at(e.clientX);
        e.currentTarget.setPointerCapture(e.pointerId);
      }}
      onPointerMove={(e) => { const a = from.current, b = at(e.clientX); if (a !== null && (a !== b || draw)) setDraw([Math.min(a, b), Math.max(a, b)]); }}
      onPointerUp={() => { const a = from.current; from.current = null; setDraw(null); if (a !== null) onNew({ day: draw?.[0] ?? a, last: draw?.[1] ?? a }); }}
      onPointerCancel={() => { from.current = null; setDraw(null); }}
      onClick={(e) => { if (touch.current && free(e)) onNew({ day: at(e.clientX), last: at(e.clientX) }); }}>
      {children}
      {draw && <div className="cal-chip full cal-ghost plain" style={{ gridColumn: `${draw[0] - first + 1} / ${draw[1] - first + 2}`, gridRow: 1 }}>Neuer Termin</div>}
    </div>
  );
}
