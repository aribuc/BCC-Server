import { useState } from "react";
import { BellRing, HardDrive, Laptop, Lock, LockOpen, LogOut, MonitorSmartphone, Smartphone } from "lucide-react";
import { get, post } from "@ui/api";
import { Alert, Badge, Button, Card, Dialog, Dot, Empty, FullSpinner, usePoll, useToast } from "@ui/components";
import { PageHead } from "@ui/shell";
import { relTime } from "@ui/format";
import VpnCard from "./VpnCard";

interface Sess { id: string; user: string; app: string; app_label: string; created_at: number; last_seen: number; ip: string; agent: string; current: boolean; active: boolean;
  /** gets the reminders of the calendar, also while it is closed */
  rings: boolean }
interface Smb { user: string; machine: string; ip: string; protocol: string; encrypted: boolean; cipher: string; signed: boolean; shares: string[] }
interface Data { sessions: Sess[]; smb: Smb[] }

const icon = (s: Sess) => s.app === "pcsync" || s.app === "dev" ? <Laptop size={18} /> : s.agent.startsWith("BCC-App") || /Android|iPhone/.test(s.agent) ? <Smartphone size={18} /> : <MonitorSmartphone size={18} />;

/** Who is logged in where (website, app, PC sync) + network drive connections; end single logins or all of a person. */
export default function Devices() {
  const toast = useToast();
  const { data, error, setData } = usePoll(() => get<Data>("/api/admin/sessions", { background: true }), 10000);
  const [confirm, setConfirm] = useState<null | { kind: "one"; s: Sess } | { kind: "user"; user: string }>(null);
  const [busy, setBusy] = useState(false);

  const reload = () => get<Data>("/api/admin/sessions").then(setData).catch(() => {});
  const run = async () => {
    if (!confirm) return;
    setBusy(true);
    try {
      if (confirm.kind === "one") await post(`/api/admin/sessions/${confirm.s.id}/end`);
      else await post(`/api/admin/sessions/user/${encodeURIComponent(confirm.user)}/end`);
      toast("ok", confirm.kind === "one" ? "Abgemeldet." : `Alle Geräte von ${confirm.user} abgemeldet.`);
      setConfirm(null);
      reload();
    } catch (e) {
      toast("bad", (e as Error).message);
    } finally {
      setBusy(false);
    }
  };

  if (!data) return error ? <Alert>{error}</Alert> : <FullSpinner />;
  const users = Array.from(new Set(data.sessions.map((s) => s.user)));

  return (
    <>
      <PageHead title="Verbundene Geräte" sub="Wo jemand angemeldet ist – Website, BCC-App, BCC-Sync und Netzlaufwerk. Unbekanntes Gerät? Abmelden und PIN ändern." />

      <div className="stack" style={{ gap: 14 }}>
        {users.length === 0 && <Card><Empty icon={<MonitorSmartphone size={26} />} title="Niemand angemeldet" /></Card>}
        {users.map((u) => {
          const list = data.sessions.filter((s) => s.user === u);
          const self = list.some((s) => s.current);
          return (
            <Card key={u} title={<>{u} <span className="faint small" style={{ fontWeight: 400 }}>· {list.length} {list.length === 1 ? "Anmeldung" : "Anmeldungen"}</span></>}
              actions={!self && <Button size="sm" variant="ghost" icon={<LogOut size={15} />} onClick={() => setConfirm({ kind: "user", user: u })}>Alle abmelden</Button>}>
              <div className="list">
                {list.map((s) => (
                  <div className="list-row" key={s.id} style={{ flexWrap: "wrap" }}>
                    <span className="faint">{icon(s)}</span>
                    <div className="grow">
                      <div className="row" style={{ gap: 8, flexWrap: "wrap" }}>
                        <strong>{s.agent}</strong>
                        <Badge tone="neutral">{s.app_label}</Badge>
                        {s.current && <Badge tone="accent">dieses Gerät</Badge>}
                        {s.rings && <Badge tone="neutral"><BellRing size={12} /> Erinnerungen</Badge>}
                      </div>
                      <div className="small faint">
                        <Dot tone={s.active ? "ok" : "neutral"} />&nbsp; {s.active ? "gerade aktiv" : `zuletzt ${relTime(s.last_seen)}`} · <span className="mono">{s.ip}</span> · angemeldet {relTime(s.created_at)}
                      </div>
                    </div>
                    {!s.current && <Button size="sm" icon={<LogOut size={15} />} onClick={() => setConfirm({ kind: "one", s })}>Abmelden</Button>}
                  </div>
                ))}
              </div>
            </Card>
          );
        })}

        <VpnCard />

        <Card title="Netzlaufwerk" icon={<HardDrive size={18} />}
          actions={<span className="small faint">Verbindungen werden immer verschlüsselt (SMB3)</span>}>
          {data.smb.length === 0 ? <div className="small faint">Gerade ist kein Gerät mit dem Netzlaufwerk verbunden.</div> : (
            <div className="list">
              {data.smb.map((m, i) => (
                <div className="list-row" key={i} style={{ flexWrap: "wrap" }}>
                  <span className="faint"><Laptop size={18} /></span>
                  <div className="grow">
                    <strong>{m.user || "?"}</strong> <span className="faint small">· {m.machine || m.ip} · {m.shares.join(", ") || "–"}</span>
                    <div className="small faint mono">{m.ip} · {m.protocol}</div>
                  </div>
                  {m.encrypted
                    ? <Badge tone="ok"><Lock size={12} /> verschlüsselt ({m.cipher})</Badge>
                    : <Badge tone="bad"><LockOpen size={12} /> unverschlüsselt</Badge>}
                </div>
              ))}
            </div>
          )}
        </Card>
      </div>

      <Dialog open={!!confirm} onClose={() => !busy && setConfirm(null)}
        title={confirm?.kind === "user" ? `Alle Geräte von ${confirm.user} abmelden?` : "Dieses Gerät abmelden?"}
        footer={<><Button onClick={() => setConfirm(null)} disabled={busy}>Abbrechen</Button>
          <Button variant="danger" loading={busy} onClick={run}>Abmelden</Button></>}>
        <p className="muted" style={{ margin: 0 }}>
          {confirm?.kind === "one" ? <>„{confirm.s.agent}“ ({confirm.s.app_label}) muss sich danach neu anmelden.</> :
            <>Website, App und BCC-Sync von {confirm?.kind === "user" ? confirm.user : ""} müssen sich neu anmelden. Kennt jemand Fremdes die PIN, zusätzlich unter „Benutzer“ die PIN ändern.</>}
          {confirm && data.sessions.some((s) => s.rings && (confirm.kind === "one" ? s.id === confirm.s.id : s.user === confirm.user)) && " Kalender-Erinnerungen kommen dann nicht mehr an."}
        </p>
      </Dialog>
    </>
  );
}
