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
  const stock = user === "";   // "" = Vorrat (stock for every new device)
  useEffect(() => {
    load();
    get<UserRow[]>("/api/admin/users").then((d) => setPeople(d.filter((u) => u.kind !== "device").map((u) => u.name))).catch(() => {});
  }, []);

  const pickFile = async (e: ChangeEvent<HTMLInputElement>) => {
    const f = e.target.files?.[0];
    if (!f) return;
    if (f.size > FILE_MAX) { setErr("Die Datei ist zu groß – das ist keine WireGuard-Datei."); return; }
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
    if (r.added) toast(lines.length ? "bad" : "ok", `${r.added} auf Vorrat hinterlegt. Jedes neue Gerät holt sich zu Hause einen davon.`);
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
      else toast("ok", `Hinterlegt. Die BCC-App von ${user} holt den Zugang beim nächsten Öffnen zu Hause ab.`);
      setAdding(false); setLabel(""); setConf(""); load();
    } catch (e2) { setErr((e2 as Error).message); }
    finally { setBusy(false); }
  };
  const doRemove = async () => {
    if (!remove) return;
    setBusy(true);
    try {
      await post(`/api/admin/vpn/${remove.id}/delete`);
      toast("ok", remove.waiting ? "Entfernt." : "Aus der Liste entfernt. Den Zugang selbst sperrst du in der FRITZ!Box.");
      setRemove(null); load();
    } catch (e2) { toast("bad", (e2 as Error).message); }
    finally { setBusy(false); }
  };

  return (
    <Card title="Unterwegs-Zugang (VPN) verteilen" icon={<KeyRound size={18} />}
      actions={<Button size="sm" icon={<Plus size={15} />} onClick={() => { setAdding(true); setErr(null); setFiles([]); setConf(""); }}>Hinzufügen</Button>}>
      <p className="small muted" style={{ margin: "0 0 10px" }}>
        In der FRITZ!Box einige WireGuard-Verbindungen auf Vorrat anlegen und die Dateien hier auf einmal hochladen.
        Jede BCC-App holt sich beim nächsten Öffnen zu Hause selbst einen Zugang (zuerst einen, der ihrer Person zugeordnet ist). Danach ist er vom Server gelöscht.
      </p>
      {list !== null && <div className="row" style={{ gap: 8, marginBottom: 10, alignItems: "center" }}>
        <Badge tone={stockInfo(left).warn ? "warn" : "ok"}>{stockInfo(left).text}</Badge>
        {stockInfo(left).warn && <span className="small muted">Bald leer – in der FRITZ!Box neue Verbindungen anlegen und hier hochladen.</span>}
      </div>}
      {list === null ? <div className="small faint">Lade…</div> : list.length === 0 ? <div className="small faint">Noch keine Zugänge hinterlegt.</div> : (
        <div className="list">
          {list.map((p) => (
            <div className="list-row" key={p.id} style={{ flexWrap: "wrap" }}>
              <div className="grow" style={{ minWidth: 0 }}>
                <strong>{p.label}</strong> <span className="faint small">· {whoText(p)}</span>
                <div className="small faint ellipsis">
                  {p.waiting ? <>hinterlegt {relTime(p.created_at)}</> : <>abgeholt {relTime(p.claimed_at ?? 0)} · {p.claimed_by}</>}
                </div>
              </div>
              {p.waiting ? <Badge tone="warn">wartet auf die App</Badge> : <Badge tone="ok">eingerichtet</Badge>}
              <Button size="sm" variant="ghost" icon={<Trash2 size={15} />} onClick={() => setRemove(p)} aria-label={`${p.label} entfernen`} />
            </div>
          ))}
        </div>
      )}
      <Dialog open={adding} onClose={() => !busy && setAdding(false)} title="VPN-Zugang hinterlegen" wide
        footer={<><Button onClick={() => setAdding(false)} disabled={busy}>Abbrechen</Button>
          <Button type="submit" form="vpn-add" variant="primary" loading={busy} disabled={stock ? files.length === 0 : !conf}>Hinterlegen</Button></>}>
        <form id="vpn-add" className="stack" onSubmit={add}>
          {err && <Alert><span style={{ whiteSpace: "pre-line" }}>{err}</span></Alert>}
          <p className="small muted" style={{ margin: 0 }}>
            FRITZ!Box › Internet › Freigaben › VPN (WireGuard) › „VPN-Verbindung hinzufügen“ › „Einzelgerät verbinden“, einen Namen vergeben
            und die Einstellungen als Datei herunterladen (<span className="mono">.conf</span>). Für jedes Gerät eine eigene Verbindung –
            ruhig gleich mehrere auf Vorrat (z. B. wg_handy1 … wg_handy5).
          </p>
          <Field label="Für wen">
            {(id) => <select id={id} className="input" value={user} onChange={(e) => { setUser(e.target.value); setErr(null); setFiles([]); setConf(""); }}>
              <option value="">Vorrat (für jedes neue Gerät)</option>
              {people.map((n) => <option key={n} value={n}>{n}</option>)}
            </select>}
          </Field>
          {stock ? (
            <Field label="WireGuard-Dateien der FRITZ!Box" hint={files.length ? `${files.length} Datei(en) geladen.` : `Bis zu ${POOL_MAX} .conf-Dateien auf einmal wählen`}>
              {(id) => <input key="many" id={id} type="file" multiple accept=".conf,text/plain" onChange={pickFiles} />}
            </Field>
          ) : (<>
            <Field label="Name" hint="z. B. Handy Mama – so heißt die Verbindung am besten auch in der FRITZ!Box">
              {(id) => <Input id={id} value={label} onChange={(e) => setLabel(e.target.value)} maxLength={60} required />}
            </Field>
            <Field label="WireGuard-Datei der FRITZ!Box" hint={conf ? "Datei geladen." : "Die .conf-Datei wählen"}>
              {(id) => <input key="one" id={id} type="file" accept=".conf,text/plain" onChange={pickFile} />}
            </Field>
          </>)}
        </form>
      </Dialog>
      <Dialog open={!!remove} onClose={() => !busy && setRemove(null)} title={`„${remove?.label ?? ""}“ entfernen?`}
        footer={<><Button onClick={() => setRemove(null)} disabled={busy}>Abbrechen</Button>
          <Button variant="danger" loading={busy} onClick={doRemove}>Entfernen</Button></>}>
        <p className="muted" style={{ margin: 0 }}>
          {remove?.waiting ? "Der Zugang wird gelöscht, bevor die App ihn abholt." :
            "Das entfernt nur den Eintrag hier. Das Handy hat den Zugang schon – sperren kannst du ihn in der FRITZ!Box, indem du die Verbindung dort löschst."}
        </p>
      </Dialog>
    </Card>
  );
}
