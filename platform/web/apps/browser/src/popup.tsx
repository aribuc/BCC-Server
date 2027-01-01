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
          <button className="btn btn-ghost btn-icon" onClick={() => page("#verlauf")} aria-label="History of all devices" title="History of all devices"><History size={18} /></button>
          <button className="btn btn-ghost btn-icon" onClick={() => page()} aria-label="Settings" title="Settings"><Settings size={18} /></button>
        </div>}
      </div>
      {s.login ? <>
        <Attention onLogin={() => page()} />
        <OldCopy />
        <Devices limit={6} />
        <div><StatusLine /><VersionLine /></div>
      </> : <>
        <p className="muted">Bookmarks, history and open tabs on all your devices, encrypted over your own server.</p>
        <button className="btn btn-primary btn-block" onClick={() => page()}>Set up</button>
      </>}
    </main>
  );
}
createRoot(document.getElementById("root")!).render(<Popup />);
