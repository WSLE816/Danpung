// SPDX-License-Identifier: GPL-3.0-or-later
//! DiPO's explicit selection, detach wait and PP end acknowledgments.
//! The bridge samples the profile, bond, activation and Binder outside the
//! owner lock. A blocking lookup cannot transfer permission to a different
//! target, BT service, PP service, attachment or Android user.
const SELECT: i32 = 0;
const APPROVED: i32 = 1;
const RESUME: i32 = 2;
const VALID: i32 = 1;
const OWNER: i32 = 2;
const PROFILE: i32 = 4;
const BONDED: i32 = 8;
const BOUND: i32 = 16;
const SAME_BT: i32 = 32;
const HAS_BT: i32 = 64;
const ACTIVE: i32 = 128;
const USB: i32 = 256;
const DELETED: i32 = 512;
const PROOF: i32 = VALID | OWNER | PROFILE | BONDED | BOUND | SAME_BT;

fn permit(stage: i32, flags: i32, locked: i32, bind: i64, sampled: i64) -> bool {
    if bind < 0
        || bind != sampled
        || flags & (ACTIVE | USB | DELETED) != 0
        || flags & !HAS_BT != PROOF
    {
        return false;
    }
    match stage {
        SELECT => true, // a new explicit request can replace an old attempt
        APPROVED => locked == 0,
        RESUME => locked == 0 && flags & HAS_BT != 0,
        _ => false,
    }
}

// Detach grants belong to the exact attachment that received the request.
// 0 cancel, 1 start SPP, 2 clear that attachment then start, 9/10 poll.
fn resume(op: i32, flags: i32) -> i32 {
    if !(8..=10).contains(&op) || !(0..64).contains(&flags) || flags & 1 == 0 {
        return 0;
    }
    let attached = flags & 2 != 0;
    if !attached {
        return 1;
    }
    if flags & 4 == 0 {
        return 0;
    }
    if flags & 56 == 16 {
        return 1;
    } // own address, no fallback, attach still live
    if op == 10 {
        2
    } else {
        op.saturating_add(1)
    }
}

// Worker dispatch has two admission points. Listener registration may invoke
// created() synchronously without replacing the service or closing its owner.
// Never let the old task act on the new session on return from Binder.
const ENDS: i32 = 32;
const RECHECK: i32 = 64;
const NEED_TOKEN: i32 = 128;
const REGISTER: i32 = 256;
const REVOKE: i32 = 512;
const CHECK_STOP: i32 = 1024;
const REFRESH: i32 = 2048;

fn worker(task: i32, phase: i32, facts: i32, reason: i32, issued: i64, bound: i64) -> i32 {
    let flags = match task {
        4 | 5 | 13 | 19..=23 => 0, // owner teardown has its own receipts
        7..=10 => NEED_TOKEN,
        15 => ENDS,
        18 => ENDS | NEED_TOKEN,
        0 | 6 => ENDS | NEED_TOKEN | REGISTER | RECHECK | if task == 6 { REFRESH } else { 0 },
        1 => ENDS | NEED_TOKEN | REGISTER | REVOKE,
        2 | 3 | 16 | 17 => ENDS | NEED_TOKEN | REGISTER,
        11 | 14 => ENDS | NEED_TOKEN | REGISTER | CHECK_STOP,
        _ => return -1,
    };
    if phase == 0 {
        return flags;
    }
    if phase != 1 || !(0..8).contains(&facts) {
        return -1;
    }
    let token_ok = flags & NEED_TOKEN == 0 || facts & 1 != 0;
    let same_stop = facts & 2 != 0;
    let allowed = token_ok && match task {
        2 | 3 if reason == 1 => issued == bound,
        11 | 13 | 14 => same_stop,
        15 => facts & 4 != 0,
        16 => issued == bound,
        _ => true,
    };
    if allowed { task } else { -1 }
}

// Capture the attach age and channel observation together. A stale frame
// may release only its own attachment, not the session of another phone.
pub(super) fn start(transport: i32, link: i32, now: i64, attached: i64) -> i32 {
    if transport & !63 != 0 || link & !15 != 0 { return 0; }
    let stale = super::cp_peer::decide(493,transport,0,0,0,now,attached) == 1;
    let facts = (link & 7) | (i32::from(stale)<<3) | ((link & 8)<<1);
    let command = decide(652,facts,0,0,0,0,0);
    let consume = command == 3;
    let release = command == 2 && stale && link & 4 != 0;
    command | (i32::from(consume)<<3) | (i32::from(release)<<4)
}

#[cfg(test)]
#[test]
fn attachment_start_observes_the_exact_stale_edge() {
    for transport in 0..64 {
        for link in 0..16 {
            for elapsed in [0,14_999_999_999,15_000_000_000] {
                let plan = start(transport,link,1+elapsed,1);
                let stale = transport&1 != 0 || (transport==0 && elapsed>=15_000_000_000);
                let old = decide(652,link&7 | (i32::from(stale)<<3) | ((link&8)<<1),0,0,0,0,0);
                assert_eq!(plan&7,old);
                assert_eq!(plan&8!=0,old==3);
                assert_eq!(plan&16!=0,old==2 && stale && link&4!=0);
            }
        }
    }
}

// Keep the attachment cases separate from the ARMv7 JNI dispatcher.
#[inline(never)]
pub(super) fn decide(op: i32, a: i32, b: i32, c: i32, d: i32, x: i64, y: i64) -> i32 {
    match op {
        895 => worker(a, b, c, d, x, y),
        650 => i32::from(permit(a, b, c, x, y)),
        // A disconnect invalidates both a previously buffered SPP callback
        // and an in-flight positive read. The latter never proves a newer
        // attempt. A missing BTCM can use only the still-current callback.
        // 0 no proof, 1 observed live, 3 also eligible for one early replay.
        658 if (0..16).contains(&a) && a & 1 != 0 => {
            let fresh = a & 8 != 0 && super::owner_steps::decide(136, 3, 0, 0, 0, x, y) == 1;
            match a & 6 {
                0 | 6 if fresh => 3,
                6 => 1,
                _ => 0,
            }
        }
        658 => 0,
        651 => resume(a, b),
        // A learned target goes through the native selector, a fresh peer with
        // a foreign attachment must detach first. 3 replays SPP, 4 requests it.
        652 if (0..32).contains(&a) => match () {
            _ if a & 1 != 0 => 1,
            _ if a & 2 != 0 && a & 12 != 4 => 2,
            _ if a & 16 != 0 => 3,
            _ => 4,
        },
        // PP cannot acknowledge a submission started on another instance.
        // The current and retired paths share this test. A new phone may
        // supersede the old one, but a new PP binding has no pending receipt.
        653 => i32::from(a == 7 && x >= 0 && x == y),
        // The retiring session is owned by a particular service. Values here
        // are flags only; a BT address never crosses the native boundary.
        // a: same profile, superseded, active, uncertain, empty, unavailable.
        // b: probe (2) or directly eligible (3). 0 defer, 1 retire, 2 submit.
        654 if (0..64).contains(&a) && matches!(b, 2 | 3) => match () {
            _ if a & 1 == 0 => 1,
            _ if a & 6 == 4 => 0,
            _ if b == 2 && (a & 16 != 0 || a & 40 == 40) => 1,
            _ => 2,
        },
        // Record an end only if both the claim and its receipt still apply.
        655 => i32::from(a == 7 && b == 1 && c == 0 && d == 0 && x >= 0 && x == y),
        656 if c == 0 && d == 0 && x == 0 && y == 0 => i32::from(match a {
            // A defer is created only after removing its pending request. If
            // another selection now occupies that slot, it is always newer.
            1 => b == 0, // neither closing nor pending nor already requested
            2 => b == 3, // same theme owner and epoch, including ownerless start
            3 => b == 3, // same fresh pairing and profile
            4 => b == 7, // transfer an early SPP only within the same pairing
            _ => false,
        }),
        // A clear retry owns exactly one route/handler pair. A wired scope is
        // distinct from the wireless subscription and has its own close guard.
        657 if c == 0 && d == 0 => i32::from(x == y && match a {
            1 => b & 3 == 3 && b & 12 != 0 && b & !15 == 0x190, // wireless
            2 => b & 3 == 3 && b & 12 != 0 && b & !15 == 0x700, // wired
            _ => false,
        }),
        _ => -1,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn worker_revalidates_epoch_after_registration_and_only_consumes_own_stop() {
        for op in [0,1,2,3,6,7,8,9,10,11,14,16,17,18] {
            assert_eq!(worker(op, 1, 6, 1, 9, 9), -1);
            assert_eq!(worker(op, 1, 7, 1, 9, 9), op);
        }
        for op in [11, 13, 14] {
            assert_eq!(worker(op, 1, 5, 1, 9, 9), -1);
        }
        assert_eq!(worker(13, 1, 2, 1, 9, 11), 13);
        for op in [2,3,16] {
            assert_eq!(worker(op, 1, 7, 1, 9, 11), -1);
        }
        assert_eq!(worker(2, 1, 7, 2, 9, 11), 2);
        assert_eq!(worker(6, 0, 0, 0, 0, 0), ENDS | RECHECK | NEED_TOKEN | REGISTER | REFRESH);
        assert_eq!(worker(1, 0, 0, 0, 0, 0), ENDS | NEED_TOKEN | REGISTER | REVOKE);
        assert_eq!(worker(17, 0, 0, 0, 0, 0) & REGISTER, REGISTER);
        assert_eq!(worker(17, 1, 1, 0, 1, 1), 17);
        assert_eq!(worker(12, 0, 0, 0, 0, 0), -1);
        assert_eq!(worker(25, 1, 7, 0, 0, 0), -1);
    }
    #[test]
    fn a_binder_return_cannot_revive_an_expired_or_down_spp() {
        let seen = 1i64 << 35;
        for mask in 0..32 {
            for dt in [-1, 0, 5_000_000_000, 5_000_000_001] {
                let live = mask & 1 != 0 && mask < 16;
                let early = mask & 8 != 0 && (0..=5_000_000_000).contains(&dt);
                let up = if mask & 2 != 0 { mask & 4 != 0 } else { mask & 4 == 0 && early };
                let got = decide(658, mask, 0, 0, 0, seen + dt, seen);
                assert_eq!(got > 0, live && up);
                assert_eq!(got == 3, live && up && early);
            }
        }
    }

    #[test]
    fn delayed_choices_and_clears_never_replace_the_new_owner() {
        for flags in 0..16 {
            assert_eq!(decide(656,1,flags,0,0,0,0), i32::from(flags == 0));
            assert_eq!(decide(656,2,flags,0,0,0,0), i32::from(flags == 3));
            assert_eq!(decide(656,3,flags,0,0,0,0), i32::from(flags == 3));
            assert_eq!(decide(656,4,flags,0,0,0,0), i32::from(flags == 7));
        }
        for flags in 0..4096 {
            for (kind, expected) in [(1, 0x193), (2, 0x703)] {
                let accepted = (flags & !12) == expected && flags & 12 != 0;
                assert_eq!(decide(657,kind,flags,0,0,5,5), i32::from(accepted));
                assert_eq!(decide(657,kind,flags,0,0,5,6), 0);
            }
        }
    }
    #[test]
    fn fresh_selection_and_delayed_attachment_have_different_requirements() {
        for flags in 0..2048 {
            let eligible = flags == PROOF || flags == PROOF | HAS_BT;
            assert_eq!(permit(SELECT, flags, 7, 3, 3), eligible);
            assert_eq!(permit(APPROVED, flags, 0, 3, 3), eligible);
            assert_eq!(permit(RESUME, flags, 0, 3, 3), flags == PROOF | HAS_BT);
            assert!(!permit(RESUME, flags, 0, 3, 4));
            for held in 1..32 {
                assert!(!permit(APPROVED, flags, held, 3, 3));
            }
        }
    }
    #[test]
    fn bounded_detach_cannot_clear_a_new_attachment() {
        for op in 8..=10 {
            for mask in 0..64 {
                let result = resume(op, mask);
                if mask & 1 == 0 || mask & 6 == 2 {
                    assert_eq!(result, 0);
                }
                if result == 2 {
                    assert_eq!((op, mask & 7), (10, 7));
                }
            }
            assert_eq!(resume(op, 7), if op == 10 { 2 } else { op + 1 });
            assert_eq!(resume(op, 23), 1);
        }
        assert_eq!(resume(11, 7), 0);
    }
    #[test]
    fn no_end_crosses_a_replacement_service() {
        for flags in 0..8 {
            assert_eq!(decide(653, flags, 0, 0, 0, 3, 3), i32::from(flags == 7));
            assert_eq!(decide(653, flags, 0, 0, 0, 3, 4), 0);
            assert_eq!(decide(655, flags, 1, 0, 0, 3, 3), i32::from(flags == 7));
            assert_eq!(decide(655, flags, 1, 0, 0, 3, 4), 0);
        }
        assert_eq!(decide(654, 7, 2, 0, 0, 0, 0), 2);
        assert_eq!(decide(654, 41, 2, 0, 0, 0, 0), 1);
        assert_eq!(decide(654, 5, 2, 0, 0, 0, 0), 0);
    }
}
