// SPDX-License-Identifier: GPL-3.0-or-later
//! CarPlay screen admission, recovery and vehicle power continuity.
//! Java supplies owner equality, current Binder readings and the elapsed
//! monotonic time. No delayed permission is transferable to a new service.
const WAIT_STOP: i32 = 0;
const TAKE: i32 = 1;
const REENTER: i32 = 2;
const KEYFRAME: i32 = 3;
const RELEASE: i32 = 4;
const LOST: i32 = 15;
const RETIRED: i32 = 31;
const READY: i32 = 3; // raw screen flags
const FRAME_READY: i32 = 2; // decoded first-frame decision
const STOP_NS: i64 = 2_000_000_000;
const TTL_NS: i64 = 4_000_000_000;
const WAIT_BODY: i32 = 250;
const RECOVER_MS: i64 = 960_000;

fn scheduled(stage: i32, delay: i32) -> i32 {
    (delay << 8) | stage
}

// event 1: timeout, 2: decoder stopped, 3: decoder requested a keyframe.
// Only the original timeout may take over a stopped stream. A peer that
// resumes on its own gets no further commands from that attempt.
fn screen_event(event: i32, flags: i32, old: i32, same: bool, age: i64, key_age: i64) -> i32 {
    match event {
        2 if flags == LOST && old == WAIT_STOP && same && (0..=STOP_NS).contains(&age) => {
            scheduled(TAKE, 350)
        }
        1 if flags == LOST && matches!(old, -1 | KEYFRAME) => scheduled(WAIT_STOP, 2000),
        3 if flags == READY && matches!(old, -1 | KEYFRAME) && key_age >= STOP_NS => {
            scheduled(KEYFRAME, 350)
        }
        _ => -1,
    }
}

fn permit(stage: i32, flags: i32, mode: i32, taking: bool) -> bool {
    matches!(
        (stage, flags, mode, taking),
        (TAKE, LOST, 1, _)
            | (REENTER, RETIRED, 2, _)
            | (KEYFRAME, READY, 1, _)
            | (RELEASE, LOST | RETIRED, 2, true)
    )
}

// A first entry may open a new activity from stock screen mode. A delayed
// retry can only recover a picture that has stayed with this wireless owner.
fn entry(screen: i32, f: i32, owner: i64, armed: i64) -> i32 {
    let retry = f & 1 != 0;
    let wireless = f & 2 != 0;
    let front = f & 4 != 0;
    let same = f & 8 != 0;
    let present = f & 48 == 48;
    let changed = f & 64 != 0 && !same;
    let owner_lost = wireless && (owner < 0 || owner != armed || f & 128 != 0);
    match () {
        _ if owner_lost => 0,
        _ if retry && screen != 1 => 4,
        _ if retry && (!wireless || front || !same || !present) => 5,
        _ if screen < 0 || wireless && changed && !front => 0,
        _ if screen != 1 => 1,         // ordinary activation
        _ if front => 3,               // no duplicate Activity
        _ if wireless && present => 2, // two consistent decoded-frame reads required
        _ => 0,
    }
}

// Same ordered reasons on initial activation and immediately before a
// platform effect. The platform reads can synchronously change any of these.
fn blocked(f: i32) -> i32 {
    match () {
        _ if !(0..=0x3ff).contains(&f) || f & 1 != 0 => 8,
        _ if f & 6 != 0 => 6,
        _ if f & 8 != 0 => 5,
        _ if f & 48 != 0 => 4,
        _ if f & 192 != 0 => 7,
        _ if f & 768 == 768 => 8,
        _ => 0,
    }
}

// Mode 1 is a normal launch. Mode 2 requires a stable decoded frame.
// Never convert a failed recovery into a normal launch on a second read.
fn commit(expected: i32, observed: i32, f: i32, reason: i32) -> bool {
    const VIDEO: i32 = 4;
    const VIDEO_SAFE: i32 = 8;
    const RESUME: i32 = 16;
    const RESUME_OK: i32 = 32 | 64 | 128;
    matches!(expected, 1 | 2) && observed == expected && reason == 0 &&
        (0..=255).contains(&f) && f & 3 == 3 &&
        (if f & VIDEO == 0 { expected == 1 && f & RESUME == 0 } else { f & VIDEO_SAFE != 0 }) &&
        (f & RESUME == 0 || f & RESUME_OK == RESUME_OK)
}

// One generation owns a single ticket, including BOTH seqlock reads.
// Zero still admits the last callback. A negative ticket is terminal.
// The Android monitor protects the ticket and the identity of the service.
const FRAME_BUDGET: i32 = 36;
fn frame(event: i32, left: i32, facts: i32, observed: i32, owner: i64, armed: i64) -> i32 {
    if event == 0 {
        return FRAME_BUDGET;
    }
    let retry = facts & 1 != 0;
    let wireless = facts & 2 != 0;
    if !(0..=FRAME_BUDGET).contains(&left) || !(0..=3).contains(&facts)
        || (retry && !wireless) || (wireless && (owner < 0 || owner != armed))
    {
        return -1;
    }
    match event {
        1 => left,
        2 if observed == 1 && left > 0 => scheduled(left.saturating_sub(1), WAIT_BODY),
        // Commit normal activation once, or a recovered frame with the same
        // live wireless owner. A retry can never reopen a stock screen.
        3 if (observed == 1 && !retry) || (observed == 2 && wireless) => 1,
        _ => -1,
    }
}

// Initial offers may be from a different driver selection. A delayed
// restore, in contrast, is bound to the peer captured at activation.
// 0 vetoes, 1 admits, 2 requests a live foreground/video probe.
fn restore(f: i32, mode: i32, saved: i32, current: i32, age: i64) -> i32 {
    const SCREEN: i32 = 1;
    const INITIAL: i32 = 2;
    const RECOVER_ONLY: i32 = 4;
    const MANUAL: i32 = 8;
    const SNAPSHOT: i32 = 16;
    const SAME: i32 = 32;
    const PLAYING: i32 = 64;
    const WAS_FRONT: i32 = 128;
    const ENABLED: i32 = 256;
    const GRANTED: i32 = 512;
    let initial = f & INITIAL != 0;
    let same = f & (SNAPSHOT | SAME) == SNAPSHOT | SAME;
    if !(0..1024).contains(&f) {
        return 0;
    }
    if f & RECOVER_ONLY != 0 {
        if !same || f & (ENABLED | GRANTED) != ENABLED | GRANTED ||
            f & (SCREEN | MANUAL) != 0 || saved < 0 || saved != current || !(0..=RECOVER_MS).contains(&age) {
            return 0;
        }
    } else if initial && (f & MANUAL != 0 || !same) || f & SNAPSHOT == 0 {
        return 1;
    }
    if !same {
        return 0;
    }
    if f & SCREEN == 0 {
        return i32::from(f & PLAYING != 0 && mode == 115);
    }
    if f & (WAS_FRONT | GRANTED) != WAS_FRONT | GRANTED {
        return 0;
    }
    if initial { 2 } else { 1 }
}

// Read the sample before the platform guard. Obtaining it may enter the
// service again, change audio focus, start a call or change the foreground.
fn display_gate(f: i32, guard: i32, mode: i32, task: i32) -> i32 {
    match () {
        _ if !(0..=63).contains(&f) || !(0..=8).contains(&guard) || !matches!(task, 0|1) => 1,
        _ if f & 1 == 0 => 1,                  // service inactive
        _ if guard != 0 => guard,               // safety always precedes picture status
        _ if f & 2 == 0 => 9,                  // video unavailable
        _ if f & 12 != 4 || (task == 0 && mode != 1) => 2, // foreground lost or AA active
        _ if f & 48 == 16 => 10,               // CP isn't the HU music source
        _ => 0,
    }
}

pub(super) fn decide(op: i32, a: i32, b: i32, c: i32, d: i32, x: i64, y: i64) -> i32 {
    match op {
        110 if matches!(d, 0 | 1) => screen_event(a, b, c, d == 1, x, y),
        111 if matches!(d, 0 | 1) => i32::from(permit(a, b, c, d == 1)),
        // Lost or retired but still owned: bounded wait for the OEM mode to settle.
        112 if matches!(a, LOST | RETIRED) && matches!(b, 1 | 2) => match c {
            0..=18 => scheduled(REENTER, 100) | (c.saturating_add(1) << 16),
            19 if b == 2 => scheduled(RELEASE, 0) | (20 << 16),
            _ => -1,
        },
        113 => match (a, b) {
            (TAKE, 1) => scheduled(REENTER, 100),
            (REENTER, 0) => scheduled(RELEASE, 0),
            (REENTER, 1) => scheduled(RELEASE, 1000),
            _ => -1,
        },
        114 => i32::from((0..=TTL_NS).contains(&x.saturating_sub(y))),
        115 if (0..=255).contains(&b) => entry(a, b, x, y),
        763 => frame(a,b,c,d,x,y),
        // 0x1f = option, active, video available/safe, resume allowed.
        // Only a normal launch may lack a video adapter.
        764 if (0..=31).contains(&a) && matches!(c, 0 | 1) => match () {
            _ if a & 1 == 0 => -1,
            _ if a & 2 == 0 => 13,
            _ if b != 0 => b,
            _ if a & 16 == 0 || !(a & 12 == 12 || (a & 12 == 0 && c == 0)) => 8,
            _ => 0,
        },
        117 => i32::from((0..=RECOVER_MS).contains(&x) && a >= 0 && a == b),
        118 => match (a, b, c, d) {
            (1, 1, 1, 1) => 1,   // screen matches previous owner and current grant
            (0, 1, 115, _) => 1, // previously playing and still in CP audio mode
            _ => 0,
        },
        // Dalvik passes isScreenOn and hold verbatim. Invert only here.
        530 => blocked(a ^ 4),
        531 => i32::from(commit(a,b,c,d)),
        532 => i32::from(a == 0x1b && b == 0),
        533 => i32::from(a == 1 && b == 1 && c == FRAME_READY),
        534 => i32::from(a == 1 && b == 0 && c == 0),
        535 if y == 0 => restore(a,b,c,d,x),
        536 => i32::from(a == 1 && b == 115),
        537 => i32::from(a == 7 && b == 0),
        538 => display_gate(a,b,c,d),
        539 => match a {
            0 => i32::from(b == READY && c > d && d >= 0),
            1 => i32::from(matches!(b, LOST | RETIRED) && c == 2 && d == 1),
            2 => i32::from(matches!(b, 1..=3)),
            _ => 0,
        },
        // Teardown forbids any new effect, including an AA takeover that
        // has claimed only this generation. Missing state is not a grant.
        810 if (0..=15).contains(&a) => i32::from(a != 0 || x >= 0 && x == y),
        811 => i32::from(a == 3 && b == 0),
        812 => i32::from(a == 3),
        813 => i32::from(a == 7 && b == 1),
        814 => i32::from(a == 15 && (0..=TTL_NS).contains(&x.saturating_sub(y))),
        119 => match a {
            2 | 3 | 4 | 49 | 54 | 96 | 115 | 116 => a,
            _ => -1,
        },
        _ => -1,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn reconnect_does_not_transfer_a_previous_phones_intent() {
        assert_eq!(restore(2, 2, -1, -1, 0), 1);
        assert_eq!(restore(2 | 16, 2, 1, 2, 0), 1);
        assert_eq!(restore(16 | 64, 115, 1, 1, 1), 0);
        assert_eq!(restore(16 | 32 | 64, 115, 1, 1, 1), 1);
        assert_eq!(restore(16 | 32 | 64, 2, 1, 1, 1), 0);
        let screen = 1 | 16 | 32 | 128 | 512;
        assert_eq!(restore(screen | 2, -1, 2, 2, 0), 2);
        assert_eq!(restore(screen, -1, 2, 2, 0), 1);
        assert_eq!(restore(screen ^ 512, -1, 2, 2, 0), 0);
        let audio = 4 | 16 | 32 | 64 | 256 | 512;
        for flag in [16,32,64,256,512] {
            assert_eq!(restore(audio ^ flag, 115, 2, 2, 1), 0);
        }
        for age in [-1,0,960000,960001] {
            assert_eq!(restore(audio, 115, 2, 2, age),i32::from((0..=960000).contains(&age)));
        }
        assert_eq!(restore(audio,115,2,3,1),0);
        assert_eq!(restore(audio | 8,115,2,2,1),0);
    }

    #[test]
    fn no_lab_delivery_after_finalization_or_wired_transfer() {
        for facts in 0..32 {
            assert_eq!(decide(812,facts,0,0,0,0,0)==1,facts==3);
            assert_eq!(decide(813,facts,1,0,0,0,0)==1,facts==7);
            assert_eq!(decide(813,facts,0,0,0,0,0),0);
            assert_eq!(decide(811,facts,1,0,0,0,0),0);
            assert_eq!(decide(811,facts,0,0,0,0,0)==1,facts==3);
            assert_eq!(decide(814,facts,0,0,0,10,9)==1,facts==15);
        }
        assert_eq!(decide(810,0,0,0,0,-1,8),0);
        assert_eq!(decide(810,0,0,0,0,8,8),1);
        assert_eq!(decide(814,15,0,0,0,2,3),0);
    }
    #[test]
    fn video_is_not_permission_to_overrule_an_oem_guard() {
        for guard in 1..=8 {
            assert_eq!(display_gate(55,guard,1,0),guard);
            assert_eq!(display_gate(7,guard,-1,1),guard);
        }
        for (bits, reason) in [(7,0),(23,10),(55,0),(15,2),(3,2),(5,9),(0,1)] {
            assert_eq!(display_gate(bits,0,1,0),reason);
        }
        assert_eq!(display_gate(7,0,-1,0),2);
        assert_eq!(display_gate(7,0,-1,1),0);
        assert_eq!(decide(539,0,READY,2,2,0,0),0);
        assert_eq!(decide(539,0,READY,3,2,0,0),1);
        assert_eq!(decide(539,1,RETIRED,2,0,0,0),0);
        assert_eq!(decide(539,1,RETIRED,2,1,0,0),1);
    }

    #[test]
    fn late_camera_call_and_revoked_auto_grants() {
        for (flag,reason) in [(1,8),(2,6),(4,6),(8,5),(16,4),(32,4),(64,7),(128,7),(768,8)] {
            assert_eq!(blocked(flag),reason);
            assert_eq!(decide(530,flag^4,0,0,0,0,0),reason);
            assert!(!commit(2,2,255,blocked(flag)));
            assert_eq!(decide(532,27,reason,0,0,0,0),0);
        }
        assert_eq!(decide(533,1,1,2,0,0,0),1);
        for state in [-1,0,1,3] { assert_eq!(decide(533,1,1,state,0,0,0),0); }
        assert_eq!(blocked(512),0);
        assert_eq!(blocked(8|16|64),5);
        assert_eq!(blocked(-1),8);
        for mode in [1,2] {
            assert!(commit(mode,mode,15,0));
            assert!(commit(mode,mode,255,0));
            for f in [0,1,2,7,31,63,127,191,223,-1] { assert!(!commit(mode,mode,f,0)); }
        }
        assert!(!commit(2,1,15,0));
        assert!(!commit(1,2,15,0));
        assert!(!commit(2,2,3,0));
        assert_eq!(decide(532,27,0,0,0,0,0),1);
        for bit in 0..5 { assert_eq!(decide(532,27^(1<<bit),0,0,0,0,0),0); }
    }
    #[test]
    fn initial_activation_and_late_frame_have_different_rights() {
        assert_eq!(entry(2, 2, 3, 3), 1);
        assert_eq!(entry(2, 3, 3, 3), 4);
        assert_eq!(entry(1, 2 | 8 | 48, 3, 3), 2);
        assert_eq!(entry(1, 3 | 8 | 48, 4, 3), 0);
        assert_eq!(entry(1, 3 | 48 | 64, 3, 3), 5);
        assert_eq!(entry(1, 2 | 4, 3, 3), 3);
        let mut ticket=frame(0, 0, 0, 0, 0, 0);
        assert_eq!(ticket,36);
        for left in (0i32..36).rev() {
            assert_eq!(frame(1,ticket,3,0,7,7),left.saturating_add(1));
            let plan=frame(2,ticket,3,1,7,7);
            assert_eq!(plan,scheduled(left,250));
            ticket=plan & 255;
        }
        assert_eq!(frame(2,0,3,1,7,7),-1);
        assert_eq!(frame(3,0,3,2,7,7),1);
        for event in 1..=3 {
            for (ticket,flags,owner) in [(-1,3,7),(37,3,7),(20,3,8),(20,1,7)] {
                assert_eq!(frame(event,ticket,flags,1,owner,7),-1);
            }
        }
        for flags in 0..32 {
            for retry in 0..=1 {
                let permit = flags == 31 || (flags == 19 && retry == 0);
                assert_eq!(decide(764,flags,0,retry,0,0,0)==0,permit);
                assert_ne!(decide(764,flags,5,retry,0,0,0),0);
            }
        }
        assert_eq!(frame(3,35,3,1,7,7),-1);
    }
    #[test]
    fn stale_screen_stop_cannot_reopen_or_release_another_stream() {
        assert_eq!(
            screen_event(2, LOST, WAIT_STOP, true, STOP_NS, 0),
            scheduled(TAKE, 350)
        );
        assert_eq!(screen_event(2, LOST, WAIT_STOP, true, STOP_NS + 1, 0), -1);
        assert_eq!(screen_event(2, LOST, WAIT_STOP, false, 1, 0), -1);
        assert!(!permit(RELEASE, LOST, 2, false));
        assert!(permit(RELEASE, RETIRED, 2, true));
        for attempt in -1..=20 {
            for mode in [1, 2] {
                let expected = match attempt {
                    0..=18 => scheduled(REENTER, 100),
                    19 if mode == 2 => scheduled(RELEASE, 0),
                    _ => -1,
                };
                for display in [LOST, RETIRED] {
                    let retry = decide(112, display, mode, attempt, 0, 0, 0);
                    if expected < 0 {
                        assert_eq!(retry, -1);
                    } else {
                        assert_eq!(retry >> 16, attempt + 1);
                        assert_eq!(retry & 65535, expected);
                    }
                }
            }
        }
        assert_eq!(decide(117, 1, 1, 0, 0, 960_000, 0), 1);
        assert_eq!(decide(117, 1, 2, 0, 0, 20, 0), 0);
    }
}
