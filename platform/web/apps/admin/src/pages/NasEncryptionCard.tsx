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
    : running ? <Badge tone="accent">läuft</Badge>
    : stopped ? <Badge tone="bad">angehalten</Badge>
    : done ? <Badge tone="ok">verschlüsselt</Badge>
    : <Badge tone="warn">nicht verschlüsselt</Badge>;

  return (
    <Card title="NAS-Verschlüsselung" icon={done ? <Lock size={18} /> : <LockOpen size={18} />}
      actions={<div style={{ display: "flex", gap: 8, alignItems: "center" }}>{badge}{done && <Button size="sm" icon={<KeyRound size={15} />} onClick={() => setDialog("key")}>Notfallschlüssel</Button>}</div>}>
      <div className="stack small">
        {error && <Alert>{error}</Alert>}
        {!data && !error && <Spinner />}

        {data && done && (
          <p className="muted" style={{ margin: 0 }}>
            Die NAS-SSD ist verschlüsselt (LUKS2, {data.cipher || "AES-256"}). Der Server entsperrt sie beim Start selbst.
            Wer die SSD ausbaut, kann ohne Schlüssel nichts lesen. <strong>Den Notfallschlüssel einmal anzeigen und sicher aufbewahren</strong> –
            mit ihm lässt sich die SSD an jedem Linux-Rechner öffnen.
          </p>
        )}

        {data && (running || (st && st.status !== "done" && (data.resume || stopped))) && st && (
          <div className="stack">
            <Meter value={st.percent} warnAt={101} badAt={101} />
            <span>{st.percent} % – {st.step}</span>
            {running && <span className="muted">NAS, Netzlaufwerk und Handy-Sicherung pausieren bis zum Ende. Die Verwaltung bleibt erreichbar – nur während die Kopie geprüft wird, ein paar Minuten nicht. Bitte den Server nicht ausschalten.</span>}
          </div>
        )}

        {data && stopped && (
          <Alert>
            Angehalten. Es ist nichts verloren: Bis zum Ende liegt eine geprüfte Kopie aller Daten auf der Backup-SSD.
            {data.resume ? " „Fortsetzen“ macht an der Stelle weiter, an der es stehen geblieben ist." : " Die NAS-Platte läuft wieder wie vorher."}
          </Alert>
        )}

        {data && !data.encrypted && !running && (
          <>
            <p className="muted" style={{ margin: 0 }}>
              Verschlüsselt die NAS-SSD{data.model ? ` (${data.model.trim()}, ${gb(data.size)})` : ""} einmalig mit LUKS2 (AES-256). Ablauf: alle Daten
              ({gb(data.used)}) auf die Backup-SSD kopieren und prüfen → NAS-SSD verschlüsseln → Daten zurückkopieren und prüfen.
              Dauert grob eine Stunde; in der Zeit sind NAS, Netzlaufwerk und Handy-Sicherung pausiert.
            </p>
            {data.problems.length > 0 && !data.resume && (
              <Alert tone="warn">Kann noch nicht starten: {data.problems.join("; ")}</Alert>
            )}
          </>
        )}

        {data && !running && (data.resume || (!data.encrypted && data.ok)) && (
          <div>
            <Button variant="primary" icon={<Play size={15} />} onClick={() => setDialog("start")}>
              {data.resume ? "Fortsetzen" : "Verschlüsselung starten"}
            </Button>
          </div>
        )}
      </div>

      <Dialog open={dialog !== null} onClose={close} title={dialog === "key" ? "NAS-Notfallschlüssel" : "NAS-Platte verschlüsseln"}
        footer={key ? <Button onClick={close}>Schließen</Button> : <><Button onClick={close} disabled={busy}>Abbrechen</Button>
          <Button variant="primary" loading={busy} disabled={!pw} onClick={confirm}>{dialog === "key" ? "Anzeigen" : "Jetzt starten"}</Button></>}>
        {key ? (
          <div className="stack">
            <div className="addr" style={{ padding: "10px 12px" }}>
              <span className="mono" style={{ fontSize: "1.1rem", letterSpacing: ".04em" }}>{key}</span>
              <button aria-label="Kopieren" onClick={() => navigator.clipboard?.writeText(key)}><Copy size={16} /></button>
            </div>
            <p className="muted small" style={{ margin: 0 }}>Jetzt im Passwort-Manager speichern (Eintrag „BCC NAS-Schlüssel“) und zusätzlich aufschreiben.
              Das Anzeigen wird im Protokoll vermerkt.</p>
          </div>
        ) : (
          <div className="stack">
            {err && <Alert>{err}</Alert>}
            {dialog === "start" && (
              <Alert tone="warn">NAS, Netzlaufwerk und Handy-Sicherung sind ab jetzt für etwa eine Stunde nicht erreichbar. Den Server währenddessen nicht ausschalten.</Alert>
            )}
            <Field label="Admin-Passwort zur Bestätigung">{(id) => <Input id={id} type="password" value={pw} onChange={(e) => setPw(e.target.value)} autoFocus />}</Field>
          </div>
        )}
      </Dialog>
    </Card>
  );
}
