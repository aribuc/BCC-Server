//! Cropping: size and position of the crop. Everything as a fraction of the shown (turned, straightened) picture;
//! `aspect` is its aspect ratio, `ratio` the one wanted for the crop (0 = free).

use media_sorter_lib::edits::CropRect;

/// Smallest crop.
const MIN: f32 = 0.05;

/// Largest central crop with the aspect ratio `ratio`.
pub(super) fn fit(ratio: f32, aspect: f32) -> CropRect {
    let (width, height) = largest(ratio, aspect, 1.0, 1.0);
    CropRect { x: (1.0 - width) / 2.0, y: (1.0 - height) / 2.0, width, height }
}

/// Largest area with the aspect ratio `ratio` within `width` × `height`.
fn largest(ratio: f32, aspect: f32, width: f32, height: f32) -> (f32, f32) {
    if ratio <= 0.0 || aspect <= 0.0 {
        return (width, height);
    }
    // Width/height as fractions instead of pixels
    let r = ratio / aspect;
    if width / height > r { (height * r, height) } else { (width, width / r) }
}

/// A handle was moved. `hx`/`hy`: 0 = left/top edge, 1 = right/bottom, 2 = this direction stays.
/// The opposite edge stays where it is; with a fixed ratio an edge grows along from its centre.
pub(super) fn drag(crop: CropRect, (hx, hy): (i32, i32), (dx, dy): (f32, f32), ratio: f32, aspect: f32) -> CropRect {
    let (left, top) = (crop.x, crop.y);
    let (right, bottom) = (left + crop.width, top + crop.height);
    // min/max instead of clamp: with a frame of the minimum size at the edge, rounding sometimes puts the lower bound above
    // the upper one, and clamp then ends the program.
    let mut width = match hx {
        0 => right - (left + dx).min(right - MIN).max(0.0),
        1 => (right + dx).max(left + MIN).min(1.0) - left,
        _ => crop.width,
    };
    let mut height = match hy {
        0 => bottom - (top + dy).min(bottom - MIN).max(0.0),
        1 => (bottom + dy).max(top + MIN).min(1.0) - top,
        _ => crop.height,
    };
    if ratio > 0.0 && aspect > 0.0 {
        let r = ratio / aspect;
        // Room up to the edge, from the fixed point
        let room_x = match hx {
            0 => right,
            1 => 1.0 - left,
            _ => 2.0 * (left + crop.width / 2.0).min(1.0 - left - crop.width / 2.0),
        };
        let room_y = match hy {
            0 => bottom,
            1 => 1.0 - top,
            _ => 2.0 * (top + crop.height / 2.0).min(1.0 - top - crop.height / 2.0),
        };
        // The dragged direction decides the size, at the corners the one pulled further
        width = match (hx, hy) {
            (_, 2) => width,
            (2, _) => height * r,
            _ => width.max(height * r),
        };
        let smallest = MIN.max(MIN * r);
        width = width.max(smallest).min(room_x).min(room_y * r);
        height = width / r;
    }
    let x = match hx {
        0 => right - width,
        1 => left,
        _ => left + (crop.width - width) / 2.0,
    };
    let y = match hy {
        0 => bottom - height,
        1 => top,
        _ => top + (crop.height - height) / 2.0,
    };
    CropRect { x: x.min(1.0 - width).max(0.0), y: y.min(1.0 - height).max(0.0), width, height }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn near(a: CropRect, b: [f32; 4]) {
        let a = [a.x, a.y, a.width, a.height];
        assert!(a.iter().zip(&b).all(|(a, b)| (a - b).abs() < 1e-3), "{a:?} statt {b:?}");
    }

    const HALF: CropRect = CropRect { x: 0.25, y: 0.25, width: 0.5, height: 0.5 };

    #[test]
    fn fit_is_largest_and_centred() {
        near(fit(0.0, 1.5), [0.0, 0.0, 1.0, 1.0]);
        // Square in a 3:2 picture: full height, two thirds of the width
        near(fit(1.0, 1.5), [1.0 / 6.0, 0.0, 2.0 / 3.0, 1.0]);
        // Landscape format in a tall picture: full width
        near(fit(1.5, 0.75), [0.0, 0.25, 1.0, 0.5]);
        near(fit(1.5, 1.5), [0.0, 0.0, 1.0, 1.0]);
    }

    #[test]
    fn free_drag_moves_only_the_grabbed_edges() {
        near(drag(HALF, (0, 0), (0.1, 0.05), 0.0, 1.5), [0.35, 0.3, 0.4, 0.45]);
        near(drag(HALF, (1, 1), (0.1, -0.1), 0.0, 1.5), [0.25, 0.25, 0.6, 0.4]);
        near(drag(HALF, (2, 0), (0.3, -0.1), 0.0, 1.5), [0.25, 0.15, 0.5, 0.6]);
        // Edge and minimum size
        near(drag(HALF, (0, 2), (-3.0, 0.0), 0.0, 1.5), [0.0, 0.25, 0.75, 0.5]);
        near(drag(HALF, (0, 2), (3.0, 0.0), 0.0, 1.5), [0.7, 0.25, 0.05, 0.5]);
        near(drag(HALF, (1, 1), (9.0, 9.0), 0.0, 1.5), [0.25, 0.25, 0.75, 0.75]);
    }

    /// Long runs of random handles: never a crash, never outside the picture.
    #[test]
    fn many_drags_in_a_row_stay_inside() {
        let mut seed = 0x9E37_79B9_7F4A_7C15_u64;
        let mut random = move |below: u64| {
            seed ^= seed << 13;
            seed ^= seed >> 7;
            seed ^= seed << 17;
            seed % below
        };
        for aspect in [4032.0 / 3024.0, 3024.0 / 4032.0, 1080.0 / 2400.0, 12000.0 / 2000.0, 800.0 / 20000.0] {
            for ratio in [0.0, 1.0, 4.0 / 3.0, 0.75, 1.5, 16.0 / 9.0, 9.0 / 16.0, aspect] {
                let mut crop = fit(ratio, aspect);
                for _ in 0..20_000 {
                    let mut way = || (random(2001) as f32 / 1000.0 - 1.0) * [0.05, 0.5, 2.0][random(3) as usize];
                    let (dx, dy) = (way(), way());
                    let grip = (random(3) as i32, random(3) as i32);
                    crop = if grip == (2, 2) {
                        let (x, y) = ((crop.x + dx).min(1.0 - crop.width), (crop.y + dy).min(1.0 - crop.height));
                        CropRect { x: x.max(0.0), y: y.max(0.0), ..crop }
                    } else {
                        drag(crop, grip, (dx, dy), ratio, aspect)
                    };
                    assert!(crop.width > 0.0 && crop.height > 0.0, "{crop:?}");
                    assert!(crop.x >= 0.0 && crop.x + crop.width <= 1.0001, "{crop:?}");
                    assert!(crop.y >= 0.0 && crop.y + crop.height <= 1.0001, "{crop:?}");
                }
            }
        }
    }

    #[test]
    fn fixed_ratio_is_kept() {
        for aspect in [0.6, 1.0, 1.5] {
            for ratio in [0.5625, 0.75, 1.0, 1.5, 16.0 / 9.0] {
                let start = fit(ratio, aspect);
                let start = CropRect {
                    x: start.x + start.width * 0.2,
                    y: start.y + start.height * 0.2,
                    width: start.width * 0.6,
                    height: start.height * 0.6,
                };
                for hx in 0..3 {
                    for hy in 0..3 {
                        if (hx, hy) == (2, 2) {
                            continue;
                        }
                        for way in [(-2.0, -2.0), (-0.1, 0.05), (0.02, 0.2), (0.0, 0.0), (2.0, 2.0), (-2.0, 2.0)] {
                            let out = drag(start, (hx, hy), way, ratio, aspect);
                            let got = out.width / out.height * aspect;
                            assert!((got - ratio).abs() < 0.01, "{hx},{hy} {way:?}: {got} statt {ratio}");
                            assert!(out.x >= -1e-4 && out.y >= -1e-4, "{out:?}");
                            assert!(out.x + out.width <= 1.0001 && out.y + out.height <= 1.0001, "{out:?}");
                            assert!(out.width >= MIN - 1e-3 && out.height >= MIN - 1e-3, "{out:?}");
                            // The opposite corner stays where it is
                            if hx == 0 {
                                assert!((out.x + out.width - start.x - start.width).abs() < 1e-3);
                            } else if hx == 1 {
                                assert!((out.x - start.x).abs() < 1e-3);
                            }
                        }
                    }
                }
            }
        }
        // Bottom right corner in a square: the direction dragged further counts
        near(drag(HALF, (1, 1), (0.1, 0.0), 1.0, 1.0), [0.25, 0.25, 0.6, 0.6]);
        // Edge: the other direction grows along from the centre
        near(drag(HALF, (1, 2), (0.2, 0.0), 1.0, 1.0), [0.25, 0.15, 0.7, 0.7]);
    }
}
