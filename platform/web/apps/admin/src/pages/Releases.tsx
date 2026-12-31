import { useState } from "react";
import type { FormEvent } from "react";
import { CheckCircle2, Clock, FileText, Rocket, XCircle } from "lucide-react";
import { get, post } from "@ui/api";
import { Alert, Badge, Button, Card, Dialog, Empty, Field, Input, usePoll, useToast } from "@ui/components";
import type { Tone } from "@ui/components";
import { PageHead } from "@ui/shell";
import { dateTime } from "@ui/format";

interface Rel {
  id: string; kind: "server" | "android" | "windows" | "app" | "model"; status: string; created: number; finished?: number;
  sha?: string; subjects?: string[]; diffstat?: string[]; notes?: string; result?: string; approved_by?: string;
  app?: string; platform?: string; version?: string; dry?: boolean; model?: string;
}

const KIND: Record<string, string> = { server: "Server + Websites", android: "BCC-App (Android)", windows: "BCC-Sync (Windows)", app: "Eigene App", model: "KI-Modell" };
const STATUS: Record<string, [string, Tone]> = {
  waiting: ["wartet auf Freigabe", "warn"], queued: ["in der Warteschlange", "neutral"], running: ["läuft", "neutral"],
  done: ["fertig", "ok"], unchanged: ["keine Änderung", "neutral"], failed: ["fehlgeschlagen", "bad"],
  rejected: ["abgelehnt", "neutral"], cancelled: ["zurückgezogen", "neutral"],
};
const what = (r: Rel) => (r.kind === "app" ? `${r.app} · ${r.platform} · ${r.version}` : r.kind === "model" ? `KI-Modell · ${r.model}`
  : KIND[r.kind] + (r.dry ? " (Probe-Build)" : ""));

/** Releases the chats asked for. Server/website releases only go live after approval with the admin password. */
export default function Releases() {
  const toast = useToast();
  const { data, setData } = usePoll(() => get<{ waiting: Rel[]; history: Rel[] }>("/api/admin/deploy", { background: true }), 5000);
  const [approve, setApprove] = useState<Rel | null>(null);
  const [pw, setPw] = useState("");
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState<string | null>(null);
  const [log, setLog] = useState<{ rel: Rel; text: string } | null>(null);
  const reload = async () => setData(await get("/api/admin/deploy"));

  const doApprove = async (e: FormEvent) => {
    e.preventDefault();
    if (!approve) return;
    setBusy(true); setErr(null);
    try {
      await post(`/api/admin/deploy/${approve.id}/approve`, { password: pw });
      toast("ok", "Freigegeben – wird jetzt getestet und ausgerollt. Die Seiten sind dabei kurz nicht erreichbar.");
      setApprove(null); setPw(""); reload();
    } catch (e2) { setErr((e2 as Error).message); }
    finally { setBusy(false); }
  };
  const reject = async (r: Rel) => {
    try { await post(`/api/admin/deploy/${r.id}/reject`); toast("ok", "Abgelehnt."); reload(); }
    catch (e) { toast("bad", (e as Error).message); }
  };
  const showLog = async (r: Rel) => {
    try { setLog({ rel: r, text: (await get<{ log: string }>(`/api/admin/deploy/${r.id}/log`)).log || "(noch kein Protokoll)" }); }
    catch (e) { toast("bad", (e as Error).message); }
  };

  return (
    <>
      <PageHead title="Freigaben" sub="Updates, die in einem Chat vorbereitet wurden. Server und Websites gehen erst nach deiner Freigabe live; Apps nach bestandenen Tests von selbst." />
      <Card title="Wartet auf Freigabe" icon={<Clock size={18} />}>
        {!data ? <div className="small faint">Lade…</div> : data.waiting.length === 0 ? (
          <Empty icon={<CheckCircle2 size={26} />} title="Nichts offen" text="Neue Server-Updates aus einem Chat erscheinen hier – du bekommst dann auch eine Nachricht aufs Handy." />
        ) : data.waiting.map((r) => (
          <div key={r.id} className="stack" style={{ gap: 8, paddingBottom: 12, marginBottom: 12, borderBottom: "1px solid var(--border)" }}>
            <div className="row" style={{ gap: 8, flexWrap: "wrap" }}>
              <strong>{what(r)}</strong><span className="small faint mono">{r.id} · Commit {r.sha?.slice(0, 10)}</span>
              <span className="grow" />
              <Button size="sm" onClick={() => reject(r)} icon={<XCircle size={15} />}>Ablehnen</Button>
              <Button size="sm" variant="primary" icon={<Rocket size={15} />} onClick={() => { setApprove(r); setErr(null); setPw(""); }}>Freigeben</Button>
            </div>
            <div className="small">
              <div className="faint">Änderungen:</div>
              <ul style={{ margin: "4px 0 0", paddingLeft: 18 }}>{(r.subjects ?? []).slice(0, 15).map((s, i) => <li key={i}>{s.replace(/^\w+ /, "")}</li>)}</ul>
            </div>
            {!!r.diffstat?.length && (
              <details className="small"><summary className="faint">Geänderte Dateien ({r.diffstat.length - 1})</summary>
                <pre className="mono" style={{ whiteSpace: "pre-wrap", fontSize: ".75rem", margin: "6px 0 0" }}>{r.diffstat.join("\n")}</pre>
              </details>
            )}
          </div>
        ))}
      </Card>

      <div className="section-gap" />
      <Card title="Verlauf" icon={<FileText size={18} />}>
        {!data?.history.length ? <div className="small faint">Noch keine Releases.</div> : (
          <div className="list">
            {data.history.map((r) => {
              const [label, tone] = STATUS[r.status] ?? [r.status, "neutral"];
              return (
                <div className="list-row" key={r.id} style={{ flexWrap: "wrap" }}>
                  <div className="grow" style={{ minWidth: 0 }}>
                    <strong>{what(r)}</strong> <span className="small faint">{dateTime(r.created)}</span>
                    <div className="small faint ellipsis">{r.result || r.notes || ""}{r.approved_by ? ` · freigegeben von ${r.approved_by}` : ""}</div>
                  </div>
                  <Badge tone={tone}>{label}</Badge>
                  <Button size="sm" variant="ghost" onClick={() => showLog(r)}>Protokoll</Button>
                </div>
              );
            })}
          </div>
        )}
      </Card>

      <Dialog open={!!approve} onClose={() => !busy && setApprove(null)} title={`${approve ? what(approve) : ""} freigeben?`}
        footer={<><Button onClick={() => setApprove(null)} disabled={busy}>Abbrechen</Button>
          <Button type="submit" form="approve" variant="primary" loading={busy}>Freigeben</Button></>}>
        <form id="approve" className="stack" onSubmit={doApprove}>
          {err && <Alert>{err}</Alert>}
          <p className="muted" style={{ margin: 0 }}>Der Server testet die Version noch einmal und installiert sie. NAS, Verwaltung und Websites sind dabei 1–2 Minuten nicht erreichbar.
            Nur freigeben, wenn du dieses Update selbst in einem Chat angestoßen hast.</p>
          <Field label="Admin-Passwort zur Bestätigung">
            {(id) => <Input id={id} type="password" autoComplete="current-password" value={pw} onChange={(e) => setPw(e.target.value)} required autoFocus />}
          </Field>
        </form>
      </Dialog>

      <Dialog open={!!log} onClose={() => setLog(null)} title={`Protokoll ${log?.rel.id ?? ""}`} wide footer={<Button onClick={() => setLog(null)}>Schließen</Button>}>
        <pre className="mono" style={{ whiteSpace: "pre-wrap", fontSize: ".75rem", maxHeight: "60vh", overflow: "auto", margin: 0 }}>{log?.text}</pre>
      </Dialog>
    </>
  );
}
