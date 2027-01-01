// SPDX-License-Identifier: GPL-3.0-or-later
//! PhoneProjection owns the handler, WeakReferences and identity comparisons.
//! Each subscriber has its own revision, pending snapshots and delivery cursor.
use crate::switch::next_epoch;

// Android property names and defaults belong to the projection runtime.
// A host JNI test uses the same reader with a private test directory.
// Invalid bytes cannot opt in to logging or trigger a deferred action.
pub(super) fn rail(op: i32) -> i32 {
    let mut bytes = [0;128];
    let (key, default) = match op {
        0 => (c"persist.danpung.switch.keep", 1),
        1 => (c"sys.danpung.cp.stopping", 0),
        2 => (c"persist.danpung.log", 0),
        _ => return -1,
    };
    let mut n = super::hub::property(key, &mut bytes);
    if op == 2 && n == 0 {
        n = super::hub::property(c"persist.danpung.lane.log", &mut bytes);
    }
    match bytes.get(..n) {
        Some(b"") => default,
        Some(b"1") => 1,
        Some(b"0") => 0,
        _ if op == 0 => -1,
        _ => 0,
    }
}

const POST: i64 = 1;
const RESET: i64 = 2;
const INITIAL: i64 = 4;
const LATEST: i64 = 8;

/// Called under the PP state lock. Delivery and handler calls run outside it.
/// A failed post does not start a retry loop. The next change wakes the feed.
#[inline(never)]
pub(super) fn update(
    op: i32, a: i32, b: i32, words: &mut [i32], x: i64, y: i64,
) -> Option<i64> {
    // Only the original Java ticket can reach this state. A binder query
    // may have started another wait, even for exactly the same BT address.
    if matches!(op, 6 | 7) {
        let [epoch, user, prepared] = words else { return None };
        let valid = x == i64::from(*epoch) && a >= 0 && b == 0;
        if op == 6 {
            *user = a;
            *prepared = i32::from(valid);
            return Some(i64::from(*prepared));
        }
        let grant = *prepared == 1 && valid && *user == a;
        *prepared = 0;
        return Some(i64::from(grant));
    }
    if op == 8 {
        let [seq, _, _, _, _, _, attempts, confirmed, queued, _] = words else { return None };
        *attempts = a & 31;
        *confirmed = (a >> 7) & 1;
        *queued = (a >> 5) & 1;
        *seq = super::owner_log::scalar(663, 99_999_999, 0, i64::from(*seq));
        return Some(i64::from(*seq));
    }
    if words.len() == 62 && y == 0 {
        return feed(op, a, b, words, x);
    }
    None
}

// Cursor, scratch, first retained event, most recent retained event.
// No address, phone handle, peer name or other Java object enters the ring.
// Only the handler removes a row. Acknowledgement checks the source again:
// power or owner can change while Android writes the previous line.
fn feed(op: i32, value: i32, arg: i32, data: &mut [i32], x: i64) -> Option<i64> {
    use crate::switch::{request, CONFIRMED, QUEUED, SPP};
    let (head, slots) = data.split_first_chunk_mut::<5>()?;
    let [work, first, last] = slots.as_chunks_mut::<19>().0 else {return None};
    let pending = |a: &[i32;19],b: &[i32;19]| i64::from(a[1] != 0 || b[1] != 0);
    if op == 4 {
        if head[4] != 0 || pending(first,last) == 0 {
            return advance(3,0,0,head,0,0);
        }
        let row = if first[1] != 0 {first} else {last};
        if row[0] != head[0] {return None;}
        let missed = advance(4,row[1],0,head,0,0)?;
        *work = core::mem::take(row);
        work[2]=i32::try_from(missed).ok()?;
        return Some(1);
    }
    if op == 5 {
        return advance(op,value,arg,head,x,pending(first,last));
    }
    let action=advance(op,value,arg,head,0,0)?;
    if action & RESET != 0 {
        *first=[0;19];
        *last=[0;19];
    }
    if action & (INITIAL | LATEST) != 0 {
        let [selection, generation, target, flags, other, cp, cps, aa, aas, relation, ..]=*work;
        let row = if action & INITIAL != 0 {first} else {last};
        *row=[head[0],head[1],0,(x>>32) as i32,x as i32,
              if action & INITIAL != 0 {0} else {value},
              selection,generation,target,request::observed_phase(flags, target != 0),
              i32::from(flags&CONFIRMED!=0),i32::from(flags&QUEUED!=0),other,
              i32::from(flags&SPP!=0),cp,cps,aa,aas,relation];
    }
    Some(action)
}

fn advance(op: i32, a: i32, b: i32, words: &mut [i32;5], x:i64, y:i64) -> Option<i64> {
    let [source, seq, delivered, posted, paused] = words;
    let mut action = 0;
    match op {
        0 if *seq == 0 && *paused == 0 => (),
        1 if a >= 0 => {
            let off = i32::from(a == 1);
            if *paused == off { return Some(0); }
            *paused = off;
            *seq = 0;
            *delivered = 0;
            action = RESET;
            if off == 1 { return Some(action); }
        }
        2 if *paused == 0 && *seq != 0 => (),
        3 => { *posted = 0; return Some(0); }
        4 if *paused == 0 && (1..=*seq).contains(&a) => {
            return Some(i64::from(a.saturating_sub(*delivered).saturating_sub(1).max(0)));
        }
        5 if (0..=1).contains(&x) && (0..=1).contains(&y) => {
            if x == 1 && a == *source && (*delivered..=*seq).contains(&b) { *delivered = b; }
            *posted = i32::from(y == 1 && *paused == 0);
            return Some(i64::from(*posted));
        }
        _ => return None,
    }
    *seq = next_epoch(*seq);
    if *seq == 1 {
        *source = next_epoch(b);
        if *source <= 0 { return None; }
        *delivered = 0;
        action |= INITIAL | RESET;
    } else if *seq > 0 {
        action |= LATEST;
    } else {
        return None;
    }
    if *posted == 0 {
        action |= POST;
        *posted = 1;
    }
    Some(action)
}

#[inline(never)]
pub(super) fn decide(op: i32, a: i32, b: i32, c: i32, d: i32, x: i64, y: i64) -> i32 {
    match op {
        // Timestamp deltas retain the missing marker and never wrap on long uptimes.
        // The last selection, not an obsolete service's reset, owns the
        // shared epoch. Without a core the active AP or holder may reset it.
        835 => i32::from(a & 1 == 0 && (a & 4 != 0 || a & 2 == 0 && a & 24 != 0)),
        // Preserve an unmarked stock wait. This never arms a tracked retry.
        836 => i32::from(a == 0 && b >= 0),
        // Preserve a selection still waiting for the requested END or SPP.
        837 => i32::from(a & 24 != 0 || a & 1 != 0 && a & 6 != 0),
        // Publish a single coherent snapshot or no frame. No object, address
        // or firmware field name is exported. The teardown marker is empty.
        838 => {
            if a & 1 != 0 { return -1; }
            if a & 2 != 0 { return if a & 12 == 0 { 0 } else { -1 }; }
            if a & 48 != 0 || a & 192 == 0 { return -1; }
            let slots = (b & 3) << 2;
            if a & 320 != 320 { slots }
            else { slots | (c & 3) | ((b & 28) << 2) }
        }
        // Deferred stock request, original AA timeout, empty slot or abort.
        // The low nibble selects the trace. Higher bits authorize cleanup.
        839 => {
            let mut action = match a {12 | 15 => 5, 11 => 8, _ => 6};
            if !matches!(a, 12 | 15) { action |= 16; }
            if a != 12 && b & 3 == 1 { action |= 32; }
            if a == 13 || b & 28 == 12 { action |= 64; }
            action
        }
        840 => {
            let live = a & 3 == 3 && (x < 0 || a & 4 != 0);
            i32::from(live) | (i32::from(live && a & 8 != 0) << 1)
                | (i32::from(a & 114 == 50) << 2)
        }
        // Only the same service, epoch, bonding event, AA lease and CP
        // activation may claim a fresh handover after the GPM query.
        841 if a == 255 && b >= 0 && b == c && c == d && x >= 0 && x == y => 1,
        841 => 0,
        // Android bond transition, with the address comparisons supplied by
        // the adapter. No saved or already paired phone may arm a takeover.
        842 => match (a, b) {
            (12, 11) => 1 | (c & 2),
            (10, _) => ((c & 1) << 2) | (c & 8),
            _ => 0,
        },
        // Refresh the OFF cache only. ON must be checked at every delivery.
        843 => i32::from(a == 1 || y == 0 || !(0..250_000_000).contains(&x.saturating_sub(y))),
        // A power observation may be logged even when it cannot stop or
        // wake projection. Only a fresh stop invalidates the map generation.
        844 => {
            let mut plan = i32::from((0..=255).contains(&a));
            if matches!(b,0|1) {
                plan |= 2;
                if c == 0 { plan |= 4; }
                if b == 1 { plan |= 8; }
            }
            plan
        }
        646 if x >= 0 && y >= x => y.saturating_sub(x).min(99_999_999) as i32,
        647 if b <= c => a.max(b).min(c),
        // A process-local peer is kept on the Java side. Only length and
        // equality of the platform's null sentinel cross the boundary.
        648 if a == 0 => i32::from(b > 0 && c == 0),
        648 if a == 1 => i32::from(b > 0),
        648 if a == 2 => i32::from(b & 3 == 3 || b & 12 == 12),
        // The original method would record the old choice after a nested
        // pick. Only the initiating owner may stamp its handover. A newer
        // pick on the same service consumes the stale return.
        649 if a == 2 => match (b, x == y) {
            (3, true) => 1,
            (1 | 3, false) => 2,
            _ => 0,
        },
        649 if a == 0 => i32::from(x >= 0 && y > x),
        649 if a == 1 => i32::from(b == 1 && c == 1 && d == 0),
        _ => -1,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn stale_bond_or_user_cannot_disconnect_the_other_profile() {
        for proof in 0..512 {
            assert_eq!(decide(841, proof, 0, 0, 0, 1, 1), i32::from(proof == 255));
            assert_eq!(decide(841, proof, 0, 1, 0, 1, 1), 0);
            assert_eq!(decide(841, proof, 0, 0, 1, 1, 1), 0);
            assert_eq!(decide(841, proof, 0, 0, 0, 1, 2), 0);
        }
        assert_eq!(decide(842, 12, 11, 2,0,0,0),3);
        assert_eq!(decide(842, 12, 10, 2,0,0,0),0);
        assert_eq!(decide(842, 10, 12, 9,0,0,0),12);
    }
    #[test]
    fn an_ap_wait_is_bound_to_one_profile_epoch_and_delivery() {
        for epoch in [0, 1, 42] {
            for user in [-1, 0, 1] {
                for stop in 0..=1 {
                    let mut row = [1, -1, 0];
                    assert_eq!(update(6,user,stop,&mut row,epoch,0),
                        Some(i64::from(epoch == 1 && user >= 0 && stop == 0)));
                    assert_eq!(update(7,0,0,&mut row,1,0),
                        Some(i64::from(epoch == 1 && user == 0 && stop == 0)));
                    assert_eq!(update(7,user,0,&mut row,1,0), Some(0));
                }
            }
        }
        for bits in 0..32 {
            let allow = bits & 1 == 0 && (bits & 4 != 0 || (bits & 2 == 0 && bits & 24 != 0));
            assert_eq!(decide(835,bits,0,0,0,0,0), i32::from(allow));
        }
    }
    #[test]
    fn publishing_requires_one_live_owner() {
        for a in 0..512 {
            let output = decide(838,a,31,2,0,0,0);
            if a & 1 != 0 || a & 2 != 0 && a & 12 != 0 { assert_eq!(output, -1); }
            else if a & 2 != 0 { assert_eq!(output, 0); }
            else if a & 48 != 0 || a & 192 == 0 { assert_eq!(output, -1); }
            else { assert_eq!(output, if a & 320 == 320 {126} else {12}); }
        }
    }
    #[test]
    fn idle_logging_does_not_hold_on_across_opt_out_or_rewind() {
        for delta in [-1,0,1,249_999_999,250_000_000] {
            assert_eq!(decide(843,0,0,0,0,1+delta,1),i32::from(!(0..250_000_000).contains(&delta)));
            assert_eq!(decide(843,1,0,0,0,1+delta,1),1);
        }
        assert_eq!(decide(844,255,1,0,0,0,0),15);
        assert_eq!(decide(844,7,1,1,0,0,0),11);
        assert_eq!(decide(844,0,0,0,0,0,0),7);
        assert_eq!(decide(844,2,-1,0,0,0,0),1);
        assert_eq!(decide(844,-1,-1,0,0,0,0),0);
    }
    #[test]
    fn stuttering_post_pause_and_sequence_wrap() {
        let mut state = [0; 5];
        let mut step = |op, a, b, x, y| advance(op, a, b, &mut state, x, y);
        assert_eq!(step(0,0,23,0,0), Some(7));
        assert_eq!(step(0,0,24,0,0), None);
        assert_eq!(step(2,0,24,0,0), Some(8));
        assert_eq!(step(2,0,24,0,0), Some(8));
        assert_eq!(step(4,1,0,0,0), Some(0));
        assert_eq!(step(5,24,1,1,1), Some(1));
        assert_eq!(step(4,3,0,0,0), Some(1));
        assert_eq!(step(1,1,24,0,0), Some(2));
        assert_eq!(step(2,0,24,0,0), None);
        assert_eq!(step(1,0,24,0,0), Some(6));
        assert_eq!(step(5,24,3,1,1), Some(1)); // old delivery
        assert_eq!(step(4,1,0,0,0), Some(0));
        assert_eq!(step(3,0,0,0,0), Some(0));
        assert_eq!(step(2,0,25,0,0), Some(9));
        assert_eq!(state, [25,2,0,1,0]);
        state[1] = 99_999_999;
        assert_eq!(advance(2,0,99_999_999,&mut state,0,0), Some(6));
        assert_eq!(state, [1,1,0,1,0]);
    }

    #[test]
    fn capture_drain_and_power_rotate_only_the_current_pair() {
        let mut data=[0;62];
        data[5..15].copy_from_slice(&[3,4,1,0,8,10,3,20,2,1]);
        assert_eq!(update(0,0,6,&mut data,1,0),Some(7));
        for k in 1..=1000 {
            data[8] = crate::switch::CONFIRMED | crate::switch::QUEUED;
            assert_eq!(update(2,9,7,&mut data,k,0),Some(8));
        }
        assert_eq!(update(4,0,0,&mut data,0,0),Some(1));
        let first = [7,1,0,0,1,0,3,4,1,1,0,0,8,0,10,3,20,2,1];
        assert_eq!(data[5..24],first);
        assert_eq!(update(5,7,1,&mut data,1,0),Some(1));
        assert_eq!(update(4,0,0,&mut data,0,0),Some(1));
        assert_eq!(data[5..24],[7,1001,999,0,1000,9,3,4,1,3,1,1,8,0,10,3,20,2,1]);
        assert_eq!(update(1,1,7,&mut data,0,0),Some(2));
        assert_eq!(&data[24..],&[0;38]);
        assert_eq!(update(1,0,7,&mut data,1001,0),Some(6));
        assert_eq!(update(5,7,1001,&mut data,1,0),Some(1));
        assert_eq!(update(4,0,0,&mut data,0,0),Some(1));
        assert_eq!(data[5..8],[8,1,0]);
        assert_eq!(update(5,8,1,&mut data,1,0),Some(0));
        assert_eq!(update(4,0,0,&mut data,0,0),Some(0));
        assert_eq!(update(4,0,0,&mut data[..61],0,0),None);
        assert_eq!(update(4,0,0,&mut data[..5],0,0),None);
        assert_eq!(update(4,0,0,&mut data,0,1),None);
    }

    #[test]
    fn cooldown_round_trip_and_bad_slot() {
        use crate::switch::table;
        let mut row = [0;8];
        row[0] = 21;
        assert_eq!(table(0,0,0,&mut row,0,0), Some(0));
        for kind in [1,2] {
            let now = (i64::from(kind) << 35) + 0xfedc_ba98;
            assert_eq!(table(6,kind,0,&mut row,0,0), Some(-1));
            assert_eq!(table(3,kind,11,&mut row,now,0), Some(1));
            assert_eq!(table(5,kind,0,&mut row,0,0), Some(11));
            assert_eq!(table(6,kind,0,&mut row,0,0), Some(now));
        }
        assert_eq!(table(5,0,0,&mut row,0,0), Some(0));
        assert_eq!(table(6,0,0,&mut row,0,0), None);
        assert_eq!(table(7,3,0,&mut row,1,1), None);
        assert_eq!(table(0,0,0,&mut row,0,0), Some(0));
        assert_eq!(row, [21,-1,-1,0,-1,-1,0,0]);
    }
}
