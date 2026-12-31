import { defineConfig } from "vite";
import react from "@vitejs/plugin-react";
import { fileURLToPath } from "node:url";
import path from "node:path";

const uiSrc = path.dirname(fileURLToPath(import.meta.url)) + "/src";

/** Shared Vite config: each app is built into dist/<app>. */
export function appConfig(app: string) {
  const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "../../apps", app);
  return defineConfig({
    root,
    base: "/",
    plugins: [react()],
    resolve: { alias: { "@ui": uiSrc } },
    worker: { format: "es" },
    build: {
      outDir: path.resolve(root, "../../dist", app),
      emptyOutDir: true,
      chunkSizeWarningLimit: 900,
    },
  });
}
