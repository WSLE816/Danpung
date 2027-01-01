// SPDX-License-Identifier: GPL-3.0-or-later
//! AA callback ordering. Java retains the GPM objects, Android Handler and
//! original callback arguments. A repaint never renews a position's age.
use super::envelope::FRESH;

const QUEUED: i32 = 1;
const DRAW_QUEUE: i32 = 2;
mod delivery;
pub(super) use delivery::advance;

const DRAW_CONFIRMED: i32 = 4;
const IGNORE_SENT: i32 = 8;
const BLOCK: i32 = 16;
const KEEP: i32 = 32;
const USE_QUEUED: i32 = 64;
const CANCEL_FAILED: i32 = 128;
const CANCEL: i32 = 1;
const WAIT: i32 = 2;
const REJOIN: i32 = 4;
const PASS: i32 = 8;
const CONFIRM: i32 = 1;
const LOST: i32 = 2;

fn view(v: &[i32], now: i64, confirmed_at: i64) -> Option<i32> {
    let &[owner, keeping, delivering, detached, same, queued, epoch, older, ready, distance, emitted, confirmed, repeat, turn, shown, lo, hi] =
        v
    else {
        return None;
    };
    let at = i64::from(hi) << 32 | i64::from(lo as u32);
    let fresh = |at| (0..=FRESH).contains(&now.saturating_sub(at));
    let pending = owner == 1 && keeping == 0 && detached == 0;
    let buffered = owner == 1
        && keeping == 0
        && delivering == 0
        && queued == 1
        && epoch == 1
        && older == 1
        && ready == 1
        && distance == emitted
        && fresh(at);
    let mut result = 0;
    if buffered {
        result |= QUEUED;
        if repeat == 0 {
            result |= USE_QUEUED;
        }
    } else {
        if pending && delivering == 0 {
            result |= BLOCK;
        }
        if keeping == 0 {
            result |= CANCEL_FAILED;
        }
    }
    if same == 1 && buffered {
        result |= DRAW_QUEUE;
        if repeat == 1 {
            result |= IGNORE_SENT;
        }
    } else {
        if same == 1 && detached == 1 && confirmed == 1 && fresh(confirmed_at) {
            result |= DRAW_CONFIRMED;
        }
        if detached == 1 || pending && (delivering == 0 || same == 0) {
            result |= IGNORE_SENT;
        }
    }
    if pending && same == 1 && turn == 1 && shown == 1 {
        result |= KEEP;
    }
    Some(result)
}

// Sample the pending ticket, wire candidate, queued draw and last
// confirmation together. Java supplies one identity comparison (queue
// and confirmation may reference the very same VM object). All epoch,
// deadline, distance and generation comparisons below are full width.
#[derive(Clone, Copy, Default)]
struct Reading {
    present: bool,
    fresh: bool,
    meters: i32,
    epoch: i64,
    generation: i64,
    at: i64,
}

fn wide(lo: i32, hi: i32) -> i64 {
    i64::from(lo as u32) | (i64::from(hi) << 32)
}

impl Reading {
    fn capture(row: &[i32; 8]) -> Option<Self> {
        let &[mark, meters, el, eh, gl, gh, lo, hi] = row;
        // The frame is reused. Never read a stale key from an absent slot.
        if mark == 0 {
            return Some(Self::default());
        }
        if !matches!(mark, 1 | 3) {
            return None;
        }
        Some(Self {
            present: true,
            fresh: mark == 3,
            meters,
            epoch: wide(el, eh),
            generation: wide(gl, gh),
            at: wide(lo, hi),
        })
    }
}

fn inspect(words: &[i32], now: i64, shown: i64) -> Option<i32> {
    let [flow, owner, emitted, repeat, el, eh, gl, gh, lo, hi, rest @ ..] = words else {
        return None;
    };
    let ([s, q, c], []) = rest.as_chunks::<8>() else {
        return None;
    };
    let s = Reading::capture(s)?;
    let q = Reading::capture(q)?;
    let c = Reading::capture(c)?;
    let epoch = wide(*el, *eh);
    let generation = wide(*gl, *gh);
    let ready = wide(*lo, *hi);
    let bit = |v: bool| i32::from(v);
    let plan = view(
        &[
            *owner,
            bit(flow & delivery::KEEPING != 0),
            bit(flow & delivery::DELIVERING != 0),
            bit(flow & delivery::DETACHED != 0),
            bit(s.present && s.epoch == epoch && s.generation == generation),
            bit(q.present),
            bit(q.epoch == epoch),
            bit(q.generation < generation),
            bit(q.at == ready),
            q.meters,
            *emitted,
            bit(c.present && c.epoch == epoch),
            *repeat,
            bit(flow & delivery::TURN != 0),
            bit(c.present && c.generation == shown),
            *lo,
            *hi,
        ],
        now,
        c.at,
    )?;
    let picked = if plan & DRAW_QUEUE != 0 { q } else { s };
    if !picked.present {
        return Some(plan);
    }
    let commit = receipt(
        picked.fresh,
        picked.meters,
        *emitted,
        picked.at == ready,
        c.present && (c.epoch != picked.epoch || c.generation != picked.generation),
    );
    Some(plan | (commit << 8))
}

fn receipt(fresh: bool, distance: i32, emitted: i32, same_stamp: bool, replaced: bool) -> i32 {
    if fresh && distance >= 0 && distance == emitted && same_stamp {
        CONFIRM
    } else if replaced {
        LOST
    } else {
        0
    }
}

pub(super) fn verified_total(measured: i32, current: i32, total: i32) -> i32 {
    if measured == 1 && current >= 0 && total >= current {
        total
    } else {
        -1
    }
}

#[inline(never)]
pub(super) fn dispatch(op: i32, v: &[i32], now: i64, aux: i64) -> Option<i32> {
    Some(match (op, v) {
        (152, _) => return inspect(v, now, aux),
        (153, &[same, status, waiting, pair, lo, hi]) => {
            // A late position may survive a preset change only within BOTH
            // the original pair deadline and the new preset's state window.
            let until = i64::from(hi) << 32 | i64::from(lo as u32);
            if same == 0 {
                CANCEL
            } else if status == 2 {
                WAIT
            } else if waiting == 0
                && now < until
                && (0..i64::from(pair)).contains(&now.saturating_sub(aux))
            {
                REJOIN | PASS
            } else {
                REJOIN
            }
        }
        (156, &[waiting, same, status]) => {
            let reset = waiting == 0 || same == 0;
            i32::from(reset) | (i32::from(status == 3) << 1)
        }
        (157, &[same, meters, received]) => {
            i32::from(same == 1 && meters >= 0 && meters == received)
        }
        (158, &[lo, hi]) => {
            let scheduled = i64::from(hi) << 32 | i64::from(lo as u32);
            if scheduled != 0 && scheduled <= aux {
                0
            } else {
                aux.saturating_sub(now).clamp(1, i64::from(i32::MAX)) as i32
            }
        }
        (159, &[nonblank, matches, destinations, previous]) => i32::from(
            nonblank == 1 && matches == 1 && destinations >= 0 && destinations == previous,
        ),
        _ => return None,
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn draw_may_consume_an_earlier_step_only_once() {
        let mut frame = [1, 0, 0, 0, 1, 1, 1, 1, 1, 25, 25, 1, 0, 1, 1, 100, 0];
        assert_eq!(
            view(&frame, 15100, 0),
            Some(QUEUED | DRAW_QUEUE | USE_QUEUED | KEEP)
        );
        frame[12] = 1;
        assert_eq!(
            view(&frame, 15100, 0),
            Some(QUEUED | DRAW_QUEUE | IGNORE_SENT | KEEP)
        );
        for now in [0, 99, 15101, i64::MAX] {
            assert_eq!(
                view(&frame, now, 0),
                Some(IGNORE_SENT | BLOCK | KEEP | CANCEL_FAILED)
            );
        }
        for i in [5, 6, 7, 8, 9] {
            let mut changed = frame;
            changed[i] = 0;
            assert_eq!(
                view(&changed, 100, 0),
                Some(IGNORE_SENT | BLOCK | KEEP | CANCEL_FAILED)
            );
        }
        frame[3] = 1;
        frame[5] = 0;
        assert_eq!(
            view(&frame, 15100, 100),
            Some(DRAW_CONFIRMED | IGNORE_SENT | CANCEL_FAILED)
        );
        assert_eq!(view(&frame, 15101, 100), Some(IGNORE_SENT | CANCEL_FAILED));
        assert_eq!(view(&frame, 99, 100), Some(IGNORE_SENT | CANCEL_FAILED));
    }
    #[test]
    fn one_view_selects_and_confirms_only_the_expected_generation() -> Result<(), &'static str> {
        let mut frame = [0; 34];
        // Ticket and wire are step 3. The earlier draw was for step 2 at
        // a clock just before a low-word wrap. Confirmation is for step 1.
        frame[..10].copy_from_slice(&[delivery::TURN, 1, 151, 0, 11, 2, 3, 1, -37, 4]);
        frame[10..18].copy_from_slice(&[3, 95, 11, 2, 3, 1, 5, 5]);
        frame[18..26].copy_from_slice(&[3, 151, 11, 2, 2, 1, -37, 4]);
        frame[26..].copy_from_slice(&[3, 700, 11, 2, 1, 1, -900, 4]);
        let at = wide(-37, 4);
        let shown = wide(1, 1);
        let wanted = QUEUED | DRAW_QUEUE | USE_QUEUED | KEEP | (CONFIRM << 8);
        assert_eq!(inspect(&frame, at + 15000, shown), Some(wanted));
        assert_eq!(
            inspect(&frame, at + 15001, shown),
            Some(BLOCK | IGNORE_SENT | CANCEL_FAILED | KEEP | (LOST << 8))
        );
        // A changed high word must never match a previous clock or route.
        for index in [13, 15, 21, 25] {
            let mut bad = frame;
            *bad.get_mut(index).ok_or("invalid word offset")? += 1;
            assert_eq!(inspect(&bad, at, shown).map(|v| v & DRAW_QUEUE), Some(0));
        }
        let mut missing = frame;
        missing[18] = 0;
        let old = inspect(&missing, at, shown).ok_or("missing view")?;
        missing[19..26].fill(i32::MAX);
        assert_eq!(inspect(&missing, at, shown), Some(old));
        assert_eq!(old & DRAW_QUEUE, 0);
        missing[18] = 4;
        assert_eq!(inspect(&missing, at, shown), None);
        assert_eq!(inspect(&frame[..33], at, shown), None);
        Ok(())
    }

    #[test]
    fn cutoff_reversal_and_callback_commit() {
        let pair = [1, 3, 0, 1500, 5000, 0];
        for (now, start, expected) in [
            (4999, 3500, REJOIN | PASS),
            (5000, 3501, REJOIN),
            (4999, 3499, REJOIN),
            (4900, 5000, REJOIN),
        ] {
            assert_eq!(dispatch(153, &pair, now, start), Some(expected));
        }
        assert_eq!(verified_total(1, 50, 49), -1);
        assert_eq!(verified_total(1, 50, 50), 50);
        assert_eq!(verified_total(0, 50, 600), -1);
        assert_eq!(verified_total(1, -1, 600), -1);
        assert_eq!(receipt(true, 50, 50, true, false), CONFIRM);
        assert_eq!(receipt(false, 50, 50, true, true), LOST);
        assert_eq!(receipt(true, 50, 49, true, false), 0);
        assert_eq!(dispatch(157, &[1, -1, -1], 0, 0), Some(0));
        assert_eq!(dispatch(158, &[0, 0], 105, 100), Some(1));
        assert_eq!(dispatch(158, &[100, 0], 105, 100), Some(0));
        for op in 152..=159 {
            assert_eq!(dispatch(op, &[], 0, 0), None);
        }
    }
}
