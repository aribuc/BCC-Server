import { Suspense, lazy, useCallback, useEffect, useRef, useState } from "react";
import type { ReactNode } from "react";
import { Navigate, Route, Routes, useLocation, useNavigate } from "react-router-dom";
import { FolderClosed, HardDrive, Home, KeyRound, RotateCw, ShieldAlert, Smartphone, SquarePlus, Trash2, Users } from "lucide-react";
import { get, onUnauthorized, post } from "@ui/api";
import { Alert, Button, FullSpinner, Loading, Meter, useToast } from "@ui/components";
import { LoginScreen, Shell } from "@ui/shell";
import type { NavItem } from "@ui/shell";
import { bytes } from "@ui/format";
import { isApp, isApple } from "@ui/app";
import Files from "./Files";
import Trash from "./Trash";
import SearchPage from "./Search";
import Backups from "./Backups";
import { UploadProvider } from "./uploads";
import { HeaderSearch, NewMenu } from "./chrome";
import type { Usage } from "./lib";
import { AreaBrand, areaOf, startPage, useAreaTab, useAreas, useRememberArea } from "./areas";
import { AsAppDialog } from "./AsApp";
import { SaveSheet } from "./SaveSheet";
import { photosNav } from "./photos/nav";
import { NewCodeScreen, UnlockScreen } from "./Unlock";
import * as session from "./e2e/session";
import type { Keys } from "./e2e/keys";
import { login } from "./e2e/login";
import { idbDel, idbGet } from "./e2e/idb";

// Fotos und Kalender erst laden, wenn man sie öffnet: die Dateien-Seite startet schneller.
const Photos = lazy(() => import("./photos/Photos"));
const CalendarPage = lazy(() => import("./cal/Calendar"));

function Part({ icon, label, used, quota }: { icon: ReactNode; label: string; used: number; quota: number }) {
  const pct = quota ? (used / quota) * 100 : 0;
  return (
    <div className="stack" style={{ gap: 5 }}>
      <div className="row small" style={{ gap: 8 }}>{icon}<span className="grow">{label}</span>
        {pct >= 100 ? <span className="badge badge-bad">voll</span> : pct >= 90 ? <span className="badge badge-warn">fast voll</span> : null}</div>
      <Meter value={pct} warnAt={90} badAt={100} />
      <div className="small faint">{bytes(used)} von {bytes(quota)} belegt</div>
    </div>
  );
}

function Storage({ tick }: { tick: number }) {
  const [u, setU] = useState<Usage | null>(null);
  useEffect(() => { get<Usage>("/api/nas/usage", { background: true }).then(setU).catch(() => {}); }, [tick]);
  if (!u) return null;
  return (
    <div className="storage">
      <Part icon={<HardDrive size={16} className="faint" />} label="Dein Speicher" used={u.used} quota={u.quota} />
      <Part icon={<Users size={16} className="faint" />} label="Familienordner" used={u.family_used} quota={u.family_quota} />
      <div className="small faint" style={{ lineHeight: 1.35 }}>
        Das NAS ({bytes(u.disk_total)}): Der Familienordner hat {bytes(u.family_quota, 0)}, der Rest ist fair auf {u.parts - 1} {u.parts - 1 === 1 ? "Person" : "Personen"} aufgeteilt.
      </div>
    </div>
  );
}

const FILES_NAV: NavItem[] = [
  { to: "/files", label: "Meine Dateien", icon: <Home size={18} />,
    match: (p) => /^\/files(\/|$)/.test(p) && !/^\/files\/Familie(\/|$)/.test(p) },
  { to: "/files/Familie", label: "Familie", icon: <Users size={18} />, match: (p) => /^\/files\/Familie(\/|$)/.test(p) },
  { to: "/handy-backup", label: "Handy-Backup", icon: <Smartphone size={18} /> },
  { to: "/papierkorb", label: "Papierkorb", icon: <Trash2 size={18} /> },
];

const LOCKED_NOTE = "Dein gesperrter Ordner geht noch mit dem alten Code auf: Öffne ihn einmal (Fotos › Gesperrt) und lege dort die Notfallkopie mit dem neuen Code an. Heb den alten Code bis dahin auf.";

/** A tap on a calendar reminder: the worker (e2e-sw.js) says which event, or left it as a note if the site was closed. */
function useReminderTaps() {
  const navigate = useNavigate(), toast = useToast();
  const show = useRef<(url: string) => void>(() => {});
  show.current = (url) => {
    // never close something that is open (a photo being edited, a new event): ask first
    const open = [...document.querySelectorAll(".overlay, .pviewer, .editor, .mem-show, .selbar, .cal-editor")];
    if (open.some((x) => !x.querySelector(".cal-event-card"))) toast("ok", "Du hast auf eine Erinnerung getippt.", { label: "Termin zeigen", run: () => navigate(url) });
    else navigate(url);
  };
  useEffect(() => {
    const on = (e: MessageEvent) => {
      if (e.data?.type !== "bcc-cal-show") return;
      const { ev, day } = e.data as { ev?: string; day?: number };
      show.current(ev ? `/kalender?termin=${encodeURIComponent(ev)}&tag=${day}` : "/kalender");
    };
    navigator.serviceWorker?.addEventListener("message", on);
    void idbGet<{ url: string; at: number }>("push-open").then((w) => {
      if (!w) return;
      void idbDel("push-open");
      if (Date.now() - w.at < 60_000 && /^\/kalender(\?|$)/.test(w.url) && !window.location.pathname.startsWith("/kalender")) show.current(w.url);
    });
    return () => navigator.serviceWorker?.removeEventListener("message", on);
  }, []);
}

/** "loading" while the key is checked; "locked" = this browser has no key yet; "code" = show the new recovery code. */
type Phase = { p: "loading" } | { p: "locked"; keys: Keys } | { p: "code"; code: string; renewed?: boolean; note?: string } | { p: "ready" }
  | { p: "error"; text: string };

const WHO = "bcc-who";
/** The other tabs of this browser hear who is signed in now ("" = nobody). */
const tellTabs = (who: string) => { try { localStorage.setItem(WHO, `${who}|${Date.now()}`); } catch { /* no storage: nothing to tell */ } };

export default function App() {
  const [user, setUser] = useState<string | null | undefined>(undefined);
  const [phase, setPhase] = useState<Phase>({ p: "loading" });
  const [notice, setNotice] = useState<string | null>(null);
  const [tick, setTick] = useState(0);
  const refreshStorage = useCallback(() => setTick((t) => t + 1), []);
  const [asApp, setAsApp] = useState(false);
  const { pathname } = useLocation();
  const area = areaOf(pathname);
  const areas = useAreas(area);
  useAreaTab(area);
  useRememberArea(area, pathname !== "/");
  useReminderTaps();

  useEffect(() => {
    get<{ user: string }>("/api/nas/me", { quiet401: true }).then((r) => setUser(r.user)).catch(() => setUser(null));
    return onUnauthorized(() => {
      setUser(null);
      setNotice("Du wurdest abgemeldet. Bitte melde dich neu an.");
    });
  }, []);

  // Signed out or somebody else signed in, in another tab: this one must not go on showing the files of the person before.
  useEffect(() => {
    if (!user) return;
    const on = (e: StorageEvent) => { if (e.key === WHO && (e.newValue ?? "").split("|")[0] !== user) location.reload(); };
    window.addEventListener("storage", on);
    return () => window.removeEventListener("storage", on);
  }, [user]);

  useEffect(() => {
    if (!user) return;
    let alive = true;
    setPhase({ p: "loading" });
    session.start(user).then((r) => {
      if (!alive) return;
      if (!r.worker) {
        setPhase({ p: "error", text: "Dieser Browser kann die verschlüsselten Dateien nicht anzeigen (Service Worker fehlt – z. B. im privaten Fenster). Bitte einen normalen Browser-Tab nutzen." });
      } else if (r.state === "locked") setPhase({ p: "locked", keys: r.keys });
      else if (r.keys.newCode) setPhase({ p: "code", code: r.keys.newCode });
      else setPhase({ p: "ready" });
    }).catch((e) => alive && setPhase({ p: "error", text: (e as Error).message }));
    return () => { alive = false; };
  }, [user]);

  // reminders of the calendar on this device: keep them up to date wherever the site was opened (the calendar does it itself)
  useEffect(() => {
    if (phase.p !== "ready") return;
    const look = async () => { if (!document.hidden && (await idbGet(session.RINGING))) await (await import("./cal/live")).lookAfter(); };
    const t = setTimeout(() => { look().catch(() => {}); }, 8000), wake = () => { look().catch(() => {}); };
    document.addEventListener("visibilitychange", wake);
    return () => { clearTimeout(t); document.removeEventListener("visibilitychange", wake); };
  }, [phase.p]);

  const unlocked = useCallback(() => {
    setPhase({ p: "loading" });
    session.openStore().then(() => setPhase({ p: "ready" })).catch((e) => setPhase({ p: "error", text: (e as Error).message }));
  }, []);

  /** New master key + recovery code (e.g. the code was lost and a phone needs the key again). */
  const renewCode = async () => {
    const k = session.currentKeys();
    if (!k) return;
    // the locked folder has its own emergency copy: it takes the new code only while the folder is open
    const lk = session.lockedKeys();
    const copy = (await lk?.copy().catch(() => "none")) ?? "none";
    if (!window.confirm("Neuen Wiederherstellungscode erstellen?\n\nDer alte Code gilt danach nicht mehr. Andere Geräte mit "
      + "deinem Schlüssel müssen neu gekoppelt oder mit dem neuen Code entsperrt werden. Dieser Browser bleibt entsperrt."
      + (copy !== "none" && !session.lockedOpen() ? "\n\nDein gesperrter Ordner ist gerade zu und bleibt deshalb beim alten Code. "
        + "Öffne ihn am besten vorher (Fotos › Gesperrt), dann gilt der neue Code auch dort." : ""))) return;
    try {
      const code = await k.rekey();
      let note: string | undefined;
      if (lk && session.lockedOpen()) await lk.saveRecovery(code).catch(() => { if (copy !== "none") note = LOCKED_NOTE; });
      else if (copy !== "none") note = LOCKED_NOTE;
      setPhase({ p: "code", code, renewed: true, note });
    } catch (e) { window.alert((e as Error).message); }
  };

  const logout = async () => {
    try { await post("/api/nas/logout"); } catch { /* ignore */ }
    await session.stop(true);
    tellTabs("");
    setPhase({ p: "loading" });
    setUser(null);
  };

  if (user === undefined) return <FullSpinner />;
  if (user === null) {
    return (
      <LoginScreen icon={<FolderClosed size={24} />} title="BCC NAS" subtitle="Deine Dateien und der Familienordner." notice={notice}
        onLogin={async (name, pw) => {
          const u = await login(name, pw);
          setNotice(null);
          tellTabs(u);
          setUser(u);
        }} />
    );
  }

  if (phase.p === "loading") return <FullSpinner />;
  if (phase.p === "locked") return <UnlockScreen keys={phase.keys} onReady={unlocked} onLogout={logout} />;
  if (phase.p === "code") return <NewCodeScreen code={phase.code} renewed={phase.renewed} note={phase.note} onDone={() => setPhase({ p: "ready" })} />;
  if (phase.p === "error") {
    return (
      <div className="center-screen"><div className="stack" style={{ maxWidth: 440, padding: 16 }}>
        <div className="row" style={{ gap: 8 }}><ShieldAlert size={20} /><strong>Verschlüsselte Dateien nicht verfügbar</strong></div>
        <Alert>{phase.text}</Alert>
        <div className="row" style={{ gap: 8 }}>
          <Button variant="primary" onClick={() => window.location.reload()}>Neu laden</Button>
          <Button onClick={logout}>Abmelden</Button>
        </div>
      </div></div>
    );
  }

  return (
    <UploadProvider onDone={refreshStorage}>
      <Shell
        brand={<AreaBrand area={area} />}
        areas={areas}
        area={area}
        nav={area === "dateien" ? FILES_NAV : area === "fotos" ? photosNav : []}
        user={user}
        accountNote="NAS-Konto"
        onLogout={logout}
        accountItems={[
          { label: "Neuer Wiederherstellungscode", icon: <KeyRound size={18} />, onClick: renewCode },
          ...(isApp() ? [{ label: "Neu laden", icon: <RotateCw size={18} />, onClick: () => window.location.reload() }]
            : isApple() ? [{ label: "Als App einrichten", icon: <SquarePlus size={18} />, onClick: () => setAsApp(true) }] : []),
        ]}
        panel
        // Fotos and Kalender fill search, buttons and sidebar themselves (InFrame)
        header={area === "dateien" ? <HeaderSearch /> : undefined}
        sidebarTop={area === "dateien" ? <NewMenu /> : undefined}
        fab={area === "dateien" ? <NewMenu fab /> : undefined}
        sidebarExtra={area !== "kalender" && <Storage tick={tick} />}
      >
        <Routes>
          <Route path="/files/*" element={<Files onChange={refreshStorage} me={user} />} />
          <Route path="/papierkorb" element={<Trash onChange={refreshStorage} />} />
          <Route path="/suche" element={<SearchPage />} />
          <Route path="/handy-backup" element={<Backups />} />
          <Route path="/fotos/*" element={<Suspense fallback={<Loading />}><Photos user={user ?? undefined} /></Suspense>} />
          <Route path="/kalender" element={<Suspense fallback={<Loading />}><CalendarPage /></Suspense>} />
          <Route path="*" element={<Navigate to={startPage()} replace />} />
        </Routes>
      </Shell>
      <SaveSheet />
      <AsAppDialog open={asApp} onClose={() => setAsApp(false)} />
    </UploadProvider>
  );
}
