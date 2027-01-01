// SPDX-License-Identifier: GPL-3.0-or-later
//! One ACC observation for a provider poll, a slow probe or a live client.
//! The bridge owns the held snapshot and the wait/notify monitor.

use super::{Fields, Output};

const OFF: i32 = 1;
const PARK: i32 = 2;
const WAKE: i32 = 4;
const HOLD: i32 = 8;
const RESET: i32 = 16;

pub(super) fn observe(
    flags: i32,
    previous: i32,
    stage: i32,
    input: &[u8],
    out: &mut Output,
) -> Option<()> {
    let [value, cycle] = Fields::read(input)?;
    let before = flags & OFF != 0;
    let off = match value {
        Some("1") => true,
        Some("0") => false,
        _ => before,
    };
    if !off && stage == 0 {
        // A stopped poll needs one property read, no sample or new timer.
        return out.int(-1);
    }
    let generation = cycle
        .filter(|s| !off && s.len() <= 8 && s.bytes().all(|v| v.is_ascii_digit()))
        .and_then(|v| v.parse::<i32>().ok())
        .unwrap_or(previous);
    out.int(transition(flags, off, generation != previous)?)?;
    out.int(generation)
}

fn transition(flags: i32, off: bool, crossed: bool) -> Option<i32> {
    let phase = flags >> 2;
    let changed = (flags & OFF != 0) != off || crossed;
    let park = flags & PARK != 0 || changed && (off || crossed);
    let mut result = i32::from(off) | (i32::from(park) << 1);
    match phase {
        // Before a probe, an OFF -> ON transition may park the previous
        // sample and begin new hardware qualification on the same poll.
        0 if off => result |= HOLD,
        0 if park => result |= RESET,
        0 => {}
        // A cycle change spanning an external probe discards its result.
        1 if !off && park => result |= HOLD | WAKE,
        1 if off => result |= HOLD,
        1 => {}
        // A connected client might be the first reader to observe either
        // edge. Latch the wake until the provider consumes it.
        2 => {
            if changed {
                result |= WAKE;
            }
            if park || off {
                result |= HOLD;
            }
        }
        _ => return None,
    }
    Some(result)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn no_client_returns_the_previous_lease_across_an_edge() {
        for prior in 0..4 {
            for off in [false, true] {
                for crossed in [false, true] {
                    let stale = off || crossed || prior & PARK != 0;
                    let changed = crossed || off != (prior & OFF != 0);
                    let client = transition(8 | prior, off, crossed).unwrap();
                    let before = transition(prior, off, crossed).unwrap();
                    let after = transition(4 | prior, off, crossed).unwrap();
                    assert_eq!(client & WAKE != 0, changed);
                    assert_eq!(client & HOLD != 0, stale);
                    assert_eq!(before & HOLD != 0, off);
                    assert_eq!(before & RESET != 0, !off && stale);
                    assert_eq!(after & HOLD != 0, stale);
                    assert_eq!(after & WAKE != 0, !off && stale);
                }
            }
        }
    }
}
