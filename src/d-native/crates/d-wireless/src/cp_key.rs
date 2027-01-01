// SPDX-License-Identifier: GPL-3.0-or-later
//! The stock DipoService key hook already checked the phone shortcut feature.
//! A short press can open the idle phone screen only once, after both edges
//! have sampled the same owner. No monitor is held across OEM reads.
use d_kitkat_rt::{record, words::Record};

record!(Press {
    tag: i32,
    phase: i32,
    when: i64,
    generation: i64,
    finals: i64,
});

impl Press {
    fn advance(
        &mut self,
        action: i32,
        facts: i32,
        tag: i32,
        now: i64,
        generation: i64,
        finals: i64,
    ) -> i64 {
        // Current, no event flags, same Context as the accepted down.
        let live = facts & 3 == 3;
        let same = self.generation == generation
            && self.finals == finals
            && (0..500_000_000).contains(&now.saturating_sub(self.when));
        if tag == 0 {
            self.tag = self.tag.wrapping_add(1).max(1);
            self.phase = match action {
                0 if live => {
                    self.when = now;
                    self.generation = generation;
                    self.finals = finals;
                    1
                }
                1 if live && facts & 4 != 0 && self.phase == 2 && same => 3,
                _ => 0,
            };
            return if self.phase == 0 {
                0
            } else {
                i64::from(self.tag)
            };
        }
        // Another edge while the reads were in flight owns the newer tag.
        if self.tag != tag {
            return 0;
        }
        let old = self.phase;
        self.phase = 0;
        if !live || !same {
            return 0;
        }
        match (old, action) {
            (1, 0) => {
                self.phase = 2;
                1
            }
            (3, 1) => 2,
            _ => 0,
        }
    }
}

pub(super) fn edge(
    action: i32,
    facts: i32,
    tag: i32,
    row: &mut [i32],
    now: i64,
    generation: i64,
) -> Option<i64> {
    let [lo, hi, s @ ..] = row else {
        return None;
    };
    if s.len() != 8 {
        return None;
    }
    let finals = (i64::from(*hi) << 32) | i64::from(*lo as u32);
    let mut press = Press::get(&mut s.iter())?;
    let result = press.advance(action, facts, tag, now, generation, finals);
    press.put(&mut s.iter_mut())?;
    Some(result)
}

pub(super) fn decide(op: i32, a: i32, b: i32, c: i32, d: i32, now: i64, start: i64) -> i32 {
    let result = match op {
        // DiPO active, no phone call, no speech, no telematics call.
        735 => (a, b, c, d) == (1, 0, 0, 0),
        // The long-press field is final only on the release edge.
        736 => matches!(a, 1 | 2) && b == 0 && (now == 0 || c == 0) && d == 0,
        737 => {
            return if a >= 0 && b >= 0 {
                i32::from(a != 0 || b == 1)
            } else {
                -1
            }
        }
        738 => {
            return match (a, b) {
                (0, _) | (1, 1) => 0,
                (1, 0) => 1,
                _ => -1,
            }
        }
        739 => {
            a == 1
                || (b == 0
                    && start >= 0
                    && (0..=5_000_000_000).contains(&now.saturating_sub(start)))
        }
        // No detach while another side is live. Only the crash guard can
        // supersede an in-flight BT attach or the two second grace period.
        740 => {
            a == 128
                && (c == 1
                    || (b == 0 && (start == 0 || now.saturating_sub(start) >= 2_000_000_000)))
        }
        741 => a == 1 && b != 0x20 && c >= 0 && c != 1 && d == 0,
        _ => return -1,
    };
    i32::from(result)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn same_generation_before_and_after_the_last_oem_read() {
        let start = (1i64 << 34) - 50;
        for (dt, gen, end, ok) in [
            (0, 1, 2, true),
            (499_999_999, 1, 2, true),
            (500_000_000, 1, 2, false),
            (-1, 1, 2, false),
            (1, 2, 2, false),
            (1, 1, 3, false),
        ] {
            let mut row = [0; 10];
            row[0] = 2;
            assert_eq!(edge(0, 3, 0, &mut row, start, 1), Some(1));
            assert_eq!(edge(0, 3, 1, &mut row, start, 1), Some(1));
            assert_eq!(edge(1, 7, 0, &mut row, start, 1), Some(2));
            row[0] = end;
            assert_eq!(
                edge(1, 3, 2, &mut row, start + dt, gen),
                Some(if ok { 2 } else { 0 })
            );
            assert_eq!(edge(1, 7, 0, &mut row, start + dt, gen), Some(0));
        }
    }
    #[test]
    fn cancellation_and_stale_completion_never_inherit_a_newer_down() {
        let mut row = [0; 10];
        assert_eq!(edge(0, 3, 0, &mut row, 1, 1), Some(1));
        assert_eq!(edge(0, 3, 0, &mut row, 2, 1), Some(2));
        assert_eq!(edge(0, 3, 1, &mut row, 3, 1), Some(0));
        assert_eq!(edge(0, 3, 2, &mut row, 4, 1), Some(1));
        assert_eq!(edge(1, 5, 0, &mut row, 5, 1), Some(0));
        assert_eq!(edge(1, 7, 0, &mut row, 6, 1), Some(0));
    }
    #[test]
    fn only_the_half_open_accessory_can_be_released() {
        for flags in 0..256 {
            for (pending, guard, age, open) in [
                (1, 1, 0, true),
                (1, 0, 2_000_000_000, false),
                (0, 0, 1_999_999_999, false),
                (0, 0, 2_000_000_000, true),
            ] {
                assert_eq!(
                    decide(740, flags, pending, guard, 0, 5 + age, 5),
                    i32::from(open && flags == 128)
                );
            }
        }
    }
}
