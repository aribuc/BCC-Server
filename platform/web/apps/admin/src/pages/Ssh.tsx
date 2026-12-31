import { useEffect, useState } from "react";
import type { FormEvent } from "react";
import { History, KeyRound, Plus, ShieldCheck, Terminal, Trash2 } from "lucide-react";
import { get, post } from "@ui/api";
import { Alert, Badge, Button, Card, Dialog, Dot, Empty, Field, FullSpinner, Input, useToast } from "@ui/components";
import { PageHead } from "@ui/shell";
import { dateTime } from "@ui/format";
import DevKeysCard from "./DevKeysCard";

interface Key { fingerprint: string | null; type: string; bits: number; comment: string }
interface Login { ts: number; method: string; user: string; ip: string; key: string }
interface SshInfo { user: string; keys: Key[]; logins: Login[]; failed_30d: number; config: Record<string, string> }

/** an = green, aus = red (the hint below each row says which setting is the safe one) */
const yesNo = (v: string | undefined, good: "yes" | "no") => (
  <span className="row" style={{ gap: 8 }}>
    <span className="small faint hide-xs">{v === good ? "empfohlen" : "nicht empfohlen"}</span>
    <Badge tone={v === "yes" ? "ok" : v === "no" ? "bad" : "neutral"}>{v === "yes" ? "an" : v === "no" ? "aus" : v ?? "?"}</Badge>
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
      toast("ok", `Schlüssel „${name}“ hinzugefügt.`);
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
      toast("ok", `„${remove.comment}“ kann sich nicht mehr per SSH anmelden.`);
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
      <PageHead title="SSH-Zugang" sub={<>Wer sich per Konsole am Server anmelden darf – als <span className="mono">{info.user}</span>, nur mit Schlüssel.</>}
        actions={<Button variant="primary" icon={<Plus size={16} />} onClick={() => { setAdding(true); setAddError(null); }}>Schlüssel hinzufügen</Button>} />

      <div className="grid grid-2" style={{ alignItems: "start" }}>
        <Card title="Erlaubte Schlüssel" icon={<KeyRound size={18} />}>
          {info.keys.length === 0 ? <Empty icon={<KeyRound size={26} />} title="Keine Schlüssel" /> : (
            <div className="list">
              {info.keys.map((k, i) => (
                <div className="list-row" key={k.fingerprint ?? i} style={{ flexWrap: "wrap" }}>
                  <div className="grow" style={{ minWidth: 0 }}>
                    <strong className="ellipsis" style={{ display: "block" }}>{k.comment}</strong>
                    <div className="small faint mono ellipsis">{k.type} · {k.fingerprint ?? "ungültige Zeile"}</div>
                  </div>
                  <Button size="sm" variant="ghost" icon={<Trash2 size={15} />} disabled={!k.fingerprint || lastKey}
                    title={lastKey ? "Der letzte Schlüssel kann nicht entfernt werden" : "Entfernen"}
                    onClick={() => setRemove(k)} aria-label={`${k.comment} entfernen`} />
                </div>
              ))}
            </div>
          )}
          {lastKey && info.keys.length > 0 && <p className="small faint" style={{ marginBottom: 0 }}>Der letzte Schlüssel lässt sich nicht entfernen – sonst käme niemand mehr per SSH auf den Server.</p>}
          {info.keys.length === 0 && <p className="small faint" style={{ marginBottom: 0 }}>Niemand hat Konsolen-Zugang (so gewollt). Für einen Notfall hier einen Schlüssel eintragen – danach wieder entfernen.</p>}
        </Card>

        <div className="stack" style={{ gap: 16 }}>
          <Card title="Einstellungen" icon={<ShieldCheck size={18} />}>
            <div className="list">
              <div className="list-row"><span className="grow">Anmeldung mit Schlüssel</span>{yesNo(info.config.pubkeyauthentication, "yes")}</div>
              <div className="list-row"><span className="grow">Anmeldung mit Passwort</span>{yesNo(info.config.passwordauthentication, "no")}</div>
              <div className="list-row"><span className="grow">Anmeldung als root</span>{yesNo(info.config.permitrootlogin, "no")}</div>
              <div className="list-row"><span>Erreichbar</span><span className="grow small faint" style={{ textAlign: "right" }}>nur Heimnetz (auch per FRITZ!Box-VPN) · Port {info.config.port ?? "22"}</span></div>
            </div>
          </Card>
          <Card title="So verbindest du dich" icon={<Terminal size={18} />}>
            <div className="mono small" style={{ padding: "8px 12px", background: "var(--bg-sunken)", borderRadius: 8 }}>ssh {info.user}@192.168.178.89</div>
            <p className="small faint" style={{ marginBottom: 0 }}>Funktioniert nur von einem Gerät, dessen Schlüssel oben eingetragen ist.</p>
          </Card>
        </div>
      </div>

      <div className="section-gap" />
      <DevKeysCard />

      <div className="section-gap" />
      <Card title="Letzte Anmeldungen (30 Tage)" icon={<History size={18} />}
        actions={info.failed_30d > 0 ? <Badge tone="warn">{info.failed_30d} Fehlversuche</Badge> : <Badge tone="ok">keine Fehlversuche</Badge>}>
        {info.logins.length === 0 ? <div className="small faint">Keine Anmeldungen.</div> : (
          <div className="log">
            {info.logins.slice(0, 15).map((l, i) => (
              <div className="log-row" key={i}>
                <span className="faint">{dateTime(l.ts)}</span>
                <span className="row" style={{ gap: 6 }}><Dot tone="ok" /><span className="mono">{l.ip}</span></span>
                <span>{l.user} · mit Schlüssel <strong>{l.key || l.method}</strong></span>
              </div>
            ))}
          </div>
        )}
      </Card>

      <Dialog open={adding} onClose={() => !busy && setAdding(false)} title="SSH-Schlüssel hinzufügen" wide
        footer={<><Button onClick={() => setAdding(false)} disabled={busy}>Abbrechen</Button>
          <Button type="submit" form="ssh-add" variant="primary" loading={busy}>Hinzufügen</Button></>}>
        <form id="ssh-add" className="stack" onSubmit={add}>
          {addError && <Alert>{addError}</Alert>}
          <Field label="Name des Geräts" hint="z. B. mia-laptop – erscheint in der Liste und bei den Anmeldungen.">
            {(id) => <Input id={id} value={name} onChange={(e) => setName(e.target.value)} required autoFocus />}
          </Field>
          <Field label="Öffentlicher Schlüssel" hint={<>Inhalt der Datei <span className="mono">id_ed25519.pub</span> – beginnt mit <span className="mono">ssh-ed25519 AAAA…</span>. Niemals den privaten Schlüssel (ohne .pub) einfügen!</>}>
            {(id) => (
              <textarea id={id} className="input mono" style={{ height: 96, padding: 10, resize: "vertical" }} value={key}
                onChange={(e) => setKey(e.target.value)} spellCheck={false} required placeholder="ssh-ed25519 AAAAC3Nza… name@pc" />
            )}
          </Field>
          <details className="small muted">
            <summary>Wie bekomme ich einen Schlüssel?</summary>
            <p>Auf dem neuen Gerät (Windows: PowerShell, Linux: Terminal) einmal ausführen:</p>
            <div className="mono" style={{ padding: "8px 12px", background: "var(--bg-sunken)", borderRadius: 8 }}>ssh-keygen -t ed25519</div>
            <p>Danach den Inhalt von <span className="mono">~/.ssh/id_ed25519.pub</span> (Windows: <span className="mono">C:\Users\NAME\.ssh\id_ed25519.pub</span>) hier einfügen.</p>
          </details>
        </form>
      </Dialog>

      <Dialog open={!!remove} onClose={() => !busy && setRemove(null)} title={`„${remove?.comment ?? ""}“ entfernen?`}
        footer={<><Button onClick={() => setRemove(null)} disabled={busy}>Abbrechen</Button>
          <Button variant="danger" loading={busy} onClick={doRemove}>Entfernen</Button></>}>
        <p className="muted" style={{ margin: 0 }}>Dieses Gerät kann sich danach nicht mehr per SSH anmelden. Bestehende Verbindungen bleiben bis zum Trennen offen.</p>
      </Dialog>
    </>
  );
}
