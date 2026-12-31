/* Drawing the markup ops on a 2D canvas (npm test, Node, with a recording fake context). */
import { drawMarkup, hitText } from "./markup";
import type { MarkOp } from "./recipe";

let failed = 0;
function t(name: string, fn: () => void) {
  try { fn(); console.log("ok  ", name); } catch (e) { failed++; console.log("FAIL", name, e); }
}
function eq(a: unknown, b: unknown, what = "") {
  const sa = JSON.stringify(a), sb = JSON.stringify(b);
  if (sa !== sb) throw new Error(`${what}: ${sa} != ${sb}`);
}

/** records calls and the style at the time of each stroke / fillText */
function fake() {
  const log: string[] = [];
  const st: Record<string, unknown> = { globalAlpha: 1, lineCap: "butt", lineJoin: "miter", lineWidth: 1, strokeStyle: "#000", fillStyle: "#000", font: "", textAlign: "start", textBaseline: "alphabetic" };
  const stack: Record<string, unknown>[] = [];
  const ctx = {
    save: () => stack.push({ ...st }), restore: () => Object.assign(st, stack.pop()),
    beginPath: () => log.push("begin"),
    moveTo: (x: number, y: number) => log.push(`move ${x},${y}`),
    lineTo: (x: number, y: number) => log.push(`line ${x},${y}`),
    stroke: () => log.push(`stroke ${st.strokeStyle} a${st.globalAlpha} w${st.lineWidth} ${st.lineCap}/${st.lineJoin}`),
    fillText: (s: string, x: number, y: number) => log.push(`text ${s} ${x},${y} ${st.fillStyle} ${st.font} ${st.textAlign}/${st.textBaseline}`),
  };
  return { ctx: new Proxy(ctx, { get: (o, k) => (k in o ? (o as Record<string | symbol, unknown>)[k] : st[k as string]), set: (_o, k, v) => { st[k as string] = v; return true; } }), log, st };
}

t("line with 3 points: one moveTo, two lineTo, round caps", () => {
  const f = fake();
  drawMarkup(f.ctx as unknown as CanvasRenderingContext2D, [{ kind: "line", color: "#E53935", alpha: 1, width: 6, pts: [1, 2, 3, 4, 5, 6] }]);
  eq(f.log, ["begin", "move 1,2", "line 3,4", "line 5,6", "stroke #E53935 a1 w6 round/round"]);
  eq(f.st.globalAlpha, 1, "restored");
});

t("highlighter is see-through; a single point still draws a dot", () => {
  const f = fake();
  drawMarkup(f.ctx as unknown as CanvasRenderingContext2D, [{ kind: "line", color: "#FDD835", alpha: 0.4, width: 18, pts: [7, 8] }]);
  eq(f.log, ["begin", "move 7,8", "line 7,8", "stroke #FDD835 a0.4 w18 round/round"]);
});

t("text: bold sans-serif, centred on (x, y)", () => {
  const f = fake();
  const ops: MarkOp[] = [{ kind: "text", color: "#FFFFFF", size: 33, x: 200, y: 75, text: "Hallo" }];
  drawMarkup(f.ctx as unknown as CanvasRenderingContext2D, ops);
  eq(f.log, ["text Hallo 200,75 #FFFFFF bold 33px sans-serif center/middle"]);
});

t("hitText finds the topmost text under a point", () => {
  const ops: MarkOp[] = [
    { kind: "text", color: "#FFFFFF", size: 20, x: 100, y: 100, text: "abcd" },
    { kind: "line", color: "#000000", alpha: 1, width: 2, pts: [100, 100] },
    { kind: "text", color: "#FFFFFF", size: 20, x: 105, y: 100, text: "x" },
  ];
  eq(hitText(ops, 106, 101), 2);
  eq(hitText(ops, 80, 100), 0);       // "abcd" is about 4 x 0.6 x 20 = 48 wide
  eq(hitText(ops, 100, 130), -1);
});

if (failed) { console.log(`${failed} markup test(s) failed`); (globalThis as unknown as { process: { exit(n: number): void } }).process.exit(1); }
console.log("markup: all ok");
