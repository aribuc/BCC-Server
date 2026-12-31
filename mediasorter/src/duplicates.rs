//! Duplicate and similar-image detection.
//!
//! * [`content_hash`] – SHA-256 over the file bytes (exact duplicates; also the file identity
//!   the NAS photo API expects, see docs/photo-api.md).
//! * [`perceptual_hash`] – 64-bit dHash on a 9x8 grayscale downscale (similar images).
//! * [`find_groups`] – exact groups first, then similar groups (connected components of the
//!   "Hamming distance <= max_distance" graph) found via multi-index hashing.
//! * [`similar_to`] – all items near one hash, nearest first.

use std::{
    collections::{HashMap, HashSet},
    fs::File,
    io::Read,
    path::Path,
};

use anyhow::{Context, Result};
use image::{imageops::FilterType, DynamicImage, GenericImageView};
use sha2::{Digest, Sha256};

/// SHA-256 of the file content as lowercase hex (64 characters). Streams the file.
pub fn content_hash(path: &Path) -> Result<String> {
    let mut file = File::open(path)
        .with_context(|| format!("Datei konnte nicht geöffnet werden: {}", path.display()))?;
    let mut hasher = Sha256::new();
    let mut buffer = vec![0u8; 256 * 1024];
    loop {
        let read = match file.read(&mut buffer) {
            Ok(0) => break,
            Ok(read) => read,
            Err(error) if error.kind() == std::io::ErrorKind::Interrupted => continue,
            Err(error) => {
                return Err(error).with_context(|| {
                    format!("Datei konnte nicht gelesen werden: {}", path.display())
                })
            }
        };
        hasher.update(&buffer[..read]);
    }
    Ok(format!("{:x}", hasher.finalize()))
}

/// Difference hash (dHash): the image is reduced to 9x8 grayscale with area-like
/// (triangle) filtering in floating point; bit `y * 8 + x` is set when pixel `(x, y)` is
/// brighter than its right neighbour `(x + 1, y)` (flat areas give 0 bits).
///
/// Robust against resizing, recompression and mild colour changes; not against rotation,
/// mirroring or cropping. The caller should pass the image already EXIF-oriented.
pub fn perceptual_hash(image: &DynamicImage) -> u64 {
    let (width, height) = image.dimensions();
    if width == 0 || height == 0 {
        return 0;
    }
    // Big images are first reduced (fast area averaging) so that the float conversion and
    // the final filter stay cheap. 256 px keeps plenty of detail for a 9x8 result. Each axis
    // is clamped on its own (the 9x8 target ignores the aspect ratio anyway), so extreme
    // panoramas keep their vertical detail instead of collapsing to 2–3 rows.
    let reduced;
    let source = if width > 512 || height > 512 {
        reduced = image.thumbnail_exact(width.min(256), height.min(256));
        &reduced
    } else {
        image
    };
    let gray = source.to_luma32f();
    let small = image::imageops::resize(&gray, 9, 8, FilterType::Triangle);
    let mut hash = 0u64;
    for y in 0..8 {
        for x in 0..8 {
            let left = small.get_pixel(x, y).0[0];
            let right = small.get_pixel(x + 1, y).0[0];
            // The epsilon (≈ 0.03 grey levels) keeps flat areas stable against float noise.
            if left > right + 1e-4 {
                hash |= 1 << (y * 8 + x);
            }
        }
    }
    hash
}

/// Number of differing bits.
pub fn hamming(a: u64, b: u64) -> u32 {
    (a ^ b).count_ones()
}

/// A set of media that are exact copies (`exact`) or visually similar.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DuplicateGroup {
    /// Sorted ascending, at least two entries.
    pub ids: Vec<i64>,
    pub exact: bool,
}

/// Groups `(id, content_hash, phash)` items.
///
/// 1. Items with the same content hash form exact groups.
/// 2. All remaining items with a perceptual hash are linked when their Hamming distance is
///    `<= max_distance`; every connected component with at least two items becomes a similar
///    group (so grouping is transitive).
///
/// Every id appears in at most one group (duplicate ids in the input are ignored after
/// their first occurrence). Groups are sorted by size descending, exact before similar on
/// ties, then by smallest id.
///
/// CPU-bound and blocking: call it from a background thread. With 8192 or more distinct
/// perceptual hashes the similarity search uses up to 8 scoped worker threads internally.
pub fn find_groups(
    items: &[(i64, Option<&str>, Option<u64>)],
    max_distance: u32,
) -> Vec<DuplicateGroup> {
    let mut seen = HashSet::with_capacity(items.len());
    let items: Vec<_> = items.iter().filter(|item| seen.insert(item.0)).collect();

    let mut groups = Vec::new();

    // Exact groups.
    let mut by_hash: HashMap<&str, Vec<i64>> = HashMap::new();
    for (id, hash, _) in &items {
        if let Some(hash) = hash.filter(|hash| !hash.is_empty()) {
            by_hash.entry(hash).or_default().push(*id);
        }
    }
    let mut in_exact = HashSet::new();
    for (_, mut ids) in by_hash {
        if ids.len() >= 2 {
            ids.sort_unstable();
            in_exact.extend(ids.iter().copied());
            groups.push(DuplicateGroup { ids, exact: true });
        }
    }

    // Similar groups among the rest.
    let candidates: Vec<(i64, u64)> = items
        .iter()
        .filter(|(id, _, _)| !in_exact.contains(id))
        .filter_map(|(id, _, phash)| phash.map(|phash| (*id, phash)))
        .collect();
    for mut ids in similar_components(&candidates, max_distance) {
        ids.sort_unstable();
        groups.push(DuplicateGroup { ids, exact: false });
    }

    groups.sort_by(|a, b| {
        b.ids
            .len()
            .cmp(&a.ids.len())
            .then(b.exact.cmp(&a.exact))
            .then(a.ids[0].cmp(&b.ids[0]))
    });
    groups
}

/// All items within `max_distance` of `target`, sorted by distance, then id.
pub fn similar_to(target: u64, items: &[(i64, u64)], max_distance: u32) -> Vec<(i64, u32)> {
    let mut result: Vec<(i64, u32)> = items
        .iter()
        .filter_map(|&(id, hash)| {
            let distance = hamming(target, hash);
            (distance <= max_distance).then_some((id, distance))
        })
        .collect();
    result.sort_unstable_by_key(|&(id, distance)| (distance, id));
    result
}

/// Connected components (size >= 2) of the graph "Hamming distance <= max_distance".
fn similar_components(items: &[(i64, u64)], max_distance: u32) -> Vec<Vec<i64>> {
    if items.len() < 2 {
        return Vec::new();
    }
    // Identical hashes are merged first; this also keeps buckets small when many images
    // share one hash (e.g. uniformly black frames).
    let mut unique_index: HashMap<u64, u32> = HashMap::with_capacity(items.len());
    let mut unique: Vec<u64> = Vec::new();
    let mut members: Vec<Vec<i64>> = Vec::new();
    for &(id, hash) in items {
        let index = *unique_index.entry(hash).or_insert_with(|| {
            unique.push(hash);
            members.push(Vec::new());
            (unique.len() - 1) as u32
        });
        members[index as usize].push(id);
    }

    let mut sets = UnionFind::new(unique.len());
    if max_distance >= 64 {
        for index in 1..unique.len() {
            sets.union(0, index);
        }
    } else if unique.len() > 1 {
        link_similar(&unique, max_distance, &mut sets);
    }

    let mut components: HashMap<usize, Vec<i64>> = HashMap::new();
    for (index, ids) in members.into_iter().enumerate() {
        components.entry(sets.find(index)).or_default().extend(ids);
    }
    components
        .into_values()
        .filter(|ids| ids.len() >= 2)
        .collect()
}

/// Below this many distinct hashes the search runs on the calling thread only.
const PARALLEL_MIN_HASHES: usize = 8192;
/// Upper bound for worker threads of one search.
const MAX_THREADS: usize = 8;

/// Unions every pair of `hashes` within `max_distance` (< 64) into `sets`.
///
/// Large inputs are split over a few scoped worker threads; each keeps its own union-find
/// (bounded memory, no edge lists), which is merged into `sets` at the end.
fn link_similar(hashes: &[u64], max_distance: u32, sets: &mut UnionFind) {
    let index = MultiIndex::build(hashes, max_distance);
    let link_range = |range: std::ops::Range<usize>, sets: &mut UnionFind| {
        for i in range {
            let hash = hashes[i];
            index.for_each_candidate(hash, |j, other| {
                if j as usize > i && hamming(hash, other) <= max_distance {
                    sets.union(i, j as usize);
                }
            });
        }
    };

    let threads = if hashes.len() >= PARALLEL_MIN_HASHES {
        std::thread::available_parallelism()
            .map_or(1, usize::from)
            .min(MAX_THREADS)
    } else {
        1
    };
    if threads <= 1 {
        link_range(0..hashes.len(), sets);
        return;
    }
    // Small interleaved blocks balance the work (queries cost about the same everywhere,
    // but clustered regions produce more unions).
    const BLOCK: usize = 512;
    let partial: Vec<UnionFind> = std::thread::scope(|scope| {
        let workers: Vec<_> = (0..threads)
            .map(|worker| {
                let link_range = &link_range;
                scope.spawn(move || {
                    let mut local = UnionFind::new(hashes.len());
                    let mut start = worker * BLOCK;
                    while start < hashes.len() {
                        link_range(start..(start + BLOCK).min(hashes.len()), &mut local);
                        start += threads * BLOCK;
                    }
                    local
                })
            })
            .collect();
        workers
            .into_iter()
            .map(|worker| {
                worker
                    .join()
                    .unwrap_or_else(|panic| std::panic::resume_unwind(panic))
            })
            .collect()
    });
    for mut local in partial {
        for node in 0..hashes.len() {
            let root = local.find(node);
            if root != node {
                sets.union(node, root);
            }
        }
    }
}

struct UnionFind {
    parent: Vec<u32>,
    rank: Vec<u8>,
}

impl UnionFind {
    fn new(len: usize) -> Self {
        Self {
            parent: (0..len as u32).collect(),
            rank: vec![0; len],
        }
    }

    fn find(&mut self, mut node: usize) -> usize {
        while self.parent[node] as usize != node {
            let grandparent = self.parent[self.parent[node] as usize];
            self.parent[node] = grandparent;
            node = grandparent as usize;
        }
        node
    }

    fn union(&mut self, a: usize, b: usize) {
        let (a, b) = (self.find(a), self.find(b));
        if a == b {
            return;
        }
        match self.rank[a].cmp(&self.rank[b]) {
            std::cmp::Ordering::Less => self.parent[a] = b as u32,
            std::cmp::Ordering::Greater => self.parent[b] = a as u32,
            std::cmp::Ordering::Equal => {
                self.parent[b] = a as u32;
                self.rank[a] += 1;
            }
        }
    }
}

/// Multi-index hashing: the 64 bits are split into `m` chunks and `d = m * r + a`
/// (`0 <= a < m`). If two hashes differ in at most `d` bits, then one of `a + 1` chosen
/// chunks differs in at most `r` bits, or one of the other `m - a - 1` chunks differs in at
/// most `r - 1` bits (otherwise the total would be at least `(a + 1)(r + 1) + (m - a - 1) r
/// = d + 1`). So each chunk table is probed with all values within its radius; chunks with
/// radius `-1` (`r = 0`) are not needed at all.
struct MultiIndex {
    chunks: Vec<Chunk>,
}

struct Chunk {
    shift: u32,
    mask: u64,
    /// XOR patterns with popcount <= radius over the chunk width.
    probes: Vec<u64>,
    table: Table,
}

enum Table {
    /// CSR layout: entries of key `k` are `entries[offsets[k]..offsets[k + 1]]`.
    Dense {
        offsets: Vec<u32>,
        entries: Vec<(u64, u32)>,
    },
    Sparse(HashMap<u64, Vec<(u64, u32)>>),
}

impl Table {
    fn bucket(&self, key: u64) -> &[(u64, u32)] {
        match self {
            Table::Dense { offsets, entries } => {
                let key = key as usize;
                &entries[offsets[key] as usize..offsets[key + 1] as usize]
            }
            Table::Sparse(map) => map.get(&key).map_or(&[], Vec::as_slice),
        }
    }
}

const DENSE_MAX_BITS: u32 = 20;
/// Relative cost of a hash-map probe compared to a dense-array probe.
const SPARSE_PROBE_COST: f64 = 4.0;

/// Chunk layout for `count` chunks: `(bits, radius)` per chunk, low bits first; `None`
/// means the chunk need not be probed.
fn chunk_plan(count: u32, max_distance: u32) -> Vec<(u32, Option<u32>)> {
    let base = 64 / count;
    let extra = 64 % count;
    let radius = max_distance / count;
    let full_radius = max_distance % count + 1;
    (0..count)
        .map(|chunk| {
            // The wider chunks (first `extra`) get the smaller radius where possible.
            let bits = base + u32::from(chunk < extra);
            let chunk_radius = if chunk >= count - full_radius {
                Some(radius)
            } else {
                radius.checked_sub(1)
            };
            (bits, chunk_radius)
        })
        .collect()
}

impl MultiIndex {
    fn build(hashes: &[u64], max_distance: u32) -> Self {
        Self::with_chunk_count(
            hashes,
            max_distance,
            choose_chunk_count(hashes.len(), max_distance),
        )
    }

    fn with_chunk_count(hashes: &[u64], max_distance: u32, chunk_count: u32) -> Self {
        let plan = chunk_plan(chunk_count, max_distance);
        let mut shift = 0;
        let mut chunks = Vec::with_capacity(plan.len());
        for (bits, radius) in plan {
            let chunk_shift = shift;
            shift += bits;
            let Some(radius) = radius else {
                continue;
            };
            let mask = if bits == 64 {
                u64::MAX
            } else {
                (1u64 << bits) - 1
            };
            let keyed = hashes
                .iter()
                .enumerate()
                .map(|(index, &hash)| ((hash >> chunk_shift) & mask, (hash, index as u32)));
            let table = if bits <= DENSE_MAX_BITS {
                let size = 1usize << bits;
                let mut offsets = vec![0u32; size + 1];
                for (key, _) in keyed.clone() {
                    offsets[key as usize + 1] += 1;
                }
                for index in 1..=size {
                    offsets[index] += offsets[index - 1];
                }
                let mut fill = offsets.clone();
                let mut entries = vec![(0u64, 0u32); hashes.len()];
                for (key, entry) in keyed {
                    let slot = &mut fill[key as usize];
                    entries[*slot as usize] = entry;
                    *slot += 1;
                }
                Table::Dense { offsets, entries }
            } else {
                let mut map: HashMap<u64, Vec<(u64, u32)>> = HashMap::new();
                for (key, entry) in keyed {
                    map.entry(key).or_default().push(entry);
                }
                Table::Sparse(map)
            };
            chunks.push(Chunk {
                shift: chunk_shift,
                mask,
                probes: probes(bits, radius),
                table,
            });
        }
        Self { chunks }
    }

    /// Calls `visit(index, hash)` for every stored entry that may be within the distance
    /// (may repeat; the caller verifies the distance).
    fn for_each_candidate(&self, hash: u64, mut visit: impl FnMut(u32, u64)) {
        for chunk in &self.chunks {
            let key = (hash >> chunk.shift) & chunk.mask;
            for probe in &chunk.probes {
                for &(other, index) in chunk.table.bucket(key ^ probe) {
                    visit(index, other);
                }
            }
        }
    }
}

/// Number of bit patterns of width `bits` with popcount <= `radius`.
fn ball_size(bits: u32, radius: u32) -> f64 {
    let mut total = 0.0;
    let mut binomial = 1.0;
    for k in 0..=radius.min(bits) {
        total += binomial;
        binomial = binomial * f64::from(bits - k) / f64::from(k + 1);
    }
    total
}

/// Picks the chunk count minimising probes + expected bucket hits (uniform-hash model).
fn choose_chunk_count(len: usize, max_distance: u32) -> u32 {
    let len = len as f64;
    let mut best = (f64::INFINITY, 1);
    for count in 1..=16u32 {
        let mut cost = 0.0;
        let mut feasible = true;
        for (bits, radius) in chunk_plan(count, max_distance) {
            let Some(radius) = radius else {
                continue;
            };
            let probes = ball_size(bits, radius);
            if probes > 2_000_000.0 {
                feasible = false;
                break;
            }
            let probe_cost = if bits <= DENSE_MAX_BITS {
                1.0
            } else {
                SPARSE_PROBE_COST
            };
            cost += probes * (probe_cost + len / 2f64.powi(bits as i32));
        }
        if feasible && cost < best.0 {
            best = (cost, count);
        }
    }
    best.1
}

fn probes(bits: u32, radius: u32) -> Vec<u64> {
    fn extend(result: &mut Vec<u64>, pattern: u64, start: u32, bits: u32, left: u32) {
        if left == 0 {
            return;
        }
        for bit in start..bits {
            let next = pattern | (1u64 << bit);
            result.push(next);
            extend(result, next, bit + 1, bits, left - 1);
        }
    }
    let mut result = vec![0];
    extend(&mut result, 0, 0, bits, radius.min(bits));
    result
}

#[cfg(test)]
mod tests {
    use super::*;
    use image::{codecs::jpeg::JpegEncoder, ImageReader, RgbImage};
    use std::io::Cursor;

    fn temp_dir(name: &str) -> std::path::PathBuf {
        let dir =
            std::env::temp_dir().join(format!("mediasorter-dup-{name}-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        dir
    }

    struct XorShift(u64);
    impl XorShift {
        fn next(&mut self) -> u64 {
            self.0 ^= self.0 << 13;
            self.0 ^= self.0 >> 7;
            self.0 ^= self.0 << 17;
            self.0
        }
        fn flip_bits(&mut self, hash: u64, count: u32) -> u64 {
            let mut flipped = 0u64;
            while flipped.count_ones() < count {
                flipped |= 1 << (self.next() % 64);
            }
            hash ^ flipped
        }
    }

    /// Smooth synthetic "photo": gradients plus a few soft blobs.
    fn synthetic(width: u32, height: u32, seed: u32) -> DynamicImage {
        let s = seed as f32;
        let blobs = [
            (0.3 + 0.1 * (s * 1.3).sin(), 0.4, 0.18, [220.0, 60.0, 40.0]),
            (0.7, 0.3 + 0.2 * (s * 0.7).cos(), 0.12, [30.0, 200.0, 90.0]),
            (0.55, 0.75, 0.2 + 0.05 * s.sin(), [40.0, 80.0, 230.0]),
        ];
        let image = RgbImage::from_fn(width, height, |x, y| {
            let u = x as f32 / width as f32;
            let v = y as f32 / height as f32;
            let mut rgb = if seed.is_multiple_of(2) {
                [
                    255.0 * u,
                    128.0 + 100.0 * (6.0 * v + s).sin(),
                    255.0 * (1.0 - v),
                ]
            } else {
                [
                    255.0 * (1.0 - u) * v,
                    128.0 + 100.0 * (9.0 * u - s).cos(),
                    200.0 * u,
                ]
            };
            for (bx, by, radius, color) in blobs {
                let d2 = ((u - bx).powi(2) + (v - by).powi(2)) / (radius * radius);
                let weight = (-d2).exp();
                for (channel, target) in rgb.iter_mut().zip(color) {
                    *channel = *channel * (1.0 - weight) + target * weight;
                }
            }
            image::Rgb(rgb.map(|value| value.clamp(0.0, 255.0) as u8))
        });
        DynamicImage::ImageRgb8(image)
    }

    fn jpeg_roundtrip(image: &DynamicImage, quality: u8) -> DynamicImage {
        let mut bytes = Vec::new();
        image
            .to_rgb8()
            .write_with_encoder(JpegEncoder::new_with_quality(&mut bytes, quality))
            .unwrap();
        ImageReader::new(Cursor::new(&bytes))
            .with_guessed_format()
            .unwrap()
            .decode()
            .unwrap()
    }

    #[test]
    fn content_hash_identical_and_different_files() {
        let dir = temp_dir("content");
        let data: Vec<u8> = (0..1_000_000u32).map(|i| (i * 31 % 251) as u8).collect();
        let a = dir.join("a.jpg");
        let b = dir.join("Übersicht ä ß b.jpg");
        let c = dir.join("c.jpg");
        std::fs::write(&a, &data).unwrap();
        std::fs::write(&b, &data).unwrap();
        let mut changed = data.clone();
        changed[500_000] ^= 1;
        std::fs::write(&c, &changed).unwrap();

        let hash_a = content_hash(&a).unwrap();
        assert_eq!(hash_a.len(), 64);
        assert_eq!(hash_a, format!("{:x}", Sha256::digest(&data)));
        assert_eq!(hash_a, content_hash(&b).unwrap());
        assert_ne!(hash_a, content_hash(&c).unwrap());

        let empty = dir.join("leer");
        std::fs::write(&empty, b"").unwrap();
        assert_eq!(
            content_hash(&empty).unwrap(),
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
        );
        assert!(content_hash(&dir.join("fehlt.jpg")).is_err());
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn resized_and_recompressed_jpeg_is_close() {
        let original = synthetic(1200, 900, 2);
        let high = jpeg_roundtrip(&original, 95);
        let low = jpeg_roundtrip(&original.resize_exact(400, 300, FilterType::Lanczos3), 40);
        let tiny = jpeg_roundtrip(&original.resize_exact(96, 72, FilterType::Nearest), 70);

        let base = perceptual_hash(&original);
        let d_high = hamming(base, perceptual_hash(&high));
        let d_low = hamming(base, perceptual_hash(&low));
        let d_tiny = hamming(base, perceptual_hash(&tiny));
        println!("distances: q95 {d_high}, 400px q40 {d_low}, 96px nearest q70 {d_tiny}");
        assert!(d_high <= 2, "high quality jpeg: {d_high}");
        assert!(d_low <= 4, "resized + q40: {d_low}");
        assert!(d_tiny <= 6, "96px nearest + q70: {d_tiny}");

        // A brightness change keeps the hash nearly the same, too.
        let brighter = original.brighten(25);
        assert!(hamming(base, perceptual_hash(&brighter)) <= 4);
    }

    #[test]
    fn different_images_are_far_apart() {
        let a = perceptual_hash(&synthetic(800, 600, 2));
        let b = perceptual_hash(&synthetic(800, 600, 7));
        let mirrored = perceptual_hash(&synthetic(800, 600, 2).fliph());
        println!(
            "different: {}, mirrored: {}",
            hamming(a, b),
            hamming(a, mirrored)
        );
        assert!(hamming(a, b) >= 16, "distance {}", hamming(a, b));
        assert!(
            hamming(a, mirrored) >= 16,
            "distance {}",
            hamming(a, mirrored)
        );
    }

    #[test]
    fn perceptual_hash_edge_cases() {
        assert_eq!(perceptual_hash(&DynamicImage::new_rgb8(0, 0)), 0);
        // Flat image: no pixel is brighter than its neighbour.
        let flat = DynamicImage::ImageRgb8(RgbImage::from_pixel(50, 50, image::Rgb([90, 90, 90])));
        assert_eq!(perceptual_hash(&flat), 0);
        // Images smaller than 9x8 still work.
        let _ = perceptual_hash(&synthetic(3, 2, 1));
        // Horizontal gradient getting darker to the right: all bits set.
        let gradient = DynamicImage::ImageLuma8(image::GrayImage::from_fn(90, 80, |x, _| {
            image::Luma([250 - x as u8 * 2])
        }));
        assert_eq!(perceptual_hash(&gradient), u64::MAX);
    }

    #[test]
    fn panorama_keeps_vertical_detail() {
        // 4000x60 strip whose top half falls to the right and bottom half rises.
        let strip = |w: u32, h: u32| {
            DynamicImage::ImageLuma8(image::GrayImage::from_fn(w, h, |x, y| {
                let t = (x * 200 / w) as u8;
                image::Luma([if y < h / 2 { 220 - t } else { 20 + t }])
            }))
        };
        let hash = perceptual_hash(&strip(4000, 60));
        assert_eq!(hash, 0x0000_0000_FFFF_FFFF, "{hash:016x}");
        assert_eq!(hamming(hash, perceptual_hash(&strip(2000, 30))), 0);
    }

    #[test]
    fn hamming_counts_bits() {
        assert_eq!(hamming(0, 0), 0);
        assert_eq!(hamming(0, u64::MAX), 64);
        assert_eq!(hamming(0b1011, 0b0001), 2);
    }

    #[test]
    fn empty_and_trivial_input() {
        assert!(find_groups(&[], 10).is_empty());
        assert!(find_groups(&[(1, Some("x"), Some(5))], 10).is_empty());
        assert!(find_groups(&[(1, None, None), (2, None, None)], 64).is_empty());
        assert!(similar_to(0, &[], 10).is_empty());
    }

    #[test]
    fn exact_groups_take_precedence() {
        let items = [
            (1, Some("aaa"), Some(0u64)),
            (2, Some("aaa"), Some(0)),
            (3, Some("bbb"), Some(1)),
            (4, Some("ccc"), Some(3)),
            (5, None, Some(u64::MAX)),
            (6, Some("aaa"), None),
            (7, Some("ddd"), None),
            (8, Some("ddd"), None),
            (9, Some("eee"), Some(u64::MAX - 1)),
            (2, Some("zzz"), Some(77)),    // duplicate id: ignored
            (20, Some(""), None), // "" = hash failed, never an exact match
            (21, Some(""), None),
        ];
        let groups = find_groups(&items, 2);
        assert_eq!(
            groups,
            vec![
                DuplicateGroup {
                    ids: vec![1, 2, 6],
                    exact: true
                },
                DuplicateGroup {
                    ids: vec![7, 8],
                    exact: true
                },
                DuplicateGroup {
                    ids: vec![3, 4],
                    exact: false
                },
                DuplicateGroup {
                    ids: vec![5, 9],
                    exact: false
                },
            ]
        );
        let mut all: Vec<i64> = groups.iter().flat_map(|group| group.ids.clone()).collect();
        let len = all.len();
        all.sort_unstable();
        all.dedup();
        assert_eq!(all.len(), len, "id in more than one group");
    }

    #[test]
    fn grouping_is_transitive() {
        // a–b: 3 bits, b–c: 3 bits, a–c: 6 bits; d far away.
        let items = [
            (10, None, Some(0u64)),
            (11, None, Some(0b111)),
            (12, None, Some(0b111_111)),
            (13, None, Some(u64::MAX)),
        ];
        assert_eq!(
            find_groups(&items, 3),
            vec![DuplicateGroup {
                ids: vec![10, 11, 12],
                exact: false
            }]
        );
        assert!(find_groups(&items, 2).is_empty());
        // Distance 0 links only identical hashes.
        let same = [
            (1, None, Some(42u64)),
            (2, None, Some(42)),
            (3, None, Some(43)),
        ];
        assert_eq!(
            find_groups(&same, 0),
            vec![DuplicateGroup {
                ids: vec![1, 2],
                exact: false
            }]
        );
        // Distance 64 links everything.
        assert_eq!(find_groups(&items, 64).len(), 1);
        assert_eq!(find_groups(&items, 64)[0].ids.len(), 4);
    }

    #[test]
    fn real_images_group_end_to_end() {
        let original = synthetic(640, 480, 2);
        let recompressed =
            jpeg_roundtrip(&original.resize_exact(320, 240, FilterType::Triangle), 50);
        let other = synthetic(640, 480, 5);
        let items = [
            (1, Some("h1"), Some(perceptual_hash(&original))),
            (2, Some("h2"), Some(perceptual_hash(&recompressed))),
            (3, Some("h3"), Some(perceptual_hash(&other))),
        ];
        assert_eq!(
            find_groups(&items, 8),
            vec![DuplicateGroup {
                ids: vec![1, 2],
                exact: false
            }]
        );
    }

    #[test]
    fn similar_to_sorts_by_distance() {
        let items = [
            (5, 0b1111u64),
            (1, 0b1),
            (2, 0b0),
            (3, 0b11),
            (4, u64::MAX),
            (0, 0b11),
        ];
        assert_eq!(
            similar_to(0, &items, 4),
            vec![(2, 0), (1, 1), (0, 2), (3, 2), (5, 4)]
        );
        assert_eq!(similar_to(0, &items, 0), vec![(2, 0)]);
    }

    fn brute_force(items: &[(i64, u64)], max_distance: u32) -> Vec<Vec<i64>> {
        let mut sets = UnionFind::new(items.len());
        for i in 0..items.len() {
            for j in i + 1..items.len() {
                if hamming(items[i].1, items[j].1) <= max_distance {
                    sets.union(i, j);
                }
            }
        }
        let mut components: HashMap<usize, Vec<i64>> = HashMap::new();
        for (index, item) in items.iter().enumerate() {
            components.entry(sets.find(index)).or_default().push(item.0);
        }
        normalize(
            components
                .into_values()
                .filter(|ids| ids.len() >= 2)
                .collect(),
        )
    }

    fn normalize(mut groups: Vec<Vec<i64>>) -> Vec<Vec<i64>> {
        for group in &mut groups {
            group.sort_unstable();
        }
        groups.sort();
        groups
    }

    /// Random centres, each with 0–3 near copies (0–11 flipped bits).
    fn clustered_hashes(count: usize, seed: u64) -> Vec<(i64, u64)> {
        let mut rng = XorShift(seed);
        let mut items = Vec::with_capacity(count);
        while items.len() < count {
            let center = rng.next();
            items.push((items.len() as i64, center));
            for _ in 0..rng.next() % 4 {
                let bits = (rng.next() % 12) as u32;
                let hash = rng.flip_bits(center, bits);
                items.push((items.len() as i64, hash));
            }
        }
        items.truncate(count);
        items
    }

    #[test]
    fn multi_index_matches_brute_force() {
        let items = clustered_hashes(1500, 0x9E37_79B9_7F4A_7C15);
        for max_distance in [0, 1, 3, 5, 8, 10, 12, 16, 20, 30] {
            let fast = normalize(similar_components(&items, max_distance));
            assert_eq!(
                fast,
                brute_force(&items, max_distance),
                "max_distance {max_distance}"
            );
        }
        // Low-entropy hashes (many near-identical values) as well.
        let mut rng = XorShift(7);
        let low: Vec<(i64, u64)> = (0..800).map(|i| (i, rng.next() & 0xFF00_00F0)).collect();
        for max_distance in [0, 2, 4, 9] {
            let fast = normalize(similar_components(&low, max_distance));
            assert_eq!(
                fast,
                brute_force(&low, max_distance),
                "low entropy, max_distance {max_distance}"
            );
        }
    }

    #[test]
    fn every_chunk_layout_finds_all_pairs() {
        let items = clustered_hashes(250, 0x1234_5678_9ABC_DEF1);
        let hashes: Vec<u64> = items.iter().map(|item| item.1).collect();
        for max_distance in [0, 1, 2, 3, 5, 7, 8, 11, 15, 16, 17, 23, 31] {
            let expected: Vec<Vec<usize>> = hashes
                .iter()
                .map(|&hash| {
                    (0..hashes.len())
                        .filter(|&j| hamming(hash, hashes[j]) <= max_distance)
                        .collect()
                })
                .collect();
            for count in 1..=16 {
                let too_many_probes = chunk_plan(count, max_distance)
                    .into_iter()
                    .any(|(bits, radius)| radius.is_some_and(|r| ball_size(bits, r) > 5_000.0));
                if too_many_probes {
                    continue; // fine for the real search, too slow for a debug-build test
                }
                let index = MultiIndex::with_chunk_count(&hashes, max_distance, count);
                let mut found = vec![false; hashes.len()];
                for (i, &hash) in hashes.iter().enumerate() {
                    found.fill(false);
                    index.for_each_candidate(hash, |j, other| {
                        assert_eq!(other, hashes[j as usize]);
                        found[j as usize] = true;
                    });
                    for &j in &expected[i] {
                        assert!(
                            found[j],
                            "count {count}, d {max_distance}: pair {i}/{j} missed"
                        );
                    }
                }
            }
        }
    }

    #[test]
    fn parallel_search_matches_brute_force() {
        let items = clustered_hashes(PARALLEL_MIN_HASHES + 1500, 0x0F0F_1234_5555_AAAA);
        for max_distance in [3, 9] {
            assert_eq!(
                normalize(similar_components(&items, max_distance)),
                brute_force(&items, max_distance),
                "max_distance {max_distance}"
            );
        }
    }

    #[test]
    fn probes_and_ball_size_agree() {
        for (bits, radius) in [(16, 0), (16, 2), (10, 3), (64, 1), (5, 9)] {
            let patterns = probes(bits, radius);
            assert_eq!(patterns.len() as f64, ball_size(bits, radius));
            let unique: HashSet<_> = patterns.iter().collect();
            assert_eq!(unique.len(), patterns.len());
            assert!(patterns
                .iter()
                .all(|p| p.count_ones() <= radius && (bits == 64 || p >> bits == 0)));
        }
    }

    /// Real photos: `MEDIASORTER_DUP_SAMPLES=<dir with .jpg files> cargo test --lib
    /// duplicates::tests::real_photo_samples -- --ignored --nocapture`
    #[test]
    #[ignore]
    fn real_photo_samples() {
        let Some(dir) = std::env::var_os("MEDIASORTER_DUP_SAMPLES") else {
            println!("MEDIASORTER_DUP_SAMPLES not set – skipped");
            return;
        };
        let mut paths: Vec<_> = std::fs::read_dir(dir)
            .unwrap()
            .map(|entry| entry.unwrap().path())
            .filter(|path| {
                path.extension()
                    .is_some_and(|ext| ext.eq_ignore_ascii_case("jpg"))
            })
            .collect();
        paths.sort();
        assert!(paths.len() >= 2, "need at least two sample photos");
        let mut bases = Vec::new();
        for path in &paths {
            let image = ImageReader::open(path).unwrap().decode().unwrap();
            let base = perceptual_hash(&image);
            let (w, h) = image.dimensions();
            let half = jpeg_roundtrip(&image.resize(w / 2, h / 2, FilterType::Triangle), 40);
            let distance = hamming(base, perceptual_hash(&half));
            println!("{}: half size q40 distance {distance}", path.display());
            assert!(distance <= 4);
            bases.push(base);
        }
        for i in 0..bases.len() {
            for j in i + 1..bases.len() {
                let distance = hamming(bases[i], bases[j]);
                println!(
                    "{} vs {}: {distance}",
                    paths[i].display(),
                    paths[j].display()
                );
                assert!(distance >= 16);
            }
        }
    }

    /// cargo test --release --lib duplicates::tests::bench_find_groups_50k -- --ignored --nocapture
    #[test]
    #[ignore]
    fn bench_find_groups_50k() {
        let hashes = clustered_hashes(50_000, 0xDEAD_BEEF_CAFE_F00D);
        // ~1000 exact duplicates by content hash.
        let content: Vec<String> = (0..hashes.len())
            .map(|i| format!("{:064x}", i % 49_000))
            .collect();
        let items: Vec<(i64, Option<&str>, Option<u64>)> = hashes
            .iter()
            .zip(&content)
            .map(|(&(id, hash), content)| (id, Some(content.as_str()), Some(hash)))
            .collect();
        for max_distance in [0, 4, 6, 8, 10, 12, 16, 20] {
            let start = std::time::Instant::now();
            let groups = find_groups(&items, max_distance);
            let elapsed = start.elapsed();
            println!(
                "50k items, max_distance {max_distance:2}: {:>8.1} ms, {} groups",
                elapsed.as_secs_f64() * 1000.0,
                groups.len()
            );
            // Target: < 2 s for the practical thresholds (dHash: <= 12). Larger distances
            // are printed only – with random 64-bit hashes they approach all-pairs work.
            if max_distance <= 12 {
                assert!(elapsed.as_secs_f64() < 2.0, "too slow: {elapsed:?}");
            }
        }
        let start = std::time::Instant::now();
        let near = similar_to(hashes[0].1, &hashes, 10);
        println!(
            "similar_to over 50k: {:.2} ms ({} hits)",
            start.elapsed().as_secs_f64() * 1000.0,
            near.len()
        );

        let photo = synthetic(4000, 3000, 2);
        let start = std::time::Instant::now();
        let _ = perceptual_hash(&photo);
        println!(
            "perceptual_hash 12 MP: {:.1} ms",
            start.elapsed().as_secs_f64() * 1000.0
        );
    }
}
