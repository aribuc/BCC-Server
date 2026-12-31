/* Gallery logic (npm test, Node). Duplicate cases as in the Gallerie app's DuplicatesTest. */
import { years, zoomStep, ZOOM, withInfo, canEditInfo, canEditVideo, canFrame, frameName, editPlan, editedName, exifTaken, versionX, extraCopies, galleryDir, isMedia, months, withEdits, canEditPhoto, pasteTargets, pasteFor, shareName, colOf, type Photo } from "./gallery";
import { parseRecipe } from "./editor/recipe";
import { timeline } from "./data";
import { BLUR_LIMIT, bursts, isScreenshot, loadKept, sharpness, suggestions } from "./cleanup";
import { groupOf, groupsIn, layoutGrid, rowOf, rowsIn, step, type GridShape } from "./layout";
import { arrange, dayTitle, groupTitle, topNames } from "./groups";
import { fromByte, hash, pack, toByte, unpack } from "./ratio";
import { buildIndex, countBy, fold, matchName, search } from "./search";
import { nearest, readGeo } from "./geo";
import { photoOfDayNote } from "./greeting";

let failed = 0;
const pending: Promise<void>[] = [];
function t(name: string, fn: () => void | Promise<void>) {
  const bad = (e: unknown) => { failed++; console.log("FAIL", name, e); };
  try {
    const r = fn();
    if (r) pending.push(r.then(() => console.log("ok  ", name), bad)); else console.log("ok  ", name);
  } catch (e) { bad(e); }
}
function eq(a: unknown, b: unknown, what = "") {
  const sa = JSON.stringify(a), sb = JSON.stringify(b);
  if (sa !== sb) throw new Error(`${what}: ${sa} != ${sb}`);
}
const p = (id: string, x: Partial<Photo> = {}): Photo => ({ id, name: `${id}.jpg`, path: `Galerie/2026/11/${id}.jpg`, space: "own:anna",
  size: 1, mime: "image/jpeg", sha: "aa", video: false, when: 1_700_000_000, added: 10, favorite: false, archived: false, ...x });

t("duplicates: keeps the first added, one per group", () => {
  eq(extraCopies([p("a", { added: 5 }), p("b", { added: 3 }), p("c", { added: 9 })]).map((x) => x.id), ["a", "c"]);
});
t("duplicates: favorite beats not archived beats added", () => {
  eq(extraCopies([p("a", { added: 1 }), p("b", { added: 2, favorite: true })]).map((x) => x.id), ["a"]);
  eq(extraCopies([p("a", { added: 1, archived: true }), p("b", { added: 2 })]).map((x) => x.id), ["a"]);
});
t("duplicates: other content, other space, family and no checksum are not duplicates", () => {
  eq(extraCopies([p("a"), p("b", { sha: "bb" })]).length, 0);
  eq(extraCopies([p("a"), p("b", { space: "own:ben" })]).length, 0);
  eq(extraCopies([p("a", { space: "family" }), p("b", { space: "family" })]).length, 0);
  eq(extraCopies([p("a", { sha: null }), p("b", { sha: null })]).length, 0);
});
t("duplicates: same added -> shorter path kept", () => {
  eq(extraCopies([p("a", { path: "Galerie/2026/11/x (2).jpg" }), p("b", { path: "Galerie/2026/11/x.jpg" })]).map((x) => x.id), ["a"]);
});
t("media types", () => {
  eq([isMedia("a.JPG", null), isMedia("v.mov", null), isMedia("x.pdf", null), isMedia("x", "video/mp4")], [true, true, false, true]);
});
t("months newest first", () => {
  const a = new Date(2026, 10, 3).getTime() / 1000, b = new Date(2026, 9, 30).getTime() / 1000;
  const m = months([p("old", { when: b }), p("new", { when: a })]);
  eq(m.map((x) => x.title), ["November 2026", "Oktober 2026"]);
  eq(galleryDir(b), "Galerie/2026/10");
});

t("lockedNeverInTimeline", () => {
  const l = [p("a"), p("b", { space: "locked:anna" }), p("c", { space: "family" }), p("d", { archived: true })];
  eq(timeline(l).map((x) => x.id), ["a", "c"]);
});

// a tiny JPEG header: SOI, APP1 Exif with IFD0 -> ExifIFD -> DateTimeOriginal (big endian)
function jpeg(date: string): Uint8Array {
  const tiff: number[] = [0x4d, 0x4d, 0, 42, 0, 0, 0, 8];
  // IFD0 at 8: 1 entry (ExifIFD pointer -> 26), next 0
  tiff.push(0, 1, 0x87, 0x69, 0, 4, 0, 0, 0, 1, 0, 0, 0, 26, 0, 0, 0, 0);
  // ExifIFD at 26: 1 entry DateTimeOriginal ASCII 20 at 44
  tiff.push(0, 1, 0x90, 0x03, 0, 2, 0, 0, 0, 20, 0, 0, 0, 44, 0, 0, 0, 0);
  for (const ch of date) tiff.push(ch.charCodeAt(0));
  tiff.push(0);
  const app1 = [0x45, 0x78, 0x69, 0x66, 0, 0, ...tiff];
  const len = app1.length + 2;
  return new Uint8Array([0xff, 0xd8, 0xff, 0xe1, len >> 8, len & 255, ...app1, 0xff, 0xda, 0, 2]);
}
t("EXIF date of a JPEG", () => {
  eq(exifTaken(jpeg("2024:07:14 18:05:09")), new Date(2024, 6, 14, 18, 5, 9).getTime() / 1000);
  eq(exifTaken(jpeg("0000:00:00 00:00:00")), null);
  eq(exifTaken(new Uint8Array([1, 2, 3])), null);
  eq(exifTaken(jpeg("2024:07:14 18:05:09").subarray(0, 30)), null);
});

// ------------------------------------------------------------ cleanup suggestions
t("isScreenshot: name, folder, screen size without camera", () => {
  eq(isScreenshot(p("a", { name: "Screenshot_2026-11-01.png" })), true);
  eq(isScreenshot(p("b", { name: "x.png", path: "Pictures/Screenshots/x.png" })), true);
  eq(isScreenshot(p("c", { name: "x.png", w: 1080, h: 2400 })), true);
  eq(isScreenshot(p("d", { name: "IMG_1.jpg", w: 1080, h: 2400, cam: "Pixel 8" })), false);
  eq(isScreenshot(p("e", { name: "IMG_2.jpg", w: 4000, h: 3000 })), false);
});
t("bursts: 3 photos in 2 s are one group, a 3 s gap breaks it", () => {
  const b = (id: string, when: number, cam = "Pixel") => p(id, { when, cam });
  eq(bursts([b("c", 102), b("a", 100), b("b", 101)]).map((g) => g.map((x) => x.id)), [["a", "b", "c"]]);
  eq(bursts([b("a", 100), b("b", 103)]).length, 0);
  eq(bursts([b("a", 100), b("b", 101, "Other")]).length, 0);
  eq(bursts([b("a", 100), b("b", 102), b("c", 105), b("d", 106)]).map((g) => g.map((x) => x.id)), [["a", "b"], ["c", "d"]]);
});
const grid = (w: number, h: number, f: (x: number, y: number) => number) => {
  const g = new Uint8Array(w * h);
  for (let y = 0; y < h; y++) for (let x = 0; x < w; x++) g[y * w + x] = f(x, y);
  return g;
};
const checker = (x: number, y: number) => (((x >> 2) + (y >> 2)) & 1 ? 230 : 25);
const boxBlur = (g: Uint8Array, w: number, h: number, r: number) => {
  const o = new Uint8Array(g.length);
  for (let y = 0; y < h; y++) for (let x = 0; x < w; x++) {
    let s = 0, n = 0;
    for (let dy = -r; dy <= r; dy++) for (let dx = -r; dx <= r; dx++) {
      const xx = x + dx, yy = y + dy;
      if (xx >= 0 && yy >= 0 && xx < w && yy < h) { s += g[yy * w + xx]; n++; }
    }
    o[y * w + x] = s / n;
  }
  return o;
};
t("sharpness: flat < blurred checkerboard < checkerboard, limit in between", () => {
  const w = 64, h = 64;
  const flat = sharpness(grid(w, h, () => 128), w, h);
  const sharp = grid(w, h, checker);
  const s = sharpness(sharp, w, h), b = sharpness(boxBlur(sharp, w, h, 3), w, h);
  eq(flat, 0);
  eq(flat < b && b < s, true);
  eq(flat < BLUR_LIMIT && BLUR_LIMIT <= s, true);
  eq(b < BLUR_LIMIT, true);
});
t("suggestions: kept, archived, locked and videos are ignored", () => {
  const shot = p("s", { name: "Screenshot_1.png" }), shotKept = p("sk", { name: "Screenshot_2.png" });
  const shotArch = p("sa", { name: "Screenshot_3.png", archived: true }), shotLock = p("sl", { name: "Screenshot_4.png", space: "locked:anna" });
  const blur = p("b", { cam: "X", when: 1000 }), blurKept = p("bk", { cam: "X", when: 2000 });
  const clear = p("c", { cam: "X", when: 3000 });
  const vid = p("v", { video: true, cam: "X", when: 4000 });
  const sh = new Map([["b", 1], ["bk", 1], ["c", 99999], ["v", 1]]);
  const r = suggestions([shot, shotKept, shotArch, shotLock, blur, blurKept, clear, vid], sh, new Set(["sk", "bk"]));
  eq(r.screens.map((x) => x.id), ["s"]);
  eq(r.blurry.map((x) => x.id), ["b"]);
  eq(r.bursts.length, 0);
  const q = [p("x1", { cam: "X", when: 10 }), p("x2", { cam: "X", when: 11 }), p("x3", { cam: "X", when: 12, archived: true })];
  eq(suggestions(q, new Map(), new Set()).bursts.map((g) => g.map((x) => x.id)), [["x1", "x2"]]);
  eq(suggestions(q, new Map(), new Set(["x2"])).bursts.length, 0);
});
t("loadKept: absent is empty, a failed read rejects", async () => {
  eq([...(await loadKept(async () => null))], []);
  eq([...(await loadKept(async () => ["a", "b"]))], ["a", "b"]);
  let err = false;
  await loadKept(async () => { throw new Error("offline"); }).catch(() => { err = true; });
  eq(err, true);
});
t("archive hidden from the timeline", () => {
  eq(timeline([p("a", { archived: true }), p("b")]).map((x) => x.id), ["b"]);
});

t("edit: name of the edited copy", () => {
  eq(editedName("IMG_1.HEIC", new Set()), "IMG_1_bearbeitet.jpg");
  eq(editedName("IMG_1.jpg", new Set(["img_1_bearbeitet.jpg"])), "IMG_1_bearbeitet_2.jpg");
  eq(editedName("IMG_1.jpg", new Set(["img_1_bearbeitet.jpg", "img_1_bearbeitet_2.jpg"])), "IMG_1_bearbeitet_3.jpg");
  eq(editedName("noext", new Set()), "noext_bearbeitet.jpg");
});
t("edit: the hidden original is not shown, the edit can go back", () => {
  const out = withEdits([p("o", { hiddenBy: "v" }), p("v", { orig: "o" })]);
  eq(out.map((x) => x.id), ["v"]);
  eq(out[0].canRevert, true);
});
t("edit: original in the trash -> edit stays, no way back", () => {
  const out = withEdits([p("v", { orig: "o" })]);
  eq(out.map((x) => x.id), ["v"]);
  eq(out[0].canRevert, false);
});
t("edit: edit in the trash -> the original shows again", () => {
  eq(withEdits([p("o", { hiddenBy: "v" })]).map((x) => x.id), ["o"]);
});
t("edit: replaced twice -> one edit, orig is the real original", () => {
  const out = withEdits([p("o", { hiddenBy: "v2" }), p("v2", { orig: "o" })]);
  eq(out.map((x) => [x.id, x.orig]), [["v2", "o"]]);
  const mid = withEdits([p("o", { hiddenBy: "v2" }), p("v1", { orig: "o" }), p("v2", { orig: "o" })]);
  eq(mid.map((x) => x.id), ["v1", "v2"]);      // stopped before v1 went to the trash: v1 stays as a copy, nothing lost
});

t("edit plan: plain photo -> it is the original, hide it", () => {
  eq(editPlan({ id: "o" }, true), { orig: "o", hide: "o", trash: null });
  eq(editPlan({ id: "o" }, false), { orig: "o", hide: null, trash: null });
});
t("edit plan: version with its original there -> chain to the original, old version to the trash", () => {
  eq(editPlan({ id: "v", orig: "o", canRevert: true }, true), { orig: "o", hide: "o", trash: "v" });
  eq(editPlan({ id: "v", orig: "o", canRevert: true }, false), { orig: "o", hide: null, trash: null });
});
t("edit plan: original in the trash -> the version is the new base, nothing trashed", () => {
  eq(editPlan({ id: "v", orig: "o", canRevert: false }, true), { orig: "v", hide: "v", trash: null });
  eq(editPlan({ id: "v", orig: "o" }, true), { orig: "v", hide: "v", trash: null });
});
t("version x: photo data of the original, new size, edit link only when replacing", () => {
  const ox = { taken: 5, tz: "Europe/Berlin", lat: 1, lon: 2, cam: "Pixel", desc: "Strand", place: "Kiel", w: 10, h: 20, orig: "z", edit: {}, hiddenBy: "q", dur: 3 };
  eq(versionX(ox, 300, 200), { taken: 5, tz: "Europe/Berlin", lat: 1, lon: 2, cam: "Pixel", desc: "Strand", place: "Kiel", w: 300, h: 200 });
  eq(versionX(undefined, 300, 200, { orig: "o", edit: { v: 1 } }), { w: 300, h: 200, orig: "o", edit: { v: 1 } });
  eq(versionX(undefined, 300, 200, { edit: { v: 1 } }), { w: 300, h: 200, edit: { v: 1 } });   // copy: recipe without link
});
t("paste targets: own and locked JPEG/PNG/WebP only; family, video, HEIC drop out", () => {
  const own = "own:anna";
  const chosen = [p("a"), p("fam", { space: "family" }), p("vid", { video: true, mime: "video/mp4" }), p("heic", { mime: "image/heic" }),
    p("lk", { space: "locked:anna", mime: "image/png" }), p("other", { space: "own:ben" })];
  eq(pasteTargets(chosen, own).map((x) => x.id), ["a", "lk"]);
  eq(canEditPhoto(p("w", { mime: "image/webp" }), own), true);
  eq(canEditPhoto(p("n", { mime: null }), own), false);
});
t("paste: an edited photo keeps its crop and drawing, takes tone and filter from the clip", () => {
  const clip = parseRecipe({ tone: { bright: 40 }, filter: { name: "warm", amount: 80 } });
  const ed = p("v", { orig: "o", canRevert: true, edit: { v: 1, geo: { rot: 90, crop: [0.1, 0.1, 0.9, 0.9] }, tone: { contrast: 20 },
    markup: [{ t: "pen", c: 1, w: 1, pts: [0.5, 0.5] }] } });
  const r = pasteFor(ed, clip);
  eq([r.geo.rot, r.geo.crop, r.markup.length, r.tone.bright, r.tone.contrast, r.filter?.name], [90, [0.1, 0.1, 0.9, 0.9], 1, 40, 0, "warm"]);
  const plain = pasteFor(p("x"), clip);                    // a plain photo: nothing but the clip
  eq([plain.geo.rot, plain.markup.length, plain.tone.bright], [0, 0, 40]);
  const lost = pasteFor(p("y", { orig: "o", canRevert: false, edit: { v: 1, geo: { rot: 90 } } }), clip);   // original gone: new base
  eq(lost.geo.rot, 0);
});

t("video: names, who may edit, who may save a still", () => {
  eq(editedName("a.MOV", new Set(), "mp4"), "a_bearbeitet.mp4");
  eq(editedName("a_bearbeitet.mp4", new Set(["a_bearbeitet.mp4"]), "mp4"), "a_bearbeitet_2.mp4");
  eq(frameName("a.mp4", new Set(["a_standbild.jpg"])), "a_standbild_2.jpg");
  eq(frameName("clip.mov", new Set()), "clip_standbild.jpg");
  const v = (x: Partial<Photo> = {}) => p("v", { name: "v.mp4", mime: "video/mp4", video: true, ...x });
  eq(canEditVideo(v(), "own:anna"), true);
  eq(canEditVideo(v({ mime: "video/quicktime" }), "own:anna"), true);
  eq(canEditVideo(v({ mime: "video/x-msvideo" }), "own:anna"), false);
  eq(canEditVideo(v({ space: "family" }), "own:anna"), false);
  eq(canEditVideo(v({ space: "locked:anna" }), "own:anna"), false);
  eq(canEditVideo(p("f"), "own:anna"), false);
  eq(canFrame(v({ space: "locked:anna" }), "own:anna"), true);
  eq(canFrame(v({ space: "family" }), "own:anna"), false);
  eq(canFrame(p("f"), "own:anna"), false);
});

t("share name: one day, days in a month, across months, across years", () => {
  const d = (y: number, m: number, day: number) => new Date(y, m - 1, day, 12).getTime() / 1000;
  eq(shareName([d(2026, 12, 2), d(2026, 12, 2)]), "2. Dezember 2026");
  eq(shareName([d(2026, 12, 3), d(2026, 12, 1)]), "1.–3. Dezember 2026");
  eq(shareName([d(2026, 11, 30), d(2026, 12, 2)]), "30. November – 2. Dezember 2026");
  eq(shareName([d(2025, 12, 31), d(2026, 1, 1)]), "31. Dezember 2025 – 1. Januar 2026");
  eq(shareName([]), "Geteiltes Album");
});

t("zoom: years group by year, steps stay in range", () => {
  const at = (y: number, m: number) => p(`${y}-${m}`, { when: new Date(y, m - 1, 10).getTime() / 1000 });
  const g = years([at(2025, 1), at(2026, 3), at(2026, 12), at(2024, 6)]);
  eq(g.map((x) => [x.title, x.items.length]), [["2026", 2], ["2025", 1], ["2024", 1]]);
  eq(zoomStep(2, 1), 3); eq(zoomStep(ZOOM.length - 1, 1), ZOOM.length - 1); eq(zoomStep(0, -1), 0); eq(zoomStep(99, 0), ZOOM.length - 1);
  eq(ZOOM[ZOOM.length - 1].years, true);
});

// ---------------------------------------------------------------- photo grid: rows with real proportions
const SHAPE: GridShape = { width: 1200, row: 200, gap: 4, head: 44, below: 14, between: 22, least: 150 };
/** repeatable "random" numbers */
const rnd = (seed: number) => () => { seed = (seed * 1103515245 + 12345) % 2147483648; return seed / 2147483648; };
const SHAPES = [4 / 3, 3 / 4, 16 / 9, 9 / 16, 1, 3, 1.5];
function library(sizes: number[], seed = 1) {
  const r = rnd(seed), from = [0];
  for (const n of sizes) from.push(from[from.length - 1] + n);
  return { ratio: Array.from({ length: from[from.length - 1] }, () => SHAPES[Math.floor(r() * SHAPES.length)]), from };
}
t("grid: every photo inside the page, none on top of another, rows of a big day end flush", () => {
  const r = rnd(5), sizes = Array.from({ length: 160 }, () => Math.ceil(r() * r() * 40)), { ratio, from } = library(sizes);
  for (const width of [560, 900, 1200, 1777]) {
    const l = layoutGrid(ratio, from, { ...SHAPE, width });
    let bottom = 0;
    for (let g = 0; g < sizes.length; g++) for (let k = l.rowOfGroup[g]; k < l.rowOfGroup[g + 1]; k++) {
      const a = l.photoOfRow[k], b = l.photoOfRow[k + 1];
      if (l.rowH[k] < 90 || l.rowH[k] > 340) throw new Error(`row ${k} is ${l.rowH[k]} high`);
      for (let i = a; i < b; i++) {
        if (l.x[i] < l.gx[g] || l.x[i] + l.w[i] > width) throw new Error(`photo ${i} sticks out`);
        if (i > a && l.x[i] - (l.x[i - 1] + l.w[i - 1]) !== 4) throw new Error(`gap before ${i}`);
        const cut = l.w[i] / l.rowH[k] / ratio[i];
        if (cut < 0.93 || cut > 1.07) throw new Error(`photo ${i} is cropped: ${cut}`);
      }
      if (k + 1 < l.rowOfGroup[g + 1]) eq(l.x[b - 1] + l.w[b - 1], width, `right edge of row ${k}`);
      bottom = Math.max(bottom, l.rowY[k] + l.rowH[k]);
    }
    eq(l.height, bottom, "height");
  }
});
t("grid: small days share a line, a big one starts its own", () => {
  const l = layoutGrid([1, 1, 1, 1, ...Array(20).fill(1.5)], [0, 1, 3, 4, 24], SHAPE);
  eq([l.gy[0], l.gy[1], l.gy[2]], [0, 0, 0], "one line");
  if (!(l.gx[1] > l.gx[0] + l.gw[0] && l.gx[2] > l.gx[1] + l.gw[1])) throw new Error("days overlap");
  eq(l.gx[3], 0); eq(l.gy[3], l.gh[0] + SHAPE.below, "big day below");
  // a narrow single photo still leaves room for its heading
  eq(layoutGrid([0.5, 0.5], [0, 1, 2], SHAPE).gx[1] >= 150, true);
});
t("grid: phones get squares in columns", () => {
  const l = layoutGrid(Array(8).fill(1.5), [0, 5, 8], { ...SHAPE, width: 390, gap: 2, cols: 4 });
  eq(Array.from(l.photoOfRow), [0, 4, 5, 8]);
  eq([l.x[3] + l.w[3], l.rowH[0]], [390, 96]);
});
t("grid: what is in view, and the way there with the arrow keys", () => {
  const { ratio, from } = library(Array.from({ length: 3000 }, (_, i) => (i % 9) + 1), 3), l = layoutGrid(ratio, from, SHAPE);
  for (const top of [0, 5000, 77777, l.height - 700]) {
    const [a, b] = groupsIn(l, top, top + 900), want: number[] = [];
    for (let g = 0; g < l.gy.length; g++) if (l.gy[g] + l.gh[g] > top && l.gy[g] < top + 900) want.push(g);
    eq([a, b], [want[0], want[want.length - 1] + 1]);
    const [r0, r1] = rowsIn(l, a, top, top + 900);
    if (r0 < l.rowOfGroup[a] || r1 > l.rowOfGroup[a + 1] || r1 < r0) throw new Error("rows of another day");
  }
  const i = 5000, g = groupOf(l, i);
  eq(from[g] <= i && i < from[g + 1], true); eq(l.photoOfRow[rowOf(l, i)] <= i && i < l.photoOfRow[rowOf(l, i) + 1], true);
  eq([step(l, i, "right"), step(l, i, "left"), step(l, 0, "left"), step(l, 9, "first"), step(l, 9, "last")], [i + 1, i - 1, 0, 0, l.x.length - 1]);
  const down = step(l, i, "down"), up = step(l, i, "up");
  if (!(l.rowY[rowOf(l, down)] > l.rowY[rowOf(l, i)] && l.rowY[rowOf(l, up)] < l.rowY[rowOf(l, i)])) throw new Error("up/down");
  eq(step(l, l.x.length - 1, "down"), l.x.length - 1);
});
t("grid: the days in view keep their line when better proportions arrive", () => {
  const { ratio, from } = library(Array.from({ length: 200 }, () => 2), 9), a = layoutGrid(ratio, from, SHAPE);
  let first = 90; while (a.gx[first] !== 0) first++;
  let last = first; while (a.gy[last + 1] === a.gy[first]) last++;
  const other = ratio.map((r, i) => (i < from[first] || i >= from[last + 1] ? 1.1 : r)), b = layoutGrid(other, from, SHAPE, { a: first, b: last });
  for (let g = first; g <= last; g++) eq([b.gx[g], b.gw[g]], [a.gx[g], a.gw[g]], `day ${g}`);
});
t("grid: 30,000 photos are arranged fast", () => {
  const list = Array.from({ length: 30000 }, (_, i) => p(`x${i}`, { when: 1_766_000_000 - i * 3100 }));
  const start = performance.now(), a = arrange(list, "day"), l = layoutGrid(list.map((_, i) => SHAPES[i % 7]), a.from, SHAPE), ms = performance.now() - start;
  eq(a.order.length, 30000); eq(l.gy.length, a.from.length - 1);
  if (ms > 400) throw new Error(`${ms} ms`);
});

t("days: today, yesterday, this year, earlier; groups by day, month and year", () => {
  const now = new Date(2026, 11, 22, 9), at = (y: number, m: number, d: number, h = 12) => new Date(y, m - 1, d, h).getTime() / 1000;
  eq([dayTitle(new Date(2026, 11, 22, 1), now), dayTitle(new Date(2026, 11, 21, 23), now), dayTitle(new Date(2026, 11, 14), now), dayTitle(new Date(2024, 11, 23), now)], ["Heute", "Gestern", "Mo., 14. Dez.", "Mo., 23. Dez. 2024"]);
  const list = [p("a", { when: at(2026, 12, 22, 0) }), p("b", { when: at(2026, 12, 22, 23) }), p("c", { when: at(2026, 12, 21, 23) }), p("d", { when: at(2026, 11, 30) }), p("e", { when: at(2025, 1, 1, 0) })];
  const by = (k: "day" | "month" | "year" | "none") => { const a = arrange(list, k); return [a.order.map((x) => x.id).join(""), Array.from(a.from)]; };
  eq(by("day"), ["bacde", [0, 2, 3, 4, 5]]); eq(by("month"), ["bacde", [0, 3, 4, 5]]); eq(by("year"), ["bacde", [0, 4, 5]]); eq(by("none"), ["bacde", [0, 5]]);
  eq([groupTitle("month", at(2026, 3, 5), now), groupTitle("year", at(2026, 3, 5), now)], ["März 2026", "2026"]);
  eq(arrange([], "day").order, []);
  eq(topNames(["Bonn", "Köln", undefined, "Köln", "Trier"]), ["Köln", "Bonn"]);
});

t("proportions: kept in one byte per photo, no more than 1.5 % off", () => {
  for (const r of [0.45, 0.5625, 0.75, 1, 4 / 3, 16 / 9, 3.9]) if (Math.abs(fromByte(toByte(r)) / r - 1) > 0.0075) throw new Error(String(r));
  const m = new Map(Array.from({ length: 5000 }, (_, i) => [hash(`id-${i}`), (i % 255) + 1] as [number, number]));
  eq([...unpack(pack(m))], [...m]);
  eq([unpack("%%%").size, unpack(null).size], [0, 0]);
});

t("search: words, places, albums and dates, all of them must match", () => {
  const at = (y: number, m: number, d: number, h = 12) => new Date(y, m - 1, d, h).getTime() / 1000;
  const list = [
    p("strand", { when: at(2024, 7, 6, 19), place: "Warnemünde", cam: "Google Pixel 8 Pro", desc: "Sonnenuntergang am Meer" }),
    p("baum", { when: at(2024, 12, 24, 18), favorite: true, place: "Köln" }),
    p("clip", { when: at(2025, 3, 3, 8), video: true, name: "VID_1.mp4" }),
    p("urlaub", { when: at(2023, 8, 12, 14), place: "Venedig" }),
  ];
  const ix = buildIndex(list, { place: (x) => (x.id === "urlaub" ? "Venedig Italien" : x.place), albums: new Map([["clip", ["Omas Geburtstag"]]]) });
  const q = (s: string) => search(ix, s, new Date(2025, 2, 3)).map((x) => x.id).join(",");
  eq([q("warnemuende"), q("Warnemünde"), q("WARNEMUNDE"), q("köln"), q("koeln")], ["strand", "strand", "strand", "baum", "baum"]);
  eq([q("italien"), q("omas"), q("geburtstag video"), q("sonnen meer"), q("pixel 8")], ["urlaub", "clip", "clip", "strand", "strand"]);
  eq([q("2024"), q("dezember"), q("dez 2024"), q("24.12."), q("24.12.24"), q("6.7.2024")], ["strand,baum", "baum", "baum", "baum", "baum", "strand"]);
  eq([q("sommer"), q("samstag"), q("samstag abends"), q("weihnachten"), q("heute"), q("favorit"), q("video"), q("morgens")], ["strand,urlaub", "strand,urlaub", "strand", "baum", "clip", "baum", "clip", "clip"]);
  eq([q(""), q("   "), q("xyz"), q("warnemünde 2023"), q("ub")], ["", "", "", "", ""]);
  eq([fold("Ærø Straße"), matchName("Sommer in Rügen", "ruegen"), matchName("Sommer in Rügen", "winter")].slice(1), [true, false]);
  eq(countBy(list, (x) => x.place).map((s) => [s.label, s.n]), [["Köln", 1], ["Venedig", 1], ["Warnemünde", 1]]);
});
t("search: 30,000 photos within a few milliseconds per letter", () => {
  const list = Array.from({ length: 30000 }, (_, i) => p(`IMG_${i}`, { when: 1_766_000_000 - i * 3100, place: ["Köln", "Bonn", "Rügen"][i % 3] }));
  const ix = buildIndex(list, { place: (x) => x.place, albums: new Map() }), start = performance.now();
  for (const s of ["k", "ko", "kol", "köln", "köln 20", "köln 2024", "köln 2024 abends"]) search(ix, s);
  const ms = (performance.now() - start) / 7;
  if (ms > 60) throw new Error(`${ms} ms per letter`);
});

t("places: the nearest one within 50 km, also across a cell border", () => {
  // the packed form of geo.bin with three places: Köln, Bonn and one far away with a repeated name
  const places: [number, number, number, string][] = [[50.94, 6.96, 0, "Köln"], [50.73, 7.1, 0, "Bonn"], [-33.5, -70.6, 1, "Bonn"]];
  const cell = (x: [number, number, number, string]) => (Math.floor(x[0]) + 90) * 360 + Math.floor(x[1]) + 180, names: string[] = [];
  places.sort((a, b) => cell(a) - cell(b));
  const per = new Uint8Array(180 * 360), la: number[] = [], lo: number[] = [], cc: number[] = [], back: number[] = [];
  for (const x of places) {
    per[cell(x)]++; la.push(Math.floor((x[0] - Math.floor(x[0])) * 250)); lo.push(Math.floor((x[1] - Math.floor(x[1])) * 250)); cc.push(x[2]);
    const k = names.indexOf(x[3]); back.push(k < 0 ? 0 : names.length - k); if (k < 0) names.push(x[3]);
  }
  const head = new Uint8Array(20), v = new DataView(head.buffer), enc = new TextEncoder();
  head.set(enc.encode("BCCGEO1")); v.setUint32(8, 3, true); v.setUint32(12, 2, true); v.setUint32(16, names.length, true);
  const parts = [head, enc.encode("DECL"), per, new Uint8Array(180 * 360), Uint8Array.from(la), Uint8Array.from(lo), Uint8Array.from(cc), Uint8Array.from(back), new Uint8Array(3), new Uint8Array(3), enc.encode(names.join("\n"))];
  const all = new Uint8Array(parts.reduce((n, x) => n + x.length, 0));
  let o = 0; for (const x of parts) { all.set(x, o); o += x.length; }
  const g = readGeo(all), at = (a: number, b: number) => { const i = nearest(g, a, b); return i < 0 ? "" : `${g.names[g.name[i]]} ${g.codes.slice(g.cc[i] * 2, g.cc[i] * 2 + 2)}`; };
  eq([at(50.95, 7.02), at(50.7, 6.99), at(-33.4, -70.5), at(52.5, 13.4), at(0, 0)], ["Köln DE", "Bonn DE", "Bonn CL", "", ""]);
});

t("photo of the day: says how long ago", () => {
  const today = new Date(2026, 11, 22), at = (y: number, m: number, d: number) => p("a", { when: new Date(y, m - 1, d, 12).getTime() / 1000 });
  eq([photoOfDayNote(at(2025, 12, 22), today), photoOfDayNote(at(2022, 12, 22), today), photoOfDayNote(at(2024, 7, 3), today)], ["Heute vor 1 Jahr", "Heute vor 4 Jahren", "3. Juli 2024"]);
});

Promise.all(pending).then(() => {
t("colorFromMeta", () => {
  eq(colOf({ col: 0x336699 }), 0x336699);
  eq(colOf({ col: 0 }), 0);
  eq(colOf({}), undefined);
  eq(colOf(undefined), undefined);
  eq(colOf({ col: -1 }), undefined);
  eq(colOf({ col: 0x1000000 }), undefined);
  eq(colOf({ col: "red" }), undefined);
});

if (failed) { console.log(`${failed} photo test(s) failed`); (globalThis as unknown as { process: { exit(n: number): void } }).process.exit(1); }
  console.log("photos: all ok");
});

t("info: date, place and description go into x; empty removes, the rest stays", () => {
  const x = { taken: 5, cam: "Pixel", lat: 1, lon: 2, place: "Alt" };
  eq(withInfo(x, { taken: 99, place: "  Kiel ", desc: " Am Strand " }), { taken: 99, cam: "Pixel", lat: 1, lon: 2, place: "Kiel", desc: "Am Strand" });
  eq(withInfo(x, { place: "", desc: "" }), { taken: 5, cam: "Pixel", lat: 1, lon: 2 });
  eq(withInfo(undefined, { desc: "x".repeat(3000) }).desc, "x".repeat(2000));
  eq(withInfo(undefined, { place: "y".repeat(500) }).place, "y".repeat(200));
  eq(withInfo(x, { taken: -1 }).taken, 5);                 // no nonsense dates
  eq(x.place, "Alt");                                      // the input is not changed
});
t("info: editable for own, family and locked photos, not for shared album entries", () => {
  eq(canEditInfo(p("a")), true);
  eq(canEditInfo(p("f", { space: "family" })), true);
  eq(canEditInfo(p("l", { space: "locked:anna" })), true);
  eq(canEditInfo(p("s", { space: "album:xyz" })), false);
});
