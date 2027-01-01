import { useState } from "react";
import { Copy, KeyRound, Lock, LockOpen, Play } from "lucide-react";
import { get, post } from "@ui/api";
import { Alert, Badge, Button, Card, Dialog, Field, Input, Meter, Spinner, usePoll } from "@ui/components";

interface Progress { status: "running" | "done" | "error"; step: string; percent: number; started: number; updated: number }
interface Check {
  ok: boolean;
  problems: string[];
  encrypted: boolean;
  running: boolean;
  resume: boolean;
  state: Progress | null;
  cipher?: string;
  model?: string;
  size?: number;
  used?: number;
  backup_free?: number;
}

const gb = (b?: number) => (b == null ? "?" : `${(b / 1024 ** 3).toFixed(b < 10 * 1024 ** 3 ? 1 : 0)} GB`);

/** One-time encryption of the NAS SSD (LUKS2) + its recovery key. */
export default function NasEncryptionCard() {
  const { data, error } = usePoll(() => get<Check>("/api/admin/nas-encryption", { background: true }), 5000);
  const [dialog, setDialog] = useState<"start" | "key" | null>(null);
  const [pw, setPw] = useState("");
  const [key, setKey] = useState<string | null>(null);
  const [err, setErr] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  const close = () => { setDialog(null); setKey(null); setPw(""); setErr(null); };
  const confirm = async () => {
    setBusy(true); setErr(null);
    try {
      if (dialog === "key") setKey((await post<{ key: string }>("/api/admin/nas-encryption/key", { password: pw })).key);
      else { await post("/api/admin/nas-encryption/start", { password: pw }); close(); }
      setPw("");
    } catch (e) { setErr((e as Error).message); }
    finally { setBusy(false); }
  };

  const st = data?.state;
  const running = !!data?.running;
  const stopped = !running && st?.status === "error";
  const done = !!data?.encrypted && !running && !data?.resume;

  const badge = !data ? null
    : running ? <Badge tone="accent">running</Badge>
    : stopped ? <Badge tone="bad">stopped</Badge>
    : done ? <Badge tone="ok">encrypted</Badge>
    : <Badge tone="warn">not encrypted</Badge>;

  return (
    <Card title="Encryption of the NAS" icon={done ? <Lock size={18} /> : <LockOpen size={18} />}
      actions={<div style={{ display: "flex", gap: 8, alignItems: "center" }}>{badge}{done && <Button size="sm" icon={<KeyRound size={15} />} onClick={() => setDialog("key")}>Recovery key</Button>}</div>}>
      <div className="stack small">
        {error && <Alert>{error}</Alert>}
        {!data && !error && <Spinner />}

        {data && done && (
          <p className="muted" style={{ margin: 0 }}>
            The disk with your photos and files is encrypted (LUKS2, {data.cipher || "AES-256"}). The server unlocks it by itself when it starts.
            Whoever takes the disk out cannot read anything without the key. <strong>Show the recovery key once and keep it safe</strong>:
            it opens the disk on any Linux computer.
          </p>
        )}

        {data && (running || (st && st.status !== "done" && (data.resume || stopped))) && st && (
          <div className="stack">
            <Meter value={st.percent} warnAt={101} badAt={101} />
            <span>{st.percent} % – {st.step}</span>
            {running && <span className="muted">The NAS, the network drive and the phone backup pause until the end. The administration stays reachable, except for a few minutes while the copy is checked. Please do not switch the server off.</span>}
          </div>
        )}

        {data && stopped && (
          <Alert>
            Stopped. Nothing is lost: until the end there is a checked copy of everything on the backup disk.
            {data.resume ? " “Continue” goes on where it stopped." : " The NAS disk works as before."}
          </Alert>
        )}

        {data && !data.encrypted && !running && (
          <>
            <p className="muted" style={{ margin: 0 }}>
              Encrypts the NAS disk once{data.model ? ` (${data.model.trim()}, ${gb(data.size)})` : ""} with LUKS2 (AES-256). It copies all data
              ({gb(data.used)}) to the backup disk and checks it → encrypts the NAS disk → copies the data back and checks it.
              Takes about an hour. The NAS, the network drive and the phone backup pause meanwhile.
            </p>
            {data.problems.length > 0 && !data.resume && (
              <Alert tone="warn">Cannot start yet: {data.problems.join("; ")}</Alert>
            )}
          </>
        )}

        {data && !running && (data.resume || (!data.encrypted && data.ok)) && (
          <div>
            <Button variant="primary" icon={<Play size={15} />} onClick={() => setDialog("start")}>
              {data.resume ? "Continue" : "Start encryption"}
            </Button>
          </div>
        )}
      </div>

      <Dialog open={dialog !== null} onClose={close} title={dialog === "key" ? "NAS recovery key" : "Encrypt the NAS disk"}
        footer={key ? <Button onClick={close}>Close</Button> : <><Button onClick={close} disabled={busy}>Cancel</Button>
          <Button variant="primary" loading={busy} disabled={!pw} onClick={confirm}>{dialog === "key" ? "Show" : "Start now"}</Button></>}>
        {key ? (
          <div className="stack">
            <div className="addr" style={{ padding: "10px 12px" }}>
              <span className="mono" style={{ fontSize: "1.1rem", letterSpacing: ".04em" }}>{key}</span>
              <button aria-label="Copy" onClick={() => navigator.clipboard?.writeText(key)}><Copy size={16} /></button>
            </div>
            <p className="muted small" style={{ margin: 0 }}>Save it in your password manager now (entry “BCC NAS key”) and write it down as well.
              The log notes that it was shown.</p>
          </div>
        ) : (
          <div className="stack">
            {err && <Alert>{err}</Alert>}
            {dialog === "start" && (
              <Alert tone="warn">The NAS, the network drive and the phone backup are gone for about an hour from now on. Do not switch the server off meanwhile.</Alert>
            )}
            <Field label="Admin password to confirm">{(id) => <Input id={id} type="password" value={pw} onChange={(e) => setPw(e.target.value)} autoFocus />}</Field>
          </div>
        )}
      </Dialog>
    </Card>
  );
}
