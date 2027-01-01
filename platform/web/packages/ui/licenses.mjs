/** The licence texts of everything inside the websites and the extension: most licences want them to come along. */
import { readFileSync, readdirSync, statSync } from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

const web = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "../..");
const read = (...p) => readFileSync(path.join(web, ...p), "utf8").trim();

export function licenses() {
  const own = readdirSync(path.join(web, "licenses")).sort().map((f) => read("licenses", f)).join(`\n\n${"=".repeat(100)}\n`);
  const texts = new Map();
  for (const [dir, p] of Object.entries(JSON.parse(read("package-lock.json")).packages)) {
    if (!dir.startsWith("node_modules/") || p.dev || p.devOptional || dir.includes("/@types/")) continue;
    const name = dir.slice(dir.lastIndexOf("node_modules/") + 13);
    const files = readdirSync(path.join(web, dir), { recursive: true }).filter((f) => !f.includes("node_modules") && /^(licen[cs]e|copying|notice)/i.test(path.basename(f)) && statSync(path.join(web, dir, f)).isFile());
    if (!files.length && !own.includes(name)) throw new Error(`${name} brings no licence text along: please add it in licenses/`);
    for (const f of files) { const t = read(dir, f); texts.set(t, [...(texts.get(t) ?? []), `${name} ${p.version} (${p.license})`]); }
  }
  return ["BCC Server, AGPL-3.0. Source code: https://github.com/aribuc/BCC-Server\nIt contains these parts of other people:\n", own,
    ...[...texts].map(([t, names]) => `${[...new Set(names)].join("\n")}\n\n${t}`)].join(`\n\n${"=".repeat(100)}\n`) + "\n";
}
