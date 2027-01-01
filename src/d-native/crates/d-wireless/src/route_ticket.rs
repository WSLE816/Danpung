// SPDX-License-Identifier: GPL-3.0-or-later
//! One watchdog per accepted CP route subscription. Handler ownership and
//! successful projection receipts are Java references. Numeric state and
//! monotonic deadlines travel together on the owner's monitor.
const PROBE_MS: i64 = 50_000;
const GRACE_MS: i64 = 10_000;
const STOP_DELAY_MS: i64 = 250;
const STOP_WAIT_MS: i64 = 5_000;
const RECENT_MS: i64 = 10_000;
const RETRY_MS: i64 = 1_000;

// state flags and i64 offsets
const ENDED: i32 = 1;
const PROBED: i32 = 2;
const LOST: i32 = 4;
const WROTE: i32 = 8;
const DRAINING: i32 = 16;
const INPUT: usize = 2;
const WRITE: usize = 4;
const PROBE: usize = 6;
const STOP: usize = 8;
const PULSE: usize = 10;
const SEQ: usize = 12;
const PROBE_PULSE: usize = 14;
const PROBE_SEQ: usize = 16;

// Adapter operations. A posted delay in milliseconds occupies bits 16..62.
const ACCEPT: i64 = 1;
const CANCEL: i64 = 2;
const PIN: i64 = 4;
const RELEASE: i64 = 8;
const REQUEST: i64 = 16;
const FOLLOWUP: i64 = 32;
const RUN: i64 = 64;
const ALREADY: i64 = 128;
const POST: i64 = 256;
const CHECK_TUNNEL: i64 = 512;
const RECOVER_STOP: i64 = 1024;

fn post(delay: i64) -> i64 {
    POST | (delay.clamp(0, i64::from(i32::MAX)) << 16)
}

struct Ticket<'a>(&'a mut [i32; 18]);

impl Ticket<'_> {
    fn get(&self, pos: usize) -> i64 {
        match self.0.get(pos..) {
            Some([hi, lo, ..]) => (i64::from(*hi) << 32) | i64::from(*lo as u32),
            _ => -1,
        }
    }
    fn set(&mut self, pos: usize, t: i64) {
        if let Some([hi, lo, ..]) = self.0.get_mut(pos..) {
            *hi = (t >> 32) as i32;
            *lo = t as i32;
        }
    }
    fn bump(&mut self, pos: usize) {
        self.set(pos, self.get(pos).wrapping_add(1));
    }
    fn has(&self, flag: i32) -> bool {
        self.0[0] & flag != 0
    }
    fn wrote(&mut self, now: i64) {
        self.0[0] |= WROTE;
        self.set(WRITE, now);
        self.bump(SEQ);
    }
    fn pin(&mut self, now: i64) {
        self.0[0] |= PROBED;
        self.set(PROBE, now);
        self.set(PROBE_PULSE, self.get(PULSE));
        self.set(PROBE_SEQ, self.get(SEQ));
    }
    fn reset(&mut self) {
        self.0[0] &= !PROBED;
        self.0[1] = 0;
    }
    fn base(&self, written: bool) -> i64 {
        if self.has(PROBED) {
            self.get(PROBE)
        } else if written && self.has(WROTE) {
            self.get(WRITE)
        } else {
            self.get(INPUT)
        }
    }
    fn input(
        &mut self,
        signal: i32,
        keepalive: bool,
        written: bool,
        pending: bool,
        now: i64,
    ) -> i64 {
        let ended = self.has(ENDED);
        if signal < 0 || ended && signal != 2 {
            return 0;
        }
        self.0[0] &= !(ENDED | LOST | DRAINING);
        self.set(INPUT, now);
        self.bump(PULSE);
        if signal == 0 {
            self.0[0] |= ENDED;
            self.pin(now);
            self.0[1] = 0;
            ACCEPT | CANCEL | PIN | if written { post(0) } else { 0 }
        } else if !written || ended || keepalive {
            if written && keepalive {
                self.wrote(now);
            }
            self.reset();
            ACCEPT | RELEASE | post(PROBE_MS)
        } else if pending {
            ACCEPT
        } else {
            let wait = if self.has(PROBED) { GRACE_MS } else { PROBE_MS };
            let elapsed = now.saturating_sub(self.base(true));
            ACCEPT | post(wait.saturating_sub(elapsed.max(0)))
        }
    }

    fn tick(&mut self, f: i32, now: i64, recovery: i64) -> i64 {
        let loss = self.has(LOST);
        let follow = self.has(PROBED);
        let written = f & 1 != 0;
        if !written && self.has(ENDED | LOST) || follow && f & 4 == 0 {
            return 0;
        }
        let base = if loss {
            self.get(STOP)
        } else {
            self.base(written)
        };
        let age = now.saturating_sub(base);
        if age < 0 {
            return 0;
        }
        let wait = match (self.has(ENDED), loss, follow) {
            (true, _, _) => 0,
            (_, true, true) => STOP_WAIT_MS,
            (_, true, _) => STOP_DELAY_MS,
            (_, _, true) => GRACE_MS,
            _ => PROBE_MS,
        };
        if age < wait {
            return post(wait.saturating_sub(age));
        }
        if follow {
            if self.0[1] >= 2 {
                return 0;
            }
            self.0[1] = self.0[1].saturating_add(1);
            RUN | FOLLOWUP | if !loss && written { CHECK_TUNNEL } else { 0 }
        } else {
            self.pin(now);
            let allowed = (!loss || age < STOP_WAIT_MS)
                && (f & 8 == 0 || now.saturating_sub(recovery) >= RECENT_MS);
            RUN | PIN | if allowed { REQUEST } else { 0 }
                | if loss { RECOVER_STOP } else { 0 }
        }
    }

    fn same_probe(&self, receipt: bool) -> bool {
        let same = self.get(PROBE_PULSE) == self.get(PULSE);
        self.has(PROBED)
            && if receipt {
                self.get(PROBE_SEQ) == self.get(SEQ) && (!self.has(ENDED) || same)
            } else {
                !self.has(ENDED) && same
            }
    }
}

// Avoid folding the entire handler into the ARMv7 JNI dispatcher.
#[inline(never)]
pub(super) fn update(
    event: i32,
    arg: i32,
    f: i32,
    state: &mut [i32],
    now: i64,
    recovery: i64,
) -> Option<i64> {
    let mut ticket = Ticket(state.try_into().ok()?);
    if !(0..16).contains(&f) || !(0..32).contains(&ticket.0[0]) || !(0..=2).contains(&ticket.0[1]) {
        return None;
    }
    let written = f & 1 != 0;
    let pending = f & 2 != 0;
    let receipt = f & 4 != 0;
    Some(match event {
        1 => ticket.input(arg, f & 8 != 0, written, pending, now),
        2 => {
            // An independent 0x5202 write cannot answer a 0x5201 refresh.
            if arg == 0 && ticket.has(PROBED) && receipt && pending {
                PIN
            } else {
                ticket.wrote(now);
                ticket.reset();
                RELEASE | post(PROBE_MS)
            }
        }
        3 if ticket.has(LOST) => {
            if pending || ticket.has(PROBED) {
                ALREADY
            } else {
                0
            }
        }
        3 if (0..=RECENT_MS).contains(&now.saturating_sub(ticket.get(INPUT))) => {
            ticket.0[0] |= LOST;
            ticket.set(STOP, now);
            ticket.reset();
            CANCEL | post(STOP_DELAY_MS)
        }
        3 => 0,
        4 => ticket.tick(f, now, recovery),
        5 => i64::from(ticket.same_probe(receipt)),
        6 if ticket.has(LOST) => {
            post(STOP_WAIT_MS.saturating_sub(now.saturating_sub(ticket.get(STOP))))
        }
        6 => post(GRACE_MS),
        7 if !ticket.has(ENDED | LOST) => {
            ticket.0[1] = 0;
            post(RETRY_MS)
        }
        8 if ticket.0[1] < 2 => post(RETRY_MS),
        7 | 8 => 0,
        9 => i64::from(f & 8 == 0 || now.saturating_sub(recovery) >= RECENT_MS),
        _ => return None,
    })
}

// One snapshot under the service monitor. The queue, recipient and
// thread are Java identities. A stale envelope may mark a drain but can
// never refresh the ticket or be forwarded as maneuver detail.
// Called under the DiPO owner monitor. Do not trust a pre-read admission
// after querying the route object: a controller, Binder or session can be
// replaced by that call. A queued pre-acceptance item starts a drain, and
// only an accepted, non-lane-only input can finish it.
pub(super) fn envelope(stage: i32, facts: i32, detail: i32, state: &mut [i32], at: i64, when: i64) -> Option<i64> {
    let ticket = Ticket(state.try_into().ok()?);
    let check = |which, proof| admission(which, facts, proof, at, when);
    let result = match stage {
        8 if matches!(detail, 0 | 1) => check(8, detail | (i32::from(ticket.has(DRAINING)) << 1)),
        18 if detail == 0 => match check(2, 0) {
            2 => { ticket.0[0] |= DRAINING; 0 }
            ok => ok,
        },
        19 if detail & 1 != 0 => {
            let kind = admission(11,0,detail >> 1,0,0);
            if kind != 0 && check(if kind == 3 { 3 } else { 2 },0) == 1 { kind } else { 0 }
        }
        _ => 0,
    };
    Some(i64::from(result))
}

pub(super) fn admission(stage: i32, f: i32, detail: i32, accepted: i64, when: i64) -> i32 {
    if !(0..=255).contains(&f) {
        return 0;
    }
    let live = f & 1 != 0;
    let ended = f & 2 != 0;
    let pinned = f & 4 != 0;
    let same = f & 56 == 56;
    let current = f & 64 != 0;
    let target = f & 128 != 0 || f & 16 != 0;
    let timely = accepted > 0 && when > accepted;
    let bound = live && (!pinned || same);
    i32::from(match stage {
        0 => live && !ended && target,
        1 => bound && !ended && timely, // maneuver
        2 if bound && accepted > 0 && when <= accepted => return 2,
        2 => bound && timely, // route or explicit restart
        3 => bound && !ended && current && timely,
        4 => pinned && same && timely, // observer, no authority to publish
        5 => live && current && (target || detail & 4 != 0) && (!ended || detail & 3 == 1),
        6 => f == 31 && (0..=500).contains(&when.saturating_sub(accepted)),
        7 => f == 63 && detail == 0,
        8 => live && !ended && detail != 3,
        // Resubmission must keep both the receiver and the delivery thread.
        9 => live && !ended && pinned && f & 48 == 48 && detail == 2,
        // One final observation survives STOP. Retain it just past the
        // inclusive 500 ms acceptance window and only after an actual write.
        10 => {
            return if live && pinned && current && detail == 3 {
                501
            } else {
                0
            }
        }
        // 0 ignored, 1 end, 2 ordinary/update, 3 lane-only.
        11 => {
            return match detail {
                0 => 1,
                1 | 2 => 2,
                3 => 3,
                -1 if f == 1 => 3,
                _ => 0,
            }
        }
        12 => live && !ended && pinned && f & 48 == 48 && detail != 1,
        // A late reply may not replace a newer request. 1 = report,
        // 2 = commit, 4 = retry the first rejection once per session.
        13 => {
            if f & 3 != 3 || f & 12 == 4 {
                return 0;
            }
            let publish = f & (4 | 16 | 32) == 4 | 32;
            let retry = f & 224 == 0;
            return 1 | (i32::from(publish) << 1) | (i32::from(retry) << 2);
        }
        14 => return if f & 3 != 3 { 2 } else { i32::from(f == 111) },
        15 => return if f == 29 { 3000 } else { 0 },
        16 => live && accepted > 0,
        // Previously issued Long tokens must match this exact wired
        // attachment, even if the OEM reuses the generation number.
        17 => f == 7,
        _ => false,
    })
}

#[cfg(test)]
mod admission_tests {
    use super::*;

    #[test]
    fn recheck_after_read_never_revives_an_old_owner_or_output() {
        let mut row = [0;18];
        let current = 1 | 4 | 8 | 16 | 32 | 64;
        assert_eq!(envelope(18,current,0,&mut row,44,44),Some(0));
        assert_eq!(envelope(8,current,1,&mut row,0,0),Some(0));
        assert_eq!(envelope(18,current,0,&mut row,44,45),Some(1));
        for signal in 0..=3 {
            for missing in [0,1,8,16,32] {
                let proof = (signal<<1) | i32::from(missing != 0);
                assert_eq!(envelope(19,current^missing,proof,&mut row,44,45),Some(0));
            }
            let kind = admission(11,0,signal,0,0);
            assert_eq!(envelope(19,current,signal<<1|1,&mut row,44,45),Some(i64::from(kind)));
        }
        assert_eq!(envelope(8,current,1,&mut row,0,0),Some(0));
        assert!(update(1,1,0,&mut row,45,0).is_some_and(|v|v&ACCEPT!=0));
        assert_eq!(envelope(8,current,1,&mut row,0,0),Some(1));
    }
    #[test]
    fn wireless_receipts_and_wired_identity_do_not_outlive_their_owner() {
        for f in 0..=255 {
            let response = admission(13, f, 0, 0, 0);
            assert_eq!(response != 0, f & 3 == 3 && (f & 4 == 0 || f & 8 != 0));
            assert_eq!(
                response & 2 != 0,
                response != 0 && f & 4 != 0 && f & 16 == 0 && f & 32 != 0
            );
            assert_eq!(response & 4 != 0, response != 0 && f & 224 == 0);
            assert_eq!(admission(17, f, 0, 0, 0) == 1, f == 7);
        }
        assert_eq!(admission(9, 53, 2, 1, 3), 1);
        for missing in [1, 4, 16, 32] {
            assert_eq!(admission(9, 53 ^ missing, 2, 1, 3), 0);
            assert_eq!(admission(12, 53 ^ missing, 3, 1, 3), 0);
        }
        assert_eq!(admission(12, 53, 1, 1, 3), 0);
        assert_eq!(admission(10, 69, 3, 1, 3), 501);
        assert_eq!(admission(10, 69, 1, 1, 3), 0);
        for (signal, lane, kind) in [(-1, 0, 0), (-1, 1, 3), (0, 0, 1), (1, 0, 2), (2, 1, 2), (3, 0, 3), (4, 0, 0)] {
            assert_eq!(admission(11, lane, signal, 0, 0), kind);
        }
    }
    #[test]
    fn a_different_handler_thread_or_owner_cannot_reopen_an_old_envelope() {
        for f in 0..=255 {
            for t in [98, 99, 100] {
                let same = f & 4 == 0 || f & 56 == 56;
                let ok = f & 1 == 1 && same;
                assert_eq!(admission(1, f, 0, 99, t) == 1, ok && f & 2 == 0 && t > 99);
                assert_eq!(
                    admission(2, f, 0, 99, t),
                    if !ok {
                        0
                    } else if t <= 99 {
                        2
                    } else {
                        1
                    }
                );
                assert_eq!(admission(3, f, 0, 99, t) == 1, ok && f & 66 == 64 && t > 99);
                assert_eq!(admission(4, f, 0, 99, t) == 1, f & 60 == 60 && t > 99);
            }
        }
        for age in [-1, 0, 500, 501] {
            assert_eq!(
                admission(6, 31, 0, 100, 100 + age) == 1,
                (0..=500).contains(&age)
            );
        }
        assert_eq!(admission(5, 83, 1, 0, 0), 1);
        assert_eq!(admission(5, 83, 3, 0, 0), 0);
    }
}
