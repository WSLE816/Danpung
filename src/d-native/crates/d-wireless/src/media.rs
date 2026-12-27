// SPDX-License-Identifier: GPL-3.0-or-later
//! Media popup receipt policy shared by DiPO and GPM. There are no global
//! slots. Each Android source owns a separate record, serialized by its
//! existing monitor. Neither titles nor player names cross the JNI boundary.
const KEY: i32 = 1;
const AUTO: i32 = 2;
const MID: i32 = 3;
const UNKNOWN: i32 = 4;
const TOUCH: i64 = 3_500;
const RESET: i64 = 6_000;
const KEY_LIFE: i64 = 5_000;

const PLAYING: i32 = 1;
const PAUSED: i32 = 2;
const TITLE: i32 = 4;
const PREVIOUS_OR_RUNNING: i32 = 8;
const BLANK: i32 = 16;
const SAME: i32 = 32;
const MANUAL: i32 = 64;
const ACTIVE: i32 = 128;
const AUTO_ENABLED: i32 = 256;

pub(super) fn enabled(kind: i32, auto: bool) -> bool {
    kind == KEY || auto && matches!(kind, AUTO | MID | UNKNOWN)
}

fn fresh(now: i64, at: i64, window: i64) -> bool {
    at >= 0 && now >= at && now.saturating_sub(at) <= window
}
fn age(now: i64, at: i64, limit: i64) -> i32 {
    if at < 0 || now < at {
        -1
    } else {
        now.saturating_sub(at).min(limit) as i32
    }
}
fn end(duration: i64) -> i64 {
    if duration > 4_000 {
        duration.saturating_sub(4_000)
    } else {
        duration.saturating_sub(1_500).max(1)
    }
}

#[derive(Clone, Copy)]
struct Event {
    now: i64,
    input: i64,
    touch: i64,
    flags: i32,
}
impl Event {
    fn has(self, flag: i32) -> bool {
        self.flags & flag != 0
    }
}

struct State {
    keys: [i64; 8],
    count: u32,
    previous: u32,
    duration: i64,
    pending: i64,
    pending_at: i64,
    position: i64,
    stamp: i64,
    reset: i64,
    played: i64,
    early: i64,
    rewind: i64,
    used: i64,
    deferred: i64,
    has_position: bool,
    rewound: bool,
    wait_key: bool,
}

impl State {
    fn load(words: &[[i32; 2]; 22]) -> Option<Self> {
        let [a, b, c, d, e, f, g, h, n, previous, duration, pending, pending_at, position, stamp, reset, played, early, rewind, used, deferred, bits] =
            words.map(|[hi, lo]| (i64::from(hi) << 32) | i64::from(lo as u32));
        if !(0..=8).contains(&n) || !(0..=255).contains(&previous) || !(0..=15).contains(&bits) {
            return None;
        }
        let initial = bits == 0;
        Some(Self {
            keys: [a, b, c, d, e, f, g, h],
            count: n as u32,
            previous: previous as u32,
            duration: if initial { -1 } else { duration },
            pending: if initial { -1 } else { pending },
            pending_at: if initial { -1 } else { pending_at },
            position,
            stamp,
            reset: if initial { -1 } else { reset },
            played: if initial { -1 } else { played },
            early: if initial { -1 } else { early },
            rewind: if initial { -1 } else { rewind },
            used: if initial { -1 } else { used },
            deferred: if initial { -1 } else { deferred },
            has_position: bits & 1 != 0,
            rewound: bits & 2 != 0,
            wait_key: bits & 4 != 0,
        })
    }
    fn save(&self, dst: &mut [[i32; 2]; 22]) {
        let [a, b, c, d, e, f, g, h] = self.keys;
        let bits = 8
            | i64::from(self.has_position)
            | (i64::from(self.rewound) << 1)
            | (i64::from(self.wait_key) << 2);
        *dst = [
            a,
            b,
            c,
            d,
            e,
            f,
            g,
            h,
            i64::from(self.count),
            i64::from(self.previous),
            self.duration,
            self.pending,
            self.pending_at,
            self.position,
            self.stamp,
            self.reset,
            self.played,
            self.early,
            self.rewind,
            self.used,
            self.deferred,
            bits,
        ]
        .map(|x| [(x >> 32) as i32, x as i32]);
    }
    fn pop(&mut self) {
        self.keys.rotate_left(1);
        self.count = self.count.saturating_sub(1);
        self.previous >>= 1;
        self.rewound = false;
    }
    fn touch(&self, e: Event) -> i64 {
        if self.used == e.touch {
            -1
        } else {
            e.touch
        }
    }
    fn manual(&self, e: Event) -> bool {
        self.count != 0 || fresh(e.now, self.rewind, 2_000) || fresh(e.now, self.touch(e), TOUCH)
    }
    fn expire(&mut self, e: Event) -> bool {
        let old = self.count;
        while self.count > 0 && !fresh(e.now, self.keys[0], KEY_LIFE) {
            self.pop();
        }
        if !fresh(e.now, self.rewind, 2_000) {
            self.rewind = -1;
        }
        if e.touch >= 0 && e.touch.abs_diff(e.now) > TOUCH as u64 {
            self.used = e.touch;
        }
        if !self.manual(e) {
            self.wait_key = false;
        }
        old != self.count
    }
    fn key(&mut self, e: Event) {
        self.expire(e);
        if self.count == 8 {
            self.pop();
        }
        if let Some(slot) = self.keys.get_mut(self.count as usize) {
            *slot = e.now;
            if e.has(PREVIOUS_OR_RUNNING) {
                self.previous |= 1 << (self.count & 7);
            }
            self.count = self.count.saturating_add(1);
        }
        self.wait_key = false;
        self.deferred = -1;
    }
    fn predicted(&self, e: Event) -> i64 {
        if e.has(PLAYING) && e.now >= self.stamp {
            self.position
                .saturating_add(e.now.saturating_sub(self.stamp))
        } else {
            self.position
        }
    }
    fn clock(&mut self, e: Event, running: bool) {
        if !fresh(e.now, self.early, RESET) {
            self.early = -1;
            self.played = -1;
        }
        if !fresh(e.now, self.reset, RESET) {
            self.reset = -1;
        }
        let old = self.predicted(e);
        if e.has(TITLE) && self.has_position && e.has(PLAYING) {
            let restart = (0..=2_000).contains(&e.input) && old.saturating_sub(e.input) > 1_500;
            if self.count > 0 && self.previous & 1 != 0 && restart {
                self.rewound = true;
            }
            let ordinary = e.input > RESET && (self.duration <= 0 || e.input < end(self.duration));
            if restart {
                // Preserve the largest old position but anchor the window to
                // the latest reset, even when that second position is shorter.
                if self.early < 0 || old > self.played {
                    self.played = old;
                }
                self.early = e.now;
            } else if ordinary {
                self.early = -1;
                self.played = -1;
            }
            if self.duration > 0 {
                if old >= end(self.duration) && (restart || !running) {
                    self.reset = e.now;
                } else if ordinary {
                    self.reset = -1;
                }
            }
        }
        if e.input >= 0 {
            self.position = e.input;
            self.has_position = true;
        } else if self.has_position {
            self.position = old;
        }
        self.stamp = e.now;
    }
    fn length(&mut self, millis: i64) {
        self.duration = millis;
        self.pending = -1;
        self.pending_at = -1;
    }
    fn natural(&self, e: Event) -> i32 {
        if fresh(e.now, self.reset, RESET) {
            return 6;
        }
        if self.duration <= 0 {
            return 0;
        }
        if fresh(e.now, self.early, RESET) && self.played >= end(self.duration) {
            return 7;
        }
        if e.has(PLAYING) && self.has_position && self.predicted(e) >= end(self.duration) {
            return 8;
        }
        0
    }
    fn change(&mut self, e: Event) -> (i32, i32, i32) {
        let expired = self.expire(e);
        if e.has(BLANK) {
            self.rewound = false;
            return (0, 0, 1);
        }
        let duration = if self.pending > 0 && fresh(e.now, self.pending_at, 10_000) {
            self.pending
        } else {
            -1
        };
        if e.has(SAME) {
            if e.input > 0 {
                self.length(e.input);
            } else if self.duration <= 0 && duration > 0 {
                self.length(duration);
            }
            if e.has(ACTIVE) {
                if self.wait_key && self.manual(e) {
                    if self.count > 0 {
                        self.pop();
                    }
                    self.rewind = -1;
                    if e.touch >= 0 {
                        self.used = e.touch;
                    }
                    self.wait_key = false;
                    return (KEY, 2, 0);
                }
                if self.count > 0 && self.previous & 1 != 0 && (e.has(MANUAL) || self.rewound) {
                    self.pop();
                    self.wait_key = false;
                    return (KEY, 3, 0);
                }
            }
            return (0, 0, 3);
        }
        let transition = e.has(TITLE);
        let natural = if transition { self.natural(e) } else { 0 };
        self.wait_key = false;
        let (kind, rule, reason) = if !e.has(ACTIVE) {
            self.wait_key = self.count > 0
                || fresh(e.now, self.rewind, 2_000)
                || (transition && natural == 0 && fresh(e.now, self.touch(e), TOUCH));
            (0, 0, if transition { 4 } else { 2 })
        } else if self.count > 0 {
            self.pop();
            self.rewind = -1;
            (KEY, 1, 0)
        } else if !transition {
            (0, 0, 2)
        } else if e.has(MANUAL) || fresh(e.now, self.rewind, 2_000) {
            self.rewind = -1;
            (KEY, if e.has(MANUAL) { 4 } else { 5 }, 0)
        } else if natural != 0 {
            (AUTO, natural, 0)
        } else if fresh(e.now, self.touch(e), TOUCH) {
            self.used = e.touch;
            (KEY, 9, 0)
        } else if !e.has(PLAYING | PAUSED) {
            (0, 0, 5)
        } else if !self.has_position || self.duration <= 0 {
            (UNKNOWN, 12, if self.has_position { 8 } else { 7 })
        } else {
            (MID, if e.has(PLAYING) { 10 } else { 11 }, 0)
        };
        let keep_early = fresh(e.now, self.early, RESET) && (0..=RESET).contains(&self.position);
        let keep = self.has_position && (!transition || keep_early);
        self.position = if keep { self.predicted(e) } else { 0 };
        self.has_position |= transition;
        self.stamp = e.now;
        if e.input > 0 {
            self.length(e.input);
        } else if transition || (self.duration <= 0 && duration > 0) {
            self.length(duration);
        } else {
            self.pending = -1;
            self.pending_at = -1;
        }
        self.reset = -1;
        self.early = -1;
        self.played = -1;
        self.rewound = false;
        let why = if expired && reason == 0 && kind != KEY {
            6
        } else {
            reason
        };
        (kind, rule, why)
    }

    // The platform is asked about navigation focus only for automatic events.
    // Retrying the same receipt cannot extend the original five-second timer.
    fn gate(&mut self, e: Event, mut kind: i32) -> i32 {
        if !e.has(BLANK | SAME)
            || !e.has(ACTIVE)
            || e.has(MANUAL)
            || !e.has(AUTO_ENABLED)
            || kind == KEY
            || self.count > 0
            || !fresh(e.now, self.deferred, KEY_LIFE)
        {
            self.deferred = -1;
        }
        if self.deferred >= 0 && kind == 0 && !e.has(BLANK) {
            kind = AUTO;
        }
        if !enabled(kind, e.has(AUTO_ENABLED)) {
            return kind;
        }
        if kind != KEY && !e.has(MANUAL) {
            if self.deferred < 0 {
                self.deferred = e.now;
            }
            return kind | 512;
        }
        self.deferred = -1;
        kind | 256
    }

    fn snapshot(&self, e: Event, out: &mut [i32; 12]) {
        let p = if !self.has_position {
            -1
        } else if fresh(e.now, self.early, RESET) && self.played >= 0 {
            self.played.min(86_400_000)
        } else {
            self.predicted(e).clamp(0, 86_400_000)
        };
        let d = if self.duration > 0 {
            self.duration.min(86_400_000)
        } else if !e.has(TITLE) && e.input > 0 {
            e.input.min(86_400_000)
        } else {
            -1
        };
        out[2] = i32::from(self.has_position) | (i32::from(self.duration > 0) << 1);
        out[3] = if self.count > 0 {
            age(e.now, self.keys[0], 99999)
        } else {
            -1
        };
        out[4] = age(e.now, self.touch(e), 99999);
        out[5] = p as i32;
        out[6] = d as i32;
        out[7] = if p < 0 || d < 0 {
            -1
        } else {
            d.saturating_sub(p).max(-999999) as i32
        };
        out[8] = age(
            e.now,
            if self.early >= 0 {
                self.early
            } else {
                self.reset
            },
            999999,
        );
    }
}

pub(super) fn apply(op: i32, flags: i32, data: &mut [i32], now: i64, input: i64) -> Option<i64> {
    let (out, body) = data.split_first_chunk_mut::<12>()?;
    let (pairs, tail) = body.as_chunks_mut::<2>();
    if !tail.is_empty() {
        return None;
    }
    let record: &mut [[i32; 2]; 22] = pairs.try_into().ok()?;
    let mut s = State::load(record)?;
    let e = Event {
        flags,
        now,
        input,
        touch: (i64::from(out[0]) << 32) | i64::from(out[1] as u32),
    };
    let mut result = 0;
    match op {
        20 => s.snapshot(e, out),
        21 => {
            s.key(e);
            s.snapshot(e, out);
        }
        22 => {
            if input > 0 {
                if s.duration <= 0 {
                    s.length(input);
                } else {
                    s.pending = input;
                    s.pending_at = now;
                }
            }
        }
        23 => s.clock(e, e.has(PREVIOUS_OR_RUNNING)),
        24 => {
            s.expire(e);
            s.clock(e, e.has(PLAYING));
            if e.has(PLAYING) && e.has(TITLE) && s.count == 1 && s.previous & 1 != 0 && s.rewound {
                s.pop();
                s.rewind = now;
                result = 1;
            }
        }
        25 | 26 => {
            s.snapshot(e, out);
            let (kind, rule, reason) = s.change(e);
            out[9] = rule;
            out[10] = reason;
            result = if op == 25 { kind } else { s.gate(e, kind) };
        }
        27 => {
            s.deferred = -1;
            result = 1;
        }
        _ => return None,
    }
    s.save(record);
    Some(i64::from(result))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn per_source_key_and_rewind() {
        let mut a = [0; 56];
        let mut b = [0; 56];
        let at = 1_i64 << 42;
        assert_eq!(apply(21, PREVIOUS_OR_RUNNING, &mut a, at, 0), Some(0));
        assert_eq!(apply(25, ACTIVE, &mut b, at, 5_000), Some(0));
        assert_eq!(apply(23, PREVIOUS_OR_RUNNING, &mut a, at, 18_500), Some(0));
        assert_eq!(apply(24, PLAYING | TITLE, &mut a, at, 500), Some(1));
        assert_eq!(apply(25, ACTIVE | TITLE, &mut a, at + 2000, 0), Some(1));
        assert_eq!(a[9], 5);
        assert_eq!(apply(25, ACTIVE | TITLE, &mut a, at + 2001, 0), Some(0));
    }

    #[test]
    fn second_reset_refreshes_time_without_replacing_peak() {
        let mut data = [0; 56];
        data[0] = -1;
        data[1] = -1;
        let play = TITLE | PLAYING;
        apply(25, ACTIVE, &mut data, 0, 10_000);
        apply(23, play | PREVIOUS_OR_RUNNING, &mut data, 0, 120_610);
        apply(23, play | PREVIOUS_OR_RUNNING, &mut data, 100, 2000);
        apply(24, play, &mut data, 4655, 1500);
        apply(25, play, &mut data, 7464, 7800);
        assert_eq!(data[5], 120_710);
        assert_eq!(data[8], 2809);
        assert_eq!(apply(25, play | ACTIVE, &mut data, 8731, 1500), Some(2));
    }

    #[test]
    fn strict_shape_and_deferred_deadline() {
        assert_eq!(apply(21, 0, &mut [0; 55], 0, 0), None);
        let mut data = [0; 56];
        data[0] = -1;
        data[1] = -1; // no touch at boot
        let flags = TITLE | PLAYING | ACTIVE | AUTO_ENABLED;
        assert_eq!(apply(26, flags, &mut data, 1, 5000), Some(516));
        assert_eq!(apply(26, flags | SAME, &mut data, 5001, 0), Some(514));
        assert_eq!(apply(26, flags | SAME, &mut data, 5002, 0), Some(0));
        assert_eq!(apply(21, 0, &mut data, 6000, 0), Some(0));
        assert_eq!(apply(25, flags, &mut data, 11000, 0), Some(1));
    }
}
