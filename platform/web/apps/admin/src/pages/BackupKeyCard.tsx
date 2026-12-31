import { useState } from "react";
import { Copy, KeyRound, ShieldAlert } from "lucide-react";
import { post } from "@ui/api";
import { Alert, Button, Card, Dialog, Field, Input } from "@ui/components";

/** Emergency key of the encrypted backup + how to restore. */
export default function BackupKeyCard() {
  const [open, setOpen] = useState(false);
  const [pw, setPw] = useState("");
  const [key, setKey] = useState<string | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  const show = async () => {
    setBusy(true); setError(null);
    try { setKey((await post<{ passphrase: string }>("/api/admin/backup/key", { password: pw })).passphrase); setPw(""); }
    catch (e) { setError((e as Error).message); }
    finally { setBusy(false); }
  };
  const close = () => { setOpen(false); setKey(null); setPw(""); setError(null); };

  return (
    <Card title="Backup-Notfallschlüssel" icon={<ShieldAlert size={18} />}
      actions={<Button size="sm" icon={<KeyRound size={15} />} onClick={() => setOpen(true)}>Anzeigen</Button>}>
      <div className="stack small">
        <p className="muted" style={{ margin: 0 }}>
          Das nächtliche Backup ist verschlüsselt (AES-256). Wer die Backup-SSD in die Hände bekommt, kann ohne diesen Schlüssel nichts lesen.
          <strong> Ohne den Schlüssel kann aber auch niemand das Backup wiederherstellen</strong> – wenn der Server selbst kaputt ist, liegt er nur noch hier.
        </p>
        <Alert tone="warn">Einmal anzeigen und sicher aufbewahren: im Passwort-Manager <em>und</em> ausgedruckt/aufgeschrieben an einem anderen Ort.</Alert>
        <details>
          <summary>Notfall: Backup auf einen neuen Server zurückspielen</summary>
          <ol className="steps muted" style={{ marginTop: 8 }}>
            <li>Den neuen Computer mit dem <strong>Installations-Stick</strong> starten und die Backup-SSD anschließen.</li>
            <li>Den QR-Code auf seinem Bildschirm mit dem Handy scannen und „Aus Backup wiederherstellen“ wählen.</li>
            <li>Diesen Notfallschlüssel eingeben. Danach ist alles wieder da: Konten, Fotos, Dateien, Kalender, Passwort-Manager, Zertifikate und Einstellungen.</li>
          </ol>
          <details>
            <summary>Ohne Stick, von Hand</summary>
            <ol className="steps muted" style={{ marginTop: 8 }}>
              <li>Auf einem Debian <span className="mono">sudo apt install borgbackup lvm2</span>.</li>
              <li>Backup-SSD anschließen: <span className="mono">sudo vgchange -ay backup-vg && sudo mount /dev/backup-vg/backup /mnt</span></li>
              <li>Versionen ansehen (fragt nach dem Notfallschlüssel): <span className="mono">sudo borg list /mnt/borg-v2</span></li>
              <li>In einem leeren Ordner mit genug Platz auspacken: <span className="mono">sudo borg extract /mnt/borg-v2::VERSIONSNAME</span></li>
            </ol>
          </details>
        </details>
      </div>

      <Dialog open={open} onClose={close} title="Backup-Notfallschlüssel"
        footer={key ? <Button onClick={close}>Schließen</Button> : <><Button onClick={close} disabled={busy}>Abbrechen</Button>
          <Button variant="primary" loading={busy} disabled={!pw} onClick={show}>Anzeigen</Button></>}>
        {key ? (
          <div className="stack">
            <div className="addr" style={{ padding: "10px 12px" }}>
              <span className="mono" style={{ fontSize: "1.1rem", letterSpacing: ".04em" }}>{key}</span>
              <button aria-label="Kopieren" onClick={() => navigator.clipboard?.writeText(key)}><Copy size={16} /></button>
            </div>
            <p className="muted small" style={{ margin: 0 }}>Jetzt im Passwort-Manager speichern (Eintrag „BCC Backup-Schlüssel“) und zusätzlich aufschreiben.
              Das Anzeigen wird im Protokoll vermerkt.</p>
          </div>
        ) : (
          <div className="stack">
            {error && <Alert>{error}</Alert>}
            <Field label="Admin-Passwort zur Bestätigung">{(id) => <Input id={id} type="password" value={pw} onChange={(e) => setPw(e.target.value)} autoFocus />}</Field>
          </div>
        )}
      </Dialog>
    </Card>
  );
}
