import { defineConfig } from "vite";
import react from "@vitejs/plugin-react";
import { fileURLToPath } from "node:url";
import path from "node:path";
import { licenses } from "./licenses.mjs";

const uiSrc = path.dirname(fileURLToPath(import.meta.url)) + "/src";

/** Shared Vite config: each app is built into dist/<app>. */
export function appConfig(app: string) {
  const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "../../apps", app);
  return defineConfig({
    root,
    base: "/",
    plugins: [react(), { name: "licenses", generateBundle() { this.emitFile({ type: "asset", fileName: "licenses.txt", source: licenses() }); } }],
    resolve: { alias: { "@ui": uiSrc } },
    worker: { format: "es" },
    build: {
      outDir: path.resolve(root, "../../dist", app),
      emptyOutDir: true,
      chunkSizeWarningLimit: 900,
    },
  });
}
