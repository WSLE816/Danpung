// SPDX-License-Identifier: GPL-3.0-or-later
//! Admission and listener decisions for the Bluetooth settings process.
//! The Java registration handshakes the five ordered rule IDs. No phone
//! address, account identifier or service object crosses the JNI boundary.
//!
//! The adapter owns the identity checks. In order, bits are current request,
//! cancelled, disconnect accepted, end observed, worker queued, current PP
//! binding, current Android user, legacy AA request. Endpoint and profile
//! are sampled again after the final OEM call and before the one-use claim.
pub const RULES: &[(u8, u8)] = &[
    (0x63, 0x61), // request a disconnect
    (0x1f, 0x05), // probe a pending disconnect on a replacement service
    (0x1f, 0x0d), // schedule an observed end once after disconnect returns
    (0x7f, 0x7d), // claim for the normal ordered completion
    (0xe7, 0xe5), // claim on timeout, legacy AA only
];

fn allow(step: i32, flags: i32) -> bool {
    let Ok(bits) = u8::try_from(flags) else {
        return false;
    };
    let Some(&(mask, required)) = RULES.get(step as usize) else {
        return false;
    };
    (bits & mask) == required
}

// A registration is specific to a live PP binder and its epoch. An
// exception on the same live binder is ambiguous and must not be retried.
fn listener(state: i32, flags: i32, waits: i64) -> i32 {
    let exists = flags & 1 != 0 && (flags & 6 != 0 || state == 1);
    if exists && flags & 8 != 0 {
        return match state {
            2 => 2,
            3 => 0,
            1 if flags & 16 == 0 && (0..10).contains(&waits) => 200,
            1 => 0,
            _ => 1,
        };
    }
    if flags & 32 != 0 {
        3
    } else {
        1
    }
}

// Program order is significant; API 19 listener registration and the
// disconnect request may synchronously post a status. The queued worker
// must obtain a new one-use approval immediately before an OEM deletion.
// A ticket lives only while the Java map still contains that exact object.
// Its value is opaque to Java. Dropping the map entry revokes every callback
// retaining the old ticket. No device/user identifier enters this library.
const ARMED: i32 = 1;
const RETURNED: i32 = 4;
const ENDED: i32 = 8;
const QUEUED: i32 = 16;
const DROP: i32 = 0;
const DENY: i32 = -1;

fn advance(state: i32, action: i32, evidence: i32, source: i32) -> i32 {
    if state & !(ARMED | RETURNED | ENDED | QUEUED) != 0 || !matches!(source, 1 | 2) {
        return DENY;
    }
    // Only REQUEST may introduce the first armed bit. A disconnect can
    // report its end synchronously, before the platform call has returned.
    if action != 0 && state & ARMED == 0 { return DENY; }
    if matches!(action, 0 | 3 | 4) && evidence != 3 { return DENY; }
    let flags = 1 | (state & !ARMED) | ((evidence & 3) << 5) | (i32::from(source == 2) << 7);
    match action {
        0 if allow(0, flags) => state | ARMED,
        1 if allow(1, flags) => state,          // probe recovery
        2 if allow(2, flags) => state | QUEUED,
        3 | 4 if allow(action, flags) => DROP,  // claim once, before calling the DB
        5 => state | RETURNED,
        6 if allow(1, flags) => state | ENDED, // recovery completed on a new Binder
        7 if matches!(evidence, 2 | 3) => DROP,
        7 if evidence == 4 && state & QUEUED == 0 => state | ENDED,
        _ => DENY,
    }
}

// Binder work is performed between these steps, never under the pending map's
// lock. A stale object supplies state -1. The final claim still consumes the
// original ticket under that lock before a single DB call can be made.
const START: i32 = 0;
const BARRIER: i32 = 1;
const CHECK_LINK: i32 = 2;
const READ_ROW: i32 = 3;
const RECHECK: i32 = 4;
const CLAIM: i32 = 5;
const WAIT_AA: i32 = 6;
const FAILED: i32 = 7;
const TIMEOUT: i32 = 8;

fn completion(state: i32, source: i32, stage: i32, result: i32) -> i32 {
    let timed = stage & TIMEOUT != 0;
    let aa = source == 2;
    if !matches!(source, 1 | 2)
        || state & !(ARMED | RETURNED | ENDED | QUEUED) != 0
        || state & (ARMED | RETURNED) != (ARMED | RETURNED)
        || (timed && !aa)
        || (!timed && state & (ENDED | QUEUED) != (ENDED | QUEUED))
    {
        return DROP;
    }
    match (stage & !TIMEOUT, timed, result) {
        (START, false, 0) => BARRIER,
        (BARRIER, false, 0) => CHECK_LINK,
        (CHECK_LINK, false, 0) | (START, true, 0) => READ_ROW,
        (READ_ROW, false, 1) => RECHECK,
        (READ_ROW, true, 1) | (RECHECK, false, 0) => CLAIM,
        // The stock AA timeout is opt-in. An absent row ends the request.
        (CHECK_LINK | RECHECK, false, -1 | 1)
        | (READ_ROW | FAILED, false, -1) if aa => WAIT_AA,
        _ => DROP,
    }
}

pub fn decide(op: i32, a: i32, b: i32, c: i32, d: i32, x: i64, y: i64) -> i32 {
    match op {
        0 => i32::from(
            y == 0
                && RULES.len() == 5
                && RULES
                    .iter()
                    .zip([a, b, c, d, x as i32])
                    .all(|(&(mask, required), value)| {
                        (i32::from(mask) << 8) | i32::from(required) == value
                    })
                && x == i64::from(x as i32),
        ),
        1 => i32::from(allow(a, b)),
        2 => match a {
            1 => 15_000,
            2 => 10_000,
            _ => 0,
        },
        3 => {
            if (1..8).contains(&x) {
                250
            } else {
                0
            }
        }
        4 => listener(a, b, x),
        // (still this claim, call successful, binder still alive)
        5 => match (a, b, c) {
            (1, 1, 1) if x == y => 2,
            (1, 0, 1) if x == y => 3,
            (1, 0 | 1, 0) if x == y => 0,
            _ => -1,
        },
        6 => i32::from(matches!(a, 1 | 2) && a == b && c == 1 && d == 3),
        // A serial-less earlier PP record may report a new ID on actual
        // disconnect. A conflicting pair of nonempty IDs cannot match.
        7 => i32::from(
            a & 1 != 0
                && if b != 0 {
                    a & 6 != 6 || a & 8 != 0
                } else {
                    a & 24 == 24
                },
        ),
        9 => i32::from(a & ENDED == 0 && b == c && d == 1),
        // 0 stock, 1 CP hold, 2 AA. Never assume an active CP target
        // from a missing service address, or a wireless transfer from USB.
        10 => match (a, b, c) {
            (1, 1, 1) => 1,
            (0, 1, 1) => 2,
            _ => 0,
        },
        // Listener confirmation is still checked again at claim time.
        // A live, current and registered service plus an unchanged generation
        // and profile are a single proof. Neither observation is cached.
        11 => if a == 31 && b == 2 && c == 1 && d == 1 && x == y { 3 } else { 0 },
        12 => match (a, b, c) {
            (2, _, _) => i32::from(d != 0),
            (1, 0, _) => 0,
            (1, 1, 1) => i32::from(d != 0),
            _ => -1,
        },
        13 => completion(a, b, c, d),
        // A waiter may wake up on a different generation. When a stale caller
        // brings a different Binder, prefer the still-current registered one.
        14 => match (a, b, c) {
            (0 | 1, 1, 2) => 2, // service still owns this confirmed registration
            (0 | 1, 1, _) | (1, 2, _) if (0..10).contains(&x) => 3, // resolve afresh
            (0, 0 | 2, _) => 1, // new live candidate, proceed to link
            _ => 0,
        },
        16 if x == 0 && y == 0 => advance(a, b, c, d),
        _ => -1,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn handshake_listener_and_reentrant_completion() {
        assert_eq!(decide(0, 0x6361, 0x1f05, 0x1f0d, 0x7f7d, 0xe7e5, 0), 1);
        assert_eq!(decide(0, 0x6361, 0x1f05, 0x1f0d, 0x7f7c, 0xe7e5, 0), 0);
        for slot in 0..5 {
            for mask in 0..=255 {
                let (required, value) = RULES[slot];
                assert_eq!(
                    decide(1, slot as i32, mask, 0, 0, 0, 0),
                    i32::from((mask as u8) & required == value)
                );
            }
        }
        assert_eq!(decide(1, 5, 255, 0, 0, 0, 0), 0);
        assert_eq!(decide(1, 0, -1, 0, 0, 0, 0), 0);
        for wake in [0,1] {
            for tries in [0, 9, 10] {
                let retry = if tries < 10 { 3 } else { 0 };
                assert_eq!(decide(14,wake,1,2,0,tries,0),2);
                assert_eq!(decide(14,wake,1,1,0,tries,0),retry);
                assert_eq!(decide(14,wake,2,2,0,tries,0),if wake == 0 { 1 } else { retry });
                assert_eq!(decide(14,wake,0,1,0,tries,0),1 - wake);
            }
        }
        assert_eq!(listener(1, 11, 9), 200);
        assert_eq!(listener(1, 11, 10), 0);
        assert_eq!(listener(1, 27, 0), 0);
        assert_eq!(listener(3, 11, 0), 0);
        assert_eq!(listener(2, 15, 0), 2);
        assert_eq!(decide(5, 1, 1, 1, 0, 1, 2), -1);
        assert_eq!(decide(5, 1, 1, 0, 0, 1, 1), 0);
        assert_eq!(decide(5, 1, 1, 1, 0, 1, 1), 2);
        assert_eq!(decide(5, 1, 0, 1, 0, 1, 1), 3);
        assert_eq!(advance(0,7,4,1), DENY);
        assert_eq!(advance(ARMED,7,4,1), ARMED | ENDED);
        assert_eq!(advance(ARMED,7,3,1), DROP);
        assert_eq!(advance(ARMED | QUEUED,7,4,1), DENY);
        assert_eq!(decide(7, 7, 1, 0, 0, 0, 0), 0);
        assert_eq!(decide(7, 9, 1, 0, 0, 0, 0), 1);
        assert_eq!(decide(7, 9, 0, 0, 0, 0, 0), 0);
    }
    #[test]
    fn disconnect_end_and_service_replacement_share_one_ticket() {
        for src in [1, 2] {
            let armed = advance(0,0,3,src);
            let early = advance(armed,7,4,src);
            assert_eq!(advance(early,2,0,src),DENY);
            let returned = advance(armed,5,0,src);
            let ready = advance(early,5,0,src);
            assert_eq!(ready, advance(returned,6,0,src));
            assert_eq!(ready, advance(returned,7,4,src));
            let queued = advance(ready,2,0,src);
            assert_eq!(advance(queued,2,0,src),DENY);
            for evidence in 0..4 {
                assert_eq!(advance(queued,3,evidence,src), if evidence==3 { DROP } else { DENY });
                assert_eq!(advance(returned,4,evidence,src), if evidence==3 && src==2 { DROP } else { DENY });
            }
            for event in [2,3] {
                for s in [armed, early, returned, ready, queued] {
                    assert_eq!(advance(s,7,event,src),DROP);
                }
            }
        }
        for action in 0..8 {
            assert_eq!(advance(-1,action,3,2),DENY);
            assert_eq!(advance(0,action,3,0),DENY);
        }
    }
    #[test]
    fn completion_rechecks_every_boundary_and_never_forces_cp() {
        for bits in 0..64 {
            for profile in [-1, 0, 1] {
                for current in [2, 3] {
                    for epoch in [5, 6] {
                        let ok = bits == 31 && profile == 0 && current == 2 && epoch == 5;
                        assert_eq!(decide(11,bits,current,i32::from(profile >= 0),i32::from(profile == 0),epoch,5),if ok { 3 } else { 0 });
                    }
                }
            }
        }
        let full = ARMED | RETURNED | ENDED | QUEUED;
        for src in [1, 2] {
            let keep = if src == 2 { WAIT_AA } else { DROP };
            for state in [-1, 0, ARMED, ARMED | RETURNED, ARMED | ENDED, full, full | 2] {
                for (step, observation, next) in [
                    (START,0,BARRIER), (BARRIER,0,CHECK_LINK), (CHECK_LINK,0,READ_ROW),
                    (READ_ROW,1,RECHECK), (RECHECK,0,CLAIM), (READ_ROW,0,DROP),
                    (CHECK_LINK,1,keep), (RECHECK,-1,keep), (READ_ROW,-1,keep), (FAILED,-1,keep),
                ] {
                    assert_eq!(completion(state,src,step,observation),if state == full { next } else { DROP });
                }
                let legacy = src == 2 && (state == full || state == (ARMED | RETURNED));
                assert_eq!(completion(state,src,TIMEOUT,0),if legacy { READ_ROW } else { DROP });
                for step in 0..=7 {
                    for result in -1..=1 {
                        assert_eq!(completion(state,src,TIMEOUT | step,result) == CLAIM,
                            legacy && step == READ_ROW && result == 1);
                    }
                }
                for proof in [-1, 4, 7] {
                    for action in [0, 3, 4] {
                        assert_eq!(advance(state,action,proof,src),DENY);
                    }
                }
            }
        }
    }
    #[test]
    fn every_event_checks_the_original_request() {
        for v in 0..=u8::MAX {
            let valid = v & 1 != 0 && v & 2 == 0;
            let started = v & 4 != 0;
            let end = v & 8 != 0;
            let queued = v & 16 != 0;
            let current = v & 32 != 0 && v & 64 != 0;
            let aa = v & 128 != 0;
            let actions = [
                valid && current,
                valid && started && !end && !queued,
                valid && started && end && !queued,
                valid && started && end && queued && current,
                valid && started && current && aa,
            ];
            assert_eq!(RULES.len(), actions.len());
            for ((mask, required), allow) in RULES.iter().zip(actions) {
                assert_eq!(v & mask == *required, allow);
            }
        }
    }
}
