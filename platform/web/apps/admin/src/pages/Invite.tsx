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
      <p>This is how you get onto our server with your phone. You have to be in the Wi-Fi at home.</p>
      <ol className="invite">
        <li>
          <Qr svg={qrSvg(`http://${server.address}/bcc.apk`)} label="QR code to download the BCC app" />
          <div><strong>1. Get the BCC app</strong><p>Scan the code with the camera and open the downloaded file. If your phone asks, allow installing from this source.</p></div>
        </li>
        <li>
          <Qr svg={serverQr(server.address, server.code)} label="QR code with the address and the server code" />
          <div><strong>2. Connect to the server</strong><p>Choose to scan the QR code of the server in the app and scan this code.</p></div>
        </li>
      </ol>
      <p><strong>3. Sign in</strong><br />Your name is <strong>{name}</strong>. You get the PIN from the person who gave you this invitation.</p>
      <p>iPhone or computer: open <strong>http://{server.address}</strong> in the browser and follow the steps.</p>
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
      <Dialog open={!!name} onClose={onClose} title={`Invitation for ${name}`}
        footer={<>
          <Button onClick={onClose}>Done</Button>
          <Button variant="primary" icon={<Printer size={16} />} disabled={!server} onClick={() => window.print()}>Print</Button>
        </>}>
        {error ? <Alert>{error}</Alert> : name && server && <Steps name={name} server={server} />}
      </Dialog>
      {name && server && createPortal(<div className="print-sheet"><h1>Welcome, {name}!</h1><Steps name={name} server={server} /></div>, document.body)}
    </>
  );
}
