// SPDX-License-Identifier: GPL-3.0-or-later
//! Passive map samples shared by the stock writer, PhoneProjection relay,
//! Android Auto and CarPlay. Property text is a bounded UTF-16 snapshot.
use crate::digits::{canonical, unsigned};

#[derive(Debug, PartialEq, Eq)]
pub struct Sample {
    pub sequence: i32,
    pub mode: i32,
    pub at: i64,
    pub dim: i32,
    pub light: i32,
    pub ui: i32,
}

#[derive(Debug, PartialEq, Eq)]
pub enum Snapshot {
    OtherCycle,
    Unregistered,
    Empty,
    Observed(Sample),
}

pub fn snapshot(text: &[i32], cycle: i32, now: i64) -> Option<Snapshot> {
    if text.len() > 91 || text.iter().filter(|&&v| v == 59).count() != 8 {
        return None;
    }
    let mut f = text.split(|&c| c == 59);
    if !matches!(f.next()?, [118, 49]) {
        return None;
    }
    if canonical(f.next()?)? != cycle {
        return Some(Snapshot::OtherCycle);
    }
    if !matches!(f.next()?, [49]) {
        return Some(Snapshot::Unregistered);
    }
    let sequence = canonical(f.next()?)?;
    let mode = canonical(f.next()?)?;
    let time = f.next()?;
    if sequence == 0 && mode == -1 && matches!(time, [48]) {
        return Some(Snapshot::Empty);
    }
    if sequence <= 0 || !matches!(mode, 0 | 1) || matches!(time, [48, ..]) {
        return None;
    }
    let at = unsigned(time)?;
    let dim = canonical(f.next()?)?;
    let light = canonical(f.next()?)?;
    let ui = canonical(f.next()?)?;
    if at > now
        || !(-1..=3).contains(&dim)
        || !(-1..=1).contains(&light)
        || !matches!(ui, 0 | 16 | 32)
    {
        return None;
    }
    Some(Snapshot::Observed(Sample {
        sequence,
        mode,
        at,
        dim,
        light,
        ui,
    }))
}

pub fn has_first(text: &[i32], cycle: i32, now: i64) -> bool {
    matches!(
        snapshot(text, cycle, now),
        Some(Snapshot::Observed(Sample { sequence: 1, .. }))
    )
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn valid_first_requires_the_whole_sample_from_this_cycle() {
        let data = |s: &str| {
            s.encode_utf16()
                .map(i32::from)
                .collect::<std::vec::Vec<_>>()
        };
        let original = "v1;12;1;1;0;8589934584;-1;1;16";
        let valid = data(original);
        for i in 0..valid.len() {
            assert!(!has_first(&valid[..i], 12, i64::MAX));
        }
        assert!(has_first(&valid, 12, 8_589_934_584));
        assert!(!has_first(&valid, 12, 8_589_934_583));
        assert!(!has_first(&valid, 13, i64::MAX));
        assert!(!has_first(&data("v1;12;1;0;-1;0;-1;-1;0"), 12, i64::MAX));
        for bad in [
            "v1;12;1;1;1;01;0;0;0",
            "v1;12;1;1;1;9223372036854775808;0;0;0",
            "v1;12;1;1;1;5;0;0;15",
            "v1;12;1;1;1;5;0;0;16;0",
            "v1;12;1;2;1;5;0;0;16",
            "v1;12;0;1;1;5;0;0;16",
            "v1;12;1;1;1;5;0;０;16",
        ] {
            assert!(!has_first(&data(bad), 12, i64::MAX), "{bad}");
        }
    }
}
