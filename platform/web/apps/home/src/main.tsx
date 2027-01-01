import { StrictMode, useEffect, useState } from "react";
import { createRoot } from "react-dom/client";
import type { ReactNode } from "react";
import { ArrowUpRight, BookOpen, CalendarDays, Download, FolderClosed, Home as HomeIcon, Images, KeyRound, Monitor, Puzzle, Router, Server, Settings, ShieldCheck, Smartphone, Tablet, Terminal, X } from "lucide-react";
import "@ui/theme.css";
import "./home.css";
import { applyTheme, ThemePicker } from "@ui/theme";
import { type OwnApp, useFeature, useOwnApps } from "./apps";
import Extension from "./Extension";
import Guide, { detectOs } from "./Guide";
import Ipad from "./Ipad";
import Linux from "./Linux";
import Unterwegs from "./Unterwegs";
import { ADMIN_URL, NAS_URL } from "./urls";

applyTheme();

const VAULT_URL = "https://192.168.178.89:8445";
const HA_URL = "https://192.168.178.89:8446";

function Service({ href, icon, tone, title, sub }: { href: string; icon: ReactNode; tone: string; title: string; sub: string }) {
  return (
    <a className={`svc ${tone}`} href={href}>
      <div className="svc-icon">{icon}</div>
      <h2>{title}</h2>
      <p>{sub}</p>
      <ArrowUpRight size={18} className="svc-arrow" />
    </a>
  );
}

function Row({ href, icon, title, sub, download, onClick }: { href: string; icon: ReactNode; title: string; sub: string; download?: boolean; onClick?: () => void }) {
  return (
    <a className="gitem ripple" href={href} download={download || undefined} onClick={onClick}>
      <span className="gicon">{icon}</span>
      <span className="grow"><strong>{title}</strong><span>{sub}</span></span>
      {download ? <Download size={18} className="faint" /> : <ArrowUpRight size={18} className="faint" />}
    </a>
  );
}

const SYSTEMS = {
  windows: { label: "Windows", icon: <Monitor size={20} /> },
  linux: { label: "Linux", icon: <Terminal size={20} /> },
  android: { label: "Android", icon: <Smartphone size={20} /> },
};
type System = keyof typeof SYSTEMS;
const systems = (a: OwnApp) => (Object.keys(SYSTEMS) as System[]).filter((s) => a.platforms[s]);
const names = (list: System[]) => list.map((s) => SYSTEMS[s].label).join(" and ");

/** What was just downloaded, and the way to the other versions if this device was recognised wrongly. */
function Downloaded({ app, system, onPick, onClose }: { app: OwnApp; system: System; onPick: (s: System) => void; onClose: () => void }) {
  const others = systems(app).filter((s) => s !== system);
  return (
    <aside className="os-pop card" role="status">
      <button type="button" className="os-pop-x" aria-label="Close" onClick={onClose}><X size={16} /></button>
      <strong>{app.name} for {SYSTEMS[system].label} is downloading</strong>
      {others.length > 0 ? <>
        <span>Wrong operating system? Download the right version here:</span>
        <div className="row">{others.map((s) => (
          <a key={s} className="btn btn-sm" href={app.platforms[s]!.url} download onClick={() => onPick(s)}>{SYSTEMS[s].icon}{SYSTEMS[s].label}</a>
        ))}</div>
      </> : <span>Wrong operating system? So far there is only a version for {SYSTEMS[system].label}.</span>}
      {system === "linux" && <a className="small" href="#linux">How to install it on Linux</a>}
    </aside>
  );
}

function Home() {
  const own = useOwnApps(), feature = useFeature(), mine = detectOs();
  const [got, setGot] = useState<{ app: OwnApp; system: System } | null>(null);
  const apps = own ?? [], programs = apps.filter((a) => systems(a).length);
  return (
    <div className="home">
      <div className="home-bar">
        <div className="brand"><div className="brand-mark"><Server size={18} /></div><div>BCC<small>Home server</small></div></div>
        <ThemePicker />
      </div>

      <header className="home-hero">
        <h1>Welcome home</h1>
        <p>Everything on your home server, in one place.</p>
      </header>

      <div className="svc-grid">
        <Service href={NAS_URL} icon={<FolderClosed size={24} />} tone="t-nas" title="NAS" sub="Files and family folder" />
        <Service href={`${NAS_URL}/fotos`} icon={<Images size={24} />} tone="t-photo" title="Photos" sub="Gallery, albums, favourites" />
        <Service href={`${NAS_URL}/kalender`} icon={<CalendarDays size={24} />} tone="t-cal" title="Calendar" sub="Events and family calendar" />
        {feature("vaultwarden") && <Service href={VAULT_URL} icon={<KeyRound size={24} />} tone="t-vault" title="Passwords" sub="Password manager" />}
        {feature("homeassistant") && <Service href={HA_URL} icon={<HomeIcon size={24} />} tone="t-ha" title="Smart home" sub="Lights, heating, devices" />}
        <Service href={ADMIN_URL} icon={<Settings size={24} />} tone="t-admin" title="Administration" sub="Status and settings" />
      </div>

      <h2 className="home-sub">Apps</h2>
      <div className="glist">
        {own && !programs.length && <p className="guide-note" style={{ margin: 0, padding: "14px 18px" }}>There are no apps on this server yet. They arrive with one of the next server updates.</p>}
        {programs.map((a) => {
          const list = systems(a), system = list.find((s) => s === mine) ?? list[0], fits = system === mine;
          return <Row key={a.id} href={a.platforms[system]!.url} download icon={SYSTEMS[system].icon} title={a.name} onClick={() => setGot({ app: a, system })}
            sub={fits ? `For ${SYSTEMS[system].label} · version ${a.platforms[system]!.version}` : `Only for ${names(list)}`} />;
        })}
        {apps.filter((a) => a.platforms.browser).map((a) => (
          <Row key={`${a.id}-browser`} href="#erweiterung" icon={<Puzzle size={20} />} title={`${a.name} for the browser`} sub="Bookmarks, history and tabs on PC and phone" />
        ))}
      </div>

      <h2 className="home-sub">Setup and help</h2>
      <div className="glist">
        <Row href="/bcc-root-ca.crt" download icon={<ShieldCheck size={20} />} title="BCC certificate" sub="Install it once per device" />
        <Row href="#ipad" icon={<Tablet size={20} />} title="NAS as an app on iPad and iPhone" sub="Files, photos and calendar" />
        {apps.some((a) => a.platforms.linux) && <Row href="#linux" icon={<Terminal size={20} />} title="Install programs on Linux" sub="One command each" />}
        <Row href="#unterwegs" icon={<Router size={20} />} title="Reach the server when you are away" sub="With the VPN of your router" />
        {feature("vaultwarden") && <Row href="#passwoerter" icon={<BookOpen size={20} />} title="Password manager guide" sub="Bitwarden on phone, PC and iPad" />}
      </div>

      <p className="home-foot faint small">Reachable in your home network and through the VPN of your router.</p>
      {got && <Downloaded {...got} onPick={(system) => setGot({ app: got.app, system })} onClose={() => setGot(null)} />}
    </div>
  );
}

/** "#passwoerter", "#erweiterung", "#ipad", "#linux" and "#unterwegs" show setup guides (no router needed for that). */
function Root() {
  const [hash, setHash] = useState(location.hash);
  useEffect(() => {
    const on = () => { setHash(location.hash); window.scrollTo(0, 0); };
    window.addEventListener("hashchange", on);
    return () => window.removeEventListener("hashchange", on);
  }, []);
  return hash === "#passwoerter" ? <Guide /> : hash === "#erweiterung" ? <Extension /> : hash === "#ipad" ? <Ipad /> : hash === "#linux" ? <Linux /> : hash === "#unterwegs" ? <Unterwegs /> : <Home />;
}

createRoot(document.getElementById("root")!).render(<StrictMode><Root /></StrictMode>);
