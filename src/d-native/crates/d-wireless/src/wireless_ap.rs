// SPDX-License-Identifier: GPL-3.0-or-later
//! AP policy. Android retains object references, the lease and all credentials.

#[derive(Clone, Copy, PartialEq, Eq)]
#[repr(i32)]
enum Route {
    Stock = 0,
    Ready = 1,
    Pending = 2,
    Unavailable = 3,
}

impl Route {
    fn classify(status: i32, announced: bool, live: bool, used: bool) -> Self {
        match status {
            0 if live => Self::Ready,
            0 | 6 | 8 if announced => Self::Pending,
            1 => Self::Stock,
            2 if used => Self::Pending,
            _ if used => Self::Unavailable,
            _ => Self::Stock,
        }
    }
}

// The consumer may retire an observed lease after a power-cycle check,
// or receive a synchronous listener callback. Compute the four routes from
// this one hint and let it select by final identity and history bits.
pub(super) fn routes(status: i32, announced: bool, current: bool) -> [i32; 4] {
    let first = Route::classify(status, announced, false, false) as i32;
    let prior = Route::classify(status, announced, false, true) as i32;
    if current {
        [first, prior, Route::Ready as i32, Route::Ready as i32]
    } else {
        [first, prior, first, prior]
    }
}

#[repr(i32)]
enum Wake {
    Wait = 0,
    Drop = 1,
    Dispatch = 2,
}

fn wake(bound: bool, pending: bool, posted: bool, now: i64, deadline: i64) -> Wake {
    if !pending {
        Wake::Wait
    } else if !bound || now > deadline {
        Wake::Drop
    } else if posted {
        Wake::Wait
    } else {
        Wake::Dispatch
    }
}

// Discovery is a hint. Even a renewal with the same transport requires a provider reply.
fn reuse(epoch: bool, generation: bool, expiry: bool, fresh: bool) -> bool {
    epoch && generation && expiry && fresh
}

// Keep one reservation per live RFCOMM connection. Status 2 is terminal
// whether produced by a reply, a completed write or a claimed disconnect.
// The high byte is the new state, low byte is the operation or delay.
fn version(phase: i32, state: i32, bound: bool, current: bool, start: i64, now: i64) -> i32 {
    if !bound || !current || now < start || !(0..2).contains(&state) {
        return 0;
    }
    let late = start >= 0 && now.saturating_sub(start) > 2_000;
    match (phase, state) {
        (0, 0) if !late => 0x100 | 100, // reserve one delayed retry
        (0, 0) => 0x102,              // expired first write
        (0, 1) | (1, 1) => 0x101,     // cleanup or check the pending reservation
        (2, 1) if !late => 0x101,      // invoke sendVersionRequestMessage
        (2 | 3, 1) => 0x202,           // claim rfcommDisconnect before the IPC
        _ => 0,
    }
}

use d_kitkat_rt::{record, words::Record};

record!(Poll {
    pending: bool,
    observed: i64,
    observed_generation: i64,
    hinted: i64,
    hinted_generation: i64,
    last_hint: i64,
});

// Per process and monitor. The pending flag is consumed after the worker
// wakes, including a notification that arrived just before it tried to wait.
pub(super) fn poll(event: i32, now: i64, data: &mut [i32], epoch: i64, generation: i64) -> Option<i64> {
    if data.len() != 11 { return None; }
    let mut p = Poll::get(&mut data.iter())?;
    let requested = p.hinted == epoch && p.hinted_generation == generation;
    match event {
        0 => return Some(if p.pending { 0 } else { 1000 }),
        1 => p.pending = false,
        2 if epoch > 0 && generation > 0 => {
            let sampled = p.observed == epoch && p.observed_generation == generation;
            let last = if p.hinted == 0 { -1 } else { p.last_hint };
            if decide(34, i32::from(sampled), i32::from(requested), i32::from(p.pending), 0, now, last) != 1 {
                return Some(0);
            }
            p.hinted = epoch;
            p.hinted_generation = generation;
            p.last_hint = now;
            p.pending = true;
        }
        3 if epoch > 0 && generation > 0 => {
            p.observed = epoch;
            p.observed_generation = generation;
            if requested { p.pending = false; }
        }
        _ => return None,
    }
    p.put(&mut data.iter_mut())?;
    Some(1)
}

pub(super) fn report(op: i32, a: i32, b: i32, c: i32, d: i32) -> i32 {
    match op {
        903 if (-1..=10).contains(&a) && b & !15 == 0 && c & !31 == 0 && (0..=3).contains(&d) => {
            let previous = super::ap_lease::decide(559,b,0,0,0,0,0);
            let state = publish(a,previous,c);
            let notify = state & 4 != 0 || state & 3 != d;
            state | (i32::from(notify) << 3)
        }
        // The first pending hint defers the request, but a later revocation
        // must prevent an old external Wi-Fi object from being used.
        904 if d == 1 && (0..=3).contains(&a) && (0..=3).contains(&c) => {
            if a == 2 { 2 } else { i32::from(c == 3 || (c == 2 && b != 0)) }
        }
        904 if d == 0 && (0..=3).contains(&a) => i32::from(a == 3 || (a == 2 && b != 0)),
        // READY without a live lease is never a dispatchable transport.
        906 if d == 0 => match b {
            0 => i32::from(matches!(a,0|1)),
            1 if a == 0 || a == 1 && c == 1 => a,
            1 => Route::Unavailable as i32,
            2 => i32::from(a == 0),
            _ => -1,
        },
        905 if a == 0 && b == 0 && c == 0 && d == 0 => 750 << 16 | 600,
        _ => -1,
    }
}

// Publish a route only after the reply has been compared with a fresh hint
// and both power cycles. The low bits are the state and bit 2 is a new link.
fn publish(status: i32, previous: i32, flags: i32) -> i32 {
    let current = flags & 1 != 0;
    let live = current && flags & 2 != 0 && flags & 4 != 0;
    let route = if current {
        Route::classify(status, flags & 8 != 0, live, flags & 16 != 0)
    } else {
        Route::Unavailable
    };
    let changed = if previous == 0 { route == Route::Ready }
        else { route != Route::Ready || previous != 1 };
    route as i32 | (i32::from(changed) << 2)
}

// A write receipt belongs to the last SPP attempt, not to the enclosing
// Java call. 0 = no SPP callback, 1 = started, 2 = rejected, 3 = acknowledged,
// 4 = committed after SPP, 5 = committed on the direct stock path.
// Only a request (4) can own one nested response (3). Never send a peer
// address to this policy or propagate a response to an unrelated caller.
pub(super) fn send(event: i32, state: i32, tag: i32, arg: i32) -> i32 {
    const SENT: i32 = 1;
    const PREPARE: i32 = 2;
    const VERSION: i32 = 4;
    const NO_RESULT: i32 = 8;
    const FAILED: i32 = 16;
    const PARENT: i32 = 32;
    match (event,state,tag,arg) {
        (0,4,3,1) => 1,
        (0,_,_,_) => 0,
        (1,0..=5,_,0) => 1,
        (2,1,_,0) => 2,
        (2,1,_,1) => 3,
        (2,0 | 2..=5,_,0 | 1) => state,
        (3,3,_,0) => 4,
        (3,0,_,0) => 5,
        (3,1..=5,_,0) => state,
        (4,1,1,_) => NO_RESULT,
        (4,2,1,_) => FAILED,
        (4,4 | 5,1,_) => SENT | VERSION,
        (4,4 | 5,3,1) => SENT | PARENT | if state==4 {PREPARE} else {0},
        (4,4 | 5,1..=4,_) => SENT,
        (4,_,_,_) => 0,
        // Explicit incoming start: same selected connection, or exactly one
        // verified peer if the vehicle has not selected a phone yet.
        (5,3,_,_) => 1,
        (5,5,_,1) => 1,
        (6,15,0,0) => 1,
        _ => -1,
    }
}

pub(crate) fn decide(op: i32, a: i32, b: i32, c: i32, d: i32, x: i64, y: i64) -> i32 {
    let valid_c = match op { 858 => (0..=3).contains(&c), _ => matches!(c, 0 | 1) };
    if !valid_c || !matches!(d, 0 | 1) {
        return -1;
    }
    match op {
        // Provider status (-1 unknown), valid announcement, locally valid lease, previously external.
        30 if (-1..=10).contains(&a)
            && matches!(b, 0 | 1)
            && (b == 0 || matches!(a, 0 | 6 | 8))
            && (c == 0 || (a == 0 && b == 1))
            && x == 0
            && y == 0 =>
        {
            Route::classify(a, b != 0, c != 0, d != 0) as i32
        }
        31 if matches!(a, 0 | 1) && matches!(b, 0 | 1) && x == 0 && y == 0 => {
            i32::from(reuse(a != 0, b != 0, c != 0, d != 0))
        }
        32 if matches!(a, 0 | 1) && matches!(b, 0 | 1) && d == 0 && x >= 0 && y >= 0 => {
            wake(a != 0, b != 0, c != 0, x, y) as i32
        }
        // Transition effects: bit 0 invalidates old transport objects, bit 1 wakes requests.
        33 if (0..=3).contains(&a) && (0..=3).contains(&b) && x == 0 && y == 0 => {
            let lost = c != 0 && d != 0;
            let resume = (a != b || d != 0) && matches!(b, 0 | 1);
            i32::from(lost) | (i32::from(resume) << 1)
        }
        // One early poll per newly announced provider generation. A changing
        // property cannot force an unbounded stream of credential requests.
        34 if matches!(a, 0 | 1) && matches!(b, 0 | 1) && d == 0 && x >= 0 && y >= -1 => {
            i32::from(a == 0 && b == 0 && c == 0 && (y == -1 || x.saturating_sub(y) >= 200))
        }
        // PhoneProjection AP ready, after validating the captured wait and
        // checking SPP. Leave the other branch to the stock retry handler.
        35 if matches!(b, 0 | 1) && c == 0 && d == 0 && x == 0 && y == 0 => {
            i32::from(b == 0 && !matches!(a, 2 | 3))
        }
        // Idempotent attach, replace within role, or retire a different
        // role's extra state. A receiver never adopts another app's wake.
        898 if (1..=4).contains(&a) && (0..=4).contains(&b) && x == 0 && y == 0 => {
            if a == b && c == 1 && d == 1 { 1 }
            else if a != b && d == 1 { 3 }
            else { 2 }
        }
        // Reserve only missing PP receivers. Replacing a service supersedes
        // even a registration in progress (bit 3 retires the previous set).
        899 if (0..8).contains(&a) && matches!(b,0 | 1) && x == 0 && y == 0 => {
            if d != 0 { 0 } else if b == 0 { 15 } else if c != 0 { 0 } else { 7 ^ a }
        }
        // Role: 1 GPM, 2 PP, 3 iAP, 4 DiPO. The caller performs only
        // the indicated effect. A stock branch is distinct from waiting
        // for a still unconfirmed external route.
        // 0 stock, 1 consume, 2 wait, 3 serialize Wi-Fi, 4 check builtin.
        857 => match (a, b, c) {
            (3, 0, _) | (3, _, 1) => 3,
            (4, 1, _) | (4, _, 1) => 1,
            (4, 0, _) => 4,
            (2..=4, 1..=3, _) => 2,
            _ => 0,
        },
        // Re-sample after installing the pending request. A DiPO that
        // already sees READY needs no second hotspot setup.
        858 => match (a,b,c,d) {
            (4, _, 1, _) | (4, _, _, 1) => 1,
            (2, 1, _, _) | (_, _, 0 | 1, _) | (_, _, _, 1) => 2,
            _ => 0,
        },
        859 => match (a,b,c) {
            (1,1,_) => 2,
            (1,2,1) | (1,3,_) => 0,
            _ => -1,
        },
        // Recheck both sides of a stale-selection exception; unknown is
        // never affirmative proof that the peer is idle.
        860 => i32::from(match c {
            1 => a == 0 && b == 0,
            _ => a == 1 || b > 0,
        }),
        // A GPM connection can be made during getGPMConnectedMode itself.
        861 => i32::from(a == 0 && matches!(b,0|1) && c == 0 && matches!(x,0|1)),
        // Read back the exact IE and mode before a restart. An available
        // earlier snapshot cannot authorize disabling the AP.
        863 => i32::from(a == 2 && b == 2 && c == 1 && d == 1 && x == 0 && y == 1),
        37 => version(a,b,c!=0,d!=0,x,y),
        38 if (-1..=10).contains(&a) && (0..=2).contains(&b) && (0..32).contains(&x) && y==0 => publish(a,b,x as i32),
        101 if (0..=3).contains(&a) && (-1..=10).contains(&b) && d == 0 && x == 0 && y == 0 => match (a,b,c) {
            (_,_,0) => 0,
            (1,_,_) => 3,
            (2,_,_) => 2,
            (3,_,_) => 4,
            (0,1,_) => 1,
            _ => 0,
        },
        // GPM supplies mode separately from connection status. A negative
        // service result is not a disconnect. Unknown never authorizes a
        // retry against an earlier selected phone.
        36 if c == 0 && d == 0 && x == 0 && y == 0 => match (a, b) {
            (0, 0) => 0,
            (1.., 0..=2) => 0,
            (1.., 3..) => 1,
            _ => -1,
        },
        _ => -1,
    }
}

mod builtin;
pub(super) use builtin::plan as builtin;

#[cfg(test)]
mod tests {
    #[test]
    fn wake_rechecks_transport_and_deferral_keeps_the_original_hint() {
        for route in -1..=4 {
            assert_eq!(super::report(906,route,1,0,0), if route == 0 { 0 } else { 3 });
            assert_eq!(super::report(906,route,1,1,0), if matches!(route,0|1) { route } else { 3 });
            for attempted in 0..=1 {
                assert_eq!(super::report(904,2,attempted,route,1),if (0..=3).contains(&route) { 2 } else { -1 });
                assert_eq!(super::report(904,0,attempted,route,1),super::report(904,route,attempted,0,0));
            }
        }
    }
    use super::{decide, poll, report, send};

    #[test]
    fn service_receivers_repair_only_missing_slots_and_never_revive_retired_owners() {
        for mask in 0..8 {
            for same in 0..=1 {
                for pending in 0..=1 {
                    let wanted = decide(899,mask,same,pending,0,0,0);
                    assert_eq!(decide(899,mask,same,pending,1,0,0),0);
                    if same == 0 {
                        assert_eq!(wanted,15);
                    } else if pending == 1 {
                        assert_eq!(wanted,0);
                    } else {
                        assert_eq!(wanted & mask,0);
                        assert_eq!(wanted | mask,7);
                    }
                }
            }
        }
        for before in 0..=4 {
            for next in 1..=4 {
                for same in 0..=1 {
                    assert_eq!(decide(898,next,before,same,0,0,0),2);
                    let action=decide(898,next,before,same,1,0,0);
                    assert_eq!(action == 1,same == 1 && before == next);
                    assert_eq!(action == 3,before != next);
                }
            }
        }
    }
    #[test]
    fn stock_pending_and_ready_are_role_specific() {
        for (role,expected) in [(2,[0,2,2,2]),(3,[3,2,2,2]),(4,[4,1,2,2])] {
            for (state,result) in expected.into_iter().enumerate() {
                assert_eq!(decide(857,role,state as i32,0,0,0,0), result);
                if role!=2 {
                    assert_eq!(decide(857,role,state as i32,1,0,0,0),if role==3 {3} else {1});
                }
            }
            assert_eq!(decide(858,role,2,0,0,0,0),2);
            assert_eq!(decide(858,role,2,1,0,0,0),if role==4 {1}else{2});
            assert_eq!(decide(858,role,2,2,0,0,0),0);
        }
        for gpm in -1..=2 {
            for cp in -1..=2 {
                assert_eq!(decide(860,gpm,cp,1,0,0,0),i32::from(gpm==0 && cp==0));
                assert_eq!(decide(860,gpm,cp,0,0,0,0),i32::from(gpm==1 || cp>0));
            }
        }
    }
    #[test]
    fn a_second_spp_attempt_cannot_inherit_or_forge_a_receipt() {
        for tag in 1..=4 {
            let tick=|ev,s,arg|send(ev,s,tag,arg);
            for state in 0..=5 {
                let open=tick(1,state,0);
                assert_eq!(open,1);
                assert_eq!(tick(4,open,1),if tag==1{8}else{0});
                assert_eq!(tick(4,tick(2,open,0),1),if tag==1{16}else{0});
                let ok=tick(2,open,1);
                assert_eq!(tick(4,ok,1),0);
                let done=tick(3,ok,0);
                assert_eq!(tick(4,done,1),match tag {1=>5,3=>35,_=>1});
                assert_eq!(tick(4,tick(3,0,0),1),match tag {1=>5,3=>33,_=>1});
            }
        }
        assert_eq!(send(4,4,3,0),1);
        for parent in 0..=4 {
            for child in 1..=4 {
                assert_eq!(send(0,parent,child,1)==1,parent==4&&child==3);
                assert_eq!(send(0,parent,child,0),0);
            }
        }
        for state in 0..8 {
            assert_eq!(send(5,state,0,0)==1,state==3);
            assert_eq!(send(5,state,0,1)==1,matches!(state,3|5));
        }
    }
    #[test]
    fn gpm_idle_requires_a_valid_pair() {
        for (mode, status, result) in [
            (0, 0, 0), (0, 1, -1), (-1, 0, -1), (1, -1, -1), (2, 2, 0), (1, 3, 1),
            (1, i32::MIN, -1), (2, i32::MAX, 1),
        ] {
            assert_eq!(decide(36, mode, status, 0, 0, 0, 0), result);
        }
        for (c, d, x, y) in [(1, 0, 0, 0), (0, 1, 0, 0), (0, 0, 1, 0), (0, 0, 0, -1)] {
            assert_eq!(decide(36, 0, 0, c, d, x, y), -1);
        }
    }

    #[test]
    fn ap_ready_keeps_stock_retry_priority() {
        for status in [i32::MIN, -1, 0, 1, 2, 3, 4, i32::MAX] {
            assert_eq!(decide(35, status, 1, 0, 0, 0, 0), 0);
            let free = i32::from(status != 2 && status != 3);
            assert_eq!(decide(35, status, 0, 0, 0, 0, 0), free);
        }
        for args in [[2, 0, 0], [0, 1, 0], [0, 0, 1], [-1, 0, 0]] {
            let [busy, c, d] = args;
            assert_eq!(decide(35, 0, busy, c, d, 0, 0), -1);
        }
        assert_eq!(decide(35, 0, 0, 0, 0, 1, 0), -1);
        assert_eq!(decide(35, 0, 0, 0, 0, 0, 1), -1);
    }

    #[test]
    fn pending_poll_cannot_cross_provider_or_power_generations() {
        let mut row = [0; 11];
        let ms = i64::from(u32::MAX);
        assert_eq!(poll(0,0,&mut row,0,0),Some(1000));
        assert_eq!(poll(2,ms,&mut row,ms,ms),Some(1));
        assert_eq!(poll(0,0,&mut row,0,0),Some(0));
        assert_eq!(poll(3,0,&mut row,ms,ms-1),Some(1));
        assert_eq!(poll(0,0,&mut row,0,0),Some(0));
        assert_eq!(poll(1,0,&mut row,0,0),Some(1));
        assert_eq!(poll(2,ms+199,&mut row,ms+1,ms),Some(0));
        assert_eq!(poll(2,ms+200,&mut row,ms+1,ms),Some(1));
        assert_eq!(poll(3,0,&mut row,ms+1,ms),Some(1));
        assert_eq!(poll(0,0,&mut row,0,0),Some(1000));
        assert_eq!(poll(2,ms+500,&mut row,ms+1,ms),Some(0));
        assert_eq!(poll(2,ms+500,&mut [0; 11],ms+1,ms),Some(1));
        assert_eq!(poll(2,ms,&mut row,ms,0),None);
    }

    #[test]
    fn lease_publication_is_bound_to_local_transport_and_current_power() {
        for old in 0..=3 {
            for previous in 0..16 {
                for flags in 0..32 {
                    for status in -1..=10 {
                        let prior = super::super::ap_lease::decide(559,previous,0,0,0,0,0);
                        let reference = decide(38,status,prior,0,0,i64::from(flags),0);
                        let result = report(903,status,previous,flags,old);
                        assert_eq!(result & 7,reference);
                        assert_eq!(result & 8 != 0,reference & 4 != 0 || reference & 3 != old);
                        if flags & 7 != 7 { assert_ne!(result & 3, 1); }
                    }
                }
            }
        }
    }

    #[test]
    fn poll_hints_are_bounded() {
        assert_eq!(decide(34, 0, 0, 0, 0, 0, -1), 1);
        assert_eq!(decide(34, 0, 0, 0, 0, 400, 200), 1);
        for (sampled, requested, queued, now, last) in [
            (1, 0, 0, 400, 200),
            (0, 1, 0, 400, 200),
            (0, 0, 1, 400, 200),
            (0, 0, 0, 399, 200),
            (0, 0, 0, 100, 200),
        ] {
            assert_eq!(decide(34, sampled, requested, queued, 0, now, last), 0);
        }
        assert_eq!(decide(34, 0, 0, 0, 0, -1, -1), -1);
        assert_eq!(decide(34, 0, 0, 0, 0, 1, -2), -1);
    }

    #[test]
    fn stock_and_provider_restart() {
        for used in [0, 1] {
            assert_eq!(decide(30, 1, 0, 0, used, 0, 0), 0);
            assert_eq!(decide(30, 0, 1, 1, used, 0, 0), 1);
            for state in [0, 6, 8] {
                assert_eq!(decide(30, state, 1, 0, used, 0, 0), 2);
            }
        }
        assert_eq!(decide(30, 2, 0, 0, 1, 0, 0), 2);
        for state in [-1, 0, 3, 4, 5, 6, 7, 8, 9, 10] {
            assert_eq!(decide(30, state, 0, 0, 1, 0, 0), 3);
            assert_eq!(decide(30, state, 0, 0, 0, 0, 0), 0);
        }
    }

    #[test]
    fn reuse_and_transition() {
        for bits in 0..16 {
            let action = decide(31, bits & 1, bits >> 1 & 1, bits >> 2 & 1, bits >> 3, 0, 0);
            assert_eq!(action, i32::from(bits == 15));
        }
        assert_eq!(decide(33, 1, 1, 1, 0, 0, 0), 0);
        assert_eq!(decide(33, 1, 1, 1, 1, 0, 0), 3);
        assert_eq!(decide(33, 1, 2, 1, 1, 0, 0), 1);
        assert_eq!(decide(33, 2, 0, 0, 0, 0, 0), 2);
        assert_eq!(decide(33, 3, 1, 0, 1, 0, 0), 2);
    }

    #[test]
    fn deadline_and_invalid_input() {
        assert_eq!(decide(32, 1, 1, 0, 0, 10_000, 10_000), 2);
        assert_eq!(decide(32, 1, 1, 0, 0, 10_001, 10_000), 1);
        assert_eq!(decide(32, 1, 1, 1, 0, 100, 1000), 0);
        assert_eq!(decide(32, 0, 1, 0, 0, 100, 1000), 1);
        assert_eq!(decide(32, 1, 0, 0, 0, 100, 1000), 0);
        assert_eq!(decide(32, 1, 1, 0, 0, -1, 1000), -1);
        assert_eq!(decide(30, 1, 1, 1, 1, 0, 0), -1);
        assert_eq!(decide(30, 0, 0, 1, 1, 0, 0), -1);
        assert_eq!(decide(31, 1, 1, 1, 2, 0, 0), -1);
        assert_eq!(decide(33, 4, 1, 1, 1, 0, 0), -1);
        assert_eq!(decide(39, 0, 0, 0, 0, 0, 0), -1);
    }
}
