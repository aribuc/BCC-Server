import { useState } from "react";
import type { FormEvent } from "react";
import { CheckCircle2, Clock, FileText, RefreshCw, Rocket, XCircle } from "lucide-react";
import { get, post } from "@ui/api";
import { Alert, Badge, Button, Card, Dialog, Empty, Field, Input, usePoll, useToast } from "@ui/components";
import type { Tone } from "@ui/components";
import { PageHead } from "@ui/shell";
import { date, dateTime } from "@ui/format";

interface Rel {
  id: string; kind: "server" | "android" | "windows" | "app" | "model" | "update"; status: string; created: number; finished?: number;
  sha?: string; subjects?: string[]; diffstat?: string[]; notes?: string; result?: string; approved_by?: string;
  app?: string; platform?: string; version?: string | number; dry?: boolean; model?: string;
}

const KIND: Record<string, string> = { server: "Server + Websites", android: "BCC-App (Android)", windows: "BCC-Sync (Windows)", app: "Own app", model: "AI model" };
const STATUS: Record<string, [string, Tone]> = {
  waiting: ["waiting for approval", "warn"], queued: ["queued", "neutral"], running: ["running", "neutral"],
  done: ["done", "ok"], unchanged: ["no change", "neutral"], failed: ["failed", "bad"],
  rejected: ["declined", "neutral"], cancelled: ["withdrawn", "neutral"],
};
interface Deploy { version: number | null; waiting: Rel[]; history: Rel[] }

const what = (r: Rel) => (r.kind === "update" ? `BCC Server of ${date(Number(r.version))}` : r.kind === "app" ? `${r.app} · ${r.platform} · ${r.version}` : r.kind === "model" ? `AI model · ${r.model}`
  : KIND[r.kind] + (r.dry ? " (test build)" : ""));

/** Updates from GitHub and releases the chats asked for. Server and websites only change after approval with the admin password. */
export default function Releases() {
  const toast = useToast();
  const { data, setData } = usePoll(() => get<Deploy>("/api/admin/deploy", { background: true }), 5000);
  const [approve, setApprove] = useState<Rel | null>(null);
  const [pw, setPw] = useState("");
  const [busy, setBusy] = useState(false);
  const [looking, setLooking] = useState(false);
  const [err, setErr] = useState<string | null>(null);
  const [log, setLog] = useState<{ rel: Rel; text: string } | null>(null);
  const reload = async () => setData(await get("/api/admin/deploy"));

  const check = async () => {
    setLooking(true);
    try {
      const d = await post<Deploy>("/api/admin/deploy/check");
      setData(d);
      if (!d.waiting.some((r) => r.kind === "update")) toast("ok", "The server is up to date.");
    } catch (e) { toast("bad", (e as Error).message); }
    finally { setLooking(false); }
  };
  const doApprove = async (e: FormEvent) => {
    e.preventDefault();
    if (!approve) return;
    setBusy(true); setErr(null);
    try {
      await post(`/api/admin/deploy/${approve.id}/approve`, { password: pw });
      toast("ok", "The installation is running. The pages are gone for a short time.");
      setApprove(null); setPw(""); reload();
    } catch (e2) { setErr((e2 as Error).message); }
    finally { setBusy(false); }
  };
  const reject = async (r: Rel) => {
    try { await post(`/api/admin/deploy/${r.id}/reject`); toast("ok", "Declined."); reload(); }
    catch (e) { toast("bad", (e as Error).message); }
  };
  const showLog = async (r: Rel) => {
    try { setLog({ rel: r, text: (await get<{ log: string }>(`/api/admin/deploy/${r.id}/log`)).log || "(noch kein Protokoll)" }); }
    catch (e) { toast("bad", (e as Error).message); }
  };

  return (
    <>
      <PageHead title="Updates" sub="The server looks for a new version every night. It is only installed when you agree." />
      <Card title="New version" icon={<Clock size={18} />}
        actions={<Button size="sm" loading={looking} onClick={check} icon={<RefreshCw size={15} />}>Check now</Button>}>
        {!!data?.version && <p className="small faint" style={{ marginTop: 0 }}>Installed: version of {date(data.version)}</p>}
        {!data ? <div className="small faint">Loading…</div> : data.waiting.length === 0 ? (
          <Empty icon={<CheckCircle2 size={26} />} title="Nothing to do" text="New versions appear here. You also get a message on your phone." />
        ) : data.waiting.map((r) => (
          <div key={r.id} className="stack" style={{ gap: 8, paddingBottom: 12, marginBottom: 12, borderBottom: "1px solid var(--border)" }}>
            <div className="row" style={{ gap: 8, flexWrap: "wrap" }}>
              <strong>{what(r)}</strong>{r.kind !== "update" && <span className="small faint mono">{r.id} · commit {r.sha?.slice(0, 10)}</span>}
              <span className="grow" />
              <Button size="sm" onClick={() => reject(r)} icon={<XCircle size={15} />}>{r.kind === "update" ? "Skip" : "Decline"}</Button>
              <Button size="sm" variant="primary" icon={<Rocket size={15} />} onClick={() => { setApprove(r); setErr(null); setPw(""); }}>{r.kind === "update" ? "Install" : "Approve"}</Button>
            </div>
            {r.kind === "update" ? <div className="small">{r.notes}</div> : <div className="small">
              <div className="faint">Changes:</div>
              <ul style={{ margin: "4px 0 0", paddingLeft: 18 }}>{(r.subjects ?? []).slice(0, 15).map((s, i) => <li key={i}>{s.replace(/^\w+ /, "")}</li>)}</ul>
            </div>}
            {!!r.diffstat?.length && (
              <details className="small"><summary className="faint">Changed files ({r.diffstat.length - 1})</summary>
                <pre className="mono" style={{ whiteSpace: "pre-wrap", fontSize: ".75rem", margin: "6px 0 0" }}>{r.diffstat.join("\n")}</pre>
              </details>
            )}
          </div>
        ))}
      </Card>

      <div className="section-gap" />
      <Card title="History" icon={<FileText size={18} />}>
        {!data?.history.length ? <div className="small faint">No updates yet.</div> : (
          <div className="list">
            {data.history.map((r) => {
              const [label, tone] = STATUS[r.status] ?? [r.status, "neutral"];
              return (
                <div className="list-row" key={r.id} style={{ flexWrap: "wrap" }}>
                  <div className="grow" style={{ minWidth: 0 }}>
                    <strong>{what(r)}</strong> <span className="small faint">{dateTime(r.created)}</span>
                    <div className="small faint ellipsis">{r.result || r.notes || ""}{r.approved_by ? ` · approved by ${r.approved_by}` : ""}</div>
                  </div>
                  <Badge tone={tone}>{label}</Badge>
                  <Button size="sm" variant="ghost" onClick={() => showLog(r)}>Log</Button>
                </div>
              );
            })}
          </div>
        )}
      </Card>

      <Dialog open={!!approve} onClose={() => !busy && setApprove(null)} title={`${approve?.kind === "update" ? "Install" : "Approve"} ${approve ? what(approve) : ""}?`}
        footer={<><Button onClick={() => setApprove(null)} disabled={busy}>Cancel</Button>
          <Button type="submit" form="approve" variant="primary" loading={busy}>{approve?.kind === "update" ? "Install" : "Approve"}</Button></>}>
        <form id="approve" className="stack" onSubmit={doApprove}>
          {err && <Alert>{err}</Alert>}
          {approve?.kind === "update" ? <p className="muted" style={{ margin: 0 }}>The server is gone for a few minutes meanwhile. Your files and
            photos stay as they are. If the new version does not start, the current one comes back by itself.</p>
          : <p className="muted" style={{ margin: 0 }}>The server tests the version once more and installs it. The NAS, the administration and the websites are gone for 1 to 2 minutes.
            Only approve this if you asked for the update yourself.</p>}
          <Field label="Admin password to confirm">
            {(id) => <Input id={id} type="password" autoComplete="current-password" value={pw} onChange={(e) => setPw(e.target.value)} required autoFocus />}
          </Field>
        </form>
      </Dialog>

      <Dialog open={!!log} onClose={() => setLog(null)} title={`Log ${log?.rel.id ?? ""}`} wide footer={<Button onClick={() => setLog(null)}>Close</Button>}>
        <pre className="mono" style={{ whiteSpace: "pre-wrap", fontSize: ".75rem", maxHeight: "60vh", overflow: "auto", margin: 0 }}>{log?.text}</pre>
      </Dialog>
    </>
  );
}
