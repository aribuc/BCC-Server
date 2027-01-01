/**
 * Names of places for photos that carry coordinates. They are looked up here in the browser, the coordinates never leave it.
 * geo.bin (1.2 MB) is only loaded when a photo needs it. It holds the place list of the Gallerie app in a smaller form:
 * place data from GeoNames (geonames.org), CC BY 4.0, changed: filtered, districts joined to their city, packed.
 */
import { useEffect, useState } from "react";
import type { Photo } from "./gallery";

const ROWS = 180, COLS = 360, STEPS = 250, KM = 111.2, MAX_KM = 50;
export interface Geo { starts: Uint32Array; la: Uint8Array; lo: Uint8Array; cc: Uint8Array; name: Uint32Array; names: string[]; codes: string }

/** Unpacks the list: cells of 1 degree, in every cell its places (1/250 degree, country, name). */
export function readGeo(b: Uint8Array): Geo {
  const v = new DataView(b.buffer, b.byteOffset, b.byteLength), text = new TextDecoder();
  if (text.decode(b.subarray(0, 7)) !== "BCCGEO1") throw new Error("The list of places is damaged");
  const n = v.getUint32(8, true), codeCount = v.getUint32(12, true);
  let at = 20;
  const part = (len: number) => b.subarray(at, (at += len));
  const codes = text.decode(part(codeCount * 2)), low = part(ROWS * COLS), high = part(ROWS * COLS);
  const starts = new Uint32Array(ROWS * COLS + 1);
  for (let i = 0; i < ROWS * COLS; i++) starts[i + 1] = starts[i] + low[i] + high[i] * 256;
  const la = part(n), lo = part(n), cc = part(n), r0 = part(n), r1 = part(n), r2 = part(n), name = new Uint32Array(n);
  let next = 0;
  for (let i = 0; i < n; i++) { const back = r0[i] | (r1[i] << 8) | (r2[i] << 16); name[i] = back ? next - back : next++; }
  return { starts, la, lo, cc, name, names: text.decode(b.subarray(at)).split("\n"), codes };
}

/** Index of the nearest place within 50 km, -1 if there is none. */
export function nearest(g: Geo, lat: number, lon: number): number {
  const cos = Math.max(0.01, Math.cos((lat * Math.PI) / 180)), dLat = MAX_KM / KM, dLon = Math.min(179, dLat / cos);
  let best = -1, dist = MAX_KM * MAX_KM;
  const c0 = Math.floor(lon - dLon), c1 = Math.floor(lon + dLon);
  for (let r = Math.max(-90, Math.floor(lat - dLat)); r <= Math.min(89, Math.floor(lat + dLat)); r++)
    for (let c = c0; c <= c1; c++) {
      const cell = (r + 90) * COLS + ((c + 180 + COLS) % COLS);
      for (let i = g.starts[cell]; i < g.starts[cell + 1]; i++) {
        const y = (r + (g.la[i] + 0.5) / STEPS - lat) * KM, x = (c + (g.lo[i] + 0.5) / STEPS - lon) * KM * cos, q = x * x + y * y;
        if (q < dist) { dist = q; best = i; }
      }
    }
  return best;
}

export interface Place { name: string; land: string }
let geo: Geo | null = null, loading: Promise<void> | null = null, version = 0;
const found = new Map<string, Place | null>();
const listeners = new Set<() => void>();
const located = (p: Photo) => p.lat !== undefined && p.lon !== undefined && (p.lat !== 0 || p.lon !== 0);

let lands: { of: (code: string) => string | undefined } | null = null;
function land(code: string): string {
  try { return (lands ??= new Intl.DisplayNames(["en"], { type: "region" })).of(code) ?? ""; } catch { return ""; }
}
function geoOf(p: Photo): Place | null {
  if (!geo || !located(p)) return null;
  const key = `${Math.round(p.lat! * 200)},${Math.round(p.lon! * 200)}`;       // about 500 m
  let f = found.get(key);
  if (f === undefined) {
    const i = nearest(geo, p.lat!, p.lon!);
    f = i < 0 ? null : { name: geo.names[geo.name[i]], land: land(geo.codes.slice(geo.cc[i] * 2, geo.cc[i] * 2 + 2)) };
    found.set(key, f);
  }
  return f;
}
/** What the person wrote themselves comes first. */
export const placeOf = (p: Photo): string | undefined => p.place || geoOf(p)?.name;
export const landOf = (p: Photo): string | undefined => geoOf(p)?.land || undefined;

async function load() {
  const r = await fetch(new URL("./geo.bin", import.meta.url));
  if (!r.ok || !r.body) throw new Error(String(r.status));
  // packed by us, so it is small whatever the server does with the type
  geo = readGeo(new Uint8Array(await new Response(r.body.pipeThrough(new DecompressionStream("gzip"))).arrayBuffer()));
}
/** Loads the list when one of the photos needs it. The number changes when names become known; -1 while they are loading. */
export function usePlaces(photos: Photo[]): number {
  const [, draw] = useState(0);
  const need = !geo && photos.some((p) => !p.place && located(p));
  useEffect(() => {
    const on = () => draw((n) => n + 1);
    listeners.add(on);
    if (need) {
      loading ??= load().catch(() => { /* offline or an old browser: photos stay without a place */ }).then(() => { version++; listeners.forEach((f) => f()); });
    }
    return () => { listeners.delete(on); };
  }, [need]);
  return need && !version ? -1 : version;
}
