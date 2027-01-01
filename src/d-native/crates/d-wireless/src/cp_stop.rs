// SPDX-License-Identifier: GPL-3.0-or-later
//! Bounded termination of a DiPO session. A requested end is never an
//! acknowledgment. Only the real finalized callback allows PP publication.
//! Calls run under the owner monitor. Android retains Binder and peer objects.
const WAIT: i32 = 1;
const BUSY: i32 = 2;
const FINISHED: i32 = 3;
const NOT_FOUND: i32 = 15;
const NOT_INITIALIZED: i32 = 17;
const LIMIT: i32 = 3;
pub(super) const DETACH_MS: i32 = 1_000;

// Token in the queue: operation in the low byte, relative delay above it.
// Install the terminal deadline before any optional retry.
fn job(index: i32, retries: bool) -> i64 {
    let (op, ms) = match (index, retries) {
        (0, _) => (13, 3000),
        (1, true) => (11, 500),
        (2, true) => (14, 1000),
        (3, true) => (11, 2000),
        _ => return 0,
    };
    op | (ms << 8)
}

// Receipt layout: count, phase, re-registration claimed. A new Java array
// gives a later request its own queue identity even within one generation.
// Avoid folding the entire handler into the ARMv7 JNI dispatcher.
#[inline(never)]
pub(super) fn step(
    event: i32,
    code: i32,
    proof: i32,
    row: &mut [i32],
    bind: i64,
    issued: i64,
) -> Option<i64> {
    let [count, phase, registered] = row else {
        return None;
    };
    if !(0..=LIMIT).contains(count)
        || !(0..=FINISHED).contains(phase)
        || !(0..=1).contains(registered)
    {
        return None;
    }
    let valid = proof == 7 && bind >= 0 && bind == issued;
    let can_retry = *phase == WAIT && *count < LIMIT;
    Some(match event {
        // First reply: NOT_FOUND permits a limited retry, NOT_INITIALIZED
        // permits a single stock STOP_DIPO call, other results retire.
        0 if valid && *phase == 0 && *count == 0 => match code {
            NOT_FOUND => {
                *phase = WAIT;
                *count = 1;
                1
            }
            NOT_INITIALIZED => {
                *phase = FINISHED;
                *count = 1;
                2
            }
            _ => 0,
        },
        1 if valid && can_retry => {
            *count = count.saturating_add(1);
            *phase = BUSY;
            1
        }
        2 if valid && *phase == BUSY => {
            *phase = if code == NOT_FOUND && *count < LIMIT {
                WAIT
            } else {
                FINISHED
            };
            if code == NOT_INITIALIZED {
                2
            } else {
                1
            }
        }
        3 if valid && *phase == WAIT && *registered == 0 => {
            *registered = 1;
            1
        }
        4 if code == 1 && can_retry && *registered == 1 => 1,
        5 => job(code, *phase == WAIT),
        6 => i64::from(valid),
        // Two reads bracket pre-session teardown. Do not let an old AA
        // rejection end an explicit, wired or newly selected CP session.
        // valid, USB, wired, explicit, pending, posted, busy, final, recent, AA.
        7 => i64::from(matches!((code, proof), (0, 513) | (1, 577))),
        8 => match code {
            0 => 1,
            NOT_INITIALIZED if proof == 1 => 2,
            _ => 0,
        },
        // Reserve one stop while the Android peer references are stable.
        // valid, USB, wired, final, current, explicit, busy, same stop,
        // active present, created, owns fallback.
        9 if proof & 15 == 1 && proof & 48 != 0 => {
            if proof & 64 != 0 {
                return Some(i64::from(proof & 128 != 0));
            }
            let release = proof & (32 | 256 | 512) == 32;
            2 | (i64::from(proof & 16 != 0) << 2)
                | (i64::from(release) << 3)
                | (i64::from(release && proof & 1024 != 0) << 4)
        }
        10 if code == 15 && proof & 12 != 0 => 40_000,
        10 if matches!(code, 8..=10) => i64::from(DETACH_MS),
        11 => i64::from(proof == 7),
        _ => 0,
    })
}

// On ARMv7 a 64-bit division can pull an unwinding runtime into the DSO.
// 1,000,000 = 64 * 15,625. After the shift divide in base 65,536:
// even the largest remainder followed by the low word fits in u32.
fn age_ms(ns: i64) -> i32 {
    let ticks = (ns.clamp(0, 99_999_999_999_999) as u64) >> 6;
    let hi = (ticks >> 16) as u32;
    let lo = ((hi % 15_625) << 16) | (ticks as u32 & 0xffff);
    (((hi / 15_625) << 16) | (lo / 15_625)) as i32
}

/// Build one cpstop row from the locked Android snapshot. Transmit only
/// bounded times. Epochs are full-width even after the low word rolls over.
pub(super) fn sample(
    op:i32, ret:i32, why:i32, io:&mut [i32], now:i64, serial:i64,
) -> Option<i64> {
    let row=<&mut [i32;14]>::try_from(io).ok()?;
    let [f,gh,gl,sh,sl,tries,ctl,event,ch,cl,ah,al,th,tl]=*row;
    if f & !511 != 0 { return None; }
    let pair=|hi:i32,lo:i32| (i64::from(hi)<<32) | i64::from(lo as u32);
    let age=|hi,lo,max| {
        let at=pair(hi,lo);
        if at <= 0 { -1 } else { age_ms(now.saturating_sub(at)).min(max) }
    };
    let seq=super::owner_log::scalar(663,99_999_999,0,serial);
    let started=f & 12 == 4;
    let live=started && f & 16 != 0 && (f & 1 == 0 || f & 32 != 0);
    let comp = match (f & 64 != 0, f & 384 != 0) {
        (true, true) => 9,
        (true, false) => 4,
        (false, true) => 5,
        _ => 0,
    };
    *row=[
        seq,op,pair(gh,gl).clamp(0,99_999_999) as i32,
        if f & 1 != 0 {pair(sh,sl).clamp(0,99_999_999) as i32}else{0},
        tries,ret,if f & 2 != 0 {ctl.clamp(0,15)}else{-1},event.clamp(0,3),
        if f & 2 != 0 {age(ch,cl,999_999)}else{-1},comp,i32::from(live),
        if started {age(ah,al,99_999_999)}else{-1},
        if f & 1 != 0 {age(th,tl,999_999)}else{-1},why,
    ];
    Some(i64::from(seq))
}

#[cfg(test)]
mod tests {
    #[test]
    fn split_millisecond_division_has_exact_boundaries() {
        for ms in (0i64..=100_000_000).step_by(1031).chain([1,65535,65536,999999,99999999]) {
            for delta in [-1,0,1,63,64,999999] {
                let ns = ms * 1_000_000 + delta;
                assert_eq!(super::age_ms(ns), (ns/1_000_000).clamp(0,99_999_999) as i32);
            }
        }
        assert_eq!(super::age_ms(i64::MAX),99_999_999);
        assert_eq!(super::age_ms(i64::MIN),0);
    }

    #[test]
    fn snapshot_age_liveness_and_wireless_end_are_independent() {
        let now=5_006_000_000;
        let mut row=[1|2|4|16|32|64|128,1,1,0,12,2,90,9,0,5_000_000,1,704032704,0,0];
        assert_eq!(super::sample(3,2,1,&mut row,now,99_999_999),Some(1));
        assert_eq!(row,[1,3,99_999_999,12,2,2,15,3,5001,9,1,7,-1,1]);
        let mut row=[0;14];
        assert_eq!(super::sample(6,-1,3,&mut row,now,30),Some(31));
        assert_eq!(row,[31,6,0,0,0,-1,-1,0,-1,0,0,-1,-1,3]);
    }

    use super::*;
    #[test]
    fn stop_stays_with_the_requested_peer() {
        let go = |event, value, proof| step(event, value, proof, &mut [0; 3], 0, 0);
        for f in 0..2048 {
            assert_eq!(go(7, 0, f), Some(i64::from(f == 513)));
            assert_eq!(go(7, 1, f), Some(i64::from(f == 577)));
            let stop = go(9, 0, f).unwrap();
            if f & 15 != 1 || f & 48 == 0 {
                assert_eq!(stop, 0);
            } else if f & 64 != 0 {
                assert_eq!(stop, i64::from(f & 128 != 0));
            } else {
                assert!(stop & 2 != 0);
                assert_eq!(stop & 8 != 0, f & 32 != 0 && f & 768 == 0);
                assert_eq!(stop & 4 != 0, f & 16 != 0);
                assert_eq!(stop & 16 != 0, stop & 8 != 0 && f & 1024 != 0);
            }
        }
        assert_eq!(go(8, 17, 1), Some(2));
        assert_eq!(go(8, 17, 3), Some(0));
        assert_eq!(go(10, 15, 8), Some(40_000));
        assert_eq!(go(10, 15, 2), Some(0));
        assert_eq!(go(10, 8, 0), Some(1000));
    }
    #[test]
    fn stale_or_foreign_service_cannot_spend_a_retry() {
        for proof in 0..16 {
            let mut a = [0; 3];
            assert_eq!(
                step(0, 15, proof, &mut a, 7, 7),
                Some(i64::from(proof == 7))
            );
            let old = a;
            assert_eq!(step(1, 0, 7, &mut a, 7, 8), Some(0));
            assert_eq!(old, a);
        }
        assert_eq!(step(0, 15, 7, &mut [0; 2], 1, 1), None);
    }
    #[test]
    fn single_reregister_and_two_retries_with_independent_deadline() {
        let mut a = [0; 3];
        let go = |n, c, row: &mut [i32; 3]| step(n, c, 7, row, 2, 2).unwrap();
        assert_eq!(go(0, 15, &mut a), 1);
        assert_eq!(go(5, 0, &mut a), 3000 * 256 + 13);
        assert_eq!(go(5, 1, &mut a), 500 * 256 + 11);
        assert_eq!(go(5, 2, &mut a), 1000 * 256 + 14);
        assert_eq!(go(5, 3, &mut a), 2000 * 256 + 11);
        for i in 0..2 {
            assert_eq!(go(1, 0, &mut a), 1);
            assert_eq!(go(1, 0, &mut a), 0);
            assert_eq!(go(2, 15, &mut a), 1);
            assert_eq!(go(3, 0, &mut a), i64::from(i == 0));
            assert_eq!(go(3, 0, &mut a), 0);
            assert_eq!(go(4, 1, &mut a), i64::from(i == 0));
        }
        assert_eq!(go(1, 0, &mut a), 0);
        assert_eq!(a, [3, FINISHED, 1]);
    }
    #[test]
    fn one_oem_call_only_after_17() {
        for code in -1..21 {
            let mut a = [0; 3];
            let result = step(0, code, 7, &mut a, 1, 1);
            assert_eq!(
                result,
                Some(match code {
                    15 => 1,
                    17 => 2,
                    _ => 0,
                })
            );
            assert_eq!(step(2, 17, 7, &mut a, 1, 1), Some(0));
            if code == 15 {
                assert_eq!(step(1, 0, 7, &mut a, 1, 1), Some(1));
                assert_eq!(step(2, 17, 7, &mut a, 1, 1), Some(2));
                assert_eq!(step(2, 17, 7, &mut a, 1, 1), Some(0));
                assert_eq!(step(5, 1, 7, &mut a, 1, 1), Some(0));
            }
        }
    }
}
