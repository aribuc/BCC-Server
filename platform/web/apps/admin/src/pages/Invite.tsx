import { useEffect, useState } from "react";
import { createPortal } from "react-dom";
import { Printer } from "lucide-react";
import { get } from "@ui/api";
import { Alert, Button, Dialog } from "@ui/components";
import { qrSvg, serverQr } from "../qr";

interface Server { code: string; address: string }

function Qr({ svg, label }: { svg: string; label: string }) {
  return <div className="qr-box" role="img" aria-label={label} dangerouslySetInnerHTML={{ __html: svg }} />;
}

/* The PIN is left out on purpose: the sheet may lie around, a PIN must not. */
function Steps({ name, server }: { name: string; server: Server }) {
  return (
    <>
      <p>So kommst du mit deinem Handy auf unseren Server. Du musst dafür zu Hause im WLAN sein.</p>
      <ol className="invite">
        <li>
          <Qr svg={qrSvg(`http://${server.address}/bcc.apk`)} label="QR-Code zum Laden der BCC-App" />
          <div><strong>1. BCC-App laden</strong><p>Scanne den Code mit der Kamera und öffne die geladene Datei. Fragt dein Handy, erlaube „Aus dieser Quelle installieren“.</p></div>
        </li>
        <li>
          <Qr svg={serverQr(server.address, server.code)} label="QR-Code mit Adresse und Server-Code" />
          <div><strong>2. Mit dem Server verbinden</strong><p>Tippe in der App auf „QR-Code vom Server scannen“ und scanne diesen Code.</p></div>
        </li>
      </ol>
      <p><strong>3. Anmelden</strong><br />Dein Name ist <strong>{name}</strong>. Die PIN sagt dir, wer dir diese Einladung gegeben hat.</p>
      <p>iPhone oder Computer: Öffne im Browser <strong>http://{server.address}</strong> und folge den Schritten.</p>
    </>
  );
}

/** Everything a new person needs, to show on the screen or to print. name = null: closed. */
export default function Invite({ name, onClose }: { name: string | null; onClose: () => void }) {
  const [server, setServer] = useState<Server | null>(null);
  const [error, setError] = useState<string | null>(null);
  useEffect(() => {
    if (name) get<Server>("/api/admin/server-code").then(setServer).catch((e) => setError((e as Error).message));
  }, [name]);
  return (
    <>
      <Dialog open={!!name} onClose={onClose} title={`Einladung für ${name}`}
        footer={<>
          <Button onClick={onClose}>Fertig</Button>
          <Button variant="primary" icon={<Printer size={16} />} disabled={!server} onClick={() => window.print()}>Drucken</Button>
        </>}>
        {error ? <Alert>{error}</Alert> : name && server && <Steps name={name} server={server} />}
      </Dialog>
      {name && server && createPortal(<div className="print-sheet"><h1>Willkommen, {name}!</h1><Steps name={name} server={server} /></div>, document.body)}
    </>
  );
}
