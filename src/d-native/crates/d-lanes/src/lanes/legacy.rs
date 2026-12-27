// SPDX-License-Identifier: GPL-3.0-or-later
//! EV_LANES has only a lane-level preference. A discarded direction may
//! have been the recommended one, so even a single arrow stays white.
use super::{direct, Directions};

pub(crate) const TEXT: usize = 66;
const LENGTH: i32 = 2;
const HEX: i32 = 3;
const COUNT: i32 = 4;
const STATUS: i32 = 5;
const ARROW: i32 = 6;
const HOLE: i32 = 7;
const EMPTY: i32 = 8;
const ENCODING: i32 = 9;

fn nibble(c: u8) -> Result<u8, i32> {
    match c {
        b'0'..=b'9' => Ok(c.wrapping_sub(b'0')),
        b'a'..=b'f' | b'A'..=b'F' => Ok((c | 32).wrapping_sub(b'a' - 10)),
        _ => Err(HEX),
    }
}

fn value([high, low]: [u8; 2]) -> Result<u8, i32> {
    Ok((nibble(high)? << 4) | nibble(low)?)
}

/// Output is call-local. Return the status counts only after validating
/// the entire message, including holes inside the last lane.
pub(crate) fn parse(text: &[u8], out: &mut [u8; 81]) -> Result<i32, i32> {
    let [tag, n, _, rest @ ..] = out;
    *tag = 0xf1;
    if text.is_empty() {
        return Ok(0);
    }
    if text.len() > TEXT || text.len() & 1 != 0 {
        return Err(LENGTH);
    }
    let &[a, b, ref body @ ..] = text else {
        return Err(LENGTH);
    };
    *n = value([a, b])?;
    if *n > 8 {
        return Err(COUNT);
    }
    let (rows, trailing) = body.as_chunks::<8>();
    if !trailing.is_empty() || rows.len() != usize::from(*n) {
        return Err(LENGTH);
    }
    let (colors, slots) = rest.split_at_mut_checked(16).ok_or(ENCODING)?;
    let mut facts = 0i32;
    for (&[s, t, x, y, p, q, m, l], (color, glyphs)) in rows
        .iter()
        .zip(colors.iter_mut().zip(slots.as_chunks_mut::<3>().0))
    {
        match value([s, t])? {
            1 => {}
            2 => facts = facts.wrapping_add(1 << 8),
            _ => return Err(STATUS),
        }
        let mut padding = false;
        let mut dirs = Directions::default();
        for pair in [[x, y], [p, q], [m, l]] {
            let arrow = value(pair)?;
            if arrow > 8 {
                return Err(ARROW);
            }
            if arrow == 0 {
                padding = true;
                continue;
            }
            if padding {
                return Err(HOLE);
            }
            dirs.add(arrow, 1).ok_or(ARROW)?;
        }
        let count = dirs.all().count_ones();
        if count == 0 {
            return Err(EMPTY);
        }
        facts = facts.wrapping_add(count as i32);
        (*color, *glyphs) = direct(&dirs).ok_or(ENCODING)?;
    }
    Ok(facts)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn preserves_neutrality_reason_order_and_duplicate_slots() {
        let mut data = [0; 81];
        assert_eq!(parse(b"0102070700", &mut data), Ok(257));
        assert!(matches!(data, [241, 1, 0, 1, ..]));
        assert_eq!(parse(b"0101090000", &mut data), Err(ARROW));
        assert_eq!(parse(b"01zz01f100", &mut data), Err(HEX));
        assert_eq!(parse(b"0102010003", &mut data), Err(HOLE));
        assert_eq!(parse(b"0102010000ff", &mut data), Err(LENGTH));
        assert_eq!(parse(b"0100000000", &mut data), Err(STATUS));
        assert_eq!(parse(b"0102000000", &mut data), Err(EMPTY));
        assert_eq!(parse(b"0900", &mut data), Err(COUNT));
    }
}
