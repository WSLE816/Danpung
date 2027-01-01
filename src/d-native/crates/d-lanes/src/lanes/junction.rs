// SPDX-License-Identifier: GPL-3.0-or-later
//! Stock lane geometry and AA distance alignment. Navi's estimate module
//! owns route and reversal history. Android supplies receipts and clocks.

use super::{family, known_shape, LEFT, RIGHT, STRAIGHT, U_TURN};

pub(crate) const HEAD: usize = 67;
const CONFIRMED_STRAIGHT: i32 = 5;

// The factory F1 strip can combine a straight stem with the lower-right
// branch. This is an input-only glyph. It does not add a phone-encoder
// template, nor do the two individual slots grant a direction on their own.
fn stock_shape(codes: [u8; 3]) -> bool {
    codes == [0x10, 0x11, 0] || known_shape(codes)
}

/// Only neutral, decoded rows may change. Protect opaque glyphs and the two
/// OEM flag bits locally. Existing colour on a decoded arrow owns the strip.
fn ordinary(state: u8, codes: [u8; 3]) -> Option<bool> {
    if state & 0xc0 != 0 || !stock_shape(codes) {
        return Some(false);
    }
    let [_, b, c] = codes;
    let white = if c != 0 {
        21
    } else if b != 0 {
        5
    } else {
        1
    };
    (state == white).then_some(true)
}

// These OEM pairs represent two branches on the SAME side. Classifying
// both branches as just left or right loses the distinction on the cluster.
// They have no generic meaning outside this exact ordered pair.
fn bearings(codes: [u8; 3]) -> Option<(i32, i32)> {
    match codes {
        [0x0e, 0x0b, 0] => Some((270, 225)),
        [0x15, 0x12, 0] => Some((45, 90)),
        _ => None,
    }
}

#[derive(Default)]
pub(crate) struct Geometry {
    pub families: i32,
    available: u8,
    repeated: u8,
}

fn angle_bit(angle: i32) -> u8 {
    match angle {
        45 => 1,
        90 => 2,
        225 => 4,
        270 => 8,
        _ => 0,
    }
}

impl Geometry {
    pub fn has_arrows(&self) -> bool {
        self.families != 0 || self.available != 0
    }

    pub fn unambiguous(&self, angle: i32) -> bool {
        self.available & !self.repeated & angle_bit(angle) != 0
    }
}

/// The entire strip is inspected before any write. An OEM recommendation
/// owns the strip even when the recommended row is a same-side pair.
pub(crate) fn geometry(frame: &[u8]) -> Geometry {
    let [0xf1, n @ 1..=16, pocket, rows @ ..] = frame else {
        return Geometry::default();
    };
    let left = u8::BITS.wrapping_sub((pocket >> 4).leading_zeros());
    let right = u8::BITS.wrapping_sub((pocket & 15).leading_zeros());
    if frame.len() < HEAD || left.wrapping_add(right) >= u32::from(*n) {
        return Geometry::default();
    }
    let Some((states, arrows)) = rows.split_at_checked(16) else {
        return Geometry::default();
    };
    let mut mask = 0i32;
    let mut g = Geometry::default();
    for (&state, &codes) in states
        .iter()
        .zip(arrows.as_chunks::<3>().0)
        .take(usize::from(*n))
    {
        if state & 0xc0 == 0 {
            if let Some((main, branch)) = bearings(codes) {
                if state != 5 {
                    return Geometry::default();
                }
                let angles = angle_bit(main) | angle_bit(branch);
                g.repeated |= g.available & angles;
                g.available |= angles;
                continue;
            }
        }
        match ordinary(state, codes) {
            None => return Geometry::default(),
            Some(false) => continue,
            Some(true) => {
                for code in codes {
                    mask |= 1 << family(code);
                }
            }
        }
    }
    g.families = mask >> 1;
    g
}

/// Eligible S/R/L/U in bits 0..3. Opaque symbols never authorize a turn.
pub(crate) fn directions(frame: &[u8]) -> i32 {
    geometry(frame).families
}

// Developer diagnostics use the same decoder as the estimator. The position
// hint for a protected symbol is never returned to the decision path.
fn describe(state: u8, codes: [u8; 3], last: bool) -> i32 {
    let [a, b, c] = codes;
    let white = if c != 0 {
        21
    } else if b != 0 {
        5
    } else {
        1
    };
    let reason = if state & 0xc0 != 0 {
        3
    } else if a | b | c == 0 {
        4
    } else if !stock_shape(codes) && bearings(codes).is_none() {
        2
    } else if state == white {
        0
    } else if state & 3 != 0 && state & !white.wrapping_mul(3) == 0 {
        1
    } else {
        5
    };
    let dirs = if matches!(reason, 2 | 3) {
        if last {
            3
        } else {
            1
        }
    } else if let Some((angle, _)) = bearings(codes) {
        if angle < 180 {
            2
        } else {
            4
        }
    } else {
        ((1 << family(a)) | (1 << family(b)) | (1 << family(c))) >> 1
    };
    reason | (dirs << 8)
}

// One diagnostic row per displayed lane. A fixed 67-byte frame sits at
// the end of the shared line buffer. Even the longest row fits before it.
pub(crate) fn trace(v: &mut [i32], index: i64) -> Option<i32> {
    use d_kitkat_rt::{numeric_fields, numeric_line::Line};
    let (head, frame) = v.split_first_chunk_mut::<61>()?;
    let [241, count @ 1..=16, _, lanes @ ..] = &*frame else {
        return None;
    };
    let (states, glyphs) = lanes.split_first_chunk::<16>()?;
    let i = usize::try_from(index).ok()?;
    if i >= *count as usize {
        return Some(0);
    }
    let state = *states.get(i)?;
    let &[a, b, c] = glyphs.as_chunks::<3>().0.get(i)?;
    let n = (index as i32).wrapping_add(1);
    let detail = describe(state as u8, [a as u8, b as u8, c as u8], n == *count);
    let mut bytes = [0; 124];
    let mut line = Line(&mut bytes, 0);
    numeric_fields!(line, "stockrow v=1 i=" => n, " n=" => *count, " state=" => state, " a=" => a,
        " b=" => b, " c=" => c, " why=" => detail & 255, " dirs=" => detail >> 8);
    line.pack(head.get_mut(30..)?)
}

pub(crate) fn inspect(source: &[u8], output: &[u8], info: &mut [i32; 16]) -> Option<i32> {
    let [0xf1, n @ 1..=16, _, src @ ..] = source else {
        return None;
    };
    let [0xf1, shown, _, dst @ ..] = output else {
        return None;
    };
    if n != shown || source.len() < HEAD || output.len() < HEAD {
        return None;
    }
    let (before, glyphs) = src.split_at_checked(16)?;
    let (after, arrows) = dst.split_at_checked(16)?;
    let count = usize::from(*n);
    let mut changed = false;
    let mut through = false;
    let mut selected = 0;
    for (i, ((slot, (&old, &new)), (&codes, &[a, ..]))) in info
        .iter_mut()
        .zip(before.iter().zip(after))
        .zip(
            glyphs
                .as_chunks::<3>()
                .0
                .iter()
                .zip(arrows.as_chunks::<3>().0),
        )
        .take(count)
        .enumerate()
    {
        *slot = describe(old, codes, i.wrapping_add(1) == count);
        if *slot & 255 != 0 {
            continue;
        }
        changed |= old != new;
        if let Some((angle, _)) = bearings(codes) {
            if matches!(new, 9 | 14) {
                selected = if angle < 180 { 2 } else { 3 };
            }
        } else if new & 3 == 2 {
            let direction = family(a);
            selected = if direction == STRAIGHT {
                CONFIRMED_STRAIGHT
            } else {
                i32::from(direction)
            };
        } else {
            through |= new & 3 == 1 && family(a) == STRAIGHT;
        }
    }
    Some(if selected > 0 {
        selected
    } else {
        i32::from(through && changed)
    })
}

/// Second pass only. Keep every glyph, extension and pocket byte. A white
/// stem is needed for the secondary arrow to be visible on Gen5W.
fn by_angle(frame: &mut [u8], angle: i32) -> bool {
    let g = geometry(frame);
    let primary = if angle < 180 { 2 } else { 4 };
    if g.families & primary != 0 || !g.unambiguous(angle) {
        return false;
    }
    let [_, n, _, rows @ ..] = frame else {
        return false;
    };
    let Some((states, arrows)) = rows.split_at_mut_checked(16) else {
        return false;
    };
    for (state, &codes) in states
        .iter_mut()
        .zip(arrows.as_chunks::<3>().0)
        .take(usize::from(*n))
    {
        if *state & 0xc0 != 0 {
            continue;
        }
        if let Some((main, branch)) = bearings(codes) {
            *state = if angle == main {
                2 | (3 << 2)
            } else if angle == branch {
                1 | (2 << 2)
            } else {
                3 | (3 << 2)
            };
        } else if ordinary(*state, codes) == Some(true) {
            *state |= *state << 1;
        }
    }
    true
}

/// A confirmed straight (5) is cyan, an intervening junction (1) stays
/// white. Both dim nonmatching branches. Never recolour an unknown row.
pub(crate) fn render(frame: &mut [u8], choice: i32) -> bool {
    let target = match choice {
        1 | CONFIRMED_STRAIGHT => STRAIGHT,
        2 => RIGHT,
        3 => LEFT,
        4 => U_TURN,
        45 | 90 | 225 | 270 => return by_angle(frame, choice),
        _ => return false,
    };
    if directions(frame) & (1 << target.wrapping_sub(1)) == 0 {
        return false;
    }
    let [_, count, _, rows @ ..] = frame else {
        return false;
    };
    let Some((states, arrows)) = rows.split_at_mut_checked(16) else {
        return false;
    };
    for (state, codes) in states
        .iter_mut()
        .zip(arrows.as_chunks_mut::<3>().0)
        .take(usize::from(*count))
    {
        if ordinary(*state, *codes) != Some(true) {
            continue;
        }
        let [a, b, c] = *codes;
        if family(a) != target && (family(b) == target || family(c) == target) {
            // A grey stem hides the highlighted branch on Gen5W. Replace
            // only this row with a single, unambiguous turn.
            *state = 2;
            *codes = [
                match target {
                    RIGHT => 3,
                    LEFT => 7,
                    U_TURN => 5,
                    _ => 1,
                },
                0,
                0,
            ];
            continue;
        }
        let colour = |code| -> u8 {
            if code == 0 {
                0
            } else if family(code) != target {
                3
            } else if choice == 1 {
                1
            } else {
                2
            }
        };
        *state = colour(a) | (colour(b) << 2) | (colour(c) << 4);
    }
    true
}

// Bit positions and result codes are part of DLanesBridge's private JNI contract.
pub(crate) const PAIRED: i32 = 1;
pub(crate) const ALLOW_THROUGH: i32 = 4;
pub(crate) const ALLOW_TURN: i32 = 8;
// The phone gave this instruction from at least 100 m on, for this strip. It may end before the lane point.
pub(crate) const EARLY: i32 = 32;
// Bits 8..16 carry the peak observed speed since this OEM countdown sample.
// Zero means unavailable. Never extrapolate a departure back through a stop.
const STOCK_PEAK: i32 = 0x1ff00;
const MAX_SKEW: i32 = 2500;
const LABEL_AGE: i32 = 10000;
const SIMULTANEOUS: i32 = 250;
const TURN_M: i64 = 50;
const EARLY_M: i32 = -120;
// Travel between two readings, in the same unit as km/h × ms.
const READING_MS: i64 = 500;
const TICKS_PER_METER: i64 = 3600;

#[derive(Debug, Eq, PartialEq)]
#[repr(i32)]
pub(crate) enum Assessment {
    Unreliable = -1,
    NoMatch = 0,
    Through = 1,
    Turn = 2,
}

pub(crate) struct Sample {
    pub stock_m: i32,
    pub phone_m: i32,
    pub stock_age: i32,
    pub phone_age: i32,
    pub kmh: i32,
    pub min_m: i32,
    pub max_m: i32,
    pub flags: i32,
}

impl Sample {
    /// Compare km/h × ms against metres × 3600.
    pub(crate) fn assess(&self) -> Assessment {
        use Assessment::*;
        let Self {
            stock_m,
            phone_m,
            stock_age,
            phone_age,
            kmh,
            min_m,
            max_m,
            flags,
        } = *self;
        if stock_m <= 0
            || !(1..=10_000_000).contains(&phone_m)
            || !(0..=600_000).contains(&stock_age)
            || !(0..=600_000).contains(&phone_age)
            || !(-250..=0).contains(&min_m)
            || !(0..=250).contains(&max_m)
            || flags & !(PAIRED | ALLOW_THROUGH | ALLOW_TURN | EARLY | STOCK_PEAK) != 0
            || flags & STOCK_PEAK == STOCK_PEAK
        {
            return Unreliable;
        }
        // 600000 × i32::MAX and i32::MAX × 3600 both fit in i64.
        let speed = i64::from(kmh.max(0));
        let ticks = |metres: i32| i64::from(metres).wrapping_mul(TICKS_PER_METER);
        let phone = ticks(phone_m);
        let stock = ticks(stock_m);
        // A slower reading must not bring a passed turn back into the
        // wider ±50 m window. Only the passage check uses the upper bound.
        let stock_speed = if kmh > 0 {
            speed.max(i64::from((flags & STOCK_PEAK) >> 8))
        } else {
            speed
        };
        let passed = i64::from(phone_age).wrapping_mul(speed) >= phone
            || i64::from(stock_age).wrapping_mul(stock_speed) >= stock;
        if passed || flags & PAIRED == 0 || kmh != 0 && stock_age > MAX_SKEW {
            return Unreliable;
        }
        let skew = phone_age.wrapping_sub(stock_age);
        let blind = kmh < 0 && (phone_age > MAX_SKEW || skew.unsigned_abs() > SIMULTANEOUS as u32);
        let delta = phone
            .wrapping_sub(stock)
            .wrapping_sub(i64::from(skew).wrapping_mul(speed));
        // Either source may round to 100 m. Each rounded value adds a full
        // quantum to the through margin and rules out a turn confirmation.
        let coarse = i64::from(phone_m >= 1000).wrapping_add(i64::from(stock_m >= 1000));
        let delayed = blind || kmh > 0 && phone_age > MAX_SKEW;
        let mut margin = TURN_M
            .wrapping_add(coarse.wrapping_mul(100))
            .wrapping_mul(TICKS_PER_METER);
        if delayed {
            // Allow another 40 m/s of separation while AA is quiet or the speed is unknown.
            margin = margin.wrapping_add(i64::from(phone_age).wrapping_mul(144));
        }
        // The distances alone decide this, however old the phone's metres are.
        if delta > margin && flags & ALLOW_THROUGH != 0 {
            return Through;
        }
        if blind || kmh != 0 && phone_age > LABEL_AGE {
            return Unreliable;
        }
        let early = flags & EARLY != 0;
        // A narrower limit of the user stays exact. The widest one gets half a second of travel.
        let low = if early && min_m <= EARLY_M {
            ticks(EARLY_M).wrapping_sub(speed.wrapping_mul(READING_MS))
        } else {
            ticks(min_m)
        };
        if coarse != 0 || !(low..=ticks(max_m)).contains(&delta) {
            return NoMatch;
        }
        if !delayed
            && flags & ALLOW_TURN != 0
            && delta <= TURN_M * TICKS_PER_METER
            && (early || delta >= -TURN_M * TICKS_PER_METER)
        {
            return Turn;
        }
        NoMatch
    }
}

#[cfg(test)]
#[allow(clippy::indexing_slicing, clippy::arithmetic_side_effects)]
mod tests {
    use super::{Assessment::*, *};

    fn observed(stock_m: i32, phone_m: i32) -> Sample {
        Sample {
            stock_m,
            phone_m,
            phone_age: 0,
            stock_age: 0,
            kmh: 0,
            min_m: -120,
            max_m: 80,
            flags: PAIRED | ALLOW_TURN | ALLOW_THROUGH,
        }
    }

    #[test]
    fn stock_down_right_is_a_branch_only_on_its_own_stem() {
        let mut src = [0; 81];
        src[..6].copy_from_slice(&[0xf1, 3, 0, 0, 1, 5]);
        src[22..28].copy_from_slice(&[1, 0, 0, 16, 17, 0]);
        src[71] = 1;
        assert_eq!(directions(&src), 3);
        let mut out = src;
        assert!(render(&mut out, 1));
        let mut wanted = src;
        wanted[5] = 13;
        assert_eq!(out, wanted);
        let mut info = [0; 16];
        assert_eq!(inspect(&src, &out, &mut info), Some(1));
        assert_eq!(&info[..3], &[4, 1 << 8, 3 << 8]);
        for (at, bad) in [(25, 17), (26, 16), (27, 1), (5, 0x45)] {
            let mut unknown = src;
            unknown[at] = bad;
            assert_eq!(directions(&unknown), 1);
            let saved = unknown;
            assert!(!render(&mut unknown, 2));
            assert_eq!(unknown, saved);
        }
        for state in [0, 1, 2, 6, 9, 13, 15] {
            let mut owned = src;
            owned[5] = state;
            let saved = owned;
            assert_eq!(directions(&owned), 0);
            assert!(!render(&mut owned, 1));
            assert_eq!(owned, saved);
        }
        for n in 0..HEAD {
            assert_eq!(directions(&src[..n]), 0);
        }
    }

    #[test]
    fn matching_a_bend_requires_one_neutral_exact_branch() {
        let mut base = [0; 81];
        base[..5].copy_from_slice(&[0xf1, 2, 16, 5, 5]);
        base[19..25].copy_from_slice(&[14, 11, 0, 21, 18, 0]);
        base[80] = 0xa5;
        for (angle, colors, side) in [
            (225, [9, 15], 3),
            (270, [14, 15], 3),
            (45, [15, 14], 2),
            (90, [15, 9], 2),
        ] {
            let mut frame = base;
            assert!(render(&mut frame, angle));
            let mut expected = base;
            expected[3..5].copy_from_slice(&colors);
            assert_eq!(frame, expected);
            let mut rows = [0; 16];
            assert_eq!(inspect(&base, &frame, &mut rows), Some(side));
            assert_eq!(&rows[..2], &[4 << 8, 2 << 8]);
        }
        for angle in [-1, 0, 44, 46, 135, 180, 224, 226, 315, 360] {
            let mut frame = base;
            assert!(!render(&mut frame, angle));
            assert_eq!(frame, base);
        }
        for value in 0..=255 {
            let mut frame = base;
            frame[3] = value;
            let before = frame;
            assert_eq!(render(&mut frame, 225), value == 5);
            if value != 5 {
                assert_eq!(frame, before);
            }
        }
        for idx in 0..=81 {
            let mut frame = base;
            assert_eq!(render(&mut frame[..idx], 225), idx >= HEAD);
            if idx < HEAD {
                assert_eq!(frame, base);
            }
        }
    }

    #[test]
    fn stationary_39m_turn_only_marks_the_right_branch() {
        let mut sample = observed(30, 39);
        sample.phone_age = 60_000;
        assert_eq!(sample.assess(), Turn);
        let mut strip = [0xa5; 81];
        strip[..5].copy_from_slice(&[0xf1, 2, 0x01, 5, 5]);
        strip[19..25].copy_from_slice(&[9, 12, 0, 16, 18, 0]);
        assert_eq!(directions(&strip), 7);
        let mut turn = strip;
        assert!(render(&mut turn, 2));
        assert_eq!(&turn[..5], &[0xf1, 2, 1, 15, 2]);
        assert_eq!(&turn[19..25], &[9, 12, 0, 3, 0, 0]);
        assert_eq!(&turn[25..], &strip[25..]);
        assert_eq!(directions(&turn), 0);
        let original = turn;
        assert!(!render(&mut turn, 1));
        assert_eq!(turn, original);
        assert!(render(&mut strip, 1));
        assert_eq!(&strip[3..5], &[13, 13]);
    }

    #[test]
    fn braking_cannot_restore_a_passed_countdown() {
        let mut sample = observed(10, 35);
        sample.stock_age = 1500;
        sample.kmh = 16;
        assert_eq!(sample.assess(), Turn);
        sample.flags |= 28 << 8;
        assert_eq!(sample.assess(), Unreliable);
        sample.kmh = 0;
        assert_eq!(sample.assess(), Turn);
    }

    #[test]
    fn rejects_corrupt_pockets_and_precoloured_rows() {
        let mut frame = [0; HEAD];
        frame[..5].copy_from_slice(&[0xf1, 2, 0, 1, 5]);
        frame[19..25].copy_from_slice(&[1, 0, 0, 16, 18, 0]);
        assert_eq!(directions(&frame), 3);
        for size in 0..HEAD {
            assert_eq!(directions(&frame[..size]), 0);
        }
        for (at, value) in [(22, 9), (24, 1)] {
            let mut opaque = frame;
            opaque[at] = value;
            assert_eq!(directions(&opaque), 1);
            let before = opaque;
            assert!(!render(&mut opaque, 2));
            assert_eq!(before, opaque);
        }
        for (at, value) in [(0, 0), (1, 0), (1, 17), (2, 0x11), (3, 2), (4, 21)] {
            let mut bad = frame;
            bad[at] = value;
            assert_eq!(directions(&bad), 0);
            let before = bad;
            assert!(!render(&mut bad, 2));
            assert_eq!(before, bad);
        }
    }

    #[test]
    fn opaque_rows_never_colour_or_block_an_ordinary_turn() {
        let mut frame = [0; HEAD];
        frame[..9].copy_from_slice(&[0xf1, 6, 0x11, 5, 1, 1, 1, 0x80, 1]);
        // Synthetic protected symbol. No assumption about the OEM bus glyph number.
        frame[19..37].copy_from_slice(&[14, 10, 0, 7, 0, 0, 1, 0, 0, 1, 0, 0, 0xfa, 0, 0, 3, 0, 0]);
        let original = frame;
        for (choice, expected) in [
            (1, [15, 3, 1, 1, 128, 3]),
            (3, [14, 2, 3, 3, 128, 3]),
            (5, [15, 3, 2, 2, 128, 3]),
        ] {
            let mut output = frame;
            assert_eq!(directions(&output), 15);
            assert!(render(&mut output, choice));
            assert_eq!(&output[3..9], &expected);
            assert_eq!(&output[19..], &original[19..]);
        }
        // A protected right-edge symbol must never authorize a right turn.
        frame[8] = 0x81;
        assert_eq!(directions(&frame), 13);
        let saved = frame;
        assert!(!render(&mut frame, 2));
        assert_eq!(frame, saved);
        frame[8] = 1;
        frame[34] = 0xfb;
        assert_eq!(directions(&frame), 13);
        frame[4] = 2;
        assert_eq!(directions(&frame), 0);
    }

    #[test]
    fn distances_and_rounding() {
        assert_eq!(observed(100, 75).assess(), Turn);
        assert_eq!(observed(100, 125).assess(), Turn);
        assert_eq!(observed(100, 50).assess(), Turn);
        assert_eq!(observed(100, 49).assess(), NoMatch);
        assert_eq!(observed(100, 150).assess(), Turn);
        assert_eq!(observed(100, 151).assess(), Through);
        assert_eq!(observed(240, 254).assess(), Turn);
        assert_eq!(observed(50, 326).assess(), Through);
        assert_eq!(observed(190, 1500).assess(), Through);
        assert_eq!(observed(50, 2800).assess(), Through);
        assert_eq!(observed(1000, 1000).assess(), NoMatch);
        assert_eq!(observed(1000, 1250).assess(), NoMatch);
        assert_eq!(observed(1000, 1251).assess(), Through);
        let mut sample = observed(100, 100);
        sample.flags &= !PAIRED;
        assert_eq!(sample.assess(), Unreliable);
    }

    #[test]
    fn speed_aligns_two_clocks_and_stale_samples_never_create_a_turn() {
        let mut s = observed(30, 75);
        s.kmh = 36;
        s.phone_age = 1000;
        assert_eq!(s.assess(), Turn);
        s.stock_age = 2000;
        assert_eq!(s.assess(), Through);
        s.stock_age = 2501;
        assert_eq!(s.assess(), Unreliable);
        s.kmh = -1;
        s.stock_age = 749;
        assert_eq!(s.assess(), Unreliable);
        s.stock_age = 750;
        assert_eq!(s.assess(), Turn);
        s.kmh = 36;
        s.phone_age = 2501;
        assert_eq!(s.assess(), NoMatch);
        s.phone_age = 600001;
        assert_eq!(s.assess(), Unreliable);
    }

    #[test]
    fn a_clear_distance_needs_neither_a_speed_nor_a_young_number() {
        // 36 km/h: 10 m, and 40 m of uncertainty, for each second.
        let mut s = observed(270, 1300);
        s.kmh = 36;
        for (age, expected) in [
            (10_001, Through),
            (17_599, Through),
            (17_600, Unreliable),
            (60_000, Unreliable),
        ] {
            s.phone_age = age;
            assert_eq!(s.assess(), expected);
        }
        // No speed yet: only the uncertainty of 40 m/s.
        let mut s = observed(280, 355);
        s.kmh = -1;
        s.phone_age = 700;
        assert_eq!(s.assess(), Unreliable);
        s.phone_m = 359;
        assert_eq!(s.assess(), Through);
        s.flags &= !ALLOW_THROUGH;
        assert_eq!(s.assess(), Unreliable);
        s.kmh = 36;
        s.phone_age = 36_000;
        assert_eq!(s.assess(), Unreliable);
    }

    #[test]
    fn an_early_instruction_may_end_120_m_and_half_a_second_before_the_lane_point() {
        let mut s = observed(250, 130);
        assert_eq!(s.assess(), NoMatch);
        s.flags |= EARLY;
        assert_eq!(s.assess(), Turn);
        s.phone_m = 129;
        assert_eq!(s.assess(), NoMatch);
        // 108 km/h are 15 m in half a second.
        s.kmh = 108;
        s.phone_m = 115;
        assert_eq!(s.assess(), Turn);
        s.phone_m = 114;
        assert_eq!(s.assess(), NoMatch);
        s.phone_m = 115;
        s.min_m = -250;
        assert_eq!(s.assess(), Turn);
        s.phone_m = 114;
        assert_eq!(s.assess(), NoMatch);
        // A narrower limit of the user is exact.
        s.min_m = -119;
        s.phone_m = 131;
        assert_eq!(s.assess(), Turn);
        s.phone_m = 130;
        assert_eq!(s.assess(), NoMatch);
        // It never extends the far side.
        s.phone_m = 300;
        assert_eq!(s.assess(), Turn);
        s.phone_m = 301;
        assert_eq!(s.assess(), Through);
    }
}
