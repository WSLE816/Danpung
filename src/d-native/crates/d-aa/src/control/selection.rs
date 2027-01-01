// SPDX-License-Identifier: GPL-3.0-or-later
//! Layout-based subscription and command matching. A property-scoped LISTEN
//! can fan out to several seats. A SET must identify exactly one actuator.

use super::{
    catalog::{
        Layout,
        Pair::{self, *},
        available, GLOBAL, SEAT,
    },
    encode::Writer,
    request::{self, MAX_LISTENERS},
};

pub(super) const HEADER: usize = 2;
pub(super) const ROW: usize = 6;
pub(super) const WORDS: usize = HEADER + MAX_LISTENERS * ROW;
pub(super) const LISTENER_PLAN: usize = 1 + 3 * super::catalog::SLOTS;
const REFUSED: i32 = -27;

impl Layout {
    fn actuator_mask(&self, id: i32, area: i32, bits: i32, write: bool) -> i32 {
        // Identify the whole property first. A single zone only accepts a subset
        // if there is no other zone for this property in this layout.
        let Some(first) = available().find(|p| p.id() == id) else {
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
        available()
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

/// The first occurrence of each slot determines its echo bytes. For a
/// property-scoped request the event needs a canonical per-zone property
/// (start = -1). The ACK still echoes every request, including duplicates.
pub(super) fn listeners(words: &[i32]) -> Option<[i32; LISTENER_PLAN]> {
    let mut plan = [0; LISTENER_PLAN];
    let (seen, slots) = plan.split_first_mut()?;
    let mut next = slots.as_chunks_mut::<3>().0.iter_mut();
    for &[_, _, bits, mask, from, to] in words.get(HEADER..)?.as_chunks::<ROW>().0 {
        let mut fresh = mask & !*seen;
        while fresh != 0 {
            let slot = fresh.trailing_zeros() as i32;
            let pair = Pair::from_slot(slot)?;
            let canonical = bits == 0 && pair.bits() != 0;
            *next.next()? = [slot, if canonical { -1 } else { from }, to];
            fresh &= !pair.mask();
        }
        *seen |= mask;
    }
    Some(plan)
}

/// Process-local replay tail, never returned to the phone. Repeated properties
/// replace their status; undecodable entries are still separate observations.
pub(super) const HISTORY: usize = 3 + 4 * MAX_LISTENERS;

fn status(mask: i32) -> i32 {
    if mask == 0 { REFUSED } else { 0 }
}

// The worker asks for a trace alongside the echo plan. After the plan
// and history have consumed the spans, pack the current rows in place
// in that same four-word format. Keep order and duplicates for the ACK.
pub(super) fn current_trace(data: &mut [i32; WORDS], bytes: usize) -> Option<usize> {
    let n = usize::try_from(data[0]).ok()?;
    if n > MAX_LISTENERS {
        return None;
    }
    let mut next = 3;
    for index in 0..n {
        let start = HEADER.checked_add(index.checked_mul(ROW)?)?;
        let &[id, area, bits, mask, ..] = data.get(start..)?.first_chunk::<ROW>()?;
        *data.get_mut(next..)?.first_chunk_mut::<4>()? = [id, area, bits, status(mask)];
        next = next.checked_add(4)?;
    }
    data[2] = i32::try_from(bytes.checked_sub(2)?).ok()?;
    Some(next)
}

pub(super) fn remember(rows: &[i32], bytes: usize, history: &mut [i32]) -> Option<()> {
    let ([used, accepted, total], entries) = history.split_first_chunk_mut::<3>()?;
    let entries = entries.as_chunks_mut::<4>().0;
    let mut n = usize::try_from(*used).ok()?;
    if n > entries.len() || entries.len() != MAX_LISTENERS {
        return None;
    }
    for &[id, area, bits, mask, _, _] in rows.get(HEADER..)?.as_chunks::<ROW>().0 {
        let id = if id < 0 { -1 } else { id };
        let bits = if bits < 0 { -1 } else { bits };
        let item = [id, area, bits, status(mask)];
        let at = entries.get(..n)?.iter().position(|&[p, a, b, _]| {
            id >= 0 && (id, area, bits) == (p, a, b)
        }).unwrap_or(n);
        if let Some(cell) = entries.get_mut(at) {
            *cell = item;
            n = n.max(at.saturating_add(1));
        }
    }
    *used = n as i32;
    *accepted = entries.get(..n)?.iter().filter(|[_, _, _, status]| *status == 0).count() as i32;
    *total = total.saturating_add(bytes.saturating_sub(2) as i32).min(99_999_999);
    Some(())
}

#[cfg(test)]
#[test]
fn replay_replaces_status_and_keeps_unknowns() {
    let mut history = [0; HISTORY];
    let first = [2, 1, 100, 1, 2, 1, 4, 5, -1, -1, -1, 0, 6, 7];
    assert_eq!(remember(&first, 12, &mut history), Some(()));
    assert_eq!(history.first_chunk::<3>(), Some(&[2, 1, 10]));
    let second = [2, 0, 100, 1, 2, 0, 0, 1, -1, -1, -1, 0, 2, 3];
    assert_eq!(remember(&second, 20, &mut history), Some(()));
    assert_eq!(history.first_chunk::<7>(), Some(&[3, 0, 28, 100, 1, 2, REFUSED]));
    for _ in 0..MAX_LISTENERS {
        assert_eq!(remember(&first, 12, &mut history), Some(()));
    }
    assert_eq!(history.first_chunk::<3>(), Some(&[64, 1, 668]));
    assert_eq!(remember(&second, 20, &mut history), Some(()));
    assert_eq!(history.first_chunk::<3>(), Some(&[64, 0, 686]));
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

// ev=8 shows Celsius in half-degrees, including malformed values. Match
// Math.round's ties toward +infinity without rounding twice near a half.
fn shown(kind: i32, raw: i32) -> i32 {
    match kind {
        1 => raw.clamp(-9999, 9999),
        2 => {
            let f = (f32::from_bits(raw as u32) * 2.0).clamp(-9999.0, 9999.0);
            let n = f as i32;
            let delta = f - n as f32;
            n.wrapping_add(i32::from(delta >= 0.5)).wrapping_sub(i32::from(delta < -0.5))
        }
        3 => i32::from(raw != 0),
        _ => 0,
    }
}

/// Worker-only SET extension. Queue input is head, count, head in flight,
/// and four slot IDs. Return log value, refusal reason, destination and
/// whether a displaced request must be acknowledged. No queue mutation.
pub(super) fn admit(command: [i32; 10], queue: [i32; 7]) -> Option<[i32; 4]> {
    let [_, _, kind, raw, _, _, _, _, pair, target] = command;
    let [head, count, active, a, b, c, d] = queue;
    if !(0..4).contains(&head) || !(0..=4).contains(&count) || !matches!(active, 0 | 1) {
        return None;
    }
    let value = shown(kind, raw);
    let reason = match (pair, target) {
        (-1, _) => 1,
        (_, super::plan::WRONG_KIND) => 2,
        (_, t) if t < 0 => 3,
        _ => 0,
    };
    if reason != 0 {
        return Some([value, reason, -1, 0]);
    }
    let queued = [a, b, c, d];
    for offset in active..count {
        let slot = head.wrapping_add(offset) & 3;
        if *queued.get(slot as usize)? == pair {
            return Some([value, 0, slot, 1]);
        }
    }
    Some(if count == 4 {
        [value, 4, -1, 0]
    } else {
        [value, 0, head.wrapping_add(count) & 3, 0]
    })
}

// The worker owns four SET packet references. Slots are committed only
// after the foreground check and the displaced request acknowledgement.
// This is the same row consumed by schedule::plan(88). A completion
// must identify the current head, never just the original pair number.
pub(crate) fn pending(words: &mut [i32], slot: i64, pair: i64) -> Option<i32> {
    let ([head, count], slots) = words.split_first_chunk_mut::<2>()?;
    let slots: &mut [i32; 4] = slots.try_into().ok()?;
    if !(0..4).contains(head) || !(0..=4).contains(count) {
        return None;
    }
    let at = i32::try_from(slot).ok()?;
    let entry = slots.get_mut(usize::try_from(slot).ok()?)?;
    if pair == -1 {
        if at != *head || *count == 0 {
            return None;
        }
        *head = head.wrapping_add(1) & 3;
        *count = count.checked_sub(1)?;
        *entry = 0;
        return Some(0);
    }
    if !(0..22).contains(&pair) {
        return None;
    }
    let position = at.wrapping_sub(*head) & 3;
    if position < *count {
        return (*entry == pair as i32).then_some(2);
    }
    if position != *count || *count >= 4 {
        return None;
    }
    *entry = pair as i32;
    *count = count.checked_add(1)?;
    Some(i32::from(*count == 1))
}

#[cfg(test)]
mod pending_tests {
    use super::*;
    #[test]
    fn set_replacement_does_not_extend_or_reorder_the_queue() {
        for head in 0..4 {
            let mut q = [head, 0, 0, 0, 0, 0];
            for offset in 0..4 {
                let at = i64::from((head + offset) & 3);
                assert_eq!(
                    pending(&mut q, at, i64::from(offset + 1)),
                    Some(i32::from(offset == 0))
                );
                let before = q;
                assert_eq!(pending(&mut q, at, i64::from(offset + 1)), Some(2));
                assert_eq!(pending(&mut q, at, 21), None);
                assert_eq!(pending(&mut q, (at + 2) & 3, 22), None);
                assert_eq!(before, q);
            }
            for offset in 0..4 {
                let at = i64::from((head + offset) & 3);
                assert_eq!(pending(&mut q, (at + 1) & 3, -1), None);
                assert_eq!(pending(&mut q, at, -1), Some(0));
                assert_eq!(q[1], 3 - offset);
            }
            assert_eq!(pending(&mut q, i64::from(head), -1), None);
            assert_eq!(q, [head, 0, 0, 0, 0, 0]);
        }
    }
}
