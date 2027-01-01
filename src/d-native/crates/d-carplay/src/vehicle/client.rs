// SPDX-License-Identifier: GPL-3.0-or-later
//! CP side of DCL1. No reference, Binder object, socket or peer identifier
//! leaves the VM. The server remains the final authority for every action.
use super::{DRIVER, DRIVER_TEMP, DRIVER_ZONE, PASSENGER, PASSENGER_ZONE, PASS_TEMP, SYNC};
use d_climate_wire::{
    dcc4::{reply_status, ANSWERED, WHY_REQUEST},
    dcl1,
};

const SNAPSHOT_MS: i64 = 1000;
const REQUEST_MS: i64 = d_climate_wire::MAX_REQUEST_MS as i64;
const CONNECTED: i32 = 4;
const FRESH: i32 = 8;
const LAYOUT: i32 = 16;

// Low bits are diagnostic only. A known capability does not make an old
// snapshot usable for writes. A parked service has no control permission.
fn snapshot(flags: i32, caps: i32, layout: i32, now: i64, received: i64) -> i32 {
    if flags & 3 != 3 {
        return 1;
    }
    if caps < 0 {
        return 2;
    }
    if flags & 4 != 0 {
        return 3;
    }
    3 | CONNECTED
        | if (0..=SNAPSHOT_MS).contains(&now.saturating_sub(received)) {
            FRESH
        } else {
            0
        }
        | if caps == layout { LAYOUT } else { 0 }
}

fn iid_mode(iid: i64) -> i32 {
    match i32::try_from(iid) {
        Ok(DRIVER_TEMP | PASS_TEMP | DRIVER | DRIVER_ZONE | PASSENGER | PASSENGER_ZONE | SYNC) => 2,
        Ok(514..=571 | 1026..=1047) => 1,
        _ => 0,
    }
}

const OWNER: i32 = 1;
const SERVICE: i32 = 2;
const CONNECTION: i32 = 4;
const RUNNING: i32 = 8;
const ENABLED: i32 = 16;
const UNPARKED: i32 = 32;

fn admitted(flags: i32, before: i32, now_ticket: i32, now: i64, deadline: i64) -> bool {
    flags == OWNER | SERVICE | CONNECTION | RUNNING | ENABLED | UNPARKED
        && before == now_ticket
        && (1..=super::HOLD).contains(&deadline.saturating_sub(now))
}

// 0 is a reply, 1 a new snapshot, 2 an old event or PONG, 3 requires PONG.
// The unsigned sequence can wrap. Half a clock cycle is not fresh evidence.
fn unsolicited(kind: i32, have: i32, previous: i32, seq: i64) -> Option<i32> {
    let latest = i32::try_from(seq).ok()?;
    match u8::try_from(kind).ok()? {
        dcl1::EVT => Some(if have == 0 || latest.wrapping_sub(previous) > 0 {
            1
        } else {
            2
        }),
        dcl1::PING => Some(3),
        dcl1::PONG => Some(2),
        dcl1::REP => Some(0),
        _ => None,
    }
}

// Bit 8 publishes a snapshot. The low byte is the request result.
pub(crate) fn response(op: i32, why: i32, words: &[i32]) -> Option<i32> {
    if !(0..=255).contains(&why) {
        return None;
    }
    let publish = op == 0 || (why == ANSWERED && reply_status(words) == ANSWERED);
    let result = if why == ANSWERED && op != 0 && words.first() != Some(&1) {
        WHY_REQUEST
    } else {
        why
    };
    Some(result | if publish { 256 } else { 0 })
}

// The state belongs to one DCL1 worker, including across JVM service changes.
// A stopped worker can drain notifications in sleep but must open a new socket
// before pumping again. Deadlines are monotonic and never wrap on ARMv7.
use d_kitkat_rt::{record, words::Record};
record!(Pump {
    auth_at: i64,
    poll_at: i64,
    previous: i64,
    active: bool,
    bootstrap: bool,
    parked: bool,
    received: bool,
    sequence: i32,
    retry: i32,
    request: i32
});

const POLL_MS: i64 = SNAPSHOT_MS - REQUEST_MS;
const AUTH_MS: i64 = 1000;
const REOPEN: i32 = 0;
const AUTH: i32 = 1;
const POWER: i32 = 2;
const DRAIN_FIRST: i32 = 2;
const DRAIN: i32 = 3;
const IDLE: i32 = 4;
const READ: i32 = 5;
const WAIT: i32 = 6;
const ACK: i32 = 7;
const REARM: i32 = 8;
pub(crate) const EVENT: i32 = 9;
pub(crate) const NEXT_ID: i32 = 10;
pub(crate) const MATCH_ID: i32 = 11;

fn due(flags: i32, now: i64, poll_at: i64) -> i32 {
    if flags & 3 == 1 {
        1
    } else if now >= poll_at && flags & 5 != 0 {
        2
    } else {
        0
    }
}

fn backoff(last: i32) -> i32 {
    last.saturating_mul(2).clamp(100, 2000)
}

impl Pump {
    fn transition(&mut self, step: i32, a: i32, b: i32, now: i64) -> Option<i32> {
        if now < 0 {
            return None;
        }
        Some(match step {
            REOPEN => {
                self.poll_at = now.checked_add(POLL_MS)?;
                self.auth_at = now.checked_add(AUTH_MS)?;
                self.previous = now;
                self.bootstrap = a < 0;
                self.parked = false;
                self.active = false;
                self.received = false;
                1
            }
            AUTH => {
                if now < self.previous {
                    return None;
                }
                self.previous = now;
                let expired = now >= self.auth_at;
                if expired {
                    self.auth_at = now.checked_add(AUTH_MS)?;
                }
                i32::from(expired)
            }
            POWER if a == 0 => {
                if self.parked {
                    REOPEN
                } else {
                    IDLE
                }
            }
            POWER if a == 1 => {
                let step = if self.parked { DRAIN } else { DRAIN_FIRST };
                self.parked = true;
                step
            }
            IDLE if !self.parked && matches!(a, 0 | 1) => {
                let flags = a | (i32::from(self.active) << 1) | (i32::from(self.bootstrap) << 2);
                let next = due(flags, now, self.poll_at);
                self.active = a == 1;
                if next == 1 {
                    self.poll_at = now;
                }
                if next == 0 {
                    WAIT
                } else {
                    READ
                }
            }
            ACK if !self.parked => {
                self.bootstrap = false;
                self.poll_at = now.checked_add(POLL_MS)?;
                1
            }
            REARM => {
                let delay = if a == 1 || self.retry == 0 {
                    100
                } else {
                    self.retry
                };
                self.retry = if b == 1 { backoff(delay) } else { delay };
                delay
            }
            EVENT => {
                let action = unsolicited(a, i32::from(self.received), self.sequence, i64::from(b))?;
                if action == 1 {
                    self.received = true;
                    self.sequence = b;
                }
                action
            }
            NEXT_ID => {
                // Nonzero request IDs. Do not turn the JNI error value into an ID.
                self.request = if self.request == i32::MAX {
                    1
                } else {
                    self.request.checked_add(1)?
                };
                self.request
            }
            MATCH_ID => {
                i32::from(a == i32::from(dcl1::REP) && self.request > 0 && b == self.request)
            }
            _ => return None,
        })
    }
}

/// Watcher and command deadlines are independent of the Android scheduling clock.
pub(super) fn timing(words: &mut [i32]) -> Option<i32> {
    let plan: &mut [i32; 6] = words.try_into().ok()?;
    *plan = [
        d_climate_wire::MAX_INITIAL_MS, d_climate_wire::MAX_REQUEST_MS,
        20, // wake a blocked read on a live idle connection
        100, // poll when no state is due
        500, // passive drain while parked
        super::HOLD as i32,
    ];
    Some(1)
}

pub(crate) fn pump(step: i32, a: i32, b: i32, state: &mut [i32], now: i64) -> Option<i32> {
    let mut data = Pump::get(&mut state.iter())?;
    let result = data.transition(step, a, b, now)?;
    data.put(&mut state.iter_mut())?;
    Some(result)
}

pub(super) fn dispatch(
    op: i32,
    a: i32,
    b: i32,
    c: i32,
    data: &[i32],
    x: i64,
    y: i64,
) -> Option<i32> {
    Some(match op {
        86 => snapshot(a, b, c, x, y),
        87 => iid_mode(x),
        // Only an absolute, non-zone operation supersedes its queued predecessor.
        88 => i32::from((1..=32).contains(&a) && a == b && x == 0 && y == 0),
        89 => i32::from(admitted(a, b, c, x, y)),
        90 => x.saturating_sub(y).clamp(0, REQUEST_MS) as i32,
        91 => return unsolicited(a, b, c, x),
        92 => return response(a, b, data),
        // 1 read immediately on session activation, 2 due poll, 0 wait.
        93 => due(a, x, y),
        94 => POLL_MS as i32,
        95 => {
            if b == 1 {
                100
            } else {
                backoff(a)
            }
        }
        96 => i32::from(a == 3 && b == c),
        97 => {
            if a == 1 && b >= 0 {
                b
            } else {
                -1
            }
        }
        98 => {
            if a != 1 {
                0
            } else {
                b.clamp(1, 3)
            }
        }
        _ => return None,
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn worker_requires_a_new_connection_after_park_and_never_reuses_an_event() {
        let mut p = [0; 14];
        let mut phase = |mode, a, b, at| pump(mode, a, b, &mut p, at);
        assert_eq!(phase(REOPEN, -1, 0, 10), Some(1));
        assert_eq!(phase(AUTH, 0, 0, 9), None);
        assert_eq!(phase(AUTH, 0, 0, 1009), Some(0));
        assert_eq!(phase(AUTH, 0, 0, 1010), Some(1));
        assert_eq!(phase(AUTH, 0, 0, 1010), Some(0));
        assert_eq!(phase(REOPEN, -1, 0, 10), Some(1));
        assert_eq!(phase(IDLE, 0, 0, 409), Some(WAIT));
        assert_eq!(phase(IDLE, 0, 0, 410), Some(READ));
        assert_eq!(phase(ACK, 0, 0, 415), Some(1));
        assert_eq!(phase(IDLE, 0, 0, 900), Some(WAIT));
        assert_eq!(phase(IDLE, 1, 0, 901), Some(READ));
        assert_eq!(phase(IDLE, 1, 0, 902), Some(READ)); // read not yet acknowledged
        assert_eq!(phase(ACK, 0, 0, 903), Some(1));
        assert_eq!(phase(IDLE, 1, 0, 1302), Some(WAIT));
        assert_eq!(phase(IDLE, 1, 0, 1303), Some(READ));
        let event = i32::from(dcl1::EVT);
        assert_eq!(phase(EVENT, event, 78, 1400), Some(1));
        assert_eq!(phase(EVENT, event, 78, 1401), Some(2));
        assert_eq!(phase(POWER, 1, 0, 1402), Some(DRAIN_FIRST));
        assert_eq!(phase(POWER, 1, 0, 1403), Some(DRAIN));
        assert_eq!(phase(POWER, 0, 0, 1404), Some(REOPEN));
        assert_eq!(phase(IDLE, 1, 0, 1405), None);
        assert_eq!(phase(REOPEN, 0, 0, 1500), Some(1));
        assert_eq!(phase(EVENT, event, 78, 1501), Some(1));
        assert_eq!(phase(NEXT_ID, 0, 0, 1502), Some(1));
        assert_eq!(phase(MATCH_ID, i32::from(dcl1::REP), 1, 1502), Some(1));
        assert_eq!(phase(NEXT_ID, 0, 0, 1503), Some(2));
        assert_eq!(phase(MATCH_ID, i32::from(dcl1::REP), 1, 1503), Some(0));
        for delay in [100, 200, 400, 800, 1600, 2000, 2000] {
            assert_eq!(phase(REARM, 0, 1, 1504), Some(delay));
        }
        assert_eq!(phase(REARM, 1, 0, 1505), Some(100));
        assert_eq!(phase(REARM, 0, 1, 1505), Some(100));
        assert_eq!(phase(REOPEN, 0, 0, i64::MAX), None);
        assert_eq!(pump(REOPEN, 0, 0, &mut [0; 12], 10), None);
    }
    #[test]
    fn climate_budget_is_shared_with_aa_and_is_bounded_by_the_wire() {
        let mut plan = [0; 6];
        assert_eq!(timing(&mut plan), Some(1));
        assert_eq!(plan, [350, 600, 20, 100, 500, 2500]);
        assert_eq!(timing(&mut [0; 7]), None);
        for (request, actual) in [(-1,600), (0,600), (1,1), (350,350), (600,600), (601,600), (i32::MAX,600)] {
            assert_eq!(d_climate_wire::request_budget(request), actual);
        }
    }

    #[test]
    fn connection_does_not_extend_a_write_lease() {
        assert_eq!(snapshot(3, 9, 9, 1000, 0), 31);
        assert_eq!(snapshot(3, 9, 9, 1001, 0), 23);
        assert_eq!(snapshot(3, 9, 8, 90, 91), 7);
        assert_eq!(snapshot(3, -1, -1, 90, 90), 2);
        assert_eq!(snapshot(7, 9, 9, 90, 90), 3);
        for mask in 0..128 {
            assert_eq!(admitted(mask, 7, 7, 1, 2), mask == 63);
            assert!(!admitted(mask, 7, 8, 1, 2));
            assert!(!admitted(mask, 7, 7, 2, 2));
            assert!(!admitted(mask, 7, 7, 0, 2501));
        }
    }
    #[test]
    fn only_climate_iids_and_same_unzoned_commands_match() {
        assert_eq!((0..=1100).filter(|i| iid_mode(*i) != 0).count(), 80);
        assert_eq!((0..=1100).filter(|i| iid_mode(*i) == 2).count(), 7);
        assert_eq!(iid_mode((1i64 << 32) + 520), 0);
        for zone in [0, 1, 519, 533] {
            assert_eq!(
                dispatch(88, 12, 12, 0, &[], zone, 0),
                Some(i32::from(zone == 0))
            );
            assert_eq!(dispatch(88, 12, 11, 0, &[], 0, zone), Some(0));
        }
    }
    #[test]
    fn sequence_order_and_cadence() {
        let event = i32::from(dcl1::EVT);
        assert_eq!(
            unsolicited(event, 1, i32::MAX, i64::from(i32::MIN)),
            Some(1)
        );
        assert_eq!(unsolicited(event, 1, 12, 11), Some(2));
        assert_eq!(unsolicited(event, 1, 12, 12), Some(2));
        assert_eq!(unsolicited(event, 0, 12, 12), Some(1));
        assert_eq!(dispatch(93, 1, 0, 0, &[], 1, 300), Some(1));
        assert_eq!(dispatch(93, 3, 0, 0, &[], 1, 300), Some(0));
        assert_eq!(dispatch(93, 4, 0, 0, &[], 300, 300), Some(2));
        assert_eq!(dispatch(90, 0, 0, 0, &[], i64::MAX, -1), Some(600));
        assert_eq!(dispatch(90, 0, 0, 0, &[], 8, 8), Some(0));
    }
}
