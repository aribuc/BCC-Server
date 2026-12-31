/* EXIF for edited photos: read the orientation, and carry the original's EXIF (date, GPS, camera) into the new JPEG. */

interface Seg { start: number; end: number; marker: number }

/** Header segments up to the image data (SOS). */
function segments(b: Uint8Array): Seg[] {
  const out: Seg[] = [];
  if (b.length < 4 || b[0] !== 0xff || b[1] !== 0xd8) return out;
  let i = 2;
  while (i + 4 <= b.length && b[i] === 0xff) {
    const marker = b[i + 1];
    if (marker === 0xda || marker === 0xd9) break;
    const end = i + 2 + ((b[i + 2] << 8) | b[i + 3]);
    if (end > b.length) break;
    out.push({ start: i, end, marker });
    i = end;
  }
  return out;
}

const isExif = (b: Uint8Array, s: Seg) => s.marker === 0xe1 && b[s.start + 4] === 0x45 && b[s.start + 5] === 0x78 && b[s.start + 6] === 0x69 && b[s.start + 7] === 0x66;

/** Read/write helpers on the TIFF block (offsets relative to its start). */
function tiffIo(t: Uint8Array) {
  const le = t[0] === 0x49;
  const ok = (o: number, n: number) => o >= 0 && o + n <= t.length;
  const u16 = (o: number) => (!ok(o, 2) ? -1 : le ? t[o] | (t[o + 1] << 8) : (t[o] << 8) | t[o + 1]);
  const u32 = (o: number) => (!ok(o, 4) ? -1 : (le ? (t[o] | (t[o + 1] << 8) | (t[o + 2] << 16)) + t[o + 3] * 0x1000000
    : t[o] * 0x1000000 + ((t[o + 1] << 16) | (t[o + 2] << 8) | t[o + 3])));
  const w16 = (o: number, v: number) => { if (!ok(o, 2)) return; if (le) { t[o] = v & 255; t[o + 1] = v >> 8; } else { t[o] = v >> 8; t[o + 1] = v & 255; } };
  const w32 = (o: number, v: number) => {
    if (!ok(o, 4)) return;
    const b = [v >>> 24, (v >>> 16) & 255, (v >>> 8) & 255, v & 255];
    for (let k = 0; k < 4; k++) t[o + k] = le ? b[3 - k] : b[k];
  };
  /** entry offset of `tag` in the IFD at `ifd`, or -1 */
  const find = (ifd: number, tag: number) => {
    const n = u16(ifd);
    for (let k = 0; n > 0 && k < n && k < 500; k++) { const e = ifd + 2 + k * 12; if (u16(e) === tag) return e; }
    return -1;
  };
  return { u16, u32, w16, w32, find, ifd0: u32(4) };
}

/** EXIF orientation 1..8 (1 when missing or unreadable). */
export function exifOrientation(b: Uint8Array): number {
  for (const s of segments(b)) {
    if (!isExif(b, s)) continue;
    const io = tiffIo(b.subarray(s.start + 10, s.end));
    const e = io.ifd0 >= 0 ? io.find(io.ifd0, 0x0112) : -1;
    const o = e >= 0 ? io.u16(e + 8) : 1;
    return o >= 1 && o <= 8 ? o : 1;
  }
  return 1;
}

/**
 * New JPEG = `outJpeg` with the EXIF block of `srcJpeg`: orientation set to 1 (pixels are already upright), pixel size
 * set to w x h, and the embedded thumbnail (IFD1) cut off because it shows the unedited picture. The canvas' JFIF
 * segment is dropped (EXIF must come first). Without EXIF in the source, `outJpeg` is returned as is.
 */
export function copyExif(srcJpeg: Uint8Array, outJpeg: Uint8Array, w: number, h: number): Uint8Array {
  const seg = segments(srcJpeg).find((s) => isExif(srcJpeg, s));
  if (!seg || outJpeg.length < 4 || outJpeg[0] !== 0xff || outJpeg[1] !== 0xd8) return outJpeg;
  const app1 = srcJpeg.slice(seg.start, seg.end);
  const io = tiffIo(app1.subarray(10));
  if (io.ifd0 >= 0) {
    const o = io.find(io.ifd0, 0x0112);
    if (o >= 0) io.w16(o + 8, 1);
    const n = io.u16(io.ifd0);
    if (n > 0) io.w32(io.ifd0 + 2 + n * 12, 0);           // no IFD1 (old thumbnail)
    const sub = io.find(io.ifd0, 0x8769);
    const exif = sub >= 0 ? io.u32(sub + 8) : -1;
    for (const [tag, v] of [[0xa002, w], [0xa003, h]] as const) {
      const e = exif >= 0 ? io.find(exif, tag) : -1;
      if (e < 0) continue;
      if (io.u16(e + 2) === 3) io.w16(e + 8, Math.min(v, 0xffff)); else io.w32(e + 8, v);
    }
  }
  const drop = segments(outJpeg).filter((s) => s.marker === 0xe0 || isExif(outJpeg, s));
  const rest: Uint8Array[] = [];
  let i = 2;
  for (const s of drop) { rest.push(outJpeg.subarray(i, s.start)); i = s.end; }
  rest.push(outJpeg.subarray(i));
  const total = 2 + app1.length + rest.reduce((a, r) => a + r.length, 0);
  const out = new Uint8Array(total);
  out.set([0xff, 0xd8]); out.set(app1, 2);
  let p = 2 + app1.length;
  for (const r of rest) { out.set(r, p); p += r.length; }
  return out;
}
