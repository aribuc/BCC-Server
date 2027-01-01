import { useEffect, useState } from "react";
import { KeyRound, RefreshCw } from "lucide-react";
import { get, post } from "@ui/api";
import { Alert, Badge, Button, Card, useToast } from "@ui/components";
import { IP } from "../address";

interface VaultInfo { available: boolean; error?: string; url: string; accounts: { name: string; email: string; state: "active" | "invited" | "missing" }[] }

/** Password manager (Vaultwarden): accounts follow the BCC accounts; how to connect the Bitwarden apps. */
export default function VaultCard() {
  const toast = useToast();
  const [info, setInfo] = useState<VaultInfo | null>(null);
  const [busy, setBusy] = useState(false);
  const load = () => get<VaultInfo>("/api/admin/vault").then(setInfo).catch(() => {});
  useEffect(() => { load(); }, []);

  const sync = async () => {
    setBusy(true);
    try {
      const r = await post<{ invited: string[] }>("/api/admin/vault/sync");
      toast("ok", r.invited.length ? `Access created for: ${r.invited.join(", ")}` : "Everybody has access already.");
      load();
    } catch (e) {
      toast("bad", (e as Error).message);
    } finally {
      setBusy(false);
    }
  };

  if (info && !info.available) return null;       // switched off on this server
  return (
    <Card title="Password manager" icon={<KeyRound size={18} />}
      actions={info?.available && <Button size="sm" icon={<RefreshCw size={15} />} loading={busy} onClick={sync}>Sync accounts</Button>}>
      {!info ? null : (
        <div className="grid grid-2" style={{ alignItems: "start" }}>
          <div className="stack small">
            <p className="muted" style={{ margin: 0 }}>
              Every person gets a vault automatically. It is removed together with the person.
              On first use everybody sets a <strong>master password</strong> of their own (not the PIN!).
              Without it the vault is lost: nobody can open it, not even the admin.
            </p>
            {info.error && <Alert>{info.error}</Alert>}
            <div className="list">
              {info.accounts.map((a) => (
                <div className="list-row" key={a.name}>
                  <div className="grow"><strong>{a.name}</strong> <span className="faint mono">{a.email}</span></div>
                  <Badge tone={a.state === "active" ? "ok" : a.state === "invited" ? "warn" : "bad"}>
                    {a.state === "active" ? "set up" : a.state === "invited" ? "no master password yet" : "no access"}
                  </Badge>
                </div>
              ))}
            </div>
          </div>
          <div className="stack small">
            <div><strong>Setup (once per person)</strong></div>
            <ol className="steps muted">
              <li>On a PC open <a href={info.url} target="_blank" rel="noreferrer">{info.url}</a> → <strong>Create account</strong>
                with the email <span className="mono">name@bcc.home.arpa</span> and a long master password.</li>
              <li>Install the Bitwarden app (Android, iPhone, Windows, browser extension) → choose
                <strong> “Self-hosted”</strong> when signing in → enter only the <strong>server URL</strong> <span className="mono">{info.url}</span> and leave all other fields empty.</li>
              <li>Phone or iPad: install the BCC certificate once (<a href={`https://${IP}/bcc-root-ca.crt`}>download</a>,
                then in the settings “Security → Install a certificate → CA certificate”).</li>
              <li>Shared passwords: create an organization “Family” on the website and invite the others.</li>
            </ol>
            <p className="small" style={{ margin: 0 }}><a href={`https://${IP}/#passwoerter`} target="_blank" rel="noreferrer">Detailed guide on the start page</a></p>
            <p className="faint" style={{ margin: 0 }}>Away from home everything works offline (the vault is stored encrypted on the device). New entries sync in your home Wi-Fi or with a VPN.</p>
          </div>
        </div>
      )}
    </Card>
  );
}
