import { checkPoolFiles, stockInfo, whoText, POOL_MAX } from "./vpnPool";

let fails = 0;
const eq = (a: unknown, b: unknown, what: string) => {
  if (JSON.stringify(a) !== JSON.stringify(b)) { fails++; console.error(`FAIL ${what}: ${JSON.stringify(a)} != ${JSON.stringify(b)}`); }
};

eq(POOL_MAX, 20, "max 20 files");
eq(checkPoolFiles([]), "Bitte mindestens eine .conf-Datei wählen.", "no file");
eq(checkPoolFiles([{ name: "a.conf", size: 300 }]), null, "one ok");
eq(checkPoolFiles(Array.from({ length: 20 }, (_, i) => ({ name: `${i}.conf`, size: 300 }))), null, "20 ok");
eq(checkPoolFiles(Array.from({ length: 21 }, (_, i) => ({ name: `${i}.conf`, size: 300 }))), "Höchstens 20 Dateien auf einmal.", "21 too many");
eq(checkPoolFiles([{ name: "a.conf", size: 300 }, { name: "foto.jpg", size: 4001 }]),
  "„foto.jpg“ ist zu groß – das ist keine WireGuard-Datei.", "too big named");

eq(stockInfo(0), { text: "Vorrat: leer", warn: true }, "empty");
eq(stockInfo(2), { text: "Vorrat: 2 frei", warn: true }, "two warns");
eq(stockInfo(3), { text: "Vorrat: 3 frei", warn: false }, "three ok");

eq(whoText({ user: null, pool: false }), "Vorrat", "stock waiting");
eq(whoText({ user: "anna", pool: true }), "→ anna", "taken from stock");
eq(whoText({ user: "anna", pool: false }), "anna", "own profile");

if (fails) { console.error(`vpnPool: ${fails} failed`); (globalThis as unknown as { process: { exit(n: number): void } }).process.exit(1); }
console.log("vpnPool: ok");
