/* BCC look "Schmetterling" (npm test): theme.css tokens stay readable, both dark blocks are the same. */
// @ts-expect-error -- node types are not installed; the test runs in node
import { readFileSync } from "node:fs";
import { contrast } from "./photoColor";

let failed = 0;
function ok(name: string, cond: boolean, info?: unknown) {
  if (cond) console.log("ok  ", name);
  else { failed++; console.log("FAIL", name, JSON.stringify(info)); }
}
const css: string = readFileSync("packages/ui/src/theme.css", "utf8");
function block(start: string): Record<string, string> {
  const i = css.indexOf(start);
  const body = css.slice(i + start.length, css.indexOf("}", i));
  const out: Record<string, string> = {};
  for (const m of body.matchAll(/--([\w-]+):\s*([^;]+);/g)) out[m[1]] = m[2].trim().toLowerCase();
  return out;
}
const light = block(":root {"), dark = block(':root[data-theme="dark"] {'), auto = block(":root:not([data-theme]), :root[data-theme=\"auto\"] {");
const num = (v: string) => parseInt(v.slice(1), 16);
for (const [name, t] of [["light", light], ["dark", dark]] as const) {
  for (const [fg, bg] of [["text", "bg"], ["accent-text", "accent"], ["text-2", "bg"], ["text-3", "bg"], ["accent", "bg"], ["nav-active-text", "nav-active"], ["accent-on-soft", "accent-soft"], ["warn", "bg"], ["warn", "warn-soft"]]) {
    const c = contrast(num(t[fg]), num(t[bg]));
    ok(`tokensReadable ${name} ${fg}/${bg}`, c >= 4.5, c);
  }
}
ok("accentIsViolet", light.accent === "#6231dd", light.accent);
for (const k of Object.keys(dark)) ok(`autoDarkMatchesDark ${k}`, auto[k] === dark[k], [auto[k], dark[k]]);
const nasCss: string = readFileSync("apps/nas/src/nas.css", "utf8");
ok("tileFadeOnlyForNewTiles", !/\.ptile img \{[^}]*opacity:\s*0/.test(nasCss), "plain .ptile img must stay visible (locked folder)");
if (failed) { console.log(failed, "failed"); (globalThis as unknown as { process: { exit(n: number): void } }).process.exit(1); }
