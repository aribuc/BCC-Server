/* KI model checksum (npm test, Node). */
import { checkSha, modelList } from "./models";

let failed = 0;
async function t(name: string, fn: () => Promise<void>) {
  try { await fn(); console.log("ok  ", name); } catch (e) { failed++; console.log("FAIL", name, e); }
}
const abc = new TextEncoder().encode("abc");
const ABC_SHA = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad";

await t("checkShaOk", async () => { if (!(await checkSha(abc, ABC_SHA)) || !(await checkSha(abc, ABC_SHA.toUpperCase()))) throw new Error("no"); });
await t("checkShaBad", async () => { if (await checkSha(abc, "0".repeat(64))) throw new Error("no"); });

const NOT_THERE = "KI-Modelle sind auf dem NAS noch nicht da.";
async function msg(p: Promise<unknown>) { try { await p; return "no error"; } catch (e) { return (e as Error).message; } }
await t("modelListHtmlFallback", async () => {
  // a host without the /updates route answers with the website (200, text/html)
  const m = await msg(modelList(new Response("<!doctype html><html></html>", { headers: { "content-type": "text/html" } })));
  if (m !== NOT_THERE) throw new Error(m);
});
await t("modelListMissing", async () => {
  const m = await msg(modelList(new Response("x", { status: 404 })));
  if (m !== NOT_THERE) throw new Error(m);
});
await t("modelListOk", async () => {
  const l = await modelList(new Response('{"migan":{"file":"migan-1.onnx","sha256":"a","size":1}}', { headers: { "content-type": "application/json" } }));
  if (l.migan?.file !== "migan-1.onnx") throw new Error("no");
});

if (failed) { console.log(failed + " failed"); (globalThis as unknown as { process: { exit(n: number): void } }).process.exit(1); }
