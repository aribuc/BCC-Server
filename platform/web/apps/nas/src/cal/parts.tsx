/** What the views of the calendar have in common. */
import type { CSSProperties, ReactNode } from "react";
import { hm, lastShown, when, type Item } from "./arrange";
import type { Ev } from "./model";
import { ymd } from "./time";

/** Where a new event was drawn or clicked: a time on a day, or whole days from `day` to `last`. Without both: a sensible time on that day. */
export interface NewSlot { day: number; from?: number; to?: number; last?: number }

export interface ViewProps {
  items: Item[];
  today: number;
  now: number;
  zone: string;
  /** the colours of an event as CSS variables (see .cal-tint) */
  paint: (e: Ev) => CSSProperties;
  /** the event whose card is open */
  picked: string | null;
  /** a new event that is being written, shown where it will be */
  ghost: Item | null;
  onOpen: (x: Item, el: HTMLElement, x0?: number) => void;
  /** show this day in the day view */
  onDay: (day: number) => void;
  onNew: (slot: NewSlot) => void;
}

/** Key of the new event while it is being written. */
export const GHOST = "neu";
export const nameOf = (e: Ev) => e.title || "(ohne Titel)";
export const ghostName = (e: Ev) => e.title || "Neuer Termin";
/** Accounts are lower case, people are not. */
export const cap = (name: string) => name.charAt(0).toUpperCase() + name.slice(1);
/** For screen readers and tooltips: title, date and time in words. */
export const inWords = (x: Item, today: number) => [nameOf(x.i.ev), ...when(x, ymd(today).y), x.i.ev.loc].filter(Boolean).join(", ");
export const cls = (...l: (string | false | null | undefined)[]) => l.filter(Boolean).join(" ");

/** One line for an event: whole days as a filled bar, the others as dot, time and title. */
export function Chip({ x, left, right, style, ...p }: { x: Item; left?: boolean; right?: boolean; style?: CSSProperties }
  & Pick<ViewProps, "paint" | "today" | "now" | "picked" | "onOpen">) {
  const e = x.i.ev, ghost = x.key === GHOST;
  const inside: ReactNode = <>
    {!x.bar && <i className="cal-dot" />}
    {!e.allDay && !left && <span className="cal-chip-time">{hm(x.from)}</span>}
    <span className="cal-chip-name">{ghost ? ghostName(e) : nameOf(e)}</span>
  </>;
  const look = cls("cal-tint", "cal-chip", x.bar || lastShown(x) > x.first ? "full" : "line", left && "cut-l", right && "cut-r",
    !ghost && x.i.end <= p.now && "past", p.picked === x.key && "picked", ghost && "cal-ghost");
  if (ghost) return <div className={look} style={{ ...p.paint(e), ...style }}>{inside}</div>;
  return (
    <button type="button" className={look} style={{ ...p.paint(e), ...style }} aria-label={inWords(x, p.today)} title={inWords(x, p.today)}
      onClick={(ev) => p.onOpen(x, ev.currentTarget, ev.clientX)}>{inside}</button>
  );
}
