import { StrictMode, useEffect, useState } from "react";
import { createRoot } from "react-dom/client";
import type { ReactNode } from "react";
import { ArrowUpRight, BookOpen, CalendarDays, Download, FolderClosed, Home as HomeIcon, Images, KeyRound, Monitor, Puzzle, Router, Server, Settings, ShieldCheck, Smartphone, Tablet, Terminal } from "lucide-react";
import "@ui/theme.css";
import "./home.css";
import { applyTheme, ThemePicker } from "@ui/theme";
import { useOwnApps } from "./apps";
import Extension from "./Extension";
import Guide from "./Guide";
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

function Row({ href, icon, title, sub, download }: { href: string; icon: ReactNode; title: string; sub: string; download?: boolean }) {
  return (
    <a className="gitem ripple" href={href} download={download || undefined}>
      <span className="gicon">{icon}</span>
      <span className="grow"><strong>{title}</strong><span>{sub}</span></span>
      {download ? <Download size={18} className="faint" /> : <ArrowUpRight size={18} className="faint" />}
    </a>
  );
}

const PLATFORM = {
  windows: { label: "Windows", icon: <Monitor size={20} /> },
  android: { label: "Android", icon: <Smartphone size={20} /> },
};

function Home() {
  const own = useOwnApps() ?? [];
  const linux = own.filter((a) => a.platforms.linux);
  return (
    <div className="home">
      <div className="home-bar">
        <div className="brand"><div className="brand-mark"><Server size={18} /></div><div>BCC<small>Heimserver</small></div></div>
        <ThemePicker />
      </div>

      <header className="home-hero">
        <h1>Willkommen zu Hause</h1>
        <p>Alles von unserem Heimserver an einem Ort.</p>
      </header>

      <div className="svc-grid">
        <Service href={NAS_URL} icon={<FolderClosed size={24} />} tone="t-nas" title="NAS" sub="Dateien und Familienordner" />
        <Service href={`${NAS_URL}/fotos`} icon={<Images size={24} />} tone="t-photo" title="Fotos" sub="Galerie, Alben, Favoriten" />
        <Service href={`${NAS_URL}/kalender`} icon={<CalendarDays size={24} />} tone="t-cal" title="Kalender" sub="Termine und Familienkalender" />
        <Service href={VAULT_URL} icon={<KeyRound size={24} />} tone="t-vault" title="Passwörter" sub="Passwort-Manager" />
        <Service href={HA_URL} icon={<HomeIcon size={24} />} tone="t-ha" title="Smart Home" sub="Licht, Heizung, Geräte" />
        <Service href={ADMIN_URL} icon={<Settings size={24} />} tone="t-admin" title="Verwaltung" sub="Status und Einstellungen" />
      </div>

      <h2 className="home-sub">Apps und Einrichtung</h2>
      <div className="glist">
        <Row href="/bcc.apk" download icon={<Smartphone size={20} />} title="BCC-App für Android" sub="NAS, Foto-Sync, Handy-Backup" />
        <Row href="#ipad" icon={<Tablet size={20} />} title="NAS als App auf iPad und iPhone" sub="Dateien, Fotos und Kalender" />
        <Row href="/bcc-sync-setup.exe" download icon={<Monitor size={20} />} title="BCC-Sync für Windows" sub="Ordner-Sync · inkl. BCC-Zertifikat" />
        {own.flatMap((a) => (["windows", "android"] as const).filter((p) => a.platforms[p]).map((p) => (
          <Row key={`${a.id}-${p}`} href={a.platforms[p]!.url} download icon={PLATFORM[p].icon}
            title={`${a.name} für ${PLATFORM[p].label}`} sub={`Version ${a.platforms[p]!.version}`} />
        )))}
        {linux.length > 0 && <Row href="#linux" icon={<Terminal size={20} />} title="Programme für Linux" sub={`${linux.map((a) => a.name).join(", ")} · ein Befehl genügt`} />}
        {own.filter((a) => a.platforms.browser).map((a) => (
          <Row key={`${a.id}-browser`} href="#erweiterung" icon={<Puzzle size={20} />} title={`${a.name} für den Browser`} sub="Lesezeichen, Verlauf und Tabs auf PC und Handy" />
        ))}
        <Row href="/bcc-root-ca.crt" download icon={<ShieldCheck size={20} />} title="BCC-Zertifikat" sub="einmal pro Gerät installieren" />
        <Row href="#unterwegs" icon={<Router size={20} />} title="Von unterwegs auf den Server" sub="mit dem VPN deiner FRITZ!Box" />
        <Row href="#passwoerter" icon={<BookOpen size={20} />} title="Anleitung Passwort-Manager" sub="Bitwarden auf Handy, PC und iPad" />
      </div>

      <p className="home-foot faint small">Erreichbar im Heimnetz und über das FRITZ!Box-VPN.</p>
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
