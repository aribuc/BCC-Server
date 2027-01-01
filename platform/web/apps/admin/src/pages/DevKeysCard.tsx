import { useEffect, useState } from "react";
import type { FormEvent } from "react";
import { Bot, Plus, Trash2 } from "lucide-react";
import { get, post } from "@ui/api";
import { Alert, Button, Card, Dialog, Field, Input, useToast } from "@ui/components";

interface Key { fingerprint: string | null; type: string; comment: string }

/** Keys of the chat access: only git push, tests, release requests and read-only status - no shell, no root. */
export default function DevKeysCard() {
  const toast = useToast();
  const [keys, setKeys] = useState<Key[] | null>(null);
  const [adding, setAdding] = useState(false);
  const [name, setName] = useState("");
  const [key, setKey] = useState("");
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState<string | null>(null);
  const [remove, setRemove] = useState<Key | null>(null);
  const load = () => get<{ keys: Key[] }>("/api/admin/devkeys").then((d) => setKeys(d.keys)).catch((e) => setErr(e.message));
  useEffect(() => { load(); }, []);

  const add = async (e: FormEvent) => {
    e.preventDefault();
    setBusy(true); setErr(null);
    try {
      await post("/api/admin/devkeys", { name, key });
      toast("ok", `Chat key “${name}” added.`);
      setAdding(false); setName(""); setKey(""); load();
    } catch (e2) { setErr((e2 as Error).message); }
    finally { setBusy(false); }
  };
  const doRemove = async () => {
    if (!remove?.fingerprint) return;
    setBusy(true);
    try {
      await post("/api/admin/devkeys/remove", { fingerprint: remove.fingerprint });
      toast("ok", `“${remove.comment}” no longer has access.`);
      setRemove(null); load();
    } catch (e2) { toast("bad", (e2 as Error).message); }
    finally { setBusy(false); }
  };

  return (
    <Card title="Access for chats (code only)" icon={<Bot size={18} />}
      actions={<Button size="sm" icon={<Plus size={15} />} onClick={() => { setAdding(true); setErr(null); }}>Add</Button>}>
      <p className="small muted" style={{ margin: "0 0 10px" }}>
        With these keys Claude chats can upload code, start tests and ask for updates: no console, no admin rights.
        Updates of the server and the websites wait for your approval (Updates). If you suspect misuse, remove the key here.
      </p>
      {keys === null ? <div className="small faint">Loading…</div> : keys.length === 0 ? <div className="small faint">No chat has access.</div> : (
        <div className="list">
          {keys.map((k, i) => (
            <div className="list-row" key={k.fingerprint ?? i}>
              <div className="grow" style={{ minWidth: 0 }}>
                <strong>{k.comment}</strong>
                <div className="small faint mono ellipsis">{k.type} · {k.fingerprint}</div>
              </div>
              <Button size="sm" variant="ghost" icon={<Trash2 size={15} />} onClick={() => setRemove(k)} aria-label={`Remove ${k.comment}`} />
            </div>
          ))}
        </div>
      )}
      <Dialog open={adding} onClose={() => !busy && setAdding(false)} title="Add chat key" wide
        footer={<><Button onClick={() => setAdding(false)} disabled={busy}>Cancel</Button>
          <Button type="submit" form="devkey-add" variant="primary" loading={busy}>Add</Button></>}>
        <form id="devkey-add" className="stack" onSubmit={add}>
          {err && <Alert>{err}</Alert>}
          <Field label="Name" hint="e.g. mia-pc-chats">{(id) => <Input id={id} value={name} onChange={(e) => setName(e.target.value)} required autoFocus />}</Field>
          <Field label="Public key" hint={<>The content of <span className="mono">bcc_dev.pub</span>, never the private key.</>}>
            {(id) => <textarea id={id} className="input mono" style={{ height: 90, padding: 10 }} value={key} onChange={(e) => setKey(e.target.value)} spellCheck={false} required />}
          </Field>
        </form>
      </Dialog>
      <Dialog open={!!remove} onClose={() => !busy && setRemove(null)} title={`Remove “${remove?.comment ?? ""}”?`}
        footer={<><Button onClick={() => setRemove(null)} disabled={busy}>Cancel</Button>
          <Button variant="danger" loading={busy} onClick={doRemove}>Remove</Button></>}>
        <p className="muted" style={{ margin: 0 }}>Chats with this key can no longer upload or ask for anything.</p>
      </Dialog>
    </Card>
  );
}
