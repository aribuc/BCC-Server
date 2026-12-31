import { useState } from "react";
import type { ReactNode } from "react";
import { Activity, AlarmClock, AlertTriangle, Archive, Box, CheckCircle2, Cpu, HardDrive, MemoryStick, Network, Play, PowerOff, RefreshCw, RotateCw, ScrollText, Shield, Thermometer, Zap } from "lucide-react";
import { PowerDialog, PowerOverlay, RestartButton } from "./Control";
import type { PowerAction } from "./Control";
import { get, post } from "@ui/api";
import { Alert, Badge, Button, Card, Dot, FullSpinner, Meter, Sparkline, usePoll, useToast } from "@ui/components";
import type { Tone } from "@ui/components";
import { PageHead } from "@ui/shell";
import { bytes, dateTime, duration, pct, rate, relTime, temp } from "@ui/format";
import { isList } from "../types";
import type { Backup, Container, LogEntry, Service, Smart, Status } from "../types";

function Tile({ icon, label, value, unit, sub, spark, max, color }: {
  icon: ReactNode; label: string; value: string; unit?: string; sub?: ReactNode; spark: (number | null)[]; max?: number; color?: string;
}) {
  return (
    <section className="card tile">
      <div className="label">{icon}{label}</div>
      <div className="value">{value}{unit && <small>{unit}</small>}</div>
      <div className="sub">{sub}</div>
      <div className="spark"><Sparkline values={spark} max={max} color={color} /></div>
    </section>
  );
}

function BackupCard({ backup }: { backup: Backup | null }) {
  const toast = useToast();
  const [busy, setBusy] = useState(false);
  const run = async () => {
    setBusy(true);
    try {
      await post("/api/admin/backup/run");
      toast("ok", "Backup gestartet – das kann einige Minuten dauern.");
    } catch (e) {
      toast("bad", (e as Error).message);
    } finally {
      setBusy(false);
    }
  };
  const age = backup?.last_ok ? Date.now() / 1000 - backup.last_ok : null;
  const tone: Tone = !backup ? "warn" : backup.result === "error" || (age != null && age > 36 * 3600) ? "bad" : backup.result === "warning" ? "warn" : "ok";
  const label = !backup ? "noch keins" : tone === "bad" ? "Problem" : tone === "warn" ? "mit Hinweis" : "in Ordnung";
  return (
    <Card title="Backup (500-GB-SSD, jede Nacht 3:30)" icon={<Archive size={18} />}
      actions={<div className="row"><Badge tone={tone}>{label}</Badge>
        <Button size="sm" icon={<Play size={14} />} loading={busy} onClick={run}>Jetzt sichern</Button></div>}>
      {!backup ? (
        <div className="small muted">Es wurde noch kein Backup erstellt. Das erste läuft heute Nacht – oder jetzt mit „Jetzt sichern“.</div>
      ) : (
        <>
          {backup.result === "error" && <Alert>{backup.message}</Alert>}
          <div className="kv">
            <div><span>Letztes erfolgreiches</span><span>{backup.last_ok ? relTime(backup.last_ok) : "–"}</span></div>
            <div><span>Gesicherte Daten</span><span>{bytes(backup.original_size ?? null)}</span></div>
            <div><span>Versionen</span><span>{backup.versions ?? "–"}</span></div>
            <div><span>Älteste Version</span><span>{backup.oldest ? new Date(backup.oldest).toLocaleDateString("de-DE") : "–"}</span></div>
            <div><span>Platte belegt</span><span>{backup.disk_total ? `${bytes(backup.disk_used ?? 0)} / ${bytes(backup.disk_total)}` : "–"}</span></div>
            <div><span>Dauer</span><span>{backup.duration != null ? `${Math.max(1, Math.round(backup.duration / 60))} Min` : "–"}</span></div>
          </div>
          <p className="small faint" style={{ marginBottom: 0 }}>
            Gesichert werden NAS, Konten und Server-Einstellungen (inkl. Zertifikat und App-Schlüssel). Aufbewahrt: 7 Tage, 4 Wochen, 6 Monate.
          </p>
        </>
      )}
    </Card>
  );
}

const tempTone = (t: number | null | undefined, warn = 70, bad = 85): Tone => (t == null ? "neutral" : t >= bad ? "bad" : t >= warn ? "warn" : "ok");

function ErrorText({ value }: { value: unknown }) {
  const msg = value && typeof value === "object" && "error" in value ? String((value as { error: string }).error) : "Keine Daten";
  return <div className="small faint">{msg}</div>;
}

export default function Overview() {
  const { data: s, error } = usePoll(() => get<Status>("/api/admin/status", { background: true }), 5000);
  const [showAllErrors, setShowAllErrors] = useState(false);
  const [power, setPower] = useState<PowerAction | null>(null);
  const [powerDone, setPowerDone] = useState<{ action: PowerAction; wake?: Date } | null>(null);
  const logs = usePoll(() => get<LogEntry[]>("/api/admin/errors", { background: true }), 60000);

  if (!s) return error ? <Alert>{error}</Alert> : <FullSpinner />;

  const h = s.history;
  const powerSamples = h.map((x) => x.power).filter((x): x is number => x != null);
  const powerAvg = powerSamples.length ? powerSamples.reduce((a, b) => a + b, 0) / powerSamples.length : null;
  const services = isList<Service>(s.services) ? s.services : [];
  const downServices = services.filter((x) => x.state !== "active");
  const smart = isList<Smart>(s.smart) ? s.smart : null;
  const badDisks = (smart ?? []).filter((d) => d.passed === false);
  const updates = "pending" in s.updates ? s.updates : null;
  const problems = [
    ...s.problems,
    ...downServices.map((x) => `${x.label} läuft nicht`),
    ...badDisks.map((d) => `SMART-Warnung: ${d.model ?? d.device}`),
  ];
  const uniqueProblems = Array.from(new Set(problems));
  const warn = !uniqueProblems.length && updates?.reboot_required;
  const containers = isList<Container>(s.containers) ? s.containers : null;
  const errorList = logs.data ?? [];

  return (
    <>
      <PageHead
        title="Übersicht"
        sub={<>{s.hostname} · läuft seit {duration(s.uptime)} · aktualisiert {new Date(s.time * 1000).toLocaleTimeString("de-DE")}</>}
        actions={<>
          {error && <Badge tone="warn"><RefreshCw size={12} /> Verbindung wird wiederhergestellt</Badge>}
          <Button icon={<RotateCw size={16} />} onClick={() => setPower("reboot")}>Neu starten</Button>
          <Button className="phone-last" icon={<AlarmClock size={16} />} onClick={() => setPower("until")}>Herunterfahren bis …</Button>
          <Button variant="danger" icon={<PowerOff size={16} />} onClick={() => setPower("poweroff")}>Herunterfahren</Button>
        </>}
      />
      <PowerDialog action={power} onClose={() => setPower(null)} onDone={(action, wake) => { setPower(null); setPowerDone({ action, wake }); }} />
      {powerDone && <PowerOverlay action={powerDone.action} wake={powerDone.wake} />}

      <div className={`status-hero ${uniqueProblems.length ? "bad" : warn ? "warn" : "ok"}`}>
        <div className="orb">{uniqueProblems.length || warn ? <AlertTriangle size={22} /> : <CheckCircle2 size={22} />}</div>
        <div className="grow">
          <h2>{uniqueProblems.length ? `${uniqueProblems.length} Problem${uniqueProblems.length > 1 ? "e" : ""}` : warn ? "Neustart empfohlen" : "Alles in Ordnung"}</h2>
          {uniqueProblems.length > 0 ? (
            <ul>{uniqueProblems.map((p) => <li key={p}>{p}</li>)}</ul>
          ) : (
            <div className="small muted">
              {warn ? "Updates wurden installiert, die einen Neustart brauchen." : "Alle Dienste laufen, Festplatten sind gesund."}
            </div>
          )}
        </div>
      </div>

      <div className="grid grid-tiles">
        <Tile icon={<Cpu size={16} />} label="Prozessor" value={String(Math.round(s.cpu.percent))} unit="%"
          sub={`Last ${s.cpu.load.map((l) => l.toFixed(2)).join(" · ")} · ${s.cpu.cores} Kerne`} spark={h.map((x) => x.cpu)} max={100} />
        <Tile icon={<MemoryStick size={16} />} label="Arbeitsspeicher" value={String(Math.round(s.memory.percent))} unit="%"
          sub={`${bytes(s.memory.used)} von ${bytes(s.memory.total)}`} spark={h.map((x) => x.mem)} max={100} color="var(--accent-2)" />
        <Tile icon={<Thermometer size={16} />} label="Temperatur" value={s.temps.cpu == null ? "–" : String(Math.round(s.temps.cpu))} unit="°C"
          sub={<>CPU · SSD {temp(s.temps.nvme)} {s.temps.board != null && <>· Board {temp(s.temps.board)}</>}</>}
          spark={h.map((x) => x.temp)} max={100} color={tempTone(s.temps.cpu) === "ok" ? "var(--ok)" : "var(--warn)"} />
        <Tile icon={<Zap size={16} />} label="Strom (Prozessor)"
          value={s.power?.cpu_watts == null ? "–" : s.power.cpu_watts.toLocaleString("de-DE", { maximumFractionDigits: 1 })} unit="W"
          sub={s.power?.available
            ? <span title="Gemessen wird nur der Prozessor (Intel RAPL). Den Verbrauch des ganzen Geräts kann nur eine Messsteckdose erfassen.">
                {powerAvg != null && <>Ø 1 Std {powerAvg.toLocaleString("de-DE", { maximumFractionDigits: 1 })} W · </>}nur CPU gemessen</span>
            : "Sensor nicht verfügbar"}
          spark={h.map((x) => x.power ?? null)} color="var(--warn)" />
        <Tile icon={<Network size={16} />} label="Netzwerk" value={rate(h.at(-1)?.rx ?? 0).split(" ")[0]} unit={rate(h.at(-1)?.rx ?? 0).split(" ").slice(1).join(" ")}
          sub={`↓ empfangen · ↑ ${rate(h.at(-1)?.tx ?? 0)} gesendet`} spark={h.map((x) => x.rx + x.tx)} color="var(--ok)" />
      </div>

      <div className="section-gap" />
      <div className="grid grid-2">
        <Card title="Speicherplatz" icon={<HardDrive size={18} />}>
          {s.disks.map((d) => (
            <div className="disk-row" key={d.path}>
              <div><strong>{d.label}</strong> <span className="faint small mono">{d.path}</span></div>
              {d.mounted === false
                ? <div><Badge tone="bad">nicht verbunden</Badge></div>
                : <div className="small muted">{bytes(d.free)} frei von {bytes(d.total)}</div>}
              {d.mounted !== false && <Meter value={d.percent} warnAt={80} badAt={90} />}
            </div>
          ))}
        </Card>

        <Card title="Festplatten" icon={<Activity size={18} />}>
          {!smart ? <ErrorText value={s.smart} /> : smart.map((d) => (
            <div className="disk-row" key={d.device}>
              <div><strong>{d.model ?? d.device}</strong> <span className="faint small mono">/dev/{d.device}</span></div>
              <div>{d.passed === false ? <Badge tone="bad">Warnung</Badge> : d.passed ? <Badge tone="ok">Gesund</Badge> : <Badge>unbekannt</Badge>}</div>
              <div className="kv" style={{ gridColumn: "1 / -1" }}>
                <div><span>Temperatur</span><span>{temp(d.temperature)}</span></div>
                <div><span>Abnutzung</span><span>{pct(d.wear_percent)}</span></div>
                <div><span>Betriebsstunden</span><span>{d.power_on_hours?.toLocaleString("de-DE") ?? "–"}</span></div>
                <div><span>Größe</span><span>{d.size ?? "–"}</span></div>
              </div>
            </div>
          ))}
        </Card>
      </div>

      <div className="section-gap" />
      <div className="grid grid-3">
        <Card title="Dienste" icon={<Shield size={18} />}>
          <div className="list">
            {services.length === 0 ? <ErrorText value={s.services} /> : services.map((x) => (
              <div className="list-row" key={x.id}>
                <Dot tone={x.state === "active" ? "ok" : "bad"} />
                <span className="grow">{x.label}</span>
                <span className="small faint">{x.state === "active" ? "läuft" : x.state === "failed" ? "abgestürzt" : x.state}</span>
                <RestartButton kind="services" id={x.id} label={x.label} highlight={x.state !== "active"} />
              </div>
            ))}
          </div>
        </Card>

        <Card title="Container" icon={<Box size={18} />}>
          <div className="list">
            {!containers ? <ErrorText value={s.containers} /> : containers.map((c) => (
              <div className="list-row" key={c.name}>
                <Dot tone={c.state === "running" ? "ok" : "bad"} />
                <span className="grow ellipsis">{c.name}</span>
                <span className="small faint ellipsis" style={{ maxWidth: 140 }}>{c.status}</span>
                {["caddy", "vaultwarden", "homeassistant"].includes(c.name) && <RestartButton kind="containers" id={c.name} label={c.name} highlight={c.state !== "running"} />}
              </div>
            ))}
          </div>
        </Card>

        <Card title="Updates" icon={<RefreshCw size={18} />}>
          <div className="list">
            <div className="list-row">
              <span className="grow">System</span>
              <span className="small faint">{!updates ? "–" : updates.pending ? `${updates.pending} ausstehend (werden automatisch installiert)` : "aktuell"}</span>
            </div>
          </div>
          {s.container_updates && (
            <div className="small faint" style={{ marginTop: 10 }}>
              Automatische Updates (sonntags, geprüft, mit Rückfall auf die alte Version) – zuletzt {new Date(s.container_updates.time * 1000).toLocaleDateString("de-DE")}:{" "}
              {s.container_updates.services.map((u) => `${u.service}: ${u.detail}`).join(" · ")}
            </div>
          )}
        </Card>
      </div>

      <div className="section-gap" />
      <BackupCard backup={s.backup ?? null} />

      <div className="section-gap" />
      <Card title="Fehler der letzten 24 Stunden" icon={<ScrollText size={18} />}
        actions={errorList.length > 8 && <Button size="sm" variant="ghost" onClick={() => setShowAllErrors((v) => !v)}>{showAllErrors ? "Weniger" : `Alle ${errorList.length} anzeigen`}</Button>}>
        {logs.data === null && !logs.error ? <div className="small faint">Lade…</div> : logs.data === null ? <ErrorText value={{ error: logs.error }} /> : errorList.length === 0 ? (
          <div className="row small muted"><CheckCircle2 size={16} color="var(--ok)" /> Keine Fehler protokolliert.</div>
        ) : (
          <div className="log">
            {[...errorList].reverse().slice(0, showAllErrors ? undefined : 8).map((e, i) => (
              <div className="log-row" key={`${e.ts}-${i}`}>
                <span className="faint">{dateTime(e.ts)}</span>
                <span className="mono ellipsis">{e.unit || "system"}</span>
                <span style={{ wordBreak: "break-word" }}>{e.message}</span>
              </div>
            ))}
          </div>
        )}
      </Card>
    </>
  );
}
