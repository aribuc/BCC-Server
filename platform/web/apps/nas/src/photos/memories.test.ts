/* Memories (Rückblicke): every case of memories-vectors.json (the Gallerie app's MemoriesTest reads the same file). */
import vectors from "./memories-vectors.json";
import { memories, type MemPhoto, type Memory } from "./memories";

let failed = 0;
for (const v of vectors as { name: string; today: string; photos: MemPhoto[]; expect: Memory[] }[]) {
  const got = JSON.stringify(memories(v.photos, v.today)), want = JSON.stringify(v.expect);
  if (got === want) console.log("ok  ", v.name);
  else { failed++; console.log("FAIL", v.name, "\n  got ", got, "\n  want", want); }
}
if (failed) { console.log(`${failed} memories test(s) failed`); (globalThis as unknown as { process: { exit(n: number): void } }).process.exit(1); }
console.log("memories: all ok");
