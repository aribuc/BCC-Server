import { useEffect, useState } from "react";
import { Monitor, Moon, Sun } from "lucide-react";

export type Theme = "auto" | "light" | "dark";
const THEMES: Theme[] = ["auto", "light", "dark"];
const COOKIE = "bcc_theme";

/** The choice is stored in a cookie for the parent domain, so it applies to every BCC site at once. */
function sharedDomain(): string | null {
  const h = location.hostname;
  return h === "bcc.home.arpa" || h.endsWith(".bcc.home.arpa") ? "bcc.home.arpa" : null;
}

/** Unknown or retired values (e.g. the old "pride" theme) fall back to "auto". */
export function readTheme(): Theme {
  const m = document.cookie.match(/(?:^|;\s*)bcc_theme=([a-z]+)/);
  const v = m?.[1] as Theme | undefined;
  return v && THEMES.includes(v) ? v : "auto";
}

export function applyTheme(t: Theme = readTheme()): void {
  document.documentElement.setAttribute("data-theme", t);
  const meta = document.querySelector('meta[name="theme-color"]');
  const dark = t === "dark" || (t === "auto" && matchMedia("(prefers-color-scheme: dark)").matches);
  meta?.setAttribute("content", dark ? "#16131e" : "#f8f7fd");
}

export function saveTheme(t: Theme): void {
  const d = sharedDomain();
  document.cookie = `${COOKIE}=${t}; path=/; max-age=31536000; SameSite=Lax${d ? `; domain=${d}` : ""}; Secure`;
  applyTheme(t);
}

const LABEL: Record<Theme, string> = { auto: "Auto", light: "Hell", dark: "Dunkel" };
const TITLE: Record<Theme, string> = { auto: "Automatisch (wie das Gerät)", light: "Hell", dark: "Dunkel" };

export function ThemePicker({ labels = false }: { labels?: boolean }) {
  const [t, setT] = useState<Theme>(readTheme);
  useEffect(() => {
    // pick up changes made on another BCC site when the tab gets focus again
    const sync = () => { const now = readTheme(); setT(now); applyTheme(now); };
    window.addEventListener("focus", sync);
    return () => window.removeEventListener("focus", sync);
  }, []);
  const choose = (n: Theme) => { setT(n); saveTheme(n); };
  return (
    <div className="theme-pick" role="radiogroup" aria-label="Darstellung">
      {THEMES.map((n) => (
        <button key={n} type="button" role="radio" aria-checked={t === n} className={t === n ? "on" : ""} title={TITLE[n]} aria-label={TITLE[n]} onClick={() => choose(n)}>
          {n === "auto" ? <Monitor size={15} /> : n === "light" ? <Sun size={15} /> : <Moon size={15} />}
          {labels && LABEL[n]}
        </button>
      ))}
    </div>
  );
}
