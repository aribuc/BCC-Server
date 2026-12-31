/** The small card beside an event: what, when, where, whose; edit and delete if the calendar allows it. */
import type { CSSProperties, ReactNode } from "react";
import { AlignLeft, Bell, CalendarDays, CalendarSearch, Clock, MapPin, Pencil, Repeat, Trash2, X } from "lucide-react";
import { Button } from "@ui/components";
import { duration, reminderText, when, type Item } from "./arrange";
import { nameOf } from "./parts";
import { ymd } from "./time";

/** Web addresses in a description as links (opened without telling the other site where from). */
function linked(text: string): ReactNode[] {
  return text.split(/(https?:\/\/[^\s<>"']+[^\s<>"'.,;:!?)\]])/g).map((s, i) => (i % 2 ? <a key={i} href={s} target="_blank" rel="noreferrer noopener">{s}</a> : s));
}
const Line = ({ icon, children }: { icon: ReactNode; children: ReactNode }) => <div className="cal-line">{icon}<div>{children}</div></div>;

export function EventCard({ x, zone, today, style, calendar, repeat, note, onShow, onEdit, onDelete, onClose }: {
  x: Item; zone: string; today: number; style: CSSProperties; calendar: string; repeat: string | null; note?: string;
  /** go to the day (from the search) */
  onShow?: () => void;
  /** missing = only to look at */
  onEdit?: () => void; onDelete?: () => void; onClose: () => void;
}) {
  const e = x.i.ev, [date, time] = when(x, ymd(today).y);
  return (
    <div className="cal-card cal-tint" style={style}>
      <div className="cal-card-top">
        {onShow && <Button variant="ghost" icon={<CalendarSearch size={19} />} aria-label="Im Kalender anzeigen" title="Im Kalender anzeigen" onClick={onShow} />}
        {onEdit && <Button variant="ghost" icon={<Pencil size={19} />} aria-label="Bearbeiten" title="Bearbeiten" onClick={onEdit} />}
        {onDelete && <Button variant="ghost" icon={<Trash2 size={19} />} aria-label="Löschen" title="Löschen" onClick={onDelete} />}
        <Button variant="ghost" icon={<X size={20} />} aria-label="Schließen" title="Schließen" onClick={onClose} />
      </div>
      <div className="cal-card-body">
        <div className="cal-line head">
          <i className="cal-shape" />
          <div>
            <h2>{nameOf(e)}</h2>
            <p>{date}<br />{time}{!e.allDay && x.first === x.last && <span className="faint"> · {duration(x.i.end - x.i.start)}</span>}</p>
          </div>
        </div>
        {repeat && <Line icon={<Repeat size={18} />}>{repeat}</Line>}
        {!e.allDay && e.tz !== zone && <Line icon={<Clock size={18} />}>Zeitzone: {e.tz.replace(/_/g, " ")}</Line>}
        {e.loc && <Line icon={<MapPin size={18} />}>{e.loc}</Line>}
        {e.desc && <Line icon={<AlignLeft size={18} />}><div className="cal-desc">{linked(e.desc)}</div></Line>}
        {e.reminders.length > 0 && <Line icon={<Bell size={18} />}>{[...e.reminders].sort((a, b) => a - b).map((m) => <div key={m}>{reminderText(m, e.allDay)}</div>)}</Line>}
        <Line icon={<CalendarDays size={18} />}>{calendar}{note && <small>{note}</small>}</Line>
      </div>
    </div>
  );
}
