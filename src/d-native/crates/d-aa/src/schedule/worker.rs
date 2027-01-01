// SPDX-License-Identifier: GPL-3.0-or-later
//! The worker is serial. Channel callbacks only enqueue, and never touch
//! these clocks. Distinguish the queue wake, next read, and last good read.
//! Events 0/1 reset, 2 wakes, 3/4 acknowledge LISTEN/group, 5/6 record
//! a read, 7 answers a subscription, 8/9 bracket a tick, 10..13 settle,
//! recover, wait for a command, or sleep until the next channel event.
use super::{controller, reading, EXPIRED, READ_MS, STALE_MS};
use d_kitkat_rt::{record, words::Record};

record!(Clock {
    wake: i64,
    read: i64,
    sampled: i64,
    front: bool,
    failed: bool,
    group: bool,
    enabled: i32,
});

impl Clock {
    fn expire(&mut self, now: i64, cached: bool) -> i32 {
        if !cached {
            return 0;
        }
        let age = now.saturating_sub(self.sampled);
        if self.sampled < 0 || !(0..=STALE_MS).contains(&age) {
            return 2;
        }
        // A quiet read failure must not wait for the next full second if
        // the last known value is about to expire. This does not advance
        // a queued write, which has a separate (stricter) freshness test.
        if self.failed {
            let until = self.sampled.saturating_add(STALE_MS + 1);
            self.read = self.read.min(until);
        }
        0
    }
    fn worker(&mut self, event: i64, now: i64, input: &[i32]) -> Option<i32> {
        let &[listeners, queued, shown, phase, arg, present] = input else {
            return None;
        };
        if !(0..=22).contains(&listeners)
            || !(0..=4).contains(&queued)
            || !matches!(present, 0 | 1)
            || now < 0
        {
            return None;
        }
        let cached = present != 0;
        let next = now.saturating_add(READ_MS);
        match event {
            0 | 1 => {
                if event == 0 {
                    // Foreground belongs to the Activity. A LISTEN reopen
                    // on the same screen is not a resume transition.
                    self.front = false;
                    self.enabled = arg;
                } else if self.group {
                    self.enabled = -1;
                }
                self.group = false;
                self.wake = i64::MAX;
                self.read = 0;
                self.failed = false;
                self.sampled = if event == 0 && cached { now } else { -1 };
            }
            2 => self.wake = 0,
            3 => {
                let reason = crate::control::channel::effects(202, &[listeners, queued, arg])?;
                if reason == 1 {
                    self.wake = i64::MAX;
                }
                return Some(reason);
            }
            4 => {
                self.enabled = arg;
                self.group = true;
            }
            5 if cached => {
                self.sampled = now;
                self.failed = false;
            }
            6 => self.failed = true,
            7 if matches!(arg, 0 | 1) => {
                let report = reading(now, self.sampled, cached, arg == 0);
                self.read = now.saturating_add(i64::from(report & (EXPIRED - 1)));
                self.wake = if queued > 0 {
                    self.read.min(self.wake)
                } else {
                    self.read
                };
                return Some(if report & EXPIRED != 0 {
                    2
                } else if arg == 0 {
                    1
                } else if self.front {
                    4
                } else {
                    3
                });
            }
            8 if (0..4).contains(&arg) => {
                let front = arg & 1;
                let plan = controller(
                    &[
                        front,
                        i32::from(self.front),
                        listeners,
                        queued,
                        shown,
                        self.enabled,
                        arg >> 1,
                        phase,
                    ],
                    now,
                    self.read,
                )?;
                self.front = front == 1;
                if plan & 8 != 0 {
                    self.read = now;
                }
                let action = plan & 7;
                if action >= 6 {
                    self.read = next;
                }
                self.wake = if action == 0 { i64::MAX } else { next };
                return Some(plan);
            }
            9 => {
                let expired = self.expire(now, cached);
                if arg >= 4 {
                    self.wake = self.read;
                }
                return Some(expired);
            }
            10 => {
                self.read = next;
                self.expire(now, cached);
                self.wake = if queued > 0 {
                    0
                } else if listeners == 0 {
                    i64::MAX
                } else {
                    self.read
                };
            }
            11 => {
                self.read = next;
                self.expire(now, cached);
                self.wake = if queued == 0 && listeners == 0 {
                    i64::MAX
                } else {
                    self.read
                };
            }
            12 if arg >= 0 => self.wake = now.saturating_add(i64::from(arg)),
            13 => self.wake = i64::MAX,
            _ => return None,
        }
        Some(0)
    }
}

pub(crate) fn update(words: &mut [i32], event: i64, now: i64) -> Option<i32> {
    let (state, input) = words.split_at_mut_checked(10)?;
    let mut clock = Clock::get(&mut state.iter())?;
    let out = clock.worker(event, now, input)?;
    clock.put(&mut state.iter_mut())?;
    Some(out)
}

#[cfg(test)]
mod tests {
    use super::*;
    fn state(v: &[i32]) -> Clock {
        Clock::get(&mut v.iter()).unwrap()
    }
    #[test]
    fn expiry_is_not_rounded_to_the_next_poll() {
        for origin in [0, 1, i64::from(u32::MAX) - 1200] {
            for gap in 0..=2501 {
                let mut v = [0; 16];
                v[10] = 1;
                v[15] = 1;
                let at = origin + gap;
                update(&mut v, 0, origin).unwrap();
                v[14] = 1;
                assert_eq!(update(&mut v, 8, at), Some(15));
                update(&mut v, 6, at).unwrap();
                v[14] = 7;
                let expired = update(&mut v, 9, at).unwrap();
                if gap <= 2500 {
                    assert_eq!(expired, 0);
                    let c = state(&v);
                    assert_eq!(c.wake, (at + 1000).min(origin + 2501));
                    assert_eq!(c.read, c.wake);
                } else {
                    assert_eq!(expired, 2);
                }
            }
        }
    }
    #[test]
    fn a_duplicate_listen_respects_the_write_deadline_and_close_retires_the_sample() {
        let mut v = [0; 16];
        v[15] = 1;
        update(&mut v, 0, 100).unwrap();
        v[14] = 17;
        update(&mut v, 4, 100).unwrap();
        v[11] = 1;
        v[14] = 180;
        update(&mut v, 12, 100).unwrap();
        v[14] = 0;
        assert_eq!(update(&mut v, 3, 110), Some(2));
        assert_eq!(state(&v).wake, 280);
        assert_eq!(update(&mut v, 7, 125), Some(1));
        assert_eq!(state(&v).wake, 280);
        v[11] = 0;
        update(&mut v, 1, 130).unwrap();
        let c = state(&v);
        assert_eq!(
            (c.wake, c.read, c.sampled, c.enabled, c.failed, c.front),
            (i64::MAX, 0, -1, -1, false, false)
        );
        assert_eq!(update(&mut v, 9, 140), Some(2));
    }
    #[test]
    fn malformed_or_reversed_ticks_never_publish_a_fresh_sample() {
        let mut v = [0; 16];
        v[15] = 1;
        update(&mut v, 0, 2000).unwrap();
        assert_eq!(update(&mut v, 9, 1999), Some(2));
        let prior = v;
        assert_eq!(update(&mut v, 5, -1), None);
        assert_eq!(update(&mut v[..15], 5, 2001), None);
        assert_eq!(prior, v);
    }
}
