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

// Physical key reports and player changes share the normal synchronous
// hook path. No JNI calls on the independent, lock-free touch callbacks.
pub(super) fn event(op: i32, a: i32, b: i32, c: i32) -> i32 {
    match (op, a, b, c) {
        (98, 87, 1, 0) => 1,
        (98, 88, 1, 0) => 2,
        (99, 2, 0, 0) => 1, // title from the phone, never a cached replay
        (100, 1, 0, 0) => 1, // first nonempty player
        (100, 1, 1, 0) => 2, // different player, retire its predecessor
        _ => 0,
    }
}

#[test]
fn only_accepted_sources_and_transitions_affect_playback() {
    for op in 98..=100 {
        for value in [-1, 0, 1, 2, 3, 86, 87, 88, 89, i32::MAX] {
            for b in [-1, 0, 1, 2] {
                for c in [-1, 0, 1] {
                    let expected = match op {
                        98 if c == 0 && b == 1 && (87..=88).contains(&value) => value - 86,
                        99 if value == 2 && b == 0 && c == 0 => 1,
                        100 if value == 1 && (0..=1).contains(&b) && c == 0 => b + 1,
                        _ => 0,
                    };
                    assert_eq!(event(op, value, b, c), expected);
                }
            }
        }
    }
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

// Head, occupied, unreplayed, generation. Strings stay in their Android
// process. 28 consumes a replay range once per generation. 29 appends only
// title transitions, even while logging is off. -1 never authorizes a write.
pub(super) fn journal(op: i32, a: i32, b: i32, c: i32, data: &mut [i32]) -> Option<i64> {
    const N: i32 = 16;
    let [head, count, pending, generation] = data else {
        return None;
    };
    if !(0..N).contains(head) || !(0..=N).contains(count) || !(0..=*count).contains(pending) {
        return None;
    }
    let end = head.wrapping_add(*count);
    match op {
        28 => {
            if *generation == a {
                return Some(0);
            }
            *generation = a;
            let n = *pending;
            *pending = 0;
            Some(i64::from((end.wrapping_sub(n) % N) << 8 | n))
        }
        29 if a == 1 && b != 0 => {
            if *count == N {
                *head = head.wrapping_add(1) % N;
            } else {
                *count = count.wrapping_add(1);
            }
            if c == 0 {
                *pending = pending.saturating_add(1).min(N);
            }
            Some(i64::from(end % N))
        }
        _ => None,
    }
}

/// A single immutable playback sample supplies both live formats and the
/// persistent v3 ring. No title, artist or player bytes cross this boundary.
#[inline(never)]
pub(super) fn report(
    hook: i32, raw: i32, cause: i32, data: &mut [i32], flags: i64, size: i64,
) -> Option<i64> {
    if data.len() != 128 || !(0..32).contains(&flags) || !(0..=i64::from(i32::MAX)).contains(&size) {
        return None;
    }
    let (m, rest) = data.split_first_chunk_mut::<64>()?;
    let mut ring = *rest.first_chunk::<4>()?;
    let bit = |n: u32| ((flags >> n) & 1) as i32;
    let src = 1i32.wrapping_add(bit(0));
    let log = bit(4);
    let (raw, changed, active, state, kind, rule, why) = match hook {
        1 if (0..=4).contains(&cause) => (raw, m[62], bit(1), m[63], cause, m[9], m[10]),
        2 => (src, 0, 1, -1, 0, 0, 10),
        3 if src == 2 => (m[63], 0, 0, -1, 0, 0, m[62]),
        4 if src == 2 => (-1, 0, 0, -1, 0, 0, cause),
        _ => return None,
    };
    let key = if hook == 2 { 0 } else { m[3] };
    let mut buf = [0; 464];
    let mut line = d_kitkat_rt::numeric_line::Line(&mut buf, 0);
    super::owner_log::fields(&mut line, 26, &mut [
        src, hook, changed, active, state, kind, rule, why, bit(2), bit(3), size as i32,
        m[5], m[6], m[7], m[8], key, m[4], m[56], m[57], m[59],
    ])?;
    let current = line.1;
    if log == 1 {
        super::owner_log::fields(&mut line, 25, &mut [
            src, raw, changed, active, state, m[2] & 1, m[2] >> 1, key, kind, why, bit(2),
            bit(3), m[56], m[57], m[59], m[58],
        ])?;
    }
    let slot = journal(29, hook, kind | changed, log, &mut ring).unwrap_or(-1);
    let (head, out) = data.split_first_chunk_mut::<6>()?;
    let n = line.pack(out)?;
    let [first, count, pending, generation] = ring;
    *head = [first, count, pending, generation, slot as i32, current as i32];
    Some(i64::from(n))
}

#[test]
fn snapshots_share_the_same_command_and_keep_the_older_schema_out_of_the_ring() {
    let mut row = [0; 128];
    row[11] = i32::MAX;
    row[60..68].copy_from_slice(&[1, 1, 1, 1, 0, 0, 0, -1]);
    for flags in [0, 7, 15, 16, 31] {
        for hook in 1..=4 {
            let mut case = row;
            let msg = report(hook, 2, 3, &mut case, flags, i64::from(i32::MAX));
            if flags & 1 == 0 && hook > 2 {
                assert!(msg.is_none());
                continue;
            }
            let n = msg.unwrap() as usize;
            let split = case[5] as usize;
            let full: std::vec::Vec<u8> = case[6..].iter()
                .flat_map(|v| v.to_le_bytes()).take(n).collect();
            assert!(full[..split].starts_with(b"media v=3"));
            assert_eq!(n > split, flags & 16 != 0);
            if n > split { assert!(full[split..].starts_with(b"media v=2")); }
            assert_eq!(case[4], if hook == 1 { 0 } else { -1 });
            assert_eq!(case[2], i32::from(hook == 1 && flags & 16 == 0));
        }
    }
    let mut widest = [i32::MAX; 128];
    widest[63] = -1;
    widest[64..68].copy_from_slice(&[15, 16, 16, -1]);
    assert!(report(1, -1, 4, &mut widest, 31, 100_000).is_some());
    assert_eq!(&widest[..5], &[0, 16, 16, -1, 15]);
    assert!(report(1, 2, 1, &mut row[..127], 0, 1).is_none());
    assert!(report(1, 2, 1, &mut row, 32, 1).is_none());
    assert!(report(1, 2, 1, &mut row, 0, -1).is_none());
    assert!(report(0, 2, 1, &mut row, 1, 1).is_none());
}

#[cfg(test)]
#[test]
fn while_muted_keep_last_sixteen_and_consume_exactly_once() {
    let mut state = [0, 0, 0, -1];
    assert_eq!(journal(29, 2, 1, 0, &mut state), None);
    assert_eq!(journal(29, 1, 0, 0, &mut state), None);
    for i in 0..53 {
        assert_eq!(journal(29, 1, 1, 0, &mut state), Some(i % 16));
    }
    assert_eq!(state, [5, 16, 16, -1]);
    assert_eq!(journal(28, 999, 0, 0, &mut state), Some(5 * 256 + 16));
    assert_eq!(journal(28, 999, 0, 0, &mut state), Some(0));
    assert_eq!(journal(29, 1, 1, 1, &mut state), Some(5));
    assert_eq!(journal(29, 1, 1, 0, &mut state), Some(6));
    assert_eq!(journal(28, 1000, 0, 0, &mut state), Some(6 * 256 + 1));
    assert!(journal(28, 0, 0, 0, &mut [0, 16, 17, 1]).is_none());
}

// The last eight words belong to the same per-player monitor as the popup.
// Keys, title counts, phone ingress, direction, playback, title update,
// changed flag, diagnostic state. Only equality/absence crosses the VM.
fn playing(source: i32, state: i32) -> i32 {
    match (source, state) {
        (1, 2) | (2, 1) => PLAYING,
        (1, 3) | (2, 2) => PAUSED,
        _ => 0,
    }
}

pub(super) fn ingress(
    op: i32, facts: i32, source: i32, raw: i32, data: &mut [i32], now: i64, input: i64,
) -> Option<i64> {
    let (record, extra) = data.split_at_mut_checked(56)?;
    let [keys, titles, phone, direction, player, title, changed, state] = extra else { return None };
    let inc = |value: &mut i32| *value = value.saturating_add(1).min(999_999);
    let base = *player | if *title != 0 { TITLE } else { 0 };
    let mut flags = base;
    match op {
        20 if source==2 => {
            inc(titles);
            if raw==2 { inc(phone); }
            *state=if (0..=2).contains(&raw) {raw} else {-1};
            *changed=if raw==2 {11} else {12};
        }
        21 => {
            inc(keys);
            *direction = if facts == 0 { 1 } else { 2 };
            flags |= facts;
        }
        23 => {
            *player = match source {
                0 => i32::from(facts!=0) | (base & PAUSED),
                1 | 2 => playing(source,raw),
                3 => *player, // position only
                _ => return None,
            };
            if *player & PLAYING != 0 { flags |= PREVIOUS_OR_RUNNING; }
        }
        25 | 26 if (0..32).contains(&facts) => {
            if source == 2 && raw >= 0 {
                let next=playing(2,raw);
                if (base ^ next) & PLAYING != 0 {
                    let clock=base | if next==PLAYING {PREVIOUS_OR_RUNNING} else {0};
                    apply(23,clock,record,now,-1)?;
                }
                *player=next;
            }
            *state = match source {
                1 => {
                    inc(titles);
                    match *player { PLAYING=>2, PAUSED=>3, _=>0 }
                }
                2 if (0..=4).contains(&raw) => raw,
                _ => -1,
            };
            // A blank between equal titles is a continuation. Never consume
            // the next manual key for it, and never invent a first title.
            let text = match facts & 3 {
                1 | 3 => BLANK,
                2 if *title != 0 => SAME,
                _ => 0,
            };
            flags = (base & TITLE) | *player | text | ((facts & 28) << 4);
            *title = if text != BLANK {1} else if *title == 0 {0} else {2};
            *changed = i32::from(text == 0);
        }
        27 if (0..4).contains(&facts) => {
            flags = if facts & 1 != 0 { AUTO_ENABLED } else { 0 };
            if facts & 2 != 0 { flags |= ACTIVE; }
        }
        20 | 22 | 24 => {}
        _ => return None,
    }
    apply(op,flags,record,now,input)
}

fn apply(op: i32, flags: i32, data: &mut [i32], now: i64, input: i64) -> Option<i64> {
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
            out[11] = out[11].wrapping_add(1);
            let (kind, rule, reason) = s.change(e);
            out[9] = rule;
            out[10] = reason;
            result = if op == 25 { kind } else { s.gate(e, kind) };
        }
        27 => {
            // A nested title can refresh the same millisecond. Never consume
            // its reservation or rearm an expired one on an OEM focus return.
            if i64::from(out[11]) != input { return Some(2); }
            if !e.has(AUTO_ENABLED) || !fresh(now,s.deferred,KEY_LIFE) {
                s.deferred = -1;
            } else if !e.has(ACTIVE) {
                s.deferred = -1;
                result = 1;
            }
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
    fn blank_does_not_forget_the_last_title_or_change_transport_state() {
        let mut d=[0;64];
        for (src,raw,expected) in [(1,2,PLAYING),(1,3,PAUSED),(2,1,PLAYING),(2,2,PAUSED),(2,9,0)] {
            ingress(23,0,src,raw,&mut d,100,1000).unwrap();
            assert_eq!(d[60],expected);
            ingress(23,0,3,0,&mut d,101,1050).unwrap();
            assert_eq!(d[60],expected);
        }
        for (facts,expected) in [(1,[0,0]),(0,[1,1]),(1,[2,0]),(2,[1,0]),(0,[1,1])] {
            ingress(26,facts,2,2,&mut d,102,-1).unwrap();
            assert_eq!(&d[61..63],&expected);
            assert_eq!(d[60],PAUSED);
        }
        d[57]=999_999;
        ingress(20,0,2,2,&mut d,103,0).unwrap();
        assert_eq!(&d[57..59],&[999_999,1]);
        assert_eq!(&d[62..64],&[11,2]);
        assert_eq!(ingress(23,0,5,0,&mut d,104,0),None);
        assert_eq!(ingress(20,0,2,2,&mut d[..63],104,0),None);
    }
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
    fn focus_response_matches_a_single_unexpired_title(){
        let flags=TITLE | PLAYING | ACTIVE | AUTO_ENABLED;
        for (lag,result) in [(-1,0),(0,1),(4999,1),(5000,1),(5001,0)] {
            let mut data=[0;56];
            data[..2].fill(-1);
            assert_eq!(apply(26,flags,&mut data,20000,5000),Some(516));
            assert_eq!(apply(27,AUTO_ENABLED,&mut data,20000,0),Some(2));
            assert_eq!(apply(27,AUTO_ENABLED | ACTIVE,&mut data,20000,1),Some(0));
            assert_eq!(apply(27,AUTO_ENABLED,&mut data,20000+lag,1),Some(result));
            assert_eq!(apply(27,AUTO_ENABLED,&mut data,20000,1),Some(0));
        }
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
