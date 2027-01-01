import { useEffect, useState } from "react";
import type { ChangeEvent, FormEvent } from "react";
import { KeyRound, Plus, Trash2 } from "lucide-react";
import { get, post } from "@ui/api";
import { Alert, Badge, Button, Card, Dialog, Field, Input, useToast } from "@ui/components";
import { relTime } from "@ui/format";
import { checkPoolFiles, FILE_MAX, POOL_MAX, stockInfo, whoText } from "./vpnPool";

interface Profile { id: number; user: string | null; pool: boolean; label: string; endpoint: string | null; created_at: number; claimed_at: number | null; claimed_by: string | null; waiting: boolean }
interface UserRow { name: string; kind: string }

/** Travel VPN for the BCC app: upload the FRITZ!Box WireGuard file of a device, the person's app picks it up by itself. */
export default function VpnCard() {
  const toast = useToast();
  const [list, setList] = useState<Profile[] | null>(null);
  const [left, setLeft] = useState(0);
  const [files, setFiles] = useState<{ name: string; config: string }[]>([]);
  const [people, setPeople] = useState<string[]>([]);
  const [adding, setAdding] = useState(false);
  const [user, setUser] = useState("");
  const [label, setLabel] = useState("");
  const [conf, setConf] = useState("");
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState<string | null>(null);
  const [remove, setRemove] = useState<Profile | null>(null);

  const load = () => get<{ profiles: Profile[]; pool_left: number }>("/api/admin/vpn")
    .then((d) => { setList(d.profiles); setLeft(d.pool_left); }).catch((e) => setErr(e.message));
  const stock = user === "";   // "" = stock for every new device
  useEffect(() => {
    load();
    get<UserRow[]>("/api/admin/users").then((d) => setPeople(d.filter((u) => u.kind !== "device").map((u) => u.name))).catch(() => {});
  }, []);

  const pickFile = async (e: ChangeEvent<HTMLInputElement>) => {
    const f = e.target.files?.[0];
    if (!f) return;
    if (f.size > FILE_MAX) { setErr("The file is too big, this is not a WireGuard file."); return; }
    setConf(await f.text());
  };
  const pickFiles = async (e: ChangeEvent<HTMLInputElement>) => {
    const chosen = Array.from(e.target.files ?? []);
    e.target.value = "";   // the same files can be chosen again after an error
    const bad = checkPoolFiles(chosen);
    setErr(bad);
    setFiles(bad ? [] : await Promise.all(chosen.map(async (f) => ({ name: f.name, config: await f.text() }))));
  };
  const addStock = async () => {
    const r = await post<{ added: number; errors: { name: string; error: string }[]; warnings: string[] }>("/api/admin/vpn/pool", { files });
    const lines = r.errors.map((x) => `${x.name}: ${x.error}`).concat(r.warnings);
    if (r.added) toast(lines.length ? "bad" : "ok", `${r.added} added to the stock. Every new device picks one up at home.`);
    if (lines.length) { setErr(lines.join("\n")); setFiles([]); load(); return; }
    setAdding(false); setFiles([]); load();
  };
  const add = async (e: FormEvent) => {
    e.preventDefault();
    setBusy(true); setErr(null);
    try {
      if (stock) { await addStock(); return; }
      const r = await post<{ warning: string | null }>("/api/admin/vpn", { user, label, config: conf });
      if (r.warning) toast("bad", r.warning);
      else toast("ok", `Saved. The BCC app of ${user} picks it up the next time it is opened at home.`);
      setAdding(false); setLabel(""); setConf(""); load();
    } catch (e2) { setErr((e2 as Error).message); }
    finally { setBusy(false); }
  };
  const doRemove = async () => {
    if (!remove) return;
    setBusy(true);
    try {
      await post(`/api/admin/vpn/${remove.id}/delete`);
      toast("ok", remove.waiting ? "Removed." : "Removed from the list. To block the connection itself, delete it in the FRITZ!Box.");
      setRemove(null); load();
    } catch (e2) { toast("bad", (e2 as Error).message); }
    finally { setBusy(false); }
  };

  return (
    <Card title="Hand out VPN access" icon={<KeyRound size={18} />}
      actions={<Button size="sm" icon={<Plus size={15} />} onClick={() => { setAdding(true); setErr(null); setFiles([]); setConf(""); }}>Add</Button>}>
      <p className="small muted" style={{ margin: "0 0 10px" }}>
        Create a few WireGuard connections in your FRITZ!Box and upload the files here all at once.
        Every BCC app picks one up the next time it is opened at home (first one meant for its person). After that it is deleted from the server.
      </p>
      {list !== null && <div className="row" style={{ gap: 8, marginBottom: 10, alignItems: "center" }}>
        <Badge tone={stockInfo(left).warn ? "warn" : "ok"}>{stockInfo(left).text}</Badge>
        {stockInfo(left).warn && <span className="small muted">Almost empty: create new connections in the FRITZ!Box and upload them here.</span>}
      </div>}
      {list === null ? <div className="small faint">Loading…</div> : list.length === 0 ? <div className="small faint">Nothing here yet.</div> : (
        <div className="list">
          {list.map((p) => (
            <div className="list-row" key={p.id} style={{ flexWrap: "wrap" }}>
              <div className="grow" style={{ minWidth: 0 }}>
                <strong>{p.label}</strong> <span className="faint small">· {whoText(p)}</span>
                <div className="small faint ellipsis">
                  {p.waiting ? <>added {relTime(p.created_at)}</> : <>picked up {relTime(p.claimed_at ?? 0)} · {p.claimed_by}</>}
                </div>
              </div>
              {p.waiting ? <Badge tone="warn">waiting for the app</Badge> : <Badge tone="ok">set up</Badge>}
              <Button size="sm" variant="ghost" icon={<Trash2 size={15} />} onClick={() => setRemove(p)} aria-label={`Remove ${p.label}`} />
            </div>
          ))}
        </div>
      )}
      <Dialog open={adding} onClose={() => !busy && setAdding(false)} title="Add VPN access" wide
        footer={<><Button onClick={() => setAdding(false)} disabled={busy}>Cancel</Button>
          <Button type="submit" form="vpn-add" variant="primary" loading={busy} disabled={stock ? files.length === 0 : !conf}>Add</Button></>}>
        <form id="vpn-add" className="stack" onSubmit={add}>
          {err && <Alert><span style={{ whiteSpace: "pre-line" }}>{err}</span></Alert>}
          <p className="small muted" style={{ margin: 0 }}>
            FRITZ!Box › Internet › Permit Access › VPN (WireGuard) › “Add Connection” › “Connect a single device”, give it a name
            and download the settings as a file (<span className="mono">.conf</span>). Every device needs a connection of its own,
            so you may well create several at once (e.g. wg_phone1 … wg_phone5).
          </p>
          <Field label="For whom">
            {(id) => <select id={id} className="input" value={user} onChange={(e) => { setUser(e.target.value); setErr(null); setFiles([]); setConf(""); }}>
              <option value="">Stock (for every new device)</option>
              {people.map((n) => <option key={n} value={n}>{n}</option>)}
            </select>}
          </Field>
          {stock ? (
            <Field label="WireGuard files of the FRITZ!Box" hint={files.length ? `${files.length} file(s) loaded.` : `Choose up to ${POOL_MAX} .conf files at once`}>
              {(id) => <input key="many" id={id} type="file" multiple accept=".conf,text/plain" onChange={pickFiles} />}
            </Field>
          ) : (<>
            <Field label="Name" hint="e.g. Mum's phone. Best use the same name in the FRITZ!Box">
              {(id) => <Input id={id} value={label} onChange={(e) => setLabel(e.target.value)} maxLength={60} required />}
            </Field>
            <Field label="WireGuard file of the FRITZ!Box" hint={conf ? "File loaded." : "Choose the .conf file"}>
              {(id) => <input key="one" id={id} type="file" accept=".conf,text/plain" onChange={pickFile} />}
            </Field>
          </>)}
        </form>
      </Dialog>
      <Dialog open={!!remove} onClose={() => !busy && setRemove(null)} title={`Remove “${remove?.label ?? ""}”?`}
        footer={<><Button onClick={() => setRemove(null)} disabled={busy}>Cancel</Button>
          <Button variant="danger" loading={busy} onClick={doRemove}>Remove</Button></>}>
        <p className="muted" style={{ margin: 0 }}>
          {remove?.waiting ? "It is deleted before the app picks it up." :
            "This only removes the entry here. The phone already has the access: to block it, delete the connection in the FRITZ!Box."}
        </p>
      </Dialog>
    </Card>
  );
}
