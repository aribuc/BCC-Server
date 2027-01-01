/** Shared pieces of the popup and the big page. */
import { useCallback, useEffect, useState } from "react";
import { AlertTriangle, Info, RefreshCw } from "lucide-react";
import { home, state, thisCopy } from "./update";
import { ask, load, wx } from "./wx";
import type { Ask, Stored } from "./wx";

/** Follows the stored values (the background writes them). */
export function useStored<K extends keyof Stored>(...keys: K[]): Pick<Stored, K> | null {
  const [v, set] = useState<Pick<Stored, K> | null>(null);
  const names = keys.join();
  useEffect(() => {
    let on = true;
    const read = () => void load(...keys).then((x) => { if (on) set(x); });
    read();
    wx.storage.onChanged.addListener((c) => { if (on && keys.some((k) => k in c)) read(); });
    return () => { on = false; };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [names]);
  return v;
}

export function useTask(): { busy: boolean; error: string; run: (fn: () => Promise<unknown>) => Promise<boolean>; say: (e: string) => void } {
  const [busy, setBusy] = useState(false);
  const [error, say] = useState("");
  const run = useCallback(async (fn: () => Promise<unknown>) => {
    setBusy(true); say("");
    try { await fn(); return true; } catch (e) { say(e instanceof Error ? e.message : String(e)); return false; } finally { setBusy(false); }
  }, []);
  return { busy, error, run, say };
}

const rel = new Intl.RelativeTimeFormat("en", { numeric: "auto" });
/** Later than now = the clock of the other device is ahead. */
export function ago(t: number): string {
  const s = (t - Date.now()) / 1000, a = Math.abs(s);
  return a < 60 || s > 0 ? "gerade eben" : a < 3600 ? rel.format(Math.round(s / 60), "minute") : a < 86_400 ? rel.format(Math.round(s / 3600), "hour") : rel.format(Math.round(s / 86_400), "day");
}
export const site = (u: string) => { try { return new URL(u).hostname.replace(/^www\./, ""); } catch { return u; } };

export function StatusLine() {
  const st = useStored("status")?.status;
  const { busy, run } = useTask();
  const go = useCallback(() => void run(() => ask({ do: "sync" })), [run]);
  useEffect(go, [go]);                                   // opening the window = the newest state
  const text = busy ? "Synchronising …" : st?.error ? `${st.error} It goes on by itself later.` : st?.last ? `Synchronised: ${ago(st.last)}${st.marks === undefined ? "" : ` · ${st.marks} bookmarks`}` : "Not synchronised yet";
  return (
    <div className="spread">
      <span className="small muted" role="status">{text}</span>
      <button className="btn btn-ghost btn-icon" onClick={go} disabled={busy} aria-label="Synchronise now" title="Synchronise now">
        {busy ? <span className="spinner" /> : <RefreshCw size={18} />}
      </button>
    </div>
  );
}

/** Which version runs here. Newer ones come by themselves, only where that is not possible there is something to do. */
export function VersionLine() {
  const s = useStored("update", "login");
  const [copy, setCopy] = useState<{ byHand: boolean; android: boolean } | null>(null);
  useEffect(() => { void thisCopy().then(setCopy); }, []);
  if (!s?.login || !copy) return null;
  const { version } = wx.runtime.getManifest(), u = s.update, from = home(s.login);
  const now = state(u, version, copy.byHand, Date.now());
  return (
    <p className="small faint">
      Version {version}{now === "none" ? u?.v && " · up to date" : now === "soon" ? ` · ${u!.v} comes by itself` : <>
        {" · "}{copy.android && u!.file
          ? <a href={from + u!.file} target="_blank" rel="noreferrer">{u!.v} install</a>
          : <a href={`${from}/#erweiterung`} target="_blank" rel="noreferrer">{u!.v} is here, this is how</a>}
      </>}
    </p>
  );
}

/** After the change from an extension loaded by hand to the one that updates itself both are there. The old one pauses (server). */
export function OldCopy() {
  if (!useStored("old")?.old) return null;
  return (
    <div className="alert alert-info">
      <Info size={18} />
      <div className="stack">
        <span>The old version of this extension is taking a break now, you can remove it. It is the one with the smaller version number or the one the browser has already switched off.</span>
        <div className="row wrap"><button className="btn btn-secondary btn-sm" onClick={() => void wx.tabs.create({ url: "chrome://extensions" })}>Open the extensions</button></div>
      </div>
    </div>
  );
}

/** Things only the person can decide. */
export function Attention({ onLogin }: { onLogin: () => void }) {
  const st = useStored("status")?.status;
  const { busy, error, run } = useTask();
  if (!st?.need) return null;
  const go = (m: Ask) => () => void run(() => ask(m));
  const box = {
    login: { text: "Your sign-in has expired.", buttons: <button className="btn btn-primary btn-sm" onClick={onLogin}>Sign in again</button> },
    hold: {
      text: `${st.held} bookmarks are missing in this browser. They are still there on your other devices.`,
      buttons: <>
        <button className="btn btn-primary btn-sm" disabled={busy} onClick={go({ do: "hold", remove: false })}>Restore</button>
        <button className="btn btn-secondary btn-sm" disabled={busy} onClick={go({ do: "hold", remove: true })}>Delete everywhere</button>
      </>,
    },
    wiped: {
      text: "The browser data on the server was deleted. In this browser everything is still there.",
      buttons: <button className="btn btn-primary btn-sm" disabled={busy} onClick={go({ do: "restart" })}>Upload again</button>,
    },
  }[st.need];
  return (
    <div className="alert alert-warn">
      <AlertTriangle size={18} />
      <div className="stack">
        <span>{box.text}</span>
        <div className="row wrap">{box.buttons}</div>
        {error && <span>{error}</span>}
      </div>
    </div>
  );
}

export function useDarkTheme() {
  useEffect(() => {
    const m = matchMedia("(prefers-color-scheme: dark)");
    const set = () => { document.documentElement.dataset.theme = m.matches ? "dark" : "light"; };
    set();
    m.addEventListener("change", set);
    return () => m.removeEventListener("change", set);
  }, []);
}

const MONTH = 30 * 86_400_000;
export function Devices({ limit }: { limit: number }) {
  const tabs = useStored("tabs")?.tabs;
  const [all, setAll] = useState<string | null>(null);
  const list = Object.entries(tabs ?? {}).filter(([, d]) => Date.now() - d.at < MONTH && d.tabs.length).sort((a, b) => b[1].at - a[1].at);
  if (!tabs) return null;
  if (!list.length) return <p className="small muted">The open tabs of your other browsers appear here.</p>;
  return (
    <div className="stack">
      {list.map(([id, d]) => (
        <section key={id}>
          <div className="spread"><h3 className="ellipsis">{d.n || "Browser"}</h3><span className="small faint when">{ago(d.at)}</span></div>
          <ul className="links">
            {d.tabs.slice(0, all === id ? undefined : limit).map((t, i) => <li key={i}><Link u={t.u} t={t.t} /></li>)}
          </ul>
          {d.tabs.length > limit && all !== id && <button className="btn btn-ghost btn-sm" onClick={() => setAll(id)}>Show all {d.tabs.length}</button>}
        </section>
      ))}
    </div>
  );
}

export function Link({ u, t, extra }: { u: string; t: string; extra?: string }) {
  return (
    <a href={u} title={u} target="_blank" rel="noreferrer noopener" onClick={(e) => { e.preventDefault(); void wx.tabs.create({ url: u, active: !(e.ctrlKey || e.metaKey) }); }}>
      <span className="ellipsis">{t || u}</span>
      <span className="small faint ellipsis">{site(u)}{extra && ` · ${extra}`}</span>
    </a>
  );
}
