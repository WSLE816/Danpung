// SPDX-License-Identifier: GPL-3.0-or-later
//! PhoneProjection's listener is a per-process object. An uncertain add on a
//! live Binder must never be replayed. Binder, thread and profile comparisons
//! are local to DiPO. Rust sees only matching facts and monotonic generations.
const WAIT_LIMIT: i64 = 10;
const HAVE_MANAGER: i32 = 1;
const ATTEMPTED: i32 = 2;
const REGISTERED: i32 = 4;
const SAME: i32 = 8;
const REENTRANT: i32 = 16;
const BOUND: i32 = 32;

// Stop, claim, reuse, wait (milliseconds), or ask Android to resolve a swap.
fn next(flags: i32, state: i32, waits: i64) -> i32 {
    if !(0..=63).contains(&flags) || !(0..=3).contains(&state) || !(0..=WAIT_LIMIT).contains(&waits)
    {
        return 0;
    }
    if flags & SAME != 0
        && flags & HAVE_MANAGER != 0
        && (flags & (ATTEMPTED | REGISTERED) != 0 || state == 1)
    {
        return match state {
            2 if flags & REGISTERED != 0 => 2,
            1 if flags & REENTRANT == 0 && waits < WAIT_LIMIT => 200,
            _ => 0,
        };
    }
    if flags & (BOUND | SAME) == BOUND {
        3
    } else {
        1
    }
}

// The VM verifies types without invoking a getter. Match the ENTIRE
// table before selecting a reader: "dg" alone cannot identify EV6 V040.
fn layout(bound: i32, total: i32, sets: i32, resume: i32) -> i32 {
    if total!=11 || !matches!(resume,0|1) { return -1; }
    if bound!=0 {
        return if bound==total && sets==256 { 255 | (5<<8) } else {-1};
    }
    if sets & !0xec != 0 { return -1; }
    let id = match () {
        _ if resume==1 && sets & 132 == 128 => 240,
        _ if resume==1 => 39,
        _ if sets & 8 != 0 => 40,
        _ if sets & 32 != 0 => 140,
        _ if sets & 64 != 0 => 139,
        _ => 39,
    };
    let proof=if id==39 && sets&4==0 {3} else if sets.count_ones()>1 {2} else {1};
    id | (proof<<8)
}

pub(super) fn decide(op: i32, a: i32, b: i32, c: i32, d: i32, x: i64, y: i64) -> i32 {
    match op {
        630 => next(a, b, x),

        // Resolve races at the end of asInterface(). Low bits describe
        // the existing binding, high bits the independently sampled proxy.
        830 if (0..=255).contains(&a) => {
            let flags=(a&1) | ((a & 14)<<2) | if b==2 {6} else if b!=0 {2} else {0};
            match next(flags,b,x) {
                1 | 3 if a&112!=112 => if x<WAIT_LIMIT {3} else {0},
                1 | 3 => i32::from(a&128!=0),
                other=>other,
            }
        }
        831 if (0..128).contains(&a) && (0..8).contains(&b) => {
            if a & (8|64)!=0 {0}
            else if a & 6 == 2 && b==1 {3}
            else {1}
        }
        // Cancellation: pending and deferred retire independently. Only
        // a live, generation-matched selection may stop a physical session.
        832 if (0..128).contains(&a) && (0..128).contains(&b) => {
            if b&64!=0 { return 0; }
            let pending=if a&1!=0 {1} else {a&2};
            let stop=if a&40==40 && b&8==0 {8} else if a&80==80 {16} else {0};
            pending | (a&4) | stop
        }
        833 => match (a,b,c) {
            (1,1,_)=>1,
            (1,0,1)=>2,
            _=>0,
        },
        834 if (0..=15).contains(&a) => match () {
            _ if b<0 || a&1!=0=>0,
            _ if a&2==0=>1,
            _ if a&12==4=>0,
            _=>2,
        },
        636 => layout(a,b,c,d),
        637 if a==b&255 => match (a,b>>8) {
            (255,5)=>8, (39,1)=>2, (40,1)=>3, (140,1)=>5, (139,1)=>6, (240,1)=>7,
            _=>-1,
        },
        // Listener response: 0 -> forget, 2 -> confirmed, 3 -> uncertain.
        // A stale completion has no authority over another registration.
        631 if a == 1 && b == 1 && x == y => match (c, d) {
            (1, _) => 2,
            (0, 1) => 3,
            (0, 0) => 0,
            _ => -1,
        },
        // Same manager and binder, matching service generation and 2 = confirmed.
        632 => i32::from(a == 31 && b == 2 && x >= 0 && x == y),
        // Recheck admission after each blocking call. Order of the sample bits:
        // profile, activated, paired, PP slot verified, owner+target, USB active.
        633 => i32::from(a == 31 && b & (2 | 4 | 8 | 64) == 2 && x >= 0 && x == y),
        // One limit for all retry reasons (including a stale in-flight confirmation).
        634 => i32::from((0..WAIT_LIMIT).contains(&x)),
        635 => i32::from(a == 1 && b == 2 && x >= 0 && x == y),
        _ => -1,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn selected_slots_and_stale_proxy_are_resolved_independently() {
        assert_eq!(decide(830,240,0,0,0,0,0),1);
        assert_eq!(decide(830,208,0,0,0,0,0),3);
        assert_eq!(decide(830,208,0,0,0,10,0),0);
        assert_eq!(decide(830,11,2,0,0,0,0),2);
        assert_eq!(decide(830,11,1,0,0,0,0),200);
        assert_eq!(decide(830,15,1,0,0,0,0),0);
        assert_eq!(decide(830,11,3,0,0,0,0),0);
        assert_eq!(decide(831,2,1,0,0,0,0),3);
        assert_eq!(decide(831,6,1,0,0,0,0),1);
        assert_eq!(decide(831,10,1,0,0,0,0),0);
        for flags in 0..128 {
            assert_eq!(decide(832,flags,64,0,0,0,0),0);
            let plan=decide(832,flags,0,0,0,0,0);
            assert_eq!(plan&4,flags&4);
            assert_eq!(plan&8!=0,flags&40==40);
            assert_eq!(plan&16!=0,flags&40!=40 && flags&80==80);
        }
        assert_eq!(decide(834,6,0,0,0,0,0),0);
        assert_eq!(decide(834,14,0,0,0,0,0),2);
    }
    #[test]
    fn roles_need_one_complete_unambiguous_table() {
        for (id,col,dg) in [(39,2,1),(40,3,0),(140,5,0),(139,6,0),(240,7,1),(255,8,0)] {
            let mut proof=layout(if id==255 {11}else{0},11,1<<col,dg);
            assert_eq!(proof&255,id);
            assert_eq!(decide(637,id,proof,0,0,0,0),col);
            assert_eq!(decide(637,7,proof,0,0,0,0),-1);
            for flag in [0,2,3,4] {
                proof=id | (flag<<8);
                assert_eq!(decide(637,id,proof,0,0,0,0),-1);
            }
        }
        for mask in 0i32..256 {
            if mask & !0xec != 0 {continue}
            for resume in 0..=1 {
                let proof=layout(0,11,mask,resume);
                if mask.count_ones()!=1 {
                    assert_eq!(decide(637,proof&255,proof,0,0,0,0),-1);
                }
            }
        }
        assert_eq!(layout(1,11,256,0),-1);
        assert_eq!(layout(10,10,256,0),-1);
        assert_eq!(layout(11,11,0,0),-1);
    }
    #[test]
    fn listener_is_single_owner_and_unknown_is_terminal() {
        assert_eq!(next(0, 0, 0), 1);
        for i in 0..=10 {
            assert_eq!(next(43, 1, i), if i < 10 { 200 } else { 0 });
            assert_eq!(next(59, 1, i), 0);
            assert_eq!(next(47, 2, i), 2);
            assert_eq!(next(43, 3, i), 0);
            assert_eq!(next(35, 3, i), 3);
        }
        assert_eq!(decide(631, 1, 1, 1, 1, 8, 9), -1);
        assert_eq!(decide(631, 1, 1, 0, 1, 8, 8), 3);
        assert_eq!(decide(631, 1, 1, 0, 0, 8, 8), 0);
        assert_eq!(decide(631, 1, 1, 1, 1, 8, 8), 2);
    }
    #[test]
    fn pp_publication_requires_every_current_proof() {
        for identity in 0..64 {
            assert_eq!(
                decide(632, identity, 2, 0, 0, 3, 3),
                i32::from(identity == 31)
            );
            for state in 0..128 {
                let active = identity == 31 && state & 2 == 2 && state & (4 | 8 | 64) == 0;
                assert_eq!(decide(633, identity, state, 0, 0, 9, 9), i32::from(active));
                assert_eq!(decide(633, identity, state, 0, 0, 9, 10), 0);
            }
        }
    }
}
