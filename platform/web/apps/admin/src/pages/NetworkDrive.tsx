import { useEffect, useState } from "react";
import { Check, Copy, HardDrive, Laptop, RefreshCw, Users as UsersIcon } from "lucide-react";
import { get } from "@ui/api";
import { Card } from "@ui/components";
import type { UserRow } from "../types";

const IP = "192.168.178.89";
const win = (share: string) => "\\\\" + IP + "\\" + share;   // \192.168.178.89\share
const smb = (share: string) => `smb://${IP}/${share}`;

/** Address in monospace with a copy button. */
function Addr({ text }: { text: string }) {
  const [done, setDone] = useState(false);
  const copy = async () => {
    try { await navigator.clipboard.writeText(text); setDone(true); setTimeout(() => setDone(false), 1500); } catch { /* no clipboard (http) */ }
  };
  return (
    <div className="addr">
      <span className="mono">{text}</span>
      <button onClick={copy} aria-label="Kopieren" title="Kopieren">{done ? <Check size={15} /> : <Copy size={15} />}</button>
    </div>
  );
}

/** Guide for the network drive: people use the family share, family devices their own share. */
export default function NetworkDriveCard() {
  const [devices, setDevices] = useState<UserRow[] | null>(null);
  useEffect(() => { get<UserRow[]>("/api/admin/users").then((u) => setDevices(u.filter((x) => x.kind === "device"))).catch(() => setDevices([])); }, []);

  return (
    <Card title="Netzlaufwerk – so verbindest du dich" icon={<HardDrive size={18} />}>
      <div className="stack small">
        <p className="muted" style={{ margin: 0 }}>
          Den Familienordner gibt es auch als Netzlaufwerk (im Heimnetz und über das FRITZ!Box-VPN). Die eigenen Ordner der Personen gibt es nur
          auf der Website und in der App.
        </p>

        <div className="grid grid-2" style={{ alignItems: "start" }}>
          <div className="guide-box">
            <h3><UsersIcon size={16} /> Personen (eigene Geräte)</h3>
            <p>Sehen den <strong>ganzen Familienordner</strong>. Anmeldung mit dem <strong>NAS-Namen und der PIN</strong>.</p>
            <div className="faint">Windows</div>
            <Addr text={win("familie")} />
            <div className="faint">Linux, Mac, iPad (Dateien-App)</div>
            <Addr text={smb("familie")} />
          </div>

          <div className="guide-box">
            <h3><Laptop size={16} /> Familien-Geräte (z. B. Familien-Laptop)</h3>
            <p>Jedes Familien-Gerät hat ein <strong>eigenes Netzlaufwerk</strong>, das nur seinen Ordner im Familienordner zeigt.
              Anmeldung mit dem <strong>Gerätenamen und dessen PIN</strong> – nicht mit dem Konto einer Person.</p>
            {devices === null ? null : devices.length === 0 ? (
              <p className="faint">Noch kein Familien-Gerät angelegt („Benutzer“ → „Familien-Gerät“).</p>
            ) : devices.map((d) => (
              <div key={d.name} className="stack" style={{ gap: 4 }}>
                <div><strong>{d.name}</strong> <span className="faint">→ zeigt {d.folder}</span></div>
                <Addr text={win(d.name)} />
              </div>
            ))}
          </div>
        </div>

        <div className="grid grid-2" style={{ alignItems: "start" }}>
          <div>
            <h3 style={{ marginBottom: 6 }}>Windows</h3>
            <ol className="steps muted">
              <li>Explorer öffnen → <strong>Dieser PC</strong> → oben <strong>…</strong> → <strong>Netzlaufwerk verbinden</strong>.</li>
              <li>Laufwerksbuchstaben wählen und bei „Ordner“ die Adresse von oben einfügen.</li>
              <li>Haken bei <strong>Verbindung bei Anmeldung wiederherstellen</strong> und bei <strong>Verbindung mit anderen Anmeldeinformationen herstellen</strong>.</li>
              <li>Benutzername und PIN eingeben. Klappt der Name allein nicht, <span className="mono">BCC\name</span> verwenden (z. B. <span className="mono">BCC\familien-laptop</span>).</li>
            </ol>
          </div>
          <div>
            <h3 style={{ marginBottom: 6 }}>Andere Geräte</h3>
            <ol className="steps muted">
              <li><strong>Mac:</strong> Finder → Gehe zu → Mit Server verbinden → <span className="mono">smb://…</span> von oben.</li>
              <li><strong>Linux:</strong> Dateimanager → „Mit Server verbinden“ / Adressleiste → <span className="mono">smb://…</span>.</li>
              <li><strong>iPad/iPhone:</strong> Dateien-App → <strong>…</strong> → Mit Server verbinden.</li>
              <li><strong>Android:</strong> Dateimanager mit SMB (z. B. „Material Files“), Server <span className="mono">{IP}</span>, Freigabe wie oben.</li>
            </ol>
          </div>
        </div>

        <div className="guide-box warnish">
          <h3><RefreshCw size={16} /> Neu verbinden – nach PIN-Änderung oder wenn ein Gerät umgestellt wurde</h3>
          <p style={{ marginBottom: 6 }}>
            Windows merkt sich die alte Anmeldung. Altes Laufwerk im Explorer mit Rechtsklick → <strong>Trennen</strong>, dann wie oben neu verbinden.
            Fragt Windows nicht nach dem Namen, vorher einmal in PowerShell ausführen:
          </p>
          <Addr text="net use * /delete" />
          <p className="faint" style={{ margin: "6px 0 0" }}>
            Neue Konten und Konten von vor der Netzlaufwerk-Umstellung funktionieren erst nach der nächsten Anmeldung im NAS oder in der App (siehe „Benutzer“).
            Dateien, die übers Netzlaufwerk kommen, zeigen kein „Hochgeladen von“ – außer im Ordner eines Familien-Geräts (dann steht das Gerät da).
          </p>
        </div>
      </div>
    </Card>
  );
}
