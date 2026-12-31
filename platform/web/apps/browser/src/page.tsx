import { useCallback, useEffect, useRef, useState } from "react";
import type { FormEvent } from "react";
import { createRoot } from "react-dom/client";
import { LogOut, Search, Trash2 } from "lucide-react";
import { Alert, Button, Field, Input } from "@ui/components";
import { UnlockForm } from "../../nas/src/Unlock";
import { allow, login, openKey, servers } from "./account";
import type { OwnKey } from "./account";
import { visits } from "./store";
import type { Visit } from "./store";
import { Attention, Devices, Link, OldCopy, StatusLine, useDarkTheme, useStored, useTask, VersionLine } from "./ui";
import { ask, DEFAULTS } from "./wx";
import type { Login, Settings } from "./wx";
import "./style.css";

function SignIn({ old, onDone }: { old?: Login; onDone: () => void }) {
  const [server, setServer] = useState(old?.base ?? SERVER);
  const [name, setName] = useState(old?.user ?? "");
  const [pin, setPin] = useState("");
  const { busy, error, run, say } = useTask();
  const submit = (e: FormEvent) => {
    e.preventDefault();
    let list: string[];
    try { list = servers(server); } catch (x) { say((x as Error).message); return; }
    const asked = allow(list[0]);                       // directly in the click, before anything else
    void run(async () => {
      if (!(await asked)) throw new Error("Ohne diese Erlaubnis kann die Erweiterung das NAS nicht erreichen.");
      await login(list, name, pin);
      onDone();
    });
  };
  return (
    <form className="card card-pad stack" onSubmit={submit}>
      <h2>Anmelden</h2>
      <p className="muted">Mit deinem Namen und deiner PIN vom NAS. Die PIN bleibt in diesem Browser.</p>
      <Field label="Adresse vom NAS">{(id) => <Input id={id} value={server} onChange={(e) => setServer(e.target.value)} placeholder="https://" inputMode="url" autoComplete="url" spellCheck={false} required />}</Field>
      <Field label="Name">{(id) => <Input id={id} value={name} onChange={(e) => setName(e.target.value)} autoComplete="username" autoCapitalize="none" spellCheck={false} required />}</Field>
      <Field label="PIN">{(id) => <Input id={id} type="password" value={pin} onChange={(e) => setPin(e.target.value)} autoComplete="current-password" required />}</Field>
      {error && <Alert>{error}</Alert>}
      <Button type="submit" variant="primary" loading={busy}>Anmelden</Button>
    </form>
  );
}

function SettingsCard({ user }: { user: string }) {
  const stored = useStored("settings");
  const { busy, error, run } = useTask();
  const [name, setName] = useState<string | null>(null);
  const [sure, setSure] = useState(false);
  if (!stored) return null;
  const s: Settings = { ...DEFAULTS, ...stored.settings };
  const set = (p: Partial<Settings>) => void run(() => ask({ do: "settings", settings: { ...s, ...p } }));
  const kinds: ["bookmarks" | "history" | "tabs" | "open", string, string][] = [
    ["bookmarks", "Lesezeichen", "Mit Ordnern und Reihenfolge. Sie stehen auf jedem Gerät ganz normal in der Lesezeichenleiste."],
    ["history", "Verlauf", "Die letzten 90 Tage. Löschst du eine Seite, verschwindet sie überall. Leerst du den ganzen Verlauf, gilt das nur für diesen Browser."],
    ["tabs", "Offene Tabs", "Deine anderen Geräte sehen, was hier offen ist. Private Fenster nie."],
    ["open", "Tabs der anderen Geräte öffnen", "Beim Start des Browsers, im Hintergrund. Setzt er deine letzte Sitzung fort, landest du dort, wo du zuletzt warst, auch wenn das auf einem anderen Gerät war. Was du hier schließt, bleibt hier zu."],
  ];
  return (
    <section className="card card-pad stack">
      <h2>Einstellungen</h2>
      {kinds.map(([k, title, text]) => (
        <label key={k} className="switch-row">
          <span><strong>{title}</strong><span className="small muted">{text}</span></span>
          <input type="checkbox" role="switch" checked={s[k] && (k !== "open" || s.tabs)} disabled={busy || (k === "open" && !s.tabs)} onChange={(e) => set({ [k]: e.target.checked })} />
        </label>
      ))}
      <Field label="Name dieses Browsers" hint="So heißt er auf deinen anderen Geräten.">
        {(id) => <Input id={id} value={name ?? s.name} maxLength={60} onChange={(e) => setName(e.target.value)}
          onBlur={() => { const n = name?.trim(); if (n && n !== s.name) set({ name: n }); setName(null); }} />}
      </Field>
      <p className="small muted">Passwörter gehören nicht dazu. Dafür gibt es euren Passwort-Manager (Erweiterung „Bitwarden“).</p>
      {error && <Alert>{error}</Alert>}
      <div className="row wrap">
        <Button icon={<LogOut size={16} />} disabled={busy} onClick={() => void run(() => ask({ do: "logout" }))}>{user} abmelden</Button>
        {!sure
          ? <Button variant="ghost" icon={<Trash2 size={16} />} disabled={busy} onClick={() => setSure(true)}>Daten vom NAS löschen</Button>
          : <Alert tone="warn"><div className="stack">
              <span>Löscht Lesezeichen, Verlauf und Tabs endgültig vom NAS und meldet diesen Browser ab. In deinen Browsern bleibt alles, wie es ist.</span>
              <div className="row wrap">
                <Button variant="danger" size="sm" loading={busy} onClick={() => void run(() => ask({ do: "wipe" }))}>Endgültig löschen</Button>
                <Button size="sm" onClick={() => setSure(false)}>Abbrechen</Button>
              </div>
            </div></Alert>}
      </div>
      <VersionLine />
    </section>
  );
}

const day = new Intl.DateTimeFormat("de", { weekday: "long", day: "numeric", month: "long" });
const time = new Intl.DateTimeFormat("de", { hour: "2-digit", minute: "2-digit" });
const STEP = 200;

function HistoryCard() {
  const last = useStored("status")?.status?.last;
  const [text, setText] = useState("");
  const [limit, setLimit] = useState(STEP);
  const [list, setList] = useState<Visit[] | null>(null);
  useEffect(() => {
    let on = true;
    const t = setTimeout(() => void visits.search(text, limit).then((l) => { if (on) setList(l); }), text ? 200 : 0);
    return () => { on = false; clearTimeout(t); };
  }, [text, limit, last]);
  const days: [string, Visit[]][] = [];
  for (const v of list ?? []) {
    const d = day.format(v.v);
    if (days.at(-1)?.[0] !== d) days.push([d, []]);
    days.at(-1)![1].push(v);
  }
  return (
    <section className="card card-pad stack" id="verlauf">
      <h2>Verlauf aller Geräte</h2>
      <div className="input-wrap"><Search size={18} />
        <input className="input" type="search" value={text} placeholder="Suchen" aria-label="Im Verlauf suchen" onChange={(e) => { setText(e.target.value); setLimit(STEP); }} />
      </div>
      {list && !list.length && <p className="small muted">{text ? "Nichts gefunden." : "Noch kein Verlauf."}</p>}
      {days.map(([d, l]) => (
        <section key={d}><h3>{d}</h3><ul className="links">{l.map((v) => <li key={v.id}><Link u={v.u} t={v.t} extra={time.format(v.v)} /></li>)}</ul></section>
      ))}
      {list && list.length >= limit && <Button variant="ghost" onClick={() => setLimit(limit + STEP * 2)}>Mehr anzeigen</Button>}
    </section>
  );
}

function Page() {
  useDarkTheme();
  const s = useStored("login", "status");
  const [key, setKey] = useState<OwnKey | null | undefined>();         // undefined = not checked yet, null = here
  const [again, setAgain] = useState(false);
  const { error, run } = useTask();
  const user = s?.login?.user;
  const token = s?.login?.token;
  const ready = useCallback(() => { setKey(null); void ask({ do: "sync" }); }, []);
  useEffect(() => {
    setKey(undefined);
    if (user && token) void run(async () => { const k = await openKey(user); if (k) setKey(k); else ready(); });
  }, [user, token, run, ready]);
  const jumped = useRef(false);
  useEffect(() => {
    if (key !== null || jumped.current || location.hash !== "#verlauf") return;
    jumped.current = true;
    document.getElementById("verlauf")?.scrollIntoView();
  }, [key]);

  if (!s) return null;
  const signIn = !s.login || again;
  return (
    <main className="page-wrap stack">
      <header><h1>BCC Browser-Sync</h1><p className="muted">Lesezeichen, Verlauf und offene Tabs auf all deinen Geräten. Verschlüsselt, das NAS kann nichts davon lesen.</p></header>
      {error && <Alert>{error}</Alert>}
      {signIn ? <SignIn old={s.login} onDone={() => setAgain(false)} />
        : key ? <section className="card card-pad stack"><h2>Diesen Browser freigeben</h2><UnlockForm keys={key} onReady={ready} />
            <Button variant="ghost" icon={<LogOut size={16} />} onClick={() => void run(() => ask({ do: "logout" }))}>Abmelden</Button></section>
        : key === null ? <>
            <Attention onLogin={() => setAgain(true)} />
            <OldCopy />
            <section className="card card-pad stack"><h2>Tabs auf anderen Geräten</h2><Devices limit={10} /><StatusLine /></section>
            <SettingsCard user={user!} />
            <HistoryCard />
          </>
        : error ? <Button variant="ghost" icon={<LogOut size={16} />} onClick={() => void run(() => ask({ do: "logout" }))}>Abmelden</Button> : null}
    </main>
  );
}
createRoot(document.getElementById("root")!).render(<Page />);
