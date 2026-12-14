// SPDX-License-Identifier: GPL-3.0-or-later
//! 0x5204 observations before the OEM handler. No retained packet, identifier or free text.
//! Bit k is the k-th lane blob in arrival order, matching the Java stage 11 index.

#[derive(Default, Debug, PartialEq, Eq)]
pub(crate) struct LaneInput {
    pub index: Option<u16>,
    pub count: u8,
    pub off: u8,
    pub good: u8,
    pub preferred: u8,
    pub marked: u8,
    pub overlap: u8,
}

fn next<'a>(bytes: &mut &'a [u8]) -> Option<(u16, &'a [u8])> {
    let [hi, lo, a, b, ..] = **bytes else {
        return None;
    };
    let n = usize::from(u16::from_be_bytes([hi, lo]));
    let body = bytes.get(4..n)?;
    *bytes = bytes.get(n..)?;
    Some((u16::from_be_bytes([a, b]), body))
}

fn unsigned(value: &[u8]) -> Option<u16> {
    match *value {
        [v] => Some(u16::from(v)),
        [a, b] | [0, 0, a, b] => Some(u16::from_be_bytes([a, b])),
        _ => None,
    }
}

fn angle(value: &[u8]) -> Option<i32> {
    match *value {
        [v] => Some(i32::from(v as i8)),
        [a, b] => Some(i32::from(i16::from_be_bytes([a, b]))),
        [a, b, c, d] => Some(i32::from_be_bytes([a, b, c, d])),
        _ => None,
    }
}

impl LaneInput {
    fn lane(&mut self, mut bytes: &[u8]) -> Option<()> {
        let bit = 1u8.checked_shl(u32::from(self.count))?;
        let mut status = None;
        let mut normal = [None; 3];
        let mut marked = [None; 3];
        let mut n = normal.iter_mut();
        let mut h = marked.iter_mut();
        while !bytes.is_empty() {
            let (id, value) = next(&mut bytes)?;
            match id {
                1 if status.is_none() => status = Some(unsigned(value)?),
                1 => return None,
                2 => *n.next()? = Some(angle(value)?),
                3 => *h.next()? = Some(angle(value)?),
                _ => {}
            }
        }
        match status? {
            0 => self.off |= bit,
            1 => self.good |= bit,
            2 => self.preferred |= bit,
            _ => return None,
        }
        for v in marked.iter().flatten() {
            self.marked |= bit;
            if normal.contains(&Some(*v)) {
                self.overlap |= bit;
            }
        }
        self.count = self.count.checked_add(1)?;
        Some(())
    }

    pub(crate) fn parse(mut bytes: &[u8]) -> Option<Self> {
        let mut out = Self::default();
        // Match the receiving application's work bounds. Failure skips only this observation.
        for _ in 0..64 {
            if bytes.is_empty() {
                break;
            }
            let (id, value) = next(&mut bytes)?;
            match id {
                1 if out.index.is_none() => out.index = Some(unsigned(value)?),
                1 => return None,
                2 if value.len() <= 4096 => out.lane(value)?,
                2 => return None,
                _ => {}
            }
        }
        (bytes.is_empty() && out.count > 0).then_some(out)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const THROUGH: &[u8] = &[0, 15, 0, 2, 0, 5, 0, 1, 2, 0, 6, 0, 3, 0, 0];
    const INDEX: &[u8] = &[0, 6, 0, 1, 0, 1];
    const SHARED: &[u8] = &[
        0, 21, 0, 2, 0, 5, 0, 1, 2, 0, 6, 0, 2, 255, 166, 0, 6, 0, 3, 0, 0,
    ];

    #[test]
    fn parses_the_same_turn_with_both_rank_encodings() {
        let old: &[u8] = &[
            0, 27, 0, 2, 0, 5, 0, 1, 1, 0, 6, 0, 2, 0, 0, 0, 6, 0, 2, 255, 166, 0, 6, 0, 3, 0, 0,
        ];
        let other: &[u8] = &[
            0, 21, 0, 2, 0, 5, 0, 1, 2, 0, 6, 0, 2, 0, 0, 0, 6, 0, 3, 0, 0,
        ];
        let rank = LaneInput::parse(&[INDEX, old, other].concat());
        assert_eq!(
            rank,
            Some(LaneInput {
                index: Some(1),
                count: 2,
                off: 0,
                good: 1,
                preferred: 2,
                marked: 3,
                overlap: 3
            })
        );
        let separate = LaneInput::parse(&[INDEX, SHARED, THROUGH].concat());
        assert_eq!(
            separate,
            Some(LaneInput {
                index: Some(1),
                count: 2,
                off: 0,
                good: 0,
                preferred: 3,
                marked: 3,
                overlap: 0
            })
        );
    }

    #[test]
    fn bounded_and_independent_of_text_positions_or_order() {
        let left: &[u8] = &[
            0, 25, 0, 2, 0, 5, 0, 0, 4, 0, 5, 0, 3, 166, 0, 5, 0, 1, 1, 0, 6, 0, 2, 255, 166,
        ];
        let off: &[u8] = &[0, 16, 0, 2, 0, 6, 0, 1, 0, 0, 0, 6, 0, 2, 0, 0];
        let text: &[u8] = &[0, 8, 0, 3, 88, 89, 90, 0];
        assert_eq!(
            LaneInput::parse(&[text, left, off, INDEX, THROUGH].concat()),
            Some(LaneInput {
                index: Some(1),
                count: 3,
                off: 2,
                good: 1,
                preferred: 4,
                marked: 5,
                overlap: 1
            })
        );
        assert_eq!(
            LaneInput::parse(&THROUGH.repeat(8)).map(|r| r.preferred),
            Some(255)
        );
        assert!(LaneInput::parse(&THROUGH.repeat(9)).is_none());
        assert!(LaneInput::parse(&[INDEX, THROUGH, INDEX].concat()).is_none());
        for n in 0..SHARED.len() {
            assert_eq!(SHARED.get(..n).and_then(LaneInput::parse), None);
        }
        assert!(LaneInput::parse(&[0, 0, 0, 2]).is_none());
        assert!(LaneInput::parse(&[0, 14, 0, 2, 0, 5, 0, 1, 1, 0, 5, 0, 1, 2]).is_none());
    }
}
