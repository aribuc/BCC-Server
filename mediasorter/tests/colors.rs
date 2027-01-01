//! The colours in ui/theme.slint: text stays readable on every background, light and dark (4.5:1 as in the Gallerie), and
//! there is no brown any more.

use std::collections::HashMap;

fn colors() -> HashMap<String, [[u8; 3]; 2]> {
    let text = std::fs::read_to_string(concat!(env!("CARGO_MANIFEST_DIR"), "/ui/theme.slint")).unwrap();
    let hex = |s: &str| {
        let s = s.trim().trim_start_matches('#');
        [0, 2, 4].map(|i| u8::from_str_radix(&s[i..i + 2], 16).unwrap())
    };
    text.lines()
        .filter_map(|l| {
            let (name, rest) = l.trim().strip_prefix("out property <color> ")?.split_once(": ")?;
            // `pick(light, dark)` or one colour for both
            if let Some(pair) = rest.strip_prefix("pick(") {
                let (light, dark) = pair.split_once(')')?.0.split_once(", ")?;
                Some((name.to_owned(), [hex(light), hex(dark)]))
            } else {
                let one = rest.strip_prefix('#')?.split_once(';')?.0;
                (one.len() == 6).then(|| (name.to_owned(), [hex(one), hex(one)]))
            }
        })
        .collect()
}

fn luminance(c: [u8; 3]) -> f64 {
    let v = c.map(|x| {
        let x = f64::from(x) / 255.0;
        if x <= 0.04045 { x / 12.92 } else { ((x + 0.055) / 1.055).powf(2.4) }
    });
    0.2126 * v[0] + 0.7152 * v[1] + 0.0722 * v[2]
}

fn contrast(a: [u8; 3], b: [u8; 3]) -> f64 {
    let (a, b) = (luminance(a), luminance(b));
    (a.max(b) + 0.05) / (a.min(b) + 0.05)
}

const SURFACES: [&str; 5] =
    ["surface-color", "surface-container-low", "surface-container", "surface-container-high", "surface-container-highest"];

#[test]
fn text_is_readable_everywhere() {
    let f = colors();
    let mut pairs: Vec<(&str, &str)> = vec![
        ("on-primary", "primary"),
        ("on-primary-container", "primary-container"),
        ("on-secondary-container", "secondary-container"),
        ("on-error", "error"),
        ("inverse-on-surface", "inverse-surface"),
        ("inverse-primary", "inverse-surface"),
        ("on-night", "night"),
        ("on-night", "night-raised"),
        ("on-night-muted", "night"),
        ("on-night-muted", "night-raised"),
    ];
    for text in ["on-surface", "on-surface-variant", "faint", "primary", "error", "tertiary"] {
        pairs.extend(SURFACES.map(|ground| (text, ground)));
    }
    let too_pale: Vec<String> = pairs
        .iter()
        .flat_map(|&(text, ground)| [0, 1].map(|i| (text, ground, i, contrast(f[text][i], f[ground][i]))))
        .filter(|&(.., k)| k < 4.5)
        .map(|(text, ground, i, k)| format!("{text} on {ground} ({}): {k:.2}", ["light", "dark"][i]))
        .collect();
    assert!(too_pale.is_empty(), "{too_pale:#?}");
}

/// Borders and switches: 3:1 is enough.
#[test]
fn borders_are_visible() {
    let f = colors();
    for ground in SURFACES {
        for i in [0, 1] {
            let k = contrast(f["outline"][i], f[ground][i]);
            assert!(k >= 3.0, "outline on {ground}: {k}");
        }
    }
}

/// Brown is dark orange: red strongest, blue weakest. The error red has just as much blue as green.
#[test]
fn no_brown() {
    for (name, pair) in colors() {
        for [r, g, b] in pair {
            assert!(!(r > g.saturating_add(8) && g > b.saturating_add(12)), "{name}: #{r:02x}{g:02x}{b:02x}");
        }
    }
}
