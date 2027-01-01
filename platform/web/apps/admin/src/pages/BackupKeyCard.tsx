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
    <Card title="Backup recovery key" icon={<ShieldAlert size={18} />}
      actions={<Button size="sm" icon={<KeyRound size={15} />} onClick={() => setOpen(true)}>Show</Button>}>
      <div className="stack small">
        <p className="muted" style={{ margin: 0 }}>
          The nightly backup is encrypted (AES-256). Whoever gets hold of the backup disk cannot read anything without this key.
          <strong> But nobody can restore the backup without it either</strong>, and if the server itself breaks, the key is gone with it.
        </p>
        <Alert tone="warn">Show it once and keep it safe: in a password manager <em>and</em> on paper in another place.</Alert>
        <details>
          <summary>Emergency: bring the backup back onto a new server</summary>
          <ol className="steps muted" style={{ marginTop: 8 }}>
            <li>Start the new computer with the <strong>installation stick</strong> and connect the backup disk.</li>
            <li>Scan the QR code on its screen with your phone and choose “Restore from a backup”.</li>
            <li>Enter this recovery key. After that everything is back: accounts, photos, files, calendar, password manager, certificates and settings.</li>
          </ol>
          <details>
            <summary>Without the stick, by hand</summary>
            <ol className="steps muted" style={{ marginTop: 8 }}>
              <li>On a Debian <span className="mono">sudo apt install borgbackup lvm2</span>.</li>
              <li>Connect the backup disk: <span className="mono">sudo vgchange -ay backup-vg && sudo mount /dev/backup-vg/backup /mnt</span></li>
              <li>List the versions (asks for the recovery key): <span className="mono">sudo borg list /mnt/borg-v2</span></li>
              <li>Unpack in an empty folder with enough space: <span className="mono">sudo borg extract /mnt/borg-v2::VERSION</span></li>
            </ol>
          </details>
        </details>
      </div>

      <Dialog open={open} onClose={close} title="Backup recovery key"
        footer={key ? <Button onClick={close}>Close</Button> : <><Button onClick={close} disabled={busy}>Cancel</Button>
          <Button variant="primary" loading={busy} disabled={!pw} onClick={show}>Show</Button></>}>
        {key ? (
          <div className="stack">
            <div className="addr" style={{ padding: "10px 12px" }}>
              <span className="mono" style={{ fontSize: "1.1rem", letterSpacing: ".04em" }}>{key}</span>
              <button aria-label="Copy" onClick={() => navigator.clipboard?.writeText(key)}><Copy size={16} /></button>
            </div>
            <p className="muted small" style={{ margin: 0 }}>Save it in your password manager now (entry “BCC backup key”) and write it down as well.
              The log notes that it was shown.</p>
          </div>
        ) : (
          <div className="stack">
            {error && <Alert>{error}</Alert>}
            <Field label="Admin password to confirm">{(id) => <Input id={id} type="password" value={pw} onChange={(e) => setPw(e.target.value)} autoFocus />}</Field>
          </div>
        )}
      </Dialog>
    </Card>
  );
}
