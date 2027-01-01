import { checkPoolFiles, stockInfo, whoText, POOL_MAX } from "./vpnPool";

let fails = 0;
const eq = (a: unknown, b: unknown, what: string) => {
  if (JSON.stringify(a) !== JSON.stringify(b)) { fails++; console.error(`FAIL ${what}: ${JSON.stringify(a)} != ${JSON.stringify(b)}`); }
};

eq(POOL_MAX, 20, "max 20 files");
eq(checkPoolFiles([]), "Please choose at least one .conf file.", "no file");
eq(checkPoolFiles([{ name: "a.conf", size: 300 }]), null, "one ok");
eq(checkPoolFiles(Array.from({ length: 20 }, (_, i) => ({ name: `${i}.conf`, size: 300 }))), null, "20 ok");
eq(checkPoolFiles(Array.from({ length: 21 }, (_, i) => ({ name: `${i}.conf`, size: 300 }))), "At most 20 files at once.", "21 too many");
eq(checkPoolFiles([{ name: "a.conf", size: 300 }, { name: "foto.jpg", size: 4001 }]),
  "“foto.jpg” is too big, this is not a WireGuard file.", "too big named");

eq(stockInfo(0), { text: "Stock: empty", warn: true }, "empty");
eq(stockInfo(2), { text: "Stock: 2 free", warn: true }, "two warns");
eq(stockInfo(3), { text: "Stock: 3 free", warn: false }, "three ok");

eq(whoText({ user: null, pool: false }), "Stock", "stock waiting");
eq(whoText({ user: "anna", pool: true }), "→ anna", "taken from stock");
eq(whoText({ user: "anna", pool: false }), "anna", "own profile");

if (fails) { console.error(`vpnPool: ${fails} failed`); (globalThis as unknown as { process: { exit(n: number): void } }).process.exit(1); }
console.log("vpnPool: ok");
