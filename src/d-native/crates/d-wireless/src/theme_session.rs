// SPDX-License-Identifier: GPL-3.0-or-later
//! Per-DiPO theme retention. JNI callbacks may arrive as started/created
//! or created/finalized/started, and an older session may still be retiring.
//! Only the matching worker owns this record. No peer, file or switch text.
const OVERLAP: i64 = 2000;
const ORPHAN: i64 = 30000;
const READ_SWITCH: i32 = 1;
const KEYS: i32 = 2;
const CREATED: i32 = 4;
const ACCEPT: i32 = 8;
const CLOSE: i32 = 16;
const STARTED: i32 = 32;
const RESET: i32 = 64;
const ABANDON: i32 = 128;

#[derive(Default)]
struct Sessions {
    depth: i32,
    created: i32,
    started: bool,
    skipped: bool,
    waiting: i64,
    overlap: i64,
    moved: i64,
    early: i64,
    ended: i64,
}

// Split monotonic clocks. Zero is empty, timestamp zero is encoded as one.
fn read(v: &[i32], slot: usize) -> Option<i64> {
    let [lo, hi] = *v.get(slot..)?.first_chunk::<2>()?;
    let coded = i64::from(lo as u32) | (i64::from(hi) << 32);
    (coded >= 0).then_some(coded.saturating_sub(1))
}
fn outside(now: i64, at: i64, ms: i64) -> bool {
    at >= 0 && !(0..=ms).contains(&now.saturating_sub(at))
}
impl Sessions {
    fn decode(v: &[i32; 13]) -> Option<Self> {
        if !(0..=2).contains(&v[0]) || !(0..=2).contains(&v[1]) || v[1] < v[0] {
            return None;
        }
        Some(Self {
            depth: v[0],
            created: v[1],
            started: v[2] & 1 != 0,
            skipped: v[2] & 2 != 0,
            waiting: read(v, 3)?,
            overlap: read(v, 5)?,
            moved: read(v, 7)?,
            early: read(v, 9)?,
            ended: read(v, 11)?,
        })
    }
    fn encode(&self, v: &mut [i32; 13]) {
        v[0] = self.depth;
        v[1] = self.created;
        v[2] = i32::from(self.started)
            | (i32::from(self.skipped) << 1)
            | (i32::from(self.early >= 0) << 2)
            | (i32::from(self.created == 1 && self.depth == 0 && !self.started && self.early < 0)
                << 3);
        for ([lo, hi], t) in v[3..].as_chunks_mut::<2>().0.iter_mut().zip([
            self.waiting,
            self.overlap,
            self.moved,
            self.early,
            self.ended,
        ]) {
            let n = t.saturating_add(1);
            *lo = n as i32;
            *hi = (n >> 32) as i32;
        }
    }
    fn reset(&mut self) {
        self.depth = 0;
        self.started = false;
        self.skipped = false;
        self.waiting = -1;
        self.overlap = -1;
        self.moved = -1;
        self.early = -1;
        self.ended = -1;
    }
    fn trim(&mut self, now: i64) {
        if outside(now, self.early, OVERLAP) {
            self.early = -1;
        }
        if outside(now, self.ended, OVERLAP) {
            self.ended = -1;
        }
        if self.depth > 1 && outside(now, self.overlap, OVERLAP) {
            self.depth = 1;
            self.overlap = -1;
            self.skipped = false;
        }
    }
    fn expire(&mut self, now: i64, switched: bool) -> i32 {
        self.trim(now);
        if self.depth == 0 {
            return 0;
        }
        if !self.started && self.waiting >= 0 && now.saturating_sub(self.waiting) > ORPHAN {
            self.reset();
            return RESET | ABANDON;
        }
        if self.depth == 1 && self.started {
            if !switched {
                self.moved = -1;
            } else if self.moved < 0 {
                self.moved = now;
            } else if now.saturating_sub(self.moved) > ORPHAN {
                self.reset();
                return RESET;
            }
        }
        0
    }
    fn create(&mut self, now: i64, no_switch: bool) -> i32 {
        self.ended = -1;
        if self.depth > 0
            && ((!self.started && outside(now, self.waiting, OVERLAP))
                || self.skipped && outside(now, self.overlap, OVERLAP))
        {
            self.depth = 0;
            self.overlap = -1;
            self.skipped = false;
            self.started = false;
        }
        self.created = self.created.saturating_add(1).min(2);
        let early = self.depth == 0 && self.early >= 0;
        self.depth = self.depth.saturating_add(1).min(2);
        self.moved = -1;
        if self.depth > 1 {
            self.overlap = now;
            self.skipped = false;
        }
        self.started = early;
        if early {
            self.early = -1;
            self.waiting = -1;
            if no_switch {
                READ_SWITCH
            } else {
                0
            }
        } else {
            self.waiting = now;
            READ_SWITCH | KEYS | CREATED
        }
    }
    fn start(&mut self, now: i64, no_switch: bool) -> i32 {
        let late = self.depth == 0 && self.ended >= 0 && !outside(now, self.ended, OVERLAP);
        self.ended = -1;
        if late {
            return 0;
        }
        if self.depth == 0 {
            self.early = now;
            ACCEPT | READ_SWITCH | KEYS
        } else {
            self.started = true;
            self.waiting = -1;
            self.early = -1;
            ACCEPT | if no_switch { READ_SWITCH } else { 0 }
        }
    }
    fn finish(&mut self, now: i64) -> i32 {
        self.trim(now);
        let before = self.depth;
        self.depth = self.depth.saturating_sub(1).max(0);
        if self.depth != 0 {
            self.skipped = true;
            return 0;
        }
        let was = self.started;
        let retired = self.ended;
        self.reset();
        // A duplicate finalize neither consumes nor extends the rejected
        // start window of a session that was never started.
        self.ended = if !was && before > 0 { now } else { retired };
        CLOSE | (before << 8) | if was { STARTED } else { 0 }
    }
}

// Bootstrap and session decisions made under the worker lock. The worker
// samples Binder, file and socket state and executes only the returned action.
pub(super) fn worker(op: i32, a: i32, b: i32, c: i32, d: i32, x: i64, y: i64) -> i32 {
    match op {
        743 => i32::from(y < 0 || !(0..1000).contains(&x.saturating_sub(y))),
        // The first READY or HELD after a missing identity merits a toast.
        744 => i32::from(a == 2 && matches!(b, 3 | 4) && c == 2 && d == 21),
        // Keep a published reply only for an open session with setting on.
        745 => i32::from((1..=2).contains(&a) && b == 1),
        // 1 resets the pre-SETUP episode. 2 counts an otherwise unexplained
        // wireless failure only if neither post-SETUP nor a switch owns it.
        746 if a == 1 && b == 0 && c == 0 && x <= y => 2,
        746 => 1,
        747 => i32::from(a != 5 && b == 0 && c & 4 == 0),
        // S0 retracts both flags only when the last active rail fell away.
        // Guarded sessions must not start new listeners or publish a payload.
        758 if a == 0 => {
            (if b & 1 != 0 { 2 } else { 1 }) | if c == 1 && b & 2 == 0 { 256 } else { 0 }
        }
        758 if a == 2 && b & 4 != 0 => 51,
        758 if matches!(a, 1 | 2) => 0,
        759 => match a {
            0 if b == 1 => 16,
            0 => 11,
            1 if c == 0 => 12,
            1 => 0,
            _ => -1,
        },
        // Nothing to publish or *erase* when a nested callback retired
        // this sample. A newer worker may already own the same filenames.
        760 if x != y => 0,
        760 => publication(a, b, c, d),
        // A successful SETUP, power transition, active guard or deliberate
        // switch is not a new failure of the current startup attempt.
        761 => i32::from(a == 0 && b == 0 && c == 0 && d == 0 && x == 0),
        762 => i32::from(a == 1 && b == 0 && c == 0 && d == 0 && x == 1),
        // An OEM selection wins even if a measured width matches the hint.
        // A delayed hint never overwrites an actual selection.
        875 if x == 1 && a == 0 && (b != c || d != 0) => 1,
        875 if x == 1 && a == 1 && c == 0 && d != b => 2,
        875 => 0,
        // Only S2 installs a theme; no independent standard-theme fallback.
        876 => i32::from(a == 1) << 1,
        877 if a == b => 0,
        877 if a == 0 => 1,
        877 => 2,
        878 => i32::from(a == 1 && b & 8 != 0 && c == 0 && d == 1),
        879 => i32::from(a == 1 && b == 1 && x == y),
        880 => i32::from(x >= 0 && a == 2),
        // Listener lifecycle. Never publish while the replacement is binding.
        881 => match (a, b, c) {
            (2, 0, _) => 1,
            (2, 1, 0) => 2,
            (2, 1, 1) => 3,
            _ => 0,
        },

        _ => -1,
    }
}

pub(super) fn update(
    event: i32,
    moved: i32,
    no_switch: i32,
    words: &mut [i32],
    now: i64,
) -> Option<i64> {
    let row = <&mut [i32; 13]>::try_from(words).ok()?;
    let mut s = Sessions::decode(row)?;
    let result = match event {
        0 => {
            s.reset();
            RESET
        }
        1 => s.expire(now, moved == 1),
        2 => s.create(now, no_switch == 1),
        3 => s.start(now, no_switch == 1),
        4 => s.finish(now),
        _ => return None,
    };
    s.encode(row);
    Some(i64::from(result))
}
// Bits 0..7 are the observed state; bits 8..10 are actions on the
// session-owned reply. No bytes, SSID or keys cross this policy boundary.
const ERASE: i32 = 256;
const PUBLISH: i32 = 512;
const RETAIN: i32 = 1024;
const WITHDRAW: i32 = 2048;
const ANNOUNCE: i32 = 4096;

/// The publisher never changes a held StartSession. If the stored frame
/// diverges from that offer, stop advertising it until the final close.
fn publication(depth: i32, current: i32, available: i32, facts: i32) -> i32 {
    if !(0..=7).contains(&facts) {
        return ERASE | WITHDRAW | 2;
    }
    let damaged = facts & 2 != 0;
    let plan = frame(depth, current, available, i32::from(!damaged && facts & 1 != 0));
    if plan & ERASE != 0 {
        plan | WITHDRAW
    } else if damaged && plan & RETAIN != 0 {
        RETAIN | WITHDRAW | 2
    } else if damaged {
        plan | WITHDRAW | ANNOUNCE
    } else if facts & 4 != 0 {
        plan | ANNOUNCE
    } else {
        plan
    }
}
fn frame(depth: i32, current: i32, available: i32, same: i32) -> i32 {
    match (depth, current, available, same) {
        (_, 0, _, _) => ERASE | 2,
        (1..=2, 1, 0, _) => RETAIN | 2,
        (1..=2, 1, 1, 1) => RETAIN | 3,
        (1..=2, 1, 1, 0) => RETAIN | 4,
        (0, 1, 0, _) => ERASE | 2,
        (0, 1, 1, 1) => 3,
        (0, 1, 1, 0) => PUBLISH | 3,
        _ => ERASE | 2,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn an_inflight_reply_is_never_replaced_or_reused_after_withdrawal() {
        for d in 0..=2 {
            for present in [0, 1] {
                for same in [0, 1] {
                    assert_eq!(frame(d, 0, present, same), ERASE | 2);
                }
            }
        }
        for d in [1, 2] {
            assert_eq!(frame(d, 1, 0, 0), RETAIN | 2);
            assert_eq!(frame(d, 1, 1, 0), RETAIN | 4);
            assert_eq!(frame(d, 1, 1, 1), RETAIN | 3);
        }
        assert_eq!(frame(0, 1, 1, 0), PUBLISH | 3);
        assert_eq!(frame(0, 1, 1, 1), 3);
        assert_eq!(frame(0, 1, 0, 0), ERASE | 2);
        assert_eq!(frame(3, 1, 1, 1), ERASE | 2);
        assert_eq!(worker(758, 0, 1, 1, 0, 0, 0), 258);
        assert_eq!(worker(758, 2, 4, 0, 0, 0, 0), 51);
        assert_eq!(worker(759, 0, 1, 0, 0, 0, 0), 16);
        assert_eq!(worker(759, 1, 0, 0, 0, 0, 0), 12);
        assert_eq!(worker(761, 0, 0, 0, 0, 0, 0), 1);
        for bit in 0..5 {
            let n = 1 << bit;
            assert_eq!(
                worker(761, n & 1, n & 2, n & 4, n & 8, i64::from(n & 16), 0),
                0
            );
        }
    }
    #[test]
    fn staged_reply_and_publisher_belong_to_the_same_offer() {
        for depth in 0..=2 {
            for flags in 0..8 {
                for present in 0..=1 {
                    let plan = worker(760,depth,1,present,flags,4,4);
                    assert_eq!(worker(760,depth,1,present,flags,4,5),0);
                    assert_eq!(worker(760,depth,0,present,flags,4,4),ERASE | WITHDRAW | 2);
                    if depth > 0 {
                        assert_eq!(plan & (ERASE | PUBLISH),0);
                    }
                    if depth == 0 && present == 0 {
                        assert_eq!(plan,ERASE | WITHDRAW | 2);
                    } else if flags & 2 != 0 {
                        assert_eq!(plan,if depth == 0 { PUBLISH | WITHDRAW | ANNOUNCE | 3 }
                            else { RETAIN | WITHDRAW | 2 });
                    } else {
                        assert_eq!(plan & ANNOUNCE != 0, flags & 4 != 0);
                    }
                }
            }
        }
    }

    #[test]
    fn worker_checks_publication_and_owner_at_transition_time() {
        assert_eq!(worker(743, 0, 0, 0, 0, 1099, 100), 0);
        assert_eq!(worker(743, 0, 0, 0, 0, 1100, 100), 1);
        assert_eq!(worker(743, 0, 0, 0, 0, 99, 100), 1);
        assert_eq!(worker(744, 2, 4, 2, 21, 0, 0), 1);
        assert_eq!(worker(744, 2, 4, 2, 22, 0, 0), 0);
        for lane in 0..=2 {
            for on in 0..=1 {
                assert_eq!(
                    worker(745, lane, on, 0, 0, 0, 0),
                    i32::from(lane > 0 && on == 1)
                );
            }
        }
        for flags in 0..8 {
            assert_eq!(
                worker(746, 1, 0, flags, 0, 1, 1),
                if flags == 0 { 2 } else { 1 }
            );
        }
        assert_eq!(worker(746, 1, 0, 0, 0, 2, 1), 1);
        assert_eq!(worker(746, 1, -1, 0, 0, 0, 0), 1);
        assert_eq!(worker(747, 0, 0, 4, 0, 0, 0), 0);
    }

    #[test]
    fn worker_platform_effects_belong_to_exactly_one_visit() {
        for mode in [0, 1, 2] {
            for live in [0, 1] {
                for ready in [0, 1] {
                    let got = worker(881, mode, live, ready, 0, 0, 0);
                    assert_eq!(got, if mode == 2 { 1 + live * (1 + ready) } else { 0 });
                }
            }
            assert_eq!(worker(877, mode, mode, 0, 0, 0, 0), 0);
            assert_eq!(worker(876, mode, 0, 0, 0, 0, 0), if mode == 1 {2} else {0});
        }
        assert_eq!(worker(877, 0, 2, 0, 0, 0, 0), 1);
        assert_eq!(worker(877, 2, 0, 0, 0, 0, 0), 2);
        for w in [0, 1280, 1920] {
            for p in [0, 1280, 1920] {
                for hint in [0, 1920] {
                    assert_eq!(worker(875, 0, w, p, hint, 1, 0), i32::from(p != w || hint != 0));
                    assert_eq!(worker(875, 1, w, p, hint, 1, 0), 2 * i32::from(p == 0 && w != hint));
                    for kind in [0, 1] {
                        assert_eq!(worker(875, kind, w, p, hint, 0, 0), 0);
                    }
                }
            }
        }
        for visit in [-1, 0, 3, 5] {
            assert_eq!(worker(879, 1, 1, 0, 0, 3, visit), i32::from(visit == 3));
            assert_eq!(worker(879, 0, 1, 0, 0, visit, visit), 0);
            assert_eq!(worker(879, 1, 0, 0, 0, visit, visit), 0);
            assert_eq!(worker(760, 0, 1, 1, 0, 3, visit), if visit == 3 {PUBLISH|3} else {0});
            assert_eq!(worker(880, 2, 0, 0, 0, visit, 0), i32::from(visit>=0));
        }
        for flags in 0..16 {
            assert_eq!(worker(878, flags&1, flags&8, flags&4, (flags>>1)&1, 0, 0), i32::from(flags==11));
        }
    }

    #[test]
    fn reorder_overlap_and_retirement() {
        let mut row = [0; 13];
        assert_eq!(update(3, 0, 1, &mut row, 0), Some(11));
        assert_eq!(update(1, 0, 0, &mut row, 2000), Some(0));
        assert_eq!(update(2, 0, 0, &mut row, 2000), Some(0));
        assert_eq!(row[2] & 1, 1);
        assert_eq!(update(2, 0, 0, &mut row, 2010), Some(7));
        assert_eq!(update(4, 0, 0, &mut row, 2020), Some(0));
        assert_eq!(row[0], 1);
        assert_eq!(update(4, 0, 0, &mut row, 2030), Some(272));
        assert_eq!(update(3, 0, 0, &mut row, 4030), Some(0));
    }
    #[test]
    fn duplicate_finalize_cannot_admit_a_stale_start_or_extend_its_deadline() {
        for (at, expected) in [(2000, 0), (2001, 11)] {
            let mut row = [0; 13];
            update(2, 0, 0, &mut row, 1000).unwrap();
            update(4, 0, 0, &mut row, 1010).unwrap();
            update(4, 0, 0, &mut row, 1510).unwrap();
            assert_eq!(update(3, 0, 0, &mut row, 1010 + at), Some(expected));
        }
    }
    #[test]
    fn orphan_closes_only_after_continuous_switch_or_missing_start() {
        for active in [false, true] {
            let mut row = [0; 13];
            update(2, 0, 0, &mut row, 100).unwrap();
            if active {
                update(3, 0, 0, &mut row, 100).unwrap();
            }
            assert_eq!(update(1, 1, 0, &mut row, 100), Some(0));
            assert_eq!(update(1, 1, 0, &mut row, 30100), Some(0));
            assert_eq!(
                update(1, 1, 0, &mut row, 30101),
                Some(if active { 64 } else { 192 })
            );
            assert_eq!(row[0], 0);
        }
    }
}
