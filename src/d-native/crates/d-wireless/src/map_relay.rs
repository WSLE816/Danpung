// SPDX-License-Identifier: GPL-3.0-or-later
//! Protected map broadcast. Only a passive observation of this exact power
//! cycle may update the first or latest palette. Never revive an old sample.
use d_kitkat_rt::{
    map_observation::{snapshot, Snapshot},
    numeric_line::Line,
};

pub(super) fn record(
    gen: i32,
    seq: i32,
    mode: i32,
    row: &mut [i32],
    now: i64,
    at: i64,
) -> Option<i64> {
    let [reg, dim, light, ui, only, first, n, known @ ..] = &*row else {
        return None;
    };
    if *reg != 1
        || gen < 0
        || seq < 0
        || !(-1..=3).contains(dim)
        || !(-1..=1).contains(light)
        || !matches!(*ui, 0 | 16 | 32)
        || !(0..=now).contains(&at)
        || !matches!((*only, *first), (0, 0) | (0 | 1, 1))
        || (*first == 1 && seq != 1)
    {
        return None;
    }
    if seq == 0 {
        if (mode, at, *dim, *light, *ui) != (-1, 0, -1, -1, 0) {
            return None;
        }
    } else if at == 0 || !matches!(mode, 0 | 1) {
        return None;
    }
    let old = known.get(..usize::try_from(*n).ok()?)?;
    if let Some(Snapshot::Observed(prior)) = snapshot(old, gen, now) {
        if (*first == 1 && prior.sequence == 1) || (*first == 0 && seq > 0 && prior.at > at) {
            return Some(0);
        }
    }
    let mut bytes = [0; 91];
    let mut out = Line(&mut bytes, 0);
    out.field(b"v1;", gen)?;
    out.map_observation([seq, mode, *dim, *light, *ui], at)?;
    let text = out.0.get(..out.1)?;
    if text.len() == old.len() && text.iter().zip(old).all(|(&b, &x)| i32::from(b) == x) {
        return Some(0);
    }
    let target = row.get_mut(..text.len())?;
    for (w, &b) in target.iter_mut().zip(text) {
        *w = i32::from(b);
    }
    Some(text.len() as i64)
}

// Only the delivery generation, numeric inputs and read-back result
// are visible in logcat. The Android property values stay private.
pub(super) fn trace(line: &mut Line<'_>, row: &[i32]) -> Option<()> {
    let pair = |hi: i32, lo: i32| (i64::from(hi) << 32) | i64::from(lo as u32);
    let (gen, seq, mode, age, rc) = match *row {
        [gen, rc] if gen > 0 => {
            line.add(b"maptheme v=1 ev=clear")?;
            (gen, 0, -1, -1, rc)
        }
        [gen, seq, mode, nh, nl, mh, ml, rc] if gen >= 0 && seq >= 0 => {
            let now = pair(nh, nl);
            let ms = pair(mh, ml);
            let age = match (seq, mode, ms) {
                (0, -1, 0) => -1,
                (1.., 0 | 1, t) if (1..=now).contains(&t) => now.checked_sub(t)?,
                _ => return None,
            };
            line.add(b"maptheme v=1 ev=relay")?;
            (gen, seq, mode, age, rc)
        }
        _ => return None,
    };
    if !matches!(rc, 0 | 7) {
        return None;
    }
    line.field(b" side=3 gen=", gen)?;
    line.field(b" seq=", seq)?;
    line.field(b" mode=", mode)?;
    line.add(b" age=")?;
    line.long(age)?;
    line.field(b" rc=", rc)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::borrow::ToOwned;

    #[test]
    fn relay_receipt_spans_the_u32_boundary() {
        let receipt = |values: &[i32]| {
            let mut bytes = [0; 112];
            let mut line = Line(&mut bytes, 0);
            trace(&mut line, values)?;
            Some(std::str::from_utf8(&line.0[..line.1]).unwrap().to_owned())
        };
        assert_eq!(
            receipt(&[12, 7]).unwrap(),
            "maptheme v=1 ev=clear side=3 gen=12 seq=0 mode=-1 age=-1 rc=7"
        );
        assert_eq!(
            receipt(&[7, 1, 0, 2, 9, 1, -1, 0]).unwrap(),
            "maptheme v=1 ev=relay side=3 gen=7 seq=1 mode=0 age=10 rc=0"
        );
        assert!(receipt(&[7, 1, 0, 2, 9, 2, 10, 0]).is_none());
        assert!(receipt(&[7, 0, 0, 0, 12, 0, 0, 0]).is_none());
        assert!(receipt(&[7, 0, -1, 0, 12, 0, 0, 0]).is_some());
    }

    fn receive(seq: i32, first: i32, only: i32, old: &str, at: i64) -> Option<std::string::String> {
        let mut v = [0; 100];
        v[..7].copy_from_slice(&[1, 0, 1, 16, only, first, old.len() as i32]);
        for (out, ch) in v[7..].iter_mut().zip(old.bytes()) {
            *out = i32::from(ch);
        }
        let n = record(9, seq, 1, &mut v, 8_589_934_602, at)?;
        Some(v[..n as usize].iter().map(|&x| x as u8 as char).collect())
    }
    #[test]
    fn a_broken_first_hint_must_not_block_a_valid_first_report() {
        let stamp = 8_589_934_584;
        for prior in [
            "v1;9;1;1;",
            "v1;9;1;1;0;-1;0;1;16",
            "v1;9;1;1;2;1;0;1;16",
            "v1;9;1;1;0;1;0;1;15",
        ] {
            assert_eq!(
                receive(1, 1, 1, prior, stamp).as_deref(),
                Some("v1;9;1;1;1;8589934584;0;1;16")
            );
        }
    }

    #[test]
    fn no_regression_in_the_same_cycle_and_first_only_repair_does_not_replace_latest() {
        let t = 8_589_934_584;
        let text = "v1;9;1;1;1;8589934584;0;1;16";
        assert_eq!(receive(1, 1, 0, "", t).as_deref(), Some(text));
        assert_eq!(receive(1, 1, 0, text, t + 1).as_deref(), Some(""));
        assert_eq!(receive(1, 0, 0, text, t).as_deref(), Some(""));
        assert_eq!(receive(2, 0, 0, text, t - 1).as_deref(), Some(""));
        assert_eq!(receive(1, 0, 1, text, t + 1), None);
        assert_eq!(receive(2, 1, 1, "", t + 1), None);
        assert_eq!(receive(1, 1, 1, "", t).as_deref(), Some(text));
        assert_eq!(receive(1, 1, 0, "", t + 100), None);
        assert_eq!(receive(1, 0, 0, "", 0), None);
    }
}
