// SPDX-License-Identifier: GPL-3.0-or-later
//! DiPO route observations. A calculation can be consumed only by the
//! same route, owner, step, state, trip, raw distance and displayed text.
//! Android keeps weak object associations and does the OEM field reads.
const TRIP: usize = 0;
const ESTIMATE: usize = 1;
const CONSISTENT: usize = 2;
const OVERRIDE: usize = 3;
const LIST: usize = 4;
const PENDING: usize = 5;
const VALUE: usize = 6;
const OUTPUT: usize = 17;
type Row = [i32; 18];
// One atomic JNI transfer contains the route, progress and DiPO inputs.
// A PREPARE always revokes the previous estimate, even when a leg is absent.
const WORDS: usize = 39;
fn permission(list: i32, index: i32, flags: i32, meters: i32, [dk, length, unit, _, _]: [i32; 5]) -> Option<i32> {
    // DP must be an exact decimal string. A foreign owner can neither
    // advance nor invalidate the current owner's leg, even in the same Am.
    if index < 0 || dk != index || length != meters || unit != 2 || flags & !127 != 256 {
        return None;
    }
    let scope = flags & 1 != 0;
    let live = !scope
        || (flags & 2 != 0 && flags & 28 != 0 && (flags & 32 != 0 || flags & 64 != 0));
    Some(i32::from(live) | (i32::from(!scope || list == index) << 1))
}
fn init(s: &mut Row, leg: &mut [i32;16]) {
    *s = [-1,-1,1,-1,-1,0,-1, 0,0,0,0,0, 0,0,0,0,0,-1];
    *leg = [0,-1,-1,-1,-1,-1,-1, 0,0,0,-1,-1, 0,-1,0,0];
}

// The VM keeps weak keys and compares actual object identities. Neither
// pointers nor subscription strings become native table keys.
pub(super) fn ticket(event: i32, flags: i32, value: i64) -> i64 {
    match event {
        // The returned sequence is also the next counter seed on rollover.
        0 if flags == 0 && value >= 0 => {
            if value >= i64::MAX - 1 { 1 } else { value.saturating_add(1) }
        }
        // Existing, new rejected, current rejected. Keep an approved
        // identity under a field snapshot when a rejected event reuses it.
        1 if value >= 0 && flags & !7 == 0 => match flags {
            3 => 2,
            0 | 2 if value >= 4096 => 3,
            _ => 1,
        },
        2 => i64::from(flags & 1 != 0 && flags & 6 != 0),
        // A stale owner's Am table may retain a reference to a leg now
        // bound by another output. Only use membership for unbound rows.
        3 if flags & !15 == 0 => i64::from(if flags & 1 == 0 {
            flags & 8 != 0
        } else {
            flags & 2 == 0 || flags & 4 != 0
        }),
        _ => -1,
    }
}

pub(super) fn capacity(size: i32, present: i32) -> i32 {
    i32::from(size >= 64 && present == 0)
}
fn reset(s: &mut Row) {
    s[PENDING] = 0;
    s[OVERRIDE] = -1;
    s[VALUE] = -1;
}

#[inline(never)]
pub(super) fn update(
    action: i32,
    value: i32,
    flags: i32,
    data: &mut [i32],
    x: i64,
    y: i64,
) -> Option<i64> {
    let packet: &mut [i32; WORDS] = data.try_into().ok()?;
    let (s, tail) = packet.split_first_chunk_mut::<18>()?;
    let (progress, fields) = tail.split_first_chunk_mut::<16>()?;
    let mut code = 1;
    match action {
        0 => reset(s),
        1 => {
            // Real route update: keep the list and progress evidence for
            // this route. A lane-only envelope does not enter this event.
            s[TRIP] = -1;
            s[ESTIMATE] = -1;
            s[CONSISTENT] = 1;
            reset(s);
        }
        2 => {
            s[TRIP] = value;
            reset(s);
        }
        3 => {
            // Commit the distance evaluator's decision in the route record.
            // A retained handoff still has a ticket, but no drawable metres.
            use super::tbt_stamp::{EFFECTS, OVERRIDE as MEASURED, PRESERVE, REJECT, VALID};
            let effect = flags & EFFECTS;
            if !matches!(effect, VALID | REJECT | MEASURED | PRESERVE) {
                return None;
            }
            s[CONSISTENT] = i32::from(matches!(effect, VALID | PRESERVE));
            s[OVERRIDE] = if effect == MEASURED { value } else { -1 };
            if effect == PRESERVE && s[PENDING] != 0 {
                s[VALUE] = -1;
            }
        }
        4 => {
            s[CONSISTENT] = i32::from(flags != 0);
            s[OVERRIDE] = if flags == 0 { value } else { -1 };
        }
        5 => code = super::tbt_progress::bounds(progress, value, flags),
        15 => {
            code = if super::tbt_progress::bounds(progress, -1, -1) != 0 {
                1
            } else {
                super::tbt_stamp::incompatible(s[TRIP], value, flags, x)
            };
        }
        6 => {
            if value < 0 {
                reset(s);
                return None;
            }
            s[7] = s[12];
            s[8] = s[13];
            s[9] = s[14];
            s[10] = s[15];
            s[11] = s[16];
            s[VALUE] = value;
            s[PENDING] = 1;
        }
        7 => {
            // Always consume. A changed and later restored field cannot
            // resurrect an earlier one-shot result. -1 is a valid answer.
            code = i64::from(
                s[PENDING] != 0
                    && flags == 3
                    && s[7] == s[12]
                    && s[8] == s[13]
                    && s[9] == s[14]
                    && s[10] == s[15]
                    && s[11] == s[16],
            );
            s[OUTPUT] = if code == 1 { s[VALUE] } else { -1 };
            reset(s);
        }
        8 => {
            if flags & 4 != 0 {
                init(s, progress);
            }
            progress[13] = value;
            let empty = flags & 1 != 0 || s[CONSISTENT] == 0;
            let explicit = flags & 2 != 0;
            s[ESTIMATE] = -1;
            s[OUTPUT] = if !empty {
                -1
            } else if value >= 0 {
                value
            } else {
                s[OVERRIDE]
            };
            // 1 drop route, 0 use display only, 2 inspect the selected leg.
            code = if x != 1 {
                1
            } else if s[TRIP] > 0
                && i64::from(s[TRIP]) == y
                && (value >= 0 || (s[OVERRIDE] < 0 && (empty || explicit)))
            {
                2
            } else {
                0
            };
        }
        9 => init(s, progress),
        10 => {
            super::tbt_progress::update(15, 0, 0, 0, progress, 0, 0)?;
            s[ESTIMATE] = -1;
            reset(s);
        }
        11 => {
            code = i64::from(value >= 0 && s[TRIP] == value);
        }
        12 if flags & !127 == 0 => {
            // A new subscription may inherit only a positive, observed trip.
            // A lone maneuver can't manufacture a route after an owner change.
            let turn = flags & 32 != 0;
            let changed = flags & 1 != 0 && if flags & 2 != 0 {
                flags & 28 != 28
            } else {
                progress[1] != -1
            };
            if changed {
                let trip = s[TRIP];
                init(s, progress);
                if trip > 0 {
                    s[TRIP] = trip;
                } else if turn {
                    return Some(0);
                }
            } else if turn {
                reset(s);
            }
            if flags & 64 != 0 && value >= 0 {
                s[LIST] = value;
            }
            code = if turn || changed { 2 } else { 1 }; // 2 = release handoff objects
        }
        14 => {
            code = i64::from(s[ESTIMATE] >= 0 && (flags & 1 == 0 || flags & 14 == 14));
        }
        13 => {
            let inputs: &[i32; 5] = (&*fields).try_into().ok()?;
            let Some(permit) = permission(s[LIST], value, flags, progress[15], *inputs) else {
                return Some(0);
            };
            progress[12] = s[TRIP];
            progress[14] = permit;
            let accepted = super::tbt_progress::update(14, inputs[3], value, inputs[4], progress, x, y)?;
            if accepted != 1 {
                return Some(0);
            }
            s[ESTIMATE] = progress[11];
            if progress[13] < 0 {
                s[OUTPUT] = s[ESTIMATE];
            }
            // Only a new binding under a live subscription needs VM references.
            code = if flags & 33 == 33 { 2 } else { 1 };
        }
        _ => return None,
    }
    Some(code)
}

#[cfg(test)]
mod tests {
    use super::*;
    fn apply(s: &mut [i32; WORDS], event: i32, value: i32, flags: i32) -> i64 {
        update(event, value, flags, s, 1, 500).unwrap()
    }
    #[test]
    fn verified_display_and_preserved_handoff_are_independent() {
        use super::super::tbt_stamp as stamp;
        for (action, consistent, distance, kept) in [
            (stamp::REJECT, 0, -1, 20), (stamp::OVERRIDE, 0, 17, 20),
            (stamp::VALID, 1, -1, 20), (stamp::PRESERVE, 1, -1, -1),
        ] {
            let mut s = [0; WORDS];
            apply(&mut s, 9, 0, 0);
            apply(&mut s, 6, 20, 0);
            apply(&mut s, 3, 17, action | 256 | 4096 | 5);
            assert_eq!((s[CONSISTENT], s[OVERRIDE]), (consistent, distance));
            assert_eq!(apply(&mut s, 7, 0, 3), 1);
            assert_eq!(s[OUTPUT], kept);
            assert_eq!(apply(&mut s, 7, 0, 3), 0);
        }
    }

    #[test]
    fn sequence_wrap_and_stamp_overflow_do_not_alias_the_next_leg() {
        let mut next = i64::MAX - 2;
        for expected in [i64::MAX-1,1,2,3] {
            next=ticket(0,0,next);
            assert_eq!(next, expected);
        }
        assert_eq!(ticket(1,0,4095),1);
        assert_eq!(ticket(1,2,4096),3);
        assert_eq!(ticket(1,3,4096),2);
        assert_eq!(ticket(1,7,4096),1);
        assert_eq!(ticket(2,5,0),1);
        assert_eq!(ticket(2,1,0),0);
        let mut row = [0; WORDS];
        for f in 0..16 {
            assert_eq!(apply(&mut row,14,0,f), i64::from(f % 2 == 0 || f == 15));
        }
    }
    #[test]
    fn packet_folds_leg_receipt_and_raw_reset_without_changing_anchor_or_display() {
        assert_eq!(update(9,0,0,&mut [0; 38],0,0), None);
        assert_eq!(update(9,0,0,&mut [0; 40],0,0), None);
        for age in [-1, 0, 999, 1000, 1001, 1500, 1501, 2000, 8000] {
            for raw in [-1,0,1,100,600] {
                for scope in [0, 1, 1|2|8|32, 1|2|8|64] {
                    let mut s = [0; WORDS];
                    apply(&mut s,9,0,0);
                    apply(&mut s,12,3,64);
                    let mut oracle = [0;16];
                    oracle.copy_from_slice(&s[18..34]);
                    for trip in [500,480,400,380,350] {
                        apply(&mut s,2,trip,0);
                        assert_eq!(update(8,raw,1,&mut s,1,trip as i64),Some(2));
                        s[33..].copy_from_slice(&[100,3,100,2,1,3]);
                        oracle[12..].copy_from_slice(&[trip,raw,if scope == 1 {2} else {3},100]);
                        let result = super::super::tbt_progress::update(14,1,3,3,&mut oracle,1,age);
                        let expected = if result == Some(1) && scope & 32 != 0 {Some(2)} else {result};
                        assert_eq!(update(13,3,scope|256,&mut s,1,age),expected);
                        assert_eq!(&s[18..34],&oracle);
                        assert_eq!(s[OUTPUT], if raw >= 0 {raw} else {oracle[11]});
                    }
                    assert_eq!(apply(&mut s,10,0,0),1);
                    super::super::tbt_progress::update(15,0,0,0,&mut oracle,0,0).unwrap();
                    assert_eq!(&s[18..34],&oracle);
                    assert_eq!(s[ESTIMATE],-1);
                }
            }
        }
    }
    #[test]
    fn handoff_is_a_single_use_agreement_of_seven_fields() {
        for changed in 0..8 {
            let mut s = [0; WORDS];
            s[12..17].copy_from_slice(&[7, 5, 1, 500, -1]);
            assert_eq!(apply(&mut s, 6, 49, 0), 1);
            if changed < 5 {
                s[12 + changed] += 1;
            }
            let flags = match changed {
                5 => 1,
                6 => 2,
                _ => 3,
            };
            assert_eq!(apply(&mut s, 7, 0, flags), i64::from(changed == 7));
            assert_eq!(s[OUTPUT], if changed == 7 { 49 } else { -1 });
            assert_eq!(apply(&mut s, 7, 0, 3), 0);
        }
    }
    #[test]
    fn explicit_trip_and_display_validity_cannot_leak_across_route_begin() {
        let mut s = [0; WORDS];
        apply(&mut s, 1, 0, 0);
        apply(&mut s, 2, 500, 0);
        apply(&mut s, 4, 19, 0);
        assert_eq!(apply(&mut s, 8, -1, 2), 0);
        assert_eq!(s[OUTPUT], 19);
        apply(&mut s, 1, 0, 0);
        assert_eq!(apply(&mut s, 8, -1, 3), 0);
        assert_eq!(s[OUTPUT], -1);
        apply(&mut s, 2, 500, 0);
        assert_eq!(apply(&mut s, 8, -1, 2), 2);
        assert_eq!(apply(&mut s, 8, -1, 0), 0);
        apply(&mut s, 6, 22, 0);
        apply(&mut s, 3, 0, super::super::tbt_stamp::PRESERVE);
        assert_eq!(apply(&mut s, 7, 0, 3), 1);
        assert_eq!(s[OUTPUT], -1);
        assert_eq!(capacity(64, 1), 0);
        assert_eq!(capacity(64, 0), 1);
    }
    #[test]
    fn bound_owner_precedes_membership_and_leg_metadata_is_exact() {
        for flag in 0..16 {
            let current = if flag & 1 != 0 { flag & 2 == 0 || flag & 4 != 0 } else { flag & 8 != 0 };
            assert_eq!(ticket(3,flag,0),i64::from(current));
        }
        for flags in [0, 128, 256, 384] {
            for (index, recorded, actual, unit) in [(1,1,120,2), (1,2,120,2), (1,1,119,2), (1,1,120,1), (-1,-1,120,2)] {
                let ok = flags == 256 && index == 1 && recorded == index && actual == 120 && unit == 2;
                assert_eq!(permission(0,index,flags,120,[recorded,actual,unit,1,1]),ok.then_some(3));
            }
        }
    }
    #[test]
    fn subscription_identity_is_distinct_from_explicit_list_evidence() {
        let mut s = [0; WORDS];
        s[LIST] = -1;
        let real = |s: &mut [i32; WORDS], index: i32, f: i32| {
            permission(s[LIST], index, f | 256, 42, [index,42,2,0,0]).unwrap()
        };
        for f in 0..128 {
            let valid = f & 1 == 0
                || (f & 2 != 0
                    && (f & 4 != 0 || f & 8 != 0 || f & 16 != 0)
                    && (f & 32 != 0 || f & 64 != 0));
            assert_eq!(real(&mut s, 0, f) & 1, i32::from(valid));
            assert_eq!(real(&mut s, 0, f) & 2, if f & 1 == 0 { 2 } else { 0 });
        }
        apply(&mut s, 12, 3, 64);
        assert_eq!(real(&mut s, 3, 1), 2);
        assert_eq!(real(&mut s, 2, 1), 0);
        assert_eq!(apply(&mut s, 12, -1, 31), 1);
        assert_eq!(s[LIST], 3);
        assert_eq!(apply(&mut s, 12, -1, 15), 2);
        assert_eq!(s[LIST], -1);
    }
    #[test]
    fn owner_change_retains_only_an_observed_trip_and_never_reuses_a_ticket() {
        for flags in 0..128 {
            for trip in [-1,0,10] {
                for component in [-1,3] {
                    let mut s = [0; WORDS];
                    apply(&mut s,9,0,0);
                    apply(&mut s,2,trip,0);
                    apply(&mut s,12,5,64);
                    apply(&mut s,6,12,0);
                    s[19]=component;
                    s[20]=7;
                    s[18]=48;
                    assert_eq!(apply(&mut s,5,component,7),3);
                    assert_eq!(apply(&mut s,5,component,8),1);
                    assert_eq!(apply(&mut s,15,0,0),1);
                    let turn = flags & 32 != 0;
                    let changed = flags & 1 == 1 && if flags & 2 == 0 { component != -1 } else { flags & 28 != 28 };
                    let discarded = turn && changed && trip <= 0;
                    let expected = if discarded {0} else if changed || turn {2} else {1};
                    assert_eq!(apply(&mut s,12,9,flags),expected);
                    assert_eq!(s[TRIP],if changed && trip<=0 {-1} else {trip});
                    assert_eq!(s[PENDING],i32::from(!turn && !changed));
                    assert_eq!(s[LIST],if !discarded && flags & 64 != 0 {9} else if changed {-1} else {5});
                    assert_eq!(apply(&mut s,5,component,7),if changed {0} else {3});
                }
            }
        }
    }
}
