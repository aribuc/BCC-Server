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
      <button onClick={copy} aria-label="Copy" title="Copy">{done ? <Check size={15} /> : <Copy size={15} />}</button>
    </div>
  );
}

/** Guide for the network drive: people use the family share, family devices their own share. */
export default function NetworkDriveCard() {
  const [devices, setDevices] = useState<UserRow[] | null>(null);
  useEffect(() => { get<UserRow[]>("/api/admin/users").then((u) => setDevices(u.filter((x) => x.kind === "device"))).catch(() => setDevices([])); }, []);

  return (
    <Card title="Network drive: how to connect" icon={<HardDrive size={18} />}>
      <div className="stack small">
        <p className="muted" style={{ margin: 0 }}>
          The family folder is also available as a network drive (at home and through the VPN of your router). People's own folders are only
          on the website and in the app.
        </p>

        <div className="grid grid-2" style={{ alignItems: "start" }}>
          <div className="guide-box">
            <h3><UsersIcon size={16} /> People (their own devices)</h3>
            <p>See the <strong>whole family folder</strong>. Sign in with your <strong>NAS name and PIN</strong>.</p>
            <div className="faint">Windows</div>
            <Addr text={win("familie")} />
            <div className="faint">Linux, Mac, iPad (Files app)</div>
            <Addr text={smb("familie")} />
          </div>

          <div className="guide-box">
            <h3><Laptop size={16} /> Family devices (e.g. the family laptop)</h3>
            <p>Every family device has a <strong>network drive of its own</strong> that only shows its folder in the family folder.
              Sign in with the <strong>name and PIN of the device</strong>, not with the account of a person.</p>
            {devices === null ? null : devices.length === 0 ? (
              <p className="faint">No family device yet (“Users” → “Family device”).</p>
            ) : devices.map((d) => (
              <div key={d.name} className="stack" style={{ gap: 4 }}>
                <div><strong>{d.name}</strong> <span className="faint">→ shows {d.folder}</span></div>
                <Addr text={win(d.name)} />
              </div>
            ))}
          </div>
        </div>

        <div className="grid grid-2" style={{ alignItems: "start" }}>
          <div>
            <h3 style={{ marginBottom: 6 }}>Windows</h3>
            <ol className="steps muted">
              <li>Open the Explorer → <strong>This PC</strong> → <strong>…</strong> at the top → <strong>Map network drive</strong>.</li>
              <li>Choose a drive letter and paste the address from above into “Folder”.</li>
              <li>Tick <strong>Reconnect at sign-in</strong> and <strong>Connect using different credentials</strong>.</li>
              <li>Enter the user name and PIN. If the name alone does not work, use <span className="mono">BCC\name</span> (e.g. <span className="mono">BCC\family-laptop</span>).</li>
            </ol>
          </div>
          <div>
            <h3 style={{ marginBottom: 6 }}>Other devices</h3>
            <ol className="steps muted">
              <li><strong>Mac:</strong> Finder → Go → Connect to Server → <span className="mono">smb://…</span> from above.</li>
              <li><strong>Linux:</strong> File manager → “Connect to Server” or the address bar → <span className="mono">smb://…</span>.</li>
              <li><strong>iPad/iPhone:</strong> Files app → <strong>…</strong> → Connect to Server.</li>
              <li><strong>Android:</strong> A file manager with SMB (e.g. “Material Files”), server <span className="mono">{IP}</span>, share as above.</li>
            </ol>
          </div>
        </div>

        <div className="guide-box warnish">
          <h3><RefreshCw size={16} /> Connect again after a PIN change or when a device was switched over</h3>
          <p style={{ marginBottom: 6 }}>
            Windows remembers the old sign-in. Right-click the old drive in the Explorer → <strong>Disconnect</strong>, then connect again as above.
            If Windows does not ask for the name, run this once in PowerShell first:
          </p>
          <Addr text="net use * /delete" />
          <p className="faint" style={{ margin: "6px 0 0" }}>
            New accounts only work here after their next sign-in on the NAS or in the app (see “Users”).
            Files that arrive through the network drive do not show who uploaded them, except in the folder of a family device (then the device is named).
          </p>
        </div>
      </div>
    </Card>
  );
}
