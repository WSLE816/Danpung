// SPDX-License-Identifier: GPL-3.0-or-later
//! One Android receiver owns the monitor and the byte[] references. A close
//! invalidates deliveries immediately, even if the metadata queue is full.
//! Only the worker can acknowledge cleanup and re-enable the new channel.

use super::request::MAX_MESSAGE;
use crate::{cc_guard::SETTLE, schedule};
use d_kitkat_rt::{record, words::Record};

const CAP: i32 = 16;
const EVENTS: usize = 8;
const DECLARED: i32 = 1;
const OPEN: i32 = 2;
const CLOSE: i32 = 3;

record!(Channel {
    open: bool,
    ever: bool,
    reset: bool,
    declared: i64,
    opened: i64,
    deadline: i64,
    replay: i64,
    head: i32,
    queued: i32,
    dropped: i32,
    first_drop: i32,
    burst: i32,
    count: i32,
    events: [i32; EVENTS],
    times: [i64; EVENTS],
});

impl Channel {
    fn event(&mut self, kind: i32, value: i64) -> Option<i32> {
        let at = usize::try_from(self.count).ok()?;
        if at < EVENTS {
            *self.events.get_mut(at)? = kind;
            *self.times.get_mut(at)? = value;
            self.count = self.count.checked_add(1)?;
        }
        Some(1)
    }

    fn take_event(&mut self, header: &mut [i32; 9]) -> Option<i32> {
        if self.count <= 0 || self.reset {
            return None;
        }
        let kind = self.events[0];
        let mut value = self.times[0];
        if kind == OPEN {
            value = if self.declared < 0 {
                -1
            } else {
                value.saturating_sub(self.declared)
            };
        }
        value.put(&mut header.iter_mut())?;
        self.count = self.count.checked_sub(1)?;
        self.events.rotate_left(1);
        self.times.rotate_left(1);
        Some(kind)
    }

    fn enqueue(&mut self, size: i64, kind: i64) -> Option<i32> {
        if !self.open {
            return Some(0);
        }
        if usize::try_from(size).ok()? > MAX_MESSAGE || self.queued >= CAP {
            if self.dropped == 0 {
                self.first_drop = i32::try_from(kind).ok()?;
            }
            self.dropped = self.dropped.saturating_add(1);
            return Some(0);
        }
        let index = self.head.checked_add(self.queued)? % CAP;
        self.queued = self.queued.checked_add(1)?;
        index.checked_add(1)
    }

    fn take(&mut self, h: &mut [i32; 9], now: i64, wake: i64) -> Option<i32> {
        if self.reset || self.count != 0 {
            return None;
        }
        let next = schedule::plan(
            85,
            &[
                self.burst,
                self.dropped,
                self.queued,
                i32::from(self.declared >= 0),
                h[0],
                h[1],
                h[2],
                (self.deadline >> 32) as i32,
                self.deadline as i32,
                (self.replay >> 32) as i32,
                self.replay as i32,
            ],
            now,
            wake,
        )?;
        match next {
            schedule::TURN => self.burst = 0,
            schedule::LOST => {
                h[0] = self.dropped;
                h[1] = self.first_drop;
                self.dropped = 0;
            }
            schedule::MESSAGE => {
                h[0] = self.head;
                self.head = self.head.checked_add(1)? % CAP;
                self.queued = self.queued.checked_sub(1)?;
            }
            schedule::TIMER => self.deadline = -1,
            schedule::REPLAY => self.replay = now,
            _ => {}
        }
        if matches!(next, schedule::LOST | schedule::MESSAGE) {
            self.burst = self.burst.saturating_add(1).min(CAP);
        }
        Some(next)
    }

    fn step(&mut self, op: i32, h: &mut [i32; 9], x: i64, y: i64) -> Option<i32> {
        if !(0..CAP).contains(&self.head)
            || !(0..=CAP).contains(&self.queued)
            || !(0..=EVENTS as i32).contains(&self.count)
        {
            return None;
        }
        match op {
            170 => {
                *self = Self {
                    declared: -1,
                    deadline: x.saturating_add(SETTLE),
                    replay: -1,
                    ..Self::default()
                };
                Some(1)
            }
            171 if self.declared < 0 => {
                self.declared = x;
                self.deadline = x.saturating_add(SETTLE);
                self.event(DECLARED, x)
            }
            172 => {
                self.open = true;
                self.ever = true;
                self.opened = x;
                self.event(OPEN, x)
            }
            173 if self.open => {
                self.open = false;
                self.reset = true;
                self.queued = 0;
                self.dropped = 0;
                self.burst = 0;
                self.event(CLOSE, x.saturating_sub(self.opened))
            }
            171 | 173 => Some(0),
            174 => self.enqueue(x, y),
            175 if self.reset => {
                self.reset = false;
                Some(i32::from(self.open && (h[1] < 0 || h[0] & !h[1] != 0)))
            }
            176 => self.take_event(h),
            // 6..8 precede all data and all timers. Wait codes start at 10.
            177 if self.count > 0 => self.take_event(h)?.checked_add(5),
            177 => self.take(h, x, y),
            178 => {
                if self.deadline >= 0 && x >= self.deadline {
                    self.deadline = -1;
                }
                Some(1)
            }
            _ => None,
        }
    }
}

#[inline(never)]
pub(crate) fn dispatch(op: i32, frame: &mut [i32], x: i64, y: i64) -> Option<i32> {
    let (header, state) = frame.split_first_chunk_mut::<9>()?;
    let mut channel = Channel::get(&mut state.iter())?;
    let result = channel.step(op, header, x, y)?;
    channel.declared.put(&mut header.get_mut(4..)?.iter_mut())?;
    channel.opened.put(&mut header.get_mut(6..)?.iter_mut())?;
    header[8] = i32::from(channel.open)
        | (i32::from(channel.open && !channel.reset) << 1)
        | (i32::from(channel.ever) << 2)
        | (i32::from(channel.declared >= 0) << 3)
        | (i32::from(channel.reset) << 4)
        | (i32::from(channel.count > 0) << 5);
    channel.put(&mut state.iter_mut())?;
    Some(result)
}

// Worker decisions made after each potentially re-entrant socket callback.
// An open never replaces the declaration and a loss must clear subscriptions.
pub(crate) fn effects(op: i32, v: &[i32]) -> Option<i32> {
    const RESET_LISTEN: i32 = 1;
    const REFRESH: i32 = 2;
    const PUBLISH: i32 = 4;
    match (op, v) {
        (201, &[event, shown, enabled, status, blocked]) => {
            let mut flags = match event {
                DECLARED | CLOSE => RESET_LISTEN,
                OPEN if enabled < 0 || shown & !enabled != 0 => REFRESH,
                OPEN => 0,
                _ => return None,
            };
            if blocked == 0 && status > 0 {
                flags |= PUBLISH;
            }
            let display = if event == OPEN {
                OPEN
            } else if status == 4 {
                DECLARED
            } else {
                status
            };
            Some(flags | (display << 8))
        }
        // Avoid a redundant read after a no-op LISTEN. Unsubscribe does
        // not cancel the wake for a previously accepted SET.
        (202, &[listeners, requests, canonical])
            if listeners >= 0 && (0..=4).contains(&requests) =>
        {
            Some(if listeners == 0 {
                if requests == 0 {
                    1
                } else {
                    2
                }
            } else if canonical == 0 {
                0
            } else {
                3
            })
        }
        _ => None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn listener_removal_preserves_pending_commands_and_guarded_status() {
        assert_eq!(effects(201, &[1, 0, 0, 4, 1]), Some(257));
        assert_eq!(effects(201, &[2, 12, 8, 2, 0]), Some(518));
        assert_eq!(effects(201, &[2, 8, 8, 2, 0]), Some(516));
        assert_eq!(effects(201, &[3, 0, 0, 0, 0]), Some(1));
        assert_eq!(effects(202, &[0, 0, 0]), Some(1));
        assert_eq!(effects(202, &[0, 1, 0]), Some(2));
        assert_eq!(effects(202, &[2, 0, 0]), Some(0));
        assert_eq!(effects(202, &[2, 1, 1]), Some(3));
    }

    fn fire(f: &mut [i32; 52], op: i32, x: i64, y: i64) -> i32 {
        dispatch(op, f, x, y).unwrap()
    }
    #[test]
    fn closing_before_worker_adoption_fences_old_and_keeps_new_packets() {
        let mut frame = [0; 52];
        let f = &mut frame;
        fire(f, 170, 1, 0);
        assert_eq!(fire(f, 174, 1, 0), 0);
        assert_eq!(fire(f, 171, 2, 0), 1);
        assert_eq!(fire(f, 171, 30, 0), 0);
        fire(f, 172, 20, 0);
        assert_eq!(fire(f, 174, 4, 1), 1);
        for _ in 0..17 {
            assert_eq!(fire(f, 173, 35, 0), 1);
            assert_eq!(fire(f, 173, 36, 0), 0);
            fire(f, 172, 40, 0);
            assert_eq!(f[8] & 19, 17);
            assert_eq!(dispatch(177, f, 100, 0), None);
        }
        assert_eq!(fire(f, 174, 4, 7), 1);
        f[0] = 8;
        f[1] = 4;
        assert_eq!(fire(f, 175, 0, 0), 1);
        assert_eq!(f[8] & 19, 3);
        for (i, expected) in [1, 2, 3, 2, 3, 2, 3, 2].into_iter().enumerate() {
            assert_eq!(fire(f, 176, 0, 0), expected);
            if i == 1 {
                assert_eq!(i64::get(&mut f.iter()), Some(18));
            }
        }
        f[..3].fill(0);
        assert_eq!(fire(f, 177, 60, 100), 3);
        assert_eq!(f[0], 0);
        assert_eq!(fire(f, 177, 60, 100), 5);
        assert_eq!(fire(f, 177, 60, 100), 50);
    }
    #[test]
    fn lifecycle_always_precedes_the_later_packet() {
        let mut f = [0; 52];
        fire(&mut f, 170, 1, 0);
        fire(&mut f, 171, 2, 0);
        fire(&mut f, 172, 4, 0);
        fire(&mut f, 173, 6, 0);
        fire(&mut f, 172, 8, 0);
        fire(&mut f, 174, 1, 0);
        assert_eq!(dispatch(177, &mut f, 9, 8), None);
        fire(&mut f, 175, 0, 0);
        for (kind, value) in [(6, 2), (7, 2), (8, 2), (7, 6)] {
            assert_eq!(fire(&mut f, 177, 9, 8), kind);
            assert_eq!(i64::get(&mut f.iter()), Some(value));
        }
        assert_eq!(fire(&mut f, 177, 9, 8), schedule::MESSAGE);
    }

    #[test]
    fn malformed_and_burst_input_do_not_starve_the_car() {
        let mut f = [0; 52];
        fire(&mut f, 170, 10, 0);
        fire(&mut f, 172, 20, 0);
        assert_eq!(fire(&mut f, 176, 0, 0), 2);
        assert_eq!(i64::get(&mut f.iter()), Some(-1));
        for n in 0..CAP {
            assert_eq!(fire(&mut f, 174, 8192, 0), n + 1);
        }
        assert_eq!(fire(&mut f, 174, 8193, 17), 0);
        assert_eq!(fire(&mut f, 174, 2, 9), 0);
        for n in 0..16 {
            f[..3].fill(0);
            let k = fire(&mut f, 177, 200, 199);
            if n == 0 {
                assert_eq!(k, 2);
                assert_eq!(&f[..2], &[2, 17]);
            } else {
                assert_eq!(k, 3);
                assert_eq!(f[0], n - 1);
            }
        }
        assert_eq!(fire(&mut f, 177, 201, 199), 1);
        assert_eq!(fire(&mut f, 177, 202, 300), 3);
        assert_eq!(f[0], 15);
        f[..3].fill(0);
        assert_eq!(fire(&mut f, 177, 20_010, 30_000), 4);
        assert_eq!(dispatch(177, &mut f[..49], 0, 0), None);
    }
}
