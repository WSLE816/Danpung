// SPDX-License-Identifier: GPL-3.0-or-later
//! Volume UI state for one VehicleState instance. All updates happen under
//! that instance's existing monitor. A result never authorizes a vehicle write.
const PENDING: i32 = 1;
const REFUSED: i32 = 2;
const OVERLAP: i32 = 4;

fn pair(hi:i32, lo:i32) -> i64 { (i64::from(hi)<<32) | i64::from(lo as u32) }
fn stamp(hi:&mut i32, lo:&mut i32, n:i64) { *hi=(n>>32) as i32; *lo=n as i32; }

pub(super) fn reading(long_value:i32, value:i64) -> i32 {
    if long_value == 1 && (0..=100).contains(&value) { value as i32 } else { -1 }
}

pub(super) fn bytes(lengths:&[i32]) -> Option<i32> {
    lengths.iter().try_fold(0i32,|n,&k| if k < 0 {None} else {n.checked_add(k)})
}

// The session generation is read from DiPO. Reject a stale actor before
// consulting the native session owner. Read access does not imply writable.
pub(super) fn admit(generation: i32, facts: i32, write: i32, id: i64) -> Option<i32> {
    if id != 2311 || generation == 0 || facts & 15 != 15 { return None; }
    match write {
        0 => Some(1),
        1 if facts & 112 == 112 => Some(3), // followed, writable, Long
        _ => None,
    }
}

pub(super) fn gain_sample(write: i32, level: i32, storage: i32, state: &mut [i32], now: i64) -> Option<i32> {
    let [last, hi, lo] = state else { return None };
    let event = match (write, level) {
        (0, -1) => 0, (0, 0..=100) => 1, (1, -1) => 2, (1, 0..=100) => 3,
        _ => return None,
    };
    let elapsed = now.saturating_sub(pair(*hi,*lo));
    // Report a failed save and the first successful retry separately,
    // including when both gestures are made within the same second.
    let store = if level < 0 { 0 } else { storage };
    if !(0..=3).contains(&store) { return None; }
    let event = event | (store << 2);
    let marker = i32::checked_add(event, 1)?;
    if *last == marker && (0..1000).contains(&elapsed) { return None; }
    *last = marker;
    stamp(hi,lo,now);
    Some(event)
}

pub(super) fn step(
    event:i32, a:i32, b:i32, words:&mut [i32], now:i64, value:i64,
) -> Option<i32> {
    let [turn, flags, open, told, lane, ah, al, rh, rl, sh, sl] = words else { return None };
    if *flags & !7 != 0 || *open < 0 || !(-1..=1).contains(lane) { return None; }
    let busy = *flags & PENDING != 0 && now.saturating_sub(pair(*ah,*al)) < super::HOLD;
    Some(match event {
        1 if (-1..=1).contains(&a) => {
            let changed = *lane != a;
            *lane = a;
            i32::from(changed)
        }
        2 => {
            let changed = *lane == a && a >= 0;
            if changed { *lane = -1; }
            i32::from(changed)
        }
        // Overlapping transmissions have no trustworthy last writer, even
        // if both calls return success. Notify again after the last completion.
        3 => {
            *open = open.checked_add(1)?;
            if *open > 1 { *flags |= OVERLAP; }
            1
        }
        4 if *open > 0 => {
            *open = open.saturating_sub(1);
            if *open == 0 && *flags & OVERLAP != 0 {
                *told = -1;
                *flags &= !OVERLAP;
            } else if a == 1 {
                *told = reading(1,value);
            }
            1
        }
        5 => i32::from(busy),
        // Conditions: live, controls, subscribed, currently held by phone.
        6 | 13 => i32::from((a & 7) == 7 && *lane >= 0 && reading(1,value) >= 0
            && (event == 6 || (b != *told && reading(1,i64::from(b)) >= 0))),
        7 => i32::from(a == 7 && !busy && reading(1,value) >= 0 &&
                (*lane < 0 || i64::from(*told) != value)),
        // Only after the platform accepted the request. Keep the short
        // refusal latch independent of the in-flight offer and expiry.
        8 if reading(1,value) >= 0 => {
            *turn = turn.wrapping_add(1);
            *flags |= PENDING;
            stamp(ah,al,now);
            if *flags & REFUSED != 0 && now.saturating_sub(pair(*rh,*rl)) < 1000 {
                return Some(0);
            }
            *told = value as i32;
            1
        }
        9 => {
            if a != 0 || value == 2309 { *told = -1; }
            if now.saturating_sub(pair(*sh,*sl)) < 1000 { return Some(0); }
            stamp(sh,sl,now);
            1
        }
        10 => {
            // Superseded replies do not alter the new offer or its refusal clock.
            if a != *turn || *flags & PENDING == 0 { return Some(0); }
            *flags &= !(PENDING | REFUSED);
            if b == 1 { *flags |= REFUSED; stamp(rh,rl,now); }
            *turn = turn.wrapping_add(1);
            if reading(1,value) < 0 { *told = -1; return Some(0); }
            1
        }
        11 => {
            if *flags & PENDING != 0 { return Some(0); }
            if a == 1 { *told = -1; }
            i32::from(reading(1,value) >= 0)
        }
        12 => i32::from(!busy && a == *turn),
        _ => return None,
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    const NEW: [i32;11] = [0,0,0,-1,-1,0,0,0,0,0,0];

    #[test]
    fn panel_writes_need_the_live_subscription_and_clock_changes_reopen_logging() {
        for mask in 0..128 {
            assert_eq!(admit(1, mask, 0, 2311).is_some(), mask & 15 == 15);
            assert_eq!(admit(1, mask, 1, 2311).is_some(), mask == 127);
            assert_eq!(admit(0, mask, 1, 2311), None);
            assert_eq!(admit(1, mask, 1, 2317), None);
        }
        let mut stamp = [0; 3];
        let time = i64::from(u32::MAX) - 5;
        assert_eq!(gain_sample(0, 100, 0, &mut stamp, time), Some(1));
        assert_eq!(gain_sample(0, 80, 0, &mut stamp, time+999), None);
        assert_eq!(gain_sample(0, 80, 0, &mut stamp, time+1000), Some(1));
        assert_eq!(gain_sample(0, 90, 0, &mut stamp, 1), Some(1));
        assert_eq!(gain_sample(1, 90, 0, &mut stamp, 2), Some(3));
        assert_eq!(gain_sample(1, -1, 2, &mut stamp, 3), Some(2));
        assert_eq!(gain_sample(1, 60, 3, &mut stamp, 4), Some(15));
        assert_eq!(gain_sample(1, 60, 3, &mut stamp, 5), None);
        assert_eq!(gain_sample(1, 60, 2, &mut stamp, 6), Some(11));
        assert_eq!(gain_sample(1, 60, 4, &mut stamp, 7), None);
    }

    #[test]
    fn settled_turn_does_not_accept_stale_refusal_or_replayed_completion() {
        let mut s=NEW;
        assert_eq!(step(1,0,0,&mut s,0,0),Some(1));
        assert_eq!(step(8,0,0,&mut s,100,26),Some(1));
        assert_eq!(step(8,0,0,&mut s,105,28),Some(1));
        let saved=s;
        assert_eq!(step(10,1,1,&mut s,106,40),Some(0));
        assert_eq!(s,saved);
        assert_eq!(step(8,0,0,&mut s,110,60),Some(1));
        assert_eq!(step(5,0,0,&mut s,2609,0),Some(1));
        assert_eq!(step(5,0,0,&mut s,2610,0),Some(0));
        assert_eq!(step(10,3,1,&mut s,2700,40),Some(1));
        let saved=s;
        assert_eq!(step(10,3,0,&mut s,2750,60),Some(0));
        assert_eq!(s,saved);
        assert_eq!(step(8,0,0,&mut s,3699,55),Some(0));
        assert_eq!(step(8,0,0,&mut s,3700,55),Some(1));
    }

    #[test]
    fn levels_and_receipt_bytes_are_bounded() {
        for v in [i64::MIN,-1,101,i64::MAX] { assert_eq!(reading(1,v),-1); }
        assert_eq!(reading(0,50),-1);
        assert_eq!(bytes(&[12,0,34]),Some(46));
        assert_eq!(bytes(&[1,-1]),None);
        assert_eq!(bytes(&[i32::MAX,4]),None);
        let mut s=NEW;
        assert_eq!(step(4,1,0,&mut s,0,25),None);
        for _ in 0..3 { assert_eq!(step(3,0,0,&mut s,0,0),Some(1)); }
        for v in [10,60,30] { assert_eq!(step(4,1,0,&mut s,0,v),Some(1)); }
        assert_eq!(s[3],-1);
    }
}
