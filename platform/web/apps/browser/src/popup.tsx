import { createRoot } from "react-dom/client";
import { History, Settings } from "lucide-react";
import { Attention, Devices, OldCopy, StatusLine, useDarkTheme, useStored, VersionLine } from "./ui";
import { wx } from "./wx";
import "./style.css";

const page = (hash = "") => { void wx.tabs.create({ url: wx.runtime.getURL("page.html") + hash }).then(() => window.close()); };

function Popup() {
  useDarkTheme();
  const s = useStored("login");
  if (!s) return null;
  return (
    <main className="popup stack">
      <div className="spread">
        <h1>BCC Browser-Sync</h1>
        {s.login && <div className="row tight">
          <button className="btn btn-ghost btn-icon" onClick={() => page("#verlauf")} aria-label="Verlauf aller Geräte" title="Verlauf aller Geräte"><History size={18} /></button>
          <button className="btn btn-ghost btn-icon" onClick={() => page()} aria-label="Einstellungen" title="Einstellungen"><Settings size={18} /></button>
        </div>}
      </div>
      {s.login ? <>
        <Attention onLogin={() => page()} />
        <OldCopy />
        <Devices limit={6} />
        <div><StatusLine /><VersionLine /></div>
      </> : <>
        <p className="muted">Lesezeichen, Verlauf und offene Tabs auf all deinen Geräten, verschlüsselt über euer NAS.</p>
        <button className="btn btn-primary btn-block" onClick={() => page()}>Einrichten</button>
      </>}
    </main>
  );
}
createRoot(document.getElementById("root")!).render(<Popup />);
