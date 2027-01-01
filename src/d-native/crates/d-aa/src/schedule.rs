// SPDX-License-Identifier: GPL-3.0-or-later
//! AA service 13 scheduling. The receiver's monitor protects all fields;
//! control::channel owns the queue and sessions, including the final write fence.
pub(super) const TURN: i32 = 1;
pub(super) const LOST: i32 = 2;
pub(super) const MESSAGE: i32 = 3;
pub(super) const TIMER: i32 = 4;
pub(super) const REPLAY: i32 = 5;
pub(crate) mod worker;
const WAIT: i32 = 10;
const EXPIRED: i32 = 4096;
const STALE_MS: i64 = 2500;
use super::control::{READ_MS, fresh_for_write};

// The display may keep a recent reading across a failed incremental LISTEN.
// It is never a substitute for the stricter write window. Wake just before
// a delayed retry would otherwise leave expired data visible.
fn reading(now:i64, sampled:i64, present:bool, failed:bool) -> i32 {
    let age=now.saturating_sub(sampled);
    if !present || sampled<0 || !(0..=STALE_MS).contains(&age) {
        return EXPIRED | READ_MS as i32;
    }
    if failed {
        READ_MS.min(STALE_MS.saturating_sub(age).saturating_add(1)) as i32
    } else { READ_MS as i32 }
}


fn stamp(high: i32, low: i32) -> i64 { (i64::from(high) << 32) | i64::from(low as u32) }

pub(super) fn plan(op: i32, v: &[i32], now: i64, wake: i64) -> Option<i32> {
    match (op, v) {
        (85, &[burst, lost, pending, declared, changed, was_front, front, dh, dl, lh, ll]) => {
            let deadline = stamp(dh, dl);
            let last = stamp(lh, ll);
            // The oldest unanswered command gets a turn after one queueful,
            // even if messages or drop counters never stop arriving.
            Some(if burst >= 16 && now >= wake {
                TURN
            } else if lost > 0 {
                LOST
            } else if pending > 0 {
                MESSAGE
            } else if deadline >= 0 && now >= deadline {
                TIMER
            } else if now >= wake || (changed == 1 && was_front == 1) || front != was_front {
                TURN
            } else if declared == 1 && (last < 0 || now.saturating_sub(last) >= 2000) {
                REPLAY
            } else {
                let until = if deadline >= 0 { wake.min(deadline) } else { wake };
                let delay = if until != i64::MAX {
                    until.saturating_sub(now).clamp(1, 1000) as i32
                } else if declared == 1 { 2000 } else { 0 };
                WAIT.saturating_add(delay)
            })
        }
        (86, &[destroyed, blocked, open, subscribed]) => Some(
            if destroyed != 0 { 0 } else if blocked == 1 { 4 } else if open == 0 { 1 }
            else if subscribed == 1 { 3 } else { 2 }
        ),
        (87, &[shown, vent, no_seed]) => Some((shown & 0x3ffff) | ((vent & 255) << 18)
                | (i32::from(shown & (1 << 21) != 0) << 26) | (i32::from(no_seed == 1) << 30)),
        (88, &[head, count, a, b, c, d]) if (0..=4).contains(&count) && (0..4).contains(&head) => {
            let mut mask = 0;
            for pair in [a,b,c,d].into_iter().cycle().skip(head as usize).take(count as usize) {
                if !(0..22).contains(&pair) { return None; }
                mask |= 1 << pair;
            }
            Some(mask)
        }
        (89, _) => controller(v, now, wake),
        (186, &[known,failed]) => Some(reading(now,wake,known==1,failed==1)),
        (187, &[front,version]) => Some(i32::from(front==1 && version==0)),
        (188, &[]) => Some(i32::from(fresh_for_write(now,wake))),
        // Keep the disabled sentinel negative. A Java comparison with
        // 0x7fffffff is indistinguishable from a porter resource operand.
        (189, &[listeners,requests,after_set]) if (0..=4).contains(&requests) =>
            Some(if requests>0 && after_set==1 {0}
                 else if requests==0 && listeners==0 && after_set!=0 {-2}
                 else {READ_MS as i32}),
        // A SET completion may come after a slow foreground probe. Do not
        // tell the phone about an expired sample while answering that SET.
        (190, &[failed,pending,pair]) if (0..22).contains(&pair) => Some(
            if reading(now,wake,true,false)&EXPIRED!=0 {2}
            else {i32::from(failed==0 && pending>=0 && pending & (1<<pair)==0)}
        ),
        // DCL1 observation key. Only a complete status-3 response carries
        // a numeric refusal code. A missing reason never signifies success.
        // Only one idle HFP listener may consume a short press.
        (160, &[action,flags,idle,listener]) => Some(match (action,flags,idle,listener) {
            (0,0,1,1|3) => 1,
            (1,0,1,3) if (0..500_000_000).contains(&now.saturating_sub(wake)) => 2,
            _=>0,
        }),
        (101, &[live, size, transport, status, reason]) => {
            let (why, detail) = match (live, size) {
                (1, 26) => return Some(1 << 16),
                (0, -1) => (if transport == 0 { 13 } else { transport }, 0),
                (0, 26) if status == 3 && (0..=15).contains(&reason) => (16, reason),
                (0, 26) => (16, 0),
                (0, _) => (15, 0),
                _ => return None,
            };
            Some((why << 8) | detail)
        }
        _ => None,
    }
}


// One background-controller turn. Java invalidates queued writes on loss of
// foreground before calling us. A return to the foreground makes the periodic
// reading due immediately unless the app has no listener or unenabled group.
const IDLE: i32 = 0;
const WORK_ONLY: i32 = 1;
const WORK: i32 = 2;
const READ_WORK: i32 = 3;
const HOLD: i32 = 4;
const NOTICE: i32 = 5;
const PERIODIC: i32 = 6;
const FOLLOW: i32 = 7;
const RETURNED: i32 = 8;

fn controller(v: &[i32], now: i64, due: i64) -> Option<i32> {
    let &[front, previous, listeners, requests, shown, enabled, notice, phase] = v else {
        return None;
    };
    if !matches!(front, 0 | 1)
        || !matches!(previous, 0 | 1)
        || !matches!(notice, 0 | 1)
        || !(0..=22).contains(&listeners)
        || !(0..=4).contains(&requests)
        || (front == 0 && requests != 0)
    {
        return None;
    }
    // Some receivers subscribe only after the first group update.
    let initial = front == 1 && (enabled < 0 || shown & !enabled != 0);
    if listeners == 0 && !initial {
        return Some(if requests == 0 { IDLE } else { WORK_ONLY });
    }
    let resumed = front == 1 && previous == 0;
    let sample = front == 1 && notice == 1;
    let action = if requests > 0 {
        if sample && phase == 0 { READ_WORK } else { WORK }
    } else if resumed || now >= due {
        if front == 1 && listeners > 0 { FOLLOW } else { PERIODIC }
    } else if sample {
        NOTICE
    } else {
        HOLD
    };
    Some(action | if resumed { RETURNED } else { 0 })
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn call_button_is_a_short_release_on_one_idle_listener() {
        let task=|a,b,c,d,x,y|plan(160,&[a,b,c,d],x,y).unwrap_or(-1);
        assert_eq!(task(0, 0, 1, 1, 0, 0), 1);
        assert_eq!(task(1, 0, 1, 3, 499_999_999, 0), 2);
        for dt in [-1, 500_000_000, i64::MAX] {
            assert_eq!(task(1, 0, 1, 3, dt, 0), 0);
        }
        for (flags, idle, identity) in [(0, 0, 3), (0, 1, 1), (32, 1, 3), (128, 1, 3)] {
            assert_eq!(task(1, flags, idle, identity, 10, 0), 0);
        }
    }
    #[test]
    fn messages_cannot_starve_reads_or_cross_timeouts() {
        let next = |burst, dropped, size, now, wake| plan(
            85, &[burst, dropped, size, 1, 0, 1, 1, 0, 3000, 0, 0], now, wake);
        assert_eq!(next(16, 1, 1, 3000, 3000), Some(TURN));
        assert_eq!(next(15, 1, 1, 3000, 3000), Some(LOST));
        assert_eq!(next(15, 0, 1, 3000, 3000), Some(MESSAGE));
        assert_eq!(next(15, 0, 0, 3000, 3000), Some(TIMER));
        assert_eq!(next(0, 0, 0, 2000, 3000), Some(REPLAY));
        assert_eq!(next(0, 0, 0, 100, 101), Some(WAIT + 1));
        assert_eq!(next(0, 0, 0, 100, 1300), Some(WAIT + 1000));
        assert_eq!(plan(85, &[0,0,0,0,0,0,0,-1,-1,-1,-1], 1, i64::MAX), Some(WAIT));
        assert_eq!(plan(88, &[3,2,2,3,4,5], 0, 0), Some(36));
        assert_eq!(plan(88, &[3,3,2,-1,4,5], 0, 0), None);
    }

    #[test]
    fn reading_requires_complete_reply_and_valid_reason() {
        let key = |row: &[i32]| plan(101, row, 0, 0);
        assert_eq!(key(&[1,26,0,0,10]), Some(65536));
        assert_eq!(key(&[0,-1,0,0,0]), Some(13 << 8));
        assert_eq!(key(&[0,-1,11,0,0]), Some(11 << 8));
        assert_eq!(key(&[0,25,0,3,2]), Some(15 << 8));
        assert_eq!(key(&[0,26,0,3,15]), Some((16 << 8) | 15));
        assert_eq!(key(&[0,26,0,3,16]), Some(16 << 8));
        assert_eq!(key(&[0,26,0,1,12]), Some(16 << 8));
    }

    #[test]
    fn controller_covers_subscription_and_write_boundaries() {
        // Reproduce the pre-migration branches independently, including
        // a pending write without listeners and a notice during readback.
        let mut checked = 0u32;
        for front in [false, true] {
            for prior in [false, true] {
                for n in [0, 1, 22] {
                    for queued in [0, 1, 4] {
                        if !front && queued > 0 { continue; }
                        for allowed in [-1, 0, 1, 3] {
                            for change in [false, true] {
                                for phase in [0, 1, 2] {
                                    for at in [99, 100, 101] {
                                        let mut expected = 0;
                                        let mut due = 100;
                                        if n == 0 && !(front && (allowed < 0 || 3 & !allowed != 0)) {
                                            if front && queued > 0 { expected = WORK_ONLY; }
                                        } else {
                                            if front && !prior {
                                                expected = RETURNED;
                                                due = at;
                                            }
                                            expected |= if front && queued > 0 {
                                                if change && phase == 0 { READ_WORK } else { WORK }
                                            } else if at >= due {
                                                if front && n > 0 { FOLLOW } else { PERIODIC }
                                            } else if change && front {
                                                NOTICE
                                            } else {
                                                HOLD
                                            };
                                        }
                                        let state = [i32::from(front), i32::from(prior), n, queued,
                                            3, allowed, i32::from(change), phase];
                                        assert_eq!(plan(89, &state, at, 100), Some(expected));
                                        checked = checked.saturating_add(1);
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        assert_eq!(checked, 1728);
        assert_eq!(plan(89, &[0,1,1,1,3,3,1,0], 100, 100), None);
        assert_eq!(plan(89, &[1,1,1,5,3,3,1,0], 100, 100), None);
    }
}

#[cfg(test)]
mod freshness {
    use super::*;
    #[test]
    fn writes_are_stricter_than_display_readback() {
        let at=1_i64<<36;
        for age in [-1,0,999,1000,1001,1501,2499,2500,2501] {
            let now=at+age;
            assert_eq!(fresh_for_write(now,at),(0..=1000).contains(&age));
            let key=reading(now,at,true,true);
            assert_eq!(key&EXPIRED==0,(0..=2500).contains(&age));
            if key&EXPIRED==0 {assert_eq!(i64::from(key&4095),(2501-age).min(1000));}
            assert_ne!(reading(now,at,false,true)&EXPIRED,0);
        }
        assert!(!fresh_for_write(0,-1));
        assert_eq!(plan(190,&[0,0,2],at+2500,at),Some(1));
        assert_eq!(plan(190,&[0,4,2],at+2500,at),Some(0));
        assert_eq!(plan(190,&[0,0,2],at+2501,at),Some(2));
        assert_eq!(plan(189,&[0,0,0],0,0),Some(1000));
        assert_eq!(plan(189,&[0,0,1],0,0),Some(-2));
        assert_eq!(plan(189,&[0,0,2],0,0),Some(-2));
        assert_eq!(plan(189,&[0,1,1],0,0),Some(0));
        assert_eq!(plan(189,&[0,1,0],0,0),Some(1000));
        assert_eq!(plan(189,&[1,0,1],0,0),Some(1000));
    }
}
