import { useEffect, useState } from "react";
import type { FormEvent } from "react";
import { History, KeyRound, Plus, ShieldCheck, Terminal, Trash2 } from "lucide-react";
import { get, post } from "@ui/api";
import { Alert, Badge, Button, Card, Dialog, Dot, Empty, Field, FullSpinner, Input, useToast } from "@ui/components";
import { PageHead } from "@ui/shell";
import { dateTime } from "@ui/format";
import DevKeysCard from "./DevKeysCard";
import { IP } from "../address";

interface Key { fingerprint: string | null; type: string; bits: number; comment: string }
interface Login { ts: number; method: string; user: string; ip: string; key: string }
interface SshInfo { user: string; keys: Key[]; logins: Login[]; failed_30d: number; config: Record<string, string> }

/** an = green, aus = red (the hint below each row says which setting is the safe one) */
const yesNo = (v: string | undefined, good: "yes" | "no") => (
  <span className="row" style={{ gap: 8 }}>
    <span className="small faint hide-xs">{v === good ? "recommended" : "not recommended"}</span>
    <Badge tone={v === "yes" ? "ok" : v === "no" ? "bad" : "neutral"}>{v === "yes" ? "on" : v === "no" ? "off" : v ?? "?"}</Badge>
  </span>
);

export default function Ssh() {
  const toast = useToast();
  const [info, setInfo] = useState<SshInfo | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [adding, setAdding] = useState(false);
  const [name, setName] = useState("");
  const [key, setKey] = useState("");
  const [busy, setBusy] = useState(false);
  const [addError, setAddError] = useState<string | null>(null);
  const [remove, setRemove] = useState<Key | null>(null);

  const load = () => get<SshInfo>("/api/admin/ssh").then(setInfo).catch((e) => setError(e.message));
  useEffect(() => { load(); }, []);

  const add = async (e: FormEvent) => {
    e.preventDefault();
    setBusy(true);
    setAddError(null);
    try {
      await post("/api/admin/ssh/keys", { name, key });
      toast("ok", `Key “${name}” added.`);
      setAdding(false);
      setName("");
      setKey("");
      load();
    } catch (err) {
      setAddError((err as Error).message);
    } finally {
      setBusy(false);
    }
  };

  const doRemove = async () => {
    if (!remove?.fingerprint) return;
    setBusy(true);
    try {
      await post("/api/admin/ssh/keys/remove", { fingerprint: remove.fingerprint });
      toast("ok", `“${remove.comment}” can no longer sign in through SSH.`);
      setRemove(null);
      load();
    } catch (err) {
      toast("bad", (err as Error).message);
    } finally {
      setBusy(false);
    }
  };

  if (!info) return error ? <Alert>{error}</Alert> : <FullSpinner />;
  const lastKey = info.keys.filter((k) => k.fingerprint).length <= 1;

  return (
    <>
      <PageHead title="SSH access" sub={<>Who may sign in to the console of the server, as <span className="mono">{info.user}</span> and only with a key.</>}
        actions={<Button variant="primary" icon={<Plus size={16} />} onClick={() => { setAdding(true); setAddError(null); }}>Add key</Button>} />

      <div className="grid grid-2" style={{ alignItems: "start" }}>
        <Card title="Allowed keys" icon={<KeyRound size={18} />}>
          {info.keys.length === 0 ? <Empty icon={<KeyRound size={26} />} title="No keys" /> : (
            <div className="list">
              {info.keys.map((k, i) => (
                <div className="list-row" key={k.fingerprint ?? i} style={{ flexWrap: "wrap" }}>
                  <div className="grow" style={{ minWidth: 0 }}>
                    <strong className="ellipsis" style={{ display: "block" }}>{k.comment}</strong>
                    <div className="small faint mono ellipsis">{k.type} · {k.fingerprint ?? "invalid line"}</div>
                  </div>
                  <Button size="sm" variant="ghost" icon={<Trash2 size={15} />} disabled={!k.fingerprint || lastKey}
                    title={lastKey ? "The last key cannot be removed" : "Remove"}
                    onClick={() => setRemove(k)} aria-label={`Remove ${k.comment}`} />
                </div>
              ))}
            </div>
          )}
          {lastKey && info.keys.length > 0 && <p className="small faint" style={{ marginBottom: 0 }}>The last key cannot be removed, otherwise nobody could reach the server through SSH any more.</p>}
          {info.keys.length === 0 && <p className="small faint" style={{ marginBottom: 0 }}>Nobody has console access, on purpose. Add a key here for an emergency and remove it again afterwards.</p>}
        </Card>

        <div className="stack" style={{ gap: 16 }}>
          <Card title="Settings" icon={<ShieldCheck size={18} />}>
            <div className="list">
              <div className="list-row"><span className="grow">Sign-in with a key</span>{yesNo(info.config.pubkeyauthentication, "yes")}</div>
              <div className="list-row"><span className="grow">Sign-in with a password</span>{yesNo(info.config.passwordauthentication, "no")}</div>
              <div className="list-row"><span className="grow">Sign-in as root</span>{yesNo(info.config.permitrootlogin, "no")}</div>
              <div className="list-row"><span>Reachable</span><span className="grow small faint" style={{ textAlign: "right" }}>home network only (also through the VPN of your router) · port {info.config.port ?? "22"}</span></div>
            </div>
          </Card>
          <Card title="How to connect" icon={<Terminal size={18} />}>
            <div className="mono small" style={{ padding: "8px 12px", background: "var(--bg-sunken)", borderRadius: 8 }}>ssh {info.user}@{IP}</div>
            <p className="small faint" style={{ marginBottom: 0 }}>Only works from a device whose key is in the list.</p>
          </Card>
        </div>
      </div>

      <div className="section-gap" />
      <DevKeysCard />

      <div className="section-gap" />
      <Card title="Last sign-ins (30 days)" icon={<History size={18} />}
        actions={info.failed_30d > 0 ? <Badge tone="warn">{info.failed_30d} failed attempts</Badge> : <Badge tone="ok">no failed attempts</Badge>}>
        {info.logins.length === 0 ? <div className="small faint">No sign-ins.</div> : (
          <div className="log">
            {info.logins.slice(0, 15).map((l, i) => (
              <div className="log-row" key={i}>
                <span className="faint">{dateTime(l.ts)}</span>
                <span className="row" style={{ gap: 6 }}><Dot tone="ok" /><span className="mono">{l.ip}</span></span>
                <span>{l.user} · with key <strong>{l.key || l.method}</strong></span>
              </div>
            ))}
          </div>
        )}
      </Card>

      <Dialog open={adding} onClose={() => !busy && setAdding(false)} title="Add SSH key" wide
        footer={<><Button onClick={() => setAdding(false)} disabled={busy}>Cancel</Button>
          <Button type="submit" form="ssh-add" variant="primary" loading={busy}>Add</Button></>}>
        <form id="ssh-add" className="stack" onSubmit={add}>
          {addError && <Alert>{addError}</Alert>}
          <Field label="Name of the device" hint="e.g. mia-laptop. Shown in the list and next to the sign-ins.">
            {(id) => <Input id={id} value={name} onChange={(e) => setName(e.target.value)} required autoFocus />}
          </Field>
          <Field label="Public key" hint={<>The content of the file <span className="mono">id_ed25519.pub</span>, it starts with <span className="mono">ssh-ed25519 AAAA…</span>. Never paste the private key (without .pub)!</>}>
            {(id) => (
              <textarea id={id} className="input mono" style={{ height: 96, padding: 10, resize: "vertical" }} value={key}
                onChange={(e) => setKey(e.target.value)} spellCheck={false} required placeholder="ssh-ed25519 AAAAC3Nza… name@pc" />
            )}
          </Field>
          <details className="small muted">
            <summary>How do I get a key?</summary>
            <p>Run this once on the new device (Windows: PowerShell, Linux: terminal):</p>
            <div className="mono" style={{ padding: "8px 12px", background: "var(--bg-sunken)", borderRadius: 8 }}>ssh-keygen -t ed25519</div>
            <p>Then paste the content of <span className="mono">~/.ssh/id_ed25519.pub</span> (Windows: <span className="mono">C:\Users\NAME\.ssh\id_ed25519.pub</span>) here.</p>
          </details>
        </form>
      </Dialog>

      <Dialog open={!!remove} onClose={() => !busy && setRemove(null)} title={`Remove “${remove?.comment ?? ""}”?`}
        footer={<><Button onClick={() => setRemove(null)} disabled={busy}>Cancel</Button>
          <Button variant="danger" loading={busy} onClick={doRemove}>Remove</Button></>}>
        <p className="muted" style={{ margin: 0 }}>This device can no longer sign in through SSH after that. Open connections stay until they are closed.</p>
      </Dialog>
    </>
  );
}
