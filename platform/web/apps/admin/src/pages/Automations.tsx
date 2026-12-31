import { useEffect, useState } from "react";
import { Link } from "react-router-dom";
import { FlaskConical, Moon, Plus, Save, Trash2 } from "lucide-react";
import { get, post } from "@ui/api";
import { Alert, Badge, Button, Card, Dialog, Field, FullSpinner, Input, useToast } from "@ui/components";
import { PageHead } from "@ui/shell";

interface Rule { name: string; enabled: boolean; off: string; on: string; days: number[]; next?: string }
interface Schedule { rules: Rule[]; rtc?: boolean; last?: { time: number; result: string } | null }

const NIGHTS = ["Mo", "Di", "Mi", "Do", "Fr", "Sa", "So"];
const parseNext = (n?: string) => {
  if (!n) return null;
  const d = new Date(n.replace(/ (CET|CEST)$/, ""));
  return isNaN(d.getTime()) ? null : d;
};

/** Night mode with several rules (e.g. weekdays earlier, weekend later): off at night, RTC wake-up in the morning. */
export default function Automations() {
  const toast = useToast();
  const [s, setS] = useState<Schedule | null>(null);
  const [dirty, setDirty] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [test, setTest] = useState(false);
  const [pw, setPw] = useState("");

  const load = () => get<Schedule>("/api/admin/schedule").then((d) => { setS(d); setDirty(false); }).catch((e) => setError(e.message));
  useEffect(() => { load(); }, []);

  const update = (i: number, patch: Partial<Rule>) => {
    if (!s) return;
    setS({ ...s, rules: s.rules.map((r, j) => (j === i ? { ...r, ...patch } : r)) });
    setDirty(true);
  };
  const add = () => {
    if (!s) return;
    const used = new Set(s.rules.flatMap((r) => r.days));
    const free = [0, 1, 2, 3, 4, 5, 6].filter((d) => !used.has(d));
    setS({ ...s, rules: [...s.rules, { name: `Regel ${s.rules.length + 1}`, enabled: true, off: "23:30", on: "07:00", days: free }] });
    setDirty(true);
  };
  const remove = (i: number) => { if (s) { setS({ ...s, rules: s.rules.filter((_, j) => j !== i) }); setDirty(true); } };

  const save = async () => {
    if (!s) return;
    setBusy(true); setError(null);
    try {
      await post("/api/admin/schedule", { rules: s.rules.map(({ name, enabled, off, on, days }) => ({ name, enabled, off, on, days })) });
      toast("ok", "Automationen gespeichert.");
      load();
    } catch (e) { setError((e as Error).message); }
    finally { setBusy(false); }
  };

  const runTest = async () => {
    setBusy(true);
    try {
      await post("/api/admin/schedule/test", { password: pw });
      toast("ok", "Der Server fährt jetzt herunter und startet in etwa 3 Minuten wieder.");
      setTest(false); setPw("");
    } catch (e) { toast("bad", (e as Error).message); }
    finally { setBusy(false); }
  };

  if (!s) return error ? <Alert>{error}</Alert> : <FullSpinner />;

  // a night in two active rules: the earlier switch-off wins - point it out
  const twice = NIGHTS.filter((_, d) => s.rules.filter((r) => r.enabled && r.days.includes(d)).length > 1);

  return (
    <>
      <PageHead title="Automationen" sub="Abläufe, die der Server von selbst erledigt."
        actions={<>
          <Button icon={<Plus size={16} />} onClick={add}>Regel hinzufügen</Button>
          <Button variant="primary" icon={<Save size={16} />} loading={busy} disabled={!dirty} onClick={save}>Speichern</Button>
        </>} />

      <p className="muted small" style={{ margin: "0 0 14px" }}>
        <Moon size={14} style={{ verticalAlign: "-2px" }} /> <strong>Nachtmodus:</strong> Der Server schaltet sich aus und startet zur
        eingestellten Zeit von selbst wieder. 5 Minuten vorher kommt eine Nachricht aufs Handy. Läuft ein Backup, ein Update, eine SSH-Sitzung oder
        eine größere Übertragung, wartet er (bis zu einer Stunde), sonst bleibt er an. Fehlt das nächtliche Backup, wird es vorher gemacht. Für ein einzelnes Mal brauchst du keine Regel, das geht unter{" "}
        <Link to="/">Übersicht</Link> mit „Herunterfahren bis …“.
      </p>
      {!s.rtc && <Alert tone="warn">Diese Hardware meldet keinen Weck-Zeitgeber – automatisches Einschalten ist nicht möglich.</Alert>}
      {twice.length > 0 && <Alert tone="warn">{twice.join(", ")}: in mehreren aktiven Regeln – es gilt das frühere Ausschalten.</Alert>}
      {error && <Alert>{error}</Alert>}

      <div className="stack" style={{ gap: 12 }}>
        {s.rules.length === 0 && <Card><div className="small faint">Noch keine Regel. Mit „Regel hinzufügen“ anlegen, z. B. „Unter der Woche“ und „Wochenende“.</div></Card>}
        {s.rules.map((r, i) => {
          const next = parseNext(r.next);
          return (
            <Card key={i} title={
              <span className="row" style={{ gap: 8 }}>
                <input type="checkbox" checked={r.enabled} onChange={(e) => update(i, { enabled: e.target.checked })} aria-label="Regel aktiv" />
                <input className="rule-name" value={r.name} onChange={(e) => update(i, { name: e.target.value })} aria-label="Name der Regel" />
              </span>}
              actions={<span className="row" style={{ gap: 6 }}>
                {r.enabled ? <Badge tone="ok">aktiv</Badge> : <Badge tone="neutral">aus</Badge>}
                <Button size="sm" variant="ghost" icon={<Trash2 size={15} />} onClick={() => remove(i)} aria-label="Regel löschen" />
              </span>}>
              <div className="stack">
                <div className="grid grid-2">
                  <Field label="Ausschalten um">{(id) => <Input id={id} type="time" value={r.off} onChange={(e) => update(i, { off: e.target.value })} />}</Field>
                  <Field label="Wieder einschalten um">{(id) => <Input id={id} type="time" value={r.on} onChange={(e) => update(i, { on: e.target.value })} />}</Field>
                </div>
                <div>
                  <div className="small muted" style={{ marginBottom: 6 }}>In diesen Nächten (Abend des Tages; eine Zeit nach Mitternacht zählt zur Nacht davor):</div>
                  <div className="row" style={{ flexWrap: "wrap", gap: 6 }}>
                    {NIGHTS.map((n, d) => (
                      <button key={n} type="button" className={`chip-btn ${r.days.includes(d) ? "on" : ""}`}
                        onClick={() => update(i, { days: r.days.includes(d) ? r.days.filter((x) => x !== d) : [...r.days, d].sort() })}>{n}</button>
                    ))}
                  </div>
                </div>
                <div className="small faint">
                  {r.enabled && next && !dirty ? <>Nächste Warnung: {next.toLocaleString("de-DE", { weekday: "short", day: "2-digit", month: "2-digit", hour: "2-digit", minute: "2-digit" })}</>
                    : dirty ? "Noch nicht gespeichert." : "Nicht geplant."}
                </div>
              </div>
            </Card>
          );
        })}
        {s.last && <div className="small faint">Zuletzt: {s.last.result} ({new Date(s.last.time * 1000).toLocaleString("de-DE")})</div>}
      </div>

      <div className="section-gap" />
      <Card title="Ausprobieren" icon={<FlaskConical size={18} />}>
        <div className="spread" style={{ flexWrap: "wrap" }}>
          <p className="muted small" style={{ margin: 0, maxWidth: 560 }}>
            Prüft, ob das automatische Einschalten mit diesem Gerät funktioniert: Der Server fährt sofort herunter und startet nach etwa
            3 Minuten wieder. Am besten machen, wenn du zu Hause bist – falls er nicht von selbst startet, einfach den Einschaltknopf drücken.
          </p>
          <Button icon={<FlaskConical size={16} />} onClick={() => setTest(true)}>Test starten</Button>
        </div>
      </Card>

      <Dialog open={test} onClose={() => !busy && setTest(false)} title="Jetzt aus- und in 3 Minuten wieder einschalten?"
        footer={<><Button onClick={() => setTest(false)} disabled={busy}>Abbrechen</Button>
          <Button variant="danger" loading={busy} disabled={!pw} onClick={runTest}>Test starten</Button></>}>
        <div className="stack">
          <p className="muted" style={{ margin: 0 }}>Alle Dienste (NAS, Netzlaufwerk, Passwort-Manager) sind für ein paar Minuten weg.</p>
          <Field label="Admin-Passwort zur Bestätigung">{(id) => <Input id={id} type="password" value={pw} onChange={(e) => setPw(e.target.value)} autoFocus />}</Field>
        </div>
      </Dialog>
    </>
  );
}
