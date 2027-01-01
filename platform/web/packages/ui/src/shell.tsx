import { Fragment, createContext, useCallback, useContext, useEffect, useLayoutEffect, useMemo, useRef, useState } from "react";
import type { CSSProperties, FormEvent, ReactNode } from "react";
import { createPortal } from "react-dom";
import { NavLink, useLocation } from "react-router-dom";
import { KeyRound, LogOut, Menu, User } from "lucide-react";
import { Alert, Button, Field, Input, usePresence } from "./components";
import { GLIDE, foldAfter, foldBefore, foldDone } from "./fold";
import { ThemePicker } from "./theme";

/** `match` overrides the default "active" rule of a link (gets the current pathname). `group` starts a new group
 *  above this entry: a heading, or just a line if it is empty (sidebar only). */
export interface NavItem { to: string; label: string; icon: ReactNode; end?: boolean; match?: (pathname: string) => boolean; group?: string }

/** Places in the frame that a page can fill itself: above and below the navigation, the middle of the top bar, the floating button. */
type Slot = "top" | "side" | "bar" | "fab";
const Slots = createContext<Partial<Record<Slot, HTMLElement | null>>>({});

/** Shows `children` in the frame instead of in the page, so a page can bring its own sidebar and top bar and keep its state in one place. */
export function InFrame({ at, children }: { at: Slot; children: ReactNode }) {
  const el = useContext(Slots)[at];
  return el ? createPortal(children, el) : null;
}

const CloseMenu = createContext<() => void>(() => {});
/** Closes the menu that slides in on small screens, for things a page puts into it (links close it by themselves). */
export const useCloseMenu = () => useContext(CloseMenu);

function NavItems({ nav, withLabelSpan }: { nav: NavItem[]; withLabelSpan?: boolean }) {
  const { pathname } = useLocation();
  return (
    <>
      {nav.map((n) => (
        <Fragment key={n.label}>
          {!withLabelSpan && n.group !== undefined && (n.group ? <div className="nav-group">{n.group}</div> : <div className="nav-line" />)}
          <NavLink to={n.to} end={n.end}
            className={({ isActive }) => ((n.match ? n.match(pathname) : isActive) ? "active" : "")}>
            {withLabelSpan ? <><span className="ind">{n.icon}</span><span>{n.label}</span></> : <>{n.icon}{n.label}</>}
          </NavLink>
        </Fragment>
      ))}
    </>
  );
}

/** Switch between the areas of a site (e.g. Files, Photos, Calendar); the light pill glides to the chosen one. */
function AreaSwitch({ areas }: { areas: NavItem[] }) {
  const { pathname } = useLocation();
  const at = areas.findIndex((a) => a.match?.(pathname));
  return (
    <nav className="areas" aria-label="Areas" style={{ "--n": areas.length, "--i": Math.max(0, at) } as CSSProperties}>
      {areas.map((a, i) => (
        <NavLink key={a.label} to={a.to} className={() => (i === at ? "active" : "")} aria-current={i === at ? "page" : undefined}>{a.icon}<span>{a.label}</span></NavLink>
      ))}
    </nav>
  );
}

/** `look` = own logo colours of an area (e.g. "fotos", see .brand-fotos). */
export function Brand({ icon, name, sub, look }: { icon: ReactNode; name: string; sub?: string; look?: string }) {
  return (
    <div className={`brand ${look ? `brand-${look}` : ""}`}>
      <div className="brand-mark">{icon}</div>
      <div>
        {name}
        {sub && <small>{sub}</small>}
      </div>
    </div>
  );
}

/** Google-like avatar colours; every account always gets the same one. */
const AVATAR_COLORS = ["#1a73e8", "#d93025", "#188038", "#e8710a", "#9334e6", "#007b83", "#c5221f", "#b06000", "#1967d2", "#a142f4"];
export function avatarColor(name: string): string {
  let h = 0;
  for (const c of name.toLowerCase()) h = (h * 31 + c.charCodeAt(0)) >>> 0;
  return AVATAR_COLORS[h % AVATAR_COLORS.length];
}

/** Round avatar with the first letter of the account. */
export const Avatar = ({ name }: { name: string }) => (
  <span className="avatar-sm" aria-hidden="true" style={{ "--av": avatarColor(name) } as CSSProperties}>{name.slice(0, 1)}</span>
);

/** Signed-in account, always visible top right (also on phones), with appearance + logout. */
export interface AccountItem { label: string; icon: ReactNode; onClick: () => void }

function Account({ user, note, onLogout, items = [] }: { user: string; note?: string; onLogout: () => void; items?: AccountItem[] }) {
  const [open, setOpen] = useState(false);
  const ref = useRef<HTMLDivElement>(null);
  const menu = usePresence(open, 150);
  useEffect(() => {
    if (!open) return;
    const close = (e: MouseEvent) => { if (!ref.current?.contains(e.target as Node)) setOpen(false); };
    const esc = (e: KeyboardEvent) => { if (e.key === "Escape") setOpen(false); };
    document.addEventListener("mousedown", close);
    document.addEventListener("keydown", esc);
    return () => { document.removeEventListener("mousedown", close); document.removeEventListener("keydown", esc); };
  }, [open]);
  return (
    <div className="account" ref={ref}>
      <button className="account-btn" onClick={() => setOpen((o) => !o)} aria-expanded={open} title={`Signed in as ${user}`}>
        <Avatar name={user} />
      </button>
      {menu.mounted && (
        <div className={`account-menu ${menu.closing ? "closing" : ""}`} role="menu">
          <div className="am-card am-user">
            <Avatar name={user} />
            <div className="am-hello">Hello, {user}!</div>
            {note && <div className="faint small">{note}</div>}
          </div>
          <div className="am-card am-theme">
            <div className="section-label">Appearance</div>
            <ThemePicker labels />
          </div>
          {items.map((it) => (
            <button key={it.label} className="am-card am-row" role="menuitem" onClick={() => { setOpen(false); it.onClick(); }}>{it.icon}{it.label}</button>
          ))}
          <button className="am-card am-row" onClick={onLogout} role="menuitem"><LogOut size={18} />Sign out</button>
          <a className="faint small" style={{ textAlign: "center" }} href="/licenses.txt" target="_blank" rel="noreferrer" role="menuitem">Licences and source code</a>
        </div>
      )}
    </div>
  );
}

const FOLD = "bcc-seitenleiste";

export function Shell({ brand, nav, areas, area, user, accountNote, accountItems, onLogout, sidebarTop, sidebarExtra, header, fab, panel, children }: {
  brand: ReactNode; nav: NavItem[]; user: string; accountNote?: string; accountItems?: AccountItem[]; onLogout: () => void;
  /** a site with several areas: switch in the sidebar, floating bar on phones; `nav` is then the navigation inside the current area.
   *  Also lets the menu button fold the sidebar away on big screens. */
  areas?: NavItem[];
  /** name of the current area (class `area-…` on the frame); a new area fades in, moving inside one does not */
  area?: string;
  /** above the navigation (e.g. the "New" button) */
  sidebarTop?: ReactNode;
  /** bottom of the sidebar (e.g. storage) */
  sidebarExtra?: ReactNode;
  /** middle of the top bar (e.g. search); on phones it wraps into its own row */
  header?: ReactNode;
  /** floating action button, phones only */
  fab?: ReactNode;
  /** content on a white panel (drive look) */
  panel?: boolean;
  children: ReactNode;
}) {
  const [drawer, setDrawer] = useState(false);
  const [scrolled, setScrolled] = useState(false);
  const scrim = usePresence(drawer, 300);
  const { pathname } = useLocation();
  const bottomNav = areas ?? (nav.length <= 5 ? nav : null);
  const bottom = !!bottomNav;
  const [folded, setFolded] = useState(() => { try { return !!areas && localStorage.getItem(FOLD) === "zu"; } catch { return false; } });
  const [slots, setSlots] = useState<Partial<Record<Slot, HTMLElement | null>>>({});
  const slot = useMemo(() => {
    const at = (name: Slot) => (el: HTMLElement | null) => setSlots((s) => (s[name] === el ? s : { ...s, [name]: el }));
    return { top: at("top"), side: at("side"), bar: at("bar"), fab: at("fab") };
  }, []);
  const frame = useRef<HTMLDivElement>(null), wide = useRef<number | null>(null), glides = useRef<Animation[]>([]);
  /** how wide the sidebar is right now, also half way */
  const sideWidth = () => frame.current!.querySelector(":scope > .content")!.getBoundingClientRect().left;
  const menu = () => {
    if (!areas || window.matchMedia("(max-width: 860px)").matches) { setDrawer((d) => !d); return; }
    if (!window.matchMedia("(prefers-reduced-motion: reduce)").matches) { wide.current = sideWidth(); foldBefore(); }
    setFolded((f) => { try { localStorage.setItem(FOLD, f ? "auf" : "zu"); } catch { /* private mode */ } return !f; });
  };
  useLayoutEffect(() => {
    const el = frame.current, from = wide.current;
    wide.current = null;
    if (!el || from === null) return;
    glides.current.forEach((a) => a.cancel());              // half way back: now the final layout is really there
    const to = sideWidth(), main = el.querySelector<HTMLElement>(":scope > .content > .main")!, pad = parseFloat(getComputedStyle(main).paddingLeft);
    foldAfter();
    const run = (at: string, how: Keyframe[]) => el.querySelector(at)!.animate(how, GLIDE);
    glides.current = [
      el.animate([{ gridTemplateColumns: `${from}px minmax(0, 1fr)` }, { gridTemplateColumns: `${to}px minmax(0, 1fr)` }], GLIDE),
      // the top bar stays where it is, over the whole width
      run(":scope > .content > .appbar", [{ marginLeft: `${-from}px` }, { marginLeft: `${-to}px` }]),
      main.animate([{ paddingLeft: `${pad + (folded ? -12 : 12)}px` }, { paddingLeft: `${pad}px` }], GLIDE),
      run(":scope > .sidebar", [{ visibility: "visible" }, { visibility: "visible" }]),
    ];
    el.setAttribute("data-folding", "");
    // not by the clock: on a slow page the first frame can take a while
    glides.current[0].finished.then(() => { el.removeAttribute("data-folding"); foldDone(); }, () => { /* turned round half way */ });
  }, [folded]);
  const closeMenu = useCallback(() => setDrawer(false), []);
  useEffect(closeMenu, [pathname]);
  useEffect(() => {
    document.body.classList.toggle("has-bottom", bottom);
    return () => document.body.classList.remove("has-bottom");
  }, [bottom]);
  // the top bar gets a tinted background once the page scrolls under it (like Material top app bars)
  useEffect(() => {
    const on = () => setScrolled(window.scrollY > 4);
    on();
    window.addEventListener("scroll", on, { passive: true });
    return () => window.removeEventListener("scroll", on);
  }, []);
  // switching to another section fades the new page in; moving inside a section (e.g. folders) does not
  const section = nav.findIndex((n) => (n.match ? n.match(pathname)
    : n.end ? pathname === n.to : pathname === n.to || pathname.startsWith(n.to.replace(/\/$/, "") + "/")));
  const page = <div className="page" key={area ?? (section >= 0 ? section : pathname)}>{children}</div>;
  const menuButton = <Button variant="ghost" className="menu-btn" icon={<Menu size={22} />} onClick={menu} aria-label="Menu" title={areas ? "Show or hide the sidebar" : undefined} />;
  return (
    <CloseMenu.Provider value={closeMenu}><Slots.Provider value={slots}>
    <div ref={frame} className={["shell", bottom && "has-bottom", areas && "has-areas", areas && folded && "folded", area && `area-${area}`].filter(Boolean).join(" ")}>
      <aside className={`sidebar ${drawer ? "open" : ""}`}>
        {areas ? <div className="side-head">{menuButton}{brand}</div> : brand}
        {areas && <AreaSwitch areas={areas} />}
        {sidebarTop ? <div className="sidebar-top">{sidebarTop}</div> : areas && <div className="sidebar-top" ref={slot.top} />}
        {nav.length > 0 && <nav className="nav"><NavItems nav={nav} /></nav>}
        {areas && <div className="sidebar-page" ref={slot.side} />}
        {sidebarExtra && <div className="sidebar-foot">{sidebarExtra}</div>}
      </aside>
      {scrim.mounted && <div className={`scrim ${scrim.closing ? "closing" : ""}`} onClick={closeMenu} />}
      <div className="content">
        <header className={`appbar ${scrolled ? "scrolled" : ""}`}>
          {menuButton}
          {brand}
          {header || !areas ? <div className="appbar-center" key="header">{header}</div> : <div className="appbar-center" key="slot" ref={slot.bar} />}
          <Account user={user} note={accountNote} onLogout={onLogout} items={accountItems} />
        </header>
        <main className={panel ? "main has-panel" : "main"}>{panel ? <div className="main-panel">{page}</div> : page}</main>
      </div>
      {bottomNav && <nav className={`bottom-nav ${areas ? "pill" : ""}`}><NavItems nav={bottomNav} withLabelSpan /></nav>}
      {fab ?? (areas && <div ref={slot.fab} />)}
    </div>
    </Slots.Provider></CloseMenu.Provider>
  );
}

export function PageHead({ title, sub, actions }: { title: ReactNode; sub?: ReactNode; actions?: ReactNode }) {
  return (
    <div className="page-head">
      <div style={{ minWidth: 0 }}>
        <h1>{title}</h1>
        {sub && <p>{sub}</p>}
      </div>
      {actions && <div className="row" style={{ flexWrap: "wrap" }}>{actions}</div>}
    </div>
  );
}

export function LoginScreen({ icon, title, subtitle, fixedName, notice, onLogin }: {
  icon: ReactNode; title: string; subtitle: string; fixedName?: string; notice?: string | null;
  onLogin: (name: string, password: string) => Promise<void>;
}) {
  const [name, setName] = useState(fixedName ?? "");
  const [pw, setPw] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const submit = async (e: FormEvent) => {
    e.preventDefault();
    setBusy(true);
    setError(null);
    try {
      await onLogin(name.trim().toLowerCase(), pw);
    } catch (err) {
      setError((err as Error).message);
      setPw("");
    } finally {
      setBusy(false);
    }
  };

  return (
    <div className="login-bg">
      <div className="login-card">
        <div className="login-intro">
          <div className="brand-mark">{icon}</div>
          <h1>{title}</h1>
          <p>{subtitle}</p>
        </div>
        <div className="login-form">
        <form onSubmit={submit}>
          {notice && !error && <Alert tone="info">{notice}</Alert>}
          {error && <Alert>{error}</Alert>}
          {!fixedName && (
            <Field label="User name">
              {(id) => (
                <Input id={id} icon={<User size={16} />} value={name} onChange={(e) => setName(e.target.value)}
                  autoComplete="username" autoCapitalize="none" autoCorrect="off" spellCheck={false} required autoFocus />
              )}
            </Field>
          )}
          <Field label={fixedName ? "Admin password" : "PIN or password"}>
            {(id) => (
              <Input id={id} type="password" icon={<KeyRound size={16} />} value={pw} onChange={(e) => setPw(e.target.value)}
                autoComplete="current-password" required autoFocus={!!fixedName} />
            )}
          </Field>
          <div className="login-actions"><Button variant="primary" type="submit" loading={busy}>Sign in</Button></div>
        </form>
        </div>
        <div className="login-foot"><ThemePicker labels /></div>
      </div>
    </div>
  );
}
