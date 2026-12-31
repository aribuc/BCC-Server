import { useEffect, useState } from "react";
import { KeyRound, RefreshCw } from "lucide-react";
import { get, post } from "@ui/api";
import { Alert, Badge, Button, Card, useToast } from "@ui/components";

interface VaultInfo { available: boolean; error?: string; url: string; accounts: { name: string; email: string; state: "aktiv" | "eingeladen" | "fehlt" }[] }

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
      toast("ok", r.invited.length ? `Zugang angelegt für: ${r.invited.join(", ")}` : "Alle Personen haben schon einen Zugang.");
      load();
    } catch (e) {
      toast("bad", (e as Error).message);
    } finally {
      setBusy(false);
    }
  };

  return (
    <Card title="Passwort-Manager" icon={<KeyRound size={18} />}
      actions={info?.available && <Button size="sm" icon={<RefreshCw size={15} />} loading={busy} onClick={sync}>Konten abgleichen</Button>}>
      {!info ? null : !info.available ? <Alert tone="warn">Der Passwort-Manager ist noch nicht eingerichtet.</Alert> : (
        <div className="grid grid-2" style={{ alignItems: "start" }}>
          <div className="stack small">
            <p className="muted" style={{ margin: 0 }}>
              Jede Person bekommt automatisch einen Tresor-Zugang, wird sie gelöscht, verschwindet er wieder.
              Beim ersten Öffnen legt jede Person ein eigenes <strong>Master-Passwort</strong> fest (nicht die PIN!).
              Wer es vergisst, verliert den Tresor – niemand kann ihn öffnen, auch der Admin nicht.
            </p>
            {info.error && <Alert>{info.error}</Alert>}
            <div className="list">
              {info.accounts.map((a) => (
                <div className="list-row" key={a.name}>
                  <div className="grow"><strong>{a.name}</strong> <span className="faint mono">{a.email}</span></div>
                  <Badge tone={a.state === "aktiv" ? "ok" : a.state === "eingeladen" ? "warn" : "bad"}>
                    {a.state === "aktiv" ? "eingerichtet" : a.state === "eingeladen" ? "Master-Passwort fehlt" : "kein Zugang"}
                  </Badge>
                </div>
              ))}
            </div>
          </div>
          <div className="stack small">
            <div><strong>Einrichten (einmal pro Person)</strong></div>
            <ol className="steps muted">
              <li>Am PC <a href={info.url} target="_blank" rel="noreferrer">{info.url}</a> öffnen → <strong>Konto erstellen</strong>
                mit der E-Mail <span className="mono">name@bcc.home.arpa</span> und einem langen Master-Passwort.</li>
              <li>Bitwarden-App (Android, iPhone, Windows, Browser-Erweiterung) installieren → beim Anmelden
                <strong> „Selbst gehostet“</strong> wählen → nur <strong>Server-URL</strong> <span className="mono">{info.url}</span> eintragen, alle anderen Felder leer lassen.</li>
              <li>Handy/iPad: einmal das BCC-Zertifikat installieren (<a href="https://192.168.178.89/bcc-root-ca.crt">herunterladen</a>,
                dann in den Einstellungen unter „Sicherheit → Zertifikat installieren → CA-Zertifikat“).</li>
              <li>Gemeinsame Passwörter: in der Web-Ansicht eine Organisation „Familie“ anlegen und die anderen einladen.</li>
            </ol>
            <p className="small" style={{ margin: 0 }}><a href="https://192.168.178.89/#passwoerter" target="_blank" rel="noreferrer">Ausführliche Anleitung auf der Startseite</a></p>
            <p className="faint" style={{ margin: 0 }}>Unterwegs funktioniert alles offline (Tresor liegt verschlüsselt auf dem Gerät); neue Einträge gleichen sich im Heim-WLAN oder mit VPN ab.</p>
          </div>
        </div>
      )}
    </Card>
  );
}
