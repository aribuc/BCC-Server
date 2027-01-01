import { useEffect, useState } from "react";
import { Link } from "react-router-dom";
import { FlaskConical, Moon, Plus, Save, Trash2 } from "lucide-react";
import { get, post } from "@ui/api";
import { Alert, Badge, Button, Card, Dialog, Field, FullSpinner, Input, useToast } from "@ui/components";
import { PageHead } from "@ui/shell";

interface Rule { name: string; enabled: boolean; off: string; on: string; days: number[]; next?: string }
interface Schedule { rules: Rule[]; rtc?: boolean; last?: { time: number; result: string } | null }

const NIGHTS = ["Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun"];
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
    setS({ ...s, rules: [...s.rules, { name: `Rule ${s.rules.length + 1}`, enabled: true, off: "23:30", on: "07:00", days: free }] });
    setDirty(true);
  };
  const remove = (i: number) => { if (s) { setS({ ...s, rules: s.rules.filter((_, j) => j !== i) }); setDirty(true); } };

  const save = async () => {
    if (!s) return;
    setBusy(true); setError(null);
    try {
      await post("/api/admin/schedule", { rules: s.rules.map(({ name, enabled, off, on, days }) => ({ name, enabled, off, on, days })) });
      toast("ok", "Automations saved.");
      load();
    } catch (e) { setError((e as Error).message); }
    finally { setBusy(false); }
  };

  const runTest = async () => {
    setBusy(true);
    try {
      await post("/api/admin/schedule/test", { password: pw });
      toast("ok", "The server is shutting down now and starts again in about 3 minutes.");
      setTest(false); setPw("");
    } catch (e) { toast("bad", (e as Error).message); }
    finally { setBusy(false); }
  };

  if (!s) return error ? <Alert>{error}</Alert> : <FullSpinner />;

  // a night in two active rules: the earlier switch-off wins - point it out
  const twice = NIGHTS.filter((_, d) => s.rules.filter((r) => r.enabled && r.days.includes(d)).length > 1);

  return (
    <>
      <PageHead title="Automations" sub="What the server does by itself."
        actions={<>
          <Button icon={<Plus size={16} />} onClick={add}>Add rule</Button>
          <Button variant="primary" icon={<Save size={16} />} loading={busy} disabled={!dirty} onClick={save}>Save</Button>
        </>} />

      <p className="muted small" style={{ margin: "0 0 14px" }}>
        <Moon size={14} style={{ verticalAlign: "-2px" }} /> <strong>Night mode:</strong> The server switches itself off and starts again by itself at the
        time you set. You get a message on your phone 5 minutes before. If a backup, an update, an SSH session or
        a large transfer is running, it waits (up to an hour) and otherwise stays on. A missing nightly backup is made first. For a single time you don't need a rule, use “Shut down until …” in the{" "}
        <Link to="/">overview</Link>.
      </p>
      {!s.rtc && <Alert tone="warn">This computer has no wake-up timer, so it cannot switch itself on.</Alert>}
      {twice.length > 0 && <Alert tone="warn">{twice.join(", ")}: in several active rules, the earlier switch-off counts.</Alert>}
      {error && <Alert>{error}</Alert>}

      <div className="stack" style={{ gap: 12 }}>
        {s.rules.length === 0 && <Card><div className="small faint">No rule yet. Use “Add rule”, for example “Weekdays” and “Weekend”.</div></Card>}
        {s.rules.map((r, i) => {
          const next = parseNext(r.next);
          return (
            <Card key={i} title={
              <span className="row" style={{ gap: 8 }}>
                <input type="checkbox" checked={r.enabled} onChange={(e) => update(i, { enabled: e.target.checked })} aria-label="Rule active" />
                <input className="rule-name" value={r.name} onChange={(e) => update(i, { name: e.target.value })} aria-label="Name of the rule" />
              </span>}
              actions={<span className="row" style={{ gap: 6 }}>
                {r.enabled ? <Badge tone="ok">active</Badge> : <Badge tone="neutral">off</Badge>}
                <Button size="sm" variant="ghost" icon={<Trash2 size={15} />} onClick={() => remove(i)} aria-label="Delete rule" />
              </span>}>
              <div className="stack">
                <div className="grid grid-2">
                  <Field label="Switch off at">{(id) => <Input id={id} type="time" value={r.off} onChange={(e) => update(i, { off: e.target.value })} />}</Field>
                  <Field label="Switch on again at">{(id) => <Input id={id} type="time" value={r.on} onChange={(e) => update(i, { on: e.target.value })} />}</Field>
                </div>
                <div>
                  <div className="small muted" style={{ marginBottom: 6 }}>In these nights (evening of the day; a time after midnight belongs to the night before):</div>
                  <div className="row" style={{ flexWrap: "wrap", gap: 6 }}>
                    {NIGHTS.map((n, d) => (
                      <button key={n} type="button" className={`chip-btn ${r.days.includes(d) ? "on" : ""}`}
                        onClick={() => update(i, { days: r.days.includes(d) ? r.days.filter((x) => x !== d) : [...r.days, d].sort() })}>{n}</button>
                    ))}
                  </div>
                </div>
                <div className="small faint">
                  {r.enabled && next && !dirty ? <>Next warning: {next.toLocaleString("en-GB", { weekday: "short", day: "2-digit", month: "2-digit", hour: "2-digit", minute: "2-digit" })}</>
                    : dirty ? "Not saved yet." : "Not planned."}
                </div>
              </div>
            </Card>
          );
        })}
        {s.last && <div className="small faint">Last time: {s.last.result} ({new Date(s.last.time * 1000).toLocaleString("en-GB")})</div>}
      </div>

      <div className="section-gap" />
      <Card title="Try it out" icon={<FlaskConical size={18} />}>
        <div className="spread" style={{ flexWrap: "wrap" }}>
          <p className="muted small" style={{ margin: 0, maxWidth: 560 }}>
            Checks whether this computer can switch itself on: the server shuts down right away and starts again after about
            3 minutes. Best done while you are at home: if it does not start by itself, press the power button.
          </p>
          <Button icon={<FlaskConical size={16} />} onClick={() => setTest(true)}>Start test</Button>
        </div>
      </Card>

      <Dialog open={test} onClose={() => !busy && setTest(false)} title="Switch off now and on again in 3 minutes?"
        footer={<><Button onClick={() => setTest(false)} disabled={busy}>Cancel</Button>
          <Button variant="danger" loading={busy} disabled={!pw} onClick={runTest}>Start test</Button></>}>
        <div className="stack">
          <p className="muted" style={{ margin: 0 }}>All services (NAS, network drive, websites) are gone for a few minutes.</p>
          <Field label="Admin password to confirm">{(id) => <Input id={id} type="password" value={pw} onChange={(e) => setPw(e.target.value)} autoFocus />}</Field>
        </div>
      </Dialog>
    </>
  );
}
