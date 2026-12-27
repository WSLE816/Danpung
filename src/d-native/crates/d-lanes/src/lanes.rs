// SPDX-License-Identifier: GPL-3.0-or-later

type Encoded = (u8, [u8; 3]);

pub(crate) mod cp_blob;
pub(crate) mod cp_exits;
pub(crate) mod junction;
pub(crate) mod legacy;
mod phone;
#[cfg(test)]
pub(crate) use phone::cp_frame;
pub(crate) use phone::{aa_arrow, aa_frame, compose, summary, AA_INPUT_BYTES, CP_FRAME_BYTES};

const STRAIGHT: u8 = 1;
const RIGHT: u8 = 2;
const LEFT: u8 = 3;
const U_TURN: u8 = 4;
const RIGHT_BITS: u8 = 0b0000_1110;
const LEFT_BITS: u8 = 0b1110_0000;

pub(crate) fn family(code: u8) -> u8 {
    match code {
        1 | 0x09 | 0x10 | 0x25 | 0x2a | 0x2f => STRAIGHT,
        2..=4 | 0x11..=0x13 | 0x2b..=0x2d | 0x31 => RIGHT,
        6..=8 | 0x0b..=0x0f | 0x27 | 0x35 => LEFT,
        5 | 0x0a | 0x2e | 0x38 => U_TURN,
        _ => 0,
    }
}

// Bits 0..7 are the eight input arrows. Zero denotes an unused atlas slot.
const fn bit(arrow: u8) -> u8 {
    match arrow {
        1..=8 => 1 << arrow.wrapping_sub(1),
        _ => 0,
    }
}

fn only_arrow(mask: u8) -> u8 {
    (mask.trailing_zeros() as u8).wrapping_add(1)
}

#[derive(Clone, Copy, Default)]
struct Directions {
    white: u8,
    cyan: u8,
    grey: u8,
}

impl Directions {
    fn add(&mut self, arrow: u8, colour: u8) -> Option<()> {
        let mask = bit(arrow);
        if mask == 0 {
            return None;
        }
        match colour {
            1 => self.white |= mask,
            2 => self.cyan |= mask,
            3 => self.grey |= mask,
            _ => return None,
        }
        Some(())
    }

    fn all(&self) -> u8 {
        self.white | self.cyan | self.grey
    }

    fn colour(&self, arrow: u8) -> u8 {
        let mask = bit(arrow);
        if self.cyan & mask != 0 {
            2
        } else if self.white & mask != 0 {
            1
        } else if self.grey & mask != 0 {
            3
        } else {
            0
        }
    }

    fn strongest(&self) -> (u8, u8) {
        if self.cyan != 0 {
            (self.cyan, 2)
        } else if self.white != 0 {
            (self.white, 1)
        } else {
            (self.grey, 3)
        }
    }
}

// OEM arrow slots are ordered. Generate both directions from this list so
// the stock decoder never accepts an unrecognised combination of known slots.
macro_rules! shapes {
    ($($key:ident : [$a:literal, $b:literal, $c:literal] => [$i:literal, $j:literal, $k:literal]),+ $(,)?) => {
        fn atlas(mask: u8) -> Option<([u8; 3], [u8; 3])> {
            $(const $key: u8 = bit($a) | bit($b) | bit($c);)+
            match mask {
                $($key => Some(([$a, $b, $c], [$i, $j, $k])),)+
                _ => None,
            }
        }

        fn known_shape(codes: [u8; 3]) -> bool {
            matches!(codes, [1..=8, 0, 0] $(| [$i, $j, $k])+)
        }

        fn phone_symbol(code: u8) -> bool {
            code != 0 && ((1..=8).contains(&code) $(|| code == $i || code == $j || code == $k)+)
        }
    };
}

shapes! {
    S_L:    [1, 7, 0] => [0x09, 0x0c, 0],
    S_SL:   [1, 8, 0] => [0x09, 0x0d, 0],
    S_R:    [1, 3, 0] => [0x10, 0x12, 0],
    S_SR:   [1, 2, 0] => [0x10, 0x13, 0],
    L_U:    [7, 5, 0] => [0x0e, 0x0a, 0],
    SL_U:   [8, 5, 0] => [0x0f, 0x0a, 0],
    S_R_HR: [1, 3, 4] => [0x2a, 0x2c, 0x2d],
    S_L_U:  [1, 7, 5] => [0x25, 0x27, 0x38],
    S_R_L:  [1, 3, 7] => [0x2f, 0x31, 0x35],
}

fn status(main: u8, o1: u8, o2: u8) -> u8 {
    let main = if main == 3 && (o1 == 2 || o2 == 2) {
        1
    } else {
        main
    };
    main | (o1 << 2) | (o2 << 4)
}

fn single(arrow: u8, colour: u8) -> Encoded {
    (colour, [arrow, 0, 0])
}

fn direct(dirs: &Directions) -> Option<Encoded> {
    let mask = dirs.all();
    if mask.is_power_of_two() {
        let arrow = only_arrow(mask);
        return Some(single(arrow, dirs.colour(arrow)));
    }
    let ([a, b, c], codes) = atlas(mask)?;
    let (main, o1, o2) = (dirs.colour(a), dirs.colour(b), dirs.colour(c));
    if c != 0 && (main != o1 || main != o2) {
        return None;
    }
    if c == 0 && (main, o1) == (3, 1) {
        return Some(single(b, 1));
    }
    Some((status(main, o1, o2), codes))
}

fn uniform_atlas(mask: u8, colour: u8) -> Option<Encoded> {
    let ([_, _, c], codes) = atlas(mask)?;
    let third = if c == 0 { 0 } else { colour };
    Some((status(colour, colour, third), codes))
}

fn merge_side(mask: u8, side: u8, normal: u8, hint: u8) -> u8 {
    let members = mask & side;
    if members.count_ones() <= 1 {
        return mask;
    }
    let chosen = if bit(hint) & side != 0 { hint } else { normal };
    (mask & !side) | bit(chosen)
}

fn resolve(mask: u8, hint: u8, index: i32, count: i32) -> Option<u8> {
    if mask & bit(hint) != 0 {
        return Some(hint);
    }
    let left = mask & LEFT_BITS;
    let right = mask & RIGHT_BITS;
    if family(hint) == LEFT && left != 0 {
        return Some(only_arrow(left));
    }
    if family(hint) == RIGHT && right != 0 {
        return Some(only_arrow(right));
    }
    if left != 0 && right != 0 {
        return match (count > 1, index) {
            (true, 0) => Some(only_arrow(left)),
            (true, i) if i == count.wrapping_sub(1) => Some(only_arrow(right)),
            _ => None,
        };
    }
    if mask & bit(1) != 0 {
        return Some(1);
    }
    // A single side competing with a U-turn remains the through turn.
    Some(only_arrow(if left | right != 0 {
        left | right
    } else {
        mask
    }))
}

pub(crate) fn encode_lane(index: i32, count: i32, packed: i32, hint: i32) -> Option<Encoded> {
    if !(1..=16).contains(&count) || !(0..count).contains(&index) || !(0..=8).contains(&hint) {
        return None;
    }
    const LEGACY: i32 = 1 << 26;
    const FIELDS: i32 = LEGACY | 0x03f3_f3f3;
    let size = packed & 3;
    if size == 0 || packed & !FIELDS != 0 {
        return None;
    }
    let legacy = packed & LEGACY != 0;
    let hint = hint as u8;
    let mut dirs = Directions::default();
    for (slot, shift) in [(0, 4), (1, 12), (2, 20)] {
        let value = (packed >> shift) as u8;
        let arrow = value & 15;
        let colour = (value >> 4) & 3;
        if slot >= size {
            if arrow | colour != 0 {
                return None;
            }
        } else {
            if colour == 0 {
                return None;
            }
            dirs.add(arrow, if legacy { 1 } else { colour })?;
        }
    }
    encode(&dirs, index, count, hint, legacy)
}

fn encode(dirs: &Directions, index: i32, count: i32, hint: u8, legacy: bool) -> Option<Encoded> {
    if let Some(exact) = direct(dirs) {
        return Some(exact);
    }
    if legacy {
        return None;
    }
    let (mut mask, colour) = dirs.strongest();
    if let Some(filtered) = uniform_atlas(mask, colour) {
        return Some(filtered);
    }
    mask = merge_side(mask, RIGHT_BITS, 3, hint);
    mask = merge_side(mask, LEFT_BITS, 7, hint);
    if let Some(merged) = uniform_atlas(mask, colour) {
        return Some(merged);
    }
    Some(single(resolve(mask, hint, index, count)?, colour))
}

fn arrow_colour(
    fam: u8,
    old: u8,
    target: u8,
    dim: i32,
    highlight: bool,
    lane: bool,
    main: bool,
) -> u8 {
    if old == 0 || fam == 0 {
        old
    } else if fam == target {
        if highlight {
            2
        } else {
            old
        }
    } else if (dim == 2 && !(lane && main)) || (dim == 1 && !lane) {
        3
    } else {
        old
    }
}

pub(crate) fn recolour_frame(frame: &mut [u8], target: i32, dim: i32, highlight: bool) -> i32 {
    if frame.len() < 67 || !(1..=4).contains(&target) {
        return -1;
    }
    let [0xf1, count @ 1..=16, _, rest @ ..] = frame else {
        return -1;
    };
    let count = *count as usize;
    let Some((states, arrows)) = rest.split_at_mut_checked(16) else {
        return -1;
    };
    let mut matched = 0i32;
    for (state, codes) in states
        .iter_mut()
        .zip(arrows.as_chunks::<3>().0.iter())
        .take(count)
    {
        let &[a, b, c] = codes;
        if a == 0 && b == 0 && c == 0 {
            continue;
        }
        let st = *state;
        let (sc0, sc1, sc2) = (st & 3, (st >> 2) & 3, (st >> 4) & 3);
        let (f0, f1, f2) = (family(a), family(b), family(c));
        let target = target as u8;
        let lane =
            (sc0 != 0 && f0 == target) || (sc1 != 0 && f1 == target) || (sc2 != 0 && f2 == target);
        matched = matched.wrapping_add(i32::from(lane));
        if a != 0 {
            let main = arrow_colour(f0, sc0, target, dim, highlight, lane, true);
            let o1 = arrow_colour(f1, sc1, target, dim, highlight, lane, false);
            let o2 = arrow_colour(f2, sc2, target, dim, highlight, lane, false);
            *state = (st & 0xc0) | status(main, o1, o2);
        }
    }
    matched
}

// DLanesCodec.aaStepHint과 같은 시맨틱 Step 표. 좌우/각도만으로 새 방향을 추론하지 않는다.
pub(crate) fn aa_step_hint(maneuver_type: i32, _turn_side: i32, _angle: i32) -> i32 {
    const STEP_HINT: [u8; 51] = [
        0, 1, 1, 8, 2, 7, 3, 6, 4, 5, 5, 0, 0, 8, 2, 7, 3, 7, 3, 1, 1, 8, 2, 7, 3, 7, 3, 7, 3, 0,
        0, 3, 3, 3, 7, 7, 0, 1, 1, 1, 1, 6, 4, 0, 3, 0, 3, 1, 1, 1, 1,
    ];
    i32::from(STEP_HINT.get(maneuver_type as usize).copied().unwrap_or(0))
}
