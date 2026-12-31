import { useEffect, useState } from "react";
import type { FormEvent } from "react";
import { Bell, Copy, KeyRound, Link2, Send, Smartphone } from "lucide-react";
import { get, post } from "@ui/api";
import { Alert, Button, Card, Field, Input, useToast } from "@ui/components";
import { PageHead } from "@ui/shell";
import { serverQr } from "../qr";
import NetworkDriveCard from "./NetworkDrive";
import VaultCard from "./VaultCard";
import BackupKeyCard from "./BackupKeyCard";
import NasEncryptionCard from "./NasEncryptionCard";

export default function Settings() {
  const toast = useToast();
  const [current, setCurrent] = useState("");
  const [pw, setPw] = useState("");
  const [pw2, setPw2] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const submit = async (e: FormEvent) => {
    e.preventDefault();
    if (pw !== pw2) return setError("Die neuen Passwörter stimmen nicht überein.");
    setBusy(true);
    setError(null);
    try {
      await post("/api/admin/settings/password", { current, new: pw });
      toast("ok", "Admin-Passwort geändert.");
      setCurrent(""); setPw(""); setPw2("");
    } catch (err) {
      setError((err as Error).message);
    } finally {
      setBusy(false);
    }
  };

  return (
    <>
      <PageHead title="Einstellungen" />
      <div className="grid grid-2" style={{ alignItems: "start" }}>
        <Card title="Admin-Passwort" icon={<KeyRound size={18} />}>
          <form className="stack" onSubmit={submit}>
            {error && <Alert>{error}</Alert>}
            <Field label="Aktuelles Passwort">
              {(id) => <Input id={id} type="password" autoComplete="current-password" value={current} onChange={(e) => setCurrent(e.target.value)} required />}
            </Field>
            <Field label="Neues Passwort" hint="Mindestens 8 Zeichen – dieses Konto kann alles auf dem Server ändern.">
              {(id) => <Input id={id} type="password" autoComplete="new-password" value={pw} onChange={(e) => setPw(e.target.value)} required />}
            </Field>
            <Field label="Neues Passwort wiederholen" error={pw2 && pw !== pw2 ? "Stimmt nicht überein." : null}>
              {(id) => <Input id={id} type="password" autoComplete="new-password" value={pw2} onChange={(e) => setPw2(e.target.value)} required />}
            </Field>
            <p className="small faint" style={{ margin: 0 }}>
              Andere Admin-Anmeldungen werden dabei beendet. Die Verwaltung meldet dich auch von selbst ab, wenn du den Browser schließt
              oder 15 Minuten lang nichts machst.
            </p>
            <div><Button variant="primary" type="submit" loading={busy}>Passwort ändern</Button></div>
          </form>
        </Card>
        <NotifyCard />
      </div>

      <h2 className="group-title">Geräte einrichten</h2>
      <div className="stack gap-lg">
        <ServerCodeCard />
        <DeviceCard />
        <NetworkDriveCard />
        <VaultCard />
      </div>

      <h2 className="group-title">Speicher und Backup</h2>
      <div className="grid grid-2" style={{ alignItems: "start" }}>
        <BackupKeyCard />
        <NasEncryptionCard />
      </div>
    </>
  );
}

/* A new server has its own certificate: the apps ask once for this code before they trust it. */
function ServerCodeCard() {
  const toast = useToast();
  const [data, setData] = useState<{ code: string; address: string } | null>(null);
  const [error, setError] = useState<string | null>(null);
  useEffect(() => { get<{ code: string; address: string }>("/api/admin/server-code").then(setData).catch((e) => setError((e as Error).message)); }, []);
  const copy = async () => {
    try {
      await navigator.clipboard.writeText(data!.code);
      toast("ok", "Server-Code kopiert.");
    } catch {
      toast("bad", "Kopieren klappt hier nicht. Schreib den Code bitte ab.");
    }
  };
  return (
    <Card title="Geräte verbinden" icon={<Link2 size={18} />}
      actions={data ? <Button icon={<Copy size={15} />} onClick={copy}>Code kopieren</Button> : undefined}>
      {error ? <Alert>{error}</Alert> : (
        <div className="grid grid-2" style={{ alignItems: "center" }}>
          {data ? <div className="qr-box" style={{ width: 220 }} role="img" aria-label="QR-Code mit Adresse und Server-Code" dangerouslySetInnerHTML={{ __html: serverQr(data.address, data.code) }} />
            : <div className="small faint">Lade QR-Code…</div>}
          <div className="stack small">
            <p className="muted" style={{ margin: 0 }}>
              <strong>In jeder BCC-App:</strong> beim Anmelden auf „QR-Code vom Server scannen“ tippen.
            </p>
            <p className="muted" style={{ margin: 0 }}>
              <strong>Ohne QR-Code:</strong> Adresse eintippen. Kennt eine App deinen Server noch nicht, fragt sie nach dem Server-Code. So weiß
              sie, dass sie wirklich mit deinem Server spricht. Der Code ist kein Geheimnis und ändert sich nicht.
            </p>
            <div><div className="faint">Server-Adresse</div><div className="mono" style={{ fontSize: 20, fontWeight: 600 }}>{data?.address ?? "…"}</div></div>
            <div><div className="faint">Server-Code</div><div className="mono" style={{ fontSize: 20, fontWeight: 600 }}>{data?.code ?? "…"}</div></div>
          </div>
        </div>
      )}
    </Card>
  );
}

function DeviceCard() {
  const [qr, setQr] = useState<{ url: string; svg: string } | null>(null);
  const [error, setError] = useState<string | null>(null);
  useEffect(() => { get<{ url: string; svg: string }>("/api/admin/cert-qr").then(setQr).catch((e) => setError(e.message)); }, []);
  return (
    <Card title="Neues Gerät einrichten" icon={<Smartphone size={18} />}>
      <div className="grid grid-2" style={{ alignItems: "center" }}>
        <div>
          {error ? <Alert>{error}</Alert> : qr ? (
            <>
              <div className="qr-box" style={{ width: 220 }} dangerouslySetInnerHTML={{ __html: qr.svg }} />
              <div className="mono small faint" style={{ textAlign: "center", marginTop: 8 }}>{qr.url}</div>
            </>
          ) : <div className="small faint">Lade QR-Code…</div>}
        </div>
        <div className="stack small">
          <p className="muted" style={{ margin: 0 }}>
            Im Heim-WLAN mit der Kamera scannen oder die Adresse im Browser öffnen. Die Seite zeigt die Schritte für genau dieses Gerät: auf
            <strong> Android</strong> die BCC-App, sonst das <strong>BCC-Zertifikat</strong>, damit der Browser nicht warnt.
          </p>
          <Alert tone="info">Außerdem muss das Gerät die BCC-Namen kennen: entweder über den DNS-Server in der FRITZ!Box oder von Hand (DNS = 192.168.178.89).</Alert>
        </div>
      </div>
    </Card>
  );
}

function NotifyCard() {
  const toast = useToast();
  const [busy, setBusy] = useState(false);
  const test = async () => {
    setBusy(true);
    try {
      await post("/api/admin/notify/test");
      toast("ok", "Testnachricht gesendet – sie sollte gleich auf deinem Handy erscheinen.");
    } catch (e) {
      toast("bad", (e as Error).message);
    } finally {
      setBusy(false);
    }
  };
  return (
    <Card title="Benachrichtigungen aufs Handy" icon={<Bell size={18} />}
      actions={<Button icon={<Send size={15} />} loading={busy} onClick={test}>Testnachricht senden</Button>}>
      <div className="stack small">
        <p className="muted" style={{ margin: 0 }}>
          Der Server meldet sich, wenn etwas nicht stimmt: Festplatte fast voll, SMART-Warnung, Dienst ausgefallen, unbekanntes USB-Gerät –
          vor dem Nachtmodus und wenn alles wieder in Ordnung ist.
        </p>
        <ol className="steps muted">
          <li>Auf dem Android-Handy die <strong>BCC-App</strong> öffnen.</li>
          <li>Oben rechts auf dein Bild tippen › <strong>Server-Nachrichten</strong> einschalten (Admin-Passwort).</li>
          <li>Hier auf <strong>„Testnachricht senden“</strong> tippen.</li>
        </ol>
        <Alert tone="info">Unterwegs kommen Nachrichten nur an, wenn das FRITZ!Box-VPN auf dem Handy eingeschaltet ist. Verpasste Nachrichten
          (bis 7 Tage) kommen nach, sobald das Handy wieder verbunden ist.</Alert>
      </div>
    </Card>
  );
}
