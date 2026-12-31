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

const rel = new Intl.RelativeTimeFormat("de", { numeric: "auto" });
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
  const text = busy ? "Wird abgeglichen …" : st?.error ? `${st.error} Es geht später von allein weiter.` : st?.last ? `Abgeglichen: ${ago(st.last)}${st.marks === undefined ? "" : ` · ${st.marks} Lesezeichen`}` : "Noch nicht abgeglichen";
  return (
    <div className="spread">
      <span className="small muted" role="status">{text}</span>
      <button className="btn btn-ghost btn-icon" onClick={go} disabled={busy} aria-label="Jetzt abgleichen" title="Jetzt abgleichen">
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
      Version {version}{now === "none" ? u?.v && " · aktuell" : now === "soon" ? ` · ${u!.v} kommt von allein` : <>
        {" · "}{copy.android && u!.file
          ? <a href={from + u!.file} target="_blank" rel="noreferrer">{u!.v} installieren</a>
          : <a href={`${from}/#erweiterung`} target="_blank" rel="noreferrer">{u!.v} ist da, so geht’s</a>}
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
        <span>Die alte Fassung dieser Erweiterung macht jetzt Pause, du kannst sie entfernen. Es ist die mit der kleineren Versionsnummer oder die, die der Browser schon ausgeschaltet hat.</span>
        <div className="row wrap"><button className="btn btn-secondary btn-sm" onClick={() => void wx.tabs.create({ url: "chrome://extensions" })}>Erweiterungen öffnen</button></div>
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
    login: { text: "Deine Anmeldung ist abgelaufen.", buttons: <button className="btn btn-primary btn-sm" onClick={onLogin}>Neu anmelden</button> },
    hold: {
      text: `${st.held} Lesezeichen fehlen in diesem Browser. Auf deinen anderen Geräten sind sie noch da.`,
      buttons: <>
        <button className="btn btn-primary btn-sm" disabled={busy} onClick={go({ do: "hold", remove: false })}>Wiederherstellen</button>
        <button className="btn btn-secondary btn-sm" disabled={busy} onClick={go({ do: "hold", remove: true })}>Überall löschen</button>
      </>,
    },
    wiped: {
      text: "Die Browser-Daten auf dem NAS wurden gelöscht. In diesem Browser ist noch alles da.",
      buttons: <button className="btn btn-primary btn-sm" disabled={busy} onClick={go({ do: "restart" })}>Neu hochladen</button>,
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
  if (!list.length) return <p className="small muted">Hier erscheinen die offenen Tabs deiner anderen Browser.</p>;
  return (
    <div className="stack">
      {list.map(([id, d]) => (
        <section key={id}>
          <div className="spread"><h3 className="ellipsis">{d.n || "Browser"}</h3><span className="small faint when">{ago(d.at)}</span></div>
          <ul className="links">
            {d.tabs.slice(0, all === id ? undefined : limit).map((t, i) => <li key={i}><Link u={t.u} t={t.t} /></li>)}
          </ul>
          {d.tabs.length > limit && all !== id && <button className="btn btn-ghost btn-sm" onClick={() => setAll(id)}>Alle {d.tabs.length} anzeigen</button>}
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
