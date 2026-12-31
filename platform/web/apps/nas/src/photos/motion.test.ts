/* Bewegungsfotos: the MP4 at the end of a JPEG (npm test, Node). Same cases as the Gallerie app's MotionPhotoTest. */
import { motionVideo } from "./motion";

let failed = 0;
function t(name: string, fn: () => void) { try { fn(); console.log("ok  ", name); } catch (e) { failed++; console.log("FAIL", name, e); } }
function eq(a: unknown, b: unknown) { const sa = JSON.stringify(a), sb = JSON.stringify(b); if (sa !== sb) throw new Error(`${sa} != ${sb}`); }

const enc = (s: string) => new Uint8Array([...s].map((ch) => ch.charCodeAt(0) & 0xff));
const cat = (...parts: Uint8Array[]) => { const out = new Uint8Array(parts.reduce((n, p) => n + p.length, 0)); let o = 0; for (const p of parts) { out.set(p, o); o += p.length; } return out; };
const jpeg = (xmp: string) => cat(new Uint8Array([0xff, 0xd8, 0xff, 0xe1]), enc(`http://ns.adobe.com/xap/1.0/\0${xmp}`), new Uint8Array(200), new Uint8Array([0xff, 0xd9]));
const mp4 = cat(new Uint8Array([0, 0, 0, 0x18]), enc("ftypmp42"), new Uint8Array(12), enc("moov"), new Uint8Array(50));

t("Google: Container item MotionPhoto with Length", () => {
  const head = jpeg(`<Container:Item Item:Mime="image/jpeg" Item:Semantic="Primary"/><Container:Item Item:Mime="video/mp4" Item:Semantic="MotionPhoto" Item:Length="${mp4.length}"/>`);
  const f = cat(head, mp4);
  eq(motionVideo(f), { start: head.length, end: f.length });
});
t("older Google: GCamera:MicroVideoOffset", () => {
  const head = jpeg(`GCamera:MicroVideo="1" GCamera:MicroVideoOffset="${mp4.length}"`);
  const f = cat(head, mp4);
  eq(motionVideo(f), { start: head.length, end: f.length });
});
t("Samsung: video after MotionPhoto_Data", () => {
  const head = jpeg(`<x:xmpmeta>nothing</x:xmpmeta>`);
  const f = cat(head, enc("MotionPhoto_Data"), mp4);
  eq(motionVideo(f), { start: head.length + 16, end: f.length });
});
t("offset that does not hit an MP4: found by looking near it", () => {
  const head = jpeg(`GCamera:MicroVideoOffset="${mp4.length + 3}"`);
  const f = cat(head, mp4);
  eq(motionVideo(f), { start: head.length, end: f.length });
});
t("normal photo, other files, nonsense offsets: nothing", () => {
  eq(motionVideo(jpeg("<x:xmpmeta/>")), null);
  eq(motionVideo(cat(enc("PNG...."), mp4)), null);
  eq(motionVideo(jpeg(`GCamera:MicroVideoOffset="99999999"`)), null);
  eq(motionVideo(cat(jpeg(`Item:Semantic="MotionPhoto" Item:Length="40"`), new Uint8Array(40))), null);   // no ftyp
});

if (failed) { console.log(`${failed} failed`); (globalThis as unknown as { process: { exit(n: number): void } }).process.exit(1); }
