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
      toast("ok", `Chat-Schlüssel „${name}“ hinzugefügt.`);
      setAdding(false); setName(""); setKey(""); load();
    } catch (e2) { setErr((e2 as Error).message); }
    finally { setBusy(false); }
  };
  const doRemove = async () => {
    if (!remove?.fingerprint) return;
    setBusy(true);
    try {
      await post("/api/admin/devkeys/remove", { fingerprint: remove.fingerprint });
      toast("ok", `„${remove.comment}“ hat keinen Zugang mehr.`);
      setRemove(null); load();
    } catch (e2) { toast("bad", (e2 as Error).message); }
    finally { setBusy(false); }
  };

  return (
    <Card title="Zugang für Chats (nur Code)" icon={<Bot size={18} />}
      actions={<Button size="sm" icon={<Plus size={15} />} onClick={() => { setAdding(true); setErr(null); }}>Hinzufügen</Button>}>
      <p className="small muted" style={{ margin: "0 0 10px" }}>
        Mit diesen Schlüsseln können Claude-Chats Code hochladen, Tests starten und Updates beantragen – keine Konsole, keine Admin-Rechte.
        Server- und Website-Updates warten auf deine Freigabe (Freigaben). Bei Verdacht auf Missbrauch: Schlüssel hier entfernen.
      </p>
      {keys === null ? <div className="small faint">Lade…</div> : keys.length === 0 ? <div className="small faint">Kein Chat hat Zugang.</div> : (
        <div className="list">
          {keys.map((k, i) => (
            <div className="list-row" key={k.fingerprint ?? i}>
              <div className="grow" style={{ minWidth: 0 }}>
                <strong>{k.comment}</strong>
                <div className="small faint mono ellipsis">{k.type} · {k.fingerprint}</div>
              </div>
              <Button size="sm" variant="ghost" icon={<Trash2 size={15} />} onClick={() => setRemove(k)} aria-label={`${k.comment} entfernen`} />
            </div>
          ))}
        </div>
      )}
      <Dialog open={adding} onClose={() => !busy && setAdding(false)} title="Chat-Schlüssel hinzufügen" wide
        footer={<><Button onClick={() => setAdding(false)} disabled={busy}>Abbrechen</Button>
          <Button type="submit" form="devkey-add" variant="primary" loading={busy}>Hinzufügen</Button></>}>
        <form id="devkey-add" className="stack" onSubmit={add}>
          {err && <Alert>{err}</Alert>}
          <Field label="Name" hint="z. B. mia-pc-chats">{(id) => <Input id={id} value={name} onChange={(e) => setName(e.target.value)} required autoFocus />}</Field>
          <Field label="Öffentlicher Schlüssel" hint={<>Inhalt von <span className="mono">bcc_dev.pub</span> (siehe Anleitung) – nie den privaten Schlüssel.</>}>
            {(id) => <textarea id={id} className="input mono" style={{ height: 90, padding: 10 }} value={key} onChange={(e) => setKey(e.target.value)} spellCheck={false} required />}
          </Field>
        </form>
      </Dialog>
      <Dialog open={!!remove} onClose={() => !busy && setRemove(null)} title={`„${remove?.comment ?? ""}“ entfernen?`}
        footer={<><Button onClick={() => setRemove(null)} disabled={busy}>Abbrechen</Button>
          <Button variant="danger" loading={busy} onClick={doRemove}>Entfernen</Button></>}>
        <p className="muted" style={{ margin: 0 }}>Chats mit diesem Schlüssel können danach nichts mehr hochladen oder beantragen.</p>
      </Dialog>
    </Card>
  );
}
