/* Emptying the trash while another device changes it (npm test). */
import { trashSteps } from "./trash";

let failed = 0;
async function t(name: string, fn: () => Promise<void>) {
  try { await fn(); console.log("ok  ", name); } catch (e) { failed++; console.log("FAIL", name, e); }
}
function eq(a: unknown, b: unknown) { if (JSON.stringify(a) !== JSON.stringify(b)) throw new Error(`${JSON.stringify(a)} != ${JSON.stringify(b)}`); }
const refusal = (status: number) => Object.assign(new Error("x"), { status });

/** `trash` = what is really in the server's trash, `seen` = what this browser believes until it syncs. */
function server(trash: string[], seen: string[], refuse = false) {
  const s = { trash: new Set(trash), seen: new Set(seen), sent: [] as number[], syncs: 0 };
  return { s, run: (ids: string[]) => trashSteps(ids, async (l) => {
    s.sent.push(l.length);
    if (refuse || l.some((i) => !s.trash.has(i))) throw refusal(409);
    l.forEach((i) => s.trash.delete(i));
  }, async () => { s.syncs++; s.seen = new Set(s.trash); }, (i) => s.seen.has(i)) };
}

await t("one was restored elsewhere: the rest still goes", async () => {
  const { s, run } = server(["b", "c"], ["a", "b", "c"]);
  await run(["a", "b", "c"]); eq([...s.trash], []); eq(s.sent, [3, 2]);
});
await t("all changed elsewhere: no second request, no error", async () => {
  const { s, run } = server([], ["a"]);
  await run(["a"]); eq(s.sent, [1]);
});
await t("parts of 1000 and one sync", async () => {
  const ids = Array.from({ length: 2500 }, (_, i) => `n${i}`); const { s, run } = server(ids, ids);
  await run(ids); eq(s.sent, [1000, 1000, 500]); eq(s.syncs, 1); eq(s.trash.size, 0);
});
await t("a real refusal is shown", async () => {
  const { run } = server(["a"], ["a"], true); let got = 0;
  try { await run(["a"]); } catch (e) { got = (e as { status: number }).status; }
  eq(got, 409);
});
if (failed) throw new Error(`${failed} failed`);
