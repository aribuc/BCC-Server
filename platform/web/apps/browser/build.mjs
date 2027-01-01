/**
 * Builds the extension for both browser families: dist/browser/{chromium,firefox}/ and one zip each.
 *   npm run build:browser                      (BCC_SERVER=https://... fills in the address of the NAS on the sign-in page)
 */
import { execFileSync } from "node:child_process";
import { mkdirSync, rmSync, writeFileSync } from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { build } from "esbuild";
import { licenses } from "../../packages/ui/licenses.mjs";

const here = path.dirname(fileURLToPath(import.meta.url));
const src = path.join(here, "src");
const out = path.resolve(here, "../../dist/browser");
const VERSION = "1.2.1";
const NAME = "BCC Browser-Sync";
const SIZES = [16, 32, 48, 128];
// Where a browser looks for new versions. For Chromium the publishing tool on the server adds it (with the key of the
// extension); a file for Firefox is signed by Mozilla and must bring it along.
const start = process.env.BCC_SERVER ? `https://${new URL(process.env.BCC_SERVER).hostname}` : "";

const icons = Object.fromEntries(SIZES.map((n) => [n, `icon${n}.png`]));
const manifest = {
  manifest_version: 3,
  name: NAME,
  version: VERSION,
  description: "Keeps bookmarks, history and open tabs the same in all your browsers, encrypted, over your own BCC server.",
  icons,
  // One more permission here = after the update every browser switches the extension off until the person agrees.
  permissions: ["bookmarks", "history", "tabs", "storage", "unlimitedStorage", "alarms"],
  // only the address of the NAS the person types in; the browser asks before
  optional_host_permissions: ["https://*/*"],
  action: { default_popup: "popup.html", default_title: NAME, default_icon: icons },
  options_ui: { page: "page.html", open_in_tab: true },
};
const html = (js) => `<!doctype html>
<html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width"><title>${NAME}</title><link rel="stylesheet" href="${js}.css"></head>
<body><div id="root"></div><script src="${js}.js"></script></body></html>
`;

rmSync(out, { recursive: true, force: true });
for (const target of ["chromium", "firefox"]) {
  const dir = path.join(out, target), ff = target === "firefox";
  mkdirSync(dir, { recursive: true });
  await build({
    entryPoints: ["background.ts", "popup.tsx", "page.tsx"].map((f) => path.join(src, f)),
    outdir: dir, bundle: true, minify: true, format: "iife", target: ff ? "firefox140" : "chrome120", jsx: "automatic", charset: "utf8",
    alias: { "@ui/api": path.join(src, "api.ts"), "@ui/components": path.resolve(here, "../../packages/ui/src/components.tsx") },
    loader: { ".woff2": "file" }, assetNames: "[name]",
    define: { FIREFOX: String(ff), SERVER: JSON.stringify(process.env.BCC_SERVER ?? ""), "process.env.NODE_ENV": '"production"' },
    legalComments: "none", logLevel: "warning",
  });
  writeFileSync(path.join(dir, "licenses.txt"), licenses());
  for (const js of ["popup", "page"]) writeFileSync(path.join(dir, `${js}.html`), html(js));
  for (const n of SIZES) execFileSync("rsvg-convert", ["-w", String(n), "-h", String(n), "-o", path.join(dir, `icon${n}.png`), path.join(here, "icon.svg")]);
  writeFileSync(path.join(dir, "manifest.json"), JSON.stringify(ff
    ? { ...manifest, background: { scripts: ["background.js"] },
        browser_specific_settings: { gecko: { id: "browser-sync@bcc.home.arpa", strict_min_version: "140.0",
          ...(start ? { update_url: `${start}/updates/browser/browser-sync-firefox.json` } : {}), data_collection_permissions: { required: ["bookmarksInfo", "browsingActivity", "authenticationInfo"] } } } }
    : { ...manifest, minimum_chrome_version: "120", background: { service_worker: "background.js" } }, null, 2) + "\n");
  // the same files always give the same archive
  execFileSync("python3", ["-c", `
import os, sys, zipfile
d, z, folder = sys.argv[1:]
with zipfile.ZipFile(z, "w", zipfile.ZIP_DEFLATED) as a:
    for f in sorted(os.listdir(d)):
        i = zipfile.ZipInfo(folder + f, (2020, 1, 1, 0, 0, 0)); i.compress_type = zipfile.ZIP_DEFLATED; i.external_attr = 0o644 << 16
        a.writestr(i, open(os.path.join(d, f), "rb").read())
`, dir, path.join(out, `BCC-Browser-Sync-${VERSION}-${target}.zip`), ff ? "" : "BCC-Browser-Sync/"]);        // Chromium: unpacked by hand, Firefox: for signing by Mozilla
}
console.log(`dist/browser: ${NAME} ${VERSION}`);
