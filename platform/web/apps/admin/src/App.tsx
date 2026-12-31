import { useCallback, useEffect, useRef, useState } from "react";
import { Navigate, Route, Routes } from "react-router-dom";
import { Gauge, MonitorSmartphone, Timer, Settings as SettingsIcon, ShieldCheck, Terminal, Users as UsersIcon, Server, Rocket } from "lucide-react";
import Ssh from "./pages/Ssh";
import Devices from "./pages/Devices";
import Automations from "./pages/Automations";
import Releases from "./pages/Releases";
import { get, onUnauthorized, post } from "@ui/api";
import { FullSpinner } from "@ui/components";
import { Brand, LoginScreen, Shell } from "@ui/shell";
import Overview from "./pages/Overview";
import Users from "./pages/Users";
import Security from "./pages/Security";
import Settings from "./pages/Settings";

const IDLE_MS = 15 * 60 * 1000;

export default function App() {
  const [user, setUser] = useState<string | null | undefined>(undefined);
  const [notice, setNotice] = useState<string | null>(null);
  const lastActivity = useRef(Date.now());

  useEffect(() => {
    get<{ user: string }>("/api/admin/me", { quiet401: true })
      .then((r) => setUser(r.user))
      .catch(() => setUser(null));
    return onUnauthorized(() => {
      setUser(null);
      setNotice("Deine Sitzung ist abgelaufen. Bitte neu anmelden.");
    });
  }, []);

  const logout = useCallback(async (reason?: string) => {
    try { await post("/api/admin/logout"); } catch { /* already gone */ }
    setUser(null);
    setNotice(reason ?? null);
  }, []);

  // Client-side idle logout (the server enforces the same limit)
  useEffect(() => {
    if (!user) return;
    lastActivity.current = Date.now();
    const bump = () => { lastActivity.current = Date.now(); };
    const events = ["pointerdown", "keydown", "scroll", "touchstart"];
    events.forEach((e) => window.addEventListener(e, bump, { passive: true }));
    const t = setInterval(() => {
      if (Date.now() - lastActivity.current > IDLE_MS) logout("Du wurdest nach 15 Minuten ohne Aktivität abgemeldet.");
    }, 15000);
    return () => { events.forEach((e) => window.removeEventListener(e, bump)); clearInterval(t); };
  }, [user, logout]);

  if (user === undefined) return <FullSpinner />;
  if (user === null) {
    return (
      <LoginScreen
        icon={<Server size={24} />}
        title="BCC Verwaltung"
        subtitle="Server-Status und Einstellungen. Nur für den Administrator."
        fixedName="admin"
        notice={notice}
        onLogin={async (name, pw) => {
          const r = await post<{ user: string }>("/api/admin/login", { name, password: pw }, { quiet401: true });
          setNotice(null);
          setUser(r.user);
        }}
      />
    );
  }

  return (
    <Shell
      brand={<Brand icon={<Server size={18} />} name="BCC" sub="Verwaltung" />}
      user={user}
      accountNote="Administrator"
      onLogout={() => logout()}
      nav={[
        { to: "/", label: "Übersicht", icon: <Gauge size={18} />, end: true },
        { to: "/freigaben", label: "Freigaben", icon: <Rocket size={18} /> },
        { to: "/benutzer", label: "Benutzer", icon: <UsersIcon size={18} /> },
        { to: "/geraete", label: "Geräte", icon: <MonitorSmartphone size={18} /> },
        { to: "/automationen", label: "Automationen", icon: <Timer size={18} /> },
        { to: "/sicherheit", label: "Sicherheit", icon: <ShieldCheck size={18} /> },
        { to: "/ssh", label: "SSH", icon: <Terminal size={18} /> },
        { to: "/einstellungen", label: "Einstellungen", icon: <SettingsIcon size={18} /> },
      ]}
    >
      <Routes>
        <Route path="/" element={<Overview />} />
        <Route path="/benutzer" element={<Users />} />
        <Route path="/geraete" element={<Devices />} />
        <Route path="/ssh" element={<Ssh />} />
        <Route path="/automationen" element={<Automations />} />
        <Route path="/freigaben" element={<Releases />} />
        <Route path="/sicherheit" element={<Security />} />
        <Route path="/einstellungen" element={<Settings />} />
        <Route path="*" element={<Navigate to="/" replace />} />
      </Routes>
    </Shell>
  );
}
