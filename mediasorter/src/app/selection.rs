//! Multiple selection in the grid. Pure and testable; stored by
//! `MediaId`, so that the selection survives changes of view/filter.

use std::collections::HashSet;

use media_sorter_lib::catalog::MediaId;

#[derive(Default)]
pub struct Selection {
    ids: HashSet<MediaId>,
    /// Starting point for Shift+click.
    anchor: Option<MediaId>,
    /// Selection at the start of dragging a frame (kept with Ctrl).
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

    /// Selected ids in the order of the view, then the others (e.g. filtered out).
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

    /// Click on position `position` of the view `view` (Ctrl = toggle,
    /// Shift = range from the anchor, Ctrl+Shift = add a range).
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

    /// Right click/large view: if `id` is not selected, it becomes the only selection.
    pub fn focus(&mut self, id: MediaId) {
        if !self.ids.contains(&id) {
            self.ids.clear();
            self.ids.insert(id);
        }
        self.anchor = Some(id);
    }

    /// Dragging a frame: selection = initial selection (only with Ctrl) + tiles hit.
    /// Returns whether the selection has changed.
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

    /// Remove media that no longer exist. Returns whether something has changed.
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
        // Shift from the same anchor in the other direction replaces the range.
        s.click(&VIEW, 0, false, true);
        assert_eq!(sorted(&s), [10, 11]);
        s.click(&VIEW, 5, true, false);
        assert_eq!(sorted(&s), [10, 11, 15]);
        s.click(&VIEW, 5, true, false);
        assert_eq!(sorted(&s), [10, 11]);
        // Ctrl+Shift adds the range from the new anchor (15).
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
        // New view without the anchor: the range starts at the click.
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
        assert!(!s.band([12], false), "same matches: no change");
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
