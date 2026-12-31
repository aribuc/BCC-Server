/* EXIF carry-over for edited photos (npm test, Node). */
import { copyExif, exifOrientation } from "./exif";

let failed = 0;
function t(name: string, fn: () => void) {
  try { fn(); console.log("ok  ", name); } catch (e) { failed++; console.log("FAIL", name, e); }
}
function eq(a: unknown, b: unknown, what = "") {
  const sa = JSON.stringify(a), sb = JSON.stringify(b);
  if (sa !== sb) throw new Error(`${what}: ${sa} != ${sb}`);
}

/** TIFF block: IFD0 (Orientation, ExifIFD pointer) -> ExifIFD (PixelX/YDimension, DateTimeOriginal), IFD1 present. */
function tiff(le: boolean, orientation: number): number[] {
  const out: number[] = [];
  const u16 = (v: number) => (le ? out.push(v & 255, v >> 8) : out.push(v >> 8, v & 255));
  const u32 = (v: number) => (le ? out.push(v & 255, (v >> 8) & 255, (v >> 16) & 255, v >>> 24) : out.push(v >>> 24, (v >> 16) & 255, (v >> 8) & 255, v & 255));
  const entry = (tag: number, type: number, count: number, val: number) => { u16(tag); u16(type); u32(count); if (type === 3) { u16(val); u16(0); } else u32(val); };
  out.push(...(le ? [0x49, 0x49, 42, 0] : [0x4d, 0x4d, 0, 42])); u32(8);
  // IFD0 at 8: 2 entries -> 2 + 24 + 4 = 30 bytes -> ExifIFD at 38
  u16(2); entry(0x0112, 3, 1, orientation); entry(0x8769, 4, 1, 38); u32(100);
  // ExifIFD at 38: 3 entries -> 2 + 36 + 4 = 42 bytes -> date string at 80
  u16(3); entry(0xa002, 4, 1, 4000); entry(0xa003, 4, 1, 3000); entry(0x9003, 2, 20, 80); u32(0);
  for (const ch of "2024:05:06 07:08:09\0") out.push(ch.charCodeAt(0));
  while (out.length < 120) out.push(0);   // IFD1 at 100 (zero entries is enough for the test)
  return out;
}
function jpegWithExif(le: boolean, orientation: number): Uint8Array {
  const body = [0x45, 0x78, 0x69, 0x66, 0, 0, ...tiff(le, orientation)];
  const len = body.length + 2;
  return new Uint8Array([0xff, 0xd8, 0xff, 0xe1, len >> 8, len & 255, ...body, 0xff, 0xdb, 0, 3, 7, 0xff, 0xd9]);
}
/** what a canvas gives back: SOI, APP0 JFIF, DQT, EOI */
const canvasJpeg = () => new Uint8Array([0xff, 0xd8, 0xff, 0xe0, 0, 7, 0x4a, 0x46, 0x49, 0x46, 0, 0xff, 0xdb, 0, 3, 9, 0xff, 0xd9]);

t("orientation is read (little and big endian), 1 without EXIF", () => {
  eq(exifOrientation(jpegWithExif(true, 6)), 6);
  eq(exifOrientation(jpegWithExif(false, 8)), 8);
  eq(exifOrientation(canvasJpeg()), 1);
  eq(exifOrientation(new Uint8Array([1, 2, 3])), 1);
});

t("copyExif: EXIF goes over, orientation 1, new size, no old thumbnail", () => {
  for (const le of [true, false]) {
    const out = copyExif(jpegWithExif(le, 6), canvasJpeg(), 1200, 900);
    eq([out[0], out[1], out[2], out[3]], [0xff, 0xd8, 0xff, 0xe1], "APP1 first");
    eq([out[out.length - 2], out[out.length - 1]], [0xff, 0xd9], "EOI");
    eq(exifOrientation(out), 1, "orientation");
    const s = Array.from(out).map((x) => String.fromCharCode(x)).join("");
    eq(s.includes("2024:05:06 07:08:09"), true, "date kept");
    eq(s.includes("JFIF"), false, "JFIF dropped");
    // ExifIFD sizes are at fixed spots: SOI 2 + APP1 header 10 bytes, then entries at 38+2 / 38+14, value at +8
    const tf = out.subarray(12);
    const u32 = (o: number) => (le ? tf[o] | (tf[o + 1] << 8) | (tf[o + 2] << 16) | (tf[o + 3] << 24) : (tf[o] << 24) | (tf[o + 1] << 16) | (tf[o + 2] << 8) | tf[o + 3]);
    eq([u32(40 + 8), u32(52 + 8)], [1200, 900], "size");
    eq(u32(8 + 2 + 24), 0, "IFD1 cut");
  }
});

t("copyExif: source without EXIF gives the output unchanged", () => {
  eq(Array.from(copyExif(canvasJpeg(), canvasJpeg(), 10, 10)), Array.from(canvasJpeg()));
});

if (failed) { console.log(`${failed} exif test(s) failed`); (globalThis as unknown as { process: { exit(n: number): void } }).process.exit(1); }
console.log("exif: all ok");
