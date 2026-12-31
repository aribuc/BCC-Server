#!/usr/bin/env python3
"""Builds assets/geo/places.bin for src/geo.rs (offline reverse geocoding).

Inputs (download once, see assets/geo/README.md):
  cities1000.txt, admin1CodesASCII.txt         https://download.geonames.org/export/dump/
  alt_de.txt  (German rows of alternateNamesV2.txt, isolanguage == "de")
  ne_10m_admin_0_countries.geojson             Natural Earth (public domain)

Usage: python3 -I tools/geo_preprocess.py <input-dir> <output-file>

Binary layout (little endian), must match src/geo.rs:
  0   magic b"MSGEO\\0\\x01\\0"
  8   u32 n_places, u32 n_admin1, u32 n_countries, u32 strings_len, u32 n_runs, u32 reserved
  32  cell offsets: (180*360 + 1) x u32 (places sorted by 1-degree cell)
      places: n_places x 20 bytes: f32 lat, f32 lon, u32 name, u32 city, u16 admin1, [u8;2] country
      admin1 names: n_admin1 x u32 string offset (index 0 = no region)
      raster countries: n_countries x [u8;2] (index 0 = none)
      raster rows: (1800 + 1) x u32 run offsets, 0.1 degree rows from -90 to 90
      raster runs: n_runs x (u16 start column, u8 country index, u8 pad)
      strings: u8 length + UTF-8 bytes
"""

import json
import math
import re
import struct
import sys
import unicodedata
from collections import defaultdict

MAGIC = b"MSGEO\x00\x01\x00"
CELL_ROWS, CELL_COLS = 180, 360
RASTER_RES = 10  # cells per degree
RASTER_ROWS, RASTER_COLS = 180 * RASTER_RES, 360 * RASTER_RES
SKIP_FEATURES = {"PPLH", "PPLQ", "PPLW", "PPLCH"}
GERMAN_COUNTRIES = {"DE", "AT", "CH", "LI", "LU"}
PARENT_RADIUS_KM = 25.0
# Well-known German exonyms where GeoNames marks another name as preferred.
EXONYMS = {1816670: "Peking"}
# Plain PPL places this close to a much bigger city are treated as its districts
# (Královské Vinohrady → Prag): parent pop >= BIG_CITY_POP and >= 10x, d <= 0.25*sqrt(pop/1000) km.
BIG_CITY_POP = 500000
BIG_CITY_MAX_KM = 15.0
NUMBERED_DISTRICT = re.compile(r"^(.+?)\s+\d")

# Natural Earth units without ISO code -> country shown to the user (None = leave empty).
NE_OVERRIDES = {"ESB": "CY", "WSB": "CY", "CYN": "CY", "CNM": "CY", "SOL": "SO", "USG": "CU"}


def fold(text):
    text = unicodedata.normalize("NFKD", text)
    return "".join(c for c in text if not unicodedata.combining(c)).lower().replace("ł", "l")


def load_german_names(path):
    """geonameid -> list of (name, preferred, short) without historic/colloquial names."""
    names = defaultdict(list)
    with open(path, encoding="utf-8") as f:
        for line in f:
            p = line.rstrip("\n").split("\t")
            if len(p) < 8 or p[2] != "de":
                continue
            if p[6] == "1" or p[7] == "1":  # colloquial, historic
                continue
            names[int(p[1])].append((p[3], p[4] == "1", p[5] == "1"))
    return names


def pick_german(candidates, prefer_short):
    if not candidates:
        return None
    if prefer_short:
        order = [c for c in candidates if c[2] and c[1]] + [c for c in candidates if c[2]]
        order += [c for c in candidates if c[1]] + candidates
    else:
        order = [c for c in candidates if c[1] and not c[2]] + [c for c in candidates if c[1]]
        order += [c for c in candidates if not c[2]] + candidates
    return order[0][0]


def localized(name, german):
    # Same name up to diacritics: keep whichever spelling has them (Wrocław vs. Wroclaw,
    # Zurich vs. Zürich).
    if not german:
        return name
    if fold(german) == fold(name):
        return name if not name.isascii() else german
    return german


def haversine_km(lat1, lon1, lat2, lon2):
    p1, p2 = math.radians(lat1), math.radians(lat2)
    dp, dl = p2 - p1, math.radians(lon2 - lon1)
    a = math.sin(dp / 2) ** 2 + math.cos(p1) * math.cos(p2) * math.sin(dl / 2) ** 2
    return 2 * 6371.0 * math.asin(min(1.0, math.sqrt(a)))


def rasterize(geojson_path):
    with open(geojson_path, encoding="utf-8") as f:
        data = json.load(f)
    grid = bytearray(RASTER_ROWS * RASTER_COLS)
    codes = [b"\x00\x00"]
    index_of = {}
    vertices = []
    for feature in data["features"]:
        props = feature["properties"]
        code = props.get("ISO_A2_EH") or props.get("ISO_A2")
        if not code or code == "-99":
            code = NE_OVERRIDES.get(props.get("ADM0_A3"))
        if not code:
            continue
        if code not in index_of:
            index_of[code] = len(codes)
            codes.append(code.encode("ascii"))
        idx = index_of[code]
        geom = feature["geometry"]
        polys = geom["coordinates"] if geom["type"] == "MultiPolygon" else [geom["coordinates"]]
        for poly in polys:
            crossings = defaultdict(list)
            for ring in poly:
                for (x1, y1), (x2, y2) in zip(ring, ring[1:] + ring[:1]):
                    vertices.append((x1, y1, idx))
                    if y1 == y2:
                        continue
                    lo, hi = min(y1, y2), max(y1, y2)
                    r0 = math.ceil((lo + 90) * RASTER_RES - 0.5)
                    r1 = math.ceil((hi + 90) * RASTER_RES - 0.5)  # exclusive
                    for r in range(max(r0, 0), min(r1, RASTER_ROWS)):
                        yc = -90 + (r + 0.5) / RASTER_RES
                        x = x1 + (yc - y1) * (x2 - x1) / (y2 - y1)
                        crossings[r].append(x)
            for r, xs in crossings.items():
                xs.sort()
                base = r * RASTER_COLS
                for a, b in zip(xs[0::2], xs[1::2]):
                    c0 = max(math.ceil((a + 180) * RASTER_RES - 0.5), 0)
                    c1 = min(math.floor((b + 180) * RASTER_RES - 0.5), RASTER_COLS - 1)
                    for c in range(c0, c1 + 1):
                        if grid[base + c] == 0:
                            grid[base + c] = idx
    # Tiny islands narrower than a cell: burn their vertices into empty cells.
    for x, y, idx in vertices:
        r = min(max(int((y + 90) * RASTER_RES), 0), RASTER_ROWS - 1)
        c = min(max(int((x + 180) * RASTER_RES), 0), RASTER_COLS - 1)
        if grid[r * RASTER_COLS + c] == 0:
            grid[r * RASTER_COLS + c] = idx
    rows, runs = [0], []
    for r in range(RASTER_ROWS):
        prev = None
        base = r * RASTER_COLS
        for c in range(RASTER_COLS):
            v = grid[base + c]
            if v != prev:
                runs.append((c, v))
                prev = v
        rows.append(len(runs))
    return codes, rows, runs


def main():
    src, out = sys.argv[1], sys.argv[2]
    german = load_german_names(f"{src}/alt_de.txt")

    admin1 = {}
    with open(f"{src}/admin1CodesASCII.txt", encoding="utf-8") as f:
        for line in f:
            p = line.rstrip("\n").split("\t")
            name = p[1]
            admin1[p[0]] = localized(name, pick_german(german.get(int(p[3]), []), True))

    raw = []
    with open(f"{src}/cities1000.txt", encoding="utf-8") as f:
        for line in f:
            p = line.rstrip("\n").split("\t")
            if p[7] in SKIP_FEATURES:
                continue
            gid, name, lat, lon, fcode, cc, a1 = int(p[0]), p[1], float(p[4]), float(p[5]), p[7], p[8], p[10]
            pop = int(p[14] or 0)
            if len(cc) != 2:
                continue
            south_tyrol = cc == "IT" and a1 == "17"
            if cc in GERMAN_COUNTRIES or south_tyrol or pop >= 50000 or fcode == "PPLC":
                name = EXONYMS.get(gid) or localized(name, pick_german(german.get(gid, []), False))
            raw.append(dict(name=name, orig=p[1], lat=lat, lon=lon, fcode=fcode, cc=cc, a1=a1, pop=pop))

    # Districts report the city they belong to. A district is a PPLX place, or a place named
    # "<city> <number>..." (Paris 04 Hôtel-de-Ville, Marseille 13) next to that bigger city.
    # Parent: the non-district place of the same country/admin1 with the strongest pull pop/d^2
    # within PARENT_RADIUS_KM (for numbered districts: the place with exactly that name).
    def numbered_prefix(pl):
        m = NUMBERED_DISTRICT.match(pl["orig"])
        return m.group(1) if m else None

    buckets = defaultdict(list)
    for i, pl in enumerate(raw):
        if pl["fcode"] != "PPLX" and numbered_prefix(pl) is None:
            buckets[(int(math.floor(pl["lat"] * 2)), int(math.floor(pl["lon"] * 2)))].append(i)
    for pl in raw:
        pl["city"] = pl["name"]
        prefix = None if pl["fcode"] == "PPLX" else numbered_prefix(pl)
        if pl["fcode"] != "PPLX" and prefix is None:
            continue
        by, bx = int(math.floor(pl["lat"] * 2)), int(math.floor(pl["lon"] * 2))
        best, best_score = None, 0.0
        for dy in (-1, 0, 1):
            for dx in (-1, 0, 1):
                for j in buckets.get((by + dy, bx + dx), []):
                    c = raw[j]
                    if c["cc"] != pl["cc"] or c["a1"] != pl["a1"] or c["pop"] <= pl["pop"]:
                        continue
                    if prefix is not None and c["orig"] != prefix:
                        continue
                    d = haversine_km(pl["lat"], pl["lon"], c["lat"], c["lon"])
                    if d > PARENT_RADIUS_KM:
                        continue
                    score = c["pop"] / max(d, 1.0) ** 2
                    if score > best_score:
                        best, best_score = c, score
        if best is not None:
            pl["city"] = best["name"]

    big = [i for i, pl in enumerate(raw) if pl["pop"] >= BIG_CITY_POP and pl["fcode"] != "PPLX"]
    big_buckets = defaultdict(list)
    for i in big:
        big_buckets[(int(math.floor(raw[i]["lat"] * 2)), int(math.floor(raw[i]["lon"] * 2)))].append(i)
    for pl in raw:
        if pl["fcode"] != "PPL" or pl["city"] != pl["name"]:
            continue
        by, bx = int(math.floor(pl["lat"] * 2)), int(math.floor(pl["lon"] * 2))
        best = None
        for dy in (-1, 0, 1):
            for dx in (-1, 0, 1):
                for j in big_buckets.get((by + dy, bx + dx), []):
                    c = raw[j]
                    if c is pl or c["cc"] != pl["cc"] or c["a1"] != pl["a1"] or c["pop"] < 10 * pl["pop"]:
                        continue
                    reach = min(BIG_CITY_MAX_KM, 0.25 * math.sqrt(c["pop"] / 1000))
                    if haversine_km(pl["lat"], pl["lon"], c["lat"], c["lon"]) > reach:
                        continue
                    if best is None or c["pop"] > best["pop"]:
                        best = c
        if best is not None:
            pl["city"] = best["name"]

    strings = bytearray()
    string_offsets = {}

    def intern(s):
        if s in string_offsets:
            return string_offsets[s]
        b = s.encode("utf-8")
        while len(b) > 255:
            s = s[:-1]
            b = s.encode("utf-8")
        off = len(strings)
        strings.append(len(b))
        strings.extend(b)
        string_offsets[s] = off
        return off

    intern("")
    admin_index = {"": 0}
    admin_names = [0]
    for pl in raw:
        key = f"{pl['cc']}.{pl['a1']}"
        if key not in admin1:
            pl["admin"] = 0
            continue
        if key not in admin_index:
            admin_index[key] = len(admin_names)
            admin_names.append(intern(admin1[key]))
        pl["admin"] = admin_index[key]
    assert len(admin_names) < 65536

    def cell_of(pl):
        r = min(max(int(math.floor(pl["lat"] + 90)), 0), CELL_ROWS - 1)
        c = min(max(int(math.floor(pl["lon"] + 180)), 0), CELL_COLS - 1)
        return r * CELL_COLS + c

    raw.sort(key=lambda pl: (cell_of(pl), pl["lat"], pl["lon"]))
    cell_offsets = [0] * (CELL_ROWS * CELL_COLS + 1)
    for pl in raw:
        cell_offsets[cell_of(pl) + 1] += 1
    for i in range(1, len(cell_offsets)):
        cell_offsets[i] += cell_offsets[i - 1]

    places = bytearray()
    for pl in raw:
        places += struct.pack("<ffIIH2s", pl["lat"], pl["lon"], intern(pl["name"]), intern(pl["city"]),
                              pl["admin"], pl["cc"].encode("ascii"))

    codes, rows, runs = rasterize(f"{src}/ne_10m_admin_0_countries.geojson")
    assert len(codes) < 256

    blob = bytearray(MAGIC)
    blob += struct.pack("<6I", len(raw), len(admin_names), len(codes), len(strings), len(runs), 0)
    blob += struct.pack(f"<{len(cell_offsets)}I", *cell_offsets)
    blob += places
    blob += struct.pack(f"<{len(admin_names)}I", *admin_names)
    blob += b"".join(codes)
    blob += struct.pack(f"<{len(rows)}I", *rows)
    for c, v in runs:
        blob += struct.pack("<HBB", c, v, 0)
    blob += strings
    with open(out, "wb") as f:
        f.write(blob)
    print(f"places={len(raw)} admin1={len(admin_names)} countries={len(codes) - 1} runs={len(runs)} "
          f"strings={len(strings)} total={len(blob)} bytes")
    print("raster codes:", ",".join(c.decode() for c in codes[1:]))


if __name__ == "__main__":
    main()
