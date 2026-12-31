/**
 * Bewegungsfotos (Google "Motion Photo", older "MicroVideo", Samsung): a short MP4 appended to the JPEG.
 * The XMP at the start says how long the video at the end is; Samsung marks it with "MotionPhoto_Data".
 * Returns where the MP4 lies in the file, or null for a normal photo. Same logic as the Gallerie app (MotionPhoto.kt).
 */
const HEAD = 256 * 1024;      // XMP sits at the start
const NEAR = 4096;            // tolerance around a slightly wrong offset

function latin1(b: Uint8Array, from: number, to: number): string {
  let s = "";
  for (let i = from; i < to; i += 8192) s += String.fromCharCode(...b.subarray(i, Math.min(to, i + 8192)));
  return s;
}

/** A plausible MP4 box "....ftyp" starting at i. */
function isMp4(b: Uint8Array, i: number): boolean {
  if (i < 2 || i + 12 > b.length) return false;
  if (b[i + 4] !== 0x66 || b[i + 5] !== 0x74 || b[i + 6] !== 0x79 || b[i + 7] !== 0x70) return false;   // "ftyp"
  const size = ((b[i] << 24) | (b[i + 1] << 16) | (b[i + 2] << 8) | b[i + 3]) >>> 0;
  return size >= 8 && size <= 4096;
}

function lengthFromXmp(xmp: string): number | null {
  const off = /MicroVideoOffset(?:="|>)(\d+)/.exec(xmp);
  if (off) return Number(off[1]);
  for (const m of xmp.matchAll(/<Container:Item\b([^>]*?)\/?>/g)) {
    const attrs = m[1];
    if (!/Item:Semantic="MotionPhoto"/.test(attrs)) continue;
    const len = /Item:Length="(\d+)"/.exec(attrs);
    if (len) return Number(len[1]);
  }
  const loose = /Item:Semantic="MotionPhoto"[^>]*?Item:Length="(\d+)"|Item:Length="(\d+)"[^>]*?Item:Semantic="MotionPhoto"/.exec(xmp);
  return loose ? Number(loose[1] ?? loose[2]) : null;
}

export function motionVideo(b: Uint8Array): { start: number; end: number } | null {
  if (b.length < 32 || b[0] !== 0xff || b[1] !== 0xd8) return null;
  const xmp = latin1(b, 0, Math.min(b.length, HEAD));
  const len = lengthFromXmp(xmp);
  if (len !== null && len > 0 && len < b.length) {
    const guess = b.length - len;
    if (isMp4(b, guess)) return { start: guess, end: b.length };
    for (let d = 1; d <= NEAR; d++) {
      if (isMp4(b, guess - d)) return { start: guess - d, end: b.length };
      if (isMp4(b, guess + d)) return { start: guess + d, end: b.length };
    }
  }
  // Samsung: "MotionPhoto_Data" right before the video (near the end)
  const at = lastIndexOf(b, MARK);
  if (at >= 0 && isMp4(b, at + MARK.length)) return { start: at + MARK.length, end: b.length };
  return null;
}

const MARK = new Uint8Array([..."MotionPhoto_Data"].map((ch) => ch.charCodeAt(0)));

function lastIndexOf(b: Uint8Array, m: Uint8Array): number {
  outer: for (let i = b.length - m.length; i >= 2; i--) {
    if (b[i] !== m[0]) continue;
    for (let j = 1; j < m.length; j++) if (b[i + j] !== m[j]) continue outer;
    return i;
  }
  return -1;
}
