import { useState } from "react";
import type { ReactNode } from "react";
import { Activity, AlarmClock, AlertTriangle, Archive, Box, CheckCircle2, Cpu, HardDrive, MemoryStick, Network, Play, PowerOff, RefreshCw, RotateCw, ScrollText, Shield, Thermometer, Zap } from "lucide-react";
import { PowerDialog, PowerOverlay, RestartButton } from "./Control";
import type { PowerAction } from "./Control";
import { get, post } from "@ui/api";
import { Alert, Badge, Button, Card, Dot, FullSpinner, Sparkline, usePoll, useToast } from "@ui/components";
import type { Tone } from "@ui/components";
import { PageHead } from "@ui/shell";
import { bytes, dateTime, duration, pct, rate, relTime, temp } from "@ui/format";
import { isList } from "../types";
import type { Backup, Container, Disk, LogEntry, Service, Smart, Status } from "../types";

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

const raidName = (level: string) => (level === "1" ? "Mirrored (RAID 1)" : `RAID ${level}`);

/** One bar per real disk, however many there are. Everything stored on it shares the bar. */
function DiskRow({ disk: d }: { disk: Disk }) {
  const total = d.parts.reduce((n, p) => n + p.total, 0), used = d.parts.reduce((n, p) => n + p.used, 0), free = d.parts.reduce((n, p) => n + p.free, 0);
  const full = d.parts.filter((p) => p.percent >= 80);       // a small part can be full while the whole disk still looks empty
  return (
    <div className="disk-row">
      <div><strong>{d.name}</strong></div>
      {!d.mounted ? <div><Badge tone="bad">not connected</Badge></div> : <div className="small muted">{bytes(free)} free of {bytes(total)}</div>}
      {d.mounted && <>
        <div className="meter meter-parts" role="progressbar" aria-label={d.name} aria-valuenow={Math.round((used / total) * 100)} aria-valuemin={0} aria-valuemax={100}>
          {d.parts.map((p) => <div key={p.path} className={p.percent >= 90 ? "bad" : p.percent >= 80 ? "warn" : ""} style={{ width: `${(p.used / total) * 100}%` }} />)}
        </div>
        <div className="small faint" style={{ gridColumn: "1 / -1" }}>{d.parts.map((p) => `${p.label} ${bytes(p.used)}`).join(" · ")}</div>
        {full.map((p) => <div key={p.path} className="small" style={{ gridColumn: "1 / -1" }}><Badge tone={p.percent >= 90 ? "bad" : "warn"}>{p.label}: {pct(p.percent)} full</Badge></div>)}
        {d.raid && <div className="small" style={{ gridColumn: "1 / -1" }}>
          {d.raid.missing > 0 ? <Badge tone="bad">{raidName(d.raid.level)}: {d.raid.missing} of {d.raid.disks} disks missing</Badge>
            : d.raid.syncing != null ? <Badge tone="accent">{raidName(d.raid.level)}: disks are being synchronised, {d.raid.syncing}%. Only after that one of them may break</Badge>
            : <Badge tone="ok">{raidName(d.raid.level)}: all {d.raid.disks} disks fine</Badge>}
        </div>}
      </>}
    </div>
  );
}

function BackupCard({ backup }: { backup: Backup | null }) {
  const toast = useToast();
  const [busy, setBusy] = useState(false);
  const run = async () => {
    setBusy(true);
    try {
      await post("/api/admin/backup/run");
      toast("ok", "Backup started. This can take a few minutes.");
    } catch (e) {
      toast("bad", (e as Error).message);
    } finally {
      setBusy(false);
    }
  };
  const age = backup?.last_ok ? Date.now() / 1000 - backup.last_ok : null;
  const tone: Tone = !backup ? "warn" : backup.result === "error" || (age != null && age > 36 * 3600) ? "bad" : backup.result === "warning" ? "warn" : "ok";
  const label = !backup ? "none yet" : tone === "bad" ? "problem" : tone === "warn" ? "with a note" : "fine";
  return (
    <Card title="Backup (every night at 3:30)" icon={<Archive size={18} />}
      actions={<div className="row"><Badge tone={tone}>{label}</Badge>
        <Button size="sm" icon={<Play size={14} />} loading={busy} onClick={run}>Back up now</Button></div>}>
      {!backup ? (
        <div className="small muted">There is no backup yet. The first one runs tonight, or right away with “Back up now”.</div>
      ) : (
        <>
          {backup.result === "error" && <Alert>{backup.message}</Alert>}
          <div className="kv">
            <div><span>Last successful</span><span>{backup.last_ok ? relTime(backup.last_ok) : "–"}</span></div>
            <div><span>Saved data</span><span>{bytes(backup.original_size ?? null)}</span></div>
            <div><span>Versions</span><span>{backup.versions ?? "–"}</span></div>
            <div><span>Oldest version</span><span>{backup.oldest ? new Date(backup.oldest).toLocaleDateString("en-GB") : "–"}</span></div>
            <div><span>Disk used</span><span>{backup.disk_total ? `${bytes(backup.disk_used ?? 0)} / ${bytes(backup.disk_total)}` : "–"}</span></div>
            <div><span>Duration</span><span>{backup.duration != null ? `${Math.max(1, Math.round(backup.duration / 60))} min` : "–"}</span></div>
          </div>
          <p className="small faint" style={{ marginBottom: 0 }}>
            Saves the NAS, the accounts and the server settings (including certificate and app keys). Kept for 7 days, 4 weeks and 6 months.
          </p>
        </>
      )}
    </Card>
  );
}

const tempTone = (t: number | null | undefined, warn = 70, bad = 85): Tone => (t == null ? "neutral" : t >= bad ? "bad" : t >= warn ? "warn" : "ok");

function ErrorText({ value }: { value: unknown }) {
  const msg = value && typeof value === "object" && "error" in value ? String((value as { error: string }).error) : "No data";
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
    ...downServices.map((x) => `${x.label} is not running`),
    ...badDisks.map((d) => `SMART warning: ${d.model ?? d.device}`),
  ];
  const uniqueProblems = Array.from(new Set(problems));
  const warn = !uniqueProblems.length && updates?.reboot_required;
  const containers = isList<Container>(s.containers) ? s.containers : null;
  const errorList = logs.data ?? [];

  return (
    <>
      <PageHead
        title="Overview"
        sub={<>{s.hostname} · up for {duration(s.uptime)} · updated {new Date(s.time * 1000).toLocaleTimeString("en-GB")}</>}
        actions={<>
          {error && <Badge tone="warn"><RefreshCw size={12} /> Reconnecting</Badge>}
          <Button icon={<RotateCw size={16} />} onClick={() => setPower("reboot")}>Restart</Button>
          <Button className="phone-last" icon={<AlarmClock size={16} />} onClick={() => setPower("until")}>Shut down until …</Button>
          <Button variant="danger" icon={<PowerOff size={16} />} onClick={() => setPower("poweroff")}>Shut down</Button>
        </>}
      />
      <PowerDialog action={power} onClose={() => setPower(null)} onDone={(action, wake) => { setPower(null); setPowerDone({ action, wake }); }} />
      {powerDone && <PowerOverlay action={powerDone.action} wake={powerDone.wake} />}

      <div className={`status-hero ${uniqueProblems.length ? "bad" : warn ? "warn" : "ok"}`}>
        <div className="orb">{uniqueProblems.length || warn ? <AlertTriangle size={22} /> : <CheckCircle2 size={22} />}</div>
        <div className="grow">
          <h2>{uniqueProblems.length ? `${uniqueProblems.length} problem${uniqueProblems.length > 1 ? "s" : ""}` : warn ? "Restart recommended" : "Everything is fine"}</h2>
          {uniqueProblems.length > 0 ? (
            <ul>{uniqueProblems.map((p) => <li key={p}>{p}</li>)}</ul>
          ) : (
            <div className="small muted">
              {warn ? "Installed updates need a restart." : "All services are running, the disks are healthy."}
            </div>
          )}
        </div>
      </div>

      <div className="grid grid-tiles">
        <Tile icon={<Cpu size={16} />} label="Processor" value={String(Math.round(s.cpu.percent))} unit="%"
          sub={`Load ${s.cpu.load.map((l) => l.toFixed(2)).join(" · ")} · ${s.cpu.cores} cores`} spark={h.map((x) => x.cpu)} max={100} />
        <Tile icon={<MemoryStick size={16} />} label="Memory" value={String(Math.round(s.memory.percent))} unit="%"
          sub={`${bytes(s.memory.used)} of ${bytes(s.memory.total)}`} spark={h.map((x) => x.mem)} max={100} color="var(--accent-2)" />
        <Tile icon={<Thermometer size={16} />} label="Temperature" value={s.temps.cpu == null ? "–" : String(Math.round(s.temps.cpu))} unit="°C"
          sub={<>CPU · SSD {temp(s.temps.nvme)} {s.temps.board != null && <>· Board {temp(s.temps.board)}</>}</>}
          spark={h.map((x) => x.temp)} max={100} color={tempTone(s.temps.cpu) === "ok" ? "var(--ok)" : "var(--warn)"} />
        <Tile icon={<Zap size={16} />} label="Power (processor)"
          value={s.power?.cpu_watts == null ? "–" : s.power.cpu_watts.toLocaleString("en-GB", { maximumFractionDigits: 1 })} unit="W"
          sub={s.power?.available
            ? <span title="Only the processor is measured (Intel RAPL). The use of the whole device can only be measured with a power meter at the socket.">
                {powerAvg != null && <>Ø 1 h {powerAvg.toLocaleString("en-GB", { maximumFractionDigits: 1 })} W · </>}CPU only</span>
            : "Sensor not available"}
          spark={h.map((x) => x.power ?? null)} color="var(--warn)" />
        <Tile icon={<Network size={16} />} label="Network" value={rate(h.at(-1)?.rx ?? 0).split(" ")[0]} unit={rate(h.at(-1)?.rx ?? 0).split(" ").slice(1).join(" ")}
          sub={`↓ received · ↑ ${rate(h.at(-1)?.tx ?? 0)} sent`} spark={h.map((x) => x.rx + x.tx)} color="var(--ok)" />
      </div>

      <div className="section-gap" />
      <div className="grid grid-2">
        <Card title="Storage" icon={<HardDrive size={18} />}>
          {s.disks.map((d) => <DiskRow key={d.id} disk={d} />)}
        </Card>

        <Card title="Disks" icon={<Activity size={18} />}>
          {!smart ? <ErrorText value={s.smart} /> : smart.map((d) => (
            <div className="disk-row" key={d.device}>
              <div><strong>{d.model ?? d.device}</strong> <span className="faint small mono">/dev/{d.device}</span></div>
              <div>{d.passed === false ? <Badge tone="bad">Warning</Badge> : d.passed ? <Badge tone="ok">Healthy</Badge> : <Badge>unknown</Badge>}</div>
              <div className="kv" style={{ gridColumn: "1 / -1" }}>
                <div><span>Temperature</span><span>{temp(d.temperature)}</span></div>
                <div><span>Wear</span><span>{pct(d.wear_percent)}</span></div>
                <div><span>Hours in use</span><span>{d.power_on_hours?.toLocaleString("en-GB") ?? "–"}</span></div>
                <div><span>Size</span><span>{d.size ?? "–"}</span></div>
              </div>
            </div>
          ))}
        </Card>
      </div>

      <div className="section-gap" />
      <div className="grid grid-3">
        <Card title="Services" icon={<Shield size={18} />}>
          <div className="list">
            {services.length === 0 ? <ErrorText value={s.services} /> : services.map((x) => (
              <div className="list-row" key={x.id}>
                <Dot tone={x.state === "active" ? "ok" : "bad"} />
                <span className="grow">{x.label}</span>
                <span className="small faint">{x.state === "active" ? "running" : x.state === "failed" ? "crashed" : x.state}</span>
                <RestartButton kind="services" id={x.id} label={x.label} highlight={x.state !== "active"} />
              </div>
            ))}
          </div>
        </Card>

        <Card title="Containers" icon={<Box size={18} />}>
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
              <span className="small faint">{!updates ? "–" : updates.pending ? `${updates.pending} pending (installed automatically)` : "up to date"}</span>
            </div>
          </div>
          {s.container_updates && (
            <div className="small faint" style={{ marginTop: 10 }}>
              Automatic updates (on Sundays, checked, with a way back to the old version), last on {new Date(s.container_updates.time * 1000).toLocaleDateString("en-GB")}:{" "}
              {s.container_updates.services.map((u) => `${u.service}: ${u.detail}`).join(" · ")}
            </div>
          )}
        </Card>
      </div>

      <div className="section-gap" />
      {s.backup_disk ? <BackupCard backup={s.backup ?? null} /> : (
        <Card title="Backup" icon={<Archive size={18} />} actions={<Badge tone="warn">no backup disk</Badge>}>
          <p className="small muted" style={{ margin: 0 }}>
            Deleted or broken files cannot be brought back without a backup{s.disks.some((d) => d.raid) ? ", not even with a RAID" : ""}. Connect another disk and run <span className="mono">sudo bash /opt/bcc/src/deploy/setup.sh</span> on
            the server: it sets the disk up and then saves everything every night.
          </p>
        </Card>
      )}

      <div className="section-gap" />
      <Card title="Errors of the last 24 hours" icon={<ScrollText size={18} />}
        actions={errorList.length > 8 && <Button size="sm" variant="ghost" onClick={() => setShowAllErrors((v) => !v)}>{showAllErrors ? "Show less" : `Show all ${errorList.length}`}</Button>}>
        {logs.data === null && !logs.error ? <div className="small faint">Loading…</div> : logs.data === null ? <ErrorText value={{ error: logs.error }} /> : errorList.length === 0 ? (
          <div className="row small muted"><CheckCircle2 size={16} color="var(--ok)" /> No errors logged.</div>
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
