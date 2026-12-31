import { behindVersion, freeName, hiddenOriginals, shownNames, wholePhotos } from "./names";
let bad = 0;
const eq = (a: unknown, b: unknown, what: string) => { if (JSON.stringify(a) !== JSON.stringify(b)) { bad++; console.error(`FAIL ${what}: ${JSON.stringify(a)} != ${JSON.stringify(b)}`); } };
const e = (id: string, name: string, updatedAt = 0, dir = false) => ({ id, name, dir, updatedAt });

eq(freeName("a.txt", false, () => false), "a.txt", "free");
eq(freeName("a.b.txt", false, (s) => ["a.b.txt", "a.b (2).txt"].includes(s)), "a.b (3).txt", "file");
eq(freeName("v1.2", true, (s) => s === "v1.2"), "v1.2 (2)", "folder with a dot");
eq(freeName(".env", false, (s) => s === ".env"), ".env (2)", "leading dot");
eq([...shownNames([e("1", "a"), e("2", "b")])], [], "nothing to do");
eq([...shownNames([e("1", "Italien", 5, true), e("2", "Italien", 9, true)])], [["1", "Italien (2)"]], "the newest keeps its name");
eq([...shownNames([e("1", "X", 9), e("2", "X", 1, true)])], [["1", "X (2)"]], "a folder keeps its name");
eq([...shownNames([e("1", "a.txt", 1), e("2", "a.txt", 2), e("3", "a (2).txt", 0)])], [["1", "a (3).txt"]], "never a name that is there");
const p = (id: string, x = {}, deletedAt: number | null = null, space = "own:a") => ({ id, space, dir: false, deletedAt, meta: { x } });
type P = ReturnType<typeof p>;
const run = (f: (l: P[], all: P[]) => P[], all: P[]) => (...ids: string[]) => f(all.filter((n) => ids.includes(n.id)), all).map((n) => n.id);
// edited once
const one = [p("o", { hiddenBy: "e" }), p("e", { orig: "o" }), p("z")];
eq(run(hiddenOriginals, one)("e", "z"), ["o"], "the hidden original belongs to its version");
eq(run(hiddenOriginals, one)("o", "e"), [], "not twice");
eq(run(hiddenOriginals, one)("o"), [], "an original has nothing behind it");
eq(run(wholePhotos, one)("e"), ["o", "e"], "lock: the original first");
eq(run(wholePhotos, one)("z"), ["z"], "lock: nothing else");
// edited three times: the older versions lie in the trash
const three = [p("o", { hiddenBy: "e3" }), p("e1", { orig: "o" }, 5), p("e2", { orig: "o" }, 6), p("e3", { orig: "o" })];
eq(run(hiddenOriginals, three)("e3"), ["o"], "delete: only the original, older versions are there already");
eq(run(hiddenOriginals, three)("e1"), [], "an older version does not take it along");
eq(run(wholePhotos, three)("e3").sort(), ["e1", "e2", "e3", "o"], "lock: older versions in the trash, too");
eq(run(wholePhotos, [p("e1", { orig: "gone" }, 5), p("e2", { orig: "gone" })])("e2"), ["e1", "e2"], "lock: also when the original is gone");
eq(run(wholePhotos, [p("o"), p("e", { orig: "o" }, 5)])("o"), ["e", "o"], "lock: an original whose edit was thrown away");
// still needed, visible, somebody else's
const two = [p("o", { hiddenBy: "e2" }), p("e1", { orig: "o" }), p("e2", { orig: "o" })];
eq(run(hiddenOriginals, two)("e2"), [], "another visible version needs it");
eq(run(hiddenOriginals, two)("e1", "e2"), ["o"], "both go");
eq(run(wholePhotos, [p("o"), p("e", { orig: "o" })])("e"), ["e"], "lock: a visible original stays");
eq(run(hiddenOriginals, [p("o", { hiddenBy: "e" }, null, "own:b"), p("e", { orig: "o" }, null, "family")])("e"), [], "another space");
eq(run(wholePhotos, [p("o", { hiddenBy: "e" }, 5, "family"), p("e", { orig: "o" })])("e"), ["e"], "lock: another space");
eq(run(hiddenOriginals, [p("o", { hiddenBy: "e" }), p("e")])("e"), [], "both have to say so");
// one entry in the trash
const bin = (l: P[]) => l.filter((n) => n.deletedAt !== null && !behindVersion(n, (id) => l.find((x) => x.id === id))).map((n) => n.id);
eq(bin([p("o", { hiddenBy: "e" }, 5), p("e", { orig: "o" }, 5)]), ["e"], "one entry");
eq(bin([p("o", { hiddenBy: "e" }, 5), p("e", { orig: "o" })]), ["o"], "the version is there: the original is shown");
eq(bin([p("o", { hiddenBy: "e" }, 5)]), ["o"], "the version is gone: the original is shown");
if (bad) throw new Error(`${bad} failed`);
console.log("names: ok");
