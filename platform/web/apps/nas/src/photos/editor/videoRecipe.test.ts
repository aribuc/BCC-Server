/* Video recipe (npm test, Node). The Gallerie app runs the same cases (VideoRecipeTest). */
import { hasSound, isIdentityVideo, soundLost, parseVideo, SPEEDS, turnVideo, videoDuration, videoOut } from "./videoRecipe";

let failed = 0;
function t(name: string, fn: () => void) {
  try { fn(); console.log("ok  ", name); } catch (e) { failed++; console.log("FAIL", name, e); }
}
function eq(a: unknown, b: unknown, what = "") {
  const sa = JSON.stringify(a), sb = JSON.stringify(b);
  if (sa !== sb) throw new Error(`${what}: ${sa} != ${sb}`);
}

t("parse: empty is the identity", () => {
  eq(parseVideo({}), { v: 1, t: "video", trim: null, mute: false, rot: 0, crop: [0, 0, 1, 1], speed: 1, stab: false });
  eq(isIdentityVideo(parseVideo({})), true);
  eq(isIdentityVideo(parseVideo({ mute: true })), false);
  eq(SPEEDS, [0.25, 0.5, 1, 1.5, 2]);
});

t("parse: trim is clamped, too short or backwards is dropped", () => {
  eq(parseVideo({ trim: [2, 1] }).trim, null);
  eq(parseVideo({ trim: [1, 1.3] }).trim, null);
  eq(parseVideo({ trim: [-1, 5] }).trim, [0, 5]);
  eq(parseVideo({ trim: [1, 99] }, 10).trim, [1, 10]);
  eq(parseVideo({ trim: [1.23456, 4] }).trim, [1.2346, 4]);
  eq(parseVideo({ trim: "x" }).trim, null);
});

t("parse: unknown speed, rotation and bad crop fall back", () => {
  eq(parseVideo({ speed: 3 }).speed, 1);
  eq(parseVideo({ speed: 0.5 }).speed, 0.5);
  eq(parseVideo({ rot: 45 }).rot, 0);
  eq(parseVideo({ rot: 270 }).rot, 270);
  eq(parseVideo({ crop: [0.5, 0, 0.5, 1] }).crop, [0, 0, 1, 1]);
  eq(parseVideo({ crop: [0, 0, 0.04, 1] }).crop, [0, 0, 1, 1]);
  eq(parseVideo({ crop: [0.1, 0.2, 0.6, 0.9] }).crop, [0.1, 0.2, 0.6, 0.9]);
  eq(parseVideo({ mute: "yes" }).mute, false);
});

t("turn: four turns are the start, the crop turns with the picture", () => {
  const r = parseVideo({ crop: [0.1, 0.2, 0.6, 0.9], trim: [1, 3] });
  const t1 = turnVideo(r);
  eq(t1.rot, 90);
  eq(t1.crop, [0.1, 0.1, 0.8, 0.6]);
  eq(turnVideo(turnVideo(turnVideo(t1))), r);
});

t("output size: turned first, then cropped, always even", () => {
  eq(videoOut(parseVideo({ rot: 90, crop: [0, 0, 0.5, 1] }), 1920, 1080), { w: 540, h: 1920 });
  eq(videoOut(parseVideo({}), 1921, 1081), { w: 1920, h: 1080 });
  eq(videoOut(parseVideo({ crop: [0, 0, 0.3333, 0.3333] }), 1000, 1000), { w: 332, h: 332 });
  eq(videoOut(parseVideo({ crop: [0, 0, 0.05, 0.05] }), 20, 20), { w: 2, h: 2 });
});

t("duration and sound", () => {
  eq(videoDuration(parseVideo({ trim: [2, 8], speed: 2 }), 30), 3);
  eq(videoDuration(parseVideo({}), 12.5), 12.5);
  eq(videoDuration(parseVideo({ speed: 0.5 }), 10), 20);
  eq(hasSound(parseVideo({})), true);
  eq(hasSound(parseVideo({ speed: 0.5 })), false);
  eq(hasSound(parseVideo({ mute: true })), false);
});

t("soundLost: the browser dropped the sound we wanted", () => {
  const a = (reason: string) => ({ track: { type: "audio" }, reason });
  eq(soundLost(parseVideo({}), [a("no_encodable_target_codec")]), true, "cannot encode");
  eq(soundLost(parseVideo({}), [a("undecodable_source_codec")]), true, "cannot decode");
  eq(soundLost(parseVideo({}), [a("discarded_by_user")]), false, "asked");
  eq(soundLost(parseVideo({ mute: true }), [a("no_encodable_target_codec")]), false, "muted anyway");
  eq(soundLost(parseVideo({}), [{ track: { type: "video" }, reason: "max_track_count_reached" }]), false, "video track");
  eq(soundLost(parseVideo({}), []), false, "kept");
});

t("stab: only true counts, and is an edit (app-only stabilisation)", () => {
  eq(parseVideo({ stab: true }).stab, true);
  eq(parseVideo({ stab: 1 }).stab, false);
  eq(isIdentityVideo(parseVideo({ stab: true })), false);
});

if (failed) { console.log(`${failed} video test(s) failed`); (globalThis as unknown as { process: { exit(n: number): void } }).process.exit(1); }
console.log("video: all ok");
