// SPDX-License-Identifier: GPL-3.0-or-later
//! AA service lifecycle. Only comparison results cross this boundary.
//! Stopping an active route permits the same GPM manager to be used again.
//! A destroyed instance cannot resume, even if no replacement has spoken.

pub(super) fn observe(row: &[i32], event: i64, _: i64) -> i32 {
    match (event, row) {
        // 0 live, 1 ignore, 2 discard the older manager's local state.
        (1, [1, _, _, _]) => 1,
        (1, [0, _, 1, 1]) => 2,
        (1, [0, 1, 1, 0]) => 1,
        (1, [0, _, _, _]) => 0,
        // A distance can open a route only before a STATE-capable phone
        // has identified itself. Never replace the speaker on a distance.
        (2, [turn, assigned, states, same]) => {
            let adopt = *turn == 1 || (*assigned == 0 && *states == 0);
            i32::from(adopt) | (i32::from(adopt || *same == 1) << 1)
        }
        // The cross-projection check may require a live property read;
        // reject retired and mismatched speakers before asking for it.
        (3, [0, 0, 0, _, 0]) | (3, [0, 0, 1, 1, _]) => 1,
        (3, [_, _, _, _, _]) => 0,
        (4, [empty, same, continued]) => i32::from(*empty == 1 || *same == 1 || *continued == 1),
        // A newer local write must keep both its receipt and ownership.
        // A peer veto consumes the *old* receipt without publishing a clear.
        (5, [1, 1, 1, 1, 0]) => 1,
        (5, [1, 1, 1, _, _]) => 2,
        (5, [_, _, _, _, _]) => 0,
        // NAVIGATION_STATUS_INACTIVE ends the session. REROUTING cancels
        // only the step. Capture a confirmed arrival before either reset.
        (6, [2, 19]) => 7,
        (6, [2, _]) => 3,
        (6, [3, _]) => 1,
        (6, [_, _]) => 0,
        // AA tunnel delivery: Android compares identity and supplies raw
        // observations. Never attach a previous countdown to the next step.
        (7, [state, 1, 1, 1, 1, 1, 0, 0, 1, 1, 0]) => {
            i32::from(*state & (2 | 4 | 8 | 4096) == 2 | 4 | 4096)
        }
        (7, [_, _, _, _, _, _, _, _, _, _, _]) => 0,
        (8, [state, 1, 1, 1, 1, 1]) => i32::from(*state & 2 != 0),
        (8, [_, _, _, _, _, _]) => 0,
        // A pending state has no distance of its own yet. Never turn a
        // cancellation into a wait.
        (9, [target, pending, whole]) => {
            if *target >= 0 && (*pending, *whole) == (1, 0) {
                -1
            } else {
                *target
            }
        }
        // F1: 0 no strip, 1 issue one actual call, 2 unchanged.
        // A previously unacknowledged attempt must be retried, even when
        // the retained bytes are identical after the other projection ended.
        (10, [0, _, _, _, _]) => 0,
        (10, [1, 0, 1, shown, present]) if shown == present => 2,
        (10, [1, _, _, _, _]) => 1,
        // The call must still own the pending image, receiver, service
        // and peer lane stamp. Stop/destroy invalidate the image separately.
        (11, [1, 1, 1, 1]) => 1,
        (11, [_, _, _, _]) => 0,
        _ => -1,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn only_a_returned_current_frame_advances_aas_lane_clock() {
        for bits in 0..32 {
            let facts = [
                bits & 1,
                (bits >> 1) & 1,
                (bits >> 2) & 1,
                (bits >> 3) & 1,
                (bits >> 4) & 1,
            ];
            let plan = observe(&facts, 10, 0);
            if facts[0] == 0 {
                assert_eq!(plan, 0);
            } else if facts[1] == 0 && facts[2] == 1 && facts[3] == facts[4] {
                assert_eq!(plan, 2);
            } else {
                assert_eq!(plan, 1);
            }
            assert_eq!(observe(&facts[..4], 11, 0), i32::from(bits & 15 == 15));
        }
    }
    #[test]
    fn destruction_is_terminal_and_ordinary_stop_is_not() {
        for flags in 0..16 {
            let f = [
                flags & 1,
                (flags >> 1) & 1,
                (flags >> 2) & 1,
                (flags >> 3) & 1,
            ];
            let [closed, retired, other, stop] = f;
            let result = observe(&f, 1, 0);
            assert_eq!(
                result == 0,
                closed == 0 && (other == 0 || retired == 0 && stop == 0)
            );
            assert_eq!(result == 2, closed == 0 && other == 1 && stop == 1);
            let receipt = observe(&f, 2, 0);
            assert_eq!(receipt & 1 != 0, closed == 1 || retired == 0 && other == 0);
            assert_eq!(receipt & 2 != 0, receipt & 1 != 0 || stop == 1);
        }
    }
    #[test]
    fn a_stale_clear_cannot_retire_the_replacement() {
        for n in 0..32 {
            let f = [n & 1, (n >> 1) & 1, (n >> 2) & 1, (n >> 3) & 1, n >> 4];
            let answer = observe(&f, 5, 0);
            assert_eq!(answer == 0, n & 7 != 7);
            assert_eq!(answer == 1, n == 15);
        }
        for status in -1..5 {
            let end = observe(&[status, 19], 6, 0);
            let again = observe(&[status, 20], 6, 0);
            assert_eq!(end & 3, again);
            assert_eq!(end & 4 != 0, status == 2);
            assert_eq!(again & 1 != 0, matches!(status, 2 | 3));
            assert_eq!(again & 2 != 0, status == 2);
        }
    }

    #[test]
    fn tunnel_write_requires_each_receipt_and_observation() {
        let proof = [4102, 1, 1, 1, 1, 1, 0, 0, 1, 1, 0];
        assert_eq!(observe(&proof, 7, 0), 1);
        for bit in 1..proof.len() {
            let mut changed = proof;
            *changed.get_mut(bit).unwrap() ^= 1;
            assert_eq!(observe(&changed, 7, 0), 0);
        }
        for target in [-2, -1, 0, 2] {
            assert_eq!(observe(&[target, 1, 0], 9, 0), target.min(-1));
            assert_eq!(observe(&[target, 1, 1], 9, 0), target);
        }
    }

    #[test]
    fn no_drawing_across_mixups_and_ended_guidance() {
        for n in 0..32 {
            let f = [
                n & 1,
                (n >> 1) & 1,
                (n >> 2) & 1,
                (n >> 3) & 1,
                (n >> 4) & 1,
            ];
            let [passed, blocked, current, same, over] = f;
            assert_eq!(
                observe(&f, 3, 0) == 1,
                passed == 0 && blocked == 0 && if current == 0 { over == 0 } else { same == 1 }
            );
        }
        assert_eq!(observe(&[0, 0, 0], 4, 0), 0);
        assert_eq!(observe(&[0, 0, 1], 4, 0), 1);
    }
}
