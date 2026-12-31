//! Die Farben in ui/theme.slint: Text bleibt auf jedem Untergrund lesbar, hell und dunkel (4,5:1 wie in der Gallerie), und
//! es gibt kein Braun mehr.

use std::collections::HashMap;

fn farben() -> HashMap<String, [[u8; 3]; 2]> {
    let text = std::fs::read_to_string(concat!(env!("CARGO_MANIFEST_DIR"), "/ui/theme.slint")).unwrap();
    let hex = |s: &str| {
        let s = s.trim().trim_start_matches('#');
        [0, 2, 4].map(|i| u8::from_str_radix(&s[i..i + 2], 16).unwrap())
    };
    text.lines()
        .filter_map(|l| {
            let (name, rest) = l.trim().strip_prefix("out property <color> ")?.split_once(": ")?;
            // `pick(hell, dunkel)` oder eine Farbe für beides
            if let Some(paar) = rest.strip_prefix("pick(") {
                let (hell, dunkel) = paar.split_once(')')?.0.split_once(", ")?;
                Some((name.to_owned(), [hex(hell), hex(dunkel)]))
            } else {
                let eine = rest.strip_prefix('#')?.split_once(';')?.0;
                (eine.len() == 6).then(|| (name.to_owned(), [hex(eine), hex(eine)]))
            }
        })
        .collect()
}

fn helligkeit(c: [u8; 3]) -> f64 {
    let v = c.map(|x| {
        let x = f64::from(x) / 255.0;
        if x <= 0.04045 { x / 12.92 } else { ((x + 0.055) / 1.055).powf(2.4) }
    });
    0.2126 * v[0] + 0.7152 * v[1] + 0.0722 * v[2]
}

fn kontrast(a: [u8; 3], b: [u8; 3]) -> f64 {
    let (a, b) = (helligkeit(a), helligkeit(b));
    (a.max(b) + 0.05) / (a.min(b) + 0.05)
}

const FLAECHEN: [&str; 5] =
    ["surface-color", "surface-container-low", "surface-container", "surface-container-high", "surface-container-highest"];

#[test]
fn text_ist_ueberall_lesbar() {
    let f = farben();
    let mut paare: Vec<(&str, &str)> = vec![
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
        paare.extend(FLAECHEN.map(|grund| (text, grund)));
    }
    let zu_blass: Vec<String> = paare
        .iter()
        .flat_map(|&(text, grund)| [0, 1].map(|i| (text, grund, i, kontrast(f[text][i], f[grund][i]))))
        .filter(|&(.., k)| k < 4.5)
        .map(|(text, grund, i, k)| format!("{text} auf {grund} ({}): {k:.2}", ["hell", "dunkel"][i]))
        .collect();
    assert!(zu_blass.is_empty(), "{zu_blass:#?}");
}

/// Ränder und Schalter: 3:1 reicht.
#[test]
fn raender_sind_zu_sehen() {
    let f = farben();
    for grund in FLAECHEN {
        for i in [0, 1] {
            let k = kontrast(f["outline"][i], f[grund][i]);
            assert!(k >= 3.0, "outline auf {grund}: {k}");
        }
    }
}

/// Braun ist dunkles Orange: Rot am stärksten, Blau am schwächsten. Das Fehler-Rot hat genauso viel Blau wie Grün.
#[test]
fn kein_braun() {
    for (name, paar) in farben() {
        for [r, g, b] in paar {
            assert!(!(r > g.saturating_add(8) && g > b.saturating_add(12)), "{name}: #{r:02x}{g:02x}{b:02x}");
        }
    }
}
