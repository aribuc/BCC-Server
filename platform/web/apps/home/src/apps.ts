import { useEffect, useState } from "react";

export type Platform = "android" | "windows" | "linux" | "browser" | "firefox";
/** crx, android = the package of a browser extension: for browsers on the PC, and under an ordinary name for Android.
 * kind = how a Linux program is installed (bcc-app-publish looks into the file). */
export interface AppBuild { platform: Platform; version: string; url: string; size: number; notes: string; crx?: string; android?: string; kind?: "pacman" | "pkgbuild" | "deb" | "appimage" | "archive" }
export interface OwnApp { id: string; name: string; platforms: Partial<Record<Platform, AppBuild>> }

const json = (url: string) => fetch(url, { cache: "no-cache" }).then((r) => (r.ok ? r.json() : null)).catch(() => null);

/** Everything this server hands out: the BCC app and BCC-Sync (they have files of their own) and what bcc-app-publish added. null = still loading */
export function useOwnApps(): OwnApp[] | null {
  const [apps, setApps] = useState<OwnApp[] | null>(null);
  useEffect(() => {
    void Promise.all([json("/updates/android.json"), json("/updates/windows.json"), json("/updates/apps.json")]).then(([bcc, sync, own]) => {
      const one = (id: string, name: string, platform: Platform, version: string, url: string): OwnApp =>
        ({ id, name, platforms: { [platform]: { platform, version, url, size: 0, notes: "" } } });
      setApps([
        ...(bcc ? [one("bcc", "BCC", "android", bcc.versionName, "/bcc.apk")] : []),
        ...(sync ? [one("bcc-sync", "BCC-Sync", "windows", sync.version, "/bcc-sync-setup.exe")] : []),
        ...(Array.isArray(own?.apps) ? own.apps : []),
      ]);
    });
  }, []);
  return apps;
}

/** Is this part of the server switched on? A server that does not say so yet (before its next update) has all of them. */
export function useFeature(): (name: string) => boolean {
  const [on, setOn] = useState<string[] | null | undefined>(undefined);
  useEffect(() => { void json("/updates/server.json").then((d) => setOn(Array.isArray(d?.features) ? d.features : null)); }, []);
  return (name) => on === null || !!on?.includes(name);
}
