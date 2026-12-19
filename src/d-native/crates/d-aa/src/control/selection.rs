// SPDX-License-Identifier: GPL-3.0-or-later
//! Layout-based subscription and command matching. A property-scoped LISTEN
//! can fan out to several seats. A SET must identify exactly one actuator.

use super::{
    catalog::{
        Layout,
        Pair::{self, *},
        ACTUATORS, GLOBAL, SEAT,
    },
    encode::Writer,
    request::{self, MAX_LISTENERS},
};

pub(super) const HEADER: usize = 2;
pub(super) const ROW: usize = 6;
pub(super) const WORDS: usize = HEADER + MAX_LISTENERS * ROW;
const REFUSED: i32 = -27;

impl Layout {
    fn actuator_mask(&self, id: i32, area: i32, bits: i32, write: bool) -> i32 {
        // Identify the whole property first. A single zone only accepts a subset
        // if there is no other zone for this property in this layout.
        let Some(first) = ACTUATORS.into_iter().find(|p| p.id() == id) else {
            return 0;
        };
        if write && first == Power && !self.has(Fan) {
            return 0;
        }
        let candidates = self.declared & first.group_mask();
        if candidates == 0 || (area != GLOBAL && area != first.area()) {
            return 0;
        }
        if bits == 0 && !write {
            return candidates;
        }
        if candidates.count_ones() == 1 {
            let Some(single) = Pair::from_slot(candidates.trailing_zeros() as i32) else {
                return 0;
            };
            return if bits & !single.bits() == 0 {
                candidates
            } else {
                0
            };
        }
        if area != first.area() {
            return 0;
        }
        ACTUATORS
            .into_iter()
            .find(|p| candidates & p.mask() != 0 && p.bits() == bits)
            .map_or(0, Pair::mask)
    }

    pub(super) fn match_mask(&self, id: i32, area: i32, bits: i32, mixed: i32, write: bool) -> i32 {
        if mixed != 0 || id <= 0 || bits < 0 {
            return 0;
        }
        if !write {
            if area == GLOBAL && bits == 0 {
                if id == Units.id() {
                    return Units.mask();
                }
                if id == Ignition.id() {
                    return Ignition.mask();
                }
            }
            // Available directions are read-only and share the fan's area.
            if self.has(Direction)
                && id == Directions.id()
                && ((bits == 0 && matches!(area, GLOBAL | SEAT))
                    || (area == SEAT && bits == Direction.bits()))
            {
                return Directions.mask();
            }
        }
        self.actuator_mask(id, area, bits, write)
    }
}

/// Decode the whole LISTEN, decide all statuses and echo inner properties in
/// the same order. Metadata returned to the worker consists of (n, accepted)
/// and n rows of [id, area, bits, mask, echo start, echo end].
pub(super) fn subscribe(
    input: &[u8],
    layout: &Layout,
    words: &mut [i32; WORDS],
    response: &mut Writer<'_>,
) -> Option<usize> {
    if !input.starts_with(&[0x80, 3]) {
        return None;
    }
    let mut spans = [0; MAX_LISTENERS * 2];
    let (count, used) = request::read(0x8003, input, 0, MAX_LISTENERS, &mut spans)?;
    let (head, rows) = words.split_first_chunk_mut::<HEADER>()?;
    if count < 0 {
        *head = [count, 0];
        return Some(HEADER);
    }
    let mut statuses = [REFUSED; MAX_LISTENERS];
    let codes = statuses.get_mut(..count as usize)?;
    let offsets = spans.get_mut(..used)?;
    let mut accepted = 0i32;
    for (([start, end], code), row) in offsets
        .as_chunks_mut::<2>()
        .0
        .iter_mut()
        .zip(codes.iter_mut())
        .zip(rows.as_chunks_mut::<ROW>().0.iter_mut())
    {
        let data = input.get(*start as usize..*end as usize)?;
        if let Some([id, area, bits, mixed, _, from, to]) = request::property(data, *start as usize)
        {
            let mask = layout.match_mask(id, area, bits, mixed, false);
            if mask != 0 {
                accepted = accepted.wrapping_add(1);
                *code = 0;
            }
            (*start, *end) = (from, to);
            *row = [id, area, bits, mask, from, to];
        } else {
            *row = [-1, -1, -1, 0, *start, *end];
        }
    }
    response.listen_reply(input, offsets, codes)?;
    *head = [count, accepted];
    HEADER.checked_add(ROW.checked_mul(count as usize)?)
}

/// Decode SET exactly once. The first six words stay compatible with the echo
/// builder. An invalid property is still acknowledged as failed, but has no pair.
pub(super) fn command(
    input: &[u8],
    layout: &Layout,
    limits: super::catalog::Limits,
) -> Option<[i32; 10]> {
    if !input.starts_with(&[0x80, 1]) {
        return None;
    }
    let mut out = [0; 10];
    request::read(0x8001, input, 0, 0, &mut out)?;
    let [a, b, kind, raw, _, _, id, bits, slot, target] = &mut out;
    (*id, *bits, *slot) = (-1, -1, -1);
    let body = input.get(*a as usize..*b as usize)?;
    if let Some([property, area, flags, mixed, _, from, to]) = request::property(body, *a as usize)
    {
        (*id, *bits, *a, *b) = (property, flags, from, to);
        let mask = layout.match_mask(property, area, flags, mixed, true);
        if mask.count_ones() == 1 {
            *slot = mask.trailing_zeros() as i32;
            *target = limits.target(Pair::from_slot(*slot)?, *kind, *raw);
        }
    }
    Some(out)
}
