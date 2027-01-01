// SPDX-License-Identifier: GPL-3.0-or-later
//! Numeric adapter policy for active and pending projection requests.
//! No OEM reference, device name or network credential enters these rules.

pub(super) mod phone;

// Trace the stock PTT branch in the same short-circuit order as DiPO.
// 0 no verdict, 1 phone, 2 no-call notice, 3 TMU, 9 unavailable.
fn stock_trace(action: i32, flags: i32, tmu: i32, fields: &mut [i32]) -> Option<i64> {
    let [_, act, long, cancel, _, _, screen, call, bt, press, rear, telematics, branch] = fields else {
        return None;
    };
    *act = action;
    *long = i32::from(flags & 0x80 != 0);
    *cancel = i32::from(flags == 0x20);
    *telematics = tmu;
    *branch = 0;
    if action == 1 && *cancel == 0 {
        *branch = 2;
        for item in [*screen, *press, *call, *bt, *rear] {
            if item < 0 {
                *branch = 9;
                break;
            }
            if item == 1 {
                *branch = match tmu {
                    ..=-1 => 9,
                    1 => 3,
                    _ => 1,
                };
                break;
            }
        }
    }
    Some(0)
}

// A generation is local to one DiPO owner. Zero is a sample taken
// outside of a session and must never displace a started generation.
pub(super) fn profile(event: i32, current: i32, row: &mut [i32], session: i64) -> Option<i64> {
    let [lo, hi, saved] = row else { return None; };
    let same = *lo == session as i32 && *hi == (session >> 32) as i32;
    let result = match event {
        1 if session != 0 => {
            *lo = session as i32;
            *hi = (session >> 32) as i32;
            *saved = current;
            current
        }
        0 if session != 0 && same => *saved,
        0 | 1 => current,
        _ => return None,
    };
    Some(i64::from(result))
}

fn negotiation(data: &mut [i32], req: i64, setup: i64) -> Option<i64> {
    let [_, _, _, _, rx, tags, tx, asset, of, en] = data else {
        return None;
    };
    if *tags & !63 != 0 { return None; }
    // The last three observed files follow the request and setup bits.
    *tags = (*tags & 7) | ((*tags & 56) << 2);
    if req >= 0 {
        *tags |= 8 | (((req >> 32) as i32) << 8);
        *rx = req as i32 & 65535;
        *tx = (req >> 16) as i32 & 65535;
    }
    *asset = i32::from(*tx > 0 && *asset == 1);
    if setup >= 0 {
        *tags |= 16;
        *of = setup as i32 & 15;
        *en = (setup as i32) >> 4;
    }
    Some(0)
}

// Sequence and originating choice are independent. A teardown reports activity
// without claiming a new pick. A power stop clears the visible choice only.
fn choice(kind: i32, selected: i32, data: &mut [i32], now: i64) -> Option<i64> {
    let [seq, init, pick, hi, lo, ty] = data else {
        return None;
    };
    match kind {
        0 if *init == 0 && *seq == 0 => *init = 1,
        1 => {
            *init = 1;
            *seq = if *seq >= 99_999_999 {
                1
            } else {
                seq.saturating_add(1)
            };
            if matches!(selected, 1 | 2) && now >= 0 {
                *pick = *seq;
                *hi = (now >> 32) as i32;
                *lo = now as i32;
                *ty = selected;
            }
        }
        2 => {
            *init = 1;
            *pick = 0;
            *hi = 0;
            *lo = 0;
            *ty = 0;
            return Some(0);
        }
        _ => return None,
    }
    Some(i64::from(*seq))
}

// Avoid folding the entire handler into the ARMv7 JNI dispatcher.
#[inline(never)]
pub(super) fn update(
    op: i32,
    a: i32,
    b: i32,
    c: i32,
    data: &mut [i32],
    x: i64,
    y: i64,
) -> Option<i64> {
    match op {
        61 => stock_trace(a, b, c, data),
        62 => negotiation(data, x, y),
        63 => choice(a, b, data, x),
        64 if matches!(b, 6..=8) => delivery(a, b, c == 1, data, x, y),
        64 if y == 0 => pending(a, b, c == 1, data, x),
        _ => None,
    }
}

pub(super) fn decide(op: i32, a: i32, b: i32, c: i32, d: i32, x: i64, y: i64) -> i32 {
    match op {
        // Telephony and NowPlaying are independently subscribed. A comp=5
        // identification can rearm both without a new projection generation.
        134 if (0..=3).contains(&a)
            && (0..=3).contains(&b)
            && (0..=3).contains(&c)
            && (0..=3).contains(&d) =>
        {
            let client = d & 1 != 0;
            let repeat = d & 2 != 0;
            let have = if client { b & c } else { b };
            (500 << 8) | if repeat { a } else { a & !have }
        }
        // Status is the diagnostic operation in the low byte. A successful
        // NowPlaying start is not proof of a title, so arm two slow checks.
        135 if matches!(a, 1 | 2) && b > 0 && (0..8).contains(&c) => match () {
            _ if c & 1 == 0 => 5,
            _ if c & 2 != 0 && a == 2 && b < 3 => 3 | ((if b == 1 { 5000 } else { 12000 }) << 8),
            _ if c & 2 != 0 => 3,
            _ if b >= 3 => 4,
            _ if a == 1 || c & 4 != 0 => 2 | (500 << 8),
            _ => 2 | ((if b == 1 { 2500 } else { 9000 }) << 8),
        },
        // Stop and pair timers are monotonic. Old observations may not
        // corroborate a fresh connection after an ACC cycle or clock reset.
        136 if matches!(a, 1..=3) => {
            let max = match a {
                1 => 90_000_000_000,
                2 => 10_000_000_000,
                _ => 5_000_000_000,
            };
            i32::from((0..=max).contains(&x.saturating_sub(y)))
        }
        // At most three built-in repairs. Report one skipped repeat per attempt.
        130 if (0..=3).contains(&a) => {
            if a >= 3 || a > 0 && (0..60_000).contains(&x.saturating_sub(y)) {
                i32::from(b == 0)
            } else {
                2
            }
        }
        // Re-enter only a still-owned pending role. External transport resumes
        // PP directly. DiPO stock hotspot setup has nothing to do on READY.
        131 if matches!(a, 2..=4) => match b {
            3 => 0,
            0 => 1,
            1 if a == 4 => 2,
            1 => 3,
            _ => 0,
        },
        132 => match a {
            0 => 25,
            1 => 75,
            _ => -1,
        },
        133 if (1..8).contains(&a) => 75,

        _ => -1,
    }
}

// Do not consume another profile's first-pair allowance. A clock
// reversal or expiry retires the old marker even on a mismatching read.
pub(super) fn fresh(proof: i32, user: i32, stored: i32, now: i64, paired: i64) -> i32 {
    if proof & 3 != 1 { return 0; }
    if decide(136,1,0,0,0,now,paired) != 1 { return 2; }
    i32::from(proof == 5 && user >= 0 && user == stored)
}

// Pending AP request. A new caller on PP or DiPO supersedes the previous
// runnable. Repeated iAP hints keep one bounded offer on the worker.
// A failed Handler post releases only that claim, not its first deadline.
fn pending(role: i32, event: i32, current: bool, state: &mut [i32], now: i64) -> Option<i64> {
    let [armed, posted, hi, lo, serial] = state else { return None };
    if !(2..=4).contains(&role) {
        return None;
    }
    let until = (i64::from(*hi) << 32) | i64::from(*lo as u32);
    let live = *armed == 1 && current && (0..=until).contains(&now);
    let advance = |v: &mut i32| *v = v.wrapping_add(1).max(1);
    match event {
        1 if current && now >= 0 => {
            if !live {
                let next = now.saturating_add(10_000);
                *hi = (next >> 32) as i32;
                *lo = next as i32;
            }
            if !live || role != 3 {
                advance(serial);
                *posted = 0;
            }
            *armed = 1;
        }
        2 if live => {
            if *posted != 0 { return Some(0); }
            *posted = 1;
            advance(serial);
        }
        3 if live && *posted == 1 => *posted = 0,
        4 if current && *armed == 1 && role == 3 => *posted = 1,
        5 if *armed == 1 => *posted = 0,
        _ => {
            *armed = 0;
            *posted = 0;
            advance(serial);
            return Some(0);
        }
    }
    Some(1)
}

// The owner and its Handler/BlockingQueue stay on the Java side. Only a
// still posted claim can dispatch. A temporary outage releases it without
// renewing the deadline; an accepted offer consumes the claim permanently.
fn delivery(role: i32, event: i32, current: bool, slot: &mut [i32], now: i64, observation: i64) -> Option<i64> {
    if pending(role, 3, current, slot, now)? != 1 {
        return Some(0);
    }
    let input = i32::try_from(observation).ok()?;
    let effect = match event {
        6 if role == 2 || role == 4 => match decide(131, role, input, 0, 0, 0, 0) {
            0 => return Some(0), // wait for the next transport notification
            2 => 0,              // DiPO on an external AP needs no stock start
            kind => kind,
        },
        7 if role == 3 && matches!(input, 0 | 1) => return pending(role, 4, true, slot, 0),
        7 => return Some(0),
        8 if role == 3 && (0..8).contains(&input) => {
            let delay = if input == 0 { 0 } else { decide(133, input, 0, 0, 0, 0, 0) };
            pending(role, 4, true, slot, 0)?;
            return Some(i64::from((delay << 8) | input.saturating_add(1)));
        }
        _ => 0, // successful offer (-1) or exhausted budget
    };
    pending(role, 0, current, slot, now)?;
    Some(i64::from(effect))
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn delayed_dispatch_and_retry_are_bound_to_the_first_request() {
        for (role, route, effect) in [(2,0,1),(2,1,3),(4,0,1),(4,1,0)] {
            let mut s = [0;5];
            pending(role,1,true,&mut s,200);
            pending(role,2,true,&mut s,500);
            assert_eq!(delivery(role,6,true,&mut s,600,3),Some(0));
            assert_eq!(pending(role,2,true,&mut s,610),Some(1));
            assert_eq!(delivery(role,6,true,&mut s,10200,route),Some(effect));
            assert_eq!(pending(role,2,true,&mut s,10200),Some(0));
        }
        for stop in [-1,8] {
            let mut s = [0;5];
            pending(3,1,true,&mut s,10);
            pending(3,2,true,&mut s,20);
            for attempt in 0..8 {
                let wait = if attempt == 0 { 0 } else { 75 };
                assert_eq!(delivery(3,8,true,&mut s,300,attempt),Some((wait << 8) | (attempt+1)));
                assert_eq!(delivery(3,7,true,&mut s,400,1),Some(1));
            }
            let mut before = s;
            assert_eq!(delivery(3,8,true,&mut s,500,stop),Some(0));
            assert_eq!(pending(3,2,true,&mut s,500),Some(0));
            assert_eq!(delivery(3,7,true,&mut before,10011,1),Some(0));
            assert_eq!(pending(3,2,true,&mut before,10011),Some(0));
        }
    }
    #[test]
    fn a_profile_is_local_and_body_flags_reserve_the_two_protocol_bits() {
        let mut saved = [0;3];
        assert_eq!(profile(1,3,&mut saved,7),Some(3));
        assert_eq!(profile(0,0,&mut saved,(1<<36)|7),Some(0));
        assert_eq!(profile(1,0,&mut saved,0),Some(0));
        assert_eq!(profile(0,1,&mut saved,7),Some(3));
        assert_eq!(profile(0,1,&mut [0;3],7),Some(1));
        for mask in 0..64 {
            let mut row=[0;10];
            row[5]=mask;
            assert_eq!(negotiation(&mut row, -1, -1),Some(0));
            assert_eq!(row[5],(mask&7)|((mask&56)<<2));
        }
    }
    #[test]
    fn handler_refusal_does_not_renew_the_deadline() {
        for role in 2..=4 {
            let mut s=[0;5];
            assert_eq!(pending(role,1,true,&mut s,10_000),Some(1));
            assert_eq!(pending(role,2,true,&mut s,10_100),Some(1));
            let first=s[4];
            assert_eq!(pending(role,5,true,&mut s,0),Some(1));
            assert_eq!(pending(role,2,true,&mut s,19_999),Some(1));
            assert_ne!(first,s[4]);
            assert_eq!(pending(role,3,true,&mut s,20_001),Some(0));
            assert_eq!(s[0],0);
            assert_eq!(pending(role,4,true,&mut s,0),Some(0));
        }
    }
    #[test]
    fn stale_owner_stops_both_subscriptions_and_success_checks_for_actual_title() {
        assert_eq!(decide(134, 3, 3, 0, 1, 0, 0), 3 | (500 << 8));
        assert_eq!(decide(134, 3, 3, 1, 1, 0, 0), 2 | (500 << 8));
        assert_eq!(decide(135, 1, 1, 2, 0, 0, 0), 5);
        assert_eq!(decide(135, 2, 2, 3, 0, 0, 0), 3 | (12000 << 8));
        assert_eq!(decide(135, 2, 3, 1, 0, 0, 0), 4);
        assert_eq!(decide(136, 3, 0, 0, 0, 5_000_000_000, 0), 1);
        assert_eq!(decide(136, 3, 0, 0, 0, 5_000_000_001, 0), 0);
    }
    #[test]
    fn new_notifications_do_not_extend_the_original_slot() {
        for role in 2..=4 {
            let mut s = [0; 5];
            assert_eq!(pending(role, 1, true, &mut s, 10), Some(1));
            assert_eq!(pending(role, 1, true, &mut s, 2_000), Some(1));
            assert_eq!(pending(role, 2, true, &mut s, 10_010), Some(1));
            assert_eq!(pending(role, 2, true, &mut s, 10_010), Some(0));
            assert_eq!(pending(role, 3, true, &mut s, 10_011), Some(0));
            assert_eq!(pending(role, 1, true, &mut s, 10_012), Some(1));
            assert_eq!(pending(role, 3, false, &mut s, 10_013), Some(0));
            assert_eq!(pending(role, 2, true, &mut s, 10_014), Some(0));
        }
    }
    #[test]
    fn builtin_repair_has_one_skip_per_attempt_and_hard_cap() {
        assert_eq!(decide(130, 1, 0, 0, 0, 60_001, 2), 1);
        assert_eq!(decide(130, 1, 1, 0, 0, 60_001, 2), 0);
        assert_eq!(decide(130, 1, 1, 0, 0, 60_002, 2), 2);
        assert_eq!(decide(130, 3, 0, 0, 0, 99_999, 2), 1);
        assert_eq!(decide(133, 7, 0, 0, 0, 0, 0), 75);
        assert_eq!(decide(133, 8, 0, 0, 0, 0, 0), -1);
    }
}

#[cfg(test)]
#[test]
fn stock_trace_keeps_the_first_decisive_read() {
    for (action, flags, screen, bt, tmu, expected) in [
        (0, 0, 1, -1, 1, 0),
        (1, 0x20, 1, -1, 1, 0),
        (1, 0x80, 1, -1, 1, 3),
        (1, 0, 1, -1, 0, 1),
        (1, 0, 2, 0, 0, 2),
        (1, 0, 2, -1, 0, 9),
        (1, 0, 1, -1, -1, 9),
    ] {
        let mut row = [5, 0, 0, 0, 1, 1, screen, 0, bt, 0, 0, 0, 0];
        assert_eq!(update(61, action, flags, tmu, &mut row, 0, 0), Some(0));
        assert_eq!(row[1], action);
        assert_eq!(row[2], i32::from(flags == 0x80));
        assert_eq!(row[3], i32::from(flags == 0x20));
        assert_eq!(row[11..], [tmu, expected]);
    }
    assert_eq!(update(61, 1, 0, 0, &mut [0; 12], 0, 0), None);
}
