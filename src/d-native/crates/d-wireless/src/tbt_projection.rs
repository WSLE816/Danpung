// SPDX-License-Identifier: GPL-3.0-or-later
//! Evaluate DiPO's changing route in stages. Each Java return from the
//! monitor is an observation, not a lease on an OEM object.
const HANDOFF: i32 = 1;
const DISTANCE: i32 = 2;
const OWNED: i32 = 4;
const EXACT: i32 = 8;
const RESTORE: i32 = 16;
const STALE: i32 = 1 << 8;
const NO_ICON: i32 = 3 << 8;

#[inline(never)]
pub(super) fn decide(op: i32, a: i32, b: i32, c: i32, d: i32) -> i32 {
    match op {
        // One place chooses which caches a rejection may invalidate.
        800 => match a {
            0 => STALE | RESTORE | DISTANCE,         // rejected before parsing
            1 => STALE | HANDOFF | DISTANCE | EXACT, // invalid or unapproved list
            2 => STALE | HANDOFF | DISTANCE | OWNED, // wrong maneuver ticket
            3 => STALE | HANDOFF | DISTANCE,         // element replaced during read
            4 => NO_ICON | DISTANCE | if b != 0 { HANDOFF } else { 0 },
            _ => -1,
        },
        // a = selected icon, b = distance authority, c = distance kind.
        // d = reusable, current, only distance, same component/index/target.
        801 if d & 1 != 0 => 1,
        801 if a != 0 || d & 2 == 0 => 0,
        801 => {
            let hud = b > 0 && c == 1;
            2 | if hud && d & 60 == 60 { 0 } else { 4 } | if hud { 8 } else { 0 }
        }
        // Dispatch envelope, committed route and a fresh post-read snapshot.
        802 => i32::from(match a {
            0 => b == 0x1ff,
            1 => b == 0xff && c == d,
            2 => b == 0x3f && c == d, // live lane maneuver
            _ => false,
        }),
        // Lane candidate. The single route-table entry may fill a missing
        // selector, never a present but unreadable or multi-component list.
        803 => match (a, b, c) {
            (1, _, _) => 1,
            (_, 0, 1) => 2,
            _ => 0,
        },
        // Arrival is per route incarnation. A cached state with only a
        // new distance cannot extend a previously completed window.
        804 => i32::from(a == 2 && b & 1 != 0 && (b & 2 != 0 || b & 4 == 0)),
        // Only a complete receipt from the same projected element can be
        // reused for a turn lacking an angle. No numeric step retargeting.
        805 => i32::from(a == 0xff),
        // Route context admission. Low bits encode bind, explicit selector,
        // and the need to confirm the index before publication.
        806 => match (a, b, c) {
            (0, _, _) => 0,
            _ => 1 | if b >= 0 && b == c { 2 } else { 0 } | if b >= 0 && d != 0 { 4 } else { 0 },
        },
        // Current message disposition. No observation may promote a
        // lane-only envelope into a main/trip update.
        807 if a & 1 != 0 => 0,
        807 if a & 2 != 0 => 1,
        807 if a & 28 == 28 => 3,
        807 => 2,
        808 => component(a, b, c, d),
        _ => -1,
    }
}

// Resolve a 0x5201 component before Java mutates the live route objects.
// Output bits drop a waiting pair (1), the approved selector (2), the
// route's progress (4), clear the arrival latch (8), or bind a live step
// (16, with 32 for an explicit item 13). 64 restores an unapproved write.
fn component(flags: i32, state: i32, index: i32, selected: i32) -> i32 {
    let exists = flags & 1 != 0;
    if flags & 2 != 0 {
        return if exists { 64 } else { 0 };
    }
    if !exists {
        return 3;
    }
    if flags & 4 == 0 {
        return 1;
    }
    let prior = i32::from(flags & 8 != 0);
    let explicit = i32::from(flags & 16 != 0);
    let stage = super::tbt_late::decide(587, state, index, prior, explicit, 0, 0);
    let reset = if prior != 0 { 8 } else { 0 };
    match stage {
        2 => 0,
        3 => reset | 7,
        0 => reset | 16 | if selected == index { 32 } else { 0 },
        _ => reset | 1,
    }
}

#[cfg(test)]
mod tests {
    #[test]
    fn component_rejection_never_erases_the_approved_list() {
        for flags in 0..32 {
            if flags & 2 != 0 {
                assert_eq!(
                    component(flags, 1, 4, 4),
                    if flags & 1 != 0 { 64 } else { 0 }
                );
            } else if flags & 5 == 5 {
                let reset = if flags & 8 != 0 { 8 } else { 0 };
                assert_eq!(component(flags, 0, 4, 4), 7 | reset);
                assert_eq!(component(flags, 1, 4, 4), 48 | reset);
                assert_eq!(component(flags, 1, 4, -1), 16 | reset);
                assert_eq!(component(flags, 1, 65536, 65536), 1 | reset);
                if flags & 24 == 24 {
                    assert_eq!(component(flags, 2, 4, 4), 0);
                }
            }
        }
    }

    use super::*;
    #[test]
    fn isolated_rejections_and_every_hud_identity_bit() {
        assert_eq!(decide(800, 0, 0, 0, 0), 274);
        assert_eq!(decide(800, 1, 0, 0, 0), 267);
        assert_eq!(decide(800, 2, 0, 0, 0), 263);
        assert_eq!(decide(800, 3, 0, 0, 0), 259);
        assert_eq!(decide(800, 4, 0, 0, 0), 770);
        for mask in 0..64 {
            for kind in -3..=4 {
                for permit in [0, 1, 3] {
                    let code = decide(801, 0, permit, kind, mask);
                    let live = mask & 3 == 2;
                    assert_eq!(code & 1 != 0, mask & 1 != 0);
                    assert_eq!(code & 2 != 0, live);
                    assert_eq!(
                        code & 4 != 0,
                        live && !(mask & 60 == 60 && permit != 0 && kind == 1)
                    );
                    assert_eq!(code & 8 != 0, live && permit != 0 && kind == 1);
                }
            }
        }
    }
    #[test]
    fn owner_list_and_distance_all_need_fresh_proof() {
        assert_eq!(decide(806, 0, 10, 10, 1), 0);
        assert_eq!(decide(806, 1, -1, -1, 1), 1);
        assert_eq!(decide(806, 1, 8, 9, 1), 5);
        assert_eq!(decide(806, 1, 8, 8, 1), 7);
        for proof in 0..512 {
            assert_eq!(decide(802, 1, proof, 2, 2), i32::from(proof == 255));
            assert_eq!(decide(802, 1, proof, 2, 3), 0);
            assert_eq!(decide(805, proof, 0, 0, 0), i32::from(proof == 255));
        }
        assert_eq!(decide(803, 0, 1, 1, 0), 0);
        assert_eq!(decide(803, -1, 0, 1, 0), 2);
        assert_eq!(decide(803, 2, 1, 1, 0), 0);
        assert_eq!(decide(804, 2, 7, 0, 0), 1);
        assert_eq!(decide(804, 2, 5, 0, 0), 0);
    }
}
