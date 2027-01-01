/* The three areas of the NAS site (Dateien, Fotos, Kalender): logos, tab title and the switch between them. */
import { useEffect, useRef } from "react";
import { useLocation } from "react-router-dom";
import { CalendarDays, FolderClosed, Images } from "lucide-react";
import { Brand } from "@ui/shell";
import type { NavItem } from "@ui/shell";
import { isApp } from "@ui/app";

export type Area = "dateien" | "fotos" | "kalender";
export const areaOf = (pathname: string): Area =>
  /^\/fotos(\/|$)/.test(pathname) ? "fotos" : /^\/kalender(\/|$)/.test(pathname) ? "kalender" : "dateien";

/** Butterfly of the Gallerie: the same shapes as in the app icon, kept as text so it also works as the tab icon. */
const WING = `<path fill="url(#bf1)" d="M1.500,1 C2,-14 10,-27 24,-26 C33,-25 32,-9 25,-3 C19,2 9,3 1.500,1Z"/>
<path fill="#7A1FFF" d="M4,-1 C10,-9 14,-9 18,-13 C21,-10 25,-10 28.500,-9 C27.500,-6 26.500,-4.300 25,-3 C19,2 9,3 4,1.500Z"/><circle cx="21" cy="-19" r="3.400" fill="#FFF3B0"/>
<path fill="url(#bf2)" d="M1.500,3 C10,2 21,4 23,12 C25,21 17,28 11,26 C5,24 1.500,14 1.500,3Z"/>
<path fill="#0B63E5" d="M4.500,14 C9,10 13,17 23.300,14 C24,22 16.500,27.800 11,26 C8,25 5.500,20 4.500,14Z"/><circle cx="14" cy="8.500" r="2.300" fill="#fff"/>`;
const BUTTERFLY = `<defs><linearGradient id="bf1" gradientUnits="userSpaceOnUse" x1="30" y1="-26" x2="5" y2="2"><stop stop-color="#FF4FA0"/><stop offset="1" stop-color="#FFB23E"/></linearGradient>
<linearGradient id="bf2" gradientUnits="userSpaceOnUse" x1="12" y1="3" x2="14" y2="27"><stop stop-color="#3BF0D0"/><stop offset="1" stop-color="#1FA2FF"/></linearGradient></defs>
<g>${WING}</g><g transform="scale(-1,1)">${WING}</g><path d="M0,-8 C-1,-16 -5,-20 -9,-21 M0,-8 C1,-16 5,-20 9,-21" fill="none" stroke="#fff" stroke-width="1.600" stroke-linecap="round"/>
<rect x="-2.200" y="-10" width="4.400" height="31" rx="2.200" fill="#fff"/>`;

const Butterfly = ({ size }: { size: number }) => (
  <svg width={size} height={size} viewBox="-34 -34 68 68" aria-hidden="true" dangerouslySetInnerHTML={{ __html: BUTTERFLY }} />
);

/** Logo top left: folder, butterfly, or today's day number for the calendar. */
export function AreaBrand({ area }: { area: Area }) {
  if (area === "fotos") return <Brand look="fotos" icon={<Butterfly size={29} />} name="BCC" sub="Photos" />;
  if (area === "kalender") return <Brand look="kalender" icon={<strong>{new Date().getDate()}</strong>} name="BCC" sub="Calendar" />;
  return <Brand icon={<FolderClosed size={18} />} name="BCC" sub="NAS" />;
}

const svg = (inner: string) => `data:image/svg+xml,${encodeURIComponent(`<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 32 32">${inner}</svg>`)}`;
const tabIcon = (area: Area) => area === "fotos"
  ? svg(`<rect width="32" height="32" rx="8" fill="#3a1590"/><g transform="translate(16 16.300) scale(.44)">${BUTTERFLY}</g>`)
  : area === "kalender"
    ? svg(`<rect width="32" height="32" rx="8" fill="#d81b72"/><text x="16" y="22" text-anchor="middle" font-family="system-ui,sans-serif" font-size="17" font-weight="700" fill="#fff">${new Date().getDate()}</text>`)
    : null;

/** Title and icon of the browser tab for the current area. */
export function useAreaTab(area: Area) {
  const files = useRef<string | null>(null);
  useEffect(() => {
    document.title = { dateien: "BCC NAS", fotos: "BCC Photos", kalender: "BCC Calendar" }[area];
    const link = document.querySelector<HTMLLinkElement>('link[rel="icon"]');
    if (!link) return;
    files.current ??= link.href;
    link.href = tabIcon(area) ?? files.current;
  }, [area]);
}

const START: Record<Area, string> = { dateien: "/files", fotos: "/fotos", kalender: "/kalender" };

/** iPadOS closes an app in the background to free memory; it then starts at "/" again and goes on in the area used last. */
const LAST = "bcc-bereich";
export function startPage(): string {
  try { return (isApp() && START[localStorage.getItem(LAST) as Area]) || START.dateien; } catch { return START.dateien; }
}
export function useRememberArea(area: Area, on: boolean) {
  useEffect(() => { if (on && isApp()) try { localStorage.setItem(LAST, area); } catch { /* private mode */ } }, [area, on]);
}

/** Another area opens where you last were in it; the current one jumps back to its start. */
export function useAreas(area: Area): NavItem[] {
  const { pathname, search } = useLocation();
  const last = useRef<Record<Area, string>>({ ...START });
  last.current[area] = pathname + search;
  const item = (a: Area, label: string, icon: JSX.Element): NavItem =>
    ({ to: a === area ? START[a] : last.current[a], label, icon, match: (p) => areaOf(p) === a });
  return [
    item("dateien", "Files", <FolderClosed size={20} />),
    item("fotos", "Photos", <Images size={20} />),
    item("kalender", "Calendar", <CalendarDays size={20} />),
  ];
}
