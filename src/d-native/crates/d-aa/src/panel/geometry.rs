// SPDX-License-Identifier: GPL-3.0-or-later
//! Normalize one same-surface measurement into the two existing display
//! records. Never use the display or holder size in place of the laid-out view.

fn size(actual: i32, layout: i32) -> i32 {
    if actual > 0 {
        actual
    } else {
        layout
    }
}

pub(super) fn measure(v: &mut [i32]) -> Option<i32> {
    // The first seven words move between successive observations. Replace
    // dimensions as a pair only. The remaining 31 become both wire records.
    let [old_w, old_h, _, _, panel_w, panel_h, density, sw, sh, x, y, lw, lh, left, top, right, bottom, holder, display_w, display_h, dpi, fix, w0, h0, lw0, lh0, w1, h1, lw1, lh1, w2, h2, lw2, lh2, w3, h3, lw3, lh3] =
        *v.first_chunk::<38>()?;
    if v.len() != 38 || !(-1..=1).contains(&fix) {
        return None;
    }
    let (w, h) = if display_w > 0 && display_h > 0 {
        (display_w, display_h)
    } else {
        (panel_w, panel_h)
    };
    let d = size(dpi, density);
    let (cached_w, cached_h) = if sw > 0 && sh > 0 {
        (sw, sh)
    } else {
        (old_w, old_h)
    };
    let (hw, hh) = if holder == 1 {
        (
            right.saturating_sub(left).max(0),
            bottom.saturating_sub(top).max(0),
        )
    } else {
        (-1, -1)
    };
    let (state, rest) = v.split_first_chunk_mut::<7>()?;
    *state = [cached_w, cached_h, x, y, w, h, d];
    let (first, second) = rest.split_first_chunk_mut::<13>()?;
    *first = [w, h, d, sw, sh, x, y, w0.max(0), h0.max(0), lw, lh, 0, fix];
    *second.first_chunk_mut::<18>()? = [
        0,
        w,
        h,
        d,
        sw,
        sh,
        x,
        y,
        hw,
        hh,
        size(w0, lw0),
        size(h0, lh0),
        size(w1, lw1),
        size(h1, lh1),
        size(w2, lw2),
        size(h2, lh2),
        size(w3, lw3),
        size(h3, lh3),
    ];
    Some(1)
}

// View and optional parent layout changes are decided together. Only a
// fixed-width parent is widened. A height set by its container is preserved.
pub(super) fn layout(v: &[i32]) -> Option<i32> {
    let [has, width, height, parent] = v else {
        return None;
    };
    Some(i32::from(*has == 0 || *width != -1 || *height != -1) | (i32::from(*parent > 0) << 1))
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn display_holder_and_view_keep_independent_sizes() {
        let mut data = [-1; 38];
        data[..26].copy_from_slice(&[
            1280, 720, 3, 7, 1280, 720, 240, 1200, 0, 8, 9, -1, -2, 51, 8, 1971, 1088, 1, 1920, 0,
            0, 1, 0, 720, -2, -1,
        ]);
        assert_eq!(measure(&mut data), Some(1));
        assert_eq!(&data[..7], &[1280, 720, 8, 9, 1280, 720, 240]);
        assert_eq!(
            &data[7..20],
            &[1280, 720, 240, 1200, 0, 8, 9, 0, 720, -1, -2, 0, 1]
        );
        assert_eq!(
            &data[20..32],
            &[0, 1280, 720, 240, 1200, 0, 8, 9, 1920, 1080, -2, 720]
        );
        assert_eq!(measure(&mut data[..37]), None);
        assert_eq!(layout(&[0, 0, 0, 0]), Some(1));
        assert_eq!(layout(&[1, -1, -1, 1200]), Some(2));
        assert_eq!(layout(&[1, -1, -1, -2]), Some(0));
        assert_eq!(layout(&[1, 1200, 720, 1200]), Some(3));
    }
}
