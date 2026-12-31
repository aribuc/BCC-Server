//! Mehrfachauswahl im Raster. Rein und testbar; gespeichert wird nach
//! `MediaId`, damit die Auswahl Ansichts-/Filterwechsel übersteht.

use std::collections::HashSet;

use media_sorter_lib::catalog::MediaId;

#[derive(Default)]
pub struct Selection {
    ids: HashSet<MediaId>,
    /// Ausgangspunkt für Shift+Klick.
    anchor: Option<MediaId>,
    /// Auswahl zu Beginn des Aufziehens (mit Strg bleibt sie erhalten).
    band_base: Option<HashSet<MediaId>>,
}

impl Selection {
    #[cfg(test)]
    pub fn len(&self) -> usize {
        self.ids.len()
    }

    pub fn is_empty(&self) -> bool {
        self.ids.is_empty()
    }

    pub fn contains(&self, id: MediaId) -> bool {
        self.ids.contains(&id)
    }

    pub fn anchor(&self) -> Option<MediaId> {
        self.anchor
    }

    /// Ausgewählte IDs in Ansichtsreihenfolge, danach die übrigen (z. B. weggefiltert).
    pub fn ordered(&self, view: &[MediaId]) -> Vec<MediaId> {
        let mut out: Vec<MediaId> = view.iter().copied().filter(|id| self.ids.contains(id)).collect();
        if out.len() < self.ids.len() {
            let seen: HashSet<MediaId> = out.iter().copied().collect();
            let mut rest: Vec<MediaId> = self.ids.iter().copied().filter(|id| !seen.contains(id)).collect();
            rest.sort_unstable();
            out.extend(rest);
        }
        out
    }

    /// Klick auf Position `position` der Ansicht `view` (Strg = umschalten,
    /// Shift = Bereich ab dem Anker, Strg+Shift = Bereich hinzufügen).
    pub fn click(&mut self, view: &[MediaId], position: usize, ctrl: bool, shift: bool) {
        let Some(&id) = view.get(position) else { return };
        if shift {
            let from = self.anchor.and_then(|anchor| view.iter().position(|&v| v == anchor));
            let from = from.unwrap_or(position);
            if !ctrl {
                self.ids.clear();
            }
            self.ids.extend(&view[from.min(position)..=from.max(position)]);
            if self.anchor.is_none_or(|_| from == position) {
                self.anchor = Some(id);
            }
            return;
        }
        if !ctrl {
            self.ids.clear();
            self.ids.insert(id);
        } else if !self.ids.remove(&id) {
            self.ids.insert(id);
        }
        self.anchor = Some(id);
    }

    /// Rechtsklick/Großansicht: Ist `id` nicht ausgewählt, wird es die alleinige Auswahl.
    pub fn focus(&mut self, id: MediaId) {
        if !self.ids.contains(&id) {
            self.ids.clear();
            self.ids.insert(id);
        }
        self.anchor = Some(id);
    }

    /// Aufziehen: Auswahl = Ausgangsauswahl (nur mit Strg) + getroffene Kacheln.
    /// Liefert, ob sich die Auswahl geändert hat.
    pub fn band(&mut self, hits: impl IntoIterator<Item = MediaId>, additive: bool) -> bool {
        let ids = &self.ids;
        let base = self.band_base.get_or_insert_with(|| if additive { ids.clone() } else { HashSet::new() });
        let mut next = base.clone();
        next.extend(hits);
        let changed = next != self.ids;
        self.ids = next;
        changed
    }

    pub fn band_end(&mut self) {
        self.band_base = None;
    }

    pub fn select_all(&mut self, view: &[MediaId]) {
        self.ids = view.iter().copied().collect();
    }

    pub fn clear(&mut self) {
        self.ids.clear();
        self.anchor = None;
        self.band_base = None;
    }

    /// Nicht mehr vorhandene Medien entfernen. Liefert, ob sich etwas geändert hat.
    pub fn retain(&mut self, exists: impl Fn(MediaId) -> bool) -> bool {
        let before = self.ids.len();
        self.ids.retain(|&id| exists(id));
        if self.anchor.is_some_and(|id| !exists(id)) {
            self.anchor = None;
        }
        before != self.ids.len()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const VIEW: [MediaId; 6] = [10, 11, 12, 13, 14, 15];

    fn sorted(selection: &Selection) -> Vec<MediaId> {
        let mut ids: Vec<MediaId> = selection.ids.iter().copied().collect();
        ids.sort_unstable();
        ids
    }

    #[test]
    fn click_ctrl_and_shift() {
        let mut s = Selection::default();
        s.click(&VIEW, 1, false, false);
        assert_eq!(sorted(&s), [11]);
        s.click(&VIEW, 3, false, true);
        assert_eq!(sorted(&s), [11, 12, 13]);
        // Shift vom selben Anker in die andere Richtung ersetzt den Bereich.
        s.click(&VIEW, 0, false, true);
        assert_eq!(sorted(&s), [10, 11]);
        s.click(&VIEW, 5, true, false);
        assert_eq!(sorted(&s), [10, 11, 15]);
        s.click(&VIEW, 5, true, false);
        assert_eq!(sorted(&s), [10, 11]);
        // Strg+Shift fügt den Bereich ab dem neuen Anker (15) hinzu.
        s.click(&VIEW, 3, true, true);
        assert_eq!(sorted(&s), [10, 11, 13, 14, 15]);
        s.click(&VIEW, 2, false, false);
        assert_eq!(sorted(&s), [12]);
    }

    #[test]
    fn shift_without_anchor_selects_one_and_survives_view_change() {
        let mut s = Selection::default();
        s.click(&VIEW, 4, false, true);
        assert_eq!(sorted(&s), [14]);
        // Neue Ansicht ohne den Anker: Bereich startet beim Klick.
        let other = [20, 21, 22];
        s.click(&other, 1, true, true);
        assert_eq!(sorted(&s), [14, 21]);
        assert_eq!(s.ordered(&other), [21, 14]);
    }

    #[test]
    fn band_replaces_or_adds_and_focus_keeps_selection() {
        let mut s = Selection::default();
        s.click(&VIEW, 0, false, false);
        s.band([12, 13], false);
        assert!(s.band([12], false));
        assert!(!s.band([12], false), "gleiche Treffer: keine Änderung");
        assert_eq!(sorted(&s), [12]);
        s.band_end();
        s.band([14], true);
        s.band([14, 15], true);
        assert_eq!(sorted(&s), [12, 14, 15]);
        s.band_end();
        s.focus(15);
        assert_eq!(s.len(), 3);
        s.focus(10);
        assert_eq!(sorted(&s), [10]);
        s.select_all(&VIEW);
        assert_eq!(s.len(), 6);
        assert!(s.retain(|id| id != 11));
        assert!(!s.contains(11));
        s.clear();
        assert!(s.is_empty());
    }
}
