import { useEffect, useState } from "react";

export type Platform = "android" | "windows" | "linux" | "browser" | "firefox";
/** crx, android = the package of a browser extension: for browsers on the PC, and under an ordinary name for Android.
 * kind = how a Linux program is installed (bcc-app-publish looks into the file). */
export interface AppBuild { platform: Platform; version: string; url: string; size: number; notes: string; crx?: string; android?: string; kind?: "pacman" | "pkgbuild" | "deb" | "appimage" | "archive" }
export interface OwnApp { id: string; name: string; platforms: Partial<Record<Platform, AppBuild>> }

/** Own apps published on the server (bcc-app-publish), e.g. the photo app. null = still loading */
export function useOwnApps(): OwnApp[] | null {
  const [apps, setApps] = useState<OwnApp[] | null>(null);
  useEffect(() => {
    fetch("/updates/apps.json", { cache: "no-cache" }).then((r) => (r.ok ? r.json() : { apps: [] }))
      .then((d) => setApps(Array.isArray(d.apps) ? d.apps : [])).catch(() => setApps([]));
  }, []);
  return apps;
}
