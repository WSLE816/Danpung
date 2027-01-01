// SPDX-License-Identifier: GPL-3.0-or-later
//! The DiPO publication belongs to one owner and one service binding.
//! Only the owner monitor writes these words. No Peer, Binder or phone
//! address is retained by this library.
use d_kitkat_rt::{record, words::Record};

mod lifetime;

record!(Link {
    origin: i32,
    pending: i32,
    bind: i64,
    ready: bool,
    attempted: bool,
    confirmed: bool,
    witnessed: bool,
    tries: i64,
    armed: bool,
    spent_ms: i32,
});

impl Link {
    fn unbind(&mut self) {
        self.bind = -1;
        self.ready = false;
        self.attempted = false;
        self.confirmed = false;
        self.witnessed = false;
    }
    fn begin(&mut self, origin: i32) {
        self.origin = origin;
        self.pending = -1;
        self.unbind();
        self.tries = 0;
        self.armed = false;
        self.spent_ms = 0;
    }
    fn apply(&mut self, event: i32, flags: i32, profile: i32, bind: i64, current: i64) -> i64 {
        match event {
            0 => {
                self.origin = -1;
                self.pending = -1;
            }
            // Explicit peer wins over an early BT handshake and a profile read.
            1 => {
                let who = if flags & 2 != 0 {
                    -1
                } else if flags & 1 != 0 {
                    profile
                } else if self.pending >= 0 {
                    self.pending
                } else {
                    profile.max(-1)
                };
                self.begin(who);
            }
            2 => self.begin(profile),
            3 | 4 => {
                // Closing, started, finalized, created, wired, USB.
                if flags & 1 != 0 || flags & 6 == 2 {
                    return 0;
                }
                if flags & 60 == 8 {
                    if self.origin < 0 && profile >= 0 {
                        self.origin = profile;
                    }
                    return 1;
                }
                if event == 4 || self.pending < 0 && profile >= 0 {
                    self.pending = profile;
                }
                return 2;
            }
            // Preserve the original binding on an end. The old service may
            // never send an ended notification to the replacement service.
            5 if flags & 1 == 0 => self.unbind(),
            6 => {
                if flags & 1 == 0 && self.bind >= 0 && self.bind != bind {
                    self.unbind();
                }
                return if flags & 1 != 0 {
                    if self.confirmed {
                        1
                    } else if self.attempted {
                        2
                    } else {
                        3
                    }
                } else if self.confirmed && flags & 2 == 0 {
                    4
                } else {
                    8 | (i64::from(self.attempted && !self.confirmed && flags & 2 == 0) << 4)
                        | (i64::from(!self.ready || flags & 2 != 0) << 5)
                };
            }
            7..=9 => {
                // Target and generation sampled *after* a blocking call.
                if flags & 3 != 3 || current != bind || bind < 0 {
                    return 0;
                }
                if event == 7 {
                    self.bind = bind;
                    self.ready = true;
                } else if event == 8 {
                    if !self.ready || self.bind != bind {
                        return 0;
                    }
                    self.attempted = true;
                } else {
                    if !self.attempted || self.bind != bind {
                        return 0;
                    }
                    self.ready = true;
                    self.confirmed = true;
                    self.witnessed = true;
                }
            }
            10 => {
                // Revalidate END after IPC under the monitor. Dequeued work
                // for an earlier Binder cannot retire a replacement session.
                let proof = decide(685, flags & 31, 0, 0, 0, bind, current);
                let identity = proof | ((flags >> 4) & 2) | (flags & 4);
                if bind != self.bind || super::cp_bootstrap::decide(655, identity,
                    flags >> 6 & 1, flags >> 3 & 1, flags >> 7, bind, current) != 1 {
                    return 0;
                }
                self.armed = false;
            }
            11 => {
                // flags: same generation, same peer, finalized, posted end,
                // already owed. bind is the number of earlier submissions.
                if bind < 0 || flags & 8 != 0 {
                    return 0;
                }
                let next = bind.saturating_add(1);
                let retry = super::cp_peer::decide(476, 0, 0, 0, 0, next, 0) == 1;
                if flags & 7 == 7 {
                    self.tries = next;
                    if self.armed || !retry {
                        return 0;
                    }
                    self.armed = true;
                    return 1;
                }
                return if retry && flags & 16 == 0 { 2 } else { 0 };
            }
            12 => {
                let retry = self.armed && flags == 5;
                self.armed = false;
                return i64::from(retry);
            }
            13 => self.origin = -1,
            14 => self.begin(-1),
            // Borrow a fresh Handler ticket. The Java reference can only
            // identify the task. It does not grant a retry on another epoch.
            // closing, outstanding, already scheduled, current, same peer.
            15 => return match flags {
                2 => 250,
                26 if self.armed => 250,
                _ => 0,
            },
            // Retain the retry budget on the original, not the next, link.
            16 => {
                if flags == 1 {
                    self.armed = false;
                }
            }
            // Finalize after every potentially reentrant read. The caller
            // passes raw facts, probe bits and the captured attempt count.
            17 => {
                // valid, peer, finalized, sent, busy, manager, bound, active, profile
                let fresh = super::cp_peer::decide(472, (flags >> 8) & 1,
                    i32::from(flags & 3 == 3), (flags >> 2) & 1, flags & 152, bind, 0);
                if fresh != 1 || flags & 96 != 96 || self.tries != bind ||
                    self.bind != current || current < 0 || !self.attempted {
                    return 0;
                }
                let proof = match profile {
                    0 => 0,
                    3 => 1,
                    5 => 2,
                    1 => 3,
                    _ => return 0,
                };
                return i64::from(super::cp_peer::decide(475, 3,
                    if self.confirmed { 1 } else { 2 }, proof, 0, bind, 0));
            }
            // Registration may finish after a different service has
            // already published. Never unbind that newer observation.
            18 => {
                if flags & 7 != 3 || bind < 0 || current != bind { return 0; }
                if flags & 24 == 16 && self.bind >= 0 && self.bind != bind { self.unbind(); }
                return if flags & 96 == 0 { 2 } else { 1 };
            }
            // A learned phone may spend its first window on a direct start.
            // The fallback and the detach polls share the remaining budget.
            19 => {
                let expired = super::cp_peer::decide(485,flags,0,0,0,bind,current);
                if expired == 1 {
                    self.spent_ms = self.spent_ms.saturating_add(super::cp_peer::decide(490,1,0,0,0,0,0));
                }
                return i64::from(expired);
            }
            // A read-back after a lost reply proves the old phone once
            // occupied this PP slot. It does not acknowledge status 3 or
            // grant any screen, audio, subscription or reconnect rights.
            22 if flags == 7 && self.attempted && self.bind == bind && bind == current && bind >= 0 => {
                self.witnessed = true;
            }
            // Freeze the end disposition before an overlapping phone can
            // replace the observed address. 3 still requires a fresh probe.
            23 if (0..32).contains(&flags) => {
                let facts = (flags & 3) | (i32::from(self.confirmed) << 2)
                    | (i32::from(self.attempted) << 3) | ((flags & 28) << 2);
                let plan = super::cp_peer::decide(470, facts, 0, 0, 0, bind, 0);
                return if plan == 2 && self.witnessed { 3 } else { i64::from(plan) };
            }
            20 if matches!(flags,0|1) => {
                let window = super::cp_peer::decide(490,flags,0,0,0,0,0);
                return i64::from(super::cp_peer::decide(486,0,0,0,0,i64::from(self.spent_ms),i64::from(window)));
            }
            21 => {
                let next = super::cp_bootstrap::decide(651,profile,flags,0,0,0,0);
                if next > 0 { self.spent_ms = self.spent_ms.saturating_add(super::cp_stop::DETACH_MS); }
                return i64::from(next);
            }
            _ => return 0,
        }
        1
    }
}
#[inline(never)]
pub(super) fn advance(
    event: i32,
    flags: i32,
    profile: i32,
    data: &mut [i32],
    x: i64,
    y: i64,
) -> Option<i64> {
    if !matches!(data.len(), 12 | 17) { return None; }
    let (data, tail) = data.split_at_mut_checked(12)?;
    let mut s = Link::get(&mut data.iter())?;
    // Resolve the publish disposition while the link is still the one
    // observed by the caller. Only the low byte can authorize platform work.
    let code = if event >= 24 || (!tail.is_empty() && matches!(event, 1..=4 | 10..=12 | 14 | 17 | 18 | 21)) {
        lifetime::transition(&mut s, tail, event, flags, profile, x, y)?
    } else if event == 6 {
        let (flags,profile) = if let [state, ..] = tail {
            let mode=((*state >> 3)&1) | ((flags & 1) << 1);
            let facts=(profile & 7) | ((*state & 64) >> 3) | (mode << 4)
                | ((*state & 128) >> 1) | ((profile & 24) << 4);
            (mode,facts)
        } else { (flags,profile) };
        let skip = super::cp_peer::decide(473,profile,0,0,0,0,0);
        if skip < 0 || (profile >> 4) & 3 != flags { return None; }
        let plan = s.apply(6, flags, 0, x, y);
        if skip != 0 { i64::from(skip << 8) } else if plan == 4 { 9 << 8 } else { plan }
    } else {
        s.apply(event, flags, profile, x, y)
    };
    s.put(&mut data.iter_mut())?;
    Some(code)
}

pub(super) fn decide(op: i32, a: i32, b: i32, c: i32, d: i32, x: i64, y: i64) -> i32 {
    match op {
        // Address selection never falls through to another phone mid-session.
        683 => match a {
            _ if a & 1 != 0 => 0,
            _ if a & 2 != 0 && x == y => 1,
            _ if a & 12 == 4 => 2,
            _ if a & 56 == 48 => 3,
            _ => 0,
        },
        // 1 wired retry, 2 wireless ticket. A stale runnable cannot detach
        // its replacement, even when the route has not changed.
        684 => match a {
            3 => 1,
            4 => 2,
            _ => 0,
        },
        // Current epoch, matching peer, finalized, no posted end and
        // this peer still owns the in-flight end submission.
        685 => i32::from(a == 23 && x == y && x >= 0),
        686 => {
            if a == 0 {
                10
            } else if b == 0 {
                11
            } else if c == 0 {
                12
            } else if d == 0 {
                13
            } else {
                0
            }
        }
        687 => {
            if a == 0 {
                20
            } else if b == 0 {
                21
            } else if c == 0 {
                22
            } else if d == 0 {
                11
            } else {
                0
            }
        }
        688 => i32::from(a == 0 || x != y),
        // iAP2 session attachment. A negative result never grants an attach.
        751 => match a {
            4 => 2,
            1 | 5 => 1,
            _ => 0,
        },
        // The old comp4 disconnect belongs to the preceding attach only
        // during this peer's five-second interval, before any transport is live.
        752 => i32::from(a == 3 && (0..5_000_000_000).contains(&x.wrapping_sub(y))),
        // Matching address, same BTCM, same callback and service, no
        // active transport/session and an affirmative SPP reply.
        753 => i32::from(a == 31),
        // Decide whether to retain, consume or retry unattributed details.
        754 => match a {
            3 if (0..6).contains(&x) => 2,
            3 => 3,
            2 | 10 | 11 => 1,
            _ => 0,
        },
        // The remote status command returns -1 on service failure.
        755 if a < 0 => -1,
        755 => i32::from(a == 4),
        756 => i32::from(a == 1 && b == 1 && matches!(c, 2 | 3)),
        // A negative native status here is deliberately not an idle report.
        757 => i32::from(matches!(a, 1 | 3 | 4)),
        _ => -1,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn spp_probe_does_not_transfer_its_permission_to_the_next_connection() {
        let cmp = |op, flags, now, then| decide(op, flags, 0, 0, 0, now, then);
        for comp in -1..=10 {
            let expected = if comp == 4 {
                2
            } else {
                i32::from(comp == 1 || comp == 5)
            };
            assert_eq!(cmp(751, comp, 0, 0), expected);
        }
        for flags in 0..64 {
            assert_eq!(cmp(753, flags, 0, 0), i32::from(flags == 31));
            for dt in [-1i64, 0, 4_999_999_999, 5_000_000_000] {
                for origin in [1, i64::MAX - 1] {
                    assert_eq!(
                        cmp(752, flags, origin.wrapping_add(dt), origin),
                        i32::from(flags == 3 && (0..5_000_000_000).contains(&dt))
                    );
                }
            }
        }
        for state in -1..=7 {
            assert_eq!(
                cmp(755, state, 0, 0),
                if state < 0 { -1 } else { i32::from(state == 4) }
            );
            assert_eq!(cmp(757, state, 0, 0), i32::from([1, 3, 4].contains(&state)));
            for phone in -1..=3 {
                for transfer in -1..=3 {
                    assert_eq!(
                        decide(756, phone, transfer, state, 0, 0, 0),
                        i32::from(phone == 1 && transfer == 1 && (state == 2 || state == 3))
                    );
                }
            }
        }
        for flags in 0..16 {
            for tries in -1..=7 {
                let expected = if flags & 6 != 2 {
                    0
                } else if flags & 9 != 1 {
                    1
                } else if (0..6).contains(&tries) {
                    2
                } else {
                    3
                };
                assert_eq!(cmp(754, flags, tries, 0), expected);
            }
        }
    }
    fn fresh() -> Link {
        let mut s = Link::default();
        s.begin(-1);
        s
    }
    #[test]
    fn retired_snapshot_keeps_the_old_handoff_even_when_the_new_phone_is_wired() {
        for before in 0..2048 {
            let mut s = fresh();
            for flags in 0..8 {
                s.confirmed = flags & 1 != 0;
                s.attempted = flags & 2 != 0;
                s.witnessed = flags & 4 != 0;
                for peer in [0,1] {
                    let mut slot = [before, 13, 7, 25, 9];
                    let frozen = slot;
                    let wireless = i32::from(before & 4 == 0);
                    let facts = 16 | wireless | (peer << 1) | (i32::from(before & 64 != 0) << 2);
                    let expected = s.apply(23, facts, 0, 0, 6);
                    let snapshot = lifetime::transition(&mut s,&mut slot,41,peer,0,0,6).unwrap();
                    assert_eq!(slot, frozen);
                    assert_eq!(snapshot >> 3, expected);
                    assert_eq!(snapshot & 1, i64::from(wireless));
                    assert_eq!(snapshot & 2 != 0, before & 2 != 0);
                    assert_eq!(snapshot & 4 != 0, before & 128 != 0);
                }
            }
        }
    }
    #[test]
    fn late_handshake_and_wired_switch_preserve_the_correct_user() {
        let mut s = fresh();
        assert_eq!(s.apply(3, 0, 8, 0, 0), 2);
        s.apply(3, 0, 7, 0, 0);
        s.apply(1, 0, 6, 0, 0);
        assert_eq!((s.origin, s.pending), (8, -1));
        assert_eq!(s.apply(3, 8, 4, 0, 0), 1);
        assert_eq!(s.origin, 8);
        assert_eq!(s.apply(4, 2, 2, 0, 0), 0);
        s.apply(1, 1, 3, 0, 0);
        assert_eq!(s.origin, 3);
        s.apply(1, 2, 4, 0, 0);
        assert_eq!((s.origin, s.pending), (-1, -1));
        for f in 0..64 {
            let choice = s.apply(3, f, 3, 0, 0);
            let ok = f & 1 == 0 && (f & 2 == 0 || f & 4 != 0);
            assert_eq!(choice != 0, ok);
            assert_eq!(choice == 1, ok && f & 8 != 0 && f & (4 | 16 | 32) == 0);
        }
    }
    #[test]
    fn publication_gates_apply_before_any_status_call() {
        for sample in 0..512 {
            let flags = (sample >> 4) & 3;
            let mut link = [0;12];
            let denied = super::super::cp_peer::decide(473,sample,0,0,0,0,0);
            let expected = if denied != 0 { i64::from(denied) << 8 }
                else if flags & 1 != 0 { 3 } else { 40 };
            assert_eq!(advance(6,flags,sample,&mut link,3,3),Some(expected));
            assert_eq!(advance(6,flags^1,sample,&mut link,3,3),None);
        }
    }
    #[test]
    fn a_witness_is_local_to_that_unacknowledged_session() {
        for flags in 0..8 {
            for service in [4, 5] {
                let mut link = fresh();
                for op in 7..=8 {
                    assert_eq!(link.apply(op, 3, 0, 4, 4), 1);
                }
                let saw = flags == 7 && service == 4;
                assert_eq!(link.apply(22, flags, 0, 4, service), i64::from(saw));
                assert!(!link.confirmed);
                assert_eq!(link.apply(6, 0, 0, 4, 4), 24);
                assert_eq!(link.apply(23, 19, 0, 0, 4), if saw { 3 } else { 2 });
                link.begin(0);
                assert!(!link.witnessed);
                assert_eq!(link.apply(22, 7, 0, 4, 4), 0);
                assert_eq!(link.apply(23, 19, 0, 0, 4), 0);
            }
        }
    }
    #[test]
    fn reentrant_binding_changes_never_confirm_the_old_publish() {
        let mut s = fresh();
        assert_eq!(s.apply(6, 0, 0, 1, 0), 40);
        assert_eq!(s.apply(8, 3, 0, 1, 1), 0);
        assert_eq!(s.apply(7, 3, 0, 1, 1), 1);
        assert_eq!(s.apply(8, 3, 0, 1, 1), 1);
        assert_eq!(s.apply(6, 0, 0, 1, 1), 24);
        assert_eq!(s.apply(9, 3, 0, 1, 2), 0);
        assert_eq!(s.apply(6, 0, 0, 2, 2), 40);
        assert_eq!(s.apply(9, 3, 0, 1, 1), 0);
        s.apply(7, 3, 0, 2, 2);
        s.apply(8, 3, 0, 2, 2);
        assert_eq!(s.apply(9, 3, 0, 2, 2), 1);
        assert_eq!(s.apply(6, 0, 0, 2, 2), 4);
        assert_eq!(s.apply(6, 1, 0, 9, 2), 1);
        assert_eq!(s.bind, 2);
    }
    #[test]
    fn direct_and_recovery_bootstrap_share_one_budget() {
        let mut s = fresh();
        assert_eq!(s.apply(20,1,0,0,0),5000);
        assert_eq!(s.apply(19,9,0,4,5),0);
        assert_eq!(s.apply(20,0,0,0,0),10000);
        assert_eq!(s.apply(19,9,0,5,5),1);
        for op in 8..=10 {
            assert_eq!(s.apply(21,0,op,0,0),0);
            assert_eq!(s.apply(20,0,0,0,0),5000-i64::from(op-8)*1000);
            assert_eq!(s.apply(21,7,op,0,0),if op == 10 {2} else {i64::from(op+1)});
        }
        assert_eq!(s.apply(20,0,0,0,0),2000);
        s.apply(2,0,0,0,0);
        assert_eq!(s.apply(20,0,0,0,0),10000);
        assert_eq!(advance(20,0,0,&mut [0;11],0,0),None);
    }
    #[test]
    fn new_binding_and_end_receipts_cannot_clear_a_replacement() {
        for flags in 0..256 {
            let mut s = fresh();
            s.bind=10;
            s.armed=true;
            assert_eq!(s.apply(10, flags, 0, 10, 10),i64::from(flags==119));
            assert_eq!(s.armed,flags!=119);
        }
        let mut s = fresh();
        s.bind=7;
        assert_eq!(s.apply(10,119,0,8,8),0);
        assert_eq!(s.apply(18,19,0,6,7),0);
        assert_eq!(s.bind,7);
        assert_eq!(s.apply(18,19,0,7,7),2);
        assert_eq!(s.bind,7);
        assert_eq!(s.apply(18,51,0,8,8),1);
        assert_eq!(s.bind,-1);
        for flags in [2,7,0,1] { assert_eq!(s.apply(18,flags,0,8,8),0); }
    }
    #[test]
    fn an_end_only_uses_the_current_service_and_original_reservation() {
        for bits in 0..32 {
            assert_eq!(decide(685, bits, 0, 0, 0, 2, 2), i32::from(bits == 23));
            assert_eq!(decide(685, bits, 0, 0, 0, 2, 3), 0);
        }
    }
    #[test]
    fn query_can_never_authorize_another_submission() {
        let mut s = fresh();
        s.attempted = true;
        s.bind = 4;
        s.tries = 1;
        for flags in 0..512 {
            let current = flags == 359;
            s.confirmed = false;
            assert_eq!(s.apply(17, flags, 3, 1, 4), i64::from(current));
            assert_eq!(s.apply(17, flags, 5, 1, 4), 0);
            s.confirmed = true;
            assert_eq!(s.apply(17, flags, 5, 1, 4), if current { 2 } else { 0 });
            assert_eq!(s.apply(17, flags, 3, 0, 4), 0);
            assert_eq!(s.apply(17, flags, 3, 1, 5), 0);
        }
    }
    #[test]
    fn refusal_cannot_leave_a_permanent_armed_marker() {
        let mut s = fresh();
        for flags in 0..32 {
            assert_eq!(s.apply(15, flags, 0, 0, 0), if flags == 2 { 250 } else { 0 });
        }
        assert_eq!(s.apply(11, 7, 0, 0, 0), 1);
        assert_eq!(s.apply(15, 26, 0, 0, 0), 250);
        s.apply(16, 0, 0, 0, 0);
        assert!(s.armed);
        s.apply(16, 1, 0, 0, 0);
        assert!(!s.armed);
        assert_eq!(s.apply(11, 7, 0, 1, 0), 1);
    }
    #[test]
    fn retries_are_capped_and_detach_only_the_original_task() {
        let mut s = fresh();
        for n in 0..4 {
            assert_eq!(s.apply(11, 7, 0, n, 0), i64::from(n < 3));
            assert_eq!(s.apply(12, 5, 0, 0, 0), i64::from(n < 3));
            assert_eq!(s.apply(12, 5, 0, 0, 0), 0);
        }
        assert_eq!(s.apply(11, 0, 0, 0, 0), 2);
        assert_eq!(s.apply(11, 16, 0, 0, 0), 0);
        for i in 0..8 {
            assert_eq!(
                decide(684, i, 0, 0, 0, 0, 0),
                match i {
                    3 => 1,
                    4 => 2,
                    _ => 0,
                }
            );
        }
    }
}

#[cfg(test)]
mod lifetime_tests;
