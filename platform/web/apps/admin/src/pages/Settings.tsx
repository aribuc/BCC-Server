import { useEffect, useState } from "react";
import type { FormEvent } from "react";
import { Bell, Copy, KeyRound, Link2, Send, Smartphone } from "lucide-react";
import { get, post } from "@ui/api";
import { Alert, Button, Card, Field, Input, useToast } from "@ui/components";
import { PageHead } from "@ui/shell";
import type { Status } from "../types";
import { serverQr } from "../qr";
import { IP } from "../address";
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
  const [{ samba, backup_disk: backupDisk }, setHas] = useState<Pick<Status, "samba" | "backup_disk">>({ samba: false, backup_disk: false });
  useEffect(() => { get<Status>("/api/admin/status").then(setHas).catch(() => {}); }, []);

  const submit = async (e: FormEvent) => {
    e.preventDefault();
    if (pw !== pw2) return setError("The new passwords do not match.");
    setBusy(true);
    setError(null);
    try {
      await post("/api/admin/settings/password", { current, new: pw });
      toast("ok", "Admin password changed.");
      setCurrent(""); setPw(""); setPw2("");
    } catch (err) {
      setError((err as Error).message);
    } finally {
      setBusy(false);
    }
  };

  return (
    <>
      <PageHead title="Settings" />
      <div className="grid grid-2" style={{ alignItems: "start" }}>
        <Card title="Admin password" icon={<KeyRound size={18} />}>
          <form className="stack" onSubmit={submit}>
            {error && <Alert>{error}</Alert>}
            <Field label="Current password">
              {(id) => <Input id={id} type="password" autoComplete="current-password" value={current} onChange={(e) => setCurrent(e.target.value)} required />}
            </Field>
            <Field label="New password" hint="At least 8 characters. This account can change everything on the server.">
              {(id) => <Input id={id} type="password" autoComplete="new-password" value={pw} onChange={(e) => setPw(e.target.value)} required />}
            </Field>
            <Field label="Repeat the new password" error={pw2 && pw !== pw2 ? "Does not match." : null}>
              {(id) => <Input id={id} type="password" autoComplete="new-password" value={pw2} onChange={(e) => setPw2(e.target.value)} required />}
            </Field>
            <p className="small faint" style={{ margin: 0 }}>
              This signs out all other admin sessions. The administration also signs you out by itself when you close the browser
              or do nothing for 15 minutes.
            </p>
            <div><Button variant="primary" type="submit" loading={busy}>Change password</Button></div>
          </form>
        </Card>
        <NotifyCard />
      </div>

      <h2 className="group-title">Set up devices</h2>
      <div className="stack gap-lg">
        <ServerCodeCard />
        <DeviceCard />
        {samba && <NetworkDriveCard />}
        <VaultCard />
      </div>

      <h2 className="group-title">Storage and backup</h2>
      <div className="grid grid-2" style={{ alignItems: "start" }}>
        {backupDisk && <BackupKeyCard />}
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
      toast("ok", "Server code copied.");
    } catch {
      toast("bad", "Copying does not work here. Please write the code down.");
    }
  };
  return (
    <Card title="Connect devices" icon={<Link2 size={18} />}
      actions={data ? <Button icon={<Copy size={15} />} onClick={copy}>Copy code</Button> : undefined}>
      {error ? <Alert>{error}</Alert> : (
        <div className="grid grid-2" style={{ alignItems: "center" }}>
          {data ? <div className="qr-box" style={{ width: 220 }} role="img" aria-label="QR code with the address and the server code" dangerouslySetInnerHTML={{ __html: serverQr(data.address, data.code) }} />
            : <div className="small faint">Loading QR code…</div>}
          <div className="stack small">
            <p className="muted" style={{ margin: 0 }}>
              <strong>In every BCC app:</strong> choose to scan the QR code of the server when you sign in.
            </p>
            <p className="muted" style={{ margin: 0 }}>
              <strong>Without a QR code:</strong> type the address. If an app does not know your server yet, it asks for the server code. That way
              it knows that it really talks to your server. The code is no secret and does not change.
            </p>
            <div><div className="faint">Server address</div><div className="mono" style={{ fontSize: 20, fontWeight: 600 }}>{data?.address ?? "…"}</div></div>
            <div><div className="faint">Server code</div><div className="mono" style={{ fontSize: 20, fontWeight: 600 }}>{data?.code ?? "…"}</div></div>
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
    <Card title="Set up a new device" icon={<Smartphone size={18} />}>
      <div className="grid grid-2" style={{ alignItems: "center" }}>
        <div>
          {error ? <Alert>{error}</Alert> : qr ? (
            <>
              <div className="qr-box" style={{ width: 220 }} dangerouslySetInnerHTML={{ __html: qr.svg }} />
              <div className="mono small faint" style={{ textAlign: "center", marginTop: 8 }}>{qr.url}</div>
            </>
          ) : <div className="small faint">Loading QR code…</div>}
        </div>
        <div className="stack small">
          <p className="muted" style={{ margin: 0 }}>
            Scan this with the camera in your home Wi-Fi, or open the address in the browser. The page shows the steps for exactly this device: on
            <strong> Android</strong> the BCC app, otherwise the <strong>BCC certificate</strong>, so that the browser does not warn.
          </p>
          <Alert tone="info">For names like nas.bcc.home.arpa the device also has to use the server as its DNS server: set it in your router, or by hand (DNS = {IP}).</Alert>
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
      toast("ok", "Test message sent. It should appear on your phone in a moment.");
    } catch (e) {
      toast("bad", (e as Error).message);
    } finally {
      setBusy(false);
    }
  };
  return (
    <Card title="Messages to your phone" icon={<Bell size={18} />}
      actions={<Button icon={<Send size={15} />} loading={busy} onClick={test}>Send test message</Button>}>
      <div className="stack small">
        <p className="muted" style={{ margin: 0 }}>
          The server tells you when something is wrong: a disk is almost full or about to fail, a service stopped, an unknown USB device. Also
          before night mode and when everything is fine again.
        </p>
        <ol className="steps muted">
          <li>Open the <strong>BCC app</strong> on your Android phone.</li>
          <li>Tap your picture at the top right and turn on the <strong>server messages</strong> (admin password).</li>
          <li>Click <strong>“Send test message”</strong> here.</li>
        </ol>
        <Alert tone="info">Away from home messages only arrive while the VPN of your router is on. Missed messages
          (up to 7 days) arrive as soon as the phone is connected again.</Alert>
      </div>
    </Card>
  );
}
